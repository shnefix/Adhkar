package com.azkar.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import com.azkar.app.R
import com.azkar.app.widgets.WidgetUpdater
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow

/** Compatibility facade over Room content and lightweight SharedPreferences settings. */
object Store {
    /** Reader/widget key for azkar saved without a folder. */
    const val ANYTIME = "anytime"

    private lateinit var sp: SharedPreferences
    private lateinit var appCtx: Context

    private const val K_ZIKRS = "zikrs"
    private const val K_FOLDERS = "folders"
    private const val K_DEFAULT_FOLDERS_IMPORTED = "default_folders_imported"
    private const val K_DEFAULTS_VER = "defaults_version"
    /** Set while a new install writes its first azkar, so one that was cut short starts again. */
    private const val K_FIRST_LIBRARY = "first_library_pending"
    private const val K_SCHED = "schedules"
    private const val K_SCHEDULES_INITIALIZED = "schedules_initialized"
    private const val K_SCHEMA = "schema_version"
    private const val K_RECOVERED = "data_recovered"
    private const val K_ROOM_MIGRATION_VERIFIED = "room_migration_verified"
    private const val K_ROOM_MIGRATION_BACKUP = "room_migration_backup"
    private const val SCHEMA_VERSION = 1

    // Compatibility snapshots; Room is the durable source of truth for content.
    // Written under the Store lock (often on IO) but read without it from the main thread: @Volatile so readers see the latest list.
    @Volatile private var zCache: List<Zikr> = emptyList()
    @Volatile private var fCache: List<Folder> = emptyList()
    @Volatile private var sCache: List<Schedule> = emptyList()
    /** Home layout and hidden azkar (SharedPreferences); the functions below keep their old names for callers. */
    private val home = HomePrefs()
    private val hzCache: Set<String> get() = home.hiddenZikrs.value
    private var cacheGeneration = 0L
    private lateinit var repository: AzkarRepository
    private val widgetRefreshPending = AtomicBoolean(false)
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var initResult: CompletableDeferred<Result<Unit>>? = null
    private val initStarted = AtomicBoolean(false)

    @Synchronized
    fun init(context: Context) {
        if (::sp.isInitialized) return
        appCtx = context.applicationContext
        sp = appCtx.getSharedPreferences("azkar", Context.MODE_PRIVATE)
        AppPrefs.attach(sp)
        home.attach(sp)
        Tracking.attach(appCtx.getSharedPreferences("azkar_tracking", Context.MODE_PRIVATE))
        repository = AzkarRepository(AzkarDatabaseProvider.get(appCtx).azkarDao())
        val result = CompletableDeferred<Result<Unit>>()
        initResult = result
        if (initStarted.compareAndSet(false, true)) {
            initScope.launch {
                try {
                    initialize()
                    result.complete(Result.success(Unit))
                } catch (e: Exception) {
                    android.util.Log.e("Azkar", "Database initialization failed", e)
                    result.complete(Result.failure(e))
                }
            }
        }
    }

    suspend fun awaitReady() {
        check(::sp.isInitialized) { "Store.init(context) must be called first" }
        initResult?.await()?.getOrThrow()
    }

