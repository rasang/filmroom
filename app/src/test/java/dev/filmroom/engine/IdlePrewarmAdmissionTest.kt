package dev.filmroom.engine

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class IdlePrewarmAdmissionTest {
    private val roomy=NativeMemorySnapshot(4L*1024*1024*1024,0,false)
    @Test fun selectedDecodeAndItsFrontOverlapInEitherOrderButStillYieldToForeignWork()=runBlocking {
        val selected=ImportPrewarmWindow()
        val mib=NativeMemoryPolicy.MIB
        val quick=NativeWorkReservations.quickAdmissionBytes()
        withTimeout(5000) {
            for(prewarmFirst in listOf(false,true)){
                val limiter=NativeWorkLimiter()
                val decodeStarted=CompletableDeferred<Unit>()
                val prewarmStarted=CompletableDeferred<Unit>()
                val cancelled=CompletableDeferred<Unit>()
                val releaseDecode=CompletableDeferred<Unit>()
                val releaseFront=CompletableDeferred<Unit>()
                val decode=async(selected) {
                    if(prewarmFirst)prewarmStarted.await()
                    limiter.run(512L*mib,{roomy}){decodeStarted.complete(Unit);releaseDecode.await()}
                }
                val front=async(selected) {
                    if(!prewarmFirst)decodeStarted.await()
                    limiter.tryRunIdle(64L*mib,roomy,{cancelled.complete(Unit)},quick){
                        prewarmStarted.complete(Unit)
                        releaseFront.await()
                        "published"
                    }
                }
                prewarmStarted.await();decodeStarted.await()
                assertFalse(cancelled.isCompleted)
                assertEquals(2,limiter.activeCount())
                assertEquals((64L+512+32)*mib,limiter.reservedBytes())
                val foreign=async(ImportPrewarmWindow()) { limiter.run(64L*mib,{roomy}){"foreign"} }
                cancelled.await()
                assertFalse(foreign.isCompleted)
                releaseFront.complete(Unit)
                assertEquals("published",front.await())
                assertEquals("foreign",foreign.await())
                releaseDecode.complete(Unit);decode.await()
                assertEquals(0,limiter.activeCount())
                assertEquals(0L,limiter.reservedBytes())
            }
        }
    }

    @Test fun matchingWindowNeverSpendsQuickHeadroomOrAdmitsAForeignFront()=runBlocking {
        val selected=ImportPrewarmWindow()
        val mib=NativeMemoryPolicy.MIB
        val quick=NativeWorkReservations.quickAdmissionBytes()
        val capacity=(512+16+64+16)*mib+quick-1
        val tight=roomy.copy(availableBytes=capacity*2+64*mib)
        val limiter=NativeWorkLimiter()
        withTimeout(5000) {
            withContext(selected) {
                limiter.run(512L*mib,{tight}) {
                    assertNull(limiter.tryRunIdle(64L*mib,tight,{},quick){error("QUICK headroom")})
                    withContext(ImportPrewarmWindow()) {
                        assertNull(limiter.tryRunIdle(64L*mib,roomy,{},quick){error("different selection")})
                    }
                }
                var cancelled=false
                limiter.tryRunIdle(64L*mib,tight,{cancelled=true},quick) {
                    limiter.run(512L*mib,{tight}) { assertTrue(cancelled) }
                }
            }
        }
        assertEquals(0L,limiter.reservedBytes())
        assertEquals(0,limiter.activeCount())
    }

    @Test fun highZoomLeavesRoomForQuickWithoutChargingItsBytesTwice()=runBlocking {
        val limiter=NativeWorkLimiter()
        val mib=NativeMemoryPolicy.MIB
        val quick=NativeWorkReservations.quickAdmissionBytes()
        assertEquals(259L*mib,quick)
        val capacity=(roomy.availableBytes-64L*mib)/2
        val nominal=1024L*mib
        val charge=nominal+NativeWorkReservations.SAFETY_BYTES
        var evictions=0
        val retained=limiter.retain(capacity-charge-quick,roomy){evictions++}
        limiter.retain(1L,roomy).use {
            assertNull(limiter.tryRunIdle(nominal,roomy,{},quick){error("not enough room for QUICK")})
            assertEquals("usual",limiter.tryRunIdle(512L*mib,roomy,{}){"usual"})
        }
        var preemptions=0
        withTimeout(5000) {
            limiter.tryRunIdle(nominal,roomy,{preemptions++},quick){
                assertEquals(capacity-quick,limiter.reservedBytes())
                assertThrows(NativeWorkUnavailable::class.java) {
                    limiter.retainWithHeadroom(1L,roomy,quick){evictions++}
                }
                limiter.run(quick-NativeWorkReservations.SAFETY_BYTES,{roomy}){
                    assertEquals(2,limiter.activeCount())
                    assertEquals(capacity,limiter.reservedBytes())
                }
                assertEquals(1,preemptions)
            }
        }
        assertEquals(0,evictions)
        retained.close()
        assertEquals(0L,limiter.reservedBytes())
    }
    @Test fun automatic2048CacheRechecksSpareWithoutConstrainingManualWork()=runBlocking {
        val limiter=NativeWorkLimiter()
        val mib=NativeMemoryPolicy.MIB
        val threshold=NativeMemorySnapshot(1664L*mib,0L,false) // 416 MiB active, 800 MiB ledger
        val quick=NativeWorkReservations.quickAdmissionBytes()
        val size=416L*mib
        assertEquals("fit",limiter.tryRunIdle(size,threshold,{},quick){
            limiter.retainWithHeadroom(109L*mib,threshold,quick).use {
                assertEquals(541L*mib,limiter.reservedBytes())
                assertThrows(NativeWorkUnavailable::class.java){
                    limiter.retainWithHeadroom(1L,threshold,quick)
                }
            }
            "fit"
        })
        assertEquals("manual",limiter.tryRunIdle(size,threshold,{}){
            limiter.retain(110L*mib,threshold).use {assertEquals(542L*mib,limiter.reservedBytes())}
            "manual"
        })
        assertEquals(0L,limiter.reservedBytes())
    }
    @Test fun zoomYieldsOnlyItsWorkerAndRetainsChargeThroughDrain()=runBlocking {
        val limiter=NativeWorkLimiter()
        val started=CompletableDeferred<Unit>()
        val drained=CompletableDeferred<Unit>()
        val cancellations=java.util.concurrent.atomic.AtomicInteger()
        val owner=async {
            try {
                withContext(Dispatchers.Default) {
                    val gate=ZoomPreemption(currentCoroutineContext().job){cancellations.incrementAndGet()}
                    try {
                        limiter.tryRunIdle(1024L*NativeMemoryPolicy.MIB,roomy,gate::preempt){
                            started.complete(Unit)
                            withContext(NonCancellable){drained.await()}
                            currentCoroutineContext().ensureActive()
                        }
                    } finally {gate.close()}
                }
                fail("expected preemption")
            } catch(_:ZoomPreempted) {
                currentCoroutineContext().ensureActive()
            }
        }
        started.await()
        try {
            limiter.run(256L*NativeMemoryPolicy.MIB,{roomy}) {
                limiter.preemptIdle()
                assertEquals(1,cancellations.get())
                assertTrue(owner.isActive)
                assertEquals(2,limiter.activeCount())
                assertEquals((1040L+272)*NativeMemoryPolicy.MIB,limiter.reservedBytes())
            }
            assertEquals(1040L*NativeMemoryPolicy.MIB,limiter.reservedBytes())
        } finally {drained.complete(Unit)}
        owner.await()
        assertFalse(owner.isCancelled)
        assertEquals(0,limiter.activeCount())
        assertEquals(0L,limiter.reservedBytes())
    }
    @Test fun delayedPreemptionCannotInvalidateTheFollowingFrame()=runBlocking {
        val limiter=NativeWorkLimiter()
        var cancellations=0
        val gate=ZoomPreemption(currentCoroutineContext().job){cancellations++}
        val delayed=gate::preempt
        try {
            assertEquals("old",limiter.tryRunIdle(768L*NativeMemoryPolicy.MIB,roomy,delayed){"old"})
        } finally {gate.close()}
        assertEquals("new",limiter.tryRunIdle(768L*NativeMemoryPolicy.MIB,roomy,{}){
            delayed()
            currentCoroutineContext().ensureActive()
            "new"
        })
        assertEquals(0,cancellations)
    }
    @Test fun idleUsesSamePassiveAndActiveBudgetWithoutEvicting()=runBlocking {
        val limiter=NativeWorkLimiter();var pressure=0
        val retained=limiter.retain(8L*NativeMemoryPolicy.MIB,roomy){pressure++}
        val before=limiter.reservedBytes()
        assertEquals("ready",limiter.tryRunIdle(64L*NativeMemoryPolicy.MIB,roomy,{}){
            assertEquals(1,limiter.activeCount());assertEquals(before+80L*NativeMemoryPolicy.MIB,limiter.reservedBytes());"ready"
        })
        assertEquals(before,limiter.reservedBytes());assertEquals(0,pressure);retained.close();assertEquals(0L,limiter.reservedBytes())
    }
    @Test fun lowMemoryOrInsufficientBudgetSkipsWithoutCallingNativeOrPressure()=runBlocking {
        val limiter=NativeWorkLimiter();var pressure=0
        val retained=limiter.retain(8L*NativeMemoryPolicy.MIB,roomy){pressure++}
        for(snapshot in listOf(roomy.copy(lowMemory=true),NativeMemorySnapshot(128L*NativeMemoryPolicy.MIB,0,false))){
            assertNull(limiter.tryRunIdle(64L*NativeMemoryPolicy.MIB,snapshot,{}){error("not admitted")})
        }
        assertEquals(0,pressure);assertEquals(8L*NativeMemoryPolicy.MIB,limiter.reservedBytes());retained.close()
    }
    @Test fun activeForegroundMakesPrewarmNonWaiting()=runBlocking {
        val limiter=NativeWorkLimiter()
        limiter.run(32L*NativeMemoryPolicy.MIB,{roomy}){
            assertNull(limiter.tryRunIdle(64L*NativeMemoryPolicy.MIB,roomy,{}){error("must not run")})
        }
        assertEquals(0,limiter.activeCount())
    }
    @Test fun realWorkPreemptsIdleAndKeepsBytesUntilTheNativeBodyReturns()=runBlocking {
        val limiter=NativeWorkLimiter();val started=CompletableDeferred<Unit>();val stop=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val idle=launch(Dispatchers.Default){limiter.tryRunIdle(64L*NativeMemoryPolicy.MIB,roomy,{stop.complete(Unit)}){started.complete(Unit);release.await();"done"}}
        started.await()
        limiter.run(32L*NativeMemoryPolicy.MIB,{roomy}){
            stop.await();assertEquals(2,limiter.activeCount());assertEquals(128L*NativeMemoryPolicy.MIB,limiter.reservedBytes())
            assertNull(limiter.tryRunIdle(64L*NativeMemoryPolicy.MIB,roomy,{}){error("second prewarm")})
        }
        assertEquals(80L*NativeMemoryPolicy.MIB,limiter.reservedBytes());release.complete(Unit);idle.join()
        assertEquals(0,limiter.activeCount());assertEquals(0L,limiter.reservedBytes())
    }
    @Test fun exceptionAndCancellationReleaseExactlyOneIdleCharge()=runBlocking {
        val limiter=NativeWorkLimiter()
        try{limiter.tryRunIdle(64L*NativeMemoryPolicy.MIB,roomy,{}){throw IllegalStateException("fixture")};fail()}catch(_:IllegalStateException){}
        val started=CompletableDeferred<Unit>();val job=launch{limiter.tryRunIdle(64L*NativeMemoryPolicy.MIB,roomy,{}){started.complete(Unit);awaitCancellation()}}
        started.await();job.cancelAndJoin();assertEquals(0,limiter.activeCount());assertEquals(0L,limiter.reservedBytes())
    }
    @Test fun everyUnsafeEnvironmentSkips(){
        assertTrue(IdlePrewarmPolicy.eligible(true,false,true,0,false,false,false))
        assertFalse(IdlePrewarmPolicy.eligible(false,false,true,0,false,false,false))
        assertFalse(IdlePrewarmPolicy.eligible(true,true,true,0,false,false,false))
        assertFalse(IdlePrewarmPolicy.eligible(true,false,false,0,false,false,false))
        for(thermal in 1..6)assertFalse(IdlePrewarmPolicy.eligible(true,false,true,thermal,false,false,false))
        assertFalse(IdlePrewarmPolicy.eligible(true,false,true,0,true,false,false))
        assertFalse(IdlePrewarmPolicy.eligible(true,false,true,0,false,true,false))
        assertFalse(IdlePrewarmPolicy.eligible(true,false,true,0,false,false,true))
    }
}
