package org.cobalt.pathfinder.goal

import kotlin.math.abs

/**
 * Static goal: reach exactly one block at (x, y, z).
 *
 * Heuristic is a weighted Manhattan distance where vertical moves are 3x costlier
 * than horizontal moves (matches the cost model used by the walk movements: a 1-block
 * step up/down costs ~3x a flat step because of the jump animation time).
 *
 * The goal is reached when the player's feet are at (x, y, z) — i.e. the player's
 * `BlockPos` equals the goal block. The executor handles the last "step onto the goal"
 * specially, so we accept a 1-block tolerance in any direction here.
 */
class GoalBlock(
  val x: Int,
  val y: Int,
  val z: Int,
) : IGoal {

  override fun heuristic(sx: Int, sy: Int, sz: Int): Double {
    val dx = abs(sx - x)
    val dy = abs(sy - y)
    val dz = abs(sz - z)
    return dx.toDouble() + dz.toDouble() + 3.0 * dy.toDouble()
  }

  override fun isAtGoal(sx: Int, sy: Int, sz: Int): Boolean {
    return sx == x && sy == y && sz == z
  }

  override val label: String
    get() = "Block($x, $y, $z)"

  override fun toString(): String = label

}