    // commit(), not apply(): migration markers must be on disk before the next step runs (off the main thread).
    @android.annotation.SuppressLint("ApplySharedPref")
    private suspend fun initialize() {
        val loaded = repository.loadContent()
        zCache = loaded.zikrs
        fCache = loaded.folders
        sCache = loaded.schedules
        val legacy = try {
            LegacyContent(
                LegacyJson.parseZikrs(sp.getString(K_ZIKRS, "[]") ?: "[]"),
                LegacyJson.parseFolders(sp.getString(K_FOLDERS, "[]") ?: "[]"),
                LegacyJson.parseSchedules(sp.getString(K_SCHED, "[]") ?: "[]")
            )
        } catch (e: Exception) {
            android.util.Log.e("Azkar", "Stored content was corrupt; keeping it for recovery", e)
            null
        }
        val roomEmpty = repository.folderCount() == 0 && repository.zikrCount() == 0 && repository.scheduleCount() == 0
        val hasLegacy = sp.contains(K_ZIKRS) || sp.contains(K_FOLDERS) || sp.contains(K_SCHED)
        val validLegacy = legacy?.takeIf { it.isValid() }
        val migrated = if (roomEmpty && hasLegacy && validLegacy != null) {
            migrateLegacy(validLegacy)
        } else {
            false
        }
        if (!roomEmpty && validLegacy != null && !sp.getBoolean(K_ROOM_MIGRATION_VERIFIED, false)) {
            verifyRoomMigration(validLegacy)
        }
        if (legacy != null && sp.contains(K_SCHED)) {
            sp.edit().putBoolean(K_SCHEDULES_INITIALIZED, true).apply()
        }
        val recovered = legacy == null || validLegacy == null
        if (migrated || !roomEmpty) {
            zCache = repository.zikrs()
            fCache = repository.folders()
            sCache = repository.schedules()
        } else if (validLegacy != null) {
            zCache = validLegacy.zikrs
            fCache = validLegacy.folders
            sCache = validLegacy.schedules
        } else {
            zCache = emptyList()
            fCache = emptyList()
            sCache = emptyList()
        }
        home.loadHiddenZikrs()
        if (recovered) sp.edit().putInt(K_SCHEMA, SCHEMA_VERSION).putBoolean(K_RECOVERED, true).commit()
        else migrateSchema()
        syncDefaults()
        migrateSchedules()
        sanitizeIcons()
        repository.awaitPendingWrites()
    }

    // commit(), not apply(): migration markers must be on disk before the next step runs (off the main thread).
    @android.annotation.SuppressLint("ApplySharedPref")
    private suspend fun migrateLegacy(legacy: LegacyContent): Boolean {
        val backup = JSONObject()
            .put("folders", sp.getString(K_FOLDERS, "[]"))
            .put("zikrs", sp.getString(K_ZIKRS, "[]"))
            .put("schedules", sp.getString(K_SCHED, "[]"))
        sp.edit().putString(K_ROOM_MIGRATION_BACKUP, backup.toString()).commit()
        val verified = RoomMigration.importIfEmpty(
            repository,
            RoomMigration.LegacyData(legacy.folders, legacy.zikrs, legacy.schedules)
        )
        if (verified) sp.edit().putBoolean(K_ROOM_MIGRATION_VERIFIED, true).commit()
        return verified
    }

    // commit(), not apply(): migration markers must be on disk before the next step runs (off the main thread).
    @android.annotation.SuppressLint("ApplySharedPref")
    private fun verifyRoomMigration(legacy: LegacyContent) {
        if (repository.folders() == legacy.folders &&
            repository.zikrs() == legacy.zikrs &&
            repository.schedules() == legacy.schedules
        ) {
            sp.edit().putBoolean(K_ROOM_MIGRATION_VERIFIED, true).commit()
        }
    }

    // commit(), not apply(): migration markers must be on disk before the next step runs (off the main thread).
    @android.annotation.SuppressLint("ApplySharedPref")
    private fun migrateSchema() {
        val version = sp.getInt(K_SCHEMA, 0)
        if (version < SCHEMA_VERSION) sp.edit().putInt(K_SCHEMA, SCHEMA_VERSION).commit()
    }

    fun consumeRecoveryNotice(): Boolean {
        val wasRecovered = sp.getBoolean(K_RECOVERED, false)
        if (wasRecovered) sp.edit().remove(K_RECOVERED).apply()
        return wasRecovered
    }

    // ---------- Default azkar (assets/default_folders.json) ----------
    private fun asset(name: String): String =
        appCtx.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun readLibrary(name: String): ImportJson.Parsed.Ok? = try {
        ImportJson.parse(asset(name)) as? ImportJson.Parsed.Ok
    } catch (e: Exception) {
        android.util.Log.w("Azkar", "$name was not loaded", e)
        null
    }

