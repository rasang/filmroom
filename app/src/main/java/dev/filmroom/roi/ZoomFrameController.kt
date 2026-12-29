package dev.filmroom.roi

import android.graphics.Bitmap
import dev.filmroom.engine.NativeMemoryPolicy
import dev.filmroom.io.PhotoLimits
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import kotlin.math.abs

/** Produces a full scientific frame, including the pre-imaging border and imprints when enabled.
 * Implementations own cancellation during dispatcher handoffs and must never return
 * a bitmap still being written by native code. They must keep source leases until JNI drains. */
interface ZoomFrameProvider : AutoCloseable {
    /** Optional cancellable input preparation only. Never render or publish here. */
    suspend fun prepareSource(photo:PhotoSource,revision:String) {}
    suspend fun render(photo:PhotoSource, parameters:EditorState, baseBitmap:Bitmap, edge:Int):Bitmap
    fun cancel()
    /** Drop decoded input and native stage leases after any pending read drains. */
    fun trimCaches() {}
}

/** Reject only tiers known to be redundant or impossible before entering the renderer. */
object ZoomFramePolicy {
    /** The engine returns a complete frame for pre-imaging, or a bare uncropped photo.
     * Post-imaging borders/crops/imprints are composed by the editor, not renderZoom;
     * they must keep their existing detail route until that composition is shared. */
    fun supportsPresentation(parameters:EditorState):Boolean = parameters.preImagingBorder ||
        (!parameters.filmBorder && parameters.activeIndependentBorder == null &&
            parameters.crop==dev.filmroom.model.CropSettings() && !parameters.imprint.enabled)
    fun usesWholeFrame(parameters:EditorState):Boolean = parameters.useGpu && supportsPresentation(parameters)
    const val FIRST_EDGE=2048
    const val MAX_EDGE=3072
    const val MIN_ZOOM=1.15
    fun target(zoom:Double, originalEdge:Int, baseEdge:Int):Int? {
        if(!zoom.isFinite() || zoom<MIN_ZOOM || originalEdge<=1536 || baseEdge<=0)return null
        val target=if(zoom>=2.0)MAX_EDGE else FIRST_EDGE
        return target.takeIf{it>baseEdge}
    }
    internal fun target(zoom:Double,photo:PhotoSource,parameters:EditorState,baseEdge:Int):Int? {
        val original=maxOf(photo.originalWidth,photo.originalHeight)
        val requested=target(zoom,original,baseEdge) ?: return null
        // Its aperture and rails need the actual pre-imaging snapshot on the worker.
        if(parameters.preImagingBorder)return requested
        if(original<=baseEdge)return null
        if(requested==FIRST_EDGE)return FIRST_EDGE
        if(original>FIRST_EDGE) {
            val grid=PhotoLimits.fit(photo.originalWidth,photo.originalHeight,MAX_EDGE)
            if(NativeMemoryPolicy.zoomFrameFloorFits(grid.width,grid.height,512,photo.linearFile!=null))return MAX_EDGE
        }
        return FIRST_EDGE.takeIf{it>baseEdge}
    }
    fun next(target:Int, readyEdge:Int, baseEdge:Int):Int? {
        if(readyEdge>=target)return null
        return if(readyEdge<FIRST_EDGE && baseEdge<FIRST_EDGE)FIRST_EDGE else target
    }
    /** Allow only one-pixel rounding of the same frame, not a different crop or stretched image. */
    fun matchesFrame(width:Int,height:Int,baseWidth:Int,baseHeight:Int,edge:Int):Boolean =
        width>0 && height>0 && baseWidth>0 && baseHeight>0 && maxOf(width,height)<=edge &&
            maxOf(width,height)>maxOf(baseWidth,baseHeight) &&
            abs(width.toLong()*baseHeight-height.toLong()*baseWidth)<=maxOf(width,height)+maxOf(baseWidth,baseHeight).toLong()
}

