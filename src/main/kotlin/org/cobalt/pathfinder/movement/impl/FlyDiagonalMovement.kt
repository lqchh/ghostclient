package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Fly one block diagonally. Cost: 1.41 (Euclidean).
 */
class FlyDiagonalMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    if (!ctx.allowFly) return

    tryFlyDiag(ctx, x, y, z, 1, 1, results)
    tryFlyDiag(ctx, x, y, z, 1, -1, results)
    tryFlyDiag(ctx, x, y, z, -1, 1, results)
    tryFlyDiag(ctx, x, y, z, -1, -1, results)
  }

  private fun tryFlyDiag(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val nz = z + dz
    if (!ctx.bodyClear(nx, y, nz)) return

    val info = ctx.classify(ctx.getBlock(nx, y, nz))
    if (ctx.avoidHazards && info.hazard) return

    val cost = 1.4142 * info.slowdownFactor
    results.add(MovementResult().apply {
      set(nx, y, nz, cost, MovementType.FLY)
    })
  }
}
