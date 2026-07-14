package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Step down exactly 1 block (fall). Costs 1.5 (faster than ascending — gravity does
 * most of the work, but the player needs to walk forward off the edge).
 *
 * Requires:
 *   - Destination body clear (at the new lower y).
 *   - Destination ground standable OR a longer fall is acceptable (here we cap at 1).
 *   - No hazards at the landing.
 */
class DescendMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    tryDescend(ctx, x, y, z, 1, 0, results)
    tryDescend(ctx, x, y, z, -1, 0, results)
    tryDescend(ctx, x, y, z, 0, 1, results)
    tryDescend(ctx, x, y, z, 0, -1, results)
  }

  private fun tryDescend(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val ny = y - 1
    val nz = z + dz

    // Destination body clear at new (lower) y.
    if (!ctx.bodyClear(nx, ny, nz)) return

    // Destination ground standable.
    if (!ctx.standable(nx, ny - 1, nz)) return

    val feetInfo = ctx.classify(ctx.getBlock(nx, ny, nz))
    val groundInfo = ctx.classify(ctx.getBlock(nx, ny - 1, nz))
    if (ctx.avoidHazards && (feetInfo.hazard || groundInfo.hazard)) return

    val cost = 1.5 * maxOf(feetInfo.slowdownFactor, groundInfo.slowdownFactor)
    results.add(MovementResult().apply {
      set(nx, ny, nz, cost, MovementType.DESCEND)
    })
  }
}
