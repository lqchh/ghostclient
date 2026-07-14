package org.cobalt.lushlilac

import java.util.concurrent.ConcurrentLinkedQueue
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.TickEvent

/**
 * Tiny one-shot scheduler that runs callbacks on the client tick thread after a
 * fixed tick delay. We don't use [org.cobalt.util.helper.TickScheduler] because
 * it runs on `TickEvent.End`, and we want callbacks to re-enter the macro's own
 * tick loop cleanly.
 *
 * Object initialization is lazy — the `init` block (which registers with
 * [EventBus]) only fires the first time [schedule] is called.
 */
internal object TickSchedulerOnce {

  private val queue = ConcurrentLinkedQueue<Pair<Long, Runnable>>()
  private var tickCounter: Long = 0L

  init {
    EventBus.register(this)
  }

  fun schedule(delayTicks: Long, action: Runnable) {
    queue.offer(tickCounter + delayTicks to action)
  }

  @SubscribeEvent
  fun onTick(@Suppress("UNUSED_PARAMETER") event: TickEvent.Start) {
    tickCounter++
    val iterator = queue.iterator()
    while (iterator.hasNext()) {
      val (whenTick, action) = iterator.next()
      if (tickCounter >= whenTick) {
        action.run()
        iterator.remove()
      }
    }
  }
}
