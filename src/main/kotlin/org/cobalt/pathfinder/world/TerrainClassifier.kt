package org.cobalt.pathfinder.world

import net.minecraft.world.level.block.AirBlock
import net.minecraft.world.level.block.BaseFireBlock
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.BubbleColumnBlock
import net.minecraft.world.level.block.CactusBlock
import net.minecraft.world.level.block.CampfireBlock
import net.minecraft.world.level.block.CarpetBlock
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.FenceBlock
import net.minecraft.world.level.block.FenceGateBlock
import net.minecraft.world.level.block.KelpBlock
import net.minecraft.world.level.block.KelpPlantBlock
import net.minecraft.world.level.block.LadderBlock
import net.minecraft.world.level.block.LeavesBlock
import net.minecraft.world.level.block.MagmaBlock
import net.minecraft.world.level.block.SeagrassBlock
import net.minecraft.world.level.block.SlabBlock
import net.minecraft.world.level.block.SnowLayerBlock
import net.minecraft.world.level.block.StairBlock
import net.minecraft.world.level.block.TallSeagrassBlock
import net.minecraft.world.level.block.TrapDoorBlock
import net.minecraft.world.level.block.VineBlock
import net.minecraft.world.level.block.WallBlock
import net.minecraft.world.level.block.WitherRoseBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.Half
import net.minecraft.world.level.block.state.properties.SlabType
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.material.Fluids
import net.minecraft.world.level.pathfinder.PathComputationType

/**
 * Terrain classification result. Pure data — queried by the movements when deciding
 * whether a position is passable, standable, and at what cost.
 *
 * The classifier is a singleton [object] (no state) so it can be shared freely across
 * threads. Each query takes a [BlockState] and returns a fresh [TerrainInfo]; the
 * classifier itself caches nothing (caching is the [BlockSampler]'s job).
 */
object TerrainClassifier {

  /**
   * Per-block terrain descriptor.
   *
   *  - [passable]: the player's body can occupy this block (no collision).
   *  - [standable]: the player can stand on top of this block (full-cube collision, or
   *    special-case partial blocks like farmland / soul sand / stairs top step).
   *  - [climbable]: vines / ladders / scaffolding — the player can move vertically through it.
   *  - [swimmable]: a water source block the player can swim through.
   *  - [hazard]: the block damages the player on contact (lava, fire, cactus, wither rose, magma).
   *  - [slowdownFactor]: multiplier on movement cost. 1.0 = normal speed, 0.5 = ice (faster),
   *    2.0 = soul sand (slower), 50.0 = hazard (heavily penalised but allowed if no alternative).
   *  - [fenceLike]: 1.5-block-tall obstacles that cannot be jumped over (fences, walls, gates).
   *    The pathfinder treats these as impassable without parkour/scaffold.
   *  - [stairLike]: stairs/sabs the player can walk up without a jump (cost same as flat).
   *  - [isDoor]: doors/gates the executor can open via right-click.
   */
  data class TerrainInfo(
    val passable: Boolean = false,
    val standable: Boolean = false,
    val climbable: Boolean = false,
    val swimmable: Boolean = false,
    val hazard: Boolean = false,
    val slowdownFactor: Double = 1.0,
    val fenceLike: Boolean = false,
    val stairLike: Boolean = false,
    val isDoor: Boolean = false,
    /**
     * Hard-block flag for lava. Lava is always fatal to path through regardless of
     * [org.cobalt.pathfinder.movement.MovementContext.avoidHazards] — the `avoidHazards = false`
     * config is meant for edge cases like pathing through fire with Fire Resistance, but lava
     * is a hard no even with Fire Resistance because the player is fully submerged and sinks.
     *
     * SwimMovement checks this flag directly and rejects the move.
     */
    val isLava: Boolean = false,
    /**
     * Bubble column push direction.
     *
     *  +1 → UP bubble column (soul sand below) — pushes the player upward.
     *  -1 → DOWN bubble column (magma block below) — drags the player downward.
     *   0 → not a bubble column (or stationary water).
     *
     * The swim movement uses this to discount favourable-direction moves and
     * penalise moves that fight the current.
     */
    val bubbleColumnDir: Int = 0,
  )

