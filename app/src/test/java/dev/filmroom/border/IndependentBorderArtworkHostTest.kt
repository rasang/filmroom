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
                val s=IndependentBorderSelection.Template(style,modelMark="TEST",frame=27,
                    mediumFormat=format,portrait=format==MediumFormat.MF645)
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
                if(format==MediumFormat.MF67)height67=rows
                else assertEquals("$style $format changed physical glyph height",height67,rows)
            }
        }
    }
}
