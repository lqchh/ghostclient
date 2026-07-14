package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/** Fly up 1 block. Cost: 1.2 (slight premium vs horizontal — feels right for ascending). */
class FlyAscendMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    if (!ctx.allowFly) return
    val ny = y + 1
    if (!ctx.bodyClear(x, ny, z)) return
    val info = ctx.classify(ctx.getBlock(x, ny, z))
    if (ctx.avoidHazards && info.hazard) return
    val cost = 1.2 * info.slowdownFactor
    results.add(MovementResult().apply {
      set(x, ny, z, cost, MovementType.FLY)
    })
  }
}
