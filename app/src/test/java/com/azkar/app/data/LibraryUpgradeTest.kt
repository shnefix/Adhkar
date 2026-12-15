package com.azkar.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The upgrade steps, and assets/library.json (what a new install gets). After adding a step, write that file again with
 *
 *     ./gradlew testDebugUnitTest --tests "*LibraryUpgradeTest" -PwriteLibrary
 */
class LibraryUpgradeTest {
    private val assets = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.exists() }
    private fun asset(name: String) = File(assets, name).readText(Charsets.UTF_8)
    private fun parse(name: String) = ImportJson.parse(asset(name)) as ImportJson.Parsed.Ok
    private val defaults by lazy { parse("default_folders.json") }

    private var nextId = 0
    private fun upgrade(state: LibraryState, from: Int, fresh: Boolean = false) =
        LibraryUpgrade(state, defaults, ::asset) { "id${nextId++}" }.run(from, fresh)

    /** Everything about a library except the ids azkar were given. */
    private fun describe(s: LibraryState) = listOf(
        s.folders, s.savedHomeOrder, s.hiddenFolders,
        s.zikrs.groupBy { it.folderId }.mapValues { (_, list) -> list.map { it.copy(id = "") to (it.id in s.hiddenZikrs) } }
    )

    @Test
    fun newInstallFileIsTheResultOfEveryStep() {
        val built = upgrade(LibraryState(), 0, fresh = true)
        if (System.getProperty("writeLibrary") != null) File(assets, "library.json").writeText(FirstLibrary.write(built), Charsets.UTF_8)
        val first = FirstLibrary.build(parse("library.json"), emptyList()) { "n${nextId++}" }
        val (want, got) = describe(built) to describe(first)
        want.indices.forEach { assertEquals(want[it], got[it]) }
        assertEquals(first.zikrs.size, first.zikrs.map { it.id }.toSet().size)
        assertTrue(first.folders.all { f -> f.parent == null || first.folders.any { it.id == f.parent } })
    }

    @Test
    fun upToDateLibraryIsLeftAlone() {
        val built = upgrade(LibraryState(), 0, fresh = true)
        assertEquals(built, upgrade(built, LibraryUpgrade.VERSION))
    }

    @Test
    fun upgradeKeepsWhatTheUserMade() {
        val mine = Folder("mine", "أذكاري", "⭐")
        val renamed = Folder(DefaultFolders.TASABIH, "اسم اخترته", parent = "mine")
        val reminder = Schedule("r", "t", "m", 9, 0, true, "mine")
        val zikrs = listOf(
            Zikr("a", "ذكر كتبته بنفسي", "ملاحظة", 7, "mine"),
            Zikr("b", "ذكر آخر", "", 3, null),
            Zikr("c", "ذكري في مجلد مدمج", "", 1, "d_55")
        )
        val start = LibraryState(listOf(mine, renamed, Folder("d_23", "x"), Folder("d_55", "y")), zikrs, listOf(reminder), listOf("mine"))
        for (from in 1 until LibraryUpgrade.VERSION) {
            val s = upgrade(start, from)
            assertTrue("$from", mine in s.folders && s.folders.any { it.id == renamed.id && it.name == renamed.name && it.parent == "mine" })
            assertTrue("$from", s.zikrs.containsAll(zikrs.take(2)) && s.zikrs.any { it.id == "c" })
            assertTrue("$from", s.zikrs.first { it.id == "c" }.folderId == if (from < 16) "d_23" else "d_55")
            assertEquals("$from", listOf(reminder), s.schedules)
            assertFalse("$from", "mine" in s.hiddenFolders || listOf("a", "b", "c").any { it in s.hiddenZikrs })
        }
    }

    @Test
    fun folderTheUpgradeDeletesIsReported() {
        val start = LibraryState(listOf(Folder("d_4", "أذكار خفيفة"), Folder("in", "داخله", parent = "d_4")),
            schedules = listOf(Schedule("r", "t", "m", 9, 0, true, "d_4")))
        val u = LibraryUpgrade(start, defaults, ::asset)
        val s = u.run(30)
        assertTrue("d_4" in u.removedFolders)
        assertEquals(listOf(Folder("in", "داخله")), s.folders)
        assertEquals(null, s.schedules.single().open)
    }
}
