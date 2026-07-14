package org.cobalt.pathfinder.spline

import net.minecraft.world.phys.Vec3

/**
 * Catmull-Rom spline interpolation through a list of control points.
 *
 * Catmull-Rom is the standard choice for path-following because:
 *  - It passes exactly through every control point (so the path always touches each A* node).
 *  - C1-continuous (the tangent is smooth across control points) so the player never
 *    has to "snap" their facing direction at a node.
 *  - Local — each segment depends only on its 4 neighbouring control points, so it's
 *    cheap to evaluate.
 *
 * The spline is pre-sampled at a fixed resolution (default: 4 samples per segment,
 * giving roughly 0.25-block spacing). The executor walks along the pre-sampled list
 * rather than re-evaluating the polynomial each tick — this is much faster.
 */
class CatmullRomSpline(
  /** Control points (the A* node centres, in world coordinates). */
  val controlPoints: List<Vec3>,
  /** Samples per segment. 4 = 0.25-block spacing for a 1-block segment. */
  val samplesPerSegment: Int = 4,
) {

  /**
   * Densely-sampled points along the spline. Includes every control point except the
   * very first (which is implicit — the player is already there).
   */
  val sampledPoints: List<Vec3> = buildSampledPoints()

  /**
   * Cumulative arc-length at each sampled point. `lengths[0] = 0`,
   * `lengths.last()` is the total spline length.
   */
  val lengths: DoubleArray = buildLengths()

  /**
   * The control-point (A* node) index that each sampled point belongs to.
   * `segmentOfSample[i]` = the index of the control point that STARTS the segment
   * containing sampled point `i`. E.g. `segmentOfSample[0] = 0` (first sample is in
   * segment 0, between control points 0 and 1).
   *
   * Used by the executor to accurately map arc-length → A* node index, which is needed
   * for jump timing (knowing whether the next node is an ASCEND/PARKOUR).
   */
  val segmentOfSample: IntArray = buildSegmentMap()

  /** Total arc-length of the spline, in blocks. */
  val totalLength: Double
    get() = if (lengths.isEmpty()) 0.0 else lengths[lengths.size - 1]

  private fun buildSampledPoints(): List<Vec3> {
    if (controlPoints.size < 2) {
      return controlPoints.toList()
    }
    val result = ArrayList<Vec3>((controlPoints.size - 1) * samplesPerSegment + 1)
    for (i in 0 until controlPoints.size - 1) {
      val p0 = controlPoints[clampIndex(i - 1)]
      val p1 = controlPoints[i]
      val p2 = controlPoints[i + 1]
      val p3 = controlPoints[clampIndex(i + 2)]
      for (j in 0 until samplesPerSegment) {
        val t = j.toDouble() / samplesPerSegment
        result.add(catmullRom(p0, p1, p2, p3, t))
      }
    }
    result.add(controlPoints.last())
    return result
  }

  private fun buildLengths(): DoubleArray {
    if (sampledPoints.isEmpty()) return DoubleArray(0)
    val arr = DoubleArray(sampledPoints.size)
    var cumulative = 0.0
    arr[0] = 0.0
    for (i in 1 until sampledPoints.size) {
      cumulative += sampledPoints[i - 1].distanceTo(sampledPoints[i])
      arr[i] = cumulative
    }
    return arr
  }

  private fun buildSegmentMap(): IntArray {
    if (sampledPoints.isEmpty()) return IntArray(0)
    val arr = IntArray(sampledPoints.size)
    var segIdx = 0
    for (i in sampledPoints.indices) {
      // Each segment contributes `samplesPerSegment` samples. The last sample (after the
      // loop) belongs to the final segment.
      arr[i] = segIdx.coerceIn(0, (controlPoints.size - 1).coerceAtLeast(0))
      // Advance segment after the last sample of this segment (i.e. when (i+1) is a
      // multiple of samplesPerSegment).
      if ((i + 1) % samplesPerSegment == 0 && segIdx < controlPoints.size - 2) {
        segIdx++
      }
    }
    // Clamp the very last sample to the final segment.
    if (sampledPoints.isNotEmpty()) {
      arr[sampledPoints.size - 1] = (controlPoints.size - 2).coerceAtLeast(0)
    }
    return arr
  }

  /**
   * Map an arc-length [distance] to the index of the A* node (control point) that
   * STARTS the segment containing that point.
   *
   * Returns 0 if [distance] is before the start, or `controlPoints.size - 2` if past
   * the end. The caller adds +1 to get the DESTINATION node of the current segment.
   */
  fun nodeIndexAt(distance: Double): Int {
    if (sampledPoints.isEmpty() || segmentOfSample.isEmpty()) return 0
    if (distance <= 0.0) return 0
    if (distance >= totalLength) {
      return (controlPoints.size - 2).coerceAtLeast(0)
    }
    // Binary search for the sample index whose arc-length is closest to `distance`.
    var lo = 0
    var hi = lengths.size - 1
    while (lo < hi - 1) {
      val mid = (lo + hi) ushr 1
      if (lengths[mid] <= distance) lo = mid else hi = mid
    }
    return segmentOfSample[lo].coerceIn(0, (controlPoints.size - 2).coerceAtLeast(0))
  }

  /** Index clamped to [0, size-1] — for endpoint duplication in Catmull-Rom. */
  private fun clampIndex(i: Int): Int = i.coerceIn(0, controlPoints.size - 1)

  /**
   * Sample the spline at arc-length [distance] (in blocks). If [distance] is past the
   * end, returns the last point.
   */
  fun sampleAt(distance: Double): Vec3 {
    if (sampledPoints.isEmpty()) return Vec3.ZERO
    if (distance <= 0.0) return sampledPoints[0]
    if (distance >= totalLength) return sampledPoints.last()

    // Binary search for the segment containing `distance`.
    var lo = 0
    var hi = lengths.size - 1
    while (lo < hi - 1) {
      val mid = (lo + hi) ushr 1
      if (lengths[mid] <= distance) lo = mid else hi = mid
    }

    val segStart = lengths[lo]
    val segEnd = lengths[hi]
    val segLen = segEnd - segStart
    val t = if (segLen < 1e-9) 0.0 else (distance - segStart) / segLen

    val a = sampledPoints[lo]
    val b = sampledPoints[hi]
    return Vec3(
      a.x + (b.x - a.x) * t,
      a.y + (b.y - a.y) * t,
      a.z + (b.z - a.z) * t,
    )
  }

  /**
   * Find the index in [sampledPoints] of the point nearest to [pos], starting the
   * search from [startIndexHint] (to handle the player moving forward along the path).
   *
   * Returns the arc-length at that nearest point — useful as a "progress" measure.
   *
   * ── Windowed search + global fallback ──────────────────────────────────────
   *
   * The search is windowed (±[NEAREST_SEARCH_WINDOW] samples around the hint) for
   * performance — the common case (player following the path) only needs a small
   * local search.
   *
   * But if the player is outside the window — which happens when:
   *   - The player moved fast during path calculation (diving 10+ blocks while
   *     the A* worker ran for 200ms+), so the path starts but the player is
   *     already far from sample 0.
   *   - The player drifted off the spline (water current, bubble column, input
   *     lag) and the hint got stuck at a local minimum.
   *
   * …the windowed search returns a sample at the EDGE of the window, which is
   * BEHIND the player. The progress is then too low, the lookahead target
   * (`progress + lookahead`) ends up behind the player, the rotation faces
   * backward, and the player turns around and swims the wrong way.
   *
   * The global fallback catches this: if the best windowed distance is still
   * large (> [NEAREST_SEARCH_FALLBACK_THRESHOLD_SQ]), scan ALL samples to find
   * the true nearest. This is O(n) but only runs in the edge case — normal
   * following stays in the fast windowed path.
   */
  data class NearestPoint(
    val arcLength: Double,
    val sampleIndex: Int,
  )

  /**
   * Find the closest point on the sampled spline to [pos], starting near
   * [startIndexHint]. Progress is projected onto a sampled line segment instead
   * of snapped to a sample, preventing target jitter as the player swims.
   */
  @Suppress("CognitiveComplexMethod")
  fun nearestPointTo(
    pos: Vec3,
    startIndexHint: Int = 0,
    forceGlobalSearch: Boolean = false,
  ): NearestPoint {
    if (sampledPoints.isEmpty()) return NearestPoint(0.0, 0)
    if (sampledPoints.size == 1) return NearestPoint(0.0, 0)

    val winStart = if (forceGlobalSearch) {
      0
    } else {
      (startIndexHint - NEAREST_SEARCH_WINDOW).coerceIn(0, sampledPoints.size - 2)
    }
    val winEnd = if (forceGlobalSearch) {
      sampledPoints.size - 1
    } else {
      (startIndexHint + NEAREST_SEARCH_WINDOW).coerceIn(winStart + 1, sampledPoints.size - 1)
    }

    var bestSegment = winStart
    var bestT = 0.0
    var bestDist = Double.MAX_VALUE

    fun considerSegment(index: Int) {
      val start = sampledPoints[index]
      val end = sampledPoints[index + 1]
      val segmentX = end.x - start.x
      val segmentY = end.y - start.y
      val segmentZ = end.z - start.z
      val segmentLengthSq = segmentX * segmentX + segmentY * segmentY + segmentZ * segmentZ
      val t = if (segmentLengthSq <= 1e-12) {
        0.0
      } else {
        (((pos.x - start.x) * segmentX +
          (pos.y - start.y) * segmentY +
          (pos.z - start.z) * segmentZ) / segmentLengthSq).coerceIn(0.0, 1.0)
      }
      val dx = pos.x - (start.x + segmentX * t)
      val dy = pos.y - (start.y + segmentY * t)
      val dz = pos.z - (start.z + segmentZ * t)
      val distanceSq = dx * dx + dy * dy + dz * dz
      if (distanceSq < bestDist) {
        bestDist = distanceSq
        bestSegment = index
        bestT = t
      }
    }

    for (i in winStart until winEnd) considerSegment(i)

    val nearestAtWindowEdge = bestSegment == winStart || bestSegment + 1 == winEnd
    if (!forceGlobalSearch &&
      (bestDist > NEAREST_SEARCH_FALLBACK_THRESHOLD_SQ || nearestAtWindowEdge)
    ) {
      for (i in 0 until winStart) considerSegment(i)
      for (i in winEnd until sampledPoints.size - 1) considerSegment(i)
    }

    val segmentLength = lengths[bestSegment + 1] - lengths[bestSegment]
    val arcLength = lengths[bestSegment] + segmentLength * bestT
    val nearestEndpoint = if (bestT < 0.5) bestSegment else bestSegment + 1
    return NearestPoint(arcLength, nearestEndpoint)
  }

  /** Backward-compatible convenience for callers that only need path progress. */
  fun nearestArcLengthTo(pos: Vec3, startIndexHint: Int = 0): Double =
    nearestPointTo(pos, startIndexHint).arcLength

  companion object {

    /**
     * Half-window size (in samples) for the nearest-point search in
     * [nearestArcLengthTo]. At the default 4 samples/segment, 60 samples = ±15
     * blocks — large enough to handle normal following plus reasonable drift,
     * small enough to keep the per-tick search fast.
     *
     * The previous value was 30 (±7.5 blocks), which was too small: if the
     * player moved fast during path calculation (e.g. diving 10+ blocks while
     * the A* ran), the path would start with the player already outside the
     * search window, and the progress tracking would fail.
     */
    private const val NEAREST_SEARCH_WINDOW = 60

    /**
     * Distance-squared threshold (in blocks²) that triggers the global fallback
     * in [nearestArcLengthTo]. If the best windowed sample is farther than this
     * from the player, the search scans ALL samples to find the true nearest.
     *
     * 25.0 = 5² blocks. Normal path-following keeps the player within 1–2 blocks
     * of the spline, so this threshold only triggers when something is wrong
     * (hint stuck, player drifted, path just started with player far from
     * sample 0). The global scan is O(n) but only runs in this edge case.
     */
    private const val NEAREST_SEARCH_FALLBACK_THRESHOLD_SQ = 25.0

    /** Single Catmull-Rom evaluation at parameter t∈[0,1] between p1 and p2. */
    private fun catmullRom(p0: Vec3, p1: Vec3, p2: Vec3, p3: Vec3, t: Double): Vec3 {
      val t2 = t * t
      val t3 = t2 * t
      val x = 0.5 * ((2 * p1.x) + (-p0.x + p2.x) * t +
        (2 * p0.x - 5 * p1.x + 4 * p2.x - p3.x) * t2 +
        (-p0.x + 3 * p1.x - 3 * p2.x + p3.x) * t3)
      val y = 0.5 * ((2 * p1.y) + (-p0.y + p2.y) * t +
        (2 * p0.y - 5 * p1.y + 4 * p2.y - p3.y) * t2 +
        (-p0.y + 3 * p1.y - 3 * p2.y + p3.y) * t3)
      val z = 0.5 * ((2 * p1.z) + (-p0.z + p2.z) * t +
        (2 * p0.z - 5 * p1.z + 4 * p2.z - p3.z) * t2 +
        (-p0.z + 3 * p1.z - 3 * p2.z + p3.z) * t3)
      return Vec3(x, y, z)
    }
  }
}
