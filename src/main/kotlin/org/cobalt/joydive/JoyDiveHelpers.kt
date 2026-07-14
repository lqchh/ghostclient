package org.cobalt.joydive

import kotlin.math.atan2
import kotlin.math.sqrt
import net.minecraft.world.entity.Entity
import org.cobalt.Cobalt.minecraft
import org.cobalt.util.ChatUtils
import org.cobalt.util.InventoryUtils
import org.cobalt.util.MessageType
import org.cobalt.util.rotation.Rotation

/**
 * Pure helper functions for [JoyDiveMacro], extracted into a top-level file so the
 * macro object itself stays under detekt's `TooManyFunctions` limit (≤11).
 *
 * All functions here are stateless and do not touch [JoyDiveMacro]'s mutable state —
 * they take explicit arguments and return values.
 */
internal object JoyDiveHelpers {

  /**
   * Compute a [Rotation] that makes the player at [from] look at [to].
   *
   * Same math as [org.cobalt.lushlilac.LushlilacHelpers.lookAt] — duplicated here to
   * keep the joydive package self-contained (and to avoid an internal dependency on
   * the lushlilac addon, which is a sibling feature, not a library).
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
   * bounding box. Dolphins are roughly 0.9 wide × 0.6 tall, so the box centre sits
   * a bit above the entity's feet — perfect for a net swing.
   */
  fun aimPoint(entity: Entity): net.minecraft.world.phys.Vec3 {
    val pos = entity.position()
    val box = entity.boundingBox
    // Centre of the entity's bounding box — midpoint between feet-level box and top.
    val centerY = (box.minY + box.maxY) / 2.0
    return net.minecraft.world.phys.Vec3(pos.x, centerY, pos.z)
  }

  /**
   * Ensure the Turbo Fishing Net is the held item. Searches the hotbar by display-name
   * substring (case-insensitive) and selects it if found.
   *
   * @param nameSubstring the item-name substring to match. Defaults to "Fishing Net",
   *   which matches both "Turbo Fishing Net" and a plain "Fishing Net".
   * @return true iff a matching item is now held.
   */
  fun ensureNetHeld(nameSubstring: String = "Fishing Net"): Boolean {
    val held = minecraft.player?.mainHandItem
    if (held != null && !held.isEmpty &&
      held.hoverName.string.contains(nameSubstring, ignoreCase = true)
    ) {
      return true
    }
    val found = InventoryUtils.holdItem(nameSubstring)
    if (!found) {
      ChatUtils.sendSystemMessage(
        "§cNo Fishing Net found in hotbar — joydive needs the Turbo Fishing Net equipped.",
        MessageType.DEFAULT,
      )
    }
    return found
  }

  /**
   * Squared 3D distance between two entities (entity-centre to entity-centre).
   */
  fun distanceSqBetween(a: Entity, b: Entity): Double {
    val pa = a.position()
    val pb = b.position()
    val dx = pa.x - pb.x
    val dy = pa.y - pb.y
    val dz = pa.z - pb.z
    return dx * dx + dy * dy + dz * dz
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
   * The squared distance the dolphin has moved between [prevPos] and its current
   * position. Used by [JoyDiveMacro]'s chase logic to decide whether a dolphin has
   * "stopped" (become catchable).
   */
  fun movementSq(entity: Entity, prevPos: net.minecraft.world.phys.Vec3): Double {
    val cur = entity.position()
    val dx = cur.x - prevPos.x
    val dy = cur.y - prevPos.y
    val dz = cur.z - prevPos.z
    return dx * dx + dy * dy + dz * dz
  }
}
