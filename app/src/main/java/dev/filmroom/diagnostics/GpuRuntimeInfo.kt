package dev.filmroom.diagnostics

import dev.filmroom.engine.PreviewStageCacheOwner
import org.json.JSONObject

/** Export totals include requests that could not be keyed. A hit rate
 * calculated from cacheable calls alone would hide omitted bindings. */
class GpuBindGroups private constructor(val requests:Long,val uncacheable:Long,val hits:Long) {
    internal fun fields():Map<String,Any> = buildMap {
        put("gpuBindRequests",requests)
        put("gpuBindUncacheable",uncacheable)
        put("gpuBindHits",hits)
        put("gpuBindMisses",requests-uncacheable-hits)
        if(requests>0)put("gpuBindHitPct",kotlin.math.round(10000.0*hits/requests)/100.0)
    }
    companion object {
        private fun checked(requests:Long?,uncacheable:Long?,hits:Long?):GpuBindGroups? {
            if(requests==null || requests !in 0..1_800_000_000L ||
                uncacheable==null || uncacheable !in 0..requests ||
                hits==null || hits !in 0..(requests-uncacheable))return null
            return GpuBindGroups(requests,uncacheable,hits)
        }
        internal fun read(gpu:JSONObject):GpuBindGroups? {
            val array=gpu.optJSONArray("bindGroups") ?: return null
            if(array.length()!=3)return null
            fun count(i:Int)=when(val n=array.opt(i)){is Int->n.toLong();is Long->n;else->null}
            return checked(count(0),count(1),count(2))
        }
        internal fun parse(fields:Map<String,String>)=checked(
            fields["gpuBindRequests"]?.toLongOrNull(),fields["gpuBindUncacheable"]?.toLongOrNull(),
            fields["gpuBindHits"]?.toLongOrNull())
    }
}

/** Positional native contract. A short, extended or partly malformed array
 * cannot be interpreted as evidence of a join, upload reuse or stall. */
class GpuExportCounters private constructor(private val counts:LongArray,private val writes:String?) {
    internal fun fields()=buildMap<String,Any> {
        for(i in names.indices)put(names[i],counts[i])
        writes?.let{put(GpuWritePasses.KEY,it)}
    }
    companion object {
        private val names=listOf("gpuPrepassSubmits","gpuPrefixSubmits","gpuSuffixSubmits",
            "gpuCameraJoined","gpuCameraBudgetRejected","gpuCameraOtherRejected",
            "gpuUploadAllocated","gpuUploadReused","gpuDeferredTiles","gpuQueueStalls")
        private inline fun checked(writes:String?,read:(Int)->Long?):GpuExportCounters? {
            val counts=LongArray(names.size)
            for(index in names.indices) {
                counts[index]=read(index)?.takeIf{it in 0..1_800_000_000L} ?: return null
            }
            return GpuExportCounters(counts,writes)
        }
        internal fun read(gpu:JSONObject):GpuExportCounters? {
            val array=gpu.optJSONArray("exportCounters") ?: return null
            if(array.length()!=names.size)return null
            return checked(GpuWritePasses.read(gpu)) { index->when(val n=array.opt(index)){is Int->n.toLong();is Long->n;else->null} }
        }
        internal fun parse(fields:Map<String,String>)=checked(GpuWritePasses.parse(fields[GpuWritePasses.KEY])) { fields[names[it]]?.toLongOrNull() }
    }
}

