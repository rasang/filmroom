package dev.filmroom.engine

import android.content.Context
import android.graphics.Bitmap
import dev.filmroom.border.BorderSnapshot
import dev.filmroom.border.PreImagingInput
import dev.filmroom.model.EditorState
import dev.filmroom.io.PhotoLimits
import dev.filmroom.io.PhotoSource
import dev.filmroom.OperationTrace
import dev.filmroom.safeInfo
import dev.filmroom.diagnostics.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/** Request-scoped metadata; never shared by concurrent renders or retained by the engine. */
internal class PreviewPresentationContext : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<PreviewPresentationContext>
    var border:dev.filmroom.border.BorderSnapshot?=null
}

/** No fallback cosmetic filter: absent native engine is an explicit unavailable state. */
object NativeFilmBridge {
    val loadError: String? = try { System.loadLibrary("film_engine"); null } catch (e: LinkageError) { e.message ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6c9f62a53f72) }
    external fun nativeMeasurePreview(input:ByteBuffer,width:Int,height:Int,method:String):String
    external fun nativeRefinedSource(path:String,width:Int,height:Int,outWidth:Int,outHeight:Int,
        dest:ByteBuffer,active:java.util.function.BooleanSupplier):Boolean
    external fun nativeExportSourcePreview(path: String, width: Int, height: Int, dest: Bitmap, firstRow: Int, rows: Int): Boolean
    external fun nativeEncodedReuseProbe(paramsJson:String):String
    external fun nativeBeginExportHash(path:String,expectedBytes:Long):Long
    external fun nativeEndExportHash(id:Long)
    external fun nativeEncodedSourceSha256(path:String,expectedBytes:Long,active:java.util.function.BooleanSupplier):String?
    external fun nativeSetPreviewCacheBudget(handle:Long,bytes:Long)
    external fun nativeSetRefinedCacheBudget(handle:Long,bytes:Long)
    external fun nativeCapabilities(): String
    internal val capabilitiesJson:String by lazy { nativeCapabilities() }
    external fun nativeRenderBitmap(handle: Long, source: Bitmap, dest: Bitmap, width: Int, height: Int, paramsJson: String): String
    external fun nativeRenderLinearBitmap(handle: Long, input: ByteBuffer, dest: Bitmap, width: Int, height: Int, paramsJson: String): String
    external fun nativeRenderPickerLinearBitmap(handle: Long, input: ByteBuffer, dest: Bitmap, width: Int, height: Int, paramsJson: String): String
    external fun nativeRenderRefinedBitmap(handle: Long, source: Bitmap, dest: Bitmap, width: Int, height: Int, paramsJson: String): String
    external fun nativeRenderRefinedLinearBitmap(handle: Long, input: ByteBuffer, dest: Bitmap, width: Int, height: Int, paramsJson: String): String
    external fun nativeZoomFrameFits(handle:Long,width:Int,height:Int,externalBytes:Long,paramsJson:String):Boolean
    external fun nativeZoomGeneration(handle:Long):Long
    external fun nativeRenderRgba8(handle: Long, input: ByteBuffer, output: ByteBuffer, width: Int, height: Int, paramsJson: String): String
    external fun nativeInvalidatePrewarm(handle:Long,token:Long)
    external fun nativePrewarmFront(handle:Long,token:Long,paramsJson:String):String
    external fun nativeCreate(dataDirectory: String): Long
    external fun nativeRender(handle: Long, input: ByteBuffer, output: ByteBuffer, width: Int, height: Int, paramsJson: String): String
    external fun nativeExportFile(handle: Long, inputPath: String, outputPath: String, width: Int, height: Int, paramsJson: String): String
    external fun nativePlanExport(handle: Long, width: Int, height: Int, paramsJson: String): String
    external fun nativeSetPreparedAssetsBudget(handle:Long,bytes:Long):String
    external fun nativeGetProgress(handle: Long): String
    external fun nativeTrimExportReuse(handle:Long,reserveBytes:Long)
    external fun nativeCancel(handle: Long)
    external fun nativeDestroy(handle: Long)
}

enum class EngineFailure { GPU_COMPLETION_UNCERTAIN, UNAVAILABLE, CANCELLED, IMAGE_SIZE, BUDGET, PROFILE, PARAMETERS, STORAGE, INCOMPLETE, PATH, INTERNAL }
class EngineException(val failure:EngineFailure, val nativeEngineCode:NativeEngineCode?=null, val nativeEngineStage:NativeEngineStage?=null):java.io.IOException(engineFailureMessage(failure).render()) {
    val uiMessage get()=engineFailureMessage(failure)
}
private fun engineFailureMessage(failure:EngineFailure):dev.filmroom.i18n.UiMessage=when(failure){
    EngineFailure.GPU_COMPLETION_UNCERTAIN->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.gpu_completion_uncertain)
    EngineFailure.UNAVAILABLE->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_a4ca69371996)
    EngineFailure.CANCELLED->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_6c0813b39bb5)
    EngineFailure.IMAGE_SIZE->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_d5113f613aad)
    EngineFailure.BUDGET->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_8bbca1842388)
    EngineFailure.PROFILE->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_e46692a12a54)
    EngineFailure.PARAMETERS->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_fda570c695c8)
    EngineFailure.STORAGE->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_368306bc6068)
    EngineFailure.INCOMPLETE->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_77f7a824adc1)
    EngineFailure.PATH->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_9695c3a1a61a)
    EngineFailure.INTERNAL->dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_4e906ddf82d9)
}

internal data class EncodedReuseIdentity(val identity:String,val receipt:String)

/** Idle contention is retryable. It must never cancel the demand owner. */
internal class ZoomWorkBusy : Exception("Zoom worker busy")
internal class ZoomPreempted : CancellationException("Zoom yielded to foreground work")

/** A callback already copied by the limiter can outlive its lease. Close this
 * gate before releasing renderMutex so it cannot cancel the next frame. */
internal class ZoomPreemption(private val worker:Job,private val cancelNative:()->Unit):AutoCloseable {
    private var open=true
    @Synchronized fun preempt() {
        if(!open)return
        open=false
        worker.cancel(ZoomPreempted())
        cancelNative()
    }
    @Synchronized override fun close(){open=false}
}

/** A 3072 planning call owns no image memory. Only cancellation while waiting
 * or after a normal return is safe for the warm 2048 handle. Once decoding
 * begins, the render's stricter native completion rules take over. */
internal class ZoomPlanProbe {
    private var safeToCancel=true
    private var rejected=false

    fun requireFit(job:kotlin.coroutines.CoroutineContext,probe:()->Boolean) {
        job.ensureActive()
        safeToCancel=false
        val fits=try {probe()}catch(_:UnsatisfiedLinkError){true} // The real render always enforces its plan.
        safeToCancel=true
        job.ensureActive()
        if(!fits) {
            rejected=true
            throw EngineException(EngineFailure.BUDGET)
        }
        safeToCancel=false
    }

    fun canKeepHandle(job:kotlin.coroutines.CoroutineContext,failure:Throwable):Boolean =
        failure.suppressed.isEmpty() && safeToCancel &&
            ((failure is CancellationException && !job.isActive) ||
                (rejected && failure is EngineException && failure.failure==EngineFailure.BUDGET))
}

class FilmEngine internal constructor(private val context: Context, sharedInput:dev.filmroom.io.RefinedPreviewSourceOwner?) {
    constructor(context:Context):this(context,null)
    private val ownsSources=sharedInput==null
    internal fun zoomPeer()=FilmEngine(context.applicationContext,refinedSources)
    @Volatile private var completedEncodedReuse:EncodedReuseIdentity?=null
    internal fun completedEncodedReuseIdentity()=completedEncodedReuse
    /** Optional read-only probe. An old/fake ABI, unavailable memory or quarantined GPU is a miss. */
    internal suspend fun encodedReuseIdentity(width:Int,height:Int,parameters:EditorState):String? {
        // A warm export can bypass planExport/exportSpool, so its optional probe
        // must also preempt speculative front work before waiting for the handle.
        cancelPrewarm()
        return renderMutex.withLock {
            withContext(Dispatchers.IO) { optionalEncodedReuse {
                if(unavailable!=null || closed)return@optionalEncodedReuse null
                val data=copyData();val budget=memoryBudgetMiB()
                val probe=JSONObject(NativeFilmBridge.nativeEncodedReuseProbe(nativeParameters(parameters,"export",budget))).optJSONObject("identity") ?: return@optionalEncodedReuse null
                encodedIdentity(data,width,height,parameters,budget,probe)
            } }
        }
    }
    private suspend fun <T> optionalEncodedReuse(work:suspend ()->T?):T? = try {work()}catch(c:CancellationException){throw c}catch(_:Exception){null}catch(_:LinkageError){null}catch(_:OutOfMemoryError){null}
    private suspend fun encodedIdentity(data:File,width:Int,height:Int,parameters:EditorState,budget:Int,probe:JSONObject):String? {
        val job=currentCoroutineContext()
        val marker=File(data,".prepared-v2")
        val dataHash=VersionedEngineAssets.verifiedRevision(marker)
            ?: dev.filmroom.export.EncodedPayloadCache.hashFile(marker,4L*1024*1024){job.ensureActive()} ?: return null
        return dev.filmroom.export.EncodedPayloadCache.key("encoded-science-v1",width.toString(),height.toString(),nativeParameters(parameters,"export",budget),dataHash,probe.toString()).digest
    }

