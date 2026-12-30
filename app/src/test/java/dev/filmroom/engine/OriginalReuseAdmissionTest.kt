package dev.filmroom.engine

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OriginalReuseAdmissionTest {
    private val mib=NativeMemoryPolicy.MIB
    private val memory=NativeMemorySnapshot((512L+32L)*2L*mib,0,false,8L*1024*mib)

    @Test fun inputsThenOriginalOpticsThenOtherOwnersAndOnlyAsMuchAsNeeded()=runBlocking {
        val limiter=NativeWorkLimiter()
        val events=mutableListOf<String>()
        // Deliberately register in the opposite order to eviction priority.
        lateinit var hot:AutoCloseable
        lateinit var optics:AutoCloseable
        lateinit var input:AutoCloseable
        hot=limiter.retain(100*mib,memory){events+="hot";hot.close()}
        optics=limiter.retainOriginalCache(48*mib,memory,0){
            events+="optics"
            assertEquals(148*mib,limiter.reservedBytes())
            optics.close()
        }
        input=limiter.retainWithHeadroom(80*mib,memory,0,{
            events+="input"
            assertEquals(228*mib,limiter.reservedBytes())
            input.close()
        },disposable=true)
        try {
            limiter.run(336*mib,{memory}) {
                assertEquals(listOf("input"),events)
                assertEquals(500*mib,limiter.reservedBytes())
            }
            limiter.run(380*mib,{memory}) {
                assertEquals(listOf("input","optics"),events)
                assertEquals(496*mib,limiter.reservedBytes())
            }
            limiter.run(432*mib,{memory}) {assertEquals(listOf("input","optics","hot"),events)}
        } finally {hot.close();optics.close();input.close()}
        assertEquals(0L,limiter.reservedBytes())
    }

    @Test fun pendingInputReaderProtectsOpticsButNeverPaysForNewWork()=runBlocking {
        val limiter=NativeWorkLimiter()
        val retired=CompletableDeferred<Unit>()
        val rechecked=CompletableDeferred<Unit>()
        val started=CompletableDeferred<Unit>()
        val evicted=CompletableDeferred<Unit>()
        lateinit var optics:AutoCloseable
        optics=limiter.retainOriginalCache(48*mib,memory,0){evicted.complete(Unit);optics.close()}
        val input=limiter.retainWithHeadroom(80*mib,memory,0,{retired.complete(Unit)},disposable=true)
        val work=launch {
            limiter.run(392*mib,{
                if(retired.isCompleted)rechecked.complete(Unit)
                memory
            }){started.complete(Unit)}
        }
        try {
            withTimeout(3000){rechecked.await()}
            assertFalse(started.isCompleted)
            assertEquals(128*mib,limiter.reservedBytes())
            input.close()
            withTimeout(3000){work.join()}
            assertTrue(started.isCompleted)
            assertFalse(evicted.isCompleted)
            assertEquals(48*mib,limiter.reservedBytes())
        } finally {input.close();optics.close();work.cancelAndJoin()}
    }

    @Test fun lowMemoryRetriesFailedRetirementWithoutForgivingAnyCharge()=runBlocking {
        val limiter=NativeWorkLimiter()
        val events=mutableListOf<String>()
        lateinit var hot:AutoCloseable
        lateinit var optics:AutoCloseable
        lateinit var input:AutoCloseable
        hot=limiter.retain(100*mib,memory){events+="hot";hot.close()}
        optics=limiter.retainOriginalCache(48*mib,memory,0){
            events+="optics"
            if(events.size==2)throw DetailUnavailable("INVALID_RESULT")
            optics.close()
        }
        input=limiter.retainWithHeadroom(80*mib,memory,0,{events+="input";input.close()},disposable=true)
        try {
            val low={memory.copy(lowMemory=true)}
            try{limiter.run(mib,low){fail()};fail()}catch(e:DetailUnavailable){assertEquals("INVALID_RESULT",e.code)}
            assertEquals(148*mib,limiter.reservedBytes())
            try{withTimeout(3000){limiter.run(mib,low){fail()}};fail()}catch(_:NativeWorkUnavailable){}
            assertEquals(listOf("input","optics","optics","hot"),events)
            assertEquals(0L,limiter.reservedBytes())
        } finally {hot.close();optics.close();input.close()}
    }
}
