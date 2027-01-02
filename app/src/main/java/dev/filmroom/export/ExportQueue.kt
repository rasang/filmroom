package dev.filmroom.export

import dev.filmroom.border.*
import dev.filmroom.diagnostics.Diagnostics
import dev.filmroom.diagnostics.ExportStageTime
import dev.filmroom.diagnostics.ExportDiagnosticContext
import dev.filmroom.diagnostics.SafeInfo
import dev.filmroom.diagnostics.Operation
import dev.filmroom.diagnostics.Outcome
import dev.filmroom.i18n.UiMessage
import dev.filmroom.R
import dev.filmroom.crop.*
import dev.filmroom.effects.EffectExportQuality
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import dev.filmroom.FilmroomApplication
import dev.filmroom.engine.*
import dev.filmroom.io.*
import dev.filmroom.lifecycle.StartupRecoveryGate
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import kotlinx.coroutines.sync.withLock

/** A size limit can leave both axes unchanged. The immutable full-resolution
 * linear snapshot is already the native input in that case, even with a cap. */
internal fun frozenInputKind(linear:Boolean,width:Int,height:Int,outWidth:Int,outHeight:Int)=when {
    !linear -> "ENCODED"
    width==outWidth && height==outHeight -> "LINEAR"
    else -> "LINEAR_SOURCE"
}

/** Only timestamps move from capture to the worker. Recovered attempts have no
 * clock from a previous process or pause, so never report a synthetic click. */
internal class ExportAttemptTiming(
    private val clickNanos:Long? = null,
    private val now:()->Long = System::nanoTime
) {
    private val intake=now()
    private var ready:Long?=null
    private var worker:Long?=null
    private var pending:Long?=null
    private val times=linkedMapOf<ExportStageTime,Double>()
    private var render:LongRange?=null
    private var save:LongRange?=null
    private var history:LongRange?=null
    fun mark()=now()
    @Synchronized fun elapsed(field:ExportStageTime,start:Long,end:Long=now()) {
        val ms=(end-start)/1_000_000.0
        if(ms !in 0.0..604_800_000.0)return
        times[field]=ms
        when(field) {
            ExportStageTime.RENDER -> render=start..end
            ExportStageTime.SAVE -> save=start..end
            ExportStageTime.REMAINING_PREVIEW -> history=start..end
            else -> Unit
        }
    }
    fun captured() {
        val at=now()
        elapsed(ExportStageTime.CAPTURE,intake,at)
        ready=at
    }
    fun start() {
        val at=now()
        ready?.let{elapsed(ExportStageTime.QUEUE_WAIT,it,at)}
        worker=at
    }
    fun prepared() { pending=now() }
    fun committed() {
        val at=now()
        pending?.let{elapsed(ExportStageTime.MEDIA_PUBLISH,it,at)}
        worker?.let{elapsed(ExportStageTime.WORKER_COMMIT,it,at)}
        clickNanos?.let{elapsed(ExportStageTime.USER_COMMIT,it,at)}
    }
    fun completed() {
        clickNanos?.let{elapsed(ExportStageTime.USER_COMPLETED,it)}
    }
    inline fun <T> measure(field: ExportStageTime, block: () -> T): T {
        val start = mark()
        return try { block() } finally { elapsed(field, start) }
    }
    @Synchronized fun finish(done:Boolean):SafeInfo {
        clickNanos?.let { elapsed(if(done) ExportStageTime.USER_DONE else ExportStageTime.USER_STOP,it) }
        history?.let { preview ->
            // Report concurrency explicitly. Durations are not additive,
            // and recovered/short attempts must not invent a missing stage.
            fun overlap(field:ExportStageTime,window:LongRange) {
                val start=maxOf(window.first,preview.first)
                elapsed(field,start,maxOf(start,minOf(window.last,preview.last)))
            }
            render?.let{overlap(ExportStageTime.HISTORY_RENDER,it)}
            save?.let{overlap(ExportStageTime.HISTORY_SAVE,it)}
        }
        return SafeInfo(exportStageTimes=times.toMap())
    }

    /** Failures and cancellations before a worker took ownership still need
     * an endpoint, but must never report a media commit or expose a job ID. */
    fun stopped(outcome: Outcome) {
        val trace = Diagnostics.begin(Operation.EXPORT_ATTEMPT)
        Diagnostics.end(trace, outcome, finish(false))
    }
}

class ExportIntakeGeneration(val generation:Long,val clickNanos:Long?=null):kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key:kotlin.coroutines.CoroutineContext.Key<ExportIntakeGeneration>
}

