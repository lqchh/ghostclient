package org.cobalt.lushlilac

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus
import org.cobalt.Cobalt.minecraft
import org.cobalt.util.PlayerUtils
import org.cobalt.util.helper.Multithreading

/**
 * Scans loaded client chunks for blocks whose registry name or translation key matches
 * "lushlilac" / "lilac" and maintains a nearest-first queue of [BushTarget]s.
 *
 * Design notes
 * ------------
 *  - **Background scan, never on the render thread.** A scan is dispatched to
 *    [Multithreading]'s worker pool by [refresh]. The scan reads chunk section
 *    block states directly via [LevelChunk.getSections], which is non-blocking.
 *  - **Thread-safe queue.** The discovered set is stored in a [ConcurrentHashMap]
 *    keyed by long packed position. Reads from [next] and [peek] are O(n log n)
 *    per call but n is bounded (typically < 50 bushes inside a 64-block radius),
 *    so we trade a tiny bit of CPU for very simple concurrent safety.
 *  - **Stale on world change.** [invalidate] wipes the cache when the player
 *    changes dimension / server; the next [refresh] rebuilds from scratch.
 *  - **Live mining detection.** [markMined] removes a position from the live set
 *    so the next call to [next] immediately skips it. The actual block-state
 *    change is observed by [LushlilacMacro] which then calls [markMined].
 *  - **Always-on background refresh.** The macro calls [refresh] every N ticks
 *    AND immediately after consuming a target. This means by the time the macro
 *    finishes mining bush A, bush B is already cached and ready — no scan lag.
 */
object LushlilacBushScanner {

  /** Horizontal search radius (blocks). The user picked 64. */
  const val SEARCH_RADIUS: Int = 64

  /**
   * The block name (descriptionId substring) that identifies a lushlilac bush.
   *
   * On Hypixel Skyblock's Galatea island, the lushlilac bush is implemented as a
   * vanilla `flowering_azalea` block with a custom resource-pack texture. The
   * block's `descriptionId` is `"block.minecraft.flowering_azalea"`, which
   * contains the substring `"flowering_azalea"`.
   *
   * If Hypixel changes the underlying block, update this constant (or set the
   * `blockName` setting on LushlilacMacro to override at runtime).
   */
  private const val DEFAULT_BLOCK_NAME = "flowering_azalea"

  /**
   * The block name we're currently matching. Defaults to [DEFAULT_BLOCK_NAME]
   * but can be overridden at runtime by [LushlilacMacro] via [setBlockName].
   */
  @Volatile
  private var blockName: String = DEFAULT_BLOCK_NAME

  /** Override the block name to match. Called by [LushlilacMacro] when its setting changes. */
  fun setBlockName(name: String) {
    blockName = name.ifBlank { DEFAULT_BLOCK_NAME }
  }

  /**
   * Vertical search radius (blocks). Bushes in Galatea sit on the ground so we
   * don't need to scan the full build height — this keeps the scan cost down.
   */
  private const val VERTICAL_RADIUS: Int = 24

  /** Minimum delay (ms) between background scans. Prevents worker starvation. */
  private const val MIN_SCAN_INTERVAL_MS: Long = 750L

  /** Concurrent set of currently-known bush positions. */
  private val bushes = ConcurrentHashMap<Long, BushTarget>()

  /** Positions that have been mined since the last full refresh — excluded from [next]. */
  private val mined = ConcurrentHashMap.newKeySet<Long>()

  /**
   * Positions that are temporarily excluded from [next] — e.g. a bush the macro
   * got stuck trying to reach. Maps packed position → epoch-ms when the avoidance
   * expires. The scanner re-includes the bush after the timeout so it can be
   * retried later (the stuck may have been transient — another player in the way,
   * a chunk that hadn't loaded, etc.).
   */
  private val temporarilyAvoided = ConcurrentHashMap<Long, Long>()

  /** Last scan completion time (ms). Used to throttle refreshes. */
  private val lastScanMs = AtomicLong(0L)

