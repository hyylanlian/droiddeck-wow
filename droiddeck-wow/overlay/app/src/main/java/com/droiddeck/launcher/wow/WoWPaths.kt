package com.droiddeck.launcher.wow

import java.io.File

/** Layout shared by the installer, the launcher and the Wine helper. */
object WoWPaths {
    /** Folder the store owns inside the chosen storage root. No spaces: the helper passes paths to Wine. */
    const val ROOT_NAME = "WoWForever"

    /** Blizzard's product flavor folder that holds the client binary and WTF. */
    const val FLAVOR = "_forever_"

    const val EXE = "Wow-ARM64.exe"

    /** The launch executable DroidDeck is pinned to; it prepares the session, then starts [EXE]. */
    const val HELPER = "wow-session-bridge.exe"

    /**
     * The helper as packaged: DroidDeck's release policy rejects any Windows executable in APK assets
     * (they ship inside add-on packs), so the PE is stored gzipped. The name must not end in `.gz`:
     * aapt2 decompresses such assets and strips the suffix, putting the bare PE back into the APK.
     */
    const val HELPER_PACKED = "wow-session-bridge.bin"

    /** The pure-ARM64 DXVK the app unpacks next to the helper; the helper installs it into the prefix. */
    const val DXVK_DIR = "wow-dxvk"
    const val DXVK_DXGI = "dxgi.bin"
    const val DXVK_D3D11 = "d3d11.bin"

    const val LOGIN = "wow-login.txt"
    const val IDENTITY = "wow-identity.txt"
    const val LOG = "wow-bridge.log"
    const val BUILD_INFO = ".build.info"

    fun flavorDir(root: File): File = File(root, FLAVOR)

    fun clientExe(root: File): File = File(flavorDir(root), EXE)

    fun wtfDir(root: File): File = File(flavorDir(root), "WTF")

    fun configWtf(root: File): File = File(wtfDir(root), "Config.wtf")

    fun addonsDir(root: File): File = File(flavorDir(root), "Interface/AddOns")
}
