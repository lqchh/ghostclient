package org.cobalt.shellwise

import java.util.UUID
import net.minecraft.ChatFormatting
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket
import net.minecraft.world.entity.animal.turtle.Turtle
import org.cobalt.Cobalt.minecraft
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.PacketEvent
import org.cobalt.event.impl.TickEvent
import org.cobalt.module.ModuleCategory
import org.cobalt.module.impl.misc.Rotations
import org.cobalt.module.type.Script
import org.cobalt.pathfinder.PathConfig
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.pathfinder.goal.GoalEntity
import org.cobalt.ui.component.setting.impl.SliderSetting
import org.cobalt.ui.component.setting.impl.TextSetting
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.helper.Clock

/**
 * Shellwise macro — pathfinds to turtles (Hypixel "shellwise / shellfish" mobs) and
 * collects them by holding the use key on each one until it is collected.
 *
 * This is a deliberately simpler loop than [org.cobalt.joydive.JoyDiveMacro]: there is
 * no tap-then-chase dance. Once the player is in range, the rotation is locked on the
 * turtle and right-click is **held continuously** until the turtle entity despawns
 * (the collection signal). No downtime — the background scanner keeps the next target
 * pre-warmed.
 *
 * High-level state machine (driven by [onTick]):
 *
 *   IDLE ──start──▶ SEARCHING ──turtle found──▶ APPROACH ──in range──▶ COLLECTING
 *      ▲                │                         │                       │
 *      │                │ none 5s                 │ turtle gone           ▼ collected
 *      │                ▼                         ▼                     SEARCHING
 *      └─  RECOVERING  ◀────── (lost turtle) ◀──────────────────────────
 *            │  /is→6s→/warp murk
 *            ▼
 *         SEARCHING
 *
 * - **No tap/chase.** Unlike JoyDive, we go straight from APPROACH to holding use.
 *   Turtles don't flee the way dolphins do, so a continuous hold is both simpler and
 *   more reliable than discrete re-clicks.
 * - **Right-click held, not tapped.** The collection item is a use-item, so we hold
 *   the use key ([minecraft.options.keyUse]) until the turtle despawns.
 * - **Full rotation lock while collecting.** Uses [Rotations.start] with locking=true
 *   so the camera stays pinned on the turtle for the entire hold.
 * - **Lobby swap when none found.** After 5 seconds of scanning with no turtles, run
 *   `/is` → wait 6s → `/warp murk`, then resume.
 */
