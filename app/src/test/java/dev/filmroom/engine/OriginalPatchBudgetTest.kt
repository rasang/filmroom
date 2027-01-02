package dev.filmroom.engine

import dev.filmroom.diagnostics.*
import dev.filmroom.engine.NativeMemoryPolicy.MIB
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OriginalPatchBudgetTest {
    private fun snapshot(ordinary:Long)=NativeMemorySnapshot((ordinary*4+128)*MIB,128*MIB,false,8192*MIB)

    @Test fun replayHeadroomAndForegroundAdmissionDuringDrainingWork()=runBlocking {
        for((start,drop) in listOf(478L to 450L,484L to 478L,509L to 478L,512L to 478L,768L to 672L)) {
            val limiter=NativeWorkLimiter()
            val memory=snapshot(start)
            val lower=snapshot(drop)
            val quick=NativeWorkReservations.quickAdmissionBytes()
            var cancelled=0
            limiter.retain(104*MIB,memory).use {
                val b=limiter.originalPatchBudget(memory)
                assertEquals(104,b.reservedMiB)
                assertEquals(start*2-32,b.capacityMiB.toLong())
                assertTrue(b.budgetMiB in 450..551)
                val charge=b.budgetMiB*MIB+OriginalPatchBudget.DISPLAY_BYTES
                limiter.retainWithHeadroom(charge,memory,OriginalPatchBudget.workerSpareBytes).use {
                    assertEquals(true,limiter.tryRunIdle(1L,lower,{cancelled++},quick) {
                        limiter.run(quick-NativeWorkReservations.SAFETY_BYTES,{lower}){
                            assertEquals(2,limiter.activeCount())
                            assertEquals(1,cancelled)
                        }
                        true
                    })
                    assertNull(limiter.tryRunIdle(1L,snapshot(325),{},quick){error("pressure must reject")})
                }
            }
            assertEquals(0L,limiter.reservedBytes())
        }
    }

    @Test fun retainOnlyChargedInputsWhenAllOriginalOwnersAndQuickStillFit()=runBlocking {
        val l=NativeWorkLimiter()
        val memory=NativeMemorySnapshot((1815L*2+64+128)*MIB,128*MIB,false,8192*MIB)
        l.retain(399*MIB,memory).use {
            assertTrue(l.canKeepInputsForDetail(memory))
            val full=l.originalPatchBudget(memory)
            assertEquals(551,full.budgetMiB)
            assertFalse(l.canKeepInputsForDetail(memory.copy(lowMemory=true)))
            assertFalse(l.canKeepInputsForDetail(memory.copy(lowRamDevice=true)))
            assertFalse(l.canKeepInputsForDetail(memory.copy(totalBytes=0L)))
            assertFalse(l.canKeepInputsForDetail(snapshot(512L)))
            l.run(128*MIB,{memory}) { assertFalse(l.canKeepInputsForDetail(memory)) }
            l.retain(360*MIB,memory).use { assertFalse(l.canKeepInputsForDetail(memory)) }
            assertEquals(full,l.originalPatchBudget(memory))
        }
        assertEquals(0,l.activeCount())
        assertEquals(0L,l.reservedBytes())
    }

    @Test fun latestSnapshotAndLiveCacheChargesLimitThePlan() {
        val m=snapshot(478)
        val l=NativeWorkLimiter()
        l.retain(104*MIB,m).use {
            l.retain(148*MIB,m).use {assertEquals(0,l.originalPatchBudget(m).budgetMiB)}
            assertEquals(452,l.originalPatchBudget(m).budgetMiB)
            assertEquals(551,l.originalPatchBudget(snapshot(768)).budgetMiB)
            for(bad in listOf(m.copy(lowMemory=true),m.copy(lowRamDevice=true),m.copy(totalBytes=0),
                m.copy(totalBytes=4*1024*MIB),m.copy(thresholdBytes=-1),m.copy(thresholdBytes=Long.MAX_VALUE),snapshot(415))) {
                assertEquals(0,l.originalPatchBudget(bad).budgetMiB)
            }
        }
        // A competing lease between hint and retain must still win.
        val stale=l.originalPatchBudget(m)
        l.retain(300*MIB,m).use {
            assertThrows(NativeWorkUnavailable::class.java) {
                l.retainWithHeadroom(stale.budgetMiB*MIB+OriginalPatchBudget.DISPLAY_BYTES,m,OriginalPatchBudget.workerSpareBytes)
            }
        }
        assertEquals(0L,l.reservedBytes())
    }

    @Test fun diagnosticsPreserveOnlyBoundedAdmissionNumbers(){
        val sample=NativeWorkLimiter().originalPatchBudget(snapshot(478))
        val entry=DetailTimingSnapshot(1,2,DetailAttemptKind.OPEN,emptyMap(),DetailTimingTerminal.OPEN_READY,memory=sample)
        val f=entry.fields().mapValues{it.value.toString()}
        assertEquals(sample,DetailTimingSnapshot.parse(f)?.memory)
        assertNull(DetailTimingSnapshot.parse(f+("detailBudgetMiB" to "-1"))?.memory)
        assertNull(DetailTimingSnapshot.parse(f+("detailKind" to "VIEWPORT"))?.memory)
    }
}
