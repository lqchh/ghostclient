package org.cobalt.command.impl

import org.cobalt.Cobalt.minecraft
import org.cobalt.command.Command
import org.cobalt.command.annotation.DefaultHandler
import org.cobalt.command.annotation.SubCommand
import org.cobalt.pathfinder.PathConfig
import org.cobalt.pathfinder.PathExecutor
import org.cobalt.pathfinder.goal.GoalBlock
import org.cobalt.ui.screen.ConfigScreen
import org.cobalt.ui.screen.HudEditorScreen
import org.cobalt.util.ChatUtils
import org.cobalt.util.helper.TickScheduler

object MainCommand : Command(name = "cobalt", aliases = listOf("cb")) {

  private const val DELAY_TICKS = 1L

  @DefaultHandler
  fun main() {
    TickScheduler.schedule(DELAY_TICKS) {
      minecraft.gui.setScreen(ConfigScreen)
    }
  }

  @SubCommand
  fun hud() {
    TickScheduler.schedule(DELAY_TICKS) {
      minecraft.gui.setScreen(HudEditorScreen)
    }
  }

  /**
   * Path to a block coordinate.
   * Usage: `.cobalt goto <x> <y> <z> <fly:true|false>`
   *
   * The `fly` flag selects between walk-only and fly-allowed movement sets. If the
   * player cannot fly (no creative/ability), fly=true will be rejected by the executor.
   */
  @SubCommand
  fun goto(x: Int, y: Int, z: Int, fly: Boolean) {
    val config = if (fly) {
      PathConfig(
        goal = GoalBlock(x, y, z),
        movements = PathConfig.movementsHybrid,
        allowFly = true,
      )
    } else {
      PathConfig(
        goal = GoalBlock(x, y, z),
        movements = PathConfig.movementsWalk,
        allowFly = false,
      )
    }
    PathExecutor.goTo(config)
  }

  /**
   * Stop any in-progress path.
   * Usage: `.cobalt stop`
   */
  @SubCommand
  fun stop() {
    if (!PathExecutor.running) {
      ChatUtils.sendSystemMessage("§7No active path to stop.")
      return
    }
    PathExecutor.stop()
    ChatUtils.sendSystemMessage("§aPath stopped.")
  }

  /**
   * Pause the current path (e.g. to interact with something mid-path).
   * Usage: `.cobalt pause`
   */
  @SubCommand
  fun pause() {
    PathExecutor.pause()
  }

  /**
   * Resume a paused path.
   * Usage: `.cobalt resume`
   */
  @SubCommand
  fun resume() {
    PathExecutor.resume()
  }
}
