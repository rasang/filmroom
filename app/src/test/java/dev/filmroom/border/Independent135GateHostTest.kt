package dev.filmroom.border

import android.app.Application
import dev.filmroom.imprint.ImprintPlan
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Independent135GateHostTest {
    private val styles = IndependentBorderTemplate.entries.filterNot { it.isMedium }
    private val metadata = PhotoMetadata.fromAttributes(mapOf(
        "DateTimeOriginal" to "2025:08:17 12:34:56", "PhotographicSensitivity" to "400",
        "ExposureTime" to "1/250", "FNumber" to "56/10", "ExposureBiasValue" to "1/2", "FocalLength" to "800/1"))
    private val settings = ImprintSettings("contax_t2", exposure = true)
    private val assets get() = RuntimeEnvironment.getApplication().assets

    @Test fun nativeWindowsAndPerforationCountsFollowTheFilmInBothOrientations() {
        for (format in Format135.entries) for (portrait in listOf(false,true)) {
            val selection = IndependentBorderSelection.Template(IndependentBorderTemplate.SOLID_SQUARES_135,
                frame = 28, portrait = portrait, format135 = format)
            val along = when (format) { Format135.STANDARD -> 1440; Format135.HALF -> 720; Format135.XPAN -> 2600 }
            val count = when (format) { Format135.STANDARD -> 8; Format135.HALF -> 4; Format135.XPAN -> 14 }
            val rotated = portrait xor (format == Format135.HALF)
            val w = if (rotated) 960 else along
            val h = if (rotated) along else 960
            val b = EditorState().selectIndependentBorder(selection).independentSnapshot(w,h,w,h)!!
            assertEquals(w,b.photoWidth)
            assertEquals(h,b.photoHeight)
            assertEquals(w.toDouble()/h,b.composition.targetAspect!!,1e-9)
            assertEquals(if (rotated) 1400 else count*190,b.outputWidth)
            assertEquals(if (rotated) count*190 else 1400,b.outputHeight)
            assertEquals(b,BorderSnapshot.fromJson(b.json()))
            val raster = IndependentBorderArtwork.load(b,assets){}
            for (y in listOf(136,1264)) {
                val holes = (0 until count*190).filter { x ->
                    if (rotated) raster.holeCoverage(b,1400-y-.5,x+.5) > .5
                    else raster.holeCoverage(b,x+.5,y+.5) > .5
                }
                assertEquals(count,holes.zipWithNext().count { (a,z) -> z>a+1 }+1)
                assertTrue((0 until count).all { it*190+95 in holes })
            }
        }
    }

    @Test fun datesRemainInThePhotoAndCaptureDataStaysInTheGaps() {
        for (style in styles) for (format in listOf(Format135.HALF, Format135.XPAN)) {
            for (portrait in listOf(false,true)) for ((w,h) in listOf(384 to 256,256 to 384,1536 to 1024)) {
                val s = IndependentBorderSelection.Template(style, format135 = format, portrait = portrait)
                val b = EditorState().selectIndependentBorder(s).independentSnapshot(w,h,6000,4000)!!
                val plan = ImprintPlan.create(settings,metadata,b.outputWidth,b.outputHeight,b)
                val label = "$style $format $portrait ${w}x$h"
                assertEquals(label,0,plan.omittedFieldCount)
                assertEquals(label,6,plan.stamps.size)
                val date = plan.stamps.first()
                assertTrue(label,date.left >= b.left && date.top >= b.top &&
                    date.right <= b.left+b.photoWidth && date.bottom <= b.top+b.photoHeight)
                val layout = b.independentLayout!!
                val positions = plan.stamps.drop(1).map { stamp ->
                    val x = (stamp.left + stamp.right) / 2
                    val y = (stamp.top + stamp.bottom) / 2
                    val (u,v) = layout.artworkPoint(x,y)
                    assertEquals(label,255,IndependentFull135.opacity(u,v,layout.unitsPerPixel))
                    assertTrue(label,v < 220 || v >= 1180)
                    if (v >= 1180 && style == IndependentBorderTemplate.COLOR_LINES_135) {
                        val coreHeight = if (layout.rotated) stamp.raster.coreWidth else stamp.raster.coreHeight
                        assertTrue(label, v + (coreHeight - 1) * layout.unitsPerPixel / 2 < 1228)
                    }
                    v < 220
                }
                assertEquals(label,if (format == Format135.HALF) listOf(true,true,true,false,false)
                    else List(5){true},positions)
            }
        }
    }

    @Test fun halfFrameKeepsFocalLengthBelowWhenSomeExposureFieldsAreMissing() {
        val s = IndependentBorderSelection.Template(styles.first(), format135 = Format135.HALF, portrait = true)
        val b = EditorState().selectIndependentBorder(s).independentSnapshot(720,960,720,960)!!
        val partial = PhotoMetadata.fromAttributes(mapOf("FNumber" to "56/10", "FocalLength" to "65/1"))
        val plan = ImprintPlan.create(settings,partial,b.outputWidth,b.outputHeight,b)
        assertEquals(2,plan.stamps.size)
        assertTrue(plan.stamps.first().bottom <= b.top)
        assertTrue(plan.stamps.last().top >= b.top + b.photoHeight)
    }

    @Test fun oldRecipesStayStandardAndInvalidCombinationsAreRejected() {
        val s = IndependentBorderSelection.Template(styles.first())
        assertFalse(s.json().has("format135"))
        assertEquals(s,IndependentBorderSelection.fromJson(s.json()))
        val medium = IndependentBorderSelection.Template(IndependentBorderTemplate.DOUBLE_RAIL_120)
        for (invalid in listOf(s.json().put("format135","unknown"),medium.json().put("format135","HALF"),
            s.json().put("format135","XPAN").put("artworkVersion",1))) {
            assertTrue(runCatching { IndependentBorderSelection.fromJson(invalid) }.isFailure)
        }
    }
}
