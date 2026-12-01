package com.droiddeck.launcher.wow

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Properties
import java.util.Random
import java.util.UUID

/**
 * The Windows identity this install shows Battle.net. The bundled Wine prefix has one fixed MachineGuid and
 * install date, so every player looked like the same PC and the computer name was the phone's IP address, which
 * changes with the network; Battle.net's fraud checks reject logins like that (BLZ51914400 / #57).
 *
 * Generated once per device and kept encrypted in app storage. A backup restored onto another phone gets a new
 * identity (the fingerprint covers ANDROID_ID, SoC, hardware and model).
 */
data class WowMachineIdentity(
    val machineGuid: String,
    val computerName: String,
    val installDate: Int,
    val volumeSerial: String,
)

object WoWIdentity {
    private const val TAG = "WoWIdentity"
    private const val FILE_NAME = "wow_identity.dat"
    private const val FORMAT_VERSION = "v2"
    private const val FINGERPRINT_KEY = "fingerprint"
    private const val NAME_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    /** The env var DroidDeck's DNS shim reads the computer name from, kept in step with the registry value. */
    const val HOSTNAME_ENV = "GAMENATIVE_HOSTNAME"

    // 2021-01-01 to 2025-06-01: a plausible Windows 10/11 install date.
    private const val INSTALL_DATE_FROM = 1_609_459_200
    private const val INSTALL_DATE_UNTIL = 1_748_736_000

    @Volatile
    private var cached: WowMachineIdentity? = null

    @Synchronized
    fun load(context: Context): WowMachineIdentity = cached ?: read(context).also { cached = it }

    /** Generates a fresh identity: Battle.net then sees this install as a new PC. */
    @Synchronized
    fun reset(context: Context): WowMachineIdentity {
        cached = null
        runCatching { File(context.filesDir, FILE_NAME).delete() }
        return load(context)
    }

    /** Writes `wow-identity.txt` for the Wine helper, which turns it into the prefix's registry values. */
    fun writeFile(folder: File, identity: WowMachineIdentity): File {
        val file = File(folder, WoWPaths.IDENTITY)
        val text = buildString {
            append("machineGuid=").append(identity.machineGuid).append('\n')
            append("computerName=").append(identity.computerName).append('\n')
            append("installDate=").append(identity.installDate).append('\n')
            append("volumeSerial=").append(identity.volumeSerial).append('\n')
        }
        file.writeText(text, Charsets.US_ASCII)
        return file
    }

    fun writeFile(folder: File, context: Context): File = writeFile(folder, load(context))

    private fun read(context: Context): WowMachineIdentity {
        val file = File(context.filesDir, FILE_NAME)
        decryptFrom(file)?.let { (identity, fingerprint) ->
            if (fingerprint == deviceFingerprint(context)) return identity
            Log.w(TAG, "identity belongs to another device; regenerating")
            file.delete()
        }
        val identity = generate(SecureRandom())
        saveEncrypted(context, file, identity)
        return identity
    }

    /** Stable across app updates (same signing key and device); different per device. */
    private fun deviceFingerprint(context: Context): String {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "none"
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL ?: "" else ""
        return sha256Hex("$FORMAT_VERSION|$androidId|$soc|${Build.HARDWARE}|${Build.MODEL}")
    }

    private fun saveEncrypted(context: Context, file: File, identity: WowMachineIdentity) {
        val properties = Properties()
        properties.setProperty("version", FORMAT_VERSION)
        properties.setProperty(FINGERPRINT_KEY, deviceFingerprint(context))
        properties.setProperty("machineGuid", identity.machineGuid)
        properties.setProperty("computerName", identity.computerName)
        properties.setProperty("installDate", identity.installDate.toString())
        properties.setProperty("volumeSerial", identity.volumeSerial)
        val plain = ByteArrayOutputStream().use { output ->
            properties.store(output, null)
            output.toByteArray()
        }
        try {
            file.writeText(Base64.encodeToString(WoWCrypto.seal(plain), Base64.NO_WRAP))
        } catch (e: Exception) {
            Log.e(TAG, "could not save the machine identity", e)
        } finally {
            plain.fill(0)
        }
    }

    private fun decryptFrom(file: File): Pair<WowMachineIdentity, String>? = runCatching {
        val sealed = Base64.decode(file.readText().trim(), Base64.NO_WRAP)
        val properties = Properties()
        ByteArrayInputStream(WoWCrypto.open(sealed)).use(properties::load)
        check(properties.getProperty("version") == FORMAT_VERSION)
        val identity = WowMachineIdentity(
            machineGuid = properties.getProperty("machineGuid")!!,
            computerName = properties.getProperty("computerName")!!,
            installDate = properties.getProperty("installDate")!!.toInt(),
            volumeSerial = properties.getProperty("volumeSerial")!!,
        )
        identity to (properties.getProperty(FINGERPRINT_KEY) ?: "")
    }.getOrNull()

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    internal fun generate(random: Random): WowMachineIdentity {
        // A random (version 4) UUID, like Windows generates.
        val machineGuid = UUID(
            random.nextLong() and 0xF000L.inv() or 0x4000L,
            random.nextLong() and 0x3FFF_FFFF_FFFF_FFFFL or Long.MIN_VALUE,
        )
        return WowMachineIdentity(
            machineGuid = machineGuid.toString(),
            computerName = "DESKTOP-" + (1..7).map { NAME_CHARS[random.nextInt(NAME_CHARS.length)] }.joinToString(""),
            installDate = INSTALL_DATE_FROM + random.nextInt(INSTALL_DATE_UNTIL - INSTALL_DATE_FROM),
            volumeSerial = "%08x".format(random.nextInt()),
        )
    }
}