/** Canonical diagnostics values only: never serialize native driver names or error text. */
enum class GpuBackend(val id:String) { CPU("cpu"), VULKAN_ADRENO_PARTIAL("vulkan-adreno-partial"), WGPU_CHAIN("wgpu") }
enum class GpuStage(val id:String) { DENSITY_CURVE_INTERP("density_curve_interp"), FULL_RESIDENT_CHAIN("full-resident-chain"), BANDED_CHAIN("banded-chain"), TILED_CHAIN("tiled-chain"), REFINED_LINEAR_CACHE("refined-linear-cache") }
enum class GpuReason(val id:String) {
    USER_DISABLED("user_disabled"), UNAVAILABLE("unavailable"), ACTIVE_PARTIAL("active_partial"),
    ELIGIBLE_UNUSED("eligible_unused"), PRIOR_FAILURE("prior_failure"), DEVICE_FAILURE("device_failure"),
    NO_ADAPTER("no_adapter"), UNSUPPORTED_ADAPTER("unsupported_adapter"), LIMITS_INSUFFICIENT("limits_insufficient"),
    VALIDATION_FAILED("validation_failed"), SELF_TEST_FAILED("self_test_failed"),
    NO_MEASURED_BENEFIT("no_measured_benefit"), CALIBRATION_BUDGET("calibration_budget"),
    NUMERIC_FAILURE("numeric_failure"), READBACK_FAILED("readback_failed"),
    CALLBACK_DISCONNECTED("callback_disconnected"), TIMEOUT_DEVICE("timeout_device"),
    BATCH_VALIDATION("batch_validation"), APPROXIMATE_RESIDENT_CHAIN("approximate_resident_chain"),
    APPROXIMATE_BANDED_CHAIN("approximate_banded_chain"), APPROXIMATE_TILED_CHAIN("approximate_tiled_chain"), GPU_MEMORY_BUDGET_FALLBACK("gpu_memory_budget_fallback"),
    GPU_BINDING_LIMIT_FALLBACK("gpu_binding_limit_fallback"), GPU_UNAVAILABLE_FALLBACK("gpu_unavailable_fallback"),
    GPU_EXECUTION_FALLBACK("gpu_execution_fallback"), CPU_CHECKPOINT_RESUME("cpu_checkpoint_resume"),
    PREVIEW_STAGE_CACHE_HIT("preview_stage_cache_hit"), REFINED_LINEAR_CACHE("refined_linear_cache"),
    GPU_CHECKPOINT_RESTORED("gpu_checkpoint_restored"), UNKNOWN("unknown");
}

enum class GpuWorkPhase(val id:String,private val nativePhase:NativePhase) {
    FRONT("front",NativePhase.FILM_EXPOSURE), CAMERA_OPTICS("camera_optics",NativePhase.CAMERA_DIFFUSION),
    HALATION("halation",NativePhase.FILM_HALATION), FILM_DENSITY("film_density",NativePhase.FILM_DENSITY),
    DIR("dir",NativePhase.DIR_DEVELOP), GRAIN("grain",NativePhase.GRAIN_SAMPLING),
    PRINT("print",NativePhase.PRINTING_SCANNING), SCAN("scan",NativePhase.PRINTING_SCANNING),
    GLARE("glare",NativePhase.SCAN_GLARE), OUTPUT("output",NativePhase.GPU_FULL_CHAIN);
    val label:String get()=nativePhase.chinese
    companion object {fun fromId(id:String?):GpuWorkPhase?=entries.firstOrNull{it.id==id}}
}

/** Fixed pipeline endpoints only, never arbitrary native text. */
enum class GpuTilePhase(val id:String) {
    FULL("full"), FILM_LOG("film_log"), FROM_FILM_LOG("from_film_log"),
    SCATTERED_RAW("scattered_raw"), POST_HALATION_RAW("post_halation_raw"),
    PHYSICAL_HALATION_H("physical_halation_h"), PHYSICAL_HALATION_V("physical_halation_v"),
    PHYSICAL_HALATION_HV("physical_halation_hv");
    companion object { fun fromId(id:String?)=entries.firstOrNull{it.id==id} }
}

/** Persist only allowlisted families and numeric models, never the driver string. */
enum class GpuFamily(val id: String, pattern: String) {
    ADRENO("adreno", """(?:Qualcomm\s+)?Adreno(?:\s*\(TM\))?\s+([1-9][0-9]{2,3})"""),
    MALI("mali", """(?:Arm\s+)?Mali[- ]?[GT]?([1-9][0-9]{1,3})(?:\s*(?:MP|MC)[0-9]{1,2})?"""),
    IMMORTALIS("immortalis", """(?:Arm\s+)?Immortalis[- ]G([1-9][0-9]{1,3})(?:\s*MC[0-9]{1,2})?"""),
    XCLIPSE("xclipse", """(?:Samsung\s+)?Xclipse\s+([1-9][0-9]{2,3})"""),
    POWERVR("powervr", """PowerVR\s+(?:(?:Rogue\s+)?[A-Z]{0,3}([1-9][0-9]{2,3})|(?:BXM|BXS|BXE)[- ][0-9]{1,2}-[0-9]{1,4})"""),
    MALEOON("maleoon", """Maleoon\s+([1-9][0-9]{2,3})""");

