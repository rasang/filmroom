package dev.filmroom.io

import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.engine.NativeWorkUnavailable
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class OriginalSpoolAdmissionTest {
    private val mib = 1024L * 1024
    private val ample = { NativeMemorySnapshot(1024 * mib, 0, false) }

    @Test fun thirdWorkerWaitsAndCanBeCancelledWithoutStartingAStrip() = runBlocking {
        withTimeout(5000) {
            val release = CompletableDeferred<Unit>()
            val entered = List(2) { CompletableDeferred<Unit>() }
            val holders = entered.map { ready ->
                launch {
                    NativeWorkReservations.run(64 * mib, ample) {
                        ready.complete(Unit)
                        release.await()
                    }
                }
            }
            entered.forEach { it.await() }
            val polled = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val waiting = launch {
                OriginalSpool.withStripAdmission({ polled.complete(Unit); ample() }) { calls.incrementAndGet() }
            }
            polled.await()
            assertNull(NativeWorkReservations.tryRunOptional(32 * mib, ample()) { true })
            waiting.cancelAndJoin()
            release.complete(Unit)
            holders.joinAll()
            assertEquals(0, calls.get())
            OriginalSpool.withStripAdmission(ample) { fast ->
                assertTrue(fast)
                assertFalse(NativeWorkReservations.detailRetryIdle())
            }
            assertTrue(NativeWorkReservations.detailRetryIdle())
        }
    }

    @Test fun safetyMarginAndLowMemoryUseSmallStripsWithoutReplayingAWrite() = runBlocking {
        // (222 - 64) / 2 = 79 MiB, just below 64 + 16.
        val tight = NativeMemorySnapshot(222 * mib, 0, false)
        for (snapshot in listOf(tight, ample().copy(lowMemory = true))) {
            OriginalSpool.withStripAdmission({ snapshot }) { fast ->
                assertFalse(fast)
                assertEquals(64, OriginalSpool.stripRows(4000, 6000, 150 * mib, fast))
            }
        }
        var calls = 0
        try {
            OriginalSpool.withStripAdmission(ample) { calls++; throw NativeWorkUnavailable() }
            fail()
        } catch (_: NativeWorkUnavailable) { }
        assertEquals(1, calls)
        assertTrue(NativeWorkReservations.detailRetryIdle())
    }
}
