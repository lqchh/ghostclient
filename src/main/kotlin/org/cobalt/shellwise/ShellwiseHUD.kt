package org.cobalt.shellwise

import kotlin.math.roundToInt
import org.cobalt.dsl.updateAlpha
import org.cobalt.module.ModuleCategory
import org.cobalt.module.type.RenderableModule
import org.cobalt.util.skia.Skia

/**
 * HUD overlay for [ShellwiseMacro].
 *
 * Layout (mirrors [org.cobalt.joydive.JoyDiveHUD], retuned for turtles):
 *
 *   ┌──────────────────────────────────────────────┐
 *   │  ShellwiseMacro                ● Running      │  ← header row
 *   ├──────────────────────────────────────────────┤
 *   │  1,234                                        │  ← big counter
 *   │  TURTLES COLLECTED                            │  ← counter label
 *   ├──────────────────────────────────────────────┤
 *   │  3/m           $12k/hr        01:02:03        │  ← stats row
 *   │  TURTLES/MIN   COINS/HR       RUNTIME         │  ← stats labels
 *   ├──────────────────────────────────────────────┤
 *   │  State: Collecting turtle                     │  ← state row
 *   └──────────────────────────────────────────────┘
 *
 * All colors come from [org.cobalt.ui.theme.ThemeManager] so the HUD follows the
 * user's theme. Position it via `.cb hud` and scale with the scroll wheel.
 */
