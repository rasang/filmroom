package dev.filmroom.ui

import android.app.Activity
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmStoryMotionHostTest {
    @Test fun selectionFlipsOnceAndSettlesOnTheExactTileWithoutReversing() {
        val rect = Rect(29, 163, 331, 637)
        val motion = FilmStoryMotion(1f)
        for (x in listOf(63f, 180f, 297f)) {
            val dx = x - rect.exactCenterX()
            val dy = 648f - rect.exactCenterY()
            var lastY = rect.exactCenterY()
            var flips = 0
            for (i in 0..120) {
                val oldSide = motion.back
                motion.land(1f - i / 120f, rect, dx, dy, 98, 124)
                if (i != 0 && motion.back != oldSide) flips++
                if (i < 110) assertFalse(motion.atTile)
                if (i >= 116) assertTrue(motion.atTile)
                val center = floatArrayOf(rect.exactCenterX(), rect.exactCenterY())
                motion.matrix.mapPoints(center)
                assertTrue(center[1] in lastY - .01f..648.01f)
                lastY = center[1]
            }
            assertEquals(1, flips)
            assertFalse(motion.back)
            assertEquals(0f, motion.fog, 0f)
            val corners = floatArrayOf(29f, 163f, 331f, 637f)
            motion.matrix.mapPoints(corners)
            assertArrayEquals(floatArrayOf(x - 49, 586f, x + 49, 710f), corners, .001f)
        }
    }

    @Test fun matchesWebCornersAtDifferentPixelDensitiesAndOnTheWayBack() {
        // Independently projected CSS ticket corners (top left, top right, bottom right, bottom left).
        val keyframes = listOf(
            0f to floatArrayOf(126f, 362f, 234f, 362f, 234f, 534f, 126f, 534f),
            .27f to floatArrayOf(89.8f, 207.01f, 252.88f, 238.36f, 255.88f, 591.56f, 92.82f, 628.22f),
            .38f to floatArrayOf(144.22f, 204.49f, 216.23f, 147.59f, 225.24f, 659.28f, 150.96f, 611.97f),
            .50f to floatArrayOf(46.08f, 170.79f, 317.93f, 130.58f, 332.26f, 658.16f, 56.35f, 639.34f),
            .74f to floatArrayOf(6.3f, 139.61f, 338.17f, 130.3f, 355.44f, 652.6f, 19.78f, 662.78f),
            .83f to floatArrayOf(7.6f, 144.48f, 335.8f, 137.2f, 352.98f, 652.25f, 21.1f, 663.85f),
            1f to floatArrayOf(16f, 143f, 344f, 143f, 344f, 657f, 16f, 657f)
        )
        for (d in 1..4) {
            val motion = FilmStoryMotion(d.toFloat())
            val rect = Rect(16 * d, 143 * d, 344 * d, 657 * d)
            for ((p, expected) in keyframes + keyframes.reversed()) {
                motion.sample(p, rect, 0f, 48f * d, 108 * d, 172 * d)
                val points = keyframes.last().second.map { it * d }.toFloatArray()
                motion.matrix.mapPoints(points)
                for (i in points.indices) assertEquals("p=$p corner=$i density=$d", expected[i], points[i] / d, 1.5f)
                assertEquals(p >= .38f, motion.back)
                assertEquals(p == 1f, motion.matrix.isIdentity)
            }
        }
    }

    @Test fun neighborsAreReadyAtTheEdgeAndOnlyMoveOnHorizontalDrag() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val a = active.get()
            val stories = FilmStory.load(a.assets, "zh")
            val host = FrameLayout(a)
            val deck = LinearLayout(a)
            host.addView(deck)
            a.setContentView(host)
            val ids = listOf("kodak_portra_400", "cinestill_800t", "ilford_hp5_plus_400", "fujifilm_c200")
            val tiles = ids.map { FilmStockCard(a, it).also { v -> deck.addView(v, 87, 134) } }
            fun layout(width: Int = 360, height: Int = 800) {
                host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                host.layout(0, 0, width, height)
            }
            fun advance(ms: Long) {
                var remaining = ms
                while (remaining > 0) {
                    val step = minOf(16L, remaining)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
                    remaining -= step
                }
                layout()
            }
            layout()
            val layer = FilmStoryOverlay(tiles[0], deck, deck, stories, { error("Unexpected selection") }) {}
            host.addView(layer)
            layout()
            advance(800)
            fun cards() = (0 until layer.childCount).mapNotNull { layer.getChildAt(it) as? FilmStoryCard }
            fun title(c: View) = c.findViewWithTag<TextView>("film-story-title").text
            fun shown() = cards().single { it.visibility == View.VISIBLE }
            fun touch(action: Int, x: Float, y: Float = 320f) {
                val now = SystemClock.uptimeMillis()
                val e = MotionEvent.obtain(now, now, action, x, y, 0)
                try { layer.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            val first = shown()
            val second = cards().single { title(it) == stories.getValue(ids[1]).title }
            val last = cards().single { title(it) == stories.getValue(ids.last()).title }
            assertEquals(3, cards().size)
            layout(800, 360)
            assertTrue(cards().all { it.width == 469 && it.height == 313 })
            layout()
            assertTrue(cards().all { it.width == 302 && it.height == 474 })
            assertEquals(29, first.left)
            assertEquals(29, 360 - first.right)
            touch(MotionEvent.ACTION_DOWN, 180f)
            touch(MotionEvent.ACTION_MOVE, 149f)
            assertEquals(View.VISIBLE, second.visibility)
            assertEquals(329f, second.x, .1f)
            assertEquals(-31f, first.translationX, .1f)
            touch(MotionEvent.ACTION_MOVE, 245f)
            assertEquals(View.INVISIBLE, second.visibility)
            assertEquals(65f, last.x + last.width, .1f)
            touch(MotionEvent.ACTION_CANCEL, 245f)
            advance(320)
            assertSame(first, shown())
            touch(MotionEvent.ACTION_DOWN, 180f)
            touch(MotionEvent.ACTION_MOVE, 110f)
            touch(MotionEvent.ACTION_UP, 85f)
            advance(85)
            assertEquals(cards().map { it.visibility to it.x }.toString(), 2, cards().count { it.visibility == View.VISIBLE })
            assertTrue(second.x < 290f && second.x > first.x + first.width)
            advance(400)
            assertSame(second, shown())
            assertEquals(0f, second.translationX, .01f)
            assertEquals(stories.getValue(ids[1]).name, layer.accessibilityPaneTitle)
            assertEquals(3, cards().size)
            touch(MotionEvent.ACTION_DOWN, 180f)
            touch(MotionEvent.ACTION_MOVE, 240f)
            touch(MotionEvent.ACTION_UP, 245f)
            layer.dismiss()
            advance(1000)
            assertNull(layer.parent)
            assertEquals(View.VISIBLE, tiles[0].visibility)
        }
    }
}
