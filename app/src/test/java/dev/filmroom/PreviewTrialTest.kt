package dev.filmroom

import org.junit.Assert.*
import dev.filmroom.diagnostics.*
import org.junit.Test

class PreviewTrialTest {
    @Test fun oldAndNewArmsAreCounterbalanced() {
        assertEquals(63,TrialArm.A.bits)
        assertEquals(127,TrialArm.F.bits)
        assertEquals(64,TrialArm.A.bits xor TrialArm.F.bits)
        assertTrue(PreviewExperiment.unified() && PreviewExperiment.currentSchedule())
        assertEquals(PreviewTrial.order(0),PreviewTrial.order(1).reversed())
        assertEquals(PreviewTrial.common.size,PreviewTrial.common.map{it.tag}.distinct().size)
        assertTrue(PreviewTrial.common.map{it.mm}.containsAll(listOf(8f,18.08f,18.64f,35f,120f)))
        assertEquals(4,PreviewTrial.common.count{it.film=="cinestill_800t" && (it.mm==35f || it.mm==18.08f)})
    }
    @Test fun comparisonSpansTheSameSourcePositionsEvenWhenTheTileLayoutChanges() {
        for(n in listOf(1,2,63,64,65,257,4094)) {
            val samples=PreviewPixels.sampleAxis(653,n)
            assertEquals(653,samples.first())
            assertEquals(652+n,samples.last())
            assertEquals(minOf(n,65),samples.size)
            assertEquals(samples.toList().distinct().sorted(),samples.toList())
        }
        assertTrue(PreviewTrial.common.containsAll(PreviewTrial.longSeries))
        assertTrue(PreviewTrial.proofs.containsAll(PreviewTrial.targetStocks))
        assertEquals(listOf("print","direct"),PreviewTrial.targetStocks.map{it.parameters(false).outputRoute})
        assertEquals(listOf(35f,8f),PreviewTrial.targetStocks.map{it.mm})
    }
    @Test fun progressCountsIncludeOnlyRequestedCasesAndNeverDisplayNegativeTime() {
        assertEquals(44,PreviewTrial.attempts(false,false))
        assertEquals(46,PreviewTrial.attempts(false,true))
        assertEquals(158,PreviewTrial.attempts(true,false))
        assertEquals(160,PreviewTrial.attempts(true,true))
        assertNull(TrialStats.remainingSeconds(300,0,40))
        assertNull(TrialStats.remainingSeconds(300,41,40))
        assertEquals(3L,TrialStats.remainingSeconds(1001,1,3))
        assertEquals(0L,TrialStats.remainingSeconds(1001,40,40))
    }
    @Test fun dualDiffusionRunsBothOpticalStagesInAPrintRecipe() {
        val dual=PreviewTrial.common.single{it.mist && it.printMist}
        val p=dual.parameters(false)
        assertEquals("print",p.outputRoute)
        assertEquals("black_pro_mist",p.diffusionFilter)
        assertEquals("black_pro_mist",p.printDiffusionFilter)
        assertTrue(p.diffusionStrength>0 && p.printDiffusionStrength>0)
        assertNotEquals(dual.tag,dual.copy(printMist=false).tag)
        assertEquals("off",PreviewTrial.heavy.parameters(false).printDiffusionFilter)
    }
    @Test fun rejectMissingCacheEvidenceThermalDriftAndWarmSourceInColdDecode() {
        assertTrue(TrialConditions(true,0,0).usable(false))
        assertTrue(TrialConditions(false,1,1).usable(true))
        assertFalse(TrialConditions(true,1,1).usable(true))
        for(hit in listOf(null,false,true)) {
            assertFalse(TrialConditions(hit,1,2).usable(false))
            assertFalse(TrialConditions(hit,1,null).usable(false))
            assertFalse(TrialConditions(hit,null,null).usable(false))
            assertFalse(TrialConditions(hit,3,3).usable(false))
        }
        assertFalse(TrialConditions(null,0,0).usable(false))
        assertFalse(TrialConditions(null,0,0).usable(true))
    }
    @Test fun oldCompletionCannotEndANewerJniWindow() {
        val first=PreviewExperiment.enter("region")
        val second=PreviewExperiment.enter("region")
        try {
            PreviewExperiment.leave(first)
            assertSame(second,PreviewExperiment.window())
        } finally {PreviewExperiment.leave(second)}
        assertNull(PreviewExperiment.window())
    }
    @Test fun invalidDrawsAndMissingSamplesNeverPassTheGate() {
        val ok=TrialSample(300,850)
        assertTrue(TrialStats.summary(List(19){ok}).contains("insufficient"))
        assertTrue(TrialStats.summary(List(20){ok},paired=false).contains("insufficient"))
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
    @Test fun backendAndBitmapQualityAreDifferentContracts() {
        val valid=DetailTimingSnapshot(1,1,DetailAttemptKind.VIEWPORT,emptyMap(),DetailTimingTerminal.DRAW_CALLBACK,
            backend=DetailActualBackend.WGPU,quality=DetailActualQuality.APPROXIMATE_SAME_WORKING_GRID,
            requestedGpu=true,cpuFallback=false,confirmedSubmits=3,width=6144,height=8192)
        val hit=valid.copy(backend=null,quality=null,confirmedSubmits=null,viewportCells=3,reusedCells=3)
        val proof=TrialEvidence()
        fun accepts(vararg r:DetailTimingSnapshot)=proof.accepts(r.toList(),6144,8192)
        assertFalse(accepts(hit))
        assertTrue(accepts(valid))
        assertTrue(accepts(hit))
        assertFalse(accepts(hit.copy(context=2)))
        assertFalse(accepts(hit.copy(reusedCells=2)))
        assertFalse(accepts(valid.copy(width=2048)))
        assertFalse(accepts(valid.copy(confirmedSubmits=0)))
        assertFalse(accepts(valid.copy(cpuFallback=true)))
        assertFalse(accepts(valid.copy(backend=DetailActualBackend.CPU)))
        proof.clear()
        assertFalse(accepts(hit))
    }
}
