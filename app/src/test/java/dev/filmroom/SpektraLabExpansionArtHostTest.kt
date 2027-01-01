package dev.filmroom

import android.graphics.BitmapFactory
import dev.filmroom.border.BorderCatalog
import dev.filmroom.border.FrameAppearanceContext
import dev.filmroom.border.MediumFormatStocks
import dev.filmroom.border.PreImagingInput
import dev.filmroom.border.Reviewed135ImprintGeometry
import dev.filmroom.border.SpektraLab135Definitions
import dev.filmroom.border.StraightAlphaBorderLoader
import dev.filmroom.model.CompositionTransform
import dev.filmroom.model.EditorState
import dev.filmroom.ui.FilmStockArtwork
import java.security.MessageDigest
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpektraLabExpansionArtHostTest {
    private val archived = ArchivedToolbarBorders()
    @org.junit.After fun releaseArchivedFrames() = archived.close()

    private val app get() = RuntimeEnvironment.getApplication()
    private fun sha(data:ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString(""){"%02x".format(it)}

    @Test fun reviewedModelsAndPhysicalAliasesDoNotGrantEachOthersFrames() {
        val manifest=JSONObject(app.assets.open("film-rolls/spektralab-expansion.json").reader().use{it.readText()})
        val rows=manifest.getJSONArray("assets")
        val ids=setOf(
            "fujifilm_200", "fujifilm_400", "fujifilm_64t_type_ii",
            "fujifilm_astia_100f", "fujifilm_eterna_250", "fujifilm_eterna_250d",
            "fujifilm_eterna_400", "fujifilm_eterna_500", "fujifilm_eterna_vivid_160",
            "fujifilm_f_64d", "fujifilm_neopan_1600", "fujifilm_neopan_400",
            "fujifilm_nexia_400", "fujifilm_nexia_800", "fujifilm_nexia_a200",
            "fujifilm_npl_160", "fujifilm_pro_160c", "fujifilm_pro_160s",
            "fujifilm_pro_800z", "fujifilm_provia_400f", "fujifilm_reala_500d",
            "fujifilm_sensia_100", "fujifilm_sensia_200", "fujifilm_sensia_400",
            "fujifilm_superia_100", "fujifilm_superia_1600", "fujifilm_superia_200",
            "fujifilm_superia_reala", "fujifilm_superia_xtra_800", "fujifilm_true_definition_400",
            "fujifilm_velvia_100f", "fujifilm_velvia_50", "ilford_delta_100",
            "ilford_delta_3200", "ilford_delta_400", "ilford_fp4_plus_125",
            "ilford_ortho_plus_80", "ilford_pan_f_plus_50", "ilford_sfx_200",
            "ilford_xp2_super_400", "kodak_ektachrome_100_plus", "kodak_ektachrome_100d_7294",
            "kodak_ektachrome_160t", "kodak_ektachrome_320t", "kodak_ektachrome_400x",
            "kodak_ektachrome_64", "kodak_ektachrome_64t", "kodak_ektachrome_e100g",
            "kodak_ektachrome_e100vs", "kodak_ektachrome_e200", "kodak_ektachrome_p1600",
            "kodak_ektapress_pj100", "kodak_ektapress_pj800", "kodak_elite_chrome_200",
            "kodak_elite_chrome_400", "kodak_elite_chrome_extra_color_100", "kodak_high_definition_200",
            "kodak_high_definition_400", "kodak_kodachrome_200", "kodak_kodachrome_25",
            "kodak_plus_x_125", "kodak_portra_100t", "kodak_portra_160nc",
            "kodak_portra_160vc", "kodak_portra_400nc", "kodak_portra_400vc",
            "kodak_pro_100", "kodak_pro_400mc", "kodak_pro_image_100",
            "kodak_profoto_100", "kodak_royal_gold_100", "kodak_royal_gold_200",
            "kodak_royal_gold_400", "kodak_royal_supra_400", "kodak_supra_400",
            "kodak_tmax_400", "kodak_tmax_p3200", "kodak_ultra_color_100uc",
            "kodak_ultra_color_400uc", "kodak_vericolor_iii", "kodak_vision2_100t",
            "kodak_vision2_200t", "kodak_vision2_250d", "kodak_vision2_500t",
            "kodak_vision2_50d", "kodak_vision2_expression_500t", "kodak_vision_200t",
            "kodak_vision_250d", "kodak_vision_320t", "kodak_vision_500t",
            "kodak_vision_800t",
            "kodak_supra_200", "kodak_royal_supra_200", "kodak_vision_500t_5263",
        )
        assertEquals(ids,(0 until rows.length()).map{rows.getJSONObject(it).getString("profile_id")}.toSet())
        for(i in 0 until rows.length()) {
            val item=rows.getJSONObject(i)
            val id=item.getString("profile_id")
            val path=FilmStockArtwork.assetPath(id)!!
            assertEquals("film-rolls/"+item.getString("path"),path)
            val bytes=app.assets.open(path).use{it.readBytes()}
            assertEquals(item.getInt("bytes"),bytes.size)
            assertEquals(item.getString("sha256"),sha(bytes))
            val b=BitmapFactory.decodeByteArray(bytes,0,bytes.size)
            try {
                assertEquals(240,b.width);assertEquals(240,b.height);assertTrue(b.hasAlpha())
                val pixels=IntArray(240*240);b.getPixels(pixels,0,240,0,0,240,240)
                assertTrue(pixels.any { it ushr 24 == 0 })
                assertTrue(pixels.any { it ushr 24 == 255 })
            } finally { b.recycle() }
        }
        assertEquals(FilmStockArtwork.assetPath("kodak_ektachrome_100"),FilmStockArtwork.assetPath("kodak_ektachrome_e100_2"))
        assertEquals(FilmStockArtwork.assetPath("kodak_doublex"),FilmStockArtwork.assetPath("kodak_double_x_5222"))
        assertTrue(BorderCatalog.available("kodak_pro_image_100"))
        assertFalse(BorderCatalog.available("kodak_pro_100"))
        assertTrue(BorderCatalog.available("ilford_delta_100"))
        assertFalse(BorderCatalog.available("kodak_ektachrome_e100g"))
        assertTrue(BorderCatalog.available("kodak_ektachrome_e100vs"))
        assertNotNull(FilmStockArtwork.assetPath("fujifilm_superia_200"))
        assertNotNull(FilmStockArtwork.assetPath("fujifilm_pro_160s"))
        assertNotNull(FilmStockArtwork.assetPath("fujifilm_nexia_400"))
        assertNotNull(FilmStockArtwork.assetPath("kodak_ektachrome_100d_7294"))
        assertFalse(BorderCatalog.available("fujifilm_nexia_400"))
        assertFalse(BorderCatalog.available("kodak_supra_200"))
        assertFalse(BorderCatalog.available("kodak_royal_supra_200"))
        assertFalse(BorderCatalog.available("kodak_vision_500t_5263"))
        assertTrue(BorderCatalog.available("kodak_ektachrome_100d_7294"))
    }

    @Test fun measuredPitchAndReviewAssetsResolveForEverySupportedPresentationRoute() {
        BorderCatalog.initialize(app.assets){dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false)}
        val stockRoutes=mapOf("ilford_fp4_plus_125" to listOf("print","direct"),
            "fujifilm_superia_200" to listOf("print","direct"),"kodak_vision_500t" to listOf("print","direct"),
            "fujifilm_velvia_50" to listOf("direct"),"kodak_ektachrome_e100vs" to listOf("direct"),
            "ilford_delta_100" to listOf("print"),"ilford_delta_400" to listOf("print"),
            "ilford_pan_f_plus_50" to listOf("print"),"ilford_sfx_200" to listOf("print"),
            "ilford_ortho_plus_80" to listOf("print"),"ilford_delta_3200" to listOf("direct"),
            "ilford_xp2_super_400" to listOf("direct","print"),
            "kodak_tmax_p3200" to listOf("direct","print"),"kodak_plus_x_125" to listOf("print"),
            "kodak_tmax_400" to listOf("direct"),"fujifilm_astia_100f" to listOf("direct"),
            "kodak_kodachrome_200" to listOf("direct"),"kodak_pro_image_100" to listOf("print","direct"),
            "fujifilm_400" to listOf("direct"),"fujifilm_sensia_100" to listOf("direct"),
            "fujifilm_neopan_1600" to listOf("print"),"fujifilm_200" to listOf("print"),"fujifilm_provia_400f" to listOf("direct"), "kodak_elite_chrome_200" to listOf("direct"), "fujifilm_sensia_400" to listOf("direct"), "kodak_ektachrome_64" to listOf("direct"), "kodak_ektachrome_64t" to listOf("direct"), "fujifilm_superia_100" to listOf("direct"), "fujifilm_superia_reala" to listOf("print"), "fujifilm_neopan_400" to listOf("print"), "kodak_ektachrome_160t" to listOf("direct"), "kodak_ultra_color_400uc" to listOf("print"), "kodak_portra_160vc" to listOf("print"), "kodak_portra_400nc" to listOf("print"), "kodak_portra_400vc" to listOf("print"), "kodak_portra_160nc" to listOf("print"), "kodak_ektapress_pj800" to listOf("print"), "kodak_ektachrome_100_plus" to listOf("direct"), "kodak_elite_chrome_extra_color_100" to listOf("direct"), "kodak_ektachrome_p1600" to listOf("direct"), "kodak_elite_chrome_400" to listOf("direct"), "fujifilm_sensia_200" to listOf("direct"), "kodak_ektachrome_e200" to listOf("direct"), "kodak_pro_400mc" to listOf("print"), "kodak_high_definition_400" to listOf("print"))
        val reversalStocks = setOf(
            "fujifilm_velvia_50", "kodak_ektachrome_e100vs", "fujifilm_astia_100f", "kodak_kodachrome_200",
            "fujifilm_sensia_100", "fujifilm_provia_400f", "kodak_elite_chrome_200", "fujifilm_sensia_400",
            "kodak_ektachrome_64", "kodak_ektachrome_64t", "kodak_ektachrome_160t", "kodak_ektachrome_100_plus",
            "kodak_elite_chrome_extra_color_100", "kodak_ektachrome_p1600", "kodak_elite_chrome_400",
            "fujifilm_sensia_200", "kodak_ektachrome_e200",
        )
        val dualGaugeStocks = setOf("fujifilm_velvia_50", "kodak_ektachrome_100_plus")
        assertEquals(stockRoutes.keys,SpektraLab135Definitions.stocks)
        assertEquals(51,SpektraLab135Definitions.definitions.map{it.assetPath}.toSet().size)
        val worker=Executors.newSingleThreadExecutor()
        try {
            for((id,routes) in stockRoutes) {
                assertEquals(id in dualGaugeStocks,MediumFormatStocks.available(id))
                for(route in routes)for(white in listOf(false,true)) {
                    val frame=BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),white,route)
                    val reversal=id in reversalStocks
                    val material=if(route=="direct" && !reversal) FrameAppearanceContext.Material.NEGATIVE_TRANSMISSION else FrameAppearanceContext.Material.POSITIVE_DISPLAY
                    assertEquals(id,frame.stock)
                    assertEquals(material,frame.appearance!!.material)
                    assertEquals(if(white || reversal) 0xffffff else 0,frame.appearance!!.holeMatteSrgb)
                    assertNotNull(Reviewed135ImprintGeometry.layout(frame))
                    BorderCatalog.verifySnapshot(frame)
                    val raster=worker.submit<dev.filmroom.border.BorderRaster>{archived.resolve(frame)}.get()
                    assertEquals(id,raster.stock)
                    raster.validate(frame)
                    val centerX=frame.frameOriginX+19.0*frame.pixelsPerMm
                    val centerY=frame.frameOriginY+17.5*frame.pixelsPerMm
                    val holeX=frame.frameOriginX+2.35*frame.pixelsPerMm
                    val holeY=frame.frameOriginY+3.2*frame.pixelsPerMm
                    assertEquals(1.0,raster.photoCoverage(frame,centerX,centerY)!!,1e-9)
                    assertEquals(0.0,raster.holeCoverage(frame,centerX,centerY),1e-9)
                    assertEquals(0.0,raster.photoCoverage(frame,holeX,holeY)!!,1e-9)
                    assertEquals(1.0,raster.holeCoverage(frame,holeX,holeY),1e-9)
                }
            }
        } finally { worker.shutdownNow() }

        for((alternate,same,route) in listOf(Triple("kodak_ektachrome_e100_2","kodak_ektachrome_100","direct"),
             Triple("kodak_double_x_5222","kodak_doublex","print"))) {
            val selected=EditorState(filmStock=alternate,outputRoute=route).selectFilmBorder(true)
            assertEquals(alternate,EditorState.fromJson(selected.json()).filmStock)
            assertEquals(same,selected.frameStock)
            assertTrue(selected.filmBorder)
            val frozen=PreImagingInput.snapshot(selected,360,240,360,240)
            assertEquals(same,frozen.stock)
            assertEquals(route,frozen.appearance!!.outputRoute)
            BorderCatalog.verifySnapshot(frozen)
        }
        assertFalse(SpektraLab135Definitions.supports("kodak_ultra_color_400uc", "direct"))
        assertFalse(SpektraLab135Definitions.supports("kodak_portra_160vc", "direct"))
        assertFalse(SpektraLab135Definitions.supports("kodak_portra_400vc", "direct"))
        assertFalse(SpektraLab135Definitions.supports("kodak_portra_160nc", "direct"))
        assertFalse(SpektraLab135Definitions.supports("kodak_ektapress_pj800", "direct"))
        assertFalse(SpektraLab135Definitions.supports("kodak_ektachrome_100_plus", "print"))
        assertFalse(SpektraLab135Definitions.supports("kodak_elite_chrome_extra_color_100", "print"))
        assertFalse(SpektraLab135Definitions.supports("kodak_ektachrome_p1600", "print"))
        assertFalse(SpektraLab135Definitions.supports("kodak_elite_chrome_400", "print"))
        assertFalse(SpektraLab135Definitions.supports("fujifilm_sensia_200", "print"))
        assertFalse(SpektraLab135Definitions.supports("kodak_ektachrome_e200", "print"))
        assertFalse(SpektraLab135Definitions.supports("kodak_portra_400nc", "direct"))
        assertTrue(runCatching { BorderCatalog.snapshot("fujifilm_velvia_50",360,240,360,240,
            CompositionTransform(),true,"print") }.isFailure)
        for(d in SpektraLab135Definitions.definitions.distinctBy{it.assetPath}) {
            val data=archivalBorderFixture(d.assetPath).use{it.readBytes()}
            assertEquals(d.spec.sha256,sha(data))
            assertEquals(d.spec.encodedBytes,data.size)
            StraightAlphaBorderLoader.validateEncoding(data,d.spec.encoding)
        }
    }

    @Test fun true7294Super8KeepsSinglePerfAndFrozenPositiveRoute() {
        val id = "kodak_ektachrome_100d_7294"
        BorderCatalog.initialize(app.assets) { dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false) }
        assertTrue(BorderCatalog.availableForRoute(id,"direct"))
        assertFalse(BorderCatalog.availableForRoute(id,"print"))
        assertFalse(MediumFormatStocks.available(id))
        val expected = 1170.0/808.0
        assertEquals(expected,BorderCatalog.frameAspect(id, false),1e-9)
        assertEquals(1/expected,BorderCatalog.frameAspect(id, true),1e-9)
        val selected = EditorState(filmStock=id, outputRoute="direct").selectFilmBorder(true)
        assertTrue(selected.filmBorder)
        assertEquals("direct", selected.selectOutputRoute("print").outputRoute)
        val frame = BorderCatalog.snapshot(id,1170,808,1170,808,CompositionTransform(),false,"direct")
        assertEquals(4,frame.geometryVersion)
        assertEquals("cine8-max8-7294-px-white-30a5b83340ba",frame.assetVersion)
        assertEquals(FrameAppearanceContext.Material.POSITIVE_DISPLAY,frame.appearance!!.material)
        assertEquals(0xffffff,frame.appearance!!.holeMatteSrgb)
        BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(frame.json()))
        assertTrue(runCatching { BorderCatalog.verifySnapshot(frame.copy(appearance=null)) }.isFailure)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val raster=worker.submit<dev.filmroom.border.BorderRaster>{archived.resolve(frame)}.get()
            fun px(x:Double)=frame.frameOriginX+x*frame.pixelsPerMm
            fun py(y:Double)=frame.frameOriginY+y*frame.pixelsPerMm
            assertEquals(1.0,raster.holeCoverage(frame,px(180.0),py(454.0)),1e-9)
            assertEquals(0.0,raster.photoCoverage(frame,px(180.0),py(454.0))!!,1e-9)
            assertEquals(0.0,raster.holeCoverage(frame,px(1495.0),py(456.0)),1e-9)
            assertEquals(1.0,raster.photoCoverage(frame,px(550.0),py(500.0))!!,1e-9)
        } finally { worker.shutdownNow() }
    }

    @Test fun switchingFromNegativeToReversalKeepsWhiteHolePreferenceInertInBothRenderPaths() {
        BorderCatalog.initialize(app.assets) { dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false) }
        val pool = Executors.newSingleThreadExecutor()
        val negative = EditorState(filmStock="fujifilm_superia_200",outputRoute="print",negativeWhiteHoles=true)
            .selectFilmBorder(true)
        assertTrue(negative.filmBorder)
        assertTrue(negative.negativeWhiteHolesSupported)
        try {
            for (id in listOf("kodak_ektachrome_100d_7294","kodak_ektachrome_160t")) {
                val active=negative.selectFilm(id,"none","direct",null)
                val inactive=negative.copy(negativeWhiteHoles=false).selectFilm(id,"none","direct",null)
                assertTrue(active.negativeWhiteHoles)
                assertFalse(inactive.negativeWhiteHoles)
                for (switched in listOf(active,inactive)) {
                    assertTrue(switched.preImagingBorder)
                    assertEquals("direct",switched.outputRoute)
                    assertFalse(switched.negativeWhiteHolesSupported) // Activity consumes this predicate.
                    val back=switched.selectFilm("fujifilm_superia_200","none","print",null)
                    assertTrue(back.filmBorder)
                    assertTrue(back.negativeWhiteHolesSupported)
                    assertEquals(switched.negativeWhiteHoles,back.negativeWhiteHoles)
                }
                val withPreference=PreImagingInput.snapshot(active,180,120,360,240)
                val withoutPreference=PreImagingInput.snapshot(inactive,180,120,360,240)
                assertEquals(0xffffff,withPreference.appearance!!.holeMatteSrgb)
                assertEquals(0xffffff,withoutPreference.appearance!!.holeMatteSrgb)
                // The preference is part of frozen metadata, never a change of pixel geometry or asset selection.
                assertEquals(withPreference,withoutPreference.copy(appearance=withPreference.appearance))
                val raster=pool.submit<dev.filmroom.border.BorderRaster>{archived.resolve(withPreference)}.get()
                val otherRaster=pool.submit<dev.filmroom.border.BorderRaster>{archived.resolve(withoutPreference)}.get()
                val width=withPreference.outputWidth
                val height=withPreference.outputHeight
                val withPreview=android.graphics.Bitmap.createBitmap(width,height,android.graphics.Bitmap.Config.ARGB_8888)
                val withoutPreview=android.graphics.Bitmap.createBitmap(width,height,android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    withPreview.eraseColor(0xff304050.toInt());withoutPreview.eraseColor(0xff304050.toInt())
                    PreImagingInput.restoreHoles(withPreview,withPreference,raster)
                    PreImagingInput.restoreHoles(withoutPreview,withoutPreference,otherRaster)
                    assertTrue("Preview changed for reversed film $id",withPreview.sameAs(withoutPreview))
                    assertTrue("Fixture did not hit a perforation for $id",
                        (0 until height).any{y -> (0 until width).any{x -> withPreview.getPixel(x,y)==android.graphics.Color.WHITE}})
                } finally {
                    withPreview.recycle();withoutPreview.recycle()
                }
                var sampledHole=false
                repeat(height){y ->
                    val withExport=FloatArray(width*3){0.15f}
                    val withoutExport=withExport.clone()
                    PreImagingInput.restoreHoleRow(withPreference,raster,y,withExport)
                    PreImagingInput.restoreHoleRow(withoutPreference,otherRaster,y,withoutExport)
                    assertArrayEquals("Export row $y changed for reversed film $id",withExport,withoutExport,0f)
                    sampledHole=sampledHole || withExport.any{it==1f}
                }
                assertTrue("Export fixture did not hit a perforation for $id",sampledHole)
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun nativeCinemaGeometryUsesDirectRouteAndPreservesLegacy5279() {
        val id = "kodak_vision2_200t"
        BorderCatalog.initialize(app.assets){dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false)}
        val pool = Executors.newSingleThreadExecutor()
        try {
            assertTrue(BorderCatalog.availableForRoute(id,"direct"))
            assertFalse(BorderCatalog.availableForRoute(id,"print"))
            for (portrait in listOf(false,true)) {
                val w = if (portrait) 240 else 360
                val h = if (portrait) 360 else 240
                val state=EditorState(filmStock=id,outputRoute="direct").selectFilmBorder(true)
                assertTrue(state.filmBorder)
                val s=PreImagingInput.snapshot(state,w,h,w,h)
                val scale=s.pixelsPerMm
                assertEquals(4,s.geometryVersion)
                assertEquals(portrait,s.portrait)
                assertEquals(if(portrait)18.67/24.92 else 24.92/18.67,s.composition.targetAspect!!,1e-12)
                val frozen=dev.filmroom.border.BorderSnapshot.fromJson(s.json())
                assertEquals(s,frozen)
                val r=pool.submit<dev.filmroom.border.BorderRaster>{archived.resolve(frozen)}.get()
                for(mmX in listOf(3.407,31.568)) for(mmY in listOf(2.37,7.11,11.85,16.59)) {
                    val x=s.frameOriginX + (if(portrait)1138 - mmY*60 else mmX*60)*scale
                    val y=s.frameOriginY + (if(portrait)mmX*60 else mmY*60)*scale
                    assertEquals(0.0,r.photoCoverage(s,x,y)!!,1e-9)
                    assertEquals(1.0,r.holeCoverage(s,x,y),1e-9)
                }
            }
        } finally {pool.shutdownNow()}
        for(route in listOf("print","direct")) {
            val old=BorderCatalog.snapshot("kodak_vision_500t",360,240,360,240,
                CompositionTransform(targetAspect=1.5),true,route)
            assertEquals(3,old.geometryVersion)
            assertTrue(old.assetVersion.startsWith("spektra135-v1-"))
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(old.json()))
        }
    }

    @Test fun velvia50RealMediumStripRetains135AndFitsAll120Formats() {
        val id = "fujifilm_velvia_50"
        val app = RuntimeEnvironment.getApplication()
        BorderCatalog.initialize(app.assets){dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false)}
        val pool = Executors.newSingleThreadExecutor()
        try {
            for (format in dev.filmroom.border.MediumFormat.entries) for (portrait in listOf(false, true)) {
                val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),true,"direct",format,portrait)
                assertEquals(5,s.geometryVersion)
                assertEquals(format,s.mediumFormat)
                assertEquals(portrait,s.mediumPortrait)
                assertEquals(410.0,s.stripCenterMm!!,1e-10)
                val r=pool.submit<dev.filmroom.border.BorderRaster>{archived.resolve(s)}.get()
                assertEquals(s.assetVersion,r.version)
                assertTrue(s.assetVersion.startsWith("mf120-v12-velvia50-"))
                r.validate(dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
            }
            val still = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(targetAspect=1.5),true,"direct")
            assertEquals(3,still.geometryVersion)
            assertTrue(still.assetVersion.startsWith("spektra135-v1-"))
        } finally {pool.shutdownNow()}
    }

    @Test fun e100gIsOnlySupportedInItsVerified120Format() {
        val id = "kodak_ektachrome_e100g"
        assertFalse(BorderCatalog.available(id))
        assertTrue(MediumFormatStocks.available(id))
        assertTrue(EditorState(filmStock=id,outputRoute="direct").selectFilmBorder(true).filmBorder)
        for (format in dev.filmroom.border.MediumFormat.entries) for (portrait in listOf(false,true)) {
            val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),true,"direct",format,portrait)
            assertEquals(5,s.geometryVersion)
            assertTrue(s.assetVersion.startsWith("mf120-v13-e100g-"))
            assertEquals(s,dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
            BorderCatalog.verifySnapshot(s)
        }
    }

    @Test fun folioVpsAndF64dUseOnlyTheirWitnessedPositiveRoutes() {
        val vps = "kodak_vericolor_iii"
        val cine = "fujifilm_f_64d"
        val paper = EditorState(filmStock=vps,outputRoute="print").selectFilmBorder(true)
        assertTrue(paper.filmBorder)
        assertNotNull(paper.effectiveMediumFormat)
        assertFalse(paper.selectOutputRoute("direct").filmBorder)
        assertTrue(BorderCatalog.availableMediumForRoute(vps,"print"))
        assertFalse(BorderCatalog.availableMediumForRoute(vps,"direct"))
        val medium = PreImagingInput.snapshot(paper,360,240,360,240)
        assertEquals(5,medium.geometryVersion)
        assertTrue(medium.assetVersion.startsWith("mf120-v14-vps6006-"))
        assertEquals("print",medium.appearance!!.outputRoute)
        val frame = BorderCatalog.snapshot(cine,360,240)
        assertEquals(4,frame.geometryVersion)
        assertEquals("print",frame.appearance!!.outputRoute)
        assertTrue(frame.assetVersion.startsWith("cine35-bh4-8522-px-"))
        assertFalse(BorderCatalog.availableForRoute(cine,"direct"))
        BorderCatalog.verifySnapshot(frame)
    }

    @Test fun fujiPro160SUsesOnlyARealMediumFormatPositiveRoute() {
        val id = "fujifilm_pro_160s"
        val printed = EditorState(filmStock=id,outputRoute="print").selectFilmBorder(true)
        assertTrue(printed.filmBorder)
        assertNotNull(printed.effectiveMediumFormat)
        assertFalse(printed.selectOutputRoute("direct").filmBorder)
        assertFalse(BorderCatalog.available(id))
        assertTrue(BorderCatalog.availableMediumForRoute(id,"print"))
        for (format in dev.filmroom.border.MediumFormat.entries) {
            val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),true,"print",format,false)
            assertTrue(s.assetVersion.startsWith("mf120-v15-pro160s-"))
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
        }
    }

    @Test fun fujiVelvia100FUsesOnlyNative120SlideRoute() {
        val id = "fujifilm_velvia_100f"
        val slide = EditorState(filmStock=id,outputRoute="direct").selectFilmBorder(true)
        assertTrue(slide.filmBorder)
        assertNotNull(slide.effectiveMediumFormat)
        // Reversal film always keeps the direct positive route. The attempted paper
        // choice is remembered for a later negative but cannot discard a valid 120 edge.
        val requestedPrint = slide.selectOutputRoute("print")
        assertEquals("print",requestedPrint.preferredOutputRoute)
        assertEquals("direct",requestedPrint.outputRoute)
        assertTrue(requestedPrint.filmBorder)
        assertFalse(BorderCatalog.availableMediumForRoute(id,"print"))
        assertFalse(BorderCatalog.available(id))
        assertTrue(BorderCatalog.availableMediumForRoute(id,"direct"))
        for (format in dev.filmroom.border.MediumFormat.entries) {
            val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),true,"direct",format,false)
            assertTrue(s.assetVersion.startsWith("mf120-v16-rvp100f-"))
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
        }
    }

    @Test fun ektachrome100PlusKeepsSeparateReviewed135And120SlideRails() {
        val id = "kodak_ektachrome_100_plus"
        assertTrue(BorderCatalog.availableForRoute(id,"direct"))
        assertFalse(BorderCatalog.availableForRoute(id,"print"))
        val still = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(targetAspect=1.5),false,"direct")
        assertEquals(3,still.geometryVersion)
        assertTrue(still.assetVersion.startsWith("spektra135-v1-"))
        assertEquals(0xffffff,still.appearance?.holeMatteSrgb)
        BorderCatalog.verifySnapshot(still)
        assertTrue(BorderCatalog.availableMediumForRoute(id,"direct"))
        assertFalse(BorderCatalog.availableMediumForRoute(id,"print"))
        val slide = EditorState(filmStock=id,outputRoute="direct").selectFilmBorder(true)
        assertTrue(slide.filmBorder)
        assertNull(slide.effectiveMediumFormat)
        assertEquals(dev.filmroom.border.MediumFormat.MF66,
            slide.selectMediumFormat(dev.filmroom.border.MediumFormat.MF66,portrait=false).effectiveMediumFormat)
        for (format in dev.filmroom.border.MediumFormat.entries) for (portrait in listOf(false,true)) for (white in listOf(false,true)) {
            val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),white,"direct",format,portrait)
            assertEquals(5,s.geometryVersion)
            assertEquals(FrameAppearanceContext.Material.POSITIVE_DISPLAY,s.appearance?.material)
            assertEquals(0xffffff,s.appearance?.holeMatteSrgb)
            assertTrue(s.assetVersion.startsWith("mf120-v17-epp6005-"))
            assertEquals("direct",s.appearance?.outputRoute)
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
        }
    }

    @Test fun rtp2TypeIIOnlyUsesReviewed120SlideRail() {
        val id = "fujifilm_64t_type_ii"
        assertFalse(BorderCatalog.available(id))
        assertTrue(BorderCatalog.availableMediumForRoute(id,"direct"))
        assertFalse(BorderCatalog.availableMediumForRoute(id,"print"))
        val slide = EditorState(filmStock=id,outputRoute="direct").selectFilmBorder(true)
        assertTrue(slide.filmBorder)
        assertNotNull(slide.effectiveMediumFormat)
        for (format in dev.filmroom.border.MediumFormat.entries) for (portrait in listOf(false,true)) {
            val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),true,"direct",format,portrait)
            assertTrue(s.assetVersion.startsWith("mf120-v18-rtp2-709-"))
            assertEquals("direct",s.appearance?.outputRoute)
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
        }
    }

    @Test fun portra100TOnlyUsesReviewed120PositiveScanRail() {
        val id = "kodak_portra_100t"
        assertFalse(BorderCatalog.available(id))
        assertTrue(BorderCatalog.availableMediumForRoute(id,"print"))
        assertFalse(BorderCatalog.availableMediumForRoute(id,"direct"))
        val slide = EditorState(filmStock=id,outputRoute="print").selectFilmBorder(true)
        assertTrue(slide.filmBorder)
        assertNotNull(slide.effectiveMediumFormat)
        for (format in dev.filmroom.border.MediumFormat.entries) for (portrait in listOf(false,true)) {
            val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),true,"print",format,portrait)
            assertTrue(s.assetVersion.startsWith("mf120-v19-portra100t-"))
            assertEquals("print",s.appearance?.outputRoute)
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
        }
    }

    @Test fun epl6075OnlyUsesReviewed120PositiveScanRail() {
        val id = "kodak_ektachrome_400x"
        assertFalse(BorderCatalog.available(id))
        assertTrue(BorderCatalog.availableMediumForRoute(id,"direct"))
        assertFalse(BorderCatalog.availableMediumForRoute(id,"print"))
        val slide = EditorState(filmStock=id,outputRoute="direct").selectFilmBorder(true)
        assertTrue(slide.filmBorder)
        assertNotNull(slide.effectiveMediumFormat)
        for (format in dev.filmroom.border.MediumFormat.entries) for (portrait in listOf(false,true)) {
            val s = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),true,"direct",format,portrait)
            assertTrue(s.assetVersion.startsWith("mf120-v20-epl6075-"))
            assertEquals("direct",s.appearance?.outputRoute)
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(s.json()))
        }
    }

    @Test fun pmc5059UsesOnlyTheVerified135ContactSheetAppearance() {
        val id = "kodak_pro_400mc"
        assertTrue(BorderCatalog.availableForRoute(id,"print"))
        assertFalse(BorderCatalog.availableForRoute(id,"direct"))
        assertFalse(MediumFormatStocks.available(id))
        assertFalse(BorderCatalog.availableMediumForRoute(id,"print"))
        assertFalse(BorderCatalog.availableMediumForRoute(id,"direct"))
        val displayed = EditorState(filmStock=id,outputRoute="print").selectFilmBorder(true)
        assertTrue(displayed.filmBorder)
        assertNull(displayed.effectiveMediumFormat)
        assertFalse(displayed.selectOutputRoute("direct").filmBorder)
        for (explicit in listOf(false,true)) {
            val composition = CompositionTransform(targetAspect=if(explicit) 1.5 else null)
            val snapshot = BorderCatalog.snapshot(id,360,240,360,240,composition,false,"print")
            assertEquals(if(explicit) 3 else 2,snapshot.geometryVersion)
            assertTrue(snapshot.assetVersion.startsWith("spektra135-v1-kodak_pro_400mc-positive-"))
            assertEquals(FrameAppearanceContext.Material.POSITIVE_DISPLAY,snapshot.appearance?.material)
            val frozen = dev.filmroom.border.BorderSnapshot.fromJson(snapshot.json())
            assertEquals(snapshot,frozen)
            BorderCatalog.verifySnapshot(frozen)
        }
    }

    @Test fun hd400OrdinaryScanAllowsOnly135PositiveDisplay() {
        val id = "kodak_high_definition_400"
        assertTrue(BorderCatalog.availableForRoute(id,"print"))
        assertFalse(BorderCatalog.availableForRoute(id,"direct"))
        assertFalse(MediumFormatStocks.available(id))
        val state = EditorState(filmStock=id,outputRoute="print").selectFilmBorder(true)
        assertTrue(state.preImagingBorder)
        assertFalse(state.selectOutputRoute("direct").filmBorder)
        for (choice in listOf(false,true)) {
            val frame = BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(targetAspect=1.5),choice,"print")
            assertEquals(3,frame.geometryVersion)
            assertEquals(FrameAppearanceContext.Material.POSITIVE_DISPLAY,frame.appearance?.material)
            assertEquals(if(choice) 0xffffff else 0,frame.appearance?.holeMatteSrgb)
            assertTrue(frame.assetVersion.startsWith("spektra135-v1-kodak_high_definition_400-positive-"))
            BorderCatalog.verifySnapshot(dev.filmroom.border.BorderSnapshot.fromJson(frame.json()))
        }
    }

    @Test fun sameStockArtworkIsOnlyEnabledForTheVerifiedRoute() {
        val printOnly = EditorState(filmStock="ilford_delta_100", outputRoute="print").selectFilmBorder(true)
        assertTrue(printOnly.filmBorder)
        val direct = printOnly.selectOutputRoute("direct")
        assertEquals("direct", direct.outputRoute)
        assertFalse(direct.filmBorder)
        assertFalse(direct.selectFilmBorder(true).filmBorder)
        assertFalse(direct.copy(filmBorder=true).forLiveSessionRestore().filmBorder)
        assertFalse(direct.copy(filmBorder=true).activeFrameSupported)
        assertTrue(printOnly.activeFrameSupported)
        val directOnly = EditorState(filmStock="kodak_tmax_400", outputRoute="direct").selectFilmBorder(true)
        assertTrue(directOnly.filmBorder)
        assertFalse(directOnly.selectOutputRoute("print").filmBorder)
        val legacy = BorderCatalog.snapshot("kodak_tmax_400", 360, 240)
        assertEquals(FrameAppearanceContext.Material.NEGATIVE_TRANSMISSION, legacy.appearance!!.material)
        BorderCatalog.verifySnapshot(legacy)
        val both = EditorState(filmStock="ilford_xp2_super_400", outputRoute="direct").selectFilmBorder(true)
        assertTrue(both.filmBorder)
        assertTrue(both.selectOutputRoute("print").filmBorder)
        assertFalse(BorderCatalog.available("fujifilm_nexia_400"))
    }

}
