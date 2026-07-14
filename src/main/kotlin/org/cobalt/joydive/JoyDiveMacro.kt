package org.cobalt.joydive

import java.util.UUID
import net.minecraft.ChatFormatting
import net.minecraft.world.entity.animal.dolphin.Dolphin
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.TickEvent
import org.cobalt.module.ModuleCategory
import org.cobalt.module.impl.misc.Rotations
import org.cobalt.module.type.Script
import org.cobalt.pathfinder.PathConfig
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.pathfinder.goal.GoalEntity
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.helper.Clock

/**
 * JoyDive macro — pathfinds to dolphins and catches them with the Turbo Fishing Net.
 *
 * The full gameplay loop, per the spec:
 *
 *   1. SEARCHING — find the nearest dolphin via [JoyDiveDolphinScanner].
 *   2. APPROACH — pathfind to it using [GoalEntity] (a dynamic goal that re-paths as
 *      the dolphin swims around).
 *   3. TAP — once close, stop pathing, lock rotation on the dolphin, and fire ONE
 *      right-click with the Turbo Fishing Net. This "tags" the dolphin (on Galatea,
 *      a single net use on a dolphin makes it start to flee / lead you to treasure).
 *   4. CHASE — follow the dolphin wherever it goes. The dynamic [GoalEntity] keeps
 *      re-pathing to its current position.
 *   5. CATCH — when the dolphin stops moving (its displacement drops below
 *      [STOP_THRESHOLD_BLOCKS] for [STATIONARY_TICKS_REQUIRED] ticks), close in and
 *      HOLD right-click with the Turbo Fishing Net on it until it's caught (the
 *      dolphin entity despawns while we're actively netting it).
 *   6. Move on to the next dolphin. If there are none, do a lobby swap:
 *      `/is` → wait 5s → `/murk`, then resume.
 *
 * High-level state machine (driven by [onTick]):
 *
 *   IDLE ──start──▶ SEARCHING ──dolphin found──▶ APPROACH ──in tap range──▶ TAP
 *      ▲                │                          │                         │ tapped
 *      │                │ none 5s                  │ dolphin gone            ▼
 *      │                ▼                          ▼                       CHASE
 *      └─  RECOVERING  ◀──────────────────────── (lost dolphin) ◀──────────  │
 *            │  /is→5s→/galatea                                                 │ dolphin stopped
 *            ▼                                                                 ▼
 *         SEARCHING                                                          CATCH ──caught──▶ SEARCHING
 *                                                                              │ fled
 *                                                                              └─▶ CHASE
 *
 * - **No downtime.** [JoyDiveDolphinScanner.refresh] runs in the background; the
 *   instant the current dolphin is caught, [next] returns the queued target.
 * - **Right-click, not left.** The Turbo Fishing Net is a use-item, so we hold the
 *   use key ([minecraft.options.keyUse]), not the attack key.
 * - **Full rotation lock while netting.** Uses [Rotations.start] with locking=true so
 *   the camera stays pinned on the dolphin for the entire catch.
 * - **Failsafe.** Three triggers fire the lobby-swap loop:
 *     1. [JoyDiveDolphinScanner.next] returns null after 5 seconds of scanning.
 *     2. The target dolphin despawns / goes out of range during APPROACH or CHASE.
 *     3. The player gets stuck (no path progress) for too long.
 */
