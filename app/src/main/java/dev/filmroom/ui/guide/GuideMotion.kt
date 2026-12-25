package dev.filmroom.ui.guide

import android.view.View

/** The host resets the previous view with null before changing targets or leaving the step. */
internal fun interface GuidePreview {
    fun render(target: View, fraction: Float?)
}

/** A single timeline drives the real control and its overlaid hand. */
internal class GuideMotion(private val gesture: GuideGesture, private val holdMillis: Long) {
    private val duration = when (gesture) {
        GuideGesture.SWIPE_UP -> 3200L
        GuideGesture.SWIPE_HORIZONTAL -> 3800L
        GuideGesture.LONG_PRESS -> maxOf(2600L, holdMillis + 1700L)
        GuideGesture.TAP -> 2250L
    }
    private var phase = 0f
    var animated = true
        private set

    fun sample(elapsed: Long, animate: Boolean) {
        animated = animate
        phase = if (animate) (elapsed % duration) / duration.toFloat() else 0f
    }

    private fun ramp(from: Float, to: Float): Float {
        val u = ((phase - from) / (to - from)).coerceIn(0f, 1f)
        return u * u * (3 - 2 * u)
    }

    private val holdEnd get() = .19f + holdMillis / duration.toFloat()
    val progress get() = when (gesture) {
        GuideGesture.SWIPE_UP -> ramp(.22f, .43f) * (1 - ramp(.48f, .68f))
        GuideGesture.SWIPE_HORIZONTAL -> ramp(.18f, .34f) * (1 - ramp(.38f, .58f))
        GuideGesture.LONG_PRESS, GuideGesture.TAP -> ramp(.15f, .23f) * (1 - ramp(holdEnd, holdEnd + .09f))
    }
    val handAlpha get() = if (!animated) 1f else when (gesture) {
        GuideGesture.SWIPE_UP -> ramp(.06f, .14f) * (1 - ramp(.43f, .55f))
        GuideGesture.SWIPE_HORIZONTAL -> ramp(.05f, .15f) * (1 - ramp(.38f, .53f))
        GuideGesture.LONG_PRESS, GuideGesture.TAP -> ramp(.04f, .14f) * (1 - ramp(holdEnd + .06f, holdEnd + .18f))
    }
    val arrowAlpha get() = if (!animated) 1f else ramp(.05f, .14f) * (1 - ramp(.25f, .42f))
    val swipe get() = if (animated) ramp(.21f, .43f) else .45f
    val ring get() = if (animated) ((phase - .19f) / (holdEnd - .19f)).coerceIn(0f, 1f) else .72f
}
