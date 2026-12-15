package com.azkar.app.ui

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.azkar.app.R
import com.azkar.app.widgets.WidgetModel

/**
 * Moving between widgets by swiping the preview: the card follows the finger, the neighbouring widget peeks in beside
 * it, and the page dots and mini bar move along. [view] is the editor screen.
 */
internal class WidgetEditorPager(private val view: View, private val host: Host, private val pictures: WidgetEditorPictures) {
    interface Host {
        /** False once the screen is closed: animations can still call back then. */
        val alive: Boolean
        val current: PlacedWidget?
        fun placed(): List<PlacedWidget>
        fun hasUnsavedEdit(): Boolean
        /** Saves any pending edit, then moves [by] widgets. */
        fun step(by: Int)
        /** A swipe ended on [target]: show it. */
        fun arrived(target: PlacedWidget)
    }

    private val ctx get() = view.context

    /** Swipe the preview sideways to move to the next or previous widget. */
    fun bind() {
        view.findViewById<View>(R.id.mini_prev).setOnClickListener { host.step(-1) }
        view.findViewById<View>(R.id.mini_next).setOnClickListener { host.step(1) }
        // The mini bar slides in once the preview has scrolled out of sight.
        val mini = view.findViewById<View>(R.id.mini_bar)
        val panelBottom = { view.findViewById<View>(R.id.placed_scroll).bottom }
        view.findViewById<android.widget.ScrollView>(R.id.editor_scroll).setOnScrollChangeListener { _, _, y, _, _ ->
            val show = y > panelBottom()
            if (show && mini.visibility != View.VISIBLE) {
                mini.visibility = View.VISIBLE
                mini.translationY = -mini.height.toFloat().coerceAtLeast(200f)
                mini.animate().translationY(0f).setDuration(200).start()
            } else if (!show && mini.visibility == View.VISIBLE && mini.translationY == 0f) {
                mini.animate().translationY(-mini.height.toFloat()).setDuration(160)
                    .withEndAction { mini.visibility = View.GONE }.start()
            }
        }
        // The card follows the finger; letting go past a quarter of its width (or with a quick flick) moves on,
        // otherwise it springs back. Once the drag is clearly sideways the scroll view can't steal it.
        val card = view.findViewById<View>(R.id.preview_card)
        val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
        val minFling = Ui.px(ctx, 400f)
        var downX = 0f
        var downY = 0f
        var dragging = false
        var hitEnd = false
        var tracker: android.view.VelocityTracker? = null
        fun neighbour(dx: Float): Int? {
            val placed = host.placed()
            val i = placed.indexOfFirst { it.id == host.current?.id }
            if (i < 0) return null
            val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val step = if ((dx < 0) != rtl) 1 else -1
            return if (placed.getOrNull(i + step) != null) step else null
        }
        touch = View.OnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (settling) return@OnTouchListener false
                    downX = e.rawX; downY = e.rawY; dragging = false
                    card.animate().cancel()
                    tracker?.recycle()
                    tracker = android.view.VelocityTracker.obtain().also { it.addMovement(e) }
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(e)
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
                        dragging = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        val step = neighbour(dx)
                        if (step == null) {
                            // Rubber-band at the first / last widget, with one tick when you hit the end.
                            if (!hitEnd) { hitEnd = true; card.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }
                            hidePeek()
                            card.translationX = dx * 0.25f
                            dragProgress(0, 0f)
                        } else {
                            hitEnd = false
                            showPeek(step, dx)
                            card.translationX = dx
                            dragProgress(step, Math.abs(dx) / card.width.coerceAtLeast(1))
                        }
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(e)
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    tracker?.recycle(); tracker = null
                    val dx = e.rawX - downX
                    val step = if (dragging && e.actionMasked == android.view.MotionEvent.ACTION_UP) neighbour(dx) else null
                    val far = Math.abs(dx) > card.width * 0.25f
                    val flick = Math.abs(vx) > minFling && (vx < 0) == (dx < 0)
                    if (!dragging) {
                        // A plain tap: dots still select their widget.
                        if (e.actionMasked == android.view.MotionEvent.ACTION_UP && v !== card) v.performClick()
                    } else if (step != null && (far || flick)) {
                        card.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        if (host.hasUnsavedEdit()) {
                            springBack()
                            host.step(step)   // saves the edit first
                        } else settle(step, dx < 0)
                    } else {
                        springBack()
                    }
                    dragging = false
                    hitEnd = false
                    true
                }
                else -> true
            }
        }
        // Swipes can start on the card (with its caption) or anywhere in the pager frame.
        // The thumbnails row scrolls sideways itself, so it is not part of the swipe area.
        listOf(R.id.preview_card, R.id.preview_pager).forEach {
            view.findViewById<View>(it).setOnTouchListener(touch)
        }
    }

    /** One touch handler shared by the card, the size label under it and the page dots. */
    var touch: View.OnTouchListener? = null
        private set

    /** Which neighbour the peek card currently shows (its widget id), so it is built once per drag. */
    private var peekId: Int? = null
    /** True while a swipe is finishing or springing back; new touches wait for it. */
    private var settling = false
    private val peekGap get() = Ui.px(ctx, 12f)

    private fun neighbourItem(by: Int): PlacedWidget? {
        val placed = host.placed()
        val i = placed.indexOfFirst { it.id == host.current?.id }
        return if (i < 0) null else placed.getOrNull(i + by)
    }

    /** Fills the peek card with the neighbouring widget's preview and keeps it just beside the dragged card. */
    private fun showPeek(by: Int, dx: Float) {
        val peek = view.findViewById<FrameLayout>(R.id.preview_peek)
        val card = view.findViewById<View>(R.id.preview_card)
        val item = neighbourItem(by) ?: return hidePeek()
        if (peekId != item.id) {
            peekId = item.id
            fillPeek(peek, item)
            peek.layoutParams = peek.layoutParams.apply {
                height = pictures.peekBitmap(item)?.let { pictures.faceHeight(it, item) }
                    ?: view.findViewById<View>(R.id.preview_face).height.coerceAtLeast(Ui.pxi(ctx, 128f))
            }
        }
        peek.visibility = View.VISIBLE
        val offset = card.width + peekGap
        peek.translationX = dx + if (dx < 0) offset else -offset
        peek.alpha = 1f
    }

    private var prewarm: Runnable? = null

    /** Right after a widget is shown, draws both neighbours' previews so the first drag doesn't stutter. */
    fun prewarmPeeks() {
        prewarm?.let { view.removeCallbacks(it) }
        prewarm = Runnable {
            if (!host.alive) return@Runnable
            val keep = mutableSetOf<Int>().apply { host.current?.let { add(it.id) } }
            listOf(-1, 1).forEach { by -> neighbourItem(by)?.let { keep += it.id; pictures.peekBitmap(it) } }
            pictures.keepOnlyPeeks(keep)
        }.also { view.postDelayed(it, 150) }
    }

    private fun hidePeek() {
        view.findViewById<View>(R.id.preview_peek).apply { animate().cancel(); visibility = View.GONE; translationX = 0f }
    }

    private fun fillPeek(peek: FrameLayout, item: PlacedWidget) {
        peek.removeAllViews()
        val model = WidgetModel.load(ctx, item.id, item.config.folder)
        val bitmap = pictures.peekBitmap(item, model)
        if (bitmap != null) peek.background = null else peek.setBackgroundResource(R.drawable.widget_editor_preview_face)
        if (bitmap != null) {
            peek.addView(ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(bitmap)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return
        }
        val appearance = item.config.appearance
        peek.addView(TextView(ctx, null, 0, R.style.ArB).apply {
            text = model.cur?.arabic ?: ctx.getString(R.string.widget_no_azkar)
            textSize = appearance.fontSizeSp
            gravity = Gravity.CENTER
            setTextColor(appearance.textColor.takeIf { it != 0 } ?: ctx.getColor(R.color.widget_editor_gold))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
    }

    /** Moves the page dots and the mini bar along with the drag: 0 = resting, 1 = fully on the neighbour. */
    private fun dragProgress(by: Int, p: Float) {
        val t = p.coerceIn(0f, 1f)
        val placed = host.placed()
        val i = placed.indexOfFirst { it.id == host.current?.id }
        val small = Ui.px(ctx, 6f)
        val big = Ui.px(ctx, 18f)
        for (root in listOf(view.findViewById<LinearLayout>(R.id.mini_dots))) {
            for (k in 0 until root.childCount) {
                val dot = (root.getChildAt(k) as? ViewGroup)?.getChildAt(0) ?: continue
                val w = when {
                    k == i -> big - (big - small) * t
                    by != 0 && k == i + by -> small + (big - small) * t
                    else -> small
                }.toInt()
                if (dot.layoutParams.width != w) dot.layoutParams = dot.layoutParams.apply { width = w }
            }
        }
        view.findViewById<View>(R.id.mini_title).alpha = 1f - t * 0.8f
        val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val nudge = Ui.px(ctx, 6f) * t
        view.findViewById<View>(R.id.mini_next).translationX = if (by == 1) (if (rtl) -nudge else nudge) else 0f
        view.findViewById<View>(R.id.mini_prev).translationX = if (by == -1) (if (rtl) nudge else -nudge) else 0f
    }

    /** Finishes a swipe: the card slides out, the peek slides into place, then the editor switches to it. */
    private fun settle(by: Int, towardStart: Boolean) {
        val target = neighbourItem(by) ?: return springBack()
        val card = view.findViewById<View>(R.id.preview_card)
        val peek = view.findViewById<View>(R.id.preview_peek)
        val out = (card.width + peekGap) * if (towardStart) -1 else 1
        val start = card.translationX
        val total = Math.abs(out - start).coerceAtLeast(1f)
        val ms = (220 * total / card.width.coerceAtLeast(1)).toLong().coerceIn(90, 220)
        val interp = android.view.animation.DecelerateInterpolator()
        settling = true
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).setDuration(ms)
        anim.interpolator = interp
        anim.addUpdateListener { a ->
            if (!host.alive) return@addUpdateListener
            val f = a.animatedValue as Float
            val tx = start + (out - start) * f
            card.translationX = tx
            peek.translationX = tx - out
            dragProgress(by, Math.abs(tx) / card.width.coerceAtLeast(1))
        }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                settling = false
                if (!host.alive) return
                // The dots are already in their new place; stop the editor from animating them again.
                view.findViewById<View>(R.id.mini_dots).tag = target.id
                host.arrived(target)
                card.translationX = 0f
                card.alpha = 1f
                resetDrag()
            }
        })
        anim.start()
    }

    private fun springBack() {
        val card = view.findViewById<View>(R.id.preview_card)
        val peek = view.findViewById<View>(R.id.preview_peek)
        val start = card.translationX
        val peekStart = peek.translationX
        val by = when {
            peek.visibility != View.VISIBLE -> 0
            else -> neighbourItem(1)?.takeIf { it.id == peekId }?.let { 1 } ?: -1
        }
        settling = true
        android.animation.ValueAnimator.ofFloat(1f, 0f).setDuration(200).apply {
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { a ->
                if (!host.alive) return@addUpdateListener
                val f = a.animatedValue as Float
                card.translationX = start * f
                peek.translationX = peekStart + start * (f - 1f)
                dragProgress(by, Math.abs(card.translationX) / card.width.coerceAtLeast(1))
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { settling = false; if (host.alive) resetDrag() }
            })
            start()
        }
    }

    private fun resetDrag() {
        settling = false
        hidePeek()
        peekId = null
        view.findViewById<View>(R.id.mini_title).alpha = 1f
        view.findViewById<View>(R.id.mini_next).translationX = 0f
        view.findViewById<View>(R.id.mini_prev).translationX = 0f
    }
}
