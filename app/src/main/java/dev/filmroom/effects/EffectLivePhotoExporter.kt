package dev.filmroom.effects

import dev.filmroom.diagnostics.*
import android.content.Context
import android.net.Uri
import dev.filmroom.io.PhotoMetadata
import dev.filmroom.livephoto.*
import dev.filmroom.livephoto.core.*
import dev.filmroom.livephoto.core.ErrorCode as LivePhotoErrorCode
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.util.UUID

/** Native animation -> private AVC file -> existing LivePhoto SDK packager -> MediaStore. */
object EffectLivePhotoExporter {
    private val exportLock = Mutex()
    data class Preflight(val selection: ProfileSelection) {
        val status get() = selection.status
        val deviceUnsupported get() = selection.deviceExportBlockedReason != null
        val unsupported get() = deviceUnsupported || selection.selectedProfile == null || status == SupportStatus.UNSUPPORTED
    }
    private fun request(input: Uri, gallery: String? = null, profile: LivePhotoProfile? = null, maxLongEdge: Int = 1080) = VideoToLiveRequest(
        input = input, profile = profile, durationMs = 3000, coverOffsetMs = 2900, keepAudio = true,
        maxLongEdge = maxLongEdge, allowExperimentalProfiles = true, targetGalleryPackage = gallery)

    suspend fun preflight(context: Context, gallery: String? = null, correlationId:Long=EffectCorrelation.next(),parentCorrelationId:Long?=null): Preflight = withContext(Dispatchers.IO) {
        EffectExportLog.trace(EffectExportScope.PREFLIGHT,correlationId,parentCorrelationId) { log ->
            log.phase(EffectExportStep.LIVE_RESOLVE)
            Preflight(forDirectAttempt(NormalizedLivePhotoSdk(context).resolve(request(Uri.fromFile(File(context.cacheDir, "effect-live-preflight.mp4")), gallery)))).also {
                log.record(EffectExportDiagnosticInfo(log.scope,EffectExportEvent.PREFLIGHT_RESOLVED,
                    profileIndex=it.selection.selectedProfile?.ordinal,supportIndex=it.status.ordinal))
            }
        }
    }

    /** Retain negative evidence for UI styling but permit an intentional retry with a writable format. */
    internal fun forDirectAttempt(selection: ProfileSelection): ProfileSelection =
        if (Preflight(selection).deviceUnsupported || selection.selectedProfile != null) selection else selection.copy(
            selectedProfile = selection.candidates.firstOrNull { it.profile != LivePhotoProfile.VIVO_PAIR_LEGACY }?.profile,
            reason = SelectionReason.MANUAL)

