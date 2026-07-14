package org.cobalt.nuker

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.InteractionHand
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import org.cobalt.Cobalt.minecraft
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.TickEvent

/**
 * Queued block-break helpers for [org.cobalt.module.impl.skills.Nuker].
 *
 * Mirrors V5's queue-based nuking while routing breaks through gameMode (required on 26.2).
 */
object NukerUtils {

  const val MAX_REACH_DISTANCE = 6.0

  private val nukeQueue = mutableListOf<QueuedBreak>()
  private var swingTicksRemaining = 0

  val queueSize: Int
    get() = nukeQueue.size

  init {
    EventBus.register(object {
      @SubscribeEvent
      fun onTick(@Suppress("UNUSED_PARAMETER") event: TickEvent.Start) {
        processTick()
      }
    })
  }

  fun nukeQueueAdd(pos: BlockPos, ticks: Int) {
    nukeQueue.add(QueuedBreak(pos, ticks))
  }

  fun rightClickBlock(pos: BlockPos) {
    val player = minecraft.player ?: return
    val gameMode = minecraft.gameMode ?: return

    val hitResult = BlockHitResult(
      Vec3(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5),
      Direction.UP,
      pos,
      false,
    )
    gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hitResult)
  }

  fun isInRange(pos: BlockPos): Boolean {
    return distanceToBlockBox(eyePosition(), pos) <= MAX_REACH_DISTANCE
  }

  fun distanceToBlockBox(eyePos: Vec3, pos: BlockPos): Double {
    val clampedX = max(pos.x.toDouble(), min(eyePos.x, pos.x + 1.0))
    val clampedY = max(pos.y.toDouble(), min(eyePos.y, pos.y + 1.0))
    val clampedZ = max(pos.z.toDouble(), min(eyePos.z, pos.z + 1.0))
    return hypot(
      eyePos.x - clampedX,
      eyePos.y - clampedY,
    ).let { dxz ->
      hypot(dxz, eyePos.z - clampedZ)
    }
  }

  fun closestDirection(pos: BlockPos): Direction {
    val eyePos = eyePosition()

    var closest = Direction.UP
    var minDistance = Double.MAX_VALUE

    for (face in Direction.entries) {
      val faceCenter = Vec3(
        pos.x + 0.5 + face.stepX * 0.5,
        pos.y + 0.5 + face.stepY * 0.5,
        pos.z + 0.5 + face.stepZ * 0.5,
      )
      val distance = eyePos.distanceTo(faceCenter)
      if (distance < minDistance) {
        minDistance = distance
        closest = face
      }
    }

    return closest
  }

  private fun processTick() {
    if (nukeQueue.isNotEmpty()) {
      val next = nukeQueue.removeLast()
      nukeQueue.clear()

      if (isInRange(next.pos)) {
        startBreak(next.pos)
      }
      swingTicksRemaining = next.ticks
      return
    }

    if (swingTicksRemaining > 0) {
      swingTicksRemaining--
      swing()
    }
  }

  private fun startBreak(pos: BlockPos): Boolean {
    val gameMode = minecraft.gameMode ?: return false
    val facing = closestDirection(pos)
    return gameMode.startDestroyBlock(pos, facing)
  }

  private fun swing() {
    minecraft.player?.swing(InteractionHand.MAIN_HAND)
  }

  private fun eyePosition(): Vec3 {
    return minecraft.player?.eyePosition ?: Vec3.ZERO
  }

  private data class QueuedBreak(val pos: BlockPos, val ticks: Int)
}
