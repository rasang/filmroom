package dev.filmroom.engine

import dev.filmroom.diagnostics.NativeEngineCode
import dev.filmroom.diagnostics.NativeEngineStage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Mirrors the native process-wide OnceLock. Only a confirmed, terminal refusal of
 * the GPU-only tier skips future attempts. Normal previews still use the native
 * backend selector, completion guard, and a fresh memory admission. */
internal class RefinedGpuGate {
    @Volatile private var refusedAt: NativeEngineStage? = null
    val available get() = refusedAt == null

    internal class Refused(val stage: NativeEngineStage) : Exception()

    fun checkRefinedResult(result: JSONObject) {
        if (result.opt("ok") != false || result.opt("outputValid") != false ||
            result.opt("schemaVersion") != 1 || result.opt("operation") != "preview" ||
            result.opt("code") != "GPU_UNAVAILABLE") return
        val stage = when (result.opt("stage")) {
            "validate_bitmaps" -> NativeEngineStage.VALIDATE_BITMAPS
            "validate_buffers" -> NativeEngineStage.VALIDATE_BUFFERS
            "render_pipeline" -> NativeEngineStage.RENDER_PIPELINE
            else -> return
        }
        throw Refused(stage)
    }

    suspend fun <T : Any> attempt(zoom: Boolean, retireRefined: () -> Unit = {}, render: suspend () -> T): T? {
        currentCoroutineContext().ensureActive()
        val previous = refusedAt
        if (previous == null) {
            try {
                return render()
            } catch (e: Refused) {
                if (e.suppressed.isNotEmpty()) throw e
                refusedAt = e.stage
            } catch (e: EngineException) {
                if (zoom || e.failure != EngineFailure.BUDGET || e.suppressed.isNotEmpty()) throw e
            }
        }
        // The source pin, bitmap and reservation have unwound. Retire only
        // GPU-only leases on this handle, including after a sibling engine's
        // refusal. An unacknowledged retirement must stop the fallback.
        if (!available) retireRefined()
        currentCoroutineContext().ensureActive()
        if (zoom) throw EngineException(EngineFailure.UNAVAILABLE, NativeEngineCode.GPU_UNAVAILABLE, refusedAt)
        return null
    }
}

internal val processRefinedGpu = RefinedGpuGate()
