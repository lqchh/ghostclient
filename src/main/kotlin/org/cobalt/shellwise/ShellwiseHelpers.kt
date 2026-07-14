package org.cobalt.shellwise

import kotlin.math.atan2
import kotlin.math.sqrt
import net.minecraft.world.entity.Entity
import org.cobalt.Cobalt.minecraft
import org.cobalt.util.ChatUtils
import org.cobalt.util.InventoryUtils
import org.cobalt.util.MessageType
import org.cobalt.util.rotation.Rotation

/**
 * Pure helper functions for [ShellwiseMacro], extracted into a top-level file so the
 * macro object itself stays under detekt's `TooManyFunctions` limit (≤11).
 *
 * All functions here are stateless and do not touch [ShellwiseMacro]'s mutable state —
 * they take explicit arguments and return values.
 */
internal object ShellwiseHelpers {

  /**
   * Compute a [Rotation] that makes the player at [from] look at [to].
   *
   * Same math as [org.cobalt.joydive.JoyDiveHelpers.lookAt] — duplicated here to keep
   * the shellwise package self-contained (sibling features don't depend on each other).
   */
  fun lookAt(from: net.minecraft.world.phys.Vec3, to: net.minecraft.world.phys.Vec3): Rotation {
    val dx = to.x - from.x
    val dy = to.y - from.y
    val dz = to.z - from.z
    val distXz = sqrt(dx * dx + dz * dz)
    val yaw = Math.toDegrees(atan2(-dx, dz)).toFloat()
    val pitch = Math.toDegrees(-atan2(dy, distXz)).toFloat()
    return Rotation(yaw, pitch)
  }

  /**
   * The point to aim the crosshair at when targeting [entity]: the centre of its
   * bounding box. Turtles are ~1.2 wide × 0.4 tall; the box centre sits just above
   * the shell — the right height for a held-use collection.
   */
  fun aimPoint(entity: Entity): net.minecraft.world.phys.Vec3 {
    val pos = entity.position()
    val box = entity.boundingBox
    // Centre of the entity's bounding box — midpoint between feet-level box and top.
    val centerY = (box.minY + box.maxY) / 2.0
    return net.minecraft.world.phys.Vec3(pos.x, centerY, pos.z)
  }

  /**
   * Ensure the collection item (net / lasso) is the held item. Searches the hotbar by
   * display-name substring (case-insensitive) and selects it if found.
   *
   * @param nameSubstring the item-name substring to match. Defaults to "Net", which
   *   matches "Shellfish Net", "Turbo Fishing Net", etc.
   * @return true iff a matching item is now held.
   */
  fun ensureItemHeld(nameSubstring: String = "Net"): Boolean {
    val held = minecraft.player?.mainHandItem
    if (held != null && !held.isEmpty &&
      held.hoverName.string.contains(nameSubstring, ignoreCase = true)
    ) {
      return true
    }
    val found = InventoryUtils.holdItem(nameSubstring)
    if (!found) {
      ChatUtils.sendSystemMessage(
        "§cNo '$nameSubstring' found in hotbar — Shellwise needs the collection item equipped.",
        MessageType.DEFAULT,
      )
    }
    return found
  }

  /** Horizontal (x/z) squared distance between two entities. */
  fun horizontalDistanceSqBetween(a: Entity, b: Entity): Double {
    val pa = a.position()
    val pb = b.position()
    val dx = pa.x - pb.x
    val dz = pa.z - pb.z
    return dx * dx + dz * dz
  }

  /**
   * The squared distance the turtle has moved between [prevPos] and its current
   * position.
   */
  fun movementSq(entity: Entity, prevPos: net.minecraft.world.phys.Vec3): Double {
    val cur = entity.position()
    val dx = cur.x - prevPos.x
    val dy = cur.y - prevPos.y
    val dz = cur.z - prevPos.z
    return dx * dx + dy * dy + dz * dz
  }
}
