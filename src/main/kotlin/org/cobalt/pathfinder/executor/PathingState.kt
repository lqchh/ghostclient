package org.cobalt.pathfinder.executor

import kotlin.math.abs
import kotlin.math.sign
import kotlin.random.Random
import net.minecraft.client.KeyMapping
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.goal.GoalEntity
import org.cobalt.pathfinder.movement.MovementHelper
import org.cobalt.module.impl.misc.Rotations
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.RotationUtils
import org.cobalt.util.rotation.Rotation

/**
 * The active driving state: the player is following a precomputed path.
 *
 * Per-tick flow:
 *   1. Snapshot the player's current eye position.
 *   2. Recompute the spline progress (nearest arc-length on the spline to the player),
 *      clamped to prevent target-jump-induced spin-outs.
 *   3. Sample the spline at `progress + lookahead` to get a target position.
 *   4. Compute the desired rotation (yaw, pitch) to face the target, with optional
 *      yaw micro-jitter for humanisation.
 *   5. Hand the rotation to the [Rotations] module, which smoothly eases the player's
 *      actual yaw/pitch toward the target (and locks the mouse so vanilla input doesn't
 *      fight us). For CLIMB / FALL / SWIM segments, locking mode is used to pin the
 *      rotation precisely (no easing lag).
 *   6. Pick WASD keys based on the player's current yaw vs the target yaw.
 *   7. Add jump/shift/sprint keys based on the current segment's [MovementType].
 *   8. Hold the keys.
 *
 * Stuck detection: if the player hasn't moved >threshold blocks in N consecutive
 * ticks, transition to [StuckState] which triggers a re-path. The threshold is
 * relaxed for SWIM segments (current-fighting can be legitimately slow).
 *
 * Imprecise arrival: when advancing along the spline, we don't require the player to
 * hit each node exactly — we just track progress by nearest spline point. This means
 * the path looks like a smooth curve, not a sequence of hard 90° turns.
 *
 * ── SWIM spin-out prevention ────────────────────────────────────────────────────
 *
 * The biggest issue with the old SWIM handling was spin-out during drift correction
 * while diving:
 *
 *   1. Player drifts off the spline (current, input lag, sharp spline curvature).
 *   2. Easing rotation lags behind the target. During the ease, swim thrust (along
 *      the look direction) pushes the player further off-course.
 *   3. By the time rotation catches up, the player has crossed the spline and the
 *      target flips → oscillation → spin-out.
 *
 * The fix (in the SWIM early-return branch below) has four parts:
 *
 *   a. **Locking rotation** (no easing). The look direction matches the target every
 *      tick. No lag = no thrust-direction drift.
 *
 *   b. **Rate-limited target**. The target rotation is clamped to ±N° per tick from
 *      the current rotation. This prevents the target from snapping (which would
 *      cause thrust-direction snap → mini spin-out) while still allowing fast
 *      correction. The rate is generous (30°/tick yaw, 20°/tick pitch) — only
 *      kicks in during extreme target jumps.
 *
 *   c. **Always sprint + forward**. Swim thrust is along the look direction, so
 *      holding W + sprint is correct in ALL cases (the rotation drives the direction).
 *      This ensures continuous thrust even during sharp corrections. The old code
 *      disabled sprint at yawDelta > 30° and WASD at > 60°, leaving the player
 *      dead in the water during corrections — directly causing drift to compound.
 *
 *   d. **3D speed lookahead**. Diving speed is mostly vertical, so the old
 *      horizontal-speed lookahead was ~0 during pure dives — leaving only the base
 *      2-block lookahead, which wasn't enough reaction time. Using 3D speed gives
 *      ~4 blocks of lookahead during a sprint-swim-down dive.
 *
 *   e. **Progress clamping**. The spline nearest-point search can jump when the
 *      player drifts (the nearest sample shifts unexpectedly on a curving spline),
 *      which causes the lookahead target to jump and triggers rotation snap.
 *      Clamping the progress delta to ±N blocks/tick prevents this.
 */
class PathingState : ExecutorState {

  /** Ticks since the player moved >threshold blocks. Reset on significant movement. */
  private var stuckTicks = 0

  /** Last player position, for stuck detection. */
  private var lastPos: Vec3? = null

  /** Tick counter for re-pathing on dynamic goals. */
  private var dynamicGoalTickCounter = 0

  /** Consecutive SWIM ticks spent materially away from the current route. */
  private var swimOffPathTicks = 0

  /** Last actual swim yaw and turn direction, used to detect true left/right spazzing. */
  private var lastSwimYaw: Float? = null
  private var lastSwimYawDirection = 0
  private var swimYawReversalTicks = 0

  /**
   * The [MovementType] from the previous tick. Used to detect segment transitions
   * (e.g. WALK → CLIMB) so we can snapshot the [climbLockRotation] once at entry.
   */
  private var prevSegmentType: MovementType? = null

  /**
   * Locked rotation for CLIMB segments. Snapshotted once when the player enters a
   * CLIMB segment (from their current yaw + a fixed pitch based on climb direction).
   * Re-used every tick until the segment ends. This prevents the "spinning" bug
   * where the rotation module's auto-stop releases the mouse and the player's yaw drifts.
   */
  private var climbLockRotation: Rotation? = null

  override fun enter() {
    // Initialise stuck tracking.
    lastPos = minecraft.player?.position()
    stuckTicks = 0
    dynamicGoalTickCounter = 0
    swimOffPathTicks = 0
    lastSwimYaw = null
    lastSwimYawDirection = 0
    swimYawReversalTicks = 0
  }

