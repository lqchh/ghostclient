package org.cobalt.pathfinder.calculate

import kotlin.time.Duration
import kotlin.time.TimeSource
import org.cobalt.pathfinder.goal.GoalEntity
import org.cobalt.pathfinder.goal.IGoal
import org.cobalt.pathfinder.movement.IMovement
import org.cobalt.pathfinder.movement.MovementContext
import org.cobalt.pathfinder.spline.CatmullRomSpline
import org.cobalt.pathfinder.world.BlockSampler
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap

/**
 * A* pathfinder over a 3D block grid.
 *
 * Features:
 *  - **Async-friendly.** Designed to be called from a worker thread. The [BlockSampler]
 *    is the only thing that touches the live world, and it does so non-blockingly.
 *  - **Time- and node-budgeted.** Aborts and returns the best partial path if either
 *    budget is exceeded. The "best partial path" is the path to the lowest-heuristic
 *    node explored, which is at least closer to the goal than the start.
 *  - **Memory-light.** Uses [Long2ObjectOpenHashMap] for the closed set (no boxing),
 *    and a hand-rolled [BinaryHeapOpenSet] for the open set (in-place decrease-key).
 *
 * Output: a [Path] containing the raw A* nodes AND a pre-built Catmull-Rom spline
 * for the executor to follow.
 *
 * @param startXyz Start position (player's feet block).
 * @param goal Goal to reach.
 * @param ctx Movement context (carries the [BlockSampler] + config flags).
 * @param movements List of [IMovement] strategies that expand neighbours.
 * @param timeBudgetMs Soft wall-clock budget. Defaults to 200ms (Thorough mode).
 * @param nodeBudget Hard cap on closed-set size. Defaults to 300k (Thorough mode).
 * @param returnBestNode If true and the search fails, returns the best partial path
 *   instead of null. If false, returns null on failure.
 */
class AStarPathfinder(
  private val startX: Int,
  private val startY: Int,
  private val startZ: Int,
  private val goal: IGoal,
  private val ctx: MovementContext,
  private val movements: List<IMovement>,
  private val timeBudgetMs: Long = 200L,
  private val nodeBudget: Int = 300_000,
  private val returnBestNode: Boolean = true,
) {

  /** Run the search. Returns null on failure (unless [returnBestNode] is true). */
  @Suppress("CognitiveComplexMethod", "LongMethod", "NestedBlockDepth", "ReturnCount")
  fun findPath(): Path? {
    val mark = TimeSource.Monotonic.markNow()
    val closed = Long2ObjectOpenHashMap<PathNode>(4096)
    val open = BinaryHeapOpenSet(4096)
    val expandBuffer = ArrayList<MovementResult>(16)

    // Snapshot the goal position (for dynamic goals, freeze the position at search start).
    if (goal is GoalEntity) {
      goal.snapshot()
    }

    val startNode = PathNode.at(startX, startY, startZ).apply {
      costSoFar = 0.0
      costToEnd = goal.heuristic(startX, startY, startZ)
      recomputeTotal()
      type = MovementType.WALK
    }
    closed[startNode.key] = startNode
    open.insert(startNode)

    // Track the best partial-path node (lowest heuristic) for fallback.
    var bestPartial: PathNode = startNode
    var bestPartialH = startNode.costToEnd

    var nodesExpanded = 0
    val deadlineNanos = timeBudgetMs * 1_000_000

    while (!open.isEmpty) {
      // Time budget check.
      if (mark.elapsedNow().inWholeNanoseconds >= deadlineNanos) {
        return buildResult(bestPartial, mark, partial = true)
      }
      // Node budget check.
      if (nodesExpanded >= nodeBudget) {
        return buildResult(bestPartial, mark, partial = true)
      }

      val current = open.poll() ?: break

      // Skip redundant re-expansion: if this node was already expanded at an
      // equal-or-lower cost, its neighbours have already been generated at a
      // cost no worse than what we'd produce now. This happens when a node is
      // re-opened via BinaryHeapOpenSet.decreaseKey's insert-fallback path
      // (the node was already polled once, then a cheaper route was found and
      // it was re-inserted). Without this check, the cheaper re-insert would
      // trigger a full neighbour expansion that mostly just re-issues
      // decreaseKey calls — wasted work on long paths.
      if (!current.expandedCost.isNaN() && current.expandedCost <= current.costSoFar) {
        continue
      }
      current.expandedCost = current.costSoFar
      nodesExpanded++

      // Goal test.
      if (goal.isAtGoal(current.x, current.y, current.z)) {
        return buildResult(current, mark, partial = false)
      }

      // Track best partial.
      if (current.costToEnd < bestPartialH) {
        bestPartialH = current.costToEnd
        bestPartial = current
      }

      // Expand neighbours.
      expandBuffer.clear()
      for (movement in movements) {
        movement.expand(ctx, current.x, current.y, current.z, expandBuffer)
      }

      for (result in expandBuffer) {
        val key = PathNode.hashKey(result.x, result.y, result.z)
        val existing = closed[key]

        if (existing == null) {
          // New node.
          val newCost = current.costSoFar + result.cost
          val node = PathNode(
            key = key,
            x = result.x, y = result.y, z = result.z,
            costSoFar = newCost,
            costToEnd = goal.heuristic(result.x, result.y, result.z),
            type = result.type,
            parent = current,
          )
          node.recomputeTotal()
          closed[key] = node
          open.insert(node)
        } else {
          // Existing node — decrease-key if this route is cheaper.
          val newCost = current.costSoFar + result.cost
          if (newCost < existing.costSoFar) {
            existing.costSoFar = newCost
            existing.parent = current
            existing.type = result.type
            existing.recomputeTotal()
            if (existing.heapPosition >= 0) {
              open.decreaseKey(existing)
            } else {
              open.insert(existing)
            }
          }
        }
      }
    }

    // Open set exhausted without reaching goal.
    return if (returnBestNode && bestPartial !== startNode) {
      buildResult(bestPartial, mark, partial = true)
    } else {
      null
    }
  }

  /** Build a [Path] by walking parents from [end] back to the start. */
  private fun buildResult(end: PathNode, mark: TimeSource.Monotonic.ValueTimeMark, partial: Boolean): Path {
    val nodes = ArrayList<PathNode>()
    var node: PathNode? = end
    while (node != null) {
      nodes.add(node)
      node = node.parent
    }
    nodes.reverse()

    // Build the spline control points (block centres).
    val controlPoints = nodes.map { n ->
      net.minecraft.world.phys.Vec3(n.x + 0.5, n.y + 0.5, n.z + 0.5)
    }
    val spline = CatmullRomSpline(controlPoints)

    val elapsed: Duration = mark.elapsedNow()
    return Path(
      nodes = nodes,
      spline = spline,
      goal = goal,
      timeElapsed = elapsed,
      partial = partial,
    )
  }
}