    private val namePattern = Regex(pattern, RegexOption.IGNORE_CASE)
    companion object {
        fun identify(name: String?): Pair<GpuFamily, Int?>? {
            if (name == null || name.length > 64) return null
            for (family in entries) {
                val match = family.namePattern.matchEntire(name) ?: continue
                // Compound PowerVR IDs are intentionally family-only. Never
                // substitute a core count (e.g. Mali MC10) for the model.
                return family to match.groupValues[1].toIntOrNull()
            }
            return null
        }
    }
}

object GpuRuntimeInfo {
    private const val MAX_COUNT=1_800_000_000L
    private val costPattern=Regex("No measured acceleration benefit; CPU fallback \\(CPU [0-9]{1,9}\\.[0-9]{3} ms, GPU [0-9]{1,9}\\.[0-9]{3} ms including transfers\\)")
    private fun strictBoolean(source:JSONObject,key:String)=source.opt(key) as? Boolean
    private fun strictCount(source:JSONObject,key:String):Long? {
        val value=when(val raw=source.opt(key)){is Int->raw.toLong();is Long->raw;else->return null}
        return value.takeIf{it in 0..MAX_COUNT}
    }
    private fun duration(source:JSONObject):Long? {
        val number=source.opt("elapsedMs") as? Number ?: return null
        val value=number.toDouble()
        return if(value.isFinite()&&value in 0.0..604_800_000.0)value.toLong()else null
    }
    private fun reason(raw:Any?):GpuReason? {
        val value=raw as? String ?: return null
        if(value.length>240)return GpuReason.UNKNOWN
        GpuReason.entries.firstOrNull{it.id==value}?.let{return it}
        return when(value){
            "Disabled by user"->GpuReason.USER_DISABLED
            "GPU unavailable on this build/device"->GpuReason.UNAVAILABLE
            "Runtime device, numeric self-check and measured cost gate passed; partial density acceleration"->GpuReason.ACTIVE_PARTIAL
            "Eligible GPU, but no accelerated batches used in this operation"->GpuReason.ELIGIBLE_UNUSED
            "GPU disabled after prior device or numerical failure; CPU fallback"->GpuReason.PRIOR_FAILURE
            "GPU disabled after device or numerical failure; CPU fallback", "GPU device error"->GpuReason.DEVICE_FAILURE
            "No Vulkan adapter"->GpuReason.NO_ADAPTER
            "Not a supported Qualcomm Adreno Vulkan adapter", "Not a Vulkan hardware adapter"->GpuReason.UNSUPPORTED_ADAPTER
            "Adreno compute limits insufficient"->GpuReason.LIMITS_INSUFFICIENT
            "Density compute validation failed"->GpuReason.VALIDATION_FAILED
            "Adreno density startup self-check failed"->GpuReason.SELF_TEST_FAILED
            "No measured acceleration benefit; CPU fallback (calibration time budget exceeded)"->GpuReason.CALIBRATION_BUDGET
            "GPU numerical check failed; CPU fallback"->GpuReason.NUMERIC_FAILURE
            "GPU readback failed"->GpuReason.READBACK_FAILED
            "GPU callback disconnected"->GpuReason.CALLBACK_DISCONNECTED
            "GPU initialization timed out; CPU fallback until process restart",
            "GPU submission timed out or failed; CPU fallback until process restart",
            "GPU batch timeout/device error"->GpuReason.TIMEOUT_DEVICE
            "GPU initializer failed; CPU fallback until process restart"->GpuReason.DEVICE_FAILURE
            "GPU worker unavailable; CPU fallback"->GpuReason.UNAVAILABLE
            "GPU batch limit/curve validation"->GpuReason.BATCH_VALIDATION
            else->if(costPattern.matches(value))GpuReason.NO_MEASURED_BENEFIT else GpuReason.UNKNOWN
        }
    }

