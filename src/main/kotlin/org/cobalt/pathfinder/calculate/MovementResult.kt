package org.cobalt.pathfinder.calculate

/**
 * Result of a single movement expansion. Movements write into this object and the
 * A* loop reads it back. We pool a single instance per source node to avoid allocations.
 *
 * The [type] field tells the executor how to physically perform the movement; the
 * [cost] field tells A* how expensive the movement is. Lower cost = preferred.
 */
class MovementResult {

  var x: Int = 0
  var y: Int = 0
  var z: Int = 0
  var cost: Double = 0.0
  var type: MovementType = MovementType.WALK

  fun reset() {
    x = 0; y = 0; z = 0; cost = 0.0; type = MovementType.WALK
  }

  fun set(x: Int, y: Int, z: Int, cost: Double, type: MovementType) {
    this.x = x; this.y = y; this.z = z
    this.cost = cost
    this.type = type
  }

  override fun toString(): String = "($x, $y, $z) cost=$cost type=$type"
}