    /**
     * Gives every user the current built-in azkar, once per [LibraryUpgrade.VERSION]: a new install gets them ready-made
     * ([FirstLibrary]), an older one runs the upgrade steps it hasn't had. The version is only marked once the azkar are
     * in the database, so an upgrade that was cut short runs again at the next start.
     */
    // commit(), not apply(): the markers must be on disk before the next step runs (off the main thread).
    @android.annotation.SuppressLint("ApplySharedPref")
    private suspend fun syncDefaults() {
        val from = sp.getInt(K_DEFAULTS_VER, 0)
        if (from >= LibraryUpgrade.VERSION) return
        val fresh = from == 0 && !sp.getBoolean(K_DEFAULT_FOLDERS_IMPORTED, false)
        val nothingSaved = fCache.isEmpty() && zCache.isEmpty()
        val start = LibraryState(fCache, zCache, sCache, home.savedOrder(), hidden(), hzCache)
        val first = if (fresh && (nothingSaved || sp.getBoolean(K_FIRST_LIBRARY, false))) readLibrary("library.json") else null
        if (first != null) {
            sp.edit().putBoolean(K_FIRST_LIBRARY, true).commit()
            saveLibrary(start, FirstLibrary.build(first, sCache) { UUID.randomUUID().toString() }, emptySet())
        } else {
            val p = readLibrary("default_folders.json") ?: return   // asset unreadable: try again next start
            val upgrade = LibraryUpgrade(start, p, ::asset)
            saveLibrary(start, upgrade.run(from, fresh), upgrade.removedFolders)
        }
        repository.awaitPendingWrites()
        sp.edit().putInt(K_DEFAULTS_VER, LibraryUpgrade.VERSION).remove(K_FIRST_LIBRARY).commit()
    }

    /** Saves what changed between [old] and [next], and forgets the settings of the [removed] folders. */
    private fun saveLibrary(old: LibraryState, next: LibraryState, removed: Set<String>) {
        if (next.folders != old.folders || next.zikrs != old.zikrs || next.schedules != old.schedules)
            saveContent(next.folders, next.zikrs, next.schedules)
        if (next.savedHomeOrder != old.savedHomeOrder) setHomeOrder(next.savedHomeOrder)
        if (next.hiddenFolders != old.hiddenFolders) setHidden(next.hiddenFolders)
        if (next.hiddenZikrs != old.hiddenZikrs) home.replaceHiddenZikrs(next.hiddenZikrs)
        removed.forEach { AppPrefs.clearPosition(it); AppPrefs.clearResetRule(it); Tracking.setTracked(it, false) }
    }

    /** One time: the three fixed reminders become editable schedules (same on/off state), named in the phone's language. */
    private fun migrateSchedules() {
        if (sp.getBoolean(K_SCHEDULES_INITIALIZED, false)) return
        fun s(id: String, title: Int, msg: Int, hour: Int, on: Boolean, open: String) =
            Schedule(id, appCtx.getString(title), appCtx.getString(msg), hour, 0, AppPrefs.reminderOn(id, on), open)
        saveSchedules(
            listOf(
                s("m", R.string.schedule_morning_title, R.string.schedule_morning_message, 6, true, DefaultFolders.MORNING),
                s("e", R.string.schedule_evening_title, R.string.schedule_evening_message, 17, true, DefaultFolders.EVENING),
                s("s", R.string.schedule_sleep_title, R.string.schedule_sleep_message, 22, false, DefaultFolders.SLEEP)
            )
        )
    }

    // ---------- Saving (the only code that touches the caches) ----------
    @Synchronized
    private fun saveZikrs(list: List<Zikr>) {
        saveContent(fCache, list, sCache)
    }

    @Synchronized
    private fun saveFolders(list: List<Folder>) {
        saveContent(list, zCache, sCache)
    }

    @Synchronized
    private fun saveSchedules(list: List<Schedule>) {
        saveContent(fCache, zCache, list)
        sp.edit().putBoolean(K_SCHEDULES_INITIALIZED, true).apply()
    }

