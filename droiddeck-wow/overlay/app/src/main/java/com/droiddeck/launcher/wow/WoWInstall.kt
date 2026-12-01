package com.droiddeck.launcher.wow

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.frontend.AddedExes
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import java.io.File

/**
 * Install/update/uninstall of the native ARM64 client inside a DroidDeck store folder
 * (`<storage root>/WoWForever/<folder>`), and the [DownloadQueue] job that runs it.
 */
object WoWInstall {
    private const val TAG = "WoWInstall"

    /** Created and deleted in a picked folder to prove the app may write there (browser sign-in, helper, config). */
    private const val WRITE_PROBE = ".droiddeck-write-probe"

    /**
     * The folder installs, updates and rollbacks write to: the adopted folder when one is registered (so an update
     * lands in the player's own client), else the store folder inside [root].
     */
    fun folder(context: Context, root: File): File =
        WoWPrefs.adoptedFolder(context.applicationContext)?.let(::File) ?: StoreInstallRoot.folderFor(
            context.applicationContext, Store.WOWINFINITE, WoWInfiniteBackend.ID, WoWInfiniteBackend.TITLE, root,
        )

    /** Removes what the store itself does not know about; [StoreInstalls.uninstall] deletes the folder tree. */
    fun uninstall(context: Context, folder: File) {
        val app = context.applicationContext
        WoWAuth.cancel()
        runCatching { File(folder, WoWPaths.LOGIN).delete() }
        runCatching { SessionPrefs.setAddedGameExe(app, folder.path, "") }
        runCatching { AddedExes.drop(app, folder.path) }
        if (WoWPrefs.adoptedFolder(app) == folder.path) {
            // The player's own folder: dropping the registration must never delete the client or the WTF data.
            WoWPrefs.setAdoptedFolder(app, null)
            runCatching { SessionPrefs.setAddedGameRemoved(app, folder.path, true) }
            runCatching { AddedGames.remove(app, folder) }
            runCatching { StoreInstalls.register(app) }
            StoresState.post { StoresState.notifyLibraryChanged(app) }
            return
        }
        runCatching { StoreInstallRoot.scratchDir(app, Store.WOWINFINITE, WoWInfiniteBackend.ID).deleteRecursively() }
    }

    /**
     * Pins the launch executable to the session helper. Going through `AddedGames.addExe` would also publish a
     * Steam shortcut that starts `Wow-ARM64.exe` directly, without the browser sign-in.
     */
    fun pinHelper(context: Context, folder: File) {
        val app = context.applicationContext
        val helper = File(folder, WoWPaths.HELPER)
        SessionPrefs.setAddedGameExe(app, folder.path, helper.path)
        AddedExes.put(app, AddedExes.Entry(folder.path, helper.path))
    }

    /** The installed game folder, if the install is complete: the adopted folder first, then the store roots. */
    fun installedFolder(context: Context): File? {
        val app = context.applicationContext
        WoWPrefs.adoptedFolder(app)?.let(::File)?.takeIf { looksLikeClient(it) }?.let { return it }
        return StoreInstallRoot.gameFolders(app).firstOrNull { folder ->
            StoreGameSidecar.read(folder)?.let { it.store == Store.WOWINFINITE && it.isInstalled } == true &&
                File(folder, WoWPaths.HELPER).isFile
        }
    }

    /** True when the picked folder holds a complete client (`.build.info`, `Data/`, the ARM64 exe). */
    fun looksLikeClient(folder: File): Boolean =
        File(folder, WoWPaths.BUILD_INFO).isFile && File(folder, "Data").isDirectory &&
            File(folder, "${WoWPaths.FLAVOR}/${WoWPaths.EXE}").isFile

    /** True when the app may create files in [folder]: the browser sign-in file, the helper and Config.wtf need it. */
    fun writable(folder: File): Boolean {
        val probe = File(folder, WRITE_PROBE)
        return runCatching {
            probe.delete()
            probe.createNewFile() && probe.delete()
        }.getOrDefault(false)
    }

    /**
     * Registers a folder the player already had (phone storage, SD card, an older install): same sidecar, helper
     * pin, Wine mapping and environment as a fresh install. Throws [IllegalArgumentException] with a message the
     * page shows verbatim when the folder cannot be used.
     */
    fun adoptExisting(context: Context, folder: File): StoreGameSidecar {
        val app = context.applicationContext
        require(looksLikeClient(folder)) { "所选目录缺少 .build.info、Data/ 或 ${WoWPaths.FLAVOR}/${WoWPaths.EXE}" }
        require(writable(folder)) { "目录不可写：${folder.path}" }
        // Outside the store roots the folder needs its own Wine bind; DroidDeck maps phone storage already.
        if (AddedGames.guestPath(app, folder) == null) AddedGames.bindFolder(app, folder)
        require(AddedGames.guestPath(app, folder) != null) { "该目录无法映射到 Wine，请选择内部存储或 SD 卡目录" }
        SessionPrefs.setAddedGameRemoved(app, folder.path, false)
        WoWLaunch.ensureConfig(app, folder)
        WoWIdentity.writeFile(folder, app)
        WoWLaunch.installHelper(app, folder)
        pinHelper(app, folder)
        val sidecar = StoreGameSidecar(
            store = Store.WOWINFINITE,
            id = WoWInfiniteBackend.ID,
            title = WoWInfiniteBackend.TITLE,
            exe = WoWPaths.HELPER,
            workdir = "",
            installVersion = WoWClientDownloader.installedVersion(folder).orEmpty(),
            installedAt = System.currentTimeMillis(),
        )
        sidecar.write(folder)
        WoWPrefs.setAdoptedFolder(app, folder.path)
        // Not StoreInstalls.complete: that one assumes a folder inside a store root and copies store art into it.
        // configureGame rescans, so the folder is listed before it writes DROIDDECK_NO_STEAM and the Bionic pick.
        StoreInstalls.register(app)
        WoWLaunch.configureGame(app, folder)
        StoresState.post { StoresState.notifyLibraryChanged(app) }
        return sidecar
    }