/** 进程级队列：编辑器只负责捕获输入，服务独占顺序执行器。 */
internal interface ExportProcessing {
    suspend fun plan(width:Int,height:Int,parameters:EditorState):NativeExportPlan
    suspend fun render(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,onProgress:(EngineProgress)->Unit):File
    /** Scope is this render only; old adapters remain uncached. */
    suspend fun renderReserved(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,diskReserveBytes:Long,onProgress:(EngineProgress)->Unit):File = render(input,width,height,parameters,workspace,onProgress)
    /** Older adapters must explicitly implement this new input contract. Never silently render with polluted AE. */
    suspend fun planPreImaging(width:Int,height:Int,parameters:EditorState,preImaging:org.json.JSONObject):NativeExportPlan =
        throw EngineException(EngineFailure.UNAVAILABLE)
    suspend fun renderPreImaging(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,diskReserveBytes:Long,preImaging:org.json.JSONObject,onProgress:(EngineProgress)->Unit):File =
        throw EngineException(EngineFailure.UNAVAILABLE)
    suspend fun renderHdr(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,diskReserveBytes:Long,preImaging:org.json.JSONObject?,checkpointed:Boolean,onProgress:(EngineProgress)->Unit):File =
        throw EngineException(EngineFailure.UNAVAILABLE)
    fun trimCacheForReserve(bytes:Long) {}
    /** Optional feature: older/fake processors never acquire a cache identity implicitly. */
    suspend fun encodedReuseIdentity(width:Int,height:Int,parameters:EditorState):String?=null
    fun completedEncodedReuseIdentity():EncodedReuseIdentity?=null
    fun cancel()
}
private class NativeExportProcessing(context:Context):ExportProcessing {
    private val engine=FilmEngine(context)
    override suspend fun plan(width:Int,height:Int,parameters:EditorState)=engine.planExport(width,height,parameters)
    override suspend fun render(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,onProgress:(EngineProgress)->Unit)=engine.exportSpool(input,width,height,parameters,workspace=workspace,progressOnMain=false,allowCommittedOutput=true,onProgress=onProgress)
    override suspend fun renderReserved(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,diskReserveBytes:Long,onProgress:(EngineProgress)->Unit)=engine.exportSpool(input,width,height,parameters,workspace=workspace,progressOnMain=false,cacheDiskReserveBytes=diskReserveBytes,allowCommittedOutput=true,onProgress=onProgress)
    override suspend fun planPreImaging(width:Int,height:Int,parameters:EditorState,preImaging:org.json.JSONObject)=engine.planExport(width,height,parameters,preImaging)
    override suspend fun renderPreImaging(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,diskReserveBytes:Long,preImaging:org.json.JSONObject,onProgress:(EngineProgress)->Unit)=
        engine.exportSpool(input,width,height,parameters,workspace=workspace,progressOnMain=false,cacheDiskReserveBytes=diskReserveBytes,preImaging=preImaging,allowCommittedOutput=true,onProgress=onProgress)
    override suspend fun renderHdr(input:File,width:Int,height:Int,parameters:EditorState,workspace:File,diskReserveBytes:Long,preImaging:org.json.JSONObject?,checkpointed:Boolean,onProgress:(EngineProgress)->Unit)=
        engine.exportSpool(input,width,height,parameters,workspace=workspace,progressOnMain=false,cacheDiskReserveBytes=diskReserveBytes,preImaging=preImaging,preserveHighlights=true,checkpointed=checkpointed,allowCommittedOutput=checkpointed,onProgress=onProgress)
    override fun trimCacheForReserve(bytes:Long)=engine.trimExportReuse(bytes)
    override suspend fun encodedReuseIdentity(width:Int,height:Int,parameters:EditorState)=engine.encodedReuseIdentity(width,height,parameters)
    override fun completedEncodedReuseIdentity()=engine.completedEncodedReuseIdentity()
    override fun cancel()=engine.cancel()
}
enum class ExportRunOutcome { DRAINED, BLOCKED_STARTUP_RECOVERY }
class ExportQueue internal constructor(private val context:Context,private val processing:ExportProcessing=NativeExportProcessing(context),private val startupGate:StartupRecoveryGate?=(context.applicationContext as? FilmroomApplication)?.recoveryGate,private val beforeCapture:suspend (ExportJob)->Unit={},private val borderProvider:BorderProvider=BorderCatalog,private val repository:PhotoRepository=PhotoRepository(context),private val sourceHashNanoTime:()->Long=System::nanoTime,private val liveProcessing:DirectLiveProcessing=DirectLiveExport,private val finalThumbnailWriter:((String,File)->Unit)?=null) {
    private val hasStockAtlases = borderProvider !== BorderCatalog
    val store=ExportJobStore(File(context.filesDir.canonicalFile,"export-jobs"), hasStockAtlases)
    val jobs=store.jobs
    val startupRecoveryReady get()=startupGate==null || startupGate.state.value is StartupRecoveryGate.State.Ready
    val hasPendingWorkOrIntakes get()=intakes.get()>0 || jobs.value.any{it.state in setOf(ExportJobState.PENDING,ExportJobState.RETRY)}
    private data class BorrowedInput(val file:File,val lease:AutoCloseable)
    private val borrowedInputs=java.util.concurrent.ConcurrentHashMap<String,BorrowedInput>()
    private val pendingTrashJobs=java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()
    private val captureScope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    init {
        val app=context.applicationContext
        BorderCatalog.initialize(app.assets){NativeWorkReservations.snapshot(app)}
        jobs.value.filter { it.inputReady && (!it.terminal || it.retainedAfterStop) }.forEach { job ->
            resolveBorrowedLinear(job)?.let { RawDevelopmentCache.retainForExport(store.directory(job.id),it) }
        }
        jobs.value.filter{it.terminal}.forEach{cleanup(it.id)}
        sweepCleanupTrashAsync()
    }
    private fun releaseBorrowed(id:String) {
        try { borrowedInputs.remove(id)?.lease?.close() }
        finally { RawDevelopmentCache.releaseExport(store.directory(id)) }
    }
    private fun isBorrowableLinearSpool(file:File):Boolean = runCatching {
        val path=file.toPath()
        if(Files.isSymbolicLink(path) || !file.isFile)return@runCatching false
        val cacheRoot=context.cacheDir.canonicalFile
        val sourcesPath=File(cacheRoot,"photo-sources").toPath()
        if(Files.isSymbolicLink(sourcesPath) || !Files.isDirectory(sourcesPath,java.nio.file.LinkOption.NOFOLLOW_LINKS))return@runCatching false
        val sourcesDir=sourcesPath.toFile().canonicalFile
        sourcesDir.parentFile==cacheRoot && file.canonicalFile.parentFile==sourcesDir && BORROWABLE_LINEAR_SPOOL.matches(file.name)
    }.getOrDefault(false)
    private fun resolveBorrowedLinear(job:ExportJob):File? {
        borrowedInputs[job.id]?.file?.takeIf(::isBorrowableLinearSpool)?.let {
            return File(File(context.cacheDir.canonicalFile,"photo-sources"),it.name)
        }
        val persisted=job.borrowedSourceSpool?.takeIf{BORROWABLE_LINEAR_SPOOL.matches(it)} ?: return null
        return File(File(context.cacheDir.canonicalFile,"photo-sources"),persisted).takeIf(::isBorrowableLinearSpool)
    }
    private fun deleteTrashEntry(entry:File) {
        val path=entry.toPath()
        if (Files.isSymbolicLink(path)) {
            runCatching { Files.deleteIfExists(path) }
        } else {
            runCatching { entry.deleteRecursively() }
        }
    }
    private fun launchTrashDelete(target:File) {
        val job=captureScope.launch { deleteTrashEntry(target) }
        pendingTrashJobs.add(job)
        job.invokeOnCompletion { pendingTrashJobs.remove(job) }
    }
    private suspend fun drainCleanupTrash() {
        val jobs=pendingTrashJobs.toList()
        jobs.forEach { runCatching { it.join() } }
        val trash=File(store.root,CLEANUP_TRASH_DIR)
        if(Files.isDirectory(trash.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            trash.listFiles()?.forEach { deleteTrashEntry(it) }
        }
    }
    private fun sweepCleanupTrashAsync() {
        val trash=File(store.root,CLEANUP_TRASH_DIR)
        if(Files.isDirectory(trash.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            trash.listFiles()?.forEach { launchTrashDelete(it) }
        }
    }
    private val activeLock=Any()
    @Volatile private var activeId:String?=null
    @Volatile private var activeTask:Job?=null
    private val storageLock=kotlinx.coroutines.sync.Mutex()
    // Keep FIFO capture ownership independent from I/O admission. Only one
    // source derivative is ever being made, even in a large batch.
    private val captureLock=kotlinx.coroutines.sync.Mutex()
    @Volatile private var derivative:CompletableDeferred<Unit>?=null
    private fun diskReserve()=Math.addExact(reservedBytes.get(),if(derivative==null)0L else DERIVATIVE_RESERVE)

    // Only captureLock's owner releases this fence, without acquiring storageLock.
    private fun finishDerivative() {
        val pending=derivative
        derivative=null
        pending?.complete(Unit)
    }

    /** Under storageLock. Only marginal storage needs to wait for the actual
     * derivative size. A temporary reservation must not pause a viable job or
     * discard a valid payload that would fit once the thumbnail is finished. */
    private suspend fun admissionBytes(dir:File,required:Long):Long {
        val pending=derivative ?: return required
        val concurrent=Math.addExact(required,DERIVATIVE_RESERVE)
        if(android.os.StatFs(dir.path).availableBytes>=concurrent)return concurrent
        pending.await()
        return required
    }
    private val reservedBytes=java.util.concurrent.atomic.AtomicLong(0)
    private val runLock=kotlinx.coroutines.sync.Mutex()
    private val intakeReady=kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val timings=linkedMapOf<String,ExportAttemptTiming>()

    private val captures=java.util.concurrent.ConcurrentHashMap<String,Deferred<ExportJob>>()
    // An explicit group cancel also closes the gate for photos not yet submitted by the editor.
    private val cancellingBatches = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val batchGates = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean>()
    private val intakeIds = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    internal val batchIntakes: kotlinx.coroutines.flow.StateFlow<Set<String>> = intakeIds

    @Synchronized private fun batchGate(id: String): java.util.concurrent.atomic.AtomicBoolean =
        batchGates.getOrPut(id) { java.util.concurrent.atomic.AtomicBoolean(false) }
            .also { intakeIds.value = intakeIds.value + id }

    fun isBatchCancelled(id: String): Boolean = batchGates[id]?.get() == true

    @Synchronized fun finishBatchIntake(id: String) {
        batchGates.remove(id)
        intakeIds.value = intakeIds.value - id
    }

    suspend fun cancelBatch(id: String, allowResume: Boolean = false) = withContext(NonCancellable + Dispatchers.IO) {
        batchGates[id]?.set(true)
        if (!cancellingBatches.add(id)) return@withContext
        try {
            // Stop the current render promptly. The worker below cannot pick up the next
            // child while this loop is cancelling the rest of the same batch.
            val remaining = jobs.value.filter { it.batch?.id == id && it.batchCancellable }
                .sortedByDescending { it.state == ExportJobState.RUNNING }
            // Intake owns storageLock while copying. Interrupt the copy first,
            // before any cancellation can wait for that same lock.
            for (job in remaining) captures[job.id]?.cancel()
            var failure: Exception? = null
            for (job in remaining) {
                try {
                    if (store.get(job.id)?.batchCancellable == true) cancelWork(job.id, allowResume)
                } catch (e: Exception) {
                    if (failure == null) failure = e
                }
            }
            failure?.let { throw it }
        } finally { cancellingBatches.remove(id) }
    }

    suspend fun enqueue(source:PhotoSource,parameters:EditorState,format:ExportFormat,maxEdge:Int?,quality:Int,thumbnail:Bitmap?=null,onAccepted:(ExportJob)->Unit={},onEnqueued:(ExportJob)->Unit={},liveEffect:dev.filmroom.effects.EffectKind?=null,liveExportQuality:EffectExportQuality=EffectExportQuality.ORIGINAL,batch:BatchTag?=null):ExportJob=withContext(Dispatchers.IO) {
        val timing=ExportAttemptTiming(currentCoroutineContext()[ExportIntakeGeneration]?.clickNanos)
        val stop = batch?.let { batchGate(it.id) }
        if (stop?.get() == true) throw CancellationException("Batch cancelled")
        require(quality in 1..100)
        require(format!=ExportFormat.ULTRA_HDR || liveEffect==null)
        require(source.rawProfileCorrections==null || source.rawProfileCorrections==parameters.profileCorrections)
        val size=if(maxEdge==null)PhotoLimits.Dimensions(source.originalWidth,source.originalHeight)else source.outputSize(maxEdge)
        val geometry=ExportGeometry.freeze(parameters,size.width,size.height,source.originalWidth,source.originalHeight,borderProvider)
        val border=geometry.border
        if (!hasStockAtlases && border != null && border.independentSelection == null) {
            throw PhotoException(PhotoException.Reason.UNSUPPORTED, UiMessage.of(R.string.queue_retired_border))
        }
        border?.let{BorderExportPolicy.validate(it,format)}
        val crop=geometry.crop
        val id=ExportJobStore.newId()
        val kind=frozenInputKind(source.linearFile!=null,source.originalWidth,source.originalHeight,size.width,size.height)
        val sourceFile=source.linearFile ?: source.localFile
        // 先持有文件描述符；即使后续导入删除源缓存，回退复制仍有自己的读端。
        val openingKey=ExportSnapshotCopy.fileKey(sourceFile)
        val opened=sourceFile.inputStream()
        val sourceKey=openingKey?.takeIf { it == ExportSnapshotCopy.fileKey(sourceFile) }
        val preview=runCatching{thumbnail?.let { borrowed ->
            val scale=minOf(1.0,480.0/maxOf(borrowed.width,borrowed.height))
            val small=Bitmap.createScaledBitmap(borrowed,maxOf(1,(borrowed.width*scale).toInt()),maxOf(1,(borrowed.height*scale).toInt()),true)
            if(small!==borrowed && small.config==Bitmap.Config.ARGB_8888)small
            else try {small.copy(Bitmap.Config.ARGB_8888,false)} finally {if(small!==borrowed)small.recycle()}
        }}.getOrNull()
        val generation=currentCoroutineContext()[ExportIntakeGeneration]?.generation ?: pauseGeneration.get()
        intakes.incrementAndGet()
        val task=captureScope.async(start=CoroutineStart.LAZY) {captureLock.withLock {
            if (stop?.get() == true) throw CancellationException("Batch cancelled")
            val dir=store.directory(id);check(dir.mkdirs())
            val snapshot=File(dir,when(kind){"LINEAR"->"input.rgb";"LINEAR_SOURCE"->"source.rgb";else->"source.image"})
            var effectiveSnapshot=snapshot
            var borrowedSpoolName:String?=null
            var durable=false;var accepted=false
            val draft=ExportJob(id,maxOf(System.currentTimeMillis(),(jobs.value.maxOfOrNull{it.createdAt} ?: 0L)+1),parameters.copy(),size.width,size.height,format,quality,state=ExportJobState.PAUSED,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_544c342feaf0),messageUi=UiMessage.of(R.string.text_544c342feaf0),inputReady=false,inputKind=kind,sourceWidth=source.originalWidth,sourceHeight=source.originalHeight,maxEdge=maxEdge,requestGeneration=generation,photoMetadata=source.photoMetadata.toJson(),metadataWarning=source.photoMetadata.warning,border=border,crop=crop,originalUri=source.originalUri,liveEffect=liveEffect?.name,liveExportQuality=liveExportQuality,batch=batch)
            try {
                store.update(draft);accepted=true;runCatching{onAccepted(draft)}
                if (stop?.get() == true) throw CancellationException("Batch cancelled")
                beforeCapture(draft)
                storageLock.withLock {
                    val bytes=opened.channel.size()
                    val snapshotStarted=timing.mark()
                    val linkResult=ExportSnapshotCopy.tryLink(sourceFile,snapshot,sourceKey)
                    val linked=linkResult==ExportSnapshotCopy.LinkResult.LINKED
                    var borrowed=false
                    // On Android SELinux, hard link(2) on app_data_file is denied (EACCES).
                    // Pin the immutable linear spool via PhotoSource.retainDetailSource() instead
                    // of copying 604 MiB onto flash and polluting OS page cache.
                    if (linkResult==ExportSnapshotCopy.LinkResult.ACCESS_DENIED &&
                        kind!="ENCODED" && source.linearFile!=null && isBorrowableLinearSpool(sourceFile)) {
                        val lease=runCatching { source.retainDetailSource() }.getOrNull()
                        if (lease!=null) {
                            if (sourceKey!=null && ExportSnapshotCopy.fileKey(sourceFile)==sourceKey && sourceFile.length()==bytes) {
                                borrowedInputs[id]=BorrowedInput(sourceFile,lease)
                                RawDevelopmentCache.retainForExport(dir,sourceFile)
                                effectiveSnapshot=sourceFile
                                borrowedSpoolName=sourceFile.name
                                borrowed=true
                            } else {
                                lease.close()
                            }
                        }
                    }
                    // A hard link or borrowed immutable spool owns the existing inode. Charge for a full
                    // additional file only on actual descriptor-copy fallback.
                    val captureReserve=Math.addExact(if(linked || borrowed) 0L else bytes,64L*1024*1024+reservedBytes.get())
                    EncodedPayloadCache.get(context.cacheDir).trimForReserve(captureReserve){android.os.StatFs(dir.path).availableBytes}
                    processing.trimCacheForReserve(captureReserve)
                    if(android.os.StatFs(dir.path).availableBytes<captureReserve)drainCleanupTrash()
                    if(android.os.StatFs(dir.path).availableBytes<captureReserve)throw EngineException(EngineFailure.STORAGE)
                    if (borrowed) {
                        check(sourceFile.length()==bytes)
                    } else if (linked) FileOutputStream(snapshot, true).use { it.fd.sync() }
                    else {
                        check(snapshot.createNewFile())
                        FileOutputStream(snapshot).use { out ->
                            ExportSnapshotCopy.copy(opened, out, bytes, currentCoroutineContext())
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    check(effectiveSnapshot.length()==bytes)
                    if(kind!="ENCODED")check(bytes==source.originalWidth.toLong()*source.originalHeight*12)
                    timing.elapsed(ExportStageTime.SNAPSHOT,snapshotStarted)
                    // Reserve the two private JPEGs and their manifests before
                    // releasing the lock. Worker admission includes this until
                    // the actual bytes are visible to StatFs.
                    derivative=CompletableDeferred()
                }
                val sourcePreviewStarted=timing.mark()
                preview?.let { bitmap ->
                    val thumbnailFile=File(dir,"original-preview.jpg")
                    try {
                        FileOutputStream(thumbnailFile).use{check(bitmap.compress(Bitmap.CompressFormat.JPEG,85,it));it.fd.sync()}
                    } catch(c:CancellationException){throw c}
                    catch(_:Exception){thumbnailFile.delete()}
                    catch(_:OutOfMemoryError){thumbnailFile.delete()}
                }
                // Preserve every source format from our immutable input, not an edited thumbnail.
                // Defer large non-Live still source previews past MediaStore commit so click-to-gallery
                // is never delayed by optional Live-history thumbnail generation.
                val deferLargeStillPreview = draft.liveEffect == null && maxOf(draft.sourceWidth, draft.sourceHeight) > 480
                if (!deferLargeStillPreview) {
                    try {
                        RawSourcePreviewStore.writeSource(dir, draft, effectiveSnapshot, source.linearFile != null,
                            currentCoroutineContext()) { NativeWorkReservations.snapshot(context) }
                    }
                    catch(c:CancellationException){throw c}
                    catch(_:Exception){RawSourcePreviewStore.clear(dir)}
                    catch(_:OutOfMemoryError){RawSourcePreviewStore.clear(dir)}
                }
                currentCoroutineContext().ensureActive()
                finishDerivative()
                timing.elapsed(ExportStageTime.SOURCE_PREVIEW,sourcePreviewStarted)
                val startupBlocked=startupGate?.state?.value is StartupRecoveryGate.State.Failed
                val paused=generation!=pauseGeneration.get() || startupBlocked
                draft.copy(state=if(paused)ExportJobState.PAUSED else ExportJobState.PENDING,message=if(startupBlocked)STARTUP_BLOCKED_MESSAGE else if(paused)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bb72ee12ba8b)else null,messageUi=if(startupBlocked)UiMessage.of(R.string.text_31912f0eff0f)else if(paused)UiMessage.of(R.string.text_bb72ee12ba8b)else null,inputReady=true,borrowedSourceSpool=borrowedSpoolName).also{ready->
                    // next() also takes the store monitor. Publish the clock
                    // after durable verification, before the worker can claim it.
                    synchronized(store) {
                        store.completeInput(ready)
                        durable=true
                        timing.captured()
                        if(!paused) synchronized(timings) {
                            if(timings.size>=128)timings.remove(timings.keys.first())
                            timings[id]=timing
                        }
                    }
                    if(paused)timing.stopped(Outcome.ABANDONED)
                    intakeReady.trySend(Unit)
                    runCatching{onEnqueued(ready)}
                }
            } catch(t:Throwable) {
                if(!durable)withContext(NonCancellable) {
                    releaseBorrowed(id)
                    synchronized(timings){timings.remove(id)}
                    timing.stopped(if(t is CancellationException)Outcome.CANCELLED else Outcome.FAILED)
                    if(accepted){snapshot.delete();RawSourcePreviewStore.clear(dir);runCatching{store.change(id){old->if(old.terminal)old else if(stop?.get()==true)old.copy(state=ExportJobState.CANCELLED,message=null,messageUi=null) else old.copy(state=ExportJobState.FAILED,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e56de4bd4f96),messageUi=UiMessage.of(R.string.text_e56de4bd4f96))}}}
                    else dir.deleteRecursively()
                }
                throw t
            } finally { finishDerivative() }
        }}
        captures[id]=task
        task.invokeOnCompletion{try{runCatching{opened.close()};preview?.recycle()}finally{intakes.decrementAndGet();captures.remove(id)}}
        task.start()
        task.await()
    }
    /** Snapshot IDs are captured when the dialog opens. New completions are not swept into Clear. */
    fun historySnapshot(ids:Set<String>)=store.historySnapshot(ids)
    suspend fun beginHistoryRemoval(targets:List<ExportHistorySnapshot>,deletePhotos:Boolean):ExportHistoryOperation=withContext(Dispatchers.IO){storageLock.withLock{synchronized(activeLock){
        store.beginHistory(targets.filter{it.id!=activeId && !captures.containsKey(it.id)},deletePhotos)
    }}}
    suspend fun removeHistoryRecord(op:ExportHistoryOperation,snapshot:ExportHistorySnapshot):Boolean=withContext(Dispatchers.IO){storageLock.withLock{synchronized(activeLock){
        if(snapshot.id==activeId || captures.containsKey(snapshot.id))false else store.removeHistoryRecord(op,snapshot).also{if(it){releaseBorrowed(snapshot.id);ExportPresentationStore.clear(context,snapshot.id)}}
    }}}
    suspend fun restoreHistoryReservation(op:ExportHistoryOperation):Boolean=withContext(Dispatchers.IO){storageLock.withLock{synchronized(activeLock){
        if(op.remaining.any{it.id==activeId || captures.containsKey(it.id)})false else store.restoreHistoryReservation(op)
    }}}
    fun start(context:Context) {context.startForegroundService(Intent(context,ExportService::class.java))}
    fun retry(id:String,generation:Long=pauseGeneration.get()) {
        synchronized(timings){timings.remove(id)}
        if(store.get(id)?.let{it.batchRetryable}==true)ExportPresentationStore.clear(context,id)
        val startupBlocked=startupGate?.state?.value is StartupRecoveryGate.State.Failed
        store.change(id){if(it.batchRetryable)it.copy(
            retainedBatchInput=false,
            state=if(!startupBlocked && generation==pauseGeneration.get())ExportJobState.RETRY else ExportJobState.PAUSED,
            message=if(startupBlocked)STARTUP_BLOCKED_MESSAGE else if(generation==pauseGeneration.get())null else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bb72ee12ba8b),messageUi=if(startupBlocked)UiMessage.of(R.string.text_31912f0eff0f)else if(generation==pauseGeneration.get())null else UiMessage.of(R.string.text_bb72ee12ba8b),requestGeneration=generation)else it}
    }
    suspend fun cancel(id:String) = cancelWork(id, allowResume = false)
    private suspend fun cancelWork(id: String, allowResume: Boolean) {
        fun retain(job: ExportJob) = allowResume && job.batch != null && job.canRetry
        if(store.historyReserved(id))return
        captures[id]?.cancelAndJoin()
        storageLock.withLock {
        val task=synchronized(activeLock) {
            if(store.get(id)?.state==ExportJobState.COMPLETED)return@synchronized null
            if(activeId==id) {
                runCatching{store.change(id){it.copy(state=ExportJobState.CANCELLED,retainedBatchInput=retain(it),message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0b58e0113da6),messageUi=UiMessage.of(R.string.text_0b58e0113da6))}}.onFailure{store.cancelInMemory(id)}
                activeTask?.also{it.cancel();processing.cancel()}
            } else {
                runCatching{store.change(id){if(it.state==ExportJobState.COMPLETED)it else it.copy(state=ExportJobState.CANCELLED,retainedBatchInput=retain(it),message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a37778f17c5f),messageUi=UiMessage.of(R.string.text_a37778f17c5f))}}.onFailure{store.cancelInMemory(id)}
                null
            }
        }
        synchronized(timings){timings.remove(id)}?.stopped(Outcome.CANCELLED)
        if(task!=null){task.join();if(store.get(id)?.state==ExportJobState.CANCELLED)cleanup(id)}
        else if(store.get(id)?.state==ExportJobState.CANCELLED){
            val clean=cleanup(id)
            store.change(id){it.copy(message=if(clean)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a37778f17c5f)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ff3d626e1865),messageUi=UiMessage.of(if(clean)R.string.text_a37778f17c5f else R.string.text_ff3d626e1865))}
        }
    }
    }
    fun requestCancel(id:String) {captureScope.launch{runCatching{cancel(id)}}}
    data class PauseRequest(val generation:Long,val ids:Set<String>)
    /** 主线程只发布意图；磁盘转换另行在 IO 执行。 */
    fun requestPause():PauseRequest {
        val generation=announcePause()
        return PauseRequest(generation,jobs.value.filter{it.state in setOf(ExportJobState.PENDING,ExportJobState.RETRY)}.map{it.id}.toSet())
    }
    fun applyPause(request:PauseRequest) {
        request.ids.forEach{id->
            val job=store.change(id){if(it.requestGeneration<request.generation && it.state in setOf(ExportJobState.PENDING,ExportJobState.RETRY))it.copy(state=ExportJobState.PAUSED,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bb72ee12ba8b),messageUi=UiMessage.of(R.string.text_bb72ee12ba8b))else it}
            if(job?.state==ExportJobState.PAUSED && job.requestGeneration<request.generation)
                synchronized(timings){timings.remove(id)}?.stopped(Outcome.ABANDONED)
        }
    }
    fun pauseWaiting()=applyPause(requestPause())
    /** 服务返回前等待 native 退出；不会只取消 Kotlin 等待而留下后台写盘线程。 */
    suspend fun runPending(onChanged:(ExportJob)->Unit):ExportRunOutcome {
        runLock.lock()
        try {
            if(startupGate!=null && startupGate.awaitAttempt() !is StartupRecoveryGate.State.Ready) {
                // 清理失败是终止本次服务尝试的阻塞状态，不是“队列已排空”。
                // 同时使仍在接收的旧请求保持暂停，禁止服务因 intake 尚在而自旋。
                val pause=requestPause()
                val message=STARTUP_BLOCKED_MESSAGE
                pause.ids.forEach{id->
                    runCatching{store.change(id){if(it.requestGeneration<pause.generation && it.state in setOf(ExportJobState.PENDING,ExportJobState.RETRY))it.copy(state=ExportJobState.PAUSED,message=message,messageUi=UiMessage.of(R.string.text_31912f0eff0f))else it}}
                        .onFailure{store.interruptedInMemory(id,message,UiMessage.of(R.string.text_31912f0eff0f))}
                    if(store.get(id)?.state==ExportJobState.PAUSED)
                        synchronized(timings){timings.remove(id)}?.stopped(Outcome.ABANDONED)
                }
                return ExportRunOutcome.BLOCKED_STARTUP_RECOVERY
            }
            repository.cleanupPendingExports()
            while(currentCoroutineContext().isActive) {
                val job=store.next()
                if (job?.batch?.let { it.id in cancellingBatches } == true) { delay(40); continue }
                if(job==null){
                    if(intakes.get()>0){
                        // Do not add a polling interval to a fresh snapshot. Timeout
                        // also covers a foreground lease closed without an enqueue.
                        withTimeoutOrNull(100L){intakeReady.receive()}
                        continue
                    }
                    // A pending manifest may have been committed between next() and
                    // the last lease being released.
                    if(store.next()!=null)continue
                    break
                }
                coroutineScope {
                    val task=launch(ExportDiagnosticContext(),start=CoroutineStart.LAZY) {runOne(job,onChanged)}
                    synchronized(activeLock){activeId=job.id;activeTask=task}
                    val cancellationWatch=launch(start=CoroutineStart.UNDISPATCHED) {
                        try {awaitCancellation()}finally{withContext(NonCancellable+Dispatchers.IO){synchronized(activeLock){if(activeTask===task)processing.cancel()}}}
                    }
                    task.start()
                    try{task.join()}finally{withContext(NonCancellable){
                        cancellationWatch.cancelAndJoin();task.join()
                        synchronized(activeLock){activeTask=null;activeId=null}
                    }}
                }
            }
            return ExportRunOutcome.DRAINED
        } finally {runLock.unlock()}
    }
    private suspend fun runOne(initial:ExportJob,onChanged:(ExportJob)->Unit):Unit =
        ExportWorkAdmissions.withQueueActivity { runOneActive(initial,onChanged) }
    private suspend fun runOneActive(initial:ExportJob,onChanged:(ExportJob)->Unit) {
        val id=initial.id;val dir=store.directory(id)
        val ultraHdr=initial.format==ExportFormat.ULTRA_HDR
        val finalCrop=initial.crop?.takeIf{it.needsComposition(initial.parameters.imprint)}
        val hasPresentation=initial.border!=null || finalCrop!=null
        val preImaging=initial.border?.takeIf{initial.parameters.preImagingBorder}
        val renderWidth=preImaging?.outputWidth ?: initial.width
        val renderHeight=preImaging?.outputHeight ?: initial.height
        fun update(transform:(ExportJob)->ExportJob){store.change(id,transform)?.let{changed->runCatching{onChanged(changed)}}}
        fun progress(sample:ExportDisplayProgress,fromNative:Boolean=false) {
            store.publishProgress(id,sample,fromNative)?.let{changed->runCatching{onChanged(changed)}}
        }
        val diagnosticContext=checkNotNull(currentCoroutineContext()[ExportDiagnosticContext])
        val intakeTiming=synchronized(timings){timings.remove(id)}
        val timing=intakeTiming ?: ExportAttemptTiming()
        timing.start()
        var trace:dev.filmroom.diagnostics.OperationId?=null
        var outcome=Outcome.FAILED
        var output:File?=null
        var framedOutput:File?=null
        var sdrSource:File?=null
        var extendedOutput:File?=null
        var hdrFramedOutput:File?=null
        var hdrPhotoMask: BooleanArray? = null
        var preImagingInput:File?=null
        var finalLinearPreviewSource:File?=null
        var reusedPayload:File?=null
        var reusedBackend:dev.filmroom.diagnostics.GpuBackend?=null
        var cacheTicket:EncodedPayloadCache.Ticket?=null
        var coldDigest:Deferred<String?>?=null
        var sourceHashScope=0L
        var historyPreview:Deferred<Boolean>?=null
        suspend fun drainReaders()=withContext(NonCancellable) {
            coldDigest?.cancelAndJoin()
            historyPreview?.cancelAndJoin()
        }
        var pngCacheStream:EncodedPayloadCache.StreamCandidate?=null
        var pngCompletion:EncodedReuseIdentity?=null
        val previewContext=currentCoroutineContext()
        var negativeDiagnostics:NegativePreviewDiagnostics?=null
        var previewAttempt:String?=null
        var previewAttempted=false
        var headWork:MeasuredStageWork?=null
        var tailWork:MeasuredStageWork?=null
        try {
            val accepted=synchronized(activeLock){
                if(store.get(id)?.state !in setOf(ExportJobState.PENDING,ExportJobState.RETRY))false
                else if(initial.requestGeneration!=pauseGeneration.get()) {update{it.copy(state=ExportJobState.PAUSED,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bb72ee12ba8b),messageUi=UiMessage.of(R.string.text_bb72ee12ba8b))};false}
                else {previewAttempt=runCatching{ScanPreviewStore.begin(dir)}.getOrNull();update{it.copy(state=ExportJobState.RUNNING,message=null,messageUi=null)};true}
            }
            if(!accepted) {
                intakeTiming?.stopped(if(store.get(id)?.state==ExportJobState.CANCELLED)Outcome.CANCELLED else Outcome.ABANDONED)
                return
            }
            trace=Diagnostics.begin(Operation.EXPORT_ATTEMPT,diagnosticContext.enrich(SafeInfo(width=renderWidth,height=renderHeight)))
            previewAttempt?.let{negativeDiagnostics=NegativePreviewDiagnostics(dir,it,diagnosticContext.attempt,initial.outputWidth,initial.outputHeight)}
            if(initial.liveEffect!=null) {
                liveProcessing.recover(context)
            }
            val existing=committedOutput(initial)
            if(existing==null) {
                // A stored URI was pending or has disappeared. Do not start the
                // engine or publish a replacement with a different frame.
                if (!hasStockAtlases && initial.needsStockAtlas) {
                    update { if (it.state == ExportJobState.RUNNING) it.retiredBorderFailure() else it }
                    return
                }
                if(initial.liveEffect!=null)update{it.copy(mediaUri=null,livePublishedUris=emptyList(),livePublishedNames=emptyList(),liveOutputSize=null)}
                val borrowedLinear=resolveBorrowedLinear(initial)
                val input=if(initial.inputKind=="LINEAR" && borrowedLinear!=null) borrowedLinear else File(dir,"input.rgb")
                var companionInput:File?=null
                initial.border?.let{BorderExportPolicy.validate(it,initial.format);borderProvider.verifySnapshot(it)}
                ExportAttemptFiles.clear(dir)
                val captureMetadata=initial.photoMetadata?.let(PhotoMetadata::fromJson) ?: PhotoMetadata.unavailable()
                val sourceSnapshot=if(initial.inputKind=="LINEAR") input else if(initial.inputKind in setOf("RAW","LINEAR_SOURCE") && borrowedLinear!=null) borrowedLinear else File(dir,when(initial.inputKind){"RAW","LINEAR_SOURCE"->"source.rgb";else->"source.image"})
                val linearSnapshot=initial.inputKind in setOf("LINEAR", "LINEAR_SOURCE", "RAW")
                val needsPreRenderPreview = initial.liveEffect != null || maxOf(initial.sourceWidth, initial.sourceHeight) <= 480
                if (needsPreRenderPreview && (linearSnapshot || (initial.inputKind=="ENCODED" && maxOf(initial.sourceWidth,initial.sourceHeight)>480))) {
                    try {
                        timing.measure(ExportStageTime.REMAINING_PREVIEW) {
                            RawSourcePreviewStore.completeSourcePreview(dir, initial, sourceSnapshot,linearSnapshot) {
                                NativeWorkReservations.snapshot(context)
                            }
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        RawSourcePreviewStore.clear(dir)
                    } catch (_: OutOfMemoryError) {
                        RawSourcePreviewStore.clear(dir)
                    }
                }
                val cacheJob=currentCoroutineContext()
                val cameraGain=if(ultraHdr && initial.inputKind=="ENCODED")withContext(Dispatchers.IO) {
                    CameraHdrJpeg.read(sourceSnapshot,initial.sourceWidth,initial.sourceHeight){cacheJob.ensureActive()}
                }else null
                val generatedHdr=ultraHdr && cameraGain==null
                val separateHdrRender=generatedHdr && initial.parameters.outputGamut && initial.parameters.outputColorSpace=="sRGB"
                // Clip before any presentation transform. Only an untouched
                // single-render scan can share this exact input between the
                // gain map reader and the JPEG encoder.
                val sdrCeiling=if(generatedHdr && !separateHdrRender && !hasPresentation && initial.parameters.brightness<0f)
                    UltraHdrJpeg.referenceWhite(initial.parameters.brightness.toDouble()) else null
                val needsSdrSource=generatedHdr && !separateHdrRender && hasPresentation
                val gainDimensions=if(ultraHdr)cameraGain?.dimensions(initial.outputWidth,initial.outputHeight)
                    ?: UltraHdrJpeg.gainMapDimensions(initial.outputWidth,initial.outputHeight) else null
                val sourceHasher=EncodedSourceHash(initial.inputKind,
                    if(initial.inputKind=="LINEAR")initial.width else initial.sourceWidth,
                    if(initial.inputKind=="LINEAR")initial.height else initial.sourceHeight,sourceHashNanoTime)
                // Observe cache-directory replacement at job boundaries. An
                // in-flight job remains bound to its original owner.
                val encodedCache=EncodedPayloadCache.get(context.cacheDir)
                val presentation = if (encodedCache.enabled && initial.liveEffect == null && EncodedExportIdentity.supported(initial))
                    optionalCache { EncodedExportIdentity.presentation(initial, captureMetadata) } else null
                // A cold recipe cannot hit. Hash concurrently with planning,
                // decoding and rendering, joining only at the cache writer.
                fun validatedDigest(job:kotlin.coroutines.CoroutineContext):String? {
                    val start=timing.mark()
                    return try { sourceHasher.hash(sourceSnapshot){job.ensureActive()} }
                    finally { timing.elapsed(ExportStageTime.SOURCE_HASH,start) }
                }
                val large=sourceSnapshot.length()>=EncodedSourceHash.LARGE_SOURCE_BYTES
                val cold=presentation!=null && large && !encodedCache.mayMatch(presentation)
                val version=if(presentation!=null)SourceVersion.capture(sourceSnapshot) else null
                // Share only a direct, immutable linear input with this attempt's
                // native checkpoint. A resize/decode/pre-imaging spool is a different
                // byte stream. Old APIs and coarse timestamps keep both proofs.
                if(large && version!=null && initial.inputKind=="LINEAR" && preImaging==null &&
                    processing is NativeExportProcessing && version.bytes==initial.width.toLong()*initial.height*12) {
                    sourceHashScope=optionalCache {
                        NativeFilmBridge.nativeBeginExportHash(sourceSnapshot.absolutePath,version.bytes)
                    } ?: 0L
                }
                val initialKey=if(cold)ExportSnapshotCopy.fileKey(sourceSnapshot) else null
                val initialTime=if(cold)sourceSnapshot.lastModified() else 0L
                // Only a trustworthy change stamp can prove that the bytes
                // hashed in parallel are the bytes actually rendered. On
                // coarse providers take the first digest *before* rendering.
                fun startColdHash()=CoroutineScope(cacheJob).async(Dispatchers.IO) {
                    val worker=currentCoroutineContext()
                    optionalCache { validatedDigest(worker) }
                }
                val eagerDigest=if(cold && version!=null) {
                    // The native checkpoint already streams all bytes while
                    // rendering. Read its verified result after the render.
                    if(sourceHashScope==0L)coldDigest=startColdHash()
                    null
                } else optionalCache { if(presentation!=null)validatedDigest(cacheJob) else null }
                val lookupDigest=if(cold)null else eagerDigest
                fun stillMatches(digest:String):Boolean {
                    cacheJob.ensureActive()
                    if(version!=null && version!=SourceVersion.capture(sourceSnapshot))return false
                    // A warm lookup that misses also owns this snapshot. Avoid
                    // a second 50 MP digest when its high-resolution stamp holds.
                    if(version!=null && large)return true
                    if(cold && (initialTime!=sourceSnapshot.lastModified() || initialKey!=ExportSnapshotCopy.fileKey(sourceSnapshot)))return false
                    return sourceHasher.hash(sourceSnapshot){cacheJob.ensureActive()}==digest
                }
                val lookupIdentity=if(lookupDigest!=null)optionalCache {
                    timing.measure(ExportStageTime.LOOKUP) {
                        processing.encodedReuseIdentity(initial.width,initial.height,initial.parameters)
                    }
                }else null
                if(lookupIdentity!=null && (version==null || version==SourceVersion.capture(sourceSnapshot)))optionalCache {
                    val key=checkNotNull(presentation).bind(checkNotNull(lookupDigest),lookupIdentity)
                    storageLock.withLock {
                        encodedCache.acquire(key)?.use { lease ->
                            // Destination, transactional metadata replacement, and MediaStore copy.
                            val required=64L*1024*1024+3*lease.bytes+2*PhotoMetadata.BUDGET
                            val admission=admissionBytes(dir,required)
                            processing.trimCacheForReserve(admission)
                            if(android.os.StatFs(dir.path).availableBytes<admission)drainCleanupTrash()
                            if(android.os.StatFs(dir.path).availableBytes>=admission) {
                                val target=File(dir,"codec-reused-${java.util.UUID.randomUUID()}.${initial.format.extension}")
                                val reuseWork=MeasuredStageWork(1,listOf("copy")){p->progress(p)}.also{it.start()}
                                timing.measure(ExportStageTime.REPLAY) {
                                    lease.copyTo(target,{d,t->reuseWork.report("copy",d,t)}){cacheJob.ensureActive()}
                                }
                                reuseWork.finish("copy")
                                if(version!=null && version!=SourceVersion.capture(sourceSnapshot)) {
                                    target.delete()
                                    return@optionalCache null
                                }
                                reusedPayload=target;reservedBytes.set(required)
                                val backend=org.json.JSONObject(lease.receipt).optJSONObject("probe")?.optString("backend")
                                reusedBackend=dev.filmroom.diagnostics.GpuBackend.entries.firstOrNull{it.id==backend}
                            }
                        }
                    }
                }
                var freshlyPreparedInput=false
                if(reusedPayload==null) {
                val plan=timing.measure(ExportStageTime.PLAN) {
                    if(preImaging==null)processing.plan(initial.width,initial.height,initial.parameters)
                    else processing.planPreImaging(preImaging.outputWidth,preImaging.outputHeight,initial.parameters,PreImagingInput.nativeJson(preImaging,input))
                }
                storageLock.withLock {
                    val pre=preImaging
                    val sourceReady=input.length()==initial.width.toLong()*initial.height*12
                    val inputAndNative=if(pre!=null)PreImagingInput.nativeAndPendingSourceDiskBytes(plan,pre,sourceReady)
                        else if(sourceReady)ExportStoragePolicy.afterInput(plan)else ExportStoragePolicy.beforeInput(plan)
                    val hdrDisk=if(cameraGain!=null) {
                        val (w,h)=checkNotNull(gainDimensions)
                        LinearRgb.byteCount(w,h)+8L*1024*1024
                    } else if(generatedHdr) {
                        (if(needsSdrSource || separateHdrRender)plan.outputBytes else 0L) +
                            (if(hasPresentation)LinearRgb.byteCount(initial.outputWidth,initial.outputHeight) else 0L) + 8L*1024*1024
                    } else 0L
                    val required=inputAndNative+plan.checkpointReserveBytes+hdrDisk+(initial.border?.let{BorderExportPolicy.additionalDiskBytes(it)+(if(initial.parameters.preImagingBorder)PreImagingInput.additionalDiskBytes(it) else 0L)} ?: finalCrop?.let{CropCompositor.additionalDiskBytes(it,initial.parameters.imprint.dateEnabled)} ?: 0L)
                    val admission=admissionBytes(dir,required)
                    encodedCache.trimForReserve(admission){android.os.StatFs(dir.path).availableBytes}
                    processing.trimCacheForReserve(admission)
                    if(!ExportStoragePolicy.hasSpace(android.os.StatFs(dir.path).availableBytes,admission))drainCleanupTrash()
                    if(!ExportStoragePolicy.hasSpace(android.os.StatFs(dir.path).availableBytes,admission))throw EngineException(EngineFailure.STORAGE)
                    reservedBytes.set(required)
                }
                val needsInput=input.length()!=initial.width.toLong()*initial.height*12
                val hasPre=initial.border!=null && initial.parameters.preImagingBorder
                val headSteps=buildList {if(needsInput)add("input");if(hasPre)add("pre")}
                if(headSteps.isNotEmpty())headWork=MeasuredStageWork(1,headSteps){p->progress(p)}.also{it.start()}
                if(needsInput) {
                    val decodeStarted=timing.mark()
                    if(initial.inputKind=="LINEAR")throw EngineException(EngineFailure.INCOMPLETE)
                    input.delete()
                    val sourceFile=borrowedLinear?.takeIf{initial.inputKind in setOf("RAW","LINEAR_SOURCE")} ?: File(dir,if(initial.inputKind in setOf("RAW","LINEAR_SOURCE"))"source.rgb"else "source.image")
                    if(!sourceFile.isFile)throw EngineException(EngineFailure.INCOMPLETE)
                    val source=PhotoSource(sourceFile,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_25d728831d11),"application/octet-stream",initial.sourceWidth,initial.sourceHeight,sourceFile.length(),linearFile=sourceFile.takeIf{initial.inputKind in setOf("RAW","LINEAR_SOURCE")})
                    val prepared=File(dir,"prepared-input.part")
                    check(!prepared.exists()||prepared.delete()){ dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ba513cd4be11) }
                    try {
                        if(initial.maxEdge==null)repository.spoolOriginal(source,prepared){d,t->headWork?.report("input",d,t)}else repository.spoolSized(source,prepared,initial.maxEdge){d,t->headWork?.report("input",d,t)}
                        check(prepared.length()==initial.width.toLong()*initial.height*12)
                        if(initial.maxEdge!=null)FileOutputStream(prepared,true).use{it.fd.sync()}
                        Files.move(prepared.toPath(),input.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                        freshlyPreparedInput=true
                        headWork?.finish("input")
                    }finally{prepared.delete();timing.elapsed(ExportStageTime.SOURCE_DECODE,decodeStarted)}
                }
                if(input.length()!=initial.width.toLong()*initial.height*12)throw EngineException(EngineFailure.INCOMPLETE)
                val pre=initial.border?.takeIf{initial.parameters.preImagingBorder}
                val nativeInput=if(pre!=null){
                    val preStarted=timing.mark()
                    val coroutine=currentCoroutineContext()
                    val asset=borderProvider.resolve(pre){coroutine.ensureActive()}
                    val bytes=BorderCompositor.fileWorkingBytes(pre,asset)+(if(initial.parameters.imprint.enabled)dev.filmroom.imprint.ImprintPlan.MAX_WORKING_BYTES else 0L)
                    File(dir,"pre-imaging-input.rgb").also{target->
                        preImagingInput=target
                        BorderMemoryAdmission.withBudget(bytes,{NativeWorkReservations.snapshot(context)}){
                            val imprint=dev.filmroom.imprint.ImprintPlan.create(initial.parameters.imprint,captureMetadata,pre.outputWidth,pre.outputHeight,pre)
                            if (ultraHdr) {
                                hdrPhotoMask = UltraHdrJpeg.photoMask(pre.outputWidth, pre.outputHeight,
                                    BorderCompositor.hdrPhotoArea(pre, asset), imprint, checkNotNull(gainDimensions)) { coroutine.ensureActive() }
                            }
                            PreImagingInput.file(input,target,pre,asset,imprint,onProgress={d,t->headWork?.report("pre",d.toLong(),t.toLong())}){coroutine.ensureActive()}
                            headWork?.finish("pre")
                            timing.elapsed(ExportStageTime.PRE_BORDER,preStarted)
                        }
                    }
                }else input
                val historyWindow = HistoryPreviewWindow(!needsPreRenderPreview && !ultraHdr && !hasPresentation)
                val onNativeProgress:(EngineProgress)->Unit={p->
                    // Only after native work has acquired its slot. Starting
                    // at encoder entry contends with the first full-source JPEG.
                    if(historyWindow.claim(p.display.displayStage)) {
                        historyPreview=CoroutineScope(cacheJob).async(Dispatchers.IO) {
                            if(!historyWindow.start())return@async false
                            optionalCache {
                                val started=timing.mark()
                                RawSourcePreviewStore.tryComplete(dir,initial,sourceSnapshot,linearSnapshot,
                                    NativeWorkReservations.snapshot(context)).also {
                                    if(it)timing.elapsed(ExportStageTime.REMAINING_PREVIEW,started)
                                }
                            }==true
                        }
                    }
                    if(!previewAttempted && p.display.stage==6 && p.scanPreview!=null && previewAttempt!=null){
                        previewAttempted=true
                        val scanStarted=timing.mark()
                        try {BorderMemoryAdmission.withBudget(ScanPreviewStore.WORKING_BYTES,{NativeWorkReservations.snapshot(context)}){
                            ScanPreviewStore.publish(dir,checkNotNull(previewAttempt),p.scanPreview,initial,borderProvider){previewContext.ensureActive()}
                        }}catch(c:CancellationException){throw c}catch(_:Exception){}catch(_:OutOfMemoryError){}
                        finally { timing.elapsed(ExportStageTime.SCAN,scanStarted) }
                    }
                    progress(p.display,fromNative=true)
                }
                output=try { timing.measure(ExportStageTime.RENDER) {
                    if(generatedHdr && !separateHdrRender)processing.renderHdr(nativeInput,renderWidth,renderHeight,initial.parameters,dir,diskReserve(),pre?.let{PreImagingInput.nativeJson(it,input)},true,onNativeProgress)
                    else if(pre==null)processing.renderReserved(nativeInput,initial.width,initial.height,initial.parameters,dir,diskReserve(),onNativeProgress)
                    else processing.renderPreImaging(nativeInput,pre.outputWidth,pre.outputHeight,initial.parameters,dir,diskReserve(),PreImagingInput.nativeJson(pre,input),onNativeProgress)
                } } finally { historyWindow.close() }
                if(cold && sourceHashScope!=0L)coldDigest=startColdHash()
                if(separateHdrRender)companionInput=nativeInput
                }
                // A short render, replay, or refused overlap uses the retained
                // snapshot after publication. Never start cold work at encode.
                val hasComposition=reusedPayload==null && hasPresentation
                val tailSteps=buildList {
                    if(separateHdrRender)add("hdr")
                    if(needsSdrSource)add("sdr")
                    if(hasComposition)add("compose")
                    if(ultraHdr)add("gain")
                    if(reusedPayload==null)add("encode")
                    add("publish")
                }
                tailWork=MeasuredStageWork(7,tailSteps){p->progress(p)}.also{it.start()}
                val onTailWork:(String,Long,Long,Boolean)->Unit={step,d,t,finished->
                    val name=if(step=="copy")"publish" else step
                    if(finished)tailWork?.finish(name)else tailWork?.report(name,d,t)
                }
                // One persisted instant per encode attempt. A committed row is reused above;
                // an uncommitted retry gets its actual new export time, not the failed attempt time.
                update{it.copy(exportMillis=System.currentTimeMillis(),metadataWarning=captureMetadata.warning)}
                val exportRecord=checkNotNull(store.get(id))
                val prepared:(ExportResult)->Unit={result->timing.prepared();update{it.copy(mediaUri=result.uri.toString(),outputName=result.displayName)}}
                val committed:(ExportResult)->Unit={result->timing.committed();update{it.copy(mediaUri=result.uri.toString(),outputName=result.displayName,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e0cc395f6b84),messageUi=UiMessage.of(R.string.text_e0cc395f6b84))}}
                if(reusedPayload!=null) {
                    timing.measure(ExportStageTime.SAVE) {
                        repository.exportEncodedPayload(checkNotNull(reusedPayload),initial.outputWidth,initial.outputHeight,initial.format,
                        initial.parameters.outputColorSpace,captureMetadata,checkNotNull(exportRecord.exportMillis),prepared,committed,cacheSourceBackend=reusedBackend,
                        onMetadataWarning={warning->update{it.copy(metadataWarning=warning)}},onWork=onTailWork)
                    }
                } else {
                val render=checkNotNull(output)
                val extended=if(separateHdrRender) {
                    val hdrStarted=timing.mark()
                    processing.renderHdr(checkNotNull(companionInput),renderWidth,renderHeight,initial.parameters,dir,diskReserve(),
                        preImaging?.let{PreImagingInput.nativeJson(it,input)},false){progress->
                        val display=progress.display
                        val done=(display.displayStage.coerceIn(1,6)-1)*100+(display.displayPercent ?: 0)
                        tailWork?.report("hdr",done.toLong(),600)
                    }.also{extendedOutput=it;timing.elapsed(ExportStageTime.HDR,hdrStarted);tailWork?.finish("hdr")}
                } else render
                val baseSource=if(needsSdrSource) {
                    val target=File(dir,"film-result-${java.util.UUID.randomUUID()}.rgb")
                    sdrSource=target
                    withContext(Dispatchers.IO) {
                        val job=currentCoroutineContext()
                        UltraHdrJpeg.writeSdrSource(render,target,renderWidth,renderHeight,initial.parameters.brightness.toDouble(),{job.ensureActive()}){
                            tailWork?.report("sdr",it.toLong(),renderHeight.toLong())
                        }
                    }
                    tailWork?.finish("sdr")
                    target
                } else render
                fun composeBoth(composite:(File,File,(Int,Int)->Unit)->Unit):File {
                    val target=File(dir,"film-result-${java.util.UUID.randomUUID()}.rgb")
                    framedOutput=target
                    composite(baseSource,target){d,t->tailWork?.report("compose",d.toLong(),if(generatedHdr)2L*t else t.toLong())}
                    if(generatedHdr) {
                        val hdrTarget=File(dir,"film-result-${java.util.UUID.randomUUID()}.rgb")
                        hdrFramedOutput=hdrTarget
                        composite(extended,hdrTarget){d,t->tailWork?.report("compose",d.toLong()+t,2L*t)}
                    }
                    return target
                }
                val hdrPresentBytes=if(generatedHdr && hasComposition)LinearRgb.byteCount(initial.outputWidth,initial.outputHeight) else 0L
                val imprintBudget=if(initial.parameters.imprint.dateEnabled || (initial.border!=null && initial.parameters.imprint.exposure))dev.filmroom.imprint.ImprintPlan.MAX_WORKING_BYTES else 0L
                val composeStarted=timing.mark()
                val encodingInput=initial.border?.let{border->
                    // Resolve only for final legacy composition or the new clear-hole mask; no second image/border pass.
                    val borderContext=currentCoroutineContext()
                    val asset=withContext(Dispatchers.IO){borderProvider.resolve(border){borderContext.ensureActive()}}
                    val memory=android.app.ActivityManager.MemoryInfo().also{(context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it)}
                    if(memory.lowMemory || memory.availMem-memory.threshold<(BorderCompositor.fileWorkingBytes(border,asset)+imprintBudget)*4)throw OutOfMemoryError("border admission")
                    if(android.os.StatFs(dir.path).availableBytes<BorderExportPolicy.additionalDiskBytes(border)+hdrPresentBytes+64L*1024*1024)throw EngineException(EngineFailure.STORAGE)
                    val coroutine=currentCoroutineContext()
                    BorderMemoryAdmission.withBudget(BorderCompositor.fileWorkingBytes(border,asset)+imprintBudget,{NativeWorkReservations.snapshot(context)}) {
                        if(initial.parameters.preImagingBorder)composeBoth{source,target,progress->
                            PreImagingInput.restoreHoles(source,target,border,asset,onProgress=progress){coroutine.ensureActive()}
                        } else {
                            val imprint=dev.filmroom.imprint.ImprintPlan.create(initial.parameters.imprint,captureMetadata,border.outputWidth,border.outputHeight,border)
                            if (ultraHdr) {
                                hdrPhotoMask = UltraHdrJpeg.photoMask(border.outputWidth, border.outputHeight,
                                    BorderCompositor.hdrPhotoArea(border, asset), imprint, checkNotNull(gainDimensions)) { coroutine.ensureActive() }
                            }
                            val color=OutputColorSpace.parse(initial.parameters.outputColorSpace)
                            composeBoth{source,target,progress->
                                BorderCompositor.composite(source,target,border,asset,color,imprint,onProgress=progress){coroutine.ensureActive()}
                            }
                        }
                    }
                } ?: finalCrop?.let{crop->
                    if(android.os.StatFs(dir.path).availableBytes<CropCompositor.additionalDiskBytes(crop,initial.parameters.imprint.dateEnabled)+hdrPresentBytes+64L*1024*1024)throw EngineException(EngineFailure.STORAGE)
                    val coroutine=currentCoroutineContext()
                    BorderMemoryAdmission.withBudget(CropCompositor.fileWorkingBytes(crop)+imprintBudget,{NativeWorkReservations.snapshot(context)}){
                        val imprint=dev.filmroom.imprint.ImprintPlan.create(initial.parameters.imprint,captureMetadata,crop.outputWidth,crop.outputHeight,monochromeFilm=initial.parameters.isMonochromeFilm)
                        if (ultraHdr) {
                            hdrPhotoMask = UltraHdrJpeg.photoMask(crop.outputWidth, crop.outputHeight, null, imprint,
                                checkNotNull(gainDimensions)) { coroutine.ensureActive() }
                        }
                        val color=OutputColorSpace.parse(initial.parameters.outputColorSpace)
                        composeBoth{source,target,progress->
                            CropCompositor.composite(source,target,crop,imprint,color,onProgress=progress){coroutine.ensureActive()}
                        }
                    }
                } ?: baseSource
                if (initial.liveEffect == null && sdrCeiling==null && initial.parameters.outputColorSpace == "sRGB") {
                    finalLinearPreviewSource = encodingInput
                }
                if(hasComposition){
                    timing.elapsed(ExportStageTime.COMPOSE,composeStarted)
                    tailWork?.finish("compose")
                }
                // PNG's optional tee owns bytes only. A cold digest need not
                // finish before the encoder, nor before the gallery commit.
                if(!initial.parameters.preImagingBorder && initial.format==ExportFormat.PNG &&
                    (eagerDigest!=null || coldDigest!=null) && (initial.inputKind=="LINEAR" || freshlyPreparedInput))optionalCache {
                    val completion=processing.completedEncodedReuseIdentity() ?: return@optionalCache null
                    if(processing.encodedReuseIdentity(initial.width,initial.height,initial.parameters)!=completion.identity)return@optionalCache null
                    if(eagerDigest!=null && !large && !stillMatches(eagerDigest))return@optionalCache null
                    val key=eagerDigest?.let{checkNotNull(presentation).bind(it,completion.identity)}
                    storageLock.withLock {
                        pngCacheStream=encodedCache.beginStream(key,completion.receipt){bytes,write->
                            // Never wait while holding the cache monitor: intake takes these locks
                            // in the opposite order. A busy intake merely drops this optional tee.
                            if(!storageLock.tryLock())false else try {
                                if(android.os.StatFs(dir.path).availableBytes<Math.addExact(diskReserve(),bytes.toLong()))false
                                else {cacheJob.ensureActive();write();true}
                            }finally{storageLock.unlock()}
                        }
                        pngCompletion=completion
                    }
                }
                if(initial.liveEffect!=null) {
                    val liveStart=timing.mark()
                    liveProcessing.saveClean(context,dir,exportRecord,encodingInput){d,t->tailWork?.report("encode",d,t)}
                    timing.elapsed(ExportStageTime.LIVE_STILL,liveStart)
                    tailWork?.finish("encode")
                    val pairStart=timing.mark()
                    liveProcessing.publish(context,exportRecord,{p->tailWork?.report("publish",(p*1000).toLong(),1000)},onPrepared={uris,names->
                        timing.prepared()
                        update{it.copy(mediaUri=requireNotNull(uris.firstOrNull()).toString(),outputName=names.first(),livePublishedUris=uris.map{u->u.toString()},livePublishedNames=names)}
                    }){saved,actualSize->
                        timing.committed()
                        val uri=requireNotNull(saved.publishedUris.firstOrNull())
                        update{it.copy(mediaUri=uri.toString(),outputName=saved.asset.image.file.name,livePublishedUris=saved.publishedUris.map{u->u.toString()},livePublishedNames=saved.asset.parts.map{it.file.name},liveOutputSize=actualSize)}
                    }
                    timing.elapsed(ExportStageTime.LIVE_PAIR,pairStart)
                } else timing.measure(ExportStageTime.SAVE) {
                    repository.exportLinear(encodingInput,initial.outputWidth,initial.outputHeight,initial.format,initial.quality,
                    onPrepared=prepared,
                    onCommitted=committed,
                    outputColorSpace=initial.parameters.outputColorSpace,
                    photoMetadata=captureMetadata,
                    exportMillis=checkNotNull(exportRecord.exportMillis),
                    onMetadataWarning={warning->update{it.copy(metadataWarning=warning)}},
                    pngPixelPayload=pngCacheStream,
                    onWork=onTailWork,
                    hdrSource=if(generatedHdr)hdrFramedOutput ?: extended else null,
                    cameraHdr=cameraGain,
                    cameraHdrPresentation=if(cameraGain!=null)initial.border?.let(::BorderSampling)
                        ?: finalCrop?.let(CropCompositor::map) else null,
                    hdrReferenceWhite=UltraHdrJpeg.referenceWhite(initial.parameters.brightness.toDouble()),
                    hdrRestoreAboveReferenceWhiteOnly=separateHdrRender,
                    sdrCeiling=sdrCeiling,
                    hdrPhotoMask=hdrPhotoMask,
                    onEncodedPayload={encoded->
                        if(encoded.length() !in 1L..EncodedPayloadCache.MAX_BYTES)return@exportLinear
                        if(initial.inputKind!="LINEAR" && !freshlyPreparedInput)return@exportLinear
                        val sourceDigest=coldDigest?.await() ?: eagerDigest
                        // Old prepared spools/checkpoint resumes are not certified as a new
                        // decoding of source.image. Direct LINEAR is itself content-hashed.
                        // Reject an impossible payload before a second, potentially
                        // hundreds-of-MiB, source digest. stage() checks again.
                        if(sourceDigest!=null)optionalCache {
                            val stageStarted=timing.mark()
                            val completion=processing.completedEncodedReuseIdentity() ?: return@optionalCache null
                            // Never publish a token for a different memory-budget request or a device
                            // which became quarantined during presentation/encoding.
                            if(processing.encodedReuseIdentity(initial.width,initial.height,initial.parameters)!=completion.identity)return@optionalCache null
                            if(!stillMatches(sourceDigest))return@optionalCache null
                            val key=checkNotNull(presentation).bind(sourceDigest,completion.identity)
                            storageLock.withLock {
                                cacheTicket=encodedCache.stage(key,encoded,completion.receipt,diskReserve(),{android.os.StatFs(dir.path).availableBytes}){cacheJob.ensureActive()}
                                timing.elapsed(ExportStageTime.CACHE_STAGE,stageStarted)
                            }
                        }
                    })
                }
                currentCoroutineContext().ensureActive()
                optionalCache {
                    if(pngCacheStream?.canFinish()==true && pngCompletion!=null) {
                        // Bind the proven identity only after a complete PNG and
                        // source digest. A rejected candidate stays unpublishable.
                        val sourceDigest=coldDigest?.await() ?: eagerDigest
                        val identity=pngCompletion!!.identity
                        if(sourceDigest!=null && processing.encodedReuseIdentity(initial.width,initial.height,initial.parameters)==identity &&
                            stillMatches(sourceDigest)) {
                            val key=checkNotNull(presentation).bind(sourceDigest,identity)
                            cacheTicket=pngCacheStream?.finish(key){cacheJob.ensureActive()}
                        }
                    }
                    cacheTicket?.commit{cacheJob.ensureActive()}
                }
                }
            }
            coldDigest?.cancelAndJoin()
            // Publication has returned a durable success. Claim completion under the same
            // lock as cancel before thumbnail/cleanup can observe a CANCELLED record and
            // delete its retained source and clean still. Cosmetic tail work is not cancellable.
            withContext(NonCancellable+Dispatchers.IO) {
                // A terminal job may lose its snapshot during startup cleanup.
                // Finish the retained source before publishing that state.
                val history=historyPreview
                if(initial.liveEffect==null && maxOf(initial.sourceWidth,initial.sourceHeight)>480) {
                    timing.measure(ExportStageTime.HISTORY_TAIL) {
                        history?.join()
                        if(history==null || history.isCancelled || !history.await())populateDeferredSourcePreview(dir, initial, timing)
                    }
                }
                synchronized(activeLock) { update{it.copy(state=ExportJobState.COMPLETED)} }
                outcome=Outcome.SUCCESS
                timing.completed()
                tailWork?.finish("publish")
                store.get(id)?.mediaUri?.let { uri->
                    val diagnostic=Diagnostics.begin(Operation.FINAL_PREVIEW,diagnosticContext.enrich(SafeInfo()))
                    val saved=timing.measure(ExportStageTime.FINAL_THUMBNAIL) {
                        runCatching{finalThumbnailWriter?.invoke(uri,dir) ?: saveFinalThumbnail(uri,dir,initial,finalLinearPreviewSource)}.isSuccess
                    }
                    Diagnostics.end(diagnostic,if(saved)Outcome.SUCCESS else Outcome.FAILED)
                }
                deleteAttemptScratch(dir, output);output=null
                val clean=timing.measure(ExportStageTime.CLEANUP){ cleanup(id) }
                update{it.copy(state=ExportJobState.COMPLETED,progress=ExportDisplayProgress(8,if(clean)1 else 0,1,measured=tailWork!=null),message=listOfNotNull(if(clean)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1bd91a7d0c53)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_598870cac16e),it.metadataWarning).joinToString("；"),messageUi=UiMessage.of(if(clean)R.string.text_1bd91a7d0c53 else R.string.text_598870cac16e))}
            }
        } catch(c:CancellationException) {
            outcome=Outcome.CANCELLED
            drainReaders()
            negativeDiagnostics?.cancel()
            ScanPreviewStore.clear(dir);ExportPresentationStore.clear(context,id)
            withContext(NonCancellable+Dispatchers.IO) {
                val current=store.get(id)!!
                val verification=runCatching {
                    if(current.liveEffect!=null)liveProcessing.recover(context)
                    committedOutput(current)
                }
                val committed=verification.getOrNull()
                if(current.liveEffect!=null && verification.isFailure) {
                    update{it.copy(state=ExportJobState.PAUSED,failure=ExportJobFailure.RECOVERY_INVALID,message=dev.filmroom.i18n.L10n.text(R.string.text_801eccbf436d),messageUi=UiMessage.of(R.string.text_801eccbf436d))}
                }
                else if(committed!=null){
                    kotlinx.coroutines.withTimeoutOrNull(5_000L) { populateDeferredSourcePreview(dir, current, timing) }
                    outcome=Outcome.SUCCESS;timing.completed();update{it.copy(state=ExportJobState.COMPLETED,message=listOfNotNull(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1bd91a7d0c53),it.metadataWarning).joinToString("；"),messageUi=UiMessage.of(R.string.text_1bd91a7d0c53))};cleanup(id)
                }
                else if(current.state==ExportJobState.CANCELLED){cleanup(id);update{it.copy(message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a37778f17c5f),messageUi=UiMessage.of(R.string.text_a37778f17c5f))}}
                else update{it.copy(state=ExportJobState.PAUSED,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3df4e91da12d),messageUi=UiMessage.of(R.string.text_3df4e91da12d))}
            }
            throw c
        } catch(t:Exception) {negativeDiagnostics?.jobTerminal();ScanPreviewStore.clear(dir);ExportPresentationStore.clear(context,id);update{it.copy(state=if((t as? EngineException)?.failure==EngineFailure.STORAGE)ExportJobState.PAUSED else ExportJobState.FAILED,failure=if((t as? EngineException)?.failure==EngineFailure.INCOMPLETE)ExportJobFailure.RECOVERY_INVALID else ExportJobFailure.NONE,message=if((t as? EngineException)?.failure==EngineFailure.INCOMPLETE)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_801eccbf436d)else if((t as? EngineException)?.failure==EngineFailure.STORAGE)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a3290bb56b7f)else (t as? EngineException)?.message ?: (t as? PhotoException)?.message ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c42a34760d85),messageUi=when((t as? EngineException)?.failure){
            EngineFailure.INCOMPLETE->UiMessage.of(R.string.text_801eccbf436d)
            EngineFailure.STORAGE->UiMessage.of(R.string.text_a3290bb56b7f)
            else->(t as? EngineException)?.uiMessage ?: (t as? PhotoException)?.uiMessage ?: UiMessage.of(R.string.text_c42a34760d85)
        })}}
        catch(t:OutOfMemoryError){negativeDiagnostics?.jobTerminal();ScanPreviewStore.clear(dir);ExportPresentationStore.clear(context,id);update{it.copy(state=ExportJobState.FAILED,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_84d1e185592a),messageUi=UiMessage.of(R.string.text_84d1e185592a))}}
        finally {
            try { drainReaders() } finally {
                if(sourceHashScope!=0L)runCatching { NativeFilmBridge.nativeEndExportHash(sourceHashScope) }
            }
            trace?.let{Diagnostics.end(it,outcome,diagnosticContext.enrich(timing.finish(outcome==Outcome.SUCCESS)))}
            negativeDiagnostics?.jobTerminal();reservedBytes.set(0);store.interruptedInMemory(id);withContext(NonCancellable+Dispatchers.IO){deleteAttemptScratch(dir, output);framedOutput?.let(::trashOrDelete);sdrSource?.let(::trashOrDelete);deleteAttemptScratch(dir, extendedOutput);hdrFramedOutput?.let(::trashOrDelete);preImagingInput?.let(::trashOrDelete);reusedPayload?.let(::trashOrDelete);cacheTicket?.close();pngCacheStream?.close()}}
    }
    /** Only deletes direct job-root scratch files; committed Stage-6 checkpoint planes under checkpoint/ survive Stage 7 retries and are cleaned with the job dir on terminal cleanup. */
    private fun deleteAttemptScratch(dir: File, file: File?) {
        if (file == null) return
        val parent = runCatching { file.canonicalFile.parentFile }.getOrNull()
        val jobDir = runCatching { dir.canonicalFile }.getOrNull()
        if (parent != null && parent == jobDir) trashOrDelete(file)
    }
    private suspend fun populateDeferredSourcePreview(dir: File, job: ExportJob, timing: ExportAttemptTiming) {
        if (job.liveEffect != null || maxOf(job.sourceWidth, job.sourceHeight) <= 480) return
        val isLinear = job.inputKind in setOf("LINEAR", "LINEAR_SOURCE", "RAW")
        val snap = (if (isLinear) resolveBorrowedLinear(job) else null)
            ?: File(dir, when(job.inputKind){"LINEAR"->"input.rgb";"RAW","LINEAR_SOURCE"->"source.rgb";else->"source.image"})
        if (!snap.isFile) return
        try {
            timing.measure(ExportStageTime.REMAINING_PREVIEW) {
                RawSourcePreviewStore.completeSourcePreview(dir, job, snap, isLinear) {
                    NativeWorkReservations.snapshot(context)
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            RawSourcePreviewStore.clear(dir)
        } catch (_: OutOfMemoryError) {
            RawSourcePreviewStore.clear(dir)
        }
    }
    /** A Live pair is successful only when every linked row is owned and published.
     * Never turn a half-published pair into success or retry into a duplicate. */
    private suspend fun committedOutput(job:ExportJob):ExportResult? {
        val uri=job.mediaUri ?: return null
        if(job.liveEffect==null)return repository.committedExport(uri,job.outputWidth,job.outputHeight,job.format)
        val uris=job.livePublishedUris
        if(uris.isEmpty() || uris.first()!=uri)throw EngineException(EngineFailure.INCOMPLETE)
        val results=uris.map{repository.committedExport(it,job.outputWidth,job.outputHeight,ExportFormat.JPEG)}
        if(results.all{it==null})return null
        if(results.any{it==null} || CleanResultStore.resolve(context,job)==null)throw EngineException(EngineFailure.INCOMPLETE)
        return results.first()
    }
    /** Cache IO/identity/optional ABI failures cannot turn a valid cold export into a failure. */
    private suspend fun <T> optionalCache(work:suspend ()->T?):T? = try {work()}catch(c:CancellationException){throw c}catch(_:Exception){null}catch(_:LinkageError){null}catch(_:OutOfMemoryError){null}
    private suspend fun saveFinalThumbnail(uri:String,dir:File,job:ExportJob,linearOutput:File?) {
        // Fast path: for cold sRGB renders, build the 1024px thumbnail directly from the
        // hot linear output spool via native parallel bilinear + sRGB LUT (~15 ms vs ~508 ms
        // re-decoding a 50MP JPEG through Android ImageDecoder/MediaStore).
        if (linearOutput != null && linearOutput.isFile &&
            linearOutput.length() == LinearRgb.byteCount(job.outputWidth, job.outputHeight)) {
            val wroteDirect = runCatching {
                val coroutine = currentCoroutineContext()
                BorderMemoryAdmission.withBudget(ExportFinalPreview.WORKING_BYTES, { NativeWorkReservations.snapshot(context) }) {
                    val bitmap = RawSourcePreviewStore.nativeLinearBitmap(
                        linearOutput, job.outputWidth, job.outputHeight, ExportFinalPreview.MAX_EDGE, coroutine
                    ) ?: return@withBudget false
                    try { ExportFinalPreview.write(bitmap, dir); true } finally { bitmap.recycle() }
                }
            }.getOrDefault(false)
            if (wroteDirect) return
        }
        saveFinalThumbnail(uri, dir)
    }
    private fun saveFinalThumbnail(uri:String,dir:File) {
        fun save(edge:Int,budget:Long) {
            BorderMemoryAdmission.withBudget(budget,{NativeWorkReservations.snapshot(context)}) {
                val bitmap=ExportFinalPreview.decode(context,uri,edge)
                try {ExportFinalPreview.write(bitmap,dir)}finally{bitmap.recycle()}
            }
        }
        // This optional derivative cannot turn a committed photo into a failure.
        // If the larger display bitmap is not admitted, retain the old small-photo
        // fallback; opening that record later can refine it from the saved media.
        try {save(ExportFinalPreview.MAX_EDGE,ExportFinalPreview.WORKING_BYTES)}
        catch(c:CancellationException){throw c}
        catch(_:Exception){save(240,4L*1024*1024)}
        catch(_:OutOfMemoryError){save(240,4L*1024*1024)}
    }
    private fun trashOrDelete(entry:File):Boolean {
        if(!entry.exists())return true
        val large=entry.isDirectory || entry.length()>=ASYNC_CLEANUP_MIN_BYTES
        if(large) {
            val trashRoot=File(store.root,CLEANUP_TRASH_DIR)
            if(trashRoot.isDirectory || trashRoot.mkdirs()) {
                val dest=File(trashRoot,java.util.UUID.randomUUID().toString())
                val moved=runCatching {
                    Files.move(entry.toPath(),dest.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    true
                }.getOrElse { entry.renameTo(dest) }
                if(moved) {
                    launchTrashDelete(dest)
                    return true
                }
            }
        }
        return if(entry.isDirectory)entry.deleteRecursively() else entry.delete()
    }
    private fun cleanup(id:String):Boolean {
        val current = store.get(id)
        if(current?.state in setOf(ExportJobState.CANCELLED,ExportJobState.FAILED))ExportPresentationStore.clear(context,id)
        // Resume reuses this exact frozen input. Never keep intermediate renders, and
        // never mark a partially copied source or a single-photo cancel as resumable.
        val retained = current?.takeIf { it.retainedAfterStop }?.let {
            when (it.inputKind) {
                "LINEAR" -> "input.rgb"
                "LINEAR_SOURCE", "RAW" -> "source.rgb"
                else -> "source.image"
            }
        }
        if (retained == null) {
            releaseBorrowed(id)
        }
        val dir=store.directory(id)
        val scanFile=if(current?.state==ExportJobState.COMPLETED)ScanPreviewStore.select(dir)?.name else null
        return dir.listFiles()?.filter{it.name != retained && it.name !in setOf("manifest.json","manifest.json.bak","original-preview.jpg","negative-preview.jpg","negative-preview.png","final-preview.jpg") && !(current?.state!=ExportJobState.CANCELLED && RawSourcePreviewStore.retained(it.name)) && !(current?.state!=ExportJobState.CANCELLED && CleanResultStore.retained(it.name)) && it.name!=scanFile && !NegativePreviewStore.retain(dir,it)}
            ?.map(::trashOrDelete)?.all{it} ?: false
    }
    class IntakeLease internal constructor(val generation:Long,private val release:()->Unit):java.io.Closeable {
        override fun close()=release()
    }
    companion object {
        private const val DERIVATIVE_RESERVE=32L*1024*1024
        private const val ASYNC_CLEANUP_MIN_BYTES=1024L*1024L
        private const val CLEANUP_TRASH_DIR=".cleanup-trash"
        private val BORROWABLE_LINEAR_SPOOL=Regex("(?:raw|heic)-source-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.rgb")
        private val STARTUP_BLOCKED_MESSAGE get()=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_31912f0eff0f)
        fun currentGeneration():Long=pauseGeneration.get()
        fun announcePause():Long=pauseGeneration.incrementAndGet()
        private val pauseGeneration=java.util.concurrent.atomic.AtomicLong(0)
        private val intakes=java.util.concurrent.atomic.AtomicInteger(0)
        /** 必须在用户确认的主线程、第一次挂起之前调用。 */
        fun beginIntake(context:Context):IntakeLease {
            intakes.incrementAndGet()
            val closed=java.util.concurrent.atomic.AtomicBoolean(false)
            val lease=IntakeLease(pauseGeneration.get()){if(closed.compareAndSet(false,true))intakes.decrementAndGet()}
            try {context.startForegroundService(Intent(context,ExportService::class.java));return lease}
            catch(t:Throwable){lease.close();throw t}
        }
        @Volatile private var instance:ExportQueue?=null
        fun get(context:Context):ExportQueue=instance ?: synchronized(this){instance ?: ExportQueue(context.applicationContext).also{instance=it}}

    }
}