object JoyDiveMacro : Script(
  name = "JoyDiveMacro",
  category = ModuleCategory.FARMING,
  backgroundResourcePath = "/assets/cobalt/ui/scripts/joydive.svg",
) {

  // ─── Public stats (read by JoyDiveHUD) ───────────────────────────────────────

  @Volatile var dolphinsCaught: Int = 0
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

  /** User-configurable coins per dolphin, used for the coins/hr estimate. Default 0. */
  var coinsPerDolphin by org.cobalt.ui.component.setting.impl.SliderSetting(
    name = "Coins per Dolphin",
    description = "Estimated coin value per dolphin caught — used for the Coins/Hr HUD stat",
    defaultValue = 0,
    min = 0,
    max = 100_000,
  )

  /** Ticks to wait while standing still during APPROACH before declaring "stuck". */
  private val stuckThresholdTicks by org.cobalt.ui.component.setting.impl.SliderSetting(
    name = "Stuck Threshold",
    description = "Ticks with no path progress during approach before re-pathing (60 = 3 seconds)",
    defaultValue = 60,
    min = 20,
    max = 200,
  )

  // ─── Tuning constants ────────────────────────────────────────────────────────

  /**
   * Horizontal distance (squared, in blocks²) within which the player is considered
   * "in tap range" of a dolphin and can swing the net. 16.0² → 4 blocks. Dolphins
   * are ~0.9 wide and the net has generous reach; 4 blocks avoids the player having
   * to stand literally inside the dolphin (which pushes it away).
   */
  private const val TAP_RANGE_SQ: Double = 16.0

  /** Horizontal distance (squared) within which the player can hold the net to catch. */
  private const val CATCH_RANGE_SQ: Double = 9.0

  /** Vertical tolerance (blocks) for tap/catch range checks. */
  private const val VERTICAL_TOLERANCE: Double = 4.0

  /**
   * A dolphin is considered "stopped" (catchable) when it moves less than this many
   * blocks per tick, averaged. 0.05 blocks/tick ≈ 1 block/second — anything below
   * this is clearly not actively fleeing.
   */
  private const val STOP_THRESHOLD_BLOCKS: Double = 0.05

  /**
   * How many consecutive ticks the dolphin must be under [STOP_THRESHOLD_BLOCKS]
   * before we transition CHASE → CATCH. 40 ticks = 2 seconds of stillness. This
   * avoids misclassifying a brief pause mid-swim as "stopped".
   */
  private const val STATIONARY_TICKS_REQUIRED: Int = 40

  /**
   * Per-tick movement threshold below which a dolphin is "drifting" rather than
   * actively fleeing. Used to accumulate [stationaryTicks]. 0.06² ≈ tiny jitter.
   * Squared for cheap comparison.
   */
  private const val DRIFT_SQ: Double = 0.06 * 0.06

  /**
   * If a dolphin moves more than this many blocks in a single tick, it's definitely
   * still fleeing — reset the stationary counter hard. 0.5 blocks/tick is faster than
   * the player can sprint-swim, so any dolphin doing this is actively running.
   * Squared for cheap comparison.
   */
  private const val FLEEING_SQ: Double = 0.5 * 0.5

  /** Min forward path progress per tick or the player is "stuck". */
  private const val STUCK_PROGRESS_THRESHOLD: Double = 0.02

  /** Let a path settle before re-evaluating the target switch. */
  private const val TARGET_SWITCH_COOLDOWN_MS: Long = 1_000L

  /** Hysteresis (squared, blocks²) for switching to a closer dolphin. 6.25 ≈ 2.5 blocks. */
  private const val SWITCH_HYSTERESIS_SQ: Double = 6.25

  /** Ticks the use key is held before the first re-click during CATCH (settle time). */
  private const val CATCH_WINDUP_TICKS: Int = 5

  /** Max ticks to spend in CATCH before giving up on this dolphin. */
  private const val MAX_CATCH_TICKS: Int = 240 // 12s

  /** Ticks between re-clicks while holding the net in CATCH. */
  private const val CATCH_RECCLICK_INTERVAL_TICKS: Int = 20

  /** Ticks to settle after a TAP before starting the chase. */
  private const val TAP_SETTLE_TICKS: Int = 12

  /**
   * After a tap right-click, wait this many ticks before checking whether the dolphin
   * moved. Gives the server time to process the use-action and update the dolphin's
   * movement state.
   */
  private const val TAP_CHECK_DELAY_TICKS: Int = 10

  /**
   * Max tap retries before giving up on this dolphin. Each retry re-aims at the
   * dolphin and fires another right-click. If the dolphin doesn't flee after this
   * many attempts, it's likely bugged or the net missed — skip it.
   */
  private const val MAX_TAP_RETRIES: Int = 5

  /**
   * Squared movement threshold (blocks²) for "the dolphin started fleeing after the tap".
   * 0.3² ≈ 0.09 blocks — anything above this is definitely the dolphin reacting to
   * the net, not just server-side jitter.
   */
  private const val TAP_FLED_SQ: Double = 0.09

  /**
   * Minimum gap (ticks) between re-paths while CHASING a dolphin. A moving target
   * means the pathfinder frequently reaches the dolphin's *snapshot* position, the
   * path completes, and we need a new one. Re-pathing every tick causes a tight
   * "Reached destination" loop that spams chat and burns CPU. 10 ticks (0.5s) keeps
   * the chase responsive without the spam — dolphins swim slower than 1 block/0.5s
   * when fleeing, so we won't lose them.
   */
  private const val CHASE_REPATH_COOLDOWN_TICKS: Int = 10

  /**
   * Min distance (squared, blocks²) the dolphin must have moved before we bother
   * re-pathing in CHASE. If the path completed but the dolphin is still within
   * ~1 block of where the path aimed, re-pathing is pointless (the new path would
   * complete instantly too). 1.0² = 1 block.
   */
  private const val CHASE_REPATH_MIN_DOLPHIN_MOVE_SQ: Double = 1.0

  // ─── Internal state ──────────────────────────────────────────────────────────

  private enum class MacroState {
    IDLE, SEARCHING, APPROACH, TAP, CHASE, CATCH, RECOVERING,
  }

  @Volatile
  private var macroState: MacroState = MacroState.IDLE

  /** UUID of the dolphin we're currently working on. Cleared on catch or loss. */
  @Volatile
  private var currentTargetUuid: UUID? = null

  /** Stuck-detection counter (path-progress based) for APPROACH. */
  private var stationaryTicks: Int = 0
  private var lastPathProgress: Double = 0.0

  /** Time the current approach path was started, used to debounce target switching. */
  private var pathStartedAtMs: Long = 0L

  /** Consecutive pathfinder failures — caps the FAILSAFE trigger rate. */
  private var consecutivePathFailures: Int = 0

  /** Per-dolphin stillness tracking for CHASE → CATCH. */
  private var dolphinStationaryTicks: Int = 0
  private var lastDolphinPos: Vec3 = Vec3.ZERO

  /** Ticks since the last re-path in CHASE — throttles the re-path loop. */
  private var ticksSinceChaseRepath: Int = 0

  /** Dolphin position at the moment of the last CHASE re-path. */
  private var dolphinPosAtLastRepath: Vec3 = Vec3.ZERO

  /** Timestamp when CHASE started — used for time-based chase timeout. */
  private var chaseStartedAtMs: Long = 0L

  /** Tick counters for TAP and CATCH sub-states. */
  private var tapTicks: Int = 0
  private var tapRetryCount: Int = 0
  private var tappedOnce: Boolean = false
  /** Dolphin position snapshot taken right before each tap — used to check if it fled. */
  private var dolphinPosBeforeTap: Vec3 = Vec3.ZERO
  private var catchTicks: Int = 0
  private var catchReclickCount: Int = 0

  /** Failsafe clock — drives the /is → wait 5s → /galatea sequence. */
  private val recoveryClock = Clock()

  /** Throttle for background scans (we also scan on state transitions). */
  private var lastScanTick: Long = 0L

  /** Ticks spent in SEARCHING without finding a dolphin — used to gate the failsafe. */
  private var searchingTicks: Long = 0L

  /** Rolling window of recent catch timestamps (ms) — used for dolphins/min. */
  private val recentCatchTimes = ArrayDeque<Long>()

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
    dolphinsCaught = 0
    failsafeTriggers = 0
    coinsPerHourEstimate = 0.0
    macroState = MacroState.SEARCHING
    stateLabel = "Searching"
    JoyDiveDolphinScanner.invalidate()
    JoyDiveDolphinScanner.refresh(force = true)
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.AQUA}JoyDiveMacro ${ChatFormatting.GREEN}started" +
        "${ChatFormatting.GRAY} — scanning for dolphins...",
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
      "${ChatFormatting.AQUA}JoyDiveMacro ${ChatFormatting.RED}stopped",
    )
  }

  private fun resetState() {
    macroState = MacroState.IDLE
    currentTargetUuid = null
    stationaryTicks = 0
    lastPathProgress = 0.0
    pathStartedAtMs = 0L
    consecutivePathFailures = 0
    dolphinStationaryTicks = 0
    lastDolphinPos = Vec3.ZERO
    ticksSinceChaseRepath = 0
    dolphinPosAtLastRepath = Vec3.ZERO
    chaseStartedAtMs = 0L
    tapTicks = 0
    tapRetryCount = 0
    tappedOnce = false
    dolphinPosBeforeTap = Vec3.ZERO
    catchTicks = 0
    catchReclickCount = 0
    tappedOnce = false
    searchingTicks = 0
    recoveryClock.reset()
    recentCatchTimes.clear()
    lastScanTick = 0L
  }

  // ─── Tick driver ─────────────────────────────────────────────────────────────

  @SubscribeEvent
  fun onTick(ignored: TickEvent.Start) {
    if (!isRunning) return
    if (minecraft.player == null || minecraft.level == null) return

    // Always update stationary counter — used by APPROACH stuck detection.
    updateStationaryTicks()

    // Background scan heartbeat — every 20 ticks (~1s) or on demand.
    val tick = System.currentTimeMillis()
    if (tick - lastScanTick > 1000L) {
      JoyDiveDolphinScanner.refresh()
      lastScanTick = tick
    }

    when (macroState) {
      MacroState.IDLE -> Unit
      MacroState.SEARCHING -> tickSearching()
      MacroState.APPROACH -> tickApproach()
      MacroState.TAP -> tickTap()
      MacroState.CHASE -> tickChase()
      MacroState.CATCH -> tickCatch()
      MacroState.RECOVERING -> tickRecovering()
    }
  }

  // ─── State: SEARCHING ────────────────────────────────────────────────────────

  private fun tickSearching() {
    val target = JoyDiveDolphinScanner.next()
    if (target != null) {
      beginApproach(target)
      return
    }

    // No cached dolphins — kick off a forced refresh and check how long we've been
    // searching. The scan runs on a worker thread and typically completes in
    // 100–400ms, so we wait up to 5 seconds before declaring a real "no dolphins"
    // situation and triggering the failsafe.
    JoyDiveDolphinScanner.refresh(force = true)
    searchingTicks++
    if (searchingTicks >= 100L) {
      // 100 ticks = 5 seconds with no dolphins found — trigger failsafe (lobby swap).
      searchingTicks = 0
      triggerFailsafe("No dolphins found after 5 seconds of scanning")
    }
    // Otherwise stay in SEARCHING — next tick will retry.
  }

  // ─── State: APPROACH ─────────────────────────────────────────────────────────

  private fun beginApproach(target: JoyDiveDolphinScanner.DolphinTarget) {
    currentTargetUuid = target.uuid
    macroState = MacroState.APPROACH
    searchingTicks = 0
    stationaryTicks = 0
    lastPathProgress = 0.0
    pathStartedAtMs = System.currentTimeMillis()
    tappedOnce = false
    stateLabel = "Approaching dolphin"

    startPathingToCurrentDolphin()
  }

  /**
   * (Re)start the pathfinder toward the live position of [currentTargetUuid].
   * Uses a [GoalEntity] so the pathfinder re-paths automatically as the dolphin
   * swims. Called at the start of APPROACH and on every CHASE tick if the path has
   * stopped.
   */
  private fun startPathingToCurrentDolphin() {
    val uuid = currentTargetUuid ?: return
    val goal = GoalEntity(
      entitySupplier = { JoyDiveDolphinScanner.resolveEntity(uuid) },
      // Re-path whenever the dolphin drifts 2.5 blocks from where we last aimed —
      // tight enough to stay on a fleeing dolphin, loose enough to avoid spamming A*.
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
      loseDolphin("target/player vanished during approach")
      return
    }

    val dolphin = JoyDiveDolphinScanner.resolveEntity(uuid)
    if (dolphin == null || !dolphin.isAlive) {
      loseDolphin("dolphin despawned during approach")
      return
    }

    // ── Arrival check FIRST ────────────────────────────────────────────────────
    // If we're within tap range, stop pathing and tap the dolphin.
    val horizSq = JoyDiveHelpers.horizontalDistanceSqBetween(player, dolphin)
    val vertDist = kotlin.math.abs(player.y - dolphin.y)
    if (horizSq <= TAP_RANGE_SQ && vertDist <= VERTICAL_TOLERANCE) {
      PathExecutor.stop()
      beginTap()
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
      startPathingToCurrentDolphin()
      return
    }

    // ── Stuck detection ────────────────────────────────────────────────────────
    if (stationaryTicks > stuckThresholdTicks) {
      JoyDiveDolphinScanner.markTemporarilyAvoided(uuid)
      consecutivePathFailures++
      if (consecutivePathFailures >= 5) {
        triggerFailsafe("Stuck $consecutivePathFailures times — giving up")
        return
      }
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Stuck approaching dolphin — re-pathing " +
          "(attempt $consecutivePathFailures/5)",
        MessageType.DEBUG,
      )
      // Re-path to the same dolphin (it's just avoided, not lost) after a brief pause.
      stationaryTicks = 0
      startPathingToCurrentDolphin()
    }
  }

  // ─── State: TAP ──────────────────────────────────────────────────────────────

  /**
   * Enter TAP: lock rotation on the dolphin and fire a right-click with the
   * Turbo Fishing Net to tag it. If the dolphin doesn't flee after the tap, retry
   * up to [MAX_TAP_RETRIES] times before giving up.
   */
  private fun beginTap() {
    macroState = MacroState.TAP
    tapTicks = 0
    tappedOnce = false
    stateLabel = "Tapping dolphin"

    // Snapshot the dolphin's position BEFORE we tap — we'll compare after the
    // tap to see if it started fleeing.
    dolphinPosBeforeTap = currentDolphinPosOrZero()

    // Make sure the Turbo Fishing Net is in hand before we swing it.
    JoyDiveHelpers.ensureNetHeld()
    snapRotationToCurrentDolphin()
  }

  private fun tickTap() {
    val uuid = currentTargetUuid
    val player = minecraft.player
    if (uuid == null || player == null) {
      loseDolphin("target/player vanished during tap")
      return
    }
    val dolphin = JoyDiveDolphinScanner.resolveEntity(uuid)
    if (dolphin == null || !dolphin.isAlive) {
      loseDolphin("dolphin despawned during tap")
      return
    }

    tapTicks++

    // Keep the rotation locked on the dolphin (it may be drifting even pre-tap).
    snapRotationToCurrentDolphin()

    // Fire one right-click at tick 2 (after ensureNetHeld in beginTap has had time).
    if (!tappedOnce && tapTicks >= 2) {
      if (JoyDiveHelpers.ensureNetHeld()) {
        // Re-snapshot position right before the click so movement measurement is tight.
        dolphinPosBeforeTap = dolphin.position()
        KeybindUtils.setKeyState(minecraft.options.keyUse, true)
        JoyDiveTickScheduler.schedule(1L) {
          KeybindUtils.setKeyState(minecraft.options.keyUse, false)
        }
        tappedOnce = true
      }
    }

    // ── After the check delay, see if the dolphin fled. ───────────────────────────
    if (tapTicks >= TAP_CHECK_DELAY_TICKS && tappedOnce) {
      val movedSq = JoyDiveHelpers.movementSq(dolphin, dolphinPosBeforeTap)

      if (movedSq >= TAP_FLED_SQ) {
        // Dolphin reacted to the tap — it moved! Transition to CHASE.
        KeybindUtils.setKeyState(minecraft.options.keyUse, false)
        ChatUtils.sendSystemMessage(
          "${ChatFormatting.AQUA}Dolphin fled after tap — chasing...",
          MessageType.DEBUG,
        )
        // Seed the dolphin stillness tracker.
        lastDolphinPos = dolphin.position()
        dolphinStationaryTicks = 0
        beginChase()
        return
      }

      // Dolphin didn't move — retry the tap.
      if (tapRetryCount < MAX_TAP_RETRIES) {
        tapRetryCount++
        // Reset for another attempt: re-snapshot position, re-aim, re-click.
        tapTicks = 0
        tappedOnce = false
        dolphinPosBeforeTap = dolphin.position()
        snapRotationToCurrentDolphin()
        ChatUtils.sendSystemMessage(
          "${ChatFormatting.YELLOW}Dolphin didn't flee — tap retry " +
            "$tapRetryCount/$MAX_TAP_RETRIES",
          MessageType.DEBUG,
        )
        return
      }

      // Exhausted retries — dolphin isn't responding to taps. Skip it.
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Dolphin didn't flee after $MAX_TAP_RETRIES taps — skipping",
        MessageType.DEBUG,
      )
      JoyDiveDolphinScanner.markTemporarilyAvoided(uuid)
      currentTargetUuid = null
      Rotations.stop()
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
      JoyDiveDolphinScanner.refresh(force = true)
    }
  }

  // ─── State: CHASE ────────────────────────────────────────────────────────────

  private fun beginChase() {
    macroState = MacroState.CHASE
    stateLabel = "Chasing dolphin"
    // Restart the pathfinder toward the dolphin's current position — it has likely
    // moved during the tap settle. Seed the re-path throttle trackers.
    ticksSinceChaseRepath = 0
    dolphinPosAtLastRepath = currentDolphinPosOrZero()
    consecutivePathFailures = 0
    chaseStartedAtMs = System.currentTimeMillis()
    startPathingToCurrentDolphin()
  }

  private fun tickChase() {
    val uuid = currentTargetUuid
    val player = minecraft.player
    if (uuid == null || player == null) {
      loseDolphin("target/player vanished during chase")
      return
    }
    val dolphin = JoyDiveDolphinScanner.resolveEntity(uuid)
    if (dolphin == null || !dolphin.isAlive) {
      loseDolphin("dolphin despawned during chase")
      return
    }

    // Time-based chase timeout — if we've been chasing for too long, give up.
    if (System.currentTimeMillis() - chaseStartedAtMs > 90_000L) {
      loseDolphin("chase timed out after 90 seconds")
      return
    }

    // Track the dolphin's movement to detect when it "stops" (becomes catchable).
    val curPos = dolphin.position()
    val movedSq = JoyDiveHelpers.movementSq(dolphin, lastDolphinPos)
    lastDolphinPos = curPos

    when {
      movedSq >= FLEEING_SQ -> {
        // Definitely still fleeing — hard reset the stillness counter.
        dolphinStationaryTicks = 0
      }
      movedSq <= DRIFT_SQ -> {
        // Barely moved — accumulate stillness.
        dolphinStationaryTicks++
      }
      else -> {
        // Small movement — don't fully reset, but don't accumulate either. This lets
        // a dolphin that's "mostly stopped but fidgeting" still reach the threshold.
      }
    }

    // ── If the dolphin has stopped, close in and catch it. ──────────────────────
    if (dolphinStationaryTicks >= STATIONARY_TICKS_REQUIRED) {
      PathExecutor.stop()
      beginCatch()
      return
    }

    // ── Keep following, but THROTTLE re-paths. ──────────────────────────────────
    // A fleeing dolphin is a moving target. The dynamic GoalEntity re-paths mid-path
    // when the dolphin drifts, but if the path COMPLETES (player reached the
    // dolphin's snapshot position), PathingState calls PathExecutor.stop() and prints
    // "Reached destination". Without a throttle here, we'd re-path every tick,
    // spamming chat with "Reached destination" dozens of times per second and burning
    // CPU on A* calls that complete instantly. So:
    //   - only re-path if at least [CHASE_REPATH_COOLDOWN_TICKS] ticks have passed
    //     since the last re-path, AND
    //   - only if the dolphin has moved at least [CHASE_REPATH_MIN_DOLPHIN_MOVE_SQ]
    //     since the last re-path (otherwise the new path would complete instantly too).
    ticksSinceChaseRepath++
    if (PathExecutor.running) {
      // Path still active — GoalEntity is handling the chase. Nothing to do.
      return
    }

    // Path has completed (or was stopped). Decide whether to re-path now or wait.
    val dolphinMovedSinceRepath = JoyDiveHelpers.movementSq(dolphin, dolphinPosAtLastRepath)
    if (ticksSinceChaseRepath < CHASE_REPATH_COOLDOWN_TICKS ||
      dolphinMovedSinceRepath < CHASE_REPATH_MIN_DOLPHIN_MOVE_SQ
    ) {
      // Too soon, or dolphin hasn't moved enough to justify a new path. Stand by —
      // we'll retry next tick. Don't count this as a failure; a path completing is
      // expected behaviour when chasing a moving target.
      return
    }

    // Enough time has passed and the dolphin has moved — re-path.
    ticksSinceChaseRepath = 0
    dolphinPosAtLastRepath = curPos
    // Reset path-progress stuck detection so it doesn't immediately fire on the
    // brand-new (zero-progress) path.
    stationaryTicks = 0
    lastPathProgress = 0.0
    startPathingToCurrentDolphin()
  }

  /** Resolve the current dolphin's position, or [Vec3.ZERO] if it can't be found. */
  private fun currentDolphinPosOrZero(): Vec3 {
    val uuid = currentTargetUuid ?: return Vec3.ZERO
    return JoyDiveDolphinScanner.resolveEntity(uuid)?.position() ?: Vec3.ZERO
  }

  // ─── State: CATCH ────────────────────────────────────────────────────────────

  /**
   * Enter CATCH: close in (the dolphin is stationary), lock rotation, and HOLD
   * right-click with the Turbo Fishing Net until the dolphin is caught.
   */
  private fun beginCatch() {
    macroState = MacroState.CATCH
    catchTicks = 0
    catchReclickCount = 0
    stateLabel = "Catching dolphin"

    JoyDiveHelpers.ensureNetHeld()
    snapRotationToCurrentDolphin()
  }

  private fun tickCatch() {
    val uuid = currentTargetUuid
    val player = minecraft.player
    catchTicks++

    if (uuid == null || player == null) {
      loseDolphin("target/player vanished during catch")
      return
    }

    val dolphin = JoyDiveDolphinScanner.resolveEntity(uuid)

    // ── CAUGHT! ─────────────────────────────────────────────────────────────────
    // The dolphin entity has vanished from the world while we're actively netting a
    // STATIONARY dolphin. This is the catch signal — the Turbo Fishing Net consumes
    // the dolphin on success.
    if (dolphin == null) {
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      onDolphinCaught(uuid)
      return
    }
    if (!dolphin.isAlive) {
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      onDolphinCaught(uuid)
      return
    }

    // Keep the rotation locked on the dolphin's current position.
    snapRotationToCurrentDolphin()

    // ── The dolphin started fleeing again — back to CHASE. ──────────────────────
    val movedSq = JoyDiveHelpers.movementSq(dolphin, lastDolphinPos)
    lastDolphinPos = dolphin.position()
    if (movedSq >= FLEEING_SQ && catchTicks > CATCH_WINDUP_TICKS) {
      // It bolted before we finished catching — resume the chase.
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      dolphinStationaryTicks = 0
      beginChase()
      return
    }

    // ── Windup phase: wait a few ticks before holding use, so rotation arrives. ──
    if (catchTicks == CATCH_WINDUP_TICKS) {
      if (JoyDiveHelpers.ensureNetHeld()) {
        KeybindUtils.setKeyState(minecraft.options.keyUse, true)
      }
      return
    }
    if (catchTicks < CATCH_WINDUP_TICKS) {
      return
    }

    // ── Hold + periodic re-click ────────────────────────────────────────────────
    // Keep the use key down. Every [CATCH_RECCLICK_INTERVAL_TICKS], briefly release
    // and re-press — some catch mechanics require discrete use-actions rather than a
    // continuous hold, and the re-click costs nothing if a hold is sufficient.
    if (catchTicks % CATCH_RECCLICK_INTERVAL_TICKS == 0) {
      catchReclickCount++
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      // Re-aim in case the dolphin nudged.
      snapRotationToCurrentDolphin()
      JoyDiveTickScheduler.schedule(1L) {
        if (macroState == MacroState.CATCH) {
          KeybindUtils.setKeyState(minecraft.options.keyUse, true)
        }
      }
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.GRAY}Net re-click $catchReclickCount for dolphin $uuid",
        MessageType.DEBUG,
      )
    }

    // ── Safety cap: give up after too long. ─────────────────────────────────────
    if (catchTicks >= MAX_CATCH_TICKS) {
      KeybindUtils.setKeyState(minecraft.options.keyUse, false)
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Giving up on dolphin $uuid — not caught after " +
          "${MAX_CATCH_TICKS / 20}s",
        MessageType.DEBUG,
      )
      JoyDiveDolphinScanner.markTemporarilyAvoided(uuid)
      currentTargetUuid = null
      Rotations.stop()
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
    }
  }

  // ─── Catch + loss handlers ───────────────────────────────────────────────────

  private fun onDolphinCaught(uuid: UUID) {
    dolphinsCaught++
    consecutivePathFailures = 0 // Reset — we successfully caught a dolphin.
    JoyDiveDolphinScanner.markCaught(uuid)
    recentCatchTimes.addLast(System.currentTimeMillis())
    // Trim to last 5 minutes only.
    val cutoff = System.currentTimeMillis() - 5 * 60 * 1000L
    while (recentCatchTimes.isNotEmpty() && recentCatchTimes.first() < cutoff) {
      recentCatchTimes.removeFirst()
    }
    recomputeCoinsPerHour()

    currentTargetUuid = null
    Rotations.stop()

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.GREEN}Dolphin caught! " +
        "${ChatFormatting.AQUA}Total: $dolphinsCaught",
    )

    // Pre-warm the next target so there's zero downtime — peek and immediately
    // start approaching. The scanner has been refreshing in the background this
    // whole time, so the queue should already have the next dolphin ready.
    val nextTarget = JoyDiveDolphinScanner.next()
    if (nextTarget != null) {
      beginApproach(nextTarget)
    } else {
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
      JoyDiveDolphinScanner.refresh(force = true)
    }
  }

  /**
   * Called when the current dolphin is lost (despawned / out of range / too many
   * re-paths). Marks it temporarily avoided (so we don't immediately re-target the
   * same vanished dolphin) and returns to SEARCHING — unless this is happening a lot,
   * in which case we trigger the failsafe.
   */
  private fun loseDolphin(reason: String) {
    val uuid = currentTargetUuid
    PathExecutor.stop()
    Rotations.stop()
    KeybindUtils.setKeyState(minecraft.options.keyUse, false)
    if (uuid != null) {
      JoyDiveDolphinScanner.markTemporarilyAvoided(uuid)
    }
    currentTargetUuid = null
    consecutivePathFailures++
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.YELLOW}Lost dolphin — $reason " +
        "(loss $consecutivePathFailures)",
      MessageType.DEBUG,
    )
    if (consecutivePathFailures >= 5) {
      triggerFailsafe("Lost $consecutivePathFailures dolphins in a row — $reason")
      return
    }
    macroState = MacroState.SEARCHING
    stateLabel = "Searching"
    JoyDiveDolphinScanner.refresh(force = true)
  }

  // ─── State: RECOVERING (lobby swap) ──────────────────────────────────────────

  private fun triggerFailsafe(reason: String) {
    failsafeTriggers++
    macroState = MacroState.RECOVERING
    stateLabel = "Recovering — $reason"
    searchingTicks = 0

    PathExecutor.stop()
    Rotations.stop()
    KeybindUtils.setKeyState(minecraft.options.keyUse, false)
    KeybindUtils.stopMovement()
    currentTargetUuid = null

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.RED}JoyDiveMacro failsafe triggered: $reason",
    )
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.GRAY}Running /is → 5s → /warp murk...",
    )

    JoyDiveDolphinScanner.invalidate()
    ChatUtils.sendCommand("is")
    recoveryClock.schedule(5_000L)
  }

  private fun tickRecovering() {
    if (!recoveryClock.isScheduled) {
      // We're in the post-warp wait period (between sending /murk and re-entering
      // SEARCHING). Just wait — JoyDiveTickScheduler will flip macroState back.
      return
    }

    if (recoveryClock.passed()) {
      recoveryClock.reset()
      ChatUtils.sendCommand("murk")
      // Give the warp a couple seconds to land, then re-enter searching.
      JoyDiveTickScheduler.schedule(40L) {
        if (!isRunning) return@schedule
        JoyDiveDolphinScanner.refresh(force = true)
        macroState = MacroState.SEARCHING
        stateLabel = "Searching"
      }
      // Park in RECOVERING until the scheduler flips us back.
      stateLabel = "Recovering — warping to Murk"
    }
  }

  // ─── Rotation helper ─────────────────────────────────────────────────────────

  /** Recompute the look-at rotation toward the current dolphin and pin it (locking). */
  private fun snapRotationToCurrentDolphin() {
    val player = minecraft.player ?: return
    val uuid = currentTargetUuid ?: return
    val dolphin: Dolphin = JoyDiveDolphinScanner.resolveEntity(uuid) ?: return
    val eyePos = player.eyePosition
    val aim = JoyDiveHelpers.aimPoint(dolphin)
    val rot = JoyDiveHelpers.lookAt(eyePos, aim)
    Rotations.start(rot, locking = true)
  }

  // ─── Helpers ─────────────────────────────────────────────────────────────────

  /**
   * Path-progress-based stuck detection for APPROACH. Mirrors the lushlilac macro's
   * approach: if path progress hasn't increased by more than
   * [STUCK_PROGRESS_THRESHOLD] for [stuckThresholdTicks] ticks, the player is stuck.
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

  /** Recompute the rolling coins/hour estimate based on recent catch times. */
  private fun recomputeCoinsPerHour() {
    if (recentCatchTimes.isEmpty()) {
      coinsPerHourEstimate = 0.0
      return
    }
    val span = (System.currentTimeMillis() - recentCatchTimes.first()).coerceAtLeast(1L)
    val perMinute = recentCatchTimes.size.toDouble() / (span / 60_000.0)
    coinsPerHourEstimate = perMinute * 60.0 * coinsPerDolphin
  }
}
