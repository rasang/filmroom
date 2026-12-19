package dev.filmroom

import dev.filmroom.border.BorderCatalog
import dev.filmroom.border.MediumFormatStocks
import dev.filmroom.diagnostics.FilmProfile
import dev.filmroom.model.EditorState
import dev.filmroom.model.FilmProfileCapabilities
import dev.filmroom.presets.PresetQrCodec
import dev.filmroom.ui.FilmCatalogFilter
import dev.filmroom.ui.FilmCatalogFilter.Category
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class SpektraLabCatalogExpansionHostTest {
    @Test fun allImportedProfilesUseCatalogDefaultsAndRoundTripWithoutBorrowingArtwork() {
        val assets=RuntimeEnvironment.getApplication().assets
        val all=JSONObject(assets.open("engine-data/profile_catalog.json").bufferedReader().use{it.readText()}).getJSONArray("profiles")
        val rows=(0 until all.length()).map{all.getJSONObject(it)}
            .filter{it.optString("source")=="spektralab-2.5"}
        assertEquals(96,rows.size)
        val legacyBW=EditorState(filmStock="kodak_tri_x_400")
        assertTrue(legacyBW.controlSupported("grainSublayers"))
        assertTrue(legacyBW.controlSupported("grainLayers"))
        assertEquals(25,rows.count{it.getString("kind")=="reversal"})
        assertEquals(14,rows.count{it.getBoolean("monochrome")})
        assertEquals(21,rows.count{it.getBoolean("motion")})
        assertEquals(rows.map{it.getString("id")}.toSet(),FilmProfileCapabilities.importedFilms)
        for(row in rows){
            val id=row.getString("id")
            val kind=row.getString("kind")
            val paper=row.getString("defaultPaper")
            val route=row.getString("defaultRoute")
            val bw=row.getBoolean("monochrome")
            assertTrue(id,row.getDouble("grainResponse") in 0.01..2.0)
            val motion=row.getBoolean("motion")
            val selected=EditorState(filmBorder=true).selectFilm(id,paper,route,"kodak_portra_endura")
            assertEquals(id,selected.filmStock)
            assertEquals(paper,selected.paperStock)
            assertEquals(route,selected.outputRoute)
            assertEquals(kind=="reversal",selected.isReversalFilm)
            assertEquals(bw,selected.isMonochromeFilm)
            assertEquals(kind!="reversal",selected.outputRoute=="print")
            assertEquals(bw,FilmCatalogFilter.matches(id,kind,Category.BW,null))
            assertEquals(!bw,FilmCatalogFilter.matches(id,kind,Category.COLOR,null))
            assertEquals(motion,FilmCatalogFilter.matches(id,kind,Category.MOVIE,null))
            assertEquals(kind=="reversal",FilmCatalogFilter.matches(id,kind,Category.REVERSAL,null))
            assertTrue(id,FilmCatalogFilter.matches(id,kind,Category.ALL,FilmCatalogFilter.brand(id)))
            assertEquals(id,FilmProfile.fromId(id)?.id)
            val supported=id in setOf("ilford_fp4_plus_125","fujifilm_superia_200","fujifilm_velvia_50","kodak_vision_500t","kodak_ektachrome_e100_2","kodak_double_x_5222")
            assertEquals(id,supported,BorderCatalog.available(selected.frameStock))
            assertEquals(id,supported || MediumFormatStocks.available(selected.frameStock),selected.filmBorder)
            assertEquals(id,selected.filmBorder,selected.selectFilmBorder(true).filmBorder)
            if(route=="print") assertTrue(id,selected.effectiveNeutralFiltersFromDatabase)
            val manual=selected.copy(printIlluminant="D65",neutralMagenta=92f)
            assertFalse(id,manual.effectiveNeutralFiltersFromDatabase)
            assertEquals(92f,manual.neutralMagenta)
            for(control in listOf("grainSublayers","grainLayers","grainDyeCloud","grainClumpSizeUm","grainClumpStrengthNm"))
                assertEquals("$id/$control",!bw,selected.controlSupported(control))
            if(bw){
                assertFalse(id,selected.controlSupported("saturation"))
                assertFalse(id,selected.controlSupported("grainRedScale"))
                assertFalse(id,selected.controlSupported("filmDevelopmentTime"))
            }
            assertEquals(id,selected,EditorState.fromJson(selected.json()))
            val encoded=PresetQrCodec.encode("Imported stock",selected)
            assertEquals(id,selected,PresetQrCodec.decode(encoded).parameters)
        }
    }
}
