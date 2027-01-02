package dev.filmroom.io

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import dev.filmroom.BatchSessionStore
import dev.filmroom.FilmroomApplication
import dev.filmroom.lifecycle.StartupRecoveryGate
import dev.filmroom.diagnostics.SessionRecoveryInfo
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import dev.filmroom.io.importing.*
import dev.filmroom.codec.PhotoCodecs
import dev.filmroom.OperationTrace
import dev.filmroom.diagnostics.Operation
import dev.filmroom.diagnostics.Stage
import dev.filmroom.diagnostics.SafeInfo
import dev.filmroom.diagnostics.MetadataIssue
import dev.filmroom.diagnostics.MetadataField
import dev.filmroom.diagnostics.MetadataIssueReason
import dev.filmroom.diagnostics.MetadataIssuePhase
import dev.filmroom.diagnostics.Diagnostics
import dev.filmroom.diagnostics.ImportDiagnosticInfo
import dev.filmroom.diagnostics.ImportOrigin
import dev.filmroom.diagnostics.ImportPhase
import dev.filmroom.diagnostics.ImportStageTime
import dev.filmroom.diagnostics.ImportTiming
import dev.filmroom.diagnostics.GpsDiagnosticInfo
import dev.filmroom.diagnostics.GpsDiagnosticPhase
import dev.filmroom.diagnostics.ImportRoute
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private fun deviceCodecs(context:Context):PhotoCodecs {
    val app=context.applicationContext
    return PhotoCodecs(app.cacheDir,exportJobsRoot=File(app.filesDir,"export-jobs"),memorySnapshot={dev.filmroom.engine.NativeWorkReservations.snapshot(app)},memoryBudgetMiB={
        val manager=app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val memory=android.app.ActivityManager.MemoryInfo();manager.getMemoryInfo(memory)
        runCatching { dev.filmroom.diagnostics.ImportObservation.current()?.budgetSnapshot=dev.filmroom.engine.NativeMemorySnapshot(memory.availMem,memory.threshold,memory.lowMemory) }
        dev.filmroom.engine.NativeMemoryPolicy.chooseBudgetMiB(memory.availMem,memory.threshold,memory.lowMemory) ?: 0
    },rawBatchPreference={dev.filmroom.model.RawBatchPreferences(app).mode})
}

/** Only tiny linear grids may outlive a parked photo. Keys contain a process-local
 * generation, never the PhotoSource or the editor. Three 512² RGB grids use at most 9 MiB. */
internal object ParkedPreviewGrids {
    private val grids=LinkedHashMap<String,Pair<Int,LinearPreview>>()
    @Synchronized fun put(key:String, value:Pair<Int,LinearPreview>) {
        if(value.first !in 1..512 || value.second.buffer().capacity()>512*512*12)return
        grids.remove(key)
        grids[key]=value
        if(grids.size>3)grids.remove(grids.keys.first())
    }
    @Synchronized fun take(key:String,edge:Int)=grids[key]?.takeIf { it.first==edge }?.also { grids.remove(key) }
    @Synchronized fun forget(key:String) { grids.remove(key) }
    @Synchronized fun clear() { grids.clear() }
}

/** An app-private copy: selection permissions are not needed for later decoding. */
class PhotoSource internal constructor(
    internal val localFile: File,
    val name: String,
    val mimeType: String,
    /** Display-oriented dimensions; EXIF/container transforms are applied once by the input route. */
    val originalWidth: Int,
    val originalHeight: Int,
    val encodedBytes: Long,
    /** Alpha-bearing sources are composited onto white before the RGB-only engine. */
    val alphaCompositedOnWhite: Boolean = false,
    internal val linearFile: File? = null,
    developmentWarning: String? = null,
    val photoMetadata: PhotoMetadata = PhotoMetadata.unavailable(),
    private val developmentMessages:List<dev.filmroom.i18n.UiMessage>? = null,
    internal val rawProfileCorrections: Boolean? = null,
) {
    val isRawSource: Boolean get() = rawProfileCorrections != null
    /** Original provider locator for future use only; not a persistent access grant. */
    var originalUri: String? = null
        private set
    internal fun rememberOriginalUri(value: String?) { originalUri = OriginalPhotoUri.sanitize(value) }
    // Editor-only identity. Never serialize these as an export identity or a diagnostic field.
    internal var sessionSha: String? = null
    @Volatile internal var sessionStamp: String? = null
    internal var sessionSpoolStamp: String? = null
    @Volatile internal var sessionPin: File? = null
    internal var imprintTime: String? = null
    internal fun sessionIdentity(sha: String?, pin: File?, modified: String?) {
        sessionSha = sha
        sessionPin = pin
        imprintTime = modified
        sessionStamp = if (pin == null) null else SessionOriginals.stamp(localFile)
        sessionSpoolStamp = if (sha == null) null else linearFile?.let(SessionOriginals::stamp)
    }
    private val legacyDevelopmentWarning=developmentWarning
    /** Source facts are retained; visible wording follows the current app language without re-decoding. */
    val developmentWarning:String? get()=developmentMessages?.mapNotNull{it.render()}?.takeIf{it.isNotEmpty()}?.joinToString("\n") ?: legacyDevelopmentWarning
    private val previewSnapshotGeneration=UUID.randomUUID().toString()
    /** Process-local owned snapshot, never a persistent/content-addressed/export identity. */
    internal fun previewSourceRevision():String {
        val file=linearFile ?: localFile
        return "$previewSnapshotGeneration:${file.length()}:${file.lastModified()}"
    }
    @Volatile internal var originalReuse=dev.filmroom.engine.OriginalReuseOwner()
        private set
    @Volatile internal var detailGridCache=DetailGridCache()
        private set
    @Volatile internal var originalGridCache=DetailGridCache(original=true)
        private set
    private fun releaseDetailCaches(){
        ParkedPreviewGrids.forget(previewSnapshotGeneration)
        try{detailGridCache.close()}finally{try{originalGridCache.close()}finally{originalReuse.close()}}
    }
    internal val previewMetering=dev.filmroom.engine.PreviewMeteringCache<dev.filmroom.engine.PreviewMeteringResult>()
    private val detailLeaseLock=Any()
    private var detailReaders=0
    private var discardRequested=false
    private var variantDiscardOnly=false
    internal fun retainDetailSource():AutoCloseable=synchronized(detailLeaseLock){
        check(!discardRequested); detailReaders++
        var closed=false
        AutoCloseable { synchronized(detailLeaseLock){if(!closed){closed=true;detailReaders--;if(discardRequested && detailReaders==0){if(variantDiscardOnly)deleteVariantSpoolOnly() else deleteSourceFiles()}}} }
    }
    private fun deleteVariantSpoolOnly(){linearFile?.let(RawDevelopmentCache::delete)}
    private fun deleteSourceFiles() {
        runCatching { SessionOriginals.release(sessionPin) }
        File(localFile.path+".imprint-time").delete()
        localFile.delete()
        deleteVariantSpoolOnly()
    }
    internal fun discardVariantSpoolWhenUnused(){try{releaseDetailCaches()}finally{previewMetering.close();synchronized(detailLeaseLock){if(!discardRequested){variantDiscardOnly=true;discardRequested=true;if(detailReaders==0)deleteVariantSpoolOnly()}}}}
    internal fun discardWhenUnused(){try{releaseDetailCaches()}finally{previewMetering.close();synchronized(detailLeaseLock){variantDiscardOnly=false;discardRequested=true;if(detailReaders==0)deleteSourceFiles()}}}
    private val previewMutex=Mutex()
    private val previewCacheLock=Any()
    private var previewCacheReleased=false
    @Volatile private var cachedLinearPreview:Pair<Int,LinearPreview>?=null
    @Volatile private var previousLinearPreview:Pair<Int,LinearPreview>?=null

    /** Source-local, parameter-independent two-level cache: at most 2 × 768² RGB floats, never a full-size source.
     * Building runs off Main and cancellation cannot publish a partial buffer. The cache
     * lives only as long as this source; reset/gamut/film changes keep the original linear source.
     */
    internal suspend fun linearPreview(maxEdge:Int):LinearPreview? {
        val raw=linearFile ?: return null
        require(maxEdge in 1..dev.filmroom.engine.NativeMemoryPolicy.DETAIL_PREVIEW_EDGE)
        return previewMutex.withLock {
            currentCoroutineContext().ensureActive()
            (cachedLinearPreview?.takeIf { it.first==maxEdge } ?: previousLinearPreview?.takeIf { it.first==maxEdge })?.second ?: (ParkedPreviewGrids.take(previewSnapshotGeneration,maxEdge)?.second ?: withContext(Dispatchers.IO) {
                LinearSpool.linearPreview(raw,originalWidth,originalHeight,maxEdge,currentCoroutineContext())
            }).also {
                currentCoroutineContext().ensureActive()
                synchronized(previewCacheLock){if(!previewCacheReleased){previousLinearPreview=cachedLinearPreview;cachedLinearPreview=maxEdge to it}}
            }
        }
    }
    // The same private source can become current again. Readers that already own
    // a tile keep their leases; do not unlink the input or retain N preview grids.
    internal fun parkPreview() {
        synchronized(previewCacheLock) {
            (cachedLinearPreview?.takeIf{it.first<=512} ?: previousLinearPreview)?.let { ParkedPreviewGrids.put(previewSnapshotGeneration,it) }
            cachedLinearPreview = null
            previousLinearPreview = null
        }
        val detail = detailGridCache
        val original = originalGridCache
        val reuse = originalReuse
        detailGridCache = DetailGridCache()
        originalGridCache = DetailGridCache(original = true)
        originalReuse = dev.filmroom.engine.OriginalReuseOwner()
        try { detail.close() } finally { try { original.close() } finally { reuse.close() } }
    }

    /** Drop cache ownership, not native memory: in-flight readers keep their own references. */
    internal fun clearLinearPreview(){try{releaseDetailCaches()}finally{synchronized(previewCacheLock){previewCacheReleased=true;cachedLinearPreview=null;previousLinearPreview=null}}}

    /** Safe basename only; can be retained in private preferences for process restore. */
    val cacheKey: String get() = localFile.name
    val rawCacheKey: String? get() = linearFile?.name

    fun outputSize(maxEdge: Int = PhotoLimits.EXPORT_EDGE): PhotoLimits.Dimensions =
        PhotoLimits.fit(originalWidth, originalHeight, maxEdge)
}