  @Suppress("CognitiveComplexMethod", "LongMethod", "ReturnCount")
  override fun onTick() {
    val path = PathExecutor.path
    val config = PathExecutor.config
    val player = minecraft.player
    if (path == null || config == null || player == null) {
      PathExecutor.stop()
      return
    }

    // ── Pause on GUI open ───────────────────────────────────────────────────────
    if (minecraft.gui.screen() != null) {
      PathExecutor.changeState(PausedState())
      return
    }

    // ── Dynamic goal re-path ────────────────────────────────────────────────────
    if (config.goal is GoalEntity) {
      dynamicGoalTickCounter++
      if (dynamicGoalTickCounter >= DYNAMIC_REPATH_INTERVAL_TICKS) {
        dynamicGoalTickCounter = 0
        if (config.goal.hasMoved()) {
          ChatUtils.sendSystemMessage("§eTarget moved — re-pathing.", MessageType.DEBUG)
          PathExecutor.changeState(CalculatingState())
          return
        }
      }
    }

    val playerPos = player.position()
    // Use the player's actual eye height, but raise it slightly so the look direction
    // is angled UP rather than down. Vanilla eye height is ~1.62 for a standing player;
    // adding +0.4 gives ~2.02, which makes the pathfinder look at the horizon or slightly
    // above instead of staring at the ground ~3 blocks ahead.
    //
    // NOTE: This is the INITIAL value — for SWIM segments, we recompute eyePos in the
    // SWIM branch below using the natural eye height without the offset, so the swim
    // pitch correctly tracks the spline target's vertical position.
    val eyeHeight = player.eyeHeight + LOOK_HEIGHT_OFFSET
    val eyePos = Vec3(playerPos.x, playerPos.y + eyeHeight, playerPos.z)

    // ── Track spline progress (with clamping to prevent target jumps) ──────────
    val startHint = PathExecutor.pathLastIndex
    val rawProgress = path.spline.nearestArcLengthTo(playerPos, startHint)
    // Clamp the progress delta to prevent the nearest-point search from jumping
    // when the player drifts off the spline. A jump in progress causes the lookahead
    // target to jump, which causes the rotation to snap, which causes spin-out.
    // We allow forward progress up to MAX_PROGRESS_DELTA and backward progress up to
    // half that (backward movement is usually legitimate drift, not a teleport).
    //
    // ── Dive-aware clamp ──────────────────────────────────────────────────────
    // During a dive the player moves much faster (sprint-swim-down + gravity assist
    // can exceed 1 block/tick). The default 2.0-block clamp is too tight — the
    // progress lags behind the player's actual position, the lookahead target ends
    // up BEHIND the player, the rotation flips, and the player swims the wrong way.
    // We detect dives by sampling the path ahead and checking if it drops sharply,
    // then use a larger delta to keep the progress in sync with the player.
    val prevProgress = PathExecutor.pathProgress
    val diveProbePrev1 = path.spline.sampleAt(prevProgress)
    val diveProbePrev2 = path.spline.sampleAt(prevProgress + DIVE_PROBE_DISTANCE)
    val isDiveSegment = (diveProbePrev1.y - diveProbePrev2.y) > DIVE_DETECTION_THRESHOLD
    val maxProgressDelta = if (isDiveSegment) MAX_PROGRESS_DELTA_DIVE else MAX_PROGRESS_DELTA
    val progress = when {
      // ── Correction override ───────────────────────────────────────────────
      // If the raw progress jumped by more than PROGRESS_JUMP_THRESHOLD, the
      // hint was wrong (player was outside the search window — e.g. they moved
      // fast during path calculation, or drifted off the spline) and the
      // nearest-point search just corrected to the true position. In this case
      // we MUST NOT clamp — clamping would keep the progress at the old (wrong)
      // value, the lookahead target would stay behind the player, and the
      // player would turn around and swim the wrong way. This is the fix for
      // the "more than 10 blocks away → turns and goes the other way" bug.
      abs(rawProgress - prevProgress) > PROGRESS_JUMP_THRESHOLD -> rawProgress
      rawProgress > prevProgress + maxProgressDelta -> prevProgress + maxProgressDelta
      rawProgress < prevProgress - maxProgressDelta * 0.5 -> prevProgress - maxProgressDelta * 0.5
      else -> rawProgress
    }
    PathExecutor.pathProgress = progress

    // Update the spline index hint (so next tick's nearest-search starts close by).
    // Update the spline index hint (so next tick's nearest-search starts close by).
    val sampledPoints = path.spline.sampledPoints
    if (sampledPoints.isNotEmpty()) {
      var idx = startHint.coerceIn(0, sampledPoints.size - 1)
      // Walk forward to find the current nearest index.
      while (idx + 1 < sampledPoints.size && sampledPoints[idx + 1].distanceToSqr(playerPos) <
        sampledPoints[idx].distanceToSqr(playerPos)) {
        idx++
      }
      // Walk backward too. The forward-only walk was a bug: during a fast dive the
      // player can overshoot a curving spline, ending up nearer to an earlier sample
      // than the hint. The forward-only walk couldn't track this, so the hint stayed
      // stuck ahead of the player, the ±30-sample search window stopped containing
      // the true nearest point, and the lookahead target jittered between samples.
      while (idx > 0 && sampledPoints[idx - 1].distanceToSqr(playerPos) <
        sampledPoints[idx].distanceToSqr(playerPos)) {
        idx--
      }
      PathExecutor.pathLastIndex = idx
    }
    // The nearest point is used as a hint on the following tick.

    // ── End-of-path check ───────────────────────────────────────────────────────
    if (path.isNearEnd(progress, tolerance = 0.5)) {
      // Are we actually close enough to the goal node?
      val endDist = playerPos.distanceTo(path.nodeCenter(path.nodes.size - 1))
      if (endDist < 1.5) {
        ChatUtils.sendSystemMessage("§aReached destination.", MessageType.DEFAULT)
        PathExecutor.stop()
        return
      }
    }

    // ── Determine current segment type EARLY (needed for SWIM-aware stuck threshold) ─
    val currentType = path.movementTypeAt(progress)
    val aheadType = path.movementTypeAhead(progress, PRE_JUMP_LOOKAHEAD_BLOCKS)

    // Detect segment transitions: if the type changed since last tick, clear the
    // CLIMB lock rotation so it gets re-snapshotted on the next CLIMB entry.
    val justEnteredNewSegment = currentType != prevSegmentType
    if (justEnteredNewSegment) {
      climbLockRotation = null
    }
    val prevType = prevSegmentType
    prevSegmentType = currentType

    // ── Stuck detection (SWIM-aware) ────────────────────────────────────────────
    // SWIM segments get a relaxed threshold because current-fighting (bubble columns,
    // flowing water) can be legitimately slow. Without this, the executor would
    // trigger wasteful re-paths every time the player swims against a current.
    val verticalSwimDirection = if (currentType == MovementType.SWIM) {
      path.verticalSwimDirectionAt(progress)
    } else {
      0
    }
    val isSwimSegment = currentType == MovementType.SWIM
    val isVerticalSwimSegment = verticalSwimDirection != 0
    if (!isSwimSegment) {
      swimOffPathTicks = 0
      lastSwimYaw = null
      lastSwimYawDirection = 0
      swimYawReversalTicks = 0
    }
    val stuckDistSq = when {
      isVerticalSwimSegment -> VERTICAL_SWIM_STUCK_DISTANCE_THRESHOLD_SQ
      isSwimSegment -> SWIM_STUCK_DISTANCE_THRESHOLD_SQ
      else -> STUCK_DISTANCE_THRESHOLD_SQ
    }
    val stuckThreshold = when {
      isVerticalSwimSegment -> VERTICAL_SWIM_STUCK_TICKS_THRESHOLD
      isSwimSegment -> SWIM_STUCK_TICKS_THRESHOLD
      else -> STUCK_TICKS_THRESHOLD
    }
    val last = lastPos
    if (last != null) {
      val movedSq = last.distanceToSqr(playerPos)
      if (movedSq < stuckDistSq) {
        stuckTicks++
        if (stuckTicks >= stuckThreshold) {
          ChatUtils.sendSystemMessage("§eStuck detected — re-pathing.", MessageType.DEFAULT)
          PathExecutor.changeState(StuckState())
          return
        }
      } else {
        stuckTicks = 0
      }
    }
    lastPos = playerPos

    // A swim can keep moving while being pushed away from the route, so ordinary
    // stuck detection never fires. Only re-path after a clearly horizontal, sustained
    // deviation; vertical swimming and normal corner-cutting must not trigger this.
    if (isSwimSegment) {
      val routePoint = path.spline.sampleAt(progress)
      val horizontalDistanceSq = (playerPos.x - routePoint.x) * (playerPos.x - routePoint.x) +
        (playerPos.z - routePoint.z) * (playerPos.z - routePoint.z)
      if (horizontalDistanceSq <= SWIM_OFF_PATH_DISTANCE_THRESHOLD_SQ) {
        swimOffPathTicks = 0
      } else {
        swimOffPathTicks++
        if (swimOffPathTicks >= SWIM_OFF_PATH_TICKS_THRESHOLD) {
          ChatUtils.sendSystemMessage("§eSwim path drift detected — re-pathing.", MessageType.DEFAULT)
          PathExecutor.changeState(StuckState())
          return
        }
      }
    }

    // ── Compute target position (with lookahead) ────────────────────────────────
    // Adaptive lookahead: use a larger lookahead at high speed so the rotation has
    // time to catch up before the player actually reaches the target. The player's
    // horizontal speed (blocks/tick) determines the lookahead distance.
    val currentRotation = PlayerUtils.rotation

    // ═════════════════════════════════════════════════════════════════════════════
    // ── SWIM: special handling to prevent spin-out during drift correction ──────
    // ═════════════════════════════════════════════════════════════════════════════
    if (currentType == MovementType.SWIM) {
      handleSwimSegment(config, player, playerPos, path, progress, currentRotation, verticalSwimDirection)
      return
    }

    if (currentType == MovementType.CLIMB) {
      // ── CLIMB: lock the rotation to prevent the "spinning" bug ───────────────
      //
      // The old approach called Rotations.stop(), which released the mouse
      // (MouseMode.DEFAULT). The player's mouse input then drifted the camera
      // freely during the climb, and when the CLIMB segment ended the next
      // segment's rotation eased back — looking like a violent spin.
      //
      // The fix: snapshot the player's yaw at segment entry (so no yaw rotation
      // is needed — they were already facing the ladder from the prior WALK
      // segment), pair it with a fixed pitch (slight up for ascending, slight
      // down for descending), and hand it to the Rotations module in LOCKING
      // mode. Locking mode keeps the mouse grabbed and re-applies the target
      // rotation every frame, hard-pinning the camera. No drift, no spin.
      val target = path.spline.sampleAt(progress + config.lookaheadBlocks)
      val dy = target.y - playerPos.y
      if (climbLockRotation == null) {
        val pitch = when {
          dy > 0.1 -> CLIMB_PITCH_ASCEND   // looking slightly up the ladder
          dy < -0.1 -> CLIMB_PITCH_DESCEND // looking slightly down the ladder
          else -> 0f
        }
        climbLockRotation = Rotation(currentRotation.yaw, pitch)
      }
      Rotations.start(climbLockRotation!!, locking = true)

      val keys = mutableListOf<KeyMapping>()
      keys.add(minecraft.options.keyUp)
      // Climbing DOWN: hold shift to descend slowly (don't fall off the ladder).
      if (dy < -0.3) {
        keys.add(minecraft.options.keyShift)
      }
      KeybindUtils.holdThese(*keys.toTypedArray())
      return
    }

    if (currentType == MovementType.FALL) {
      // ── FALL: lock rotation toward the landing zone + air-strafe ─────────────
      //
      // The old approach called Rotations.stop() and just held W. Two problems:
      //   1. stop() released the mouse → camera drifted → "bugs out".
      //   2. Holding only W meant the player couldn't adjust trajectory mid-air
      //      if the landing zone was slightly off-axis.
      //
      // The fix: compute a target rotation that faces the landing zone (spline
      // target, which is ahead + below), clamp the pitch so the player doesn't
      // stare straight down (looks unnatural), and hand it to the Rotations
      // module in LOCKING mode. This keeps the mouse grabbed and the camera
      // tracking the landing throughout the fall. We also press the full WASD
      // set (not just W) so the player can air-strafe toward the landing.
      val target = path.spline.sampleAt(progress + config.lookaheadBlocks)
      var fallRotation = MovementHelper.getRotation(eyePos, target)
      val clampedPitch = fallRotation.pitch.coerceIn(-FALL_MAX_PITCH, FALL_MAX_PITCH)
      fallRotation = Rotation(fallRotation.yaw, clampedPitch)
      Rotations.start(fallRotation, locking = true)

      val keys = mutableListOf<KeyMapping>()
      // Air-strafe: include the full WASD set based on yaw delta. This lets the
      // player adjust trajectory mid-fall if the landing is off-axis.
      val neededFallKeys = MovementHelper.getNeededKeys(currentRotation.yaw, fallRotation.yaw)
      val fallYawDelta = abs(MovementHelper.yawDelta(currentRotation.yaw, fallRotation.yaw))
      if (fallYawDelta < 60f) {
        keys.addAll(neededFallKeys)
      }
      KeybindUtils.holdThese(*keys.toTypedArray())
      return
    }

    // ── General path: WALK / STAIR / ASCEND / DESCEND / PARKOUR / WATER / FLY ───
    val horizSpeed = kotlin.math.sqrt(
      player.deltaMovement.x * player.deltaMovement.x +
        player.deltaMovement.z * player.deltaMovement.z
    )
    val baseLookahead = config.lookaheadBlocks
    val speedLookahead = (horizSpeed * SPEED_LOOKAHEAD_TICKS).coerceAtMost(MAX_SPEED_LOOKAHEAD)
    val effectiveLookahead = (baseLookahead + speedLookahead).coerceIn(1.0, MAX_LOOKAHEAD)
    val target = path.spline.sampleAt(progress + effectiveLookahead)

    var targetRotation: Rotation = MovementHelper.getRotation(eyePos, target)

    // Yaw micro-jitter: ±0.3° of random noise per tick, to look human.
    if (config.yawJitter) {
      val jitter = (Random.nextFloat() - 0.5f) * 0.6f
      targetRotation = Rotation(targetRotation.yaw + jitter, targetRotation.pitch)
    }

    // ── Drive the rotation via the Rotations module ─────────────────────────────
    // If we just exited a CLIMB / FALL / SWIM segment (which used locking=true), we MUST
    // re-issue start() even if the rotation looks arrived — otherwise the locking
    // flag stays true and the module keeps pinning the camera to the old lock target.
    val rotationArrived = RotationUtils.approximatelyEquals(currentRotation, targetRotation, 2f)
    val needResetLock = prevType == MovementType.CLIMB || prevType == MovementType.FALL ||
      prevType == MovementType.SWIM
    if (!rotationArrived || needResetLock) {
      // (Re-)issue the target. If we were locking last tick, this call resets
      // locking=false so the module returns to normal easing behaviour.
      Rotations.start(targetRotation)
    }

    // ── Pick WASD keys ──────────────────────────────────────────────────────────
    val keys = mutableListOf<KeyMapping>()
    val neededKeys = MovementHelper.getNeededKeys(currentRotation.yaw, targetRotation.yaw)

    // Don't press movement keys if we're far off-target rotation-wise — the player
    // would walk in the wrong direction. Wait for rotation to catch up.
    val yawDelta = abs(MovementHelper.yawDelta(currentRotation.yaw, targetRotation.yaw))
    if (yawDelta < 60f) {
      keys.addAll(neededKeys)
    }

    val onGround = player.onGround()
    // Player's horizontal speed — used to detect "stuck against a wall" (pressing
    // forward but not actually moving horizontally).
    val horizSpeedSq = player.deltaMovement.x * player.deltaMovement.x +
      player.deltaMovement.z * player.deltaMovement.z

    // ── Sprint ──────────────────────────────────────────────────────────────────
    val canSprint = currentType != MovementType.FLY &&
      currentType != MovementType.CLIMB &&
      currentType != MovementType.ASCEND &&
      yawDelta < 30f
    if (config.shouldSprint && canSprint) {
      keys.add(minecraft.options.keySprint)
    }

    // ── Type-specific keys ──────────────────────────────────────────────────────
    when (currentType) {
      MovementType.ASCEND -> {
        // Currently moving toward an ascend node. Hold jump whenever on ground.
        // The MC jump cooldown is 10 ticks; holding jump auto-retries every tick.
        if (onGround) {
          keys.add(minecraft.options.keyJump)
        }
      }

      MovementType.PARKOUR -> {
        // Sprint-jump. Hold jump whenever on ground to fire as soon as possible.
        // Sprint is already added above (parkour benefits from running start).
        if (onGround) {
          keys.add(minecraft.options.keyJump)
        }
      }

      MovementType.CLIMB -> {
        // Climbing a ladder / vine. The destination is either above or below.
        val dy = target.y - playerPos.y
        if (dy > 0.1) {
          keys.add(minecraft.options.keyJump)
        } else if (dy < -0.1) {
          keys.add(minecraft.options.keyShift)
        }
      }

      MovementType.FLY -> {
        val dy = target.y - playerPos.y
        when {
          dy > 0.1 -> keys.add(minecraft.options.keyJump)
          dy < -0.1 -> keys.add(minecraft.options.keyShift)
        }
      }

      MovementType.WATER -> {
        // Shallow-water wade. Hold jump to bob up and stay afloat if in water.
        // (This branch is rarely hit now that WaterMovement was removed from the
        // default movement list — TraverseMovement handles shallow water instead.)
        if (player.isInWater()) {
          keys.add(minecraft.options.keyJump)
        }
      }

      MovementType.SWIM -> {
        // Handled by handleSwimSegment() above — this branch is unreachable but
        // kept for exhaustiveness.
      }

      MovementType.WALK, MovementType.DESCEND, MovementType.STAIR, MovementType.FALL -> {
        // ── Pre-jump: if the next node ahead is ASCEND or PARKOUR, jump early ──
        if (onGround && yawDelta < 30f &&
          (aheadType == MovementType.ASCEND || aheadType == MovementType.PARKOUR)
        ) {
          keys.add(minecraft.options.keyJump)
        }

        // ── Anti-stuck: if we're on the ground, pressing forward, but not moving
        // horizontally, force a jump.
        if (onGround && stuckTicks > ANTI_STUCK_JUMP_TICKS &&
          horizSpeedSq < ANTI_STUCK_SPEED_SQ &&
          keys.any { it == minecraft.options.keyUp || it == minecraft.options.keyDown }
        ) {
          keys.add(minecraft.options.keyJump)
        }
      }
    }

    // ── Apply keys ──────────────────────────────────────────────────────────────
    KeybindUtils.holdThese(*keys.toTypedArray())
  }