    @Synchronized
    private fun saveContent(folders: List<Folder>, zikrs: List<Zikr>, schedules: List<Schedule>) {
        val next = AzkarContent(folders.toList(), zikrs.toList(), schedules.toList())
        val generation = ++cacheGeneration
        val previous = AzkarContent(fCache, zCache, sCache)
        fCache = next.folders
        zCache = next.zikrs
        sCache = next.schedules
        repository.replaceAll(next) { result ->
            if (result.isSuccess) {
                notifyWidgets()
            } else {
                reconcileFailedWrite(generation, previous, result.exceptionOrNull())
            }
        }
    }

    @Synchronized
    private fun reconcileFailedWrite(generation: Long, previous: AzkarContent, error: Throwable?) {
        if (generation != cacheGeneration) {
            android.util.Log.e("Azkar", "Discarded failed stale content write", error)
            return
        }
        fCache = previous.folders
        zCache = previous.zikrs
        sCache = previous.schedules
        android.util.Log.e("Azkar", "Content write failed; reverted in-memory snapshot", error)
        notifyWidgets()
    }

    /** One background thread draws the widgets after a change, so the screen never waits on the bitmaps. */
    private val widgetExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "azkar-widgets").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }

    private fun notifyWidgets() {
        if (::appCtx.isInitialized && widgetRefreshPending.compareAndSet(false, true)) {
            widgetExecutor.execute {
                // Cleared first: a change made while drawing queues one more pass instead of being missed.
                widgetRefreshPending.set(false)
                runCatching { WidgetUpdater.updateAll(appCtx) }
                    .onFailure { android.util.Log.e("Azkar", "Widget refresh failed", it) }
            }
        }
    }

    /**
     * The in-memory content once loaded, else null. Screens start from it so they draw at once instead of
     * waiting for their first database read (which then only confirms the same data).
     */
    fun contentSnapshot(): AzkarContent? =
        if (initResult?.isCompleted == true) AzkarContent(fCache, zCache, sCache) else null

    // ---------- Azkar ----------
    fun zikrs(): List<Zikr> = zCache
    fun zikr(id: String): Zikr? = zCache.firstOrNull { it.id == id }
    fun zikrsIn(folderId: String): List<Zikr> = zCache.filter { it.folderId == folderId }

    /** Number of azkar per folder id (null key = Anytime) that the reader shows: hidden ones are left out. */
    fun zikrCounts(): Map<String?, Int> = Visibility.counts(zCache, hzCache)

    @Synchronized
    fun addZikr(arabic: String, note: String, repeat: Int, folderId: String?, title: String = "", titlePos: TitlePos = TitlePos.ABOVE, titleBelow: String = "", source: ZikrSource = ZikrSource()): Zikr {
        zCache.firstOrNull { it.arabic == arabic && it.folderId == folderId }?.let {
            val merged = it.copy(
                note = note.ifBlank { it.note }, repeat = repeat,
                title = title.ifBlank { it.title }, titlePos = if (title.isBlank()) it.titlePos else titlePos,
                titleBelow = if (title.isBlank()) it.titleBelow else titleBelow,
                source = if (source.isEmpty) it.source else source
            )
            updateZikr(merged)
            return merged
        }
        val z = Zikr(UUID.randomUUID().toString(), arabic, note, repeat, folderId, title, titlePos, source, titleBelow)
        saveZikrs(zCache + z)
        return z
    }

    @Synchronized
    fun updateZikr(z: Zikr) = saveZikrs(zCache.map { if (it.id == z.id) z else it })
    @Synchronized
    fun deleteZikr(id: String) {
        saveZikrs(zCache.filter { it.id != id })
        if (id in hzCache) setZikrsHidden(listOf(id), false)
        if (AppPrefs.zikrSourceHidden(id)) AppPrefs.setZikrSourceHidden(id, false)   // don't leave a stale per-zikr pref behind
    }

    /** Takes a zikr out of its folder (it stays saved as "Anytime"). */
    @Synchronized
    fun unfile(id: String) = saveZikrs(zCache.map { if (it.id == id) it.copy(folderId = null) else it })

    /** Reorders the zikrs of one folder; other azkar keep their relative position. */
    @Synchronized
    fun reorderFolder(folderId: String, orderedIds: List<String>) {
        val all = zCache
        val byId = all.associateBy { it.id }
        val queue = orderedIds.mapNotNull { byId[it] }.toMutableList()
        saveZikrs(all.map { if (it.folderId == folderId && queue.isNotEmpty()) queue.removeAt(0) else it })
    }

    // ---------- Folders ----------
    fun folders(): List<Folder> = fCache
    fun folder(id: String): Folder? = fCache.firstOrNull { it.id == id }

    @Synchronized
    fun addFolder(name: String, icon: String? = null, parent: String? = null): Folder {
        val f = Folder(UUID.randomUUID().toString(), name, icon?.takeUnless { EmojiRules.isRestricted(it) },
            parent = parent?.takeIf { p -> fCache.any { it.id == p } })
        saveFolders(fCache + f)
        return f
    }

    /** Folders directly inside [parent] (null = the Library's top level). */
    fun childFolders(parent: String?): List<Folder> = FolderTree.children(fCache, parent)

    /** Ids of the folders that have something to read: at least one zikr of their own that isn't hidden. */
    private fun foldersWithAzkar(): Set<String> {
        val hidden = hzCache
        return zCache.mapNotNullTo(HashSet()) { z -> z.folderId?.takeIf { z.id !in hidden } }
    }

    /** The folder's name after the folders it sits in («الْيَوْمُ وَاللَّيْلَةُ ‹ أذكار الصباح»), for pickers. */
    fun folderPath(id: String): String = FolderTree.path(fCache, id).ifEmpty { folderName(id) }

    /** Folders a widget can show, in Library order. Parent folders that only hold other folders are left out. */
    fun readableFolders(): List<Folder> = FolderTree.readable(fCache, foldersWithAzkar())

    /**
     * The folder a widget set to [key] actually reads: [key] itself, or, when it is a parent folder with no azkar of its
     * own, the first folder inside it that has some. A deleted folder's azkar were moved to "Anytime", so that is read.
     */
    fun readableFolder(key: String): String {
        if (key == ANYTIME || key == Tracking.ALL || key.startsWith("zikr:")) return key
        // Only once the content is loaded: before that every folder looks deleted.
        if (folder(key) == null) return if (initResult?.isCompleted == true) ANYTIME else key
        return FolderTree.firstReadable(fCache, key, foldersWithAzkar())
    }

    /** Where [id] may be moved: null (top level) and every folder that isn't [id] itself or inside it. */
    fun moveTargets(id: String): List<Pair<Folder, Int>> {
        val blocked = FolderTree.subtree(fCache, id)
        return FolderTree.flatten(fCache).filter { it.first.id !in blocked }
    }

    /** Puts folder [id] inside [parent] (null = top level). Refused when that would put a folder inside itself. */
    @Synchronized
    fun moveFolderTo(id: String, parent: String?): Boolean {
        if (parent != null && (parent in FolderTree.subtree(fCache, id) || fCache.none { it.id == parent })) return false
        saveFolders(fCache.map { if (it.id == id) it.copy(parent = parent) else it })
        return true
    }

    @Synchronized
    fun renameFolder(id: String, name: String) = saveFolders(fCache.map { if (it.id == id) it.copy(name = name) else it })
    @Synchronized
    fun setFolderIcon(id: String, icon: String?) = saveFolders(
        fCache.map { if (it.id == id) it.copy(icon = icon?.takeUnless { e -> EmojiRules.isRestricted(e) }) else it }
    )

    /** One time per start: folders that already use a people/animal emoji fall back to the default icon. */
    private fun sanitizeIcons() {
        if (fCache.any { it.icon != null && EmojiRules.isRestricted(it.icon) }) {
            saveFolders(fCache.map { if (it.icon != null && EmojiRules.isRestricted(it.icon)) it.copy(icon = null) else it })
        }
    }

    @Synchronized
    fun moveFolder(id: String, d: Int) {
        val l = fCache.toMutableList()
        val i = l.indexOfFirst { it.id == id }
        val j = i + d
        if (i < 0 || j !in l.indices) return
        val t = l[i]; l[i] = l[j]; l[j] = t
        saveFolders(l)
    }

    fun folderIndex(id: String) = fCache.indexOfFirst { it.id == id }

    /** The Library / My azkar order, as dragged in Customize; folders missing from [ids] keep their place at the end. */
    @Synchronized
    fun setFolderOrder(ids: List<String>) {
        val byId = fCache.associateBy { it.id }
        val ordered = ids.mapNotNull { byId[it] }
        val rest = fCache.filter { it.id !in ids }
        if (ordered + rest != fCache) saveFolders(ordered + rest)
    }

    /** Deletes the folder; its azkar stay saved as "Anytime" and reminders pointing at it just open the app. */
    @Synchronized
    fun deleteFolder(id: String) {
        val up = folder(id)?.parent        // folders inside it move up to where it was
        val nextFolders = fCache.filter { it.id != id }.map { if (it.parent == id) it.copy(parent = up) else it }
        val nextZikrs = zCache.map { if (it.folderId == id) it.copy(folderId = null) else it }
        val nextSchedules = sCache.map { if (it.open == id) it.copy(open = null) else it }
        saveContent(nextFolders, nextZikrs, nextSchedules)
        setHomeOrder(homeOrder().filter { it != id })
        setHidden(hidden() - id)
        AppPrefs.clearPosition(id)
        AppPrefs.clearResetRule(id)
        Tracking.setTracked(id, false)
    }

    fun folderName(key: String?): String =
        key?.let { folder(it)?.name } ?: appCtx.getString(R.string.anytime)

    fun isDefaultFolder(key: String?) = key != null && key in DefaultFolders.BUILT_IN

    // ---------- Import / export ----------
    suspend fun importAllAsync(p: ImportJson.Parsed.Ok): ImportMerge.Summary {
        val (base, baseGeneration) = synchronized(this) {
            Pair(ImportMerge.State(fCache, zCache, sCache), cacheGeneration)
        }
        repository.awaitPendingWrites()
        val (ns, sum) = ImportMerge.apply(base, p) { UUID.randomUUID().toString() }
        val next = AzkarContent(ns.folders, ns.zikrs, ns.schedules)
        repository.replaceAllAsync(next)
        val published = synchronized(this) {
            if (cacheGeneration != baseGeneration) {
                false
            } else {
                fCache = next.folders
                zCache = next.zikrs
                sCache = next.schedules
                cacheGeneration++
                true
            }
        }
        if (!published) {
            // The user edited something while the import ran: the database now holds the import (plus any edit
            // written after it), so reload the caches from it instead of keeping a snapshot that no longer matches.
            repository.awaitPendingWrites()
            synchronized(this) {
                fCache = repository.folders()
                zCache = repository.zikrs()
                sCache = repository.schedules()
                cacheGeneration++
            }
        }
        notifyWidgets()
        sp.edit().putBoolean(K_SCHEDULES_INITIALIZED, true).apply()
        val sp2 = p.settings?.arabicSp ?: p.settings?.arabicSize?.let { ReaderPrefs.spFromOldIndex(it) }
        sp2?.let { AppPrefs.setArabicSp(it) }
        p.settings?.notificationsOn?.let { AppPrefs.setNotificationsOn(it) }
        p.settings?.prayerDelays?.forEach { (id, minutes) -> AppPrefs.setSessionDelayMinutes(id, minutes) }
        p.settings?.nudgeOn?.let { AppPrefs.setNudgeOn(it) }
        p.settings?.nudgeMinutes?.let { AppPrefs.setNudgeLeadMinutes(it) }
        p.settings?.calcMethod?.let { AppPrefs.setCalcMethod(it) }
        p.settings?.asrHanafi?.let { AppPrefs.setAsrHanafi(it) }
        // Rules follow their reminder / folder: same id if it kept it, else the id the merge gave it.
        // Only reminders this import added get a rule: one that already existed keeps its own setting.
        p.settings?.reminderRules?.forEach { (id, raw) ->
            val target = sum.reminderIds[id] ?: return@forEach
            com.azkar.app.reminders.TimeRule.decode(raw)?.let { r -> AppPrefs.setReminderRule(target, r) }
        }
        p.settings?.resetRules?.forEach { (id, raw) ->
            (sum.folderIds[id] ?: id).takeIf { folder(it) != null }?.let { AppPrefs.setResetRuleRaw(it, raw) }
        }
        restoreHiddenAndHome(p, sum)
        // Tracked folders follow their folder: same id if it kept it, else the id the merge gave it.
        p.tracking?.let { t ->
            Tracking.restore(t.folders, t.history) { fileId -> (sum.folderIds[fileId] ?: fileId).takeIf { folder(it) != null } }
        }
        return sum
    }

    /**
     * After an import: azkar the file marks hidden are hidden again (matched by folder and text, since the merge gives
     * them new ids), and the file's Home order and hidden folders apply to the folders it holds. Folders that are only
     * in this app keep their place after them.
     */
    private fun restoreHiddenAndHome(p: ImportJson.Parsed.Ok, sum: ImportMerge.Summary) {
        fun mapped(fileId: String) = (sum.folderIds[fileId] ?: fileId).takeIf { folder(it) != null }
        val hide = HashSet<String>()
        fun hideMatching(folderId: String?, items: List<ImportJson.Item>) {
            val texts = items.filter { it.hidden }.mapTo(HashSet()) { it.text }
            if (texts.isEmpty()) return
            zCache.forEach { z -> if (z.folderId == folderId && z.arabic in texts) hide += z.id }
        }
        p.folders.forEach { f -> f.id?.let { mapped(it) }?.let { hideMatching(it, f.items) } }
        hideMatching(null, p.unfiled)
        if (hide.isNotEmpty()) setZikrsHidden(hide, true)

        val s = p.settings ?: return
        s.homeOrder?.let { order ->
            val ids = order.mapNotNull { mapped(it) }.distinct()
            if (ids.isNotEmpty()) setHomeOrder(ids + homeOrder().filter { it !in ids })
        }
        s.homeHidden?.let { fileHidden ->
            val inFile = p.folders.mapNotNull { f -> f.id?.let { mapped(it) } }.toSet()
            val nowHidden = fileHidden.mapNotNull { mapped(it) }.toSet()
            setHidden(hidden() - inFile + nowHidden)
        }
    }

    /** Restores the retained pre-Room content only when Room is still completely empty. */
    // commit(), not apply(): migration markers must be on disk before the next step runs (off the main thread).
    @android.annotation.SuppressLint("ApplySharedPref")
    suspend fun recoverMigrationBackup(): Boolean {
        if (repository.folderCount() != 0 || repository.zikrCount() != 0 || repository.scheduleCount() != 0) return false
        val raw = sp.getString(K_ROOM_MIGRATION_BACKUP, null) ?: return false
        val backup = try { JSONObject(raw) } catch (_: Exception) { return false }
        val legacy = try {
            LegacyContent(
                LegacyJson.parseZikrs(backup.optString("zikrs", "[]")),
                LegacyJson.parseFolders(backup.optString("folders", "[]")),
                LegacyJson.parseSchedules(backup.optString("schedules", "[]"))
            )
        } catch (_: Exception) {
            return false
        }
        if (!legacy.isValid()) return false
        val restored = RoomMigration.importIfEmpty(
            repository,
            RoomMigration.LegacyData(legacy.folders, legacy.zikrs, legacy.schedules)
        )
        if (restored) {
            synchronized(this) {
                fCache = legacy.folders
                zCache = legacy.zikrs
                sCache = legacy.schedules
                cacheGeneration++
            }
            notifyWidgets()
            sp.edit()
                .putBoolean(K_ROOM_MIGRATION_VERIFIED, true)
                .putBoolean(K_SCHEDULES_INITIALIZED, true)
                .commit()
        }
        return restored
    }

    suspend fun exportJsonAsync(): String = withContext(Dispatchers.Default) {
        ExportJson.build(
            ImportMerge.State(fCache, zCache, sCache), AppPrefs.arabicSize(), AppPrefs.notificationsOn(), AppPrefs.arabicSp(),
            sessionDelays = listOf("m", "e", "s").associateWith { AppPrefs.sessionDelayMinutes(it) },
            nudgeOn = AppPrefs.nudgeOn(), nudgeMinutes = AppPrefs.nudgeLeadMinutes(),
            tracking = Tracking.toJson(),
            calcMethod = AppPrefs.calcMethod(), asrHanafi = AppPrefs.asrHanafi(),
            reminderRules = AppPrefs.reminderRules(), resetRules = AppPrefs.resetRules(),
            hiddenZikrs = hzCache, homeOrder = homeOrder(), homeHidden = hidden()
        )
    }

    /** One folder and its azkar only, in the same format, so it can be shared or imported elsewhere. */
    suspend fun exportFolderJsonAsync(folderId: String): String = withContext(Dispatchers.Default) {
        val folder = fCache.firstOrNull { it.id == folderId } ?: error("Folder no longer exists")
        ExportJson.folder(folder, zCache.filter { it.folderId == folderId })
    }

    // ---------- Home customisation ----------
    val defaultOrder: List<String> get() = fCache.map { it.id }

    fun homeOrder(): List<String> = home.order(defaultOrder)
    fun setHomeOrder(order: List<String>) = home.setOrder(order)
    fun homeStyle(): String = home.style()
    fun setHomeStyle(style: String) = home.setStyle(style)
    fun hidden(): Set<String> = home.hidden()
    fun setHidden(set: Set<String>) = home.setHidden(set)
    /** Resets the order; built-in folders that are not meant for Home are hidden again. */
    fun resetHome() =
        home.reset(fCache.map { it.id }.filter { DefaultFolders.isBuiltIn(it) && it !in DefaultFolders.ON_HOME }.toSet())

    // ---------- Per-folder reading position ----------
    fun rememberPosition(folderId: String) = folder(folderId)?.remember == true

    @Synchronized
    fun setFolderRemember(id: String, on: Boolean) {
        saveFolders(fCache.map { if (it.id == id) it.copy(remember = on) else it })
        if (!on) AppPrefs.clearPosition(id)          // old progress must never leak back in
    }

    fun hiddenZikrs(): Set<String> = hzCache

    /** Hidden zikr ids as they change; SharedPreferences-backed, so not part of the Room content flow. */
    val hiddenZikrsFlow: StateFlow<Set<String>> get() = home.hiddenZikrs

    fun setZikrsHidden(ids: kotlin.collections.Collection<String>, hide: Boolean) = home.setZikrsHidden(ids, hide)


    // ---------- Notification schedules ----------
    fun schedules(): List<Schedule> = sCache
    fun schedule(id: String): Schedule? = sCache.firstOrNull { it.id == id }
    fun newScheduleId(): String = UUID.randomUUID().toString()

    @Synchronized
    fun upsertSchedule(s: Schedule) {
        saveSchedules(if (sCache.any { it.id == s.id }) sCache.map { if (it.id == s.id) s else it } else sCache + s)
    }

    @Synchronized
    fun deleteSchedule(id: String) {
        saveSchedules(sCache.filter { it.id != id })
        AppPrefs.setReminderRule(id, null)
    }

    // ---------- Reader content ----------
    fun readerItems(key: String): List<ReaderItem> {
        if (key.startsWith("zikr:")) {
            return zikr(key.removePrefix("zikr:"))?.let { listOf(ReaderItem(it.arabic, it.repeat, it.id, it.title, it.titlePos, it.note, it.source, it.titleBelow)) } ?: emptyList()
        }
        val src = if (key == ANYTIME) zCache.filter { it.folderId == null } else zikrsIn(key)
        return Visibility.visible(src, hzCache).map { ReaderItem(it.arabic, it.repeat, it.id, it.title, it.titlePos, it.note, it.source, it.titleBelow) }
    }

    fun readerKey(z: Zikr): String = z.folderId ?: ANYTIME

    fun readerIndex(z: Zikr): Int {
        val src = if (z.folderId == null) zCache.filter { it.folderId == null } else zikrsIn(z.folderId)
        return Visibility.readerIndex(src, hzCache, z.id).coerceAtLeast(0)
    }
}