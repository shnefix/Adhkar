package com.azkar.app.data

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

/**
 * Home layout (folder order, hidden folders) and the azkar hidden from reading. SharedPreferences only,
 * no Room content, so it can be tested on its own. [Store] owns one and keeps its old functions as thin wrappers.
 */
class HomePrefs {
    private lateinit var sp: SharedPreferences

    // Parsed once, then kept in step by the setters (Home renders read them often).
    @Volatile private var savedOrderCache: List<String>? = null
    @Volatile private var hiddenCache: Set<String>? = null
    private val hiddenZikrState = MutableStateFlow<Set<String>>(emptySet())

    /** Hidden zikr ids as they change. */
    val hiddenZikrs: StateFlow<Set<String>> = hiddenZikrState.asStateFlow()

    fun attach(prefs: SharedPreferences) {
        sp = prefs
        savedOrderCache = null
        hiddenCache = null
    }

    /** Reads the hidden azkar; [Store] calls it during initialization, off the main thread. */
    fun loadHiddenZikrs() {
        hiddenZikrState.value = readIds(K_HIDDEN_ZIKRS)
    }

    private fun readIds(key: String): Set<String> =
        try { LegacyJson.parseIds(sp.getString(key, "[]") ?: "[]") } catch (_: Exception) { emptySet() }

    /** The order as saved; empty when there is none. */
    fun savedOrder(): List<String> = savedOrderCache ?: run {
        (if (sp.contains(K_ORDER)) readIds(K_ORDER).toList() else emptyList()).also { savedOrderCache = it }
    }

    /** The saved order, keeping only folders in [valid]; folders it doesn't know yet follow in [valid]'s order. */
    fun order(valid: List<String>): List<String> = order(savedOrder(), valid)

    fun setOrder(order: List<String>) {
        savedOrderCache = order.toList()
        sp.edit().putString(K_ORDER, JSONArray(order).toString()).apply()
    }

    fun hidden(): Set<String> = hiddenCache ?: readIds(K_HIDDEN).also { hiddenCache = it }

    fun setHidden(set: Set<String>) {
        hiddenCache = set.toSet()
        sp.edit().putString(K_HIDDEN, JSONArray(set.toList()).toString()).apply()
    }

    /** Home look: "tinted" (default, a colour per collection) or "plain". */
    fun style(): String = sp.getString(K_STYLE, STYLE_TINTED) ?: STYLE_TINTED

    fun setStyle(style: String) {
        sp.edit().putString(K_STYLE, style).apply()
    }

    /** Forgets the order; only [hideByDefault] stay hidden. */
    fun reset(hideByDefault: Set<String>) {
        sp.edit().remove(K_ORDER).remove(K_PLACE).apply()   // K_PLACE: the old Top / Mixed / Bottom choice
        savedOrderCache = null
        setHidden(hideByDefault)
    }

    @Synchronized
    fun setZikrsHidden(ids: Collection<String>, hide: Boolean) {
        hiddenZikrState.value = Visibility.apply(hiddenZikrState.value, ids, hide)
        sp.edit().putString(K_HIDDEN_ZIKRS, JSONArray(hiddenZikrState.value.toList()).toString()).apply()
    }

    @Synchronized
    fun replaceHiddenZikrs(ids: Set<String>) {
        hiddenZikrState.value = ids
        sp.edit().putString(K_HIDDEN_ZIKRS, JSONArray(ids.toList()).toString()).apply()
    }

    companion object {
        /** [saved] without the folders that aren't in [valid], then the rest of [valid] in its own order. */
        fun order(saved: List<String>, valid: List<String>): List<String> {
            val validSet = valid.toHashSet()
            val kept = saved.filter { it in validSet }.distinct()
            val keptSet = kept.toHashSet()
            return kept + valid.filter { it !in keptSet }
        }

        const val STYLE_TINTED = "tinted"
        const val STYLE_PLAIN = "plain"
        private const val K_STYLE = "home_style"
        private const val K_ORDER = "home_order"
        private const val K_HIDDEN = "home_hidden"
        private const val K_PLACE = "home_place"   // no longer used; only cleared
        private const val K_HIDDEN_ZIKRS = "hidden_zikrs"
    }
}
