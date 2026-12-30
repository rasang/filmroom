package dev.filmroom.roi

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.filmroom.diagnostics.*
import dev.filmroom.engine.DetailUnavailable
import dev.filmroom.engine.OriginalRegionGrid
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val PREFETCH_IDLE_MS=250L
private const val PREFETCH_STEP_MS=16L
private const val PREFETCH_LIMIT_MS=900L
private const val PREFETCH_CELLS=8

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
    private var paused=false
    private var closed=false
    private var flight:OriginalPatch?=null
    private var token=AtomicBoolean(false)
    private var idleFlight=false
    private var prefetch:Prefetch?=null
    private var drawnRevision=-1L
    private var lastDrawn:PixelRect?=null
    private val unused=linkedSetOf<PixelRect>()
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
            prefetch?.finish(DetailTimingTerminal.STALE)
            viewportTiming?.finish(DetailTimingTerminal.STALE)
            viewportTiming=null
            lastError=null
            lastFailure=null
            if(k!=key) {
                alignedGrid=null
                previousGrid=null
                token.set(true)
                cache.clear()
                unused.clear()
                lastDrawn=null
                cacheBytes=0
            }
            key=k
            demand=view
            viewportRevision++
            pending.clear()
            pinned.clear()
            plan=if(original && view!=null) {
                selectGrid(k,view)
                gridFor(view)?.plan(k,view,byteBudget){cache[it]?.coreRect}
            } else null
            if(view!=null) {
                val patches=plan
                if(patches!=null) {
                    for(p in patches) {
                        unused.remove(p.cell) // This cell can now be drawn, including a clipped overlap.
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

    fun setPaused(value:Boolean){
        mainOnly()
        if(closed)return
        paused=value
        if(paused)prefetch?.finish(DetailTimingTerminal.CANCELLED)
        else if(alignOnResume)update(checkNotNull(key),demand)
        else pump()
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

    fun onTileDrawn() {
        viewportTiming?.mark(DetailTimingPoint.FIRST_PATCH_DRAW)
        if(!ready)return
        viewportTiming?.drawn()
        viewportTiming=null
        if(paused || closed || plan==null || drawnRevision==viewportRevision)return
        drawnRevision=viewportRevision
        val view=checkNotNull(demand)
        prefetch=Prefetch(checkNotNull(key),view,lastDrawn).also{main.postDelayed(it,PREFETCH_IDLE_MS)}
        lastDrawn=view
    }

    /** A single speculative batch after a complete Canvas draw. Each cell borrows
     * the same idle-only native reservation as a visible cell. Never enqueue a
     * second native call while the previous one, even if cancelled, is draining. */
    private inner class Prefetch(val k:RenderKey,val view:PixelRect,val previous:PixelRect?):Runnable {
        private val candidates=ArrayDeque<PixelRect>()
        private var started:Long?=null
        private var timing:DetailTiming?=null

        private fun select() {
            // Only replace unused predictions. Keep the real pan history intact.
            var spare=byteBudget-cacheBytes+unused.sumOf{it.outputBytes(k)}
            val limit=minOf(PREFETCH_CELLS,MAX_VISIBLE_CELLS-cache.size+unused.size)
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
            if(closed || paused || !ready || flight!=null || key!=k || drawnRevision!=viewportRevision) {
                finish(DetailTimingTerminal.STALE)
                return
            }
            val now=SystemClock.uptimeMillis()
            if(started==null) {
                started=now
                select()
                if(candidates.isNotEmpty())timing=provider.startTiming()?.prefetch()
            }
            if(candidates.isEmpty() || now-checkNotNull(started)>=PREFETCH_LIMIT_MS) {
                finish(DetailTimingTerminal.PREFETCH_READY)
                return
            }
            val cell=candidates.removeFirst()
            timing?.mark(DetailTimingPoint.RENDER_QUEUED)
            submit(k,OriginalPatch(cell,cell),this)
        }

        fun adopt(cell:PixelRect,tile:TileResult) {
            // No foreground mutation is possible without cancelling this batch.
            cache[cell]=tile
            unused+=cell
            cacheBytes+=tile.bitmap.allocationByteCount
            timing?.includePatch(tile.diagnosticTiming)
            if(candidates.isEmpty())finish(DetailTimingTerminal.PREFETCH_READY)
            else main.postDelayed(this,PREFETCH_STEP_MS)
        }

        fun finish(terminal:DetailTimingTerminal,failure:DetailDiagnosticFailure?=null) {
            if(prefetch!==this)return
            prefetch=null
            main.removeCallbacks(this)
            if(idleFlight)token.set(true)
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
        val entries=cache.entries.iterator()
        while(cacheBytes+bytes>byteBudget || cache.size>=MAX_VISIBLE_CELLS) {
            val entry=entries.next()
            if(entry.key in pinned)continue
            cacheBytes-=entry.value.bitmap.allocationByteCount
            entries.remove()
        }
        cache[patch.cell]=tile
        cacheBytes+=bytes
        pinned+=patch.cell
        pending.remove(patch.cell)
    }

    private fun fail(error:Throwable?,message:String) {
        prefetch?.finish(DetailTimingTerminal.RETIRED)
        lastFailure=error
        lastError=message
        viewportTiming?.finish(DetailTimingTerminal.FAILED,error?.let(::detailDiagnosticFailure))
        viewportTiming=null
        onChanged()
    }

    private fun pump(){
        if(closed || paused || lastError!=null)return
        val k=key ?: return
        val patches=plan
        if(patches!=null && measuredRevision!=viewportRevision) {
            measuredRevision=viewportRevision
            viewportTiming=provider.startTiming()?.viewport(patches.size,pinned.size)
        }
        if(flight!=null)return
        val patch=pending.values.firstOrNull() ?: return
        submit(k,patch,null)
    }

    private fun submit(k:RenderKey,patch:OriginalPatch,batch:Prefetch?) {
        val rect=patch.output
        val sample=rect.sampleRect(k)
        if(rect.outputBytes(k)>byteBudget){fail(DetailUnavailable("BUDGET_EXCEEDED"),"Region bitmap budget");return}
        val cancellation=AtomicBoolean(false)
        token=cancellation
        val timing=provider.startTiming()
        if(plan!=null)timing?.collectAsPatch()
        timing?.mark(DetailTimingPoint.RENDER_QUEUED)
        flight=patch
        idleFlight=batch!=null
        fun rejected(error:Throwable?,message:String) {
            val reason=error?.let(::detailDiagnosticFailure) ?: DetailDiagnosticFailure.INVALID_RESULT
            val skip=reason==DetailDiagnosticFailure.MEMORY_ADMISSION || reason==DetailDiagnosticFailure.MEMORY_PRESSURE ||
                reason==DetailDiagnosticFailure.CANCELLED
            batch?.finish(if(skip)DetailTimingTerminal.CANCELLED else DetailTimingTerminal.FAILED,reason)
            // Optional admission misses must not invalidate a complete view.
            if(batch==null || reason==DetailDiagnosticFailure.GPU_UNCERTAIN ||
                reason==DetailDiagnosticFailure.GPU_FAILED || reason==DetailDiagnosticFailure.ALLOCATION)fail(error,message)
        }
        try {worker.execute {
            var result:TileResult?=null
            var error:Throwable?=null
            try {
                check(Looper.myLooper()!=Looper.getMainLooper())
                if(batch==null || !cancellation.get())result=provider.renderTimed(k,rect,{cancellation.get()},timing)
            } catch(t:Exception){error=t}catch(t:LinkageError){error=t}catch(t:OutOfMemoryError){error=t}
            error?.let{timing?.failed(it)}
            val completed=result
            val failure=error
            main.post {
                flight=null
                idleFlight=false
                val valid=!closed && key==k && !cancellation.get() &&
                    (if(batch!=null)prefetch===batch else pending[patch.cell]==patch)
                val accepted=completed!=null && completed.key==k && completed.coreRect==rect && completed.sampleRect==sample && completed.quality==TileQuality.Exact &&
                    !completed.bitmap.isRecycled && completed.bitmap.width==sample.width && completed.bitmap.height==sample.height &&
                    completed.bitmap.config==Bitmap.Config.ARGB_8888 && completed.bitmap.allocationByteCount.toLong()==rect.outputBytes(k)
                if(valid && accepted) {
                    completed!!.diagnosticTiming?.mark(DetailTimingPoint.ADOPTED)
                    if(batch!=null)batch.adopt(patch.cell,completed)
                    else {
                        viewportTiming?.includePatch(completed.diagnosticTiming)
                        store(patch,completed)
                        onChanged()
                    }
                } else {
                    completed?.diagnosticTiming?.finish(DetailTimingTerminal.STALE)
                    completed?.bitmap?.takeUnless{it.isRecycled}?.recycle()
                    // A pan may have cancelled speculation after a fatal native
                    // failure was already reported. Never continue on a lost GPU.
                    if(valid || (batch!=null && failure!=null && !closed && key==k))
                        rejected(failure,failure?.message ?: "Rejected region contract")
                    else if(batch==null)onChanged()
                }
                pump()
            }
        }} catch(t:RuntimeException){timing?.failed(t);flight=null;idleFlight=false;rejected(t,"Worker unavailable")}
        catch(t:OutOfMemoryError){timing?.failed(t);flight=null;idleFlight=false;rejected(t,"Worker memory")}
    }

    override fun close(){
        mainOnly()
        closed=true
        token.set(true)
        prefetch?.finish(DetailTimingTerminal.RETIRED)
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
