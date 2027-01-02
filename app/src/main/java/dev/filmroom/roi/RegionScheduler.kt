package dev.filmroom.roi

import android.graphics.Bitmap
import kotlinx.coroutines.launch
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.filmroom.PreviewExperiment
import dev.filmroom.diagnostics.*
import dev.filmroom.engine.DetailUnavailable
import dev.filmroom.engine.OriginalRegionGrid
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import dev.filmroom.engine.RegionCancellation

private const val PREFETCH_IDLE_MS=250L
private const val PREFETCH_STEP_MS=16L
private const val PREFETCH_LIMIT_MS=900L
private const val PREFETCH_CELLS=8

/** A local test consumer may enqueue observations, never block a worker or frame. */
internal object PreviewViewportEvents {
    @Volatile var listener:((DetailTimingSnapshot)->Unit)?=null
    internal fun publish(record:DetailTimingSnapshot) {
        val sink=listener ?: return
        if(PreviewExperiment.running)runCatching{sink(record)}
    }
}

/** Do not start an expensive neighbouring cell just because the first frame
 * happened to fit. Reserve enough of the existing idle window to finish it. */
internal fun predictionLimit(limit:Int,costMs:Long,elapsedMs:Long,directed:Boolean,poorAccuracy:Boolean):Int {
    if(costMs<=0L)return limit
    val remaining=(PREFETCH_LIMIT_MS-elapsedMs).coerceAtLeast(0L)
    val affordable=(remaining/costMs).toInt()
    val cap=when {
        // A speculative patch can be substantially larger than the visible
        // clipped edge. Do not repeatedly spend long frames without a direction.
        PreviewExperiment.unified() && costMs>=PREFETCH_LIMIT_MS/12 && (!directed || poorAccuracy) -> 0
        costMs<PREFETCH_LIMIT_MS/6 -> limit
        !directed || poorAccuracy -> 0
        else -> 1
    }
    return minOf(limit,cap,affordable)
}

// While under actual pressure, evict older pan history before pieces of
// the previous view. Keep its center longest for an immediate reversal.
internal fun panBackRank(cell:PixelRect,previous:PixelRect):Int = when {
    !cell.intersects(previous) -> 0
    previous.left+previous.width/2 in cell.left until cell.right &&
        previous.top+previous.height/2 in cell.top until cell.bottom -> 2
    else -> 1
}

internal fun OriginalRegionGrid.measurePrediction(prediction:PixelRect,view:PixelRect):DetailPlacementSample? {
    val proof=placement?.proof ?: return null
    val cx=(view.left+view.width/2)/coreWidth
    val cy=(view.top+view.height/2)/coreHeight
    fun distance(x:Int,y:Int)=maxOf(kotlin.math.abs(x/coreWidth-cx),kotlin.math.abs(y/coreHeight-cy))
    val w=(minOf(view.right,prediction.right)-maxOf(view.left,prediction.left)).coerceAtLeast(0)
    val h=(minOf(view.bottom,prediction.bottom)-maxOf(view.top,prediction.top)).coerceAtLeast(0)
    val coverage=(1000L*w*h/view.width/view.height).toInt()
    return DetailPlacementSample(distance(prediction.left+prediction.width/2,prediction.top+prediction.height/2),
        distance(proof.x,proof.y),coverage)
}

/** Preserve the original user/viewport start. Only the first-draw watchdog
 * excludes a known queue hold. No native worker, mutex or bitmap is acquired. */
internal suspend fun DetailTiming?.awaitExportForDetail() {
    val start=SystemClock.elapsedRealtime()
    try { dev.filmroom.engine.ExportWorkAdmissions.awaitQueueRelease() }
    finally {
        val elapsed=(SystemClock.elapsedRealtime()-start).coerceIn(0L,604_800_000L)
        this?.increment(DetailNativeMetric.EXPORT_WAIT_MS,elapsed.toInt())
    }
}

