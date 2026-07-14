package org.cobalt.pathfinder.movement.impl

import kotlin.math.sqrt
import org.cobalt.pathfinder.calculate.MovementResult
import org.cobalt.pathfinder.calculate.MovementType
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext
import org.cobalt.pathfinder.world.TerrainClassifier.TerrainInfo

/**
 * Omnidirectional swimming through water.
 *
 * Expands all 26 neighbours (6 face + 12 edge + 8 corner) in 3D, making it the only
 * movement (besides creative flight) that can route through fully-submerged volumes.
 * Each candidate is classified and costed based on:
 *
 *   - **Source context** — the player must already be in water (feet or head swimmable)
 *     OR transitioning in from a dry position above (a dive entry: feet passable/air,
 *     head passable/air, dy < 0, destination swimmable). The dive-entry branch lets the
 *     pathfinder tag a "jump into water from a dock" motion as SWIM, so the executor
 *     uses sprint-swim-down physics (fast) instead of FALL physics (slow shift-sink).
 *
 *   - **Destination context** — three flavours are allowed:
 *       1. **Submerged swim** — both feet and head cells are swimmable. The player
 *          moves freely in 3D, like creative flight but slower.
 *       2. **Surface swim** — feet is swimmable, head is air/passable. The player
 *          is half-submerged and moves horizontally (or up/down by one to a surface
 *          cell). Sprint-swimming at the surface is ~2× faster than submerged, so a
 *          0.6× discount is applied to horizontal surface moves.
 *       3. **Water-to-land vault** — feet cell is passable (air) AND the ground below
 *          is standable. This is the "climb out of the pool" motion: the player
 *          swims to the edge and pulls themselves up. Cost is slightly higher to
 *          reflect the vault animation, but it's still much cheaper than routing
 *          around to a beach.
 *
 *   - **Vertical direction** — affects cost:
 *       - Horizontal (dy = 0): 1.0 × slowdown (sprint-swim is roughly normal speed).
 *       - Ascend  (dy = +1): 1.7 × slowdown (climbing against buoyancy is slow).
 *       - Descend (dy = -1): 0.7 × slowdown (gravity does most of the work; sprint-swim
 *         downward is the fastest form of aquatic movement in vanilla MC).
 *
 *     (Previous doc claimed 2.5 / 1.0 — corrected to match the actual code values,
 *     which are closer to real vanilla swim ratios of ~1.8 / ~0.72.)
 *
 *   - **Bubble columns** — the classifier flags UP/DOWN bubble columns via the
 *     [TerrainInfo.bubbleColumnDir] field. When ascending through an UP column or
 *     descending through a DOWN column, a 0.5× discount is applied (the column does
 *     the work for us). When ascending through a DOWN column or descending through
 *     an UP column, a 1.5× penalty is applied (fighting the current).
 *
 *   - **Depth Strider awareness** — the [MovementContext.waterSlowdownMultiplier]
 *     scales the water slowdown factor. A player with Depth Strider III has multiplier
 *     0.0, so water costs ~1.0× (full speed) instead of 2.0×. This makes the
 *     pathfinder prefer water routes for enchanted players.
 *
 *   - **Source-cell slowdown** — the cost accounts for the source cell's slowdown
 *     too (not just the destination), so leaving a kelp bed or soul-sand-underwater
 *     cell is properly costed.
 *
 *   - **Lava hard-block** — lava is ALWAYS rejected, regardless of
 *     [MovementContext.avoidHazards]. The `avoidHazards = false` flag is for edge
 *     cases like pathing through fire with Fire Resistance, but lava is a hard no
 *     even with Fire Resistance because the player is fully submerged and sinks.
 *
 *   - **Diagonal corner-cutting** — when moving diagonally (dx≠0 && dz≠0), at least
 *     one of the two orthogonal "corner" cells at the same Y must be passable OR
 *     swimmable. If both are solid, the diagonal is rejected (would clip through
 *     a wall). This mirrors [DiagonalMovement]'s rule but extended to water.
 *
 *   - **Vertical diagonal corner cutting** — for true 3D diagonals (dy≠0 AND
 *     dx≠0 AND dz≠0), the cell at (dx, 0, dz) at both source-Y and dest-Y must
 *     be passable/swimmable. Prevents clipping through floor/ceiling corners.
 *
 * The executor ([org.cobalt.pathfinder.executor.PathingState]) handles the
 * physical key presses:
 *   - Hold sprint + W for sprint-swim thrust along the look direction.
 *   - Hold jump on top of sprint + W to ascend (sprint-swim-up is the fastest ascent).
 *   - For diving, just sprint + W with downward pitch (sprint-swim-down is ~3× faster
 *     than shift-sinking).
 *   - Locking rotation tracks the spline target precisely to prevent spin-out.
 */
