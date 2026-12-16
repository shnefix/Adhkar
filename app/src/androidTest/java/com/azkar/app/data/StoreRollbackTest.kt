package com.azkar.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Puts its own sample data into [Store], which is one object for the whole test run: it waits for the app's own startup
 * first (which would otherwise write over the sample), and gives the app's data and settings back afterwards.
 */
@RunWith(AndroidJUnit4::class)
class StoreRollbackTest {
    private lateinit var context: Context
    private lateinit var dao: ControlledDao
    private lateinit var repository: AzkarRepository
    private lateinit var savedFields: Map<String, Any?>
    private lateinit var savedSettings: Map<String, Any?>

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        Store.init(context)
        Store.awaitReady()
        savedFields = REPLACED_FIELDS.associateWith { field<Any?>(it) }
        savedSettings = context.getSharedPreferences("azkar", Context.MODE_PRIVATE).all.toMap()
        context.getSharedPreferences("azkar", Context.MODE_PRIVATE).edit().clear().commit()
        dao = ControlledDao()
        repository = AzkarRepository(dao)
        repository.replaceAllAsync(initialContent)
        installStoreSnapshot(initialContent)
    }

    @After
    fun tearDown() {
        if (!::savedSettings.isInitialized) return   // startup failed: nothing was replaced
        savedFields.forEach { (name, value) -> setField(name, value) }
        field<AtomicBoolean>("widgetRefreshPending").set(false)
        context.getSharedPreferences("azkar", Context.MODE_PRIVATE).edit().clear().apply {
            savedSettings.forEach { (key, value) ->
                @Suppress("UNCHECKED_CAST")
                when (value) {
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                    is Set<*> -> putStringSet(key, value as Set<String>)
                }
            }
        }.commit()
    }

    @Test
    fun failedStoreWriteRollsBackCacheAndKeepsRoomConsistent() = runBlocking {
        dao.failNext = true

        Store.addFolder("Failed")
        // The simulated failure is rethrown by design (see RoomMigrationTest); only wait for it here.
        runCatching { repository.awaitPendingWrites() }

        assertEquals(initialContent.folders, Store.folders())
        assertEquals(initialContent, repository.loadContent())
    }

    @Test
    fun failedOlderWriteDoesNotRollbackNewerMutation() = runBlocking {
        dao.failNext = true

        Store.addFolder("Older")
        Store.addFolder("Newer")
        repository.awaitPendingWrites()

        val expected = listOf(
            initialContent.folders.single(),
            Store.folders().first { it.name == "Older" },
            Store.folders().first { it.name == "Newer" }
        )
        assertEquals(expected, Store.folders())
        assertEquals(AzkarContent(expected, emptyList(), emptyList()), repository.loadContent())
    }

    private fun installStoreSnapshot(content: AzkarContent) {
        setField("sp", context.getSharedPreferences("azkar", Context.MODE_PRIVATE))
        setField("appCtx", context)
        setField("repository", repository)
        setField("zCache", content.zikrs)
        setField("fCache", content.folders)
        setField("sCache", content.schedules)
        setField("cacheGeneration", 0L)
        // These are final fields: newer Android runtimes refuse to replace them, so change their value instead.
        field<AtomicBoolean>("widgetRefreshPending").set(true)
        field<AtomicBoolean>("initStarted").set(true)
        setField("initResult", kotlinx.coroutines.CompletableDeferred(Result.success(Unit)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(name: String): T = Store::class.java.getDeclaredField(name).run {
        isAccessible = true
        get(Store) as T
    }

    private fun setField(name: String, value: Any?) {
        Store::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(Store, value)
        }
    }

    private class ControlledDao : AzkarDao {
        private var folders = emptyList<FolderEntity>()
        var failNext = false

        override fun observeFolders(): Flow<List<FolderEntity>> = emptyFlow()
        override fun observeZikrs(): Flow<List<ZikrEntity>> = emptyFlow()
        override fun observeSchedules(): Flow<List<ScheduleEntity>> = emptyFlow()
        override suspend fun getFoldersOnce() = folders
        override suspend fun getZikrsOnce() = emptyList<ZikrEntity>()
        override suspend fun getSchedulesOnce() = emptyList<ScheduleEntity>()
        override suspend fun deleteFolders() = Unit
        override suspend fun deleteZikrs() = Unit
        override suspend fun deleteSchedules() = Unit
        override suspend fun insertFolders(folders: List<FolderEntity>) {
            this.folders = folders
        }
        override suspend fun insertZikrs(zikrs: List<ZikrEntity>) = Unit
        override suspend fun insertSchedules(schedules: List<ScheduleEntity>) = Unit
        override suspend fun upsertFolders(folders: List<FolderEntity>) {
            val byId = folders.associateBy { it.id }
            this.folders = (this.folders.filter { it.id !in byId } + folders).sortedBy { it.position }
        }
        override suspend fun upsertZikrs(zikrs: List<ZikrEntity>) = Unit
        override suspend fun upsertSchedules(schedules: List<ScheduleEntity>) = Unit
        override suspend fun deleteFoldersById(ids: List<String>) {
            folders = folders.filter { it.id !in ids }
        }
        override suspend fun deleteZikrsById(ids: List<String>) = Unit
        override suspend fun deleteSchedulesById(ids: List<String>) = Unit
        override suspend fun applyChanges(c: ContentChanges) {
            if (failNext) {
                failNext = false
                error("simulated Room write failure")
            }
            super.applyChanges(c)
        }
        override suspend fun replaceAllAsync(
            folders: List<FolderEntity>,
            zikrs: List<ZikrEntity>,
            schedules: List<ScheduleEntity>
        ) {
            if (failNext) {
                failNext = false
                error("simulated Room write failure")
            }
            this.folders = folders
        }
    }

    private companion object {
        /** The fields of [Store] that [installStoreSnapshot] replaces. */
        val REPLACED_FIELDS = listOf("sp", "appCtx", "repository", "zCache", "fCache", "sCache", "cacheGeneration", "initResult")

        val initialContent = AzkarContent(
            folders = listOf(Folder("initial", "Initial")),
            zikrs = emptyList(),
            schedules = emptyList()
        )
    }
}
