package dev.filmroom.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PickerRetrySignalTest {
    private val mib = NativeMemoryPolicy.MIB
    private val memory = NativeMemorySnapshot(512 * mib, 0, false)
    private val tile = NativeWorkReservations.previewEstimate(192, 192)

    @Test fun passiveReleaseBeforeSuspendingIsNotLostAndAdmissionIsRechecked() = runTest {
        val limiter = NativeWorkLimiter()
        val retained = limiter.retain(96 * mib, memory)
        val retry = limiter.idleChanges.ticket()
        assertEquals(0, limiter.activeCount())
        assertNull(limiter.tryRunIdle(tile, memory, {}) { error("not enough room") })
        retained.close()
        val next = limiter.retain(96 * mib, memory)
        retry.await(1000)
        assertEquals(0L, currentTime)
        assertNull(limiter.tryRunIdle(tile, memory, {}) { error("a wake-up is not a lease") })
        next.close()
        assertEquals("ok", limiter.tryRunIdle(tile, memory, {}) { "ok" })
    }

    @Test fun cancellingDoesNotResumeAndUnsignaledMemoryPressureSleeps() = runTest {
        val signal = PickerRetrySignal()
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
            signal.ticket().await(1000)
            fail("cancelled picker woke up")
        }
        waiter.cancelAndJoin()
        signal.changed()
        signal.ticket().await(160)
        assertEquals(160L, currentTime)
    }

    @Test fun encodedQueueAndColdExportWakeOnlyWhenUnblocked() = runTest {
        val ticket = NativeWorkReservations.idleChanges.ticket()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { ticket.await(1000) }
        ExportWorkAdmissions.withQueueActivity {
            assertFalse(ExportWorkAdmissions.active.value)
            assertNull(NativeWorkReservations.tryRunIdle(tile, { memory }, {}) { error("encoded queue") })
            ExportWorkAdmissions.run { assertTrue(ExportWorkAdmissions.active.value) }
            runCurrent()
            assertFalse(waiting.isCompleted)
        }
        waiting.await()
        val cold = NativeWorkReservations.idleChanges.ticket()
        ExportWorkAdmissions.run { assertTrue(ExportWorkAdmissions.prewarmBlocked) }
        cold.await(1000)
        assertEquals(0L, currentTime)
    }

    @Test fun publicationAfterNativeReleaseWakesTheWaiterForThatPhoto() = runTest {
        val meter = PreviewMeteringCache<Int>()
        val other = PreviewMeteringCache<Int>()
        val limiter = NativeWorkLimiter()
        val native = limiter.idleChanges.ticket()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            native.await(1000)
            val ticket = meter.published.ticket()
            assertNull(meter.peek("matrix"))
            ticket.await(1000)
            meter.peek("matrix")
        }
        meter.get("image", "matrix") {
            limiter.tryRunIdle(tile, memory, {}) { 1 }
            runCurrent()
            other.get("other", "matrix") { 2 }
            runCurrent()
            assertFalse(pending.isCompleted)
            3
        }
        assertEquals(3, pending.await())
        assertEquals(0L, currentTime)
    }

    @Test fun foregroundAndRetainedWorkerWakeAfterTheirFinalRelease() = runBlocking {
        val limiter = NativeWorkLimiter()
        val retained = limiter.retainForWork(16 * mib, memory)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val task = launch {
            retained.run({ memory }) {
                entered.complete(Unit)
                finish.await()
            }
        }
        try {
            withTimeout(5000) { entered.await() }
            val retry = limiter.idleChanges.ticket()
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { retry.await(30000) }
            retained.close()
            limiter.run(16 * mib, { memory }) { assertEquals(2, limiter.activeCount()) }
            assertFalse(waiter.isCompleted)
            finish.complete(Unit)
            withTimeout(5000) { waiter.await() }
            assertEquals(0L, limiter.reservedBytes())
            val main = limiter.idleChanges.ticket()
            limiter.run(16 * mib, { memory }) { Unit }
            withTimeout(5000) { main.await(30000) }
        } finally {
            finish.complete(Unit)
            task.cancelAndJoin()
            retained.close()
        }
    }
}
