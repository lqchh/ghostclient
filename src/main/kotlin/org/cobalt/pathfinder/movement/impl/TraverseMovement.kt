package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Walk one block in any of the 4 cardinal directions (N, S, E, W).
 *
 * Costs 1.0 × terrain slowdown factor (soul sand → 2.0, ice → 0.5, etc.).
 * Requires:
 *   - Destination (x+dx, y, z+dz) and the block above it are both passable.
 *   - The block under the destination is standable.
 *   - Neither block is a hazard (unless [MovementContext.avoidHazards] is false).
 *
 * **Wall-proximity penalty:** if there's a solid wall block directly to the side
 * of the destination cell (perpendicular to the movement direction), we add a
 * small penalty. The player's bounding box is 0.6 wide, so a wall one block to
 * the side leaves only 0.2 blocks of clearance — enough to cause occasional
 * snags on the player's shoulder. The penalty is small (0.15 per wall side) so
 * it doesn't override legitimate tight corridors, but it makes A* prefer paths
 * with at least one block of clearance on each side when available.
 */
class TraverseMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    tryStep(ctx, x, y, z, 1, 0, results)
    tryStep(ctx, x, y, z, -1, 0, results)
    tryStep(ctx, x, y, z, 0, 1, results)
    tryStep(ctx, x, y, z, 0, -1, results)
  }

  private fun tryStep(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dz: Int,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val nz = z + dz
    if (!ctx.bodyClear(nx, y, nz)) return
    if (!ctx.standable(nx, y - 1, nz) && !ctx.classify(ctx.getBlock(nx, y - 1, nz)).swimmable) return

    val feetInfo = ctx.classify(ctx.getBlock(nx, y, nz))
    val groundInfo = ctx.classify(ctx.getBlock(nx, y - 1, nz))
    if (ctx.avoidHazards && (feetInfo.hazard || groundInfo.hazard)) return

    // Wall-proximity penalty: check the two perpendicular side cells at feet and
    // head height. Each solid side adds SIDE_WALL_PENALTY. A 1-wide corridor gets
    // 2 × 0.15 = 0.30 extra cost — still cheaper than a diagonal detour (1.41),
    // so tight corridors are still used when they're the best route, but A*
    // prefers 2-wide corridors when they're available.
    val sideWallPenalty = countSideWalls(ctx, nx, y, nz, dx, dz) * SIDE_WALL_PENALTY

    // Stairs/slabs at the same level are stair-like; prefer that movement's cheaper cost.
    val cost = 1.0 * maxOf(feetInfo.slowdownFactor, groundInfo.slowdownFactor) + sideWallPenalty
    val type = if (groundInfo.stairLike) MovementType.STAIR else MovementType.WALK

    results.add(MovementResult().apply {
      set(nx, y, nz, cost, type)
    })
  }

  /**
   * Count solid wall blocks on the two sides perpendicular to the movement
   * direction (dx, dz). For a move in the +X direction, we check +Z and -Z
   * neighbours. Each side is checked at both feet and head height — if either
   * is solid, that side counts as a wall.
   */
  private fun countSideWalls(ctx: MovementContext, x: Int, y: Int, z: Int, dx: Int, dz: Int): Int {
    // Perpendicular directions: rotate (dx, dz) by 90° → (-dz, dx) and (dz, -dx)
    val sx1 = -dz
    val sz1 = dx
    val sx2 = dz
    val sz2 = -dx

    var count = 0
    if (isWallAt(ctx, x + sx1, y, z + sz1)) count++
    if (isWallAt(ctx, x + sx2, y, z + sz2)) count++
    return count
  }

  /** True iff the block at (x, y, z) or (x, y+1, z) is solid (not passable). */
  private fun isWallAt(ctx: MovementContext, x: Int, y: Int, z: Int): Boolean {
    val feet = ctx.classify(x, y, z)
    val head = ctx.classify(x, y + 1, z)
    return !feet.passable || !head.passable
  }

  companion object {
    /**
     * Cost penalty per solid wall side adjacent to a cardinal step. 0.15 is
     * small enough that tight 1-wide corridors are still used when they're the
     * best route, but large enough that A* prefers 2-wide corridors when the
     * detour cost is under ~0.3.
     */
    private const val SIDE_WALL_PENALTY: Double = 0.15
  }
}

