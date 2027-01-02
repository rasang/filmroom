package dev.filmroom.diagnostics

import android.os.SystemClock
import dev.filmroom.io.PhotoLimits
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Local attempt counters, dimensions and fixed enums only. No photo IDs, hashes, positions or raw strings. */
enum class DetailAttemptKind { OPEN, REGION, TILE, FIRST_PRESENTATION, VIEWPORT, PREWARM, PREFETCH, WHOLE_FRAME }
// Stable journal ids. These are explicit so that enum reordering cannot
// reinterpret a previous version's timestamps after an update.
enum class DetailTimingPoint(internal val diskId:Int) {
    REQUESTED(0), SETTLE_END(1), OPEN_STARTED(2), DATA_HASH_START(3),
    DATA_HASH_END(4), METERING_START(5), METERING_END(6), SOURCE_START(7),
    SOURCE_RESERVATION_REQUESTED(8), SOURCE_RESERVATION_ACQUIRED(9), DECODE_START(10), DECODE_END(11),
    RESIZE_START(12), RESIZE_END(13), SOURCE_HASH_START(14), SOURCE_HASH_END(15),
    SOURCE_END(16), PLAN_START(17), PLAN_END(18), CONTEXT_CREATE_START(19),
    CONTEXT_CREATE_END(20), RENDER_QUEUED(21), WORKER_STARTED(22), RESERVATION_REQUESTED(23),
    RESERVATION_ACQUIRED(24), OUTPUT_ALLOCATION_START(25), OUTPUT_ALLOCATION_END(26), JNI_ENTER(27),
    JNI_EXIT(28), VALIDATION_START(29), VALIDATION_END(30), CONVERSION_START(31),
    CONVERSION_END(32), RETURNED(33), ADOPTED(34), FIRST_DRAW(35),
    FIRST_REGION_QUEUED(36), FIRST_REGION_JNI_ENTER(37), FIRST_REGION_JNI_EXIT(38), FIRST_REGION_ADOPTED(39),
    FIRST_PATCH_DRAW(40), CENTER_DRAW(41), WARM_READY(42), WARM_IN_PROGRESS(43),
    PREFETCH_END(44), NINETY_DRAW(45),
}
enum class DetailTimingTerminal { OPEN_READY, PREFETCH_READY, DRAW_CALLBACK, DRAW_NOT_OBSERVED, CANCELLED, FAILED, STALE, RETIRED }
enum class DetailActualBackend { CPU, WGPU }
enum class DetailActualQuality { EXACT_SAME_WORKING_GRID, APPROXIMATE_SAME_WORKING_GRID }
enum class DetailSourceRoute { EXISTING_LINEAR, DECODE_ORIGINAL }
enum class DetailBackendReason(val id:String) {
    DISABLED("disabled_by_user"), NOT_BUILT("gpu_not_built"), ADMISSION_CPU("gpu_admission_cpu_attempt"), SHARED_METERING("shared_preview_metering_required"), MEMORY("gpu_detail_memory_budget"), UNAVAILABLE("gpu_unavailable"), PITCH("gpu_full_grid_pitch_required"), FIELD_BUDGET("gpu_global_field_budget"), HALO_BINDING("gpu_detail_halo_or_binding_budget"), FIELD_EXECUTION("gpu_global_field_execution_failed"), FIELD_CAPACITY("gpu_global_field_capacity_exceeded"), CHAIN_EXECUTION("gpu_detail_chain_execution_failed"), SETUP_PANICKED("gpu_setup_panicked"), NO_SUBMITS("gpu_no_confirmed_scientific_submits"), RESIDENT("approximate_resident_detail"), UNKNOWN("unknown");
    companion object { fun fromId(value:String)=entries.firstOrNull{it.id==value} ?: UNKNOWN }
}
enum class DetailRetirementReason { SOURCE_CHANGED, SCIENCE_CHANGED, ELIGIBILITY_CHANGED, BACKGROUND, ZOOM_OUT, MOTION, COMPARING, EXTERNAL_INVALIDATION, RESOURCE_PRESSURE, PROVIDER_ERROR, CLOSED,
    WORKER_BUSY, INTERACTION, PICKER, TIMEOUT, VIEWPORT_CHANGED, EXPORT, REPLACED }
