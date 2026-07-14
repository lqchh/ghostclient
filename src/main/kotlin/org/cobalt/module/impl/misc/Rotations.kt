package org.cobalt.module.impl.misc

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.WorldRenderEvent
import org.cobalt.module.Module
import org.cobalt.module.ModuleCategory
import org.cobalt.ui.component.setting.impl.SliderSetting
import org.cobalt.util.MouseMode
import org.cobalt.util.MouseUtils
import org.cobalt.util.PlayerUtils
import org.cobalt.util.RotationUtils
import org.cobalt.util.rotation.Rotation

object Rotations : Module(
  name = "Rotations",
  category = ModuleCategory.MISC,
  toggleable = false,
  startValue = true
) {

  var running = false
    private set

  private var targetRotation: Rotation? = null
  private var lastFrameMs = 0L
  private var returnMouseMode = false
  private var completionToleranceOverride: Float? = null

  /**
   * When true, the module holds the target rotation indefinitely and does NOT auto-stop
   * when the rotation arrives. Instead, it re-applies the target rotation every frame
   * to counteract any mouse-driven drift.
   *
   * This is used by CLIMB and FALL segments in [org.cobalt.pathfinder.executor.PathingState]
   * to prevent the "spinning" bug: without locking, the auto-stop releases the mouse
   * (MouseMode.DEFAULT), the player's mouse input drifts the camera, and the next
   * segment's rotation eases back — looking like a violent spin.
   *
   * With locking, the mouse stays grabbed and the rotation is hard-pinned to the target.
   */
  private var locking: Boolean = false

  val turnSpeedYaw by SliderSetting(
    name = "Turn Speed Yaw",
    description = "Yaw turn speed in degrees/tick",
    min = 1,
    max = 180,
    defaultValue = 120
  )

  val turnSpeedPitch by SliderSetting(
    name = "Turn Speed Pitch",
    description = "Pitch turn speed in degrees/tick",
    min = 1,
    max = 90,
    defaultValue = 60
  )

  val midpoint by SliderSetting(
    name = "Midpoint",
    description = "Bezier/sigmoid crossover point",
    min = 0,
    max = 100,
    defaultValue = 35
  )

  val smoothing by SliderSetting(
    name = "Smoothing",
    description = "How much to ease",
    min = 1,
    max = 10,
    defaultValue = 3
  )
  val endTolerance by SliderSetting(
    name = "End Tolerance",
    description = "Rotation completion tolerance in degrees",
    min = 1,
    max = 5,
    defaultValue = 2
  )

  /**
   * When the remaining yaw delta is larger than this many degrees, the smoothing curve
   * is bypassed and the rotation snaps at full [turnSpeedYaw] per tick. This prevents
   * the rotation from "lagging behind" when the pathfinder target moves quickly (e.g.
   * during sprint-jumping or sharp turns at high speed).
   *
   * Set to 180 to effectively disable (always use smoothing).
   */
  val fastSnapThreshold by SliderSetting(
    name = "Fast Snap Threshold",
    description = "Degrees above which rotation snaps at full speed (no easing)",
    min = 10,
    max = 180,
    defaultValue = 45
  )

  init {
    EventBus.register(this)
  }

  /**
   * Start easing toward [target].
   *
   * @param locking if true, the module will NOT auto-stop when the rotation arrives.
   *   Instead, it keeps the mouse grabbed and re-applies [target] every frame to
   *   prevent drift. Use this for segments where the rotation must stay pinned
   *   (CLIMB, FALL). Call [stop] (or call [start] again with `locking = false`) to
   *   release the lock.
   */
  fun start(
    target: Rotation,
    locking: Boolean = false,
    completionTolerance: Float? = null,
  ) {
    targetRotation = target
    lastFrameMs = System.currentTimeMillis()
    running = true
    this.locking = locking
    completionToleranceOverride = completionTolerance

    if (MouseUtils.mouseMode == MouseMode.DEFAULT) {
      MouseUtils.mouseMode = MouseMode.LOCK_MOUSE
      returnMouseMode = true
    }
  }

  fun stop() {
    running = false
    targetRotation = null
    locking = false
    completionToleranceOverride = null

    if (returnMouseMode) {
      MouseUtils.mouseMode = MouseMode.DEFAULT
      returnMouseMode = false
    }
  }

  @SubscribeEvent
  fun onRender(ignored: WorldRenderEvent) {
    if (!running || minecraft.gui.screen() != null) {
      return
    }

    val target = targetRotation ?: return

    val now = System.currentTimeMillis()
    val deltaTime = ((now - lastFrameMs) / 50f).coerceIn(0f, 1f)
    val current = PlayerUtils.rotation

    lastFrameMs = now

    val completionTolerance = completionToleranceOverride ?: endTolerance.toFloat()
    if (RotationUtils.approximatelyEquals(current, target, completionTolerance)) {
      if (locking) {
        // Locking mode: don't auto-stop. Re-apply the target rotation every frame
        // to counteract any mouse-driven drift. This is what prevents the "spinning"
        // bug during CLIMB and FALL — the mouse stays grabbed and the camera stays
        // pinned to the target instead of drifting freely.
        lastFrameMs = now
        PlayerUtils.setRotation(target.normalize(current))
        return
      }
      stop()
      return
    }

    val delta = current.rotationDeltaTo(target)
    val absYaw = abs(delta.deltaYaw)
    val absPitch = abs(delta.deltaPitch)

    // Fast-snap: when far from target, bypass the easing curve and step at full speed.
    // This keeps the rotation from lagging behind at high movement speed.
    val stepYaw = if (absYaw >= fastSnapThreshold.toFloat()) {
      (turnSpeedYaw.toFloat() * deltaTime).coerceAtMost(absYaw)
    } else {
      smoothStep(absYaw, turnSpeedYaw.toFloat(), deltaTime)
    }
    val stepPitch = if (absPitch >= fastSnapThreshold.toFloat()) {
      (turnSpeedPitch.toFloat() * deltaTime).coerceAtMost(absPitch)
    } else {
      smoothStep(absPitch, turnSpeedPitch.toFloat(), deltaTime)
    }

    val next = Rotation(
      yaw = current.yaw + stepYaw * if (delta.deltaYaw >= 0f) 1f else -1f,
      pitch = current.pitch + stepPitch * if (delta.deltaPitch >= 0f) 1f else -1f
    )

    PlayerUtils.setRotation(next.normalize(current))
  }

  private fun smoothStep(remainingDeg: Float, turnSpeed: Float, deltaTime: Float): Float {
    val t = (remainingDeg / 180f).coerceIn(0f, 1f)

    val factor = if (t > midpoint / 100) {
      bezier(0.05f, 1f, 1f - t)
    } else {
      sigmoid(t)
    }

    val power = 0.5f + smoothing.toFloat() * 0.25f
    val smoothed = factor.toDouble().pow(power.toDouble()).toFloat()

    return (smoothed * remainingDeg * deltaTime)
      .coerceIn(0f, turnSpeed * deltaTime)
  }

  private fun sigmoid(t: Float): Float =
    1f / (1f + exp(-0.5f * (t - 0.3f)))

  private fun bezier(start: Float, end: Float, t: Float): Float =
    (1f - t) * (1f - t) * start + 2f * (1f - t) * t * 1f + t * t * end

}
