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
    private val hold = Runnable {
        val target = pressedTarget
        pressedTarget = null
        resetPreview()
        if (target?.isShown == true) target.performLongClick()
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
        started = SystemClock.uptimeMillis()
    }

    // Apply transforms before the editor is drawn, so both the cutout and hit test see this frame.
    private val beforeDraw = ViewTreeObserver.OnPreDrawListener {
        if (!forwarding && isShown && windowVisibility == VISIBLE) {
            val held = pressedTarget
            if (held == null || gesture == GuideGesture.LONG_PRESS) {
                motion.sample(SystemClock.uptimeMillis() - started, ValueAnimator.areAnimatorsEnabled())
                if (preview != null) {
                    val target = held ?: targets[targets.size / 2]
                    if (previewTarget !== target) {
                        previewTarget?.let { preview.render(it, null) }
                        previewTarget = target
                    }
                    preview.render(target, if (held == null) motion.progress else 1f)
                }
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

    override fun onDraw(canvas: Canvas) {
        if (forwarding) return
        getLocationInWindow(origin)
        focus.setEmpty()
        for (target in targets) if (bounds(target)) {
            focus.union(visible.left.toFloat(), visible.top.toFloat(), visible.right.toFloat(), visible.bottom.toFloat())
        }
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
            if (pressedTarget != null) start else null, ((now - began) / holdTime.toFloat()).coerceIn(0f, 1f))
        if ((motion.animated || holding) && isShown && windowVisibility == VISIBLE) postInvalidateOnAnimation()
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
            if (pressedTarget != null && gesture == GuideGesture.LONG_PRESS) {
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
                skip.visibility = INVISIBLE
                // Preserve raw screen coordinates, including the window offset in split-screen mode.
                down?.let { send(swipeHost, it, MotionEvent.ACTION_DOWN) }
                if (gesture == GuideGesture.SWIPE_UP) resetPreview()
            } else {
                pressedTarget = null
                removeCallbacks(hold)
                resetPreview()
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
            if (!forwarding) resetPreview() else started = SystemClock.uptimeMillis()
            forwarding = false
            skip.visibility = VISIBLE
            invalidate()
            if (click) target.performClick()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(beforeDraw)
        resetPreview()
        removeCallbacks(hold)
        down?.recycle()
        down = null
        super.onDetachedFromWindow()
    }
}