  /** True iff a scan worker is currently running. Guards against overlapping scans. */
  @Volatile
  private var scanInProgress: Boolean = false

  /** Snapshot of the player position used for distance sorting. Updated on each [refresh]. */
  @Volatile
  private var sortOrigin: BlockPos = BlockPos.ZERO

  /**
   * Kick off a background scan if one isn't already running and we haven't scanned
   * in the last [MIN_SCAN_INTERVAL_MS]. Safe to call from the client thread.
   *
   * @param force if true, bypass the throttle.
   */
  fun refresh(force: Boolean = false) {
    val level = minecraft.level ?: return
    val player = minecraft.player ?: return

    if (scanInProgress) return
    val now = System.currentTimeMillis()
    if (!force && now - lastScanMs.get() < MIN_SCAN_INTERVAL_MS) return

    scanInProgress = true
    sortOrigin = PlayerUtils.position

    Multithreading.runAsync {
      try {
        doScan(level, sortOrigin)
      } finally {
        lastScanMs.set(System.currentTimeMillis())
        scanInProgress = false
      }
    }
  }

  /** Drop everything — call on dimension change / disconnect. */
  fun invalidate() {
    bushes.clear()
    mined.clear()
    temporarilyAvoided.clear()
    lastScanMs.set(0L)
  }

  /** Mark a position as mined so [next] skips it. */
  fun markMined(pos: BlockPos) {
    val key = pos.asLong()
    mined.add(key)
    bushes.remove(key)
  }

  /**
   * Mark a position as temporarily avoided — [next] will skip it for [durationMs]
   * (default 30 seconds). Used when the macro gets stuck trying to reach a bush;
   * instead of permanently skipping it (via [markMined]) or endlessly retrying,
   * we set it aside for a while and try a different bush. The bush is re-included
   * automatically after the timeout.
   */
  fun markTemporarilyAvoided(pos: BlockPos, durationMs: Long = 30_000L) {
    temporarilyAvoided[pos.asLong()] = System.currentTimeMillis() + durationMs
  }

  /** True iff we have at least one un-mined bush in the cache. */
  fun hasTargets(): Boolean = bushes.isNotEmpty()

  /** Total cached bushes (excluding mined). */
  fun cachedCount(): Int = bushes.size

  /**
   * Pop the nearest un-mined, non-avoided bush to [PlayerUtils.position].
   * Returns null if the cache is empty (or all remaining bushes are avoided).
   *
   * This is called every tick by [LushlilacMacro.tickPathing] to ensure the
   * player is always heading to the ACTUAL closest bush, not the one that was
   * closest when pathing started. The distance sort is O(n log n) but n is
   * typically < 50, so per-tick cost is negligible.
   */
  fun next(): BushTarget? {
    val player = minecraft.player ?: return null
    val origin = player.blockPosition()
    val now = System.currentTimeMillis()
    return bushes.values
      .filterNot { mined.contains(it.pos.asLong()) }
      .filterNot { isAvoided(it.pos.asLong(), now) }
      .minByOrNull { it.distanceSqTo(origin) }
  }

  /**
   * Peek the nearest un-mined, non-avoided bush WITHOUT popping it. Used by the
   * macro to pre-path to the next target while still mining the current one.
   */
  fun peek(excluding: BlockPos? = null): BushTarget? {
    val player = minecraft.player ?: return null
    val origin = player.blockPosition()
    val now = System.currentTimeMillis()
    return bushes.values
      .filterNot { mined.contains(it.pos.asLong()) }
      .filterNot { isAvoided(it.pos.asLong(), now) }
      .filterNot { excluding != null && it.pos == excluding }
      .minByOrNull { it.distanceSqTo(origin) }
  }

  /** True iff [key] is currently in the temporarily-avoided set and hasn't expired. */
  private fun isAvoided(key: Long, now: Long): Boolean {
    val avoidUntil = temporarilyAvoided[key] ?: return false
    if (avoidUntil <= now) {
      // Expired — clean up and allow.
      temporarilyAvoided.remove(key)
      return false
    }
    return true
  }

  // ─── Internal scan logic ──────────────────────────────────────────────────────

