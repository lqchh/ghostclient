package org.cobalt.pathfinder

import java.awt.Color
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket
import net.minecraft.world.phys.AABB
import org.cobalt.Cobalt.minecraft
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.PacketEvent
import org.cobalt.event.impl.TickEvent
import org.cobalt.event.impl.WorldRenderEvent
import org.cobalt.module.impl.misc.Rotations
import org.cobalt.pathfinder.calculate.Path
import org.cobalt.pathfinder.executor.CalculatingState
import org.cobalt.pathfinder.executor.ExecutorState
import org.cobalt.pathfinder.executor.IdleState
import org.cobalt.pathfinder.executor.PausedState
import org.cobalt.pathfinder.executor.PathingState
import org.cobalt.ui.theme.ThemeManager
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.WorldRenderUtils

/**
 * Public entry point for pathfinding. Singleton object — exactly one pathfinder runs
 * at a time per client.
 *
 * Public API (kept stable for [org.cobalt.module.impl.misc.AutoSprint] and
 * [org.cobalt.command.impl.MainCommand]):
 *   - `running: Boolean` — true iff a path is being computed or followed.
 *   - `config: PathConfig?` — the current request's config, or null when idle.
 *   - `goTo(config: PathConfig)` — start a new path request. Cancels any in-progress one.
 *   - `stop()` — cancel the current request and return to [IdleState].
 *   - `changeState(state: ExecutorState)` — internal: transitions the state machine.
 *
 * Tick + render subscriptions live here so individual states don't need to register
 * themselves. State instances are short-lived; the singleton is what survives.
 *
 * Failsafe events (teleport, disconnect) are also subscribed here so we can pause
 * or stop cleanly even if a state forgets to check.
 */
object PathExecutor {

  // ─── Public state ──────────────────────────────────────────────────────────────

  /** True iff a path request is active (calculating or pathing). */
  var running: Boolean = false
    private set

  /** The current request's config. Null when idle. */
  var config: PathConfig? = null
    private set

  /** The current path. Null while calculating, non-null while pathing. */
  var path: Path? = null
    internal set

  /** Spline arc-length progress, in blocks. Updated by [PathingState] each tick. */
  var pathProgress: Double = 0.0
    internal set

  /** Index hint for the spline nearest-point search. Updated by [PathingState]. */
  var pathLastIndex: Int = 0
    internal set

  /** Counter for consecutive stuck-triggered re-paths. Reset to 0 on successful arrival. */
  var consecutiveRepaths: Int = 0
    internal set

  // ─── Internal state ────────────────────────────────────────────────────────────

  /** The current state machine state. Never null — [IdleState] when not running. */
  @Volatile
  private var state: ExecutorState = IdleState()

  /** True iff we got teleported this tick — PathingState checks this and pauses. */
  private var pendingTeleport: Boolean = false

  init {
    EventBus.register(this)
  }

  // ─── Public API ────────────────────────────────────────────────────────────────

