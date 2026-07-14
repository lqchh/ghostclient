package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Walk through shallow water (1-deep source water) at reduced speed.
 *
 * Costs 2.0 (water slows movement significantly). Requires:
 *   - Destination has a water source block at feet level.
 *   - Head is clear (air or water).
 *   - The block under the water is standable (so the player doesn't sink).
 *
 * Deeper water (>1 block) is treated as swimmable but requires the player to swim, which
 * is not handled by this movement (the executor would need a swim-mode). For now, only
 * shallow water paths are generated.
 */
class WaterMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    if (!ctx.allowWater) return

    tryWater(ctx, x, y, z, 1, 0, results)
    tryWater(ctx, x, y, z, -1, 0, results)
    tryWater(ctx, x, y, z, 0, 1, results)
    tryWater(ctx, x, y, z, 0, -1, results)
  }

  private fun tryWater(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val nz = z + dz

    val feet = ctx.classify(ctx.getBlock(nx, y, nz))
    val head = ctx.classify(ctx.getBlock(nx, y + 1, nz))
    val ground = ctx.classify(ctx.getBlock(nx, y - 1, nz))

    if (!feet.swimmable) return
    if (!head.passable && !head.swimmable) return
    if (!ground.standable && !ground.swimmable) return
    if (feet.hazard) return  // Lava, etc.

    val cost = 2.0 * maxOf(feet.slowdownFactor, ground.slowdownFactor)
    results.add(MovementResult().apply {
      set(nx, y, nz, cost, MovementType.WATER)
    })
  }
}
