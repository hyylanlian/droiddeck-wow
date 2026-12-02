package com.droiddeck.launcher.wow

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WoWConfigTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun configWtf(root: File) = WoWPaths.configWtf(root)

    private fun lines(root: File, prefix: String) = configWtf(root).readLines().filter { it.startsWith(prefix) }

    private fun install(branch: String, config: String? = null): File {
        val root = tempFolder.newFolder()
        File(root, WoWPaths.BUILD_INFO).writeText("Branch!STRING:0|Product!STRING:0\n$branch|wowf\n")
        config?.let { configWtf(root).apply { parentFile?.mkdirs() }.writeText(it) }
        return root
    }

    @Test
    fun newConfig_usesTheInstallsPortalAndForcesD3d11() {
        val root = install("eu")
        WoWConfig.ensureGameConfig(root, WoWRegion.EU, WoWResolution.P1080.size)
        assertEquals(listOf("SET portal \"EU\""), lines(root, "SET portal "))
        assertEquals(listOf("SET gxApi \"D3D11\""), lines(root, "SET gxApi "))
        assertEquals(listOf("SET agentUID \"wowf\""), lines(root, "SET agentUID "))
        assertEquals(
            listOf("SET gxFullscreenResolution \"1920x1080\"", "SET gxWindowedResolution \"1920x1080\""),
            configWtf(root).readLines().filter { it.startsWith("SET gxFullscreenResolution ") || it.startsWith("SET gxWindowedResolution ") },
        )
    }

    @Test
    fun customSize_isWrittenToBothResolutionKeys() {
        val root = install("us")
        WoWConfig.ensureGameConfig(root, WoWRegion.US, "1584x720")
        assertEquals(
            listOf("SET gxFullscreenResolution \"1584x720\"", "SET gxWindowedResolution \"1584x720\""),
            configWtf(root).readLines().filter { it.startsWith("SET gxFullscreenResolution ") || it.startsWith("SET gxWindowedResolution ") },
        )
    }

    @Test
    fun existingPortalIsKeptWhenTheRegionMatches() {
        val root = install("us", "SET portal \"EU\"\n")
        WoWConfig.ensureGameConfig(root, WoWRegion.EU, WoWResolution.P900.size)
        assertEquals(listOf("SET portal \"EU\""), lines(root, "SET portal "))
    }

    @Test
    fun pickedRegionReplacesTheExistingPortal() {
        val root = install("us", "SET portal \"US\"\nSET gxApi \"D3D11\"\n")
        WoWConfig.ensureGameConfig(root, WoWRegion.EU, WoWResolution.P1080.size)
        assertEquals(listOf("SET portal \"EU\""), lines(root, "SET portal "))
    }

    @Test
    fun resolutionAlwaysMatchesTheSetting() {
        val root = install("us", "SET gxFullscreenResolution \"1280x720\"\nSET gxWindowedResolution \"953x720\"\n")
        WoWConfig.ensureGameConfig(root, WoWRegion.US, WoWResolution.P720.size)
        assertEquals(
            listOf("SET gxFullscreenResolution \"1280x720\"", "SET gxWindowedResolution \"1280x720\""),
            configWtf(root).readLines().filter { it.startsWith("SET gxFullscreenResolution ") || it.startsWith("SET gxWindowedResolution ") },
        )
    }

    @Test
    fun china_forcesChineseLanguageAndPortal() {
        val root = install("us", "SET textLocale \"enUS\"\nSET audioLocale \"enUS\"\n")
        WoWConfig.ensureGameConfig(root, WoWRegion.CN, WoWResolution.P1080.size)
        assertEquals(listOf("SET portal \"CN\""), lines(root, "SET portal "))
        assertEquals(
            listOf("SET textLocale \"zhCN\"", "SET audioLocale \"zhCN\""),
            configWtf(root).readLines().filter { it.contains("Locale ") },
        )
    }

    @Test
    fun internationalRegionLeavesThePlayersLanguageAlone() {
        val root = install("us", "SET textLocale \"deDE\"\nSET audioLocale \"deDE\"\n")
        WoWConfig.ensureGameConfig(root, WoWRegion.US, WoWResolution.P1080.size)
        assertEquals(
            listOf("SET textLocale \"deDE\"", "SET audioLocale \"deDE\""),
            configWtf(root).readLines().filter { it.contains("Locale ") },
        )
    }
}
