package dev.filmroom

import dev.filmroom.border.BorderCatalog
import dev.filmroom.border.FrameProfileCatalog
import dev.filmroom.border.MediumFormat
import dev.filmroom.border.MediumFormatStocks
import dev.filmroom.model.EditorState
import dev.filmroom.model.FrameFormatCapabilities
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class FrameFormatCapabilitiesHostTest {
    @Test fun allFilmRoutesKeepTheSameApertureAndOpticalPitchAtBothZoomTiersAndExport() {
        val app=org.robolectric.RuntimeEnvironment.getApplication()
        val profiles=app.assets.open("engine-data/profile_catalog.json").bufferedReader().use {
            org.json.JSONObject(it.readText()).getJSONArray("profiles")
        }
        var routes=0
        var fixed=0
        var medium=0
        var bare=0
        for(i in 0 until profiles.length()) {
            val profile=profiles.getJSONObject(i)
            val stock=profile.getString("id")
            val kind=FrameProfileCatalog.kinds[stock] ?: continue
            val outputs=if(kind==dev.filmroom.border.FrameAppearanceContext.FilmKind.REVERSAL)
                listOf("direct") else listOf("print","direct")
            for(route in outputs) {
                routes++
                val p=EditorState(filmStock=stock,paperStock=profile.getString("defaultPaper"),outputRoute=route,
                    filmFormatMm=if(stock=="kodak_trix")8f else 35f)
                assertTrue(dev.filmroom.roi.ZoomFramePolicy.supportsPresentation(p))
                if(!p.frameFormats.available) {
                    assertFalse(p.selectFilmBorder(true).filmBorder)
                    bare++
                }
                for(format in p.frameFormats.formats)for(portrait in listOf(false,true)) {
                    val frame=p.selectMediumFormat(format,portrait).selectFilmBorder(true)
                    val id="$stock $route $format $portrait"
                    assertEquals(id,p.json(includePresentation=false),frame.json(includePresentation=false))
                    assertTrue(id,dev.filmroom.roi.ZoomFramePolicy.supportsPresentation(frame))
                    val width=if(portrait)6144 else 8192
                    val height=if(portrait)8192 else 6144
                    val export=dev.filmroom.border.PreImagingInput.snapshot(frame,width,height,width,height)
                    assertEquals(id,format,export.mediumFormat)
                    for(edge in listOf(2048,3072)) {
                        val preview=dev.filmroom.border.PreImagingInput.snapshot(frame,
                            width*edge/8192,height*edge/8192,width,height)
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
        println("FRAME_ROUTES routes=$routes fixed=$fixed medium=$medium bare=$bare")
        assertEquals(216,routes)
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
        for(stock in FrameProfileCatalog.kinds.keys.filter{BorderCatalog.available(it,null)}) {
            val p=EditorState(filmStock=stock,filmExposure=1.2f,filmFormatMm=60f)
            assertEquals(p.copy(filmBorder=true),p.selectFilmBorder(true))
            if(MediumFormatStocks.available(stock))for(format in MediumFormat.entries) {
                val medium=p.selectMediumFormat(format,true)
                assertEquals(medium.copy(filmBorder=true),medium.selectFilmBorder(true))
                assertEquals(medium,medium.selectFilmBorder(true).selectFilmBorder(false))
            }
        }
        val unavailable=EditorState(filmStock="unknown",filmExposure=1.2f)
        assertEquals(unavailable,unavailable.selectFilmBorder(true))
        assertEquals(unavailable,unavailable.copy(filmBorder=true).selectFilmBorder(false))
    }
    @Test fun everyRegistered120OnlyStockDefaultsTo66AndCannotSelectMissing135() {
        val stocks=MediumFormatStocks.profiles.keys.filterNot{BorderCatalog.available(it,null)}
        for(stock in stocks) {
            val p=EditorState(filmStock=stock,filmExposure=1.2f,filmFormatMm=60f)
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
                assertEquals(custom.copy(filmBorder=true),custom.selectFilmBorder(true))
            }
            val switched=EditorState(filmBorder=true).selectFilm(stock,p.paperStock,"print",p.paperStock)
            assertTrue(switched.filmBorder);assertEquals(MediumFormat.MF66,switched.effectiveMediumFormat)
        }
    }
}
