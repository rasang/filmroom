package dev.filmroom.ui.guide

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import dev.filmroom.R
import kotlin.math.abs
import kotlin.math.roundToInt

/** Preferred position within the target, expressed as a fraction of its visible bounds. */
internal data class GuideMarker(val x: Float = .5f, val y: Float = .5f)

internal enum class GuideGesture { TAP, LONG_PRESS, SWIPE_UP, SWIPE_HORIZONTAL }

/** Targets are real views in the same window. The overlay never changes their layout. */
internal class GuideOverlay(
    private val insets: View,
    private val gesture: GuideGesture,
    private val targets: List<View>,
    private val label: String,
    private val index: Int,
    private val count: Int,
    private val alternate: View?,
    private val swipeHost: ViewGroup?,
    marker: GuideMarker,
    private val preview: GuidePreview?,
    private val onSkip: () -> Unit
) : FrameLayout(insets.context) {
    private val art = GuideArtwork(context, marker)
    private val safe = RectF()
    private val focus = RectF()
    private val extra = RectF()
    private val example = RectF()
    private val visible = Rect()
    private val origin = IntArray(2)
    private val receiver = IntArray(2)
    private val start = PointF()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val holdTime = ViewConfiguration.getLongPressTimeout().toLong()
    private val motion = GuideMotion(gesture, holdTime)
    private var previewTarget: View? = null
    private var pressedTarget: View? = null
    private var began = 0L
    private var down: MotionEvent? = null
    private var forwarding = false
    private var started = 0L
    private var amount = 0f
    private var pressFrom = 0f
    private var releaseFrom = 0f
    private var retiring = false
    private var freezeSpotlight = false
    private var waitingForResult = false
    private val ease = DecelerateInterpolator()
    private val resume = Runnable {
        waitingForResult = false
        started = SystemClock.uptimeMillis()
        skip.isEnabled = true
        fadeTo(1f, 150L)
        invalidate()
    }
    // Only a real, sustained press requests work. The animated hint never prepares a page.
    var prepareHold: ((View?) -> Unit)? = null
    private val prepare = Runnable { pressedTarget?.let { prepareHold?.invoke(it) } }
    private fun discardPreparation() {
        removeCallbacks(prepare)
        prepareHold?.invoke(null)
    }
    private val hold = Runnable {
        val target = pressedTarget
        pressedTarget = null
        releasePreview()
        if (target?.isShown == true) target.performLongClick()
        discardPreparation()
        invalidate()
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()

    private val skip = TextView(context).apply {
        tag = "guide-dismiss"
        text = context.getString(R.string.guide_skip)
        gravity = Gravity.CENTER
        setTextColor(0xdfffffff.toInt())
        textSize = 14f
        background = InsetDrawable(GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(0xff1b1b1b.toInt())
        }, 0, dp(4), 0, dp(4))
        setPadding(dp(15), 0, dp(15), 0)
        isFocusable = true
        setOnClickListener { onSkip() }
    }

    private fun resetPreview() {
        previewTarget?.let { preview?.render(it, null) }
        previewTarget = null
        amount = 0f
        releaseFrom = 0f
        started = SystemClock.uptimeMillis()
    }

    private fun releasePreview() {
        releaseFrom = amount
        started = SystemClock.uptimeMillis()
        // Don't flash the frozen demo hand again as the real press ends.
        if (!retiring) motion.sample(0L, motion.animated)
    }

    private fun part(elapsed: Long, duration: Long): Float =
        if (!motion.animated) 1f else ease.getInterpolation((elapsed.toFloat() / duration).coerceIn(0f, 1f))

    private fun fadeTo(value: Float, duration: Long) {
        animate().cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) alpha = value
        else animate().alpha(value).setDuration(duration).setInterpolator(ease).start()
    }

    /** Release input immediately. A returning view transfers the exit fade to the destination. */
    fun retire(handoff: Boolean = false): View? {
        if (retiring) return null
        retiring = true
        tag = null
        skip.tag = null
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        removeCallbacks(hold)
        discardPreparation()
        removeCallbacks(resume)
        animate().cancel()
        freezeSpotlight = handoff && gesture == GuideGesture.LONG_PRESS
        if (freezeSpotlight && focus.isEmpty) {
            getLocationInWindow(origin)
            updateFocus()
        }
        if (freezeSpotlight || gesture == GuideGesture.SWIPE_HORIZONTAL) resetPreview() else releasePreview()
        val container = parent as? ViewGroup ?: return null
        if (!isShown || !ValueAnimator.areAnimatorsEnabled() || alpha <= .01f) {
            container.removeView(this)
            return null
        }
        if (freezeSpotlight) {
            invalidate()
            return this
        }
        animate().alpha(0f).setDuration(180L).setInterpolator(ease)
            .withEndAction { if (parent === container) container.removeView(this) }.start()
        return null
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        !retiring && super.dispatchTouchEvent(event)

    // Apply transforms before the editor is drawn, so both the cutout and hit test see this frame.
    private val beforeDraw = ViewTreeObserver.OnPreDrawListener {
        if (!freezeSpotlight && !forwarding && !waitingForResult && isShown && windowVisibility == VISIBLE) {
            val now = SystemClock.uptimeMillis()
            val held = pressedTarget
            val elapsed = now - started
            if (retiring || (releaseFrom > 0f && elapsed < 140 && held == null)) {
                amount = releaseFrom * (1f - part(elapsed, 140))
                previewTarget?.let { preview?.render(it, amount) }
            } else if (held == null || gesture == GuideGesture.LONG_PRESS) {
                if (held == null) motion.sample(elapsed, ValueAnimator.areAnimatorsEnabled())
                val target = held ?: targets[targets.size / 2]
                if (previewTarget !== target) {
                    previewTarget?.let { preview?.render(it, null) }
                    previewTarget = target
                }
                amount = if (held == null) motion.progress else {
                    // Keep the press until the real gesture ends. A cancelled hold still releases below.
                    pressFrom + (1f - pressFrom) * part(now - began, 100)
                }
                preview?.render(target, amount)
            }
        }
        true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(beforeDraw)
    }

    init {
        setWillNotDraw(false)
        // Avoid a full-screen intermediate layer on the first frame of a fade.
        forceHasOverlappingRendering(false)
        isMotionEventSplittingEnabled = false
        accessibilityPaneTitle = label
        addView(skip, LayoutParams(-2, dp(42), Gravity.END or Gravity.TOP))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        safe.set(insets.paddingLeft.toFloat(), insets.paddingTop.toFloat(),
            (width - insets.paddingRight).toFloat(), (height - insets.paddingBottom).toFloat())
        skip.translationX = -insets.paddingRight - dp(10).toFloat()
        skip.translationY = insets.paddingTop + dp(8).toFloat()
        if (started == 0L) started = SystemClock.uptimeMillis()
    }

    private fun bounds(target: View): Boolean {
        if (!target.isShown || !target.getGlobalVisibleRect(visible)) return false
        visible.offset(-origin[0], -origin[1])
        return visible.intersect(0, 0, width, height)
    }

    private fun updateFocus() {
        focus.setEmpty()
        for (target in targets) if (bounds(target)) {
            focus.union(visible.left.toFloat(), visible.top.toFloat(), visible.right.toFloat(), visible.bottom.toFloat())
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (alpha == 0f && (forwarding || waitingForResult)) return
        getLocationInWindow(origin)
        // The incoming front hides its source. Keep the last hole even for a one-item row.
        if (!freezeSpotlight) updateFocus()
        val center = targets[targets.size / 2]
        if (gesture == GuideGesture.SWIPE_HORIZONTAL && !focus.isEmpty) {
            // A card can be partly off screen. Center the hand on the full card, not its clipped part.
            center.getLocationInWindow(receiver)
            val x = (receiver[0] - origin[0]).toFloat()
            val y = (receiver[1] - origin[1]).toFloat()
            example.set(x, y, x + center.width, y + center.height)
        } else if (bounds(center)) example.set(visible) else example.set(focus)
        val alt = alternate?.takeIf { bounds(it) }?.let { extra.apply { set(visible) } }
        val now = SystemClock.uptimeMillis()
        val holding = gesture == GuideGesture.LONG_PRESS && pressedTarget != null
        val lift = if (gesture == GuideGesture.SWIPE_UP) swipeHost?.translationY ?: 0f else 0f
        art.draw(canvas, safe, focus, example, alt, gesture, label, index, count, motion, lift,
            if (holding) start else null, ((now - began) / holdTime.toFloat()).coerceIn(0f, 1f),
            if (freezeSpotlight) 0f else if (pressedTarget != null || waitingForResult) 1f - part(now - began, 100) else 1f)
        if (!retiring && (motion.animated || holding) && isShown && windowVisibility == VISIBLE) postInvalidateOnAnimation()
    }

    // Wait for a directional drag before handing the stream to the real widget. A short tap
    // or a lingering finger on an embedded button must never change an editor setting.
    private fun send(host: ViewGroup, event: MotionEvent, action: Int) {
        val copy = MotionEvent.obtain(event)
        host.getLocationInWindow(receiver)
        copy.offsetLocation((origin[0] - receiver[0]).toFloat(), (origin[1] - receiver[1]).toFloat())
        copy.action = action
        try { host.dispatchTouchEvent(copy) } finally { copy.recycle() }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            getLocationInWindow(origin)
            down?.recycle()
            down = if (swipeHost != null) MotionEvent.obtain(event) else null
            start.set(event.x, event.y)
            began = SystemClock.uptimeMillis()
            fun hit(v: View) = bounds(v) && visible.contains(event.x.toInt(), event.y.toInt())
            pressedTarget = alternate?.takeIf(::hit) ?: targets.firstOrNull(::hit)
            pressFrom = if (pressedTarget === previewTarget) amount else 0f
            if (pressedTarget != null && gesture == GuideGesture.LONG_PRESS) {
                postDelayed(prepare, minOf(120L, holdTime / 3))
                postDelayed(hold, holdTime)
            }
            invalidate()
            return true
        }
        val target = pressedTarget ?: return true
        val dx = abs(event.x - start.x)
        val up = start.y - event.y
        val moved = maxOf(dx, abs(up)) > slop
        val cancelled = action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN
        if (!forwarding && moved && !cancelled && action == MotionEvent.ACTION_MOVE) {
            val matches = when (gesture) {
                GuideGesture.SWIPE_UP -> up > dx * 1.2f
                GuideGesture.SWIPE_HORIZONTAL -> dx > abs(up) * 1.25f
                else -> false
            }
            if (matches && swipeHost != null) {
                forwarding = true
                removeCallbacks(resume)
                waitingForResult = false
                skip.isEnabled = false
                fadeTo(0f, 180L)
                // Preserve raw screen coordinates, including the window offset in split-screen mode.
                down?.let { send(swipeHost, it, MotionEvent.ACTION_DOWN) }
            } else {
                pressedTarget = null
                removeCallbacks(hold)
                discardPreparation()
                releasePreview()
            }
            invalidate()
        }
        if (forwarding && swipeHost != null) {
            send(swipeHost, event, if (cancelled) MotionEvent.ACTION_CANCEL else action)
        }
        if (cancelled || action == MotionEvent.ACTION_UP) {
            val click = !cancelled && !forwarding && !moved && (target === alternate || gesture == GuideGesture.TAP)
            pressedTarget = null
            removeCallbacks(hold)
            discardPreparation()
            if (!retiring && (forwarding || click && target === alternate)) {
                // A completed gesture removes this layer via its feature callback. A cancelled
                // gesture returns to the same lesson after the real control has settled.
                waitingForResult = true
                releaseFrom = 0f
                if (click) fadeTo(0f, 180L)
                postDelayed(resume, if (cancelled) 240L else 380L)
            } else if (!retiring) releasePreview()
            forwarding = false
            invalidate()
            if (click) target.performClick()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(beforeDraw)
        animate().cancel()
        removeCallbacks(resume)
        resetPreview()
        removeCallbacks(hold)
        discardPreparation()
        down?.recycle()
        down = null
        super.onDetachedFromWindow()
    }
}
