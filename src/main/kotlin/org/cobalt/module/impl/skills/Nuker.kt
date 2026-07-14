package org.cobalt.module.impl.skills

import java.awt.Color
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.random.Random
import net.minecraft.ChatFormatting
import net.minecraft.client.gui.screens.ChatScreen
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket
import net.minecraft.resources.Identifier
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.PacketEvent
import org.cobalt.event.impl.TickEvent
import org.cobalt.event.impl.WorldRenderEvent
import org.cobalt.module.Module
import org.cobalt.module.ModuleCategory
import org.cobalt.nuker.NukerUtils
import org.cobalt.ui.component.setting.impl.ButtonSetting
import org.cobalt.ui.component.setting.impl.CheckboxSetting
import org.cobalt.ui.component.setting.impl.ModeSetting
import org.cobalt.ui.component.setting.impl.SliderSetting
import org.cobalt.ui.component.setting.impl.TextSetting
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.TablistUtils
import org.cobalt.util.WorldRenderUtils
import org.cobalt.util.helper.Multithreading

/**
 * V5-style queued nuker — scans for configured blocks and queues packet-style breaks
 * via [NukerUtils] without rotating the camera.
 */
object Nuker : Module(
  name = "Nuker",
  category = ModuleCategory.SKILLS,
) {

  private const val BLOCK_COOLDOWN_TICKS = 20
  private const val HEIGHT_LIMIT = 5
  private const val ABILITY_COOLDOWN_MS = 200_000L
  private const val CHEST_CLICK_COOLDOWN_MS = 50L

  private val targetModes = arrayOf("Random", "Closest", "Lowest", "Highest")
  private val requiredTools = arrayOf("Drill", "Gauntlet", "Pick")

  private val customReach by SliderSetting(
    name = "Custom Reach",
    description = "Maximum distance to break blocks (value / 10 = blocks)",
    defaultValue = 45,
    min = 30,
    max = 60,
  )

  private val onGroundDelay by SliderSetting(
    name = "On Ground Delay",
    description = "Ticks between new targets while on ground",
    defaultValue = 1,
    min = 1,
    max = 20,
  )

  private val offGroundDelay by SliderSetting(
    name = "Off Ground Delay",
    description = "Ticks between new targets while airborne",
    defaultValue = 1,
    min = 1,
    max = 20,
  )

  private val targetMode by ModeSetting(
    name = "Target Mode",
    description = "How to pick the next block from valid targets",
    defaultValue = 0,
    options = targetModes,
  )

  private val autoChest by CheckboxSetting(
    name = "Auto Chest",
    description = "Auto-opens nearby chests",
    defaultValue = false,
  )

  private val nukeBelow by CheckboxSetting(
    name = "Don't Nuke Below",
    description = "Skip blocks below the player",
    defaultValue = false,
  )

  private val onGroundOnly by CheckboxSetting(
    name = "On Ground Only",
    description = "Only break blocks while standing on ground",
    defaultValue = false,
  )

  private val usePickaxeAbility by CheckboxSetting(
    name = "Use Pickaxe Ability",
    description = "Uses pickaxe ability when available",
    defaultValue = false,
  )

  private var blockListSetting by TextSetting(
    name = "Block List",
    description = "Comma-separated block registry names",
    defaultValue = "",
    placeholder = "e.g. minecraft:stone, minecraft:mithril_ore",
  )

  private val addBlockButton by ButtonSetting(
    name = "Add Crosshair Block",
    description = "Add the block you're looking at to the list",
    buttonLabel = "Add",
    onClick = Runnable { addCrosshairBlock() },
  )

  private val clearBlockButton by ButtonSetting(
    name = "Clear Block List",
    description = "Remove all configured target blocks",
    buttonLabel = "Clear",
    onClick = Runnable { clearBlockList() },
  )

  private var target: BlockPos? = null
  private var lastMineTick = 0
  private var tickCounter = 0
  private var warnedEmptyList = false
  private var abilityFromChat = false
  private var lastUse = 0L
  private var chestClickedThisTick = false
  private var chestPos: BlockPos? = null

  private val minedBlocks = mutableMapOf<String, Int>()
  private val clickQueue = mutableSetOf<String>()
  private val lastChestClick = mutableMapOf<String, Long>()

  override fun onEnable() {
    EventBus.register(this)
    initState()
    warnedEmptyList = false
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.GREEN}Nuker enabled. Add blocks with the crosshair button or Block List setting.",
      MessageType.DEFAULT,
    )
  }

  override fun onDisable() {
    EventBus.unregister(this)
    initState()
  }

  @SubscribeEvent
  fun onTick(@Suppress("UNUSED_PARAMETER") event: TickEvent.Start) {
    if (!enabled || minecraft.player == null || minecraft.level == null) {
      return
    }

    tickCounter++
    chestClickedThisTick = false

    if (blockList().isEmpty()) {
      if (!warnedEmptyList) {
        warnedEmptyList = true
        ChatUtils.sendSystemMessage(
          "${ChatFormatting.YELLOW}Nuker block list is empty — look at a block and press Add.",
          MessageType.DEFAULT,
        )
      }
      return
    }

    val screen = minecraft.gui.screen()
    if (screen != null && screen !is ChatScreen) {
      return
    }

    if (minecraft.options.keyAttack.isDown) {
      return
    }

    if (onGroundOnly && !PlayerUtils.isOnGround) {
      return
    }

    if (autoChest) {
      tickAutoChest()
    }

    val delay = if (PlayerUtils.isOnGround) onGroundDelay else offGroundDelay
    if (tickCounter - lastMineTick < delay) {
      return
    }

    lastMineTick = tickCounter
    pruneMinedBlocks()

    if (shouldUsePickaxeAbility()) {
      usePickaxeAbilityNow()
      return
    }

    Multithreading.runAsync {
      val found = scanForBlock()
      if (found == null) {
        return@runAsync
      }

      minecraft.execute {
        if (!enabled) {
          return@execute
        }

        NukerUtils.nukeQueueAdd(found, delay)
        target = found
        markMined(found)

        if (targetModes[targetMode] != "Closest") {
          markSpread(found)
        }
      }
    }
  }

  @SubscribeEvent
  fun onPacketReceive(event: PacketEvent.Receive) {
    if (!enabled || !usePickaxeAbility) {
      return
    }

    val message = when (val packet = event.packet) {
      is ClientboundSystemChatPacket -> packet.content.string
      is ClientboundDisguisedChatPacket -> packet.message.string
      else -> return
    }

    val lower = message.lowercase()
    when {
      lower.contains("is now available!") -> abilityFromChat = true
      lower.contains("you used your") -> {
        lastUse = System.currentTimeMillis()
        abilityFromChat = false
      }
    }
  }

  @SubscribeEvent
  fun onRender(@Suppress("UNUSED_PARAMETER") event: WorldRenderEvent) {
    if (!enabled) {
      return
    }

    val currentTarget = target
    if (currentTarget != null) {
      val time = System.currentTimeMillis() / 1000.0
      val r = (Math.sin(time) * 127 + 128).toInt().coerceIn(0, 255)
      val g = (Math.sin(time + 2) * 127 + 128).toInt().coerceIn(0, 255)
      val b = (Math.sin(time + 4) * 127 + 128).toInt().coerceIn(0, 255)
      WorldRenderUtils.drawBlockPos(currentTarget, Color(r, g, b), esp = true, lineWidth = 2f)
    }

    val chest = chestPos
    if (autoChest && chest != null) {
      val player = minecraft.player ?: return
      if (distance(player.eyePosition, blockCenter(chest)) <= 8.0) {
        WorldRenderUtils.drawBlockPos(chest, Color(100, 100, 255, 150), esp = false, lineWidth = 1f)
      }
    }
  }

  private fun tickAutoChest() {
    val player = minecraft.player ?: return
    val level = minecraft.level ?: return
    val eyePos = player.eyePosition
    val playerPos = player.blockPosition()
    val searchRadius = 8

    for (x in playerPos.x - searchRadius..playerPos.x + searchRadius) {
      for (y in playerPos.y - searchRadius..playerPos.y + searchRadius) {
        for (z in playerPos.z - searchRadius..playerPos.z + searchRadius) {
          val pos = BlockPos(x, y, z)
          if (level.getBlockEntity(pos) !is ChestBlockEntity) {
            continue
          }

          chestPos = pos
          val posKey = posKey(pos)

          if (clickQueue.contains(posKey)) {
            continue
          }
          if (distance(eyePos, blockCenter(pos)) > 6.0) {
            continue
          }

          val lastClick = lastChestClick[posKey] ?: 0L
          if (!chestClickedThisTick && System.currentTimeMillis() - lastClick > CHEST_CLICK_COOLDOWN_MS) {
            clickQueue.add(posKey)
            NukerUtils.rightClickBlock(pos)
            lastChestClick[posKey] = System.currentTimeMillis()
            chestClickedThisTick = true
          }
        }
      }
    }
  }

  private fun scanForBlock(): BlockPos? {
    val player = minecraft.player ?: return null
    val level = minecraft.level ?: return null
    val targets = blockList()
    if (targets.isEmpty()) {
      return null
    }

    val playerPos = player.blockPosition()
    val eyePos = player.eyePosition
    val reach = customReach / 10.0
    val scanRadius = ceil(reach).toInt()
    val maxY = playerPos.y + maxOf(HEIGHT_LIMIT, scanRadius)
    val minY = if (nukeBelow) playerPos.y else playerPos.y - scanRadius

    val valid = mutableListOf<BlockPos>()

    for (x in playerPos.x - scanRadius..playerPos.x + scanRadius) {
      for (y in minY..maxY) {
        for (z in playerPos.z - scanRadius..playerPos.z + scanRadius) {
          val pos = BlockPos(x, y, z)
          if (minedBlocks.containsKey(posKey(pos))) {
            continue
          }
          if (NukerUtils.distanceToBlockBox(eyePos, pos) > reach) {
            continue
          }

          val state = level.getBlockState(pos)
          if (!isMineable(state)) {
            continue
          }

          val registryName = BuiltInRegistries.BLOCK.getKey(state.block).toString()
          if (targets.any { it == registryName }) {
            valid.add(pos.immutable())
          }
        }
      }
    }

    if (valid.isEmpty()) {
      return null
    }

    return when (targetModes[targetMode]) {
      "Closest" -> valid.minByOrNull { NukerUtils.distanceToBlockBox(eyePos, it) }
      "Lowest" -> {
        val minBlockY = valid.minOf { it.y }
        valid.filter { it.y == minBlockY }.randomOrNull()
      }
      "Highest" -> {
        val maxBlockY = valid.maxOf { it.y }
        valid.filter { it.y == maxBlockY }.randomOrNull()
      }
      else -> valid[Random.nextInt(valid.size)]
    }
  }

  private fun shouldUsePickaxeAbility(): Boolean {
    if (!usePickaxeAbility || !isHoldingMiningTool()) {
      return false
    }

    val now = System.currentTimeMillis()
    val abilityStatus = TablistUtils.getPickaxeAbilityStatus()
    return abilityStatus.contains("Available") ||
      abilityFromChat ||
      lastUse + ABILITY_COOLDOWN_MS < now
  }

  private fun usePickaxeAbilityNow() {
    KeybindUtils.rightClick()
    lastUse = System.currentTimeMillis()
    abilityFromChat = false
  }

  private fun isHoldingMiningTool(): Boolean {
    val heldName = TablistUtils.stripFormatting(
      minecraft.player?.mainHandItem?.hoverName?.string ?: "",
    )
    return requiredTools.any { heldName.contains(it) }
  }

  private fun addCrosshairBlock() {
    val hit = minecraft.hitResult
    if (hit?.type != HitResult.Type.BLOCK) {
      ChatUtils.sendSystemMessage("§cLook at a block to add it.")
      return
    }

    val level = minecraft.level ?: return
    val pos = (hit as BlockHitResult).blockPos
    val state = level.getBlockState(pos)
    val registryName = BuiltInRegistries.BLOCK.getKey(state.block).toString()
    val blockName = state.block.descriptionId

    if (blockList().contains(registryName)) {
      ChatUtils.sendSystemMessage("§eBlock already in Nuker list.")
      return
    }

    blockListSetting = if (blockListSetting.isBlank()) {
      registryName
    } else {
      "$blockListSetting, $registryName"
    }

    warnedEmptyList = false
    ChatUtils.sendSystemMessage("§aAdded §f$blockName §ato Nuker list.")
  }

  private fun clearBlockList() {
    blockListSetting = ""
    ChatUtils.sendSystemMessage("§aCleared Nuker list.")
  }

  /** Apply a block list from another module (e.g. SeaLumieMacro). */
  fun configureBlockList(list: String) {
    blockListSetting = list
    warnedEmptyList = false
  }

  private fun blockList(): List<String> {
    return blockListSetting
      .split(',')
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .mapNotNull { entry ->
        if (entry.contains(':')) {
          entry
        } else {
          Identifier.tryParse(entry)?.toString()
        }
      }
  }

  private fun initState() {
    target = null
    lastMineTick = 0
    tickCounter = 0
    abilityFromChat = false
    chestClickedThisTick = false
    chestPos = null
    minedBlocks.clear()
    clickQueue.clear()
  }

  private fun pruneMinedBlocks() {
    val iterator = minedBlocks.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (tickCounter - entry.value > BLOCK_COOLDOWN_TICKS) {
        iterator.remove()
      }
    }
  }

  private fun markMined(pos: BlockPos) {
    minedBlocks[posKey(pos)] = tickCounter
  }

  private fun markSpread(center: BlockPos) {
    for (dx in -1..1) {
      for (dy in -1..1) {
        for (dz in -1..1) {
          minedBlocks[posKey(center.offset(dx, dy, dz))] = tickCounter
        }
      }
    }
  }

  private fun isMineable(state: BlockState): Boolean {
    return !state.isAir && state.block != Blocks.BEDROCK && state.block != Blocks.BARRIER
  }

  private fun posKey(pos: BlockPos): String {
    return "${pos.x},${pos.y},${pos.z}"
  }

  private fun blockCenter(pos: BlockPos) =
    net.minecraft.world.phys.Vec3(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)

  private fun distance(from: net.minecraft.world.phys.Vec3, to: net.minecraft.world.phys.Vec3): Double {
    return hypot(from.x - to.x, from.y - to.y).let { dxz ->
      hypot(dxz, from.z - to.z)
    }
  }
}