/** One current viewport, one worker. Published bitmap ownership belongs to Canvas/GC. */
class RegionScheduler(
    private val provider: TileProvider,
    val byteBudget: Long = 12L * 1024 * 1024,
    worker: Executor? = null,
    private val grid:OriginalRegionGrid? = null,
    private val onChanged: () -> Unit = {}
) : AutoCloseable {
    private val ownedWorker=if(worker==null)Executors.newSingleThreadExecutor { r -> Thread(r,"roi-visible").apply{isDaemon=true} } else null
    private val worker=worker ?: ownedWorker!!
    private val main=Handler(Looper.getMainLooper())
    private val cache=LinkedHashMap<PixelRect,TileResult>(4,.75f,true)
    private var demand:PixelRect?=null
    private var alignedGrid:OriginalRegionGrid?=null
    private var previousGrid:OriginalRegionGrid?=null
    private var alignOnResume=false
    // A far pan or zoom out may fit only on the canonical grid. The single
    // tight-region fallback always needs the original native admission check.
    private fun gridFor(view:PixelRect)=alignedGrid?.takeIf{it.cellCount(view)<=MAX_VISIBLE_CELLS} ?: grid
    private var plan:List<OriginalPatch>?=null
    private val pinned=mutableSetOf<PixelRect>()
    private val pending=LinkedHashMap<PixelRect,OriginalPatch>()
    private var viewportTiming:DetailTiming?=null
    private var measuredRevision=-1L
    private var lastMeasuredUp:Long?=null
    private var costRevision=-1L
    private var costMs=0L
    private var paused=false
    private var closed=false
    private var flight:OriginalPatch?=null
    private var token=RegionCancellation()
    private var queued:RenderCall?=null
    private var idleFlight=false
    private var prefetch:Prefetch?=null
    private var drawnRevision=-1L
    private var lastDrawn:PixelRect?=null
    private val unused=linkedSetOf<PixelRect>()
    private var predictions=0
    private var adoptedPredictions=0
    private var visiblePredictions=0
    private var drawnCells=0
    private var drawnArea=0L
    private val drawnCores=hashSetOf<PixelRect>()
    private fun resetDraw() {
        drawnCells=0
        drawnArea=0
        drawnCores.clear()
    }
    private var busyRetries=0
    internal var exportWaits=0L
        private set
    private var retry:kotlinx.coroutines.Job?=null
    private val retryScope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate)
    private fun clearRetry(){retry?.cancel();retry=null;busyRetries=0}
    var key:RenderKey?=null;private set
    var viewportRevision=0L;private set
    var cacheBytes=0L;private set
    var lastFailure:Throwable?=null;private set
    var lastError:String?=null;private set
    val runningCount get()=if(flight!=null && !idleFlight)1 else 0
    private fun mainOnly(){check(Looper.myLooper()==Looper.getMainLooper())}
    val ready get()=hasDemand && pending.isEmpty() && lastError==null
    val hasDemand get()=demand!=null

    // Keep a partially visible pan on the current grid, even when its new
    // center is outside the cache. Only a completely uncovered jump should
    // replace those keys. Remember one previous layout, never a second cache.
    private fun selectGrid(k:RenderKey,view:PixelRect) {
        val base=grid?.takeIf{it.placement!=null} ?: return
        val current=alignedGrid
        val needsCenter=current==null || current.anchor?.let { anchor ->
            val cell=current.centerCell(k,view)
            cell.width>anchor.width || cell.height>anchor.height
        }==true
        if(!needsCenter && previousGrid==null)return
        if(paused){alignOnResume=true;return}
        fun reusable(layout:OriginalRegionGrid):Boolean {
            if(layout.cellCount(view)>MAX_VISIBLE_CELLS)return false
            fun owns(cell:PixelRect)=layout.centerCell(k,cell)==cell
            return cache.any{(cell,tile)->tile.coreRect.intersects(view) && owns(cell)} ||
                (!token.get() && flight?.let{it.output.intersects(view) && owns(it.cell)}==true)
        }
        if(current!=null && reusable(current))return
        val next=previousGrid?.takeIf{reusable(it)}
            ?: if(needsCenter)base.forFirstViewport(k,view,byteBudget) else return
        if(next!=current) {
            previousGrid=current
            alignedGrid=next
        }
    }

    fun update(k:RenderKey,visible:PixelRect?) {
        mainOnly();check(!closed)
        val original=k.algorithmRevision==ORIGINAL_REGION_REVISION
        if(original)require(dev.filmroom.io.PhotoLimits.validSource(k.virtualFullWidth,k.virtualFullHeight))
        else require(maxOf(k.virtualFullWidth,k.virtualFullHeight)<=1536)
        visible?.let{require(it.left>=0 && it.top>=0 && it.right<=k.virtualFullWidth && it.bottom<=k.virtualFullHeight && it.width>0 && it.height>0)}
        val view=visible?.takeUnless{original && grid!=null && grid.cellCount(it)>MAX_VISIBLE_CELLS}
        if(k!=key || view!=demand || (alignOnResume && !paused)) {
            alignOnResume=false
            clearRetry()
            queued?.cancelTail()
            resetDraw()
            visiblePredictions=0
            // Delay cancelling only a possible foreground hit. Final ownership
            // is transferred below after the new grid and budget are known.
            val promoting=idleFlight && (!paused || grid?.patchOnly==true) && !token.get() && k==key && view!=null &&
                flight?.output?.intersects(view)==true
            if(promoting)idleFlight=false
            val reason=if(k!=key)DetailRetirementReason.SOURCE_CHANGED else DetailRetirementReason.VIEWPORT_CHANGED
            prefetch?.finish(DetailTimingTerminal.STALE,reason=reason)
            viewportTiming?.retiring(reason)
            viewportTiming?.finish(DetailTimingTerminal.STALE)
            viewportTiming=null
            lastError=null
            lastFailure=null
            if(k!=key) {
                alignedGrid=null
                previousGrid=null
                token.set(true)
                cache.clear()
                lastMeasuredUp=null
                costRevision=-1L
                costMs=0L
                unused.clear()
                lastDrawn=null
                predictions=0
                adoptedPredictions=0
                cacheBytes=0
            }
            key=k
            demand=view
            viewportRevision++
            pending.clear()
            pinned.clear()
            plan=if(original && view!=null) {
                selectGrid(k,view)
                gridFor(view)?.plan(k,view,byteBudget,lastDrawn){cell->
                    cache[cell]?.coreRect ?: flight?.takeIf{promoting && it.cell==cell}?.output
                }
            } else null
            if(view!=null) {
                val patches=plan
                if(patches!=null) {
                    for(p in patches) {
                        if(unused.remove(p.cell)) {
                            visiblePredictions++
                            adoptedPredictions++
                        }
                        if(cache[p.cell]?.coreRect==p.output)pinned+=p.cell
                        else pending[p.cell]=p
                    }
                } else if(grid?.patchOnly==true) {
                    // The bounded session never prepaid a single viewport output.
                    token.set(true)
                    fail(DetailUnavailable("BUDGET_EXCEEDED"),"Original patch budget")
                    return
                } else {
                    val hit=cache.entries.firstOrNull{it.value.coreRect.covers(view)}?.key
                    if(hit!=null) {
                        cache[hit] // refresh recency
                        unused.remove(hit)
                        pinned+=hit
                    } else pending[view]=OriginalPatch(view,view)
                }
            }
            // Only a still-needed piece of the same immutable session may finish across a pan.
            flight?.let { if(pending[it.cell]!=it)token.set(true) }
        }
        onChanged()
        pump()
    }

    // A slider or the picker hides every patch. Unlike a pan, neither
    // can promote an in-flight prediction. Signal the worker immediately
    // and retain only already published immutable pixels for a quick return.
    internal fun yieldToInteraction() {
        setPaused(true,DetailRetirementReason.INTERACTION)
        if(closed || grid?.patchOnly!=true || !PreviewExperiment.unified())return
        token.set(true)
        prefetch?.finish(DetailTimingTerminal.CANCELLED,reason=DetailRetirementReason.INTERACTION)
        clearRetry()
    }

    fun setPaused(value:Boolean,reason:DetailRetirementReason=DetailRetirementReason.MOTION){
        mainOnly()
        if(closed)return
        if(value && !paused && viewportTiming!=null) {
            // A new DOWN or a parameter edit ends the old stationary clock.
            // Keep already-rendered pixels usable throughout the gesture.
            viewportTiming?.retiring(reason)
            viewportTiming?.finish(DetailTimingTerminal.STALE)
            viewportTiming=null
            measuredRevision=-1L
            resetDraw()
        }
        paused=value
        if(paused) {
            queued?.cancelTail()
            // The currently rendering prediction is already paid for. Keep
            // just this one while the next motion sample decides its fate.
            if(!idleFlight || grid?.patchOnly!=true)prefetch?.finish(DetailTimingTerminal.CANCELLED,reason=reason)
        }
        else if(alignOnResume)update(checkNotNull(key),demand)
        else pump()
    }

    val drawableCount:Int get() {
        var n=0
        forEachDrawable { n++ }
        return n
    }

    fun drawableTiles():List<TileResult> = buildList { forEachDrawable { add(it) } }

    fun forEachDrawable(draw:(TileResult)->Unit) {
        mainOnly()
        val d=demand ?: return
        val patches=plan
        if(patches!=null) {
            // One non-overlapping output per canonical cell, including any still valid part
            // of a clipped edge while its replacement is being rendered.
            for(p in patches)cache[p.cell]?.takeIf{it.coreRect.intersects(d)}?.let(draw)
            return
        }
        val whole=pinned.firstOrNull()?.let{cache[it]}
        if(whole!=null)draw(whole)
        else if(key?.algorithmRevision!=ORIGINAL_REGION_REVISION) {
            cache.keys.maxByOrNull { r ->
                (minOf(r.right,d.right)-maxOf(r.left,d.left)).coerceAtLeast(0).toLong() *
                    (minOf(r.bottom,d.bottom)-maxOf(r.top,d.top)).coerceAtLeast(0)
            }?.takeIf{it.intersects(d)}?.let{cache[it]}?.let(draw)
        }
    }

    fun onTileDrawn(tile:TileResult?=null) {
        if(paused || closed)return
        val view=demand ?: return
        if(tile!=null && (tile.key!=key || !tile.coreRect.intersects(view)))return
        if(tile!=null && viewportTiming!=null) {
            // Same-key callbacks from a replaced edge can still intersect
            // this view. Only the exact owner emitted by forEachDrawable
            // may contribute area or an apparent center hit.
            val cell=gridFor(view)?.centerCell(tile.key,tile.coreRect) ?: return
            if(cache[cell]!==tile)return
        }
        viewportTiming?.mark(DetailTimingPoint.FIRST_PATCH_DRAW)
        if(tile==null) {
            // Callers reporting one completed frame instead of individual cells.
            drawnCells=pinned.size
            if(ready)drawnArea=view.width.toLong()*view.height
            onFrameDrawn()
        } else {
            val core=tile.coreRect
            // Drawn outputs are disjoint canonical patches clipped to the current
            // viewport. Never count a repeated draw callback, a gutter or a past frame.
            if(viewportTiming!=null) {
                if(!drawnCores.add(core))return
                drawnArea+=(minOf(core.right,view.right)-maxOf(core.left,view.left)).toLong()*
                    (minOf(core.bottom,view.bottom)-maxOf(core.top,view.top))
            }
            if(ready)drawnCells++
            if(view.left+view.width/2 in core.left until core.right &&
                view.top+view.height/2 in core.top until core.bottom)
                viewportTiming?.mark(DetailTimingPoint.CENTER_DRAW)
        }
    }

    fun onFrameDrawn() {
        val count=drawnCells
        val area=drawnArea
        resetDraw()
        if(!paused && !closed && viewportTiming!=null) {
            val view=demand ?: return
            val total=view.width.toLong()*view.height
            if(area*10>=total*9)viewportTiming?.mark(DetailTimingPoint.NINETY_DRAW)
            if(area!=total)return
        }
        if(paused || closed || !ready || count==0 || count!=pinned.size)return
        val completed=viewportTiming
        viewportTiming=null
        if(plan!=null && drawnRevision!=viewportRevision) {
            drawnRevision=viewportRevision
            val view=checkNotNull(demand)
            val previous=lastDrawn
            lastDrawn=view
            val adaptive=grid?.patchOnly==true && PreviewExperiment.scheduling()
            if(!adaptive || previous!=null || predictionLimit(1,costMs,0L,false,false)>0) {
                prefetch=Prefetch(checkNotNull(key),view,previous,adaptive).also{main.postDelayed(it,PREFETCH_IDLE_MS)}
            }
        }
        // A listener on Main.immediate can synchronously start the next gesture.
        // Finish all state transitions above before notifying it.
        completed?.drawn()
    }

    /** A single speculative batch after a complete Canvas draw. Each cell borrows
     * the same idle-only native reservation as a visible cell. Never enqueue a
     * second native call while the previous one, even if cancelled, is draining. */
    private inner class Prefetch(val k:RenderKey,val view:PixelRect,val previous:PixelRect?,val adaptive:Boolean):Runnable {
        private val candidates=ArrayDeque<PixelRect>()
        private var started:Long?=null
        private var timing:DetailTiming?=null

        private fun select() {
            // Only replace unused predictions. Keep the real pan history intact.
            var spare=byteBudget-cacheBytes+unused.sumOf{it.outputBytes(k)}
            val speculation=when {
                grid?.patchOnly!=true -> PREFETCH_CELLS
                previous==null -> 1
                previous==view -> 0
                predictions>=4 && adoptedPredictions*4<predictions -> 2
                visiblePredictions==0 -> 4
                else -> PREFETCH_CELLS
            }
            val directed=previous!=null && kotlin.math.abs(previous.width-view.width)<=1 &&
                kotlin.math.abs(previous.height-view.height)<=1 &&
                (kotlin.math.abs(previous.left-view.left)>=maxOf(1,checkNotNull(grid).coreWidth/8) ||
                    kotlin.math.abs(previous.top-view.top)>=maxOf(1,checkNotNull(grid).coreHeight/8))
            val allowed=if(adaptive)predictionLimit(speculation,costMs,0L,directed,
                predictions>=4 && adoptedPredictions*4<predictions) else speculation
            if(adaptive && allowed==0)return
            val limit=minOf(allowed,MAX_VISIBLE_CELLS-cache.size+unused.size)
            val selected=linkedSetOf<PixelRect>()
            for(cell in checkNotNull(gridFor(view)).neighbours(k,view,previous)) {
                if(selected.size>=limit)break
                if(cell in cache && cell !in unused)continue
                val bytes=cell.outputBytes(k)
                if(bytes>spare)continue
                selected+=cell
                spare-=bytes
                if(cell !in cache)candidates+=cell
            }
            for(cell in unused-selected) {
                unused.remove(cell)
                cacheBytes-=cache.remove(cell)!!.bitmap.allocationByteCount
            }
        }

        override fun run() {
            if(prefetch!==this)return
            if(closed || paused || !ready || flight!=null || key!=k || drawnRevision!=viewportRevision || !provider.prefetchAllowed()) {
                finish(DetailTimingTerminal.STALE,reason=when {
                    closed->DetailRetirementReason.CLOSED
                    paused->DetailRetirementReason.MOTION
                    !ready || key!=k || drawnRevision!=viewportRevision->DetailRetirementReason.VIEWPORT_CHANGED
                    else->DetailRetirementReason.ELIGIBILITY_CHANGED
                })
                return
            }
            val now=SystemClock.uptimeMillis()
            if(started==null) {
                started=now
                select()
                if(candidates.isNotEmpty())timing=provider.startTiming()?.prefetch()
            }
            val elapsed=now-checkNotNull(started)
            if(candidates.isEmpty() || elapsed>=PREFETCH_LIMIT_MS ||
                (adaptive && costMs>PREFETCH_LIMIT_MS-elapsed)) {
                finish(DetailTimingTerminal.PREFETCH_READY)
                return
            }
            val cell=candidates.removeFirst()
            timing?.mark(DetailTimingPoint.RENDER_QUEUED)
            submit(k,OriginalPatch(cell,cell),this)
        }

        fun adopt(cell:PixelRect,tile:TileResult,spent:Long) {
            if(adaptive && PreviewExperiment.unified())costMs=maxOf(costMs,spent)
            // No foreground mutation is possible without cancelling this batch.
            cache[cell]=tile
            unused+=cell
            predictions++
            if(predictions>=32){predictions/=2;adoptedPredictions/=2}
            cacheBytes+=tile.bitmap.allocationByteCount
            timing?.includePatch(tile.diagnosticTiming)
            // A slow first speculation can invalidate the original cost estimate.
            if(paused || candidates.isEmpty() || (adaptive && PreviewExperiment.unified() && costMs>=PREFETCH_LIMIT_MS/6))
                finish(DetailTimingTerminal.PREFETCH_READY)
            else main.postDelayed(this,PREFETCH_STEP_MS)
        }

        fun finish(terminal:DetailTimingTerminal,failure:DetailDiagnosticFailure?=null,reason:DetailRetirementReason?=null) {
            if(prefetch!==this)return
            prefetch=null
            main.removeCallbacks(this)
            if(idleFlight)token.set(true)
            reason?.let{timing?.retiring(it)}
            timing?.mark(DetailTimingPoint.PREFETCH_END)
            timing?.finish(terminal,failure)
        }
    }

    private fun store(patch:OriginalPatch,tile:TileResult) {
        val bytes=tile.bitmap.allocationByteCount.toLong()
        cache.remove(patch.cell)?.let{cacheBytes-=it.bitmap.allocationByteCount}
        unused.remove(patch.cell)
        // A never-drawn prediction is cheaper to discard than a real pan-back hit.
        while(unused.isNotEmpty() && (cacheBytes+bytes>byteBudget || cache.size>=MAX_VISIBLE_CELLS)) {
            val cell=unused.first()
            unused.remove(cell)
            cacheBytes-=cache.remove(cell)!!.bitmap.allocationByteCount
        }
        // The planner charged the sum of all visible outputs. Never evict an already
        // accepted part of this view to make room for a later one.
        val previous=lastDrawn?.takeIf{grid?.patchOnly==true && PreviewExperiment.currentSchedule()}
        while(cacheBytes+bytes>byteBudget || cache.size>=MAX_VISIBLE_CELLS) {
            // Ties preserve the access-order map's LRU order. This scan is
            // bounded by MAX_VISIBLE_CELLS and never runs on the first draw.
            var victim:PixelRect?=null
            var best=Int.MAX_VALUE
            for((cell,value) in cache) {
                if(cell in pinned)continue
                val rank=if(previous==null)0 else panBackRank(value.coreRect,previous)
                if(rank<best){victim=cell;best=rank}
                if(best==0)break
            }
            cacheBytes-=cache.remove(checkNotNull(victim))!!.bitmap.allocationByteCount
        }
        cache[patch.cell]=tile
        cacheBytes+=bytes
        pinned+=patch.cell
        pending.remove(patch.cell)
    }

    private fun fail(error:Throwable?,message:String) {
        prefetch?.finish(DetailTimingTerminal.RETIRED,reason=DetailRetirementReason.PROVIDER_ERROR)
        lastFailure=error
        lastError=message
        viewportTiming?.finish(DetailTimingTerminal.FAILED,error?.let(::detailDiagnosticFailure))
        viewportTiming=null
        onChanged()
    }

    private fun pump(){
        if(closed || paused || lastError!=null || retry!=null)return
        val k=key ?: return
        val patches=plan
        if(patches!=null && measuredRevision!=viewportRevision) {
            measuredRevision=viewportRevision
            val first=provider.firstPresentationTiming()
            val up=provider.visibleGestureAtMs()?.takeUnless{it==lastMeasuredUp}
            val placement=if(first==null)null else provider.originalPrediction()?.let{hint->
                grid?.measurePrediction(hint,checkNotNull(demand))
            }
            viewportTiming=provider.startTiming()?.viewport(patches.size,pinned.size,first,up,viewportRevision,placement)
            if(viewportTiming!=null && up!=null)lastMeasuredUp=up
            viewportTiming?.increment(DetailNativeMetric.PREFETCH_USED,visiblePredictions)
        }
        if(flight!=null)return
        val patch=pending.values.firstOrNull() ?: return
        submit(k,patch,null)
    }

    private class RenderCall(val key:RenderKey,val patch:OriginalPatch,val timing:DetailTiming?) {
        val cancelled=RegionCancellation()
        // Main builds this bounded, immutable chain before handing it off.
        var next:RenderCall?=null
        fun cancelTail() {
            var call:RenderCall?=this
            while(call!=null) {
                call.cancelled.set(true)
                call=call.next
            }
        }
        val rect=patch.output
        val sample=rect.sampleRect(key)
        fun accepts(tile:TileResult)=tile.key==key && tile.coreRect==rect && tile.sampleRect==sample &&
            tile.quality==TileQuality.Exact && !tile.bitmap.isRecycled &&
            tile.bitmap.width==sample.width && tile.bitmap.height==sample.height &&
            tile.bitmap.config==Bitmap.Config.ARGB_8888 && tile.bitmap.allocationByteCount.toLong()==rect.outputBytes(key)
    }

    private fun rejected(error:Throwable?,message:String,required:Boolean,batch:Prefetch?) {
        val reason=error?.let(::detailDiagnosticFailure) ?: DetailDiagnosticFailure.INVALID_RESULT
        if(required && reason==DetailDiagnosticFailure.WORKER_BUSY && busyRetries<3) {
            viewportTiming?.increment(DetailNativeMetric.BUSY_RETRIES)
            busyRetries++
            retry=retryScope.launch(start=kotlinx.coroutines.CoroutineStart.LAZY) {
                // A publication tail may outlive every ordinary retry delay.
                // Await its release without spending retries or holding a worker.
                if(dev.filmroom.engine.ExportWorkAdmissions.prewarmBlocked) {
                    exportWaits++
                    viewportTiming.awaitExportForDetail()
                }
                val waiting=viewportTiming
                val start=SystemClock.elapsedRealtime()
                try {
                    // Do not burn all retries against one uninterrupted hold.
                    dev.filmroom.engine.NativeWorkReservations.awaitIdle()
                } finally {
                    waiting?.increment(DetailNativeMetric.WORKER_BUSY_MS,
                        (SystemClock.elapsedRealtime()-start).coerceIn(0,604_800_000L).toInt())
                }
                retry=null
                pump()
            }.also{main.post{it.start()}}
            return
        }
        val skip=reason==DetailDiagnosticFailure.WORKER_BUSY || reason==DetailDiagnosticFailure.MEMORY_ADMISSION ||
            reason==DetailDiagnosticFailure.MEMORY_PRESSURE || reason==DetailDiagnosticFailure.CANCELLED
        batch?.finish(if(skip)DetailTimingTerminal.CANCELLED else DetailTimingTerminal.FAILED,reason,when(reason) {
            DetailDiagnosticFailure.WORKER_BUSY->DetailRetirementReason.WORKER_BUSY
            DetailDiagnosticFailure.MEMORY_ADMISSION, DetailDiagnosticFailure.MEMORY_PRESSURE->DetailRetirementReason.RESOURCE_PRESSURE
            else->DetailRetirementReason.PROVIDER_ERROR
        })
        if(required || reason==DetailDiagnosticFailure.GPU_UNCERTAIN ||
            reason==DetailDiagnosticFailure.GPU_FAILED || reason==DetailDiagnosticFailure.ALLOCATION)fail(error,message)
    }

    private fun submit(k:RenderKey,patch:OriginalPatch,batch:Prefetch?) {
        val bytes=patch.output.outputBytes(k)
        if(bytes>byteBudget){fail(DetailUnavailable("BUDGET_EXCEEDED"),"Region bitmap budget");return}
        fun call(p:OriginalPatch)=RenderCall(k,p,provider.startTiming().also {
            if(plan!=null)it?.collectAsPatch()
        })
        val first=call(patch)
        // Only prepay outputs that fit *alongside* the existing cache. Do
        // not count future evictions. A stalled Main can never accumulate
        // more output than the display budget. Speculation stays one at a time.
        if(batch==null && grid?.patchOnly==true && pending.size>1) {
            var tail=first
            var room=byteBudget-cacheBytes-bytes
            var slots=MAX_VISIBLE_CELLS-cache.size-1
            for(candidate in pending.values) {
                if(candidate===patch)continue
                val size=candidate.output.outputBytes(k)
                if(slots<=0 || size>room)break
                val item=call(candidate)
                tail.next=item
                tail=item
                room-=size
                slots--
            }
        }
        queued=first.next
        token=first.cancelled
        flight=patch
        idleFlight=batch!=null
        fun abort(error:Throwable) {
            first.timing?.failed(error)
            queued?.cancelTail()
            flight=null;queued=null;idleFlight=false
            rejected(error,"Worker unavailable",batch==null,batch)
        }
        try {
            first.timing?.mark(DetailTimingPoint.RENDER_QUEUED)
            worker.execute {
                var current:RenderCall?=first
                while(current!=null)current=runCall(current,batch)
            }
        } catch(t:RuntimeException){abort(t)}catch(t:OutOfMemoryError){abort(t)}
    }

    /** One serial worker. Main alone validates and adopts in post order.
     * No extra worker or wait for Main between budgeted visible patches. */
    private fun runCall(call:RenderCall,batch:Prefetch?):RenderCall? {
        val k=call.key
        val patch=call.patch
        var result:TileResult?=null
        var error:Throwable?=null
        var accepted=false
        var spent=0L
        try {
            check(Looper.myLooper()!=Looper.getMainLooper())
            // Legacy providers still receive the cancellation callback and
            // acknowledge their request even if the worker was queued.
            if(!call.cancelled.get() || (batch==null && grid?.patchOnly!=true)) {
                val began=SystemClock.uptimeMillis()
                result=provider.renderTimed(k,call.rect,call.cancelled,call.timing)
                spent=(SystemClock.uptimeMillis()-began).coerceAtLeast(0L)
                accepted=call.accepts(result)
            }
        } catch(t:Exception){error=t}catch(t:LinkageError){error=t}catch(t:OutOfMemoryError){error=t}
        error?.let{call.timing?.failed(it)}
        val completed=result
        val failure=error
        val next=if(accepted && !call.cancelled.get())call.next else null
        // Only time dispatch when the predecessor has released the worker.
        // Its JNI time already belongs to CHAIN_MS and cannot also be queue time.
        next?.timing?.mark(DetailTimingPoint.RENDER_QUEUED)
        main.post {
            val promoted=batch!=null && !idleFlight && !call.cancelled.get()
            val required=batch==null || promoted
            idleFlight=false
            queued=next?.next
            flight=next?.patch
            if(next!=null)token=next.cancelled
            val valid=!closed && lastError==null && key==k && !call.cancelled.get() &&
                (if(required)pending[patch.cell]==patch else prefetch===batch)
            if(valid && accepted && completed!=null) {
                completed.diagnosticTiming?.mark(DetailTimingPoint.ADOPTED)
                if(!required)checkNotNull(batch).adopt(patch.cell,completed,spent)
                else {
                    busyRetries=0
                    if(!paused && grid?.patchOnly==true && batch==null) {
                        if(costRevision!=viewportRevision){costRevision=viewportRevision;costMs/=2}
                        costMs=maxOf(costMs,spent)
                    }
                    if(promoted) {
                        predictions++;adoptedPredictions++;visiblePredictions++
                        viewportTiming?.increment(DetailNativeMetric.PREFETCH_USED)
                    }
                    viewportTiming?.includePatch(completed.diagnosticTiming)
                    store(patch,completed)
                    onChanged()
                }
            } else {
                next?.cancelTail()
                call.timing?.finish(DetailTimingTerminal.STALE)
                completed?.bitmap?.takeUnless{it.isRecycled}?.recycle()
                // Cancellation of a stale result must not conceal a lost GPU.
                if(valid || (failure!=null && !closed && key==k))
                    rejected(failure,failure?.message ?: "Rejected region contract",valid && required,batch)
                else if(batch==null && !closed)onChanged()
            }
            pump()
        }
        return next
    }

    override fun close()=retire(DetailRetirementReason.CLOSED)
    internal fun retire(reason:DetailRetirementReason) {
        mainOnly()
        closed=true
        clearRetry()
        queued?.cancelTail()
        token.set(true)
        prefetch?.finish(DetailTimingTerminal.RETIRED,reason=reason)
        viewportTiming?.retiring(reason)
        viewportTiming?.finish(DetailTimingTerminal.RETIRED)
        viewportTiming=null
        cache.clear()
        unused.clear()
        pinned.clear()
        pending.clear()
        plan=null
        cacheBytes=0
        demand=null
        ownedWorker?.shutdown()
    }
}