/** Fixed native fields only; counts are per successful operation, times are milliseconds. */
enum class DetailNativeMetric(val id:String,val count:Boolean=false,val stage:Int?=null) {
    WORKER_QUEUE_MS("workerQueueMs"), ADMIT_MS("admitMs"), OUTPUT_MS("outputMs"),
    VALIDATION_MS("validationMs"), MAIN_HANDOFF_MS("mainHandoffMs"), PREFETCH_USED("prefetchUsed",true),
    BUSY_RETRIES("busyRetries",true), EXPORT_WAIT_MS("exportWaitMs"),
    WORKER_BUSY_MS("workerBusyMs"), REQUEST_EDGE("requestEdge",true),
    FILM_LOG_BLOCKS("filmLogBlocks",true), FILM_LOG_PIXELS("filmLogPixels",true),
    FILM_LOG_HIT_PIXELS("filmLogHitPixels",true), SCATTER_PIXELS("scatterPixels",true),
    BOX_HIT_PIXELS("boxHitPixels",true), BOX_EVICTIONS("boxEvictions",true),
    FILM_LOG_EVICTIONS("filmLogEvictions",true), CONTINUATION_HIT_PIXELS("continuationHitPixels",true),
    BOX_CACHE_BYTES("boxCacheBytes",true), FILM_LOG_CACHE_BYTES("filmLogCacheBytes",true),
    BOX_PIXELS("boxPixels",true), REUSED_ROWS("reusedRows",true), MAXIMUM_HITS("maximumHits",true),
    CAMERA_FIELD_HITS("cameraFieldHits",true), CAMERA_FRONT_HITS("cameraFrontHits",true),
    SPECTRAL_HITS("spectralHits",true), CALIBRATION_HITS("calibrationHits",true),
    LINEAR_TILES_RESTORED("linearTilesRestored",true), LONGEST_WAIT_MS("longestWaitMs"),
    // Joined GPU batches contribute to their completion stage only.
    FRONT_BATCHES("stageCounts",true,0), HALATION_BATCHES("stageCounts",true,1),
    DENSITY_BATCHES("stageCounts",true,2), DIR_BATCHES("stageCounts",true,3),
    GRAIN_BATCHES("stageCounts",true,4), PRINT_BATCHES("stageCounts",true,5),
    SCAN_BATCHES("stageCounts",true,6), OUTPUT_BATCHES("stageCounts",true,7),
    FRONT_WAIT_MS("stageWaitMs",false,0), HALATION_WAIT_MS("stageWaitMs",false,1),
    DENSITY_WAIT_MS("stageWaitMs",false,2), DIR_WAIT_MS("stageWaitMs",false,3),
    GRAIN_WAIT_MS("stageWaitMs",false,4), PRINT_WAIT_MS("stageWaitMs",false,5),
    SCAN_WAIT_MS("stageWaitMs",false,6), OUTPUT_WAIT_MS("stageWaitMs",false,7),
    TILE_CACHE_HITS("tileCacheHits",true), TILE_CACHE_MISSES("tileCacheMisses",true), GPU_SUBMIT_DELTA("gpuSubmitDelta",true),
    SOURCE_READ_MS("sourceReadMs"), CHAIN_MS("chainMs"), RESULT_COPY_MS("resultCopyMs"),
    PROFILE_PREPARE_MS("profilePrepareMs"), PIPELINE_PREPARE_MS("pipelinePrepareMs"), GLOBAL_FIELDS_MS("globalFieldsMs"), PROOF_TILE_MS("proofTileMs");
    internal val diskKey get()=when {
        stage==null -> "dn"+name
        count -> "dnB"+stage
        else -> "dnW"+stage
    }
    fun accepts(value:Double)=value.isFinite() && value>=0 && value<=(if(count)1_800_000_000.0 else 604_800_000.0) && (!count || value==kotlin.math.floor(value))
}
enum class DetailDiagnosticFailure { CANCELLED, WORKER_BUSY, MEMORY_ADMISSION, MEMORY_BUDGET, MEMORY_PRESSURE, STORAGE, SOURCE_IO, INVALID_RESULT, UNSUPPORTED, UNAVAILABLE, GPU_UNCERTAIN, GPU_FAILED, ALLOCATION, OTHER }
/** Coarse, process-local admission estimates only. No source or device identifiers. */
data class DetailMemorySample(val capacityMiB:Int,val reservedMiB:Int,val budgetMiB:Int,
    val availableMiB:Int?=null,val thresholdMiB:Int?=null,val workers:Int?=null,val lowMemory:Boolean?=null) {
    internal fun valid()=capacityMiB in 0..131072 && reservedMiB in 0..131072 && budgetMiB in 0..1024
}
/** DIRECT can still hit the retained optical fields. Use CAMERA_FIELD_HITS to distinguish that case. */
enum class DetailEntry { DIRECT, WARM_IN_PROGRESS, WARM_READY }
data class DetailVisibleRequest(val entry:DetailEntry,val waitMs:Long,val upWaitMs:Long?=null)
/** Only grid-cell distances and a coverage fraction, never image positions. */
data class DetailPlacementSample(val predictedGapCells:Int,val proofGapCells:Int,val coveragePermille:Int) {
    internal fun valid()=predictedGapCells in 0..65535 && proofGapCells in 0..65535 && coveragePermille in 0..1000
}
data class DetailTimingSnapshot(
    val attempt:Long,val context:Long,val kind:DetailAttemptKind,val offsets:Map<DetailTimingPoint,Long>,val terminal:DetailTimingTerminal,
    val backend:DetailActualBackend?=null,val quality:DetailActualQuality?=null,val reason:DetailBackendReason?=null,
    val requestedGpu:Boolean?=null,val cpuFallback:Boolean?=null,val confirmedSubmits:Long?=null,
    val sourceRoute:DetailSourceRoute?=null,val width:Int?=null,val height:Int?=null,val failure:DetailDiagnosticFailure?=null,val suppressed:Long=0,
    val sourceCacheHit:Boolean?=null,val retirementReason:DetailRetirementReason?=null,val nativeMetrics:Map<DetailNativeMetric,Double> = emptyMap(),
    val viewportCells:Int?=null,val reusedCells:Int?=null,val memory:DetailMemorySample?=null,val visibleRequest:DetailVisibleRequest?=null,
    val viewportRevision:Long?=null,val panUpWaitMs:Long?=null,val placement:DetailPlacementSample?=null,
) {
    // Public diagnostic JSON always has descriptive keys. Only the local
    // 4 KiB journal uses the compact form for a long timing record.
    fun fields():Map<String,Any> = buildMap {
        if(attempt>0)put("detailAttempt",attempt);if(context>0)put("detailContext",context)
        put("detailKind",kind.name);put("detailTerminal",terminal.name)
        offsets.forEach{(k,v)->if(v in 0..604_800_000L)put("detailTiming"+k.name,v)}
        backend?.let{put("detailActualBackend",it.name)};quality?.let{put("detailActualQuality",it.name)};reason?.let{put("detailBackendReason",it.id)}
        requestedGpu?.let{put("detailRequestedGpu",it)};cpuFallback?.let{put("detailCpuFallback",it)}
        confirmedSubmits?.takeIf{it in 0..1_800_000_000L}?.let{put("detailConfirmedSubmits",it)}
        sourceRoute?.let{put("detailSourceRoute",it.name)}
        if(width!=null && height!=null && PhotoLimits.validSource(width,height)) {
            put("detailGridWidth",width)
            put("detailGridHeight",height)
        }
        sourceCacheHit?.let{put("detailSourceCacheHit",it)};retirementReason?.let{put("detailRetirementReason",it.name)}
        if(kind==DetailAttemptKind.VIEWPORT && viewportCells!=null && viewportCells in 1..128 &&
            reusedCells!=null && reusedCells in 0..viewportCells) {
            put("detailViewportCells",viewportCells)
            put("detailReusedCells",reusedCells)
            // Keep all existing viewport offsets relative to the first patch request.
            // A stale/partial view must never contribute a complete draw sample.
            viewportRevision?.takeIf{it>0}?.let{put("detailViewportRevision",it)}
            placement?.takeIf{it.valid()}?.let{
                put("detailPredictionGapCells",it.predictedGapCells)
                put("detailProofGapCells",it.proofGapCells)
                put("detailPredictionCoveragePermille",it.coveragePermille)
            }
            fun totals(prefix:String,wait:Long) {
                fun total(point:DetailTimingPoint,key:String) {
                    offsets[point]?.takeIf{it in 0..604_800_000L-wait}?.let{put(prefix+key,wait+it)}
                }
                total(DetailTimingPoint.CENTER_DRAW,"ToCenterMs")
                total(DetailTimingPoint.NINETY_DRAW,"ToNinetyMs")
                if(terminal==DetailTimingTerminal.DRAW_CALLBACK)
                    total(DetailTimingPoint.FIRST_DRAW,"ToCompleteMs")
            }
            val request=visibleRequest?.takeIf{it.waitMs in 0..604_800_000L}
            if(request!=null) {
                put("detailEntry",request.entry.name)
                put("detailRequestWaitMs",request.waitMs)
                totals("detailRequest",request.waitMs)
            }
            val up=if(visibleRequest!=null)request?.upWaitMs else panUpWaitMs
            up?.takeIf{it in 0..604_800_000L}?.let{
                if(request==null)put("detailPan",true)
                put("detailUpWaitMs",it)
                totals("detailUp",it)
            }
        }
        if(kind==DetailAttemptKind.OPEN || kind==DetailAttemptKind.PREWARM || kind==DetailAttemptKind.WHOLE_FRAME)memory?.takeIf{it.valid()}?.let{
            put("detailCapacityMiB",it.capacityMiB)
            put("detailReservedMiB",it.reservedMiB)
            put("detailBudgetMiB",it.budgetMiB)
            it.availableMiB?.takeIf{v->v in 0..131072}?.let{v->put("detailAvailableMiB",v)}
            it.thresholdMiB?.takeIf{v->v in 0..131072}?.let{v->put("detailThresholdMiB",v)}
            it.workers?.takeIf{v->v in 0..2}?.let{v->put("detailActiveWorkers",v)}
            it.lowMemory?.let{v->put("detailLowMemory",v)}
        }
        nativeMetrics.forEach{(k,v)->if(k.accepts(v))put("detailNative"+k.name,if(k.count)v.toLong() else v)}
        failure?.let{put("detailFailure",it.name)};if(suppressed in 1..1_000_000)put("detailSuppressed",suppressed)
    }
    companion object {
        fun parse(f:Map<String,String>):DetailTimingSnapshot? {
            val kind=DetailAttemptKind.entries.firstOrNull{it.name==f["detailKind"]} ?: return null
            val terminal=DetailTimingTerminal.entries.firstOrNull{it.name==f["detailTerminal"]} ?: return null
            val attempt=f["detailAttempt"]?.toLongOrNull()?.takeIf{it>0} ?: return null
            val context=f["detailContext"]?.toLongOrNull()?.takeIf{it>0} ?: return null
            val w=f["detailGridWidth"]?.toIntOrNull()
            val h=f["detailGridHeight"]?.toIntOrNull()
            val valid=w!=null && h!=null && PhotoLimits.validSource(w,h)
            val cells=f["detailViewportCells"]?.toIntOrNull()?.takeIf{kind==DetailAttemptKind.VIEWPORT && it in 1..128}
            val reused=f["detailReusedCells"]?.toIntOrNull()?.takeIf{cells!=null && it in 0..cells}
            val entry=DetailEntry.entries.firstOrNull{it.name==f["detailEntry"]}
            val wait=f["detailRequestWaitMs"]?.toLongOrNull()?.takeIf{it in 0..604_800_000L}
            val up=f["detailUpWaitMs"]?.toLongOrNull()?.takeIf{it in 0..604_800_000L}
            val visible=if(entry!=null && wait!=null && reused!=null)DetailVisibleRequest(entry,wait,up) else null
            val revision=f["detailViewportRevision"]?.toLongOrNull()?.takeIf{reused!=null && it>0}
            val pan=up?.takeIf{reused!=null && f["detailPan"]=="true" && !f.containsKey("detailEntry") && !f.containsKey("detailRequestWaitMs")}
            val placement=if(reused!=null)DetailPlacementSample(
                f["detailPredictionGapCells"]?.toIntOrNull() ?: -1,
                f["detailProofGapCells"]?.toIntOrNull() ?: -1,
                f["detailPredictionCoveragePermille"]?.toIntOrNull() ?: -1
            ).takeIf{it.valid()} else null
            val memory=if(kind==DetailAttemptKind.OPEN || kind==DetailAttemptKind.PREWARM || kind==DetailAttemptKind.WHOLE_FRAME)
                DetailMemorySample(f["detailCapacityMiB"]?.toIntOrNull() ?: -1,f["detailReservedMiB"]?.toIntOrNull() ?: -1,
                    f["detailBudgetMiB"]?.toIntOrNull() ?: -1,
                    f["detailAvailableMiB"]?.toIntOrNull()?.takeIf{it in 0..131072},
                    f["detailThresholdMiB"]?.toIntOrNull()?.takeIf{it in 0..131072},
                    f["detailActiveWorkers"]?.toIntOrNull()?.takeIf{it in 0..2},
                    f["detailLowMemory"]?.toBooleanStrictOrNull()).takeIf{it.valid()} else null
            return DetailTimingSnapshot(attempt,context,kind,DetailTimingPoint.entries.mapNotNull{k->(f["detailTiming"+k.name] ?: f["dt"+k.name] ?: f["dt"+k.diskId])?.toLongOrNull()?.takeIf{it in 0..604_800_000L}?.let{k to it}}.toMap(),terminal,
                DetailActualBackend.entries.firstOrNull{it.name==f["detailActualBackend"]},DetailActualQuality.entries.firstOrNull{it.name==f["detailActualQuality"]},f["detailBackendReason"]?.let(DetailBackendReason::fromId),
                f["detailRequestedGpu"]?.toBooleanStrictOrNull(),f["detailCpuFallback"]?.toBooleanStrictOrNull(),f["detailConfirmedSubmits"]?.toLongOrNull()?.takeIf{it in 0..1_800_000_000L},
                DetailSourceRoute.entries.firstOrNull{it.name==f["detailSourceRoute"]},w.takeIf{valid},h.takeIf{valid},
                DetailDiagnosticFailure.entries.firstOrNull{it.name==f["detailFailure"]},f["detailSuppressed"]?.toLongOrNull()?.takeIf{it in 0..1_000_000} ?: 0,
                f["detailSourceCacheHit"]?.toBooleanStrictOrNull(),DetailRetirementReason.entries.firstOrNull{it.name==f["detailRetirementReason"]},
                DetailNativeMetric.entries.mapNotNull{k->(f["detailNative"+k.name] ?: f["dn"+k.name] ?: f[k.diskKey])?.toDoubleOrNull()?.takeIf(k::accepts)?.let{k to it}}.toMap(),cells.takeIf{reused!=null},reused,memory,visible,revision,pan,placement)
        }
    }
}
/** One small accumulator per build/output, no per-pixel work. All IO is bounded and asynchronous.
 * FIRST_DRAW means this View called Canvas.drawBitmap, not GPU fence, compositor or panel presentation.
 * confirmedSubmits is the native context's cumulative confirmed scientific count, not new submits per ROI.
 */
