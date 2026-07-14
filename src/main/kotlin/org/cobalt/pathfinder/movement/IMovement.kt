package org.cobalt.pathfinder.movement

import org.cobalt.pathfinder.calculate.MovementResult

/**
 * A single movement strategy — e.g. "walk 1 block north", "jump up 1 block",
 * "sprint-jump across a 3-block gap".
 *
 * The pathfinder calls [expand] for each node it pops from the open set. The movement
 * writes its candidate destinations (one per call) into the shared [results] list; the
 * A* loop then converts each result into a [org.cobalt.pathfinder.calculate.PathNode].
 *
 * A movement may add zero, one, or multiple results per call. For example, the basic
 * `TraverseMovement` adds 4 results (one per cardinal direction); `ParkourMovement`
 * adds up to 4 (one per direction, only if a gap exists).
 */
interface IMovement {

  /**
   * Expand from (x, y, z), appending valid movement candidates to [results].
   * The movement must NOT clear the list — multiple movements may contribute to it.
   */
  fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>)
}