  /**
   * Synchronous scan — runs on the worker thread.
   *
   * Iterates loaded chunks within [SEARCH_RADIUS] of [origin], scans each chunk's
   * section array (indexed by section-Y, matching Cobalt's [BlockSampler] pattern),
   * and records any block whose name contains "lilac".
   */
  private fun doScan(level: ClientLevel, origin: BlockPos) {
    val chunkRange = chunkRangeFor(origin)
    val yBounds = YBounds.forOrigin(level, origin, VERTICAL_RADIUS)
    val radiusSq = (SEARCH_RADIUS * SEARCH_RADIUS).toDouble()
    val freshKeys = HashSet<Long>()

    for (cx in chunkRange.minX..chunkRange.maxX) {
      for (cz in chunkRange.minZ..chunkRange.maxZ) {
        val chunk = level.chunkSource.getChunk(cx, cz, ChunkStatus.FULL, false)
        if (chunk == null || chunk.isEmpty) continue
        scanChunk(chunk, origin, yBounds, radiusSq, freshKeys)
      }
    }

    pruneStaleBushes(freshKeys)
  }

  /** Scan a single chunk, updating [freshKeys] and the [bushes] cache. */
  private fun scanChunk(
    chunk: LevelChunk,
    origin: BlockPos,
    yBounds: YBounds,
    radiusSq: Double,
    freshKeys: HashSet<Long>,
  ) {
    val baseX = chunk.pos.x shl 4
    val baseZ = chunk.pos.z shl 4

    chunk.sections.forEachIndexed { sectionIndex, section ->
      if (section.hasOnlyAir()) return@forEachIndexed
      val sectionBottomY = yBounds.dimMinY + sectionIndex * 16
      if (sectionBottomY + 15 < yBounds.minY || sectionBottomY > yBounds.maxY) {
        return@forEachIndexed
      }
      scanSection(
        section, baseX, baseZ, sectionBottomY,
        origin, yBounds, radiusSq, freshKeys,
      )
    }
  }

  /** Scan a single chunk section's 16×16×16 block grid. */
  private fun scanSection(
    section: net.minecraft.world.level.chunk.LevelChunkSection,
    baseX: Int,
    baseZ: Int,
    sectionBottomY: Int,
    origin: BlockPos,
    yBounds: YBounds,
    radiusSq: Double,
    freshKeys: HashSet<Long>,
  ) {
    for (lx in 0..15) {
      val worldX = baseX + lx
      val dx = (worldX - origin.x).toDouble()
      val dxSq = dx * dx
      if (dxSq > radiusSq) continue

      for (lz in 0..15) {
        val worldZ = baseZ + lz
        val dz = (worldZ - origin.z).toDouble()
        if (dxSq + dz * dz > radiusSq) continue

        scanColumn(section, lx, lz, worldX, worldZ, sectionBottomY, origin, yBounds, radiusSq, freshKeys)
      }
    }
  }

  /** Scan a single (x, z) column within a section, iterating Y. */
  private fun scanColumn(
    section: net.minecraft.world.level.chunk.LevelChunkSection,
    lx: Int,
    lz: Int,
    worldX: Int,
    worldZ: Int,
    sectionBottomY: Int,
    origin: BlockPos,
    yBounds: YBounds,
    radiusSq: Double,
    freshKeys: HashSet<Long>,
  ) {
    val dxSq = (worldX - origin.x).let { it.toDouble() * it }
    val dzSq = (worldZ - origin.z).let { it.toDouble() * it }
    for (ly in 0..15) {
      val worldY = sectionBottomY + ly
      if (worldY < yBounds.minY || worldY > yBounds.maxY) continue
      val dy = (worldY - origin.y).toDouble()
      if (dxSq + dzSq + dy * dy > radiusSq) continue

      val state = section.getBlockState(lx, ly, lz)
      if (state.isAir || !isLushlilac(state)) continue

      recordBush(worldX, worldY, worldZ, freshKeys)
    }
  }