    /** Resource retries happen before publication, with fresh inputs sized for each attempt. */
    internal suspend fun export(
        context: Context, kind: EffectKind, preflight: Preflight,
        loadImages: suspend EffectExportImages.(Int) -> Unit, slow: Boolean = false,
        cancelled: () -> Boolean = { false }, onProgress: (Float) -> Unit = {},
        quality: EffectExportQuality = EffectExportQuality.ORIGINAL,
        onResolution: (EffectExportReport) -> Unit = {},
        readout: EffectCameraReadout = EffectCameraReadout(),
        motionSource: EffectMotionSource? = null, motionAudioFile: File? = null,
        photoMetadata: PhotoMetadata = PhotoMetadata.unavailable(),
        onCommitted: (ConversionResult, EffectExportSize) -> Unit = { _, _ -> }, onPrepared: (List<Uri>, List<String>) -> Unit = { _, _ -> },
        correlationId: Long = EffectCorrelation.next(), parentCorrelationId: Long? = null,
    ): ConversionResult = EffectExportLog.trace(EffectExportScope.LIVE_PHOTO, correlationId, parentCorrelationId) { log ->
        require(!preflight.deviceUnsupported) { preflight.selection.deviceExportBlockedReason.orEmpty() }
        val profile = requireNotNull(preflight.selection.selectedProfile) { "没有可生成的 Live Photo 格式" }
        log.gps(GpsDiagnosticInfo(phase=GpsDiagnosticPhase.EXPORT_SNAPSHOT, snapshot=photoMetadata.diagnosticGpsPresence))
        val captureDates = photoMetadata.livePhotoDates(System.currentTimeMillis())
        val app = context.applicationContext
        val video = File(app.cacheDir, "effect-live-${UUID.randomUUID()}.mp4")
        val images = EffectExportImages()
        val coroutine = currentCoroutineContext()
        fun checkActive() {
            coroutine.ensureActive()
            if (cancelled()) throw CancellationException("Live Photo export cancelled")
        }
        fun removePrivateVideo() {
            check(!video.exists() || video.delete()) { "Cannot remove failed private Live Photo video" }
        }

        check(exportLock.tryLock()) { "Live Photo export already running" }
        try {
            val sdk = NormalizedLivePhotoSdk(app)
            log.phase(EffectExportStep.LIVE_RECOVER)
            val recovery = sdk.recover()
            log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.RECOVERY_COMPLETE, count=recovery.failures.size))
            check(recovery.failures.isEmpty()) { "上次 Live Photo 保存尚未清理完成，请稍后重试" }
            var sizeLimit = SdkLimits.MAX_JPEG_EDGE
            var originalRequest: EffectExportSize? = null
            var retried = false
            while (true) {
                checkActive()
                val report = try {
                    withContext(Dispatchers.IO) {
                        images.loadImages(sizeLimit)
                        originalRequest = originalRequest ?: images.requested
                        var resolution: EffectExportReport? = null
                        try {
                            EffectVideoExporter.export(app, kind, images.source, images.result,
                                onProgress={ onProgress(it * .75f) },
                                cancelled={ cancelled() || !coroutine.isActive }, slow=slow, privateOutput=video,
                                quality=quality, requestedSize=images.requested, onResolution={ resolution=it },
                                readout=readout, motionSource=motionSource, motionAudioFile=motionAudioFile,
                                correlationId=correlationId, parentCorrelationId=parentCorrelationId,
                                sizeLimit=images.sizeLimit, retrySmaller=false)
                            requireNotNull(resolution)
                        } finally {
                            // Cover extraction has its own buffers. Free the source pixels first.
                            images.releaseBitmaps()
                        }
                    }
                } catch (error: EffectVideoEncodingException) {
                    checkActive()
                    val planned = EffectExportResolution.fit(images.requested.width.toDouble() / images.requested.height,
                        images.sizeLimit)
                    val next = EffectExportResolution.nextSmallerSize(planned) ?: throw error
                    withContext(Dispatchers.IO) { removePrivateVideo(); images.close() }
                    sizeLimit = next.longEdge
                    retried = true
                    continue
                }

                checkActive()
                val actualRequest = request(Uri.fromFile(video), preflight.selection.environment?.galleryPackage,
                    profile, report.actual.longEdge).copy(
                    captureDates=captureDates, captureExif=photoMetadata.livePhotoCaptureExif(),
                    captureTimeMillis=if (captureDates.original != null) photoMetadata.mediaStoreCaptureTimeMillis() else null)
                // Gallery evidence is scoped to the actual encoded dimensions.
                log.phase(EffectExportStep.LIVE_RESOLVE)
                val actualSelection = sdk.resolve(actualRequest)
                log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.PREFLIGHT_RESOLVED,
                    profileIndex=actualSelection.selectedProfile?.ordinal, supportIndex=actualSelection.status.ordinal))
                val saved = try {
                    log.phase(EffectExportStep.LIVE_PROBE)
                    sdk.convert(actualRequest, actualSelection, cancelled, onPrepared=onPrepared) {
                        if (it.stage == ConversionStage.COMPLETE) {
                            log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.LIVE_COMMITTED,
                                step=EffectExportStep.LIVE_PUBLISH, elapsedMs=log.elapsed()))
                        }
                        log.phase(when (it.stage) {
                            ConversionStage.PROBING -> EffectExportStep.LIVE_PROBE
                            ConversionStage.EXTRACTING_COVER -> EffectExportStep.COVER
                            ConversionStage.PACKAGING -> EffectExportStep.LIVE_PACKAGE
                            ConversionStage.VERIFYING -> EffectExportStep.LIVE_VERIFY
                            ConversionStage.PUBLISHING -> EffectExportStep.LIVE_PUBLISH
                            else -> log.step
                        })
                        onProgress(when (it.stage) {
                            ConversionStage.PROBING -> .76f
                            ConversionStage.EXTRACTING_COVER -> .80f
                            ConversionStage.PACKAGING -> .85f
                            ConversionStage.VERIFYING -> .90f
                            ConversionStage.PUBLISHING -> .95f
                            ConversionStage.COMPLETE -> 1f
                            else -> .75f
                        })
                    }
                } catch (error: Throwable) {
                    if (!canRetryCover(error, log.step)) throw error
                    checkActive()
                    val next = EffectExportResolution.nextSmallerSize(report.actual)
                    log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.COVER_RETRY,
                        if (next == null) EffectExportReason.COVER_RETRY_EXHAUSTED else EffectExportReason.COVER_DECODE_FAILED,
                        log.step, requestedWidth=report.actual.width, requestedHeight=report.actual.height,
                        width=next?.width, height=next?.height))
                    if (next == null) throw error
                    withContext(Dispatchers.IO) { removePrivateVideo(); images.close() }
                    sizeLimit = next.longEdge
                    retried = true
                    continue
                }

                onCommitted(saved, report.actual)
                saved.publishedUris.firstOrNull()?.let { imageUri ->
                    withContext(NonCancellable) { withContext(Dispatchers.IO) {
                        runCatching { log.gps(photoMetadata.gpsReadback { app.contentResolver.openInputStream(imageUri)?.use(PhotoMetadata::readCaptureMetadata) }) }
                    } }
                }
                val requested = requireNotNull(originalRequest)
                log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.LIVE_SAVED,
                    requestedWidth=requested.width, requestedHeight=requested.height,
                    width=report.actual.width, height=report.actual.height))
                runCatching { onResolution(report.copy(requested=requested, fallback=report.fallback || retried)) }
                return@trace saved
            }
            error("Unreachable Live export loop completion")
        } finally {
            try {
                withContext(NonCancellable) { withContext(Dispatchers.IO) {
                    try {
                        if (video.exists() && !video.delete()) {
                            log.record(EffectExportDiagnosticInfo(log.scope, EffectExportEvent.CLEANUP_FAILED))
                        }
                    } finally { images.close() }
                } }
            } finally { exportLock.unlock() }
        }
    }

    internal fun canRetryCover(error: Throwable, step: EffectExportStep): Boolean = when (step) {
        EffectExportStep.COVER, EffectExportStep.LIVE_PACKAGE -> when (error) {
            is CoverDecodeException, is OutOfMemoryError -> true
            is LivePhotoException -> error.code == LivePhotoErrorCode.COVER_FAILED || error.code == LivePhotoErrorCode.RESOURCE_LIMIT
            else -> false
        }
        else -> false
    }

    suspend fun confirmGalleryResult(context: Context, result: ConversionResult, supported: Boolean) =
        NormalizedLivePhotoSdk(context).compatibility.recordGalleryResult(result,
            if (supported) SupportStatus.SUPPORTED else SupportStatus.UNSUPPORTED)
}
