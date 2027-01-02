package dev.filmroom.engine

import org.json.JSONObject

/** ABI negotiation is explicit. A stale library is unavailable, never a cosmetic CPU substitute. */
internal object PreviewNativeContract {
    // Must match gpu_export::BAND_BYTES_PER_PIXEL, including the donor-grain reserve.
    private const val REFINED_TILE_BYTES_PER_PIXEL=272L
    // Must match wide_preview::WORK_BYTES. Includes all private optical
    // scratch. The RGB input, FilmLog frame and fields are separate.
    internal const val WIDE_WORK_BYTES=224L*1024*1024
    fun supportsStageCache(capabilities:JSONObject):Boolean =
        capabilities.opt("previewStageCacheAbi")==3 &&
            capabilities.opt("previewStageCandidateBytesPerPixel").let { it is Number && (it is Int || it is Long) && it.toLong()==48L }
    fun supportsRefinedBitmap(capabilities:JSONObject):Boolean = supportsBitmap(capabilities) &&
        capabilities.opt("refinedPreviewAbi")==1 &&
        capabilities.opt("refinedPreviewMaxEdge")==NativeMemoryPolicy.REFINED_PREVIEW_EDGE
    fun supportsRefinedCache(capabilities:JSONObject):Boolean = supportsRefinedBitmap(capabilities) &&
        capabilities.opt("refinedPreviewCacheAbi")==2
    fun supportsZoomRefinedBitmap(capabilities:JSONObject,edge:Int):Boolean = supportsRefinedBitmap(capabilities) &&
        edge in setOf(2048,3072) && capabilities.opt("zoomRefinedPreviewAbi")==1 &&
        capabilities.opt("zoomRefinedPreviewMaxEdge")==NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE
    fun supportsZoomBudget(capabilities:JSONObject):Boolean =
        supportsZoomRefinedBitmap(capabilities,NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE) &&
            capabilities.opt("zoomPlanAbi")==1 && capabilities.opt("zoomBudgetAbi")==1
    fun supportsStagedZoomBudget(capabilities:JSONObject):Boolean =
        supportsZoomBudget(capabilities) && capabilities.opt("zoomStagedBudgetAbi")==1
    fun supportsCompactZoom(capabilities:JSONObject):Boolean =
        supportsStagedZoomBudget(capabilities) && capabilities.opt("zoomStagedMinMiB")==NativeMemoryPolicy.COMPACT_ZOOM_MIB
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
        maxEdge:Int=NativeMemoryPolicy.REFINED_PREVIEW_EDGE,cacheAuthorized:Boolean=false,
        cacheLimit:Long=if(maxEdge==2048)PreviewStageCacheOwner.ZOOM_MAX_BYTES else PreviewStageCacheOwner.REFINED_MAX_BYTES,
        stagedZoom:Boolean=false,dualDiffusion:Boolean=false,printDiffusionActive:Boolean=dualDiffusion):Boolean = runCatching {
        if(maxEdge !in setOf(1536,2048,3072) || !outputMatches(result,width,height) || width !in 1..maxEdge ||
            height !in 1..maxEdge || !NativeMemoryPolicy.validRefinementBudget(budgetMiB,maxEdge) ||
            externalBytes<0)return@runCatching false
        fun count(source:JSONObject,key:String):Long?=when(val value=source.opt(key)){is Int->value.toLong();is Long->value;else->null}?.takeIf{it>=0}
        val plan=result.optJSONObject("refinedPlan") ?: return@runCatching false
        val abi=count(plan,"abi") ?: return@runCatching false
        val pointwise=abi==5L
        if(pointwise) {
            // The 1536 tier can contain smaller grids after fitting borders.
            // Dimensions are bounded above. The ABI 5 checks below enforce
            // a >1 MP input, an actual wide FilmLog and its full peak.
            if(printDiffusionActive || dualDiffusion || !(maxEdge==1536 && !stagedZoom && budgetMiB<=512 ||
                    maxEdge==2048 && !stagedZoom && budgetMiB<=512 ||
                    maxEdge==3072 && stagedZoom && budgetMiB>512))return@runCatching false
        } else if(stagedZoom) {
            if(maxEdge!=3072 || budgetMiB<=512 || abi!=4L)return@runCatching false
        } else if(abi==4L || budgetMiB in 513..767 || (budgetMiB>512 && abi!=3L))return@runCatching false
        if(!pointwise && (plan.has("sourceHalo") || plan.has("filmLogWorkBytes")))return@runCatching false
        val gpu=result.optJSONObject("gpu") ?: return@runCatching false
        val coreWidth=count(plan,"coreWidth") ?: return@runCatching false
        val coreHeight=count(plan,"coreHeight") ?: return@runCatching false
        val halo=count(plan,"halo") ?: return@runCatching false
        val expandedWidth=count(plan,"expandedWidth") ?: return@runCatching false
        val expandedHeight=count(plan,"expandedHeight") ?: return@runCatching false
        if(coreWidth !in 1L..width.toLong() || coreHeight !in 1L..height.toLong() || halo>65536L)return@runCatching false
        val pixels=width.toLong()*height
        val full=pixels*60L
        val fields=count(plan,"globalFieldReserveBytes") ?: return@runCatching false
        val budget=budgetMiB.toLong()*NativeMemoryPolicy.MIB
        if(externalBytes>budget || fields>budget)return@runCatching false
        val base=96L*NativeMemoryPolicy.MIB+externalBytes
        var stagePeak:Long?=null
        val cacheBytes:Long
        val brightnessHit:Boolean
        when(abi) {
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
                            cacheBytes>minOf(PreviewStageCacheOwner.LEGACY_MAX_BYTES,cacheLimit))return@runCatching false
                        val fullLinear=PreviewStageCacheOwner.refinedBytes(width.toLong()*height)
                        val negative=PreviewStageCacheOwner.refinedBytes(x.total*y.total)
                        // Cold capture can choose either level. A hit proves which one.
                        if(!(mode!="negative" && cacheBytes==fullLinear ||
                                mode!="brightness" && cacheBytes==negative))return@runCatching false
                    }
                    else -> return@runCatching false
                }
            }
            3L,4L,5L -> {
                // Check both grids independently. The largest clipped tile can
                // be at an edge, with just one halo instead of two.
                val x=expandedAxis(width.toLong(),coreWidth,halo)
                val y=expandedAxis(height.toLong(),coreHeight,halo)
                if(expandedWidth!=x.largest || expandedHeight!=y.largest)return@runCatching false
                val pw=count(plan,"prepassWidth") ?: return@runCatching false
                val ph=count(plan,"prepassHeight") ?: return@runCatching false
                if(pw !in 1L..width.toLong() || ph !in 1L..height.toLong())return@runCatching false
                val construction=count(plan,"prepassFieldBytes") ?: return@runCatching false
                if(construction !in fields..budget)return@runCatching false
                // A pointwise Front stops before optical effects. ABI 5
                // never sends PrintLinear down this zero-halo route.
                val work=if(pointwise) {
                    val bytes=count(plan,"filmLogWorkBytes") ?: return@runCatching false
                    val source=count(plan,"sourceHalo") ?: return@runCatching false
                    if(pixels<=1024L*1024 || source>65536L)return@runCatching false
                    if(maxEdge==1536 && (source<300L || bytes==0L))return@runCatching false
                    if(bytes==0L) {
                        // Mirror native's 2048 threshold for a 6x6 grid
                        // under the previous full-frame reservation.
                        fun span(n:Int)=minOf(n.toLong(),(n+5L)/6+2*halo)
                        val fragmented=maxEdge==2048 && base+full+construction+
                            span(width)*span(height)*REFINED_TILE_BYTES_PER_PIXEL>budget
                        val largeField=construction>=64L*NativeMemoryPolicy.MIB && construction>fields
                        if(source!=halo || (!largeField && !fragmented))return@runCatching false
                    } else if(bytes!=WIDE_WORK_BYTES || source<200L || source<=halo)return@runCatching false
                    bytes
                } else 0L
                val frontHalo=if(pointwise)0L else halo
                val px=expandedAxis(width.toLong(),pw,frontHalo)
                val py=expandedAxis(height.toLong(),ph,frontHalo)
                val prePixels=px.largest*py.largest
                val mainPixels=x.largest*y.largest
                if((pointwise || budgetMiB>512) && maxOf(prePixels,mainPixels)>1024L*1024)return@runCatching false
                // The two scanner planes are absent from Front / PrintLinear.
                // ABI 3 originally deducted them only on the dual-field path.
                // ABI 5 also defers output and conversion until after Front.
                val preFrame=if(pointwise || stagedZoom || plan.has("prepassFrameReserveBytes")) {
                    val reserve=if(pointwise)12L*pixels else 36L*pixels
                    if(count(plan,"prepassFrameReserveBytes")!=reserve ||
                        (!pointwise && !stagedZoom && (!dualDiffusion || construction<=fields)) || prePixels>1024L*1024)return@runCatching false
                    reserve
                } else full
                if(budgetMiB in 513..767) {
                    fun bounded(w:Long,h:Long,a:Axis,b:Axis)=
                        ((width+w-1)/w)*((height+h-1)/h)<=64L && a.total*b.total<=5L*pixels
                    if(!bounded(pw,ph,px,py) || !bounded(coreWidth,coreHeight,x,y))return@runCatching false
                }
                val neg=count(plan,"negativeBytes") ?: return@runCatching false
                if(work!=0L && neg!=0L)return@runCatching false
                val linear=count(plan,"linearBytes") ?: return@runCatching false
                val optical=count(plan,"opticsBytes") ?: return@runCatching false
                cacheBytes=count(plan,"cacheReserveBytes") ?: return@runCatching false
                val mode=plan.opt("cacheMode") as? String ?: return@runCatching false
                brightnessHit=mode=="brightness"
                val overhead=if(mode=="off")0L else PreviewStageCacheOwner.METADATA_BYTES
                if(mode=="off") {
                    if(cacheBytes!=0L || neg!=0L || linear!=0L || optical!=0L)return@runCatching false
                } else {
                    val cap=when(maxEdge) {
                        1536 -> PreviewStageCacheOwner.REFINED_MAX_BYTES
                        2048 -> PreviewStageCacheOwner.ZOOM_MAX_BYTES
                        else -> return@runCatching false
                    }
                    if(!cacheAuthorized || cacheBytes>minOf(cap,cacheLimit) ||
                        (neg==0L && linear==0L) || optical>fields || optical>cacheBytes ||
                        (linear!=0L && linear!=pixels*12L) ||
                        (neg!=0L && (neg!=x.total*y.total*12L ||
                            ((width+coreWidth-1)/coreWidth)*((height+coreHeight-1)/coreHeight)>256L)) ||
                        cacheBytes!=neg+linear+optical+overhead)return@runCatching false
                    when(mode) {
                        "miss" -> Unit
                        "negative" -> if(neg==0L)return@runCatching false
                        "brightness" -> if(linear==0L)return@runCatching false
                        "optics" -> if(optical==0L)return@runCatching false
                        else -> return@runCatching false
                    }
                }
                // The scatter prepass finishes before capturing density. The
                // two scanner planes are tile-local. Linear RGB is copied only
                // after the last GPU fence and release of the tile pool.
                // In the split route FilmLog first replaces the not-yet-
                // allocated output, then coexists with it during the suffix.
                val logFrame=if(work!=0L)pixels*12L else 0L
                val mainFrame=if(pointwise)pixels*24L+logFrame else pixels*36L
                stagePeak=maxOf(base+preFrame+construction+prePixels*REFINED_TILE_BYTES_PER_PIXEL,
                    if(work!=0L)base+pixels*24L+fields+work else 0L,
                    base+mainFrame+fields+mainPixels*(REFINED_TILE_BYTES_PER_PIXEL+24L)+neg+overhead,
                    base+full+cacheBytes)
            }
            else -> return@runCatching false
        }
        val estimate=stagePeak ?: Math.addExact(Math.addExact(base,cacheBytes),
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
