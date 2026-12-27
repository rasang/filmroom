package dev.filmroom.border

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import dev.filmroom.export.ExportGeometry
import dev.filmroom.imprint.ImprintPlan
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.io.OutputColorSpace
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.model.EditorState
import dev.filmroom.model.FilmProfileCapabilities
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IndependentNegativeBorderHostTest {
    private val template = IndependentBorderSelection.Template(
        IndependentBorderTemplate.SOLID_SQUARES_135, frame = 24, modelMark = "CUSTOM")
    private val direct = EditorState(outputRoute = "direct").selectIndependentBorder(template)

    @Test fun onlyDirectNegativesHaveABaseAndTheOverlayFollowsTheRoute() {
        for ((stock, kind) in FrameProfileCatalog.kinds) {
            val state = direct.copy(filmStock = stock)
            val base = state.independentNegativeBase
            assertEquals(stock, kind == FrameAppearanceContext.FilmKind.NEGATIVE, base != null)
            if (base != null) {
                if (stock in FilmProfileCapabilities.monochromeFilms) {
                    assertEquals(stock, Color.red(base), Color.green(base))
                    assertEquals(stock, Color.red(base), Color.blue(base))
                } else {
                    assertTrue(stock, Color.red(base) > Color.green(base) && Color.green(base) > Color.blue(base))
                }
            }
            assertNull(stock, state.selectPaper("none").independentNegativeBase)
        }
        assertNull(direct.copy(filmStock = "none").independentNegativeBase)
        fun freeze(p: EditorState) = ExportGeometry.freeze(p, 576, 384, 576, 384).border!!
        val scan = freeze(direct)
        val print = freeze(direct.selectOutputRoute("print"))
        assertNotNull(scan.independentNegativeBase)
        assertNull(print.independentNegativeBase)
        assertFalse(direct.matchesIndependentSnapshot(print))
        assertNotEquals(InteractiveBorderPreview.key(print), InteractiveBorderPreview.key(scan))
        assertNotEquals(scan, freeze(direct.copy(filmStock = "fujifilm_c200")))
        assertEquals(print, freeze(direct.copy(filmStock = "fujifilm_provia_100f")))
        assertEquals(scan, BorderSnapshot.fromJson(scan.json()))
        assertFalse(direct.json().toString().contains("independentNegativeBase"))
    }

    @Test fun allTemplatesReverseTheMaterialAndInkButKeepTheAperture() {
        val assets = RuntimeEnvironment.getApplication().assets
        val before = FloatArray(3)
        val after = FloatArray(3)
        for (style in IndependentBorderTemplate.entries) {
            val t = IndependentBorderSelection.Template(style, modelMark = "CUSTOM", frame = 27)
            val params = direct.selectIndependentBorder(t)
            val scan = params.independentSnapshot(720, 480, 720, 480)!!
            val print = params.selectOutputRoute("print").independentSnapshot(720, 480, 720, 480)!!
            val art = IndependentBorderArtwork.load(print, assets) {}
            art.validate(scan)
            assertEquals(1.0, art.photoCoverage(scan, scan.outputWidth / 2.0, scan.outputHeight / 2.0))
            var blank = 0
            var ink = 0
            for (y in 0 until scan.outputHeight) {
                if (y in scan.top until scan.top + scan.photoHeight) continue
                for (x in 0 until scan.outputWidth step 2) {
                    if (art.holeCoverage(scan, x + .5, y + .5) > 0) continue
                    art.sample(print, x + .5, y + .5, before)
                    art.sample(scan, x + .5, y + .5, after)
                    if (before[0] < .15f && after[0] > .73f && after[0] > after[1] && after[1] > after[2]) blank++
                    if (before[0] > .42f && after[0] < .35f) ink++
                }
            }
            assertTrue("No negative base on $style", blank > 100)
            assertTrue("No dark ink on $style", ink > 20)
        }
    }

    @Test fun floatExportMatchesThePreviewRailAndLeavesHdrPhotoSamplesAlone() {
        val assets = RuntimeEnvironment.getApplication().assets
        val dir = Files.createTempDirectory("negative-rail").toFile()
        val photo = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        try {
            val src = dir.resolve("photo.rgb")
            val dst = dir.resolve("border.rgb")
            val input = ByteBuffer.allocate(360 * 240 * 12).order(ByteOrder.LITTLE_ENDIAN)
            repeat(360 * 240) { input.putFloat(1.25f).putFloat(.25f).putFloat(.125f) }
            src.writeBytes(input.array())
            for (t in listOf(template.copy(format135 = Format135.XPAN, portrait = true),
                IndependentBorderSelection.Template(IndependentBorderTemplate.DOUBLE_RAIL_120))) {
                val state = direct.selectIndependentBorder(t)
                val s = ExportGeometry.freeze(state, 360, 240, 360, 240).border!!
                val art = IndependentBorderArtwork.load(s, assets) {}
                BorderCompositor.composite(src, dst, s, art, OutputColorSpace.SRGB)
                val pixels = ByteBuffer.wrap(dst.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val preview = BorderPreview.compose(photo, s, art)
                try {
                    for (y in 0 until s.outputHeight) for (x in 0 until s.outputWidth) {
                        val r = pixels.get(); val g = pixels.get(); val b = pixels.get()
                        if ((x to y) in s.independentLayout!!.aperture) {
                            assertTrue(r == 1.25f && g == .25f && b == .125f)
                        } else {
                            val srgb = OutputColorSpace.SRGB
                            assertEquals(preview.getPixel(x, y), Color.rgb(srgb.encode8(r), srgb.encode8(g), srgb.encode8(b)))
                        }
                    }
                } finally { preview.recycle() }
            }
        } finally { photo.recycle(); dir.deleteRecursively() }
    }

    @Test fun gestureOverlayMatchesPreviewAndPreservesBothHoleOptionsAndThePhoto() {
        val assets = RuntimeEnvironment.getApplication().assets
        val photo = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        try {
            for (white in listOf(false, true)) for (stock in listOf("kodak_portra_400", "ilford_hp5_plus_400")) {
                val state = direct.copy(filmStock = stock).selectIndependentBorder(template.copy(whiteHoles = white))
                val scan = state.independentSnapshot(360, 240, 360, 240)!!
                val art = IndependentBorderArtwork.load(scan, assets) {}
                val exact = BorderPreview.compose(photo, scan, art)
                val overlay = InteractiveBorderPreview.create(scan, art)
                try {
                    assertEquals(Color.CYAN, exact.getPixel(190, 175))
                    assertEquals(0, overlay.getPixel(190, 175))
                    assertEquals(if (white) Color.WHITE else Color.BLACK, exact.getPixel(24, 34))
                    for (y in 0 until scan.top) for (x in 0 until scan.outputWidth) {
                        val pixel = exact.getPixel(x, y)
                        assertEquals(pixel, overlay.getPixel(x, y))
                        if (state.isMonochromeFilm) {
                            assertEquals(Color.red(pixel), Color.green(pixel))
                            assertEquals(Color.red(pixel), Color.blue(pixel))
                        }
                    }
                } finally { exact.recycle(); overlay.recycle() }
            }
        } finally { photo.recycle() }
    }

    @Test fun edgeStampsDarkenOnDirectNegativesButPhotoDateIsUnchanged() {
        val settings = ImprintSettings(dateEnabled = true, datePlacement = "edge", manualDateTime = "2026-12-27 12:30:00")
        val metadata = PhotoMetadata.fromAttributes(mapOf("ExposureTime" to "1/250"))
        fun stamp(p: EditorState, settings: ImprintSettings): FloatArray {
            val border = p.independentSnapshot(2400, 1600, 2400, 1600)!!
            val raster = ImprintPlan.create(settings, metadata, border.outputWidth, border.outputHeight, border).stamps.single().raster
            return FloatArray(raster.width * 3) { .5f }.also {
                raster.blendRow(raster.coreTop + raster.coreHeight / 2, it, 0, OutputColorSpace.SRGB)
            }
        }
        val rail = direct.selectIndependentBorder(IndependentBorderSelection.Template(IndependentBorderTemplate.SINGLE_RAIL_120))
        val print = rail.selectOutputRoute("print")
        assertTrue(stamp(rail, settings).min() < .1f)
        assertTrue(stamp(print, settings).max() > .9f)
        val grey = stamp(rail.copy(filmStock = "ilford_hp5_plus_400"), settings)
        assertTrue(grey.min() < .1f)
        for (i in grey.indices step 3) assertTrue(grey[i] == grey[i+1] && grey[i] == grey[i+2])
        assertTrue(stamp(direct, ImprintSettings(exposure = true)).min() < .1f)
        val photo = settings.copy(datePlacement = "photo")
        assertArrayEquals(stamp(print, photo), stamp(rail, photo), 0f)
    }
}
