package org.cobalt.sealumie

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
 * Scans loaded chunks for underwater sea pickles (block above must be water)
 * and maintains a nearest-first cache of [PickleTarget]s.
 */
object SeaLumiePickleScanner {

  const val SEARCH_RADIUS: Int = 64
  private const val DEFAULT_BLOCK_NAME = "sea_pickle"
  private const val VERTICAL_RADIUS: Int = 32
  private const val MIN_SCAN_INTERVAL_MS: Long = 500L

  @Volatile
  private var blockName: String = DEFAULT_BLOCK_NAME

  fun setBlockName(name: String) {
    blockName = name.ifBlank { DEFAULT_BLOCK_NAME }
  }

  private val pickles = ConcurrentHashMap<Long, PickleTarget>()
  private val broken = ConcurrentHashMap.newKeySet<Long>()
  private val temporarilyAvoided = ConcurrentHashMap<Long, Long>()
  private val lastScanMs = AtomicLong(0L)

  @Volatile
  private var scanInProgress: Boolean = false

  @Volatile
  private var sortOrigin: BlockPos = BlockPos.ZERO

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

  fun invalidate() {
    pickles.clear()
    broken.clear()
    temporarilyAvoided.clear()
    lastScanMs.set(0L)
  }

  fun markBroken(pos: BlockPos) {
    val key = pos.asLong()
    broken.add(key)
    pickles.remove(key)
  }

  fun markTemporarilyAvoided(pos: BlockPos, durationMs: Long = 20_000L) {
    temporarilyAvoided[pos.asLong()] = System.currentTimeMillis() + durationMs
  }

  fun cachedCount(): Int = pickles.size

  fun next(): PickleTarget? {
    val player = minecraft.player ?: return null
    val origin = player.blockPosition()
    val now = System.currentTimeMillis()
    return pickles.values
      .filterNot { broken.contains(it.pos.asLong()) }
      .filterNot { isAvoided(it.pos.asLong(), now) }
      .minByOrNull { it.distanceSqTo(origin) }
  }

  private fun isAvoided(key: Long, now: Long): Boolean {
    val avoidUntil = temporarilyAvoided[key] ?: return false
    if (avoidUntil <= now) {
      temporarilyAvoided.remove(key)
      return false
    }
    return true
  }

  private fun doScan(level: ClientLevel, origin: BlockPos) {
    val chunkRange = chunkRangeFor(origin)
    val yBounds = YBounds.forOrigin(level, origin, VERTICAL_RADIUS)
    val radiusSq = (SEARCH_RADIUS * SEARCH_RADIUS).toDouble()
    val freshKeys = HashSet<Long>()

    for (cx in chunkRange.minX..chunkRange.maxX) {
      for (cz in chunkRange.minZ..chunkRange.maxZ) {
        val chunk = level.chunkSource.getChunk(cx, cz, ChunkStatus.FULL, false)
        if (chunk == null || chunk.isEmpty) continue
        scanChunk(chunk, level, origin, yBounds, radiusSq, freshKeys)
      }
    }

    pruneStale(freshKeys)
  }

  private fun scanChunk(
    chunk: LevelChunk,
    level: ClientLevel,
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

      for (lx in 0..15) {
        val worldX = baseX + lx
        val dx = (worldX - origin.x).toDouble()
        val dxSq = dx * dx
        if (dxSq > radiusSq) continue

        for (lz in 0..15) {
          val worldZ = baseZ + lz
          val dz = (worldZ - origin.z).toDouble()
          if (dxSq + dz * dz > radiusSq) continue

          for (ly in 0..15) {
            val worldY = sectionBottomY + ly
            if (worldY < yBounds.minY || worldY > yBounds.maxY) continue
            val dy = (worldY - origin.y).toDouble()
            if (dxSq + dz * dz + dy * dy > radiusSq) continue

            val state = section.getBlockState(lx, ly, lz)
            if (state.isAir || !isSeaPickle(state)) continue
            if (!hasWaterAbove(level, worldX, worldY, worldZ)) continue

            val pos = BlockPos(worldX, worldY, worldZ)
            val key = pos.asLong()
            freshKeys.add(key)
            if (!broken.contains(key)) {
              pickles.computeIfAbsent(key) { PickleTarget(pos) }
            }
          }
        }
      }
    }
  }

  private fun hasWaterAbove(level: ClientLevel, x: Int, y: Int, z: Int): Boolean {
    val above = level.getBlockState(BlockPos(x, y + 1, z))
    val id = above.block.descriptionId.lowercase()
    return "water" in id
  }

  private fun isSeaPickle(state: BlockState): Boolean {
    val descriptionId = state.block.descriptionId.lowercase()
    return blockName.lowercase() in descriptionId
  }

  private fun pruneStale(freshKeys: HashSet<Long>) {
    val it = pickles.entries.iterator()
    while (it.hasNext()) {
      val (key, _) = it.next()
      if (!freshKeys.contains(key)) {
        it.remove()
      }
    }
  }

  private fun chunkRangeFor(origin: BlockPos): ChunkRange {
    return ChunkRange(
      minX = (origin.x - SEARCH_RADIUS) shr 4,
      maxX = (origin.x + SEARCH_RADIUS) shr 4,
      minZ = (origin.z - SEARCH_RADIUS) shr 4,
      maxZ = (origin.z + SEARCH_RADIUS) shr 4,
    )
  }

  private data class ChunkRange(val minX: Int, val maxX: Int, val minZ: Int, val maxZ: Int)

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

  data class PickleTarget(val pos: BlockPos) {
    fun distanceSqTo(other: BlockPos): Double {
      val dx = (pos.x - other.x).toDouble()
      val dy = (pos.y - other.y).toDouble()
      val dz = (pos.z - other.z).toDouble()
      return dx * dx + dy * dy + dz * dz
    }

    fun distanceTo(other: BlockPos): Double = sqrt(distanceSqTo(other))

    fun horizontalDistanceSqTo(other: BlockPos): Double {
      val dx = (pos.x - other.x).toDouble()
      val dz = (pos.z - other.z).toDouble()
      return dx * dx + dz * dz
    }

    @Suppress("unused")
    fun manhattanTo(other: BlockPos): Int =
      abs(pos.x - other.x) + abs(pos.y - other.y) + abs(pos.z - other.z)
  }
}