  /**
   * SWIM segment handler — isolated to keep [onTick] readable.
   *
   * ── The definitive swim handler ─────────────────────────────────────────────
   *
   * Previous iterations of this handler had a structural flaw: it ALWAYS held
   * W + sprint, trusting the locking rotation to steer. But the rotation applies
   * on the RENDER thread (60+ Hz), one or two frames AFTER `onTick` (20 Hz) calls
   * `Rotations.start()`. During those frames, the player sprint-swims in their
   * OLD facing direction. If the player was looking away from the path when the
   * path started, this meant they swam FURTHER AWAY for 1-2 frames before the
   * rotation caught up — looking like "break off and swim the wrong way."
   *
   * The same flaw caused drift during sharp spline curves: the rotation target
   * moved, but for 1-2 frames the player thrust in the old direction, overshooting
   * the spline. The progress clamp then held the progress back, the lookahead
   * target ended up behind the player, and the rotation flipped → spin-out.
   *
   * The fix has three parts:
   *
   *   1. **Gate thrust on rotation arrival.** If the yaw delta between the
   *      player's current rotation and the target exceeds
   *      [SWIM_THRUST_YAW_THRESHOLD], do NOT hold W or sprint. The player coasts
   *      (water drag stops them quickly) while the rotation catches up. Once the
   *      yaw delta drops below the threshold, resume thrust. This prevents the
   *      "thrust in the wrong direction for 1-2 frames" problem.
   *
   *   2. **Stable lookahead.** Use a fixed lookahead
   *      ([SWIM_STABLE_LOOKAHEAD], ~3 blocks) instead of speed-based. The
   *      speed-based lookahead blew up to 12 blocks on the first tick (because
   *      `player.deltaMovement` reflected pre-path velocity), reaching past the
   *      start of the path into a region the spline curves through. The fixed
   *      lookahead keeps the target stable and close.
   *
   *   3. **Locking rotation** (kept from previous version). No easing — the look
   *      direction matches the target every render frame. Combined with the
   *      thrust gate, this means: rotation snaps first (no thrust during the
   *      snap), then thrust resumes in the correct direction.
   *
   * Dive segments (steep descents) are still handled by [handleSwimDive].
   */
  @Suppress("CognitiveComplexMethod", "LongMethod", "ReturnCount")
  private fun handleSwimSegment(
    config: org.cobalt.pathfinder.PathConfig,
    player: net.minecraft.client.player.LocalPlayer,
    playerPos: Vec3,
    path: org.cobalt.pathfinder.calculate.Path,
    progress: Double,
    currentRotation: Rotation,
    verticalSwimDirection: Int,
  ) {
    // Recompute eye position WITHOUT the LOOK_HEIGHT_OFFSET — for swimming, we want
    // the pitch to accurately track the spline target's Y so the player looks in
    // the direction they're swimming (up/down/level). The offset is a walking-specific
    // hack to angle the camera slightly upward.
    val swimEyePos = Vec3(playerPos.x, playerPos.y + player.eyeHeight, playerPos.z)

    // An axis-aligned vertical node should use Minecraft's native vertical swim
    // controls. Holding forward and pitching down/up introduces unnecessary
    // horizontal thrust, which is especially likely to catch on a low ceiling.
    if (verticalSwimDirection != 0) {
      resetSwimYawTracking()
      handleVerticalSwim(currentRotation, verticalSwimDirection)
      return
    }

    // ── Dive detection ──────────────────────────────────────────────────────
    // A "dive" is when the path ahead drops significantly (more than
    // [DIVE_DETECTION_THRESHOLD] blocks of Y over [DIVE_PROBE_DISTANCE] blocks of
    // arc-length). Dives need different handling (steep pitch, short lookahead,
    // pre-rotated yaw) — see [handleSwimDive] for the rationale.
    val diveProbe1 = path.spline.sampleAt(progress)
    val diveProbe2 = path.spline.sampleAt(progress + DIVE_PROBE_DISTANCE)
    val isDiving = (diveProbe1.y - diveProbe2.y) > DIVE_DETECTION_THRESHOLD
    if (isDiving) {
      resetSwimYawTracking()
      handleSwimDive(config, player, playerPos, path, progress, currentRotation, swimEyePos)
      return
    }

    // ── Stable, fixed lookahead ──────────────────────────────────────────────
    // Use a FIXED lookahead instead of speed-based. The speed-based lookahead
    // was dangerous because `player.deltaMovement` on the first tick of a new path
    // reflects the player's pre-path velocity (often large if they were swimming).
    // This blew the lookahead up to 12 blocks, reaching past the start of the path
    // into a region the spline curves through — the rotation faced a weird
    // direction and the player "turned around."
    //
    // The fixed lookahead is small enough to stay near the player (so the target
    // is stable) but large enough to give reaction time. Speed-based lookahead
    // is now only used for the general (non-SWIM) path.
    val swimTarget = path.spline.sampleAt(progress + SWIM_STABLE_LOOKAHEAD)

    // Compute desired rotation with clamped pitch (±60°, prevents looking straight
    // up/down which looks unnatural and triggers some anticheat snap-aim checks).
    var swimRotation = MovementHelper.getRotation(swimEyePos, swimTarget)
    swimRotation = Rotation(
      swimRotation.yaw,
      swimRotation.pitch.coerceIn(-SWIM_MAX_PITCH, SWIM_MAX_PITCH),
    )

    // Yaw micro-jitter for humanisation (±0.3°). Tiny enough that the rate-limiter
    // below never kicks in due to jitter alone.
    if (config.yawJitter) {
      val jitter = (Random.nextFloat() - 0.5f) * 0.6f
      swimRotation = Rotation(swimRotation.yaw + jitter, swimRotation.pitch)
    }

    // A valid corner turns in one direction. The reported failure repeatedly changes
    // the *actual* camera turn from left to right while the player is already off the
    // route. Detect that physical oscillation rather than predicting a failure from
    // the planned target yaw, which made legitimate sharp turns re-path too often.
    val previousSwimYaw = lastSwimYaw
    lastSwimYaw = currentRotation.yaw
    if (previousSwimYaw == null) {
      lastSwimYawDirection = 0
      swimYawReversalTicks = 0
    } else {
      val yawDelta = MovementHelper.yawDelta(previousSwimYaw, currentRotation.yaw)
      if (abs(yawDelta) >= SWIM_YAW_REVERSAL_MIN_DELTA) {
        val yawDirection = sign(yawDelta).toInt()
        val routePoint = path.spline.sampleAt(progress)
        val horizontalDistanceSq = (playerPos.x - routePoint.x) * (playerPos.x - routePoint.x) +
          (playerPos.z - routePoint.z) * (playerPos.z - routePoint.z)
        if (lastSwimYawDirection != 0 && yawDirection != lastSwimYawDirection &&
          horizontalDistanceSq >= SWIM_YAW_REVERSAL_MIN_DRIFT_SQ
        ) {
          swimYawReversalTicks++
          if (swimYawReversalTicks >= SWIM_YAW_REVERSAL_TICKS_THRESHOLD) {
            ChatUtils.sendSystemMessage("§eSwim turn oscillation detected — re-pathing.", MessageType.DEFAULT)
            PathExecutor.changeState(StuckState())
            return
          }
        } else {
          swimYawReversalTicks = 0
        }
        lastSwimYawDirection = yawDirection
      }
    }

    // Rate-limit the rotation change to prevent snap. Without this, if the spline
    // target jumps (e.g. due to a sharp spline curve or a progress jump that
    // escaped the clamp), the locking rotation would snap instantly, causing the
    // swim thrust direction to snap → mini spin-out.
    val yawDeltaToTarget = MovementHelper.yawDelta(currentRotation.yaw, swimRotation.yaw)
    val pitchDelta = swimRotation.pitch - currentRotation.pitch
    val limitedYaw = if (abs(yawDeltaToTarget) > SWIM_MAX_YAW_RATE_PER_TICK) {
      currentRotation.yaw + SWIM_MAX_YAW_RATE_PER_TICK * sign(yawDeltaToTarget)
    } else {
      swimRotation.yaw
    }
    val limitedPitch = if (abs(pitchDelta) > SWIM_MAX_PITCH_RATE_PER_TICK) {
      currentRotation.pitch + SWIM_MAX_PITCH_RATE_PER_TICK * sign(pitchDelta)
    } else {
      swimRotation.pitch
    }
    val swimTargetRotation = Rotation(limitedYaw, limitedPitch)

    // Apply rotation in LOCKING mode (no easing — precise match every render frame).
    Rotations.start(swimTargetRotation, locking = true)

    // ── Gate thrust on rotation arrival ───────────────────────────────────────
    // This is THE definitive fix. The rotation applies on the render thread, 1-2
    // frames AFTER this tick. If we hold W now, the player sprint-swims in their
    // OLD facing direction during those frames. If the old direction is away from
    // the path (e.g. the player was looking elsewhere when the path started), the
    // player swims further away — looking like "break off and turn around."
    //
    // Fix: only hold W + sprint when the yaw delta is below
    // [SWIM_THRUST_YAW_THRESHOLD]. When the delta is large, let the player coast
    // (water drag stops them in ~5 ticks) while the rotation catches up. Once the
    // rotation arrives, resume thrust in the correct direction.
    //
    // We use the LIMITED yaw (the actual rotation the player will have next frame),
    // not the raw target yaw, to decide whether to thrust. This way, if the
    // rate-limiter is still catching up, we wait; once it arrives, we thrust.
    val effectiveYawDelta = abs(MovementHelper.yawDelta(currentRotation.yaw, limitedYaw))
    val canThrust = effectiveYawDelta < SWIM_THRUST_YAW_THRESHOLD

    val swimKeys = mutableListOf<KeyMapping>()
    if (canThrust) {
      swimKeys.add(minecraft.options.keyUp)
      if (config.shouldSprint) {
        swimKeys.add(minecraft.options.keySprint)
      }

      // Add jump for ascent (sprint-swim-up + jump is the fastest ascent in vanilla
      // MC). For dive/horizontal, sprint + W is sufficient.
      val swimDy = swimTarget.y - playerPos.y
      if (path.ascendsWhileSwimmingAt(progress) || swimDy > SWIM_ASCEND_DY_THRESHOLD) {
        swimKeys.add(minecraft.options.keyJump)
      }
      if (path.descendsWhileSwimmingAt(progress)) {
        swimKeys.add(minecraft.options.keyShift)
      }
    }
    // When canThrust is false, swimKeys is empty. holdThese([]) releases all keys,
    // letting the player coast while the rotation catches up.

    KeybindUtils.holdThese(*swimKeys.toTypedArray())
  }