    fun entry(context: Context, folder: File): DownloadEntry = DownloadEntry(
        store = Store.WOWINFINITE,
        id = WoWInfiniteBackend.ID,
        name = WoWInfiniteBackend.TITLE,
        location = StoreInstallRoot.labelFor(context, folder),
    )

    /** The queue job: install on a fresh folder, update an installed one; cancelling a fresh install removes it. */
    class Job(
        context: Context,
        private val root: File,
        update: Boolean,
        private val rollbackTo: String? = null,
    ) : DownloadQueue.DownloadJob {
        private val app = context.applicationContext
        private val update = update || rollbackTo != null
        @Volatile
        private var cancelled = false

        override fun run(handle: DownloadQueue.JobHandle): String? {
            val folder = folder(app, root)
            handle.stage(DownloadStage.MANIFEST, if (update) "检查客户端更新…" else "准备安装客户端…")
            val before = StoreGameSidecar.read(folder)
            if (update && before?.isInstalled == true) {
                StoreInstalls.markUpdating(folder)
            } else {
                StoreInstalls.begin(folder, Store.WOWINFINITE, WoWInfiniteBackend.ID, WoWInfiniteBackend.TITLE, null, null)
            }
            try {
                val region = WoWPrefs.region(app)
                val onStage: (String) -> Unit = { message ->
                    if (cancelled || handle.isCancelled) throw InterruptedException("已取消")
                    handle.stage(DownloadStage.DOWNLOAD, message)
                }
                val onBytes: (Long, Long) -> Unit = { done, total ->
                    if (!cancelled && !handle.isCancelled) handle.progress(done, total)
                }
                if (rollbackTo != null) {
                    WoWClientDownloader.installKnownBuild(folder, rollbackTo, onStage, onBytes)
                } else if (update) {
                    WoWClientDownloader.update(folder, region.patchRegion, onStage, onBytes)
                } else {
                    WoWClientDownloader.install(folder, region.patchRegion, onStage, onBytes)
                }
                if (cancelled || handle.isCancelled) throw InterruptedException("已取消")
                handle.stage(DownloadStage.INSTALL, "配置游戏与登录…")
                WoWLaunch.ensureConfig(app, folder)
                WoWIdentity.writeFile(folder, app)
                WoWLaunch.installHelper(app, folder)
                pinHelper(app, folder)
                val version = WoWClientDownloader.installedVersion(folder).orEmpty()
                val sidecar = StoreGameSidecar(
                    store = Store.WOWINFINITE,
                    id = WoWInfiniteBackend.ID,
                    title = WoWInfiniteBackend.TITLE,
                    exe = WoWPaths.HELPER,
                    workdir = "",
                    installVersion = version,
                    installedAt = System.currentTimeMillis(),
                )
                handle.log("${WoWInfiniteBackend.TITLE}: 版本 $version → ${folder.path}")
                StoreInstalls.complete(app, folder, sidecar)
                WoWLaunch.configureGame(app, folder)
                handle.stage(DownloadStage.DONE, "安装完成")
                return folder.path
            } catch (error: Exception) {
                if (update && before?.isInstalled == true) runCatching { before.write(folder) }
                Log.w(TAG, "install failed: ${error.message}")
                throw error
            }
        }

        override fun cancel(deleteFiles: Boolean) {
            cancelled = true
            if (!deleteFiles || update) return
            val folder = folder(app, root)
            // The adopted folder is the player's own copy: cancelling an install must never delete it.
            if (WoWPrefs.adoptedFolder(app) == folder.path) return
            StoreInstalls.discard(app, folder, listOf(StoreInstallRoot.scratchDir(app, Store.WOWINFINITE, WoWInfiniteBackend.ID)))
        }
    }

    /** Fires the store's Play path: [com.droiddeck.launcher.stores.StoreLaunch] prepares the session first. */
    fun playableGame(context: Context, folder: File): Library.SteamGame? =
        AddedGames.single(context.applicationContext, folder.path)
            ?.let { Library.addedGame(context.applicationContext, it) }
}
