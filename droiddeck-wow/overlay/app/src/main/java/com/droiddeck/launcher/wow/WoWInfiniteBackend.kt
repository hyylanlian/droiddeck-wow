package com.droiddeck.launcher.wow

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreBackend
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreShelves
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadQueue
import java.io.File
import java.util.Locale
import org.json.JSONObject

/**
 * The 魔兽无限服 store: one entry that installs Blizzard's official Windows ARM64 client and starts it with
 * DroidDeck's own Proton/gamescope/DXVK runtime. There is no online catalog and no account to sign in to; the
 * store marker in [StoreAccounts] only tells DroidDeck the tab is usable.
 */
object WoWInfiniteBackend : StoreBackend {
    private const val TAG = "WoWStore"
    const val ID = "wow-forever"
    const val TITLE = "魔兽无限服"

    /** This build never follows the upstream self-updater; updates come from the integration package. */
    const val forkBuild = true

    override val store: Store = Store.WOWINFINITE

    private fun cover(context: Context) = "android.resource://${context.packageName}/drawable/wow_cover"

    private fun hero(context: Context) = "android.resource://${context.packageName}/drawable/wow_hero"

    private fun item(context: Context, installed: Boolean) = CatalogItem(
        store = store,
        id = ID,
        title = TITLE,
        imageUrl = cover(context),
        tallImageUrl = hero(context),
        description = "原生 ARM64 · DroidDeck Proton · 浏览器登录",
        owned = true,
        extra = mapOf("installed" to installed.toString()),
    )

    /** Marks the store as signed in so its tab opens; there is no account and no token involved. */
    fun ensureAccount(context: Context) {
        val app = context.applicationContext
        if (StoreAccounts.signedInAs(app, store) != null) return
        runCatching {
            StoreAccounts.write(app, store, JSONObject().put("access_token", "local").put("display_name", "本地"))
        }.onFailure { Log.w(TAG, "could not mark the store as local (${it.javaClass.simpleName})") }
    }

    override fun signIn(context: Context) = ensureAccount(context)

    override fun signOut(context: Context) {
        // A local store has nothing to sign out of; keeping the marker keeps the tab usable.
        ensureAccount(context)
        StoresState.logLine("$TITLE: 本地商店，无需登录")
    }

    override fun syncLibrary(context: Context, force: Boolean) {
        val app = context.applicationContext
        ensureAccount(app)
        val installed = WoWInstall.installedFolder(app) != null
        StoresState.post { StoresState.library[store] = if (installed) listOf(item(app, true)) else emptyList() }
    }

    override fun loadShelves(context: Context, force: Boolean) {
        val app = context.applicationContext
        ensureAccount(app)
        val installed = WoWInstall.installedFolder(app) != null
        StoresState.post { StoresState.shelves[store] = StoreShelves(trending = listOf(item(app, installed))) }
    }

    override fun search(context: Context, query: String): List<CatalogItem> {
        val text = query.trim().lowercase(Locale.ROOT)
        if (text.isEmpty()) return emptyList()
        if (!text.contains("魔兽") && !text.contains("wow") && !text.contains("无限")) return emptyList()
        return listOf(item(context.applicationContext, WoWInstall.installedFolder(context) != null))
    }

    override fun install(context: Context, item: CatalogItem, root: File) {
        val app = context.applicationContext
        val folder = WoWInstall.folder(app, root)
        val installed = StoreGameSidecar.read(folder)?.isInstalled == true
        DownloadQueue.enqueue(app, WoWInstall.entry(app, folder)) { WoWInstall.Job(app, root, update = installed) }
    }

    override fun uninstall(context: Context, game: InstalledStoreGame) {
        WoWInstall.uninstall(context.applicationContext, game.folder)
    }

    /** The installed folder as the store sees it (used by the page and by [syncLibrary]). */
    fun folder(context: Context): File? = WoWInstall.installedFolder(context)

    /** The one catalog entry, with the installed flag the page reads. */
    fun catalogItem(context: Context, installed: Boolean = WoWInstall.installedFolder(context) != null): CatalogItem =
        item(context.applicationContext, installed)

    /** Expose the install root list so the page's picker matches DroidDeck's own targets. */
    fun targets(context: Context) = StoreInstallRoot.targets(context)
}
