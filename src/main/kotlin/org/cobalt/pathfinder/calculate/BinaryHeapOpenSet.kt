package org.cobalt.pathfinder.calculate

/**
 * Min-heap of [PathNode]s ordered by [PathNode.totalCost].
 *
 * Hand-rolled (instead of `PriorityQueue`) for two reasons:
 *  1. `PathNode.heapPosition` lets us do O(log n) decrease-key by updating the node in-place
 *     rather than removing and re-inserting. This is a major win on dense graphs.
 *  2. No autoboxing — nodes are stored as a raw `Array<PathNode?>`, not `Queue<PathNode>`.
 *
 * Not thread-safe. The A* pathfinder runs on a single worker thread; the heap is local
 * to that thread.
 */
class BinaryHeapOpenSet(initialCapacity: Int = 256) {

  private var heap: Array<PathNode?> = arrayOfNulls(initialCapacity)
  private var size: Int = 0

  val isEmpty: Boolean
    get() = size == 0

  fun insert(node: PathNode) {
    if (size == heap.size) {
      heap = heap.copyOf(heap.size * 2)
    }
    val pos = size++
    heap[pos] = node
    node.heapPosition = pos
    siftUp(pos)
  }

  /**
   * If [node] is currently in the heap with a higher `totalCost`, fix its position.
   * Returns true iff the node's position in the heap was actually updated.
   */
  fun decreaseKey(node: PathNode) {
    val pos = node.heapPosition
    if (pos < 0 || pos >= size || heap[pos] !== node) {
      // Node isn't in the heap (or index is stale). Just insert it.
      insert(node)
      return
    }
    siftUp(pos)
  }

  /** Remove and return the lowest-cost node, or null if empty. */
  fun poll(): PathNode? {
    if (size == 0) return null
    val top = heap[0]!!
    val last = heap[--size]!!
    heap[size] = null
    top.heapPosition = -1
    if (size > 0) {
      heap[0] = last
      last.heapPosition = 0
      siftDown(0)
    }
    return top
  }

  private fun siftUp(posInput: Int) {
    var pos = posInput
    val item = heap[pos]!!
    while (pos > 0) {
      val parentPos = (pos - 1) ushr 1
      val parent = heap[parentPos]!!
      if (parent.totalCost <= item.totalCost) break
      heap[pos] = parent
      parent.heapPosition = pos
      pos = parentPos
    }
    heap[pos] = item
    item.heapPosition = pos
  }

  private fun siftDown(posInput: Int) {
    var pos = posInput
    val item = heap[pos]!!
    val half = size ushr 1
    while (pos < half) {
      var childPos = (pos shl 1) + 1
      var child = heap[childPos]!!
      val rightPos = childPos + 1
      if (rightPos < size) {
        val right = heap[rightPos]!!
        if (right.totalCost < child.totalCost) {
          childPos = rightPos
          child = right
        }
      }
      if (item.totalCost <= child.totalCost) break
      heap[pos] = child
      child.heapPosition = pos
      pos = childPos
    }
    heap[pos] = item
    item.heapPosition = pos
  }

  fun clear() {
    for (i in 0 until size) {
      heap[i]?.heapPosition = -1
      heap[i] = null
    }
    size = 0
  }
}
