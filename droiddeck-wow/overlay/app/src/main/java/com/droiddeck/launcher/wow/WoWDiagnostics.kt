package com.droiddeck.launcher.wow

import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Support bundle built from what the helper, DXVK and the client write. Credential files (`wow-login.txt`,
 * `wow-identity.txt`, `_forever_/login.txt`) and the WTF tree are never read, and the entries are named like the
 * logs in the instructions, not with device paths. Missing files are skipped, so a fresh install still exports.
 */
object WoWDiagnostics {
    /** The client's gx.log grows without bound; only its tail explains the current run. */
    private const val GX_LOG_LIMIT = 2L * 1024 * 1024

    private val FILES = listOf(
        WoWPaths.LOG,
        // The helper writes these two into the flavor folder it runs the game from, not the game root.
        "${WoWPaths.FLAVOR}/wow-d3dprobe.txt",
        "${WoWPaths.FLAVOR}/wow-env.txt",
        "Wow-ARM64_dxgi.log",
        "Wow-ARM64_d3d11.log",
        // Same layout WoWPaths.configWtf uses; the client creates it on first save.
        "${WoWPaths.FLAVOR}/WTF/Config.wtf",
    )

    fun export(folder: File): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val target = File(folder, "wow-diagnostics-$stamp.zip")
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            FILES.forEach { relative -> addFile(zip, File(folder, relative), relative) }
            val gx = File(folder, "${WoWPaths.FLAVOR}/Logs/gx.log")
            if (gx.isFile) addTail(zip, gx, "${WoWPaths.FLAVOR}/Logs/gx.log", GX_LOG_LIMIT)
        }
        return target
    }

    private fun addFile(zip: ZipOutputStream, file: File, name: String) {
        if (!file.isFile) return
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    private fun addTail(zip: ZipOutputStream, file: File, name: String, limit: Long) {
        zip.putNextEntry(ZipEntry(name))
        FileInputStream(file).use { input ->
            input.channel.position(maxOf(0L, file.length() - limit))
            input.copyTo(zip)
        }
        zip.closeEntry()
    }
}
