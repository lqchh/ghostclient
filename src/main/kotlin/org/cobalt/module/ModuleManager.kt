package org.cobalt.module

import net.minecraft.ChatFormatting
import net.minecraft.client.gui.screens.LevelLoadingScreen
import net.minecraft.client.gui.screens.ProgressScreen
import org.cobalt.Cobalt.minecraft
import org.cobalt.event.EventBus
import org.cobalt.event.annotation.SubscribeEvent
import org.cobalt.event.impl.RenderEvent
import org.cobalt.joydive.JoyDiveHUD
import org.cobalt.joydive.JoyDiveMacro
import org.cobalt.invisibug.InvisibugMacro
import org.cobalt.lushlilac.LushlilacHUD
import org.cobalt.lushlilac.LushlilacMacro
import org.cobalt.module.impl.misc.AutoHarp
import org.cobalt.module.impl.misc.AutoSprint
import org.cobalt.module.impl.misc.Debug
import org.cobalt.module.impl.misc.DiscordRPC
import org.cobalt.module.impl.misc.NickHider
import org.cobalt.module.impl.misc.Rotations
import org.cobalt.module.impl.skills.Nuker
import org.cobalt.module.impl.visual.PerformanceHUD
import org.cobalt.module.type.RenderableModule
import org.cobalt.module.type.Script
import org.cobalt.shellwise.ShellwiseHUD
import org.cobalt.shellwise.ShellwiseMacro
import org.cobalt.sealumie.SeaLumieHUD
import org.cobalt.sealumie.SeaLumieMacro
import org.cobalt.ui.screen.HudEditorScreen
import org.cobalt.util.ChatUtils
import org.cobalt.util.WindowUtils.scaleX
import org.cobalt.util.WindowUtils.scaleY
import org.cobalt.util.skia.Skia
import org.cobalt.util.skia.SkiaPIP

object ModuleManager {

  val modules = mutableSetOf<Module>()
  var currentScript: Script? = null

  init {
    EventBus.register(this)
  }

  internal fun registerModules() {
    val builtIn = arrayOf(
      Rotations,
      PerformanceHUD,
      AutoSprint,
      DiscordRPC,
      AutoHarp,
      NickHider,
      Debug,
      Nuker,
      LushlilacHUD,
      LushlilacMacro,
      JoyDiveHUD,
      JoyDiveMacro,
      InvisibugMacro,
      ShellwiseHUD,
      ShellwiseMacro,
      SeaLumieHUD,
      SeaLumieMacro,
    )

    builtIn.forEach { module ->
      addModule(module)
    }
  }

  fun addModule(module: Module) {
    if (!modules.add(module)) {
      error("'${module.name}' is already registered")
    }

    module.loadConfig()
    module.onRegistration()
  }

  fun getModule(moduleName: String): Module? {
    return modules.find { module ->
      module.name.equals(moduleName, true)
    }
  }

  fun startScript(script: Script) {
    if (currentScript != null && currentScript != script) {
      stopAllScripts()
      ChatUtils.sendSystemMessage(
        "${ChatFormatting.RED}Cannot start a different script when one is currently active, disabling all scripts..."
      )

      return
    }

    currentScript = script
    script.startScript()
  }

  fun stopScript() {
    if (currentScript == null) {
      ChatUtils.sendSystemMessage("${ChatFormatting.RED}There is no script currently running")
      return
    }

    currentScript?.stopScript().also {
      currentScript = null
    }
  }

  fun stopAllScripts() {
    modules
      .filterIsInstance<Script>()
      .forEach { script ->
        script.stopScript()
      }

    currentScript = null
  }

  fun getScript(scriptName: String): Script? {
    return modules
      .filterIsInstance<Script>()
      .find { script ->
        script.name.equals(scriptName, true)
      }
  }

  private val shouldSkipRender: Boolean
    get() {
      return minecraft.level == null ||
        minecraft.player == null ||
        minecraft.gameRenderer.gameRenderState().guiRenderState.isHudHidden ||
        minecraft.debugOverlay.showDebugScreen() ||
        minecraft.gui.screen() is LevelLoadingScreen ||
        minecraft.gui.screen() is ProgressScreen ||
        minecraft.gui.screen() is HudEditorScreen
    }

  @SubscribeEvent
  fun onHudRender(event: RenderEvent.Hud) {
    if (shouldSkipRender) {
      return
    }

    SkiaPIP.drawSkia(event.graphics) {
      modules.filterIsInstance<RenderableModule>()
        .filter { module -> module.enabled }
        .forEach { module ->
          Skia.push()

          val renderX = module.xPos * scaleX
          val renderY = module.yPos * scaleY
          val finalScale = module.scale * scaleY

          Skia.translate(renderX, renderY)
          Skia.scale(finalScale, finalScale)
          Skia.translate(-module.xPos, -module.yPos)

          module.renderComponent()

          Skia.pop()
        }
    }
  }

}

