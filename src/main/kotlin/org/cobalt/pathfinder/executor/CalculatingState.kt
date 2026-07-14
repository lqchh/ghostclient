package org.cobalt.pathfinder.executor

import net.minecraft.core.Holder
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.Registries
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.Enchantments
import org.cobalt.Cobalt.minecraft
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.pathfinder.calculate.AStarPathfinder
import org.cobalt.pathfinder.goal.GoalEntity
import org.cobalt.pathfinder.movement.MovementContext
import org.cobalt.pathfinder.world.BlockSampler
import org.cobalt.util.ChatUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.helper.Multithreading

/**
 * State: an A* search is running on a worker thread.
 *
 * On [enter], we capture the player's current position and snapshot the goal, then
 * dispatch the A* search to [Multithreading.runAsync]. While we wait, we render a
 * "computing..." indicator (handled by [PathExecutor.onRender]).
 *
 * When the worker finishes:
 *   - On success → transition to [PathingState] and start driving.
 *   - On failure → if [org.cobalt.pathfinder.PathConfig.returnBestNode] was set and a
 *     partial path was returned, transition to PathingState with the partial path;
 *     otherwise, post a chat message and stop.
 *
 * Thread-safety: the worker thread mutates [PathExecutor.path] and calls `changeState`.
 * `changeState` is synchronized on the PathExecutor singleton, so the state transition
 * itself is safe, but the worker must NOT call any client-thread-only API (e.g.
 * `minecraft.player` fields). It uses [PlayerUtils.position] (read once at start) and
 * the [BlockSampler] (which is non-blocking) only.
 */
class CalculatingState : ExecutorState {

  @Suppress("LongMethod")
  override fun enter() {
    val config = PathExecutor.config ?: run {
      PathExecutor.stop()
      return
    }

    val player = minecraft.player ?: run {
      ChatUtils.sendSystemMessage("§cNo player loaded — cannot path.", MessageType.DEFAULT)
      PathExecutor.stop()
      return
    }

    val level = minecraft.level ?: run {
      ChatUtils.sendSystemMessage("§cNo world loaded — cannot path.", MessageType.DEFAULT)
      PathExecutor.stop()
      return
    }

    val startPos = player.blockPosition()

    // Snapshot the player's Depth Strider level and derive the water slowdown multiplier.
    // Each level of Depth Strider reduces the multiplier by 1/3, so DS III → 0.0 (full
    // speed in water). This is read on the client thread (player inventory is
    // client-thread-only) and passed into the MovementContext for the worker thread.
    val waterSlowdownMultiplier = computeWaterSlowdownMultiplier(player)
    // Override the config's multiplier with the player-derived one if the config left
    // it at the default (1.0). If the caller explicitly set a multiplier, respect it.
    val effectiveConfig = if (config.waterSlowdownMultiplier == 1.0) {
      config.copy(waterSlowdownMultiplier = waterSlowdownMultiplier)
    } else {
      config
    }

    // Snapshot the dynamic goal's position (if applicable).
    if (config.goal is GoalEntity) {
      if (!config.goal.snapshot()) {
        ChatUtils.sendSystemMessage("§cTarget entity not found — cannot path.", MessageType.DEFAULT)
        PathExecutor.stop()
        return
      }
    }

    val sampler = BlockSampler(level)
    val ctx = MovementContext(
      sampler = sampler,
      allowFly = effectiveConfig.allowFly && PlayerUtils.canFly,
      allowParkour = effectiveConfig.allowParkour,
      allowWater = effectiveConfig.allowWater,
      allowSwim = effectiveConfig.allowSwim,
      avoidHazards = effectiveConfig.avoidHazards,
      waterSlowdownMultiplier = effectiveConfig.waterSlowdownMultiplier,
    )

    val pathfinder = AStarPathfinder(
      startX = startPos.x,
      startY = startPos.y,
      startZ = startPos.z,
      goal = effectiveConfig.goal,
      ctx = ctx,
      movements = effectiveConfig.movements,
      timeBudgetMs = effectiveConfig.timeBudgetMs,
      nodeBudget = effectiveConfig.nodeBudget,
      returnBestNode = effectiveConfig.returnBestNode,
    )

    Multithreading.runAsync {
      val path = try {
        pathfinder.findPath()
      } catch (t: Throwable) {
        // Bounce error back to the client thread for display, then stop.
        minecraft.execute {
          ChatUtils.sendSystemMessage("§cPathfinder crashed: ${t.message}", MessageType.DEFAULT)
          PathExecutor.stop()
        }
        return@runAsync
      }

      minecraft.execute {
        if (path == null) {
          ChatUtils.sendSystemMessage("§cNo path found.", MessageType.DEFAULT)
          PathExecutor.stop()
          return@execute
        }

        if (path.partial) {
          ChatUtils.sendSystemMessage(
            "§ePartial path (${path.nodes.size} nodes, ${path.timeElapsed.inWholeMilliseconds}ms).",
            MessageType.DEFAULT,
          )
        } else {
          ChatUtils.sendSystemMessage(
            "§aPath found: ${path.nodes.size} nodes in ${path.timeElapsed.inWholeMilliseconds}ms.",
            MessageType.DEBUG,
          )
        }

        PathExecutor.path = path
        // ── Initialize progress to the player's ACTUAL position on the spline ─────
        // The A* search ran for up to 200ms on a worker thread. During that time the
        // player kept moving (swimming, falling, drifting). If we start at progress=0
        // (sample 0 = the player's position when A* started), the nearest-point search
        // on the first PathingState tick may find the player is now closer to sample
        // 30+ — but the windowed search starts at hint 0 and might miss them, OR the
        // progress clamp limits the correction, leaving the lookahead target behind
        // the player. This causes the "turn around and swim the wrong way" bug.
        //
        // Fix: compute the nearest point on the spline to the player's CURRENT
        // position, and start there. Also find the nearest sample index for the
        // search hint. This makes the first tick's lookahead target correct.
        val currentPlayer = minecraft.player
        if (currentPlayer != null) {
          val currentPos = currentPlayer.position()
          // Find the nearest sample index by scanning ALL samples (the path just
          // started, so we can't trust any hint). This is O(n) but only runs once
          // per path.
          val nearestPoint = path.spline.nearestPointTo(
            currentPos,
            forceGlobalSearch = true,
          )
          PathExecutor.pathProgress = nearestPoint.arcLength
          PathExecutor.pathLastIndex = nearestPoint.sampleIndex
          /*
          val sampledPoints = path.spline.sampledPoints
          if (sampledPoints.isNotEmpty()) {
            var bestIdx = 0
            var bestDist = Double.MAX_VALUE
            for (i in sampledPoints.indices) {
              val d = sampledPoints[i].distanceToSqr(currentPos)
              if (d < bestDist) {
                bestDist = d
                bestIdx = i
              }
            }
            PathExecutor.pathProgress = path.spline.lengths[bestIdx]
            PathExecutor.pathLastIndex = bestIdx
          } else {
            PathExecutor.pathProgress = 0.0
            PathExecutor.pathLastIndex = 0
          }
        } else {
          PathExecutor.pathProgress = 0.0
          PathExecutor.pathLastIndex = 0
        }
        */
        } else {
          PathExecutor.pathProgress = 0.0
          PathExecutor.pathLastIndex = 0
        }
        PathExecutor.changeState(PathingState())
      }
    }
  }

