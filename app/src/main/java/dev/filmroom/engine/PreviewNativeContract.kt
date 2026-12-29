package dev.filmroom.engine

import org.json.JSONObject

/** ABI negotiation is explicit. A stale library is unavailable, never a cosmetic CPU substitute. */
internal object PreviewNativeContract {
    // Must match gpu_export::BAND_BYTES_PER_PIXEL, including the donor-grain reserve.
    private const val REFINED_TILE_BYTES_PER_PIXEL=272L
    fun supportsStageCache(capabilities:JSONObject):Boolean =
        capabilities.opt("previewStageCacheAbi")==3 &&
            capabilities.opt("previewStageCandidateBytesPerPixel").let { it is Number && (it is Int || it is Long) && it.toLong()==48L }
    fun supportsRefinedBitmap(capabilities:JSONObject):Boolean = supportsBitmap(capabilities) &&
        capabilities.opt("refinedPreviewAbi")==1 &&
        capabilities.opt("refinedPreviewMaxEdge")==NativeMemoryPolicy.REFINED_PREVIEW_EDGE
    fun supportsRefinedCache(capabilities:JSONObject):Boolean = supportsRefinedBitmap(capabilities) &&
        capabilities.opt("refinedPreviewCacheAbi")==1
    fun supportsZoomRefinedBitmap(capabilities:JSONObject,edge:Int):Boolean = supportsRefinedBitmap(capabilities) &&
        edge in setOf(2048,3072) && capabilities.opt("zoomRefinedPreviewAbi")==1 &&
        capabilities.opt("zoomRefinedPreviewMaxEdge")==NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE
    fun supportsBitmap(capabilities:JSONObject):Boolean {
        val revision=when(val raw=capabilities.opt("nativeAbiRevision")){is Int->raw.toLong();is Long->raw;else->return false}
        return revision>=2 && capabilities.opt("bitmapPreview")==true
    }
    /** Only a returned, explicitly cancelled native operation is safe to reuse.
     * The native completion guard takes precedence over generation cancellation. */
    fun confirmedRefinedCancellation(result:JSONObject):Boolean =
        result.opt("schemaVersion")==1 && result.opt("operation")=="preview" &&
            result.opt("ok")==false && result.opt("outputValid")==false &&
            result.opt("code")=="CANCELLED" && when(result.opt("stage")) {
                "acquire_handle","read_bitmap","render_pipeline","commit_output" -> true
                else -> false
            }
    private data class Axis(val largest:Long,val total:Long)
    /** Input dimensions and steps have already been checked. Count the actual
     * clipped overlap at each edge, including the final partial tile. */
    private fun expandedAxis(length:Long,step:Long,halo:Long):Axis {
        var largest=0L
        var total=0L
        var start=0L
        while(start<length) {
            val expanded=minOf(length,start+step+halo)-maxOf(0L,start-halo)
            largest=maxOf(largest,expanded)
            total+=expanded
            start+=step
        }
        return Axis(largest,total)
    }
    /** Capability negotiation alone is not proof that the requested bounded path ran. */
    fun refinedOutputMatches(result:JSONObject,width:Int,height:Int,budgetMiB:Int,externalBytes:Long,
        maxEdge:Int=NativeMemoryPolicy.REFINED_PREVIEW_EDGE,cacheAuthorized:Boolean=false):Boolean = runCatching {
        if(maxEdge !in setOf(1536,2048,3072) || !outputMatches(result,width,height) || width !in 1..maxEdge ||
            height !in 1..maxEdge || budgetMiB !in 128..512 || externalBytes<0)return@runCatching false
        fun count(source:JSONObject,key:String):Long?=when(val value=source.opt(key)){is Int->value.toLong();is Long->value;else->null}?.takeIf{it>=0}
        val plan=result.optJSONObject("refinedPlan") ?: return@runCatching false
        val gpu=result.optJSONObject("gpu") ?: return@runCatching false
        val coreWidth=count(plan,"coreWidth") ?: return@runCatching false
        val coreHeight=count(plan,"coreHeight") ?: return@runCatching false
        val halo=count(plan,"halo") ?: return@runCatching false
        val expandedWidth=count(plan,"expandedWidth") ?: return@runCatching false
        val expandedHeight=count(plan,"expandedHeight") ?: return@runCatching false
        if(coreWidth !in 1L..width.toLong() || coreHeight !in 1L..height.toLong() || halo>65536L)return@runCatching false
        val cacheBytes:Long
        val brightnessHit:Boolean
        when(count(plan,"abi")) {
            1L -> {
                if(cacheAuthorized || plan.has("cacheReserveBytes") || plan.has("cacheMode") ||
                    expandedWidth!=minOf(width.toLong(),coreWidth+2*halo) ||
                    expandedHeight!=minOf(height.toLong(),coreHeight+2*halo))return@runCatching false
                cacheBytes=0
                brightnessHit=false
            }
            2L -> {
                val x=expandedAxis(width.toLong(),coreWidth,halo)
                val y=expandedAxis(height.toLong(),coreHeight,halo)
                if(expandedWidth!=x.largest || expandedHeight!=y.largest)return@runCatching false
                cacheBytes=count(plan,"cacheReserveBytes") ?: return@runCatching false
                val mode=plan.opt("cacheMode") as? String ?: return@runCatching false
                brightnessHit=mode=="brightness"
                when(mode) {
                    "off" -> if(cacheBytes!=0L)return@runCatching false
                    "miss","negative","brightness" -> {
                        if(!cacheAuthorized || maxEdge!=NativeMemoryPolicy.REFINED_PREVIEW_EDGE ||
                            cacheBytes>PreviewStageCacheOwner.REFINED_MAX_BYTES)return@runCatching false
                        val fullLinear=PreviewStageCacheOwner.refinedBytes(width.toLong()*height)
                        val negative=PreviewStageCacheOwner.refinedBytes(x.total*y.total)
                        // Cold capture can choose either level. A hit proves which one.
                        if(!(mode!="negative" && cacheBytes==fullLinear ||
                                mode!="brightness" && cacheBytes==negative))return@runCatching false
                    }
                    else -> return@runCatching false
                }
            }
            else -> return@runCatching false
        }
        val full=Math.multiplyExact(width.toLong()*height,60L)
        val fields=count(plan,"globalFieldReserveBytes") ?: return@runCatching false
        val estimate=Math.addExact(Math.addExact(96L*NativeMemoryPolicy.MIB+cacheBytes,externalBytes),
            Math.addExact(Math.addExact(full,fields),Math.multiplyExact(expandedWidth*expandedHeight,REFINED_TILE_BYTES_PER_PIXEL)))
        val batches=count(gpu,"gpuBatches") ?: return@runCatching false
        val executionMatches=if(brightnessHit)gpu.opt("active")==false && batches==0L else gpu.opt("active")==true && batches>0
        count(plan,"externalBytes")==externalBytes && count(plan,"fullFrameReserveBytes")==full &&
            count(plan,"estimatedPeakBytes")==estimate && estimate<=budgetMiB.toLong()*NativeMemoryPolicy.MIB &&
            count(result,"estimatedPeakNativeBytes")==estimate && count(result,"memoryBudgetMiB")==budgetMiB.toLong() &&
            count(result,"maxPixels")==maxEdge.toLong()*maxEdge &&
            gpu.opt("backend")=="wgpu" && gpu.opt("requested")==true && executionMatches &&
            gpu.opt("numericGuardPassed")==true && count(gpu,"cpuFallbacks")==0L
    }.getOrDefault(false)

    fun outputMatches(result:JSONObject,width:Int,height:Int):Boolean =
        result.opt("ok")==true && result.opt("outputValid")==true &&
            result.opt("width")==width && result.opt("height")==height &&
            result.opt("outputEncoding")=="srgb-rgba8"
}
