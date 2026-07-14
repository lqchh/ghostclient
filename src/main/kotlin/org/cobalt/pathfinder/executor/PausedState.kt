package org.cobalt.pathfinder.executor

import org.cobalt.Cobalt.minecraft
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.util.KeybindUtils
import org.cobalt.module.impl.misc.Rotations

/**
 * State: the executor is paused because a GUI is open (chest, inventory, dialog).
 *
 * On [enter], we release all movement keys and stop the rotations module so the
 * player's mouse is freed up for GUI interaction.
 *
 * Each tick, we check whether the GUI has closed. If so, transition back to
 * [PathingState] to resume the path. The path is preserved — we don't re-compute,
 * we just resume driving along the existing spline.
 *
 * If too many ticks pass while paused (e.g. the player left a chest open and walked
 * away), we give up and stop. The default timeout is 60 seconds (1200 ticks).
 */
class PausedState : ExecutorState {

  private var ticksPaused = 0

  override fun enter() {
    KeybindUtils.stopMovement()
    Rotations.stop()
  }

  override fun onTick() {
    ticksPaused++

    // Timeout — give up if paused for too long.
    if (ticksPaused >= PAUSE_TIMEOUT_TICKS) {
      PathExecutor.stop()
      return
    }

    // Resume if the GUI is closed.
    if (minecraft.gui.screen() == null) {
      PathExecutor.changeState(PathingState())
    }
  }

  override fun exit() {
    // Nothing — PathingState.enter() will reset what it needs to.
  }

  override fun toString(): String = "PausedState"

  companion object {
    /** 1200 ticks = 60 seconds. */
    private const val PAUSE_TIMEOUT_TICKS = 1200
  }
}
