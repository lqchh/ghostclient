package org.cobalt.pathfinder

import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.goal.IGoal
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.impl.AscendMovement
import org.cobalt.pathfinder.movement.impl.ClimbMovement
import org.cobalt.pathfinder.movement.impl.DescendMovement
import org.cobalt.pathfinder.movement.impl.DiagonalMovement
import org.cobalt.pathfinder.movement.impl.FallMovement
import org.cobalt.pathfinder.movement.impl.FlyAscendMovement
import org.cobalt.pathfinder.movement.impl.FlyDescendMovement
import org.cobalt.pathfinder.movement.impl.FlyDiagonalMovement
import org.cobalt.pathfinder.movement.impl.FlyTraverseMovement
import org.cobalt.pathfinder.movement.impl.ParkourMovement
import org.cobalt.pathfinder.movement.impl.SwimMovement
import org.cobalt.pathfinder.movement.impl.TraverseMovement

/**
 * Configuration for a single pathfinding request.
 *
 * Construct one of these per `PathExecutor.goTo(...)` call. The config is immutable
 * after construction — the executor snapshots it at start time and uses the snapshot
 * for the entire path run.
 *
 * For Hypixel Skyblock, the defaults are tuned for fast overland traversal: walk +
 * parkour enabled, fly disabled (only enabled if the player has flight), water enabled,
 * hazards avoided, sprint on, yaw jitter on, 200ms A* budget, 300k node cap, 2-block
 * spline lookahead.
 */
data class PathConfig(
  /** The goal to reach. */
  val goal: IGoal,

  /** Movement strategies to use. Defaults to [movementsWalk] (walk + parkour + water + stairs). */
  val movements: List<IMovement> = movementsWalk,

  /** Allow creative/ability flight. Only effective if [org.cobalt.util.PlayerUtils.canFly] is true. */
  val allowFly: Boolean = false,

  /** Allow sprint-jump parkour across gaps. */
  val allowParkour: Boolean = true,

  /** Allow wading through shallow water (1-deep source water on solid ground). */
  val allowWater: Boolean = true,

  /** Allow omnidirectional swimming through deep water (MovementType.SWIM). */
  val allowSwim: Boolean = true,

  /**
   * Multiplier applied to water slowdown in swim cost calculations. Derived from
   * the player's Depth Strider enchantment level by [org.cobalt.pathfinder.executor.CalculatingState].
   *
   * `1.0` = no adjustment (default, unenchanted). `0.0` = water treated as full speed
   * (Depth Strider III). Intermediate values scale linearly.
   *
   * This is a *cost model* adjustment, not a physics change — the executor's swim speed
   * is whatever vanilla MC gives the player. The multiplier only affects whether the
   * A* prefers water or land routes: with DS III, water is cheap so the pathfinder
   * routes through oceans; without DS, water is expensive so it detours.
   */
  val waterSlowdownMultiplier: Double = 1.0,

  /** Avoid lava, fire, cactus, wither roses, magma — treat them as impassable. */
  val avoidHazards: Boolean = true,

  /** Whether to hold sprint during flat segments. */
  val shouldSprint: Boolean = true,

  /** Whether to add ±0.3° yaw micro-jitter per tick for humanisation. */
  val yawJitter: Boolean = true,

  /** Spline lookahead distance, in blocks. The executor targets this far ahead of the player. */
  val lookaheadBlocks: Double = 2.0,

  /** A* time budget in milliseconds. Soft cap; exceeded → return best partial. */
  val timeBudgetMs: Long = 200L,

  /** A* node budget. Hard cap on closed-set size. */
  val nodeBudget: Int = 300_000,

  /** If true, return the best partial path on failure. If false, return null. */
  val returnBestNode: Boolean = true,
) {

  /** Convenience: does this config include any fly movements? */
  val useFlyMovement: Boolean
    get() = movements.any { it is FlyTraverseMovement || it is FlyDiagonalMovement ||
      it is FlyAscendMovement || it is FlyDescendMovement }

  companion object {

    /** Walk-only movements (cardinal + diagonal + ascend + descend + fall + parkour + swim + climb).
     *
     *  Note: [WaterMovement] was removed — it was dead code. [TraverseMovement] already
     *  handles shallow-water wading (it accepts `ground.swimmable` as a standable
     *  substitute), and [SwimMovement] handles deep water. The separate [WaterMovement]
     *  class always lost the cost tiebreak to one of those two and never actually
     *  contributed to a path.
     */
    val movementsWalk: List<IMovement> = listOf(
      TraverseMovement(),
      DiagonalMovement(),
      AscendMovement(),
      DescendMovement(),
      FallMovement(),
      ParkourMovement(),
      SwimMovement(),
      ClimbMovement(),
    )

    /** Fly movements (cardinal + diagonal + ascend + descend). */
    val movementsFly: List<IMovement> = listOf(
      FlyTraverseMovement(),
      FlyDiagonalMovement(),
      FlyAscendMovement(),
      FlyDescendMovement(),
    )

    /** Walk + Fly (used when flight is available and desired). */
    val movementsHybrid: List<IMovement> = movementsWalk + movementsFly

    /**
     * Build a config from a movement mode string.
     * "walk" → walk movements; "fly" → fly movements; "hybrid" → both.
     */
    fun forMode(mode: String, goal: IGoal): PathConfig {
      val movements = when (mode.lowercase()) {
        "fly" -> movementsFly
        "hybrid" -> movementsHybrid
        else -> movementsWalk
      }
      val allowFly = mode.lowercase() == "fly" || mode.lowercase() == "hybrid"
      return PathConfig(goal = goal, movements = movements, allowFly = allowFly)
    }
  }
}
