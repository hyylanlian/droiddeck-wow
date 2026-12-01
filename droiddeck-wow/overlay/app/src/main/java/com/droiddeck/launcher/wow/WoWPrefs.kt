package com.droiddeck.launcher.wow

import android.content.Context
import java.util.Locale

/**
 * The store's own settings. Only plain choices live here: tokens are never written to preferences, game files
 * or arguments, and `wow-login.txt`/`wow-identity.txt` are per-launch files in the game folder.
 */
object WoWPrefs {
    const val FILE = "wow_forever"

    const val REGION = "region"
    const val RESOLUTION = "resolution"
    const val BROWSER_LOGIN = "browser_login"
    const val PERF_MODE = "perf_mode"
    const val INSTALL_ROOT = "install_root"
    const val ADOPTED_FOLDER = "adopted_folder"
    const val BIONIC = "bionic"

    fun region(context: Context): WoWRegion =
        WoWRegion.of(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(REGION, null))
            ?: WoWRegion.deviceDefault()

    fun setRegion(context: Context, region: WoWRegion) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(REGION, region.patchRegion).apply()
    }

    fun resolution(context: Context): WoWResolution =
        WoWResolution.of(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(RESOLUTION, null))
            ?: WoWResolution.P1080

    fun setResolution(context: Context, resolution: WoWResolution) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(RESOLUTION, resolution.size).apply()
    }

    fun browserLogin(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(BROWSER_LOGIN, true)

    fun setBrowserLogin(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(BROWSER_LOGIN, enabled).apply()
    }

    fun perfMode(context: Context): WoWPerfMode =
        if (context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(PERF_MODE, null) == WoWPerfMode.MAX.id) {
            WoWPerfMode.MAX
        } else {
            WoWPerfMode.STANDARD
        }

    fun setPerfMode(context: Context, mode: WoWPerfMode) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(PERF_MODE, mode.id).apply()
    }

    /** The host storage root last used for an install; null until one was picked. */
    fun installRoot(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(INSTALL_ROOT, null)

    fun setInstallRoot(context: Context, path: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(INSTALL_ROOT, path).apply()
    }

    /**
     * The folder the player pointed the store at, possibly outside the store roots (phone storage, SD card);
     * null means the game lives wherever [com.droiddeck.launcher.stores.StoreInstallRoot] put it.
     */
    fun adoptedFolder(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(ADOPTED_FOLDER, null)

    fun setAdoptedFolder(context: Context, path: String?) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .apply { if (path == null) remove(ADOPTED_FOLDER) else putString(ADOPTED_FOLDER, path) }.apply()
    }

    /** Prefer an installed `DroidDeck-Bionic` Proton: the client is an ARM64 Windows build, so no proot is needed. */
    fun bionic(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(BIONIC, true)

    fun setBionic(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(BIONIC, enabled).apply()
    }
}

enum class WoWPerfMode(val id: String, val label: String) {
    STANDARD("standard", "标准"),
    MAX("max", "散热优先");

    companion object {
        fun of(id: String?): WoWPerfMode = entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

/** Region as the patch server, the portal cvar and the game's language data know it. */
enum class WoWRegion(val patchRegion: String, val portal: String, val label: String) {
    US("us", "US", "美服"),
    EU("eu", "EU", "欧服"),
    KR("kr", "KR", "韩服"),
    TW("tw", "TW", "台服"),
    CN("cn", "CN", "国服");

    val china get() = this == CN

    companion object {
        private val EU_COUNTRIES = setOf(
            "AT", "BE", "BG", "CH", "CY", "CZ", "DE", "DK", "EE", "ES", "FI", "FR", "GB", "GR", "HR", "HU", "IE", "IS", "IT",
            "LT", "LU", "LV", "MT", "NL", "NO", "PL", "PT", "RO", "RU", "SE", "SI", "SK", "UA", "TR",
        )

        fun of(value: String?): WoWRegion? = value?.let { raw ->
            entries.firstOrNull { it.patchRegion.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
        }

        /** The build the install already points at, else the device's country. */
        fun deviceDefault(): WoWRegion = when (Locale.getDefault().country.uppercase(Locale.ROOT)) {
            "KR" -> KR
            "TW", "HK", "MO" -> TW
            "CN" -> CN
            in EU_COUNTRIES -> EU
            else -> US
        }
    }
}

/** 16:9 render sizes written to both resolution cvars; the container is sized to match. */
enum class WoWResolution(val size: String, val label: String, val experimental: Boolean) {
    P720("1280x720", "720p", false),
    P900("1600x900", "900p", false),
    P1080("1920x1080", "1080p", false),
    P1440("2560x1440", "1440p", true);

    companion object {
        fun of(size: String?): WoWResolution? = entries.firstOrNull { it.size == size }
    }
}
