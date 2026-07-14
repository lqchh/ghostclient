package org.cobalt.pathfinder.calculate

/**
 * What kind of physical action a path node represents.
 *
 * The executor uses this to decide which keys to press and how aggressively to drive
 * the player. For example, ASCEND nodes get a jump key, FLY nodes get jump/shift
 * based on vertical delta, PARKOUR nodes need a running jump start.
 */
enum class MovementType {

  /** Flat walk on solid ground. */
  WALK,

  /** Walk up a stair or slab block (no jump needed). */
  STAIR,

  /** Step up exactly 1 block (jump). */
  ASCEND,

  /** Step down exactly 1 block (fall). */
  DESCEND,

  /** Fall off a ledge and drop up to N blocks to a safe landing. */
  FALL,

  /** Sprint-jump across a gap of 1-4 blocks. */
  PARKOUR,

  /** Wade through shallow water (1-deep source water, feet on solid ground). */
  WATER,

  /**
   * Swim through water in any of the 26 directions (6 face + 12 edge + 8 corner).
   * Used for deep water where the player is fully submerged or surface-swimming.
   * The executor derives vertical intent (up/down/level) from the segment's dy.
   */
  SWIM,

  /** Climb up or down a ladder / vine / scaffolding. */
  CLIMB,

  /** Creative flight, 3D traversal. */
  FLY,
}

/**
 * A single node in the A* search graph.
 *
 * Designed to be allocation-light: position is stored as three `Int`s, the parent is
 * a direct reference (no optional/nullable wrapping cost), and `heapPosition` is mutated
 * in-place by the binary heap rather than re-allocating wrapper objects.
 *
 * Hashing is by packed long key (see [hashKey]) so nodes can be stored in a
 * `Long2ObjectOpenHashMap` for O(1) closed-set lookup.
 */
class PathNode(

  /** Packed position key (see [hashKey]). */
  val key: Long,

  val x: Int,
  val y: Int,
  val z: Int,

  /** Cost from the start node to this node (g score). */
  var costSoFar: Double = 0.0,

  /** Heuristic estimate from this node to the goal (h score). */
  var costToEnd: Double = 0.0,

  /** `costSoFar + costToEnd` (f score). Cached because it's read on every heap comparison. */
  var totalCost: Double = 0.0,

  /** Current index in [BinaryHeapOpenSet], or -1 if not in the heap. */
  var heapPosition: Int = -1,

  /** What kind of movement was used to reach this node. The executor uses this to drive keys. */
  var type: MovementType = MovementType.WALK,

  /** The node we came from. Null for the start node. */
  var parent: PathNode? = null,

  /**
   * The `costSoFar` at which this node was last expanded (popped from the open set and
   * had its neighbours generated). Used by the A* loop to skip redundant re-expansions
   * when a node is re-opened with a lower cost: if the current `costSoFar` is not lower
   * than `expandedCost`, the expansion is skipped because the neighbours were already
   * generated at an equal-or-better cost.
   *
   * `NaN` means "never expanded".
   */
  var expandedCost: Double = Double.NaN,
) {

  /** Recompute [totalCost] after either g or h is updated. */
  fun recomputeTotal() {
    totalCost = costSoFar + costToEnd
  }

  override fun toString(): String = "($x, $y, $z) g=$costSoFar h=$costToEnd f=$totalCost"

  companion object {

    /** Pack (x, y, z) into a single long. Y is allotted 12 bits (4096 blocks of vertical range). */
    fun hashKey(x: Int, y: Int, z: Int): Long {
      // x: 26 bits signed (±33M, plenty), z: 26 bits signed, y: 12 bits signed (±2048).
      // Pack: (x & 0x3FFFFFF) | ((z & 0x3FFFFFF) << 26) | ((y & 0xFFF) << 52)
      val xp = x.toLong() and 0x3FFFFFF
      val zp = z.toLong() and 0x3FFFFFF
      val yp = y.toLong() and 0xFFF
      return xp or (zp shl 26) or (yp shl 52)
    }

    /** Create a node at (x, y, z) with the hash key pre-computed. */
    fun at(x: Int, y: Int, z: Int): PathNode {
      return PathNode(hashKey(x, y, z), x, y, z)
    }
  }
}
