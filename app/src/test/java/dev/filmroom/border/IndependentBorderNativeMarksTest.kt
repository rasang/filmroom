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
        assertEquals("KODAK PKR 6033", mark("kodak_kodachrome_64", true).model)
    }

    @Test fun unknownNeverInheritsTemplateOrOtherGauge() {
        assertNull(IndependentBorderNativeMarks.resolve("fujifilm_superia_200", true))
        assertNull(IndependentBorderNativeMarks.resolve("fujifilm_pro_160s", false))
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
        assertTrue(p.referenceAsset.startsWith("medium120/"))
        assertEquals("RDPIII", p.short)
    }

    @Test fun published120StockCoverageMatchesExistingPhysicalStripCatalog() {
        val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        MediumFormatStocks.profiles.keys.forEach { stock ->
            val entry = mark(stock, true)
            assertTrue("Missing source for $stock: ${entry.referenceAsset}", File(assets, entry.referenceAsset).isFile)
        }
    }
}