  /**
   * Start a new pathfinding request. Cancels any in-progress request.
   *
   * If the config requests flight but the player cannot fly (no creative/ability),
   * posts a chat error and returns without starting.
   */
  fun goTo(config: PathConfig) {
    stop()

    if (config.useFlyMovement && !PlayerUtils.canFly) {
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.RED}Invalid path config: player cannot fly.",
      )
      return
    }

    this.config = config
    this.running = true
    this.consecutiveRepaths = 0
    changeState(CalculatingState())
  }

  /** Cancel any in-progress request and return to idle. Safe to call when already idle. */
  fun stop() {
    state.exit()
    state = IdleState()

    KeybindUtils.stopMovement()
    Rotations.stop()

    running = false
    config = null
    path = null
    pathProgress = 0.0
    pathLastIndex = 0
    consecutiveRepaths = 0
    pendingTeleport = false

    state.enter() // IdleState.enter() — defensive key cleanup.
  }

  /** Pause pathing without clearing the path. Currently unused externally. */
  fun pause() {
    if (state is PathingState) {
      changeState(PausedState())
    }
  }

  /** Resume pathing after a pause. */
  fun resume() {
    if (state is PausedState) {
      changeState(PathingState())
    }
  }

  /**
   * Internal: transition the state machine. Calls [ExecutorState.exit] on the old
   * state, swaps in the new state, then calls [ExecutorState.enter].
   *
   * Synchronized so the worker thread (CalculatingState completion) and the client
   * thread (TickEvent) don't race on transition.
   */
  internal fun changeState(newState: ExecutorState) {
    synchronized(this) {
      state.exit()
      state = newState
      state.enter()
    }

    ChatUtils.sendSystemMessage(
      "State → ${newState.javaClass.simpleName}",
      MessageType.DEBUG,
    )
  }

  // ─── Event subscriptions ───────────────────────────────────────────────────────

  /** Per-tick driver. */
  @SubscribeEvent
  fun onTick(ignored: TickEvent.Start) {
    // Hard failsafe: world/player gone → stop.
    if (minecraft.level == null || minecraft.player == null) {
      if (running) stop()
      return
    }

    // If a teleport was received, pause (or stop if already paused).
    if (pendingTeleport) {
      pendingTeleport = false
      if (running && state !is CalculatingState) {
        ChatUtils.sendSystemMessage("§eTeleport detected — re-pathing.", MessageType.DEFAULT)
        // Force a re-path from the new position.
        changeState(CalculatingState())
        return
      }
    }

    if (!running) return

    // Skip ticks while a GUI is open UNLESS we're already in PausedState (which handles
    // its own resume logic) or CalculatingState (which doesn't drive the player).
    if (minecraft.gui.screen() != null && state !is PausedState && state !is CalculatingState) {
      changeState(PausedState())
      return
    }

    state.onTick()
  }

  /** Per-frame render. Draws the path for visualisation. */
  @SubscribeEvent
  fun onRender(ignored: WorldRenderEvent) {
    if (!running) return
    if (minecraft.player == null || minecraft.level == null) return

    val theme = ThemeManager.activeTheme
    val currentPath = path ?: return

    // Don't draw anything while calculating (path is null anyway).
    if (state is CalculatingState) return

    val playerPos = PlayerUtils.position

    // Draw start (player) block.
    WorldRenderUtils.drawBlockPos(playerPos, theme.success)

    // Draw goal block.
    val goalNode = currentPath.nodes.last()
    WorldRenderUtils.drawBlockPos(
      BlockPos(goalNode.x, goalNode.y, goalNode.z),
      theme.error,
    )

    // Draw all path nodes as small accent markers.
    for (node in currentPath.nodes) {
      val bp = BlockPos(node.x, node.y, node.z)
      if (bp != playerPos) {
        WorldRenderUtils.drawBlockPos(bp, theme.accentPrimary)
      }
    }

    // Draw the spline as a smooth line.
    val splinePoints = currentPath.spline.sampledPoints
    if (splinePoints.size >= 2) {
      // Sample every Nth point to keep render cost down.
      val step = (splinePoints.size / 64).coerceAtLeast(1)
      var prev = splinePoints[0]
      var i = step
      while (i < splinePoints.size) {
        val curr = splinePoints[i]
        WorldRenderUtils.drawLine(prev, curr, theme.accentSecondary, esp = true, lineWidth = 2f)
        prev = curr
        i += step
      }
      // Final segment to the last point.
      if (prev != splinePoints.last()) {
        WorldRenderUtils.drawLine(prev, splinePoints.last(), theme.accentSecondary, esp = true, lineWidth = 2f)
      }
    }

    // Draw the current target (lookahead point) as a bright marker.
    val progress = pathProgress
    val target = currentPath.spline.sampleAt(progress + (config?.lookaheadBlocks ?: 2.0))
    WorldRenderUtils.drawBox(
      AABB(
        target.x - 0.2, target.y - 0.2, target.z - 0.2,
        target.x + 0.2, target.y + 0.2, target.z + 0.2,
      ),
      Color(0xFF, 0x88, 0x00),
      esp = true,
      lineWidth = 2f,
    )
  }

  /** Failsafe: teleport detection. */
  @SubscribeEvent
  fun onPacketReceive(event: PacketEvent.Receive) {
    if (!running) return
    if (event.packet is ClientboundPlayerPositionPacket) {
      pendingTeleport = true
    }
  }
}