/** Caller owns preview after a successful return and must not recycle it while displayed. */
data class LoadedPhoto(val source: PhotoSource, val preview: Bitmap)

enum class ExportFormat(val mimeType: String, val extension: String, val compression: Bitmap.CompressFormat?) {
    JPEG("image/jpeg", "jpg", Bitmap.CompressFormat.JPEG),
    PNG("image/png", "png", Bitmap.CompressFormat.PNG),
    TIFF16("image/tiff", "tif", null),
    ULTRA_HDR("image/jpeg", "jpg", null);

    val usesJpegQuality get() = this==JPEG || this==ULTRA_HDR
}

data class ExportResult(
    val uri: Uri,
    val displayName: String,
    val width: Int,
    val height: Int,
    val mimeType: String,
)

class PhotoException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
    val cleanupUncertain: Boolean = false,
    val codecCode: dev.filmroom.diagnostics.CodecErrorCode? = null,
    val codecStage: dev.filmroom.diagnostics.CodecStage? = null,
    val rawTechnical: dev.filmroom.diagnostics.RawTechnicalInfo? = null,
    val uiMessage:dev.filmroom.i18n.UiMessage? = null,
    val importDiagnostic: ImportDiagnosticInfo? = null,
    val codecDetail: dev.filmroom.diagnostics.CodecDiagnosticDetail? = null,
) : IOException(message, cause) {
    constructor(reason:Reason,message:dev.filmroom.i18n.UiMessage,cause:Throwable?=null,cleanupUncertain:Boolean=false,
        codecCode:dev.filmroom.diagnostics.CodecErrorCode?=null,codecStage:dev.filmroom.diagnostics.CodecStage?=null,
        rawTechnical:dev.filmroom.diagnostics.RawTechnicalInfo?=null,
        codecDetail:dev.filmroom.diagnostics.CodecDiagnosticDetail?=null):this(reason,
            message.render() ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ae173945fb80),
            cause,cleanupUncertain,codecCode,codecStage,rawTechnical,message,codecDetail=codecDetail)

    enum class Reason { UNSUPPORTED, TOO_LARGE, UNREADABLE, STORAGE, EXPORT }
}

class ExportCancellationException(cause: CancellationException) : CancellationException(
    dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b778fe908dac),
) {
    val cleanupUncertain: Boolean = true
    init { initCause(cause) }
}

data class PendingCleanupReport(val removed: Int, val preservedFinalized: Int, val unresolved: Int)

/**
 * No network APIs or source rewrites. Existing capture metadata, including authorized GPS, is retained.
 * All methods that perform IO are suspend functions on Dispatchers.IO.
 * Cancel during an uninterruptible native decode discards its eventual bitmap.
 */
class PhotoRepository internal constructor(context: Context, private val codecs:PhotoCodecs, heicImport:HeicImport?) {
    constructor(context:Context, codecs:PhotoCodecs = deviceCodecs(context)):this(context,codecs,null)
    val availableExportFormats: List<ExportFormat> get() = if(codecs.available) ExportFormat.entries else listOf(ExportFormat.PNG)
    private val importMemorySnapshot = { dev.filmroom.engine.NativeWorkReservations.snapshot(context.applicationContext) }
    private val heicImporter = heicImport ?: HeicImport({ dev.filmroom.engine.NativeWorkReservations.snapshot(context.applicationContext) })
    private val inputAdapters = PhotoInputAdapters(listOf(
        RasterInputAdapter(RasterPreviewDecoder { file, maxEdge, job ->
            var width=0;var height=0;var alpha=false
            val bitmap=decodeFile(file,maxEdge,job,onAlphaComposite={alpha=it}){w,h->width=w;height=h}
            RasterImportPreview(bitmap,width,height,alpha)
        }),
        HeicInputAdapter(heicImporter),
        RawInputAdapter(NativeRawSourceDecoder(codecs)),
    ))
    private val outputAssets = context.applicationContext.assets
    private val importContext = context.applicationContext
    private val resolver = importContext.contentResolver
    private val originals by lazy { SessionOriginals(importContext) }
    private val sourceDirectory = File(context.applicationContext.cacheDir, "photo-sources")
    private val privateRoots = arrayOf(context.applicationContext.cacheDir.canonicalFile, context.applicationContext.filesDir.canonicalFile)
    private val engineDataDirectory = File(context.applicationContext.filesDir, "engine-data").canonicalFile
    private val packageName = context.applicationContext.packageName
    private val pendingPreferences = context.applicationContext.getSharedPreferences("filmroom-pending-exports", Context.MODE_PRIVATE)

    private companion object {
        const val PENDING_KEY = "uris"
        val journalLock = Any()
        // Guards cleanup against another repository instance exporting in this process.
        val activePending: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    /**
     * Startup recovery for exact app-owned URIs journaled before writing output.
     * Never scans or deletes the user's gallery. Finalized rows are only removed
     * from the journal; they are never deleted, even after a commit-time crash.
     * Unresolved entries remain journaled so a later startup can retry them.
     */
    suspend fun cleanupPendingExports(): PendingCleanupReport = withContext(Dispatchers.IO) {
        var removed = 0
        var finalized = 0
        var unresolved = 0
        val entries = runCatching {
            synchronized(journalLock) {
                pendingPreferences.getStringSet(PENDING_KEY, emptySet()).orEmpty().toSet()
            }
        }.getOrElse { return@withContext PendingCleanupReport(0, 0, 1) }
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            if (entry in activePending) continue
            when (cleanupPendingUri(Uri.parse(entry))) {
                CleanupOutcome.REMOVED, CleanupOutcome.MISSING -> {
                    if (forgetPending(entry)) removed++ else unresolved++
                }
                CleanupOutcome.FINALIZED -> {
                    if (forgetPending(entry)) finalized++ else unresolved++
                }
                CleanupOutcome.UNRESOLVED -> unresolved++
            }
        }
        PendingCleanupReport(removed, finalized, unresolved)
    }

