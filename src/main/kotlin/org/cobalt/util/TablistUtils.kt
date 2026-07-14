package org.cobalt.util

import net.minecraft.network.chat.Component
import net.minecraft.world.level.GameType
import org.cobalt.Cobalt.minecraft

object TablistUtils {

  private const val PICKAXE_ABILITY_CACHE_MS = 500L

  private var pickaxeAbilityCache = CachedValue("", 0L)

  @JvmStatic
  val lines: List<Component>
    get() {
      val connection = minecraft.connection ?: return emptyList()

      return connection.listedOnlinePlayers
        .sortedWith(
          compareBy(
            { it.gameMode == GameType.SPECTATOR },
            { it.team?.name ?: "" },
            { it.profile.name }
          )
        )
        .map { it.tabListDisplayName ?: Component.literal(it.profile.name) }
    }

  @JvmStatic
  fun stripFormatting(text: String): String {
    return text.replace(Regex("§."), "")
  }

  @JvmStatic
  fun getPickaxeAbilityStatus(): String {
    val now = System.currentTimeMillis()
    if (now < pickaxeAbilityCache.expiresAt) {
      return pickaxeAbilityCache.value
    }

    val tabLines = lines.map { stripFormatting(it.string).trim() }
    for (index in tabLines.indices) {
      val line = tabLines[index]
      if (!line.contains("Pickaxe Ability") || index + 1 >= tabLines.size) {
        continue
      }

      val ability = tabLines[index + 1]
      pickaxeAbilityCache = CachedValue(ability, now + PICKAXE_ABILITY_CACHE_MS)
      return ability
    }

    pickaxeAbilityCache = CachedValue("", now + PICKAXE_ABILITY_CACHE_MS)
    return ""
  }

  private data class CachedValue(val value: String, val expiresAt: Long)
}
