package dev.filmroom.effects

import dev.filmroom.diagnostics.*
import android.content.Context
import android.graphics.Bitmap
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.engine.NativeWorkUnavailable
import dev.filmroom.export.ExportJob
import dev.filmroom.livephoto.core.SdkLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlin.math.ceil

/** Export owns these bitmaps; preview textures/bitmaps are never reused as export inputs. */
internal class EffectExportImages : AutoCloseable {
    lateinit var source: Bitmap; private set
    lateinit var result: Bitmap; private set
    lateinit var requested: EffectExportSize; private set
    var sizeLimit: Int = 0; private set
    private val owned = mutableListOf<Bitmap>()
    private var reservation: AutoCloseable? = null

    suspend fun load(context:Context, kind:EffectKind, sourceUri:String?, resultUri:String,
             quality:EffectExportQuality, live:Boolean=false, composition:EffectSourceComposition?=null, correlationId:Long=EffectCorrelation.next(), parentCorrelationId:Long?=null, sourceRecord:ExportJob?=null,
             maxLongEdge: Int = Int.MAX_VALUE, cancelled:()->Boolean) = EffectExportLog.trace(EffectExportScope.INPUT_DECODE,correlationId,parentCorrelationId) { log ->
        fun checkCancel(){if(cancelled())throw CancellationException("Image decode cancelled")}
        checkCancel()
        log.record(EffectExportDiagnosticInfo(log.scope,EffectExportEvent.INPUT_FORMAT,parentCorrelationId=parentCorrelationId,inputFormat=dev.filmroom.io.formats.PhotoFormat.UNKNOWN))
        checkCancel()
        val decoder = EffectImageDecoder(context, correlationId, cancelled, sourceRecord=sourceRecord, preferNativeRaw=true)
        var loaded = false
        try {
            log.phase(EffectExportStep.IMAGE_BOUNDS)
            val bounds = readBounds(decoder, kind, sourceUri, resultUri, composition, ::checkCancel) { source, mime ->
                log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.INPUT_FORMAT,
                    step=if (source) EffectExportStep.DECODE_SOURCE else EffectExportStep.DECODE_RESULT,
                    inputFormat=EffectInputFormat.fromDecodedHeader(mime)))
            }
            val output = bounds.result
            val input = bounds.source
            val composed = bounds.composedSource ?: output
            val originalUri = if (kind == EffectKind.LIGHT_TABLE) null else requireNotNull(sourceUri)
            requested = bounds.requested(kind, quality)
            suspend fun read(uri: String, edge: Int): Bitmap {
                checkCancel()
                val bitmap = decoder.read(uri, edge, allowRawFallback=uri != resultUri)
                owned.add(bitmap)
                checkCancel()
                return bitmap
            }

