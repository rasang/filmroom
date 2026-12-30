package dev.filmroom.engine

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PreviewAdmissionGuardTest {
    private val mib=NativeMemoryPolicy.MIB
    private fun memory(capacity:Long)=NativeMemorySnapshot((capacity+32)*2*mib,0,false,8L*1024*mib)
    private val spare=NativeWorkReservations.quickAdmissionBytes()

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
        for(budget in listOf(478L,512L,768L,1024L)) {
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
