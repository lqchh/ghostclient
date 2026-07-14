package org.cobalt.pathfinder.executor

/**
 * One state of the [org.cobalt.pathfinder.PathExecutor] state machine.
 *
 * Lifecycle:
 *   1. [enter] — called once when the state becomes active. Use for setup (e.g. start
 *      the A* worker thread, reset stuck counters).
 *   2. [onTick] — called every client tick (20 Hz) while the state is active and the
 *      player is in-world with no GUI open.
 *   3. [onRender] — called every frame (60+ Hz) while the state is active. Use for
 *      path rendering only — never drive movement from here, since the render thread
 *      may run ahead of or behind the tick thread.
 *   4. [exit] — called once when the state is being replaced. Use for cleanup (e.g.
 *      release held keys, stop the rotations module).
 *
 * State transitions happen via [org.cobalt.pathfinder.PathExecutor.changeState]. Never
 * call `changeState` from inside [enter] or [exit] — only from [onTick] / [onRender].
 */
interface ExecutorState {

  /** Called once when this state becomes the active state. */
  fun enter() {}

  /** Called every client tick while this state is active. */
  fun onTick() {}

  /** Called every render frame while this state is active. */
  fun onRender() {}

  /** Called once when this state is being replaced or the executor is stopping. */
  fun exit() {}

}