  /** Drive a verified straight-up or straight-down swim without horizontal thrust. */
  private fun handleVerticalSwim(currentRotation: Rotation, direction: Int) {
    // Preserve the current view while keeping the rotation module locked. This clears
    // any previous forward-dive target without releasing mouse control mid-path.
    Rotations.start(currentRotation, locking = true)
    val verticalKey = if (direction > 0) minecraft.options.keyJump else minecraft.options.keyShift
    KeybindUtils.holdThese(verticalKey)
  }

  private fun resetSwimYawTracking() {
    lastSwimYaw = null
    lastSwimYawDirection = 0
    swimYawReversalTicks = 0
  }

  /**
   * Dive-specific SWIM handler. Activated when the path ahead drops significantly.
   *
   * Differences from [handleSwimSegment] (the standard swim handler):
   *
   *   - **Short, fixed lookahead** ([DIVE_LOOKAHEAD], ~1.5 blocks). Keeps the
   *     target inside the dive portion of the spline, not the post-dive
   *     horizontal portion. The standard handler's 12-block lookahead reaches
   *     past the dive and tries to face "forward + slightly down" — the player
   *     drifts horizontally instead of diving.
   *
   *   - **Steep pitch** (up to ±[DIVE_MAX_PITCH] = 85°). Lets the swim thrust be
   *     ~99% downward. The standard handler clamps to ±60°, which leaves ~50%
   *     of the thrust horizontal — enough to push the player off the dive
   *     column. (We avoid ±90° to dodge the snap-aim anticheat flag.)
   *
   *   - **Pre-rotated yaw** pointing at the post-dive direction. The standard
   *     handler computes yaw from eye→target, which degenerates to 0 (i.e. +Z)
   *     when the target is directly below the player during a vertical dive.
   *     Pre-rotating to the post-dive direction means the player is already
   *     facing the right way when they exit the dive — no rotation snap at
   *     the dive→horizontal transition, and no "swim the wrong way" drift
   *     during the dive itself (because the steep pitch makes the thrust
   *     mostly vertical, so the yaw barely matters mid-dive).
   *
   *   - **Rate-limited rotation**. The pre-rotation can require a large yaw
   *     and/or pitch change (e.g. transitioning from horizontal swim to a
   *     vertical dive is a 85° pitch change). Rate-limiting spreads this over
   *     several ticks to avoid snap-aim anticheat flags.
   */
  @Suppress("CognitiveComplexMethod", "LongMethod", "ReturnCount")
  private fun handleSwimDive(
    config: org.cobalt.pathfinder.PathConfig,
    player: net.minecraft.client.player.LocalPlayer,
    playerPos: Vec3,
    path: org.cobalt.pathfinder.calculate.Path,
    progress: Double,
    currentRotation: Rotation,
    swimEyePos: Vec3,
  ) {
    // Short, fixed lookahead — keeps the target inside the dive portion of
    // the spline. The standard handler's speed-based lookahead (up to 12 blocks)
    // would reach past the dive into the horizontal portion and try to face
    // "forward + slightly down" — exactly the drift-inducing behavior we're
    // fixing.
    val diveTarget = path.spline.sampleAt(progress + DIVE_LOOKAHEAD)

    // Compute the dive rotation. The pitch is clamped to ±DIVE_MAX_PITCH
    // (steeper than the standard handler's ±60°) so the swim thrust is
    // mostly downward.
    var diveRotation = MovementHelper.getRotation(swimEyePos, diveTarget)
    diveRotation = Rotation(
      diveRotation.yaw,
      diveRotation.pitch.coerceIn(-DIVE_MAX_PITCH, DIVE_MAX_PITCH),
    )

    // ── Pre-rotate yaw to the post-dive direction ───────────────────────────
    // Find where the dive ends (the spline transitions to horizontal or upward)
    // and compute the yaw to face the direction the path continues. This way,
    // when the player exits the dive, they're already facing the right way —
    // no rotation snap at the dive→horizontal transition.
    //
    // During the dive itself, the yaw barely matters (the steep pitch makes
    // the thrust mostly vertical), so pre-rotating is safe.
    /*
    val diveExitProgress = findDiveExitProgress(path, progress)
    val legacyTargetYaw: Float = if (diveExitProgress >= path.spline.totalLength - 0.5) {
      // Dive goes all the way to the end of the path — no post-dive direction
      // to pre-rotate toward. Keep the current yaw to avoid unnecessary spin.
      currentRotation.yaw
    } else {
      val exitPoint = path.spline.sampleAt(diveExitProgress)
      val postExitLookahead = (diveExitProgress + DIVE_POST_EXIT_LOOKAHEAD)
        .coerceAtMost(path.spline.totalLength)
      val postExitPoint = path.spline.sampleAt(postExitLookahead)
      val exitHorizDist = kotlin.math.sqrt(
        (exitPoint.x - postExitPoint.x) * (exitPoint.x - postExitPoint.x) +
          (exitPoint.z - postExitPoint.z) * (exitPoint.z - postExitPoint.z)
      )
      if (exitHorizDist < 0.01) {
        // Post-dive path is also vertical (e.g. dive then ascend). Yaw is
        // degenerate — keep the current yaw.
        currentRotation.yaw
      } else {
        MovementHelper.getRotation(exitPoint, postExitPoint).yaw
      }
    }

    // ── Rate-limit the rotation change ──────────────────────────────────────
    */
    val diveExitProgress = findDiveExitProgress(path, progress)
    val targetYaw: Float = if (diveExitProgress >= path.spline.totalLength - 0.5) {
      currentRotation.yaw
    } else {
      val exitPoint = path.spline.sampleAt(diveExitProgress)
      val postExitLookahead = (diveExitProgress + DIVE_POST_EXIT_LOOKAHEAD)
        .coerceAtMost(path.spline.totalLength)
      val postExitPoint = path.spline.sampleAt(postExitLookahead)
      val exitHorizDist = kotlin.math.sqrt(
        (exitPoint.x - postExitPoint.x) * (exitPoint.x - postExitPoint.x) +
          (exitPoint.z - postExitPoint.z) * (exitPoint.z - postExitPoint.z)
      )
      if (exitHorizDist < 0.01) {
        currentRotation.yaw
      } else {
        MovementHelper.getRotation(exitPoint, postExitPoint).yaw
      }
    }

    // Prevents snap-aim anticheat flags. The pre-rotation may require a large
    // yaw change (e.g. the player was swimming +X and the post-dive direction
    // is -X — a 180° flip). The rate limit spreads this over a few ticks;
    // during those ticks the steep pitch keeps the thrust mostly vertical so
    // the wrong yaw doesn't cause significant drift.
    val yawDelta = MovementHelper.yawDelta(currentRotation.yaw, targetYaw)
    val limitedYaw = if (abs(yawDelta) > DIVE_MAX_YAW_RATE_PER_TICK) {
      currentRotation.yaw + DIVE_MAX_YAW_RATE_PER_TICK * sign(yawDelta)
    } else {
      targetYaw
    }
    val pitchDelta = diveRotation.pitch - currentRotation.pitch
    val limitedPitch = if (abs(pitchDelta) > DIVE_MAX_PITCH_RATE_PER_TICK) {
      currentRotation.pitch + DIVE_MAX_PITCH_RATE_PER_TICK * sign(pitchDelta)
    } else {
      diveRotation.pitch
    }
    val diveTargetRotation = Rotation(limitedYaw, limitedPitch)

    // Apply the rotation in LOCKING mode (no easing — precise match every tick).
    // Same rationale as the standard handler: easing lag would cause the look
    // direction to drift, the swim thrust to push the player off-course, and
    // drift to compound into a spin-out.
    Rotations.start(diveTargetRotation, locking = true)

    // ── Gate thrust on rotation arrival (same fix as the standard handler) ────
    // Even during a dive, the rotation applies 1-2 frames after this tick. If we
    // hold W while the rotation is still snapping from horizontal to steep-down,
    // the player thrusts horizontally (in the old direction) for those frames —
    // which pushes them OFF the dive column. Gate the thrust on the rotation
    // being close to the target, same as the standard handler.
    //
    // We use a more lenient threshold for dives ([DIVE_THRUST_YAW_THRESHOLD])
    // because the steep pitch makes the thrust mostly vertical regardless of yaw,
    // so a wider yaw error is tolerable.
    val effectiveDiveYawDelta = abs(MovementHelper.yawDelta(currentRotation.yaw, limitedYaw))
    val effectiveDivePitchDelta = abs(diveRotation.pitch - limitedPitch)
    val canDiveThrust = effectiveDiveYawDelta < DIVE_THRUST_YAW_THRESHOLD &&
      effectiveDivePitchDelta < DIVE_THRUST_PITCH_THRESHOLD

    val diveKeys = mutableListOf<KeyMapping>()
    if (canDiveThrust) {
      diveKeys.add(minecraft.options.keyUp)
      if (config.shouldSprint) {
        diveKeys.add(minecraft.options.keySprint)
      }
      // Shift supplies the actual downward input. Forward thrust alone tends to
      // skim along the surface or catch the player on the edge of a low ceiling.
      diveKeys.add(minecraft.options.keyShift)
    }
    // No jump key — we're diving, not ascending. (Jump in water applies an upward
    // swim force, which would fight the dive.)
    //
    // When canDiveThrust is false, diveKeys is empty. holdThese([]) releases all
    // keys, letting the player coast (gravity + water drag) while the rotation
    // catches up.
    KeybindUtils.holdThese(*diveKeys.toTypedArray())
  }

