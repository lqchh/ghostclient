package org.cobalt.joydive

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.animal.dolphin.Dolphin
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.util.helper.Multithreading

/**
 * Scans loaded client entities for dolphins and maintains a nearest-first queue of
 * [DolphinTarget]s. Mirrors [org.cobalt.lushlilac.LushlilacBushScanner] but for
 * entities instead of blocks.
 *
 * Design notes
 * ------------
 *  - **Background scan, never on the render thread.** A scan is dispatched to
 *    [Multithreading]'s worker pool by [refresh]. The scan reads
 *    [net.minecraft.client.multiplayer.ClientLevel.entitiesForRendering], which is
 *    the same snapshot the renderer iterates — it is safe to read off-thread.
 *  - **Thread-safe set.** The discovered set is stored in a [ConcurrentHashMap]
 *    keyed by entity UUID. Reads from [next] are O(n) per call but n is bounded
 *    (typically < 8 dolphins near the player), so cost is negligible.
 *  - **Stale on world change.** [invalidate] wipes the cache when the player changes
 *    island / dimension; the next [refresh] rebuilds from scratch.
 *  - **Live catch detection.** [markCaught] excludes a UUID so the next call to
 *    [next] skips it. The actual removal is observed by [JoyDiveMacro] (the dolphin
 *    despawns when the Turbo Fishing Net catches it) which then calls [markCaught].
 *  - **Always-on background refresh.** The macro calls [refresh] every N ticks AND
 *    immediately after consuming a target, so by the time dolphin A is caught,
 *    dolphin B is already cached and ready.
 */
object JoyDiveDolphinScanner {

  /**
   * Horizontal search radius (blocks). Dolphins on Galatea's joydive beaches spawn
   * in the shallow water around the player; 64 is the same radius the lushlilac
   * scanner uses and comfortably covers the visible shoreline.
   */
  const val SEARCH_RADIUS: Int = 64

  /** Vertical search radius (blocks). Dolphins are at sea level ± a few blocks. */
  private const val VERTICAL_RADIUS: Int = 24

  /** Minimum delay (ms) between background scans. Prevents worker starvation. */
  private const val MIN_SCAN_INTERVAL_MS: Long = 500L

  /** Concurrent set of currently-known dolphin targets keyed by entity UUID. */
  private val dolphins = ConcurrentHashMap<UUID, DolphinTarget>()

  /** UUIDs that have been caught since the last full refresh — excluded from [next]. */
  private val caught = ConcurrentHashMap.newKeySet<UUID>()

  /**
   * UUIDs temporarily excluded from [next] — e.g. a dolphin the macro lost track of.
   * Maps UUID → epoch-ms when the avoidance expires. The scanner re-includes the
   * dolphin after the timeout so it can be retried later (the loss may have been
   * transient — packet lag, a chunk boundary, etc.).
   */
  private val temporarilyAvoided = ConcurrentHashMap<UUID, Long>()

  /** Last scan completion time (ms). Used to throttle refreshes. */
  private val lastScanMs = AtomicLong(0L)

  /** True iff a scan worker is currently running. Guards against overlapping scans. */
  @Volatile
  private var scanInProgress: Boolean = false

  /**
   * Kick off a background scan if one isn't already running and we haven't scanned
   * in the last [MIN_SCAN_INTERVAL_MS]. Safe to call from the client thread.
   *
   * @param force if true, bypass the throttle.
   */
  fun refresh(force: Boolean = false) {
    val level = minecraft.level ?: return
    if (minecraft.player == null) return

    if (scanInProgress) return
    val now = System.currentTimeMillis()
    if (!force && now - lastScanMs.get() < MIN_SCAN_INTERVAL_MS) return

    scanInProgress = true

    Multithreading.runAsync {
      try {
        doScan(level)
      } finally {
        lastScanMs.set(System.currentTimeMillis())
        scanInProgress = false
      }
    }
  }

  /** Drop everything — call on island change / disconnect. */
  fun invalidate() {
    dolphins.clear()
    caught.clear()
    temporarilyAvoided.clear()
    lastScanMs.set(0L)
  }

  /** Mark a UUID as caught so [next] skips it. */
  fun markCaught(uuid: UUID) {
    caught.add(uuid)
    dolphins.remove(uuid)
  }

  /**
   * Mark a UUID as temporarily avoided — [next] will skip it for [durationMs]
   * (default 30 seconds). Used when the macro loses track of a dolphin; instead of
   * permanently skipping it (via [markCaught]) or endlessly retrying, we set it
   * aside for a while and try a different dolphin.
   */
  fun markTemporarilyAvoided(uuid: UUID, durationMs: Long = 30_000L) {
    temporarilyAvoided[uuid] = System.currentTimeMillis() + durationMs
  }