    val unavailable: String? get() = NativeFilmBridge.loadError?.let { dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0a9765e80ef5) }
    private val renderMutex=Mutex()
    // Set only by the renderMutex owner. A speculative cache acquired after
    // admission must also leave the editor's QUICK allowance available.
    @Volatile private var zoomQuickSpareBytes=0L
    private fun retainRefinement(bytes:Long,onPressure:(()->Unit)?=null):AutoCloseable =
        NativeWorkReservations.retainWithHeadroom(bytes,NativeWorkReservations.snapshot(context),zoomQuickSpareBytes,onPressure)
    private val preparedAssets=PreparedAssetsOwner(
        configureNative={ owner,bytes -> checkPreparedAssetsResult(JSONObject(NativeFilmBridge.nativeSetPreparedAssetsBudget(owner,bytes))) },
        reserve=::retainRefinement,
    )
    private fun supportsPreparedAssets(caps:JSONObject)=caps.opt("preparedSpectralCacheAbi")==1 &&
        caps.opt("preparedSpectralCacheBudgetBytes").let { it==PreparedAssetsOwner.BYTES || it==PreparedAssetsOwner.BYTES.toInt() }
    private val refinedSources=sharedInput ?: dev.filmroom.io.RefinedPreviewSourceOwner(
        reserve={bytes,pressure->NativeWorkReservations.retainInput(bytes,NativeWorkReservations.snapshot(context),
            maxOf(zoomQuickSpareBytes,NativeWorkReservations.quickAdmissionBytes()),pressure)},
    )
    @Volatile private var handle = 0L
    private val handleLock = Any()
    private val previewStageCache=PreviewStageCacheOwner(
        { id,bytes->NativeFilmBridge.nativeSetPreviewCacheBudget(id,bytes) },
        { bytes,pressure->NativeWorkReservations.retain(bytes,{NativeWorkReservations.snapshot(context)},pressure) },
    )
    private val refinedStageCache=PreviewStageCacheOwner(
        { id,bytes->NativeFilmBridge.nativeSetRefinedCacheBudget(id,bytes) },
        ::retainRefinement,
    )
    /** Native retirement may wait for the current render. Never block the UI,
     * destroy an active handle or invalidate QUICK when refinement yields. */
    internal fun trimRefinedCache() {
        CoroutineScope(Dispatchers.IO).launch { runCatching { retireRefinedCaches() } }
    }
    internal fun forgetRefinedInputs(removed:List<PhotoSource>)=refinedSources.forget(removed)
    /** Retire GPU stage/zoom caches when an export starts, leaving passive
     * [refinedSources] warm unless [NativeWorkReservations] evicts it under pressure. */
    internal fun trimRefinedStagesForExport() {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                renderMutex.withLock {
                    try { refinedStageCache.retire() } finally { preparedAssets.retireZoom() }
                }
            }
        }
    }
    /** Original detail needs a completed handoff before sampling the ledger.
     * Failed native acknowledgements keep their existing charges. */
    internal suspend fun retireRefinedCaches(forOriginal:Boolean=false)=withContext(Dispatchers.IO) {
        renderMutex.withLock {
            // A direct original view on a roomy device used to drop even the
            // shared, verified inputs, forcing both 2K and 3K to be reread on
            // return. Never retain stages here or under explicit pressure.
            val keepInputs=forOriginal && !ownsSources && runCatching {
                NativeWorkReservations.canKeepInputsForDetail(NativeWorkReservations.snapshot(context))
            }.getOrDefault(false)
            retireRefinedLocked(keepInputs)
        }
    }
    private fun retireRefinedLocked(keepInputs:Boolean) {
        if(!keepInputs)refinedSources.retire()
        try { refinedStageCache.retire() } finally { preparedAssets.retireZoom() }
    }
    private val prewarmGeneration=java.util.concurrent.atomic.AtomicLong()
    private var prewarmOwner=0L
    fun cancelPrewarm() { synchronized(handleLock) {
        val token=prewarmGeneration.incrementAndGet()
        if(handle!=0L && prewarmOwner==handle)NativeFilmBridge.nativeInvalidatePrewarm(handle,token)
    } }
    fun cancel() { cancelPrewarm();synchronized(handleLock) { if(handle != 0L) NativeFilmBridge.nativeCancel(handle) } }
    internal fun trimExportReuse(reserveBytes:Long) { synchronized(handleLock) { if(handle!=0L)runCatching { NativeFilmBridge.nativeTrimExportReuse(handle,reserveBytes) } } }
    @Volatile private var closed=false
    private var preparedHandleDirectory:String?=null
    private fun ensureHandle(data:File):Long=synchronized(handleLock) {
        check(!closed) { "Engine owner closed" }
        if(handle!=0L && preparedHandleDirectory!=data.absolutePath)resetHandle()
        if(handle==0L){
            val created=NativeFilmBridge.nativeCreate(data.absolutePath)
            if(created==0L)throw EngineException(EngineFailure.UNAVAILABLE)
            handle=created;preparedHandleDirectory=data.absolutePath
        }
        handle
    }
    private fun resetHandle()=synchronized(handleLock) {
        previewStageCache.retire()
        refinedStageCache.retire()
        // Native zero-budget acknowledgement waits for render_lock and all front
        // leases to drain. Never destroy the registry entry before retirement.
        preparedAssets.retire()
        val previous=detachHandleLocked()
        if(previous!=0L)NativeFilmBridge.nativeDestroy(previous)
    }
    private fun detachHandleLocked():Long {
        val previous=handle
        handle=0L
        preparedHandleDirectory=null
        return previous
    }
    private fun resetAfterFailure(cause:Throwable) {
        try { resetHandle() } catch(cleanup:Throwable) { if(cleanup!==cause)cause.addSuppressed(cleanup) }
    }
    /** Retire only once the serialized native call has returned; never free a running engine. */
    fun close() {
        cancelPrewarm()
        synchronized(handleLock){if(closed)return;closed=true;if(handle!=0L)NativeFilmBridge.nativeCancel(handle)}
        CoroutineScope(Dispatchers.IO).launch {
            renderMutex.withLock {
                try {
                    val previous=synchronized(handleLock) {
                        previewStageCache.close()
                        refinedStageCache.close()
                        detachHandleLocked()
                    }
                    preparedAssets.closeAfterRetirement {
                        if(previous!=0L)NativeFilmBridge.nativeDestroy(previous)
                    }
                } catch(cancel:CancellationException) {
                    throw cancel
                } catch(failure:Exception) {
                    // A negative acknowledgement keeps the handle and its charge.
                    // A detached close has no render caller to receive the error.
                    val cleanup=Diagnostics.begin(Operation.CLEANUP)
                    Diagnostics.event(cleanup,Stage.ERROR,OperationTrace.failureInfo(failure,0),ErrorCode.CLEANUP_UNCERTAIN)
                    Diagnostics.end(cleanup,Outcome.FAILED)
                } finally {
                    if(ownsSources)refinedSources.close()
                }
            }
        }
    }
    internal fun prepareHandleIfIdle(data:File) {
        if(closed || unavailable!=null || ExportWorkAdmissions.prewarmBlocked || !renderMutex.tryLock())return
        try {
            if(!closed && handle==0L)ensureHandle(data)
        } finally {renderMutex.unlock()}
    }
    private suspend fun copyData():File=VersionedEngineAssets.prepare(context)
    /** Only verified local assets and source-independent front data. Holding
     * renderMutex pins this handle, while cancellation uses the separate token. */
    internal suspend fun prewarmFront(parameters:EditorState,allowed:()->Boolean):String {
        if(!allowed())return "cancelled"
        if(unavailable!=null || closed)return "unavailable"
        if(!renderMutex.tryLock())return "busy"
        // Successive idle jobs can share the handle. A foreground callback
        // copied before the previous job retired must not cancel this one.
        val token=prewarmGeneration.incrementAndGet()
        // A private, one-attempt executor avoids changing Default/IO pool thread
        // priority. No thread survives the attempt; all I/O stays off the UI.
        var dispatcher:ExecutorCoroutineDispatcher?=null
        try {
            val worker=java.util.concurrent.Executors.newSingleThreadExecutor { work -> Thread(work,"film-front-prewarm") }.asCoroutineDispatcher()
            dispatcher=worker
            return withContext(worker) {
                if(runCatching{android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)}.isFailure)return@withContext "priority_unavailable"
                if(!allowed() || token!=prewarmGeneration.get())return@withContext "cancelled"
                val data=VersionedEngineAssets.preparedForPrewarm(context) ?: return@withContext "assets_not_ready"
                val created=ensureHandle(data)
                val armed=synchronized(handleLock){
                    if(token!=prewarmGeneration.get())false else {
                        prewarmOwner=created;NativeFilmBridge.nativeInvalidatePrewarm(created,token);true
                    }
                }
                if(!armed)return@withContext "cancelled"
                // Admission/retirement is outside native render_lock. Keep this
                // exact existing passive owner, never a second speculative cache.
                // The passive slot is acquired before tryRunIdle. Reserve QUICK
                // here too, even if the following active admission is denied.
                zoomQuickSpareBytes=NativeWorkReservations.quickAdmissionBytes()
                if(!preparedAssets.prepare(created))return@withContext "passive_budget"
                val preempted=java.util.concurrent.atomic.AtomicBoolean()
                fun preempt()=synchronized(handleLock) {
                    // A delayed idle callback must not invalidate a new owner's ticket.
                    if(token==prewarmGeneration.get() && prewarmOwner==created) {
                        preempted.set(true)
                        cancelPrewarm()
                    }
                }
                try {
                    NativeWorkReservations.tryRunIdle(64L*NativeMemoryPolicy.MIB,{NativeWorkReservations.snapshot(context)},
                        ::preempt,NativeWorkReservations.quickAdmissionBytes(),busyAsFailure=true) {
                        if(preempted.get())return@tryRunIdle "foreground_preempted"
                        if(!allowed() || token!=prewarmGeneration.get())return@tryRunIdle "cancelled"
                        val result=JSONObject(NativeFilmBridge.nativePrewarmFront(created,token,nativeParameters(parameters,"preview",memoryBudgetMiB())))
                        when {
                            result.opt("ok")==true->result.optString("outcome","native_rejected")
                            preempted.get()->"foreground_preempted"
                            token!=prewarmGeneration.get()->"cancelled"
                            else->"native_rejected"
                        }
                    } ?: "active_budget"
                } catch(busy:DetailUnavailable) {
                    if(busy.code!="WORKER_BUSY")throw busy
                    "busy"
                }
            }
        } finally {
            // withContext cannot finish this finally until blocking JNI returns.
            // The active scratch reservation therefore never releases early.
            synchronized(handleLock){prewarmOwner=0L}
            zoomQuickSpareBytes=0L
            try {dispatcher?.close()} finally {renderMutex.unlock()}
        }
    }
    internal fun settledPreviewEdge(source:Bitmap)=
        NativeMemoryPolicy.previewEdge(memoryBudgetMiB(),true,source.width,source.height)
    /** Start only a cancellable spool read during a pinch or settled fit. The
     * settled render takes the same lock, so an unfinished read is joined once
     * instead of being aborted and repeated. The editor has its own engine. */
    // A hint only. Never spend projected evictions. The worker checks the actual
    // reservations again after metering and before entering the native plan.
    internal suspend fun maximumZoomSample()=withContext(Dispatchers.Default) {
        val caps=try { JSONObject(NativeFilmBridge.capabilitiesJson) } catch(_:LinkageError){return@withContext null}
        if(!PreviewNativeContract.supportsZoomBudget(caps))return@withContext null
        val memory=NativeWorkReservations.snapshot(context)
        val budget=NativeMemoryPolicy.chooseZoomBudgetMiB(memory,PreviewNativeContract.supportsStagedZoomBudget(caps),
            PreviewNativeContract.supportsCompactZoom(caps))
        NativeWorkReservations.zoomSample(memory,budget ?: 0)
    }
    internal fun zoomSourceReady(photo:PhotoSource,revision:String)=
        refinedSources.ready(photo,dev.filmroom.roi.ZoomFramePolicy.FIRST_EDGE,revision)
    internal suspend fun prepareZoomSource(photo:PhotoSource,revision:String) {
        if(!processRefinedGpu.available || zoomSourceReady(photo,revision) || !backgroundPreviewAllowed(context))return
        if(photo.linearFile==null || closed || unavailable!=null || ExportWorkAdmissions.prewarmBlocked)return
        withContext(Dispatchers.IO) {
            if(!renderMutex.tryLock())return@withContext
            try {
                val edge=dev.filmroom.roi.ZoomFramePolicy.FIRST_EDGE
                val size=PhotoLimits.fit(photo.originalWidth,photo.originalHeight,edge)
                val snapshot=NativeWorkReservations.snapshot(context)
                val budget=NativeMemoryPolicy.chooseBudgetMiB(snapshot.availableBytes,snapshot.thresholdBytes,snapshot.lowMemory) ?: return@withContext
                if(budget<NativeMemoryPolicy.REFINED_MIN_BUDGET_MIB ||
                    !NativeMemoryPolicy.zoomFrameFloorFits(size.width,size.height,budget,true))return@withContext
                // Direct RGB input plus row scratch. The limiter adds its own
                // safety allowance and charges the retained input separately.
                val bytes=12L*size.width*size.height+2*NativeMemoryPolicy.MIB
                val reader=currentCoroutineContext().job
                NativeWorkReservations.tryRunIdle(bytes,{snapshot},{reader.cancel()},NativeWorkReservations.quickAdmissionBytes()) {
                    if(!closed && !ExportWorkAdmissions.prewarmBlocked)refinedSources.prefetchLinear(photo,edge,revision)
                }
            } finally {renderMutex.unlock()}
        }
    }
    /** Independent, explicit zoom tier; never falls back to a cosmetically enlarged preview. */
    suspend fun renderZoom(source:Bitmap,photo:PhotoSource,parameters:EditorState,edge:Int,automatic:Boolean=false):Bitmap {
        require(edge==2048 || edge==3072)
        require(dev.filmroom.roi.ZoomFramePolicy.supportsPresentation(parameters,photo))
        return try {renderInternal(source,parameters,"zoom-preview",photo,true,edge,automatic)}
        catch(_:ZoomPreempted) {
            currentCoroutineContext().ensureActive()
            throw ZoomWorkBusy()
        }
    }
    suspend fun render(source:Bitmap,parameters:EditorState,mode:String,photo:PhotoSource?=null,settled:Boolean=false):Bitmap =
        renderInternal(source,parameters,mode,photo,settled,NativeMemoryPolicy.REFINED_PREVIEW_EDGE)
    private suspend fun renderInternal(source: Bitmap, parameters: EditorState, mode: String, photo:PhotoSource?,settled:Boolean,refinementEdge:Int,automatic:Boolean=false): Bitmap = ownedBitmap { capture -> OperationTrace.run(Operation.PREVIEW_RENDER,parameters.safeInfo(source.width,source.height)) { trace ->
        trace.previewStage(PreviewFailureStage.CANCEL_PREWARM)
        if(mode=="preview")NativeWorkReservations.preemptIdle()
        cancelPrewarm()
        val timing=currentCoroutineContext()[PreviewDiagnosticContext]?.timing
        timing?.operation(trace.id.value);timing?.mark(PreviewTimingPoint.RENDER_QUEUED)
        trace.previewStage(PreviewFailureStage.WAIT_FOR_WORKER)
        renderMutex.withLock { timing?.mark(PreviewTimingPoint.MUTEX_ACQUIRED);withContext(Dispatchers.Default) renderWork@{
        timing?.mark(PreviewTimingPoint.WORKER_STARTED)
        trace.previewStage(PreviewFailureStage.LOAD_ENGINE)
        if(unavailable!=null || closed)throw EngineException(EngineFailure.UNAVAILABLE)
        val job=currentCoroutineContext()
        val preparationStart=System.nanoTime()
        trace.previewStage(PreviewFailureStage.SOURCE_PREPARATION)
        var budget=memoryBudgetMiB()
        val preImaging=parameters.filmBorder && parameters.filmBorderStage==1
        val zoomRequested=mode=="zoom-preview"
        require(refinementEdge==NativeMemoryPolicy.REFINED_PREVIEW_EDGE || (zoomRequested && refinementEdge in setOf(2048,3072)))
        if((mode=="preview" || zoomRequested) && settled && parameters.useGpu && photo!=null &&
            maxOf(photo.originalWidth,photo.originalHeight)>NativeMemoryPolicy.DETAIL_PREVIEW_EDGE &&
            budget>=NativeMemoryPolicy.REFINED_MIN_BUDGET_MIB) {
            trace.previewStage(PreviewFailureStage.CAPABILITIES)
            val capabilities=try{JSONObject(NativeFilmBridge.capabilitiesJson)}catch(_:UnsatisfiedLinkError){JSONObject()}
            if((if(zoomRequested)PreviewNativeContract.supportsZoomRefinedBitmap(capabilities,refinementEdge)else PreviewNativeContract.supportsRefinedBitmap(capabilities)) && (!preImaging || capabilities.optInt("preImagingAbi")==1)) {
                val refined=processRefinedGpu.attempt(zoomRequested,{retireRefinedLocked(false)}) {
                    val allowCache=!preImaging && refinementEdge<=2048 && PreviewNativeContract.supportsRefinedCache(capabilities)
                    val probeZoom=refinementEdge==NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE && capabilities.opt("zoomPlanAbi")==1
                    val zoomBudgetAbi=zoomRequested && PreviewNativeContract.supportsZoomBudget(capabilities)
                    val staged=probeZoom && PreviewNativeContract.supportsStagedZoomBudget(capabilities)
                    val compact=staged && PreviewNativeContract.supportsCompactZoom(capabilities)
                    if(probeZoom && zoomBudgetAbi) {
                        budget=NativeMemoryPolicy.chooseZoomBudgetMiB(NativeWorkReservations.snapshot(context),staged,compact)
                            ?: throw EngineException(EngineFailure.BUDGET)
                    }
                    renderRefined(photo,parameters,budget,trace,timing,capture,refinementEdge,
                        allowCache,probeZoom,zoomBudgetAbi,staged && budget>512,compact,supportsPreparedAssets(capabilities),automatic)
                }
                if(refined!=null)return@renderWork refined
                // GPU declined this tier or the plan did not fit. All leases
                // have unwound. Re-admit one real detail frame at the current budget.
                trace.previewStage(PreviewFailureStage.SOURCE_PREPARATION)
                budget=memoryBudgetMiB()
            }
        }
        if(zoomRequested)throw EngineException(EngineFailure.BUDGET)
        val frameEdge=NativeMemoryPolicy.previewEdge(budget,settled,source.width,source.height)
        // Memory may have changed since scheduling. Don't overwrite QUICK with another 512.
        if(settled && frameEdge==NativeMemoryPolicy.QUICK_PREVIEW_EDGE)throw EngineException(EngineFailure.BUDGET)
        // Budget the complete frame, not merely the photograph. Use frozen geometry to
        // choose the source grid before decoding RAW or allocating the composite.
        val edge=if(preImaging){
            var candidate=frameEdge
            repeat(4){
                val ratio=minOf(1.0,candidate.toDouble()/maxOf(source.width,source.height))
                val probe=dev.filmroom.border.PreImagingInput.snapshot(parameters,
                    (source.width*ratio).toInt().coerceAtLeast(1),(source.height*ratio).toInt().coerceAtLeast(1),
                    photo?.originalWidth ?: source.width,photo?.originalHeight ?: source.height)
                val fullEdge=maxOf(probe.outputWidth,probe.outputHeight)
                if(fullEdge>frameEdge)candidate=(candidate.toDouble()*frameEdge/fullEdge).toInt().coerceAtLeast(1)
            }
            candidate
        }else frameEdge
        val sourceRevision=photo?.previewSourceRevision()
        refinedStageCache.retireUnlessSource(sourceRevision)
        val raw=photo?.linearPreview(edge)
        timing?.mark(PreviewTimingPoint.SOURCE_READY)
        val scale=if(raw==null && maxOf(source.width,source.height)>edge)edge.toDouble()/maxOf(source.width,source.height) else 1.0
        val sourceWidth=raw?.width ?: (source.width*scale).toInt().coerceAtLeast(1)
        val sourceHeight=raw?.height ?: (source.height*scale).toInt().coerceAtLeast(1)
        val border=if(preImaging)dev.filmroom.border.PreImagingInput.snapshot(parameters,sourceWidth,sourceHeight,
            photo?.originalWidth ?: source.width,photo?.originalHeight ?: source.height)else null
        val width=border?.outputWidth ?: sourceWidth
        val height=border?.outputHeight ?: sourceHeight
        val count=Math.multiplyExact(width,height)
        require(count<=NativeMemoryPolicy.DETAIL_PREVIEW_EDGE*NativeMemoryPolicy.DETAIL_PREVIEW_EDGE)
        // Admit the actual complete canvas (including rails), not only the aperture.
        // Refuse insufficient memory before engine/cache/result allocation.
        if(!NativeMemoryPolicy.previewFitsBudget(width,height,budget))throw EngineException(EngineFailure.BUDGET)
        if(settled && !NativeMemoryPolicy.detailFits(width,height,budget))throw EngineException(EngineFailure.BUDGET)
        trace.previewStage(PreviewFailureStage.ASSET_PREPARATION)
        timing?.mark(PreviewTimingPoint.ASSETS_START)
        val data=VersionedEngineAssets.preparePreview(context);job.ensureActive()
        timing?.mark(PreviewTimingPoint.ASSETS_READY)
        timing?.handle(synchronized(handleLock){handle==0L})
        trace.previewStage(PreviewFailureStage.METERING)
        val metering=if(parameters.autoExposure) {
            // A missing full source must never silently meter the display image/ROI.
            val fullSource=photo ?: throw EngineException(EngineFailure.PARAMETERS)
            PreviewMetering.resolve(fullSource,context.applicationContext.dataDir,parameters.metering) { NativeWorkReservations.snapshot(context) }
        }else null
        timing?.mark(PreviewTimingPoint.METER_READY)
        val raster=border?.let{dev.filmroom.border.BorderCatalog.resolve(it){job.ensureActive()}}
        val compositeBytes=if(border!=null)dev.filmroom.border.PreImagingInput.previewWorkingBytes(border,checkNotNull(raster),parameters.imprint.enabled)+sourceWidth.toLong()*sourceHeight*4L else 0L
        val compositeLease=if(border!=null){
            val heap=Runtime.getRuntime().let{it.maxMemory()-it.totalMemory()+it.freeMemory()}
            if(heap<compositeBytes+dev.filmroom.border.BorderMemoryAdmission.HEAP_MARGIN_BYTES)throw EngineException(EngineFailure.BUDGET)
            NativeWorkReservations.retain(compositeBytes,{NativeWorkReservations.snapshot(context)})
        }else null
        try {
        val composite=if(border!=null) {
            val imprint=dev.filmroom.imprint.ImprintPlan.create(parameters.imprint,photo?.photoMetadata ?: dev.filmroom.io.PhotoMetadata.unavailable(),
                border.outputWidth,border.outputHeight,border)
            run {
                val scaled=if(raw==null && (source.width!=sourceWidth || source.height!=sourceHeight))
                    Bitmap.createScaledBitmap(source,sourceWidth,sourceHeight,true)else null
                try {dev.filmroom.border.PreImagingInput.preview(if(raw==null)scaled ?: source else null,raw,border,checkNotNull(raster),imprint){job.ensureActive()}}
                finally {scaled?.recycle()}
            }
        }else null
        trace.previewStage(PreviewFailureStage.CACHE_IDENTITY)
        val sourceIdentity=if(photo!=null && mode=="preview") {
            check(photo.previewSourceRevision()==sourceRevision){"Source changed during preview preparation"}
            val dataRevision=PreviewAssetIdentity.revision(data,job)
            JSONObject().put("sourceRevision",sourceRevision)
                .put("mappingRevision","oriented-original-v1:${photo.mimeType}:${photo.originalWidth}x${photo.originalHeight}:linear=${raw!=null}:input=${source.width}x${source.height}:output=${width}x${height}:${if(raw!=null)"linear-bilinear-center-v1" else "srgb-area-box-then-linearize-v1"}")
                .put("dataRevision",dataRevision).apply {
                    if(border!=null){
                        val identity=java.security.MessageDigest.getInstance("SHA-256")
                            .digest((border.json()+parameters.json()).toByteArray(Charsets.UTF_8))
                            .joinToString(""){"%02x".format(it)}
                        put("mappingRevision",getString("mappingRevision")+":"+dev.filmroom.border.PreImagingInput.ALGORITHM+":"+identity)
                    }
                }
        }else null
        trace.previewStage(PreviewFailureStage.CREATE_HANDLE)
        timing?.mark(PreviewTimingPoint.HANDLE_START)
        val created=ensureHandle(data)
        timing?.mark(PreviewTimingPoint.HANDLE_READY)
        trace.previewStage(PreviewFailureStage.CAPABILITIES)
        val caps=try { JSONObject(NativeFilmBridge.capabilitiesJson) } catch(_:UnsatisfiedLinkError) { throw EngineException(EngineFailure.UNAVAILABLE) }
        if(!PreviewNativeContract.supportsBitmap(caps))throw EngineException(EngineFailure.UNAVAILABLE)
        if(preImaging && caps.optInt("preImagingAbi")!=1)throw EngineException(EngineFailure.UNAVAILABLE)
        trace.previewStage(PreviewFailureStage.PREPARED_CACHE)
        if(supportsPreparedAssets(caps)) {
            // Passive prepared bytes remain charged between renders, separately
            // from active preview scratch. Pressure can disable reuse safely.
            preparedAssets.prepare(created)
        }
        trace.previewStage(PreviewFailureStage.PREVIEW_CACHE)
        val cacheSupported=sourceIdentity!=null && PreviewNativeContract.supportsStageCache(caps) &&
            PreviewStageCacheOwner.candidateFits(width,height,budget)
        val cacheEligible=if(cacheSupported) {
            // A denied passive lease uses the original cold parameters and
            // reservation. Once admitted, retain the active candidate charge for
            // this request even if later pressure retires the passive owner.
            previewStageCache.prepare(created,sourceIdentity!!.toString(),width,height)
        }else {
            previewStageCache.retire()
            false
        }
        trace.previewStage(PreviewFailureStage.PARAMETERS)
        val previewParams=JSONObject(nativeParameters(parameters,mode,budget)).apply {
            metering?.let { put("previewMetering",it.json()) }
            border?.let{put("preImaging",dev.filmroom.border.PreImagingInput.nativeJson(it))}
            if(cacheEligible)sourceIdentity?.let{put("previewSource",it)}
        }.toString()
        val preparationMs=(System.nanoTime()-preparationStart)/1_000_000
        // Never pool a displayed Bitmap: stale View/StateFlow readers may still own it.
        val allocationStart=System.nanoTime()
        trace.previewStage(PreviewFailureStage.BITMAP_ALLOCATION)
        val rendered=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val allocationMs=(System.nanoTime()-allocationStart)/1_000_000
        timing?.mark(PreviewTimingPoint.PREPARED)
        var delivered=false
        try {
            job.ensureActive()
            trace.mark(Stage.NATIVE_ENTER,SafeInfo(width=width,height=height,memoryBudgetMiB=budget,previewPreparationMs=preparationMs,previewAllocationMs=allocationMs))
            var jniWallMs:Long?=null
            timing?.mark(PreviewTimingPoint.RESERVATION_REQUESTED)
            trace.previewStage(PreviewFailureStage.RESERVATION)
            val result=withNativeReservation(NativeWorkReservations.previewEstimate(width,height)+(if(cacheEligible)PreviewStageCacheOwner.candidateBytes(width,height)else 0L)) {
                timing?.mark(PreviewTimingPoint.JNI_ENTER)
                trace.previewStage(PreviewFailureStage.NATIVE_RENDER)
                val jniStart=System.nanoTime()
                try {
                    if(composite!=null)NativeFilmBridge.nativeRenderLinearBitmap(created,composite.buffer(),rendered,width,height,previewParams)
                    else if(raw==null)NativeFilmBridge.nativeRenderBitmap(created,source,rendered,width,height,previewParams)
                    else NativeFilmBridge.nativeRenderLinearBitmap(created,raw.buffer(),rendered,width,height,previewParams)
                } finally { jniWallMs=(System.nanoTime()-jniStart)/1_000_000;timing?.mark(PreviewTimingPoint.JNI_EXIT) }
            }
            job.ensureActive()
            trace.previewStage(PreviewFailureStage.NATIVE_RESULT)
            val metadata=JSONObject(result)
            trace.mark(Stage.NATIVE_EXIT,GpuRuntimeInfo.withPreviewCache(metadata,GpuRuntimeInfo.fromNativeResult(metadata)).copy(previewJniWallMs=jniWallMs))
            checkNativeResult(metadata)
            trace.previewStage(PreviewFailureStage.SOURCE_VALIDATION)
            check(photo==null || photo.previewSourceRevision()==sourceRevision){"Source changed during preview"}
            trace.previewStage(PreviewFailureStage.OUTPUT_VALIDATION)
            check(PreviewNativeContract.outputMatches(metadata,width,height)) { "Invalid native preview result" }
            if(border!=null){
                dev.filmroom.border.PreImagingInput.restoreHoles(rendered,border,checkNotNull(raster)){job.ensureActive()}
                job[PreviewPresentationContext]?.border=border
            }
            capture(rendered);delivered=true;rendered
        } catch(t:Throwable) {
            // Cleanup must not replace the original diagnostic failure.
            resetAfterFailure(t)
            throw t
        }
        finally { if(!delivered && !rendered.isRecycled)rendered.recycle() }
        } finally {compositeLease?.close()}
    } } } }
    /** Dedicated GPU-only refinement. Its bounded native planner includes source,
     * result and tile working memory inside the SAME budget used by ordinary work.
     * Budget rejection may use the ordinary settled tier. Other failures keep QUICK. */
    private suspend fun renderRefined(photo:PhotoSource,parameters:EditorState,requestedBudget:Int,trace:OperationTrace,
        timing:PreviewTiming?,capture:(Bitmap)->Unit,frameEdge:Int,allowCache:Boolean,probeZoom:Boolean,
        zoomBudgetAbi:Boolean,staged:Boolean,compact:Boolean,preparedSupported:Boolean,automatic:Boolean):Bitmap {
        val job=currentCoroutineContext()
        val sourceRevision=photo.previewSourceRevision()
        val zoom=frameEdge>NativeMemoryPolicy.REFINED_PREVIEW_EDGE
        val preImaging=parameters.preImagingBorder
        val grid=refinedGrid(photo.originalWidth,photo.originalHeight,parameters,frameEdge)
        val sourceEdge=grid.sourceEdge
        val linearInput=preImaging || photo.linearFile!=null
        fun fits(budget:Int)=NativeMemoryPolicy.zoomFrameFloorFits(grid.width,grid.height,budget,linearInput)
        if(zoom) {
            trace.previewStage(PreviewFailureStage.ZOOM_FRAME_FLOOR)
            trace.zoomAdmission(grid.width,grid.height,requestedBudget)
            if(!fits(requestedBudget))throw EngineException(EngineFailure.BUDGET)
        }
        // A fresh reading can move across a step between capability discovery
        // and idle admission. Clamp once before any native work or decode.
        // The parameter blob, lease, plan probe and result must all agree.
        fun admission(memory:NativeMemorySnapshot,pinnedBytes:Long):Int {
            val current=NativeMemoryPolicy.chooseZoomBudgetMiB(memory,staged,compact)
            trace.zoomAdmission(grid.width,grid.height,current?.coerceAtMost(requestedBudget))
            if(current==null || (!staged && current<requestedBudget) || (staged && current<=512))
                throw EngineException(EngineFailure.BUDGET)
            val budget=if(staged)NativeWorkReservations.stagedZoomBudgetMiB(memory,requestedBudget,compact,pinnedBytes)?.takeIf(::fits)
                ?: minOf(current,requestedBudget) else requestedBudget
            if(!fits(budget))throw EngineException(EngineFailure.BUDGET)
            trace.zoomAdmission(grid.width,grid.height,budget)
            return budget
        }
        // A rejected 3072 probe must not displace a usable 2048 cache.
        if(allowCache || probeZoom)refinedStageCache.retireUnlessSource(sourceRevision) else refinedStageCache.retire()
        trace.previewStage(PreviewFailureStage.ASSET_PREPARATION)
        timing?.mark(PreviewTimingPoint.ASSETS_START)
        val data=VersionedEngineAssets.preparePreview(context);job.ensureActive()
        timing?.mark(PreviewTimingPoint.ASSETS_READY)
        timing?.handle(synchronized(handleLock){handle==0L})
        trace.previewStage(PreviewFailureStage.METERING)
        val metering=if(parameters.autoExposure)PreviewMetering.resolve(photo,context.applicationContext.dataDir,parameters.metering){NativeWorkReservations.snapshot(context)}else null
        timing?.mark(PreviewTimingPoint.METER_READY)
        trace.previewStage(PreviewFailureStage.CREATE_HANDLE)
        timing?.mark(PreviewTimingPoint.HANDLE_START)
        val created=ensureHandle(data)
        timing?.mark(PreviewTimingPoint.HANDLE_READY)
        if(zoom && refinedStageCache.reservedFor(created)==0L)preparedAssets.retireZoom()
        // Capture before idle registration. Cancellation between ensureActive
        // and JNI entry must invalidate this frame, even before JNI starts.
        val zoomGeneration=if(zoomBudgetAbi) {
            val generation=try {NativeFilmBridge.nativeZoomGeneration(created)}
                catch(_:LinkageError){throw EngineException(EngineFailure.UNAVAILABLE)}
            if(generation<0L)throw EngineException(EngineFailure.UNAVAILABLE)
            generation
        }else null
        fun parametersForFrame(budget:Int,border:BorderSnapshot?,identity:JSONObject?)=JSONObject(nativeParameters(parameters,"preview",budget)).apply {
            if(zoom)put("zoomRefinementEdge",frameEdge)
            if(staged)put("zoomStagedBudgetAbi",1)
            zoomGeneration?.let{put("zoomGeneration",it)}
            identity?.let{put("previewSource",it)}
            metering?.let{put("previewMetering",it.json())}
            border?.let{put("preImaging",PreImagingInput.nativeJson(it))}
        }.toString()
        var rendered:Bitmap?=null
        var delivered=false
        var confirmedDrain=false
        var admitted=false
        val probe=if(probeZoom)ZoomPlanProbe()else null
        val linearBytes=if(zoom && !preImaging && photo.linearFile!=null)
            grid.width.toLong()*grid.height*12L else 0L
        val pinned=if(linearBytes>0L)refinedSources.pinLinear(photo,sourceEdge,sourceRevision,linearBytes)else null
        val handoff=if(linearBytes>0L && pinned==null)ZoomInputHandoff(linearBytes)else null
        try {
            timing?.mark(PreviewTimingPoint.RESERVATION_REQUESTED)
            trace.previewStage(PreviewFailureStage.RESERVATION)
            return withRefinedReservation(zoom,requestedBudget,created,automatic,pinned?.input?.bytes ?: 0L,handoff,::admission) { budget->
                admitted=true
                val preparationStart=System.nanoTime()
                trace.previewStage(PreviewFailureStage.SOURCE_PREPARATION)
                // The maximum tier never caches a stage. The probe and render
                // can use exactly the same parameters, including AE and pitch.
                val plannedParams=probe?.let {
                    trace.previewStage(PreviewFailureStage.ZOOM_PLAN_PROBE)
                    val request=parametersForFrame(budget,grid.frame,null)
                    val external=NativeMemoryPolicy.zoomExternalFloorBytes(grid.width,grid.height,linearInput)
                    it.requireFit(job) {
                        NativeFilmBridge.nativeZoomFrameFits(created,grid.width,grid.height,external,request)
                    }
                    trace.previewStage(PreviewFailureStage.SOURCE_PREPARATION)
                    request
                }
                val sourceStart=System.nanoTime()
                val prepaid:((Long,()->Unit)->AutoCloseable)?=handoff?.let{ ticket ->
                    { bytes,evict -> ticket.retain(bytes,NativeWorkReservations.snapshot(context),evict) }
                }
                if(pinned!=null)refinedSources.activatePinned(pinned)
                (pinned ?: refinedSources.acquire(photo,sourceEdge,prepaid)).use { borrowed ->
                    timing?.mark(PreviewTimingPoint.SOURCE_READY)
                    val sourceAcquireMs=(System.nanoTime()-sourceStart)/1_000_000
                    job.ensureActive()
                    check(photo.previewSourceRevision()==sourceRevision){"Source changed during refinement preparation"}
                    val input=borrowed.input
                    val sameGrid=input.width==grid.size.width && input.height==grid.size.height
                    val border=if(sameGrid)grid.frame else if(preImaging)PreImagingInput.snapshot(parameters,input.width,input.height,
                        photo.originalWidth,photo.originalHeight)else null
                    val raster=border?.let{dev.filmroom.border.BorderCatalog.resolve(it){job.ensureActive()}}
                    val width=border?.outputWidth ?: input.width;val height=border?.outputHeight ?: input.height
                    check(width in 1..frameEdge && height in 1..frameEdge)
                    val compositeBytes=if(border!=null)dev.filmroom.border.PreImagingInput.previewWorkingBytes(border,checkNotNull(raster),parameters.imprint.enabled)else 0L
                    val compositeLease=if(border!=null) {
                        val heap=Runtime.getRuntime().let{it.maxMemory()-it.totalMemory()+it.freeMemory()}
                        if(heap<compositeBytes+dev.filmroom.border.BorderMemoryAdmission.HEAP_MARGIN_BYTES)throw EngineException(EngineFailure.BUDGET)
                        retainRefinement(compositeBytes)
                    }else null
                    try {
                    val composite=if(border!=null) {
                        val imprint=dev.filmroom.imprint.ImprintPlan.create(parameters.imprint,photo.photoMetadata,width,height,border)
                        if(frameEdge>NativeMemoryPolicy.REFINED_PREVIEW_EDGE)
                            dev.filmroom.border.PreImagingInput.zoomPreview(input.bitmap,input.linear,border,checkNotNull(raster),imprint,frameEdge){job.ensureActive()}
                        else dev.filmroom.border.PreImagingInput.refinedPreview(input.bitmap,input.linear,border,checkNotNull(raster),imprint){job.ensureActive()}
                    }else null
                    trace.previewStage(PreviewFailureStage.PREVIEW_CACHE)
                    // Admission is optional and follows the active reservation. Neither
                    // eviction nor a denied lease may reduce the working frame budget.
                    val cacheAuthorized=if(allowCache && !ExportWorkAdmissions.prewarmBlocked)
                        refinedStageCache.prepareRefined(created,sourceRevision,width,height,frameEdge)
                    else { if(plannedParams==null || preImaging || ExportWorkAdmissions.prewarmBlocked)refinedStageCache.retire();false }
                    val cacheLimit=if(cacheAuthorized)refinedStageCache.reservedFor(created)else 0L
                    // Zoom has its own engine, so it never passes through QUICK's
                    // spectral admission. Reuse the same pressure-revocable owner.
                    if(zoom) {
                        job.ensureActive()
                        trace.previewStage(PreviewFailureStage.PREPARED_CACHE)
                        val allowed=preparedSupported && !ExportWorkAdmissions.prewarmBlocked
                        // A successful 3072 probe built the same pipeline needed
                        // by the real render. Keep only an existing, evictable
                        // lease until JNI drains. Do not admit a new lease.
                        if(plannedParams==null)preparedAssets.prepareZoom(created,frameEdge,width.toLong()*height,cacheLimit,allowed)
                        else if(!allowed)preparedAssets.retireZoom()
                    }
                    val identity=if(cacheAuthorized) {
                        trace.previewStage(PreviewFailureStage.CACHE_IDENTITY)
                        val mapping="refined-v1:${borrowed.sourceToken}:${sourceEdge}:${width}x${height}:linear=${input.linear!=null}"
                        JSONObject().put("sourceRevision",sourceRevision)
                            .put("mappingRevision",mapping)
                            .put("dataRevision",PreviewAssetIdentity.revision(data,job))
                    }else null
                    trace.previewStage(PreviewFailureStage.PARAMETERS)
                    val params=if(plannedParams!=null && sameGrid)plannedParams else parametersForFrame(budget,border,identity)
                    val preparationMs=(System.nanoTime()-preparationStart)/1_000_000
                    trace.previewStage(PreviewFailureStage.BITMAP_ALLOCATION)
                    val allocationStart=System.nanoTime()
                    val destination=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).also{rendered=it}
                    val allocationMs=(System.nanoTime()-allocationStart)/1_000_000
                    timing?.mark(PreviewTimingPoint.PREPARED)
                    trace.mark(Stage.NATIVE_ENTER,SafeInfo(width=width,height=height,memoryBudgetMiB=budget,previewPreparationMs=preparationMs,previewAllocationMs=allocationMs,
                        previewRefined=RefinedPreviewDiagnostics.source(sourceAcquireMs,borrowed.prefetched,borrowed.reused,borrowed.retained)))
                    job.ensureActive()
                    timing?.mark(PreviewTimingPoint.JNI_ENTER)
                    trace.previewStage(PreviewFailureStage.NATIVE_RENDER)
                    val started=System.nanoTime()
                    var jniMs:Long
                    val bench=dev.filmroom.PreviewExperiment
                    val signal=if(zoom && bench.running)bench.enter("hd$frameEdge") else null
                    val native=try {
                        if(composite!=null)NativeFilmBridge.nativeRenderRefinedLinearBitmap(created,composite.buffer(),destination,width,height,params)
                        else input.bitmap?.let{NativeFilmBridge.nativeRenderRefinedBitmap(created,it,destination,width,height,params)}
                            ?: NativeFilmBridge.nativeRenderRefinedLinearBitmap(created,checkNotNull(input.linear).buffer(),destination,width,height,params)
                    } catch(_:LinkageError) {throw EngineException(EngineFailure.UNAVAILABLE)}
                    finally {
                        signal?.let(bench::leave)
                        jniMs=(System.nanoTime()-started)/1_000_000
                        timing?.mark(PreviewTimingPoint.JNI_EXIT)
                    }
                    trace.previewStage(PreviewFailureStage.NATIVE_RESULT)
                    val result=JSONObject(native)
                    if(!job.isActive && PreviewNativeContract.confirmedRefinedCancellation(result)) {
                        if(plannedParams!=null)preparedAssets.retireZoom()
                        confirmedDrain=true
                        job.ensureActive()
                    }
                    trace.mark(Stage.NATIVE_EXIT,GpuRuntimeInfo.fromNativeResult(result).copy(previewJniWallMs=jniMs))
                    if(plannedParams!=null)preparedAssets.retireZoom()
                    processRefinedGpu.checkRefinedResult(result)
                    checkNativeResult(result)
                    trace.previewStage(PreviewFailureStage.SOURCE_VALIDATION)
                    check(photo.previewSourceRevision()==sourceRevision){"Source changed during refinement"}
                    trace.previewStage(PreviewFailureStage.OUTPUT_VALIDATION)
                    val externalBytes=(composite?.buffer()?.capacity()?.toLong() ?: input.bitmap?.let{it.rowBytes.toLong()*it.height} ?: checkNotNull(input.linear).buffer().capacity().toLong())+destination.rowBytes.toLong()*height
                    // ABI 3 only drops scanner planes for two active fields.
                    // Match MobileParams::runtime's paper and direct-route gate.
                    val printActive=parameters.hasPaper && (!parameters.hasFilm || parameters.outputRoute!="direct") &&
                        parameters.printDiffusionFilter!="off" && parameters.printDiffusionStrength>0f
                    val dual=printActive && parameters.diffusionFilter!="off" && parameters.diffusionStrength>0f
                    check(PreviewNativeContract.refinedOutputMatches(result,width,height,budget,externalBytes,frameEdge,
                        cacheAuthorized,cacheLimit,stagedZoom=staged,dualDiffusion=dual,printDiffusionActive=printActive)){"Invalid native refined-preview result/plan"}
                    // The verified native writer fills every RGBA pixel with alpha 255.
                    // Mark only an unframed zoom surface opaque so PhotoView can
                    // skip drawing a completely covered underlying bitmap.
                    if(zoom && border==null)destination.setHasAlpha(false)
                    if(cacheAuthorized && result.getJSONObject("refinedPlan").opt("cacheMode")=="off") {
                        refinedStageCache.retire()
                        if(zoom)preparedAssets.retireZoom()
                    }
                    confirmedDrain=true
                    job.ensureActive()
                    if(border!=null) {
                        dev.filmroom.border.PreImagingInput.restoreHoles(destination,border,checkNotNull(raster)){job.ensureActive()}
                        job[PreviewPresentationContext]?.border=border
                    }
                    runCatching { destination.prepareToDraw() }
                    capture(destination);delivered=true;destination
                    } finally {compositeLease?.close()}
                }
            }
        } catch(t:Throwable) {
            // A newer edit often preempts refinement. Preserve QUICK's prepared
            // state only if JNI returned a known terminal result and cleanup ran.
            val cancelledAfterDrain=confirmedDrain && t is CancellationException && !job.isActive && t.suppressed.isEmpty()
            val idleMiss=zoom && !admitted && (t is CancellationException || (t is EngineException && t.failure==EngineFailure.BUDGET)) && t.suppressed.isEmpty()
            val gpuRefused=t is RefinedGpuGate.Refused && t.suppressed.isEmpty()
            if(!idleMiss && !cancelledAfterDrain && !gpuRefused && probe?.canKeepHandle(job,t)!=true) {
                resetAfterFailure(t)
            }
            throw t
        } finally {
            pinned?.close()
            if(!delivered)rendered?.takeUnless{it.isRecycled}?.recycle()
        }
    }

    suspend fun planExport(width:Int,height:Int,parameters:EditorState,preImaging:JSONObject?=null):NativeExportPlan = OperationTrace.run(Operation.EXPORT_PLAN,parameters.safeInfo(width,height)) { trace ->
        cancelPrewarm()
        renderMutex.withLock { withContext(Dispatchers.IO) {
            if(unavailable!=null)throw EngineException(EngineFailure.UNAVAILABLE)
            val job=currentCoroutineContext();val budget=memoryBudgetMiB();val data=copyData();job.ensureActive()
            val created=ensureHandle(data)
            try {
                job.ensureActive();val plan=planForHandle(created,width,height,parameters,budget,preImaging)
                trace.mark(Stage.NATIVE_EXIT,SafeInfo(width=width,height=height,memoryBudgetMiB=budget,estimatedWorkingBytes=plan.workingBytes))
                plan
            } catch(t:Throwable){resetAfterFailure(t);throw t}
        } }
    }
    private fun planForHandle(created:Long,width:Int,height:Int,parameters:EditorState,budget:Int,preImaging:JSONObject?=null):NativeExportPlan {
        if(preImaging!=null && JSONObject(NativeFilmBridge.capabilitiesJson).optInt("preImagingAbi")!=1)throw EngineException(EngineFailure.UNAVAILABLE)
        val raw=JSONObject(try{NativeFilmBridge.nativePlanExport(created,width,height,exportParameters(parameters,budget,preImaging))}catch(_:LinkageError){throw EngineException(EngineFailure.UNAVAILABLE)})
        checkNativeResult(raw);val plan=raw.getJSONObject("plan")
        check(plan.getInt("width")==width && plan.getInt("height")==height)
        return NativeExportPlan(width,height,plan.getLong("inputBytes"),plan.getLong("outputBytes"),plan.getLong("estimatedScratchBytes"),plan.getLong("estimatedTotalLocalBytes"),plan.getLong("estimatedNativeWorkingBytes"),plan.getLong("checkpointReserveBytes"))
    }
    private fun requireExportSpace(plan:NativeExportPlan,inputExists:Boolean,workspace:File?=null) {
        val needed=Math.addExact(if(inputExists)ExportStoragePolicy.afterInput(plan)else ExportStoragePolicy.beforeInput(plan),if(workspace!=null)plan.checkpointReserveBytes else 0L)
        if(!ExportStoragePolicy.hasSpace(android.os.StatFs(context.cacheDir.absolutePath).availableBytes,needed))throw EngineException(EngineFailure.STORAGE)
    }
    private fun progressPacket(created:Long):JSONObject? = runCatching {
        val raw=synchronized(handleLock){if(handle!=created)return null;NativeFilmBridge.nativeGetProgress(created)}
        JSONObject(raw)
    }.getOrNull()
    private fun progress(data:JSONObject):EngineProgress? = runCatching {
        if(!data.optBoolean("ok")||!data.optBoolean("active")||data.optString("counterScope")!="current-pass")return null
        val phase=NativePhase.fromId(data.optString("stage"))?:return null
        EngineProgress(data.getLong("jobId"),data.getLong("passId"),phase,data.getLong("done"),data.getLong("total"),
            if(data.optString("stageCounterScope")=="stage-work" && data.optInt("displayStage") in 1..6)ExportDisplayProgress(data.getInt("displayStage"),data.getLong("stageDone"),data.getLong("stageTotal"))
            else ExportDisplayProgress.forNativePhase(phase.id)).let { value ->
                if(phase in setOf(NativePhase.GPU_FULL_CHAIN,NativePhase.GPU_BANDED_CHAIN,NativePhase.GPU_TILED_CHAIN,NativePhase.GPU_DIFFUSION_PREPASS))
                    value.copy(display=value.display.copy(gpu=(GpuWorkProgress.fromJson(data)?:GpuWorkProgress()).copy(prepass=phase==NativePhase.GPU_DIFFUSION_PREPASS)))
                else value
            }
    }.getOrNull()
    private suspend fun exportWithProgress(created:Long,input:File,output:File,width:Int,height:Int,parameters:EditorState,budget:Int,trace:OperationTrace,onProgress:((EngineProgress)->Unit)?,workspace:File?=null,progressOnMain:Boolean=true,cacheDiskReserveBytes:Long=0,preImaging:JSONObject?=null,preserveHighlights:Boolean=false,checkpointed:Boolean=true,allowCommittedOutput:Boolean=false):String = coroutineScope {
        // Both file and spool exports have already paid for their full
        // working set. An optional passive lease never waits or evicts.
        val preparedSupported=try {
            supportsPreparedAssets(JSONObject(NativeFilmBridge.capabilitiesJson))
        } catch(_:UnsatisfiedLinkError) {false} catch(_:org.json.JSONException) {false}
        if(preparedSupported)preparedAssets.prepare(created)
        // A warmed handle has monotonic native job IDs; only active progress is published.
        // Filename derives exclusively from this Kotlin-owned output, never a native supplied path.
        val scanPreview=scanPreviewForOutput(output,workspace)
        val priorJobId=(progressPacket(created)?.opt("jobId") as? Number)?.toLong()?:-1L
        var latest:EngineProgress?=null
        val presentation=GpuExportPresentation()
        var lastFallback:GpuReason?=null
        var lastGpuWork:SafeInfo?=null
        suspend fun recordGpuMetadata(data:JSONObject) {
            // Never attach a warmed handle's previous job to this export.
            GpuRuntimeInfo.fallbackFromProgress(data,priorJobId)?.let { info ->
                if(info.gpuReason!=lastFallback){trace.mark(Stage.NATIVE_PROGRESS,info);lastFallback=info.gpuReason}
            }
            GpuRuntimeInfo.workFromProgress(data,priorJobId)?.let { info ->
                if(info!=lastGpuWork){trace.mark(Stage.NATIVE_PROGRESS,info);lastGpuWork=info}
            }
        }
        val polling=launch(Dispatchers.IO) {
            var lastPass=-1L;var lastPhase:NativePhase?=null
            while(isActive) {
                delay(400)
                val packet=progressPacket(created)?:continue
                recordGpuMetadata(packet)
                if((packet.opt("jobId") as? Number)?.toLong()?.let{it>priorJobId}!=true)continue
                val value=presentation.project(progress(packet)?:continue).let{it.copy(scanPreview=scanPreview?.takeIf{file->file.isFile&&file.length()>0})}
                latest=value
                if(value.passId!=lastPass||value.phase!=lastPhase){
                    trace.mark(Stage.NATIVE_PROGRESS,SafeInfo(nativePhase=value.phase,nativePass=value.passId,completedUnits=value.done,totalUnits=value.total))
                    lastPass=value.passId;lastPhase=value.phase
                }
                if(onProgress!=null){if(progressOnMain)withContext(Dispatchers.Main.immediate){onProgress(value)}else onProgress(value)}
            }
        }
        val result=try {
            currentCoroutineContext().ensureActive()
            val request=JSONObject(exportParameters(parameters,budget,preImaging)).apply {
                if(preserveHighlights)put("preserveOutputHighlights",true)
                workspace?.let {
                    if(checkpointed) {
                        put("checkpointDirectory",File(it,"checkpoint").absolutePath)
                        if(allowCommittedOutput)put("allowCommittedOutputPath",true)
                    }
                    if(cacheDiskReserveBytes>0)put("exportReuseReserveBytes",cacheDiskReserveBytes)
                }
            }
            NativeFilmBridge.nativeExportFile(created,input.absolutePath,output.absolutePath,width,height,request.toString())
        }
        finally {withContext(NonCancellable){
            polling.cancelAndJoin()
            // A short/failed/cancelled job can end before the first 400ms poll.
            // The native job retains its route decision until the next begin.
            progressPacket(created)?.let { recordGpuMetadata(it) }
        }}
        // A short stage or checkpoint restore can finish between400ms polls. No new render.
        if(onProgress!=null && JSONObject(result).optBoolean("ok") && scanPreview!=null && scanPreview.isFile && scanPreview.length()>0){
            val ready=(latest ?: EngineProgress(1,1,dev.filmroom.diagnostics.NativePhase.PRINTING_SCANNING,1,1)).copy(display=ExportDisplayProgress(6,1,1),scanPreview=scanPreview)
            if(progressOnMain)withContext(Dispatchers.Main.immediate){onProgress(ready)}else onProgress(ready)
        }
        result
    }
    /** Consumes an export-only decoded bitmap; never pass the displayed preview. */
    suspend fun renderFile(source: Bitmap, parameters: EditorState, onProgress:((EngineProgress)->Unit)?=null): Bitmap = ownedBitmap { capture -> OperationTrace.run(Operation.EXPORT_RENDER,parameters.safeInfo(source.width,source.height)) { trace -> cancelPrewarm();renderMutex.withLock { withContext(Dispatchers.IO) {
        require(!parameters.preImagingBorder){"Pre-imaging exports require the owned composite and source metering contract"}
        requireBitmapOutputColor(parameters.outputColorSpace)
        check(unavailable==null) { unavailable!! }
        val job=currentCoroutineContext()
        val width=source.width;val height=source.height;val count=width.toLong()*height
        require(width in 1..4096 && height in 1..4096) { dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ed15a09dd74c) }
        // Authoritative native planning is repeated below after a handle is ready.
        // Keep this minimum preflight before even staging the input float file.
        if(android.os.StatFs(context.cacheDir.absolutePath).availableBytes<count*12+64L*1024*1024)throw EngineException(EngineFailure.STORAGE)
        val input=File.createTempFile("film-input-", ".rgb", context.cacheDir)
        val output=File(context.cacheDir,input.name+".output")
        var resultBitmap:Bitmap?=null
        var delivered=false
        try {
            val row=IntArray(width);val bytes=ByteBuffer.allocate(width*12).order(ByteOrder.LITTLE_ENDIAN)
            val linear=FloatArray(256) { i -> val v=i/255.0;(if(v<=0.04045)v/12.92 else ((v+0.055)/1.055).pow(2.4)).toFloat() }
            input.outputStream().buffered().use { stream ->
                for(y in 0 until height){job.ensureActive();source.getPixels(row,0,width,0,y,width,1);bytes.clear()
                    for(c in row){bytes.putFloat(linear[(c ushr 16)and 255]);bytes.putFloat(linear[(c ushr 8)and 255]);bytes.putFloat(linear[c and 255])}
                    stream.write(bytes.array())
                }
            }
            source.recycle()
            val data=copyData();job.ensureActive();val budget=memoryBudgetMiB()
            trace.mark(Stage.NATIVE_ENTER,SafeInfo(width=width,height=height,memoryBudgetMiB=budget))
            val created=ensureHandle(data)
            val result:String
            try {job.ensureActive();val plan=planForHandle(created,width,height,parameters,budget);requireExportSpace(plan,true);result=withExportReservation(plan.workingBytes){exportWithProgress(created,input,output,width,height,parameters,budget,trace,onProgress)}}
            catch(t:Throwable){resetAfterFailure(t);throw t}
            job.ensureActive()
            val metadata=JSONObject(result)
            trace.mark(Stage.NATIVE_EXIT,ExportExecutionInfo.fromNativeResult(metadata))
            checkNativeResult(metadata)
            check(output.length()==count*12){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_77f7a824adc1)}
            val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);resultBitmap=bitmap
            output.inputStream().buffered().use { stream ->
                for(y in 0 until height){job.ensureActive();var read=0
                    while(read<bytes.capacity()){val n=stream.read(bytes.array(),read,bytes.capacity()-read);check(n>0){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_84ccf8f71d0d)};read+=n};bytes.rewind()
                    fun encode(v:Float):Int{check(v.isFinite()){ dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0db55ca8317f) };val x=v.coerceIn(0f,1f).toDouble();return ((if(x<=0.0031308)x*12.92 else 1.055*x.pow(1.0/2.4)-0.055)*255+0.5).toInt().coerceIn(0,255)}
                    for(x in 0 until width){val r=encode(bytes.float);val g=encode(bytes.float);val b=encode(bytes.float);row[x]=(0xff shl 24)or(r shl 16)or(g shl 8)or b}
                    bitmap.setPixels(row,0,width,0,y,width,1)
                }
            }
            job.ensureActive();delivered=true;capture(bitmap);bitmap
        } finally { input.delete();output.delete();if(!source.isRecycled)source.recycle();if(!delivered)resultBitmap?.recycle() }
    } } } }

    /** Handles prompt cancellation after a worker succeeds but before its result is delivered. */
    private suspend fun ownedBitmap(work:suspend ((Bitmap)->Unit)->Bitmap):Bitmap {
        var produced:Bitmap?=null;var handedOff=false
        try {val result=work {produced=it};handedOff=true;return result}
        finally {if(!handedOff)produced?.let {if(!it.isRecycled)it.recycle()}}
    }

    /** Returns an owned scratch spool (or, when allowCommittedOutput=true, the committed Stage-6 checkpoint plane). */
    suspend fun exportSpool(input: File, width:Int, height:Int, parameters:EditorState,workspace:File?=null,progressOnMain:Boolean=true,cacheDiskReserveBytes:Long=0,preImaging:JSONObject?=null,preserveHighlights:Boolean=false,checkpointed:Boolean=true,allowCommittedOutput:Boolean=false,onProgress:((EngineProgress)->Unit)?=null):File = ownedFile { capture -> OperationTrace.run(Operation.EXPORT_RENDER,parameters.safeInfo(width,height)) { trace ->
        var produced:File?=null;var handedOff=false
        try {
            cancelPrewarm()
            val (file, ownedScratch) = renderMutex.withLock { withContext(Dispatchers.IO) {
                completedEncodedReuse=null
                val job=currentCoroutineContext();job.ensureActive()
                val count=width.toLong()*height
                require(width>0 && height>0 && count<=150_000_000L){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3ac8122c5f15)}
                check(input.length()==count*12){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ed2785856a9e)}
                val output=File(workspace?:context.cacheDir,"film-result-${java.util.UUID.randomUUID()}.rgb")
                produced=output
                val data=copyData();job.ensureActive();val budget=memoryBudgetMiB()
                trace.mark(Stage.NATIVE_ENTER,SafeInfo(width=width,height=height,memoryBudgetMiB=budget))
                val created=ensureHandle(data)
                val raw:String
                try {
                    job.ensureActive()
                    val plan=planForHandle(created,width,height,parameters,budget,preImaging)
                    requireExportSpace(plan,true,workspace.takeIf{checkpointed})
                    raw=withExportReservation(plan.workingBytes){
                        exportWithProgress(created,input,output,width,height,parameters,budget,trace,onProgress,
                            workspace,progressOnMain,cacheDiskReserveBytes,preImaging,preserveHighlights,checkpointed,allowCommittedOutput)
                    }
                }
                catch(t:Throwable){resetAfterFailure(t);throw t}
                job.ensureActive()
                val result=JSONObject(raw)
                trace.mark(Stage.NATIVE_EXIT,ExportExecutionInfo.fromNativeResult(result))
                checkNativeResult(result)
                val reportedOutput=if(result.isNull("outputPath")) "" else result.optString("outputPath","")
                val delivered:File
                val isScratch:Boolean
                if(reportedOutput.isNotEmpty()) {
                    val ws=requireNotNull(workspace.takeIf{allowCommittedOutput && checkpointed}){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a7c774a3bd73)}
                    val cpDir=File(ws,"checkpoint")
                    val gpuDir=File(cpDir,dev.filmroom.codec.CodecExportScope.GPU_CHECKPOINT_DIR)
                    val stageDir=File(gpuDir,"stage-6")
                    val expected=File(stageDir,"0.bin")
                    val noFollow=java.nio.file.LinkOption.NOFOLLOW_LINKS
                    check(!java.nio.file.Files.isSymbolicLink(ws.toPath()) &&
                        !java.nio.file.Files.isSymbolicLink(cpDir.toPath()) &&
                        !java.nio.file.Files.isSymbolicLink(gpuDir.toPath()) &&
                        !java.nio.file.Files.isSymbolicLink(stageDir.toPath()) &&
                        java.nio.file.Files.isRegularFile(expected.toPath(), noFollow) &&
                        java.nio.file.Files.isRegularFile(File(gpuDir,"manifest.json").toPath(), noFollow) &&
                        File(reportedOutput).canonicalFile == expected.canonicalFile) {
                        dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a7c774a3bd73)
                    }
                    check(expected.length()==count*12){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a7c774a3bd73)}
                    if(output.exists()) output.delete()
                    produced=null
                    delivered=expected
                    isScratch=false
                } else {
                    check(output.length()==count*12){dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a7c774a3bd73)}
                    delivered=output
                    isScratch=true
                }
                completedEncodedReuse=if(preImaging!=null || preserveHighlights)null else optionalEncodedReuse {
                    val receipt=result.optJSONObject("encodedReuse") ?: return@optionalEncodedReuse null
                    val probe=receipt.optJSONObject("probe") ?: return@optionalEncodedReuse null
                    val identity=encodedIdentity(data,width,height,parameters,budget,probe) ?: return@optionalEncodedReuse null
                    EncodedReuseIdentity(identity,receipt.toString())
                }
                delivered to isScratch
            } }
            handedOff=true;if(ownedScratch)capture(file);file
        } finally {if(!handedOff)produced?.delete()}
    } }
    private suspend fun ownedFile(work:suspend ((File)->Unit)->File):File {
        var produced:File?=null;var handedOff=false
        try {val result=work{produced=it};handedOff=true;return result}
        finally {if(!handedOff)produced?.delete()}
    }
    // Called while PreparedAssetsOwner is locked, possibly by resetHandle itself.
    // Never re-enter the owner or release a lease on a coerced/missing receipt.
    internal fun checkPreparedAssetsResult(result:JSONObject) {
        if(result.opt("ok")==true && result.opt("schemaVersion")==1)return
        throw EngineException(EngineFailure.INTERNAL,NativeEngineCode.fromId(result.optString("code")),
            NativeEngineStage.RETIRE_OR_ADMIT)
    }
    internal fun checkNativeResult(result:JSONObject) {
        if(result.optBoolean("ok"))return
        val failure=EngineException(when(result.optString("code")){
            "GPU_COMPLETION_UNCERTAIN"->EngineFailure.GPU_COMPLETION_UNCERTAIN
            "GPU_UNAVAILABLE"->EngineFailure.UNAVAILABLE
            "GPU_BINDING_LIMIT"->EngineFailure.BUDGET
            "CANCELLED"->EngineFailure.CANCELLED
            "IMAGE_TOO_LARGE","INVALID_DIMENSIONS","INVALID_INPUT"->EngineFailure.IMAGE_SIZE
            "MEMORY_BUDGET_TOO_SMALL","MEMORY_BUDGET","BUDGET_EXCEEDED"->EngineFailure.BUDGET
            "UNSUPPORTED_PROFILE","UNKNOWN_STOCK"->EngineFailure.PROFILE
            "INVALID_PARAMS","UNSUPPORTED_PARAMETER"->EngineFailure.PARAMETERS
            "INVALID_PATH","EXPORT_PATH_POLICY"->EngineFailure.PATH
            "CHECKPOINT_INVALID"->EngineFailure.INCOMPLETE
            "IO_ERROR"->EngineFailure.STORAGE
            else->EngineFailure.INTERNAL
        },NativeEngineCode.fromId(result.optString("code")),NativeEngineStage.fromId(result.optString("stage")))
        resetAfterFailure(failure)
        throw failure
    }
    private suspend fun <T> withExportReservation(bytes:Long,work:suspend ()->T):T =
        ExportWorkAdmissions.run { withNativeReservation(bytes,work) }
    private suspend fun <T> withNativeReservation(bytes:Long,work:suspend ()->T):T =
        try {NativeWorkReservations.run(bytes,{NativeWorkReservations.snapshot(context)},work)}
        catch(_:NativeWorkUnavailable){throw EngineException(EngineFailure.BUDGET)}
    private suspend fun <T:Any> withRefinedReservation(zoom:Boolean,budget:Int,created:Long,automatic:Boolean,
        pinnedBytes:Long,handoff:ZoomInputHandoff?,
        admission:(NativeMemorySnapshot,Long)->Int,work:suspend (Int)->T):T {
        if(!zoom)return withNativeReservation(budget*NativeMemoryPolicy.MIB){work(budget)}
        // Metering can itself require a normal reservation. Register idle only
        // afterwards, with a fresh snapshot and renderWork's child Job.
        val memory=NativeWorkReservations.snapshot(context)
        val initial=admission(memory,pinnedBytes)
        // Manual and automatic refinement can both overlap the next drag.
        if(automatic && !backgroundPreviewAllowed(context))throw ZoomPreempted()
        val spare=NativeWorkReservations.quickAdmissionBytes()
        val gate=ZoomPreemption(currentCoroutineContext().job){NativeFilmBridge.nativeCancel(created)}
        try {
            zoomQuickSpareBytes=spare
            // Never evict on a transient busy slot. A real budget miss may
            // release the smaller tier before retrying the same full frame.
            val first=try {
                NativeWorkReservations.tryRunZoom(initial*NativeMemoryPolicy.MIB-pinnedBytes,memory,gate::preempt,spare,handoff){work(initial)}
            } catch(busy:DetailUnavailable) {
                if(busy.code!="WORKER_BUSY")throw busy
                throw ZoomPreempted()
            }
            if(first!=null)return first
            refinedSources.retire()
            refinedStageCache.retire()
            preparedAssets.retireZoom()
            currentCoroutineContext().ensureActive()
            val fresh=NativeWorkReservations.snapshot(context)
            val retry=admission(fresh,pinnedBytes)
            return try {
                NativeWorkReservations.tryRunZoom(retry*NativeMemoryPolicy.MIB-pinnedBytes,fresh,gate::preempt,spare,handoff){work(retry)}
                    ?: throw EngineException(EngineFailure.BUDGET)
            } catch(busy:DetailUnavailable) {
                if(busy.code!="WORKER_BUSY")throw busy
                throw ZoomPreempted()
            }
        } catch(_:NativeWorkUnavailable){throw EngineException(EngineFailure.BUDGET)}
        finally {zoomQuickSpareBytes=0L;gate.close()}
    }
    private fun memoryBudgetMiB():Int {
        val manager=context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info=android.app.ActivityManager.MemoryInfo();manager.getMemoryInfo(info)
        return NativeMemoryPolicy.chooseBudgetMiB(info.availMem,info.threshold,info.lowMemory) ?: throw EngineException(EngineFailure.BUDGET)
    }
    private fun exportParameters(parameters:EditorState,budget:Int,preImaging:JSONObject?):String {
        require(parameters.preImagingBorder==(preImaging!=null)){"Export border stage and composite contract must agree"}
        return JSONObject(nativeParameters(parameters,"export",budget)).apply{preImaging?.let{put("preImaging",it)}}.toString()
    }
    private fun nativeParameters(parameters:EditorState,mode:String,budget:Int)=JSONObject(parameters.json(mode, includePresentation=false)).put("memoryBudgetMiB",budget).toString()

}