    /** Sticky per-job route decision, available even if the job is later cancelled.
     * No invented batch count: an execution fallback may follow completed GPU work. */
    fun fallbackFromProgress(data:JSONObject,newerThanJobId:Long?=null):SafeInfo? {
        if(newerThanJobId!=null){
            val id=when(val raw=data.opt("jobId")){is Int->raw.toLong();is Long->raw;else->return null}
            if(id<=newerThanJobId)return null
        }
        val raw=data.opt("gpuFallbackReason") as? String ?: return null
        val allowed=setOf(GpuReason.GPU_MEMORY_BUDGET_FALLBACK,GpuReason.GPU_BINDING_LIMIT_FALLBACK,
            GpuReason.GPU_UNAVAILABLE_FALLBACK,GpuReason.GPU_EXECUTION_FALLBACK,GpuReason.UNSUPPORTED_ADAPTER,GpuReason.CPU_CHECKPOINT_RESUME,
            GpuReason.LIMITS_INSUFFICIENT,GpuReason.SELF_TEST_FAILED,GpuReason.TIMEOUT_DEVICE,GpuReason.DEVICE_FAILURE,GpuReason.NO_ADAPTER)
        val reason=allowed.firstOrNull{it.id==raw} ?: return null
        return SafeInfo(gpuRequested=true,gpuActive=false,gpuBackend=GpuBackend.CPU,gpuReason=reason)
    }

    fun workFromProgress(data:JSONObject,newerThanJobId:Long):SafeInfo? {
        val id=when(val raw=data.opt("jobId")){is Int->raw.toLong();is Long->raw;else->return null}
        if(id<=newerThanJobId)return null
        val work=dev.filmroom.engine.GpuWorkProgress.fromJson(data)?:return null
        return SafeInfo(gpuWorkPhase=work.phase,gpuFailedPhase=work.failedPhase,gpuTileIndex=work.tileIndex,
            gpuTileTotal=work.tileTotal,gpuBatchIndex=work.batchIndex,gpuCompletedSubmits=work.completedSubmits,
            gpuBatchElapsedMs=work.batchElapsedMs,gpuChainWaitMs=work.chainWaitMs,gpuFailedElapsedMs=work.failedElapsedMs,gpuFailureKind=work.failureKind,gpuSubmitMs=work.submitMs,gpuPollMs=work.pollMs,gpuMapWaitMs=work.mapWaitMs,
            gpuTilePhase=work.tilePhase, gpuTileCoreWidth=work.coreWidth, gpuTileCoreHeight=work.coreHeight, gpuTileExpandedWidth=work.expandedWidth, gpuTileExpandedHeight=work.expandedHeight, gpuHalo=work.halo, gpuExpandedRatio=work.expandedRatio, gpuPlanBytes=work.planBytes, gpuReservedBytes=work.reservedBytes,
            gpuMapTimeoutElapsedMs=work.mapTimeoutElapsedMs, gpuMapPollCount=work.mapPollCount, gpuMapMaxPollMs=work.mapMaxPollMs, gpuMapMaxSleepMs=work.mapMaxSleepMs, gpuMapCompletedMaps=work.mapCompletedMaps, gpuMapExpectedMaps=work.mapExpectedMaps, gpuHalationComponent=work.halationComponent, gpuHalationChannel=work.halationChannel, gpuHalationRadius=work.halationRadius, gpuHalationTileWidth=work.halationTileWidth, gpuHalationTileHeight=work.halationTileHeight)
    }

