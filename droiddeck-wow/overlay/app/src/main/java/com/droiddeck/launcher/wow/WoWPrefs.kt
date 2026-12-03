package com.droiddeck.launcher.wow

import android.content.Context
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.session.SessionDisplay
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The single `DXVK_CONFIG` value the store writes: the cooling profile first, then the frame-rate cap when one is
 * set. Null means the key is removed. No Android types here so the JVM unit tests can pin the exact string.
 */
internal fun dxvkConfig(cooling: Boolean, frameCap: Int): String? {
    val parts = mutableListOf<String>()
    if (cooling) {
        parts += "dxvk.cachedDynamicResources=c"
        parts += "dxvk.maxFrameLatency=1"
    }
    if (frameCap > 0) parts += "dxgi.maxFrameRate=$frameCap"
    return parts.takeIf { it.isNotEmpty() }?.joinToString(",")
}

/**
 * The largest `baseWidth`x`baseHeight` frame that fits the output's area at the output's aspect, both sides even:
 * 1280x720 on a 1584x720 window is 1424x648. Same fit as wow-forever's `fitScreenSize`.
 */
internal fun fitRenderSize(baseWidth: Int, baseHeight: Int, outputWidth: Int, outputHeight: Int): Pair<Int, Int> {
    if (outputWidth <= 0 || outputHeight <= 0) return baseWidth to baseHeight
    val aspect = maxOf(outputWidth, outputHeight).toDouble() / minOf(outputWidth, outputHeight)
    val height = sqrt(baseWidth.toDouble() * baseHeight / aspect)
    val width = height * aspect
    return ((width / 2).roundToInt() * 2) to ((height / 2).roundToInt() * 2)
}

/**
 * The store's own settings. Only plain choices live here: tokens are never written to preferences, game files
 * or arguments, and `wow-login.txt`/`wow-identity.txt` are per-launch files in the game folder.
 */
object WoWPrefs {
    const val FILE = "wow_forever"

    const val REGION = "region"
    const val RESOLUTION = "resolution"
    const val FRAME_CAP = "frame_cap"
    const val DXVK_OWN = "dxvk_own"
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

    /** Adreno 8xx gets the 720p area fit; older tiers keep a fixed size they can drive. */
    fun resolution(context: Context): WoWResolution =
        WoWResolution.of(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(RESOLUTION, null))
            ?: when (GpuInfo.detect().family) {
                GpuInfo.Family.A8XX -> WoWResolution.FIT_720
                GpuInfo.Family.A7XX_LOW -> WoWResolution.P900
                else -> WoWResolution.P1080
            }

    fun setResolution(context: Context, resolution: WoWResolution) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(RESOLUTION, resolution.size).apply()
    }

    /** The DXVK frame-rate cap the store writes; 0 means no cap. */
    fun frameCap(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(FRAME_CAP, 60)

    fun setFrameCap(context: Context, fps: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(FRAME_CAP, fps).apply()
    }

    /** The `DXVK_CONFIG` value this store last wrote, so a value the player edited is never overwritten. */
    fun dxvkOwn(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(DXVK_OWN, null)

    fun setDxvkOwn(context: Context, value: String?) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .apply { if (value == null) remove(DXVK_OWN) else putString(DXVK_OWN, value) }.apply()
    }

    /**
     * The gamescope output the run session will present the game at: the panel aspect at the session's resolution
     * (720p by default), exactly as `SessionActivity.outputSize` computes it. Neither the display's physical mode
     * (2x the output on this panel) nor `displayMetrics` (2954x1440 while the output is 1584x720) is that size.
     */
    fun sessionOutputSize(context: Context): Pair<Int, Int> {
        val panel = SessionDisplay.panelSize(context)
        val choice = SessionPrefs.resolutionChoice(context, SessionService.MODE_RUN, panel)
        return SessionDisplay.resolveChoice(panel, choice)
    }

    fun nativeResolution(context: Context): String {
        val (width, height) = sessionOutputSize(context)
        return "${maxOf(width, height)}x${minOf(width, height)}"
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

/** Render sizes written to both resolution cvars; the container is sized to match. */
enum class WoWResolution(val size: String, val label: String, val experimental: Boolean) {
    NATIVE("native", "原生", true),
    P720("1280x720", "720p", false),
    FIT_720("fit720", "720p 自适应", false),
    P900("1600x900", "900p", false),
    P1080("1920x1080", "1080p", false),
    P1440("2560x1440", "1440p", true);

    /** The `WxH` written to Config.wtf; "native" is the output itself and "fit720" 720p fitted to its area. */
    fun actualSize(context: Context): String {
        if (this == NATIVE) return WoWPrefs.nativeResolution(context)
        if (this == FIT_720) {
            val (outputWidth, outputHeight) = WoWPrefs.sessionOutputSize(context)
            val (width, height) = fitRenderSize(1280, 720, outputWidth, outputHeight)
            return "${width}x${height}"
        }
        return size
    }

    companion object {
        fun of(size: String?): WoWResolution? = entries.firstOrNull { it.size == size }
    }
}
