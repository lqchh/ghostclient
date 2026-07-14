package org.cobalt.lushlilac

import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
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
import org.cobalt.pathfinder.goal.GoalBlock
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.helper.Clock

/**
 * Lushlilac mining macro.
 *
 * High-level state machine (driven by [onTick]):
 *
 *   IDLE  ──start──▶  SEARCHING  ──bush found──▶  PATHING  ──arrived──▶  MINING
 *       ▲                  │                          │                     │
 *       │                  │ no bush                  │ stuck               │ block changed
 *       │                  ▼                          ▼                     ▼
 *       └────────────  FAILSAFE  ◀────────────────  STUCK          back to SEARCHING
 *                          │
 *                          ▼
 *                      /hub → 5s → /warp galatea → SEARCHING
 *
 * - **No downtime.** [LushlilacBushScanner.refresh] runs in the background and the
 *   queue is always pre-warmed. The instant the current bush is mined, [next()]
 *   returns the queued target.
 * - **Single click.** Bushes don't disappear — they change block state when mined.
 *   So we issue exactly one left-click per bush, watch the block state, then move on.
 * - **Full rotation lock while mining.** Uses [Rotations.start] with locking=true so
 *   the camera stays pinned on the bush for the entire mining tick (no spin-out).
 * - **Failsafe.** Three triggers fire the hub-warp loop:
 *     1. [LushlilacBushScanner.next] returns null after a fresh scan.
 *     2. Pathfinder returns null / partial too many times.
 *     3. Player hasn't moved for N ticks (stuck).
 */