/** Main-confined owner for progressive, bounded full-frame zoom refinement.
 * Pan reuses a frame. A higher tier failure preserves the last valid frame. Retain
 * must account for the returned bitmap and may request eviction from any thread.
 * Caller must bind with eligible=false during editing, background export or comparison. */
class ZoomFrameController(
    private val provider:ZoomFrameProvider,
    private val scope:CoroutineScope,
    private val changed:()->Unit,
    private val retain:(Bitmap,()->Unit)->AutoCloseable,
    private val settleMillis:Long=250,
    private val refinementTimeoutMillis:Long=8_000,
    private val keepWarmMillis:Long=3_000,
) : AutoCloseable {
    private class Key(val photo:PhotoSource,val parameters:EditorState) {
        val revision:String=photo.previewSourceRevision()
        fun samePhoto(other:Key?)=other!=null && photo===other.photo && revision==other.revision
        fun same(other:Key?)=samePhoto(other) && parameters==other?.parameters
    }
    private var key:Key?=null
    private var base:Bitmap?=null
    private var allowed=false
    private var front=true
    private var coveredByPicker=false
    private var zoom=1.0
    private var moving=false
    private var closed=false
    private var generation=0L
    private var job:Job?=null
    private var preparation:Job?=null
    private var expiry:Job?=null
    private var cachesInUse=false
    private var started=false
    private var inFlight=0
    private var ready:Bitmap?=null
    private var readyKey:Key?=null
    private var readyEdge=0
    private var readyTier=0
    private var lease:AutoCloseable?=null
    private var failedEdge:Int?=null
    private var attemptEdge:Int?=null
    private var desired:Int?=null
    private var pressureBlocked=false
    val bitmap:Bitmap? get()=ready?.takeIf{!closed && front && allowed && zoom>=ZoomFramePolicy.MIN_ZOOM && key?.same(readyKey)==true && !it.isRecycled}
    val loading:Boolean get()=!closed && front && allowed && started
    val failed:Boolean get()=failedEdge!=null || pressureBlocked
    /** Retain ownership while cancelled JNI drains; only then may the ROI fallback start. */
    val ownsDetail:Boolean get()=!closed && front && allowed && desired!=null &&
        (bitmap!=null || !failed || inFlight>0)

    fun bind(photo:PhotoSource?,parameters:EditorState,baseBitmap:Bitmap?,eligible:Boolean,compareOriginal:Boolean=false,exporting:Boolean=false) {
        if(closed)return
        val next=photo?.let{Key(it,parameters)}
        val same=key?.same(next)==true
        val newSource=key!=null && key?.samePhoto(next)!=true
        if(!same)pressureBlocked=false
        val nextAllowed=eligible && !compareOriginal && !exporting && ZoomFramePolicy.usesWholeFrame(parameters) && baseBitmap?.isRecycled==false
        if(!same || (allowed && !nextAllowed)) {
            invalidate(clear=true)
        } else if(base!==baseBitmap) {
            // A replacement base may be a second delivery of the same render.
            // A full zoom frame is sampled from the original, never from the base.
            val current=ready
            val reusable=nextAllowed && current!=null && !current.isRecycled && next?.same(readyKey)==true &&
                ZoomFramePolicy.matchesFrame(current.width,current.height,baseBitmap!!.width,baseBitmap.height,readyTier)
            if(!reusable || attemptEdge!=null)invalidate(clear=!reusable,resetFailure=!reusable)
        }
        if(newSource || exporting)trimCaches()
        key=next;base=baseBitmap;allowed=nextAllowed
        demand()
    }
    fun viewport(zoom:Double,moving:Boolean=false) {
        if(closed)return
        // Do not stat the source on every pan. Recheck its revision once
        // before reviving a hidden frame, even if no editor rebind occurred.
        if(ready!=null && this.zoom<ZoomFramePolicy.MIN_ZOOM && zoom>=ZoomFramePolicy.MIN_ZOOM) {
            val source=key
            if(source!=null && source.revision!=source.photo.previewSourceRevision()) {
                invalidate(clear=true)
                trimCaches()
                key=Key(source.photo,source.parameters)
            }
        }
        this.zoom=zoom;this.moving=moving
        if(zoom.isFinite() && zoom<ZoomFramePolicy.MIN_ZOOM)pressureBlocked=false
        demand()
    }
    fun foreground(value:Boolean) {
        if(closed || front==value)return
        front=value
        if(value)pressureBlocked=false
        if(!value){invalidate(clear=true);trimCaches()}
        demand()
    }
    /** The picker folds over the current frame. Keep its evictable lease, but
     * yield outstanding work and don't start another tier until the fold ends. */
    fun setPickerCovered(value:Boolean) {
        if(closed || coveredByPicker==value)return
        coveredByPicker=value
        if(value)preparation?.cancel()
        if(value && job?.isActive==true)invalidate(clear=false,resetFailure=false)
        demand()
    }
    /** Explicit pressure retirement. The same request cannot immediately allocate again
     * from pan/rebind; leaving zoom, a new source/science key, or foreground reentry resets it. */
    fun releaseForPressure() {
        if(closed)return
        pressureBlocked=true
        invalidate(clear=true)
        trimCaches()
    }
    private fun demand() {
        val source=key;val input=base
        val target=if(!closed && front && allowed && source!=null && input!=null && !input.isRecycled)
            ZoomFramePolicy.target(zoom,source.photo,source.parameters,maxOf(input.width,input.height)) else null
        val previousDesired=desired
        desired=target
        if(previousDesired!=desired)changed()
        if(pressureBlocked)return
        if(target==null) {
            preparation?.cancel()
            if(front && allowed && zoom.isFinite() && zoom<ZoomFramePolicy.MIN_ZOOM && input?.isRecycled==false) {
                // Hide immediately, but allow a quick zoom-out / zoom-in to use
                // the same charged, evictable frame. Rebinds don't extend its life.
                if(attemptEdge!=null)invalidate(clear=false,resetFailure=ready==null)
                if(ready==null)failedEdge=null
                if(expiry==null && (ready!=null || cachesInUse)) {
                    val token=generation
                    expiry=scope.launch {
                        delay(keepWarmMillis)
                        if(token!=generation || closed || desired!=null)return@launch
                        expiry=null
                        invalidate(clear=true)
                        trimCaches()
                    }
                }
            } else if(attemptEdge!=null || ready!=null || failedEdge!=null)invalidate(clear=true)
            return
        }
        cancelExpiry()
        if((attemptEdge ?: 0)>target)invalidate(clear=false,resetFailure=false)
        if(coveredByPicker)return
        // Use the pinch and settle window for the first linear input only.
        // Platform bitmap decodes are not interruptible. Borders may request
        // a different grid. Do not displace a warmed higher tier or retry on pan.
        if(!cachesInUse && preparation?.isCompleted!=false && inFlight==0 &&
            source!!.photo.linearFile!=null && !source.parameters.preImagingBorder &&
            maxOf(input!!.width,input.height)<ZoomFramePolicy.FIRST_EDGE) {
            cachesInUse=true
            preparation=scope.launch {
                try {provider.prepareSource(source.photo,source.revision)}
                catch(cancelled:CancellationException){throw cancelled}
                catch(_:Exception){} // Optional miss. The settled render owns error handling.
                catch(_:LinkageError){}
                catch(_:OutOfMemoryError){}
            }
        }
        if(moving){if(attemptEdge!=null && !started)invalidate(clear=false,resetFailure=false);return}
        if(job?.isActive==true)return
        val edge=ZoomFramePolicy.next(target,readyTier,maxOf(input!!.width,input.height)) ?: return
        if(failedEdge==edge)return
        schedule(source!!,input,edge)
    }
    private fun schedule(request:Key,input:Bitmap,edge:Int) {
        val token=++generation
        val previous=job
        attemptEdge=edge
        job=scope.launch(start=CoroutineStart.UNDISPATCHED) {
            var produced:Bitmap?=null
            var tokenLease:AutoCloseable?=null
            var watchdog:Job?=null
            var enteredProvider=false
            try {
                // Preserve the drain chain even if this queued request is itself cancelled.
                withContext(NonCancellable){previous?.join()}
                delay(settleMillis)
                ensureActive()
                if(token!=generation || !request.same(key) || desired==null || moving)return@launch
                started=true;changed()
                // Refinement is optional. Stop an expensive tier rather than leave the
                // UI spinning forever. Cancellation does NOT release native ownership:
                // the provider and subsequent requests still wait for JNI to drain.
                val renderingJob=currentCoroutineContext().job
                watchdog=scope.launch {
                    delay(refinementTimeoutMillis)
                    if(token==generation && started) {
                        failedEdge=edge;started=false
                        preparation?.cancel()
                        provider.cancel()
                        renderingJob.cancel(CancellationException("Zoom refinement time budget exceeded"))
                        changed()
                    }
                }
                inFlight++;enteredProvider=true;cachesInUse=true
                val result=provider.render(request.photo,request.parameters,input,edge)
                produced=result
                ensureActive()
                if(token!=generation || !request.same(key) || desired==null)return@launch
                check(request.revision==request.photo.previewSourceRevision()){"Zoom source changed"}
                check(ZoomFramePolicy.matchesFrame(result.width,result.height,input.width,input.height,edge)){"Zoom frame geometry mismatch"}
                check(maxOf(result.width,result.height)>readyEdge){"Zoom frame did not improve sampling"}
                val evicted=java.util.concurrent.atomic.AtomicBoolean(false)
                tokenLease=retain(result){
                    evicted.set(true)
                    scope.launch {if(ready===result || token==generation)releaseForPressure()}
                }
                if(evicted.get())throw IllegalStateException("Zoom frame evicted during admission")
                ensureActive()
                if(token!=generation)return@launch
                clearReady()
                ready=result;readyKey=request;readyEdge=maxOf(result.width,result.height);readyTier=edge;lease=tokenLease
                produced=null;tokenLease=null;failedEdge=null
            } catch(t:CancellationException) {
                throw t
            } catch(_:Exception) {
                if(token==generation)failedEdge=edge
            } catch(_:OutOfMemoryError) {
                if(token==generation)failedEdge=edge
            } finally {
                watchdog?.cancel()
                if(enteredProvider)inFlight--
                tokenLease?.close()
                produced?.takeUnless{it.isRecycled}?.recycle()
                if(token==generation){started=false;job=null;attemptEdge=null;changed();demand()}
                else changed() // A retired native call may have held ROI ownership until now.
            }
        }
    }
    private fun invalidate(clear:Boolean,resetFailure:Boolean=true) {
        cancelExpiry()
        generation++
        if(job?.isActive==true){if(started)provider.cancel();job?.cancel()}
        // Keep the old job reference: the next request must join its native drain.
        started=false;attemptEdge=null
        if(resetFailure)failedEdge=null
        if(clear){preparation?.cancel();clearReady()}
        changed()
    }
    private fun cancelExpiry(){expiry?.cancel();expiry=null}
    private fun trimCaches() {
        if(!cachesInUse)return
        cachesInUse=false
        provider.trimCaches()
    }
    private fun clearReady() {
        val old=ready;val oldLease=lease
        ready=null;readyKey=null;readyEdge=0;readyTier=0;lease=null
        try{old?.takeUnless{it.isRecycled}?.recycle()}finally{oldLease?.close()}
    }
    override fun close() {
        if(closed)return
        closed=true;invalidate(clear=true)
        val retiring=job;job=null
        val reading=preparation;preparation=null
        // Lifecycle scope may already be cancelled. Wait for synchronous JNI to
        // drain off main before closing the independent provider.
        CoroutineScope(Dispatchers.Default).launch {try{retiring?.join();reading?.join()}finally{provider.close()}}
    }
}
