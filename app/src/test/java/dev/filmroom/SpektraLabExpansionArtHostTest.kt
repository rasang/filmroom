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
    private val app get() = RuntimeEnvironment.getApplication()
    private fun sha(data:ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString(""){"%02x".format(it)}

    @Test fun reviewedModelsAndPhysicalAliasesDoNotGrantEachOthersFrames() {
        val manifest=JSONObject(app.assets.open("film-rolls/spektralab-expansion.json").reader().use{it.readText()})
        val rows=manifest.getJSONArray("assets")
        val ids=setOf("kodak_pro_image_100","ilford_delta_100","ilford_fp4_plus_125","fujifilm_velvia_50",
            "fujifilm_superia_200","kodak_portra_160nc","ilford_delta_400",
            "kodak_ektachrome_e100g","kodak_ektachrome_e100vs")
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
        assertFalse(BorderCatalog.available("kodak_pro_image_100"))
        assertFalse(BorderCatalog.available("ilford_delta_100"))
        assertFalse(BorderCatalog.available("kodak_ektachrome_e100g"))
        assertFalse(BorderCatalog.available("kodak_ektachrome_e100vs"))
        assertNotNull(FilmStockArtwork.assetPath("fujifilm_superia_200"))
        assertNull(FilmStockArtwork.assetPath("fujifilm_pro_160s"))
    }

    @Test fun measuredPitchAndReviewAssetsResolveForEverySupportedPresentationRoute() {
        BorderCatalog.initialize(app.assets){dev.filmroom.engine.NativeMemorySnapshot(4L*1024*1024*1024,128L*1024*1024,false)}
        val stockRoutes=mapOf("ilford_fp4_plus_125" to listOf("print","direct"),
            "fujifilm_superia_200" to listOf("print","direct"),"kodak_vision_500t" to listOf("print","direct"),
            "fujifilm_velvia_50" to listOf("direct"))
        assertEquals(stockRoutes.keys,SpektraLab135Definitions.stocks)
        assertEquals(7,SpektraLab135Definitions.definitions.map{it.assetPath}.toSet().size)
        val worker=Executors.newSingleThreadExecutor()
        try {
            for((id,routes) in stockRoutes) {
                assertFalse(MediumFormatStocks.available(id))
                for(route in routes)for(white in listOf(false,true)) {
                    val frame=BorderCatalog.snapshot(id,360,240,360,240,CompositionTransform(),white,route)
                    val material=if(route=="direct" && id!="fujifilm_velvia_50") FrameAppearanceContext.Material.NEGATIVE_TRANSMISSION else FrameAppearanceContext.Material.POSITIVE_DISPLAY
                    assertEquals(id,frame.stock)
                    assertEquals(material,frame.appearance!!.material)
                    assertEquals(if(white || id=="fujifilm_velvia_50") 0xffffff else 0,frame.appearance!!.holeMatteSrgb)
                    assertNotNull(Reviewed135ImprintGeometry.layout(frame))
                    BorderCatalog.verifySnapshot(frame)
                    val raster=worker.submit<dev.filmroom.border.BorderRaster>{BorderCatalog.resolve(frame)}.get()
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
        assertTrue(runCatching { BorderCatalog.snapshot("fujifilm_velvia_50",360,240,360,240,
            CompositionTransform(),true,"print") }.isFailure)
        for(d in SpektraLab135Definitions.definitions.distinctBy{it.assetPath}) {
            val data=app.assets.open(d.assetPath).use{it.readBytes()}
            assertEquals(d.spec.sha256,sha(data))
            assertEquals(d.spec.encodedBytes,data.size)
            StraightAlphaBorderLoader.validateEncoding(data,d.spec.encoding)
        }
    }
}