  /** Sentinel for an empty (air-like) block. */
  val AIR: TerrainInfo = TerrainInfo(passable = true, standable = false)

  /** Sentinel for a generic full-cube solid block. */
  val SOLID: TerrainInfo = TerrainInfo(passable = false, standable = true)

  /** Cache-friendly entry point: classify a block state. */
  @Suppress("CognitiveComplexMethod", "LongMethod", "ReturnCount")
  fun classify(state: BlockState): TerrainInfo {
    // Defensive: any property-read crash falls back to "treat as solid" rather than
    // killing the A* worker thread. The pathfinder will simply route around the block.
    return try {
      classifyImpl(state)
    } catch (_: Exception) {
      SOLID
    }
  }

  @Suppress("CognitiveComplexMethod", "LongMethod", "ReturnCount")
  private fun classifyImpl(state: BlockState): TerrainInfo {
    val block = state.block

    // 1. Air / empty
    if (block is AirBlock) return AIR

    // 2. Hazards — penalised but technically passable. Player should avoid if possible.
    if (isHazardBlock(state)) {
      return TerrainInfo(
        passable = true,
        standable = false,
        hazard = true,
        slowdownFactor = 50.0,
      )
    }

    // 3. Water — swimmable if source, impassable if flowing.
    val fluid = state.fluidState
    if (!fluid.isEmpty) {
      val isSource = fluid.type == Fluids.WATER || fluid.type == Fluids.LAVA ||
        fluid.amount >= 8
      val isLava = fluid.type == Fluids.LAVA || fluid.type == Fluids.FLOWING_LAVA

      return when {
        isLava -> TerrainInfo(
          passable = true,
          standable = false,
          hazard = true,
          isLava = true,
          slowdownFactor = 100.0,
        )

        // Full source block — the ideal swim medium.
        isSource -> TerrainInfo(
          passable = true,
          standable = false,
          swimmable = true,
          slowdownFactor = 2.0,
        )

        // Flowing water (partial source, amount < 8). Still swimmable — the player can
        // swim through streams, waterfalls, and partially-filled oceans. Marked with a
        // slightly higher slowdown to reflect turbulent flow vs still source water.
        // (Previously this was impassable, which blocked the pathfinder from routing
        // through any non-source ocean cell — a major issue in vanilla oceans where
        // flowing water is common near shores and underwater ruins.)
        else -> TerrainInfo(
          passable = true,
          standable = false,
          swimmable = true,
          slowdownFactor = 2.5,
        )
      }
    }

    // 4. Fence-like — impassable to walk through, must parkour over or use a gate.
    if (block is FenceBlock || block is WallBlock) {
      return TerrainInfo(
        passable = false,
        standable = true,
        fenceLike = true,
        slowdownFactor = 1.0,
      )
    }

    // 5. Doors / fence gates — passable if open or openable. Iron doors are not openable.
    if (block is FenceGateBlock) {
      val open = state.getValue(FenceGateBlock.OPEN)
      return TerrainInfo(
        passable = open,
        standable = false,
        isDoor = true,
        slowdownFactor = 1.0,
      )
    }
    if (block is DoorBlock) {
      val open = state.getValue(DoorBlock.OPEN)
      return TerrainInfo(
        passable = open,
        standable = false,
        isDoor = block != Blocks.IRON_DOOR,
        slowdownFactor = 1.0,
      )
    }

    // 6. Stairs / slabs — walkable up without a jump.
    //    Stairs use the HALF property (TOP/BOTTOM); slabs use the TYPE property
    //    (TOP/BOTTOM/DOUBLE). They're different properties, so check separately.
    if (block is StairBlock) {
      val top = state.getValue(BlockStateProperties.HALF) == Half.TOP
      // Top stairs block the body but are standable from below.
      return if (top) {
        TerrainInfo(passable = false, standable = true, slowdownFactor = 1.0)
      } else {
        TerrainInfo(passable = false, standable = true, stairLike = true, slowdownFactor = 1.0)
      }
    }
    if (block is SlabBlock) {
      val type = state.getValue(SlabBlock.TYPE)
      // Top slabs block the body; double slabs are full cubes; bottom slabs are walkable-up.
      return when (type) {
        SlabType.TOP ->
          TerrainInfo(passable = false, standable = true, slowdownFactor = 1.0)
        SlabType.DOUBLE ->
          TerrainInfo(passable = false, standable = true, slowdownFactor = 1.0)
        SlabType.BOTTOM ->
          TerrainInfo(passable = false, standable = true, stairLike = true, slowdownFactor = 1.0)
      }
    }

    // 7. Speed-modifying blocks — passable but costlier.
    if (block == Blocks.SOUL_SAND || block == Blocks.MUD ||
        block == Blocks.HONEY_BLOCK || block == Blocks.SLIME_BLOCK) {
      return TerrainInfo(passable = false, standable = true, slowdownFactor = 2.0)
    }
    if (block == Blocks.COBWEB) {
      return TerrainInfo(passable = true, standable = false, slowdownFactor = 8.0)
    }
    if (block == Blocks.POWDER_SNOW) {
      return TerrainInfo(passable = true, standable = false, slowdownFactor = 5.0)
    }
    if (block == Blocks.SWEET_BERRY_BUSH) {
      return TerrainInfo(passable = true, standable = false, slowdownFactor = 3.0, hazard = true)
    }

    // 8. Ice — speed boost. Faster than walking.
    if (block == Blocks.ICE || block == Blocks.PACKED_ICE ||
        block == Blocks.BLUE_ICE || block == Blocks.FROSTED_ICE) {
      return TerrainInfo(passable = false, standable = true, slowdownFactor = 0.5)
    }

    // 9. Snow layers — passable if thin, standable if thick.
    if (block is SnowLayerBlock) {
      val layers = state.getValue(SnowLayerBlock.LAYERS)
      return if (layers >= 3) {
        TerrainInfo(passable = false, standable = true, slowdownFactor = 1.0)
      } else {
        TerrainInfo(passable = true, standable = false, slowdownFactor = 1.2)
      }
    }

    // 10. Carpet — passable but standable on top.
    if (block is CarpetBlock) {
      return TerrainInfo(passable = true, standable = false, slowdownFactor = 1.0)
    }

    // 11. Climbable — vines, ladders.
    if (block is LadderBlock || block is VineBlock) {
      return TerrainInfo(passable = true, standable = false, climbable = true, slowdownFactor = 1.5)
    }

    // 12. Trapdoors — passable if open.
    if (block is TrapDoorBlock) {
      val open = state.getValue(TrapDoorBlock.OPEN)
      return TerrainInfo(passable = open, standable = !open, slowdownFactor = 1.0)
    }

    // 13. Leaves — passable (slow going).
    if (block is LeavesBlock) {
      return TerrainInfo(passable = true, standable = false, slowdownFactor = 2.5)
    }

    // 13b. Underwater vegetation — kelp, seagrass, tall seagrass. These are passable
    // (the player can swim through them) but add drag. Kelp in particular is dense in
    // vanilla oceans and severely slows sprint-swim if not costed. Without this case,
    // the default branch below would mark them passable with slowdown 1.0 (same as
    // air), causing the pathfinder to route straight through kelp forests with no
    // penalty — leading to slow actual movement vs the planned cost.
    if (block is KelpBlock || block is KelpPlantBlock ||
      block is SeagrassBlock || block is TallSeagrassBlock
    ) {
      return TerrainInfo(
        passable = true,
        standable = false,
        swimmable = true,
        slowdownFactor = 1.5,
      )
    }

    // 14. Bubble columns — passable water-like blocks with a vertical push.
    //
    // The DRAG_DOWN property (true when soul sand is below → upward push,
    // false when magma block is below → downward drag) determines direction.
    // Both flavours are swimmable; the SwimMovement reads [bubbleColumnDir]
    // to apply directional cost discounts/penalties.
    if (block is BubbleColumnBlock) {
      val dragDown = state.getValue(BubbleColumnBlock.DRAG_DOWN)
      // dragDown == true  → magma below → pushes DOWN (bubbleColumnDir = -1)
      // dragDown == false → soul sand below → pushes UP (bubbleColumnDir = +1)
      val dir = if (dragDown) -1 else 1
      return TerrainInfo(
        passable = true,
        standable = false,
        swimmable = true,
        slowdownFactor = 1.5, // bubbles are slightly less draggy than still water
        bubbleColumnDir = dir,
      )
    }

    // 15. Default: use MC's pathfindable check.
    val isPathfindable = state.isPathfindable(PathComputationType.LAND)
    return if (isPathfindable) {
      // Passable but not standable — e.g. flowers, grass, rails.
      TerrainInfo(passable = true, standable = false, slowdownFactor = 1.0)
    } else {
      // Solid cube.
      TerrainInfo(passable = false, standable = true, slowdownFactor = 1.0)
    }
  }