class SwimMovement : IMovement {

  override fun expand(ctx: MovementContext, x: Int, y: Int, z: Int, results: MutableList<MovementResult>) {
    if (!ctx.allowSwim) return

    val srcFeet = ctx.classify(x, y, z)
    val srcHead = ctx.classify(x, y + 1, z)
    val srcInWater = srcFeet.swimmable || srcHead.swimmable
    // Dive-entry: allow expansion from a dry position when any downward neighbour is
    // water. This tags the dive as SWIM (fast sprint-swim-down) instead of FALL (slow).
    val srcCanDiveEntry = !srcInWater && srcFeet.passable && srcHead.passable
    if (!srcInWater && !srcCanDiveEntry) return

    // Iterate all 26 neighbours (dx, dy, dz) ∈ {-1,0,1}³ \ {(0,0,0)}.
    for (dy in -1..1) {
      for (dx in -1..1) {
        for (dz in -1..1) {
          if (dx == 0 && dy == 0 && dz == 0) continue
          // For dive-entry sources, only allow downward moves (dy < 0). Horizontal
          // moves from a dry position are TraverseMovement's job; upward moves are
          // AscendMovement's job.
          if (srcCanDiveEntry && dy >= 0) continue
          trySwim(ctx, x, y, z, dx, dy, dz, srcCanDiveEntry, results)
        }
      }
    }
  }

  @Suppress("CognitiveComplexMethod", "LongMethod", "ReturnCount")
  private fun trySwim(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dy: Int, dz: Int,
    srcCanDiveEntry: Boolean,
    results: MutableList<MovementResult>,
  ) {
    val nx = x + dx
    val ny = y + dy
    val nz = z + dz

    val destFeet = ctx.classify(nx, ny, nz)
    val destHead = ctx.classify(nx, ny + 1, nz)
    val destGround = ctx.classify(nx, ny - 1, nz)

    // ── Lava hard-block ────────────────────────────────────────────────────────
    // Lava is always fatal regardless of avoidHazards. Fire/cactus/etc. are
    // configurable via avoidHazards, but lava is a hard no.
    if (destFeet.isLava || destHead.isLava) return

    // ── Hazard check ──────────────────────────────────────────────────────────
    // Non-lava hazards (fire, cactus, wither rose, magma) are avoided when configured.
    if (ctx.avoidHazards && (destFeet.hazard || destHead.hazard || destGround.hazard)) return

    // ── Destination validity ──────────────────────────────────────────────────
    val destIsWater = destFeet.swimmable
    // A dry dive-entry must actually enter water. Previously it could select a
    // lower dry floor as a "land vault", marking an ordinary descent as SWIM and
    // making the executor use swim controls on land. Keep genuine water exits
    // valid, including a shore that sits one block below the water's surface.
    val destIsLandVault = !srcCanDiveEntry &&
      destFeet.passable && !destFeet.swimmable && destGround.standable
    if (!destIsWater && !destIsLandVault) return

    // Head cell must be passable or swimmable (body fits).
    if (!destHead.passable && !destHead.swimmable) return

    // ── Corner-cutting checks (diagonals only) ────────────────────────────────
    if (!checkCornerCutting(ctx, x, y, z, dx, dy, dz, ny)) return

    // ── Cost calculation ──────────────────────────────────────────────────────
    // Include source-cell slowdown so leaving a kelp bed or soul-sand-underwater
    // cell is properly costed (the player has to fight the source cell's drag too).
    val srcFeetInfo = ctx.classify(x, y, z)
    val srcHeadInfo = ctx.classify(x, y + 1, z)
    val cost = computeCost(ctx, dx, dy, dz, srcFeetInfo, srcHeadInfo, destFeet, destHead, destIsLandVault)

    results.add(MovementResult().apply {
      set(nx, ny, nz, cost, MovementType.SWIM)
    })
  }

