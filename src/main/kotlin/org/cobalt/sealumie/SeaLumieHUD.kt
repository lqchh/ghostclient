package org.cobalt.sealumie

import org.cobalt.dsl.updateAlpha
import org.cobalt.module.ModuleCategory
import org.cobalt.module.type.RenderableModule
import org.cobalt.util.skia.Skia

object SeaLumieHUD : RenderableModule(
  name = "SeaLumieHUD",
  category = ModuleCategory.VISUAL,
  xPos = 10f,
  yPos = 120f,
  scale = 1.0f,
) {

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

  override val width: Float
    get() = 240f

  override val height: Float
    get() {
      var h = PADDING_Y * 2
      h += HEADER_FONT_SIZE + SECTION_GAP
      h += 1f + SECTION_GAP
      h += BIG_FONT_SIZE + LABEL_FONT_SIZE + SECTION_GAP
      h += 1f + SECTION_GAP
      h += STATS_FONT_SIZE + LABEL_FONT_SIZE + SECTION_GAP
      h += 1f + SECTION_GAP
      h += STATE_FONT_SIZE
      return h
    }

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

  private fun drawHeader(y: Float) {
    val isRunning = SeaLumieMacro.isRunning
    val statusText = if (isRunning) "Running" else "Idle"
    val badgeColor = if (isRunning) theme.success else theme.textDisabled
    val badgeTextColor = if (isRunning) theme.backgroundPrimary else theme.textPrimary

    Skia.text(
      Skia.boldFont, "SeaLumieMacro",
      xPos + PADDING_X, y,
      HEADER_FONT_SIZE, theme.textPrimary,
    )

    val textWidth = Skia.textWidth(Skia.boldFont, statusText, LABEL_FONT_SIZE + 1f)
    val dotR = 2.5f
    val dotGap = 4f
    val badgeW = dotR * 2 + dotGap + textWidth + BADGE_PAD_X * 2
    val badgeH = LABEL_FONT_SIZE + 1f + BADGE_PAD_Y * 2
    val badgeX = xPos + width - PADDING_X - badgeW
    val badgeY = y - BADGE_PAD_Y

    Skia.roundedRect(badgeX, badgeY, badgeW, badgeH, BADGE_RADIUS, badgeColor)
    Skia.circle(badgeX + BADGE_PAD_X + dotR, badgeY + badgeH / 2, dotR, badgeTextColor)
    Skia.text(
      Skia.boldFont, statusText,
      badgeX + BADGE_PAD_X + dotR * 2 + dotGap, badgeY + BADGE_PAD_Y,
      LABEL_FONT_SIZE + 1f, badgeTextColor,
    )
  }

  private fun drawBigCounter(y: Float) {
    Skia.text(
      Skia.boldFont, SeaLumieMacro.cachedPickles.toString(),
      xPos + PADDING_X, y,
      BIG_FONT_SIZE, theme.textPrimary,
    )
    Skia.text(
      Skia.regularFont, "PICKLES IN RANGE",
      xPos + PADDING_X, y + BIG_FONT_SIZE + 2f,
      LABEL_FONT_SIZE, theme.textMuted,
    )

    val swapText = "${SeaLumieMacro.lobbySwaps} lobby swaps"
    val swapWidth = Skia.textWidth(Skia.regularFont, swapText, LABEL_FONT_SIZE)
    Skia.text(
      Skia.regularFont, swapText,
      xPos + width - PADDING_X - swapWidth, y + BIG_FONT_SIZE + 2f,
      LABEL_FONT_SIZE, theme.textMuted,
    )
  }

  private fun drawStatsRow(y: Float) {
    val runtime = computeRuntime()
    val lobbyRemaining = computeLobbyRemaining()

    val stats = listOf(
      Stat(lobbyRemaining, "LOBBY LEFT"),
      Stat("${SeaLumieMacro.lobbySwaps}", "SWAPS"),
      Stat(runtime, "RUNTIME"),
    )

    val colWidth = (width - PADDING_X * 2) / stats.size
    stats.forEachIndexed { index, stat ->
      val colX = xPos + PADDING_X + index * colWidth
      Skia.text(Skia.boldFont, stat.value, colX, y, STATS_FONT_SIZE, theme.textPrimary)
      Skia.text(
        Skia.regularFont, stat.label,
        colX, y + STATS_FONT_SIZE + 2f,
        LABEL_FONT_SIZE, theme.textMuted,
      )
    }
  }

  private fun drawStateRow(y: Float) {
    val stateLabel = SeaLumieMacro.stateLabel.ifBlank { "Idle" }
    val prefix = "State: "
    Skia.text(
      Skia.regularFont, prefix,
      xPos + PADDING_X, y,
      STATE_FONT_SIZE, theme.textMuted,
    )
    val prefixW = Skia.textWidth(Skia.regularFont, prefix, STATE_FONT_SIZE)
    Skia.text(
      Skia.regularFont, stateLabel,
      xPos + PADDING_X + prefixW, y,
      STATE_FONT_SIZE, theme.accentPrimary,
    )
  }

  private fun drawDivider(y: Float) {
    Skia.roundedRect(
      xPos + PADDING_X, y,
      width - PADDING_X * 2, 1f,
      0.5f, theme.border.updateAlpha(DIVIDER_ALPHA),
    )
  }

  private fun computeRuntime(): String {
    if (SeaLumieMacro.runtimeStartMs == 0L) return "00:00:00"
    val elapsedMs = System.currentTimeMillis() - SeaLumieMacro.runtimeStartMs
    val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return String.format("%02d:%02d:%02d", h, m, s)
  }

  private fun computeLobbyRemaining(): String {
    if (!SeaLumieMacro.isRunning) return "--"
    return "${SeaLumieMacro.lobbyTimeRemainingSeconds()}s"
  }

  private data class Stat(val value: String, val label: String)
}
