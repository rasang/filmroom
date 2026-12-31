package dev.filmroom

import android.animation.ValueAnimator
import androidx.core.animation.doOnEnd
import android.content.Context
import android.view.*
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import dev.filmroom.ui.PhotoView
import kotlin.math.roundToInt

internal var Context.batchSwipeEnabled: Boolean
    get() = getSharedPreferences("batch-preview", Context.MODE_PRIVATE).getBoolean("swipe", true)
    set(value) { getSharedPreferences("batch-preview", Context.MODE_PRIVATE).edit().putBoolean("swipe", value).apply() }

/**
 * Measure the unchanged parameter column at its natural size even while clipped.
 * Only its slot shrinks. PhotoView keeps its existing source, aspect and viewport.
 */
internal class BatchPreviewPanel(
    context: Context, private val wide: Boolean, private val model: EditorViewModel,
    private val photo: PhotoView, private val onStep: (Int) -> Unit
) : FrameLayout(context) {
    private var fraction = if (model.toolsCollapsed) 0f else 1f
    private var fullSize = 0
    private var animator: ValueAnimator? = null
    var onResizeChanged: ((Boolean) -> Unit)? = null
    var resizing = false
        private set(value) {
            if (field == value) return
            field = value
            onResizeChanged?.invoke(value)
        }
    private var gesture: BatchPreviewMotion? = null
    private var startX = 0f
    private var startY = 0f
    private var startFraction: Float? = null
    private var action = -1
    private var cancelledTap = false
    private var swipe = true
    private val density = resources.displayMetrics.density
    private val shortPane = !wide && resources.configuration.screenHeightDp < 560

    init {
        tag = "batch-preview-panel"
        updateAction()
    }

    private fun updateAction() {
        if (action != -1) ViewCompat.removeAccessibilityAction(photo, action)
        val label = if (model.toolsCollapsed) R.string.bp_show_tools else R.string.bp_hide_tools
        action = ViewCompat.addAccessibilityAction(photo, context.getString(label)) { _, _ ->
            val state = model.state.value
            if (!state.editable || state.compositionEditing) false
            else { settle(!model.toolsCollapsed); true }
        }
    }

    private fun display(open: Float) {
        val previous = (fraction * fullSize).roundToInt()
        fraction = open.coerceIn(0f, 1f)
        visibility = if (fraction == 0f) INVISIBLE else VISIBLE
        if (fullSize == 0 || previous != (fraction * fullSize).roundToInt()) requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val panel = getChildAt(0)
        if (shortPane && MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
            // The body is already inset. Reserve the whole action band, even while folded,
            // so opening the strip never pushes the image or the tools out of reach.
            val available = MeasureSpec.getSize(heightMeasureSpec)
            val stripDp = if (resources.configuration.screenHeightDp < 490) 48 else 54
            val extraDp = if (MeasureSpec.getSize(widthMeasureSpec) < context.bpDp(260)) 48 else 0
            val reserved = context.bpDp(60 + stripDp + extraDp + 84)
            val limit = (available - reserved).coerceAtLeast(context.bpDp(48)).coerceAtMost(available)
            panel.measure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        } else panel.measure(widthMeasureSpec, heightMeasureSpec)
        fullSize = if (wide) panel.measuredWidth else panel.measuredHeight
        val current = (fraction * fullSize).roundToInt()
        setMeasuredDimension(if (wide) current else panel.measuredWidth, if (wide) panel.measuredHeight else current)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val panel = getChildAt(0)
        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = fraction < 1f
    override fun onTouchEvent(event: MotionEvent): Boolean = fraction < 1f

    fun attachTools(column: View) {
        val child = if (shortPane) ScrollView(context).apply {
            tag = "batch-short-tools"
            isFillViewport = false
            addView(column, FrameLayout.LayoutParams(-1, -2))
        } else column
        addView(child, FrameLayout.LayoutParams(-1, if (wide) -1 else -2))
        display(fraction)
    }

    fun restoreTools() {
        cancelDrag()
        settle(false)
    }

    private fun settle(hidden: Boolean, immediate: Boolean = false, allowDeferredResize: Boolean = true) {
        stopAnimator()
        if (model.toolsCollapsed != hidden) {
            model.toolsCollapsed = hidden
            updateAction()
        }
        val target = if (hidden) 0f else 1f
        if (immediate || target == fraction || !ValueAnimator.areAnimatorsEnabled()) {
            display(target)
            resizing = false
            return
        }
        resizing = allowDeferredResize
        val next = ValueAnimator.ofFloat(fraction, target).apply {
            duration = 210L
            interpolator = PathInterpolator(.2f, .8f, .2f, 1f)
            addUpdateListener { display(it.animatedValue as Float) }
            doOnEnd { finished ->
                if (animator === finished) {
                    animator = null
                    resizing = false
                }
            }
        }
        animator = next
        next.start()
    }

    private fun stopAnimator() {
        val old = animator
        animator = null
        old?.cancel()
    }

    fun cancelDrag(immediate: Boolean = false, allowDeferredResize: Boolean = true) {
        clearLiveTap()
        gesture = null
        cancelledTap = true
        if (immediate || startFraction != null) settle(model.toolsCollapsed, immediate, allowDeferredResize)
        startFraction = null
    }

    fun canFoldOnTap() = !cancelledTap && gesture == null

    private var liveOwner: Any? = null
    private var liveStart = -1L
    private var liveConfirm: (() -> Unit)? = null
    private val liveTaps by lazy {
        GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                clearLiveTap()
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (e.downTime != liveStart || !canFoldOnTap()) return false
                val confirm = liveConfirm ?: return false
                clearLiveTap()
                if (isAttachedToWindow && model.stripExpanded) confirm()
                return true
            }
        }).apply { setIsLongpressEnabled(false) }
    }

    private fun clearLiveTap() {
        liveOwner = null
        liveStart = -1L
        liveConfirm = null
    }

    fun observeLiveTap(event: MotionEvent, owner: Any, confirm: () -> Unit) {
        if (cancelledTap) return
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            liveOwner = owner
            liveStart = event.downTime
            liveConfirm = confirm
        }
        if (liveOwner !== owner || event.pointerCount != 1 || event.eventTime - liveStart >= 330L) {
            clearLiveTap()
            return
        }
        liveTaps.onTouchEvent(event)
    }

    /**
     * Observe the existing Live + PhotoView stream. A second finger always goes back
     * to the native scale recognizer. A claimed swipe ends that stream with CANCEL.
     */
    fun track(event: MotionEvent, maySwipe: Boolean): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelDrag()
            if (maySwipe && fullSize > 0) {
                swipe = context.batchSwipeEnabled
                // A pending confirmed single tap must never close a strip opened afterwards.
                cancelledTap = !model.stripExpanded
                startX = event.x
                startY = event.y
                gesture = BatchPreviewMotion(wide, model.toolsCollapsed, fullSize / density, event.eventTime)
            }
            return false
        }
        val multitouch = event.pointerCount != 1 || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
        if (multitouch || !maySwipe) resizing = false
        val drag = gesture ?: return false
        if (!maySwipe || multitouch || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            cancelDrag(allowDeferredResize = !multitouch && maySwipe)
            return false
        }
        // Consume every sample for velocity and acceleration, but submit one position.
        for (i in 0 until event.historySize) {
            drag.track((event.getHistoricalX(i) - startX) / density,
                (event.getHistoricalY(i) - startY) / density, event.getHistoricalEventTime(i))
        }
        val offset = drag.track((event.x - startX) / density, (event.y - startY) / density, event.eventTime)
        if (offset != null) {
            val origin = startFraction ?: fraction.also {
                stopAnimator()
                startFraction = it
                resizing = true
            }
            display(origin - offset)
        }
        if (drag.moved || (event.actionMasked == MotionEvent.ACTION_UP && event.eventTime - event.downTime >= 330L)) {
            cancelledTap = true
            clearLiveTap()
        }
        if (event.actionMasked != MotionEvent.ACTION_UP) return false
        gesture = null
        startFraction = null
        if (drag.panel) {
            settle(if (drag.commit(event.eventTime)) !drag.hidden else drag.hidden)
            return true
        }
        if (swipe && drag.changePhoto() && model.batchPhotos.size > 1) {
            onStep(if (event.x < startX) 1 else -1)
            return true
        }
        return false
    }

    override fun onDetachedFromWindow() {
        clearLiveTap()
        stopAnimator()
        resizing = false
        super.onDetachedFromWindow()
    }
}
