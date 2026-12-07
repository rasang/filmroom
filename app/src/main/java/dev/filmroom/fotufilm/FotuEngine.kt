package dev.filmroom.fotufilm

import android.content.Context
import android.graphics.Bitmap
import dev.filmroom.OperationTrace
import dev.filmroom.diagnostics.FotuVulkanOperation
import dev.filmroom.diagnostics.NativeEngineCode
import dev.filmroom.diagnostics.NativeEngineStage
import dev.filmroom.diagnostics.NativePhase
import dev.filmroom.diagnostics.PreviewFailureStage
import dev.filmroom.engine.EngineException
import dev.filmroom.engine.EngineFailure
import dev.filmroom.engine.EngineProgress
import dev.filmroom.engine.NativeExportPlan
import dev.filmroom.io.LinearPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

internal object NativeFotu {
    val loaded = try {
        System.loadLibrary("filmroom_fotufilm")
        true
    } catch (_: LinkageError) {
        false
    }

    external fun nativeBackend(): Int
    external fun nativeCreate(): Long
    external fun nativeDestroy(work: Long)
    external fun nativeCancel(work: Long)
    external fun nativeRows(work: Long): Int
    external fun nativeVulkanDetail(work: Long): Long
    external fun nativeBitmap(
        work: Long, bitmap: Bitmap?, linear: ByteBuffer?, output: Bitmap, width: Int, height: Int,
        strength: Float, options: Array<String>,
    ): Int
    external fun nativeSpool(
        work: Long, input: String, output: String, width: Int, height: Int,
        strength: Float, options: Array<String>,
    ): Int
}

internal class FotuEngine(private val context: Context) {
    private val handleLock = Any()
    private var activeHandle = 0L

    fun cancel() = synchronized(handleLock) {
        if (activeHandle != 0L) NativeFotu.nativeCancel(activeHandle)
    }

    fun plan(width: Int, height: Int): NativeExportPlan {
        val pixels = width.toLong() * height
        if (width !in 1..30000 || height !in 1..30000 || pixels > 150_000_000L) {
            throw EngineException(EngineFailure.IMAGE_SIZE)
        }
        val spool = pixels * 12
        return NativeExportPlan(width, height, spool, spool, 0, spool * 2, workingBytes(width, height))
    }

    suspend fun bitmap(
        source: Bitmap?, linear: LinearPreview?, settings: FotuSettings, width: Int, height: Int,
        trace: OperationTrace? = null,
    ): Bitmap = withContext(Dispatchers.IO) {
        check((source == null) != (linear == null))
        trace?.previewStage(PreviewFailureStage.BITMAP_ALLOCATION)
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var delivered = false
        val rgba = source?.takeUnless { it.config == Bitmap.Config.ARGB_8888 }?.copy(Bitmap.Config.ARGB_8888, false)
        try {
            work(settings, height, trace = trace) { handle, args ->
                NativeFotu.nativeBitmap(handle, rgba ?: source, linear?.buffer(), output,
                    width, height, settings.value("strength"), args)
            }
            currentCoroutineContext().ensureActive()
            delivered = true
            output
        } finally {
            rgba?.recycle()
            if (!delivered) output.recycle()
        }
    }

    suspend fun spool(
        input: File, output: File, width: Int, height: Int, settings: FotuSettings,
        progress: ((EngineProgress) -> Unit)?,
    ) {
        work(settings, height, progress) { handle, args ->
            NativeFotu.nativeSpool(handle, input.path, output.path, width, height, settings.value("strength"), args)
        }
    }

