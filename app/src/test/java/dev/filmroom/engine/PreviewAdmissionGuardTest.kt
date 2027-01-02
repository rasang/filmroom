package dev.filmroom.engine

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PreviewAdmissionGuardTest {
    private val mib=NativeMemoryPolicy.MIB
    private fun memory(capacity:Long)=NativeMemorySnapshot((capacity+32)*2*mib,0,false,8L*1024*mib)
    private val spare=NativeWorkReservations.quickAdmissionBytes()

    @Test fun zoomInputMovesFromActiveToCacheWithoutPayingForPixelsTwice()=runBlocking {
        val limiter=NativeWorkLimiter()
        val charge=624*mib+NativeWorkReservations.SAFETY_BYTES
        val source=81*mib
        val meta=64L*1024
        val handoff=ZoomInputHandoff(source)
        val fit=memory((charge+spare)/mib+2)
        lateinit var lease:AutoCloseable
        assertEquals(true,limiter.tryRunIdle(624*mib,fit,{},spare,input=handoff) {
            lease=handoff.retain(source+meta,fit){}
            assertEquals(charge+meta,limiter.reservedBytes())
            assertThrows(NativeWorkUnavailable::class.java){handoff.retain(source+meta,fit){}}
            true
        })
        assertEquals(source+meta,limiter.reservedBytes())
        assertThrows(NativeWorkUnavailable::class.java){handoff.retain(source+meta,fit){}}
        assertNull(limiter.tryRunIdle(624*mib,fit,{},spare){error("duplicate admission")})
        assertEquals(true,limiter.tryRunIdle(624*mib-source,fit,{},spare){
            assertEquals(charge+meta,limiter.reservedBytes())
            true
        })
        lease.close()
        lease.close()
        assertEquals(0L,limiter.reservedBytes())
    }

    @Test fun zoomOwnershipCannotBypassPressureOrLeakOnCancellation()=runBlocking {
        val limiter=NativeWorkLimiter()
        val size=36*mib
        val charge=512*mib+NativeWorkReservations.SAFETY_BYTES
        val handoff=ZoomInputHandoff(size)
        val fit=memory(1024)
        val bytes=size+64L*1024
        val job=launch(start=CoroutineStart.UNDISPATCHED) {
            limiter.tryRunIdle(512*mib,fit,{},spare,input=handoff) {
                assertThrows(NativeWorkUnavailable::class.java){handoff.retain(bytes,fit.copy(lowMemory=true)){}}
                assertThrows(NativeWorkUnavailable::class.java){handoff.retain(bytes,memory(512)){}}
                assertThrows(NativeWorkUnavailable::class.java){handoff.retain(bytes+1,fit){}}
                val lease=handoff.retain(bytes,fit){}
                lease.close()
                assertEquals(charge,limiter.reservedBytes())
                awaitCancellation()
            }
        }
        assertTrue(job.isActive)
        job.cancelAndJoin()
        assertThrows(NativeWorkUnavailable::class.java){handoff.retain(bytes,fit){}}
        assertEquals(0L,limiter.reservedBytes())
    }

    @Test fun activeSlotSignalsBusyAndReleaseIsObservableEvenAcrossRegistration()=runBlocking {
        val limiter=NativeWorkLimiter()
        val started=CompletableDeferred<Unit>()
        val drain=CompletableDeferred<Unit>()
        val active=launch(Dispatchers.Default){
            limiter.run(20*mib,{memory(960)}){started.complete(Unit);drain.await()}
        }
        try {
            started.await()
            assertNull(limiter.tryRunIdle(10*mib,memory(960),{},spare){true})
            try {
                limiter.tryRunIdle(10*mib,memory(960),{},spare,busyAsFailure=true){error("overlap")}
                fail("Busy was mislabeled as low memory")
            } catch(e:DetailUnavailable){assertEquals("WORKER_BUSY",e.code)}
            assertNull(limiter.tryRunIdle(10*mib,memory(960).copy(lowMemory=true),{},spare,true){true})
            assertFalse(limiter.awaitIdle(1))
            val waiter=async(start=CoroutineStart.UNDISPATCHED){limiter.awaitIdle(2500)}
            drain.complete(Unit)
            assertTrue(waiter.await())
            assertTrue(limiter.awaitIdle(100))
        } finally {drain.complete(Unit);active.join()}
        assertEquals(0L,limiter.reservedBytes())
        assertEquals(0,limiter.activeCount())
    }

    @Test fun oneWorkerReleaseCanWakeAForegroundRequestWithoutAFullIdleTransition()=runBlocking {
        for(retained in listOf(false,true)) {
            val limiter=NativeWorkLimiter()
            val memory=memory(1024)
            val owner=if(retained)limiter.retainForWork(mib,memory) else null
            val entered=List(2){CompletableDeferred<Unit>()}
            val release=List(2){CompletableDeferred<Unit>()}
            val jobs=entered.mapIndexed{i,signal->launch(Dispatchers.Default) {
                limiter.run(mib,{memory}){signal.complete(Unit);release[i].await()}
            }}
            try {
                withTimeout(5000){entered.forEach{it.await()}}
                val checked=CompletableDeferred<Unit>()
                val snapshot={checked.complete(Unit);memory}
                val next=async {
                    if(owner==null)limiter.run(mib,snapshot){limiter.activeCount()}
                    else owner.run(snapshot){limiter.activeCount()}
                }
                withTimeout(5000){checked.await()}
                assertFalse(next.isCompleted)
                release.first().complete(Unit)
                assertEquals(2,withTimeout(5000){next.await()})
                assertEquals(1,limiter.activeCount())
            } finally {
                release.forEach{it.complete(Unit)}
                jobs.joinAll()
                owner?.close()
            }
            assertEquals(0L,limiter.reservedBytes())
        }
    }

    @Test fun twoBusyWorkersNeverEvictWhenThereIsNoMemoryShortfall()=runBlocking {
        val limiter=NativeWorkLimiter()
        val memory=memory(1024)
        var evictions=0
        val passive=limiter.retain(30*mib,memory){evictions++}
        val ready=List(2){CompletableDeferred<Unit>()}
        val release=CompletableDeferred<Unit>()
        val jobs=ready.map { signal->launch(Dispatchers.Default){
            limiter.run(mib,{memory}){signal.complete(Unit);release.await()}
        }}
        try {
            ready.forEach{it.await()}
            val waiting=async{limiter.run(mib,{memory}){true}}
            delay(125)
            assertFalse(waiting.isCompleted);assertEquals(0,evictions)
            release.complete(Unit);assertTrue(withTimeout(3000){waiting.await()})
        } finally {release.complete(Unit);jobs.joinAll();passive.close()}
        assertEquals(0,evictions)
        assertEquals(0L,limiter.reservedBytes())
    }

    @Test fun everyTierLeavesAnActualQuickChargeEvenWhileDraining()=runBlocking {
        for(budget in listOf(478L,512L,1024L)+(624L..768L step 16L)) {
            val limiter=NativeWorkLimiter()
            val capacity=budget+16+(spare+mib-1)/mib
            val fit=memory(capacity)
            assertNull(limiter.tryRunIdle(budget*mib,memory(capacity-1),{},spare,true){error("no QUICK headroom")})
            var signalled=false
            assertEquals(true,limiter.tryRunIdle(budget*mib,fit,{signalled=true},spare,true) {
                limiter.run(spare-NativeWorkReservations.SAFETY_BYTES,{fit}){
                    assertTrue(signalled)
                    assertEquals(2,limiter.activeCount())
                    assertTrue(limiter.reservedBytes()<=capacity*mib)
                }
                true
            })
            assertEquals(0L,limiter.reservedBytes())
        }
    }

    @Test fun intermediateTierOnlyDiscountsItsOwnPinnedPixels()=runBlocking {
        val limiter=NativeWorkLimiter()
        val high=memory(1504)
        val source=81*mib
        val meta=64L*1024
        val hold=1504*mib-752*mib-spare-NativeWorkReservations.SAFETY_BYTES-meta
        limiter.retain(hold,high).use {
            limiter.retain(source+meta,high).use {
                assertEquals(656,limiter.stagedZoomBudgetMiB(high,752,compact=true))
                assertEquals(752,limiter.stagedZoomBudgetMiB(high,752,compact=true,pinnedBytes=source))
                assertEquals(true,limiter.tryRunIdle(752*mib-source,high,{},spare){true})
                limiter.retain(1,high).use {
                    assertEquals(736,limiter.stagedZoomBudgetMiB(high,752,compact=true,pinnedBytes=source))
                }
            }
        }
        assertEquals(0L,limiter.reservedBytes())
    }

    @Test fun stagedZoomUsesCurrentSnapshotAndNeverSpendsPendingEvictionsOrQuickHeadroom()=runBlocking {
        val limiter=NativeWorkLimiter()
        val high=memory(1504) // 3072 MiB headroom permits 768 MiB before other charges.
        assertEquals(768,limiter.stagedZoomBudgetMiB(high,1024))
        assertEquals(736,limiter.stagedZoomBudgetMiB(memory(1464),768))
        assertEquals(704,limiter.stagedZoomBudgetMiB(high,704))
        assertNull(limiter.stagedZoomBudgetMiB(high.copy(lowMemory=true),768))
        val hold=1504*mib-752*mib-spare-NativeWorkReservations.SAFETY_BYTES
        limiter.retain(hold,high){error("sizing must not evict")}.use {
            assertEquals(768,limiter.stagedZoomBudgetMiB(high,768))
            assertNull(limiter.tryRunIdle(768*mib,high,{},spare,true){error("cache must actually retire first")})
            assertEquals(752,limiter.stagedZoomBudgetMiB(high,752))
            limiter.retain(1,high).use {
                assertEquals(736,limiter.stagedZoomBudgetMiB(high,752))
                assertEquals(768,limiter.stagedZoomBudgetMiB(high,768))
                assertNull(limiter.tryRunIdle(752*mib,high,{},spare,true){error("stale hint")})
                assertEquals(true,limiter.tryRunIdle(736*mib,high,{},spare,true){true})
            }
            limiter.retain(113*mib,high).use { assertNull(limiter.stagedZoomBudgetMiB(high,752)) }
        }
        assertEquals(true,limiter.tryRunIdle(768*mib,high,{},spare,true){true})
        val ample=memory(2016)
        limiter.retain(800*mib,ample).use {
            assertEquals(1024,limiter.stagedZoomBudgetMiB(ample,1024))
            assertNull(limiter.tryRunIdle(1024*mib,ample,{},spare,true){error("legacy must not bypass ledger")})
        }
        assertEquals(true,limiter.tryRunIdle(1024*mib,ample,{},spare,true){true})
        assertEquals(0L,limiter.reservedBytes())
    }

    @Test fun pressureEvictsRebuildableInputBeforeHotCacheButNeverFreesAChargeEarly()=runBlocking {
        val limiter=NativeWorkLimiter()
        val snapshot=memory(512)
        var hotEvictions=0
        lateinit var hot:AutoCloseable
        lateinit var input:AutoCloseable
        hot=limiter.retain(32*mib,snapshot){hotEvictions++;hot.close()}
        var inputs=0
        input=limiter.retainWithHeadroom(80*mib,snapshot,0,{
            inputs++
            assertEquals(112*mib,limiter.reservedBytes())
            input.close()
        },disposable=true)
        try {
            limiter.run(430*mib,{snapshot}) {
                assertEquals(1,inputs)
                assertEquals(0,hotEvictions)
                assertEquals(478*mib,limiter.reservedBytes())
            }
            assertEquals(32*mib,limiter.reservedBytes())
            try{limiter.run(mib,{snapshot.copy(lowMemory=true)}){fail()};fail()}catch(_:NativeWorkUnavailable){}
            assertEquals(1,hotEvictions)
        } finally {hot.close();input.close()}
        assertEquals(0L,limiter.reservedBytes())
    }
}
