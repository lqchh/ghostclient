package org.cobalt.pathfinder.movement

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.world.level.block.state.BlockState
import org.cobalt.pathfinder.world.BlockSampler
import org.cobalt.pathfinder.world.TerrainClassifier
import org.cobalt.pathfinder.world.TerrainClassifier.TerrainInfo

/**
 * Snapshot of world state for one A* run. Built once on the worker thread, then passed
 * to every movement. Avoids re-reading the world for the same player position.
 *
 * The [sampler] is the only stateful field on the world side — it caches the last chunk.
 * The [classifyCache] is a per-run LRU-ish map of block position → [TerrainInfo], which
 * eliminates the redundant `classify()` calls that happen when neighbouring A* nodes
 * touch the same cells (extremely common: each cell is touched by up to 26 neighbour
 * expansions).
 *
 * All other fields are read-only or pure config.
 */
class MovementContext(

  /** Read-only fast block sampler over the live client level. */
  val sampler: BlockSampler,

  /** The terrain classifier — pure, no state. */
  val classifier: TerrainClassifier = TerrainClassifier,

  /** Whether fly movements are allowed (player may fly + config allows fly). */
  val allowFly: Boolean = false,

  /** Whether parkour (gap jumps) are allowed. */
  val allowParkour: Boolean = true,

  /** Whether swimming through water is allowed. */
  val allowWater: Boolean = true,

  /** Whether deep-water omnidirectional swimming is allowed (MovementType.SWIM). */
  val allowSwim: Boolean = true,

  /** Whether hazard blocks (lava, fire, cactus) should be treated as impassable. */
  val avoidHazards: Boolean = true,

  /**
   * Multiplier applied to the water slowdown factor in swim cost calculations.
   *
   * `1.0` = no adjustment (full vanilla water drag, slowdown 2.0).
   * `0.0` = water treated as full speed (slowdown 1.0).
   *
   * Derived from the player's Depth Strider enchantment level by
   * [org.cobalt.pathfinder.executor.CalculatingState]: each level of Depth Strider
   * reduces the multiplier by `1/3`, so DS III → multiplier 0.0. This makes the
   * pathfinder prefer water routes for players who actually swim fast, instead of
   * detouring around rivers for unenchanted players.
   *
   * The SwimMovement applies this as: `adjustedSlowdown = 1.0 + (rawSlowdown - 1.0) * multiplier`.
   */
  val waterSlowdownMultiplier: Double = 1.0,
) {

  /**
   * Per-run cache of `classify()` results, keyed by packed block position.
   *
   * Without this cache, every `classify()` call walks ~15 `instanceof` checks in
   * [TerrainClassifier.classifyImpl]. On a 300k-node water path with 26-neighbour
   * expansion and 3–7 classify calls per neighbour, that's tens of millions of
   * redundant `instanceof` chains — many hitting the same cells repeatedly (the
   * feet cell of node N is the head cell of node N-1, the ground cell of node N+1,
   * and a corner cell of four diagonal neighbours).
   *
   * The cache is sized to the expected search volume and never cleared mid-search
   * (positions don't change during a single A* run). Memory cost is ~50 bytes ×
   * cache size; for a 100k-entry cache that's ~5 MB, acceptable for a short-lived
   * worker-thread allocation.
   */
  private val classifyCache: Long2ObjectOpenHashMap<TerrainInfo> = Long2ObjectOpenHashMap(8192)

  /** Convenience accessor for the sampler. */
  fun getBlock(x: Int, y: Int, z: Int): BlockState = sampler.get(x, y, z)

  /** Convenience: classify a block state (uncached — for one-off lookups). */
  fun classify(state: BlockState): TerrainInfo = classifier.classify(state)

  /**
   * Convenience: classify the block at (x, y, z), with per-run caching.
   *
   * This is the hot-path method used by every movement's `expand()`. The cache hit
   * rate is typically >80% on dense water paths because cells are shared between
   * many neighbour expansions.
   */
  fun classify(x: Int, y: Int, z: Int): TerrainInfo {
    val key = packPos(x, y, z)
    val cached = classifyCache.get(key)
    if (cached != null) return cached
    val info = classifier.classify(sampler.get(x, y, z))
    classifyCache.put(key, info)
    return info
  }

  /** Convenience: classifier check (cached). */
  fun passable(x: Int, y: Int, z: Int): Boolean = classify(x, y, z).passable

  /** Convenience: classifier check (cached). */
  fun standable(x: Int, y: Int, z: Int): Boolean = classify(x, y, z).standable

  /** Convenience: classifier check (cached). */
  fun bodyClear(x: Int, y: Int, z: Int): Boolean =
    classify(x, y, z).passable && classify(x, y + 1, z).passable

  /** Convenience: classifier check (cached). */
  fun walkable(x: Int, y: Int, z: Int): Boolean {
    val feet = classify(x, y, z)
    val head = classify(x, y + 1, z)
    val ground = classify(x, y - 1, z)
    return feet.passable && head.passable && (ground.standable || ground.swimmable)
  }

  /** Convenience: cost factor. */
  fun costFactorAt(x: Int, y: Int, z: Int): Double {
    val ground = classify(x, y - 1, z)
    val feet = classify(x, y, z)
    return maxOf(ground.slowdownFactor, feet.slowdownFactor)
  }

  /**
   * Adjust a raw water slowdown factor by the player's Depth Strider multiplier.
   * `1.0 + (raw - 1.0) * multiplier` — so multiplier 1.0 leaves the slowdown
   * unchanged, multiplier 0.0 collapses it to 1.0 (full speed).
   */
  fun adjustWaterSlowdown(raw: Double): Double =
    1.0 + (raw - 1.0) * waterSlowdownMultiplier

  companion object {
    /** Pack (x, y, z) into a long for cache keying. Matches PathNode.hashKey's bit layout. */
    fun packPos(x: Int, y: Int, z: Int): Long {
      val xp = x.toLong() and 0x3FFFFFF
      val zp = z.toLong() and 0x3FFFFFF
      val yp = y.toLong() and 0xFFF
      return xp or (zp shl 26) or (yp shl 52)
    }
  }
}
