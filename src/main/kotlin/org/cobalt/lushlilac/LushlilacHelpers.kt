package org.cobalt.lushlilac

import kotlin.math.atan2
import kotlin.math.sqrt
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.util.ChatUtils
import org.cobalt.util.MessageType
import org.cobalt.util.rotation.Rotation

/**
 * Pure helper functions for [LushlilacMacro], extracted into a top-level file so
 * the macro object itself stays under detekt's `TooManyFunctions` limit (≤11).
 *
 * All functions here are stateless and do not touch [LushlilacMacro]'s mutable
 * state — they take explicit arguments and return values.
 */
internal object LushlilacHelpers {

  /**
   * Find the nearest block adjacent to [bush] that the player can stand on.
   * Falls back to [bush] itself if no adjacent standable block is found.
   */
  fun findAdjacentStandPos(bush: BlockPos): BlockPos {
    val level = minecraft.level ?: return bush
    val player = minecraft.player ?: return bush
    val playerPos = player.blockPosition()

    return adjacentCandidates(bush)
      .filter { pos -> isStandable(level, pos) }
      .minByOrNull { it.distManhattan(playerPos) }
      ?: bush
  }

  /** Compute a Rotation that makes the player at [from] look at [to]. */
  fun lookAt(from: Vec3, to: Vec3): Rotation {
    val dx = to.x - from.x
    val dy = to.y - from.y
    val dz = to.z - from.z
    val distXz = sqrt(dx * dx + dz * dz)
    val yaw = Math.toDegrees(atan2(-dx, dz)).toFloat()
    val pitch = Math.toDegrees(-atan2(dy, distXz)).toFloat()
    return Rotation(yaw, pitch)
  }

  /**
   * Cheap stable state-id for change detection. [BlockState.hashCode] combines
   * the block's identity with all property values, so any visual/state change
   * produces a different id.
   */
  fun stateId(state: BlockState): Int = state.hashCode()

  /**
   * The block the player's crosshair is currently pointing at, or null if the
   * player isn't looking at a block (e.g. looking at the sky or an entity).
   */
  fun crosshairTarget(): BlockPos? {
    val hitResult = minecraft.hitResult ?: return null
    if (hitResult.type != HitResult.Type.BLOCK) return null
    if (hitResult !is BlockHitResult) return null
    return hitResult.blockPos
  }

  /**
   * Log details about [pos]'s block state to chat — used by the macro's debug
   * mode to help identify what block the lushlilac bush actually is.
   */
  fun debugLogBlock(pos: BlockPos) {
    val level = minecraft.level ?: return
    val state = level.getBlockState(pos)
    val block = state.block
    val descriptionId = block.descriptionId
    val className = block.javaClass.simpleName
    val properties = state.properties
      .joinToString(", ") { "${it.name}=${state.getValue(it)}" }
      .ifEmpty { "(none)" }

    ChatUtils.sendSystemMessage(
      "§b[Debug] §7Block at §f$pos§7:" +
        " §fdescriptionId=$descriptionId§7, class=§f$className§7, props=§f$properties",
      MessageType.DEFAULT,
    )
  }

  // ─── Private helpers ─────────────────────────────────────────────────────────

  private fun adjacentCandidates(bush: BlockPos): List<BlockPos> = listOf(
    BlockPos(bush.x + 1, bush.y, bush.z),
    BlockPos(bush.x - 1, bush.y, bush.z),
    BlockPos(bush.x, bush.y, bush.z + 1),
    BlockPos(bush.x, bush.y, bush.z - 1),
    BlockPos(bush.x + 1, bush.y, bush.z + 1),
    BlockPos(bush.x + 1, bush.y, bush.z - 1),
    BlockPos(bush.x - 1, bush.y, bush.z + 1),
    BlockPos(bush.x - 1, bush.y, bush.z - 1),
  )

  private fun isStandable(level: ClientLevel, pos: BlockPos): Boolean {
    val feet = level.getBlockState(pos)
    val head = level.getBlockState(pos.above())
    val ground = level.getBlockState(pos.below())
    return feet.isAir && head.isAir && !ground.isAir && ground.fluidState.isEmpty
  }
}