    private suspend fun work(
        settings: FotuSettings, height: Int, progress: ((EngineProgress) -> Unit)? = null,
        trace: OperationTrace? = null,
        run: (Long, Array<String>) -> Int,
    ) = withContext(Dispatchers.IO) {
        serial.withLock {
            trace?.previewStage(PreviewFailureStage.LOAD_ENGINE)
            if (!backendAvailable()) throw EngineException(EngineFailure.UNAVAILABLE)
            trace?.previewStage(PreviewFailureStage.ASSET_PREPARATION)
            val args = try {
                FotuCatalog.arguments(context, FotuAssets.prepare(context), settings)
            } catch (_: IllegalArgumentException) {
                throw EngineException(EngineFailure.PROFILE)
            } catch (_: IOException) {
                throw EngineException(EngineFailure.STORAGE)
            }
            currentCoroutineContext().ensureActive()
            trace?.previewStage(PreviewFailureStage.CREATE_HANDLE)
            val handle = NativeFotu.nativeCreate()
            if (handle == 0L) throw EngineException(EngineFailure.BUDGET)
            synchronized(handleLock) { activeHandle = handle }
            val id = ids.incrementAndGet()
            val monitor = launch {
                try {
                    var previous = -1
                    while (isActive) {
                        val rows = synchronized(handleLock) {
                            if (activeHandle != handle) return@launch
                            NativeFotu.nativeRows(handle)
                        }
                        if (rows != previous) {
                            progress?.invoke(EngineProgress(id, 1, NativePhase.GPU_BANDED_CHAIN, rows.toLong(), height.toLong()))
                            previous = rows
                        }
                        delay(120)
                    }
                } finally {
                    synchronized(handleLock) {
                        if (activeHandle == handle) NativeFotu.nativeCancel(handle)
                    }
                }
            }
            try {
                trace?.previewStage(PreviewFailureStage.NATIVE_RENDER)
                val status = run(handle, args)
                currentCoroutineContext().ensureActive()
                trace?.previewStage(PreviewFailureStage.NATIVE_RESULT)
                checkStatus(handle, status)
                progress?.invoke(EngineProgress(id, 1, NativePhase.GPU_BANDED_CHAIN, height.toLong(), height.toLong()))
            } finally {
                synchronized(handleLock) {
                    activeHandle = 0
                    NativeFotu.nativeDestroy(handle)
                }
                monitor.cancel()
            }
        }
    }

    private fun checkStatus(handle: Long, status: Int) {
        if (status == 0) return
        if (status < 0) {
            // HalideRuntime.h: out_of_memory and device_malloc_failed.
            val memory = status == -11 || status == -16
            val detail = NativeFotu.nativeVulkanDetail(handle)
            val operation = FotuVulkanOperation.entries.getOrNull((detail ushr 32).toInt() and 0xff)
            throw EngineException(
                if (memory) EngineFailure.BUDGET else EngineFailure.INTERNAL,
                if (memory) NativeEngineCode.MEMORY_BUDGET_TOO_SMALL else NativeEngineCode.GPU_EXECUTION_FAILED,
                NativeEngineStage.FOTUFILM_VULKAN,
                fotuVulkanError = status,
                fotuVulkanOperation = operation,
                fotuVkResult = detail.toInt().takeIf { it in -13..-1 },
                fotuVulkanKernelId = (detail ushr 40).toInt().takeIf { it != 0 },
            )
        }
        if (status == 8) throw EngineException(
            EngineFailure.INTERNAL, NativeEngineCode.NONFINITE_OUTPUT, NativeEngineStage.FOTUFILM_VULKAN,
        )
        throw EngineException(when (status) {
            2 -> EngineFailure.PARAMETERS
            3 -> EngineFailure.CANCELLED
            4 -> EngineFailure.BUDGET
            6 -> EngineFailure.UNAVAILABLE
            7 -> EngineFailure.STORAGE
            else -> EngineFailure.INTERNAL
        })
    }

    companion object {
        // The upstream parameter preparation and Vulkan runtime share process-wide caches.
        private val serial = Mutex()
        private val ids = AtomicLong()
        private fun backendAvailable() = NativeFotu.loaded && NativeFotu.nativeBackend() == 2

        suspend fun available(context: Context): Boolean = withContext(Dispatchers.IO) {
            runCatching { FotuCatalog.stocks(context).isNotEmpty() && backendAvailable() }.getOrDefault(false)
        }

        fun workingBytes(width: Int, height: Int): Long {
            val pixels = width.toLong() * height
            val band = minOf(pixels, 2_097_152)
            return pixels * 48 + band * 64 + (32L shl 20)
        }
    }
}
