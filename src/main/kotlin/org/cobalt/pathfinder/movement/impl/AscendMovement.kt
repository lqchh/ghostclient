package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Step up exactly 1 block (jump). Costs 3.0 (the jump animation costs ~3x a flat step).
 *
 * Requires:
 *   - Destination body clear (the 2 blocks at y+1 starting from new y).
 *   - Destination ground standable.
 *   - The block directly above the player's head (x, y+2, z) must be passable so they
 *     can jump without bonking.
 *   - No hazards in the jump arc.
 */
class AscendMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    tryAscend(ctx, x, y, z, 1, 0, results)
    tryAscend(ctx, x, y, z, -1, 0, results)
    tryAscend(ctx, x, y, z, 0, 1, results)
    tryAscend(ctx, x, y, z, 0, -1, results)
  }

  private fun tryAscend(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val ny = y + 1
    val nz = z + dz

    // Need head clearance at current position to jump.
    if (!ctx.passable(x, y + 2, z)) return

    // Destination body clear at new y.
    if (!ctx.bodyClear(nx, ny, nz)) return

    // Destination ground standable.
    if (!ctx.standable(nx, ny - 1, nz)) return

    val feetInfo = ctx.classify(ctx.getBlock(nx, ny, nz))
    val groundInfo = ctx.classify(ctx.getBlock(nx, ny - 1, nz))
    if (ctx.avoidHazards && (feetInfo.hazard || groundInfo.hazard)) return

    // Check if the SOURCE ground is a stair/slab. If so, the player is already half a
    // block up (standing on a bottom slab/stair), so the step to Y+1 is only ~0.5
    // blocks — no jump needed. Mark as STAIR so the executor walks up normally.
    // Likewise, if the DESTINATION ground is a stair/slab, the step is onto a half-block
    // — also no jump needed.
    val sourceGroundInfo = ctx.classify(ctx.getBlock(x, y - 1, z))
    val isHalfStep = sourceGroundInfo.stairLike || groundInfo.stairLike

    val cost = if (isHalfStep) {
      // Half-step is cheaper than a full jump — no jump animation, just walk up.
      1.5 * maxOf(feetInfo.slowdownFactor, groundInfo.slowdownFactor)
    } else {
      3.0 * maxOf(feetInfo.slowdownFactor, groundInfo.slowdownFactor)
    }
    val type = if (isHalfStep) MovementType.STAIR else MovementType.ASCEND

    results.add(MovementResult().apply {
      set(nx, ny, nz, cost, type)
    })
  }
}
