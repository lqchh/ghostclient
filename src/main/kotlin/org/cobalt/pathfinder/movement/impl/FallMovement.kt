package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Fall off a ledge and drop down to a safe landing below.
 *
 * Unlike [DescendMovement] (which only handles 1-block steps), this movement allows
 * dropping multiple blocks — up to [MAX_FALL_BLOCKS] — as long as:
 *   1. The landing zone has a standable block at the bottom.
 *   2. The column of air above the landing is clear (no obstacles to bonk on the way down).
 *   3. The takeoff position is on solid ground (so the player can walk off the edge).
 *   4. The landing block is not a hazard (no landing in lava/cactus/fire).
 *
 * Cost scales with fall distance: 1.0 for 1 block, 1.5 for 2, 2.5 for 3, 4.0 for 4.
 * Falls longer than 4 blocks deal damage (≥4 blocks = 1 heart of fall damage without
 * feather falling), so we cap at 4 by default.
 *
 * This movement is what enables the pathfinder to route off ledges — without it, the
 * A* would say "no path found" any time the player is on a ledge with no walkable
 * staircase down.
 */
class FallMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    tryFall(ctx, x, y, z, 1, 0, results)
    tryFall(ctx, x, y, z, -1, 0, results)
    tryFall(ctx, x, y, z, 0, 1, results)
    tryFall(ctx, x, y, z, 0, -1, results)
  }

  @Suppress("CognitiveComplexMethod", "LoopWithTooManyJumpStatements", "ReturnCount")
  private fun tryFall(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val nz = z + dz

    // The cell we're falling INTO must be passable at the takeoff level (otherwise
    // we'd be walking into a wall, not off a ledge).
    if (!ctx.passable(nx, y, nz)) return
    if (!ctx.passable(nx, y + 1, nz)) return

    // The block under the takeoff edge must be NON-standable (i.e. it's a drop).
    // If it's standable, that's a regular DescendMovement, not a fall — skip to avoid
    // duplicate expansions (A* would pick the cheaper one anyway, but no point adding
    // both to the open set).
    if (ctx.standable(nx, y - 1, nz)) return

    // Scan downward up to MAX_FALL_BLOCKS looking for a landing.
    for (fallDist in 1..MAX_FALL_BLOCKS) {
      val landY = y - fallDist

      // The landing block must be standable.
      if (!ctx.standable(nx, landY - 1, nz)) continue

      // All cells between takeoff and landing must be passable (clear fall path).
      var clear = true
      for (checkY in (landY + 1) until y) {
        if (!ctx.passable(nx, checkY, nz)) {
          clear = false
          break
        }
      }
      if (!clear) continue

      // Landing body must be clear (player needs to land without bonking head).
      if (!ctx.passable(nx, landY, nz)) continue
      if (!ctx.passable(nx, landY + 1, nz)) continue

      // No hazards at the landing zone.
      val landFeet = ctx.classify(nx, landY, nz)
      val landGround = ctx.classify(nx, landY - 1, nz)
      if (ctx.avoidHazards && (landFeet.hazard || landGround.hazard)) continue

      // Cost: short falls are nearly free, long falls are expensive (damage + risk).
      val cost = when (fallDist) {
        1 -> 1.0
        2 -> 1.5
        3 -> 2.5
        else -> 4.0
      } * maxOf(landFeet.slowdownFactor, landGround.slowdownFactor)

      results.add(MovementResult().apply {
        set(nx, landY, nz, cost, MovementType.FALL)
      })
      // Don't break — a longer fall to the same column might also be valid (e.g. if
      // there's a ledge partway down). A* picks the cheapest.
    }
  }

  companion object {
    /** Maximum number of blocks we'll path-find a fall through. 4 = no fall damage. */
    const val MAX_FALL_BLOCKS = 4
  }
}