  /**
   * Diagonal corner-cutting check. For horizontal diagonals (dx≠0 && dz≠0), the two
   * orthogonal cells at source-Y must not both be solid walls. For vertical diagonals
   * (dy≠0 && horizontal diagonal), the destination-Y corners are also checked.
   */
  private fun checkCornerCutting(
    ctx: MovementContext,
    x: Int, y: Int, z: Int,
    dx: Int, dy: Int, dz: Int,
    ny: Int,
  ): Boolean {
    val isHorizDiag = dx != 0 && dz != 0
    if (!isHorizDiag) return true

    val isVertDiag = dy != 0

    // Source-Y corners.
    val c1 = ctx.classify(x + dx, y, z)
    val c2 = ctx.classify(x, y, z + dz)
    val c1Blocked = !c1.passable && !c1.swimmable && !c1.standable
    val c2Blocked = !c2.passable && !c2.swimmable && !c2.standable
    if (c1Blocked && c2Blocked) return false

    // Destination-Y corners for vertical diagonals.
    if (isVertDiag) {
      val d1 = ctx.classify(x + dx, ny, z)
      val d2 = ctx.classify(x, ny, z + dz)
      val d1Blocked = !d1.passable && !d1.swimmable && !d1.standable
      val d2Blocked = !d2.passable && !d2.swimmable && !d2.standable
      if (d1Blocked && d2Blocked) return false
    }
    return true
  }

  /**
   * Compute the movement cost from (x,y,z) to (x+dx, y+dy, z+dz).
   *
   * Cost = dist × verticalMult × waterSlowdown × bubbleMult + vaultSurcharge
   *
   * - dist: Euclidean distance (1.0 cardinal, 1.414 edge, 1.732 corner)
   * - verticalMult: 1.7 ascend / 0.7 descend / 1.0 horizontal
   * - waterSlowdown: max of source + dest feet/head cells, adjusted by Depth Strider
   *   multiplier, with a 0.6× surface-sprint discount for horizontal surface swimming
   * - bubbleMult: 0.5 / 1.0 / 1.5 depending on bubble column alignment
   * - vaultSurcharge: +0.5 for water-to-land vault
   */
  private fun computeCost(
    ctx: MovementContext,
    dx: Int, dy: Int, dz: Int,
    srcFeet: TerrainInfo,
    srcHead: TerrainInfo,
    destFeet: TerrainInfo,
    destHead: TerrainInfo,
    destIsLandVault: Boolean,
  ): Double {
    // Base Euclidean distance.
    val dist = sqrt((dx * dx + dy * dy + dz * dz).toDouble())

    // Vertical cost multiplier.
    val verticalMult = when {
      dy > 0 -> 1.7  // ascend: slow (fighting buoyancy)
      dy < 0 -> 0.7  // descend: gravity-assisted (sprint-swim-down is fast)
      else -> 1.0    // horizontal
    }

    // Water slowdown — consider BOTH source and destination cells so leaving a
    // kelp bed or soul-sand-underwater cell is properly costed. The player has to
    // fight the source cell's drag to leave AND the destination cell's drag to enter.
    val rawSlowdown = maxOf(
      srcFeet.slowdownFactor,
      srcHead.slowdownFactor,
      destFeet.slowdownFactor,
      destHead.slowdownFactor,
      1.0,
    )
    val waterSlowdown = ctx.adjustWaterSlowdown(rawSlowdown)

    // Surface sprint-swim discount: sprint-swimming AT the surface (feet in water,
    // head in air) is ~2× faster than submerged swimming in vanilla MC. Apply a
    // 0.6× discount for horizontal surface moves to reflect this.
    val isSurfaceSwim = destFeet.swimmable && destHead.passable && !destHead.swimmable
    val surfaceDiscount = if (isSurfaceSwim && dy == 0) 0.6 else 1.0

    // Land-vault surcharge: pulling yourself out of water onto land is a small
    // extra animation.
    val vaultSurcharge = if (destIsLandVault) 0.5 else 0.0

    // Bubble column discount/penalty.
    val bubbleDir = destFeet.bubbleColumnDir
    val bubbleMult = when {
      bubbleDir == 0 -> 1.0
      dy > 0 && bubbleDir > 0 -> 0.5  // riding an UP column upward = cheap
      dy < 0 && bubbleDir < 0 -> 0.5  // riding a DOWN column downward = cheap
      dy > 0 && bubbleDir < 0 -> 1.5  // fighting a DOWN column upward = expensive
      dy < 0 && bubbleDir > 0 -> 1.5  // fighting an UP column downward = expensive
      else -> 1.0                      // horizontal through a column = neutral
    }

    return dist * verticalMult * waterSlowdown * surfaceDiscount * bubbleMult + vaultSurcharge
  }
}
