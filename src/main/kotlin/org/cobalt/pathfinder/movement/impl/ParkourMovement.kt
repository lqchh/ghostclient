package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Sprint-jump across a gap of 1-4 blocks. The player runs forward, jumps at the edge,
 * and lands on a standable block on the other side.
 *
 * Costs scale with gap length: 1=1.5, 2=2.5, 3=4.0, 4=6.0. Gaps wider than 4 are
 * impossible without scaffolding.
 *
 * Requires:
 *   - All cells along the gap (at the player's feet level AND head level) are passable.
 *   - The landing cell's body is clear and its ground is standable.
 *   - The takeoff edge is the source position (we don't pre-jump).
 *   - No hazards in the arc.
 */
class ParkourMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    if (!ctx.allowParkour) return

    tryParkour(ctx, x, y, z, 1, 0, results)
    tryParkour(ctx, x, y, z, -1, 0, results)
    tryParkour(ctx, x, y, z, 0, 1, results)
    tryParkour(ctx, x, y, z, 0, -1, results)
  }

  @Suppress("CognitiveComplexMethod", "LoopWithTooManyJumpStatements", "ReturnCount")
  private fun tryParkour(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    // Try gaps of 2, 3, 4, 5 blocks (measured centre-to-centre, so the player jumps
    // across 1, 2, 3, or 4 empty blocks).
    for (gap in 2..5) {
      val nx = x + dx * gap
      val nz = z + dz * gap

      // Every intermediate cell must be passable (no wall in the way).
      var blocked = false
      for (i in 1 until gap) {
        val cx = x + dx * i
        val cz = z + dz * i
        if (!ctx.bodyClear(cx, y, cz)) {
          blocked = true
          break
        }
        // The cell BELOW the gap must be non-standable (otherwise it's just a walk, not a jump).
        // This prevents the pathfinder from "parkouring" across flat ground.
        if (ctx.standable(cx, y - 1, cz)) {
          blocked = true
          break
        }
      }
      if (blocked) continue

      // Landing cell.
      if (!ctx.bodyClear(nx, y, nz)) continue
      if (!ctx.standable(nx, y - 1, nz)) continue

      val feetInfo = ctx.classify(ctx.getBlock(nx, y, nz))
      val groundInfo = ctx.classify(ctx.getBlock(nx, y - 1, nz))
      if (ctx.avoidHazards && (feetInfo.hazard || groundInfo.hazard)) continue

      // Need head clearance at takeoff.
      if (!ctx.passable(x, y + 2, z)) continue

      val cost = when (gap) {
        2 -> 1.5
        3 -> 2.5
        4 -> 4.0
        5 -> 6.0
        else -> 8.0
      } * maxOf(feetInfo.slowdownFactor, groundInfo.slowdownFactor)

      results.add(MovementResult().apply {
        set(nx, y, nz, cost, MovementType.PARKOUR)
      })
      // Don't break — longer gaps may also be valid, and A* picks the cheapest.
    }
  }
}
