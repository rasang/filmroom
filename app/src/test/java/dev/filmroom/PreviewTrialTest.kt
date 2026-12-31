package dev.filmroom

import org.junit.Assert.*
import org.junit.Test

class PreviewTrialTest {
    @Test fun armsAreDisjointAndCounterbalanced() {
        assertEquals(0,TrialArm.A.bits)
        assertEquals(31,PreviewTrial.isolates.sumOf{it.bits})
        assertEquals(31,PreviewTrial.isolates.fold(0){b,a->b or a.bits})
        assertEquals(TrialArm.F.bits,31)
        assertEquals(PreviewTrial.order(0),PreviewTrial.order(1).reversed())
        assertEquals(PreviewTrial.common.size,PreviewTrial.common.map{it.tag}.distinct().size)
        assertTrue(PreviewTrial.common.map{it.mm}.containsAll(listOf(8f,18.08f,18.64f,35f,120f)))
        assertEquals(4,PreviewTrial.common.count{it.film=="cinestill_800t" && (it.mm==35f || it.mm==18.08f)})
    }
    @Test fun invalidDrawsAndMissingSamplesNeverPassTheGate() {
        val ok=TrialSample(300,850)
        assertTrue(TrialStats.summary(List(19){ok}).contains("insufficient"))
        assertTrue(TrialStats.summary(List(20){ok}+TrialSample(null,null)).contains("insufficient"))
        assertEquals(19L,TrialStats.percentile((20L downTo 1L).toList(),95))
        assertTrue(TrialStats.summary(List(20){ok}).contains("fullP95=850"))
        for(x in listOf(TrialSample(0,null),TrialSample(300,120),TrialSample(12,888,false),
            TrialSample(null,1000),TrialSample(380,840),TrialSample(150,1001)))assertTrue(x.isolateAgainst(ok))
        assertFalse(ok.isolateAgainst(ok))
    }
    @Test fun sRgbTransferAndPerChannelLimits() {
        assertEquals(0,TrialStats.srgb(-1f))
        assertEquals(10,TrialStats.srgb(.0031308f))
        assertEquals(188,TrialStats.srgb(.5f))
        assertEquals(255,TrialStats.srgb(1.5f))
        assertTrue(runCatching{TrialStats.srgb(Float.NaN)}.isFailure)
        assertEquals(2,TrialStats.delta(0x00ffff,0x01fdfe))
        assertEquals(255,TrialStats.delta(0x000000,0xff0000))
    }
}
