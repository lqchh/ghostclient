package org.cobalt.invisibug

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.atan2
import kotlin.math.sqrt
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.PacketEvent
import org.cobalt.event.impl.TickEvent
import org.cobalt.module.ModuleCategory
import org.cobalt.module.impl.misc.Rotations
import org.cobalt.module.type.Script
import org.cobalt.ui.component.setting.impl.SliderSetting
import org.cobalt.ui.component.setting.impl.TextSetting
import org.cobalt.util.ChatUtils
import org.cobalt.util.InventoryUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.helper.Clock
import org.cobalt.util.rotation.Rotation

/**
 * Etherwarp route for hunting Invisibugs in Galatea.
 *
 * The route uses the client's normal rotation module for every look action. Every
 * few waypoints it briefly settles on a small offset before correcting to the exact
 * block, but it never sends the Etherwarp click until that correction is complete.
 */
@Suppress("TooManyFunctions")
object InvisibugMacro : Script(
  name = "Invisibug Macro",
  category = ModuleCategory.FARMING,
) {

  @Volatile
  var isRunning: Boolean = false
    private set

  @Volatile
  var invisibugsCaught: Int = 0
    private set

  @Volatile
  var stateLabel: String = "Idle"
    private set

  /** Item-name substring used to select the Etherwarp weapon from the hotbar. */
  var etherwarpItemName by TextSetting(
    name = "Etherwarp Item",
    description = "Hotbar item used for route teleports. Usually Aspect of the Void.",
    defaultValue = "Aspect of the Void",
    placeholder = "Aspect of the Void",
  )

  /** Item-name substring used to select the hunting lasso from the hotbar. */
  var lassoItemName by TextSetting(
    name = "Lasso Item",
    description = "Hotbar item used to catch detected Invisibugs.",
    defaultValue = "Lasso",
    placeholder = "Lasso",
  )

  private val lassoRange by SliderSetting(
    name = "Lasso Range",
    description = "Ignore crit particles farther than this many blocks away.",
    defaultValue = 32,
    min = 8,
    max = 64,
  )

  private enum class MacroState {
    IDLE,
    WARPING_TO_GALATEA,
    LOBBY_SWAPPING,
    ROUTE_TARGETING,
    ROUTE_JITTER,
    ROUTE_ROTATING,
    ROUTE_SETTLING,
    ETHERWARP_CROUCHING,
    AWAITING_ETHERWARP,
    LASSO_ROTATING,
    LASSO_SETTLING,
    AWAITING_CAPTURE,
  }

  @Volatile
  private var macroState = MacroState.IDLE

  private data class ParticleSighting(
    val position: Vec3,
    val receivedAtMs: Long,
  )

  /** Packets arrive from Netty; the client-tick state machine consumes these safely. */
  private val sightings = ConcurrentLinkedQueue<ParticleSighting>()
  private val warpClock = Clock()

  private var routeIndex = 0
  private var targetRotation: Rotation? = null
  private var settleTicks = 0
  private var targetingTicks = 0
  private var rotatingTicks = 0
  private var crouchTicks = 0
  private var etherwarpWaitTicks = 0
  private var positionBeforeEtherwarp = Vec3.ZERO
  private var lassoTarget: Vec3? = null
  private var captureWaitTicks = 0
  @Volatile private var captureConfirmed = false
  private var lastHandledSighting: Vec3? = null
  private var lastHandledAtMs = 0L

  override fun onEnable() {
    // Scripts are non-toggleable in Cobalt. Starting an already running script is
    // therefore its stop action, matching the other built-in macros.
    if (isRunning) {
      onDisable()
      return
    }

    EventBus.register(this)
    isRunning = true
    invisibugsCaught = 0
    resetRouteState()
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.LIGHT_PURPLE}Invisibug Macro ${ChatFormatting.GREEN}started",
    )
    warpToGalatea()
  }

  override fun onDisable() {
    isRunning = false
    EventBus.unregister(this)
    releaseInputs()
    Rotations.stop()
    sightings.clear()
    warpClock.reset()
    resetRouteState()
    macroState = MacroState.IDLE
    stateLabel = "Idle"
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.LIGHT_PURPLE}Invisibug Macro ${ChatFormatting.RED}stopped",
    )
  }

  @SubscribeEvent
  fun onTick(@Suppress("UNUSED_PARAMETER") event: TickEvent.Start) {
    if (!isRunning || minecraft.player == null || minecraft.level == null) return

    // A visible Crit particle always takes priority over a route look/rotation. We
    // deliberately do not interrupt after an Etherwarp click has been sent, because
    // the next position must be known before another item is used.
    if (canPauseRouteForLasso()) {
      takeNearestSighting()?.let(::beginLasso)
    }

    when (macroState) {
      MacroState.IDLE -> Unit
      MacroState.WARPING_TO_GALATEA -> tickGalateaWarp()
      MacroState.LOBBY_SWAPPING -> tickLobbySwap()
      MacroState.ROUTE_TARGETING -> tickRouteTargeting()
      MacroState.ROUTE_JITTER -> tickRouteJitter()
      MacroState.ROUTE_ROTATING -> tickRouteRotation()
      MacroState.ROUTE_SETTLING -> tickRouteSettle()
      MacroState.ETHERWARP_CROUCHING -> tickEtherwarpCrouch()
      MacroState.AWAITING_ETHERWARP -> tickAwaitingEtherwarp()
      MacroState.LASSO_ROTATING -> tickLassoRotation()
      MacroState.LASSO_SETTLING -> tickLassoSettle()
      MacroState.AWAITING_CAPTURE -> tickAwaitingCapture()
    }
  }

  /** Observe the raw packet rather than rendered particles, which preserves location. */
  @SubscribeEvent
  fun onPacketReceive(event: PacketEvent.Receive) {
    when (val packet = event.packet) {
      is ClientboundLevelParticlesPacket -> {
        if (!isRunning || packet.particle.type != ParticleTypes.CRIT) return
        if (sightings.size < MAX_QUEUED_SIGHTINGS) {
          sightings.offer(
            ParticleSighting(
              position = Vec3(packet.x, packet.y, packet.z),
              receivedAtMs = System.currentTimeMillis(),
            ),
          )
        }
      }

      is ClientboundSystemChatPacket -> handleChatMessage(packet.content.string)
      is ClientboundDisguisedChatPacket -> handleChatMessage(packet.message.string)
    }
  }

  private fun handleChatMessage(message: String) {
    if (isRunning && macroState == MacroState.AWAITING_CAPTURE &&
      message.contains(CAPTURE_MESSAGE_FRAGMENT, ignoreCase = true)
    ) {
      captureConfirmed = true
    }
  }

  private fun warpToGalatea() {
    releaseInputs()
    Rotations.stop()
    macroState = MacroState.WARPING_TO_GALATEA
    stateLabel = "Warping to Galatea"
    ChatUtils.sendCommand("warp galatea")
    warpClock.schedule(GALATEA_WARP_SETTLE_MS)
  }

  private fun tickGalateaWarp() {
    if (!warpClock.passed()) return

    warpClock.reset()
    routeIndex = 0
    startNextWaypoint()
  }

  /** `/is` gives the next route cycle (and mana failures) a fresh Galatea lobby. */
  private fun startLobbySwap(reason: String) {
    releaseInputs()
    Rotations.stop()
    sightings.clear()
    macroState = MacroState.LOBBY_SWAPPING
    stateLabel = "Lobby swapping — $reason"
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.YELLOW}Invisibug Macro: $reason. Running /is → 5s → /warp galatea.",
      MessageType.DEBUG,
    )
    ChatUtils.sendCommand("is")
    warpClock.schedule(LOBBY_SWAP_WAIT_MS)
  }

  private fun tickLobbySwap() {
    if (!warpClock.passed()) return

    warpClock.reset()
    warpToGalatea()
  }

  private fun startNextWaypoint() {
    if (routeIndex >= ROUTE.size) {
      startLobbySwap("route complete")
      return
    }

    val waypoint = ROUTE[routeIndex]
    stateLabel = "Route ${routeIndex + 1}/${ROUTE.size} → ${waypoint.x}, ${waypoint.y}, ${waypoint.z}"
    targetingTicks = 0
    beginValidatedWaypointRotation()
  }

  /**
   * Select an aim point only when the client's own collision ray reaches the exact
   * route block. This prevents a click on a nearby wall, tree, or adjacent block.
   */
  private fun beginValidatedWaypointRotation() {
    val waypoint = ROUTE.getOrNull(routeIndex) ?: return
    val rotation = findValidatedRotation(waypoint)
    if (rotation == null) {
      macroState = MacroState.ROUTE_TARGETING
      stateLabel = "Waiting for clear target at ${waypoint.x}, ${waypoint.y}, ${waypoint.z}"
      return
    }

    targetRotation = rotation

    // A small, deterministic over-correction occasionally makes turns look less
    // mechanically perfect. The exact target is always completed before clicking.
    if ((routeIndex + 1) % JITTER_INTERVAL == 0) {
      val target = targetRotation ?: return
      val sign = if ((routeIndex / JITTER_INTERVAL) % 2 == 0) 1f else -1f
      macroState = MacroState.ROUTE_JITTER
      Rotations.start(
        Rotation(
          yaw = target.yaw + sign * JITTER_YAW_DEGREES,
          pitch = (target.pitch - sign * JITTER_PITCH_DEGREES).coerceIn(-90f, 90f),
        ),
      )
    } else {
      macroState = MacroState.ROUTE_ROTATING
      rotatingTicks = 0
      Rotations.start(
        target = targetRotation ?: return,
        completionTolerance = ETHERWARP_ROTATION_TOLERANCE,
      )
    }
  }

  private fun tickRouteTargeting() {
    targetingTicks++
    beginValidatedWaypointRotation()
    if (macroState != MacroState.ROUTE_TARGETING) return

    if (targetingTicks >= TARGETING_TIMEOUT_TICKS) {
      startLobbySwap("could not get a clear ray to the current route block")
    }
  }

  private fun tickRouteJitter() {
    if (Rotations.running) return

    val target = targetRotation ?: run {
      startNextWaypoint()
      return
    }
    macroState = MacroState.ROUTE_ROTATING
    rotatingTicks = 0
    Rotations.start(target, completionTolerance = ETHERWARP_ROTATION_TOLERANCE)
  }

  private fun tickRouteRotation() {
    // Safety net: if the rotation hasn't completed within the timeout (e.g. an
    // edge-case sensitivity setting makes the eased rotation oscillate around the
    // target), re-validate the aim and retry, or give up on this waypoint.
    rotatingTicks++
    if (rotatingTicks >= ROTATION_TIMEOUT_TICKS) {
      startLobbySwap("rotation did not converge on the route block")
      return
    }

    if (Rotations.running) return

    settleTicks = 0
    macroState = MacroState.ROUTE_SETTLING
  }

  private fun tickRouteSettle() {
    settleTicks++
    if (settleTicks < ROTATION_SETTLE_TICKS) return

    val waypoint = ROUTE.getOrNull(routeIndex) ?: return
    if (!isCrosshairOn(waypoint)) {
      // A mouse-sensitivity step can occasionally land just outside a far-away
      // block. Re-selecting against the actual raycast finds a valid in-block point
      // before the macro is allowed to use the AOTV.
      targetingTicks = 0
      beginValidatedWaypointRotation()
      return
    }

    if (!ensureHeld(etherwarpItemName, "Aspect of the Void")) return

    // The sneak input must be established on a client tick before the use action.
    // Sending both in the same tick can make the server process the AOTV use before
    // it knows that the player is crouching, which turns the Etherwarp into a normal
    // teleport or prevents it entirely.
    crouchTicks = 0
    KeybindUtils.setKeyState(minecraft.options.keyShift, true)
    macroState = MacroState.ETHERWARP_CROUCHING
  }

  private fun tickEtherwarpCrouch() {
    crouchTicks++
    if (crouchTicks < CROUCH_BEFORE_ETHERWARP_TICKS) return

    val player = minecraft.player ?: return
    positionBeforeEtherwarp = player.position()
    etherwarpWaitTicks = 0
    KeybindUtils.setKeyState(minecraft.options.keyShift, true)
    KeybindUtils.rightClick()
    macroState = MacroState.AWAITING_ETHERWARP
  }

  private fun tickAwaitingEtherwarp() {
    val player = minecraft.player ?: return
    etherwarpWaitTicks++

    // The crouch is only needed while issuing the click, not while waiting on the
    // server response. Releasing it promptly prevents accidental sneak movement.
    if (etherwarpWaitTicks >= CROUCH_AFTER_ETHERWARP_TICKS) {
      KeybindUtils.setKeyState(minecraft.options.keyShift, false)
    }

    if (player.position().distanceToSqr(positionBeforeEtherwarp) >= ETHERWARP_MOVE_SQ) {
      KeybindUtils.setKeyState(minecraft.options.keyShift, false)
      routeIndex++
      startNextWaypoint()
      return
    }

    if (etherwarpWaitTicks >= ETHERWARP_TIMEOUT_TICKS) {
      KeybindUtils.setKeyState(minecraft.options.keyShift, false)
      startLobbySwap("Etherwarp did not move; assuming insufficient mana")
    }
  }

  private fun beginLasso(sighting: ParticleSighting) {
    releaseInputs()
    lassoTarget = sighting.position
    captureConfirmed = false
    targetRotation = lookAt(minecraft.player!!.eyePosition, sighting.position)
    macroState = MacroState.LASSO_ROTATING
    stateLabel = "Aiming lasso at Invisibug"
    Rotations.start(targetRotation ?: return)
  }

  private fun tickLassoRotation() {
    if (Rotations.running) return

    settleTicks = 0
    macroState = MacroState.LASSO_SETTLING
  }

  private fun tickLassoSettle() {
    settleTicks++
    if (settleTicks < ROTATION_SETTLE_TICKS) return

    if (!ensureHeld(lassoItemName, "Lasso")) return
    KeybindUtils.rightClick()
    captureWaitTicks = 0
    macroState = MacroState.AWAITING_CAPTURE
    stateLabel = "Waiting for Invisibug capture"
  }

  private fun tickAwaitingCapture() {
    captureWaitTicks++
    if (captureConfirmed) {
      invisibugsCaught++
      markSightingHandled()
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.GREEN}Invisibug caught! ${ChatFormatting.AQUA}Total: $invisibugsCaught",
      )
      resumeRoute()
      return
    }

    // Lasso captures are immediate. If the server did not send the confirmation,
    // do not spam the use key; continue the route and let a later particle update
    // identify the bug again on the next pass.
    if (captureWaitTicks >= CAPTURE_CONFIRM_TIMEOUT_TICKS) {
      markSightingHandled()
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}No Invisibug capture confirmation; resuming route.",
        MessageType.DEBUG,
      )
      resumeRoute()
    }
  }

  private fun resumeRoute() {
    captureConfirmed = false
    lassoTarget = null
    Rotations.stop()
    startNextWaypoint()
  }

  private fun canPauseRouteForLasso(): Boolean =
    macroState == MacroState.ROUTE_TARGETING ||
      macroState == MacroState.ROUTE_JITTER ||
      macroState == MacroState.ROUTE_ROTATING ||
      macroState == MacroState.ROUTE_SETTLING

  /**
   * Return the nearest fresh Crit particle in lasso range while keeping unrelated
   * sightings queued. Several consecutive Crit packets can be the same moving bug;
   * the short handled-position cooldown prevents re-lassoing that same bug.
   */
  private fun takeNearestSighting(): ParticleSighting? {
    val player = minecraft.player ?: return null
    val now = System.currentTimeMillis()
    val maxDistanceSq = lassoRange.toDouble() * lassoRange.toDouble()
    val retained = ArrayList<ParticleSighting>()
    var nearest: ParticleSighting? = null
    var nearestDistanceSq = Double.MAX_VALUE

    while (true) {
      val sighting = sightings.poll() ?: break
      if (now - sighting.receivedAtMs > SIGHTING_TTL_MS || recentlyHandled(sighting, now)) {
        continue
      }

      val distanceSq = player.position().distanceToSqr(sighting.position)
      if (distanceSq > maxDistanceSq) {
        continue
      }

      if (distanceSq < nearestDistanceSq) {
        nearest?.let(retained::add)
        nearest = sighting
        nearestDistanceSq = distanceSq
      } else {
        retained.add(sighting)
      }
    }

    retained.forEach(sightings::offer)
    return nearest
  }

  private fun recentlyHandled(sighting: ParticleSighting, now: Long): Boolean {
    val last = lastHandledSighting ?: return false
    return now - lastHandledAtMs < HANDLED_SIGHTING_COOLDOWN_MS &&
      sighting.position.distanceToSqr(last) <= HANDLED_SIGHTING_RADIUS_SQ
  }

  private fun markSightingHandled() {
    lastHandledSighting = lassoTarget
    lastHandledAtMs = System.currentTimeMillis()
  }

  private fun ensureHeld(itemName: String, fallbackName: String): Boolean {
    if (InventoryUtils.holdItem(itemName)) return true

    // A blank configured value should not make the hotbar search match everything.
    if (itemName.isNotBlank() && itemName != fallbackName && InventoryUtils.holdItem(fallbackName)) {
      return true
    }

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.RED}Invisibug Macro stopped: '$itemName' was not found in the hotbar.",
    )
    onDisable()
    return false
  }

  private fun releaseInputs() {
    KeybindUtils.setKeyState(minecraft.options.keyShift, false)
    KeybindUtils.setKeyState(minecraft.options.keyUse, false)
    KeybindUtils.stopMovement()
  }

  private fun resetRouteState() {
    routeIndex = 0
    targetRotation = null
    settleTicks = 0
    targetingTicks = 0
    rotatingTicks = 0
    crouchTicks = 0
    etherwarpWaitTicks = 0
    positionBeforeEtherwarp = Vec3.ZERO
    lassoTarget = null
    captureWaitTicks = 0
    captureConfirmed = false
    lastHandledSighting = null
    lastHandledAtMs = 0L
  }

  private fun lookAt(from: Vec3, to: Vec3): Rotation {
    val dx = to.x - from.x
    val dy = to.y - from.y
    val dz = to.z - from.z
    val horizontalDistance = sqrt(dx * dx + dz * dz)
    return Rotation(
      yaw = Math.toDegrees(atan2(-dx, dz)).toFloat(),
      pitch = Math.toDegrees(-atan2(dy, horizontalDistance)).toFloat(),
    )
  }

  private fun blockCenter(pos: BlockPos): Vec3 =
    Vec3(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)

  /**
   * Find a mouse-sensitivity-valid rotation whose collision ray hits [waypoint].
   * The centre is preferred, then points spread through the block's interior. This
   * handles partial obstructions without ever accepting a neighbouring block.
   */
  private fun findValidatedRotation(waypoint: BlockPos): Rotation? {
    val player = minecraft.player ?: return null
    val eye = player.eyePosition

    return waypointAimPoints(waypoint)
      .asSequence()
      .map { aimPoint -> lookAt(eye, aimPoint).normalize(PlayerUtils.rotation) }
      .firstOrNull { rotation -> raycastBlock(eye, rotation) == waypoint }
  }

  private fun isCrosshairOn(waypoint: BlockPos): Boolean {
    val player = minecraft.player ?: return false
    val hit = player.pick(ETHERWARP_RAYCAST_DISTANCE, 1.0f, false) as? BlockHitResult
    return hit?.blockPos == waypoint
  }

  private fun raycastBlock(from: Vec3, rotation: Rotation): BlockPos? {
    val player = minecraft.player ?: return null
    val level = minecraft.level ?: return null
    val direction = Vec3.directionFromRotation(rotation.pitch, rotation.yaw)
    val hit = level.clip(
      ClipContext(
        from,
        from.add(direction.scale(ETHERWARP_RAYCAST_DISTANCE)),
        ClipContext.Block.OUTLINE,
        ClipContext.Fluid.NONE,
        player,
      ),
    ) as? BlockHitResult
    return hit?.blockPos
  }

  private fun waypointAimPoints(waypoint: BlockPos): List<Vec3> {
    val originX = waypoint.x.toDouble()
    val originY = waypoint.y.toDouble()
    val originZ = waypoint.z.toDouble()
    val fractions = listOf(0.2, 0.5, 0.8)
    val points = ArrayList<Vec3>(27)
    points.add(blockCenter(waypoint))

    for (x in fractions) {
      for (y in fractions) {
        for (z in fractions) {
          if (x == 0.5 && y == 0.5 && z == 0.5) continue
          points.add(Vec3(originX + x, originY + y, originZ + z))
        }
      }
    }
    return points
  }

  private val ROUTE = listOf(
    BlockPos(-546, 122, -17),
    BlockPos(-561, 122, 13),
    BlockPos(-563, 122, 17),
    BlockPos(-565, 113, 25),
    BlockPos(-557, 113, 35),
    BlockPos(-543, 113, 42),
    BlockPos(-544, 113, 49),
    BlockPos(-553, 112, 66),
    BlockPos(-570, 113, 76),
    BlockPos(-573, 114, 84),
    BlockPos(-590, 115, 81),
    BlockPos(-609, 116, 89),
    BlockPos(-619, 116, 94),
    BlockPos(-617, 117, 63),
    BlockPos(-617, 110, 69),
    BlockPos(-623, 114, 92),
    BlockPos(-630, 108, 94),
    BlockPos(-644, 114, 87),
    BlockPos(-655, 115, 94),
    BlockPos(-689, 130, 89),
    BlockPos(-686, 134, 84),
    BlockPos(-690, 135, 66),
    BlockPos(-711, 125, 77),
    BlockPos(-711, 126, 67),
    BlockPos(-725, 98, 80),
    BlockPos(-725, 97, 50),
    BlockPos(-726, 96, 26),
    BlockPos(-729, 120, 24),
    BlockPos(-740, 122, 26),
    BlockPos(-749, 120, 9),
    BlockPos(-757, 122, 5),
    BlockPos(-750, 122, -1),
    BlockPos(-750, 120, -7),
    BlockPos(-738, 120, -7),
    BlockPos(-760, 121, -20),
    BlockPos(-744, 119, -39),
    BlockPos(-739, 116, -44),
    // Split the former 57-block hop to (-682, 118, -44) — right at the AOTV Etherwarp
    // cap (57) and over it from eye height — into two ~29-block jumps via an
    // intermediate block near the midpoint.
    BlockPos(-710, 117, -44),
    BlockPos(-682, 118, -44),
    BlockPos(-670, 122, -46),
    BlockPos(-643, 116, -38),
    BlockPos(-634, 117, -30),
    BlockPos(-634, 123, -10),
  )

  private const val GALATEA_WARP_SETTLE_MS = 2_000L
  private const val LOBBY_SWAP_WAIT_MS = 5_000L
  private const val ROTATION_SETTLE_TICKS = 2
  /**
   * Completion tolerance for the pre-Etherwarp aim rotation.
   *
   * This MUST be larger than the largest possible mouse-sensitivity GCD step, which is
   * `(sensitivity·0.6+0.2)³·8·0.15` — at 100% sensitivity that's ≈0.61°. With the old
   * value of 0.3°, the eased rotation could never land within tolerance at high
   * sensitivities, so `Rotations.running` never flipped false and the macro stalled
   * in ROUTE_ROTATING forever (no click, no teleport). 1.5° is comfortably above the
   * max step while still tight enough that the crosshair lands inside the target block.
   */
  private const val ETHERWARP_ROTATION_TOLERANCE = 1.5f
  private const val ETHERWARP_RAYCAST_DISTANCE = 64.0
  private const val TARGETING_TIMEOUT_TICKS = 100
  private const val ROTATION_TIMEOUT_TICKS = 60
  private const val CROUCH_BEFORE_ETHERWARP_TICKS = 2
  private const val CROUCH_AFTER_ETHERWARP_TICKS = 3
  private const val ETHERWARP_TIMEOUT_TICKS = 12
  private const val ETHERWARP_MOVE_SQ = 4.0
  private const val CAPTURE_CONFIRM_TIMEOUT_TICKS = 30
  private const val SIGHTING_TTL_MS = 2_000L
  private const val HANDLED_SIGHTING_COOLDOWN_MS = 4_000L
  private const val HANDLED_SIGHTING_RADIUS_SQ = 9.0
  private const val MAX_QUEUED_SIGHTINGS = 128
  private const val JITTER_INTERVAL = 5
  private const val JITTER_YAW_DEGREES = 1.4f
  private const val JITTER_PITCH_DEGREES = 0.8f
  private const val CAPTURE_MESSAGE_FRAGMENT = "caught yourself an invisibug"
}
