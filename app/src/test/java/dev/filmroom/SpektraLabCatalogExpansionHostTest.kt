package dev.filmroom

import dev.filmroom.border.BorderCatalog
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
    @Test fun allImportedProfilesUseCatalogDefaultsAndRoundTripWithOnlyWitnessedArtwork() {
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
        val expansion = JSONObject(assets.open("fixed135/spektralab-expansion.json").bufferedReader().use { it.readText() })
        val stillAssets = expansion.getJSONArray("assets")
        val witnessedStill = (0 until stillAssets.length()).map { stillAssets.getJSONObject(it) }
            .groupBy { it.getString("stock") }
        val legacyAliases = expansion.getJSONObject("physicalAliases")
        val witnessedCinema = mapOf(
            "kodak_vision2_200t" to "direct", "kodak_vision_250d" to "direct",
            "kodak_vision2_500t" to "direct", "fujifilm_eterna_400" to "direct",
            "fujifilm_eterna_500" to "direct", "fujifilm_f_64d" to "print",
            "kodak_ektachrome_100d_7294" to "direct",
        )
        val witnessedMedium = mapOf(
            "kodak_ektachrome_100" to "direct", "kodak_ektachrome_e100g" to "direct",
            "fujifilm_velvia_50" to "direct", "fujifilm_velvia_100f" to "direct",
            "kodak_vericolor_iii" to "print", "fujifilm_pro_160s" to "print",
            "kodak_ektachrome_100_plus" to "direct", "fujifilm_64t_type_ii" to "direct",
            "kodak_portra_100t" to "print", "kodak_ektachrome_400x" to "direct",
        )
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
            val expectedPhysical = legacyAliases.optString(id, id)
            assertEquals(id,expectedPhysical,selected.frameStock)
            val variants = witnessedStill[id].orEmpty()
            val anyFixed = legacyAliases.has(id) || variants.isNotEmpty() || id in witnessedCinema
            val expectedFixed = legacyAliases.has(id) || witnessedCinema[id] == route ||
                variants.any { it.getBoolean("direct") == (route=="direct" && kind!="reversal") }
            val expectedMedium = witnessedMedium[expectedPhysical] == route
            assertEquals(id,anyFixed,BorderCatalog.available(selected.frameStock))
            assertEquals(id,expectedFixed,BorderCatalog.availableForRoute(selected.frameStock,route))
            assertEquals(id,expectedMedium,BorderCatalog.availableMediumForRoute(selected.frameStock,route))
            assertEquals(id,expectedFixed || expectedMedium,selected.filmBorder)
            assertEquals(id,expectedMedium && !expectedFixed, selected.effectiveMediumFormat!=null)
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
