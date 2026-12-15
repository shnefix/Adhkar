package com.azkar.app.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.azkar.app.R
import com.azkar.app.data.Store
import com.azkar.app.data.Tracking
import com.azkar.app.widgets.NewWidgetRenderer
import com.azkar.app.widgets.WidgetModel
import com.azkar.app.widgets.WidgetStore
import com.azkar.app.widgets.WidgetStyle
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The settings under the preview: what the widget shows, its design and look, and what it does. Each builder adds its
 * cards to a column. [onConfig] and [onLook] change the widget being edited; [onLook]'s first argument is false while
 * a slider is being dragged, so the slider is not recreated under the finger.
 */
internal class WidgetEditorCards(
    private val ctx: Context,
    private val onConfig: ((WidgetStore.Config) -> WidgetStore.Config) -> Unit,
    private val onLook: (rebuild: Boolean, (WidgetStore.Appearance) -> WidgetStore.Appearance) -> Unit
) {
    /** Widget id -> whether its custom refresh interval is typed in hours. */
    private val customHours = HashMap<Int, Boolean>()

    fun refreshText(minutes: Int): String =
        if (minutes in REFRESH_PRESETS) presetLabel(minutes) else formatInterval(ctx, minutes)

    /** Design A's folder control: one row showing the current folder; a tap opens the list. */
    private fun <T> folderPicker(title: String, options: List<Pair<T, String>>, selected: T?, onSelect: (T) -> Unit): View {
        val current = options.firstOrNull { it.first == selected }?.second ?: options.firstOrNull()?.second ?: ""
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = "$title: $current"
            background = editorShape(EditorColors.Chip, 18f, ctx, EditorColors.Border)
            val pad = Ui.pxi(ctx, 16f)
            setPadding(pad, 0, pad, 0)
            minimumHeight = Ui.pxi(ctx, 52f)
            addView(editorText(ctx, current, 16f, EditorColors.Text).apply {
                textDirection = View.TEXT_DIRECTION_LOCALE
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_chev_dn_2p25)
                imageTintList = android.content.res.ColorStateList.valueOf(EditorColors.Muted)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(Ui.pxi(ctx, 18f), Ui.pxi(ctx, 18f)))
            setOnClickListener {
                // Folder ids: the same searchable sheet as choosing a folder for a new zikr.
                @Suppress("UNCHECKED_CAST")
                if (options.all { it.first is String }) {
                    val opts = options as List<Pair<String, String>>
                    FolderSheet.pick(ctx, title, emptyList(), opts, selected as String?) { picked -> picked?.let { onSelect(it as T) } }
                    return@setOnClickListener
                }
                val checked = options.indexOfFirst { it.first == selected }
                AlertDialog.Builder(ctx)
                    .setTitle(title)
                    .setSingleChoiceItems(options.map { it.second }.toTypedArray(), checked) { d, which ->
                        d.dismiss()
                        onSelect(options[which].first)
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
    }

    /**
     * Adds a settings group as a flat section: no box, a small caps title, and a hairline between sections.
     * [card] comes from [sectionCard], whose first child is the title.
     */
    private fun LinearLayout.addCard(card: View) {
        val ctx = context
        if (childCount > 0) addView(divider(ctx), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.pxi(ctx, 1f)))
        if (card is LinearLayout) {
            card.background = null
            card.setPadding(0, Ui.pxi(ctx, 20f), 0, Ui.pxi(ctx, 20f))
            (card.getChildAt(0) as? TextView)?.apply {
                textSize = 11f
                isAllCaps = true
                letterSpacing = if (ctx.resources.configuration.locales[0].language == "ar") 0f else 0.14f
                setTextColor(EditorColors.Muted)
            }
        }
        addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun content(item: PlacedWidget, column: LinearLayout) {
        if (item.family?.tracking == true) {
            // Tracking widgets follow every tracked folder together, or one of them.
            val tracked = Tracking.tracked()
            val selectedFolder = item.config.folder.takeIf { it in tracked } ?: Tracking.ALL
            val card = sectionCard(ctx, ctx.getString(R.string.tracking))
            card.addSpaced(folderPicker(ctx.getString(R.string.tracking), listOf(Tracking.ALL to ctx.getString(R.string.widget_all_tracked)) + tracked.map { it to Store.folderName(it) }, selectedFolder) { id ->
                onConfig { cfg -> cfg.copy(folder = id) }
            })
            column.addCard(card)
            return
        }
        // The morning & evening designs always read those two folders; their own folder is only a fallback.
        val sessions = item.family?.name?.startsWith("D_") == true
        if (sessions) {
            val note = sectionCard(ctx, ctx.getString(R.string.folder))
            note.addSpaced(infoNote(ctx, ctx.getString(R.string.editor_sessions_note)), 12f)
            column.addCard(note)
        }
        val folder = sectionCard(ctx, ctx.getString(if (sessions) R.string.editor_other_folder else R.string.folder))
        // Only folders with azkar of their own: a parent folder would leave the widget empty. The widget's current
        // folder stays listed even when it is empty, so the row never names a folder the widget isn't on.
        val options = Store.readableFolders().map { it.id to Store.folderPath(it.id) }.toMutableList()
        if (Store.zikrs().any { it.folderId == null }) options += Store.ANYTIME to ctx.getString(R.string.anytime)
        // Never list a parent folder, even one the widget was set to earlier: show the folder it actually reads.
        val current = Store.readableFolder(item.config.folder)
        if (options.none { it.first == current } && Store.childFolders(current).isEmpty())
            options.add(0, current to Store.folderName(current))
        if (options.size <= MAX_FOLDER_ROWS) {
            // A short list is shown in full: name, path and today's progress for each folder.
            val list = verticalColumn(ctx)
            options.forEachIndexed { i, (id, path) ->
                if (i > 0) list.addView(divider(ctx), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.pxi(ctx, 1f)))
                val name = if (id == Store.ANYTIME) ctx.getString(R.string.anytime) else Store.folderName(id)
                val today = try { WidgetModel.today(id) } catch (e: Exception) { null }
                list.addView(folderRow(ctx, name, path, today?.done, today?.n, id == current) {
                    if (id != current) onConfig { cfg -> cfg.copy(folder = id) }
                })
            }
            folder.addSpaced(list, 6f)
        } else {
            folder.addSpaced(folderPicker(ctx.getString(R.string.folder), options, current) { id ->
                onConfig { cfg -> cfg.copy(folder = id) }
            })
        }
        folder.addSpaced(editorText(ctx, ctx.getString(R.string.editor_folder_hint), 12f, EditorColors.Muted), 8f)
        column.addCard(folder)
        // The OLED designs do not draw a counter toggle (NewWidgetRenderer ignores Appearance).
        if (item.family == null) {
            val counter = sectionCard(ctx, ctx.getString(R.string.widget_counter))
            counter.addSpaced(toggleRow(ctx, ctx.getString(R.string.show_counter), null,
                item.config.appearance.showCounter) { on -> onLook(true) { it.copy(showCounter = on) } })
            column.addCard(counter)
        }
    }

    fun style(item: PlacedWidget, column: LinearLayout) {
        val styles = WidgetStyle.values().filter { item.kind in it.offered }
        val card = sectionCard(ctx, ctx.getString(R.string.widget_design))
        card.addSpaced(chipGroup(ctx, styles.map { it to ctx.getString(it.label) }, item.config.style) { s ->
            onConfig { cfg -> cfg.copy(style = s) }
        })
        column.addCard(card)
    }

    fun look(item: PlacedWidget, column: LinearLayout) {
        val a = item.config.appearance
        val typography = sectionCard(ctx, ctx.getString(R.string.typography))
        typography.addSpaced(valueRow(ctx, ctx.getString(R.string.arabic_font), "Amiri"))
        typography.addSpaced(sliderRow(ctx, ctx.getString(R.string.font_size_label), 14, 40, a.fontSizeSp.roundToInt().coerceIn(14, 40), { ctx.getString(R.string.text_size_sp, it) }) { v ->
            onLook(false) { it.copy(fontSizeSp = v.toFloat()) }
        })
        typography.addSpaced(sliderRow(ctx, ctx.getString(R.string.line_height_label), 10, 20, (a.lineHeight * 10).roundToInt().coerceIn(10, 20),
            { String.format(Locale.US, "%.1f", it / 10f) }) { v ->
            onLook(false) { it.copy(lineHeight = v / 10f) }
        })
        typography.addSpaced(valueRow(ctx, ctx.getString(R.string.alignment)))
        typography.addSpaced(segmented(ctx, listOf(ctx.getString(R.string.start), ctx.getString(R.string.center), ctx.getString(R.string.end)), a.alignment) { i ->
            onLook(true) { it.copy(alignment = i) }
        }, 10f)
        column.addCard(typography)

        val colors = sectionCard(ctx, ctx.getString(R.string.widget_colors))
        colors.addSpaced(colorRow(ctx, ctx.getString(R.string.text_color), EditorTextColors, a.textColor) { c ->
            onLook(true) { it.copy(textColor = c) }
        })
        colors.addSpaced(colorRow(ctx, ctx.getString(R.string.background_color), EditorBgColors, a.backgroundColor) { c ->
            onLook(true) { it.copy(backgroundColor = c) }
        })
        colors.addSpaced(sliderRow(ctx, ctx.getString(R.string.corner_radius), 8, 32, a.cornerRadiusDp.roundToInt().coerceIn(8, 32), { ctx.getString(R.string.dp_value, it) }) { v ->
            onLook(false) { it.copy(cornerRadiusDp = v.toFloat()) }
        })
        column.addCard(colors)
    }

    private fun presetLabel(minutes: Int) = when (minutes) {
        0 -> ctx.getString(R.string.refresh_manual)
        15, 30 -> ctx.getString(R.string.interval_min, minutes)
        60 -> ctx.getString(R.string.refresh_hourly)
        360 -> ctx.resources.getQuantityString(R.plurals.interval_hours, 6, 6)
        else -> ctx.getString(R.string.daily)
    }

    fun behavior(item: PlacedWidget, column: LinearLayout) {
        val a = item.config.appearance
        // OLED designs: a tap always adds one, so the tap-action card only exists for the old widgets.
        if (item.family == null) {
            val tap = sectionCard(ctx, ctx.getString(R.string.tap_action))
            tap.addSpaced(chipGroup(ctx, WidgetStore.TapAction.values().map { it to tapLabel(it) }, a.tapAction) { action ->
                onLook(true) { it.copy(tapAction = action) }
            })
            column.addCard(tap)
        } else {
            val tap = sectionCard(ctx, ctx.getString(R.string.editor_tap_title))
            tap.addSpaced(infoNote(ctx, ctx.getString(R.string.editor_tap_note)), 12f)
            column.addCard(tap)
        }

        val presets = REFRESH_PRESETS
        val minutes = a.refreshMinutes
        val refresh = sectionCard(ctx, ctx.getString(R.string.refresh))
        refresh.addSpaced(chipGroup(ctx, presets.map { it to presetLabel(it) }, minutes.takeIf { it in presets }) { m ->
            // A preset decides its own unit; a unit left over from the custom box would show 15 min as "0 hours".
            customHours.remove(item.id)
            onLook(true) { it.copy(refreshMinutes = m) }
        })
        // Hours only make sense from one hour up.
        val hours = minutes >= 60 && (customHours[item.id] ?: (minutes % 60 == 0))
        val active = minutes > 0 && minutes !in presets
        refresh.addSpaced(customIntervalBox(ctx, minutes, hours, active) { m, h ->
            customHours[item.id] = h
            onLook(true) { it.copy(refreshMinutes = m) }
        })
        column.addCard(refresh)
    }

    private fun tapLabel(action: WidgetStore.TapAction) = when (action) {
        WidgetStore.TapAction.INCREMENT -> ctx.getString(R.string.increment_counter)
        WidgetStore.TapAction.OPEN_APP -> ctx.getString(R.string.open_app)
        WidgetStore.TapAction.OPEN_READER -> ctx.getString(R.string.open_reader)
        WidgetStore.TapAction.NEXT_ZIKR -> ctx.getString(R.string.next_zikr)
    }
}

internal fun verticalColumn(ctx: Context) = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

private val REFRESH_PRESETS = listOf(0, 15, 30, 60, 360, 1440)
/** Up to this many folders are listed as rows; more open the searchable folder sheet instead. */
private const val MAX_FOLDER_ROWS = 7