  override fun exit() {
    // Nothing — the worker is fire-and-forget; if it's still running, it'll post its
    // result back via minecraft.execute, which will be a no-op if we've moved on.
  }

  override fun toString(): String = "CalculatingState"

  /**
   * Compute the water slowdown multiplier from the player's boots' Depth Strider level.
   *
   * Returns `1.0 - level/3.0`, clamped to `[0.0, 1.0]`:
   *  - No Depth Strider → 1.0 (full vanilla water drag)
   *  - Depth Strider I  → 0.667
   *  - Depth Strider II → 0.333
   *  - Depth Strider III → 0.0 (water treated as full speed)
   *
   * The multiplier is applied by [MovementContext.adjustWaterSlowdown] as
   * `1.0 + (rawSlowdown - 1.0) * multiplier`, so multiplier 0.0 collapses water
   * slowdown from 2.0 to 1.0 (full speed).
   */
  @Suppress("ReturnCount")
  private fun computeWaterSlowdownMultiplier(player: net.minecraft.client.player.LocalPlayer): Double {
    val boots: ItemStack = player.getItemBySlot(EquipmentSlot.FEET)
    if (boots.isEmpty) return 1.0

    val enchantments = boots.get(DataComponents.ENCHANTMENTS) ?: return 1.0
    // Look up the Depth Strider enchantment holder via the level's registry access.
    // In MC 1.21+, enchantments are registry-backed and ItemEnchantments.getLevel
    // requires a Holder<Enchantment>.
    val level = minecraft.level ?: return 1.0
    val registry = level.registryAccess().lookup(Registries.ENCHANTMENT).orElse(null)
      ?: return 1.0
    val depthStrider: Holder<Enchantment> = registry.getOrThrow(Enchantments.DEPTH_STRIDER)
    val dsLevel = enchantments.getLevel(depthStrider)
    if (dsLevel <= 0) return 1.0
    return (1.0 - dsLevel / 3.0).coerceIn(0.0, 1.0)
  }
}