  /**
   * Convert a feet-cell path target into a point the player's camera can aim at.
   *
   * A path node is stored at the centre of the player's feet block, while the
   * camera is roughly 1.6 blocks above the feet. Aiming straight at an unadjusted
   * horizontal node therefore pitches the player downward and makes surface swims
   * gradually dive. Preserving the target's offset from the feet-cell centre keeps
   * horizontal routes level while retaining genuine upward and downward movement.
   */
  private fun swimAimPoint(playerPos: Vec3, eyePos: Vec3, pathTarget: Vec3): Vec3 {
    val verticalOffset = eyePos.y - (playerPos.y + SWIM_PATH_REFERENCE_HEIGHT)
    return Vec3(pathTarget.x, pathTarget.y + verticalOffset, pathTarget.z)
  }

  /**
   * Find the arc-length progress at which the current dive ends — i.e. the first
   * sampled point where Y stops decreasing (the path transitions to horizontal
   * or begins ascending).
   *
   * Used by [handleSwimDive] to find the post-dive direction for yaw pre-rotation.
   *
   * Algorithm: walk forward along [path.spline.sampledPoints] from the sample
   * closest to [startProgress], tracking the previous Y. The dive ends at the
   * first sample where Y did NOT decrease by more than [DIVE_EXIT_Y_TOLERANCE]
   * (the tolerance absorbs Catmull-Rom wobble — small Y oscillations on a
   * nominally-vertical dive that would otherwise falsely trigger the exit).
   *
   * If the dive goes all the way to the end of the spline (the goal is at the
   * bottom of the dive), returns [CatmullRomSpline.totalLength].
   */
  private fun findDiveExitProgress(
    path: org.cobalt.pathfinder.calculate.Path,
    startProgress: Double,
  ): Double {
    val sampledPoints = path.spline.sampledPoints
    val lengths = path.spline.lengths
    if (sampledPoints.isEmpty()) return startProgress

    // Find the starting sample index (closest to startProgress). Linear scan is
    // fine — lengths is sorted and we typically start near the front of the array.
    var startIdx = 0
    for (i in lengths.indices) {
      if (lengths[i] <= startProgress) startIdx = i
      else break
    }

    if (startIdx >= sampledPoints.size - 1) return path.spline.totalLength

    // Walk forward looking for the first sample where Y stops decreasing.
    var lastY = sampledPoints[startIdx].y
    for (i in (startIdx + 1) until sampledPoints.size) {
      val y = sampledPoints[i].y
      // Y must decrease by more than the tolerance to be considered "still diving".
      // Equal or increasing Y → dive ended.
      if (y > lastY - DIVE_EXIT_Y_TOLERANCE) {
        return lengths[i]
      }
      lastY = y
    }

    // Dive goes all the way to the end of the path.
    return path.spline.totalLength
  }