  /** True iff we have at least one un-caught dolphin in the cache. */
  fun hasTargets(): Boolean = dolphins.isNotEmpty()

  /** Total cached dolphins (excluding caught). */
  fun cachedCount(): Int = dolphins.size

  /**
   * Pop the nearest un-caught, non-avoided dolphin to the player's position.
   * Returns null if the cache is empty (or all remaining dolphins are avoided).
   *
   * This does NOT remove the dolphin from the cache — unlike blocks, dolphins move,
   * so the same dolphin stays in the cache until it is caught or despawns. The macro
   * holds the returned [DolphinTarget.uuid] and re-resolves the live entity each tick
   * via [resolveEntity].
   */
  fun next(): DolphinTarget? {
    val player = minecraft.player ?: return null
    val origin = player.position()
    val now = System.currentTimeMillis()
    return dolphins.values
      .filterNot { caught.contains(it.uuid) }
      .filterNot { isAvoided(it.uuid, now) }
      .minByOrNull { it.distanceSqTo(origin) }
  }

  /** Resolve the live [Dolphin] entity for [uuid], or null if it has despawned. */
  fun resolveEntity(uuid: UUID): Dolphin? {
    val entity = minecraft.level?.getEntity(uuid) ?: return null
    return entity as? Dolphin
  }

  /** True iff [uuid] is currently in the temporarily-avoided set and hasn't expired. */
  private fun isAvoided(uuid: UUID, now: Long): Boolean {
    val avoidUntil = temporarilyAvoided[uuid] ?: return false
    if (avoidUntil <= now) {
      temporarilyAvoided.remove(uuid)
      return false
    }
    return true
  }

  // ─── Internal scan logic ──────────────────────────────────────────────────────

  /**
   * Synchronous scan — runs on the worker thread.
   *
   * Iterates the level's renderable entity list and records every living [Dolphin]
   * within [SEARCH_RADIUS] of the player. Stale entries (dolphins that have
   * despawned) are pruned.
   */
  private fun doScan(level: net.minecraft.client.multiplayer.ClientLevel) {
    val player = minecraft.player ?: return
    val origin = player.position()
    val radiusSq = (SEARCH_RADIUS * SEARCH_RADIUS).toDouble()
    val freshUuids = HashSet<UUID>()

    for (entity in level.entitiesForRendering()) {
      if (entity !is Dolphin) continue
      if (!entity.isAlive) continue
      if (entity.distanceToSqr(player) > radiusSq) continue
      // Vertical bound — skip dolphins far above/below sea level (e.g. flying bugs).
      if (abs(entity.y - origin.y) > VERTICAL_RADIUS) continue

      val uuid = entity.uuid
      freshUuids.add(uuid)
      if (!caught.contains(uuid)) {
        dolphins.computeIfAbsent(uuid) { DolphinTarget(uuid) }
      }
    }

    pruneStaleDolphins(freshUuids)
  }

  /** Drop cached dolphins that are no longer present in the world. */
  private fun pruneStaleDolphins(freshUuids: HashSet<UUID>) {
    val it = dolphins.entries.iterator()
    while (it.hasNext()) {
      val (uuid, _) = it.next()
      if (!freshUuids.contains(uuid)) {
        it.remove()
      }
    }
  }

  // ─── Public types ─────────────────────────────────────────────────────────────

  /**
   * A discovered dolphin. Holds the entity's UUID so the live [Dolphin] can be
   * re-resolved each tick via [resolveEntity] (the entity reference itself is not
   * safe to cache across ticks — entities can be re-created by the server).
   */
  data class DolphinTarget(val uuid: UUID) {

    fun distanceSqTo(other: Vec3): Double {
      val entity = resolveEntity(uuid) ?: return Double.MAX_VALUE
      val pos = entity.position()
      val dx = pos.x - other.x
      val dy = pos.y - other.y
      val dz = pos.z - other.z
      return dx * dx + dy * dy + dz * dz
    }

    fun distanceTo(other: Vec3): Double = sqrt(distanceSqTo(other))

    /**
     * Horizontal-only distance (used for "is the player close enough to tap/catch?"
     * checks — vertical tolerance is handled separately).
     */
    fun horizontalDistanceSqTo(other: Vec3): Double {
      val entity = resolveEntity(uuid) ?: return Double.MAX_VALUE
      val pos = entity.position()
      val dx = pos.x - other.x
      val dz = pos.z - other.z
      return dx * dx + dz * dz
    }
  }
}
