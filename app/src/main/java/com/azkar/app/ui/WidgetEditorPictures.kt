package com.azkar.app.ui

import android.content.Context
import android.util.Log
import com.azkar.app.widgets.AzkarWidgetSizes
import com.azkar.app.widgets.NewWidgetRenderer
import com.azkar.app.widgets.TrackingModel
import com.azkar.app.widgets.WidgetKind
import com.azkar.app.widgets.WidgetModel
import com.azkar.app.widgets.WidgetStore
import kotlin.math.roundToInt

/** Names, sizes and drawn pictures of the placed widgets, for the widget editor. Pictures are cached per widget. */
internal class WidgetEditorPictures(private val ctx: Context) {
    /** Name shown for a placed widget: its design label, or style · size for the classic widgets. */
    fun widgetName(it: PlacedWidget): String =
        it.family?.let { f -> FAMILY_LABELS[f] }?.let { r -> ctx.getString(r) }
            ?: "${ctx.getString(it.config.style.label)} · ${widgetSizeName(ctx, it.kind)}"

    /** Launcher cells the widget takes, like "4×2" (from the design size for the OLED designs). */
    fun gridSize(item: PlacedWidget): String {
        val family = item.family ?: return when (item.kind) {
            WidgetKind.SMALL -> "2×2"
            WidgetKind.MEDIUM -> "4×2"
            WidgetKind.LARGE -> "4×4"
        }
        val (dw, dh) = AzkarWidgetSizes.design(family)
        fun cells(dp: Float) = (dp / 85f).roundToInt().coerceAtLeast(1)
        return "${cells(dw)}×${cells(dh)}"
    }

    /** Neighbour previews drawn ahead of time, keyed by widget id; reused while the config is unchanged. */
    private val peekCache = HashMap<Int, Pair<WidgetStore.Config, android.graphics.Bitmap?>>()

    fun peekBitmap(item: PlacedWidget, model: WidgetModel? = null): android.graphics.Bitmap? {
        peekCache[item.id]?.let { (config, bmp) -> if (config == item.config) return bmp }
        val bmp = widgetBitmap(item, model)
        peekCache[item.id] = item.config to bmp
        return bmp
    }

    /** Small real pictures of the placed widgets, cached per widget while its settings are unchanged. */
    private val thumbCache = HashMap<Int, Pair<WidgetStore.Config, android.graphics.Bitmap?>>()

    fun thumbBitmap(item: PlacedWidget): android.graphics.Bitmap? {
        thumbCache[item.id]?.let { (config, bmp) -> if (config == item.config) return bmp }
        val bmp = (peekCache[item.id]?.takeIf { it.first == item.config }?.second) ?: widgetBitmap(item)
        thumbCache[item.id] = item.config to bmp
        return bmp
    }

    /**
     * The widget exactly as the home screen draws it, with the current draft settings: the OLED renderer for the
     * new designs, the classic renderer (at the widget's real launcher size) for the original ones.
     */
    fun widgetBitmap(item: PlacedWidget, model: WidgetModel? = null): android.graphics.Bitmap? {
        return try {
            val family = item.family
            if (family == null) com.azkar.app.widgets.WidgetUpdater.renderBitmap(ctx, item.id, item.kind, item.config)
            else {
                val (dw, dh) = AzkarWidgetSizes.design(family)
                NewWidgetRenderer(ctx).render(family, model ?: WidgetModel.load(ctx, item.id, item.config.folder), dw, dh,
                    if (family.tracking) TrackingModel.load(ctx, item.config.folder) else null)
            }
        } catch (e: Exception) {
            Log.e("WidgetEditor", "preview failed for ${item.family ?: item.kind}", e)
            null
        }
    }

    /**
     * Height of the preview frame for [bmp]. The OLED designs are drawn to scale against a four-cell-wide home
     * screen (so a 2×2 looks half as wide as a 4×2, like on the phone); others keep their own proportions.
     */
    fun faceHeight(bmp: android.graphics.Bitmap, item: PlacedWidget? = null): Int {
        val innerWidth = ctx.resources.displayMetrics.widthPixels - Ui.pxi(ctx, 80f)
        val pad = Ui.pxi(ctx, 32f)
        if (item != null) {
            // Classic widgets: their grid size gives the height (2 or 4 cells), the picture keeps its own shape.
            val dh = item.family?.let { AzkarWidgetSizes.design(it).second }
                ?: if (item.kind == WidgetKind.LARGE) 354f else 158f
            return ((innerWidth * dh / FOUR_CELLS_DP).toInt() + pad).coerceIn(Ui.pxi(ctx, 88f), Ui.pxi(ctx, 460f))
        }
        val wanted = (innerWidth.toFloat() * bmp.height / bmp.width.coerceAtLeast(1)).toInt() + pad
        return wanted.coerceIn(Ui.pxi(ctx, 128f), Ui.pxi(ctx, 420f))
    }

    /** Keeps a picture that was just drawn for [item]. */
    fun keep(item: PlacedWidget, bitmap: android.graphics.Bitmap) { peekCache[item.id] = item.config to bitmap }

    /** Forgets the preview of [id]: its saved settings changed. */
    fun forget(id: Int) { peekCache.remove(id) }

    fun keepOnlyPeeks(ids: Set<Int>) { peekCache.keys.retainAll(ids) }
    fun keepOnlyThumbs(ids: Set<Int>) { thumbCache.keys.retainAll(ids) }
}

/** Width in dp of a four-cell home-screen widget, the scale the OLED previews are drawn against. */
private const val FOUR_CELLS_DP = 338f
