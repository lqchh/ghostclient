package org.cobalt.pathfinder.movement.impl

import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext

/**
 * Climb up or down through climbable blocks (ladders, vines, scaffolding).
 *
 * In Minecraft, ladders and vines are non-solid blocks attached to the side of a solid
 * block. When a player's body intersects a ladder/vine block, they can:
 *   - Press forward (into the wall the ladder is on) to climb UP.
 *   - Hold shift to stay still.
 *   - Do nothing to descend slowly.
 *
 * For pathfinding, we model climbing as vertical movement:
 *
 *  - **Climb up**: from (x, y, z) to (x, y+1, z). Requires that the block at the
 *    player's current position OR the destination position is climbable, and the
 *    destination body is clear.
 *
 *  - **Climb down**: from (x, y, z) to (x, y-1, z). Requires that the destination
 *    block is climbable (so the player grabs it on the way down) and the body is clear.
 *
 * Cost: 2.0 for up (climbing is slow), 1.2 for down (gravity-assisted but controlled).
 *
 * The executor handles the actual key presses: when on a CLIMB segment going up, it
 * holds forward (toward the wall) + jump. When going down, it holds forward + shift
 * to descend slowly without falling.
 */
class ClimbMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    tryClimbUp(ctx, x, y, z, results)
    tryClimbDown(ctx, x, y, z, results)
  }

  /**
   * Climb up 1 block: (x, y, z) → (x, y+1, z).
   *
   * Valid when:
   *   - The block at (x, y, z) is climbable (player is currently on a ladder/vine), OR
   *   - The block at (x, y+1, z) is climbable (player will grab it as they move up).
   *   - The destination body (x, y+1, z) and (x, y+2, z) are both passable.
   *   - No hazards.
   */
  private fun tryClimbUp(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    results: MutableList<MovementResult>,
  ) {
    val ny = y + 1

    val currentInfo = ctx.classify(x, y, z)
    val destInfo = ctx.classify(x, ny, z)

    // At least one of current or destination must be climbable.
    if (!currentInfo.climbable && !destInfo.climbable) return

    // Destination body must be clear (the block at y+1 and y+2 must be passable).
    if (!ctx.classify(x, ny, z).passable) return
    if (!ctx.classify(x, ny + 1, z).passable) return

    // No hazards.
    if (ctx.avoidHazards && (currentInfo.hazard || destInfo.hazard)) return

    val cost = 2.0
    results.add(MovementResult().apply {
      set(x, ny, z, cost, MovementType.CLIMB)
    })
  }

  /**
   * Climb down 1 block: (x, y, z) → (x, y-1, z).
   *
   * Valid when:
   *   - The destination block (x, y-1, z) is climbable (player grabs the ladder on the way down).
   *   - The destination body (x, y-1, z) and (x, y, z) are passable.
   *   - No hazards.
   *
   * We require the DESTINATION to be climbable (not just the current block) because
   * walking off a ledge into open air is a fall, not a climb. The player needs something
   * to grab onto below them.
   */
  private fun tryClimbDown(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    results: MutableList<MovementResult>,
  ) {
    val ny = y - 1

    val destInfo = ctx.classify(x, ny, z)

    // Destination must be climbable (so the player can grab it).
    if (!destInfo.climbable) return

    // Destination body must be clear.
    if (!ctx.classify(x, ny, z).passable) return
    if (!ctx.classify(x, ny - 1, z).passable && !ctx.classify(x, ny - 1, z).climbable) return

    // No hazards.
    if (ctx.avoidHazards && destInfo.hazard) return

    val cost = 1.2
    results.add(MovementResult().apply {
      set(x, ny, z, cost, MovementType.CLIMB)
    })
  }
}
