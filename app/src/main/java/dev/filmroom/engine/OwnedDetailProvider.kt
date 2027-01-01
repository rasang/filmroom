package dev.filmroom.engine

import dev.filmroom.diagnostics.*
import android.content.Context
import android.graphics.Bitmap
import dev.filmroom.io.DetailSource
import dev.filmroom.io.DetailSourceFactory
import dev.filmroom.io.LinearRgb
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class DetailUnavailable(val code:String):Exception("Detail unavailable: $code")
data class DetailRect(val x:Int,val y:Int,val width:Int,val height:Int)
data class DetailKey(val source:String,val mapping:String,val data:String,val parameters:String,val width:Int,val height:Int)
/** Caller owns bitmap. Quality/backend apply only to this working grid, not original-size export. */
data class DetailTile(val key:DetailKey,val core:DetailRect,val sample:DetailRect,val bitmap:Bitmap,val cpuFallback:Boolean,
    val actualBackend:String="cpu",val backendReason:String="",val quality:String="ExactSameWorkingGrid",val diagnosticTiming:DetailTiming?=null)

internal const val ORIGINAL_DETAIL_PIXELS=9L*1024*512
internal fun originalSampleFits(width:Int,height:Int)=
    width in 1..4096 && height in 1..4096 && width.toLong()*height<=ORIGINAL_DETAIL_PIXELS

/** Per-open signal for the direct preview watchdog. Never claim progress while
 * waiting on I/O, a worker, an admission or a previously cancelled owner. */
internal class OriginalBuildProgress : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OriginalBuildProgress>
    // Main only publishes a pair. The existing cancellation watcher handles
    // the optional JNI call, scoped to its own session and build operation.
    @Volatile private var center:Pair<Int,Int>?=null
    fun target(x:Int,y:Int){center=x to y}
    fun retract(){center=null}
    internal class Publisher(private val progress:OriginalBuildProgress) {
        private var sent:Pair<Int,Int>?=null
        private var disabled=false
        fun poll(send:(Int,Int)->Boolean) {
            val next=progress.center
            if(disabled || sent==next)return
            try {
                if(send(next?.first ?: -1,next?.second ?: -1))sent=next
            } catch(_:LinkageError){disabled=true}
              catch(_:Exception){disabled=true}
        }
    }
    @Volatile var inNativeBuild=false
        private set
    @Volatile var completedAt:Long?=null
        private set
    fun <T> duringBuild(block:()->T):T {
        completedAt=null
        inNativeBuild=true
        try { return block().also{completedAt=android.os.SystemClock.uptimeMillis()} }
        finally { inNativeBuild=false }
    }
}

/** Original pixel coordinates. Evidence about the execution plan only, never part of the recipe. */
data class OriginalRegionGrid(
    val coreWidth:Int,val coreHeight:Int,
    val placement:Placement?=null,val anchor:DetailRect?=null,
    internal val patchOnly:Boolean=false,
    internal val outerColumns:Columns?=null
) {
    /** The proof row keeps its anchor. Other rows may span the same view with a different pitch. */
    data class Columns(val x:Int,val step:Int)
    data class Placement(val halo:Int,val proof:DetailRect,val expandedPixelLimit:Int?=null)
    init {
        require(coreWidth in 1..1024 && coreHeight in 1..1024)
        require(!patchOnly || maxOf(coreWidth,coreHeight)<=OriginalPatchBudget.EDGE)
        require(outerColumns==null || (anchor!=null && patchOnly && outerColumns.step in 1..coreWidth))
        require(anchor==null || (anchor.width in 1..coreWidth && anchor.height in 1..coreHeight))
    }
    companion object {
        internal fun read(result:JSONObject,width:Int,height:Int,patchOnly:Boolean=false):OriginalRegionGrid? {
            // Older providers still support a single tight region.
            if(!patchOnly && !result.has("originalGrid"))return null
            fun invalid():Nothing=throw DetailUnavailable("INVALID_RESULT")
            fun JSONObject.number(name:String,range:IntRange):Int {
                val value=opt(name)
                if(value !is Int && value !is Long)invalid()
                val n=(value as Number).toLong()
                if(n<range.first || n>range.last)invalid()
                return n.toInt()
            }
            val hint=result.optJSONObject("originalGrid") ?: invalid()
            val edge=if(patchOnly)OriginalPatchBudget.EDGE else 1024
            val w=hint.number("coreWidth",1..minOf(width,edge))
            val h=hint.number("coreHeight",1..minOf(height,edge))
            val proof=hint.optJSONObject("proofRect") ?: invalid()
            val x=proof.number("x",0 until width)
            val y=proof.number("y",0 until height)
            if(x%w!=0 || y%h!=0 || proof.number("w",1..w)!=minOf(width-x,w) ||
                proof.number("h",1..h)!=minOf(height-y,h))invalid()
            // Older engines would split an off-grid patch into several GPU jobs.
            // Only plan one when this build explicitly guarantees the fast path.
            val placement=when(hint.opt("flexiblePatch")) {
                null,false -> null
                true -> Placement(hint.number("halo",0..Int.MAX_VALUE),
                    DetailRect(x,y,minOf(width-x,w),minOf(height-y,h)),
                    if(hint.has("expandedPixelLimit"))hint.number("expandedPixelLimit",1..1_310_720) else null)
                else -> invalid()
            }
            return OriginalRegionGrid(w,h,placement,patchOnly=patchOnly)
        }
    }
}
private fun DetailRect.withGutter(fullWidth:Int,fullHeight:Int):DetailRect {
    val sx=(x-1).coerceAtLeast(0)
    val sy=(y-1).coerceAtLeast(0)
    return DetailRect(sx,sy,minOf(fullWidth,x+width+1)-sx,minOf(fullHeight,y+height+1)-sy)
}