class DetailTiming(
    val kind:DetailAttemptKind,val contextToken:Long?=null,
    private val now:()->Long={SystemClock.elapsedRealtime()},private val started:Long=now(),
    private val record:(DetailTimingSnapshot)->Unit=DetailDiagnostics::record,
):AbstractCoroutineContextElement(Key) {
    internal val requestedAt get()=started
    val attempt=tokens.incrementAndGet()
    val context= contextToken ?: attempt
    private val points=java.util.EnumMap<DetailTimingPoint,Long>(DetailTimingPoint::class.java)
    private var finished=false
    private var drawDeadlineReported=false
    private var backend:DetailActualBackend?=null;private var quality:DetailActualQuality?=null;private var reason:DetailBackendReason?=null
    private var requested:Boolean?=null;private var fallback:Boolean?=null;private var submits:Long?=null
    private var sourceRoute:DetailSourceRoute?=null;private var width:Int?=null;private var height:Int?=null
    private var sourceCacheHit:Boolean?=null;private var retirementReason:DetailRetirementReason?=null
    private var nativeMetrics:Map<DetailNativeMetric,Double> = emptyMap()
    init { mark(DetailTimingPoint.REQUESTED) }
    @Synchronized fun mark(point:DetailTimingPoint){if(!finished)points.putIfAbsent(point,(now()-started).coerceAtLeast(0))}
    @Synchronized internal fun frameSize(w:Int,h:Int) {
        if(!finished && kind==DetailAttemptKind.WHOLE_FRAME && PhotoLimits.validSource(w,h)) {
            width=w
            height=h
        }
    }
    @Synchronized fun source(linear:Boolean,w:Int?=null,h:Int?=null){if(!finished){sourceRoute=if(linear)DetailSourceRoute.EXISTING_LINEAR else DetailSourceRoute.DECODE_ORIGINAL;width=w;height=h}}
    private var memorySample:DetailMemorySample?=null
    @Synchronized fun admission(sample:DetailMemorySample){if(!finished)memorySample=sample}
    @Synchronized fun sourceCache(hit:Boolean){if(!finished)sourceCacheHit=hit}
    @Synchronized fun retiring(reason:DetailRetirementReason){if(!finished)retirementReason=reason}
    /** Call only AFTER DetailBackendContract validation. Unknown reasons become one fixed enum. */
    @Synchronized fun validatedBackend(result:JSONObject){if(!finished)runCatching{
        val b=result.getJSONObject("backend")
        backend=when(b.getString("actualBackend")){"cpu"->DetailActualBackend.CPU;"wgpu"->DetailActualBackend.WGPU;else->null}
        quality=when(result.getString("quality")){"ExactSameWorkingGrid"->DetailActualQuality.EXACT_SAME_WORKING_GRID;"ApproximateSameWorkingGrid"->DetailActualQuality.APPROXIMATE_SAME_WORKING_GRID;else->null}
        requested=b.getBoolean("requestedGpu");fallback=b.getBoolean("cpuFallback");reason=DetailBackendReason.fromId(b.getString("reason"))
        val count=b.opt("gpuBatches");submits=if(count is Int || count is Long)(count as Number).toLong().takeIf{it in 0..1_800_000_000L}else null
        val identity=result.getJSONObject("identity")
        val w=identity.optInt("width")
        val h=identity.optInt("height")
        if(PhotoLimits.validSource(w,h)){width=w;height=h}
        val performance=result.optJSONObject("detailPerformance")
        nativeMetrics=DetailNativeMetric.entries.mapNotNull { metric ->
            if(metric==DetailNativeMetric.EXPORT_WAIT_MS || metric==DetailNativeMetric.BUSY_RETRIES ||
                metric==DetailNativeMetric.WORKER_BUSY_MS || metric==DetailNativeMetric.REQUEST_EDGE)
                return@mapNotNull nativeMetrics[metric]?.let{metric to it}
            val raw=if(metric.stage==null)performance?.opt(metric.id)
                else performance?.optJSONArray(metric.id)?.takeIf{it.length()==8}?.opt(metric.stage)
            (raw as? Number)?.toDouble()?.takeIf(metric::accepts)?.let{metric to it}
        }.toMap()
    }}
    // One aggregate per stationary view. A patch still supplies first-draw evidence to the
    // session, but must not create a disk record or a timeout coroutine per native cell.
    private var patchOnly=false
    internal fun collectAsPatch(){patchOnly=true}
    private var viewportCells:Int?=null
    private var reusedCells:Int?=null
    internal fun prefetch()=DetailTiming(DetailAttemptKind.PREFETCH,context,now,started,record)
    private var visibleRequest:DetailVisibleRequest?=null
    private var viewportRevision:Long?=null
    private var panUpWaitMs:Long?=null
    private var placement:DetailPlacementSample?=null
    @Synchronized private fun visibleAt(token:Long,at:Long,up:Long?):DetailVisibleRequest? {
        if(finished || kind!=DetailAttemptKind.FIRST_PRESENTATION || token!=context || at<started)return null
        val entry=when {
            DetailTimingPoint.WARM_READY in points -> DetailEntry.WARM_READY
            DetailTimingPoint.WARM_IN_PROGRESS in points -> DetailEntry.WARM_IN_PROGRESS
            else -> DetailEntry.DIRECT
        }
        return DetailVisibleRequest(entry,at-started,up?.takeIf{it in 0..at}?.let{at-it})
    }
    internal fun viewport(cells:Int,reused:Int,first:DetailTiming?=null,up:Long?=null,
                          revision:Long?=null,placement:DetailPlacementSample?=null)=
        DetailTiming(DetailAttemptKind.VIEWPORT,context,now,started,record).also{
            it.viewportCells=cells
            it.reusedCells=reused
            it.visibleRequest=first?.visibleAt(context,started,up)
            it.viewportRevision=revision
            it.placement=placement
            if(first==null && revision!=null)it.panUpWaitMs=up?.takeIf{time->time in 0..started}?.let{time->started-time}
        }
    @Synchronized internal fun increment(metric:DetailNativeMetric,amount:Int=1) {
        if(!finished && amount>0)nativeMetrics=nativeMetrics+(metric to ((nativeMetrics[metric] ?: 0.0)+amount))
    }
    internal fun includePatch(output:DetailTiming?) {
        val observed=output?.outputObservation() ?: return
        synchronized(this) {
            if(finished || (kind!=DetailAttemptKind.VIEWPORT && kind!=DetailAttemptKind.PREFETCH) || observed.context!=context)return
            backend=observed.backend
            quality=observed.quality
            reason=observed.reason
            requested=observed.requested
            fallback=observed.fallback
            submits=observed.submits
            width=observed.width
            height=observed.height
            val sum=nativeMetrics.toMutableMap()
            for((metric,value) in observed.metrics)sum[metric]=if(metric==DetailNativeMetric.LONGEST_WAIT_MS ||
                metric==DetailNativeMetric.BOX_CACHE_BYTES || metric==DetailNativeMetric.FILM_LOG_CACHE_BYTES)
                maxOf(sum[metric] ?: 0.0,value) else (sum[metric] ?: 0.0)+value
            fun delta(metric:DetailNativeMetric,from:DetailTimingPoint,to:DetailTimingPoint) {
                val start=observed.points[from] ?: return
                val end=observed.points[to] ?: return
                if(end>=start)sum[metric]=(sum[metric] ?: 0.0)+(end-start)
            }
            delta(DetailNativeMetric.WORKER_QUEUE_MS,DetailTimingPoint.RENDER_QUEUED,DetailTimingPoint.WORKER_STARTED)
            delta(DetailNativeMetric.ADMIT_MS,DetailTimingPoint.RESERVATION_REQUESTED,DetailTimingPoint.RESERVATION_ACQUIRED)
            delta(DetailNativeMetric.VALIDATION_MS,DetailTimingPoint.VALIDATION_START,DetailTimingPoint.VALIDATION_END)
            delta(DetailNativeMetric.OUTPUT_MS,DetailTimingPoint.CONVERSION_START,DetailTimingPoint.CONVERSION_END)
            delta(DetailNativeMetric.MAIN_HANDOFF_MS,DetailTimingPoint.RETURNED,DetailTimingPoint.ADOPTED)
            nativeMetrics=sum
        }
    }
    @Synchronized fun presentation():DetailTiming=DetailTiming(DetailAttemptKind.FIRST_PRESENTATION,context,now,started,record).also{
        it.points.putAll(points);it.backend=backend;it.quality=quality;it.reason=reason;it.requested=requested;it.fallback=fallback;it.submits=submits;it.sourceRoute=sourceRoute;it.width=width;it.height=height;it.sourceCacheHit=sourceCacheHit;it.nativeMetrics=nativeMetrics
    }
    private data class OutputObservation(val context:Long,val started:Long,val points:Map<DetailTimingPoint,Long>,val backend:DetailActualBackend?,val quality:DetailActualQuality?,val reason:DetailBackendReason?,val requested:Boolean?,val fallback:Boolean?,val submits:Long?,val width:Int?,val height:Int?,val metrics:Map<DetailNativeMetric,Double>)
    @Synchronized private fun outputObservation()=OutputObservation(context,started,points.toMap(),backend,quality,reason,requested,fallback,submits,width,height,nativeMetrics)
    /** The first actually drawn output, not the old OPEN_READY cumulative snapshot.
     * Snapshot the other accumulator before locking this one, avoiding lock-order cycles. */
    fun drawnOutput(output:DetailTiming?) {
        if(output==null || output.kind !in setOf(DetailAttemptKind.REGION,DetailAttemptKind.TILE))return
        val observed=output.outputObservation()
        synchronized(this) {
            if(finished || kind!=DetailAttemptKind.FIRST_PRESENTATION || observed.context!=context)return
            if(observed.backend!=null){backend=observed.backend;quality=observed.quality;reason=observed.reason;requested=observed.requested;fallback=observed.fallback;submits=observed.submits}
            width=observed.width ?: width
            height=observed.height ?: height
            // A warm re-entry can draw an earlier visible or speculative tile.
            // Preserve its identity but never charge its JNI work a second time.
            // Attempt order disambiguates equal millisecond timestamps.
            if(output.attempt<attempt)return
            nativeMetrics=nativeMetrics+observed.metrics
            for((from,to) in listOf(DetailTimingPoint.RENDER_QUEUED to DetailTimingPoint.FIRST_REGION_QUEUED,DetailTimingPoint.JNI_ENTER to DetailTimingPoint.FIRST_REGION_JNI_ENTER,DetailTimingPoint.JNI_EXIT to DetailTimingPoint.FIRST_REGION_JNI_EXIT,DetailTimingPoint.ADOPTED to DetailTimingPoint.FIRST_REGION_ADOPTED)) {
                observed.points[from]?.let{points.putIfAbsent(to,(observed.started-started+it).coerceAtLeast(0))}
            }
        }
    }
    @Synchronized fun finish(terminal:DetailTimingTerminal,failure:DetailDiagnosticFailure?=null){
        if(finished)return
        // A slow main thread is evidence, not a reason to erase the later adoption/draw.
        // At most one deadline record plus one final record for this local attempt.
        if(terminal==DetailTimingTerminal.DRAW_NOT_OBSERVED){
            if(drawDeadlineReported)return;drawDeadlineReported=true
        }else finished=true
        if(patchOnly)return
        record(DetailTimingSnapshot(attempt,context,kind,points.toMap(),terminal,backend,quality,reason,requested,fallback,submits,sourceRoute,width,height,failure,sourceCacheHit=sourceCacheHit,retirementReason=retirementReason,nativeMetrics=nativeMetrics,viewportCells=viewportCells,reusedCells=reusedCells,memory=memorySample,visibleRequest=visibleRequest,viewportRevision=viewportRevision,panUpWaitMs=panUpWaitMs,placement=placement))
    }
    fun monitor(job:Job){job.invokeOnCompletion{cause->if(cause!=null)failed(cause)}}
    fun failed(error:Throwable){
        val failure=detailDiagnosticFailure(error)
        if(failure==DetailDiagnosticFailure.WORKER_BUSY)retiring(DetailRetirementReason.WORKER_BUSY)
        finish(if(error is CancellationException)DetailTimingTerminal.CANCELLED else DetailTimingTerminal.FAILED,failure)
    }
    fun returned(){mark(DetailTimingPoint.RETURNED);if(patchOnly)return;scope.launch{delay(1000);finish(DetailTimingTerminal.DRAW_NOT_OBSERVED)}}
    @Synchronized fun drawn(){mark(DetailTimingPoint.FIRST_DRAW);finish(DetailTimingTerminal.DRAW_CALLBACK)}
    companion object Key:CoroutineContext.Key<DetailTiming> {
        private val tokens=AtomicLong();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    }
}
internal fun detailDiagnosticFailure(error:Throwable):DetailDiagnosticFailure=when(error){
    is CancellationException->DetailDiagnosticFailure.CANCELLED
    is dev.filmroom.engine.NativeWorkUnavailable->DetailDiagnosticFailure.MEMORY_ADMISSION
    is OutOfMemoryError->DetailDiagnosticFailure.ALLOCATION
    is LinkageError->DetailDiagnosticFailure.UNAVAILABLE
    is dev.filmroom.engine.EngineException->when(error.failure){
        dev.filmroom.engine.EngineFailure.CANCELLED->DetailDiagnosticFailure.CANCELLED
        dev.filmroom.engine.EngineFailure.BUDGET->DetailDiagnosticFailure.MEMORY_BUDGET
        dev.filmroom.engine.EngineFailure.STORAGE->DetailDiagnosticFailure.STORAGE
        dev.filmroom.engine.EngineFailure.GPU_COMPLETION_UNCERTAIN->DetailDiagnosticFailure.GPU_UNCERTAIN
        dev.filmroom.engine.EngineFailure.UNAVAILABLE->DetailDiagnosticFailure.UNAVAILABLE
        dev.filmroom.engine.EngineFailure.IMAGE_SIZE,
        dev.filmroom.engine.EngineFailure.PROFILE,
        dev.filmroom.engine.EngineFailure.PARAMETERS->DetailDiagnosticFailure.UNSUPPORTED
        dev.filmroom.engine.EngineFailure.INTERNAL->DetailDiagnosticFailure.GPU_FAILED
        else->DetailDiagnosticFailure.OTHER
    }
    is java.io.IOException->DetailDiagnosticFailure.SOURCE_IO
    is dev.filmroom.engine.DetailUnavailable->when(error.code){
        "BUDGET_EXCEEDED","WORKING_MEMORY_BUDGET"->DetailDiagnosticFailure.MEMORY_BUDGET
        "WORKER_BUSY"->DetailDiagnosticFailure.WORKER_BUSY
        "RESOURCE_PRESSURE"->DetailDiagnosticFailure.MEMORY_PRESSURE
        "STORAGE_BUDGET"->DetailDiagnosticFailure.STORAGE
        "INVALID_RESULT"->DetailDiagnosticFailure.INVALID_RESULT
        "UNSUPPORTED"->DetailDiagnosticFailure.UNSUPPORTED
        "UNAVAILABLE","DATA_NOT_READY"->DetailDiagnosticFailure.UNAVAILABLE
        "GPU_COMPLETION_UNCERTAIN"->DetailDiagnosticFailure.GPU_UNCERTAIN
        "GPU_EXECUTION_FAILED"->DetailDiagnosticFailure.GPU_FAILED
        else->DetailDiagnosticFailure.OTHER
    }
    else->DetailDiagnosticFailure.OTHER
}
/** At most 8 records/sec, queue 16. No caller waits for disk or per-gesture telemetry. */
internal object DetailDiagnostics {
    private val rate=PreviewDiagnosticRateGate();private val dropped=AtomicLong()
    // Freeze a small, public subset once per owner. All derived tasks use the
    // same recorder, including a late draw or retirement after a recipe change.
    // No editor state, photo, user preset or path is retained by this queue.
    internal fun recipe(parameters:EditorState)=SafeInfo(
        film=FilmProfile.fromId(parameters.filmStock),
        paper=PaperProfile.fromId(parameters.paperStock),
        outputRoute=OutputRoute.fromId(parameters.outputRoute),
        diffusionFilter=DiffusionProfile.fromId(parameters.diffusionFilter),
        diffusionStrength=parameters.diffusionStrength.toDouble(),
        diffusionSize=parameters.diffusionSize.toDouble(),
        filmFormatMm=parameters.filmFormatMm.toDouble(),
    )
    internal fun forRecipe(parameters:EditorState?):(DetailTimingSnapshot)->Unit {
        val frozen=parameters?.let(::recipe)
        return { enqueue(it,frozen) }
    }
    private val queue=Channel<Pair<DetailTimingSnapshot,SafeInfo?>>(16)
    init{CoroutineScope(SupervisorJob()+Dispatchers.IO).launch{for((record,recipe) in queue)runCatching{
        val suppressed=rate.accept(SystemClock.elapsedRealtime()) ?: return@runCatching
        val info=(recipe ?: SafeInfo()).copy(detailTiming=record.copy(suppressed=(suppressed+dropped.getAndSet(0)).coerceAtMost(1_000_000)))
        val id=Diagnostics.begin(Operation.PREVIEW_PRESENTATION,info)
        Diagnostics.end(id,when(record.terminal){DetailTimingTerminal.FAILED->Outcome.FAILED;DetailTimingTerminal.CANCELLED,DetailTimingTerminal.RETIRED,DetailTimingTerminal.STALE->Outcome.CANCELLED;else->Outcome.SUCCESS})
    }}}
    fun record(record:DetailTimingSnapshot)=enqueue(record,null)
    private fun enqueue(record:DetailTimingSnapshot,recipe:SafeInfo?) {
        // The experiment listens before disk throttling or queue rejection.
        dev.filmroom.roi.PreviewViewportEvents.publish(record)
        if(!queue.trySend(record to recipe).isSuccess)dropped.updateAndGet{(it+1).coerceAtMost(1_000_000)}
    }
}
