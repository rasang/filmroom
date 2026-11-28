package dev.filmroom.ui

import android.view.View
import android.view.HapticFeedbackConstants
import android.widget.RadioGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HapticsHostTest {
    @Test fun detentsCountLandmarksAndReachedTicksWithoutRepeatingOnDeparture() {
        val wheel = HapticDetents(-150, 150, 5, 0)
        assertEquals(Haptic.TICK, wheel.crossing(-9, -5))
        assertNull(wheel.crossing(-5, -4))
        assertEquals(Haptic.DETENT, wheel.crossing(-4, 9))
        assertEquals(Haptic.DETENT, wheel.crossing(9, -6))
        assertEquals(Haptic.DETENT, wheel.crossing(149, 150))
        assertNull(wheel.crossing(150, 150))

        val ruler = HapticDetents(0, 200, 10, 48)
        assertEquals(Haptic.DETENT, ruler.crossing(45, 51))
        assertEquals(Haptic.TICK, ruler.crossing(99, 100))
        assertNull(ruler.crossing(100, 101))
    }

    @Test fun radioFeedbackRequiresClickOnNewEnabledChoice() {
        val app = RuntimeEnvironment.getApplication()
        val group = RadioGroup(app)
        val first = HapticRadioButton(app).apply { id = View.generateViewId() }
        val second = HapticRadioButton(app).apply { id = View.generateViewId() }
        group.addView(first)
        group.addView(second)
        val silent = shadowOf(second as View).lastHapticFeedbackPerformed()

        group.check(second.id)
        second.performClick()
        assertEquals(silent, shadowOf(second as View).lastHapticFeedbackPerformed())

        group.check(first.id)
        second.performClick()
        assertEquals(second.id, group.checkedRadioButtonId)
        assertEquals(Haptic.CLICK.constant, shadowOf(second as View).lastHapticFeedbackPerformed())

        group.check(first.id)
        second.isEnabled = false
        second.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        second.performClick()
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, shadowOf(second as View).lastHapticFeedbackPerformed())
    }
}
