package dev.filmroom

import dev.filmroom.border.FrameAppearanceContext
import dev.filmroom.border.FrameProfileCatalog
import dev.filmroom.border.Format135
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat
import dev.filmroom.model.EditorState
import dev.filmroom.model.FrameFormatCapabilities
import dev.filmroom.roi.ZoomFramePolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class FrameFormatCapabilitiesHostTest {
    private fun outputs(kind:FrameAppearanceContext.FilmKind)=
        if(kind==FrameAppearanceContext.FilmKind.REVERSAL)listOf("direct") else listOf("print","direct")

    private fun supportedStates()=FrameProfileCatalog.kinds.flatMap { (stock,kind) ->
        outputs(kind).map { route ->
            EditorState(filmStock=stock,filmExposure=1.2f,filmFormatMm=60f,outputRoute=route)
        }
    }

    @Test fun allFilmRoutesKeepTheSameApertureAndOpticalPitchAtBothZoomTiersAndExport() {
        val app=org.robolectric.RuntimeEnvironment.getApplication()
        val profiles=app.assets.open("engine-data/profile_catalog.json").bufferedReader().use {
            org.json.JSONObject(it.readText()).getJSONArray("profiles")
        }
        var routes=0
        var fixed=0
        var medium=0
        var bare=0
        var independent=0
        val templates=IndependentBorderTemplate.entries.flatMap { style ->
            listOf(false,true).flatMap { portrait ->
                if(style.isMedium)MediumFormat.entries.map {
                    IndependentBorderSelection.Template(style,portrait=portrait,mediumFormat=it)
                } else Format135.entries.map {
                    IndependentBorderSelection.Template(style,portrait=portrait,format135=it)
                }
            }
        }
        for(i in 0 until profiles.length()) {
            val profile=profiles.getJSONObject(i)
            val stock=profile.getString("id")
            val kind=FrameProfileCatalog.kinds[stock] ?: continue
            for(route in outputs(kind)) {
                routes++
                val p=EditorState(filmStock=stock,paperStock=profile.getString("defaultPaper"),outputRoute=route,
                    filmFormatMm=if(stock=="kodak_trix")8f else 35f)
                assertTrue(ZoomFramePolicy.supportsPresentation(p))
                // Independent templates are drawn after imaging. A bare HD
                // surface must never replace the composite or alter its crop.
                for(template in templates) {
                    val framed=p.selectIndependentBorder(template)
                    assertFalse(ZoomFramePolicy.supportsPresentation(framed))
                    assertEquals(p.filmFormatMm,framed.filmFormatMm,0f)
                    val width=if(template.portrait)6144 else 8192
                    val height=if(template.portrait)8192 else 6144
                    val export=checkNotNull(framed.independentSnapshot(width,height,width,height))
                    assertTrue(framed.matchesIndependentSnapshot(export))
                    for(edge in listOf(2048,3072)) {
                        val preview=checkNotNull(framed.independentSnapshot(width*edge/8192,height*edge/8192,width,height))
                        assertEquals(export.composition,preview.composition)
                        assertEquals(export.independentSelection,preview.independentSelection)
                        assertEquals(export.independentNegativeBase,preview.independentNegativeBase)
                        assertEquals(export.independentMonochrome,preview.independentMonochrome)
                    }
                    independent++
                }
                if(!p.frameFormats.available) {
                    assertFalse(p.selectFilmBorder(true).filmBorder)
                    bare++
                }
                for(format in p.frameFormats.formats)for(portrait in listOf(false,true)) {
                    val frame=p.selectMediumFormat(format,portrait).selectFilmBorder(true)
                    val id="$stock $route $format $portrait"
                    assertEquals(id,p.json(includePresentation=false),frame.json(includePresentation=false))
                    assertTrue(id,ZoomFramePolicy.supportsPresentation(frame))
                    val width=if(portrait)6144 else 8192
                    val height=if(portrait)8192 else 6144
                    val export=dev.filmroom.border.PreImagingInput.snapshot(frame,width,height,width,height)
                    assertEquals(id,format,export.mediumFormat)
                    for(edge in listOf(2048,3072)) {
                        val grid=dev.filmroom.engine.refinedGrid(width,height,frame,edge)
                        assertTrue(id,maxOf(grid.width,grid.height)<=edge)
                        val preview=checkNotNull(grid.frame)
                        assertEquals(id,portrait,export.portrait)
                        assertEquals(id,export.portrait,preview.portrait)
                        assertEquals(id,export.geometryVersion,preview.geometryVersion)
                        assertEquals(id,export.stripCenterMm,preview.stripCenterMm)
                        assertEquals(id,export.assetVersion,preview.assetVersion)
                        assertEquals(id,export.appearance,preview.appearance)
                        assertEquals(id,export.mediumFormat,preview.mediumFormat)
                        assertEquals(id,export.mediumPortrait,preview.mediumPortrait)
                        assertEquals(id,export.composition,preview.composition)
                    }
                    if(format==null)fixed++ else medium++
                }
            }
        }
        println("FRAME_ROUTES routes=$routes fixed=$fixed medium=$medium bare=$bare independent=$independent")
        assertEquals(216,routes)
        assertEquals(routes*templates.size,independent)
        assertTrue(fixed>0 && medium>0)
    }

    @Test fun allFourCapabilityCombinationsOfferOnlySupportedFormats() {
        for(has135 in listOf(false,true))for(has120 in listOf(false,true)) {
            val policy=FrameFormatCapabilities(has135,has120)
            assertEquals(has135 || has120,policy.available)
            assertEquals(has135,null in policy.formats)
            assertEquals(if(has120)MediumFormat.entries.toList()else emptyList<MediumFormat>(),policy.formats.filterNotNull())
            assertEquals(if(!has135 && has120)MediumFormat.MF66 else null,policy.formatForEnable(null))
            for(format in MediumFormat.entries)assertEquals(if(has120)format else null,policy.formatForEnable(format))
        }
    }
    @Test fun existing135AndDualFormatStocksRetainTheirPresentationPreferences() {
        for(p in supportedStates().filter { it.frameFormats.has135 }) {
            // New activations use the pre-imaging path. Disabling retains
            // this preference, including when the original preset was legacy.
            assertEquals(p.copy(filmBorder=true,filmBorderStage=1),p.selectFilmBorder(true))
            if(p.frameFormats.has120)for(format in MediumFormat.entries) {
                val medium=p.selectMediumFormat(format,true)
                assertEquals(medium.copy(filmBorder=true,filmBorderStage=1),medium.selectFilmBorder(true))
                assertEquals(medium.copy(filmBorderStage=1),medium.selectFilmBorder(true).selectFilmBorder(false))
            }
        }
        val unavailable=EditorState(filmStock="unknown",filmExposure=1.2f)
        assertEquals(unavailable,unavailable.selectFilmBorder(true))
        assertEquals(unavailable,unavailable.copy(filmBorder=true).selectFilmBorder(false))
    }
    @Test fun everyRegistered120OnlyStockDefaultsTo66AndCannotSelectMissing135() {
        for(p in supportedStates().filter { it.frameFormats.has120 && !it.frameFormats.has135 }) {
            assertFalse(p.frameFormats.has135);assertTrue(p.frameFormats.has120)
            assertFalse(null in p.frameFormats.formats)
            val framed=p.selectFilmBorder(true)
            assertTrue(framed.filmBorder);assertEquals(MediumFormat.MF66,framed.effectiveMediumFormat)
            assertEquals(1.0,framed.composition.targetAspect!!,0.0)
            assertEquals(p.json(includePresentation=false),framed.json(includePresentation=false))
            assertFalse(framed.negativeWhiteHolesSupported)
            assertEquals(framed,EditorState.fromJson(framed.json()))
            assertThrows(IllegalArgumentException::class.java){framed.selectMediumFormat(null,false)}
            for(format in MediumFormat.entries) {
                val custom=p.selectMediumFormat(format,true)
                assertEquals(custom.copy(filmBorder=true,filmBorderStage=1),custom.selectFilmBorder(true))
            }
            val switched=EditorState(filmBorder=true,outputRoute=p.outputRoute).selectFilm(p.filmStock,p.paperStock,p.outputRoute,p.paperStock)
            assertTrue(switched.filmBorder);assertEquals(MediumFormat.MF66,switched.effectiveMediumFormat)
        }
    }
}