            NativeWorkReservations.preemptIdle()
            var hadCandidate = false
            var decodeFailure: Throwable? = null
            var retryLimit = maxLongEdge
            val maxPixels = if (live) SdkLimits.MAX_JPEG_PIXELS else Long.MAX_VALUE
            for (canvas in EffectVideoExporter.supportedInputSizes(requested, maxLongEdge, maxPixels, ::checkCancel)) {
                checkCancel()
                if (canvas.longEdge > retryLimit) continue
                hadCandidate = true
                val resultScale = EffectExportResolution.imageScale(kind, canvas, output, output)
                val sourceScale = EffectExportResolution.imageScale(kind, canvas, output, composed)
                val resultEdge = decodeEdge(output.longEdge, resultScale, canvas.longEdge, persistentPreview=false)
                val sourceEdge = input?.let { decodeEdge(it.longEdge, sourceScale, canvas.longEdge,
                    decoder.usesPersistentPreview(requireNotNull(originalUri))) }
                val sourceSize = input?.limitedTo(requireNotNull(sourceEdge))
                val composedSize = sourceSize?.let { composition?.size(it.width, it.height) }
                val bytes = EffectExportMemory.peakBytes(canvas, output.limitedTo(resultEdge), sourceSize, composedSize, live)
                val memory = NativeWorkReservations.snapshot(context)
                reservation = try {
                    if (bytes > NativeWorkReservations.MAX_ESTIMATE_BYTES) null else NativeWorkReservations.retain(bytes, { memory })
                }
                catch (_: NativeWorkUnavailable) { null }
                log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.DECODE_BUDGET,
                    if (reservation == null) EffectExportReason.DECODE_MEMORY_BUDGET else EffectExportReason.NONE,
                    requestedWidth=requested.width, requestedHeight=requested.height, width=canvas.width, height=canvas.height,
                    sourceWidth=input?.width, sourceHeight=input?.height, resultWidth=output.width, resultHeight=output.height,
                    budgetEdge=canvas.longEdge, bytes=bytes, systemAvailableBytes=memory.availableBytes,
                    systemThresholdBytes=memory.thresholdBytes))
                if (reservation == null) continue
                try {
                    log.phase(EffectExportStep.DECODE_RESULT)
                    result = read(resultUri, resultEdge)
                    source = if (originalUri == null) result else {
                        log.phase(EffectExportStep.DECODE_SOURCE)
                        val raw = read(originalUri, requireNotNull(sourceEdge))
                        log.phase(EffectExportStep.COMPOSE_SOURCE)
                        val transformed = composition?.applyForExport(raw, ::checkCancel) ?: raw
                        if (transformed !== raw) {
                            owned.add(transformed)
                            owned.remove(raw)
                            raw.recycle()
                        }
                        transformed
                    }
                } catch (error: Throwable) {
                    if (error !is OutOfMemoryError && error !is NativeWorkUnavailable) throw error
                    val reason = if (error is OutOfMemoryError) EffectExportReason.OUT_OF_MEMORY else EffectExportReason.DECODE_MEMORY_BUDGET
                    log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.ATTEMPT_FAILED,
                        reason, log.step, width=canvas.width, height=canvas.height))
                    close()
                    retryLimit = EffectExportResolution.nextSmallerSize(canvas)?.longEdge ?: throw error
                    decodeFailure = error
                    continue
                }
                sizeLimit = canvas.longEdge
                log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.INPUT_DECODED,
                    sourceWidth=source.width, sourceHeight=source.height, resultWidth=result.width, resultHeight=result.height,
                    requestedWidth=requested.width, requestedHeight=requested.height, budgetEdge=sizeLimit))
                loaded = true
                return@trace
            }
            decodeFailure?.let { throw it }
            if (hadCandidate) throw NativeWorkUnavailable()
            throw IOException("No usable H.264 export size on this device")
        } finally {
            try { decoder.close() } finally { if (!loaded) close() }
        }
    }

    override fun close() {
        try {
            releaseBitmaps()
        } finally {
            reservation?.close()
            reservation = null
        }
    }

    internal fun releaseBitmaps() {
        owned.forEach { if (!it.isRecycled) it.recycle() }
        owned.clear()
    }

    companion object {
        private suspend fun readBounds(decoder: EffectImageDecoder, kind: EffectKind, sourceUri: String?,
                                       resultUri: String, composition: EffectSourceComposition?,
                                       checkActive: () -> Unit,
                                       report: (Boolean, String) -> Unit = { _, _ -> }): EffectExportBounds {
            suspend fun bounds(uri: String): EffectExportSize {
                checkActive()
                val source = uri != resultUri
                return decoder.bounds(uri, allowRawFallback=source) { report(source, it) }
            }
            val result = bounds(resultUri)
            val source = if (kind == EffectKind.LIGHT_TABLE) null else bounds(requireNotNull(sourceUri))
            return EffectExportBounds(source, result, source?.let { composition?.size(it.width, it.height) ?: it })
        }

        internal suspend fun exportOptions(context: Context, kind: EffectKind, sourceUri: String?, resultUri: String,
                                           live: Boolean, composition: EffectSourceComposition?,
                                           sourceRecord: ExportJob?): List<EffectExportOption> {
            val coroutine = currentCoroutineContext()
            val bounds = EffectImageDecoder(context, sourceRecord=sourceRecord, preferNativeRaw=true).use { decoder ->
                readBounds(decoder, kind, sourceUri, resultUri, composition, checkActive={ coroutine.ensureActive() })
            }
            return EffectVideoExporter.exportOptions(kind, bounds, live) { coroutine.ensureActive() }
        }

        /** A saved preview is already downsampled. Do not shrink it a second time by the
         * full-size result's scale; retain available detail within the same decode budget. */
        internal fun decodeEdge(availableEdge:Int, scale:Double, canvasEdge:Int, persistentPreview:Boolean):Int =
            (if (persistentPreview) minOf(availableEdge, canvasEdge) else ceil(availableEdge * scale).toInt())
                .coerceIn(1, availableEdge)
    }
}