    // Direct repository users may start before an editor exists. Never publish an
    // input or a rebuilt spool while startup cleanup can still unlink it.
    private suspend fun awaitSourceRecovery() {
        val gate = (importContext as? FilmroomApplication)?.recoveryGate ?: return
        if (gate.state.value is StartupRecoveryGate.State.Ready) return
        val attempt = gate.awaitAttempt()
        if (attempt is StartupRecoveryGate.State.Failed) {
            throw PhotoException(PhotoException.Reason.STORAGE,
                dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_5ec95121dc94, attempt.report.failed))
        }
    }

    suspend fun import(uri: Uri, previewMaxEdge: Int = PhotoLimits.PREVIEW_EDGE,
        origin: ImportOrigin = ImportOrigin.UNKNOWN,
        profileCorrections: Boolean = true,
        onStage: suspend (ImportDiagnosticInfo) -> Unit = {}): LoadedPhoto =
        importPrivate(uri, previewMaxEdge, origin, profileCorrections, false, emptyMap(), onStage)

    internal suspend fun importEditor(uri: Uri, previewMaxEdge: Int, origin: ImportOrigin,
        profileCorrections: Boolean, matches: Map<String,BatchSessionStore.Photo>,
        onStage: suspend (ImportDiagnosticInfo) -> Unit = {}): LoadedPhoto =
        importPrivate(uri, previewMaxEdge, origin, profileCorrections, true, matches, onStage)

    private suspend fun importPrivate(uri: Uri, previewMaxEdge: Int, origin: ImportOrigin,
        profileCorrections: Boolean, editor: Boolean, matches: Map<String,BatchSessionStore.Photo>,
        onStage: suspend (ImportDiagnosticInfo) -> Unit): LoadedPhoto {
        require(previewMaxEdge in 1..PhotoLimits.MAX_DECODE_EDGE)
        var produced: LoadedPhoto? = null
        var handedOff = false
        var phase = ImportPhase.PREPARE
        val timing = ImportTiming()
        var copiedBytes = 0L
        var sourceBytes:Long?=null
        var sizeHintBytes:Long?=null
        var suffix:dev.filmroom.diagnostics.ImportSuffix?=dev.filmroom.diagnostics.ImportSuffix.UNKNOWN
        val observation=dev.filmroom.diagnostics.ImportObservation()
        var gps=GpsDiagnosticInfo()
        var format: dev.filmroom.io.formats.PhotoFormat? = null
        var route: ImportRoute? = null
        fun facts(failure: Throwable? = null) = ImportDiagnosticInfo(origin, phase, copiedBytes,
            format, route, failure?.let(::classifyImportCause),suffix,sourceBytes,sizeHintBytes,
            observation.width,observation.height,observation.memoryStage,
            if(failure?.let(::classifyImportCause)==dev.filmroom.diagnostics.ImportFailure.MEMORY_ALLOCATION && observation.memory?.failure==null)
                (observation.memory?:dev.filmroom.diagnostics.ImportMemoryInfo()).copy(failure=dev.filmroom.diagnostics.ImportMemoryFailure.JVM_ALLOCATION) else observation.memory,observation.rawFormat,gps=gps,
            rawDecodeMs=observation.rawDecodeMs,rawNativeMs=observation.rawNativeMs,rawPreviewMs=observation.rawPreviewMs,
            preparation = if (phase == ImportPhase.COMPLETE || failure != null) timing.snapshot() else emptyMap(),
            dngTiming = observation.dngTiming)
        fun enrich(error: PhotoException):PhotoException = try {
            // Best-effort terminal observation, separately named from decision-time facts.
            runCatching { importMemorySnapshot() }.getOrNull()?.let { snapshot ->
                observation.memory=(observation.memory?:dev.filmroom.diagnostics.ImportMemoryInfo()).copy(
                    failureAvailableBytes=snapshot.availableBytes,failureThresholdBytes=snapshot.thresholdBytes,failureLowMemory=snapshot.lowMemory)
            }
            PhotoException(error.reason, error.message.orEmpty(), error,
                error.cleanupUncertain, error.codecCode, error.codecStage, error.rawTechnical,
                error.uiMessage, error.importDiagnostic ?: facts(error), error.codecDetail)
        } catch(_:Throwable) { error }
        suspend fun emitStage(){
            try { timing.measure(ImportStageTime.JOURNAL) { onStage(facts()) } } catch(c:CancellationException){throw c} catch(_:Throwable){}
        }
        try {
            awaitSourceRecovery()
            val rawBatch=codecs.snapshotRawBatch()
            val result = withContext(Dispatchers.IO+rawBatch+observation) {
                val job = currentCoroutineContext()
                job.ensureActive()
                if (uri.scheme != "content") {
                    throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_075e5b2e2761))
                }
                if (!sourceDirectory.isDirectory) sourceDirectory.mkdir()
                if (!SessionOriginals.trustedDirectory(sourceDirectory)) {
                    throw PhotoException(PhotoException.Reason.STORAGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_f145e6465120))
                }
                val privateCopy = File.createTempFile("source-", ".image", sourceDirectory)
                var preview: Bitmap? = null
                var rawSpool: File? = null
                var retained = false
                var pin: File? = null
                try {
                    // Retain a content identity for the live editor even with restore off.
                    // Enabling it later must not require re-importing the selected source.
                    val settings = if (editor) dev.filmroom.model.EditorPreferences(importContext) else null
                    val digest = if (editor) SessionOriginals.digest() else null
                    val header = ByteArray(dev.filmroom.io.formats.PhotoHeaders.MAX_PREFIX_BYTES)
                    var headerSize = 0
                    val (name, sizeHint, sourceModified) = timing.measure(ImportStageTime.QUERY) {
                        SourcePhotoTime.query(resolver, uri)
                    }
                    suffix=if(name.length>=160)dev.filmroom.diagnostics.ImportSuffix.UNKNOWN else dev.filmroom.diagnostics.ImportSuffix.fromName(name)
                    sizeHintBytes=sizeHint
                    if (!PhotoLimits.hasImportSpace(sourceDirectory.usableSpace, sizeHint)) {
                        throw PhotoException(PhotoException.Reason.STORAGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_9392b8f7c99e))
                    }
                    var remainingCopyWindow = PhotoLimits.copyWindowBytes(sourceDirectory.usableSpace)
                    observation.memoryStage=dev.filmroom.diagnostics.ImportMemoryStage.SOURCE_COPY
                    phase = ImportPhase.SOURCE_OPEN
                    emitStage()
                    timing.measure(ImportStageTime.OPEN) {
                        PhotoLocationAccess.open(importContext, uri) { gps = it }
                    }?.use { input ->
                        phase = ImportPhase.PRIVATE_OPEN
                        privateCopy.outputStream().use { output ->
                            phase = ImportPhase.SOURCE_READ
                            emitStage()
                            val buffer = ByteArray(SessionOriginals.COPY_BUFFER)
                            while (true) {
                                job.ensureActive()
                                phase = ImportPhase.SOURCE_READ
                                val count = timing.measure(ImportStageTime.READ) { input.read(buffer) }
                                if (count < 0) break
                                if (count == 0) continue
                                phase = ImportPhase.COPY_ADMISSION
                                if (!PhotoLimits.acceptsCopiedBytes(copiedBytes, count)) {
                                    throw PhotoException(PhotoException.Reason.TOO_LARGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_2673ef9ba447))
                                }
                                if (count.toLong() > remainingCopyWindow) remainingCopyWindow = PhotoLimits.copyWindowBytes(sourceDirectory.usableSpace)
                                if (count.toLong() > remainingCopyWindow) {
                                    throw PhotoException(PhotoException.Reason.STORAGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_276ad5585012))
                                }
                                phase = ImportPhase.PRIVATE_WRITE
                                timing.measure(ImportStageTime.WRITE) { output.write(buffer, 0, count) }
                                if (digest != null) timing.measure(ImportStageTime.DIGEST) { digest.update(buffer, 0, count) }
                                if (headerSize < header.size) {
                                    val bytes = minOf(count, header.size - headerSize)
                                    buffer.copyInto(header, headerSize, 0, bytes)
                                    headerSize += bytes
                                }
                                copiedBytes += count
                                remainingCopyWindow -= count
                            }
                            phase = ImportPhase.PRIVATE_CLOSE
                            if (settings?.restoreLastPhoto == true)
                                timing.measure(ImportStageTime.SYNC) { output.fd.sync() }
                        }
                        phase = ImportPhase.SOURCE_CLOSE
                    } ?: throw FileNotFoundException("Photo provider returned no stream")
                    job.ensureActive()
                    sourceBytes=copiedBytes
                    val sha = digest?.let { timing.measure(ImportStageTime.DIGEST) { SessionOriginals.hex(it.digest()) } }
                    val matched = sha?.let(matches::get)
                    val modified = matched?.source?.imprintTime?.takeIf { PhotoMetadata.parseImprintDate(it) != null } ?: sourceModified
                    modified?.let { File(privateCopy.path+".imprint-time").writeText(it) }
                    observation.memoryStage=dev.filmroom.diagnostics.ImportMemoryStage.INPUT_METADATA
                    phase = ImportPhase.INPUT_PROBE
                    val loaded = loadPrivate(privateCopy, name, previewMaxEdge, job, null,
                        profileCorrections = matched?.parameters?.profileCorrections ?: profileCorrections,
                        prefetched = timing.measure(ImportStageTime.PROBE) { PhotoInputHeader(header, headerSize) },
                        importTiming = timing,
                        onInput = { header, selectedRoute ->
                            format = header.identified.format
                            route = selectedRoute
                            phase = if (selectedRoute == null) ImportPhase.INPUT_PROBE else ImportPhase.INPUT_PROCESS
                            emitStage()
                        }) { rawSpool = it }
                    gps=gps.copy(phase=GpsDiagnosticPhase.IMPORT_SNAPSHOT,input=loaded.source.photoMetadata.diagnosticGpsInput ?: loaded.source.photoMetadata.diagnosticGpsPresence,snapshot=loaded.source.photoMetadata.diagnosticGpsPresence)
                    loaded.source.rememberOriginalUri(uri.toString())
                    preview = loaded.preview
                    if (settings?.restoreLastPhoto == true && sha != null) pin = timing.measure(ImportStageTime.PROTECT) {
                        originals.protect(privateCopy, sha, job)
                    }
                    if (editor) trackIdentity(loaded.source, sha, pin, modified)
                    observation.dimensions(loaded.source.originalWidth,loaded.source.originalHeight)
                    observation.memoryStage=dev.filmroom.diagnostics.ImportMemoryStage.COMPLETE
                    phase = ImportPhase.COMPLETE
                    emitStage()
                    produced = loaded
                    retained = true
                    loaded
                } finally {
                    if (!retained) {
                        preview?.recycle()
                        runCatching { SessionOriginals.release(pin) }
                        File(privateCopy.path+".imprint-time").delete()
                        privateCopy.delete()
                        rawSpool?.let(RawDevelopmentCache::delete)
                    }
                }
            }
            handedOff = true
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: PhotoException) {
            throw enrich(e)
        } catch (e: OutOfMemoryError) {
            throw enrich(PhotoException(PhotoException.Reason.TOO_LARGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_5c2432fd4e78), e))
        } catch (e: SecurityException) {
            throw enrich(PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_a064cfbab736), e))
        } catch (e: Exception) {
            val message = if (phase == ImportPhase.SOURCE_OPEN && e is FileNotFoundException)
                dev.filmroom.R.string.import_source_unavailable else dev.filmroom.R.string.text_a428b047ad8e
            throw enrich(PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(message), e))
        } finally {
            // withContext can be cancelled after the worker produced a result but
            // before the main dispatcher delivers it. Do not leak that result.
            if (!handedOff) produced?.let { it.preview.recycle(); discard(it.source) }
        }
    }

    /** Decode the app-owned original at a stated bound, never secretly upsample it. */
    suspend fun decode(source: PhotoSource, maxEdge: Int): Bitmap {
        require(maxEdge in 1..PhotoLimits.MAX_DECODE_EDGE)
        var produced: Bitmap? = null
        var handedOff = false
        try {
            val result = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                if (!source.localFile.isFile) {
                    throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b769fd8412bb))
                }
                (source.linearFile?.let { LinearSpool.preview(it,source.originalWidth,source.originalHeight,maxEdge,currentCoroutineContext()) } ?: decodeFile(source.localFile, maxEdge, currentCoroutineContext())).also { produced = it }
            }
            handedOff = true
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: PhotoException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw PhotoException(PhotoException.Reason.TOO_LARGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_660bbeffe8d6), e)
        } catch (e: Exception) {
            throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_9c508b3acf89), e)
        } finally {
            if (!handedOff) produced?.recycle()
        }
    }

    /**
     * Reopens only a previously copied file in this app's cache directory.
     * Cache eviction is normal: the UI must ask for reimport if this fails.
     * A failed/cancelled restore never deletes the prior source.
     */
    suspend fun reopen(
        cacheKey: String,
        name: String = dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7b50017ae47e),
        previewMaxEdge: Int = PhotoLimits.PREVIEW_EDGE,
        rawCacheKey: String? = null,
        originalUri: String? = null,
        profileCorrections: Boolean = true,
    ): LoadedPhoto = reopenPrivate(cacheKey, name, previewMaxEdge, rawCacheKey, originalUri, profileCorrections)

    internal suspend fun reopenSession(snapshot: BatchSessionStore.Snapshot, item: BatchSessionStore.Photo,
        previewMaxEdge: Int, verified: (String) -> Unit = {},
        observe: (SessionRecoveryInfo) -> Unit = {}): LoadedPhoto {
        if (!snapshot.authorizes(item)) {
            observe(SessionRecoveryInfo(original = SessionRecoveryInfo.Original.INVALID_REFERENCE))
            throw SessionOriginals.Unavailable(SessionRecoveryInfo.Original.INVALID_REFERENCE)
        }
        val source = item.source
        return reopenPrivate(source.id, source.name, previewMaxEdge, source.raw, source.uri,
            item.parameters.profileCorrections, source, verified, observe)
    }

    private suspend fun reopenPrivate(cacheKey: String, name: String, previewMaxEdge: Int,
        rawCacheKey: String?, originalUri: String?, profileCorrections: Boolean,
        session: BatchSessionStore.Source? = null, verified: (String) -> Unit = {},
        observe: (SessionRecoveryInfo) -> Unit = {}): LoadedPhoto {
        require(previewMaxEdge in 1..PhotoLimits.MAX_DECODE_EDGE)
        var produced: LoadedPhoto? = null
        var regeneratedRaw: File? = null
        var handedOff = false
        try {
            awaitSourceRecovery()
            val result = withContext(Dispatchers.IO + codecs.snapshotRawBatch()) {
                val job = currentCoroutineContext()
                job.ensureActive()
                if (!BatchSessionStore.validSource(cacheKey)) {
                    throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_d408527bac5d))
                }
                val file = File(sourceDirectory, cacheKey)
                val opened = session?.let { originals.open(it, job) }
                opened?.let { verified(it.sha) }
                if (!SessionOriginals.trustedDirectory(sourceDirectory) ||
                    !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1..PhotoLimits.MAX_COMPRESSED_BYTES) {
                    throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b769fd8412bb))
                }
                val raw = rawCacheKey?.takeIf(BatchSessionStore::validSpool)?.let { File(sourceDirectory,it) }
                val state = when {
                    raw == null -> SessionRecoveryInfo.Spool.NONE
                    Files.notExists(raw.toPath(), NOFOLLOW_LINKS) -> SessionRecoveryInfo.Spool.MISSING
                    !Files.isRegularFile(raw.toPath(), NOFOLLOW_LINKS) || raw.length() == 0L ||
                        (session?.spoolStamp != null && session.spoolStamp != SessionOriginals.stamp(raw)) ->
                            SessionRecoveryInfo.Spool.INVALID
                    raw.name.startsWith("raw-") && !RawDevelopmentCache.hasRecord(raw) ->
                        SessionRecoveryInfo.Spool.MISSING_RECORD
                    else -> SessionRecoveryInfo.Spool.PRESENT
                }
                if (opened != null) observe(SessionRecoveryInfo(original = opened.original, spool = state))
                // No need to probe an obviously unusable cached RAW just to decode it again.
                // Low-level callers retain their existing strict, no-reconstruction behavior.
                val existing = if (opened != null && state != SessionRecoveryInfo.Spool.PRESENT) null else raw
                loadPrivate(file, PhotoLimits.safeDisplayName(name), previewMaxEdge, job, existing,
                    allowDecode = opened != null && raw != null, session = session,
                    profileCorrections = profileCorrections, onNewRaw = { regeneratedRaw = it }).also {
                    produced = it
                    it.source.rememberOriginalUri(originalUri)
                    if (opened != null) {
                        trackIdentity(it.source, opened.sha, opened.pin, it.source.imprintTime)
                        if (regeneratedRaw != null) observe(SessionRecoveryInfo(spool = SessionRecoveryInfo.Spool.REBUILT))
                    }
                }
            }
            handedOff = true
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionOriginals.Unavailable) {
            observe(SessionRecoveryInfo(original = e.reason))
            throw e
        } catch (e: PhotoException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw PhotoException(PhotoException.Reason.TOO_LARGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_5e9174903275), e)
        } catch (e: Exception) {
            throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_63b74410c9d6), e)
        } finally {
            if (!handedOff) {
                produced?.preview?.recycle()
                // The original RAW and borrowed old spool may still have owners.
                regeneratedRaw?.let(RawDevelopmentCache::delete)
            }
        }
    }

    /** Re-develop an already imported RAW private copy when optical profile corrections change. */
    suspend fun redevelopRaw(
        current: PhotoSource,
        profileCorrections: Boolean,
        previewMaxEdge: Int = PhotoLimits.PREVIEW_EDGE,
    ): LoadedPhoto {
        require(current.isRawSource) { "Only RAW sources can be redeveloped" }
        require(previewMaxEdge in 1..PhotoLimits.MAX_DECODE_EDGE)
        var produced: LoadedPhoto? = null
        var regeneratedRaw: File? = null
        var handedOff = false
        try {
            awaitSourceRecovery()
            val rawBatch = codecs.snapshotRawBatch()
            val result = withContext(Dispatchers.IO + rawBatch) {
                val job = currentCoroutineContext()
                job.ensureActive()
                val file = current.localFile
                if (file.canonicalFile.parentFile != sourceDirectory.canonicalFile ||
                    !file.isFile || file.length() !in 1..PhotoLimits.MAX_COMPRESSED_BYTES) {
                    throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b769fd8412bb))
                }
                loadPrivate(file, PhotoLimits.safeDisplayName(current.name), previewMaxEdge, job, null, allowDecode=true,
                    profileCorrections=profileCorrections, savedImprintTime=current.imprintTime,
                    onNewRaw={regeneratedRaw=it}).also {
                        produced = it
                        it.source.rememberOriginalUri(current.originalUri)
                        trackIdentity(it.source, current.sessionSha, current.sessionPin, it.source.imprintTime)
                    }
            }
            handedOff = true
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: PhotoException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw PhotoException(PhotoException.Reason.TOO_LARGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_5e9174903275), e)
        } catch (e: Exception) {
            throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_63b74410c9d6), e)
        } finally {
            if (!handedOff) {
                produced?.preview?.recycle()
                regeneratedRaw?.let(RawDevelopmentCache::delete)
            }
        }
    }

    private fun trackIdentity(source: PhotoSource, sha: String?, pin: File?, modified: String?) {
        source.sessionIdentity(sha, pin, modified)
        (importContext as? dev.filmroom.FilmroomApplication)?.observeSessionSource(source)
    }

    private fun readHeader(file: File, job: CoroutineContext): PhotoInputHeader {
        val header=ByteArray(dev.filmroom.io.formats.PhotoHeaders.MAX_PREFIX_BYTES)
        val count=file.inputStream().use { input ->
            var n=0
            while(n<header.size){job.ensureActive();val read=input.read(header,n,header.size-n);if(read<0)break;if(read==0)continue;n+=read}
            n
        }
        return PhotoInputHeader(header, count)
    }

    private suspend fun loadPrivate(file: File, name: String, maxEdge: Int, job: CoroutineContext,
        existingRaw: File?, allowDecode: Boolean = true, profileCorrections: Boolean = true,
        prefetched: PhotoInputHeader? = null, session: BatchSessionStore.Source? = null,
        savedImprintTime: String? = session?.imprintTime,
        importTiming: ImportTiming? = null,
        onInput: suspend (PhotoInputHeader,ImportRoute?) -> Unit = { _, _ -> },
        onNewRaw: (File) -> Unit = {}): LoadedPhoto {
        val inputHeader = prefetched ?: readHeader(file, job)
        onInput(inputHeader,null)
        // Read the original encoded file before HEIC/RAW linearization loses its metadata.
        // A recovered original can outlive the cache sidecar, including on subsequent RAW redevelopment.
        val sourceTime = savedImprintTime?.takeIf { PhotoMetadata.parseImprintDate(it) != null }
            ?: File(file.path+".imprint-time").takeIf{ Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) && it.length() in 1..64 }?.let{runCatching{it.readText()}.getOrNull()}
        fun readMetadata() = PhotoMetadata.read(file, inputHeader.isCanonCr3).withImprintFallback(sourceTime, "modified")
        val captureMetadata = importTiming?.measure(ImportStageTime.METADATA) { readMetadata() } ?: readMetadata()
        val adapter=inputAdapters.select(inputHeader)
        val route=when(adapter){is RasterInputAdapter->ImportRoute.RASTER;is RawInputAdapter->ImportRoute.RAW;is HeicInputAdapter->ImportRoute.HEIC;else->ImportRoute.OTHER}
        onInput(inputHeader,route)
        if (session != null) {
            val paired = when (adapter) {
                is RawInputAdapter -> session.raw?.startsWith("raw-source-") == true
                is HeicInputAdapter -> session.raw?.startsWith("heic-source-") == true
                else -> session.raw == null
            }
            if (!paired) throw SessionOriginals.Unavailable(SessionRecoveryInfo.Original.INVALID_REFERENCE)
        }
        return adapter.load(PhotoImportRequest(file,name,maxEdge,job,existingRaw,allowDecode,onNewRaw,sourceDirectory,captureMetadata,profileCorrections),inputHeader)
            .also { it.source.imprintTime = sourceTime }
    }

    /** Returns a NEW owned spool for standard output. Original linear-source callers may borrow linearFile separately. */
    suspend fun spoolSized(source:PhotoSource,target:File,maxEdge:Int,onProgress:(Long,Long)->Unit={_,_->}):PhotoLimits.Dimensions {
        val size=source.outputSize(maxEdge);var completed=false
        try{
            withContext(Dispatchers.IO){
                val job=currentCoroutineContext();job.ensureActive()
                privateFile(target);require(!target.exists())
                if(source.linearFile!=null)LinearSpool.resize(source.linearFile,source.originalWidth,source.originalHeight,target,size,job){done,total->onProgress(done.toLong(),total.toLong())}
                else {val bitmap=decodeFile(source.localFile,maxEdge,job);try{LinearSpool.fromBitmap(bitmap,target,job){done,total->onProgress(done.toLong(),total.toLong())}}finally{bitmap.recycle()}}
            }
            completed=true;return size
        }finally{if(!completed)target.delete()}
    }

    internal suspend fun exportLinear(file:File,width:Int,height:Int,format:ExportFormat,quality:Int=95,onCommitted:(ExportResult)->Unit={},onCleanupUncertain:()->Unit={},outputColorSpace:String="sRGB",onPrepared:(ExportResult)->Unit={},photoMetadata:PhotoMetadata=PhotoMetadata.unavailable(),exportMillis:Long=System.currentTimeMillis(),onEncodedPayload:suspend (File)->Unit={},pngPixelPayload:OutputStream?=null,onMetadataWarning:(String)->Unit={},hdrSource:File?=null,hdrReferenceWhite:Float=1f,sdrCeiling:Float?=null,hdrRestoreAboveReferenceWhiteOnly:Boolean=false,hdrPhotoMask:BooleanArray?=null,cameraHdr:CameraHdrJpeg.Gain?=null,cameraHdrPresentation:dev.filmroom.border.FinalImageSampling?=null,onWork:(String,Long,Long,Boolean)->Unit={_,_,_,_->}):ExportResult = OperationTrace.run(Operation.EXPORT_ENCODE,SafeInfo(width=width,height=height,encodedPayloadCacheHit=false,metadataIssues=photoMetadata.issues,metadataPhase=MetadataIssuePhase.READ_VALIDATION,captureTimeBasis=photoMetadata.diagnosticDateBasis,gps=GpsDiagnosticInfo(phase=GpsDiagnosticPhase.EXPORT_SNAPSHOT,snapshot=photoMetadata.diagnosticGpsPresence))) { trace ->
        val colorSpace=OutputColorSpace.parse(outputColorSpace)
        require((format==ExportFormat.ULTRA_HDR)==(hdrSource!=null || cameraHdr!=null))
        require(hdrSource==null || cameraHdr==null)
        require(sdrCeiling==null || file==hdrSource)
        val committed:(ExportResult)->Unit={result->trace.committed();onCommitted(result)}
        trace.mark(Stage.ENCODE_START)
        val gpsDiagnostic:(GpsDiagnosticInfo)->Unit={info->Diagnostics.event(trace.id,Stage.ENCODE_PROGRESS,SafeInfo(gps=info))}
        val metadataIssue:(MetadataIssuePhase,MetadataIssue)->Unit={phase,issue->Diagnostics.event(trace.id,Stage.ENCODE_PROGRESS,SafeInfo(metadataIssues=listOf(issue),metadataPhase=phase))}
        if(format==ExportFormat.PNG)return@run exportLinearRgbPng(file,width,height,committed,onCleanupUncertain,outputColorSpace=outputColorSpace,onPrepared=onPrepared,photoMetadata=photoMetadata,exportMillis=exportMillis,onMetadataWarning=onMetadataWarning,pixelPayload=pngPixelPayload,onMetadataIssue=metadataIssue,onWork=onWork,onGpsDiagnostic=gpsDiagnostic)
        val input=privateFile(file)
        require(input.length()==LinearRgb.byteCount(width,height))
        val scratchDir=dev.filmroom.codec.CodecExportScope.workDirectory(input)
        val encoded=File(scratchDir,"codec-output-${UUID.randomUUID()}.${format.extension}")
        var gainMap:File?=null
        var preserved:File?=null
        try{
            val gainRange=if(cameraHdr!=null || hdrSource!=null) {
                val prefix=if(cameraHdr!=null)"codec-output-" else "hdr-gain-"
                val target=File(scratchDir,"$prefix${UUID.randomUUID()}.jpg")
                gainMap=target
                if(cameraHdr!=null) {
                    encodeCameraGain(cameraHdr,width,height,cameraHdrPresentation,hdrPhotoMask,target,onWork)
                } else withContext(Dispatchers.IO) {
                    val job=currentCoroutineContext()
                    UltraHdrJpeg.encodeGainMap(input,privateFile(checkNotNull(hdrSource)),width,height,colorSpace,target,{job.ensureActive()},
                        hdrReferenceWhite,hdrRestoreAboveReferenceWhiteOnly,hdrPhotoMask,sdrCeiling){
                        onWork("gain",it.toLong(),height.toLong(),false)
                    }
                }
            } else null
            if(gainRange!=null)onWork("gain",1,1,true)
            trace.mark(Stage.NATIVE_ENTER)
            // Preserve lexical input for symlink rejection; native receives canonical paths after scoped validation.
            val report=codecs.encode(file,encoded,width,height,if(format==ExportFormat.TIFF16)"TIFF16" else "JPEG",quality.coerceIn(1,100),outputColorSpace,syncOutput=false,sdrCeiling=sdrCeiling,onProgress=dev.filmroom.codec.CodecEncodeProgress { done,total,finished -> onWork("encode",done.toLong(),total.toLong(),finished) })
            onWork("encode",1,1,true)
            trace.mark(Stage.NATIVE_EXIT)
            // This is the only cache boundary: complete encoder output, before any capture/GPS/time EXIF.
            currentCoroutineContext().ensureActive()
            val payloadValid = dev.filmroom.export.EncodedPayloadProof.valid(report,encoded,width,height,format,outputColorSpace)
            var cacheInput=encoded.takeIf {payloadValid && gainMap==null}
            // The fallback injector replaces the path atomically. Keep an
            // immutable link to the bare encoder output, never a metadata-
            // bearing image. If linking is unavailable just skip caching.
            val layout=if(gainMap==null)
                prepareMetadataStream(encoded,format,photoMetadata,width,height,outputColorSpace,exportMillis,onMetadataWarning,beforeFallbackMutate={
                    cacheInput=null
                    if(payloadValid && encoded.length() in 1L..dev.filmroom.export.EncodedPayloadCache.MAX_BYTES) {
                        val link=File(scratchDir,"codec-output-${UUID.randomUUID()}.${format.extension}")
                        try {
                            java.nio.file.Files.createLink(link.toPath(),encoded.toPath())
                            preserved=link
                            cacheInput=link
                        } catch(_:Exception) { /* optional */ }
                    }
                },issue=metadataIssue)
            else {
                applyMetadata(encoded,ExportFormat.JPEG,photoMetadata,width,height,outputColorSpace,exportMillis,onMetadataWarning,metadataIssue)
                null
            }
            return@run exportEncoded(width,height,format,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8f8660561ea5),committed,onCleanupUncertain,onPrepared,exportMillis,photoMetadata.mediaStoreCaptureTimeMillis(),gpsMetadata=photoMetadata,onGpsDiagnostic=gpsDiagnostic,
                afterCommit=cacheInput?.let{source -> suspend {onEncodedPayload(source)}}){out,job->
                val gain=gainMap
                if(gain!=null)UltraHdrJpeg.write(encoded,gain,checkNotNull(gainRange),out,{job.ensureActive()}){d,t->onWork("copy",d,t,false)}
                else checkNotNull(layout).writeTo(out,{job.ensureActive()}){d,t->onWork("copy",d,t,false)}
                true
            }
        }finally{encoded.delete();preserved?.delete();gainMap?.delete()}
    }

    private suspend fun encodeCameraGain(
        camera: CameraHdrJpeg.Gain, width: Int, height: Int,
        presentation: dev.filmroom.border.FinalImageSampling?, mask: BooleanArray?, target: File,
        onWork: (String, Long, Long, Boolean) -> Unit,
    ): UltraHdrJpeg.GainRange = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val (mapWidth, mapHeight) = camera.dimensions(width, height)
        val spool = File(target.parentFile, "film-result-${UUID.randomUUID()}.rgb")
        val rows = 2L * mapHeight
        try {
            camera.writeSpool(spool, width, height, presentation, mask, { job.ensureActive() }) {
                onWork("gain", it.toLong(), rows, false)
            }
            codecs.encode(spool, target, mapWidth, mapHeight, "JPEG", 98, "sRGB", syncOutput = false,
                onProgress = dev.filmroom.codec.CodecEncodeProgress { done, _, _ ->
                    onWork("gain", mapHeight.toLong() + done, rows, false)
                })
            camera.range
        } finally {
            spool.delete()
        }
    }

    /** Consumes a fresh job-private COPY, never the cache artifact. Always reapply this job's
     * full metadata, then use the same pending journal, fresh row and commit point as cold export. */
    internal suspend fun exportEncodedPayload(file:File,width:Int,height:Int,format:ExportFormat,
        outputColorSpace:String,photoMetadata:PhotoMetadata,exportMillis:Long,
        onPrepared:(ExportResult)->Unit={},onCommitted:(ExportResult)->Unit={},cacheSourceBackend:dev.filmroom.diagnostics.GpuBackend?=null,onMetadataWarning:(String)->Unit={},onWork:(String,Long,Long,Boolean)->Unit={_,_,_,_->}):ExportResult {
        require(format in setOf(ExportFormat.JPEG,ExportFormat.TIFF16,ExportFormat.PNG))
        val encoded=privateFile(file)
        return OperationTrace.run(Operation.EXPORT_ENCODE,SafeInfo(width=width,height=height,encodedPayloadCacheHit=true,encodedPayloadCacheBytes=encoded.length(),encodedPayloadSourceBackend=cacheSourceBackend,gps=GpsDiagnosticInfo(phase=GpsDiagnosticPhase.EXPORT_SNAPSHOT,snapshot=photoMetadata.diagnosticGpsPresence))) { trace ->
            currentCoroutineContext().ensureActive()
            val gpsDiagnostic:(GpsDiagnosticInfo)->Unit={info->Diagnostics.event(trace.id,Stage.ENCODE_PROGRESS,SafeInfo(gps=info))}
            if(format==ExportFormat.PNG) {
                val colorSpace=OutputColorSpace.parse(outputColorSpace)
                val profile=if(colorSpace==OutputColorSpace.SRGB)null else outputAssets.open("color-profiles/${colorSpace.iccAsset}").use{it.readBytes()}
                val exif=pngMetadata(photoMetadata,width,height,outputColorSpace,exportMillis,onMetadataWarning){phase,issue->Diagnostics.event(trace.id,Stage.ENCODE_PROGRESS,SafeInfo(metadataIssues=listOf(issue),metadataPhase=phase))}
                return@run exportEncoded(width,height,format,"暗房_原尺寸",{result->trace.committed();onCommitted(result)},
                    {},onPrepared,exportMillis,photoMetadata.mediaStoreCaptureTimeMillis(),gpsMetadata=photoMetadata,onGpsDiagnostic=gpsDiagnostic){out,job->
                    encoded.inputStream().buffered().use { rawInput ->
                        val total=encoded.length();var readBytes=0L
                        val input=object:java.io.FilterInputStream(rawInput) {
                            override fun read():Int {val n=super.read();if(n>=0){readBytes++;onWork("copy",readBytes,total,false)};return n}
                            override fun read(b:ByteArray,off:Int,len:Int):Int {val n=rawInput.read(b,off,len);if(n>0){readBytes+=n;onWork("copy",readBytes,total,false)};return n}
                        }
                        LinearRgbPng.replayPixelPayload(input,out,width,height,colorSpace,profile,exif,exportMillis){job.ensureActive()}
                    };true
                }
            }
            val layout=prepareMetadataStream(encoded,format,photoMetadata,width,height,outputColorSpace,exportMillis,onMetadataWarning){phase,issue->Diagnostics.event(trace.id,Stage.ENCODE_PROGRESS,SafeInfo(metadataIssues=listOf(issue),metadataPhase=phase))}
            currentCoroutineContext().ensureActive()
            exportEncoded(width,height,format,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8f8660561ea5),
                {result->trace.committed();onCommitted(result)},{},onPrepared,exportMillis,photoMetadata.mediaStoreCaptureTimeMillis(),gpsMetadata=photoMetadata,onGpsDiagnostic=gpsDiagnostic){out,job->
                layout.writeTo(out,{job.ensureActive()}){d,t->onWork("copy",d,t,false)}
                true
            }
        }
    }

    /** Call only when no worker still reads this source. Does not recycle any bitmap. */
    fun discard(source: PhotoSource) {
        // The switch may have been enabled after this source was loaded.
        if (source.sessionPin == null && source.localFile.parentFile == sourceDirectory &&
            BatchSessionStore.validSource(source.cacheKey)) {
            source.sessionPin = File(File(importContext.noBackupFilesDir, SessionOriginals.DIRECTORY), source.cacheKey)
        }
        try{source.clearLinearPreview()}finally{source.discardWhenUnused()}
    }

    /**
     * Saves a NEW item under Pictures/暗房; never overwrites the source.
     * Cancellation/failure before commit removes IS_PENDING media. A successful
     * MediaStore update is the commit point. onCommitted runs on the IO worker
     * immediately after that point, even if cancellation wins result delivery.
     * Use that callback to record durable success; never call a committed export
     * "cancelled" merely because its awaiting UI coroutine was later cancelled.
     * onCleanupUncertain also runs on IO, so an awaiting cancellation cannot lose
     * a cleanup warning. Retain it before displaying any "nothing left behind" claim.
     * The caller owns [bitmap] and must keep it alive until this function ends.
     */
    suspend fun export(
        bitmap: Bitmap,
        format: ExportFormat,
        nameBase: String = dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8f8660561ea5),
        quality: Int = 95,
        onCommitted: (ExportResult) -> Unit = {},
        onCleanupUncertain: () -> Unit = {},
    ): ExportResult {
        check(!bitmap.isRecycled) { "Cannot export a recycled bitmap" }
        require(bitmap.width <= PhotoLimits.MAX_DECODE_EDGE && bitmap.height <= PhotoLimits.MAX_DECODE_EDGE) {
            "Bitmap export is capped at 4096 pixels per edge; use original-size streaming PNG"
        }
        return exportEncoded(bitmap.width, bitmap.height, format, nameBase, onCommitted, onCleanupUncertain) { output, _ ->
            bitmap.compress(requireNotNull(format.compression), if (format == ExportFormat.JPEG) quality.coerceIn(1,100) else 100, output)
        }
    }

    /**
     * Writes the original, display-oriented dimensions as linear-sRGB RGB float32
     * little-endian. Destination must be a NEW path in private cache/files (not
     * engine-data). Source and previous spools are never overwritten. A cancelled
     * result handoff deletes this new spool, including the dispatcher-race case.
     */
    suspend fun spoolOriginal(source: PhotoSource, destination: File,onProgress:(Long,Long)->Unit={_,_->}): PhotoLimits.Dimensions {
        val target = privateFile(destination)
        require(!target.exists()) { "Original spool destination must not exist" }
        require(target != source.localFile.canonicalFile) { "Source cannot be overwritten" }
        var completed = false
        var installed = false
        var temporary: File? = null
        try {
            val dimensions = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                job.ensureActive()
                val parent = target.parentFile ?: throw IOException("Missing spool directory")
                if (!parent.isDirectory) throw IOException("Create the private spool directory first")
                val expected = LinearRgb.byteCount(source.originalWidth, source.originalHeight)
                if (parent.usableSpace < expected + 16L * 1024 * 1024) {
                    throw PhotoException(PhotoException.Reason.STORAGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_01b0b11fd332))
                }
                temporary = File.createTempFile("original-spool-", ".part", parent)
                val size = if(source.linearFile!=null){
                    // HEIC and RAW already have canonical display-oriented linear data.
                    require(source.linearFile.length()==expected)
                    source.linearFile.inputStream().use { input ->
                        java.io.FileOutputStream(checkNotNull(temporary)).use { file ->
                            file.buffered().use { output ->
                                val bytes=ByteArray(256*1024);var written=0L;onProgress(0,expected)
                                while(true){job.ensureActive();val n=input.read(bytes);if(n<0)break;output.write(bytes,0,n);written+=n;onProgress(written,expected)}
                                output.flush()
                                // An export job can resume from this input after process death.
                                file.channel.force(false)
                            }
                        }
                    }
                    if(checkNotNull(temporary).length()!=expected)throw IOException("Incomplete linear original spool")
                    PhotoLimits.Dimensions(source.originalWidth,source.originalHeight)
                } else {
                    OriginalSpool.withStripAdmission(importMemorySnapshot) { admitted ->
                        OriginalSpool.write(source.localFile, source.originalWidth, source.originalHeight,
                            checkNotNull(temporary), job, reserved = admitted
                        ) { done, total -> onProgress(done.toLong(), total.toLong()) }
                    }
                }
                job.ensureActive()
                java.nio.file.Files.move(checkNotNull(temporary).toPath(), target.toPath())
                installed = true
                size
            }
            completed = true
            return dimensions
        } catch (e: CancellationException) {
            throw e
        } catch (e: PhotoException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw PhotoException(PhotoException.Reason.TOO_LARGE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_5780b5b34a55), e)
        } catch (e: Exception) {
            throw PhotoException(PhotoException.Reason.UNREADABLE, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_ee57ab3f6e70), e)
        } finally {
            temporary?.delete()
            if (!completed && installed) target.delete()
        }
    }

    /** Full-dimension RGB8/sRGB PNG, encoded by rows without a full-size Bitmap. */
    suspend fun exportLinearRgbPng(
        file: File,
        width: Int,
        height: Int,
        onCommitted: (ExportResult) -> Unit = {},
        onCleanupUncertain: () -> Unit = {},
        onProgress: (completedRows: Int, totalRows: Int) -> Unit = { _, _ -> },
        outputColorSpace: String = "sRGB",
        onPrepared: (ExportResult) -> Unit = {},
        photoMetadata: PhotoMetadata = PhotoMetadata.unavailable(),
        exportMillis: Long = System.currentTimeMillis(),
        onMetadataWarning: (String) -> Unit = {},
        pixelPayload: OutputStream? = null,
        onMetadataIssue: (MetadataIssuePhase,MetadataIssue) -> Unit = {_,_->},
        onGpsDiagnostic: (GpsDiagnosticInfo) -> Unit = {},
        onWork:(String,Long,Long,Boolean)->Unit={_,_,_,_->},
    ): ExportResult {
        val colorSpace=OutputColorSpace.parse(outputColorSpace)
        val profile=if(colorSpace==OutputColorSpace.SRGB)null else outputAssets.open("color-profiles/${colorSpace.iccAsset}").use{it.readBytes()}
        val input = privateFile(file)
        val expected = LinearRgb.byteCount(width, height)
        if (!input.isFile || input.length() != expected) {
            throw PhotoException(PhotoException.Reason.EXPORT, dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_0c0a9b25a114))
        }
        val exif=pngMetadata(photoMetadata,width,height,outputColorSpace,exportMillis,onMetadataWarning,onMetadataIssue)
        return exportEncoded(width,height,ExportFormat.PNG,"暗房_原尺寸",onCommitted,onCleanupUncertain,onPrepared,exportMillis,photoMetadata.mediaStoreCaptureTimeMillis(),gpsMetadata=photoMetadata,onGpsDiagnostic=onGpsDiagnostic) { output,job ->
            LinearSpoolInput(input).use { source ->
                LinearRgbPng.encode(source,width,height,output,checkActive={job.ensureActive()},onRowEncoded={onProgress(it,height);onWork("encode",it.toLong(),height.toLong(),false)},colorSpace=colorSpace,iccProfile=profile,exifMetadata=exif,exportMillis=exportMillis,pixelPayload=pixelPayload)
            };onWork("encode",1,1,true);true
        }
    }

    /** The cold and payload-replay routes share metadata resolution and failure semantics. */
    private fun pngMetadata(photoMetadata:PhotoMetadata,width:Int,height:Int,outputColorSpace:String,exportMillis:Long,
        onMetadataWarning:(String)->Unit,onMetadataIssue:(MetadataIssuePhase,MetadataIssue)->Unit):ByteArray? {
        photoMetadata.warning?.let(onMetadataWarning)
        return try {photoMetadata.exifBytes(width,height,outputColorSpace,exportMillis)} catch(_:Exception) {
            onMetadataIssue(MetadataIssuePhase.WRITE_VALIDATE,MetadataIssue(MetadataField.METADATA,MetadataIssueReason.OUTPUT_VALIDATION_FAILED))
            onMetadataWarning(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_23fcd93377e5));null
        }
    }

    /** For ordinary JPEG/TIFF write metadata in the pending-row copy, without
     * a second full private file. Preserve the injector and its warning policy
     * for unsupported headers and metadata validation failures. */
    private suspend fun prepareMetadataStream(file:File,format:ExportFormat,metadata:PhotoMetadata,width:Int,height:Int,
        colorSpace:String,exportMillis:Long,warn:(String)->Unit,
        beforeFallbackMutate: suspend () -> Unit = {},
        issue:(MetadataIssuePhase,MetadataIssue)->Unit,
    ):PhotoMetadataContainer.StreamPlan {
        val layout=try {
            val bytes=metadata.exifBytes(width,height,colorSpace,exportMillis)
            PhotoMetadataContainer.streamPlan(file,format,bytes)
        } catch(c:CancellationException){throw c}
        catch(_:Exception) {
            beforeFallbackMutate()
            applyMetadata(file,format,metadata,width,height,colorSpace,exportMillis,warn,issue)
            return PhotoMetadataContainer.StreamPlan(file)
        }
        metadata.warning?.let(warn)
        return layout
    }

    private fun applyMetadata(file:File,format:ExportFormat,metadata:PhotoMetadata,width:Int,height:Int,colorSpace:String,exportMillis:Long,warn:(String)->Unit,issue:(MetadataIssuePhase,MetadataIssue)->Unit) {
        metadata.warning?.let(warn)
        val bytes=try {metadata.exifBytes(width,height,colorSpace,exportMillis)}catch(_:Exception) {
            issue(MetadataIssuePhase.WRITE_VALIDATE,MetadataIssue(MetadataField.METADATA,MetadataIssueReason.OUTPUT_VALIDATION_FAILED))
            warn(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_23fcd93377e5));return
        }
        try { PhotoMetadataContainer.inject(file,format,bytes) }
        catch(_:Exception) {
            // Transactional replacement keeps the valid image; no exception text is recorded.
            issue(MetadataIssuePhase.WRITE_EXCEPTION,MetadataIssue(MetadataField.METADATA,MetadataIssueReason.CONTAINER_WRITE_FAILED))
            warn(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_23fcd93377e5))
        }
    }

    private fun privateFile(file: File): File {
        val canonical = file.canonicalFile
        val path = canonical.path
        require(privateRoots.any { path.startsWith(it.path + File.separator) }) { "Only app-private cache/files are permitted" }
        require(path != engineDataDirectory.path && !path.startsWith(engineDataDirectory.path + File.separator)) { "Engine data cannot be overwritten" }
        return canonical
    }

    private suspend fun exportEncoded(
        width: Int,
        height: Int,
        format: ExportFormat,
        nameBase: String,
        onCommitted: (ExportResult) -> Unit,
        onCleanupUncertain: () -> Unit,
        onPrepared: (ExportResult) -> Unit = {},
        exportMillis: Long = System.currentTimeMillis(),
        captureTimeMillis: Long? = null,
        gpsMetadata: PhotoMetadata? = null,
        onGpsDiagnostic: (GpsDiagnosticInfo) -> Unit = {},
        afterCommit: (suspend () -> Unit)? = null,
        writeEncoded: (OutputStream, CoroutineContext) -> Boolean,
    ): ExportResult = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        job.ensureActive()
        val safeBase = PhotoLimits.safeDisplayName(nameBase, dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8f8660561ea5))
            .substringBeforeLast('.').take(64)
            .replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8f8660561ea5) }
        val filename = "${safeBase}_${exportMillis}_${UUID.randomUUID().toString().take(6)}.${format.extension}"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${if(format==ExportFormat.TIFF16) Environment.DIRECTORY_DOWNLOADS else Environment.DIRECTORY_PICTURES}/暗房")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            put(MediaStore.Images.Media.WIDTH, width)
            put(MediaStore.Images.Media.HEIGHT, height)
            // DATE_TAKEN is milliseconds, not seconds; provider may re-index from EXIF.
            captureTimeMillis?.let { put(MediaStore.Images.Media.DATE_TAKEN,it) }
            // DATE_ADDED / DATE_MODIFIED are provider-owned seconds. Do not override them.
        }
        var uri: Uri? = null
        var committed = false
        var finalizeAttempted = false
        var result: ExportResult? = null
        var failure: Throwable? = null
        var cleanupUncertain = false
        try {
            uri = resolver.insert(if(format==ExportFormat.TIFF16) MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IOException("MediaStore did not create an output")
            activePending.add(uri.toString())
            // Overlap durable registration with the MediaStore binder open.
            // No image byte is written until the journal is durable. Scope
            // completion also orders failed opens before journal cleanup.
            coroutineScope {
                val registered=async(Dispatchers.IO) { rememberPending(uri.toString()) }
                resolver.openOutputStream(uri, "w")?.use { raw ->
                    if (!registered.await()) throw IOException("Could not record pending export")
                    val output = CancellationOutputStream(raw,job)
                    val encoded = writeEncoded(output, job)
                    job.ensureActive()
                    if (!encoded || output.bytesWritten == 0L) throw IOException("Image encoder failed")
                    output.flush()
                } ?: throw IOException("MediaStore did not open output")
            }
            job.ensureActive()
            result = ExportResult(uri, filename, width, height, format.mimeType)
            // Persist the task→row link before publishing: process death cannot duplicate a saved image.
            onPrepared(checkNotNull(result))
            finalizeAttempted = true
            val updated = resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            if (updated != 1) throw IOException("MediaStore did not finalize output")
            committed = true
            // A UI callback failure must not relabel an already saved photo as an IO failure.
            runCatching { onCommitted(checkNotNull(result)) }
            // Start optional staging only after USER_COMMIT and overlap the
            // provider read-back. Structured completion keeps the source alive.
            if(afterCommit!=null)launch(Dispatchers.IO) {
                try {afterCommit()}
                catch(c:CancellationException){throw c}
                catch(_:Exception){}
                catch(_:LinkageError){}
                catch(_:OutOfMemoryError){}
            }
            // Commit first, then forget. If forgetting fails, startup sees finalized
            // and preserves the saved photo. No rollback after the commit point.
            forgetPending(uri.toString())
            // Observational read-back runs after gallery commit so USER_COMMIT is never delayed.
            gpsMetadata?.let { expected ->
                val observed=expected.gpsReadback { resolver.openInputStream(uri)?.use(PhotoMetadata::readCaptureMetadata) }
                runCatching { onGpsDiagnostic(observed) }
            }
        } catch (t: Throwable) {
            failure = t
        } finally {
            uri?.let { pending ->
                if (!committed) {
                    when (cleanupPendingUri(pending)) {
                        CleanupOutcome.REMOVED, CleanupOutcome.MISSING -> forgetPending(pending.toString())
                        CleanupOutcome.FINALIZED -> {
                            // Binder/update errors can be ambiguous: query established
                            // the row is already saved, so preserve it and report success.
                            if (finalizeAttempted) {
                                committed = true
                                result = ExportResult(pending, filename, width, height, format.mimeType)
                                runCatching { onCommitted(checkNotNull(result)) }
                            } else {
                                cleanupUncertain = true
                                runCatching { onCleanupUncertain() }
                            }
                            forgetPending(pending.toString())
                        }
                        CleanupOutcome.UNRESOLVED -> {
                            cleanupUncertain = true
                            // Keep/retry journaling, including a failure of the first write.
                            rememberPending(pending.toString())
                            runCatching { onCleanupUncertain() }
                        }
                    }
                }
                activePending.remove(pending.toString())
            }
        }
        if (committed) return@withContext checkNotNull(result)
        when (val error = failure) {
            is CancellationException -> if (cleanupUncertain) throw ExportCancellationException(error) else throw error
            is OutOfMemoryError -> throw PhotoException(
                PhotoException.Reason.TOO_LARGE,
                if (cleanupUncertain) dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b3a7814059d4)
                else dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_4bc6c17bca33),
                error, cleanupUncertain,
            )
            is Exception -> throw PhotoException(
                PhotoException.Reason.EXPORT,
                if (cleanupUncertain) dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_67f346d97344)
                else dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_a1c12237b4d9),
                error, cleanupUncertain,
                codecCode = (error as? PhotoException)?.codecCode,
                codecStage = (error as? PhotoException)?.codecStage,
                rawTechnical = (error as? PhotoException)?.rawTechnical,
                codecDetail = (error as? PhotoException)?.codecDetail,
            )
            null -> throw IOException("Export ended without a result")
            else -> throw error
        }
    }

    /** 队列恢复只认已发布的本应用导出行；查询失败必须停止，不能猜测后重复保存。 */
    suspend fun committedExport(uriText:String,width:Int,height:Int,format:ExportFormat):ExportResult? = withContext(Dispatchers.IO) {
        val uri=Uri.parse(uriText)
        require(uri.scheme=="content" && uri.authority==MediaStore.AUTHORITY)
        resolver.query(uri,arrayOf(MediaStore.MediaColumns.IS_PENDING,MediaStore.MediaColumns.DISPLAY_NAME,MediaStore.MediaColumns.OWNER_PACKAGE_NAME),null,null,null)?.use { cursor ->
            if(!cursor.moveToFirst())return@withContext null
            require(cursor.getString(2)==packageName) { dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b447e7ccf3ec) }
            if(cursor.getInt(0)!=0)return@withContext null
            ExportResult(uri,cursor.getString(1),width,height,format.mimeType)
        } ?: throw IOException(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5dc658ae62f8))
    }

    private enum class CleanupOutcome { REMOVED, MISSING, FINALIZED, UNRESOLVED }

    private fun rememberPending(entry: String): Boolean = runCatching {
        synchronized(journalLock) {
            val entries = pendingPreferences.getStringSet(PENDING_KEY, emptySet()).orEmpty().toMutableSet()
            entries.add(entry)
            pendingPreferences.edit().putStringSet(PENDING_KEY, entries).commit()
        }
    }.getOrDefault(false)

    private fun forgetPending(entry: String): Boolean = runCatching {
        synchronized(journalLock) {
            val entries = pendingPreferences.getStringSet(PENDING_KEY, emptySet()).orEmpty().toMutableSet()
            entries.remove(entry)
            // Removing an already-finalized URI is non-critical: startup checks IS_PENDING==0
            // and preserves finalized rows, so apply() avoids a synchronous SharedPreferences fsync.
            pendingPreferences.edit().putStringSet(PENDING_KEY, entries).apply()
            true
        }
    }.getOrDefault(false)

    /** Selection rechecks ownership and pending state atomically with deletion. */
    private fun cleanupPendingUri(uri: Uri): CleanupOutcome {
        val parts = uri.pathSegments
        if (uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY ||
            uri.query != null || uri.fragment != null ||
            !((parts.size==4 && parts[0]==MediaStore.VOLUME_EXTERNAL_PRIMARY && parts[1]=="images" && parts[2]=="media" && parts[3].toLongOrNull()?.let{it>0}==true) ||
              (parts.size==3 && parts[0]==MediaStore.VOLUME_EXTERNAL_PRIMARY && parts[1]=="downloads" && parts[2].toLongOrNull()?.let{it>0}==true))) {
            return CleanupOutcome.UNRESOLVED
        }
        return try {
            fun inspect(): CleanupOutcome = resolver.query(
                uri,
                arrayOf(MediaStore.Images.Media.IS_PENDING, MediaStore.Images.Media.OWNER_PACKAGE_NAME),
                null, null, null,
            )?.use { cursor ->
                when {
                    !cursor.moveToFirst() -> CleanupOutcome.MISSING
                    cursor.getString(1) != packageName -> CleanupOutcome.UNRESOLVED
                    cursor.getInt(0) == 0 -> CleanupOutcome.FINALIZED
                    cursor.getInt(0) == 1 -> CleanupOutcome.REMOVED // candidate, not yet removed
                    else -> CleanupOutcome.UNRESOLVED
                }
            } ?: CleanupOutcome.UNRESOLVED
            val state = inspect()
            if (state != CleanupOutcome.REMOVED) state
            else {
                val deleted = resolver.delete(
                    uri,
                    "${MediaStore.Images.Media.IS_PENDING}=1 AND ${MediaStore.Images.Media.OWNER_PACKAGE_NAME}=?",
                    arrayOf(packageName),
                )
                if (deleted == 1) CleanupOutcome.REMOVED
                else when (val rechecked = inspect()) {
                    CleanupOutcome.REMOVED -> CleanupOutcome.UNRESOLVED
                    else -> rechecked
                }
            }
        } catch (_: Exception) {
            CleanupOutcome.UNRESOLVED
        }
    }

    internal class CancellationOutputStream(private val raw:OutputStream, private val job: CoroutineContext) :
        FilterOutputStream(raw.buffered(256*1024)), PhotoMetadataContainer.TransferSink {
        var bytesWritten: Long = 0
            private set

        override fun transfer(input:java.nio.channels.FileChannel,offset:Long,count:Long):Long {
            job.ensureActive()
            val channel=(raw as? java.io.FileOutputStream)?.channel ?: return 0L
            // Some providers expose a pipe. Only transfer to a seekable
            // descriptor and flush every pending metadata byte first.
            flush()
            val before=try {channel.position()}catch(_:IOException){return 0L}
            val copied=try {input.transferTo(offset,count,channel)}catch(e:IOException) {
                job.ensureActive()
                // A partial failure cannot be replayed against MediaStore.
                if(channel.position()!=before)throw e
                return 0L
            }
            if(channel.position()!=before+copied)throw IOException("Inconsistent MediaStore write")
            bytesWritten+=copied
            return copied
        }

        override fun write(value: Int) {
            job.ensureActive()
            out.write(value)
            bytesWritten++
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            job.ensureActive()
            out.write(bytes, offset, length)
            bytesWritten += length
        }
    }
}

