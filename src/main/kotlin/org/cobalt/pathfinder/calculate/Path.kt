package org.cobalt.pathfinder.calculate

import kotlin.time.Duration
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import org.cobalt.pathfinder.goal.IGoal
import org.cobalt.pathfinder.spline.CatmullRomSpline

/**
 * A finished path: a list of A* nodes plus a pre-sampled Catmull-Rom spline for the
 * executor to follow.
 *
 * The [nodes] are the raw A* output — used for rendering, debugging, and for the
 * executor to know which [MovementType] each segment uses.
 *
 * The [spline] is the densely-sampled curve the executor actually drives along. Using
 * a spline instead of straight lines between nodes gives the player's movement a
 * natural, curved feel — much more human-like than rail-straight segments.
 */
class Path(
  /** The A* nodes, in order from start to (near-)goal. */
  val nodes: List<PathNode>,
  /** Pre-sampled Catmull-Rom spline through the node centres. */
  val spline: CatmullRomSpline,
  /** The goal this path was computed for. */
  val goal: IGoal,
  /** How long the A* search took. For debug display. */
  val timeElapsed: Duration,
  /** True if the path ends short of the goal (time/node budget exhausted or blocked). */
  val partial: Boolean = false,
) {

  /** Total arc-length of the spline, in blocks. */
  val length: Double
    get() = spline.totalLength

  /** Convenience: the first node (= start position). */
  val startNode: PathNode
    get() = nodes.first()

  /** Convenience: the last node (= goal or best-partial endpoint). */
  val endNode: PathNode
    get() = nodes.last()

  /** BlockPos of the n-th node, for rendering. */
  fun nodeBlockPos(index: Int): BlockPos {
    val n = nodes[index]
    return BlockPos(n.x, n.y, n.z)
  }

  /** Centre position of the n-th node, for rendering / rotation calc. */
  fun nodeCenter(index: Int): Vec3 {
    val n = nodes[index]
    return Vec3(n.x + 0.5, n.y + 0.5, n.z + 0.5)
  }

  /**
   * Return a collision-safe swim steering point ahead of [progress].
   *
   * Catmull-Rom smoothing is useful for drawing and open terrain, but it can bow
   * through a solid corner when an A* water route makes a sharp 3D turn. Swim
   * control therefore follows raw node centres and only looks past nodes while the
   * route continues in exactly the same direction. Long straight swims stay smooth;
   * turns stop at their validated corner before changing direction.
   */
  fun swimSteeringTarget(progress: Double, minimumLookahead: Double): Vec3 {
    if (nodes.isEmpty()) return Vec3.ZERO
    if (nodes.size == 1) return nodeCenter(0)

    val sourceIndex = spline.nodeIndexAt(progress).coerceIn(0, nodes.size - 2)
    var targetIndex = sourceIndex + 1
    if (nodes[targetIndex].type != MovementType.SWIM) return nodeCenter(targetIndex)

    val source = nodes[sourceIndex]
    val firstTarget = nodes[targetIndex]
    val directionX = firstTarget.x - source.x
    val directionY = firstTarget.y - source.y
    val directionZ = firstTarget.z - source.z
    var distance = nodeCenter(sourceIndex).distanceTo(nodeCenter(targetIndex))

    while (targetIndex + 1 < nodes.size && distance < minimumLookahead) {
      val current = nodes[targetIndex]
      val next = nodes[targetIndex + 1]
      if (next.type != MovementType.SWIM ||
        next.x - current.x != directionX ||
        next.y - current.y != directionY ||
        next.z - current.z != directionZ
      ) {
        break
      }
      targetIndex++
      distance = nodeCenter(sourceIndex).distanceTo(nodeCenter(targetIndex))
    }

    return nodeCenter(targetIndex)
  }

  /** True when the next verified swim steps describe a steep descent. */
  fun isSteepSwimDescent(progress: Double, probeDistance: Double, minDrop: Double): Boolean {
    if (nodes.size < 2) return false

    val sourceIndex = spline.nodeIndexAt(progress).coerceIn(0, nodes.size - 2)
    val sourceY = nodes[sourceIndex].y.toDouble()
    var index = sourceIndex
    var distance = 0.0

    while (index + 1 < nodes.size && nodes[index + 1].type == MovementType.SWIM) {
      distance += nodeCenter(index).distanceTo(nodeCenter(index + 1))
      index++
      if (distance >= probeDistance) break
    }

    return distance > 0.0 && sourceY - nodes[index].y > minDrop
  }

  /** Index of the last node in the current uninterrupted downward swim. */
  fun swimDiveExitNodeIndex(progress: Double): Int {
    if (nodes.size < 2) return 0

    var index = spline.nodeIndexAt(progress).coerceIn(0, nodes.size - 2)
    while (index + 1 < nodes.size) {
      val current = nodes[index]
      val next = nodes[index + 1]
      if (next.type != MovementType.SWIM || next.y >= current.y) break
      index++
    }
    return index
  }

  /**
   * Return the immediate vertical swim direction at [progress], or 0 when the
   * next verified swim node also moves horizontally. Vertical water movement is
   * handled with Minecraft's dedicated descend/ascend keys rather than forward
   * swim thrust, which avoids sideways drift under ceilings and in shafts.
   */
  fun verticalSwimDirectionAt(progress: Double): Int {
    if (nodes.size < 2) return 0

    val sourceIndex = spline.nodeIndexAt(progress).coerceIn(0, nodes.size - 2)
    val source = nodes[sourceIndex]
    val destination = nodes[sourceIndex + 1]
    if (destination.type != MovementType.SWIM ||
      destination.x != source.x || destination.z != source.z
    ) {
      return 0
    }
    return (destination.y - source.y).coerceIn(-1, 1)
  }

  /** True when the immediate verified swim move drops into a lower water cell. */
  fun descendsWhileSwimmingAt(progress: Double): Boolean =
    swimVerticalDeltaAt(progress) < 0

  /** True when the immediate verified swim move rises into a higher water cell. */
  fun ascendsWhileSwimmingAt(progress: Double): Boolean =
    swimVerticalDeltaAt(progress) > 0

  private fun swimVerticalDeltaAt(progress: Double): Int {
    if (nodes.size < 2) return 0

    val sourceIndex = spline.nodeIndexAt(progress).coerceIn(0, nodes.size - 2)
    val source = nodes[sourceIndex]
    val destination = nodes[sourceIndex + 1]
    if (destination.type != MovementType.SWIM) return 0
    return (destination.y - source.y).coerceIn(-1, 1)
  }

  /**
   * Given a current arc-length [progress] (in blocks along the spline), return the
   * [MovementType] of the A* node the player is currently heading TOWARD (i.e. the
   * destination node of the current spline segment).
   *
   * Uses [CatmullRomSpline.nodeIndexAt] for accurate arc-length → node mapping.
   * The executor uses this to decide which keys to press (e.g. ASCEND → hold jump).
   */
  fun movementTypeAt(progress: Double): MovementType {
    if (nodes.isEmpty()) return MovementType.WALK
    if (nodes.size == 1) return nodes[0].type

    // The current segment starts at nodeIndexAt(progress) and ends at +1.
    // The "type" of a segment is the type stored on the DESTINATION node (the node
    // the player is moving toward), because that's the movement action being performed.
    val srcIdx = spline.nodeIndexAt(progress).coerceIn(0, nodes.size - 1)
    val dstIdx = (srcIdx + 1).coerceIn(0, nodes.size - 1)
    return nodes[dstIdx].type
  }

  /**
   * Look ahead from arc-length [progress] and return the [MovementType] of the
   * destination node that is approximately [lookaheadBlocks] ahead on the spline.
   *
   * The executor uses this for pre-jump timing: if the next node within ~1.5 blocks
   * is an ASCEND, the player needs to jump NOW (before actually reaching the block).
   */
  fun movementTypeAhead(progress: Double, lookaheadBlocks: Double): MovementType {
    if (nodes.isEmpty()) return MovementType.WALK
    if (nodes.size == 1) return nodes[0].type

    val aheadProgress = progress + lookaheadBlocks
    val srcIdx = spline.nodeIndexAt(aheadProgress).coerceIn(0, nodes.size - 1)
    val dstIdx = (srcIdx + 1).coerceIn(0, nodes.size - 1)
    return nodes[dstIdx].type
  }

  /** True if [progress] is within [tolerance] blocks of the path end. */
  fun isNearEnd(progress: Double, tolerance: Double = 0.5): Boolean {
    return progress >= length - tolerance
  }
}
