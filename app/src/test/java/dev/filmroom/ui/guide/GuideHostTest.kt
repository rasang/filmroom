package dev.filmroom.ui.guide

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import dev.filmroom.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class GuideHostTest {
    @Test fun reducedMotionKeepsAStaticCueAndNoViewDisplacement() {
        GuideGesture.entries.forEach { gesture ->
            val motion = GuideMotion(gesture, 500L)
            for (instant in listOf(0L, 800L, 1400L, 3800L)) {
                motion.sample(instant, animate = false)
                assertEquals(0f, motion.progress, 0f)
                assertEquals(1f, motion.handAlpha, 0f)
                assertEquals(1f, motion.arrowAlpha, 0f)
            }
        }
    }

    @Test fun featuresKeepIndependentProgressAndIgnoreLateCallbacks() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("lessons", 0)
        val a = GuideSequence(prefs, "a", listOf("tap", "hold"))
        val b = GuideSequence(prefs, "b", listOf("swipe"))
        a.startOnce()
        a.markShown()
        a.complete("tap")
        a.complete("tap")
        assertEquals("hold", a.step)
        b.startOnce()
        a.dismiss()
        a.complete("hold")
        assertEquals("swipe", b.step)
        assertNull(a.step)
        val again = GuideSequence(prefs, "a", listOf("tap", "hold"))
        again.startOnce()
        assertNull(again.step)
    }

    @Test fun aTriggerWithoutAPresentableTargetDoesNotConsumeTheGuide() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("lessons", 0)
        val first = GuideSequence(prefs, "waiting", listOf("tap"))
        first.startOnce()
        first.dismiss()
        val retry = GuideSequence(prefs, "waiting", listOf("tap"))
        retry.startOnce()
        assertEquals("tap", retry.step)
    }

    @Test fun tapLessonOnlyActivatesTheHighlightedWidgetOnce() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            val activity = host.get()
            val area = FrameLayout(activity)
            val content = FrameLayout(activity)
            val button = View(activity)
            var count = 0
            button.setOnClickListener { count++ }
            content.addView(button, FrameLayout.LayoutParams(96, 96).apply { topMargin = 100 })
            area.addView(content)
            activity.setContentView(area)
            val steps = GuideSequence(activity.getPreferences(0), "tap", listOf("one"))
            steps.startOnce()
            val presenter = object : GuideHost<String>(area, content, steps, "example") {
                fun bind() = show(listOf(button), GuideGesture.TAP, R.string.guide_skip)
            }
            presenter.bind()
            presenter.bind()
            area.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            area.layout(0, 0, 360, 640)
            assertEquals(2, area.childCount)
            fun send(action: Int, x: Float) {
                val event = MotionEvent.obtain(0, 0, action, x, 140f, 0)
                try { area.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, 200f)
            send(MotionEvent.ACTION_UP, 200f)
            send(MotionEvent.ACTION_DOWN, 40f)
            send(MotionEvent.ACTION_CANCEL, 40f)
            assertEquals(0, count)
            send(MotionEvent.ACTION_DOWN, 40f)
            send(MotionEvent.ACTION_UP, 40f)
            assertEquals(1, count)
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            val overlay = area.getChildAt(1)
            assertTrue(presenter.skip())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(90))
            assertTrue(overlay.alpha > 0f && overlay.alpha < 1f)
            // The real button can be tapped while the last frame fades.
            send(MotionEvent.ACTION_DOWN, 40f)
            send(MotionEvent.ACTION_UP, 40f)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, count)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160))
            assertEquals(1, area.childCount)
            assertNull(steps.step)
        }
    }
}