  /** Record a discovered bush in both [freshKeys] and the [bushes] cache. */
  private fun recordBush(worldX: Int, worldY: Int, worldZ: Int, freshKeys: HashSet<Long>) {
    val pos = BlockPos(worldX, worldY, worldZ)
    val key = pos.asLong()
    freshKeys.add(key)
    if (!mined.contains(key)) {
      bushes.computeIfAbsent(key) { BushTarget(pos) }
    }
  }

  /** Drop cached bushes that are no longer present in the world. */
  private fun pruneStaleBushes(freshKeys: HashSet<Long>) {
    val it = bushes.entries.iterator()
    while (it.hasNext()) {
      val (key, _) = it.next()
      if (!freshKeys.contains(key)) {
        it.remove()
      }
    }
  }

  /** Compute the chunk-coordinate range to scan for [origin]. */
  private fun chunkRangeFor(origin: BlockPos): ChunkRange {
    return ChunkRange(
      minX = (origin.x - SEARCH_RADIUS) shr 4,
      maxX = (origin.x + SEARCH_RADIUS) shr 4,
      minZ = (origin.z - SEARCH_RADIUS) shr 4,
      maxZ = (origin.z + SEARCH_RADIUS) shr 4,
    )
  }

  /**
   * True iff [state]'s block matches the configured lushlilac bush block name.
   *
   * The check is a case-insensitive substring match on the block's
   * `descriptionId` (e.g. `"block.minecraft.flowering_azalea"`). We match by
   * substring rather than exact equality so the user can set a partial name
   * like `"azalea"` to catch both `flowering_azalea` and `azalea` blocks, or a
   * fully-qualified name like `"flowering_azalea"` for precision.
   *
   * The block name is configured on [LushlilacMacro] via a TextSetting and
   * pushed to us through [setBlockName]. Default is `"flowering_azalea"`.
   */
  private fun isLushlilac(state: BlockState): Boolean {
    val descriptionId = state.block.descriptionId.lowercase()
    val target = blockName.lowercase()
    return target in descriptionId
  }

  // ─── Internal value types ────────────────────────────────────────────────────

  /** Chunk-coordinate range to scan. */
  private data class ChunkRange(val minX: Int, val maxX: Int, val minZ: Int, val maxZ: Int)

  /** Vertical scan bounds, derived from the player's Y and the dimension's height. */
  private data class YBounds(val minY: Int, val maxY: Int, val dimMinY: Int) {
    companion object {
      fun forOrigin(level: ClientLevel, origin: BlockPos, verticalRadius: Int): YBounds {
        val dimension = level.dimensionType()
        val dimMinY = dimension.minY()
        val dimMaxY = dimMinY + dimension.height()
        val minY = (origin.y - verticalRadius).coerceAtLeast(dimMinY)
        val maxY = (origin.y + verticalRadius).coerceAtLeast(minY).coerceAtMost(dimMaxY)
        return YBounds(minY = minY, maxY = maxY, dimMinY = dimMinY)
      }
    }
  }

  // ─── Public types ─────────────────────────────────────────────────────────────

  /** A discovered bush position plus a cached distance helper. */
  data class BushTarget(val pos: BlockPos) {

    fun distanceSqTo(other: BlockPos): Double {
      val dx = (pos.x - other.x).toDouble()
      val dy = (pos.y - other.y).toDouble()
      val dz = (pos.z - other.z).toDouble()
      return dx * dx + dy * dy + dz * dz
    }

    fun distanceTo(other: BlockPos): Double = sqrt(distanceSqTo(other))

    /** Horizontal-only distance (used for "is the player close enough to mine?" checks). */
    fun horizontalDistanceSqTo(other: BlockPos): Double {
      val dx = (pos.x - other.x).toDouble()
      val dz = (pos.z - other.z).toDouble()
      return dx * dx + dz * dz
    }

    /** Manhattan distance (cheap, used for sorting tiebreaks). */
    @Suppress("unused")
    fun manhattanTo(other: BlockPos): Int =
      abs(pos.x - other.x) + abs(pos.y - other.y) + abs(pos.z - other.z)
  }
}
