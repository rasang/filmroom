package dev.filmroom

import org.junit.Assert.*
import org.junit.Test

class BatchPreviewMotionTest {
    private fun sweep(vararg points: Pair<Int,Int>, pause: Long=0L, commit: Boolean) {
        for (wide in listOf(false,true)) for (hidden in listOf(false,true)) {
            for (distance in listOf(270f,323f,531f)) for (dpi in listOf(120,160,320,420,640)) {
                val density = dpi / 160f
                val drag = BatchPreviewMotion(wide,hidden,distance,0L)
                for ((ms,offset) in points) {
                    val px = offset * density * if (hidden) -1f else 1f
                    val dp = px / density
                    drag.track(if (wide) dp else 0f, if (wide) 0f else dp, ms.toLong())
                }
                assertEquals("wide=$wide hidden=$hidden distance=$distance dpi=$dpi",
                    commit, drag.commit(points.last().first + pause))
                assertFalse(drag.changePhoto())
            }
        }
    }

    @Test fun velocityAccelerationAndPause() {
        sweep(30 to 1, 60 to 5, 90 to 21, commit=true)
        sweep(30 to 1, 60 to 5, 90 to 21, pause=45L, commit=true)
        sweep(30 to 1, 60 to 5, 90 to 21, pause=220L, commit=false)
        sweep(15 to 3, 30 to 6, 45 to 11, commit=false)
        sweep(100 to 10, 190 to 29, 259 to 44, commit=true)
        sweep(100 to 10, 190 to 29, 261 to 44, commit=true)
        sweep(360 to 35, pause=200L, commit=false)
        sweep(360 to 80, pause=200L, commit=true)
    }

    @Test fun deliberateRetreatWinsButFingerNoiseDoesNot() {
        sweep(50 to 40, 100 to 80, 160 to 128, 215 to 110, 245 to 74, commit=false)
        sweep(150 to 88, 250 to 128, 450 to 87, 680 to 60, commit=false)
        sweep(50 to 40, 100 to 80, 160 to 128, 190 to 124, commit=true)
    }

    @Test fun axesStayExclusiveAndTravelUsesPanelSize() {
        for (wide in listOf(false,true)) {
            val drag = BatchPreviewMotion(wide,false,400f,0L)
            assertNull(drag.track(3.9f,0f,5L))
            assertNull(drag.track(90f,87f,45L))
            assertFalse(drag.commit(46L))
            assertFalse(drag.changePhoto())
            val position = drag.track(if(wide)190f else 90f, if(wide)87f else 187f,95L)
            assertEquals(.25f,position!!,.0001f)
            assertTrue(drag.commit(95L))
            val horizontal = BatchPreviewMotion(wide,false,400f,0L)
            horizontal.track(48f,1f,10L)
            assertEquals(!wide,horizontal.changePhoto())
            assertEquals(wide,horizontal.commit(10L))
            val vertical = BatchPreviewMotion(wide,false,400f,0L)
            vertical.track(1f,48f,10L)
            assertFalse(vertical.changePhoto())
            assertEquals(!wide,vertical.commit(10L))
        }
    }

    @Test fun jitterAndReleaseDuplicationCannotInventAMotion() {
        val tiny = BatchPreviewMotion(false,false,330f,0L)
        assertEquals(.00484848f,tiny.track(0f,4f,12L)!!,.0001f)
        assertFalse(tiny.commit(12L))
        val drag = BatchPreviewMotion(false,false,330f,0L)
        drag.track(0f,21f,30L)
        drag.track(0f,21f,31L)
        assertTrue(drag.commit(31L))
        assertFalse(drag.commit(220L))
        val wrong = BatchPreviewMotion(true,true,400f,0L)
        wrong.track(140f,0f,46L)
        assertFalse(wrong.commit(46L))
    }
}