/** A passive reservation persists across pans. Building and rendering borrow
 * only an idle worker. Foreground work preempts via nativeDestroy, but the
 * source, buffers and charge live until the synchronous worker has drained. */
private fun retainOriginalDetail(bytes:Long,memory:()->NativeMemorySnapshot,onPressure:()->Unit):RetainedNativeWork {
    val held=NativeWorkReservations.retainWithHeadroom(bytes,memory(),OriginalPatchBudget.workerSpareBytes,onPressure)
    return object:RetainedNativeWork {
        override fun close()=held.close()
        override suspend fun <T> run(memory:()->NativeMemorySnapshot,work:suspend ()->T):T =
            (NativeWorkReservations.tryRunIdle(1L,memory,onPressure,
                minimumSpareBytes=NativeWorkReservations.quickAdmissionBytes(),busyAsFailure=true){Result.success(work())}
                ?: throw NativeWorkUnavailable()).getOrThrow()
    }
}

/** Experimental adapter; constructing it does not enable UI. No export APIs/checkpoints are used. */
class OwnedDetailProvider internal constructor(
    private val suppliedRoot:File,private val suppliedApi:DetailNativeApi?,private val memory:()->NativeMemorySnapshot
) {
    private var power:android.os.PowerManager?=null
    constructor(context:Context):this(context.applicationContext.dataDir.absoluteFile,null,{NativeWorkReservations.snapshot(context.applicationContext)}) {
        power=context.applicationContext.getSystemService(android.os.PowerManager::class.java)
        // One best-effort sweep per editor, outside the first visible open.
        // Live source leases are acquired before the ownership marker appears.
        val factory=sources
        CoroutineScope(Dispatchers.IO).launch { runCatching { factory.cleanupOrphans() } }
    }
    internal fun prefetchAllowed():Boolean=runCatching {
        val manager=power ?: return@runCatching false
        IdlePrewarmPolicy.eligible(true,manager.isPowerSaveMode,manager.isInteractive,manager.currentThermalStatus,
            ExportWorkAdmissions.prewarmBlocked,!NativeWorkReservations.detailRetryIdle(),false)
    }.getOrDefault(false)
    private val api:DetailNativeApi get()=try{suppliedApi ?: NativeDetailBridge}catch(_:LinkageError){throw DetailUnavailable("UNAVAILABLE")}
    private fun capabilitiesJson()=suppliedApi?.nativeCapabilities() ?: NativeDetailBridge.capabilitiesJson
    private val root:File get()=suppliedRoot.canonicalFile
    private val sources:DetailSourceFactory get()=DetailSourceFactory(suppliedRoot,memory)
    fun supportsRegions():Boolean {
        val caps=status(try{capabilitiesJson()}catch(_:LinkageError){throw DetailUnavailable("UNAVAILABLE")},"capabilities")
        return caps.optBoolean("visibleRegion")
    }
    suspend fun cleanupOwnedOrphans()=withContext(Dispatchers.IO) {
        sources.cleanupOrphans()
        if(File(root,"files/engine-data").isDirectory && File(root,"cache/detail-preview/sessions").isDirectory) {
            val temporary=positiveId(status(try{api.nativeCreate(root.path)}catch(_:LinkageError){throw DetailUnavailable("UNAVAILABLE")},"create"),"sessionId")
            try{api.nativeDestroy(temporary)}catch(_:LinkageError){throw DetailUnavailable("UNAVAILABLE")}
        }
    }
    suspend fun open(photo:PhotoSource,parameters:EditorState,maxEdge:Int=1536,preferRegion:Boolean=false,initialRegion:DetailRect?=null,originalGrid:Boolean=false,
                     preferPatches:Boolean=false):OwnedDetailSession {
        val timing=currentCoroutineContext()[DetailTiming] ?: DetailTiming(DetailAttemptKind.OPEN)
        var owned:OwnedDetailSession?=null
        try { return withContext(Dispatchers.IO+timing) {
        timing.mark(DetailTimingPoint.OPEN_STARTED)
        val patches=if(originalGrid) {
            if(!preferRegion || !parameters.useGpu || initialRegion==null ||
                !dev.filmroom.io.PhotoLimits.validSource(photo.originalWidth,photo.originalHeight) ||
                initialRegion.width<=0 || initialRegion.height<=0 ||
                initialRegion.x<0 || initialRegion.y<0 ||
                initialRegion.x.toLong()+initialRegion.width>photo.originalWidth ||
                initialRegion.y.toLong()+initialRegion.height>photo.originalHeight)throw DetailUnavailable("UNSUPPORTED")
            val sample=initialRegion.withGutter(photo.originalWidth,photo.originalHeight)
            if(!originalSampleFits(sample.width,sample.height))throw DetailUnavailable("BUDGET_EXCEEDED")
            // The controller waits before starting the watchdog. A new export
            // racing that handoff must go through the bounded busy retry path.
            if(timing.kind==DetailAttemptKind.OPEN && ExportWorkAdmissions.prewarmBlocked)
                throw DetailUnavailable("WORKER_BUSY")
            val snapshot=memory()
            if(!OriginalPatchBudget.eligible(snapshot)) {
                timing.admission(NativeWorkReservations.originalPatchBudget(snapshot))
                throw NativeWorkUnavailable()
            }
            val caps=status(capabilitiesJson(),"capabilities")
            if(caps.optInt("originalGridAbi")!=1 || !DetailNativeContract.rgba8Available(caps))
                throw DetailUnavailable("UNSUPPORTED")
            val patchOnly=preferPatches && caps.opt("originalPatchAbi")==1
            if(!patchOnly && (NativeMemoryPolicy.chooseZoomBudgetMiB(snapshot) ?: 0)<512)throw NativeWorkUnavailable()
            if(patchOnly && photo.linearFile==null) {
                // Do not decode or spool a large JPEG for an already blocked grid.
                val preliminary=NativeWorkReservations.originalPatchBudgetForOpen(snapshot,photo.originalReuse)
                timing.admission(preliminary)
                if(preliminary.budgetMiB==0)throw NativeWorkUnavailable()
            }
            patchOnly
        } else false
        val dataRoot=File(root,"files/engine-data")
        if(!dataRoot.isDirectory)throw DetailUnavailable("DATA_NOT_READY") // ordinary engine owns installing immutable bundled data
        val job=currentCoroutineContext()
        timing.mark(DetailTimingPoint.DATA_HASH_START)
        val dataRevision=if(originalGrid) {
            val marker=File(dataRoot,".prepared-v2")
            VersionedEngineAssets.verifiedRevision(marker) ?: DetailSourceFactory.sha256(marker,job)
        } else {
            val digest=MessageDigest.getInstance("SHA-256")
            dataRoot.walkTopDown().filter{it.isFile}.sortedBy{it.relativeTo(dataRoot).path}.forEach {
                digest.update(it.relativeTo(dataRoot).path.toByteArray());digest.update(DetailSourceFactory.sha256(it,job).toByteArray())
            }
            digest.digest().joinToString(""){"%02x".format(it)}
        }
        timing.mark(DetailTimingPoint.DATA_HASH_END)
        timing.mark(DetailTimingPoint.METERING_START)
        // A stable underlay already owns the full-photo meter. Never queue
        // foreground metering on behalf of speculative high-resolution work.
        val metering=when {
            !parameters.autoExposure -> null
            originalGrid -> photo.previewMetering.peek(parameters.metering)?.takeIf {
                it.sourceRevision==photo.previewSourceRevision() && it.dataRevision=="linear-srgb-matrix-v1:$dataRevision"
            } ?: throw DetailUnavailable("METERING_UNAVAILABLE")
            else -> PreviewMetering.resolve(photo,suppliedRoot,parameters.metering,memory)
        }
        timing.mark(DetailTimingPoint.METERING_END)
        timing.mark(DetailTimingPoint.SOURCE_START)
        val source=if(originalGrid)sources.prepareOriginal(photo,timing) else sources.prepare(photo,maxEdge,timing)
        timing.sourceCache(source.cacheHit)
        timing.mark(DetailTimingPoint.SOURCE_END)
        var session:OwnedDetailSession?=null
        val pressureRequested=java.util.concurrent.atomic.AtomicBoolean(false)
        val pressureOwner=java.util.concurrent.atomic.AtomicReference<OwnedDetailSession?>()
        var retained:RetainedNativeWork?=null
        var sessionId=0L
        try {
            if(metering!=null && metering.sourceRevision!=photo.previewSourceRevision())throw DetailUnavailable("SOURCE_CHANGED")
            val params=JSONObject(parameters.json("preview", includePresentation=false)).apply { metering?.let {put("previewMetering",it.json())} }.toString()
            val key=DetailKey(source.sourceRevision,source.mappingRevision,dataRevision,params,source.width,source.height)
            val request=JSONObject().put("schemaVersion",1).put("width",key.width).put("height",key.height)
                .put("sourceRevision",key.source).put("mappingRevision",key.mapping).put("dataRevision",key.data)
                .put("parameters",JSONObject(params)).put("memoryBudgetBytes",512L*1024*1024)
                .put("diskBudgetBytes",(root.usableSpace-64L*1024*1024).coerceAtLeast(0))
                .put("stageCacheBytes",16L*1024*1024).put("spectrumCacheBytes",32L*1024*1024)
            if(originalGrid) {
                // Decode/spooling may have changed the headroom. Only the UI grid
                // can promise never to request a single full-viewport output.
                val snapshot=memory()
                val originalBudget=if(patches) {
                    val sample=NativeWorkReservations.originalPatchBudgetForOpen(snapshot,photo.originalReuse)
                    timing.admission(sample)
                    request.put("originalPatchOnly",true)
                    sample.budgetMiB.takeIf{it>0} ?: throw NativeWorkUnavailable()
                } else {
                    if(snapshot.lowRamDevice)throw NativeWorkUnavailable()
                    NativeMemoryPolicy.chooseZoomBudgetMiB(snapshot)?.takeIf{it>=512}?.coerceAtMost(672)
                        ?: throw NativeWorkUnavailable()
                }
                request.put("originalGrid",true)
                    .put("memoryBudgetBytes",originalBudget*NativeMemoryPolicy.MIB)
                    .put("stageCacheBytes",OriginalPatchBudget.CACHE_BYTES)
                    .put("spectrumCacheBytes",0L)
            }
            initialRegion?.let { hint ->
                require(hint.x>=0 && hint.y>=0 && hint.width>0 && hint.height>0 && hint.x.toLong()+hint.width<=key.width && hint.y.toLong()+hint.height<=key.height)
                request.put("initialRegion",JSONObject().put("x",hint.x).put("y",hint.y).put("w",hint.width).put("h",hint.height))
            }
            // Decide output strategy once, before native context construction. Only
            // explicit ROI memory-plan/admission refusal can choose legacy cells.
            timing.mark(DetailTimingPoint.PLAN_START)
            val admission=admitDetailOutput(request,preferRegion,plan={ json ->
                status(api.nativePlan(json),"plan").getJSONObject("plan").also {
                    if(it.getLong("diskReservedBytes")>root.usableSpace-64L*1024*1024)throw DetailUnavailable("STORAGE_BUDGET")
                }
            },retain={ bytes ->
                val onPressure:()->Unit={pressureRequested.set(true);pressureOwner.get()?.close()}
                try {
                    if(originalGrid)retainOriginalDetail(bytes,memory,onPressure)
                    else NativeWorkReservations.retainForDetail(bytes,memory,onPressure)
                } catch(e:NativeWorkUnavailable) {
                    if(patches)timing.admission(NativeWorkReservations.originalPatchBudget(memory()))
                    throw e
                }
            })
            timing.mark(DetailTimingPoint.PLAN_END)
            retained=admission.reservation
            timing.mark(DetailTimingPoint.CONTEXT_CREATE_START)
            sessionId=positiveId(status(api.nativeCreate(root.path),"create"),"sessionId")
            timing.mark(DetailTimingPoint.CONTEXT_CREATE_END)
            val capabilities=status(capabilitiesJson(),"capabilities")
            val rgba8=DetailNativeContract.rgba8Available(capabilities)
            if(originalGrid && !rgba8)throw DetailUnavailable("UNSUPPORTED")
            session=OwnedDetailSession(api,sessionId,key,parameters.useGpu,retained,source,memory,
                regionOutput=admission.regionOutput,rgba8Output=rgba8,diagnosticContext=timing.context,
                outputPool=PreviewBufferPool(if(patches)OriginalPatchBudget.BUFFER_BYTES else (if(originalGrid)18L else 32L)*NativeMemoryPolicy.MIB),
                originalGrid=originalGrid,patchOnly=patches,
                focusUpdates=patches && capabilities.opt("originalFocusAbi")==1,
                directBitmap=suppliedApi==null && DetailNativeContract.bitmapAvailable(capabilities))
            pressureOwner.set(session)
            retained=null // ownership transferred, including failures/cancellation during build
            owned=session
            if(pressureRequested.get()){session.close();throw DetailUnavailable("RESOURCE_PRESSURE")}
            if(patches && capabilities.opt("originalReuseAbi")==1) {
                photo.originalReuse.attach(sessionId,api) { bytes,retire ->
                    NativeWorkReservations.retainOriginalCache(bytes,memory(),
                        OriginalPatchBudget.workerSpareBytes+OriginalPatchBudget.DRIFT_BYTES,retire)
                }
            }
            session.build(admission.request,admission.peakBytes)
            job.ensureActive()
            timing.finish(DetailTimingTerminal.OPEN_READY)
            session
        } catch(t:Throwable) {
            if(session!=null)session.close() else {
                try{if(sessionId!=0L)runCatching{api.nativeDestroy(sessionId)}}finally{try{retained?.close()}finally{source.close()}}
            }
            if(pressureRequested.get() && job.isActive && (t is CancellationException || (t is DetailUnavailable && t.code in setOf("CANCELLED","INVALID_HANDLE","INVALID_OPERATION"))))throw DetailUnavailable("RESOURCE_PRESSURE")
            throw t
        }
    } } catch(t:Throwable){
        timing.failed(t)
        owned?.let{session->session.close();withContext(NonCancellable+Dispatchers.IO){session.awaitRetired()}}
        if(t is LinkageError)throw DetailUnavailable("UNAVAILABLE");throw t
    }
    }
}

