package dev.filmroom.engine

import dev.filmroom.diagnostics.NativeEngineCode
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class RefinedGpuGateTest {
    private fun refusal(stage: String = "validate_buffers") = JSONObject()
        .put("operation","preview").put("stage",stage).put("ok",false)
        .put("schemaVersion",1).put("code","GPU_UNAVAILABLE").put("outputValid",false)

    @Test fun oneConfirmedMissThenRealDetailWithoutMoreRefinementWork() = runBlocking {
        for (stage in listOf("validate_buffers","validate_bitmaps","render_pipeline")) {
            val gate = RefinedGpuGate()
            var native = 0
            var reset = 0
            var held = false
            var retained = 52L
            repeat(3) {
                val edge = gate.attempt(false, { assertFalse(held); retained = 0 }) {
                    native++
                    held = true
                    try {
                        gate.checkRefinedResult(refusal(stage))
                        reset++
                        1536
                    } finally { held = false }
                } ?: run {
                    assertFalse(held)
                    assertEquals(0L, retained)
                    NativeMemoryPolicy.previewEdge(416,true,4032,3024)
                }
                assertEquals(768,edge)
            }
            assertEquals(1,native)
            assertEquals(0,reset)
            assertFalse(gate.available)
            val zoom = runCatching { gate.attempt(true) { error("unexpected retry") } }.exceptionOrNull()
            assertEquals(NativeEngineCode.GPU_UNAVAILABLE,(zoom as EngineException).nativeEngineCode)
        }
    }

    @Test fun wrongEnvelopeNeverEnablesFallbackAndOtherFailuresPropagate() = runBlocking {
        val gate = RefinedGpuGate()
        for ((key,value) in listOf("operation" to "export", "stage" to "commit_output", "schemaVersion" to 2,
            "ok" to "false", "outputValid" to true, "outputValid" to "false", "code" to "GPU_COMPLETION_UNCERTAIN",
            "code" to "GPU_EXECUTION_FAILED", "code" to "CANCELLED")) {
            val result = refusal().put(key,value)
            gate.checkRefinedResult(result)
            result.remove(key)
            gate.checkRefinedResult(result)
        }
        for (problem in listOf(EngineException(EngineFailure.UNAVAILABLE),EngineException(EngineFailure.GPU_COMPLETION_UNCERTAIN),
            EngineException(EngineFailure.CANCELLED), CancellationException(), UnsatisfiedLinkError())) {
            assertSame(problem,runCatching { gate.attempt<Int>(false) { throw problem } }.exceptionOrNull())
        }
        assertTrue(gate.available)
    }

    @Test fun memoryMissIsTransientAndZoomCannotReturnAnUpscaledFrame() = runBlocking {
        val gate = RefinedGpuGate()
        assertNull(gate.attempt<Int>(false) { throw EngineException(EngineFailure.BUDGET) })
        assertEquals(1536,gate.attempt(false) { 1536 })
        assertEquals(3072,gate.attempt(true) { 3072 })
        val failed = runCatching { gate.attempt(true) { gate.checkRefinedResult(refusal()); 2048 } }.exceptionOrNull()
        assertEquals(EngineFailure.UNAVAILABLE,(failed as EngineException).failure)
        assertFalse(gate.available)
    }

    @Test fun cancelAndCleanupFailureCannotFallThroughToAnotherRender() = runBlocking {
        val gate = RefinedGpuGate()
        val problem = runCatching {
            gate.attempt(false) {
                try { gate.checkRefinedResult(refusal()) }
                catch (e: Exception) { e.addSuppressed(IllegalStateException()); throw e }
                1536
            }
        }.exceptionOrNull()
        assertTrue(problem is RefinedGpuGate.Refused)
        assertTrue(gate.available)
        val failedRetirement = RefinedGpuGate()
        val cleanup = IllegalStateException()
        val failed = runCatching {
            failedRetirement.attempt(false, { throw cleanup }) {
                failedRetirement.checkRefinedResult(refusal())
                1536
            }
        }.exceptionOrNull()
        assertSame(cleanup,failed)
        var resumed = false
        val job = launch {
            gate.attempt(false) { cancel(); gate.checkRefinedResult(refusal()); 1536 }
            resumed = true
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(resumed)
    }
}
