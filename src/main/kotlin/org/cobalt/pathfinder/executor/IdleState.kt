package org.cobalt.pathfinder.executor

import org.cobalt.pathfinder.PathExecutor
import org.cobalt.util.KeybindUtils

/**
 * The "do nothing" state. Active when no path is being computed or followed.
 *
 * This state exists so [PathExecutor.state] is never null — simplifies null checks
 * throughout the codebase. The state itself does no work; it just sits idle.
 */
class IdleState : ExecutorState {

  override fun enter() {
    // Defensive: ensure no movement keys are stuck down.
    KeybindUtils.stopMovement()
  }

  override fun onTick() {
    // Nothing to do.
  }

  override fun exit() {
    // Nothing to clean up.
  }

  override fun toString(): String = "IdleState"
}
