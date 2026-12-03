package com.droiddeck.launcher.wow

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The support bundle carries the logs the instructions ask for and never a credential file. */
class WoWDiagnosticsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `export contains the logs and omits credentials`() {
        val root = tempFolder.newFolder()
        File(root, WoWPaths.LOG).writeText("bridge\n")
        File(root, "Wow-ARM64_dxgi.log").writeText("dxgi\n")
        File(root, "wow-login.txt").writeText("secret\n")
        File(root, "wow-identity.txt").writeText("secret\n")
        val flavor = File(root, WoWPaths.FLAVOR).apply { mkdirs() }
        File(flavor, "wow-env.txt").writeText("DXVK_CONFIG=dxgi.maxFrameRate=60\n")
        File(flavor, "wow-d3dprobe.txt").writeText("rect=0,0,1584,720\n")
        File(flavor, "WTF").mkdirs()
        File(flavor, "WTF/Config.wtf").writeText("SET gxApi \"D3D11\"\n")
        File(flavor, "Logs").mkdirs()
        File(flavor, "Logs/gx.log").writeText("Monitor 0 Size(1584x720)\n")

        val zip = WoWDiagnostics.export(root)

        assertTrue(zip.name.matches(Regex("wow-diagnostics-\\d{8}-\\d{6}\\.zip")))
        ZipFile(zip).use { archive ->
            val names = archive.entries().toList().map { it.name }.toSet()
            assertEquals(
                setOf(
                    WoWPaths.LOG,
                    "Wow-ARM64_dxgi.log",
                    "${WoWPaths.FLAVOR}/wow-d3dprobe.txt",
                    "${WoWPaths.FLAVOR}/wow-env.txt",
                    "${WoWPaths.FLAVOR}/WTF/Config.wtf",
                    "${WoWPaths.FLAVOR}/Logs/gx.log",
                ),
                names,
            )
            assertFalse(names.any { it.contains("login") || it.contains("identity") })
            assertEquals(
                "Monitor 0 Size(1584x720)\n",
                archive.getInputStream(archive.getEntry("${WoWPaths.FLAVOR}/Logs/gx.log")).use { it.readBytes() }
                    .toString(Charsets.UTF_8),
            )
        }
    }

    @Test
    fun `gx log is cut to its last two mebibytes`() {
        val root = tempFolder.newFolder()
        val logs = File(root, "${WoWPaths.FLAVOR}/Logs").apply { mkdirs() }
        val tail = "TAIL"
        File(logs, "gx.log").writeBytes(ByteArray(3 * 1024 * 1024) { 'A'.code.toByte() } + tail.toByteArray())

        val zip = WoWDiagnostics.export(root)

        ZipFile(zip).use { archive ->
            val bytes = archive.getInputStream(archive.getEntry("${WoWPaths.FLAVOR}/Logs/gx.log")).use { it.readBytes() }
            assertEquals(2 * 1024 * 1024, bytes.size)
            assertEquals(tail, bytes.copyOfRange(bytes.size - tail.length, bytes.size).toString(Charsets.US_ASCII))
        }
    }
}
