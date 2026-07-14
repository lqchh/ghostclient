package org.cobalt.pathfinder.world

import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus

/**
 * Fast read-only access to a [ClientLevel]'s block states for the pathfinder worker thread.
 *
 * Two design notes:
 *
 * 1. **Chunk caching.** A* tends to read many blocks in the same chunk before moving on.
 *    We cache the last chunk read and skip the `chunkSource.getChunk` lookup if the next
 *    read is in the same chunk. This drops block-read cost from ~200ns (with the chunk
 *    source lookup) to ~30ns (direct section read).
 *
 * 2. **Out-of-range / unloaded.** Returns `Blocks.AIR.defaultBlockState()` for any Y out
 *    of the dimension's range, and for any unloaded chunk. The pathfinder treats AIR as
 *    passable-but-not-standing, so unloaded areas naturally fall back to "can't path here"
 *    without crashes.
 *
 * Thread-safety: `LevelChunk.getSections()` returns a shared array; reading block states
 * from a chunk section is non-blocking. However, if the client thread unloads the chunk
 * mid-read, results may be stale. This is acceptable for pathfinding — the worst case is
 * a sub-optimal route, not a crash. The executor's stuck-detection handles cases where
 * the live world diverges from the snapshot.
 */
class BlockSampler(val level: ClientLevel) {

  private val provider = level.chunkSource
  private val dimension = level.dimensionType()
  private val minY = dimension.minY()
  private val height = dimension.height()
  private val air: BlockState = Blocks.AIR.defaultBlockState()

  private var prevChunk: LevelChunk? = null

  /** Cached mutable block pos for hazard/neighbor checks that need BlockPos. */
  val mutablePos: BlockPos.MutableBlockPos = BlockPos.MutableBlockPos()

  /** Get the block state at (x, y, z). Returns AIR for out-of-range or unloaded. */
  fun get(x: Int, y: Int, z: Int): BlockState {
    val yLocal = y - minY
    if (yLocal < 0 || yLocal >= height) {
      return air
    }

    val cached = prevChunk
    if (cached != null && cached.pos.x == x shr 4 && cached.pos.z == z shr 4) {
      return getFromChunk(cached, x, yLocal, z)
    }

    val chunk = provider.getChunk(x shr 4, z shr 4, ChunkStatus.FULL, false)
    if (chunk == null || chunk.isEmpty) {
      return air
    }
    prevChunk = chunk
    return getFromChunk(chunk, x, yLocal, z)
  }

  /** Fast path: read from an already-resolved chunk's section array. */
  private fun getFromChunk(chunk: LevelChunk, x: Int, yLocal: Int, z: Int): BlockState {
    val section = chunk.sections[yLocal shr 4]
    if (section.hasOnlyAir()) {
      return air
    }
    return section.getBlockState(x and 15, yLocal and 15, z and 15)
  }

  /** True iff the chunk containing (x, z) is currently loaded client-side. */
  fun isLoaded(x: Int, z: Int): Boolean {
    val cached = prevChunk
    if (cached != null && cached.pos.x == x shr 4 && cached.pos.z == z shr 4) {
      return true
    }
    val chunk = provider.getChunk(x shr 4, z shr 4, ChunkStatus.FULL, false)
    if (chunk != null && !chunk.isEmpty) {
      prevChunk = chunk
      return true
    }
    return false
  }
}
