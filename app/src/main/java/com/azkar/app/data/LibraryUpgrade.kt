package com.azkar.app.data

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Everything an upgrade of the built-in library can change. [savedHomeOrder] is the Home order as saved (empty when
 * the user never had one).
 */
data class LibraryState(
    val folders: List<Folder> = emptyList(),
    val zikrs: List<Zikr> = emptyList(),
    val schedules: List<Schedule> = emptyList(),
    val savedHomeOrder: List<String> = emptyList(),
    val hiddenFolders: Set<String> = emptySet(),
    val hiddenZikrs: Set<String> = emptySet()
)

/**
 * Brings the azkar of an older version up to [VERSION]. It works on a copy in memory and touches neither the database
 * nor the settings, so [Store] saves the result once and tests can run any upgrade.
 *
 * [defaults] is assets/default_folders.json and [asset] reads the other files in assets/. A new install doesn't run
 * these steps: it gets their result from assets/library.json (see [FirstLibrary]).
 *
 * To change the built-in azkar: add a step, raise [VERSION], and write library.json again (LibraryUpgradeTest says how).
 */
class LibraryUpgrade(
    start: LibraryState,
    private val defaults: ImportJson.Parsed.Ok,
    private val asset: (String) -> String,
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    private var folderList = start.folders
    private var zikrList = start.zikrs
    private var scheduleList = start.schedules
    private var savedHomeOrder = start.savedHomeOrder
    private var hiddenFolders = start.hiddenFolders
    private var hiddenZikrs = start.hiddenZikrs

    /** Built-in folders the upgrade deleted: their reading position, start-over moment and tracking go too. */
    val removedFolders = LinkedHashSet<String>()

    /**
     * Runs the steps added after version [from] (0 = before versions were counted). Additive where it can be: folders
     * match by id then name, azkar are skipped if the same text already exists in that folder, and what the user wrote
     * is kept. [fresh] merges every default folder; an upgrade receives just the folders added since, so default
     * folders a user deleted stay deleted.
     */
    fun run(from: Int, fresh: Boolean = false): LibraryState {
        val p = defaults
        if (fresh) mergeDefaults(p)
        else if (from < 4) mergeDefaults(p.copy(folders = p.folders.filter { it.id == DefaultFolders.HOME }))
        if (!fresh && from < 6) mergeDefaults(p.copy(folders = p.folders.filter { it.id == DefaultFolders.ZAD }))
        if (!fresh && from < 8) mergeDefaults(p.copy(folders = p.folders.filter { it.id in DefaultFolders.ADDED_IN_V8 }))
        if (from < 4) applyHomeDefaults()
        if (from in 1 until 5) applySessionDefaults()
        if (from < 7) fixWakeNameAndSleepReminder()
        if (from in 1 until 9) renameDefaultFolders()
        if (!fresh && from < 10) fillDefaultSources(p)
        if (!fresh && from < 11) clearPlaceholderSources()
        if (!fresh && from < 12) addShortAzkarAndPraised(p)
        if (!fresh && from < 13) addBookDuas(p)
        if (!fresh && from < 21) fillMissingDetails(p)   // 15: the fire hadith; 21: hadith text for reference-only sources
        if (from < 16) mergeTwinFolders()
        if (!fresh && from < 19) fillMissingSources(p)   // 17, 19: sources found for azkar that had none
        if (from < 18) createGroupFolders()
        if (from < 20) removeShortAzkar()
        if (!fresh && from < 22) removeUnsourcedDuas()
        if (!fresh && from < 23) { tashkeelFolderNames(p); removeUnsourcedDuas("removed_v23.json"); arabicGrades() }
        if (!fresh && from < 25) cleanZikrTexts()   // 25: matched ignoring tashkeel and spacing
        if (!fresh && from < 27) fullChains(p)   // 26: texts with no chain; 27: also chains cut short
        if (from < 28) putDhikrFirst()
        if (!fresh && from < 29) mergeSharedSources()
        if (!fresh && from < 30) fillMissingDetails(p)   // 30: Quran ayahs and checked hadith texts for more azkar
        if (from < 31) trimLibraryV31()
        if (from < 32) sortMorningEvening()
        if (from < 33) removeUnsourcedDuas("removed_v33.json", requireNoSource = false)  // 33: the weak azkar (backup in WEAK_AZKAR_BACKUP.json)
        if (from < 34) moveNonDuas()
        if (from < 35) groupNonDuas()
        if (from < 36) fillGrades("grades_v36.json")
        if (from < 37) fillGrades("grades_v37.json")  // 37: grades copied from matching graded azkar, plus mismatch warnings
        if (from < 40) istighfarFirstInTasabih()   // 31 tried this but missed the hamza in «أستغفر»
        if (from < 39) hideWeakAndUngraded()   // 38: folders; 39: also the azkar with no folder
        return LibraryState(folderList, zikrList, scheduleList, savedHomeOrder, hiddenFolders, hiddenZikrs)
    }

    // ---------- What the steps read and change ----------
    private fun folder(id: String): Folder? = folderList.firstOrNull { it.id == id }
    private fun schedule(id: String): Schedule? = scheduleList.firstOrNull { it.id == id }

    private fun saveContent(folders: List<Folder>, zikrs: List<Zikr>, schedules: List<Schedule>) {
        folderList = folders
        zikrList = zikrs
        scheduleList = schedules
    }

    private fun saveFolders(list: List<Folder>) { folderList = list }
    private fun saveZikrs(list: List<Zikr>) { zikrList = list }

    private fun renameFolder(id: String, name: String) =
        saveFolders(folderList.map { if (it.id == id) it.copy(name = name) else it })

    private fun setFolderRemember(id: String, on: Boolean) =
        saveFolders(folderList.map { if (it.id == id) it.copy(remember = on) else it })

    private fun upsertSchedule(s: Schedule) {
        scheduleList = if (schedule(s.id) != null) scheduleList.map { if (it.id == s.id) s else it } else scheduleList + s
    }

    private fun homeOrder(): List<String> = HomePrefs.order(savedHomeOrder, folderList.map { it.id })
    private fun setHomeOrder(order: List<String>) { savedHomeOrder = order }

    private fun setZikrsHidden(ids: Collection<String>, hide: Boolean) {
        hiddenZikrs = Visibility.apply(hiddenZikrs, ids, hide)
    }

    private fun warn(message: String, e: Exception) { Log.w("Azkar", message, e) }

    // ---------- The steps ----------
    /**
     * Version 4: fixes the wake-up folder's name (it was saved as "?????" by an encoding bug) and puts
     * the [DefaultFolders.HOME_ORDER] folders first on Home. Folders the user renamed or deleted are left alone.
     */
    private fun applyHomeDefaults() {
        folder(DefaultFolders.WAKE)?.takeIf { it.name in WAKE_OLD_NAMES }?.let { renameFolder(it.id, WAKE_FOLDER_NAME) }
        val present = DefaultFolders.HOME_ORDER.filter { folder(it) != null }
        hiddenFolders = hiddenFolders - present.toSet()
        setHomeOrder(present + homeOrder().filter { it !in present })
    }

    /**
     * Version 5 (upgrades only; fresh installs get the same from the JSON and [migrateSchedules]):
     * morning / evening remember their position, and their reminders open those folders.
     */
    private fun applySessionDefaults() {
        listOf(DefaultFolders.MORNING, DefaultFolders.EVENING).filter { folder(it) != null }.forEach { setFolderRemember(it, true) }
        mapOf("m" to DefaultFolders.MORNING, "e" to DefaultFolders.EVENING).forEach { (sid, fid) ->
            val s = schedule(sid) ?: return@forEach
            if (folder(fid) != null && (s.open == null || folder(s.open) == null)) upsertSchedule(s.copy(open = fid))
        }
    }

    /**
     * Version 7: spells the wake-up folder's name correctly (a user's own name is left alone), and the before-sleep
     * reminder opens the sleep folder instead of the non-existent "sleep".
     */
    private fun fixWakeNameAndSleepReminder() {
        folder(DefaultFolders.WAKE)?.takeIf { it.name in WAKE_OLD_NAMES }?.let { renameFolder(it.id, WAKE_FOLDER_NAME) }
        scheduleList.filter { it.open == OLD_SLEEP_OPEN }.forEach {
            upsertSchedule(it.copy(open = DefaultFolders.SLEEP.takeIf { id -> folder(id) != null }))
        }
    }

    /** Version 9: clearer names for some default folders (id to old name to new name). */
    private val renamedInV9 = mapOf(
        "d_1" to ("ٱسْتِغْفَار" to "الاستغفار"),
        "d_7" to ("بعد الصلاة" to "أذكار بعد الصلاة"),
        "d_17" to ("أذكار الصلاة" to "أذكار داخل الصلاة"),
        "d_6" to ("دُعَاءُ النَّبِيِّ" to "من أدعية النبي ﷺ"),
        "d_4" to ("فِي الْخِفَّةِ" to "أذكار خفيفة"),
        "d_5" to ("الْعِلْمُ" to "أدعية طلب العلم"),
        "d_8" to ("طلب الإجابة" to "مواطن إجابة الدعاء"),
        "d_15" to ("الواجهة" to "أذكار قصيرة"),
        "d_16" to ("زَادُ المَعَادِ" to "مختارات")
    )

    /** Renames those folders on upgrade; a folder the user renamed or deleted is left alone. */
    private fun renameDefaultFolders() {
        renamedInV9.forEach { (id, names) ->
            folder(id)?.takeIf { it.name == names.first }?.let { renameFolder(it.id, names.second) }
        }
    }

    /**
     * Version 10: every default zikr has its source (the ayah or hadith text, narrator and grade). Fills it in for
     * default azkar whose text is unchanged and that have no source yet; azkar from the folders added in version 8
     * also get it over their old reference-only source. A source the user wrote is never replaced.
     */
    private fun fillDefaultSources(p: ImportJson.Parsed.Ok) {
        val bySource = p.folders.filter { it.id != null }.associate { f -> f.id to f.items.associate { it.text to it.source } }
        var changed = false
        val next = zikrList.map { z ->
            val src = bySource[z.folderId]?.get(z.arabic) ?: return@map z
            val replaceable = z.source.isEmpty ||
                (z.folderId in DefaultFolders.ADDED_IN_V8 && z.source.detail.isBlank() && z.source.narrator.isBlank() && z.source.grade.isBlank())
            if (replaceable && z.source != src) { changed = true; z.copy(source = src) } else z
        }
        if (changed) saveZikrs(next)
    }

    /**
     * Version 11: azkar with no source in the Quran or Sunnah have no source at all. Earlier builds gave them a
     * "no source found" text as their source, which still showed the source button; those are cleared.
     */
    private fun clearPlaceholderSources() {
        val placeholders = listOf("دعاء عام", "لم يُعثر")
        if (zikrList.none { z -> placeholders.any { z.source.reference.startsWith(it) } }) return
        saveZikrs(zikrList.map { z -> if (placeholders.any { z.source.reference.startsWith(it) }) z.copy(source = ZikrSource()) else z })
    }

    /**
     * Version 12: the first Home folder becomes "short azkar" (renamed by [renameDefaultFolders] unless the user
     * renamed it) with three more azkar, and the new "when you are praised" folder. Only the new azkar are merged,
     * so ones the user removed from that folder stay removed.
     */
    private fun addShortAzkarAndPraised(p: ImportJson.Parsed.Ok) {
        renameDefaultFolders()   // users on 9 to 11 ran the renames before the first folder's was added
        val folders = p.folders.mapNotNull { f ->
            when (f.id) {
                // A user who deleted the folder doesn't get it back for three azkar.
                DefaultFolders.HOME -> f.takeIf { folder(DefaultFolders.HOME) != null }
                    ?.copy(items = f.items.filter { it.text in DefaultFolders.ADDED_TO_HOME_IN_V12 })
                DefaultFolders.PRAISED -> f
                else -> null
            }
        }
        mergeDefaults(p.copy(folders = folders))
    }

    /**
     * Version 13: the topic folders built from five dua books (they start hidden from Home, like other added
     * defaults), plus their duas that belong in existing folders. A folder the user deleted doesn't come back.
     */
    private fun addBookDuas(p: ImportJson.Parsed.Ok) {
        val folders = p.folders.mapNotNull { f ->
            val toExisting = DefaultFolders.ADDED_TO_EXISTING_IN_V13[f.id]
            when {
                f.id in DefaultFolders.ADDED_IN_V13 -> f
                toExisting != null -> f.takeIf { folder(f.id!!) != null }?.copy(items = f.items.filter { it.text in toExisting })
                else -> null
            }
        }
        mergeDefaults(p.copy(folders = folders))
    }

    /**
     * Version 14: default azkar whose source was a reference only get the full hadith text. Only filled in where the
     * zikr text and reference are still the default's and no detail was written, so a user's own edits stay.
     */
    private fun fillMissingDetails(p: ImportJson.Parsed.Ok) {
        val byText = p.folders.filter { it.id != null }.associate { f -> f.id to f.items.associate { it.text to it.source } }
        val anyFolder = HashMap<String, ZikrSource>()   // azkar moved by the folder merge (16) match on text alone
        p.folders.forEach { f -> f.items.forEach { if (it.source.detail.isNotBlank()) anyFolder.putIfAbsent(it.text, it.source) } }
        var changed = false
        val next = zikrList.map { z ->
            val src = byText[z.folderId]?.get(z.arabic)?.takeIf { it.detail.isNotBlank() } ?: anyFolder[z.arabic] ?: return@map z
            if (z.source.detail.isBlank() && src.detail.isNotBlank() && z.source.reference == src.reference) {
                changed = true
                z.copy(source = z.source.copy(detail = src.detail, grade = z.source.grade.ifBlank { src.grade }))
            } else z
        }
        if (changed) saveZikrs(next)
    }

    /**
     * Version 16: twin built-in folders become one ([FolderGroups.MERGES]). Azkar move to the kept folder (a text it
     * already has is dropped); reminders, Home and tracking that pointed at the absorbed folder now use the kept one.
     * Skipped for a pair whose kept folder the user deleted.
     */
    private fun mergeTwinFolders() {
        val into = HashMap<String, String>()
        FolderGroups.MERGES.forEach { (keep, absorbed) ->
            if (folder(keep) != null) absorbed.filter { folder(it) != null }.forEach { into[it] = keep }
        }
        if (into.isEmpty()) return
        val texts = HashMap<String, MutableSet<String>>()
        zikrList.forEach { z -> z.folderId?.let { texts.getOrPut(it) { HashSet() } += z.arabic.trim() } }
        val dropped = HashSet<String>()
        val nextZikrs = zikrList.mapNotNull { z ->
            val keep = into[z.folderId] ?: return@mapNotNull z
            if (!texts.getOrPut(keep) { HashSet() }.add(z.arabic.trim())) { dropped += z.id; null }
            else z.copy(folderId = keep)
        }
        val nextSchedules = scheduleList.map { s -> into[s.open]?.let { s.copy(open = it) } ?: s }
        saveContent(folderList.filter { it.id !in into }, nextZikrs, nextSchedules)
        setHomeOrder(homeOrder().filter { it !in into })
        hiddenFolders = hiddenFolders - into.keys
        setZikrsHidden(dropped, false)
        removedFolders += into.keys
    }

    /**
     * Version 17: built-in azkar that had no source get the one added to the defaults. Matched by text (twin folders
     * were merged in 16, so a zikr may now sit in another folder), and only where the user's zikr still has no source
     * at all, so nothing the user wrote is replaced.
     */
    private fun fillMissingSources(p: ImportJson.Parsed.Ok) {
        val byFolder = HashMap<Pair<String?, String>, ZikrSource>()
        val byText = HashMap<String, ZikrSource>()
        p.folders.forEach { f ->
            f.items.forEach {
                if (it.source.isEmpty) return@forEach
                byFolder[f.id to it.text.trim()] = it.source
                byText.putIfAbsent(it.text.trim(), it.source)
            }
        }
        var changed = false
        val next = zikrList.map { z ->
            val text = z.arabic.trim()
            val src = byFolder[z.folderId to text] ?: byText[text]
            if (src != null && z.source.isEmpty) { changed = true; z.copy(source = src) } else z
        }
        if (changed) saveZikrs(next)
    }

    /**
     * Version 20: the built-in «أذكار قصيرة» folder is gone, with its azkar (they are all in other folders too).
     * Folders the user put inside it move up a level; a reminder that opened it now just opens the app.
     */
    private fun removeShortAzkar() {
        val id = DefaultFolders.HOME
        val f = folder(id) ?: return
        saveContent(
            folderList.filter { it.id != id }.map { if (it.parent == id) it.copy(parent = f.parent) else it },
            zikrList.filter { it.folderId != id },
            scheduleList.map { if (it.open == id) it.copy(open = null) else it }
        )
        setHomeOrder(homeOrder().filter { it != id })
        hiddenFolders = hiddenFolders - id
        removedFolders += id
    }

    /**
     * Version 31: the folders الاستغفار، أذكار خفيفة، الغسل and التشهد are gone with their azkar; دعاء القنوت keeps only
     * its first card; and «أستغفر الله» is the first zikr in تسابيح.
     */
    private fun trimLibraryV31() {
        val gone = setOf("d_1", "d_4", "d_54", "d_69", "d_70")
        val parentOf = folderList.associate { it.id to it.parent }
        val qunutFirst = zikrList.firstOrNull { it.folderId == "d_3" }?.id
        var z = zikrList.filter { it.folderId !in gone && !(it.folderId == "d_3" && it.id != qunutFirst) }
        val bare = Regex("[ً-ٰٟ]")
        val i = z.indexOfFirst { it.folderId == DefaultFolders.TASABIH && bare.replace(it.arabic, "").trim() == "استغفر الله" }
        val j = z.indexOfFirst { it.folderId == DefaultFolders.TASABIH }
        if (i > j && j >= 0) z = z.toMutableList().also { l -> l.add(j, l.removeAt(i)) }
        saveContent(
            folderList.filter { it.id !in gone }.map { f -> if (f.parent in gone) f.copy(parent = parentOf[f.parent]) else f },
            z,
            scheduleList.map { if (it.open in gone) it.copy(open = null) else it }
        )
        setHomeOrder(homeOrder().filter { it !in gone })
        hiddenFolders = hiddenFolders - gone
        removedFolders += gone
    }

    /**
     * Version 32: in أذكار الصباح and أذكار المساء the sound azkar come first, then those that are sound but not specific to
     * the time, then the weak ones; repeated azkar are dropped (assets/order_v32.json). Matched by exact text; a zikr the
     * user added or edited keeps its place after the listed ones.
     */
    private fun sortMorningEvening() {
        val o = try {
            JSONObject(asset("order_v32.json"))
        } catch (e: Exception) { warn("order_v32.json unreadable", e); return }
        var z: List<Zikr> = zikrList
        for (fid in o.keys()) {
            val spec = o.getJSONObject(fid)
            val order = spec.getJSONArray("order").let { a -> (0 until a.length()).map { a.getString(it) } }
            val remove = spec.getJSONArray("remove").let { a -> (0 until a.length()).map { a.getString(it) }.toHashSet() }
            val at = z.indexOfFirst { it.folderId == fid }
            if (at < 0) continue
            val mine = z.filter { it.folderId == fid && it.arabic !in remove }
            val rank = order.withIndex().associate { (i, t) -> t to i }
            val sorted = mine.withIndex().sortedWith(compareBy({ rank[it.value.arabic] ?: Int.MAX_VALUE }, { it.index })).map { it.value }
            val others = z.filter { it.folderId != fid }
            val before = z.subList(0, at).count { it.folderId != fid }
            z = others.toMutableList().also { it.addAll(before, sorted) }
        }
        if (z != zikrList) saveZikrs(z)
    }

    /**
     * Version 34: cards that are advice, rulings, virtues, narrations or notes rather than a dua or dhikr move out of their
     * folders into «فوائد وتنبيهات» (one subfolder per kind, hidden from Home); assets/non_dua_v34.json lists them by exact
     * text. Each keeps a «من: <folder>» note so its origin is clear. A card the user edited keeps its place.
     */
    private fun moveNonDuas() {
        val spec = try {
            JSONArray(asset("non_dua_v34.json"))
        } catch (e: Exception) { warn("non_dua_v34.json unreadable", e); return }
        val kindOf = HashMap<String, String>()
        val kinds = ArrayList<Pair<String, String>>()
        for (i in 0 until spec.length()) {
            val o = spec.getJSONObject(i); val id = o.getString("id")
            kinds += id to o.getString("name")
            o.getJSONArray("texts").let { a -> for (j in 0 until a.length()) kindOf.putIfAbsent(a.getString(j), id) }
        }
        val names = folderList.associate { it.id to it.name }
        val moved = HashSet<String>()
        val next = zikrList.map { z ->
            val kind = kindOf[z.arabic]
            if (kind == null || z.folderId == null || z.folderId in kinds.map { it.first }) z else {
                moved += kind
                val from = names[z.folderId]?.let { "من: $it" }
                z.copy(folderId = kind, note = listOfNotNull(from, z.note.takeIf { it.isNotBlank() }).joinToString(" — "))
            }
        }
        if (moved.isEmpty()) return
        val root = "g_notes"
        val folders = ArrayList(folderList)
        if (folders.none { it.id == root }) folders += Folder(root, "فوائد وتنبيهات")
        val made = ArrayList<String>(listOf(root))
        kinds.filter { it.first in moved }.forEach { (id, name) ->
            if (folders.none { it.id == id }) { folders += Folder(id, name, parent = root); made += id }
        }
        saveContent(folders, next, scheduleList)
        hiddenFolders = hiddenFolders + made
    }

    /**
     * Version 35: inside each «فوائد وتنبيهات» subfolder the cards are grouped into topic folders (الصلاة، النوم، المرض والموت…),
     * and a card with no title gets a short one (assets/non_dua_v35.json, matched by exact text; an existing title stays).
     */
    private fun groupNonDuas() {
        val o = try {
            JSONObject(asset("non_dua_v35.json"))
        } catch (e: Exception) { warn("non_dua_v35.json unreadable", e); return }
        val themes = o.getJSONArray("themes").let { a -> (0 until a.length()).map { a.getString(it) } }
        val items = o.getJSONArray("items")
        class Spec(val kind: String, val theme: Int, val title: String)
        val byText = HashMap<String, Spec>()
        for (i in 0 until items.length()) items.getJSONObject(i).let {
            byText.putIfAbsent(it.getString("text"), Spec(it.getString("kind"), if (it.isNull("theme")) -1 else it.getInt("theme"), it.optString("title")))
        }
        val kinds = byText.values.map { it.kind }.toSet()
        val made = LinkedHashMap<String, Folder>()
        var changed = false
        val next = zikrList.map { z ->
            val sp = byText[z.arabic]
            if (sp == null || z.folderId != sp.kind) z else {
                changed = true
                val title = if (z.title.isBlank() && sp.title.isNotBlank()) sp.title else z.title
                if (sp.theme < 0 || sp.kind == "n_poem") z.copy(title = title) else {
                    val id = "nt_${sp.kind}_${sp.theme}"
                    made.getOrPut(id) { Folder(id, themes[sp.theme], parent = sp.kind) }
                    z.copy(folderId = id, title = title)
                }
            }
        }
        if (!changed) return
        val have = folderList.map { it.id }.toSet()
        saveContent(folderList + made.values.filter { it.id !in have }, next, scheduleList)
        hiddenFolders = hiddenFolders + made.keys
    }

    /**
     * Version 36: grades and research links for azkar that had no grade (assets/grades_v36.json, matched by exact text).
     * Only a zikr whose grade is still blank changes; a link is added to the source page's text once.
     */
    private fun fillGrades(asset: String) {
        val rows = try {
            JSONArray(asset(asset))
        } catch (e: Exception) { warn("$asset unreadable", e); return }
        class Fill(val grade: String, val add: String)
        val by = HashMap<String, Fill>()
        for (i in 0 until rows.length()) rows.getJSONObject(i).let { by[it.getString("text")] = Fill(it.optString("grade"), it.optString("add")) }
        var changed = false
        val next = zikrList.map { z ->
            val f = by[z.arabic]
            if (f == null || z.source.grade.isNotBlank()) z else {
                val detail = if (f.add.isNotBlank() && !z.source.detail.contains(f.add)) listOf(z.source.detail, f.add).filter { it.isNotBlank() }.joinToString("\n\n") else z.source.detail
                val grade = f.grade.ifBlank { z.source.grade }
                if (detail == z.source.detail && grade == z.source.grade) z else { changed = true; z.copy(source = z.source.copy(grade = grade, detail = detail)) }
            }
        }
        if (changed) saveZikrs(next)
    }

    /**
     * Version 38: in every folder except مُخْتَارَاتٌ (d_16) and «فوائد وتنبيهات», the weak azkar and those with no grade go to the
     * end of the folder and are hidden (the folder screen's eye button shows them). Only built-in azkar are touched: a card
     * with no grade counts when it has a source or its text is one of the built-in texts, so cards the user wrote stay.
     */
    private fun hideWeakAndUngraded() {
        val builtIn = HashSet<String>()
        defaults.folders.forEach { f -> f.items.forEach { builtIn += it.text } }
        defaults.unfiled.forEach { builtIn += it.text }
        val weak = Regex("ضعيف|موضوع|منكر|لا أصل")
        fun skipFolder(id: String?) = id == "d_16" || id == "g_notes" || id?.startsWith("n_") == true || id?.startsWith("nt_") == true
        fun flagged(z: Zikr): Boolean {
            if (skipFolder(z.folderId)) return false
            val g = z.source.grade.trim()
            if (g.isNotEmpty()) return weak.containsMatchIn(g)
            val ref = z.source.reference
            if (ref.startsWith("سورة") || ref.startsWith("مقتبس من القرآن")) return false
            return ref.isNotBlank() || z.arabic in builtIn
        }
        val flaggedIds = zikrList.filter { flagged(it) }.map { it.id }.toHashSet()
        if (flaggedIds.isEmpty()) return
        val queues = HashMap<String, ArrayDeque<Zikr>>()
        zikrList.groupBy { it.folderId }.forEach { (fid, list) ->
            if (fid != null && list.any { it.id in flaggedIds }) queues[fid] = ArrayDeque(list.filter { it.id !in flaggedIds } + list.filter { it.id in flaggedIds })
        }
        val next = zikrList.map { z -> queues[z.folderId]?.removeFirst() ?: z }
        saveZikrs(next)
        setZikrsHidden(flaggedIds, true)
    }

    /** Version 40: «أستغفر الله» is the first card in تسابيح (the hamza had made version 31 miss it). */
    private fun istighfarFirstInTasabih() {
        val marks = Regex("[\u064B-\u065F\u0670\u0640]")
        val folder = DefaultFolders.TASABIH
        val i = zikrList.indexOfFirst { it.folderId == folder && marks.replace(it.arabic, "").replace('أ', 'ا').trim() == "استغفر الله" }
        val j = zikrList.indexOfFirst { it.folderId == folder }
        if (i < 0 || j < 0 || i <= j) return
        saveZikrs(zikrList.toMutableList().also { it.add(j, it.removeAt(i)) })
    }

    /**
     * Version 22: the built-in azkar with no source in four folders (أدعية للميّت، جوامع الدعاء، أدعية طلب العلم،
     * أذكار داخل الصلاة) are dropped. assets/removed_v22.json lists them by folder; one is removed only while it is
     * still in that folder with its text unchanged and no source, so the user's own azkar and edits stay.
     */
    private fun removeUnsourcedDuas(asset: String = "removed_v22.json", requireNoSource: Boolean = true) {
        val listed = try {
            val o = JSONObject(asset(asset))
            o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) }.toHashSet() } }
        } catch (e: Exception) { warn("$asset unreadable", e); return }
        val gone = zikrList.filter { z -> (!requireNoSource || z.source.isEmpty) && listed[z.folderId]?.contains(z.arabic) == true }.map { it.id }.toHashSet()
        if (gone.isEmpty()) return
        saveZikrs(zikrList.filter { it.id !in gone })
        setZikrsHidden(gone, false)
    }

    /**
     * Version 23: folder names gain their tashkeel. A built-in or parent folder is renamed only while its name, without
     * tashkeel, is still the default one, so a name the user changed stays.
     */
    private fun tashkeelFolderNames(p: ImportJson.Parsed.Ok) {
        val bare = Regex("[\u064B-\u065F\u0670]")
        fun plain(s: String) = bare.replace(s, "").replace('ٱ', 'ا').trim()
        val wanted = p.folders.mapNotNull { f -> f.id?.let { it to f.name } }.toMap() + FolderGroups.ALL.associate { it.id to it.name }
        var changed = false
        val next = folderList.map { f ->
            val name = wanted[f.id]
            if (name != null && f.name != name && plain(f.name) == plain(name)) { changed = true; f.copy(name = name) } else f
        }
        if (changed) saveFolders(next)
    }

    /** Version 23: grades filled in English («Sahih Isnaad — الألباني») read in Arabic. */
    private fun arabicGrades() {
        val en = mapOf("Sahih Isnaad" to "صحيح الإسناد", "Hasan Isnaad" to "حسن الإسناد", "Daif Isnaad" to "ضعيف الإسناد",
            "Very Daif" to "ضعيف جدًا", "Hasan Sahih" to "حسن صحيح", "Sahih" to "صحيح", "Hasan" to "حسن", "Daif" to "ضعيف")
        var changed = false
        val next = zikrList.map { z ->
            val m = Regex("^([A-Za-z ]+?)\\s*—\\s*(.*)$").find(z.source.grade) ?: return@map z
            val ar = en[m.groupValues[1].trim()] ?: return@map z
            changed = true
            z.copy(source = z.source.copy(grade = "$ar — ${m.groupValues[2]}"))
        }
        if (changed) saveZikrs(next)
    }

    /**
     * Version 24: seven built-in azkar whose text held the whole narration, a citation or several duas keep only the
     * zikr itself, the rest moving to the note and source (assets/fixes_v24.json). A zikr is changed only while its text
     * is still the old one; the «أعوذ بالله…» for animals' cries is added after the cock-crow dua.
     */
    private fun cleanZikrTexts() {
        val o = try {
            JSONObject(asset("fixes_v24.json"))
        } catch (e: Exception) { warn("fixes_v24.json unreadable", e); return }
        fun JSONObject.str(k: String): String? = if (has(k)) optString(k) else null
        // Older installs may hold the same text with slightly different tashkeel or spacing.
        val marks = Regex("[\\u064B-\\u065F\\u0670\\u0640\\s\\p{P}]")
        fun plain(t: String) = marks.replace(t, "")
        val list = zikrList.toMutableList()
        val fixes = o.getJSONArray("fix")
        for (i in 0 until fixes.length()) {
            val f = fixes.getJSONObject(i)
            val old = f.getString("old"); val n = f.getJSONObject("new")
            val at = list.indexOfFirst { plain(it.arabic) == plain(old) }
            if (at < 0) continue
            val z = list[at]
            list[at] = z.copy(
                arabic = n.str("text") ?: z.arabic,
                note = n.str("note") ?: z.note,
                title = n.str("title") ?: z.title,
                source = z.source.copy(
                    reference = n.str("source") ?: z.source.reference,
                    narrator = n.str("narrator") ?: z.source.narrator,
                    grade = n.str("grade") ?: z.source.grade
                )
            )
        }
        val add = o.getJSONObject("add")
        val item = add.getJSONObject("item")
        val after = list.indexOfFirst { plain(it.arabic) == plain(add.getString("after")) }
        if (after >= 0 && list.none { it.folderId == list[after].folderId && plain(it.arabic) == plain(item.getString("text")) }) {
            list.add(after + 1, Zikr(
                newId(), item.getString("text"), item.optString("note"), item.optInt("count", 1),
                list[after].folderId, item.optString("title"), TitlePos.ABOVE,
                ZikrSource(item.optString("source"), "", item.optString("narrator"), "", item.optString("grade"))
            ))
        }
        if (list != zikrList) saveZikrs(list)
    }

    /**
     * Versions 26–27: hadith texts whose chain was cut short get the book's full text, so the whole isnad is drawn. Only
     * where the zikr still has the default reference and the default text gives a longer chain than its own.
     */
    private fun fullChains(p: ImportJson.Parsed.Ok) {
        val byText = HashMap<String, ZikrSource>()
        p.folders.forEach { f -> f.items.forEach { if (it.source.detail.isNotBlank()) byText.putIfAbsent(it.text, it.source) } }
        var changed = false
        val next = zikrList.map { z ->
            val d = byText[z.arabic] ?: return@map z
            if (d.detail == z.source.detail || d.reference != z.source.reference) return@map z
            val mine = if (z.source.detail.isBlank()) 0 else NarratorChain.parse(z.source.detail, z.source.reference)?.size ?: 0
            if ((NarratorChain.parse(d.detail, d.reference)?.size ?: 0) <= mine) return@map z
            changed = true
            z.copy(source = z.source.copy(detail = d.detail))
        }
        if (changed) saveZikrs(next)
    }

    private fun mergeDefaults(p: ImportJson.Parsed.Ok) {
        val before = folderList.map { it.id }.toSet()
        val (ns, _) = ImportMerge.apply(ImportMerge.State(folderList, zikrList, scheduleList), p) { newId() }
        saveContent(ns.folders, ns.zikrs, ns.schedules)
        val created = ns.folders.map { it.id }.filter { it !in before }.toSet()
        val hide = p.folders.filter { it.home != true }.mapNotNull { it.id }.filter { it in created }
        if (hide.isNotEmpty()) hiddenFolders = hiddenFolders + hide      // only brand-new default folders start hidden
    }

    /** Version 28: the Library opens with الذكر المطلق first, and تسابيح is the first folder inside it. */
    private fun putDhikrFirst() {
        val group = folderList.firstOrNull { it.id == FolderGroups.DHIKR } ?: return
        val tasabih = folderList.firstOrNull { it.id == DefaultFolders.TASABIH && it.parent == group.id }
        val rest = folderList.filter { it.id != group.id && it.id != tasabih?.id }
        val next = listOfNotNull(group, tasabih) + rest
        if (next != folderList) saveFolders(next)
    }

    /**
     * Version 29: a zikr that sits in several folders cites every source it has in all of them (assets/merged_sources_v29.json).
     * Only a zikr that still has the old default reference is changed; one the user edited is left alone.
     */
    private fun mergeSharedSources() {
        val rows = try {
            val raw = asset("merged_sources_v29.json")
            JSONArray(raw)
        } catch (e: Exception) { return }
        var changed = false
        var next: List<Zikr> = zikrList
        for (i in 0 until rows.length()) {
            val r = rows.getJSONObject(i)
            val folder = r.getString("folder"); val text = r.getString("text"); val old = r.getString("old")
            val ref = r.getString("source"); val detail = r.optString("detail", "")
            next = next.map { z ->
                if (z.folderId != folder || z.arabic != text || z.source.reference != old) z else {
                    changed = true
                    z.copy(source = z.source.copy(reference = ref, detail = z.source.detail.ifBlank { detail }))
                }
            }
        }
        if (changed) saveZikrs(next)
    }

    /**
     * Version 18: the Library's ten parent folders ([FolderGroups.ALL]) become real folders the user can rename, move or
     * delete. Each takes the built-in folders listed for it that are still at the top level; a group with none of its
     * folders left isn't created. They are left off Home, since they hold folders rather than azkar.
     */
    private fun createGroupFolders() {
        val present = folderList.associateBy { it.id }
        val groups = ArrayList<Folder>()
        val parentOf = HashMap<String, String>()
        FolderGroups.ALL.forEach { g ->
            val kids = g.folders.filter { present[it]?.parent == null && it in present }
            if (kids.isEmpty() || g.id in present) return@forEach
            groups += Folder(g.id, g.name)
            kids.forEach { parentOf[it] = g.id }
        }
        if (groups.isEmpty()) return
        saveFolders(groups + folderList.map { f -> parentOf[f.id]?.let { f.copy(parent = it) } ?: f })
        hiddenFolders = hiddenFolders + groups.map { it.id }
    }

    companion object {
        /** The version of the built-in azkar. Raise it when you add a step. */
        const val VERSION = 40

        private const val WAKE_FOLDER_NAME = "أذكار الاستيقاظ"
        /** Earlier names of the wake-up folder: an encoding bug saved "?????", and versions 4-6 misspelled it. */
        private val WAKE_OLD_NAMES = setOf("أذكار الإستيقاظ من النوم", "????? ????????", "أذكار الإستقاظ")
        /** Before version 7 the before-sleep reminder pointed at "sleep", which is no folder id. */
        private const val OLD_SLEEP_OPEN = "sleep"
    }
}