    /** Only the bounded 2048 staged plan may retain more than the ordinary
     * cache. A reservation is a ceiling, never evidence of retained bytes. */
    private fun retainedPreviewBytes(result:JSONObject,cache:JSONObject):Long? {
        val bytes=strictCount(cache,"retainedBytes") ?: return null
        val plan=result.optJSONObject("refinedPlan") ?: return bytes.takeIf{it<=PreviewStageCacheOwner.MAX_BYTES}
        val abi=strictCount(plan,"abi")
        val zoom=(abi==3L || abi==5L) && strictCount(result,"maxPixels")==2048L*2048
        val limit=if(zoom)PreviewStageCacheOwner.ZOOM_MAX_BYTES else PreviewStageCacheOwner.REFINED_MAX_BYTES
        if(!plan.has("cacheReserveBytes"))return bytes.takeIf{it<=PreviewStageCacheOwner.REFINED_MAX_BYTES}
        val reserve=strictCount(plan,"cacheReserveBytes") ?: return null
        return bytes.takeIf{reserve in it..limit}
    }
    fun withPreviewCache(result:JSONObject,info:SafeInfo):SafeInfo {
        val cache=result.optJSONObject("previewCache") ?: return info
        fun millis(key:String):Long?=(cache.opt(key) as? Number)?.toDouble()?.takeIf{it.isFinite() && it in 0.0..604_800_000.0}?.toLong()
        return info.copy(previewScienceCacheHit=cache.opt("hit") as? Boolean,
            previewFilmLogCacheHit=cache.opt("filmLogHit") as? Boolean,
            previewFilmLogRetained=cache.opt("filmLogRetained") as? Boolean,
            previewCorrectedDensityCacheHit=cache.opt("correctedDensityHit") as? Boolean,
            previewCorrectedDensityRetained=cache.opt("correctedDensityRetained") as? Boolean,
            previewFilmLogPrefixMs=millis("filmLogPrefixMs"),previewFilmLogSuffixMs=millis("filmLogSuffixMs"),
            previewScienceCacheBytes=retainedPreviewBytes(result,cache),
            previewNativePrepareMs=millis("prepareMs"),previewNativeScienceMs=millis("scienceMs"),previewNativeFinishMs=millis("finishMs"))
    }
    private fun prewarmInfo(result:JSONObject,info:SafeInfo):SafeInfo {
        val prepared=result.optJSONObject("preparedSpectral")
        val cache=prepared?.optJSONObject("cache")
        fun nanos(key:String):Long?=when(val raw=prepared?.opt(key)) {
            is Int->raw.toLong();is Long->raw;else->null
        }?.takeIf{it in 0..604_800_000_000_000L}
        fun bytes(key:String):Long? {
            val limit=if(key=="calibrationRetainedBytes")dev.filmroom.engine.PreparedAssetsOwner.CALIBRATION_BYTES
                else dev.filmroom.engine.PreparedAssetsOwner.BYTES
            return cache?.takeIf{strictBoolean(it,"available")==true}?.let{strictCount(it,key)}?.takeIf{it<=limit}
        }
        val prepareMs=(prepared?.opt("pipelinePrepareMs") as? Number)?.toDouble()
            ?.takeIf{it.isFinite() && it in 0.0..604_800_000.0}?.toLong()
        return info.copy(
            previewIo=PreviewIoTiming.fromNative(result.optJSONObject("previewIo")),
            preparedPipelinePrepareMs=prepareMs,
            preparedFrontHits=prepared?.let{strictCount(it,"frontHits")},
            preparedFrontMisses=prepared?.let{strictCount(it,"frontMisses")},
            preparedFrontBuildNanoseconds=nanos("frontBuildNanoseconds"),
            preparedCalibrationHits=prepared?.let{strictCount(it,"calibrationHits")},
            preparedCalibrationMisses=prepared?.let{strictCount(it,"calibrationMisses")},
            preparedCalibrationBuildNanoseconds=nanos("calibrationBuildNanoseconds"),
            preparedCacheLiveBytes=bytes("liveBytes"),
            preparedCacheRetainedBytes=bytes("retainedBytes"),
            preparedCalibrationRetainedBytes=bytes("calibrationRetainedBytes"),
            spectralPrewarm=if(prepared!=null)dev.filmroom.engine.IdlePrewarmMetrics.snapshot() else null,
            prewarmAttempts=dev.filmroom.engine.IdlePrewarmMetrics.attempts.get(),
            prewarmSkipped=dev.filmroom.engine.IdlePrewarmMetrics.skipped.get(),
            prewarmNativeAttempts=cache?.let{strictCount(it,"prewarmAttempts")},
            prewarmPublished=cache?.let{strictCount(it,"prewarmPublished")},
            prewarmUsed=cache?.let{strictCount(it,"prewarmUsed")},
            prewarmWasted=cache?.let{strictCount(it,"prewarmWasted")},
            prewarmNativeSkipped=cache?.let{strictCount(it,"prewarmSkipped")},
            prewarmCancelled=cache?.let{strictCount(it,"prewarmCancelled")})
    }
    /** Preview uses gpu; file export uses metrics.gpu. Missing/invalid telemetry is not GPU proof. */
    fun fromNativeResult(result:JSONObject):SafeInfo {
        // AE disabled/missing is unknown, not a fabricated zero. Never coerce strings.
        val envelope=if(result.has("meteredEv"))result else result.optJSONObject("metrics")
        val meteredEv=(envelope?.opt("meteredEv") as? Number)?.toDouble()?.takeIf { it.isFinite() && it in -64.0..64.0 }
        val gpu=result.optJSONObject("gpu") ?: result.optJSONObject("metrics")?.optJSONObject("gpu")
            ?: return prewarmInfo(result,SafeInfo(durationMs=duration(result),meteredEv=meteredEv))
        val requested=strictBoolean(gpu,"requested")
        val nativeActive=strictBoolean(gpu,"active")
        val selfTest=strictBoolean(gpu,"startupSelfTestPassed")
        val numericGuard=strictBoolean(gpu,"numericGuardPassed")
        val batches=strictCount(gpu,"gpuBatches")
        val backend=when(gpu.opt("backend")){
            "cpu"->GpuBackend.CPU
            "wgpu"->GpuBackend.WGPU_CHAIN
            "vulkan-adreno", "vulkan-adreno-partial"->GpuBackend.VULKAN_ADRENO_PARTIAL
            else->null
        }
        val stage=GpuStage.entries.firstOrNull{it.id==gpu.opt("acceleratedStage")}
        val adapter=GpuFamily.identify(gpu.opt("adapter") as? String)
        // Requested or a discovered adapter alone never means this operation used the GPU.
        val active=when {
            nativeActive==false->false
            nativeActive==true && requested==true && selfTest==true && batches!=null && batches>0 &&
                backend==GpuBackend.VULKAN_ADRENO_PARTIAL && stage==GpuStage.DENSITY_CURVE_INTERP->true
            nativeActive==true && requested==true && batches!=null && batches>0 && numericGuard==true &&
                backend==GpuBackend.WGPU_CHAIN && stage in setOf(GpuStage.FULL_RESIDENT_CHAIN,GpuStage.BANDED_CHAIN,GpuStage.TILED_CHAIN)->true
            else->null
        }
        val refined=result.optJSONObject("refinedPlan")
        val tiles=refined ?: result.optJSONObject("metrics")?.optJSONObject("gpuTiles")
        fun tileDimension(key:String)=tiles?.let{strictCount(it,key)}?.takeIf{it in 1L..40000L}
        return prewarmInfo(result,SafeInfo(durationMs=duration(result),meteredEv=meteredEv,gpuRequested=requested,gpuActive=active,
            gpuBackend=backend,gpuStage=stage,gpuFamily=adapter?.first,gpuAdapterModel=adapter?.second,gpuBatches=batches,
            gpuBindGroups=GpuBindGroups.read(gpu),
            gpuExportCounters=GpuExportCounters.read(gpu),
            previewRefined=RefinedPreviewDiagnostics.fromNative(refined),
            previewScienceCacheBytes=refined?.let{result.optJSONObject("previewCache")}?.let{retainedPreviewBytes(result,it)},
            gpuHalo=refined?.let{strictCount(it,"halo")}?.takeIf{it<=40000},
            gpuPlanBytes=refined?.let{strictCount(it,"estimatedPeakBytes")},
            gpuTileCoreWidth=tileDimension("coreWidth"),gpuTileCoreHeight=tileDimension("coreHeight"),
            gpuTileExpandedWidth=tileDimension("expandedWidth"),gpuTileExpandedHeight=tileDimension("expandedHeight"),
            gpuFallbacks=strictCount(gpu,"cpuFallbacks"),gpuReason=reason(gpu.opt("reason")),gpuSelfTest=selfTest,gpuNumericGuard=numericGuard))
    }
}