  override fun exit() {
    // Release all keys and the rotation lock.
    KeybindUtils.stopMovement()
    Rotations.stop()
  }

  override fun toString(): String = "PathingState"

  companion object {
    /** Height of the stored path point inside the player's feet cell. */
    private const val SWIM_PATH_REFERENCE_HEIGHT = 0.5

    /** Player must move at least this many blocks per tick to count as "not stuck". */
    private const val STUCK_DISTANCE_THRESHOLD_SQ = 0.01 // 0.1 blocks squared

    /** Stuck ticks before triggering a re-path. 20 ticks = 1 second. */
    private const val STUCK_TICKS_THRESHOLD = 20

    /** Vertical key-driven swimming can be slower than forward sprint-swimming. */
    private const val VERTICAL_SWIM_STUCK_DISTANCE_THRESHOLD_SQ = 0.0025

    /** Allow four seconds for a legitimate slow vertical swim before re-pathing. */
    private const val VERTICAL_SWIM_STUCK_TICKS_THRESHOLD = 80

    /**
     * Relaxed stuck threshold for SWIM segments. Swimming against a current (bubble
     * column, flowing water) can be legitimately slow — without this relaxation, the
     * executor would trigger wasteful re-paths every time the player fights a current.
     * 0.04 = 0.2 blocks; 40 ticks = 2 seconds.
     */
    private const val SWIM_STUCK_DISTANCE_THRESHOLD_SQ = 0.04

    private const val SWIM_STUCK_TICKS_THRESHOLD = 40

    /**
     * Horizontal squared distance from the spline at which a SWIM route is considered
     * lost. Three blocks is well outside normal corner-cutting, but catches a genuine
     * current-driven glide away from the route.
     */
    private const val SWIM_OFF_PATH_DISTANCE_THRESHOLD_SQ = 9.0

    /** Require 0.4 seconds of true drift, not a normal corner, before re-pathing. */
    private const val SWIM_OFF_PATH_TICKS_THRESHOLD = 8

    /** Ignore small normal steering corrections when looking for a yaw reversal. */
    private const val SWIM_YAW_REVERSAL_MIN_DELTA = 25f

    /** Require the player to be at least one horizontal block off the route. */
    private const val SWIM_YAW_REVERSAL_MIN_DRIFT_SQ = 1.0

    /** Three large left/right reversals identifies a real spin-out, not a corner. */
    private const val SWIM_YAW_REVERSAL_TICKS_THRESHOLD = 3

    /** How often (in ticks) to check a dynamic goal for re-pathing. 20 ticks = 1s. */
    private const val DYNAMIC_REPATH_INTERVAL_TICKS = 20

    /**
     * How far ahead (in blocks of spline arc-length) to look for the next ASCEND or
     * PARKOUR node, to decide when to pre-jump. 1.5 blocks = ~1 node ahead.
     */
    private const val PRE_JUMP_LOOKAHEAD_BLOCKS = 1.5

    /**
     * After this many stuck ticks, start forcing jumps to un-wedge the player.
     * 6 ticks = 300ms.
     */
    private const val ANTI_STUCK_JUMP_TICKS = 6

    /**
     * If the player's horizontal speed squared is below this, they're effectively not
     * moving. 0.0025 = 0.05².
     */
    private const val ANTI_STUCK_SPEED_SQ = 0.0025

    /**
     * Extra height added to the player's eye position when computing the look target.
     * Vanilla eye height is ~1.62 — adding 0.4 raises it to ~2.02, angling the camera
     * slightly UP instead of DOWN at the path ahead. (Not used for SWIM — see
     * [handleSwimSegment].)
     */
    private const val LOOK_HEIGHT_OFFSET = 0.4

    /**
     * Speed-based lookahead: project the player's current speed forward by this many
     * ticks to determine how far ahead to aim. 8 ticks = 400ms look-ahead at the
     * player's current speed, so a sprinting player (0.28 blocks/tick) gets ~2.2
     * extra blocks of lookahead, and a sprint-swim-down diver (~0.5 blocks/tick)
     * gets ~4 extra blocks.
     */
    private const val SPEED_LOOKAHEAD_TICKS = 8.0

    /**
     * Cap on the speed-based lookahead contribution for general (non-SWIM) segments.
     */
    private const val MAX_SPEED_LOOKAHEAD = 6.0

    /**
     * Total maximum lookahead (base + speed) for general (non-SWIM) segments.
     */
    private const val MAX_LOOKAHEAD = 8.0

    // ── SWIM-specific constants ──────────────────────────────────────────────────

    /**
     * Fixed lookahead (in blocks of arc-length) for non-dive SWIM segments.
     *
     * This REPLACES the old speed-based lookahead (which ranged from 2 to 12
     * blocks based on `player.deltaMovement`). The speed-based lookahead was
     * dangerous because:
     *   - On the FIRST tick of a new path, `player.deltaMovement` reflects the
     *     player's pre-path velocity (often large if they were swimming). This
     *     blew the lookahead up to 12 blocks, reaching past the start of the
     *     path into a region the spline curves through — the rotation faced a
     *     weird direction and the player "turned around."
     *   - During sharp speed changes (sprint-swim → coast), the lookahead
     *     oscillated, causing the rotation target to jump → spin-out.
     *
     * 3.0 blocks is a stable value: close enough to the player that the target
     * doesn't jump around on curving splines, far enough that the rotation has
     * 1-2 ticks of reaction time before the player reaches the target.
     */
    private const val SWIM_STABLE_LOOKAHEAD = 3.0

    /**
     * Yaw threshold (in degrees) for the SWIM thrust gate. If the yaw delta
     * between the player's current rotation and the (rate-limited) target
     * rotation exceeds this, W and sprint are NOT pressed — the player coasts
     * while the rotation catches up.
     *
     * This is THE definitive fix for "if I'm not directly looking at the block
     * it will break off and turn around." The rotation applies on the render
     * thread (60+ Hz), 1-2 frames AFTER `onTick` (20 Hz) calls
     * `Rotations.start()`. If we held W during those frames, the player
     * sprint-swam in their OLD facing direction — away from the path. Gating
     * thrust on rotation arrival prevents this: the player coasts (water drag
     * stops them in ~5 ticks) while the rotation snaps, then thrust resumes in
     * the correct direction.
     *
     * 20° is tight enough that the player never thrusts more than ~20° off-target,
     * but loose enough that normal spline-following (which has <10° yaw delta
     * per tick) doesn't constantly interrupt thrust.
     */
    private const val SWIM_THRUST_YAW_THRESHOLD = 20f

    /**
     * Maximum absolute pitch (degrees) for SWIM segments. Clamping prevents the
     * player from looking straight up/down, which looks unnatural and triggers
     * some anticheat snap-aim checks. 60° is enough to swim steeply up/down.
     */
    private const val SWIM_MAX_PITCH = 60f

    /**
     * Maximum yaw rotation rate (degrees per tick) for SWIM segments. Prevents the
     * locking rotation from snapping instantly when the spline target jumps —
     * which would cause swim thrust direction to snap → mini spin-out.
     *
     * 30°/tick is generous: normal spline-following stays well under this. The cap
     * only kicks in during extreme target jumps (e.g. a progress clamp escape or a
     * sharp spline curve). At 30°/tick, a full 180° flip takes 6 ticks (300ms),
     * which is fast enough to correct drift but slow enough to avoid thrust snap.
     */
    private const val SWIM_MAX_YAW_RATE_PER_TICK = 30f

    /**
     * Maximum pitch rotation rate (degrees per tick) for SWIM segments. Same
     * rationale as [SWIM_MAX_YAW_RATE_PER_TICK] but for pitch. 20°/tick lets the
     * player transition from horizontal to steep dive in ~3 ticks (150ms).
     */
    private const val SWIM_MAX_PITCH_RATE_PER_TICK = 20f

    /**
     * Dy threshold (in blocks) above which the SWIM handler adds the jump key for
     * ascent. If the spline target is more than 0.2 blocks above the player, we
     * sprint-swim + jump (fastest ascent). Below this, sprint + W is sufficient.
     */
    private const val SWIM_ASCEND_DY_THRESHOLD = 0.2

    /**
     * Maximum arc-length progress delta per tick (blocks). Prevents the spline
     * nearest-point search from jumping when the player drifts off the spline,
     * which would cause the lookahead target to jump and trigger rotation snap.
     *
     * 2.0 blocks/tick is well above any legitimate movement speed (sprint-swim is
     * ~0.5 blocks/tick), so it never clips normal progress. It only kicks in when
     * the nearest-point search jumps due to drift on a curving spline.
     */
    private const val MAX_PROGRESS_DELTA = 2.0

    /**
     * Progress-jump threshold (in blocks) that triggers the correction override
     * in the progress clamp. If the raw progress differs from the previous
     * tick's progress by more than this, the clamp is SKIPPED and the raw value
     * is used directly.
     *
     * This handles the case where the nearest-point search hint was wrong
     * (player was outside the ±window — e.g. they moved fast during path
     * calculation, or drifted off the spline) and the search just corrected to
     * the true position. Without this override, the clamp would keep the
     * progress at the old (wrong) value for several ticks, the lookahead
     * target would stay behind the player, and the player would turn around
     * and swim the wrong way — the "more than 10 blocks away → turns and goes
     * the other way" bug.
     *
     * 5.0 blocks is well above any legitimate single-tick movement (max dive
     * speed is ~1 block/tick), so it never triggers on normal movement. It
     * only triggers when the search corrects a wrong hint.
     */
    private const val PROGRESS_JUMP_THRESHOLD = 5.0

    /**
     * Pitch (degrees, negative = look up) locked during CLIMB-ascending segments.
     */
    private const val CLIMB_PITCH_ASCEND = -15f

    /**
     * Pitch (positive = look down) locked during CLIMB-descending segments.
     */
    private const val CLIMB_PITCH_DESCEND = 15f

    /**
     * Maximum absolute pitch (degrees) for FALL segments.
     */
    private const val FALL_MAX_PITCH = 75f

    // ── Dive-specific constants ──────────────────────────────────────────────────
    //
    // Dives (sustained steep descents through water) need different handling from
    // regular swimming. The standard SWIM handler's 12-block lookahead, ±60°
    // pitch clamp, and 2-block progress clamp all fail during dives — see the
    // doc on [handleSwimDive] for the full rationale.
    //
    // The constants below tune the dive handler. They're conservative defaults
    // that work for vanilla sprint-swim physics; if you're tuning for a modded
    // client with faster swim speeds, the ones to bump are [DIVE_LOOKAHEAD]
    // (longer = more reaction time but more target drift) and
    // [MAX_PROGRESS_DELTA_DIVE] (higher = keeps up with faster dives but loses
    // the spin-out protection if set too high).

    /**
     * Distance (in blocks of arc-length) ahead to sample when detecting a dive.
     * The dive handler compares the Y at `progress` vs `progress + DIVE_PROBE_DISTANCE`
     * — if the Y drop exceeds [DIVE_DETECTION_THRESHOLD], dive handling kicks in.
     *
     * 2.0 blocks is short enough to detect dives early (within ~1 node of the
     * dive starting) but long enough to filter out Catmull-Rom wobble at node
     * transitions.
     */
    private const val DIVE_PROBE_DISTANCE = 2.0

    /**
     * Y drop threshold (in blocks) over [DIVE_PROBE_DISTANCE] arc-length that
     * triggers dive handling. 1.5 means the path must drop more than 1.5 blocks
     * over 2 blocks of arc-length — i.e. steeper than ~45°. This filters out
     * gentle descents (which the standard handler copes with fine) while
     * catching both vertical and steep diagonal dives.
     *
     * Lower this (e.g. 1.0) to also handle 45° diagonal dives with the dive
     * handler. Raise it (e.g. 1.8) to only handle near-vertical dives.
     */
    private const val DIVE_DETECTION_THRESHOLD = 1.5

    /**
     * Lookahead (in blocks of arc-length) for the dive handler. Short — keeps
     * the target inside the dive portion of the spline, NOT the post-dive
     * horizontal portion. The standard handler's 12-block lookahead reaches
     * past the dive and tries to face "forward + slightly down", which causes
     * horizontal drift instead of diving.
     *
     * 1.5 blocks is far enough that the target is meaningful (not noise) but
     * close enough that it stays inside the dive for any dive ≥ 2 blocks.
     */
    private const val DIVE_LOOKAHEAD = 1.5

    /**
     * Maximum absolute pitch (degrees) for the dive handler. 85° allows
     * near-vertical dives (so the swim thrust is ~99% downward) without
     * hitting the -90° snap-aim anticheat flag that some servers enforce.
     *
     * The standard handler clamps to ±60°, which leaves ~50% of the thrust
     * horizontal — enough to push the player off the dive column.
     */
    private const val DIVE_MAX_PITCH = 85f

    /**
     * Lookahead (in blocks of arc-length) past the dive exit, used to compute
     * the post-dive yaw direction. 2.0 blocks gives a stable direction without
     * being so far that it picks up curvature later in the path (which could
     * cause the yaw to point in a direction the player won't actually need to
     * swim in for several seconds).
     */
    private const val DIVE_POST_EXIT_LOOKAHEAD = 2.0

    /**
     * Yaw threshold (in degrees) for the dive thrust gate. Same purpose as
     * [SWIM_THRUST_YAW_THRESHOLD] but more lenient — during a dive the steep
     * pitch makes the thrust mostly vertical regardless of yaw, so a wider yaw
     * error is tolerable without causing horizontal drift.
     *
     * 45° lets the player start thrusting before the pre-rotation yaw is fully
     * snapped, which is fine because the pitch (not yaw) dominates the thrust
     * direction during a dive.
     */
    private const val DIVE_THRUST_YAW_THRESHOLD = 45f

    /**
     * Pitch threshold (in degrees) for the dive thrust gate. The dive handler
     * needs the pitch to be close to the target (steep down) before thrusting,
     * otherwise the player thrusts horizontally while the pitch is still
     * transitioning from level to steep-down — pushing them off the dive column.
     *
     * 15° is tight enough that the player doesn't thrust until the pitch is
     * mostly settled, but loose enough that normal pitch rate-limiting doesn't
     * constantly interrupt thrust.
     */
    private const val DIVE_THRUST_PITCH_THRESHOLD = 15f

    /**
     * Maximum yaw rotation rate (degrees per tick) for the dive handler.
     * Higher than [SWIM_MAX_YAW_RATE_PER_TICK] (30°) to allow faster
     * pre-rotation, but still rate-limited to prevent snap-aim flags.
     *
     * At 45°/tick, a full 180° flip takes 4 ticks (200ms) — fast enough that
     * the player is facing the right way well before they exit the dive, but
     * slow enough to look human.
     */
    private const val DIVE_MAX_YAW_RATE_PER_TICK = 45f

    /**
     * Maximum pitch rotation rate (degrees per tick) for the dive handler.
     * Higher than [SWIM_MAX_PITCH_RATE_PER_TICK] (20°) to allow faster
     * transition from horizontal swim to steep dive pitch.
     *
     * At 30°/tick, the 85° pitch transition from horizontal to vertical dive
     * takes ~3 ticks (150ms) — fast enough to feel responsive but not instant.
     */
    private const val DIVE_MAX_PITCH_RATE_PER_TICK = 30f

    /**
     * Maximum arc-length progress delta per tick (blocks) during dives. Higher
     * than [MAX_PROGRESS_DELTA] (2.0) because the player moves faster during a
     * dive (sprint-swim-down + gravity assist can exceed 1 block/tick).
     *
     * Without this dive-aware bump, the progress clamp lags behind the player's
     * actual position, the lookahead target ends up BEHIND the player, and the
     * rotation flips — causing the "swim the other way" symptom during dives.
     *
     * 4.0 blocks/tick is well above any legitimate dive speed (sprint-swim-down
     * is ~1 block/tick, even with gravity assist), so it never clips normal
     * progress. It only kicks in to relax the clamp when the path is steeply
     * descending.
     */
    private const val MAX_PROGRESS_DELTA_DIVE = 4.0

    /**
     * Y tolerance (in blocks) for detecting the dive exit in
     * [findDiveExitProgress]. Catmull-Rom can create small Y wobbles (a few
     * hundredths of a block) on a nominally-vertical dive; this tolerance
     * prevents the wobble from falsely triggering the exit detection.
     *
     * 0.05 = 5cm. Real dive-to-horizontal transitions have Y deltas of ~1
     * block per sample, so 5cm is well below the real signal but well above
     * the wobble noise.
     */
    private const val DIVE_EXIT_Y_TOLERANCE = 0.05
  }
}