@Suppress("TooManyFunctions")
object ShellwiseMacro : Script(
  name = "ShellwiseMacro",
  category = ModuleCategory.FARMING,
) {

  // ─── Public stats (read by ShellwiseHUD) ─────────────────────────────────────

  @Volatile var turtlesCollected: Int = 0
    private set

  @Volatile var runtimeStartMs: Long = 0L
    private set

  @Volatile var failsafeTriggers: Int = 0
    private set

  @Volatile var stateLabel: String = "Idle"
    private set

  @Volatile var coinsPerHourEstimate: Double = 0.0
    private set

  /**
   * True while the macro is running. We track this separately from [enabled] because
   * [org.cobalt.module.type.Script] declares `toggleable = false`, which makes
   * Module.enabled's setter a no-op — so [enabled] never actually flips to true.
   * Use [isRunning] for all "is the macro active?" checks.
   */
  @Volatile
  var isRunning: Boolean = false
    private set

  /** User-configurable coins per turtle, used for the coins/hr estimate. Default 0. */
  var coinsPerTurtle by SliderSetting(
    name = "Coins per Turtle",
    description = "Estimated coin value per turtle collected — used for the Coins/Hr HUD stat",
    defaultValue = 0,
    min = 0,
    max = 100_000,
  )

  /** Ticks to wait while standing still during APPROACH before declaring "stuck". */
  private val stuckThresholdTicks by SliderSetting(
    name = "Stuck Threshold",
    description = "Ticks with no path progress during approach before re-pathing (60 = 3 seconds)",
    defaultValue = 60,
    min = 20,
    max = 200,
  )

  /** Item-name substring used to select the collection item from the hotbar. */
  var itemName by TextSetting(
    name = "Collection Item",
    description = "Hotbar item used to collect turtles. Usually a Net or Lasso.",
    defaultValue = "Net",
    placeholder = "Net",
  )

  // ─── Tuning constants ────────────────────────────────────────────────────────

  /**
   * Horizontal distance (squared, blocks²) within which the player can collect a
   * turtle. 9.0² → 3 blocks. Turtles are slow and the collection item has generous
   * reach; 3 blocks keeps the player out of the turtle's push radius.
   */
  private const val COLLECT_RANGE_SQ: Double = 9.0

  /** Vertical tolerance (blocks) for the collection range check. */
  private const val VERTICAL_TOLERANCE: Double = 4.0

  /** Min forward path progress per tick or the player is "stuck". */
  private const val STUCK_PROGRESS_THRESHOLD: Double = 0.02

  /** Ticks to settle the rotation before beginning the held use. */
  private const val COLLECT_WINDUP_TICKS: Int = 3

  /** Max ticks to spend holding use before giving up on this turtle. */
  private const val MAX_COLLECT_TICKS: Int = 200 // 10s

  /** How long (ticks) with no turtles found before triggering a lobby swap. */
  private const val NO_TARGET_FAILSAFE_TICKS: Long = 100L // 5 seconds

  // ─── Internal state ──────────────────────────────────────────────────────────

  private enum class MacroState {
    IDLE, SEARCHING, APPROACH, COLLECTING, RECOVERING,
  }

  @Volatile
  private var macroState: MacroState = MacroState.IDLE

  /** UUID of the turtle we're currently working on. Cleared on collection or loss. */
  @Volatile
  private var currentTargetUuid: UUID? = null

  /** Stuck-detection counter (path-progress based) for APPROACH. */
  private var stationaryTicks: Int = 0
  private var lastPathProgress: Double = 0.0

  /** Consecutive pathfinder failures — caps the failsafe trigger rate. */
  private var consecutivePathFailures: Int = 0

  /** Tick counter for the COLLECTING sub-state. */
  private var collectTicks: Int = 0

  /** Failsafe clock — drives the /is → wait 5s → /warp galatea sequence. */
  private val recoveryClock = Clock()

  /** Throttle for background scans (we also scan on state transitions). */
  private var lastScanTick: Long = 0L

  /** Ticks spent in SEARCHING without finding a turtle — gates the failsafe. */
  private var searchingTicks: Long = 0L

  /** Rolling window of recent collection timestamps (ms) — used for turtles/min. */
  private val recentCollectTimes = ArrayDeque<Long>()

  /** Tracks whether we're waiting on the post-/is warp (second phase of recovery). */
  private var warpingToGalatea: Boolean = false

  /** Set to true when the capture confirmation chat message arrives. */
  @Volatile
  private var captureConfirmed: Boolean = false

  /**
   * Substring of the chat message Hypixel sends when a shellwise is collected.
   * Case-insensitive substring match. Any message containing "shellwise" triggers
   * the confirmation.
   */
  private const val CAPTURE_MESSAGE_FRAGMENT = "shellwise"

  // ─── Script lifecycle ────────────────────────────────────────────────────────

  override fun onEnable() {
    // Toggle behavior: since Script.enabled never actually flips to true (Script is
    // non-toggleable, so the Module.enabled setter is a no-op), ScriptComponent will
    // call startScript() on every click. We treat a click while already running as
    // a stop request.
    if (isRunning) {
      onDisable()
      return
    }

    EventBus.register(this)
    isRunning = true
    resetState()
    runtimeStartMs = System.currentTimeMillis()
    turtlesCollected = 0
    failsafeTriggers = 0
    coinsPerHourEstimate = 0.0
    macroState = MacroState.SEARCHING
    stateLabel = "Searching"
    ShellwiseScanner.invalidate()
    ShellwiseScanner.refresh(force = true)
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.DARK_GREEN}ShellwiseMacro ${ChatFormatting.GREEN}started" +
        "${ChatFormatting.GRAY} — scanning for turtles...",
    )
  }

  override fun onDisable() {
    isRunning = false
    EventBus.unregister(this)
    PathExecutor.stop()
    Rotations.stop()
    KeybindUtils.setKeyState(minecraft.options.keyUse, false)
    KeybindUtils.stopMovement()
    resetState()
    stateLabel = "Idle"
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.DARK_GREEN}ShellwiseMacro ${ChatFormatting.RED}stopped",
    )
  }

  private fun resetState() {
    macroState = MacroState.IDLE
    currentTargetUuid = null
    stationaryTicks = 0
    lastPathProgress = 0.0
    consecutivePathFailures = 0
    collectTicks = 0
    searchingTicks = 0
    recoveryClock.reset()
    recentCollectTimes.clear()
    lastScanTick = 0L
    warpingToGalatea = false
    captureConfirmed = false
  }

  // ─── Tick driver ─────────────────────────────────────────────────────────────

  @SubscribeEvent
  fun onTick(@Suppress("UNUSED_PARAMETER") ignored: TickEvent.Start) {
    if (!isRunning) return
    if (minecraft.player == null || minecraft.level == null) return

    // Always update the stationary counter — used by APPROACH stuck detection.
    updateStationaryTicks()

    // Background scan heartbeat — every 20 ticks (~1s) or on demand.
    val tick = System.currentTimeMillis()
    if (tick - lastScanTick > 1000L) {
      ShellwiseScanner.refresh()
      lastScanTick = tick
    }

    when (macroState) {
      MacroState.IDLE -> Unit
      MacroState.SEARCHING -> tickSearching()
      MacroState.APPROACH -> tickApproach()
      MacroState.COLLECTING -> tickCollecting()
      MacroState.RECOVERING -> tickRecovering()
    }
  }

  // ─── Chat listener for capture confirmation ─────────────────────────────────

  /**
   * Watch for the capture confirmation message from Hypixel. The message contains
   * "shellwise" (case-insensitive). We only care about this while COLLECTING — the
   * flag is cleared when we enter the next collection or reset.
   */
  @SubscribeEvent
  fun onPacketReceive(event: PacketEvent.Receive) {
    if (!isRunning || macroState != MacroState.COLLECTING) return
    val message = when (val packet = event.packet) {
      is ClientboundSystemChatPacket -> packet.content.string
      is ClientboundDisguisedChatPacket -> packet.message.string
      else -> return
    }
    if (message.contains(CAPTURE_MESSAGE_FRAGMENT, ignoreCase = true)) {
      captureConfirmed = true
    }
  }

  // ─── State: SEARCHING ────────────────────────────────────────────────────────

  private fun tickSearching() {
    val target = ShellwiseScanner.next()
    if (target != null) {
      beginApproach(target)
      return
    }

    // No cached turtles — kick off a forced refresh and check how long we've been
    // searching. The scan runs on a worker thread and typically completes in
    // 100–400ms, so we wait up to 5 seconds before declaring a real "no turtles"
    // situation and triggering the failsafe.
    ShellwiseScanner.refresh(force = true)
    searchingTicks++
    if (searchingTicks >= NO_TARGET_FAILSAFE_TICKS) {
      // 5 seconds with no turtles found — trigger failsafe (lobby swap).
      searchingTicks = 0
      triggerFailsafe("No turtles found after 5 seconds of scanning")
    }
    // Otherwise stay in SEARCHING — next tick will retry.
  }

  // ─── State: APPROACH ─────────────────────────────────────────────────────────

  private fun beginApproach(target: ShellwiseScanner.TurtleTarget) {
    currentTargetUuid = target.uuid
    macroState = MacroState.APPROACH
    searchingTicks = 0
    stationaryTicks = 0
    lastPathProgress = 0.0
    stateLabel = "Approaching turtle"

    startPathingToCurrentTurtle()
  }

  /**
   * (Re)start the pathfinder toward the live position of [currentTargetUuid].
   * Uses a [GoalEntity] so the pathfinder re-paths automatically as the turtle drifts.
   */
  private fun startPathingToCurrentTurtle() {
    val uuid = currentTargetUuid ?: return
    val goal = GoalEntity(
      entitySupplier = { ShellwiseScanner.resolveEntity(uuid) },
      // Turtles drift slowly; 2.5 is tight enough to keep up without A* spam.
      repatherThreshold = 2.5,
    )
    val config = PathConfig(
      goal = goal,
      movements = if (PlayerUtils.canFly) PathConfig.movementsHybrid else PathConfig.movementsWalk,
      allowFly = PlayerUtils.canFly,
      allowParkour = true,
      allowWater = true,
      allowSwim = true,
      shouldSprint = true,
      yawJitter = true,
      lookaheadBlocks = 2.0,
      timeBudgetMs = 250L,
      returnBestNode = true,
    )
    PathExecutor.goTo(config)
  }

  private fun tickApproach() {
    val uuid = currentTargetUuid
    val player = minecraft.player
    if (uuid == null || player == null) {
      loseTurtle("target/player vanished during approach")
      return
    }

    val turtle = ShellwiseScanner.resolveEntity(uuid)
    if (turtle == null || !turtle.isAlive) {
      loseTurtle("turtle despawned during approach")
      return
    }

    // ── Arrival check FIRST ────────────────────────────────────────────────────
    // If we're within collection range, stop pathing and begin the held use.
    val horizSq = ShellwiseHelpers.horizontalDistanceSqBetween(player, turtle)
    val vertDist = kotlin.math.abs(player.y - turtle.y)
    if (horizSq <= COLLECT_RANGE_SQ && vertDist <= VERTICAL_TOLERANCE) {
      PathExecutor.stop()
      beginCollecting()
      return
    }

    // ── Pathfinder gave up ─────────────────────────────────────────────────────
    if (!PathExecutor.running) {
      consecutivePathFailures++
      if (consecutivePathFailures >= 3) {
        triggerFailsafe("Pathfinder failed $consecutivePathFailures times in a row")
        return
      }
      // Retry — re-path from the player's current position.
      startPathingToCurrentTurtle()
      return
    }

    // ── Stuck detection ────────────────────────────────────────────────────────
    if (stationaryTicks > stuckThresholdTicks) {
      ShellwiseScanner.markTemporarilyAvoided(uuid)
      consecutivePathFailures++
      if (consecutivePathFailures >= 5) {
        triggerFailsafe("Stuck $consecutivePathFailures times — giving up")
        return
      }
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Stuck approaching turtle — re-pathing " +
          "(attempt $consecutivePathFailures/5)",
        MessageType.DEBUG,
      )
      stationaryTicks = 0
      startPathingToCurrentTurtle()
    }
  }

  // ─── State: COLLECTING ───────────────────────────────────────────────────────

  /**
   * Enter COLLECTING: lock rotation on the turtle, then HOLD right-click with the
   * collection item until the turtle is collected (it despawns). No tap/chase — a
   * single continuous hold.
   */
  private fun beginCollecting() {
    macroState = MacroState.COLLECTING
    collectTicks = 0
    captureConfirmed = false
    stateLabel = "Collecting turtle"

    ShellwiseHelpers.ensureItemHeld(itemName)
    snapRotationToCurrentTurtle()
  }

  private fun tickCollecting() {
    val uuid = currentTargetUuid
    val player = minecraft.player
    collectTicks++

    if (uuid == null || player == null) {
      loseTurtle("target/player vanished during collection")
      return
    }

    // ── CAPTURE CONFIRMED! ─────────────────────────────────────────────────────
    // The server sent a chat message containing "shellwise" — the collection is
    // confirmed. Release the use key and move on immediately.
    if (captureConfirmed) {
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      onTurtleCollected(uuid)
      return
    }

    // ── Turtle despawned without confirmation — NOT a collection. ───────────────
    // The entity may have died to low HP without actually being collected, or it
    // briefly vanished due to a packet. Don't count it — re-scan for more.
    val turtle = ShellwiseScanner.resolveEntity(uuid)
    if (turtle == null || !turtle.isAlive) {
      // Entity is gone but we never got the chat confirmation. Wait a few more
      // ticks for the chat packet to arrive (it can lag behind the entity removal
      // by 1–3 ticks). Only give up after a brief grace window.
      if (collectTicks > COLLECT_WINDUP_TICKS + 10) {
        KeybindUtils.setKeyState(minecraft.options.keyUse, false)
        ChatUtils.sendSystemMessage(
          "${ChatFormatting.YELLOW}Turtle entity vanished without capture confirmation — skipping",
          MessageType.DEBUG,
        )
        ShellwiseScanner.markTemporarilyAvoided(uuid)
        currentTargetUuid = null
        Rotations.stop()
        macroState = MacroState.SEARCHING
        stateLabel = "Searching"
      }
      // Still hold use and wait — the chat message may arrive next tick.
      return
    }

    // Keep the rotation locked on the turtle's current position.
    snapRotationToCurrentTurtle()

    // ── Windup phase: wait a few ticks before holding use, so rotation arrives. ──
    if (collectTicks < COLLECT_WINDUP_TICKS) {
      return
    }

    // ── Hold the use key down continuously until the capture message arrives. ────
    if (collectTicks == COLLECT_WINDUP_TICKS) {
      if (ShellwiseHelpers.ensureItemHeld(itemName)) {
        KeybindUtils.setKeyState(minecraft.options.keyUse, true)
      }
      return
    }

    // While holding, keep the key pressed. setKeyState is idempotent if already down,
    // but re-applying guards against an external release (e.g. a GUI flicker).
    KeybindUtils.setKeyState(minecraft.options.keyUse, true)

    // ── Safety cap: give up after too long. ─────────────────────────────────────
    if (collectTicks >= MAX_COLLECT_TICKS) {
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Giving up on turtle $uuid — not collected after " +
          "${MAX_COLLECT_TICKS / 20}s",
        MessageType.DEBUG,
      )
      ShellwiseScanner.markTemporarilyAvoided(uuid)
      currentTargetUuid = null
      Rotations.stop()
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
    }
  }

  // ─── Collection + loss handlers ──────────────────────────────────────────────

  private fun onTurtleCollected(uuid: UUID) {
    turtlesCollected++
    consecutivePathFailures = 0 // Reset — we successfully collected a turtle.
    ShellwiseScanner.markCollected(uuid)
    recentCollectTimes.addLast(System.currentTimeMillis())
    // Trim to last 5 minutes only.
    val cutoff = System.currentTimeMillis() - 5 * 60 * 1000L
    while (recentCollectTimes.isNotEmpty() && recentCollectTimes.first() < cutoff) {
      recentCollectTimes.removeFirst()
    }
    recomputeCoinsPerHour()

    currentTargetUuid = null
    Rotations.stop()

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.GREEN}Turtle collected! " +
        "${ChatFormatting.AQUA}Total: $turtlesCollected",
    )

    // Pre-warm the next target so there's zero downtime.
    val nextTarget = ShellwiseScanner.next()
    if (nextTarget != null) {
      beginApproach(nextTarget)
    } else {
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
      ShellwiseScanner.refresh(force = true)
    }
  }

  /**
   * Called when the current turtle is lost (despawned / out of range). Marks it
   * temporarily avoided and returns to SEARCHING — unless this is happening a lot,
   * in which case we trigger the failsafe.
   */
  private fun loseTurtle(reason: String) {
    val uuid = currentTargetUuid
    PathExecutor.stop()
    Rotations.stop()
    KeybindUtils.setKeyState(minecraft.options.keyUse, false)
    if (uuid != null) {
      ShellwiseScanner.markTemporarilyAvoided(uuid)
    }
    currentTargetUuid = null
    consecutivePathFailures++
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.YELLOW}Lost turtle — $reason " +
        "(loss $consecutivePathFailures)",
      MessageType.DEBUG,
    )
    if (consecutivePathFailures >= 5) {
      triggerFailsafe("Lost $consecutivePathFailures turtles in a row — $reason")
      return
    }
    macroState = MacroState.SEARCHING
    stateLabel = "Searching"
    ShellwiseScanner.refresh(force = true)
  }

  // ─── State: RECOVERING (lobby swap) ──────────────────────────────────────────

  private fun triggerFailsafe(reason: String) {
    failsafeTriggers++
    macroState = MacroState.RECOVERING
    stateLabel = "Recovering — $reason"
    searchingTicks = 0
    warpingToGalatea = false

    PathExecutor.stop()
    Rotations.stop()
    KeybindUtils.setKeyState(minecraft.options.keyUse, false)
    KeybindUtils.stopMovement()
    currentTargetUuid = null

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.RED}ShellwiseMacro failsafe triggered: $reason",
    )
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.GRAY}Running /is → 6s → /warp murk...",
    )

    ShellwiseScanner.invalidate()
    ChatUtils.sendCommand("is")
    recoveryClock.schedule(6_000L)
  }

  private fun tickRecovering() {
    // Phase 1: waiting for /is to land. When the 6s clock elapses, send /warp murk
    // and enter phase 2.
    if (!warpingToGalatea) {
      if (!recoveryClock.isScheduled) return
      if (!recoveryClock.passed()) return

      recoveryClock.reset()
      warpingToGalatea = true
      ChatUtils.sendCommand("warp murk")
      stateLabel = "Recovering — warping to Murk"
      // Give the warp a couple seconds to land, then re-enter searching.
      ShellwiseTickScheduler.schedule(40L) {
        if (!isRunning) return@schedule
        ShellwiseScanner.refresh(force = true)
        macroState = MacroState.SEARCHING
        stateLabel = "Searching"
        warpingToGalatea = false
      }
      return
    }

    // Phase 2: parked until the scheduler flips us back to SEARCHING.
  }

  // ─── Rotation helper ─────────────────────────────────────────────────────────

  /** Recompute the look-at rotation toward the current turtle and pin it (locking). */
  private fun snapRotationToCurrentTurtle() {
    val player = minecraft.player ?: return
    val uuid = currentTargetUuid ?: return
    val turtle: Turtle = ShellwiseScanner.resolveEntity(uuid) ?: return
    val eyePos = player.eyePosition
    val aim = ShellwiseHelpers.aimPoint(turtle)
    val rot = ShellwiseHelpers.lookAt(eyePos, aim)
    Rotations.start(rot, locking = true)
  }

  // ─── Stuck detection + stats ─────────────────────────────────────────────────

  /**
   * Path-progress-based stuck detection for APPROACH. If path progress hasn't
   * increased by more than [STUCK_PROGRESS_THRESHOLD] for [stuckThresholdTicks]
   * ticks, the player is stuck.
   */
  private fun updateStationaryTicks() {
    if (macroState != MacroState.APPROACH || !PathExecutor.running || PathExecutor.path == null) {
      stationaryTicks = 0
      lastPathProgress = PathExecutor.pathProgress
      return
    }

    val currentProgress = PathExecutor.pathProgress
    val progressDelta = currentProgress - lastPathProgress
    lastPathProgress = currentProgress

    if (progressDelta > STUCK_PROGRESS_THRESHOLD) {
      stationaryTicks = 0
    } else {
      stationaryTicks++
    }
  }

  /** Recompute the rolling coins/hour estimate based on recent collection times. */
  private fun recomputeCoinsPerHour() {
    if (recentCollectTimes.isEmpty()) {
      coinsPerHourEstimate = 0.0
      return
    }
    val span = (System.currentTimeMillis() - recentCollectTimes.first()).coerceAtLeast(1L)
    val perMinute = recentCollectTimes.size.toDouble() / (span / 60_000.0)
    coinsPerHourEstimate = perMinute * 60.0 * coinsPerTurtle
  }
}
