package dev.filmroom.ui

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.RadioButton

internal enum class Haptic(val constant: Int) {
    CLICK(HapticFeedbackConstants.VIRTUAL_KEY),
    TICK(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK),
    DETENT(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.VIRTUAL_KEY),
    CONFIRM(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY),
    HOLD(HapticFeedbackConstants.LONG_PRESS),
}

internal fun View.haptic(effect: Haptic = Haptic.CLICK) {
    if (isEnabled) performHapticFeedback(effect.constant)
}

/** RadioGroup.check() and saved-state binding never go through this click path. */
internal class HapticRadioButton(context: Context) : RadioButton(context) {
    override fun performClick(): Boolean {
        if (!isChecked) haptic()
        return super.performClick()
    }
}

/** Integer positions let wheels use their own visual scale without changing the edited value. */
internal class HapticDetents(
    private val minimum: Int,
    private val maximum: Int,
    private val interval: Int,
    private val neutral: Int? = null,
) {
    private var lastTickAt = -TICK_SPACING_MS
    private var lastEffect: Haptic? = null

    internal fun crossing(previous: Int, current: Int): Haptic? {
        if (previous == current) return null
        // The starting point belongs to the previous movement. Only count ticks reached
        // in this movement, including when a fast drag skips over a marked value.
        val crossed = if (current > previous) (previous + 1)..current else current until previous
        if (current == minimum || current == maximum || (neutral != null && neutral in crossed)) return Haptic.DETENT
        return if (Math.floorDiv(crossed.last, interval) > Math.floorDiv(crossed.first - 1, interval)) Haptic.TICK else null
    }

    fun move(view: View, previous: Int, current: Int, discrete: Boolean = false) {
        val effect = crossing(previous, current) ?: if (discrete && previous != current) Haptic.TICK else return
        val now = SystemClock.uptimeMillis()
        if (now - lastTickAt < TICK_SPACING_MS && (effect == Haptic.TICK || lastEffect == Haptic.DETENT)) return
        lastTickAt = now
        lastEffect = effect
        view.haptic(effect)
    }

    private companion object {
        const val TICK_SPACING_MS = 40L
    }
}
