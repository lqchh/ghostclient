package org.cobalt.sealumie

import net.minecraft.ChatFormatting
import org.cobalt.Cobalt.minecraft
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.TickEvent
import org.cobalt.module.ModuleCategory
import org.cobalt.module.impl.skills.Nuker
import org.cobalt.module.type.Script
import org.cobalt.pathfinder.PathConfig
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.pathfinder.goal.GoalBlock
import org.cobalt.ui.component.setting.impl.SliderSetting
import org.cobalt.ui.component.setting.impl.TextSetting
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.util.helper.Clock

/**
 * Sea Lumie macro — continuously pathfinds between underwater sea pickles while
 * Nuker breaks them. The player never stops, never punches — the pathfinder
 * handles all movement and rotations, and seamlessly re-paths to the next pickle
 * the instant one is reached. The Nuker sweeps up every pickle that enters reach
 * during transit.
 *
 * After [lobbyDurationSeconds] in one lobby, runs `/is` → wait → `/warp murk`
 * and repeats until stopped.
 *
 *   IDLE ──start──▶ SWIMMING (continuous pathfind loop) ──timer elapsed──▶ RECOVERING
 *       ▲                                                      │
 *       └──────────────────────────────────────────────────────┘
 */
object SeaLumieMacro : Script(
  name = "SeaLumieMacro",
  category = ModuleCategory.FARMING,
  backgroundResourcePath = "/assets/cobalt/ui/scripts/sealumie.svg",
) {

  @Volatile var cachedPickles: Int = 0
    private set

  @Volatile var runtimeStartMs: Long = 0L
    private set

  @Volatile var lobbySwaps: Int = 0
    private set

  @Volatile var stateLabel: String = "Idle"
    private set

  @Volatile
  var isRunning: Boolean = false
    private set

  /** Seconds remaining in the current lobby cycle. */
  fun lobbyTimeRemainingSeconds(): Int {
    if (!isRunning || lobbyStartMs == 0L) return 0
    val elapsed = System.currentTimeMillis() - lobbyStartMs
    val remaining = lobbyDurationSeconds * 1_000L - elapsed
    return (remaining / 1_000L).coerceAtLeast(0L).toInt()
  }

  var pickleBlockName by TextSetting(
    name = "Pickle Block Name",
    description = "Block name substring to match. Default: sea_pickle",
    defaultValue = "sea_pickle",
    placeholder = "sea_pickle",
  )

  var lobbyDurationSeconds by SliderSetting(
    name = "Lobby Duration",
    description = "Seconds to farm in one lobby before running /is and /warp murk",
    defaultValue = 15,
    min = 5,
    max = 120,
  )

  private enum class MacroState {
    IDLE, SWIMMING, RECOVERING,
  }

  @Volatile
  private var macroState: MacroState = MacroState.IDLE

  @Volatile
  private var currentTarget: SeaLumiePickleScanner.PickleTarget? = null

  private var lobbyStartMs: Long = 0L
  private var lastScanTick: Long = 0L
  private var pathStartedAtMs: Long = 0L
  private var stationaryTicks: Int = 0
  private var lastPathProgress: Double = 0.0
  private var consecutivePathFailures: Int = 0

  private val recoveryClock = Clock()
  private var warpingToMurk: Boolean = false
  private var nukerWasEnabledBefore: Boolean = false

  private const val STUCK_PROGRESS_THRESHOLD: Double = 0.02
  private const val SWITCH_HYSTERESIS_SQ: Double = 6.25
  private const val TARGET_SWITCH_COOLDOWN_MS: Long = 800L
  private const val IS_WAIT_MS: Long = 6_000L
  private const val WARP_LAND_TICKS: Long = 40L

  /**
   * Horizontal distance (squared) at which we consider the player "near enough"
   * to the target pickle and immediately re-path to the next one. The Nuker's
   * reach covers the remaining gap, and the player never stops.
   */
  private const val REPATH_HORIZ_DIST_SQ: Double = 9.0

  /** Vertical distance to consider "near enough" for a re-path. */
  private const val REPATH_VERT_DIST: Int = 4

  private val stuckThresholdTicks by SliderSetting(
    name = "Stuck Threshold",
    description = "Ticks with no path progress before switching targets (60 = 3 seconds)",
    defaultValue = 60,
    min = 20,
    max = 200,
  )

  override fun onEnable() {
    if (isRunning) {
      onDisable()
      return
    }

    EventBus.register(this)
    isRunning = true
    resetState()

    runtimeStartMs = System.currentTimeMillis()
    lobbyStartMs = runtimeStartMs
    lobbySwaps = 0
    macroState = MacroState.SWIMMING
    stateLabel = "Swimming"

    SeaLumiePickleScanner.setBlockName(pickleBlockName)
    SeaLumiePickleScanner.invalidate()
    SeaLumiePickleScanner.refresh(force = true)

    nukerWasEnabledBefore = Nuker.enabled
    Nuker.configureBlockList("minecraft:sea_pickle")
    if (!Nuker.enabled) {
      Nuker.enabled = true
    }

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.AQUA}SeaLumieMacro ${ChatFormatting.GREEN}started" +
        "${ChatFormatting.GRAY} — pathfinding to sea pickles, Nuker on...",
    )
  }

  override fun onDisable() {
    isRunning = false
    EventBus.unregister(this)
    PathExecutor.stop()
    KeybindUtils.stopMovement()

    if (!nukerWasEnabledBefore && Nuker.enabled) {
      Nuker.enabled = false
    }

    resetState()
    stateLabel = "Idle"
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.AQUA}SeaLumieMacro ${ChatFormatting.RED}stopped",
    )
  }

  private fun resetState() {
    macroState = MacroState.IDLE
    currentTarget = null
    lobbyStartMs = 0L
    lastScanTick = 0L
    pathStartedAtMs = 0L
    stationaryTicks = 0
    lastPathProgress = 0.0
    consecutivePathFailures = 0
    recoveryClock.reset()
    warpingToMurk = false
    nukerWasEnabledBefore = false
  }

  @SubscribeEvent
  fun onTick(@Suppress("UNUSED_PARAMETER") event: TickEvent.Start) {
    if (!isRunning) return
    if (minecraft.player == null || minecraft.level == null) return

    SeaLumiePickleScanner.setBlockName(pickleBlockName)
    updateStationaryTicks()

    val now = System.currentTimeMillis()
    if (now - lastScanTick > 500L) {
      SeaLumiePickleScanner.refresh()
      lastScanTick = now
    }
    cachedPickles = SeaLumiePickleScanner.cachedCount()

    when (macroState) {
      MacroState.IDLE -> Unit
      MacroState.SWIMMING -> tickSwimming()
      MacroState.RECOVERING -> tickRecovering()
    }
  }

  private fun tickSwimming() {
    if (lobbyTimeElapsed()) {
      triggerLobbySwap("Lobby timer (${lobbyDurationSeconds}s) elapsed")
      return
    }

    val target = SeaLumiePickleScanner.next()
    if (target == null) {
      if (!PathExecutor.running) {
        stateLabel = "Swimming — scanning for pickles"
      }
      SeaLumiePickleScanner.refresh(force = true)
      return
    }

    if (currentTarget == null || !PathExecutor.running) {
      beginPathing(target)
      return
    }

    tickActivePath(target)
  }

  private fun beginPathing(target: SeaLumiePickleScanner.PickleTarget) {
    currentTarget = target
    stationaryTicks = 0
    lastPathProgress = 0.0
    pathStartedAtMs = System.currentTimeMillis()
    consecutivePathFailures = 0
    stateLabel = "Swimming → (${target.pos.x}, ${target.pos.y}, ${target.pos.z})"

    val config = PathConfig(
      goal = GoalBlock(target.pos.x, target.pos.y, target.pos.z),
      movements = if (PlayerUtils.canFly) PathConfig.movementsHybrid else PathConfig.movementsWalk,
      allowFly = PlayerUtils.canFly,
      allowParkour = true,
      allowWater = true,
      allowSwim = true,
      shouldSprint = true,
      yawJitter = true,
      lookaheadBlocks = 3.0,
      timeBudgetMs = 200L,
      returnBestNode = true,
    )

    PathExecutor.goTo(config)
  }

  private fun tickActivePath(target: SeaLumiePickleScanner.PickleTarget) {
    val player = minecraft.player ?: return
    val playerPos = player.blockPosition()
    val horizDist = target.horizontalDistanceSqTo(playerPos)
    val verticalDist = kotlin.math.abs(target.pos.y - playerPos.y)

    // ── Near the target — immediately re-path to the next pickle. ────────────
    // goTo() internally calls stop() then starts a new CalculatingState, so the
    // pathfinder releases the old path and begins computing the next one on the
    // same tick. The player's forward momentum carries through; the Nuker's
    // reach covers the remaining gap to the current pickle. No stop, no punch.
    if (horizDist <= REPATH_HORIZ_DIST_SQ && verticalDist <= REPATH_VERT_DIST) {
      beginPathing(SeaLumiePickleScanner.next() ?: target)
      return
    }

    // ── Dynamic target switching — head to the actually-closest pickle. ──────
    if (System.currentTimeMillis() - pathStartedAtMs >= TARGET_SWITCH_COOLDOWN_MS) {
      val currentDist = target.distanceSqTo(playerPos)
      val closerTarget = SeaLumiePickleScanner.next()
      if (closerTarget != null && closerTarget.pos != target.pos) {
        val closerDist = closerTarget.distanceSqTo(playerPos)
        if (currentDist - closerDist > SWITCH_HYSTERESIS_SQ) {
          beginPathing(closerTarget)
          return
        }
      }
    }

    // ── Pathfinder gave up. ──────────────────────────────────────────────────
    if (!PathExecutor.running) {
      consecutivePathFailures++
      if (consecutivePathFailures >= 5) {
        target.let { SeaLumiePickleScanner.markTemporarilyAvoided(it.pos) }
        consecutivePathFailures = 0
      }
      currentTarget = null
      return
    }

    // ── Stuck detection. ─────────────────────────────────────────────────────
    if (stationaryTicks > stuckThresholdTicks) {
      target.let { SeaLumiePickleScanner.markTemporarilyAvoided(it.pos) }
      PathExecutor.stop()
      currentTarget = null
      consecutivePathFailures++
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.YELLOW}Stuck near pickle — switching target",
        MessageType.DEBUG,
      )
    }
  }

  private fun triggerLobbySwap(reason: String) {
    lobbySwaps++
    macroState = MacroState.RECOVERING
    stateLabel = "Recovering — $reason"
    warpingToMurk = false

    PathExecutor.stop()
    KeybindUtils.stopMovement()
    currentTarget = null
    consecutivePathFailures = 0

    ChatUtils.sendSystemMessage(
      "${ChatFormatting.AQUA}SeaLumieMacro ${ChatFormatting.YELLOW}lobby swap: $reason",
    )
    ChatUtils.sendSystemMessage(
      "${ChatFormatting.GRAY}Running /is → ${IS_WAIT_MS / 1000}s → /warp murk...",
    )

    SeaLumiePickleScanner.invalidate()
    ChatUtils.sendCommand("is")
    recoveryClock.schedule(IS_WAIT_MS)
  }

  private fun tickRecovering() {
    if (!warpingToMurk) {
      if (!recoveryClock.isScheduled) return
      if (!recoveryClock.passed()) return

      recoveryClock.reset()
      warpingToMurk = true
      ChatUtils.sendCommand("warp murk")
      stateLabel = "Recovering — warping to Murk"

      SeaLumieTickScheduler.schedule(WARP_LAND_TICKS) {
        if (!isRunning) return@schedule
        lobbyStartMs = System.currentTimeMillis()
        macroState = MacroState.SWIMMING
        stateLabel = "Swimming"
        warpingToMurk = false
        SeaLumiePickleScanner.refresh(force = true)
      }
    }
  }

  private fun lobbyTimeElapsed(): Boolean {
    return lobbyTimeRemainingSeconds() <= 0 && lobbyStartMs != 0L
  }

  private fun updateStationaryTicks() {
    if (macroState != MacroState.SWIMMING || !PathExecutor.running || PathExecutor.path == null) {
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
}
