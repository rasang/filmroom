package dev.filmroom.effects

import android.app.Application
import android.content.Context
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeMotionStageHostTest {
    private class Player(context: Context) : View(context) {
        var resizes = 0
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            resizes++
        }
    }

    private class Scene(val kind: EffectKind, val horizontal: Boolean) {
        private val app = RuntimeEnvironment.getApplication()
        private val player = Player(app)
        private var photoWidth = 400
        private var photoHeight = 600
        private val stage = HomeMotionStage(app, player) {
            EffectGeometry.sceneAspect(kind, photoWidth.toFloat() / photoHeight)
        }

        fun replacePhoto() {
            photoWidth = 600
            photoHeight = 400
        }

        private fun layout(frame: Int) {
            val w = if (horizontal) 435 + 29 * frame else 640
            val h = if (horizontal) 720 else 390 + 23 * frame
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            stage.measure(exact(w), exact(h))
            stage.layout(0, 0, w, h)
            assertEquals(w, stage.width)
            assertEquals(h, stage.height)

            // Compare the transformed scene (excluding letterboxing) with a freshly fitted GL frame.
            val original = HomeMotionLayout.fit(player.width, player.height, kind, photoWidth, photoHeight)
            val target = HomeMotionLayout.fit(w, h, kind, photoWidth, photoHeight)
            assertEquals(player.scaleX, player.scaleY, .0001f)
            assertEquals(target.width.toFloat(), original.width * player.scaleX, 3f)
            assertEquals(target.height.toFloat(), original.height * player.scaleY, 3f)
            val center = floatArrayOf(player.width / 2f, player.height / 2f)
            player.matrix.mapPoints(center)
            assertEquals(w / 2f, player.left + center[0], .51f)
            assertEquals(h / 2f, player.top + center[1], .51f)
        }

        fun playbackAndFold(reverse: Boolean) {
            layout(0)
            val original = player.resizes
            stage.updateResize(toolsMoving = false, stripMoving = true, playing = true, zoom = 1f)
            for (i in 1..12) layout(i)
            stage.updateResize(true, true, true, 1f)
            for (i in 13..23) layout(i)
            stage.updateResize(true, false, true, 1f)
            for (i in 24..30) layout(i)
            stage.updateResize(false, false, true, 1f)
            layout(30)
            assertEquals("No resize on the final animation frame during playback", original, player.resizes)
            if (reverse) {
                stage.updateResize(false, true, true, 1f)
                for (i in 29 downTo 12) layout(i)
                stage.updateResize(false, true, false, 1f)
                for (i in 11 downTo 0) layout(i)
                assertEquals(original, player.resizes)
            }
            stage.updateResize(false, false, false, 1f)
            layout(if (reverse) 0 else 30)
            assertEquals(original + if (reverse) 0 else 1, player.resizes)
            assertEquals(1f, player.scaleX, 0f)
            assertEquals(0f, player.translationY, 0f)
            assertEquals(0f, player.translationX, 0f)
        }

        fun travel(start: Int, end: Int, cancel: Boolean = false) {
            layout(start)
            val before = player.resizes
            stage.deferResize = true
            for (i in 1..30) {
                layout(start + (end - start) * i / 30)
                assertEquals("player resized during drag at frame $i", before, player.resizes)
            }
            if (cancel) {
                for (i in 29 downTo 0) {
                    layout(start + (end - start) * i / 30)
                    assertEquals("player resized during spring back", before, player.resizes)
                }
            }
            // The stage bounds no longer change when settling. The switch must still relayout the child.
            stage.deferResize = false
            layout(if (cancel) start else end)
            assertEquals(before + if (cancel) 0 else 1, player.resizes)
            assertEquals(stage.width, player.width)
            assertEquals(stage.height, player.height)
            assertEquals(1f, player.scaleX, 0f)
            assertEquals(1f, player.scaleY, 0f)
            assertEquals(0f, player.x, 0f)
            assertEquals(0f, player.y, 0f)
        }
    }

    @Test fun duringSettlementTheNewTapIsMappedToTheOriginalSurface() {
        val app = RuntimeEnvironment.getApplication()
        val player = Player(app)
        val stage = HomeMotionStage(app,player) { .5f }
        fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        stage.measure(exact(400),exact(300))
        stage.layout(0,0,400,300)
        stage.deferResize = true
        stage.measure(exact(400),exact(600))
        stage.layout(0,0,400,600)
        val down = MotionEvent.obtain(10,10,MotionEvent.ACTION_DOWN,160f,220f,0)
        try {
            var delivered = false
            stage.forwardTouch(down) {
                assertEquals(180f,it.x,.01f)
                assertEquals(110f,it.y,.01f)
                delivered = true
                true
            }
            assertEquals(true,delivered)
            assertEquals(160f,down.x,0f)
            assertEquals(220f,down.y,0f)
        } finally { down.recycle() }
    }

    @Test fun playbackAndOverlappingAnimationsShareOneResizeAtRest() {
        for (kind in EffectKind.entries) for (wide in listOf(true, false)) {
            Scene(kind, wide).playbackAndFold(false)
            Scene(kind, wide).playbackAndFold(true)
        }
    }

    @Test fun magnificationMustNotExposeUnrenderedPartsOfTheSurface() {
        val app = RuntimeEnvironment.getApplication()
        val player = Player(app)
        val stage = HomeMotionStage(app, player) { 2f }
        fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        stage.measure(exact(640), exact(390))
        stage.layout(0, 0, 640, 390)
        stage.updateResize(false, true, true, 2f)
        stage.measure(exact(640), exact(454))
        stage.layout(0, 0, 640, 454)
        assertEquals(454, player.height)
        assertEquals(1f, player.scaleY, 0f)
    }

    @Test fun phoneHeightChangesResizeTheSurfaceOnlyAtRest() {
        for (kind in EffectKind.entries) {
            val scene = Scene(kind, horizontal = false)
            scene.travel(0, 30)
            scene.replacePhoto()
            scene.travel(30, 0)
        }
    }

    @Test fun tabletWidthChangesUseTheCurrentSceneAspect() {
        for (kind in EffectKind.entries) {
            val scene = Scene(kind, horizontal = true)
            scene.travel(0, 30)
            scene.replacePhoto()
            scene.travel(30, 0)
        }
    }

    @Test fun cancellationRestoresTheOriginalTransformWithoutResizing() {
        for (kind in EffectKind.entries) for (horizontal in listOf(false, true)) {
            Scene(kind, horizontal).travel(0, 30, cancel = true)
        }
    }
}
