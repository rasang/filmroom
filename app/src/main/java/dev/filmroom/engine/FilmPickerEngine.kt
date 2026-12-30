package dev.filmroom.engine

import android.content.Context
import android.graphics.Bitmap
import dev.filmroom.io.LinearPreview
import dev.filmroom.io.LinearRgb
import dev.filmroom.io.LinearSpool
import dev.filmroom.io.PhotoLimits
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Render serially off Main. A null result means yield and wait cancellably before retrying. */
internal interface FilmPickerRefiner {
    fun meter(method: String): PreviewMeteringResult?
    suspend fun awaitMeter(method: String): PreviewMeteringResult? = null
    suspend fun render(params: EditorState): Bitmap?
    suspend fun awaitReady(backoffMs: Long) = delay(backoffMs)
    fun interrupt()
}

/** The editor owns the full-photo meter. Never re-meter a crop or evict either RAW preview tier. */
internal class FilmPickerEngine(
    private val context: Context,
    private val photo: PhotoSource,
    private val original: Bitmap,
) : FilmPickerRefiner {
    private var input: LinearPreview? = null
    private var revision: String? = null
    @Volatile private var active: Request? = null
    @Volatile private var retry: PickerRetrySignal.Ticket? = null

    override fun meter(method: String) = photo.previewMetering.peek(method)?.takeIf {
        it.sourceRevision == photo.previewSourceRevision() && it.method == method
    }

    override suspend fun awaitMeter(method: String): PreviewMeteringResult {
        while (true) {
            val ticket = photo.previewMetering.published.ticket()
            meter(method)?.let { return it }
            ticket.awaitChange()
        }
    }

    override fun interrupt() { active?.cancel() }

    override suspend fun awaitReady(backoffMs: Long) {
        // Installation locks and Android memory pressure have no completion event.
        retry?.await(backoffMs) ?: delay(backoffMs)
    }

    // A fresh handle per stock isolates cancellation, pipeline state and cache retirement.
    // Nothing native survives its idle reservation. A late preemption only targets this request.
    private class Request {
        @Volatile var cancelled = false
        @Volatile var handle = 0L
        fun cancel() {
            cancelled = true
            val id = handle
            // nativeCancel takes native locks. Never make touch dispatch wait for them.
            if (id != 0L) Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                NativeFilmBridge.nativeCancel(id)
            }
        }
    }

    override suspend fun render(params: EditorState): Bitmap? {
        val job = currentCoroutineContext()
        job.ensureActive()
        retry = null
        val idle = NativeWorkReservations.idleChanges.ticket()
        if (ExportWorkAdmissions.prewarmBlocked) {
            retry = idle
            return null
        }
        val data = VersionedEngineAssets.preparedForPrewarm() ?: return null
        val stamp = photo.previewSourceRevision()
        check(revision == null || stamp == revision)
        val metering = if (params.autoExposure) {
            val published = photo.previewMetering.published.ticket()
            meter(params.metering) ?: run {
                retry = published
                return null
            }
        } else null
        val memory = NativeWorkReservations.snapshot(context)
        val budget = NativeMemoryPolicy.chooseBudgetMiB(memory.availableBytes, memory.thresholdBytes, memory.lowMemory)
            ?: return null
        val request = Request()
        var rendered: Bitmap? = null
        active = request
        try {
            NativeWorkReservations.tryRunIdle(
                NativeWorkReservations.previewEstimate(EDGE, EDGE), { memory }, request::cancel,
                minimumSpareBytes=NativeWorkReservations.quickAdmissionBytes()
            ) {
                job.ensureActive()
                if (request.cancelled) return@tryRunIdle
                val source = input ?: prepareInput().also {
                    job.ensureActive()
                    check(photo.previewSourceRevision() == stamp)
                    input = it
                    revision = stamp
                }
                val json = pickerParameters(params, metering, budget)
                job.ensureActive()
                if (request.cancelled) return@tryRunIdle
                val handle = NativeFilmBridge.nativeCreate(data.absolutePath)
                check(handle != 0L)
                request.handle = handle
                try {
                    job.ensureActive()
                    if (!request.cancelled) rendered = renderOne(request, source, json)
                } finally {
                    request.handle = 0L
                    NativeFilmBridge.nativeDestroy(handle)
                }
            }
            job.ensureActive()
            if (request.cancelled || rendered == null) {
                retry = idle
                return null
            }
            check(photo.previewSourceRevision() == stamp)
            return rendered.also { rendered = null }
        } finally {
            rendered?.recycle()
            active = null
        }
    }

    private fun renderOne(request: Request, source: LinearPreview, json: String): Bitmap? {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        var delivered = false
        try {
            val result = NativeFilmBridge.nativeRenderPickerLinearBitmap(
                request.handle, source.buffer(), output, source.width, source.height, json
            )
            if (request.cancelled) return null
            check(PreviewNativeContract.outputMatches(JSONObject(result), source.width, source.height))
            delivered = true
            return output
        } finally {
            if (!delivered) output.recycle()
        }
    }

    private suspend fun prepareInput(): LinearPreview {
        val job = currentCoroutineContext()
        photo.linearFile?.let { file ->
            return photo.retainDetailSource().use {
                LinearSpool.linearPreview(file, photo.originalWidth, photo.originalHeight, EDGE, job)
            }
        }
        val (w, h) = PhotoLimits.fit(original.width, original.height, EDGE)
        val small = Bitmap.createScaledBitmap(original, w, h, true)
        try {
            val pixels = IntArray(w * h)
            small.getPixels(pixels, 0, w, 0, 0, w, h)
            val data = ByteBuffer.allocateDirect(w * h * 12).order(ByteOrder.nativeOrder())
            val linear = LinearRgb.srgb8ToLinear
            for (c in pixels) {
                data.putFloat(linear[c ushr 16 and 255])
                data.putFloat(linear[c ushr 8 and 255])
                data.putFloat(linear[c and 255])
            }
            data.rewind()
            return LinearPreview(w, h, data)
        } finally {
            if (small !== original) small.recycle()
        }
    }

    companion object {
        const val EDGE = 192
    }
}

/** Keep the real camera, film, development, print and scan controls. The grid has no presentation
 * layer, and pixel-sized grain, sharpening and scanner blur are misleading at thumbnail scale. */
internal fun pickerParameters(params: EditorState, meter: PreviewMeteringResult?, budget: Int): String {
    require(if (params.autoExposure) meter?.method == params.metering else meter == null)
    return JSONObject(params.json(includePresentation = false))
        .put("memoryBudgetMiB", budget)
        .put("useGpu", false)
        .put("grainAmount", 0)
        .put("scanSharpenAmount", 0)
        .put("scanBlur", 0)
        .apply { if (meter != null) put("previewMetering", meter.json()) }
        .toString()
}
