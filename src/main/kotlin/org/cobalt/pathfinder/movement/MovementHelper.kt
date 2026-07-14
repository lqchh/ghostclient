package org.cobalt.pathfinder.movement

import net.minecraft.client.KeyMapping
import net.minecraft.util.Mth
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.util.RotationUtils
import org.cobalt.util.rotation.Rotation
import org.cobalt.util.RotationUtils.RAD_TO_DEG
import kotlin.math.sqrt

/**
 * Pure-math helpers shared between the pathfinder (calculation) and the path executor
 * (driving). Lives in the `movement` package for historical reasons — these were
 * originally intertwined with the movement cost calculations.
 *
 * None of the methods here touch the world; they are pure functions over positions
 * and rotations. Safe to call from any thread.
 */
object MovementHelper {

  /**
   * Compute the rotation that would point the player's eye (at [orig]) toward [dest].
   *
   * Returns an un-normalized [Rotation] (the [Rotations][org.cobalt.module.impl.misc.Rotations]
   * module normalizes per-frame via GCD snapping). Pass this directly to
   * `Rotations.start(...)`.
   */
  fun getRotation(orig: Vec3, dest: Vec3): Rotation {
    val dx = orig.x - dest.x
    val dy = orig.y - dest.y
    val dz = orig.z - dest.z
    val yaw = Mth.atan2(dx, -dz)
    val dist = sqrt(dx * dx + dz * dz)
    val pitch = Mth.atan2(dy, dist)
    return Rotation(
      (yaw * RAD_TO_DEG).toFloat(),
      (pitch * RAD_TO_DEG).toFloat(),
    )
  }

  /**
   * Pick the WASD key combination that best moves the player toward [idealYaw] given
   * their current [playerYaw]. Returns 1 or 2 keys (forward + optional strafe).
   *
   * Quantises the angle delta into 8 octants of 45° each, matching how a human player
   * approximates diagonal movement with WASD.
   */
  fun getNeededKeys(playerYaw: Float, idealYaw: Float): Array<KeyMapping> {
    val diff = Mth.wrapDegrees(idealYaw - playerYaw)
    return when {
      diff >= -22.5f && diff < 22.5f ->
        arrayOf(minecraft.options.keyUp)
      diff in 22.5f..<67.5f ->
        arrayOf(minecraft.options.keyUp, minecraft.options.keyRight)
      diff in 67.5f..<112.5f ->
        arrayOf(minecraft.options.keyRight)
      diff in 112.5f..<157.5f ->
        arrayOf(minecraft.options.keyDown, minecraft.options.keyRight)
      diff >= 157.5f || diff < -157.5f ->
        arrayOf(minecraft.options.keyDown)
      diff >= -157.5f && diff < -112.5f ->
        arrayOf(minecraft.options.keyDown, minecraft.options.keyLeft)
      diff >= -112.5f && diff < -67.5f ->
        arrayOf(minecraft.options.keyLeft)
      else ->
        arrayOf(minecraft.options.keyUp, minecraft.options.keyLeft)
    }
  }

  /**
   * Signed shortest yaw turn from [currentYaw] toward [targetYaw], wrapped to
   * [-180, 180]. A positive result means increasing yaw reaches the target.
   */
  fun yawDelta(currentYaw: Float, targetYaw: Float): Float =
    RotationUtils.angleDifference(targetYaw, currentYaw)
}
