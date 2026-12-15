package com.azkar.app.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * The built-in azkar as a new install gets them: assets/library.json, the finished result of every [LibraryUpgrade]
 * step, in the same format as a backup. LibraryUpgradeTest checks that the file still equals that result.
 */
object FirstLibrary {
    /**
     * The state [file] describes. Folders are taken exactly as listed: an import would join two that share a name, as
     * the topic folders inside «فوائد وتنبيهات» do. The user's [schedules] are kept.
     */
    fun build(file: ImportJson.Parsed.Ok, schedules: List<Schedule>, newId: () -> String): LibraryState {
        val zikrs = ArrayList<Zikr>()
        val hidden = LinkedHashSet<String>()
        val folders = file.folders.map { f ->
            val id = f.id ?: newId()
            f.items.forEach { item ->
                val z = Zikr(newId(), item.text, item.note, item.count, id, item.title, item.titlePos, item.source, item.titleBelow)
                zikrs += z
                if (item.hidden) hidden += z.id
            }
            Folder(id, f.name, f.icon, f.remember, f.parent)
        }
        return LibraryState(
            folders, zikrs, schedules,
            file.settings?.homeOrder.orEmpty(), file.settings?.homeHidden.orEmpty().toSet(), hidden
        )
    }

    /** [state] as the text of library.json. */
    fun write(state: LibraryState): String {
        val content = ImportMerge.State(state.folders, state.zikrs, emptyList())
        val root = JSONObject(ExportJson.build(content, arabicSize = 1, notificationsOn = true, hiddenZikrs = state.hiddenZikrs))
        root.remove("reminders")
        root.put("settings", JSONObject()
            .put("homeOrder", JSONArray(state.savedHomeOrder))
            .put("homeHidden", JSONArray(state.hiddenFolders.toList())))
        return root.toString()
    }
}
