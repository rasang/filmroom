package dev.filmroom.engine

import org.junit.Assert.*
import org.junit.Test

class PatchMemorySampleTest {
    @Test fun healthySampleExpiresAndPressureIsNeverCached() {
        var now=0L
        var reads=0
        var snapshot=NativeMemorySnapshot(4L shl 30,128L shl 20,false)
        val cache=PatchMemorySample({reads++;snapshot},{now})
        assertSame(snapshot,cache.read())
        now=124L
        assertSame(snapshot,cache.read())
        assertEquals(1,reads)
        now=125L
        snapshot=snapshot.copy(lowMemory=true)
        assertTrue(cache.read().lowMemory)
        snapshot=snapshot.copy(lowMemory=false,availableBytes=512L shl 20)
        repeat(2){assertSame(snapshot,cache.read())}
        assertEquals(4,reads)
    }
}