object ShellwiseHUD : RenderableModule(
  name = "ShellwiseHUD",
  category = ModuleCategory.VISUAL,
  // Default position: top-left of the screen, just inside the safe area.
  xPos = 10f,
  yPos = 10f,
  scale = 1.0f,
) {

  // ─── Layout constants ────────────────────────────────────────────────────────

  private const val PADDING_X = 16f
  private const val PADDING_Y = 12f
  private const val HEADER_FONT_SIZE = 14f
  private const val BIG_FONT_SIZE = 30f
  private const val STATS_FONT_SIZE = 13f
  private const val LABEL_FONT_SIZE = 9f
  private const val STATE_FONT_SIZE = 11f
  private const val SECTION_GAP = 10f
  private const val DIVIDER_ALPHA = 80
  private const val BADGE_RADIUS = 4f
  private const val BADGE_PAD_X = 8f
  private const val BADGE_PAD_Y = 3f

  // ─── Sizing ──────────────────────────────────────────────────────────────────

  override val width: Float
    get() = 240f

  override val height: Float
    get() {
      var h = PADDING_Y * 2
      h += HEADER_FONT_SIZE + SECTION_GAP // header
      h += 1f + SECTION_GAP // divider
      h += BIG_FONT_SIZE + LABEL_FONT_SIZE + SECTION_GAP // big number + label
      h += 1f + SECTION_GAP // divider
      h += STATS_FONT_SIZE + LABEL_FONT_SIZE + SECTION_GAP // stats row + labels
      h += 1f + SECTION_GAP // divider
      h += STATE_FONT_SIZE // state row
      return h
    }

  // ─── Render ──────────────────────────────────────────────────────────────────

  override fun renderComponent() {
    Skia.roundedRect(
      xPos, yPos, width, height,
      8f, theme.backgroundPrimary.updateAlpha(220),
    )
    Skia.roundedOutline(
      xPos, yPos, width, height,
      1f, 8f, theme.border,
    )

    var cursorY = yPos + PADDING_Y

    drawHeader(cursorY)
    cursorY += HEADER_FONT_SIZE + SECTION_GAP / 2
    drawDivider(cursorY)
    cursorY += 1f + SECTION_GAP / 2

    drawBigCounter(cursorY)
    cursorY += BIG_FONT_SIZE + LABEL_FONT_SIZE + SECTION_GAP / 2
    drawDivider(cursorY)
    cursorY += 1f + SECTION_GAP / 2

    drawStatsRow(cursorY)
    cursorY += STATS_FONT_SIZE + LABEL_FONT_SIZE + SECTION_GAP / 2
    drawDivider(cursorY)
    cursorY += 1f + SECTION_GAP / 2

    drawStateRow(cursorY)
  }

  // ─── Section: header ─────────────────────────────────────────────────────────

  private fun drawHeader(y: Float) {
    val macro = ShellwiseMacro
    val isRunning = macro.isRunning

    // Title (left).
    Skia.text(
      Skia.boldFont, "ShellwiseMacro",
      xPos + PADDING_X, y,
      HEADER_FONT_SIZE, theme.textPrimary,
    )

    // Status badge (right).
    val statusText = if (isRunning) "Running" else "Idle"
    val badgeColor = if (isRunning) theme.success else theme.textDisabled
    val badgeTextColor = if (isRunning) theme.backgroundPrimary else theme.textPrimary

    val textWidth = Skia.textWidth(Skia.boldFont, statusText, LABEL_FONT_SIZE + 1f)
    val dotR = 2.5f
    val dotGap = 4f
    val badgeW = dotR * 2 + dotGap + textWidth + BADGE_PAD_X * 2
    val badgeH = LABEL_FONT_SIZE + 1f + BADGE_PAD_Y * 2
    val badgeX = xPos + width - PADDING_X - badgeW
    val badgeY = y - BADGE_PAD_Y

    Skia.roundedRect(badgeX, badgeY, badgeW, badgeH, BADGE_RADIUS, badgeColor)

    // Status dot.
    val dotX = badgeX + BADGE_PAD_X + dotR
    val dotY = badgeY + badgeH / 2
    Skia.circle(dotX, dotY, dotR, badgeTextColor)

    // Status text — shifted right of the dot.
    Skia.text(
      Skia.boldFont, statusText,
      badgeX + BADGE_PAD_X + dotR * 2 + dotGap, badgeY + BADGE_PAD_Y,
      LABEL_FONT_SIZE + 1f, badgeTextColor,
    )
  }

  // ─── Section: big counter ────────────────────────────────────────────────────

  private fun drawBigCounter(y: Float) {
    val value = ShellwiseMacro.turtlesCollected
    val valueText = formatBigNumber(value)

    Skia.text(
      Skia.boldFont, valueText,
      xPos + PADDING_X, y,
      BIG_FONT_SIZE, theme.textPrimary,
    )

    Skia.text(
      Skia.regularFont, "TURTLES COLLECTED",
      xPos + PADDING_X, y + BIG_FONT_SIZE + 2f,
      LABEL_FONT_SIZE, theme.textMuted,
    )

    // Failsafe counter on the right — small, subdued.
    val failsafeText = "${ShellwiseMacro.failsafeTriggers} failsafes"
    val fWidth = Skia.textWidth(Skia.regularFont, failsafeText, LABEL_FONT_SIZE)
    Skia.text(
      Skia.regularFont, failsafeText,
      xPos + width - PADDING_X - fWidth, y + BIG_FONT_SIZE + 2f,
      LABEL_FONT_SIZE, theme.textMuted,
    )
  }

  // ─── Section: stats row ──────────────────────────────────────────────────────

  private fun drawStatsRow(y: Float) {
    val turtlesPerMin = computeTurtlesPerMinute()
    val coinsPerHour = ShellwiseMacro.coinsPerHourEstimate
    val runtime = computeRuntime()

    val stats = listOf(
      Stat("${turtlesPerMin.roundToInt()}/m", "TURTLES/MIN"),
      Stat(formatCoins(coinsPerHour), "COINS/HR"),
      Stat(runtime, "RUNTIME"),
    )

    val colWidth = (width - PADDING_X * 2) / stats.size

    stats.forEachIndexed { index, stat ->
      val colX = xPos + PADDING_X + index * colWidth

      Skia.text(
        Skia.boldFont, stat.value,
        colX, y,
        STATS_FONT_SIZE, theme.textPrimary,
      )

      Skia.text(
        Skia.regularFont, stat.label,
        colX, y + STATS_FONT_SIZE + 2f,
        LABEL_FONT_SIZE, theme.textMuted,
      )
    }
  }

  // ─── Section: state row ──────────────────────────────────────────────────────

  private fun drawStateRow(y: Float) {
    val stateLabel = ShellwiseMacro.stateLabel.ifBlank { "Idle" }
    val prefix = "State: "
    val fullText = "$prefix$stateLabel"

    // Truncate if too long for the panel.
    val maxWidth = width - PADDING_X * 2
    var displayText = fullText
    if (Skia.textWidth(Skia.regularFont, fullText, STATE_FONT_SIZE) > maxWidth) {
      var cut = fullText.length
      while (cut > 1 && Skia.textWidth(Skia.regularFont, fullText.take(cut) + "…", STATE_FONT_SIZE) > maxWidth) {
        cut--
      }
      displayText = fullText.take(cut) + "…"
    }

    Skia.text(
      Skia.regularFont, prefix,
      xPos + PADDING_X, y,
      STATE_FONT_SIZE, theme.textMuted,
    )
    val prefixW = Skia.textWidth(Skia.regularFont, prefix, STATE_FONT_SIZE)
    Skia.text(
      Skia.regularFont, displayText.removePrefix(prefix),
      xPos + PADDING_X + prefixW, y,
      STATE_FONT_SIZE, theme.accentPrimary,
    )
  }

  // ─── Helpers ─────────────────────────────────────────────────────────────────

  private fun drawDivider(y: Float) {
    Skia.roundedRect(
      xPos + PADDING_X, y,
      width - PADDING_X * 2, 1f,
      0.5f, theme.border.updateAlpha(DIVIDER_ALPHA),
    )
  }

  private fun formatBigNumber(n: Int): String {
    return when {
      n >= 1_000_000 -> String.format("%.1fM", n / 1_000_000.0)
      n >= 1_000 -> String.format("%.1fk", n / 1_000.0)
      else -> n.toString()
    }
  }

  private fun formatCoins(coinsPerHour: Double): String {
    return when {
      coinsPerHour >= 1_000_000 -> String.format("$%.1fM/hr", coinsPerHour / 1_000_000.0)
      coinsPerHour >= 1_000 -> String.format("$%.1fk/hr", coinsPerHour / 1_000.0)
      coinsPerHour > 0 -> String.format("$%.0f/hr", coinsPerHour)
      else -> "$0/hr"
    }
  }

  private fun computeRuntime(): String {
    if (ShellwiseMacro.runtimeStartMs == 0L) return "00:00:00"
    val elapsedMs = System.currentTimeMillis() - ShellwiseMacro.runtimeStartMs
    val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return String.format("%02d:%02d:%02d", h, m, s)
  }

  private fun computeTurtlesPerMinute(): Double {
    val runtimeMs = System.currentTimeMillis() - ShellwiseMacro.runtimeStartMs
    if (runtimeMs < 1000L) return 0.0
    val minutes = runtimeMs / 60_000.0
    return if (minutes > 0) ShellwiseMacro.turtlesCollected / minutes else 0.0
  }

  private data class Stat(val value: String, val label: String)
}
