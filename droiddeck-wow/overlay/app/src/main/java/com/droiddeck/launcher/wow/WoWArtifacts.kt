package com.droiddeck.launcher.wow

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Adds the store's own logs to a captured session folder. A session zip otherwise only has what the launcher
 * wrote: `wow-bridge.log` records what the helper did, `wow-game.log` (plus DXVK's `d3d11.log`/`dxgi.log`)
 * carries what Wine and DXVK printed from inside the game, and `Config.wtf` shows the graphics cvars the client
 * actually ran with. Those three are where a failed D3D device explains itself.
 *
 * `wow-login.txt` is never copied: it holds the one-shot session request the helper reads.
 */
object WoWArtifacts {
    private const val TAG = "WoWArtifacts"
    private val FILES = listOf(
        WoWPaths.LOG,
        "wow-game.log",
        "d3d11.log",
        "dxgi.log",
        "vk.log",
        // The client's own graphics log names the API and the exact DLL that failed to load.
        "${WoWPaths.FLAVOR}/Logs/gx.log",
        "${WoWPaths.FLAVOR}/WTF/Config.wtf",
    )

    fun copyInto(context: Context, dir: File) {
        if (!dir.isDirectory) return
        val folder = runCatching { WoWInstall.installedFolder(context) }.getOrNull() ?: return
        for (name in FILES) {
            val source = File(folder, name)
            if (!source.isFile) continue
            val target = File(dir, "game-" + name.replace('/', '-'))
            runCatching { source.copyTo(target, overwrite = true) }
                .onFailure { Log.w(TAG, "could not copy $name (${it.javaClass.simpleName})") }
        }
    }
}
