package org.cobalt.shellwise

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.animal.turtle.Turtle
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.util.helper.Multithreading

/**
 * Scans loaded client entities for turtles (Hypixel "shellwise / shellfish" mobs use
 * the vanilla [Turtle] entity) and maintains a nearest-first queue of
 * [TurtleTarget]s. Mirrors [org.cobalt.joydive.JoyDiveDolphinScanner] but for turtles.
 *
 * Design notes
 * ------------
 *  - **Background scan, never on the render thread.** A scan is dispatched to
 *    [Multithreading]'s worker pool by [refresh]. The scan reads
 *    [net.minecraft.client.multiplayer.ClientLevel.entitiesForRendering], which is
 *    the same snapshot the renderer iterates — it is safe to read off-thread.
 *  - **Thread-safe set.** The discovered set is stored in a [ConcurrentHashMap]
 *    keyed by entity UUID.
 *  - **Stale on world change.** [invalidate] wipes the cache when the player changes
 *    island / dimension; the next [refresh] rebuilds from scratch.
 *  - **Live collection detection.** [markCollected] excludes a UUID so the next call
 *    to [next] skips it. The actual removal is observed by [ShellwiseMacro] (the
 *    turtle despawns when the net/lasso collects it) which then calls
 *    [markCollected].
 *  - **Always-on background refresh.** The macro calls [refresh] every N ticks AND
 *    immediately after consuming a target, so by the time turtle A is collected,
 *    turtle B is already cached and ready.
 */
object ShellwiseScanner {

  /**
   * Horizontal search radius (blocks). Turtles on Galatea's shellwise pools spawn in
   * the shallow water around the player; 64 comfortably covers the visible shoreline.
   */
  const val SEARCH_RADIUS: Int = 64

  /** Vertical search radius (blocks). Turtles are at sea level ± a few blocks. */
  private const val VERTICAL_RADIUS: Int = 24

  /** Minimum delay (ms) between background scans. Prevents worker starvation. */
  private const val MIN_SCAN_INTERVAL_MS: Long = 500L

  /** Concurrent set of currently-known turtle targets keyed by entity UUID. */
  private val turtles = ConcurrentHashMap<UUID, TurtleTarget>()

  /** UUIDs that have been collected since the last full refresh — excluded from [next]. */
  private val collected = ConcurrentHashMap.newKeySet<UUID>()

  /**
   * UUIDs temporarily excluded from [next] — e.g. a turtle the macro lost track of.
   * Maps UUID → epoch-ms when the avoidance expires. The scanner re-includes the
   * turtle after the timeout so it can be retried later.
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
    turtles.clear()
    collected.clear()
    temporarilyAvoided.clear()
    lastScanMs.set(0L)
  }

  /** Mark a UUID as collected so [next] skips it. */
  fun markCollected(uuid: UUID) {
    collected.add(uuid)
    turtles.remove(uuid)
  }

  /**
   * Mark a UUID as temporarily avoided — [next] will skip it for [durationMs]
   * (default 30 seconds). Used when the macro loses track of a turtle; instead of
   * permanently skipping it (via [markCollected]) or endlessly retrying, we set it
   * aside for a while and try a different turtle.
   */
  fun markTemporarilyAvoided(uuid: UUID, durationMs: Long = 30_000L) {
    temporarilyAvoided[uuid] = System.currentTimeMillis() + durationMs
  }

  /** True iff we have at least one un-collected turtle in the cache. */
  fun hasTargets(): Boolean = turtles.isNotEmpty()

  /** Total cached turtles (excluding collected). */
  fun cachedCount(): Int = turtles.size

  /**
   * Pop the nearest un-collected, non-avoided turtle to the player's position.
   * Returns null if the cache is empty (or all remaining turtles are avoided).
   *
   * This does NOT remove the turtle from the cache — unlike blocks, turtles move,
   * so the same turtle stays in the cache until it is collected or despawns. The
   * macro holds the returned [TurtleTarget.uuid] and re-resolves the live entity
   * each tick via [resolveEntity].
   */
  fun next(): TurtleTarget? {
    val player = minecraft.player ?: return null
    val origin = player.position()
    val now = System.currentTimeMillis()
    return turtles.values
      .filterNot { collected.contains(it.uuid) }
      .filterNot { isAvoided(it.uuid, now) }
      .minByOrNull { it.distanceSqTo(origin) }
  }

  /** Resolve the live [Turtle] entity for [uuid], or null if it has despawned. */
  fun resolveEntity(uuid: UUID): Turtle? {
    val entity = minecraft.level?.getEntity(uuid) ?: return null
    return entity as? Turtle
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
   * Iterates the level's renderable entity list and records every living [Turtle]
   * within [SEARCH_RADIUS] of the player. Stale entries (turtles that have
   * despawned) are pruned.
   */
  private fun doScan(level: net.minecraft.client.multiplayer.ClientLevel) {
    val player = minecraft.player ?: return
    val origin = player.position()
    val radiusSq = (SEARCH_RADIUS * SEARCH_RADIUS).toDouble()
    val freshUuids = HashSet<UUID>()

    for (entity in level.entitiesForRendering()) {
      if (entity !is Turtle) continue
      if (!entity.isAlive) continue
      if (entity.distanceToSqr(player) > radiusSq) continue
      // Vertical bound — skip turtles far above/below sea level.
      if (abs(entity.y - origin.y) > VERTICAL_RADIUS) continue

      val uuid = entity.uuid
      freshUuids.add(uuid)
      if (!collected.contains(uuid)) {
        turtles.computeIfAbsent(uuid) { TurtleTarget(uuid) }
      }
    }

    pruneStaleTurtles(freshUuids)
  }

  /** Drop cached turtles that are no longer present in the world. */
  private fun pruneStaleTurtles(freshUuids: HashSet<UUID>) {
    val it = turtles.entries.iterator()
    while (it.hasNext()) {
      val (uuid, _) = it.next()
      if (!freshUuids.contains(uuid)) {
        it.remove()
      }
    }
  }

  // ─── Public types ─────────────────────────────────────────────────────────────

  /**
   * A discovered turtle. Holds the entity's UUID so the live [Turtle] can be
   * re-resolved each tick via [resolveEntity] (the entity reference itself is not
   * safe to cache across ticks — entities can be re-created by the server).
   */
  data class TurtleTarget(val uuid: UUID) {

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
     * Horizontal-only distance (used for "is the player close enough to collect?"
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
