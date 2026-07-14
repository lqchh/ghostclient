package org.cobalt.pathfinder.executor

import org.cobalt.Cobalt.minecraft
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.util.ChatUtils
import org.cobalt.util.KeybindUtils
import org.cobalt.util.MessageType
import org.cobalt.util.PlayerUtils
import org.cobalt.module.impl.misc.Rotations

/**
 * State: the player got stuck (no movement for N ticks). Triggers a re-path.
 *
 * On [enter], we release keys, stop the rotations module, wait 1 tick for things to
 * settle, then transition back to [CalculatingState] with the same goal. The new A*
 * search starts from the player's CURRENT position, which may now be different from
 * where the original path started — giving the pathfinder a chance to route around
 * whatever obstacle got us stuck.
 *
 * To prevent infinite re-path loops, we cap at [MAX_REPATHS] consecutive stuck events.
 * After that, we stop and post a chat message.
 */
class StuckState : ExecutorState {

  private var ticksWaited = 0

  override fun enter() {
    KeybindUtils.stopMovement()
    Rotations.stop()

    val repaths = ++PathExecutor.consecutiveRepaths
    if (repaths > MAX_REPATHS) {
      ChatUtils.sendSystemMessage(
        "§cStuck too many times ($MAX_REPATHS) — giving up. Use .cb goto to retry.",
        MessageType.DEFAULT,
      )
      PathExecutor.stop()
      return
    }

    ChatUtils.sendSystemMessage(
      "§eRe-pathing (attempt $repaths/$MAX_REPATHS)...",
      MessageType.DEFAULT,
    )
  }

  override fun onTick() {
    if (PathExecutor.consecutiveRepaths > MAX_REPATHS) {
      PathExecutor.stop()
      return
    }

    ticksWaited++
    if (ticksWaited >= SETTLE_TICKS) {
      // Snap to the player's current position and re-path.
      val config = PathExecutor.config ?: run {
        PathExecutor.stop()
        return
      }
      if (minecraft.player == null || minecraft.level == null) {
        PathExecutor.stop()
        return
      }
      // Verify the player is actually still in-world and reachable.
      val pos = PlayerUtils.position
      if (pos == null) {
        PathExecutor.stop()
        return
      }
      PathExecutor.changeState(CalculatingState())
    }
  }

  override fun toString(): String = "StuckState"

  companion object {
    /** Wait this many ticks before re-pathing, to let physics settle. */
    private const val SETTLE_TICKS = 2

    /** Max consecutive stuck events before giving up. */
    private const val MAX_REPATHS = 3
  }
}
