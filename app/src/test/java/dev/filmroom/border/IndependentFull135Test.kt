package dev.filmroom.border

import org.junit.Assert.*
import org.junit.Test

class IndependentFull135Test {
    private val styles = IndependentBorderTemplate.entries.filterNot { it.isMedium }

    @Test fun every135KeepsFullRailsAndEndsWithoutResamplingTheOpening() {
        for (style in styles) for (portrait in listOf(false, true)) {
            val s = IndependentBorderSelection.Template(style, portrait = portrait)
            assertEquals(if (style == IndependentBorderTemplate.SOLID_SQUARES_135) 5 else 4, s.artworkVersion)
            val w = if (portrait) 960 else 1440
            val h = if (portrait) 1440 else 960
            val layout = IndependentBorderLayout.freeze(s, w, h)
            assertEquals(if (portrait) 1400 to 1520 else 1520 to 1400, layout.outputWidth to layout.outputHeight)
            val r = layout.aperture
            assertEquals(if (portrait) 220 to 40 else 40 to 220, r.left to r.top)
            assertEquals(w to h, r.width to r.height)
            assertEquals(0.0 to 0.0, layout.sourcePoint(r.left, r.top))
            assertEquals((w - 1.0) to (h - 1.0), layout.sourcePoint(r.rightExclusive - 1, r.bottomExclusive - 1))
            assertEquals(40.0, layout.pixelsPerMm, 0.0)
        }
    }

    @Test fun measureAllSixteenRoundedHolesFromRenderedAlpha() {
        // 40 px/mm: integrate partial coverage instead of rounding the 79.2 px width.
        for (i in 0..7) for (cy in listOf(136, 1264)) {
            val cx = 95 + 190 * i
            fun hole(x: Double, y: Double) = 1 - IndependentFull135.opacity(x, y, 1.0) / 255.0
            val width = (-95..94).sumOf { hole(cx + it + .5, cy + .5) }
            val height = (-80..79).sumOf { hole(cx + .5, cy + it + .5) }
            assertEquals(79.2, width, .01)
            assertEquals(112.0, height, .01)
            assertEquals(0.0, hole(cx + 39.0, cy + 55.0), 0.0)
            assertEquals(1.0, hole(cx + 19.0, cy + 55.0), 0.0)
            assertEquals(.5, hole(cx + 19.6 + 20 / kotlin.math.sqrt(2.0),
                cy + 36 + 20 / kotlin.math.sqrt(2.0)), .003)
            for (step in listOf(.25, 1.0, 4.0)) {
                assertEquals(128.0, IndependentFull135.opacity(cx + 39.6, cy.toDouble(), step).toDouble(), 1.0)
                assertEquals(0, IndependentFull135.opacity(cx - 39.6 + step, cy.toDouble(), step))
                assertEquals(255, IndependentFull135.opacity(cx + 39.6 + step, cy.toDouble(), step))
            }
        }
    }

    @Test fun oldCutoutsAreReplacedAndBarcodesClearTheLowerHoles() {
        val ink = 0xffff9900.toInt()
        val stripe = 0xff344729.toInt()
        val base = 0xff121110.toInt()
        for (style in listOf(IndependentBorderTemplate.BARCODE_135, IndependentBorderTemplate.COLOR_LINES_135)) {
            val start = if (style == IndependentBorderTemplate.BARCODE_135) 1301 else 1299
            fun read(x: Int, y: Int) = when {
                y >= start -> ink
                x < 56 && y == 112 -> 0
                y == 112 -> stripe
                else -> base
            }
            fun sample(x: Int, y: Int) = IndependentFull135.sample(style, x + .5 to y + .5, 1.0, ::read)
            assertEquals(stripe, sample(52, 112))
            for (x in listOf(20, 95, 185)) {
                for (y in 1320..1324) assertEquals(base, sample(x, y))
                assertEquals(ink, sample(x, 1325))
            }
            assertEquals(0, sample(95, 1318))
            assertEquals(base, sample(180, 1318))
        }
    }
}