/** Reuse a recent healthy OS sample only inside a serial session whose
 * working set is prepaid. Every tile still rechecks live reservation totals.
 * Rejections and low-memory devices always get a fresh binder reading. */
internal class PatchMemorySample(
    private val readMemory:()->NativeMemorySnapshot,
    private val clock:()->Long={android.os.SystemClock.elapsedRealtime()},
) {
    private var stamp=0L
    private var last:NativeMemorySnapshot?=null
    fun read():NativeMemorySnapshot {
        val now=clock()
        last?.takeIf{now-stamp in 0L until 125L}?.let{return it}
        val snapshot=readMemory()
        last=snapshot.takeIf{!it.lowMemory && !it.lowRamDevice &&
            it.availableBytes-it.thresholdBytes>=2L*1024*NativeMemoryPolicy.MIB}
        stamp=now
        return snapshot
    }
}

class OwnedDetailSession internal constructor(
    private val api:DetailNativeApi,private val id:Long,val key:DetailKey,
    private val requestedGpu:Boolean,private val reservation:RetainedNativeWork,
    private val source:DetailSource,private val memory:()->NativeMemorySnapshot,
    // Packed region output needs only a checked bitmap copy. Keep it on the
    // existing IO worker. CPU transfer still uses the compute dispatcher.
    private val conversionDispatcher:CoroutineDispatcher?=null,
    val regionOutput:Boolean=false,
    internal val rgba8Output:Boolean=false,
    private val outputPool:PreviewBufferPool=PreviewBufferPool(32L*1024*1024),
    val diagnosticContext:Long?=null,
    private val originalGrid:Boolean=false,
    private val patchOnly:Boolean=false,
    private val focusUpdates:Boolean=false,
    private val directBitmap:Boolean=false
):AutoCloseable {
    private val lock=Any()
    @Volatile private var closed=false
    val isClosed:Boolean get()=closed
    private var retirementListener:(()->Unit)?=null
    /** Listener may run on any thread; UI must marshal publication/removal to Main. */
    fun setRetirementListener(listener:()->Unit){
        val already=synchronized(lock){if(closed)true else {retirementListener=listener;false}}
        if(already)runCatching{listener()}
    }
    private var workers=0
    private var released=false
    private val retirementComplete=CompletableDeferred<Unit>()
    suspend fun awaitRetired(){retirementComplete.await()}
    private var destroyed=false
    private var identity:Map<String,Any>?=null
    private val patchMemory=PatchMemorySample(memory)
    private fun releaseIfDone(){if(closed && destroyed && workers==0 && !released){released=true;CoroutineScope(Dispatchers.IO).launch{
        try{outputPool.close();runCatching{source.close()}}finally{try{runCatching{reservation.close()}}finally{retirementComplete.complete(Unit)}}
    }}}
    override fun close(){
        var listener:(()->Unit)?=null
        val retire=synchronized(lock){if(closed)false else {closed=true;listener=retirementListener;retirementListener=null;true}}
        if(retire){
            CoroutineScope(Dispatchers.IO).launch {try{runCatching{api.nativeDestroy(id)}}finally{synchronized(lock){destroyed=true;releaseIfDone()}}}
            runCatching{listener?.invoke()}
        }
    }
    var regionGrid:OriginalRegionGrid?=null
        private set
    internal suspend fun build(request:String,admittedPeak:Long=0L) {
        val progress=if(originalGrid)currentCoroutineContext()[OriginalBuildProgress] else null
        val result=operation("build") { op,enter ->
            enter()
            fun build()=api.nativeBuild(id,op,source.relativePath,request)
            if(progress==null)build() else progress.duringBuild { build() }
        }
        validateIdentity(result)
        if(patchOnly) {
            val plan=result.optJSONObject("plan")
            if(plan?.opt("originalPatchOnly")!=true || plan.optLong("peakReservedBytes",-1L)!=admittedPeak ||
                admittedPeak<=0L)throw DetailUnavailable("INVALID_RESULT")
        }
        if(originalGrid)regionGrid=OriginalRegionGrid.read(result,key.width,key.height,patchOnly)
        currentCoroutineContext()[DetailTiming]?.validatedBackend(result)
        val descriptor=result.getJSONObject("identity")
        identity=descriptor.keys().asSequence().associateWith{descriptor.get(it)}
    }
    suspend fun tile(cellX:Int,cellY:Int):DetailTile {
        require(cellX>=0 && cellY>=0 && cellX<(key.width+255)/256 && cellY<(key.height+255)/256)
        val core=DetailRect(cellX*256,cellY*256,minOf(256,key.width-cellX*256),minOf(256,key.height-cellY*256))
        return render(core,null)
    }
    suspend fun region(core:DetailRect,cancelled:()->Boolean):DetailTile {
        if(!regionOutput)throw DetailUnavailable("UNSUPPORTED")
        require(core.x>=0 && core.y>=0 && core.width>0 && core.height>0 && core.x.toLong()+core.width<=key.width && core.y.toLong()+core.height<=key.height)
        return render(core,cancelled)
    }
    private suspend fun render(core:DetailRect,cancelled:(()->Boolean)?):DetailTile {
        val timing=currentCoroutineContext()[DetailTiming] ?: DetailTiming(if(cancelled==null)DetailAttemptKind.TILE else DetailAttemptKind.REGION,diagnosticContext)
        if(patchOnly && maxOf(core.width,core.height)>OriginalPatchBudget.EDGE)
            throw DetailUnavailable("BUDGET_EXCEEDED")
        val sample=core.withGutter(key.width,key.height)
        if(originalGrid && (cancelled==null || !originalSampleFits(sample.width,sample.height)))
            throw DetailUnavailable("BUDGET_EXCEEDED")
        val bitmapRegion=directBitmap && rgba8Output && cancelled!=null
        val bytes=Math.multiplyExact(Math.multiplyExact(sample.width,sample.height),if(rgba8Output)4 else 12)
        lateinit var output:ByteBuffer
        var outputLease:PreviewBufferPool.Lease?=null
        var ownedBitmap:Bitmap?=null
        try { return operationWithResult(if(cancelled==null)"tile" else "region",cancelled,timing,work={ op,enter ->
            timing.mark(DetailTimingPoint.OUTPUT_ALLOCATION_START)
            if(bitmapRegion) {
                ownedBitmap=Bitmap.createBitmap(sample.width,sample.height,Bitmap.Config.ARGB_8888)
                ownedBitmap!!.setHasAlpha(false)
            } else {
                outputLease=outputPool.acquire(if(rgba8Output)PreviewBufferPool.Kind.RGBA8_OUTPUT else PreviewBufferPool.Kind.LINEAR_OUTPUT,bytes)
                    ?: throw DetailUnavailable("RESOURCE_PRESSURE")
                output=checkNotNull(outputLease).buffer
            }
            timing.mark(DetailTimingPoint.OUTPUT_ALLOCATION_END)
            enter()
            if(bitmapRegion) {
                NativeDetailBridge.nativeRegionBitmap(id,op,core.x,core.y,core.width,core.height,checkNotNull(ownedBitmap))
            }else if(rgba8Output){
                if(cancelled==null)api.nativeTileRgba8(id,op,core.x/256,core.y/256,output) else api.nativeRegionRgba8(id,op,core.x,core.y,core.width,core.height,output)
            }else if(cancelled==null)api.nativeTile(id,op,core.x/256,core.y/256,output) else api.nativeRegion(id,op,core.x,core.y,core.width,core.height,output)
        }) { response ->
            timing.mark(DetailTimingPoint.VALIDATION_START)
            validateIdentity(response,identity ?: throw DetailUnavailable("INVALID_RESULT"))
            timing.validatedBackend(response)
            if(rgba8Output && response.optString("outputFormat")!="srgb-rgba8")throw DetailUnavailable("INVALID_RESULT")
            if(!response.getBoolean("outputValid") || response.getLong("bytesWritten")!=bytes.toLong() || rect(response.getJSONObject("coreRect"))!=core || rect(response.getJSONObject("sampleRect"))!=sample)throw DetailUnavailable("INVALID_RESULT")
            timing.mark(DetailTimingPoint.VALIDATION_END)
            // Keep session workers and the retained-work slot through postprocessing,
            // not merely through JNI: direct RGB, IntArray and bitmap still overlap.
            timing.mark(DetailTimingPoint.CONVERSION_START)
            withContext(conversionDispatcher ?: if(bitmapRegion)kotlin.coroutines.EmptyCoroutineContext else if(rgba8Output)Dispatchers.IO else Dispatchers.Default) {
                fun checkCurrent(){
                    if(cancelled?.invoke()==true)throw CancellationException("Obsolete viewport")
                    synchronized(lock){if(closed)throw CancellationException("Detail retired")}
                }
                currentCoroutineContext().ensureActive();checkCurrent()
                val bitmap=ownedBitmap ?: Bitmap.createBitmap(sample.width,sample.height,Bitmap.Config.ARGB_8888).also {
                    ownedBitmap=it
                    it.setHasAlpha(false)
                }
                if(!bitmapRegion)output.rewind()
                if(bitmapRegion) {
                    // The private bitmap now holds the validated native sample, gutter included.
                }else if(rgba8Output){
                    val conversionContext=currentCoroutineContext()
                    PreviewDisplay.copyRgba8(bitmap,output){conversionContext.ensureActive();checkCurrent()}
                }else {
                val rowCount=minOf(16,sample.height)
                val pixels=IntArray(sample.width*rowCount)
                for(y in 0 until sample.height step rowCount){
                    val rows=minOf(rowCount,sample.height-y)
                    for(i in 0 until sample.width*rows){
                        if(i%256==0){currentCoroutineContext().ensureActive();checkCurrent()}
                        val r=output.float;val g=output.float;val b=output.float
                        if(!r.isFinite() || !g.isFinite() || !b.isFinite())throw DetailUnavailable("INVALID_RESULT")
                        pixels[i]=0xff000000.toInt() or (LinearRgb.toSrgb8(r) shl 16) or (LinearRgb.toSrgb8(g) shl 8) or LinearRgb.toSrgb8(b)
                    }
                    bitmap.setPixels(pixels,0,sample.width,0,y,sample.width,rows)
                }
                }
                currentCoroutineContext().ensureActive();checkCurrent()
                runCatching { bitmap.prepareToDraw() }
                timing.mark(DetailTimingPoint.CONVERSION_END)
                DetailTile(key,core,sample,bitmap,response.getJSONObject("backend").getBoolean("cpuFallback"),
                    response.getJSONObject("backend").getString("actualBackend"),response.getJSONObject("backend").getString("reason"),response.getString("quality"),timing)
            }
        }.also{timing.returned()}}catch(t:Throwable){timing.failed(t);outputLease?.discard();ownedBitmap?.takeUnless{it.isRecycled}?.recycle();throw t}
        finally {outputLease?.close()}
    }
    private fun validateIdentity(response:JSONObject,built:Map<String,Any>?=null) {
        val j=response.getJSONObject("identity")
        DetailBackendContract.validate(response,requestedGpu,originalGrid)
        if(j.getString("sourceRevision")!=key.source || j.getString("mappingRevision")!=key.mapping || j.getString("dataRevision")!=key.data || j.getInt("width")!=key.width || j.getInt("height")!=key.height)throw DetailUnavailable("INVALID_RESULT")
        // Validate defaults and f32 metering once at build. Match every returned
        // field, including the exact serialized parameters, on every subsequent
        // patch without parsing both recipes or sorting and joining their keys.
        if(built!=null) {
            if(j.length()!=built.size || built.any{(field,value)-> j.opt(field)!=value})
                throw DetailUnavailable("INVALID_RESULT")
            return
        }
        // Native serializes defaults too; every explicitly requested field must survive unchanged.
        val actual=JSONObject(j.getString("parameters"));val expected=JSONObject(key.parameters)
        expected.keys().forEach { k -> if(!detailParameterEquivalent(k,expected.get(k),actual.opt(k)))throw DetailUnavailable("INVALID_RESULT") }
    }
    private suspend fun operation(name:String,cancelled:(()->Boolean)?=null,work:(Long,()->Unit)->String):JSONObject =
        operationWithResult(name,cancelled,work=work){it}
    private suspend fun <T> operationWithResult(name:String,cancelled:(()->Boolean)?=null,timing:DetailTiming?=null,work:(Long,()->Unit)->String,consume:suspend (JSONObject)->T):T {
        val caller=currentCoroutineContext();val diagnostic=timing ?: caller[DetailTiming];caller.ensureActive();if(cancelled?.invoke()==true)throw CancellationException("Obsolete viewport")
        val op=synchronized(lock){if(closed)throw CancellationException("Detail retired");if(workers!=0)throw DetailUnavailable("BUSY");positiveId(status(try{api.nativeBeginOperation(id)}catch(_:LinkageError){throw DetailUnavailable("UNAVAILABLE")},"beginOperation"),"operationId").also{workers++}}
        var invoked=false
        val region=cancelled as? RegionCancellation
        val watcher=if(region!=null)null else CoroutineScope(Dispatchers.Default).launch {
            val focus=if(name=="build" && focusUpdates)caller[OriginalBuildProgress]?.let{OriginalBuildProgress.Publisher(it)} else null
            while(isActive) {
                if(!caller.isActive || cancelled?.invoke()==true){runCatching{api.nativeCancel(id,op)};break}
                focus?.poll{x,y->status(api.nativeUpdateOriginalFocus(id,op,x,y),"originalFocus").opt("accepted")==true}
                delay(10)
            }
        }
        try {
            // RegionScheduler already owns a serial background worker. Only
            // dispatch the JNI notification if the viewport actually changes.
            region?.watch { CoroutineScope(Dispatchers.Default).launch { runCatching{api.nativeCancel(id,op)} } }
            return withContext(if(region!=null)kotlin.coroutines.EmptyCoroutineContext else Dispatchers.IO) {
                diagnostic?.mark(DetailTimingPoint.RESERVATION_REQUESTED)
                reservation.run({
                    if(cancelled?.invoke()==true)throw CancellationException("Obsolete viewport")
                    synchronized(lock){if(closed)throw CancellationException("Detail retired")}
                    if(patchOnly && region!=null)patchMemory.read() else memory()
                }) {
                    diagnostic?.mark(DetailTimingPoint.RESERVATION_ACQUIRED)
                    caller.ensureActive()
                    if(cancelled?.invoke()==true)throw CancellationException("Obsolete viewport")
                    val bench=dev.filmroom.PreviewExperiment
                    var signal:dev.filmroom.PreviewExperiment.NativeWindow?=null
                    val response=try {
                        work(op) {
                            invoked=true
                            diagnostic?.mark(DetailTimingPoint.JNI_ENTER)
                            if(originalGrid && bench.running)signal=bench.enter(name)
                        }
                    } finally {
                        signal?.let(bench::leave)
                        if(invoked)diagnostic?.mark(DetailTimingPoint.JNI_EXIT)
                    }
                    fun requireCurrent() {
                        caller.ensureActive()
                        if(cancelled?.invoke()==true)throw CancellationException("Obsolete viewport")
                    }
                    // Cancellation discards pixels, but cannot prove that a submitted GPU
                    // batch retired. Surface that failure even during a zoom handoff.
                    val checked=try { status(response,name) } catch(failure:DetailUnavailable) {
                        if(failure.code!="GPU_COMPLETION_UNCERTAIN")requireCurrent()
                        throw failure
                    }
                    requireCurrent()
                    consume(checked)
                }
            }
        } catch(_:LinkageError){
            invoked=false // symbol lookup failed before entering JNI; abandon the pending token
            throw DetailUnavailable("UNAVAILABLE")
        } finally {
            region?.done()
            watcher?.cancel()
            try{if(!invoked)runCatching{api.nativeReleaseOperation(id,op)}}finally{synchronized(lock){workers--;releaseIfDone()}}
        }
    }
}
internal fun status(raw:String,operation:String?):JSONObject {
    if(raw.length>65536)throw DetailUnavailable("INVALID_RESULT")
    val j=try{JSONObject(raw)}catch(_:Exception){throw DetailUnavailable("INVALID_RESULT")}
    if(j.optInt("schemaVersion")!=1 || (operation!=null && j.optString("operation")!=operation))throw DetailUnavailable("INVALID_RESULT")
    if(!j.optBoolean("ok") || j.optString("code")!="OK")throw DetailUnavailable(j.optString("code","INVALID_RESULT"))
    return j
}
internal fun positiveId(j:JSONObject,name:String):Long=j.getString(name).toLongOrNull()?.takeIf{it>0} ?: throw DetailUnavailable("INVALID_RESULT")
private fun rect(j:JSONObject)=DetailRect(j.getInt("x"),j.getInt("y"),j.getInt("w"),j.getInt("h"))
/** nativeMeasurePreview embeds an f32 EV into a JSON value as an exact widened
 * double. The typed Rust identity emits the shortest f32 decimal instead. Only
 * that field may change decimal spelling; require identical finite f32 bits. */
