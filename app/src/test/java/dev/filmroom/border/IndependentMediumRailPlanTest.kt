package dev.filmroom.border

import org.junit.Assert.*
import org.junit.Test

class IndependentMediumRailPlanTest {
    @Test fun allAdaptiveCropsFitFullRailsWithoutResizingOrOverlappingInkSlots() {
        for (style in IndependentBorderTemplate.entries.filter { it.isMedium }) {
            val slots=IndependentMediumRailPlan.lowerSlots(style)
            for (format in MediumFormat.entries) {
                val width=IndependentMediumRailPlan.cropWidth(format.longitudinalMm)
                val pieces=IndependentMediumRailPlan.plan(width,slots)
                assertEquals(0,pieces.first().left)
                assertEquals(width,pieces.last().right)
                assertTrue(pieces.zipWithNext().all { (a,b) -> a.right==b.left && a.source.end==b.source.start })
                assertEquals(slots,pieces.filter { it.fixed }.map { it.source })
                assertTrue(pieces.filter { it.fixed }.all { it.right-it.left==it.source.width })
            }
        }
    }

    @Test fun wideCropGlyphScaleAtEqualScreenWidthTracksPhysicalFilmDimensions() {
        val width67=IndependentMediumRailPlan.cropWidth(MediumFormat.MF67.longitudinalMm)
        val width617=IndependentMediumRailPlan.cropWidth(MediumFormat.MF617.longitudinalMm)
        assertEquals(760,width67)
        assertEquals(1740,width617)
        assertEquals(.4367816092,width67.toDouble()/width617,1e-9)
        for(format in MediumFormat.entries.filter{it!=MediumFormat.MF67}) {
            val width=IndependentMediumRailPlan.cropWidth(format.longitudinalMm)
            assertEquals(23,IndependentMediumRailPlan.sampleX(2.35,format.longitudinalMm,width,false))
            assertEquals(width-1,IndependentMediumRailPlan.sampleX(format.longitudinalMm+5.95,format.longitudinalMm,width,false))
        }
    }

    @Test fun mappedLowerRailSafeIntervalStillFallsOutsideEveryEditableSlot() {
        val safe=mapOf(
            IndependentBorderTemplate.SPLIT_MARKS_120 to (41.2 to 72.0),
            IndependentBorderTemplate.SINGLE_RAIL_120 to (3.0 to 73.0),
            IndependentBorderTemplate.DOUBLE_RAIL_120 to (30.6 to 60.1),
            IndependentBorderTemplate.REVERSE_PLATE_120 to (38.6 to 73.0),
        )
        for((style, interval) in safe)for(format in MediumFormat.entries.filter{it!=MediumFormat.MF67}){
            val selection=IndependentBorderSelection.Template(style,frame=15,mediumFormat=format,artworkVersion=1)
            val a=IndependentMediumRailPlan.mapReviewedLowerRailMm(selection,interval.first)
            val b=IndependentMediumRailPlan.mapReviewedLowerRailMm(selection,interval.second)
            val width=IndependentMediumRailPlan.cropWidth(format.longitudinalMm)
            assertTrue(a in 0.0..b && b<=width/10.0)
            assertTrue(IndependentMediumRailPlan.plan(width,IndependentMediumRailPlan.lowerSlots(style))
                .filter{it.fixed}.none{a*10<it.right && b*10>it.left})
        }
    }

    @Test fun legacyUneditedContinuousOffsetsRemainExact() {
        for(format in MediumFormat.entries.filter{it!=MediumFormat.MF67})for(plate in listOf(false,true)){
            val p=12.345
            // Independent expected value from #54's continuous atlas origin (reverse-plate had its own repeat offset).
            val expected=kotlin.math.floor((410.0+(if(plate)8.9 else 0.0)-(format.longitudinalMm+6)/2+p)*10).toInt()
            assertEquals(expected,IndependentMediumRailPlan.sampleX(
                p,format.longitudinalMm,IndependentMediumRailPlan.CONTINUOUS_WIDTH,plate))
        }
    }
}