object LushlilacMacro : Script(
  name = "LushlilacMacro",
  category = ModuleCategory.FARMING,
  backgroundResourcePath = "/assets/cobalt/ui/scripts/lushlilac.svg",
) {

  // ─── Public stats (read by LushlilacHUD) ─────────────────────────────────────

  @Volatile var bushesMined: Int = 0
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

  /** User-configurable coins per bush, used for the coins/hr estimate. Default 0 — user must set. */
  var coinsPerBush by org.cobalt.ui.component.setting.impl.SliderSetting(
    name = "Coins per Bush",
    description = "Estimated coin value per bush mined — used for the Coins/Hr HUD stat",
    defaultValue = 0,
    min = 0,
    max = 1000,
  )

  /**
   * Block name (or substring) that identifies a lushlilac bush. The macro scans
   * loaded chunks for blocks whose `descriptionId` contains this string
   * (case-insensitive). Default is `"flowering_azalea"` — the vanilla block
   * Hypixel uses for the lushlilac bush texture. Change this if Hypixel swaps
   * the underlying block.
   */
  var bushBlockName by org.cobalt.ui.component.setting.impl.TextSetting(
    name = "Bush Block Name",
    description = "Block name (or substring) to match. Default: flowering_azalea",
    defaultValue = "flowering_azalea",
    placeholder = "e.g. flowering_azalea",
  )

  /** Ticks to wait while standing still before declaring "stuck". */
  private val stuckThresholdTicks by org.cobalt.ui.component.setting.impl.SliderSetting(
    name = "Stuck Threshold",
    description = "Ticks with no meaningful forward path progress before switching bushes (60 = 3 seconds)",
    defaultValue = 60,
    min = 20,
    max = 200,
  )

  /**
   * Minimum forward progress (in spline arc-length blocks) per tick for the
   * player to be considered "making progress". If `PathExecutor.pathProgress`
   * increases by less than this between ticks, we increment the stuck counter.
   * 0.3 blocks/tick ≈ 6 blocks/second (slower than sprint speed — anything
   * below this is definitely stuck, not just slow terrain).
   */
  private const val STUCK_PROGRESS_THRESHOLD: Double = 0.02

  /**
   * Hysteresis for dynamic target switching (squared, in blocks²). When
   * deciding whether to abandon the current path for a closer bush, we
   * require the new bush to be at least this much closer (in squared
   * distance) than the current target. 2.25 ≈ 1.5 blocks. This prevents
   * thrashing between equidistant bushes while still switching when a
   * meaningfully closer bush appears.
   */
  private const val SWITCH_HYSTERESIS_SQ: Double = 6.25

  /** Let a new path settle before replacing it with a newly scanned target. */
  private const val TARGET_SWITCH_COOLDOWN_MS: Long = 1_000L

  /** Number of ticks to wait after snapping rotation before clicking (lets momentum settle + rotation arrive). */
  private const val MINING_WINDUP_TICKS: Int = 5

  /** Max mining retries before giving up on a bush (each retry re-rotates and re-clicks). */
  private const val MAX_MINING_RETRIES: Int = 3

  /** Ticks to wait between mining retries (gives the rotation time to re-snap). */
  private const val MINING_RETRY_DELAY_TICKS: Int = 8

  // ─── Internal state ──────────────────────────────────────────────────────────

  private enum class MacroState {
    IDLE, SEARCHING, PATHING, MINING, RECOVERING
  }

  @Volatile
  private var macroState: MacroState = MacroState.IDLE

  /** The bush we're currently mining. Cleared on success or skip. */
  @Volatile
  private var currentTarget: LushlilacBushScanner.BushTarget? = null

  /** The block state we observed at [currentTarget] when we started mining — used to detect "mined" via state change. */
  @Volatile
  private var preMineBlockId: Int = -1

  /**
   * Stuck-detection counter. Incremented every tick that the player's
   * **path progress** hasn't increased. Reset to 0 when progress exceeds
   * [STUCK_PROGRESS_THRESHOLD]. See [updateStationaryTicks].
   *
   * This tracks `PathExecutor.pathProgress` (spline arc-length) rather than
   * raw player position, because position-based detection misses the classic
   * spline-oscillation jitter: the player wiggles between two block positions,
   * net displacement looks like "1 block of progress" (crossing a block
   * boundary), and the stuck counter resets. Path progress, by contrast, only
   * increases when the player actually moves FORWARD along the spline —
   * lateral jitter doesn't bump it.
   */
  private var stationaryTicks: Int = 0

  /** Last seen path-progress value — used to detect forward movement. */
  private var lastPathProgress: Double = 0.0

  /** Time the current target path was started, used to debounce target switching. */
  private var pathStartedAtMs: Long = 0L

  /** Ticks spent in the current MINING attempt without a block-state change. */
  private var miningTicks: Int = 0

  /** Retry counter for the current mining attempt — increments each re-rotation. */
  private var miningRetries: Int = 0

  /** Consecutive pathfinder failures — caps the FAILSAFE trigger rate. */
  private var consecutivePathFailures: Int = 0

  /** Failsafe clock — drives the /hub → wait 5s → /warp galatea sequence. */
  private val recoveryClock = Clock()

  /** Throttle for background scans (we also scan on state transitions). */
  private var lastScanTick: Long = 0L

  /** Ticks spent in SEARCHING without finding a bush — used to gate the failsafe. */
  private var searchingTicks: Long = 0L

  /** Rolling window of recent mine timestamps (ms) — used for bushes/min. */
  private val recentMineTimes = ArrayDeque<Long>()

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
    LushlilacBushScanner.setBlockName(bushBlockName)
    resetState()
    runtimeStartMs = System.currentTimeMillis()
    bushesMined = 0
    failsafeTriggers = 0
    coinsPerHourEstimate = 0.0
    macroState = MacroState.SEARCHING
    stateLabel = "Searching"
    LushlilacBushScanner.invalidate()
    LushlilacBushScanner.refresh(force = true)
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.LIGHT_PURPLE}LushlilacMacro ${ChatFormatting.GREEN}started" +
        "${ChatFormatting.GRAY} — scanning for '$bushBlockName'...",
    )
  }

  override fun onDisable() {
    isRunning = false
    EventBus.unregister(this)
    PathExecutor.stop()
    Rotations.stop()
    KeybindUtils.setKeyState(minecraft.options.keyAttack, false)
    KeybindUtils.stopMovement()
    resetState()
    stateLabel = "Idle"
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.LIGHT_PURPLE}LushlilacMacro ${ChatFormatting.RED}stopped",
    )
  }

  private fun resetState() {
    macroState = MacroState.IDLE
    currentTarget = null
    preMineBlockId = -1
    stationaryTicks = 0
    lastPathProgress = 0.0
    pathStartedAtMs = 0L
    miningTicks = 0
    miningRetries = 0
    consecutivePathFailures = 0
    searchingTicks = 0
    recoveryClock.reset()
    recentMineTimes.clear()
    lastScanTick = 0L
  }

  // ─── Tick driver ─────────────────────────────────────────────────────────────

  @SubscribeEvent
  fun onTick(ignored: TickEvent.Start) {
    if (!isRunning) return
    if (minecraft.player == null || minecraft.level == null) return

    // Push the current setting value to the scanner — cheap, and means the user
    // can change "Bush Block Name" while the macro is running without needing to
    // restart it.
    LushlilacBushScanner.setBlockName(bushBlockName)

    // Always update stationary counter — used by multiple states.
    updateStationaryTicks()

    // Background scan heartbeat — every 20 ticks (~1s) or on demand.
    val tick = System.currentTimeMillis()
    if (tick - lastScanTick > 1000L) {
      LushlilacBushScanner.refresh()
      lastScanTick = tick
    }

    when (macroState) {
      MacroState.IDLE -> Unit
      MacroState.SEARCHING -> tickSearching()
      MacroState.PATHING -> tickPathing()
      MacroState.MINING -> tickMining()
      MacroState.RECOVERING -> tickRecovering()
    }
  }

  // ─── State: SEARCHING ────────────────────────────────────────────────────────

  private fun tickSearching() {
    val target = LushlilacBushScanner.next()
    if (target != null) {
      beginPathing(target)
      return
    }

    // No cached bushes — kick off a forced refresh and check how long we've been
    // searching. The scan runs on a worker thread and typically completes in
    // 100–400ms, so we wait up to 5 seconds before declaring a real "no bushes"
    // situation and triggering the failsafe.
    LushlilacBushScanner.refresh(force = true)
    searchingTicks++
    if (searchingTicks >= 100L) {
      // 100 ticks = 5 seconds with no bushes found — trigger failsafe.
      searchingTicks = 0
      triggerFailsafe("No lushlilac bushes found after 5 seconds of scanning")
    }
    // Otherwise stay in SEARCHING — next tick will retry.
  }

  // ─── State: PATHING ──────────────────────────────────────────────────────────

  private fun beginPathing(target: LushlilacBushScanner.BushTarget) {
    currentTarget = target
    macroState = MacroState.PATHING
    searchingTicks = 0
    stationaryTicks = 0
    lastPathProgress = 0.0
    pathStartedAtMs = System.currentTimeMillis()
    stateLabel = "Pathing → (${target.pos.x}, ${target.pos.y}, ${target.pos.z})"

    // Path to a block adjacent to the bush — we want to stand next to it, not on it.
    // Find the nearest adjacent walkable block and use that as the goal.
    val standPos = LushlilacHelpers.findAdjacentStandPos(target.pos)

    val config = PathConfig(
      goal = GoalBlock(standPos.x, standPos.y, standPos.z),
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

  private fun tickPathing() {
    val target = currentTarget

    // ── Arrival check FIRST ────────────────────────────────────────────────────
    // PathExecutor.stop() is called by PathingState itself when the player reaches
    // the goal node, which flips running=false. If we checked running first, we'd
    // misclassify every successful arrival as a pathfinder failure. So check
    // distance to the target bush first — if close enough, mine.
    if (target != null) {
      val player = minecraft.player
      if (player != null) {
        val playerPos = player.blockPosition()
        val horizDist = target.horizontalDistanceSqTo(playerPos)
        val verticalDist = kotlin.math.abs(target.pos.y - playerPos.y)
        if (horizDist <= 4.0 && verticalDist <= 3) {
          PathExecutor.stop()
          beginMining(target)
          return
        }
      }
    }

    // ── Dynamic target switching ───────────────────────────────────────────────
    // Every tick, check if there's a closer cached bush than [target]. If so,
    // abandon the current path and re-path to the closer bush. This ensures the
    // player always heads to the ACTUAL closest bush, not the one that was closest
    // when pathing started — so bushes "on the way" are picked up as the player
    // moves.
    //
    // Hysteresis: only switch if the new bush is at least 1.5 blocks closer
    // (squared-distance difference > 2.25) to prevent thrashing between
    // equidistant bushes (which would cause constant re-pathing and no movement).
    if (target != null && System.currentTimeMillis() - pathStartedAtMs >= TARGET_SWITCH_COOLDOWN_MS) {
      val player = minecraft.player
      if (player != null) {
        val playerPos = player.blockPosition()
        val currentDist = target.distanceSqTo(playerPos)
        val closerTarget = LushlilacBushScanner.next()
        if (closerTarget != null && closerTarget.pos != target.pos) {
          val closerDist = closerTarget.distanceSqTo(playerPos)
          if (currentDist - closerDist > SWITCH_HYSTERESIS_SQ) {
            PathExecutor.stop()
            beginPathing(closerTarget)
            return
          }
        }
      }
    }

    // ── Pathfinder gave up ─────────────────────────────────────────────────────
    if (!PathExecutor.running) {
      consecutivePathFailures++
      if (consecutivePathFailures >= 3) {
        triggerFailsafe("Pathfinder failed $consecutivePathFailures times in a row")
        return
      }
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
      currentTarget = null
      return
    }

    // ── Stuck detection (path-progress based) ─────────────────────────────────
    // If the player's path progress (spline arc-length) hasn't increased in
    // [stuckThresholdTicks] ticks, declare stuck. This catches the classic
    // spline-oscillation jitter at elevation changes: the player wiggles left/right
    // rapidly but path progress stays flat because they're not moving FORWARD.
    if (stationaryTicks > stuckThresholdTicks) {
      // Mark the current target as temporarily avoided so re-search picks a
      // DIFFERENT bush instead of re-pathing to the same one (which would just
      // get stuck again at the same spot).
      target?.let { LushlilacBushScanner.markTemporarilyAvoided(it.pos) }

      PathExecutor.stop()
      consecutivePathFailures++
      if (consecutivePathFailures >= 5) {
        triggerFailsafe("Stuck $consecutivePathFailures times — giving up")
        return
      }
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Stuck — switching to a different bush " +
          "(attempt $consecutivePathFailures/5)",
        MessageType.DEBUG,
      )
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
      currentTarget = null
    }
  }

  // ─── State: MINING ───────────────────────────────────────────────────────────

  private fun beginMining(target: LushlilacBushScanner.BushTarget) {
    macroState = MacroState.MINING
    stateLabel = "Mining (${target.pos.x}, ${target.pos.y}, ${target.pos.z})"
    miningTicks = 0
    miningRetries = 0

    val level = minecraft.level
    if (level == null) {
      triggerFailsafe("World vanished mid-mine")
      return
    }
    preMineBlockId = LushlilacHelpers.stateId(level.getBlockState(target.pos))

    // Snap rotation to face the bush with locking=true so the camera stays put
    // for the entire mining tick. We DON'T click yet — we wait [MINING_WINDUP_TICKS]
    // for the rotation to arrive and the player's momentum (from pathing) to settle.
    // Clicking too early is the main cause of misses: the player is still sliding
    // past the bush when the click fires, so the crosshair isn't on the bush yet.
    snapRotationToBush(target)
  }

  /** Recompute the look-at rotation from the player's CURRENT eye position and start the rotation module. */
  private fun snapRotationToBush(target: LushlilacBushScanner.BushTarget) {
    val player = minecraft.player ?: return
    val eyePos = player.eyePosition
    val bushCenter = Vec3(target.pos.x + 0.5, target.pos.y + 0.5, target.pos.z + 0.5)
    val rot = LushlilacHelpers.lookAt(eyePos, bushCenter)
    Rotations.start(rot, locking = true)
  }

  private fun tickMining() {
    val target = currentTarget
    if (target == null) {
      KeybindUtils.setKeyState(minecraft.options.keyAttack, false)
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
      return
    }

    miningTicks++

    val level = minecraft.level
    if (level == null) {
      KeybindUtils.setKeyState(minecraft.options.keyAttack, false)
      triggerFailsafe("World vanished mid-mine")
      return
    }

    val current = level.getBlockState(target.pos)
    val currentId = LushlilacHelpers.stateId(current)

    if (currentId != preMineBlockId || current.isAir) {
      // Block state changed — bush was mined! Release the attack key.
      KeybindUtils.setKeyState(minecraft.options.keyAttack, false)
      onBushMined(target.pos)
      return
    }

    // ── Windup phase: wait before clicking ────────────────────────────────────
    // On the first [MINING_WINDUP_TICKS] ticks, the rotation is still easing toward
    // the bush and the player may still have momentum from pathing. Don't click yet.
    if (miningTicks == MINING_WINDUP_TICKS) {
      KeybindUtils.setKeyState(minecraft.options.keyAttack, true)
      return
    }
    if (miningTicks < MINING_WINDUP_TICKS) {
      return
    }

    // ── Retry phase: if the block hasn't changed after a delay, re-rotate and re-click ──
    // The first click might have missed because the player was still moving or the
    // rotation hadn't fully arrived. Re-snap the rotation (from the player's current
    // eye position, which may have drifted) and re-issue the click.
    val ticksSinceClick = miningTicks - MINING_WINDUP_TICKS
    if (ticksSinceClick > 0 && ticksSinceClick % MINING_RETRY_DELAY_TICKS == 0) {
      if (miningRetries < MAX_MINING_RETRIES) {
        miningRetries++
        // Release, re-rotate, re-click.
        KeybindUtils.setKeyState(minecraft.options.keyAttack, false)
        snapRotationToBush(target)
        // Click on the next tick (gives the rotation one tick to start easing).
        TickSchedulerOnce.schedule(1L) {
          if (macroState == MacroState.MINING) {
            KeybindUtils.setKeyState(minecraft.options.keyAttack, true)
          }
        }
        ChatUtils.sendSystemMessage(
          "${ChatFormatting.GRAY}Mining retry $miningRetries/$MAX_MINING_RETRIES for bush at ${target.pos}",
          MessageType.DEBUG,
        )
        return
      }
    }

    // ── Safety cap: give up after too long ────────────────────────────────────
    if (miningTicks >= 120) {
      KeybindUtils.setKeyState(minecraft.options.keyAttack, false)
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Skipping bush at ${target.pos} — not mining after 6s",
        MessageType.DEBUG,
      )
      LushlilacBushScanner.markMined(target.pos)
      currentTarget = null
      Rotations.stop()
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
    }
  }

  private fun onBushMined(pos: BlockPos) {
    bushesMined++
    consecutivePathFailures = 0  // Reset — we successfully reached and mined a bush.
    LushlilacBushScanner.markMined(pos)
    recentMineTimes.addLast(System.currentTimeMillis())
    // Trim to last 5 minutes only.
    val cutoff = System.currentTimeMillis() - 5 * 60 * 1000L
    while (recentMineTimes.isNotEmpty() && recentMineTimes.first() < cutoff) {
      recentMineTimes.removeFirst()
    }
    recomputeCoinsPerHour()

    currentTarget = null
    Rotations.stop()

    // Pre-warm the next target so there's zero downtime — peek and immediately
    // start pathing. The scanner has been refreshing in the background this whole
    // time, so the queue should already have the next bush ready.
    val nextTarget = LushlilacBushScanner.next()
    if (nextTarget != null) {
      beginPathing(nextTarget)
    } else {
      macroState = MacroState.SEARCHING
      stateLabel = "Searching"
      LushlilacBushScanner.refresh(force = true)
    }
  }

  // ─── State: RECOVERING ───────────────────────────────────────────────────────

  private fun triggerFailsafe(reason: String) {
    failsafeTriggers++
    macroState = MacroState.RECOVERING
    stateLabel = "Recovering — $reason"
    searchingTicks = 0

    PathExecutor.stop()
    Rotations.stop()
    KeybindUtils.setKeyState(minecraft.options.keyAttack, false)
    KeybindUtils.stopMovement()
    currentTarget = null

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.RED}LushlilacMacro failsafe triggered: $reason",
    )
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.GRAY}Running /hub → 5s → /warp galatea...",
    )

    LushlilacBushScanner.invalidate()
    ChatUtils.sendCommand("hub")
    recoveryClock.schedule(5_000L)
  }

  private fun tickRecovering() {
    if (!recoveryClock.isScheduled) {
      // We're in the post-warp wait period (between sending /warp galatea and
      // re-entering SEARCHING). Just wait — TickSchedulerOnce will flip macroState
      // back to SEARCHING when ready.
      return
    }

    if (recoveryClock.passed()) {
      recoveryClock.reset()
      ChatUtils.sendCommand("warp galatea")
      // Give the warp a couple seconds to land, then re-enter searching.
      TickSchedulerOnce.schedule(40L) {
        if (!isRunning) return@schedule
        LushlilacBushScanner.refresh(force = true)
        macroState = MacroState.SEARCHING
        stateLabel = "Searching"
      }
      // Park in RECOVERING until the scheduler flips us back. The clock is now
      // unscheduled, so the early-return guard above handles subsequent ticks.
      stateLabel = "Recovering — warping to Galatea"
    }
  }

  // ─── Helpers ─────────────────────────────────────────────────────────────────

  /**
   * Path-progress-based stuck detection.
   *
   * Every tick during PATHING, we read `PathExecutor.pathProgress` (the spline
   * arc-length the player has traveled). If progress increased by more than
   * [STUCK_PROGRESS_THRESHOLD] since last tick, the player is making forward
   * progress — reset [stationaryTicks]. Otherwise, increment it.
   *
   * This catches the classic spline-oscillation jitter at elevation changes:
   * the player wiggles left/right rapidly, but path progress stays flat
   * because they're not moving FORWARD along the spline. Position-based
   * detection misses this because the wiggling can cross block boundaries,
   * making net displacement look like "1 block of progress."
   *
   * Outside PATHING (SEARCHING, MINING, RECOVERING), we just reset
   * [stationaryTicks] to 0 — stuck detection only applies to pathing.
   */
  private fun updateStationaryTicks() {
    if (macroState != MacroState.PATHING || !PathExecutor.running || PathExecutor.path == null) {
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

  /** Recompute the rolling coins/hour estimate based on recent mine times. */
  private fun recomputeCoinsPerHour() {
    if (recentMineTimes.isEmpty()) {
      coinsPerHourEstimate = 0.0
      return
    }
    val span = (System.currentTimeMillis() - recentMineTimes.first()).coerceAtLeast(1L)
    val perMinute = recentMineTimes.size.toDouble() / (span / 60_000.0)
    coinsPerHourEstimate = perMinute * 60.0 * coinsPerBush
  }
}
