package com.droiddeck.launcher.wow

import java.io.File
import java.util.PropertyResourceBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WoWIdentityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun generate_makesAPlausibleWindowsIdentity() {
        val identity = WoWIdentity.generate(java.util.Random(1))
        assertTrue(identity.computerName, Regex("DESKTOP-[A-Z0-9]{7}").matches(identity.computerName))
        assertTrue(identity.machineGuid, Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}").matches(identity.machineGuid))
        assertEquals(4, java.util.UUID.fromString(identity.machineGuid).version())
        assertEquals(2, java.util.UUID.fromString(identity.machineGuid).variant())
        assertTrue(Regex("[0-9a-f]{8}").matches(identity.volumeSerial))
        assertNotEquals(identity, WoWIdentity.generate(java.util.Random(2)))
    }

    @Test
    fun writeFile_writesTheKeysTheHelperReads() {
        val folder = tempFolder.newFolder("game")
        val identity = WoWIdentity.generate(java.util.Random(7))

        WoWIdentity.writeFile(folder, identity)

        val text = File(folder, WoWPaths.IDENTITY).readText(Charsets.US_ASCII)
        val values = text.lines().filter { it.isNotBlank() }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals(identity.machineGuid, values["machineGuid"])
        assertEquals(identity.computerName, values["computerName"])
        assertEquals(identity.installDate.toString(), values["installDate"])
        assertEquals(identity.volumeSerial, values["volumeSerial"])
    }

    @Test
    fun writtenFileIsPlainAsciiProperties() {
        val folder = tempFolder.newFolder("props")
        WoWIdentity.writeFile(folder, WoWIdentity.generate(java.util.Random(3)))
        File(folder, WoWPaths.IDENTITY).inputStream().use { input ->
            assertTrue(PropertyResourceBundle(input).containsKey("computerName"))
        }
    }
}