internal fun detailParameterEquivalent(name:String,expected:Any?,actual:Any?):Boolean {
    if(name!="previewMetering" || expected !is JSONObject || actual !is JSONObject)
        return jsonEquivalent(expected,actual)
    return expected.length()==actual.length() && expected.keys().asSequence().all { field ->
        val a=expected.get(field)
        val b=actual.opt(field)
        when {
            !actual.has(field) -> false
            field!="ev" -> jsonEquivalent(a,b)
            a !is Number || b !is Number -> false
            else -> a.toFloat().isFinite() && a.toFloat().toRawBits()==b.toFloat().toRawBits()
        }
    }
}
internal fun jsonEquivalent(a:Any?,b:Any?):Boolean=when {
    a is Number && b is Number -> a.toDouble()==b.toDouble()
    a is JSONObject && b is JSONObject -> a.length()==b.length() && a.keys().asSequence().all { b.has(it) && jsonEquivalent(a.get(it),b.get(it)) }
    else -> a==b
}

/** One operation on RegionScheduler's serial worker. A cancellation before
 * registration is delivered immediately, and never targets a later call. */
internal class RegionCancellation : ()->Boolean {
    @Volatile private var stopped=false
    private var callback:(()->Unit)?=null
    override fun invoke()=stopped
    fun get()=stopped
    @Synchronized fun set(value:Boolean) {
        require(value)
        if(!stopped) {
            stopped=true
            callback?.invoke()
        }
    }
    @Synchronized fun watch(callback:()->Unit) {
        check(this.callback==null)
        this.callback=callback
        if(stopped)callback()
    }
    @Synchronized fun done(){callback=null}
}
