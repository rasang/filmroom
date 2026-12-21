package dev.filmroom.border

import org.junit.Test
import org.junit.Assert.*

class IndependentCompact135Test {
    private val s=IndependentBorderSelection.Template(IndependentBorderTemplate.BARCODE_135, artworkVersion=2)

    @Test fun leavesOnlyTwoRailsAndRotatesWithoutCroppingThePhoto() {
        val h=IndependentBorderLayout.freeze(s,1440,960)
        assertEquals(1440 to 1264,h.outputWidth to h.outputHeight)
        assertEquals(IndependentBorderLayout.Rect(0,152,1440,1112),h.aperture)
        val v=IndependentBorderLayout.freeze(s.copy(portrait=true),960,1440)
        assertEquals(1264 to 1440,v.outputWidth to v.outputHeight)
        assertEquals(IndependentBorderLayout.Rect(152,0,1112,1440),v.aperture)
        assertEquals(.5 to 1263.5,v.artworkPoint(0,0))
        assertEquals(3.8,IndependentCompact135.RAIL_MM,0.0)
        assertEquals(31.6,IndependentCompact135.HEIGHT_MM,0.0)
        assertEquals((148.8*152.0/220.0)/40.0,IndependentCompact135.topRailMm(3.72),1e-6)
    }

    @Test fun legacyLayoutsAreNotUpgradedByTheRenderer() {
        val old=IndependentBorderLayout.freeze(s.copy(artworkVersion=1),1440,960)
        assertEquals(1520 to 1400,old.outputWidth to old.outputHeight)
        for(format in MediumFormat.entries)for(portrait in listOf(false,true)){
            val medium=IndependentBorderSelection.Template(IndependentBorderTemplate.SPLIT_MARKS_120,
                portrait=portrait,mediumFormat=format)
            assertSame(medium,medium.withCurrentRenderGeometry())
            assertFalse(IndependentBorderLayout.freeze(medium,1600,1600).compact135)
        }
    }

    @Test fun compactBarcodeDoesNotShareAnyOutputRowWithTheLowerPerforations() {
        val bright=0xffff8833.toInt()
        val backing=0xff342418.toInt()
        fun atlas(x:Int,y:Int):Int = when {
            y in 1208..1319 && x in 50..160 -> 0
            y in 1301..1382 -> bright
            else -> backing
        }
        fun p(x:Double,y:Double)=IndependentCompact135.sample(s.style,x to y,::atlas)
        assertEquals(0,p(100.5,1151.5))
        assertEquals(backing,p(10.5,1185.5)) // old crossing ink is hidden
        assertEquals(backing,p(100.5,1188.5)) // opaque separator
        assertEquals(bright,p(100.5,1192.5)) // barcode starts intact
        for(y in 1192..1263)
            assertEquals(255,p(100.5,y+.5) ushr 24)
    }
}
