package com.droiddeck.launcher.wow

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Runs under Robolectric: org.json is only implemented by the Android runtime, not by the mockable jar. */
@RunWith(RobolectricTestRunner::class)
class WoWProfileStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var gameRoot: File
    private lateinit var addonsDir: File

    private val live: File get() = WoWProfileStore.liveWtf(gameRoot)
    private val root: File get() = WoWProfileStore.root(gameRoot)
    private val journal: File get() = File(root, ".switch.json")

    @Before
    fun setUp() {
        gameRoot = tempFolder.newFolder("game")
        addonsDir = WoWPaths.addonsDir(gameRoot)
        toc("WeakAuras")
        toc("Details")
        File(live, "Account/acct/SavedVariables").mkdirs()
        File(live, "Account/acct/SavedVariables/WeakAuras.lua").writeText("console: original")
        File(live, "Config.wtf").writeText("SET gxApi \"D3D11\"\nSET synchronizeConfig 1\n")
    }

    private fun toc(name: String) {
        val dir = File(addonsDir, name).apply { mkdirs() }
        File(dir, "$name.toc").writeText("## Title: $name\n## Version: 1.0\n")
    }

    private fun liveLua(): String = File(live, "Account/acct/SavedVariables/WeakAuras.lua").readText()

    private fun setLiveLua(text: String) {
        File(live, "Account/acct/SavedVariables/WeakAuras.lua").writeText(text)
    }

    private fun snapshotLua(id: String): String =
        File(root, "$id/WTF/Account/acct/SavedVariables/WeakAuras.lua").readText()

    private fun configLines(): List<String> = File(live, "Config.wtf").readLines().filter { it.isNotBlank() }

    private fun writeProfile(id: String, name: String, enabled: List<String>) {
        val dir = File(root, id).apply { mkdirs() }
        val addons = JSONArray()
        enabled.forEach(addons::put)
        File(dir, "profile.json").writeText(
            JSONObject().put("version", 1).put("name", name).put("createdAt", 1L).put("updatedAt", 1L)
                .put("enabledAddons", addons).toString(),
        )
    }

    private fun writeMeta(activeId: String?) {
        root.mkdirs()
        File(root, "profiles.json").writeText(
            JSONObject().put("version", 1).put("activeId", activeId.orEmpty()).put("takeOverBlizzardSettings", true).toString(),
        )
    }

    private fun writeJournal(from: String?, to: String) {
        root.mkdirs()
        journal.writeText(JSONObject().put("version", 1).put("from", from ?: JSONObject.NULL).put("to", to).toString())
    }

    @Test
    fun createFirstProfileKeepsLiveWtfAndCapturesEnabledAddons() {
        val state = WoWProfileStore.create(gameRoot, "手柄")
        val profile = state.profiles.single()
        assertEquals(profile.id, state.activeId)
        assertEquals("手柄", profile.name)
        assertFalse(profile.hasSnapshot)
        assertEquals(listOf("Details", "WeakAuras"), profile.enabledAddons)
        assertTrue(live.isDirectory)
        assertEquals("console: original", liveLua())
    }

    @Test
    fun createSecondProfileSnapshotsActiveAndMarksNewActive() {
        val firstId = WoWProfileStore.create(gameRoot, "手柄").activeId!!
        val second = WoWProfileStore.create(gameRoot, "键盘")
        assertEquals(2, second.profiles.size)
        assertTrue(second.profiles.first { it.id == firstId }.hasSnapshot)
        assertEquals("console: original", snapshotLua(firstId))
        val created = second.profiles.first { it.id != firstId }
        assertFalse(created.hasSnapshot)
        assertEquals(created.id, second.activeId)
        assertEquals("console: original", liveLua())
    }

    @Test
    fun activateSwapsWtfAndAppliesAddonFlags() {
        val handheld = WoWProfileStore.create(gameRoot, "手柄").activeId!!
        val keyboard = WoWProfileStore.create(gameRoot, "键盘").activeId!!

        setLiveLua("console: keyboard")
        assertTrue(WoWProfileStore.setEnabled(addonsDir, listOf("Details"), false).isEmpty())

        val switched = WoWProfileStore.activate(gameRoot, handheld)
        assertEquals(handheld, switched.activeId)
        assertEquals("console: original", liveLua())
        assertTrue(File(addonsDir, "Details/Details.toc").isFile)
        assertFalse(File(addonsDir, "Details/Details.toc.disabled").exists())
        assertTrue(switched.profiles.first { it.id == keyboard }.hasSnapshot)
        assertEquals("console: keyboard", snapshotLua(keyboard))

        setLiveLua("console: handheld 2")
        val back = WoWProfileStore.activate(gameRoot, keyboard)
        assertEquals(keyboard, back.activeId)
        assertEquals("console: keyboard", liveLua())
        assertTrue(File(addonsDir, "Details/Details.toc.disabled").isFile)
        assertEquals("console: handheld 2", snapshotLua(handheld))
        assertFalse(journal.exists())
    }

    @Test
    fun recoverFinishesSwitchWhenLiveMissing() {
        writeProfile("aaaaaaaa", "from", listOf("WeakAuras"))
        writeProfile("bbbbbbbb", "to", listOf("Details"))
        File(root, "aaaaaaaa/WTF/Account/acct/SavedVariables").mkdirs()
        File(root, "aaaaaaaa/WTF/Account/acct/SavedVariables/WeakAuras.lua").writeText("console: from")
        File(root, "bbbbbbbb/WTF/Account/acct/SavedVariables").mkdirs()
        File(root, "bbbbbbbb/WTF/Account/acct/SavedVariables/WeakAuras.lua").writeText("console: to")
        writeMeta("aaaaaaaa")
        writeJournal("aaaaaaaa", "bbbbbbbb")
        live.deleteRecursively()

        val state = WoWProfileStore.load(gameRoot)
        assertEquals("bbbbbbbb", state.activeId)
        assertEquals("console: to", liveLua())
        assertFalse(journal.exists())
        assertTrue(File(addonsDir, "WeakAuras/WeakAuras.toc.disabled").isFile)
        assertTrue(File(addonsDir, "Details/Details.toc").isFile)
    }

    @Test
    fun recoverRedoesSwitchWhenTargetSnapshotStillPresent() {
        writeProfile("aaaaaaaa", "from", listOf("WeakAuras"))
        writeProfile("bbbbbbbb", "to", listOf("WeakAuras"))
        File(root, "bbbbbbbb/WTF/Account/acct/SavedVariables").mkdirs()
        File(root, "bbbbbbbb/WTF/Account/acct/SavedVariables/WeakAuras.lua").writeText("console: to")
        writeMeta("aaaaaaaa")
        writeJournal("aaaaaaaa", "bbbbbbbb")

        val state = WoWProfileStore.load(gameRoot)
        assertEquals("bbbbbbbb", state.activeId)
        assertEquals("console: to", liveLua())
        assertEquals("console: original", snapshotLua("aaaaaaaa"))
        assertFalse(journal.exists())
    }

    @Test
    fun deleteRejectsActiveAndRemovesInactive() {
        val handheld = WoWProfileStore.create(gameRoot, "手柄").activeId!!
        val keyboard = WoWProfileStore.create(gameRoot, "键盘").activeId!!
        try {
            WoWProfileStore.delete(gameRoot, keyboard)
            fail("The active profile must not be deletable")
        } catch (e: IllegalArgumentException) {
            assertEquals("当前使用的方案不能删除，请先切换到其他方案", e.message)
        }
        val after = WoWProfileStore.delete(gameRoot, handheld)
        assertEquals(1, after.profiles.size)
        assertEquals(keyboard, after.activeId)
        assertFalse(File(root, handheld).exists())
    }

    @Test
    fun duplicateNameRejected() {
        WoWProfileStore.create(gameRoot, "Handheld")
        try {
            WoWProfileStore.create(gameRoot, " handheld ")
            fail("Names must be unique regardless of case")
        } catch (e: IllegalArgumentException) {
            assertEquals("方案名称已存在", e.message)
        }
        try {
            WoWProfileStore.create(gameRoot, "   ")
            fail("Blank names are rejected")
        } catch (e: IllegalArgumentException) {
            assertEquals("方案名称不能为空", e.message)
        }
    }

    @Test
    fun journalRejectsPathTraversal() {
        writeProfile("bbbbbbbb", "to", listOf("WeakAuras"))
        File(root, "bbbbbbbb/WTF").mkdirs()
        val outside = File(gameRoot, "evil/WTF").apply { mkdirs() }
        File(outside, "sentinel.txt").writeText("keep")
        writeJournal("../evil", "bbbbbbbb")

        val state = WoWProfileStore.load(gameRoot)
        assertEquals("keep", File(outside, "sentinel.txt").readText())
        assertEquals("console: original", liveLua())
        assertFalse(journal.exists())
        assertNull(state.activeId)
    }

    @Test
    fun sanitizeDropsClientCachesButKeepsUserSettings() {
        WoWProfileStore.create(gameRoot, "手柄")
        val account = File(live, "Account/acct").apply { mkdirs() }
        val character = File(account, "95/莫格-莫格").apply { mkdirs() }
        File(character, "SavedVariables").mkdirs()
        File(live, "SavedVariables").mkdirs()

        File(account, "cache.md5").writeText("cache")
        File(account, "flagged-cache-account.txt").writeText("cache")
        File(account, "edit-mode-cache-account.old").writeText("cache")
        File(account, "config-cache.wtf").writeText("SET expandWarbandCharacterList 0\n")
        File(account, "bindings-cache.wtf").writeText("bind PAD1 JUMP\n")
        File(account, "SavedVariables/Blizzard_GamepadSmartNavigation.lua").writeText("state")
        File(account, "SavedVariables/Blizzard_SavedSets.lua").writeText("sets")
        File(character, "cache.md5").writeText("cache")
        File(character, "AddOns.txt").writeText("WeakAuras: enabled\n")
        File(character, "SavedVariables/Details.lua").writeText("addon")
        File(live, "SavedVariables/Blizzard_GlueSavedVariables.lua").writeText("glue")
        File(live, "SavedVariables/Blizzard_AddOnList.lua").writeText("glue")
        File(live, "SavedVariables/Blizzard_Console.lua").writeText("history")
        File(live, "GamePadConfig_Default.json").writeText("{}")
        File(live, "GamePadConfig_Addons.json").writeText("{}")
        File(live, "gamecontrollerdb.txt").writeText("mapping")

        val removed = WoWProfileStore.sanitizeLiveWtf(gameRoot)
        assertTrue(removed >= 8)
        assertFalse(File(account, "cache.md5").exists())
        assertFalse(File(account, "flagged-cache-account.txt").exists())
        assertFalse(File(account, "edit-mode-cache-account.old").exists())
        assertFalse(File(character, "cache.md5").exists())
        assertFalse(File(live, "SavedVariables/Blizzard_GlueSavedVariables.lua").exists())
        assertFalse(File(live, "SavedVariables/Blizzard_AddOnList.lua").exists())
        assertFalse(File(live, "GamePadConfig_Default.json").exists())
        assertFalse(File(live, "GamePadConfig_Addons.json").exists())
        assertFalse(File(account, "SavedVariables/Blizzard_GamepadSmartNavigation.lua").exists())
        assertTrue(File(account, "config-cache.wtf").exists())
        assertTrue(File(account, "bindings-cache.wtf").exists())
        assertTrue(File(account, "SavedVariables/WeakAuras.lua").exists())
        assertTrue(File(account, "SavedVariables/Blizzard_SavedSets.lua").exists())
        assertTrue(File(character, "AddOns.txt").exists())
        assertTrue(File(character, "SavedVariables/Details.lua").exists())
        assertTrue(File(live, "SavedVariables/Blizzard_Console.lua").exists())
        assertTrue(File(live, "gamecontrollerdb.txt").exists())
    }

    @Test
    fun applyLaunchPolicyWritesAndClearsSyncCvars() {
        WoWProfileStore.create(gameRoot, "手柄")

        WoWProfileStore.applyLaunchPolicy(gameRoot)
        assertEquals(
            listOf(
                "SET gxApi \"D3D11\"",
                "SET synchronizeConfig 0",
                "SET synchronizeBindings 0",
                "SET synchronizeMacros 0",
                "SET synchronizeChatFrames 0",
            ),
            configLines(),
        )

        val state = WoWProfileStore.setTakeOverBlizzardSettings(gameRoot, false)
        assertFalse(state.takeOverBlizzardSettings)
        assertEquals(listOf("SET gxApi \"D3D11\""), configLines())
    }

    @Test
    fun reapplyAddonSetFollowsTheActiveProfile() {
        val first = WoWProfileStore.create(gameRoot, "全部").activeId!!
        WoWProfileStore.create(gameRoot, "只留 WeakAuras")
        WoWProfileStore.activate(gameRoot, first)
        assertEquals(listOf("Details", "WeakAuras"), WoWProfileStore.enabledFolders(addonsDir))

        // An add-on manager installs a folder with its .toc enabled; the profile set must win again.
        toc("NewAddon")
        assertTrue(WoWProfileStore.reapplyAddonSet(gameRoot).isEmpty())
        assertTrue(File(addonsDir, "NewAddon/NewAddon.toc.disabled").isFile)
        assertTrue(File(addonsDir, "WeakAuras/WeakAuras.toc").isFile)
        assertTrue(File(addonsDir, "Details/Details.toc").isFile)
    }

    @Test
    fun repairBlizzardAddonsReenablesGlueAddonsOnly() {
        toc("Blizzard_Glue")
        File(addonsDir, "Blizzard_Glue/Blizzard_Glue.toc").renameTo(File(addonsDir, "Blizzard_Glue/Blizzard_Glue.toc.disabled"))
        File(addonsDir, "WeakAuras/WeakAuras.toc").renameTo(File(addonsDir, "WeakAuras/WeakAuras.toc.disabled"))

        WoWProfileStore.repairBlizzardAddons(addonsDir)

        assertTrue(File(addonsDir, "Blizzard_Glue/Blizzard_Glue.toc").isFile)
        assertTrue(File(addonsDir, "WeakAuras/WeakAuras.toc.disabled").isFile)
    }
}
