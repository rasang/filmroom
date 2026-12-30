package dev.filmroom.roi

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import dev.filmroom.diagnostics.*
import dev.filmroom.engine.DetailUnavailable
import dev.filmroom.engine.OriginalRegionGrid
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
    private var plan:List<OriginalPatch>?=null
    private val pinned=mutableSetOf<PixelRect>()
    private val pending=LinkedHashMap<PixelRect,OriginalPatch>()
    private var viewportTiming:DetailTiming?=null
    private var measuredRevision=-1L
    private var paused=false
    private var closed=false
    private var flight:OriginalPatch?=null
    private var token=AtomicBoolean(false)
    var key:RenderKey?=null;private set
    var viewportRevision=0L;private set
    var cacheBytes=0L;private set
    var lastFailure:Throwable?=null;private set
    var lastError:String?=null;private set
    val runningCount get()=if(flight!=null)1 else 0
    private fun mainOnly(){check(Looper.myLooper()==Looper.getMainLooper())}
    val ready get()=hasDemand && pending.isEmpty() && lastError==null
    val hasDemand get()=demand!=null

    fun update(k:RenderKey,visible:PixelRect?) {
        mainOnly();check(!closed)
        val original=k.algorithmRevision==ORIGINAL_REGION_REVISION
        if(original)require(dev.filmroom.io.PhotoLimits.validSource(k.virtualFullWidth,k.virtualFullHeight))
        else require(maxOf(k.virtualFullWidth,k.virtualFullHeight)<=1536)
        visible?.let{require(it.left>=0 && it.top>=0 && it.right<=k.virtualFullWidth && it.bottom<=k.virtualFullHeight && it.width>0 && it.height>0)}
        val view=visible?.takeUnless{original && grid!=null && grid.cellCount(it)>MAX_VISIBLE_CELLS}
        if(k!=key || view!=demand) {
            viewportTiming?.finish(DetailTimingTerminal.STALE)
            viewportTiming=null
            lastError=null
            lastFailure=null
            if(k!=key) {
                token.set(true)
                cache.clear()
                cacheBytes=0
            }
            key=k
            demand=view
            viewportRevision++
            pending.clear()
            pinned.clear()
            plan=if(original && view!=null)grid?.plan(k,view,byteBudget){cache[it]?.coreRect} else null
            if(view!=null) {
                val patches=plan
                if(patches!=null) {
                    for(p in patches) {
                        if(cache[p.cell]?.coreRect==p.output)pinned+=p.cell
                        else pending[p.cell]=p
                    }
                } else {
                    val hit=cache.entries.firstOrNull{it.value.coreRect.covers(view)}?.key
                    if(hit!=null) {
                        cache[hit] // refresh recency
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

    fun setPaused(value:Boolean){mainOnly();if(closed)return;paused=value;if(!paused)pump()}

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
        val timing=viewportTiming ?: return
        timing.mark(DetailTimingPoint.FIRST_PATCH_DRAW)
        if(ready){timing.drawn();viewportTiming=null}
    }

    private fun store(patch:OriginalPatch,tile:TileResult) {
        val bytes=tile.bitmap.allocationByteCount.toLong()
        cache.remove(patch.cell)?.let{cacheBytes-=it.bitmap.allocationByteCount}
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
        val rect=patch.output
        val sample=rect.sampleRect(k)
        if(rect.outputBytes(k)>byteBudget){fail(DetailUnavailable("BUDGET_EXCEEDED"),"Region bitmap budget");return}
        val cancellation=AtomicBoolean(false)
        token=cancellation
        val timing=provider.startTiming()
        if(patches!=null)timing?.collectAsPatch()
        timing?.mark(DetailTimingPoint.RENDER_QUEUED)
        flight=patch
        try {worker.execute {
            var result:TileResult?=null
            var error:Throwable?=null
            try {
                check(Looper.myLooper()!=Looper.getMainLooper())
                result=provider.renderTimed(k,rect,{cancellation.get()},timing)
            } catch(t:Exception){error=t}catch(t:LinkageError){error=t}catch(t:OutOfMemoryError){error=t}
            error?.let{timing?.failed(it)}
            val completed=result
            val failure=error
            main.post {
                flight=null
                val valid=!closed && key==k && pending[patch.cell]==patch && !cancellation.get()
                val accepted=completed!=null && completed.key==k && completed.coreRect==rect && completed.sampleRect==sample && completed.quality==TileQuality.Exact &&
                    !completed.bitmap.isRecycled && completed.bitmap.width==sample.width && completed.bitmap.height==sample.height &&
                    completed.bitmap.config==Bitmap.Config.ARGB_8888 && completed.bitmap.allocationByteCount.toLong()==rect.outputBytes(k)
                if(valid && accepted) {
                    completed!!.diagnosticTiming?.mark(DetailTimingPoint.ADOPTED)
                    viewportTiming?.includePatch(completed.diagnosticTiming)
                    store(patch,completed)
                    onChanged()
                } else {
                    completed?.diagnosticTiming?.finish(DetailTimingTerminal.STALE)
                    completed?.bitmap?.takeUnless{it.isRecycled}?.recycle()
                    if(valid)fail(failure,failure?.message ?: "Rejected region contract")
                    else onChanged()
                }
                pump()
            }
        }} catch(t:RuntimeException){timing?.failed(t);flight=null;fail(t,"Worker unavailable")}
        catch(t:OutOfMemoryError){timing?.failed(t);flight=null;fail(t,"Worker memory")}
    }

    override fun close(){
        mainOnly()
        closed=true
        token.set(true)
        viewportTiming?.finish(DetailTimingTerminal.RETIRED)
        viewportTiming=null
        cache.clear()
        pinned.clear()
        pending.clear()
        plan=null
        cacheBytes=0
        demand=null
        ownedWorker?.shutdown()
    }
}
