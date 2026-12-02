package com.droiddeck.launcher.wow

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.core.GameResolution
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.GameEnvironmentStore
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * The launch hook: DroidDeck calls [prepare] before starting a store game, so the WTF profile, Config.wtf, the
 * machine identity, the Wine helper and the optional browser-sign-in session are all in place before Proton
 * starts. Everything here runs on one background thread: the game folder can live on an SD card.
 */
object WoWLaunch {
    private const val TAG = "WoWLaunch"

    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "wow-launch-prep") }
    private val main = Handler(Looper.getMainLooper())

    /** True for the store game and for a folder that holds the ARM64 client. */
    fun handles(game: Library.SteamGame): Boolean =
        game.source == com.droiddeck.launcher.stores.Store.WOWINFINITE.id ||
            game.gameFiles?.let { File(it, "${WoWPaths.FLAVOR}/${WoWPaths.EXE}").isFile } == true

    fun prepare(context: Context, game: Library.SteamGame, onReady: () -> Unit) {
        val app = context.applicationContext
        executor.execute {
            try {
                prepareNow(app, game)
            } catch (error: Exception) {
                // The launch must never stay in "preparing": DroidDeck starts the game and reports its own error.
                Log.w(TAG, "launch preparation failed", error)
            } finally {
                main.post(onReady)
            }
        }
    }

    private fun prepareNow(app: Context, game: Library.SteamGame) {
        val folder = game.gameFiles ?: return
        val addonsDir = WoWPaths.addonsDir(folder)
        WoWProfileStore.recover(folder)
        WoWProfileStore.repairBlizzardAddons(addonsDir)
        ensureConfig(app, folder)
        WoWProfileStore.applyLaunchPolicy(folder)
        WoWIdentity.writeFile(folder, app)
        installHelper(app, folder)
        WoWInstall.pinHelper(app, folder)
        configureGame(app, folder)
        // Even an empty login.txt selects the password path instead of the launcher session.
        File(folder, "${WoWPaths.FLAVOR}/login.txt").delete()
        WoWAuth.begin(app, folder)
    }

    /** Config.wtf for the chosen region/resolution, plus the Blizzard add-ons a profile must never disable. */
    fun ensureConfig(context: Context, folder: File) {
        WoWConfig.ensureGameConfig(folder, WoWPrefs.region(context), WoWPrefs.resolution(context))
        WoWProfileStore.repairBlizzardAddons(WoWPaths.addonsDir(folder))
    }

    /**
     * Writes the per-game environment: DroidDeck's default Wine/environment for this client, the machine's
     * computer name for the DNS shim, the optional DXVK profile and the render resolution. A value the player
     * overrode in the game's settings is left alone.
     *
     * Returns true when the game is registered and `DROIDDECK_NO_STEAM` was written: without it DroidDeck starts
     * the client through its Steam path, which asserts inside `steam.exe`.
     */
    fun configureGame(context: Context, folder: File): Boolean {
        val app = context.applicationContext
        val game = AddedGames.single(app, folder.path) ?: run {
            // A folder adopted from outside the store roots is only listed after a scan.
            AddedGames.scan(app)
            AddedGames.single(app, folder.path)
        }
        if (game == null) {
            Log.w(TAG, "added game not registered: ${folder.path}; DROIDDECK_NO_STEAM not applied")
            return false
        }
        val scope = java.lang.Long.toUnsignedString(game.appId)
        GameEnvironmentStore.setGameNoSteam(app, scope, true)
        val identity = WoWIdentity.load(app)
        mapOf(
            "PROTON_NO_NTSYNC" to "1",
            "WINEESYNC" to "0",
            "MESA_VK_WSI_PRESENT_MODE" to "mailbox",
            "PULSE_LATENCY_MSEC" to "144",
            "WINEDEBUG" to "-all,+debugstr",
            WoWIdentity.HOSTNAME_ENV to identity.computerName,
        ).forEach { (name, value) -> GameEnvironmentStore.setDefault(app, scope, name, value) }
        applyDxvkProfile(app, scope, WoWPrefs.perfMode(app) == WoWPerfMode.MAX)
        val (width, height) = WoWPrefs.resolution(app).size.split("x").map { it.toInt() }
        GameEnvironmentStore.setGameResolution(app, scope, GameResolution.Fixed(width, height))
        ensureBionic(app, folder)
        return true
    }

    /** Re-applies `DROIDDECK_NO_STEAM` right before Play, so a folder DroidDeck listed later still bypasses Steam. */
    fun applyNoSteam(context: Context, folder: File): Boolean = configureGame(context, folder)

    /**
     * Picks an installed `DroidDeck-Bionic` Proton for this game and turns DroidDeck's "Run without proot" on:
     * the client is ARM64 Windows, so the Bionic runtime needs no proot. Without one installed the pick is left
     * to DroidDeck and only a log line records it.
     */
    fun ensureBionic(context: Context, folder: File, enabled: Boolean = WoWPrefs.bionic(context)) {
        val app = context.applicationContext
        if (!enabled) return
        SessionPrefs.setNativeUserland(app, true)
        val game = AddedGames.single(app, folder.path) ?: return
        val scope = java.lang.Long.toUnsignedString(game.appId)
        val bionic = ComponentsManager.protons(app)
            .filter { ComponentsManager.bionicTool(it.dir.name) }
            .maxByOrNull { it.dir.name }
            ?: run {
                Log.i(TAG, "no DroidDeck-Bionic installed; Proton pick left to DroidDeck")
                return
            }
        ProtonDefault.requestGame(app, scope, bionic)
    }

    /**
     * Max mode caches dynamic resources and shortens the frame queue; the standard profile removes exactly that
     * value, and anything the player set themselves is kept.
     */
    private fun applyDxvkProfile(context: Context, scope: String, cooling: Boolean) {
        val current = GameEnvironmentStore.read(context)
        val existing = current.entries(scope)["DXVK_CONFIG"]
        val ours = "dxvk.cachedDynamicResources=c,dxvk.maxFrameLatency=1"
        val wanted = if (cooling) ours else null
        if (existing == wanted) return
        if (cooling && existing != null) return
        if (!cooling && existing != ours) return
        GameEnvironmentStore.save(context, GameEnvironment.withScopeValue(current, scope, "DXVK_CONFIG", wanted))
    }

    /** Copies the bundled helper next to the client; the game folder is what the helper scans at start. */
    fun installHelper(context: Context, folder: File) {
        installDxvk(context, folder)
        val target = File(folder, WoWPaths.HELPER)
        val assetHash = digest(gzipAsset(context))
        if (target.isFile && digest(target.inputStream()) == assetHash) return
        val temp = File(folder, "${WoWPaths.HELPER}.tmp")
        gzipAsset(context).use { input -> temp.outputStream().use { input.copyTo(it) } }
        temp.setReadable(false, false)
        temp.setWritable(false, false)
        temp.setExecutable(false, false)
        temp.setReadable(true, false)
        temp.setWritable(true, false)
        temp.setExecutable(true, false)
        if (!temp.renameTo(target)) {
            target.delete()
            check(temp.renameTo(target)) { "无法写入 ${target.path}" }
        }
        Log.i(TAG, "installed ${WoWPaths.HELPER} in ${folder.path}")
    }

    private fun gzipAsset(context: Context): java.io.InputStream =
        java.util.zip.GZIPInputStream(context.assets.open(WoWPaths.HELPER_PACKED))

    /**
     * Unpacks the bundled pure-ARM64 DXVK next to the helper. The Proton's own `aarch64-windows` DXVK is ARM64EC,
     * which a pure ARM64 client cannot load, so the helper installs these files into the prefix instead.
     */
    private fun installDxvk(context: Context, folder: File) {
        val dir = File(folder, WoWPaths.DXVK_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.w(TAG, "cannot create ${dir.path}")
            return
        }
        val files = listOf("dxgi.dll" to WoWPaths.DXVK_DXGI, "d3d11.dll" to WoWPaths.DXVK_D3D11)
        for ((name, asset) in files) {
            val packed = "wow-dxvk-arm64/$asset"
            val target = File(dir, name)
            val wanted = digest(gunzipAsset(context, packed))
            if (target.isFile && digest(target.inputStream()) == wanted) continue
            val temp = File(dir, "$name.tmp")
            gunzipAsset(context, packed).use { input -> temp.outputStream().use { input.copyTo(it) } }
            if (!temp.renameTo(target)) {
                target.delete()
                check(temp.renameTo(target)) { "无法写入 ${target.path}" }
            }
            Log.i(TAG, "installed $name in ${dir.path}")
        }
    }

    private fun gunzipAsset(context: Context, name: String): java.io.InputStream =
        java.util.zip.GZIPInputStream(context.assets.open(name))

    private fun digest(input: java.io.InputStream): String {
        val hash = MessageDigest.getInstance("SHA-256")
        input.use {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return hash.digest().joinToString("") { byte -> "%02x".format(byte) }
    }
}
