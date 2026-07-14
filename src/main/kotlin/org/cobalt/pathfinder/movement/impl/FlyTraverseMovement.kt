package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Fly one block in any cardinal direction (creative flight).
 *
 * Cost: 1.0 per block. No terrain checks needed except "the destination cell is passable
 * (no solid block in the way)". The player can hover, so ground standability is irrelevant.
 */
class FlyTraverseMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    if (!ctx.allowFly) return

    tryFly(ctx, x, y, z, 1, 0, 0, results)
    tryFly(ctx, x, y, z, -1, 0, 0, results)
    tryFly(ctx, x, y, z, 0, 0, 1, results)
    tryFly(ctx, x, y, z, 0, 0, -1, results)
  }

  private fun tryFly(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dy: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val ny = y + dy
    val nz = z + dz

    if (!ctx.bodyClear(nx, ny, nz)) return

    val info = ctx.classify(ctx.getBlock(nx, ny, nz))
    if (ctx.avoidHazards && info.hazard) return

    val cost = 1.0 * info.slowdownFactor
    results.add(MovementResult().apply {
      set(nx, ny, nz, cost, MovementType.FLY)
    })
  }
}
