package dev.filmroom.engine

/** Conservative admission estimate, NOT an allocator hard limit or device-performance promise. */
object NativeMemoryPolicy {
    const val MIB=1024L*1024
    fun chooseBudgetMiB(availableBytes:Long,thresholdBytes:Long,lowMemory:Boolean):Int? {
        if(lowMemory||availableBytes<=thresholdBytes||thresholdBytes<0)return null
        val budget=((availableBytes-thresholdBytes)/4/MIB).coerceAtMost(512)
        return if(budget>=128)budget.toInt()else null
    }
    /** Preview-only reduction. Original-size exports are NEVER silently resized. */
    const val DETAIL_PREVIEW_EDGE=768
    const val QUICK_PREVIEW_EDGE=512
    /** Separate GPU-only whole-photo refinement; never changes import/export limits. */
    const val REFINED_PREVIEW_EDGE=1536
    /** Explicit zoom-only tier. Does not alter ordinary previews or admission budgets. */
    const val ZOOM_REFINED_MAX_EDGE=3072
    const val MAX_ZOOM_BUDGET_MIB=1024
    private const val MIN_STAGED_ZOOM_MIB=640
    // v1 native libraries without the explicit lower bound accept 640+ only.
    internal const val COMPACT_ZOOM_MIB=624
    private const val ZOOM_STEP_MIB=16
    /** No new 768..1024 tiers. Keep the legacy RAM requirements for both. */
    internal fun stagedZoomBudgetAtMost(ceilingMiB:Long,compact:Boolean=false):Int? = when {
        ceilingMiB>=MAX_ZOOM_BUDGET_MIB -> MAX_ZOOM_BUDGET_MIB
        ceilingMiB>=768 -> 768
        ceilingMiB>=MIN_STAGED_ZOOM_MIB -> ceilingMiB.toInt()/ZOOM_STEP_MIB*ZOOM_STEP_MIB
        compact && ceilingMiB>=COMPACT_ZOOM_MIB -> COMPACT_ZOOM_MIB
        else -> null
    }
    /** Only the optional 3072 grid may use these larger envelopes. Requiring
     * both physical RAM and four times the requested free headroom keeps a
     * large device under pressure on exactly the ordinary admission policy.
     * Thresholds allow for firmware reservations on 6 and 8 GiB devices. */
    fun chooseZoomBudgetMiB(memory:NativeMemorySnapshot,staged:Boolean=false,compact:Boolean=false):Int? {
        val ordinary=chooseBudgetMiB(memory.availableBytes,memory.thresholdBytes,memory.lowMemory) ?: return null
        if(memory.lowRamDevice || memory.totalBytes<memory.availableBytes)return ordinary
        val headroom=(memory.availableBytes-memory.thresholdBytes)/MIB
        return when {
            memory.totalBytes>=7L*1024*MIB && headroom>=4L*MAX_ZOOM_BUDGET_MIB -> MAX_ZOOM_BUDGET_MIB
            memory.totalBytes>=5L*1024*MIB && headroom>=4L*768 -> 768
            // Only after the optional 3072 GPU plan handshake. The work
            // ledger also charges the 16 MiB safety reserve and QUICK.
            staged && memory.totalBytes>=5L*1024*MIB -> stagedZoomBudgetAtMost(headroom/4,compact) ?: ordinary
            else -> ordinary
        }
    }
    internal fun validRefinementBudget(budgetMiB:Int,edge:Int):Boolean =
        budgetMiB in 128..512 || (edge==ZOOM_REFINED_MAX_EDGE && stagedZoomBudgetAtMost(budgetMiB.toLong(),compact=true)==budgetMiB)
    /** Both JNI paths write RGBA. Input is either a second RGBA bitmap or
     * RGB f32 (including every pre-imaging composite). Native rechecks real
     * strides and buffer capacities once those allocations exist. */
    internal fun zoomExternalFloorBytes(width:Int,height:Int,linearInput:Boolean):Long {
        require(width in 1..ZOOM_REFINED_MAX_EDGE && height in 1..ZOOM_REFINED_MAX_EDGE)
        return width.toLong()*height*(if(linearInput)16L else 8L)
    }
    /** Necessary bound only. Even a one-pixel GPU tile needs 272 B, in
     * addition to the 60 B/px full-frame working set and external buffers.
     * The native planner also admits the actual halo, field and tile sizes. */
    fun zoomFrameFloorFits(width:Int,height:Int,budgetMiB:Int,linearInput:Boolean=true):Boolean {
        require(validRefinementBudget(budgetMiB,ZOOM_REFINED_MAX_EDGE))
        val external=zoomExternalFloorBytes(width,height,linearInput)
        return 96L*MIB+width.toLong()*height*60L+external+272L<=budgetMiB.toLong()*MIB
    }
    // The GPU whole-photo route still needs its original working budget.
    const val REFINED_MIN_BUDGET_MIB=416
    // The ordinary 768 tier uses the actual oriented thumbnail, not a worst-case square.
    // Source-free callers keep the conservative square estimate. The worker checks the
    // complete pre-imaging canvas and obtains the real lease before entering JNI.
    fun previewEdge(budgetMiB:Int,settled:Boolean=false,
                    width:Int=DETAIL_PREVIEW_EDGE,height:Int=DETAIL_PREVIEW_EDGE):Int {
        require(budgetMiB in 128..512)
        if(!settled)return QUICK_PREVIEW_EDGE
        require(width>0 && height>0)
        return if(detailFits(width.coerceAtMost(DETAIL_PREVIEW_EDGE),
                height.coerceAtMost(DETAIL_PREVIEW_EDGE),budgetMiB)) DETAIL_PREVIEW_EDGE else QUICK_PREVIEW_EDGE
    }
    internal fun detailFits(width:Int,height:Int,budgetMiB:Int):Boolean =
        NativeWorkReservations.previewEstimate(width,height)+NativeWorkReservations.SAFETY_BYTES<=budgetMiB*MIB
    /** Never lower the requested quality or raise the budget. The actual aspect ratio
     * may fit even when a square 512 preview would not. Cache candidates and direct
     * buffers remain separately charged by their existing admission owners. */
    fun previewFitsBudget(width:Int,height:Int,budgetMiB:Int):Boolean {
        require(width in 1..DETAIL_PREVIEW_EDGE && height in 1..DETAIL_PREVIEW_EDGE)
        require(budgetMiB in 128..512)
        // Must match native MEMORY_FIXED_ESTIMATE_BYTES + MEMORY_ESTIMATE_BYTES_PER_PIXEL.
        return 96L*MIB+width.toLong()*height*512L<=budgetMiB.toLong()*MIB
    }
}
