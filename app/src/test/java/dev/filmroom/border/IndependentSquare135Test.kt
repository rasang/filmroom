package dev.filmroom.border

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IndependentSquare135Test {
    private val style = IndependentBorderTemplate.SOLID_SQUARES_135
    private val selection = IndependentBorderSelection.Template(style, frame = 27, modelMark = "KODAK 160NC")
    private val assets get() = RuntimeEnvironment.getApplication().assets

    @Test fun tracksMatchTheThreeVisibleIntervalsOfThe160ncNegative() {
        val lower = IndependentBorderArtwork.Detail(style, assets, Rect(0, 1280, 1520, 1400))
        val image = lower.render(selection)
        val old = lower.render(selection.copy(artworkVersion = 4))
        // Samples at the centres of the modules read from frames 26A / 27 / 27A.
        val expected = listOf(
            "1010101001111010110110101000101",
            "1010101001111010110110110000101",
            "1010101001111010110110111010101"
        )
        val clock = "1111101010101010101010101010111"
        for (i in expected.indices) {
            assertEquals(expected[i], IndependentSquare135.dataTrack(53 + i))
            for (bit in 0..30) {
                val x = 516 + (i - 1) * 760 + 16 * bit + 8
                if (x !in 0 until image.width) continue
                assertEquals(clock[bit] == '1', Color.red(image.getPixel(x, 1344 - 1280)) > 100)
                assertEquals(expected[i][bit] == '1', Color.red(image.getPixel(x, 1381 - 1280)) > 100)
            }
        }
        for (index in 0..121) {
            val bits = IndependentSquare135.dataTrack(index)
            assertEquals(index, bits.substring(18, 25).toInt(2))
            assertEquals(0, bits.substring(6, 27).count { it == '1' } % 2)
        }
        assertEquals(23, IndependentSquare135.dataTrack(null).length)
        val last = lower.render(selection.copy(frame = 99))
        assertFalse(last.sameAs(image))
        assertFalse(old.sameAs(image))
        for (x in 0 until 1520) {
            assertEquals(old.getPixel(x, 1286-1280), image.getPixel(x, 1286-1280))
            assertTrue(Color.red(image.getPixel(x, 1323-1280)) < 64)
        }
        listOf(image, old, last).forEach { it.recycle() }
    }

    @Test fun lastNumberedHalfFrameStaysContinuousAcrossFrames60And61() {
        val lower = IndependentBorderArtwork.Detail(style, assets, Rect(0, 1280, 1520, 1400))
        val frames = (60..62).map { lower.render(selection.copy(frame = it)) }
        val frozen61 = lower.render(selection.copy(frame = 61, artworkVersion = 5))
        try {
            fun verify(start: Int, halfFrame: Int?) {
                val data = IndependentSquare135.dataTrack(halfFrame)
                val clock = IndependentSquare135.clockTrack(data.length)
                for (bit in data.indices) {
                    val x = start + 16 * bit + 8
                    val image = frames[x / 1520]
                    fun printed(y: Int) = Color.red(image.getPixel(x % 1520, y - 1280)) > 100
                    assertEquals("clock at x=$x", clock[bit] == '1', printed(1344))
                    assertEquals("data at x=$x", data[bit] == '1', printed(1381))
                }
            }
            verify(1276, 121) // Both halves of 60A still carry the frame number.
            verify(1520 + 580, null) // 61 and 61A use the shorter product-only code.
            verify(1520 + 1340, null)
            // The final clock module of 60A is absent in a queued v5 frame 61.
            assertTrue(Color.red(frames[1].getPixel(244, 1344 - 1280)) > 100)
            assertTrue(Color.red(frozen61.getPixel(244, 1344 - 1280)) < 64)
        } finally {
            frozen61.recycle()
            frames.forEach { it.recycle() }
        }
    }

    @Test fun squarePairsStayWithTheTextAndDisappearWhenItIsCleared() {
        val upper = IndependentBorderArtwork.Detail(style, assets, Rect(0, 0, 1520, 80))
        fun pixels(model: String): List<Int> {
            val image = upper.render(selection.copy(modelMark = model))
            return try {
                (730 until 1460).filter { x -> (8..54).any { y -> Color.red(image.getPixel(x, y)) > 100 } }
            } finally { image.recycle() }
        }
        assertTrue(pixels("").isEmpty())
        for (mark in listOf("A", "S-200", "KODAK 160NC", "KODAK PORTRA 400", "W".repeat(32))) {
            val ink = pixels(mark)
            val first = ink.first()
            val last = ink.last()
            assertEquals((first..first+38).toList() + (first+55..first+93).toList(), ink.take(78))
            assertEquals((last-93..last-55).toList() + (last-38..last).toList(), ink.takeLast(78))
            assertTrue(mark, ink[78] - (first+93) in 17..25)
            assertTrue(mark, (last-93) - ink[ink.size-79] in 17..25)
        }
    }

    @Test fun monochromeAffectsOnlyTheFrameIncludingTheInteractiveOverlay() {
        val state = EditorState(filmStock = "ilford_hp5_plus_400").selectIndependentBorder(selection)
        val bw = state.independentSnapshot(576, 384, 576, 384)!!
        val color = state.copy(filmStock = "kodak_portra_400").independentSnapshot(576, 384, 576, 384)!!
        val art = IndependentBorderArtwork.load(bw, assets) {}
        val photo = Bitmap.createBitmap(576, 384, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val out = BorderPreview.compose(photo, bw, art)
        val overlay = InteractiveBorderPreview.create(bw, art)
        val reverted = BorderPreview.compose(photo, color, art)
        assertEquals(Color.RED, out.getPixel(out.width / 2, out.height / 2))
        var amber = 0
        for (y in 0 until out.height) for (x in 0 until out.width) {
            if (Color.alpha(overlay.getPixel(x,y)) == 0) continue
            val pixel = out.getPixel(x, y)
            if (Color.red(pixel) != Color.green(pixel) || Color.green(pixel) != Color.blue(pixel))
                fail("Tinted edge at $x, $y")
            assertEquals(pixel, overlay.getPixel(x,y))
            val restored = reverted.getPixel(x,y)
            if (Color.red(restored) - Color.blue(restored) > 50) amber++
        }
        assertTrue(amber > 100)
        listOf(out, photo, overlay, reverted).forEach { it.recycle() }
    }
}
