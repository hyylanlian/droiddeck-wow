package com.droiddeck.launcher.wow

import android.util.Log
import java.io.File

/**
 * Config.wtf and the launch-time cvar policy.
 *
 * The defaults are the handheld ones wow-forever settled on after device testing: D3D11 (DXVK has no other
 * backend under Proton), the gamepad UI, and a render scale the Adreno GPUs can keep up with. They are written
 * once, so in-game changes stick; a short list is forced on every launch because the client rewrites or drops
 * those values when it saves the file.
 */
object WoWConfig {
    private const val TAG = "WoWConfig"

    private val DEFAULTS = linkedMapOf(
        "agentUID" to "\"wowf\"",
        "gxApi" to "\"D3D11\"",
        "textLocale" to "\"enUS\"",
        "audioLocale" to "\"enUS\"",
        "gxMaximize" to "\"1\"",
        "graphicsQuality" to "\"0\"",
        "ResampleQuality" to "\"0\"",
        "RenderScale" to "\"1\"",
        "farclip" to "\"1200\"",
        "horizonClip" to "\"1200\"",
        "RAIDfarclip" to "\"1200\"",
        "RAIDhorizonClip" to "\"1200\"",
        "shadowMode" to "\"0\"",
        "graphicsShadowQuality" to "\"0\"",
        "raidGraphicsShadowQuality" to "\"0\"",
        "worldBaseMip" to "\"0\"",
        "RAIDworldBaseMip" to "\"0\"",
        "graphicsTextureResolution" to "\"2\"",
        "raidGraphicsTextureResolution" to "\"2\"",
        "componentTextureLevel" to "\"0\"",
        "RAIDcomponentTextureLevel" to "\"0\"",
        "entityShadowFadeScale" to "\"0\"",
        "refraction" to "\"0\"",
        "groundEffectDensity" to "\"16\"",
        "GamePadEnable" to "\"1\"",
        "InputDeviceInterfaceStyle" to "\"1\"",
        // Answers the first-run Screen Narrator prompt, which otherwise blocks the login screen.
        "showScreenNarrationDialog" to "\"0\"",
        "accessibilityScreenNarrationEnabled" to "\"0\"",
    )

    private val RESOLUTION_KEYS = listOf("gxFullscreenResolution", "gxWindowedResolution")

    private val SYNC_KEYS = listOf(
        "synchronizeConfig",
        "synchronizeBindings",
        "synchronizeMacros",
        "synchronizeChatFrames",
    )

    /**
     * Creates `.flavor.info` and Config.wtf when missing, then forces the keys the client must not decide:
     * `gxApi`, `agentUID`, the region portal and both resolutions; the CN build additionally gets zhCN text and
     * audio, because it carries no other locale's data. `size` is the resolved `WxH` ([WoWResolution.actualSize]).
     */
    fun ensureGameConfig(root: File, region: WoWRegion, size: String) {
        val flavorDir = WoWPaths.flavorDir(root)
        flavorDir.mkdirs()
        val flavorInfo = File(flavorDir, ".flavor.info")
        if (!flavorInfo.exists()) {
            flavorInfo.writeText("Product Flavor!STRING:0\nwowf\n")
        }
        // The store always has a chosen region (device default until changed), and that choice wins over what
        // an earlier install left in the file: the portal decides which realm list the client logs into.
        val portal = region.portal
        val china = region.china
        val defaults = if (china) {
            DEFAULTS + mapOf("textLocale" to "\"zhCN\"", "audioLocale" to "\"zhCN\"")
        } else {
            DEFAULTS
        }
        val configWtf = WoWPaths.configWtf(root)
        if (!configWtf.exists()) {
            configWtf.parentFile?.mkdirs()
            configWtf.writeText(defaults.entries.joinToString("\n") { "SET ${it.key} ${it.value}" } + "\n")
        }

        val forced = linkedMapOf(
            "gxApi" to defaults.getValue("gxApi"),
            // The client drops agentUID when it saves Config.wtf; without it the session login cannot tell
            // which product's realm list to fetch.
            "agentUID" to defaults.getValue("agentUID"),
            "portal" to "\"$portal\"",
        )
        if (china) {
            forced["textLocale"] = defaults.getValue("textLocale")
            forced["audioLocale"] = defaults.getValue("audioLocale")
        }
        RESOLUTION_KEYS.forEach { forced[it] = "\"$size\"" }

        val forcedLines = forced.map { (key, value) -> "SET $key $value" }
        val original = runCatching { configWtf.readLines() }.getOrElse {
            Log.w(TAG, "Config.wtf unreadable at ${configWtf.path}", it)
            return
        }
        if (original.containsAll(forcedLines)) return
        val kept = original.filterNot { line -> forced.keys.any { line.startsWith("SET $it ", ignoreCase = true) } }
        configWtf.writeText((kept + forcedLines).joinToString("\n") + "\n")
    }

    /**
     * Forwards the profile store's takeover policy: with a WTF profile active we force the four account-sync
     * cvars to 0 so Blizzard's account-wide sync cannot overwrite the snapshot at login.
     */
    fun applyLaunchPolicy(root: File) = WoWProfileStore.applyLaunchPolicy(root)

    /** Re-enables Blizzard_* add-ons a profile switch left with a `.toc.disabled` name. */
    fun repairBlizzardAddons(addonsDir: File): List<String> = WoWProfileStore.repairBlizzardAddons(addonsDir)

    internal fun syncKeys() = SYNC_KEYS
}
