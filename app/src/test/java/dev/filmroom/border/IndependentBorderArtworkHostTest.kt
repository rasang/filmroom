package dev.filmroom.border

import android.app.Application
import dev.filmroom.model.CompositionTransform
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IndependentBorderArtworkHostTest {
    @Test fun mediumFilmNamesAndNumbersHaveDetailWithinEachEnlargedAtlasPixel() {
        val assets = RuntimeEnvironment.getApplication().assets
        val rgb = FloatArray(3)
        // First model and frame-number slots, in the unrotated 6x7 reference crop.
        for ((style, slots) in mapOf(
            IndependentBorderTemplate.SPLIT_MARKS_120 to listOf(43..235, 408..441),
            IndependentBorderTemplate.SINGLE_RAIL_120 to listOf(134..272, 83..107),
            IndependentBorderTemplate.DOUBLE_RAIL_120 to listOf(106..237, 200..226),
            IndependentBorderTemplate.REVERSE_PLATE_120 to listOf(42..202, 335..364),
        )) {
            val selection = IndependentBorderSelection.Template(style, modelMark = "PORTRA 400", frame = 38)
            fun frame(scale: Int, template: IndependentBorderSelection.Template = selection) =
                BorderSnapshot.independent(template, 700 * scale, 560 * scale, 7000, 5600, CompositionTransform())
            val preview = frame(1)
            val small = IndependentBorderArtwork.load(preview, assets) {}
            val output = frame(6)
            val large = IndependentBorderArtwork.load(output, assets) {}
            val old = frame(6, selection.copy(artworkVersion = 3))
            val frozen = IndependentBorderArtwork.load(old, assets) {}
            // At 60 px/mm a nearest-neighbour copy would only change at multiples of six.
            fun changes(s: BorderSnapshot, art: BorderRaster, slot: Int): Int {
                val x = slots[slot]
                val y = if (slot == 1 && style != IndependentBorderTemplate.SINGLE_RAIL_120) 585 else 0
                var edges = 0
                for (row in (y + 5) * 6 until (y + 17) * 6) {
                    var last = 0f
                    for (col in x.first * 6 until (x.last + 1) * 6) {
                        art.sample(s, col + .5, row + .5, rgb)
                        if (col % 6 != 0 && kotlin.math.abs(last - rgb[0]) > .22f) edges++
                        last = rgb[0]
                    }
                }
                return edges
            }
            for (i in slots.indices) {
                assertEquals("Frozen $style/$i", 0, changes(old, frozen, i))
                assertTrue("Pixelated $style/$i", changes(output, large, i) > 30)
            }
            assertNotSame(small, large)
            assertTrue(runCatching { small.validate(output) }.isFailure)
            small.validate(preview)
        }
    }

    @Test fun highResolutionMediumInkStaysWithinTheAtlasBudget() {
        val assets = RuntimeEnvironment.getApplication().assets
        for (style in IndependentBorderTemplate.entries.filter { it.isMedium }) {
            for ((format, ppm) in listOf(MediumFormat.MF645 to 220, MediumFormat.MF617 to 118)) {
                val t = IndependentBorderSelection.Template(style, modelMark = "W".repeat(32), frame = 28,
                    mediumFormat = format, portrait = format == MediumFormat.MF645)
                val w = (format.longitudinalMm * ppm).toInt()
                val h = 56 * ppm
                val s = BorderSnapshot.independent(t, w, h, w, h, CompositionTransform())
                assertTrue(s.outputWidth.toLong() * s.outputHeight > 140_000_000)
                val art = IndependentBorderArtwork.load(s, assets) {}
                art.validate(s)
                assertTrue(art.residentBytes in 1..BorderCompositor.MAX_ATLAS_BYTES)
            }
        }
    }

    @Test fun rotatedInkMatchesTheSameUnrotatedCutAtFractionalScale() {
        val assets = RuntimeEnvironment.getApplication().assets
        val a = FloatArray(3)
        val b = FloatArray(3)
        for (format in MediumFormat.entries) {
            val t = IndependentBorderSelection.Template(IndependentBorderTemplate.SPLIT_MARKS_120, frame = 38,
                modelMark = "FUJI RHPⅢ", mediumFormat = format, portrait = format == MediumFormat.MF645)
            val w = (format.longitudinalMm * 23.71).toInt()
            val h = 1329
            val s = BorderSnapshot.independent(t, w, h, w, h, CompositionTransform())
            val r = BorderSnapshot.independent(t.copy(portrait = !t.portrait), h, w, h, w, CompositionTransform())
            val flat = IndependentBorderArtwork.load(s, assets) {}
            val turned = IndependentBorderArtwork.load(r, assets) {}
            for (bottom in listOf(false, true)) {
                var marks = 0
                val start = if (bottom) s.outputHeight - s.top else 0
                for (y in start until start + s.top) for (x in 0 until s.outputWidth step 3) {
                    flat.sample(s, x + .5, y + .5, a)
                    turned.sample(r, s.outputHeight - y - .5, x + .5, b)
                    if (a[0] > .4f) {
                        marks++
                        assertArrayEquals("$format at $x,$y", a, b, 0f)
                    }
                }
                assertTrue("$format missing rail", marks > 50)
            }
        }
    }

    @Test fun everyPackagedTemplateResolvesWithARealPhotoAperture() {
        val assets=RuntimeEnvironment.getApplication().assets
        IndependentBorderTemplate.entries.forEach { style ->
            val s=IndependentBorderSelection.Template(style)
            val frame=BorderSnapshot.independent(s,720,480,720,480,CompositionTransform())
            val raster=IndependentBorderArtwork.load(frame,assets){}
            raster.validate(frame)
            assertEquals(style.name,1.0,raster.photoCoverage(frame,frame.apertureLeft+frame.photoWidth/2.0,
                frame.apertureTop+frame.photoHeight/2.0)!!,1e-6)
        }
    }

    @Test fun frameEditLoadsThePackagedVariableFontWithoutChangingTheAperture() {
        val assets=RuntimeEnvironment.getApplication().assets
        val s=IndependentBorderSelection.Template(IndependentBorderTemplate.BARCODE_135,frame=27,modelMark="TEST 400")
        val frame=BorderSnapshot.independent(s,720,480,720,480,CompositionTransform())
        val edited=IndependentBorderArtwork.load(frame,assets){}
        val unedited=frame.copy(independentSelection=s.copy(frame=null,modelMark=null))
        val original=IndependentBorderArtwork.load(unedited,assets){}
        val y=frame.apertureTop+frame.photoHeight/2.0
        val x=frame.apertureLeft+frame.photoWidth/2.0
        assertEquals(original.photoCoverage(unedited,x,y),edited.photoCoverage(frame,x,y))
        assertEquals(original.holeCoverage(unedited,x,y),edited.holeCoverage(frame,x,y),0.0)
    }

    @Test fun every120CropUsesRealEditableArtworkAndPhysicalMarkHeight() {
        val assets=RuntimeEnvironment.getApplication().assets
        val markedRgb=FloatArray(3)
        val erasedRgb=FloatArray(3)
        for(style in IndependentBorderTemplate.entries.filter{it.isMedium}) {
            var height67:Int?=null
            val ordered=listOf(MediumFormat.MF67)+MediumFormat.entries.filter{it!=MediumFormat.MF67}
            for(format in ordered) {
                // Use an unrotated strip in this physical reference test, at exactly 10px/mm.
                val s=IndependentBorderSelection.Template(style,modelMark="KODAK PORTRA 160",frame=27,
                    mediumFormat=format,portrait=format==MediumFormat.MF645).withCurrentRenderGeometry()
                val width=(format.longitudinalMm*10).toInt()
                val snapshot=BorderSnapshot.independent(s,width,560,width,560,CompositionTransform())
                val erased=snapshot.copy(independentSelection=s.copy(modelMark=""))
                val markedArt=IndependentBorderArtwork.load(snapshot,assets){}
                val erasedArt=IndependentBorderArtwork.load(erased,assets){}
                val rows=(0 until 25).count{y->
                    (0 until snapshot.outputWidth).any{x->
                        markedArt.sample(snapshot,x+.5,y+.5,markedRgb)
                        erasedArt.sample(erased,x+.5,y+.5,erasedRgb)
                        (0..2).any{ kotlin.math.abs(markedRgb[it]-erasedRgb[it])>.12 }
                    }
                }
                assertTrue("$style $format has no editable model imprint",rows>0)
                if (style==IndependentBorderTemplate.SINGLE_RAIL_120) assertTrue("Long film name is too small",rows>=10)
                if(format==MediumFormat.MF67)height67=rows
                else assertEquals("$style $format changed physical glyph height",height67,rows)
            }
        }
    }

    @Test fun edited120CutsKeepTheSamePixelsAndDoNotPrintInTheCaptureDataGap() {
        val assets=RuntimeEnvironment.getApplication().assets
        val rgb=FloatArray(3)
        for(style in IndependentBorderTemplate.entries.filter { it.isMedium }) {
            val seen=IntArray(IndependentMediumRailPlan.CONTINUOUS_WIDTH * 50) { -1 }
            for(format in MediumFormat.entries) {
                val t=IndependentBorderSelection.Template(style,frame=28,modelMark="TEST 400",
                    shortMark=if(style.hasShortMark)"TEST" else null,
                    mediumFormat=format,portrait=format==MediumFormat.MF645).withCurrentRenderGeometry()
                val crop=checkNotNull(IndependentMediumRailPlan.crop(t))
                val w=(format.longitudinalMm*10).toInt()
                val s=BorderSnapshot.independent(t,w,560,w,560,CompositionTransform())
                val art=IndependentBorderArtwork.load(s,assets){}
                assertEquals(w+60,s.outputWidth)
                assertEquals(610,s.outputHeight)
                var overlap=0
                for(y in 0 until 50) for(x in 0 until s.outputWidth) {
                    art.sample(s,x+.5,y+.5+if(y>=25)560 else 0,rgb)
                    val color=rgb.fold(0) { value,c -> (value shl 8) or (c*255f+.5f).toInt() }
                    val at=y*IndependentMediumRailPlan.CONTINUOUS_WIDTH+crop.left+x
                    if(seen[at]!=-1) {
                        if(seen[at]!=color)fail("$style/$format changed the strip at ${crop.left+x},$y")
                        overlap++
                    }
                    seen[at]=color
                    val clear=y>=25 && (x+.5)/10.0 in crop.clearStartMm..crop.clearEndMm
                    if((clear || x<4 || x>=s.outputWidth-4) && rgb.any { it>.12f })
                        fail("$style/$format unexpected ink at $x,$y")
                }
                if(format!=MediumFormat.MF645)assertTrue(overlap>0)
            }
        }
    }

    @Test fun successiveNumbersMatchSeparateEditsAtTheOriginalStripPitch() {
        val assets=RuntimeEnvironment.getApplication().assets
        val rgb=FloatArray(3)
        // Independently measured first number bounds and distances on the four long assets.
        for((style,starts) in mapOf(
            IndependentBorderTemplate.SPLIT_MARKS_120 to listOf(636,1259),
            IndependentBorderTemplate.SINGLE_RAIL_120 to listOf(165,573,981,1389),
            IndependentBorderTemplate.DOUBLE_RAIL_120 to listOf(273,690,1107,1524),
            IndependentBorderTemplate.REVERSE_PLATE_120 to listOf(313,829,1346),
        )) {
            val top=if(style==IndependentBorderTemplate.SINGLE_RAIL_120)0 else 585
            fun numbers(frame:Int):List<List<Int>> {
                val t=IndependentBorderSelection.Template(style,frame=frame,mediumFormat=MediumFormat.MF617)
                    .withCurrentRenderGeometry()
                val s=BorderSnapshot.independent(t,1680,560,1680,560,CompositionTransform())
                val art=IndependentBorderArtwork.load(s,assets){}
                return starts.map { left -> List(25*25) { i ->
                    art.sample(s,left+i%25+.5,top+i/25+.5,rgb)
                    (rgb[0]*255f+.5f).toInt()
                } }
            }
            val series=numbers(28)
            for(i in starts.indices) {
                assertTrue("$style number ${28+i} missing",series[i].any { it>64 })
                assertTrue("$style number ${28+i} differs",series[i]==numbers(28+i).first())
            }
            assertEquals(starts.size,series.distinct().size)
            assertTrue(numbers(99).drop(1).all { samples -> samples.none { it>64 } })
        }
    }

    @Test fun hidden120LettersLeaveNoDarkOutlinesOfTheReferenceFilm() {
        val assets=RuntimeEnvironment.getApplication().assets
        for(style in IndependentBorderTemplate.entries.filter { it.isMedium }) {
            val bounds=android.graphics.Rect(0,0,720,50)
            val tile=IndependentBorderArtwork.Detail(style,assets,bounds).render(
                IndependentBorderSelection.Template(style,modelMark="",shortMark=if(style.hasShortMark)"" else null))
            try {
                val area=when(style) {
                    IndependentBorderTemplate.SPLIT_MARKS_120 -> android.graphics.Rect(225,2,418,22)
                    IndependentBorderTemplate.SINGLE_RAIL_120 -> android.graphics.Rect(130,3,209,20)
                    IndependentBorderTemplate.DOUBLE_RAIL_120 -> android.graphics.Rect(159,27,230,47)
                    else -> android.graphics.Rect(249,30,298,48)
                }
                val blank=tile.getPixel(0,0)
                for(y in area.top until area.bottom) for(x in area.left until area.right) {
                    if(tile.getPixel(x,y)!=blank) fail("$style left sample text at $x,$y")
                }
            } finally { tile.recycle() }
        }
    }

    @Test fun aLegacyShortCodeCannotLeakThroughAnEditedOrHiddenModel() {
        val assets = RuntimeEnvironment.getApplication().assets
        for (style in IndependentBorderTemplate.entries.filter { it.hasShortMark }) {
            val detail = IndependentBorderArtwork.Detail(style, assets, android.graphics.Rect(0, 0, 720, 50))
            for (model in listOf("PRO400H", "")) {
                val selection = IndependentBorderSelection.Template(style, modelMark = model, shortMark = "FUJI")
                val edited = detail.render(selection)
                val clean = detail.render(selection.copy(shortMark = ""))
                val legacy = detail.render(selection.copy(artworkVersion = 2))
                try {
                    assertTrue(edited.sameAs(clean))
                    val first = if (style == IndependentBorderTemplate.DOUBLE_RAIL_120) 159 else 249
                    val last = if (style == IndependentBorderTemplate.DOUBLE_RAIL_120) 229 else 297
                    assertTrue((first..last).any { x -> (30..46).any { y -> legacy.getPixel(x, y) != clean.getPixel(x, y) } })
                } finally {
                    edited.recycle()
                    clean.recycle()
                    legacy.recycle()
                }
            }
        }
    }

    @Test fun modelOnlyArtworkErasesFixedCodesButOlderSnapshotsKeepTheirPixels() {
        val assets = RuntimeEnvironment.getApplication().assets
        for (style in listOf(IndependentBorderTemplate.COLOR_LINES_135, IndependentBorderTemplate.REVERSE_PLATE_120)) {
            val plate = style.isMedium
            val original = IndependentBorderSelection.Template(style, modelMark = "", shortMark = if (plate) "" else null,
                artworkVersion = if (plate) 2 else 3)
            val bounds = if (plate) android.graphics.Rect(0, 0, 720, 50) else android.graphics.Rect(0, 0, 1520, 80)
            val detail = IndependentBorderArtwork.Detail(style, assets, bounds)
            val current = original.withCurrentRenderGeometry()
            val old = detail.render(original)
            val cleared = detail.render(current)
            val printed = detail.render(current.copy(modelMark = "TEST"))
            try {
                val codes = if (plate) listOf(147..191, 663..707) else listOf(298..465)
                val rows = if (plate) 5..16 else 18..77
                fun hasInk(image: android.graphics.Bitmap, columns: IntRange) =
                    rows.any { y -> columns.any { x ->
                        val red = android.graphics.Color.red(image.getPixel(x, y))
                        if (plate) red < 120 else red > 80
                    } }
                for (columns in codes) {
                    assertTrue("missing legacy control", hasInk(old, columns))
                    assertFalse("stale code on hidden label", hasInk(cleared, columns))
                    assertFalse("stale code on short model", hasInk(printed, columns))
                }
                val center = if (plate) 90..138 else 690..830
                assertFalse(hasInk(cleared, center))
                assertTrue(hasInk(printed, center))
            } finally {
                old.recycle()
                cleared.recycle()
                printed.recycle()
            }
        }
    }
}
