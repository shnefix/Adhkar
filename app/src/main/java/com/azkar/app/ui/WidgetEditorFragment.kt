package com.azkar.app.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.azkar.app.R
import com.azkar.app.data.Store
import com.azkar.app.widgets.WidgetKind
import com.azkar.app.widgets.WidgetModel
import com.azkar.app.widgets.WidgetStore
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class WidgetEditorFragment : Fragment(R.layout.fragment_widget_editor), HandlesOwnInsets {
    private val viewModel: WidgetEditorViewModel by viewModels()
    private var selected: PlacedWidget? = null
    private var activeTab = EditorTab.CONTENT
    private var tabs: List<View> = emptyList()
    private var picker: WidgetPickerDialog? = null
    private var tabsInFamilyMode: Boolean? = null
    private lateinit var pictures: WidgetEditorPictures
    private lateinit var pager: WidgetEditorPager
    private lateinit var cards: WidgetEditorCards

    /** Style holds both the design choice and its look (typography, colors, corners). */
    private enum class EditorTab(val titleRes: Int, val icon: Int) {
        CONTENT(R.string.editor_tab_content, R.drawable.ic_doc_1p75),
        STYLE(R.string.editor_tab_style, R.drawable.ic_palette_1p75),
        BEHAVIOR(R.string.editor_tab_behavior, R.drawable.ic_sliders_1p75)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        EditorColors.load(requireContext())
        Store.init(requireContext())
        pictures = WidgetEditorPictures(requireContext())
        pager = WidgetEditorPager(view, pagerHost(view), pictures)
        cards = WidgetEditorCards(requireContext(), { change -> updateConfig(view, change) }, { rebuild, change -> update(view, rebuild, change) })
        val placed = viewModel.load(requireContext())
        // A bottom-bar tab now: no back arrow.
        view.findViewById<View>(R.id.btn_back).visibility = View.GONE
        bindNav(view, Tab.WIDGETS)
        bindNavInsets(view, view.findViewById(R.id.editor_content))
        view.findViewById<View>(R.id.home_strip).background = HomeStripDrawable(requireContext())
        view.findViewById<View>(R.id.editor_widget_size).background =
            editorShape(EditorColors.Chip, 10f, requireContext(), EditorColors.Border)
        view.findViewById<View>(R.id.btn_choose_widget).setOnClickListener { openPicker() }
        selected = placed.firstOrNull { it.id == viewModel.selectedId() } ?: placed.firstOrNull()
        selected?.let { viewModel.setSelectedId(it.id) }
        activeTab = EditorTab.values().getOrElse(viewModel.activeTab()) { EditorTab.CONTENT }
        pager.bind()
        renderChips(view, placed)
        renderTabs(view)
        render(view)
    }

    private fun pagerHost(view: View) = object : WidgetEditorPager.Host {
        override val alive get() = isAdded
        override val current get() = selected
        override fun placed() = viewModel.load(requireContext())
        override fun hasUnsavedEdit() = selected?.let { viewModel.hasChanges(requireContext(), it.id) } == true
        override fun step(by: Int) = this@WidgetEditorFragment.step(view, by)
        override fun arrived(target: PlacedWidget) {
            selected = target
            viewModel.setSelectedId(target.id)
            renderChips(view, placed())
            render(view)
        }
    }

    private fun openPicker() {
        picker?.release()
        picker = WidgetPickerDialog(requireContext(), viewModel).also { it.show() }
    }

    /** Edits save themselves: each change is written to the home-screen widget shortly after it is made. */
    private val autoSaveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingSaveId: Int? = null
    private val autoSave = Runnable { flushSave() }

    /** Saves [id] after a short pause, so dragging a slider doesn't redraw the widget on every step. */
    private fun scheduleSave(id: Int) {
        if (pendingSaveId != null && pendingSaveId != id) flushSave()
        pendingSaveId = id
        autoSaveHandler.removeCallbacks(autoSave)
        autoSaveHandler.postDelayed(autoSave, AUTO_SAVE_DELAY_MS)
    }

    /** Writes any pending edit to the home screen now. */
    private fun flushSave() {
        autoSaveHandler.removeCallbacks(autoSave)
        val id = pendingSaveId ?: return
        pendingSaveId = null
        val ctx = context ?: return
        if (viewModel.hasChanges(ctx, id)) {
            viewModel.apply(ctx, id)
            pictures.forget(id)
        }
    }

    override fun onPause() {
        flushSave()
        super.onPause()
    }

    /** Saves any pending edit, then runs [go] (moving to another widget). */
    private fun confirmLeave(@Suppress("UNUSED_PARAMETER") view: View, go: () -> Unit) {
        flushSave()
        go()
    }

    private fun render(view: View, rebuildTabContent: Boolean = true) {
        val item = selected ?: run {
            view.findViewById<TextView>(R.id.preview_arabic).setText(R.string.no_widgets_on_home)
            view.findViewById<TextView>(R.id.preview_size).text = ""
            return
        }
        val ctx = requireContext()
        val familyMode = item.family != null
        if (familyMode != tabsInFamilyMode) {
            tabsInFamilyMode = familyMode
            if (activeTab !in visibleTabs()) {
                activeTab = EditorTab.CONTENT
                viewModel.setActiveTab(activeTab.ordinal)
            }
            renderTabs(view)
        }
        val model = WidgetModel.load(ctx, item.id, item.config.folder)
        val appearance = item.config.appearance
        view.findViewById<TextView>(R.id.preview_size).text =
            getString(R.string.editor_live_preview, pictures.gridSize(item), cards.refreshText(item.config.appearance.refreshMinutes))
        view.findViewById<TextView>(R.id.preview_arabic).apply {
            text = model.cur?.arabic ?: getString(R.string.widget_no_azkar)
            textSize = appearance.fontSizeSp
            setTextColor(appearance.textColor.takeIf { it != 0 } ?: ctx.getColor(R.color.widget_editor_gold))
            textAlignment = when (appearance.alignment) {
                0 -> View.TEXT_ALIGNMENT_TEXT_START
                2 -> View.TEXT_ALIGNMENT_TEXT_END
                else -> View.TEXT_ALIGNMENT_CENTER
            }
        }
        view.findViewById<TextView>(R.id.preview_meta).text =
            "${model.folderName} · ${model.shown} / ${model.target}"
        applyPreview(view, item, model)
        if (rebuildTabContent) renderTabContent(view)
        pager.prewarmPeeks()
    }

    /** The thumbnails row under the preview and the page dots in the mini bar; the gold one is being edited. */
    private fun renderChips(view: View, placed: List<PlacedWidget>) {
        renderThumbs(view, placed)
        renderDots(view, view.findViewById(R.id.mini_dots), placed)
        val item = selected
        val name = item?.let { pictures.widgetName(it) } ?: ""
        view.findViewById<TextView>(R.id.mini_title).text = name
        view.findViewById<TextView>(R.id.editor_widget_name).text = name
        view.findViewById<TextView>(R.id.editor_widget_size).apply {
            text = item?.let { pictures.gridSize(it) } ?: ""
            visibility = if (item == null) View.GONE else View.VISIBLE
        }
        val i = placed.indexOfFirst { it.id == item?.id }
        view.findViewById<View>(R.id.mini_prev).alpha = if (i > 0) 1f else 0.3f
        view.findViewById<View>(R.id.mini_next).alpha = if (i in 0 until placed.lastIndex) 1f else 0.3f
    }

    /** One tile per placed widget (tap to edit it), then a dashed tile that adds a widget. */
    private fun renderThumbs(view: View, placed: List<PlacedWidget>) {
        val ctx = requireContext()
        val root = view.findViewById<LinearLayout>(R.id.placed_widgets)
        root.removeAllViews()
        pictures.keepOnlyThumbs(placed.map { it.id }.toSet())
        val gap = Ui.pxi(ctx, 10f)
        var selectedTile: View? = null
        fun tile(on: Boolean, dashed: Boolean = false) = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            val pad = Ui.pxi(ctx, 8f)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(EditorColors.Card)
                cornerRadius = Ui.px(ctx, 16f)
                val stroke = if (on) EditorColors.Gold else EditorColors.Border
                if (dashed) setStroke(Ui.pxi(ctx, 1f), EditorColors.ChipBorder, Ui.px(ctx, 4f), Ui.px(ctx, 3f))
                else setStroke(Ui.pxi(ctx, if (on) 2f else 1f), stroke)
            }
        }
        val lp = { LinearLayout.LayoutParams(Ui.pxi(ctx, 96f), Ui.pxi(ctx, 82f)).also { it.marginEnd = gap } }
        placed.forEachIndexed { index, item ->
            val on = item.id == selected?.id
            val name = pictures.widgetName(item)
            val t = tile(on).apply {
                contentDescription = "$name (${index + 1}/${placed.size})"
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
                    stateDescription = if (on) getString(R.string.active) else null
                addView(ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    pictures.thumbBitmap(item)?.let { setImageBitmap(it) }
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                addView(editorText(ctx, name, 10f, if (on) EditorColors.Gold else EditorColors.Muted, bold = on).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                    it.topMargin = Ui.pxi(ctx, 6f)
                })
                setOnClickListener { select(view, item.id) }
            }
            if (on) selectedTile = t
            root.addView(t, lp())
        }
        root.addView(tile(false, dashed = true).apply {
            contentDescription = getString(R.string.add_widget)
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_plus_2)
                imageTintList = android.content.res.ColorStateList.valueOf(EditorColors.Gold)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(Ui.pxi(ctx, 20f), Ui.pxi(ctx, 20f)))
            addView(editorText(ctx, getString(R.string.editor_add_tile), 11f, EditorColors.Gold, bold = true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                it.topMargin = Ui.pxi(ctx, 6f)
            })
            setOnClickListener { openPicker() }
        }, lp().also { it.marginEnd = 0 })
        // Keep the widget being edited in view.
        selectedTile?.let { t ->
            val scroller = view.findViewById<android.widget.HorizontalScrollView>(R.id.placed_scroll)
            scroller.post {
                val visible = scroller.width - scroller.paddingStart - scroller.paddingEnd
                if (t.left < scroller.scrollX || t.right > scroller.scrollX + visible)
                    scroller.smoothScrollTo((t.left - gap).coerceAtLeast(0), 0)
            }
        }
    }

    private fun renderDots(view: View, root: LinearLayout, placed: List<PlacedWidget>) {
        val ctx = requireContext()
        val before = root.tag as? Int
        root.tag = selected?.id
        root.removeAllViews()
        root.visibility = if (placed.size > 1) View.VISIBLE else View.GONE
        placed.forEachIndexed { index, item ->
            val on = item.id == selected?.id
            val dot = View(ctx).apply {
                background = editorShape(if (on) EditorColors.Gold else ctx.getColor(R.color.widget_editor_border), 3f, ctx)
                contentDescription = (item.family?.let { f -> FAMILY_LABELS[f] }?.let { getString(it) }
                    ?: "${getString(item.config.style.label)} · ${widgetSizeName(ctx, item.kind)}") + " (${index + 1}/${placed.size})"
            }
            // Each dot sits in a 24dp-tall touch box so it can be tapped too.
            val box = FrameLayout(ctx).apply {
                setPadding(Ui.pxi(ctx, 4f), 0, Ui.pxi(ctx, 4f), 0)
                setOnClickListener { select(view, item.id) }
                // The dots are part of the swipe area; a tap still selects.
                pager.touch?.let { setOnTouchListener(it) }
                val wasOn = item.id == before
                val from = Ui.pxi(ctx, if (before == null || before == selected?.id) (if (on) 18f else 6f) else if (wasOn) 18f else 6f)
                val to = Ui.pxi(ctx, if (on) 18f else 6f)
                addView(dot, FrameLayout.LayoutParams(from, Ui.pxi(ctx, 6f), Gravity.CENTER))
                if (from != to) android.animation.ValueAnimator.ofInt(from, to).apply {
                    duration = 260
                    interpolator = android.view.animation.DecelerateInterpolator()
                    addUpdateListener { a -> dot.layoutParams = dot.layoutParams.apply { width = a.animatedValue as Int } }
                    start()
                }
            }
            root.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    /** [direction] 1 = next (slides in from the end), -1 = previous, 0 = no slide. */
    private fun select(view: View, id: Int, direction: Int = 0) {
        if (id == selected?.id) return
        confirmLeave(view) { if (isAdded) switchTo(view, id, direction) }
    }

    private fun switchTo(view: View, id: Int, direction: Int) {
        val placed = viewModel.load(requireContext())
        if (id == selected?.id) return
        val target = placed.firstOrNull { it.id == id } ?: return
        val dir = if (direction != 0) direction else {
            val from = placed.indexOfFirst { it.id == selected?.id }
            if (placed.indexOf(target) > from) 1 else -1
        }
        val card = view.findViewById<View>(R.id.preview_card)
        val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val shift = card.width * 0.35f * dir * (if (rtl) -1 else 1)
        card.animate().cancel()
        // Leave from wherever a drag left the card, always moving away (never back toward the middle).
        val exit = if (Math.abs(card.translationX) > Math.abs(shift)) card.translationX + -shift * 0.5f else -shift
        card.animate().translationX(exit).alpha(0f).setDuration(120)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                if (!isAdded) return@withEndAction
                selected = target
                viewModel.setSelectedId(id)
                renderChips(view, placed)
                render(view)
                card.translationX = shift
                card.animate().translationX(0f).alpha(1f).setDuration(220)
                    .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }.start()
    }

    private fun step(view: View, by: Int) {
        val placed = viewModel.load(requireContext())
        val i = placed.indexOfFirst { it.id == selected?.id }
        placed.getOrNull(i + by)?.let { select(view, it.id, by) }
    }

    private fun renderTabs(view: View) {
        val ctx = requireContext()
        val root = view.findViewById<LinearLayout>(R.id.editor_tabs)
        root.removeAllViews()
        val shownTabs = visibleTabs()
        tabs = shownTabs.mapIndexed { _, tab ->
            val on = tab == activeTab
            val color = if (on) EditorColors.Gold else EditorColors.Muted
            // Icon and label side by side, with a gold underline under the open tab.
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = getString(tab.titleRes)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
                    stateDescription = if (on) getString(R.string.active) else null
                background = android.graphics.drawable.LayerDrawable(arrayOf(
                    GradientDrawable().apply { setColor(if (on) EditorColors.Gold else Color.TRANSPARENT) }
                )).apply {
                    setLayerGravity(0, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
                    setLayerHeight(0, Ui.pxi(ctx, 2f))
                }
                addView(ImageView(ctx).apply {
                    setImageResource(tab.icon)
                    imageTintList = android.content.res.ColorStateList.valueOf(color)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(Ui.pxi(ctx, 18f), Ui.pxi(ctx, 18f)))
                addView(TextView(ctx, null, 0, R.style.WidgetEditorMedium).apply {
                    text = getString(tab.titleRes)
                    textSize = 14f
                    setTextColor(color)
                    setTypeface(typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                    it.marginStart = Ui.pxi(ctx, 8f)
                })
                setOnClickListener {
                    activeTab = tab
                    viewModel.setActiveTab(tab.ordinal)
                    renderTabs(view)
                    renderTabContent(view)
                }
                root.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
        }
    }

    private fun renderTabContent(view: View) {
        val root = view.findViewById<FrameLayout>(R.id.tab_content)
        root.removeAllViews()
        val item = selected ?: return
        val column = verticalColumn(requireContext())
        when (activeTab) {
            EditorTab.CONTENT -> cards.content(item, column)
            EditorTab.STYLE -> { cards.style(item, column); cards.look(item, column) }
            EditorTab.BEHAVIOR -> cards.behavior(item, column)
        }
        root.addView(column)
    }

    /** [rebuild] = false while a slider is being dragged, so the slider is not recreated under the finger. */
    private fun update(view: View, rebuild: Boolean = true, change: (WidgetStore.Appearance) -> WidgetStore.Appearance) {
        val item = selected ?: return
        viewModel.update(item.id, item.config.copy(appearance = change(item.config.appearance)))
        scheduleSave(item.id)
        selected = viewModel.load(requireContext()).firstOrNull { it.id == item.id }
        selected?.let { viewModel.setSelectedId(it.id) }
        render(view, rebuild)
    }

    private fun visibleTabs(): List<EditorTab> =
        if (selected?.family != null) listOf(EditorTab.CONTENT, EditorTab.BEHAVIOR) else EditorTab.values().toList()

    private fun updateConfig(view: View, change: (WidgetStore.Config) -> WidgetStore.Config) {
        val item = selected ?: return
        viewModel.update(item.id, change(item.config))
        scheduleSave(item.id)
        selected = viewModel.load(requireContext()).firstOrNull { it.id == item.id }
        selected?.let { viewModel.setSelectedId(it.id) }
        renderChips(view, viewModel.load(requireContext()))
        render(view)
    }

    /** Live preview: the real widget picture; the Arabic text mock-up only if drawing it fails. */
    private fun applyPreview(view: View, item: PlacedWidget, model: WidgetModel) {
        val ctx = requireContext()
        val bitmap = pictures.widgetBitmap(item, model)
        if (bitmap == null) {
            showTextPreview(view, item)
            return
        }
        pictures.keep(item, bitmap)
        val face = view.findViewById<LinearLayout>(R.id.preview_face)
        face.layoutParams = face.layoutParams.apply { height = pictures.faceHeight(bitmap, item) }
        // The picture already has the widget's own card and border; it sits straight on the home strip.
        face.background = null
        val existing: ImageView? = face.findViewWithTag(FAMILY_PREVIEW_TAG)
        val image = existing ?: ImageView(ctx).apply {
            tag = FAMILY_PREVIEW_TAG
            scaleType = ImageView.ScaleType.FIT_CENTER
            face.addView(this, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        image.setImageBitmap(bitmap)
        view.findViewById<View>(R.id.preview_arabic).visibility = View.GONE
        view.findViewById<View>(R.id.preview_meta).visibility = View.GONE
    }

    private fun showTextPreview(view: View, item: PlacedWidget) {
        val ctx = requireContext()
        val face = view.findViewById<LinearLayout>(R.id.preview_face)
        val existing: ImageView? = face.findViewWithTag(FAMILY_PREVIEW_TAG)
        existing?.let { face.removeView(it) }
        face.setBackgroundResource(R.drawable.widget_editor_preview_face)
        view.findViewById<View>(R.id.preview_arabic).visibility = View.VISIBLE
        view.findViewById<View>(R.id.preview_meta).visibility = View.VISIBLE
        face.layoutParams = face.layoutParams.apply {
            height = Ui.pxi(ctx, if (item.kind == WidgetKind.LARGE) 170f else 128f)
        }
    }

    override fun onResume() {
        super.onResume()
        val root = view ?: return
        val before = selected?.id
        val knownIds = viewModel.load(requireContext()).map { it.id }.toSet()
        val placed = viewModel.reload(requireContext())
        selected = placed.firstOrNull { it.id !in knownIds }
            ?: placed.firstOrNull { it.id == before }
            ?: placed.lastOrNull()
        selected?.let { viewModel.setSelectedId(it.id) }
        renderChips(root, placed)
        render(root)
    }

    override fun onDestroyView() {
        flushSave()
        picker?.release()
        picker = null
        super.onDestroyView()
    }

}

private const val AUTO_SAVE_DELAY_MS = 350L
private const val FAMILY_PREVIEW_TAG = "family_preview"
