package org.cobalt.pathfinder.goal

/**
 * A goal for the pathfinder to reach.
 *
 * A goal defines two things:
 *  - `heuristic(x, y, z)` — an admissible estimate of the remaining cost from any block to the goal.
 *    Must never over-estimate, or A* may produce sub-optimal paths.
 *  - `isAtGoal(x, y, z)` — exact goal-reached test, evaluated once per node expansion.
 *
 * Dynamic goals (e.g. tracking a moving entity) set `isDynamic = true` and may return a
 * different `heuristic` / `isAtGoal` answer each tick. The executor will re-evaluate them
 * periodically and re-path when they move enough to invalidate the current path.
 */
interface IGoal {

  /** Admissible remaining-cost estimate from (x, y, z) to this goal. */
  fun heuristic(x: Int, y: Int, z: Int): Double

  /** True iff (x, y, z) satisfies the goal. */
  fun isAtGoal(x: Int, y: Int, z: Int): Boolean

  /**
   * Whether this goal's answer can change between ticks. Static goals (a fixed block)
   * return false; entity-tracking goals return true.
   */
  val isDynamic: Boolean
    get() = false

  /**
   * Optional human-readable label, used for chat/debug messages.
   * Default is the simple class name.
   */
  val label: String
    get() = this::class.simpleName ?: "Goal"

}