/** Geometry is cheap and independent of AE, the native handle and image pixels.
 * Work out the complete canvas before any of those are requested. */
internal class RefinedGrid(val sourceEdge:Int,val size:PhotoLimits.Dimensions,val frame:BorderSnapshot?) {
    val width get()=frame?.outputWidth ?: size.width
    val height get()=frame?.outputHeight ?: size.height
}
internal fun refinedGrid(originalWidth:Int,originalHeight:Int,parameters:EditorState,frameEdge:Int):RefinedGrid {
    var sourceEdge=frameEdge
    for(pass in 0..8) {
        val size=PhotoLimits.fit(originalWidth,originalHeight,sourceEdge)
        val frame=if(parameters.preImagingBorder)PreImagingInput.snapshot(parameters,size.width,size.height,
            originalWidth,originalHeight)else null
        val grid=RefinedGrid(sourceEdge,size,frame)
        val edge=maxOf(grid.width,grid.height)
        if(edge<=frameEdge)return grid
        sourceEdge=(sourceEdge.toLong()*frameEdge/edge).toInt().coerceAtLeast(1)
    }
    throw EngineException(EngineFailure.BUDGET)
}

/** Legacy Bitmap export stores sRGB. Wide-gamut exports use the linear spool. */
internal fun requireBitmapOutputColor(color:String) { require(color=="sRGB") { dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_84fe057f0854) } }
