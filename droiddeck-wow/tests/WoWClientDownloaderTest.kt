package com.droiddeck.launcher.wow

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WoWClientDownloaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildInfo(root: File, rows: String) =
        File(root, ".build.info").apply { writeText(HEADER + rows) }

    @Test
    fun readBuildInfo_selectsForeverFromMultiGameInstall() {
        val buildInfo = buildInfo(tempFolder.newFolder("multi"), """
            us|1|11111111111111111111111111111111|22222222222222222222222222222222|33333333333333333333333333333333|10000|tpr/wow|level3.blizzard.com|?|0|11.0.7.58238|wow
            us|1|aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa|bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb||10000|tpr/wow|level3.blizzard.com|?|1|1.60.1.70658|wowf
        """.trimIndent() + "\n")

        val row = WoWClientDownloader.readBuildInfo(buildInfo)
        assertNotNull(row)
        assertEquals("wowf", row?.get("Product"))
        assertEquals("1.60.1.70658", row?.get("Version"))
    }

    @Test
    fun check_rejectsWrongProduct() {
        val root = tempFolder.newFolder("classic_era")
        buildInfo(root, "us|1|9d5b7a136208535a8dfbc971489e8ae8|b1f5f5904d9c7cb3241bc6eeea50cce8||10332|tpr/wow|level3.blizzard.com|?|1|1.15.5.58238|wow_classic_era\n")
        assertNull(WoWClientDownloader.check(root, "us"))
    }

    @Test
    fun patchUrl_usesTheChinaPatchServerForCn() {
        assertEquals("https://cn.version.battlenet.com.cn/v2/products/wowf", WoWClientDownloader.patchUrl("CN"))
        assertEquals("https://us.version.battle.net/v2/products/wowf", WoWClientDownloader.patchUrl("us"))
    }

    @Test
    fun regionRow_picksTheRequestedRegionThenFallsBackToUs() {
        val rows = listOf("us" to "70888", "eu" to "70888", "kr" to "70862", "tw" to "70862").map { (region, build) ->
            mapOf("Region" to region, "BuildId" to build)
        }
        assertEquals("70862", WoWClientDownloader.regionRow(rows, "Region", "kr")?.get("BuildId"))
        assertEquals("eu", WoWClientDownloader.regionRow(rows, "Region", "EU")?.get("Region"))
        assertEquals("us", WoWClientDownloader.regionRow(rows, "Region", "cn")?.get("Region"))
        assertNull(WoWClientDownloader.regionRow(emptyList(), "Region", "us"))
    }

    @Test
    fun upsertBuildInfo_addsForeverRowAndKeepsBetaRegion() {
        val root = tempFolder.newFolder("beta_upgrade")
        val buildInfo = buildInfo(root, BETA_ROWS)
        WoWClientDownloader.upsertBuildInfo(buildInfo, TARGET)

        val lines = buildInfo.readLines()
        assertEquals(4, lines.size)
        val row = WoWClientDownloader.readBuildInfo(buildInfo)!!
        assertEquals("wowf", row["Product"])
        assertEquals("eu", row["Branch"])
        assertEquals("1", row["Active"])
        assertEquals("1.60.1.70658", row["Version"])
        assertEquals("165410aca770316ea0f88100bb4830c2", row["Build Key"])
        assertEquals("level3.blizzard.com us.cdn.blizzard.com", row["CDN Hosts"])
        assertEquals("Windows arm64 EU? enUS speech?:Windows arm64 EU? enUS text?", row["Tags"])
    }

    @Test
    fun upsertBuildInfo_usesChineseTagsForChina() {
        val buildInfo = File(tempFolder.newFolder("fresh_cn"), ".build.info")
        WoWClientDownloader.upsertBuildInfo(buildInfo, TARGET.copy(region = "cn"))
        val row = WoWClientDownloader.readBuildInfo(buildInfo)!!
        assertEquals("cn", row["Branch"])
        assertEquals("Windows arm64 CN? zhCN speech?:Windows arm64 CN? zhCN text?", row["Tags"])
    }

    @Test
    fun upsertBuildInfo_createsFileForFreshInstall() {
        val buildInfo = File(tempFolder.newFolder("fresh"), ".build.info")
        WoWClientDownloader.upsertBuildInfo(buildInfo, TARGET)
        val lines = buildInfo.readLines()
        assertEquals(2, lines.size)
        assertEquals(15, lines[0].split("|").size)
        assertEquals(15, lines[1].split("|").size)
        assertEquals("tpr/wow", WoWClientDownloader.readBuildInfo(buildInfo)?.get("CDN Path"))
    }

    @Test
    fun httpsServers_keepsHttpsServersAndFallsBackToHosts() {
        val servers = listOf(
            "http://level3.blizzard.com/?maxhosts=8",
            "https://level3.ssl.blizzard.com/?maxhosts=4&fallback=1",
            "https://us.cdn.blizzard.com/?maxhosts=4&fallback=1",
        )
        assertEquals(
            listOf("https://level3.ssl.blizzard.com", "https://us.cdn.blizzard.com"),
            WoWClientDownloader.httpsServers(servers, listOf("level3.blizzard.com")),
        )
        assertEquals(
            listOf("https://level3.ssl.blizzard.com", "https://us.cdn.blizzard.com"),
            WoWClientDownloader.httpsServers(emptyList(), emptyList()),
        )
    }

    @Test
    fun verifyConfigDigest_checksTheContentAgainstItsKey() {
        val data = "build-config-content".toByteArray()
        WoWClientDownloader.verifyConfigDigest("CE78972E1A942C496938C2700A19735D", data)
        assertThrows(java.io.IOException::class.java) {
            WoWClientDownloader.verifyConfigDigest("0".repeat(32), data)
        }
    }

    @Test
    fun installedProducts_listsEveryProductInTheFile() {
        val buildInfo = buildInfo(tempFolder.newFolder("products"), BETA_ROWS)
        assertEquals(setOf("wow_classic_era", "wow_classic_beta"), WoWClientDownloader.installedProducts(buildInfo))
        assertEquals(emptySet<String>(), WoWClientDownloader.installedProducts(File(tempFolder.root, "missing")))
    }

    @Test
    fun rollbackTarget_reinstallsTheKnownBuildWithTheInstallsCdnSettings() {
        val buildInfo = buildInfo(tempFolder.newFolder("rollback"), """
            cn|1|0acab1e6aa41b46165d2ca66853b417b|36baf7539c6f6c557bfe541f165a77b0|||tpr/wow|blzdist-wow.necdn.leihuo.netease.com|http://blzdist-wow.necdn.leihuo.netease.com/?maxhosts=6|Windows arm64 CN? enUS speech?|1.60.1.71037|wowf
        """.trimIndent() + "\n")

        val target = WoWClientDownloader.rollbackTarget(buildInfo, "1.60.1.70959")
        assertNotNull(target)
        assertEquals("1.60.1.70959", target?.remoteVersion)
        assertEquals("ad887adcf63b8746155dd40e1930b80f", target?.remoteBuildConfig)
        assertEquals("96bea67d7d87c3dacb917be74097eaa6", target?.remoteCdnConfig)
        assertEquals(listOf("blzdist-wow.necdn.leihuo.netease.com"), target?.remoteCdnHosts)
        assertEquals("tpr/wow", target?.remoteCdnPath)
        assertFalse(target!!.isOutdated)
        assertEquals("1.60.1.71037", target.localVersion)
    }

    @Test
    fun knownBuilds_areListedNewestFirstWithTheirKeys() {
        val builds = WoWClientDownloader.KNOWN_BUILDS
        assertTrue(builds.size >= 2)
        val numbers = builds.map { it.version.substringAfterLast('.').toInt() }
        assertEquals(numbers.sortedDescending(), numbers)
        builds.forEach {
            assertEquals(32, it.buildConfig.length)
            assertEquals(32, it.cdnConfig.length)
            assertTrue(it.version.startsWith("1.60.1."))
        }
    }

    @Test
    fun rollbackTarget_refusesUnknownBuildsAndTheInstalledOne() {
        val buildInfo = buildInfo(tempFolder.newFolder("refused"), """
            cn|1|0acab1e6aa41b46165d2ca66853b417b|36baf7539c6f6c557bfe541f165a77b0|||tpr/wow|blzdist-wow.necdn.leihuo.netease.com||?|1.60.1.70959|wowf
        """.trimIndent() + "\n")
        assertNull(WoWClientDownloader.rollbackTarget(buildInfo, "1.60.1.71037"))
        assertNull(WoWClientDownloader.rollbackTarget(buildInfo, "1.60.1.70959"))
        assertNull(WoWClientDownloader.rollbackTarget(File(tempFolder.root, "missing"), "1.60.1.70959"))
    }

    private companion object {
        val HEADER =
            "Branch!STRING:0|Active!DEC:1|Build Key!HEX:16|CDN Key!HEX:16|Install Key!HEX:16|IM Size!DEC:4|" +
                "CDN Path!STRING:0|CDN Hosts!STRING:0|CDN Servers!STRING:0|Tags!STRING:0|Arm64!DEC:1|" +
                "Version!STRING:0|Product!STRING:0\n"

        val BETA_ROWS =
            "eu|1|77777777777777777777777777777777|88888888888888888888888888888888|||tpr/wow|level3.blizzard.com|http://level3.blizzard.com/?maxhosts=8|OSX x86_64 EU? enUS speech?|1.15.9.70003|wow_classic_era\n" +
                "eu|1|99999999999999999999999999999999|88888888888888888888888888888888|||tpr/wow|level3.blizzard.com|http://level3.blizzard.com/?maxhosts=8|OSX x86_64 EU? enUS speech?|1.60.1.70205|wow_classic_beta\n"

        val TARGET = WoWClientDownloader.VersionCheckResult(
            localVersion = "",
            remoteVersion = "1.60.1.70658",
            isOutdated = true,
            remoteBuildConfig = "165410aca770316ea0f88100bb4830c2",
            remoteCdnConfig = "f0fcf03baf658e38f2f6c96a77798a2c",
            remoteCdnHosts = listOf("level3.blizzard.com", "us.cdn.blizzard.com"),
            remoteCdnPath = "tpr/wow",
            remoteCdnServers = listOf("http://level3.blizzard.com/?maxhosts=8", "https://us.cdn.blizzard.com/?maxhosts=4&fallback=1"),
        )
    }
}
