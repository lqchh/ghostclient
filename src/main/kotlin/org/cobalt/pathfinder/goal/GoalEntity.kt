package org.cobalt.pathfinder.goal

import kotlin.math.abs
import net.minecraft.world.entity.Entity
import org.cobalt.Cobalt.minecraft

/**
 * Dynamic goal: track a moving entity (another player, mob, etc.).
 *
 * Holds a supplier that returns the current target entity. The executor calls
 * `tick()` periodically; if the entity has moved more than `repatherThreshold` blocks
 * since the last path was computed, the path is invalidated and re-computed.
 *
 * If the entity is null (out of range, despawned), the goal becomes unreachable and
 * the executor stops.
 */
class GoalEntity(
  private val entitySupplier: () -> Entity?,
  /** Re-path when the entity has moved at least this many blocks since the last path. */
  val repatherThreshold: Double = 3.0,
) : IGoal {

  override val isDynamic: Boolean = true

  /** Cached snapshot of the entity's position at the moment the path was computed. */
  var cachedX: Int = 0
    private set
  var cachedY: Int = 0
    private set
  var cachedZ: Int = 0
    private set

  /** Snapshot the current entity position. Called by the executor when starting a path. */
  fun snapshot(): Boolean {
    val e = entitySupplier() ?: return false
    cachedX = e.blockPosition().x
    cachedY = e.blockPosition().y
    cachedZ = e.blockPosition().z
    return true
  }

  /** True if the live entity has drifted beyond `repatherThreshold` from the snapshot. */
  fun hasMoved(): Boolean {
    val e = entitySupplier() ?: return true
    val dx = abs(e.blockPosition().x - cachedX)
    val dy = abs(e.blockPosition().y - cachedY)
    val dz = abs(e.blockPosition().z - cachedZ)
    return dx.toDouble() * dx + dy.toDouble() * dy + dz.toDouble() * dz >
      repatherThreshold * repatherThreshold
  }

  override fun heuristic(x: Int, y: Int, z: Int): Double {
    val dx = abs(x - cachedX)
    val dy = abs(y - cachedY)
    val dz = abs(z - cachedZ)
    return dx.toDouble() + dz.toDouble() + 3.0 * dy.toDouble()
  }

  override fun isAtGoal(x: Int, y: Int, z: Int): Boolean {
    val e = entitySupplier() ?: return false
    val ep = e.blockPosition()
    val dx = abs(x - ep.x)
    val dy = abs(y - ep.y)
    val dz = abs(z - ep.z)
    // 1-block tolerance in any axis — entity may be standing somewhere we cannot path exactly to.
    return dx + dy + dz <= 1
  }

  override val label: String
    get() {
      val e = entitySupplier()
      return if (e == null) "Entity(unavailable)" else "Entity(${e.name.string}@${e.blockPosition()})"
    }

  companion object {
    /** Convenience supplier that looks up an entity by UUID each call. */
    fun byUuid(uuid: java.util.UUID): GoalEntity {
      return GoalEntity(
        entitySupplier = { minecraft.level?.getEntity(uuid) },
      )
    }
  }

}
