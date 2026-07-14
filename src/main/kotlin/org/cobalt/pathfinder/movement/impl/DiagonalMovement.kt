package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Walk one block diagonally (NE, NW, SE, SW).
 *
 * Costs ~1.41 × terrain slowdown (Euclidean diagonal). Requires:
 *   - Destination body clear and standable ground.
 *   - The two "corner" cells (forming the L between source and destination) are passable
 *     OR at least one is — i.e. the player can cut the corner. If both are blocked, we
 *     forbid the diagonal (would require clipping through a wall).
 *
 * **Corner-hugging penalty:** if exactly one of the two corner cells is blocked
 * (a "wall corner"), we add [CORNER_WALL_PENALTY] to the cost. The player's
 * bounding box is 0.6×0.6, so cutting a diagonal next to a wall corner clips
 * the wall and can cause the player to snag/jitter. The penalty makes A* prefer
 * either a wider diagonal (both corners clear) or a cardinal detour when the
 * saving is small. Both corners blocked still forbids the move entirely.
 */
class DiagonalMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    tryDiagonal(ctx, x, y, z, 1, 1, results)
    tryDiagonal(ctx, x, y, z, 1, -1, results)
    tryDiagonal(ctx, x, y, z, -1, 1, results)
    tryDiagonal(ctx, x, y, z, -1, -1, results)
  }

  private fun tryDiagonal(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val nz = z + dz
    if (!ctx.bodyClear(nx, y, nz)) return
    if (!ctx.standable(nx, y - 1, nz)) return

    // Corner cutting check: both orthogonal neighbours must be passable (or one standable).
    val corner1 = ctx.classify(ctx.getBlock(x + dx, y, z))
    val corner2 = ctx.classify(ctx.getBlock(x, y, z + dz))
    val corner1Blocked = !corner1.passable && !corner1.standable
    val corner2Blocked = !corner2.passable && !corner2.standable
    if (corner1Blocked && corner2Blocked) return

    val feetInfo = ctx.classify(ctx.getBlock(nx, y, nz))
    val groundInfo = ctx.classify(ctx.getBlock(nx, y - 1, nz))
    if (ctx.avoidHazards && (feetInfo.hazard || groundInfo.hazard)) return

    // Corner-hugging penalty: if exactly one corner is a wall, the player's 0.6-wide
    // bounding box will clip it during the diagonal step. Add a cost penalty so A*
    // prefers wider paths. Both corners blocked is already rejected above; both
    // clear gets no penalty (ideal diagonal).
    val wallCornerCount = (if (corner1Blocked) 1 else 0) + (if (corner2Blocked) 1 else 0)
    val cornerPenalty = if (wallCornerCount == 1) CORNER_WALL_PENALTY else 0.0

    val cost = 1.4142 * maxOf(feetInfo.slowdownFactor, groundInfo.slowdownFactor) + cornerPenalty
    results.add(MovementResult().apply {
      set(nx, y, nz, cost, MovementType.WALK)
    })
  }

  companion object {
    /**
     * Cost penalty added to a diagonal move when one of the two corner cells is a
     * solid wall. 0.5 is roughly half a block of extra travel distance — enough to
     * make A* prefer a cardinal detour (cost 2.0) over a corner-hugging diagonal
     * (cost 1.41 + 0.5 = 1.91) when the cardinal route is available, but still
     * allows the diagonal when it's the only option or saves significant distance.
     */
    private const val CORNER_WALL_PENALTY: Double = 0.5
  }
}