  /** True iff the block damages the player on contact. */
  @Suppress("ReturnCount")
  private fun isHazardBlock(state: BlockState): Boolean {
    val block = state.block
    if (block is BaseFireBlock) return true
    if (block is CactusBlock) return true
    if (block is WitherRoseBlock) return true
    if (block is MagmaBlock) return true
    if (block is CampfireBlock && state.getValue(CampfireBlock.LIT)) return true
    if (block == Blocks.LAVA) return true
    if (block == Blocks.WITHER_ROSE) return true
    if (block == Blocks.END_PORTAL) return true
    if (block == Blocks.END_PORTAL_FRAME) return true
    if (block == Blocks.END_GATEWAY) return true
    if (block == Blocks.NETHER_PORTAL) return true
    return false
  }

  /** Convenience: passable at (x, y, z) in the given sampler. */
  fun isPassable(sampler: BlockSampler, x: Int, y: Int, z: Int): Boolean {
    return classify(sampler.get(x, y, z)).passable
  }

  /** Convenience: standable at (x, y, z) in the given sampler. */
  fun isStandable(sampler: BlockSampler, x: Int, y: Int, z: Int): Boolean {
    return classify(sampler.get(x, y, z)).standable
  }

  /** Convenience: both (x, y, z) and (x, y+1, z) passable — i.e. the body fits. */
  fun isBodyClear(sampler: BlockSampler, x: Int, y: Int, z: Int): Boolean {
    return classify(sampler.get(x, y, z)).passable &&
      classify(sampler.get(x, y + 1, z)).passable
  }

  /** Convenience: standable AND body clear above — a fully valid walk destination. */
  fun isWalkable(sampler: BlockSampler, x: Int, y: Int, z: Int): Boolean {
    val feet = classify(sampler.get(x, y, z))
    val head = classify(sampler.get(x, y + 1, z))
    val ground = classify(sampler.get(x, y - 1, z))
    return feet.passable && head.passable && (ground.standable || ground.swimmable)
  }

  /** Movement cost multiplier at (x, y, z) — accounts for the block under the feet. */
  fun costFactorAt(sampler: BlockSampler, x: Int, y: Int, z: Int): Double {
    val ground = classify(sampler.get(x, y - 1, z))
    val feet = classify(sampler.get(x, y, z))
    // Take the worse of the two (slow ground + slow air = slowest).
    return maxOf(ground.slowdownFactor, feet.slowdownFactor)
  }

  /** True iff the block at (x, y, z) is in a chunk the client has loaded. */
  fun isChunkLoaded(sampler: BlockSampler, x: Int, z: Int): Boolean =
    sampler.isLoaded(x, z)
}