/** Shared bounded, oriented sRGB decoder for import, fit and canonical metering. */
internal fun decodeFile(
    file: File,
    maxEdge: Int,
    job: CoroutineContext,
    onAlphaComposite: (Boolean) -> Unit = {},
    onDimensions: (Int, Int) -> Unit = { _, _ -> },
): Bitmap {
    job.ensureActive()
    var decoded: Bitmap? = null
    try {
        job[dev.filmroom.diagnostics.ImportObservation]?.memoryStage=dev.filmroom.diagnostics.ImportMemoryStage.RASTER_PLATFORM
        decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            job.ensureActive()
            val width = info.size.width
            val height = info.size.height
            job[dev.filmroom.diagnostics.ImportObservation]?.dimensions(width,height)
            PhotoLimits.sourceFailure(width.toLong(), height.toLong())?.let { failure ->
                val invalid = failure == PhotoLimits.SourceFailure.INVALID
                val resource = when(failure) {
                    PhotoLimits.SourceFailure.INVALID -> dev.filmroom.R.string.text_199d9706e7a1
                    PhotoLimits.SourceFailure.EDGE -> dev.filmroom.R.string.image_edge_limit_30000
                    PhotoLimits.SourceFailure.PIXELS -> dev.filmroom.R.string.text_d591741a5a6e
                }
                throw PhotoException(if(invalid) PhotoException.Reason.UNREADABLE else PhotoException.Reason.TOO_LARGE, dev.filmroom.i18n.UiMessage.of(resource))
            }
            onDimensions(width, height)
            val size = PhotoLimits.fit(width, height, maxEdge)
            if(info.isAnimated)throw PhotoException(PhotoException.Reason.UNSUPPORTED,dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_3bf690c56856))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(size.width, size.height)
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            decoder.isMutableRequired = false
            // Do not accept truncated/corrupt partial decodes as valid imports.
            decoder.setOnPartialImageListener { false }
        }
        job.ensureActive()
        if (decoded.config != Bitmap.Config.ARGB_8888) {
            val copy = decoded.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IOException("Could not allocate sRGB image")
            decoded.recycle()
            decoded = copy
        }
        job.ensureActive()
        val hasAlpha = decoded.hasAlpha()
        if (hasAlpha) {
            // RGB engine cannot represent alpha. Composite; never simply drop
            // alpha (which would expose hidden RGB or black transparent pixels).
            var opaque: Bitmap? = null
            try {
                opaque = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
                Canvas(opaque).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(decoded, 0f, 0f, null)
                }
                opaque.setHasAlpha(false)
                decoded.recycle()
                decoded = opaque
                opaque = null
            } finally { opaque?.recycle() }
        }
        onAlphaComposite(hasAlpha)
        job.ensureActive()
        return decoded
    } catch (t: Throwable) {
        decoded?.recycle()
        throw t
    }
}
