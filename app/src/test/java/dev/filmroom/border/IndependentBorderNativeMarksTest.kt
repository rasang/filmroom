package dev.filmroom.border

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IndependentBorderNativeMarksTest {
    private fun mark(stock: String, is120: Boolean) =
        checkNotNull(IndependentBorderNativeMarks.resolve(stock, is120))

    @Test fun sameStockUsesDifferentVerifiedGaugeSpecificMarking() {
        assertEquals("KODAK GB 200-7", mark("kodak_gold_200", false).model)
        assertEquals("KODAK 200", mark("kodak_gold_200", true).model)
        assertEquals("KODAK PORTRA 800-3", mark("kodak_portra_800", false).model)
        assertEquals("KODAK PORTRA 800-2", mark("kodak_portra_800", true).model)
        assertEquals("KODAK 5002 PKL", mark("kodak_kodachrome_200", false).model)
        assertEquals("KODAK SAFETY FILM 5073", mark("kodak_kodachrome_25", false).model)
        assertNull(IndependentBorderNativeMarks.resolve("kodak_kodachrome_25", true))
        assertEquals("KODAK PKR 6033", mark("kodak_kodachrome_64", true).model)
    }

    @Test fun unknownNeverInheritsTemplateOrOtherGauge() {
        assertNull(IndependentBorderNativeMarks.resolve("fujifilm_superia_200", true))
        assertNull(IndependentBorderNativeMarks.resolve("fujifilm_true_definition_400", true))
        assertNull(IndependentBorderNativeMarks.resolve("fujifilm_npl_160", false))
        assertNull(IndependentBorderNativeMarks.resolve("kodak_pro_100", false))
        assertNull(IndependentBorderNativeMarks.resolve("unknown_800", false))
        assertNull(IndependentBorderNativeMarks.resolve("KODAK PORTRA 400", true))
    }

    @Test fun onlyExplicitAliasesShareTheirPhysicalStock() {
        for (is120 in listOf(false, true)) {
            assertEquals(mark("kodak_portra_800", is120), mark("kodak_portra_800_push2", is120))
        }
        assertEquals(mark("kodak_doublex", false), mark("kodak_double_x_5222", false))
        assertNull(IndependentBorderNativeMarks.resolve("kodak_double_x_5222", true))
    }

    @Test fun referencePathAndObservedShortCodeAreMaintained() {
        val s = mark("fujifilm_superia_200", false)
        assertEquals("S-200", s.model)
        assertEquals("CA-6", s.short)
        assertEquals("fixed135/fujifilm_superia_200-reviewed-A-v1.webp", s.referenceAsset)
        val p = mark("fujifilm_provia_100f", true)
        assertTrue(checkNotNull(p.referenceAsset).startsWith("medium120/"))
        assertEquals("RDPIII", p.short)
    }

    @Test fun published120StockCoverageMatchesExistingPhysicalStripCatalog() {
        val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        MediumFormatStocks.profiles.keys.forEach { stock ->
            val entry = mark(stock, true)
            assertTrue("Missing source for $stock: ${entry.referenceAsset}", File(assets, checkNotNull(entry.referenceAsset)).isFile)
        }
    }

    @Test fun newTranscriptsKeepTheirGaugeAndDoNotInventAssetPaths() {
        assertEquals("PRO160S", mark("fujifilm_pro_160s", false).model)
        assertEquals("KODAK 5075 EPL", mark("kodak_ektachrome_400x", false).model)
        assertEquals("KODAK EPL 6075", mark("kodak_ektachrome_400x", true).model)
        assertEquals("KODAK PRN 6329", mark("kodak_pro_100", true).model)
        assertNull(mark("kodak_pro_100", true).referenceAsset)
        assertEquals("KODAK PRO 100", mark("kodak_pro_image_100", false).model)
        assertEquals("KODAK 6059 PMC", mark("kodak_pro_400mc", true).model)
        assertEquals("KODAK 5059 PMC", mark("kodak_pro_400mc", false).model)
        assertEquals("FUJI RHPⅢ", mark("fujifilm_provia_400f", true).model)
        assertEquals("KODAK 125PX", mark("kodak_plus_x_125", true).model)
        assertEquals("ROYAL 400-2 RC KODAK FILM", mark("kodak_royal_gold_400", false).model)
        assertNull(mark("fujifilm_pro_160s", false).referenceAsset)
        assertNull(mark("fujifilm_pro_800z", true).referenceAsset)
    }

    @Test fun motionStockUsesOnly35mmManufacturerLetteringOrStockNumber() {
        for ((stock, text) in mapOf("fujifilm_eterna_250d" to "FUJI 250D", "kodak_vision2_500t" to "5218")) {
            assertEquals(text, mark(stock, false).model)
            assertNull(mark(stock, false).short)
            assertNull(IndependentBorderNativeMarks.resolve(stock, true))
        }
        for (name in listOf("kodak_trix", "kodak_ektachrome_100d_7294", "fujifilm_nexia_400"))
            for (medium in listOf(false, true)) assertNull(IndependentBorderNativeMarks.resolve(name, medium))
    }
}
