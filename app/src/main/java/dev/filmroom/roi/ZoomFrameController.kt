package dev.filmroom.roi

import android.graphics.Bitmap
import android.os.SystemClock
import dev.filmroom.diagnostics.DetailAttemptKind
import dev.filmroom.diagnostics.DetailTiming
import dev.filmroom.diagnostics.DetailTimingPoint
import dev.filmroom.diagnostics.DetailTimingSnapshot
import dev.filmroom.diagnostics.DetailTimingTerminal
import dev.filmroom.diagnostics.DetailDiagnostics
import dev.filmroom.diagnostics.DetailDiagnosticFailure
import dev.filmroom.diagnostics.DetailRetirementReason
import dev.filmroom.diagnostics.DetailNativeMetric
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.engine.ExportWorkAdmissions
import dev.filmroom.engine.EngineException
import dev.filmroom.engine.EngineFailure
import dev.filmroom.engine.NativeMemoryPolicy
import dev.filmroom.engine.NativeWorkUnavailable
import dev.filmroom.engine.ZoomWorkBusy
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
    /** Null keeps legacy providers on their own admission path. */
    suspend fun maximumZoomSample():dev.filmroom.diagnostics.DetailMemorySample?=null
    /** Cheap state query. A preparation attempt can lose an idle reservation. */
    fun zoomSourceReady(photo:PhotoSource,revision:String):Boolean=true
    suspend fun render(photo:PhotoSource, parameters:EditorState, baseBitmap:Bitmap, edge:Int, automatic:Boolean):Bitmap
    fun cancel()
    /** Drop decoded input and native stage leases after any pending read drains. */
    fun trimCaches() {}
    /** Await retirement of reconstructible zoom caches before opening original detail.
     * The controller retains the displayed bitmap separately throughout this handoff. */
    suspend fun retireForOriginalDetail() {}
    /** The reverse handoff also includes a cancelled open and any retained JNI lease. */
    suspend fun awaitDetailRetirement() {}
}

/** Reject only tiers known to be redundant or impossible before entering the renderer. */
object ZoomFramePolicy {
    /** Pre-imaged frames contain their own decorations. For an unframed
     * identity crop, PhotoView keeps any post-imaged stamps on the base.
     * No other crop or border may be replaced with a full-source frame. */
    fun supportsPresentation(parameters:EditorState, photo:PhotoSource?=null):Boolean {
        if(parameters.preImagingBorder)return true
        if(parameters.filmBorder || parameters.activeIndependentBorder!=null)return false
        return parameters.crop==dev.filmroom.model.CropSettings() ||
            (photo!=null && parameters.crop.isIdentity(photo.originalWidth, photo.originalHeight))
    }
    fun usesWholeFrame(parameters:EditorState, photo:PhotoSource?=null):Boolean =
        parameters.useGpu && supportsPresentation(parameters, photo)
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
            // Reject only an impossible tier here. The worker checks a fresh
            // device budget, live reservations and the real tile plan.
            if(NativeMemoryPolicy.zoomFrameFloorFits(grid.width,grid.height,NativeMemoryPolicy.MAX_ZOOM_BUDGET_MIB,photo.linearFile!=null))return MAX_EDGE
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
    private val idleUpgradeMillis:Long=650,
    // Only the view can validate the current bounds, crop snapshot and displayed base.
    private val directViewport:(PhotoSource,EditorState,Bitmap)->Boolean={_,_,_->false},
    // Only a sustained inward gesture on a matching linear preview can opt in.
    private val warmViewport:(PhotoSource,EditorState,Bitmap)->Boolean={_,_,_->false},
    private val recordFrame:((DetailTimingSnapshot)->Unit)?=null,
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
    private var parameterEditing=false
    private var fitEnabled=false
    private var busyRetries=0
    private var busyAttempts=0
    private var activeTiming:DetailTiming?=null
    private var zoom=1.0
    private var moving=false
    private var closed=false
    private var generation=0L
    private var job:Job?=null
    private var preparation:Job?=null
    private var sourceAttempts=0
    private var expiry:Job?=null
    private var cachesInUse=false
    private var started=false
    private var renderStartedAt=0L
    private var interruptedMaximumMillis=0L
    private var inFlight=0
    private var ready:Bitmap?=null
    private var awaitingDraw:DetailTiming?=null
    // A render return does not imply a draw. Attribute only the exact
    // adopted bitmap and release this one-shot clock on replacement.
    internal fun onFrameDrawn(drawn:Bitmap) {
        val timing=awaitingDraw ?: return
        if(interactionPaused || drawn!==bitmap)return
        awaitingDraw=null
        timing.drawn()
    }
    private var readyKey:Key?=null
    private var readyEdge=0
    private var readyTier=0
    private var lease:AutoCloseable?=null
    private var failedEdge:Int?=null
    private var firstFallbackAvailable=false
    private var fallbackGeneration:Long?=null
    private var attemptEdge:Int?=null
    private var desired:Int?=null
    private var pressureBlocked=false
    private var quietSince=SystemClock.uptimeMillis()
    private var fastInwardUntil=0L
    private var direct=false
    private var warmDeadline:Job?=null
    private var warmWindowSpent=false
    private var declined=false
    private var handingOff=false
    private var gpuUncertain=false
    internal val interactionPaused get()=coveredByPicker || parameterEditing
    internal val originalBase:Bitmap? get()=base?.takeIf{direct && !it.isRecycled && allowNativeDetail}
    /** Called on the main thread only by the still-current original session. */
    internal fun originalFailed(reason:DetailFailure) {
        if(closed)return
        if(reason==DetailFailure.GpuCompletionUncertain) {
            // Never probe around an unacknowledged GPU completion with another tier.
            gpuUncertain=true
            cancelWarmDeadline()
            direct=false
            preparation?.cancel()
            if(attemptEdge!=null)invalidate(clear=false,resetFailure=false) else changed()
            return
        }
        if(!direct)return
        cancelWarmDeadline()
        direct=false
        declined=true
        changed()
        demand()
    }
    private val zoomed get()=zoom.isFinite() && zoom>=ZoomFramePolicy.MIN_ZOOM
    private val fitView get()=fitEnabled && zoom.isFinite() && zoom>=1.0 && !zoomed
    val bitmap:Bitmap? get()=ready?.takeIf{!closed && front && allowed && (zoomed || fitView) && key?.same(readyKey)==true && !it.isRecycled}
    // A background upgrade must never turn the ordinary preview spinner back on.
    val loading:Boolean get()=!closed && front && allowed && started && zoomed
    val failed:Boolean get()=failedEdge!=null || pressureBlocked || gpuUncertain
    /** A real source region can overlay a settled whole frame or an explicitly
     * authorized refined base. Never race a queued or draining zoom render. */
    val allowNativeDetail:Boolean get() {
        val source=key ?: return false
        val target=desired ?: return false
        if(closed || !front || !allowed || interactionPaused || pressureBlocked || declined ||
            source.parameters.preImagingBorder || inFlight!=0 || attemptEdge!=null || handingOff)return false
        if(gpuUncertain)return false
        if(direct)return base?.isRecycled==false
        return zoom>=2.0 && (readyTier>=target || failedEdge==target) && bitmap!=null &&
            maxOf(source.photo.originalWidth,source.photo.originalHeight)>readyEdge
    }
    /** Only a settled memory refusal with an acknowledged handoff can authorize
     * hidden work on the first tier. Other failures still permit visible demand. */
    val allowFallbackWarmup:Boolean get()=fallbackGeneration==generation &&
        failedEdge==ZoomFramePolicy.MAX_EDGE && readyTier==ZoomFramePolicy.FIRST_EDGE &&
        readyEdge==ZoomFramePolicy.FIRST_EDGE && key?.photo?.linearFile!=null && allowNativeDetail
    /** Retain ownership while cancelled JNI drains; only then may the ROI fallback start. */
    val ownsDetail:Boolean get()=!closed && front && allowed && desired!=null &&
        (direct || bitmap!=null || !failed || inFlight>0 || gpuUncertain)

    fun bind(photo:PhotoSource?,parameters:EditorState,baseBitmap:Bitmap?,eligible:Boolean,compareOriginal:Boolean=false,exporting:Boolean=false,
             idleUpgrade:Boolean=true,viewportZoom:Double?=null,viewportMoving:Boolean=false) {
        if(closed)return
        val next=photo?.let{Key(it,parameters)}
        val same=key?.same(next)==true
        val newSource=key!=null && key?.samePhoto(next)!=true
        if(!same) {
            pressureBlocked=false
            declined=false
            warmWindowSpent=false
            fastInwardUntil=0L
            quietSince=SystemClock.uptimeMillis()
        }
        val nextAllowed=eligible && !compareOriginal && !exporting && ZoomFramePolicy.usesWholeFrame(parameters,photo) && baseBitmap?.isRecycled==false
        if(!same || (allowed && !nextAllowed)) {
            invalidate(clear=true,reason=when {
                newSource -> DetailRetirementReason.SOURCE_CHANGED
                !same -> DetailRetirementReason.SCIENCE_CHANGED
                exporting -> DetailRetirementReason.EXPORT
                compareOriginal -> DetailRetirementReason.COMPARING
                else -> DetailRetirementReason.ELIGIBILITY_CHANGED
            })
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
        // Never compete with QUICK or silently retry a failed 1536 admission.
        fitEnabled=idleUpgrade && nextAllowed &&
            maxOf(baseBitmap.width,baseBitmap.height) in NativeMemoryPolicy.REFINED_PREVIEW_EDGE until ZoomFramePolicy.FIRST_EDGE
        if(viewportZoom!=null)viewport(viewportZoom,viewportMoving) else demand()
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
        val wasZoomed=zoomed
        val wasDeep=this.zoom>=2.0
        val now=SystemClock.uptimeMillis()
        // A pinch crossing 1.15x rapidly can request a large source read one
        // frame before direct original takes the lane. Only hold the optional
        // read for a few frames. UP, reversal or stationary HD always wins.
        if(!moving || !this.moving || zoom<this.zoom)fastInwardUntil=0L
        else if(now-quietSince in 0L..64L && zoom>=this.zoom*1.10 && this.zoom<2.0)
            fastInwardUntil=now+56L
        if(moving || this.moving || this.zoom!=zoom)quietSince=now
        this.zoom=zoom;this.moving=moving
        if(wasZoomed!=zoomed) {
            // A real gesture can retry a deferred idle tier. A StateFlow rebind
            // at fit must never clear pressure or start a retry loop.
            pressureBlocked=false
            declined=false
            if(attemptEdge!=null && !started)invalidate(clear=false)
            failedEdge=null
            busyRetries=0
        } else if(!wasDeep && zoom>=2.0 && failedEdge==ZoomFramePolicy.MAX_EDGE) {
            // A new deep pinch can encounter more available RAM. A pan,
            // ordinary rebind or explicit pressure eviction cannot retry.
            failedEdge=null
            busyRetries=0
        }
        demand()
        if(wasDeep!=(zoom>=2.0) || wasZoomed!=zoomed)changed()
    }
    fun setParameterEditing(value:Boolean) {
        if(closed || parameterEditing==value)return
        parameterEditing=value
        quietSince=SystemClock.uptimeMillis()
        if(value) {
            preparation?.cancel()
            if(attemptEdge!=null)invalidate(clear=false,resetFailure=false,reason=DetailRetirementReason.INTERACTION)
        }
        demand()
        changed()
    }
    fun foreground(value:Boolean) {
        if(closed || front==value)return
        front=value
        if(value)pressureBlocked=false
        if(!value){invalidate(clear=true,reason=DetailRetirementReason.BACKGROUND);trimCaches()}
        demand()
    }
    /** The picker folds over the current frame. Keep its evictable lease, but
     * yield outstanding work and don't start another tier until the fold ends. */
    fun setPickerCovered(value:Boolean) {
        if(closed || coveredByPicker==value)return
        coveredByPicker=value
        if(value)preparation?.cancel()
        if(value && job?.isActive==true)invalidate(clear=false,resetFailure=false,reason=DetailRetirementReason.PICKER)
        demand()
        changed()
    }
    /** Explicit pressure retirement. The same request cannot immediately allocate again
     * from pan/rebind; leaving zoom, a new source/science key, or foreground reentry resets it. */
    fun releaseForPressure() {
        if(closed)return
        pressureBlocked=true
        invalidate(clear=true,reason=DetailRetirementReason.RESOURCE_PRESSURE)
        trimCaches()
    }
    internal val testRendering:Boolean get()=dev.filmroom.PreviewExperiment.running && started &&
        inFlight>0 && attemptEdge!=null && !handingOff && !closed && !resettingTestSession
    internal val testTargetEdge:Int? get()=desired.takeIf{dev.filmroom.PreviewExperiment.running}
    internal val testFailedEdge:Int? get()=failedEdge.takeIf{dev.filmroom.PreviewExperiment.running}
    internal val testStopped:Boolean get()=dev.filmroom.PreviewExperiment.running && !moving &&
        !resettingTestSession && !handingOff && inFlight==0 && attemptEdge==null && !interactionPaused &&
        (gpuUncertain || pressureBlocked || (failedEdge!=null && ready==null && !direct))
    internal val testSettledEdge:Int? get() {
        val target=desired ?: return null
        if(!dev.filmroom.PreviewExperiment.running || moving || direct || interactionPaused || gpuUncertain ||
            inFlight!=0 || attemptEdge!=null || handingOff || bitmap==null)return null
        return readyEdge.takeIf{readyTier>=target || failedEdge==target}
    }
    private var resettingTestSession=false
    /** Called at fit by the in-process benchmark. Keep the displayed base and
     * quarantine intact, drain the HD worker, its source and its refinement cache. */
    internal suspend fun resetTestSession() {
        check(dev.filmroom.PreviewExperiment.running && !closed && !zoomed && !resettingTestSession)
        resettingTestSession=true
        try {
            invalidate(clear=true)
            job?.join()
            preparation?.cancelAndJoin()
            check(!closed && !zoomed && inFlight==0 && !handingOff && !gpuUncertain)
            provider.retireForOriginalDetail()
            currentCoroutineContext().ensureActive()
            check(!closed && !zoomed && inFlight==0 && !handingOff && !gpuUncertain)
            cachesInUse=false
            sourceAttempts=0
            firstFallbackAvailable=false
            fallbackGeneration=null
            warmWindowSpent=false
            declined=false
            // A deliberate pressure trial can leave ownsDetail false at fit.
            // Lift only that latch, after the old native jobs have drained.
            pressureBlocked=false
            changed()
        } finally {
            resettingTestSession=false
        }
    }
    private fun demand() {
        if(resettingTestSession)return
        // An undrawn frame can stay resident while the picker or an edit
        // hides it. A later cache hit cannot represent its original wait.
        if(awaitingDraw!=null && (interactionPaused || bitmap==null)) {
            awaitingDraw?.retiring(when {
                coveredByPicker -> DetailRetirementReason.PICKER
                parameterEditing -> DetailRetirementReason.INTERACTION
                else -> DetailRetirementReason.ZOOM_OUT
            })
            awaitingDraw?.finish(DetailTimingTerminal.STALE)
            awaitingDraw=null
        }
        val source=key;val input=base
        val target=if(!closed && front && allowed && source!=null && input!=null && !input.isRecycled)
            ZoomFramePolicy.target(if(fitView)ZoomFramePolicy.MIN_ZOOM else zoom,source.photo,source.parameters,maxOf(input.width,input.height)) else null
        val previousDesired=desired
        desired=target
        if(previousDesired!=desired)changed()
        if(pressureBlocked || gpuUncertain)return
        if(target==null) {
            if(direct){cancelWarmDeadline();direct=false;changed()}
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
        if((attemptEdge ?: 0)>target)yieldToViewport()
        if(interactionPaused || !scope.isActive)return
        // The high-detail region and whole-frame tiers share one native lane.
        // Do not start new work or remove existing pixels for a moving pinch.
        if(direct && moving && zoom>=2.0)return
        if(handingOff)return
        // A refused or timed-out 2048 need not block a separately budgeted
        // visible patch on a later deep pinch. Keep the failed tier latched:
        // one settled handoff, no speculative work and no whole-frame retry.
        val fallback=failedEdge==ZoomFramePolicy.FIRST_EDGE && zoom>=ORIGINAL_MIN_ZOOM &&
            (direct || (firstFallbackAvailable && !moving && inFlight==0 && attemptEdge==null))
        val candidate=zoom>=2.0 && fitEnabled && !declined && (failedEdge==null || fallback) &&
            readyTier<target && !source!!.parameters.preImagingBorder && maxOf(input!!.width,input.height)==NativeMemoryPolicy.REFINED_PREVIEW_EDGE &&
            maxOf(source.photo.originalWidth,source.photo.originalHeight)>target
        val visible=candidate && zoom>=ORIGINAL_MIN_ZOOM && directViewport(source!!.photo,source.parameters,input!!)
        // An inward pinch can cross the entire prediction window in one frame.
        // A real, admissible original viewport should yield the same head start
        // on a linear source, even if the first HD frame is still rendering.
        val inward=visible && moving && started && !warmWindowSpent &&
            source!!.photo.linearFile!=null && warmViewport(source.photo,source.parameters,input!!)
        // A prediction without visible demand may interrupt only the second tier.
        val warm=candidate && !fallback && !visible && !warmWindowSpent && source!!.photo.linearFile!=null &&
            (moving || direct || readyTier==ZoomFramePolicy.FIRST_EDGE) &&
            (!started || (moving && attemptEdge==ZoomFramePolicy.MAX_EDGE)) &&
            warmViewport(source.photo,source.parameters,input!!)
        if(((visible && (!started || !moving || inward)) || warm) &&
            (direct || source!!.revision==source.photo.previewSourceRevision())) {
            // Retry only after JNI returns, preserving the displayed tier and its lease.
            if(attemptEdge!=null)yieldToViewport()
            if(inFlight>0 || handingOff)return
            if(!direct && (cachesInUse || preparation?.isCompleted==false)) {
                handoffToOriginal(speculative=warm)
                return
            }
            if(!direct){firstFallbackAvailable=false;direct=true;changed()}
            if(visible)cancelWarmDeadline()
            else if(!moving && warmDeadline==null) {
                // A 1536 underlay borrows only the existing gesture settle.
                // On 2048 allow one measured cold open plus a frame margin.
                // Pan/rebind cannot extend this window or starve stable HD.
                val wait=if(readyTier==ZoomFramePolicy.FIRST_EDGE)768L else
                    (settleMillis-(SystemClock.uptimeMillis()-quietSince)-16L).coerceAtLeast(1L)
                warmDeadline=scope.launch {
                    delay(wait)
                    warmDeadline=null
                    warmWindowSpent=true
                    demand()
                }
            }
            return
        }
        if(direct){cancelWarmDeadline();direct=false;changed()}
        // Use the pinch and settle window for the first linear input only.
        // Platform bitmap decodes are not interruptible. Borders may request
        // a different grid. Do not displace a warmed higher tier or retry on pan.
        val deferRead=moving && fitEnabled && SystemClock.uptimeMillis()<fastInwardUntil &&
            dev.filmroom.PreviewExperiment.scheduling() && !declined && source!!.photo.linearFile!=null &&
            maxOf(source.photo.originalWidth,source.photo.originalHeight)>ZoomFramePolicy.MAX_EDGE
        // A slow beginning to the same gesture may already have launched
        // an optional read before it accelerated past the HD tiers. Cancel
        // only the speculative read. Handoff still joins it before reuse.
        if(deferRead && dev.filmroom.PreviewExperiment.currentSchedule() &&
            inFlight==0 && attemptEdge==null && readyTier==0 && preparation?.isActive==true)
            preparation?.cancel()
        if(!deferRead && zoomed && readyTier<ZoomFramePolicy.FIRST_EDGE && preparation?.isCompleted!=false && inFlight==0 &&
            source!!.photo.linearFile!=null && !source.parameters.preImagingBorder &&
            maxOf(input!!.width,input.height)<ZoomFramePolicy.FIRST_EDGE && failedEdge==null &&
            (!cachesInUse || (!moving && sourceAttempts==1 && attemptEdge==null &&
                !provider.zoomSourceReady(source.photo,source.revision)))) {
            cachesInUse=true
            sourceAttempts++
            prepareLinearInput(source)
        }
        if(moving){if(attemptEdge!=null && !started)invalidate(clear=false,resetFailure=false);return}
        if(job?.isActive==true)return
        val edge=ZoomFramePolicy.next(target,readyTier,maxOf(input!!.width,input.height)) ?: return
        if(failedEdge==edge)return
        schedule(source!!,input,edge)
    }
    private fun prepareLinearInput(source:Key) {
        preparation=scope.launch {
            try {
                provider.awaitDetailRetirement()
                ensureActive()
                provider.prepareSource(source.photo,source.revision)
            }
            catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){} // Optional miss. The settled render owns error handling.
            catch(_:LinkageError){}
            catch(_:OutOfMemoryError){}
        }
    }
    private fun yieldToViewport() {
        // Charge only a real, interrupted render against the current 2048
        // underlay. A queued retry, slider, picker or pressure exit costs zero.
        if(started && fitEnabled && attemptEdge==ZoomFramePolicy.MAX_EDGE &&
            readyTier==ZoomFramePolicy.FIRST_EDGE) {
            interruptedMaximumMillis+=SystemClock.uptimeMillis()-renderStartedAt
        }
        invalidate(clear=false,resetFailure=false)
    }
    /** The speculative read and its passive reservation must drain before
     * original admission. A view change during that drain re-evaluates demand. */
    private fun handoffToOriginal(speculative:Boolean) {
        val token=++generation
        val previous=job
        handingOff=true
        val handoff=scope.launch(start=CoroutineStart.LAZY) {
            try {
                withContext(NonCancellable){previous?.join()}
                ensureActive()
                retireForOriginalDetail(token)
                if(token==generation && fallbackGeneration!=token) {
                    if(speculative)warmWindowSpent=true else declined=true
                }
            } finally {
                handingOff=false
                if(token==generation)job=null
                demand()
                changed()
            }
        }
        job=handoff
        handoff.start()
    }
    private fun schedule(request:Key,input:Bitmap,edge:Int) {
        val token=++generation
        val previous=job
        firstFallbackAvailable=false
        attemptEdge=edge
        val idle=fitView && busyRetries==0
        // Once pinches have already discarded an entire refinement's worth
        // of GPU time, require the ordinary idle interval for another 3072.
        // Never delay original demand or treat an interruption as a failure.
        val settle=if(edge==ZoomFramePolicy.MAX_EDGE && interruptedMaximumMillis>=refinementTimeoutMillis)
            maxOf(settleMillis,idleUpgradeMillis) else settleMillis
        job=scope.launch(start=CoroutineStart.UNDISPATCHED) {
            var produced:Bitmap?=null
            var tokenLease:AutoCloseable?=null
            var watchdog:Job?=null
            var enteredProvider=false
            var timing:DetailTiming?=null
            try {
                // Preserve the drain chain even if this queued request is itself cancelled.
                withContext(NonCancellable){previous?.join()}
                // Charge one quiet interval to the gesture, including time spent
                // draining the previous request and producing the first tier.
                // Always yield a frame for the intermediate bitmap.
                val quiet=when {
                    busyRetries!=0 -> (24L shl (busyRetries-1).coerceAtMost(2))
                    idle -> idleUpgradeMillis
                    else -> (settle-(SystemClock.uptimeMillis()-quietSince)).coerceAtLeast(16L)
                }
                // Spend only the last part of a stable fit interval preparing
                // 2K linear input. No platform decode, evictions or GPU work.
                val readLead=if(idle && quiet>=500L && edge==ZoomFramePolicy.FIRST_EDGE &&
                    request.photo.linearFile!=null && !request.parameters.preImagingBorder &&
                    sourceAttempts==0 && preparation?.isCompleted!=false)192L else 0L
                delay(quiet-readLead)
                if(readLead>0) {
                    if(token==generation && !moving && !interactionPaused && fitView &&
                        !provider.zoomSourceReady(request.photo,request.revision)) {
                        sourceAttempts++
                        cachesInUse=true
                        prepareLinearInput(request)
                    }
                    delay(readLead)
                }
                provider.awaitDetailRetirement()
                ensureActive()
                val observation=DetailTiming(DetailAttemptKind.WHOLE_FRAME,record=recordFrame ?: DetailDiagnostics.forRecipe(request.parameters))
                timing=observation
                activeTiming=observation
                observation.increment(DetailNativeMetric.REQUEST_EDGE,edge)
                observation.increment(DetailNativeMetric.BUSY_RETRIES,busyAttempts)
                // Never hold the render mutex, a source lease or a timeout
                // while waiting for QUICK, REFINED or a queue publication.
                if(ExportWorkAdmissions.prewarmBlocked)observation.awaitExportForDetail()
                val blockedAt=SystemClock.elapsedRealtime()
                try {
                    if(NativeWorkReservations.awaitIdle())busyRetries=0
                } finally {
                    observation.increment(DetailNativeMetric.WORKER_BUSY_MS,
                        (SystemClock.elapsedRealtime()-blockedAt).coerceIn(0L,604_800_000L).toInt())
                }
                ensureActive()
                if(token!=generation || !request.same(key) || desired==null || moving ||
                    parameterEditing || coveredByPicker || gpuUncertain)return@launch
                // Recheck after waiting for the foreground slot. Only a hard floor
                // miss can skip rendering. A decorated frame needs the worker grid.
                if(edge==ZoomFramePolicy.MAX_EDGE && !request.parameters.preImagingBorder) {
                    val sample=provider.maximumZoomSample()
                    ensureActive()
                    if(token!=generation || !request.same(key) || desired!=edge || moving ||
                        parameterEditing || coveredByPicker || gpuUncertain)return@launch
                    if(sample!=null) {
                        observation.admission(sample)
                        val grid=PhotoLimits.fit(request.photo.originalWidth,request.photo.originalHeight,edge)
                        if(sample.budgetMiB==0 || !NativeMemoryPolicy.zoomFrameFloorFits(grid.width,grid.height,
                                sample.budgetMiB,request.photo.linearFile!=null)) {
                            observation.frameSize(grid.width,grid.height)
                            observation.retiring(DetailRetirementReason.RESOURCE_PRESSURE)
                            observation.finish(DetailTimingTerminal.RETIRED,DetailDiagnosticFailure.MEMORY_BUDGET)
                            if(readyTier==ZoomFramePolicy.FIRST_EDGE && readyEdge==ZoomFramePolicy.FIRST_EDGE &&
                                request.same(readyKey) && bitmap!=null)retireForOriginalDetail(token)
                            if(token==generation)failedEdge=edge
                            return@launch
                        }
                    }
                }
                renderStartedAt=SystemClock.uptimeMillis()
                started=true;changed()
                // Refinement is optional. Stop an expensive tier rather than leave the
                // UI spinning forever. Cancellation does NOT release native ownership:
                // the provider and subsequent requests still wait for JNI to drain.
                val renderingJob=currentCoroutineContext().job
                watchdog=scope.launch {
                    delay(refinementTimeoutMillis)
                    if(token==generation && started) {
                        observation.retiring(DetailRetirementReason.TIMEOUT)
                        failedEdge=edge;started=false
                        preparation?.cancel()
                        provider.cancel()
                        renderingJob.cancel(CancellationException("Zoom refinement time budget exceeded"))
                        changed()
                    }
                }
                inFlight++;enteredProvider=true;cachesInUse=true
                val result=provider.render(request.photo,request.parameters,input,edge,automatic=fitView)
                produced=result
                observation.mark(DetailTimingPoint.RETURNED)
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
                produced=null;tokenLease=null;failedEdge=null;busyRetries=0;busyAttempts=0
                observation.frameSize(result.width,result.height)
                observation.mark(DetailTimingPoint.ADOPTED)
                awaitingDraw=observation
                timing=null
            } catch(_:ZoomWorkBusy) {
                timing?.retiring(DetailRetirementReason.WORKER_BUSY)
                timing?.finish(DetailTimingTerminal.CANCELLED,DetailDiagnosticFailure.WORKER_BUSY)
                // The preflight can race a real foreground admission. Retry
                // only twice without evidence that the ledger became idle.
                if(token==generation) {
                    busyAttempts++
                    if(++busyRetries>2)failedEdge=edge
                }
            } catch(t:CancellationException) {
                timing?.failed(t)
                // Only the watchdog latches this tier before cancellation.
                // The provider must have returned without a cleanup failure.
                if(token==generation && enteredProvider && edge==ZoomFramePolicy.FIRST_EDGE &&
                    failedEdge==edge && t.suppressed.isEmpty())firstFallbackAvailable=true
                throw t
            } catch(error:Exception) {
                if(token==generation && isActive)timing?.failed(error)
                if(error is EngineException && error.failure==EngineFailure.GPU_COMPLETION_UNCERTAIN)gpuUncertain=true
                val budgetRejected=error is NativeWorkUnavailable ||
                    (error is EngineException && error.failure==EngineFailure.BUDGET)
                if(token==generation && isActive && enteredProvider && budgetRejected && error.suppressed.isEmpty() &&
                    edge==ZoomFramePolicy.FIRST_EDGE)firstFallbackAvailable=true
                if(token==generation && isActive && budgetRejected && error.suppressed.isEmpty() &&
                    edge==ZoomFramePolicy.MAX_EDGE && desired==edge && !request.parameters.preImagingBorder &&
                    readyTier==ZoomFramePolicy.FIRST_EDGE && readyEdge==ZoomFramePolicy.FIRST_EDGE &&
                    request.same(readyKey) && bitmap!=null) {
                    watchdog?.cancel()
                    retireForOriginalDetail(token)
                }
                if(token==generation)failedEdge=edge
            } catch(_:OutOfMemoryError) {
                if(token==generation)failedEdge=edge
            } finally {
                watchdog?.cancel()
                if(token==generation)activeTiming=null
                if(enteredProvider)inFlight--
                timing?.finish(when {
                    token!=generation || !isActive -> DetailTimingTerminal.CANCELLED
                    else -> DetailTimingTerminal.FAILED
                })
                tokenLease?.close()
                produced?.takeUnless{it.isRecycled}?.recycle()
                if(token==generation){started=false;job=null;attemptEdge=null;changed();demand()}
                else {
                    changed()
                    if(enteredProvider && inFlight==0 && !closed && job===currentCoroutineContext()[Job])demand()
                }
            }
        }
    }
    private suspend fun retireForOriginalDetail(token:Long) {
        // This job stays in the drain chain until the read and native cache owners
        // have finished. A source switch cannot trim twice or start its own read
        // while the previous generation is still returning those leases.
        val reading=preparation
        sourceAttempts=0
        cachesInUse=false
        suspend fun releaseCaches()=try { provider.retireForOriginalDetail();true }
            catch(_:Exception){false}
            catch(_:LinkageError){false}
            catch(_:OutOfMemoryError){false}
        withContext(NonCancellable) {
            reading?.cancelAndJoin()
            val released=releaseCaches()
            if(!released) {
                // Invalidation during the handoff skipped trimCaches. Finish its
                // cleanup here, before any replacement job can enter the engine.
                cachesInUse=token==generation || closed || !releaseCaches()
            } else if(token==generation)fallbackGeneration=token
        }
    }
    private fun invalidate(clear:Boolean,resetFailure:Boolean=true,
                           reason:DetailRetirementReason=DetailRetirementReason.VIEWPORT_CHANGED) {
        activeTiming?.retiring(reason);activeTiming=null
        cancelExpiry()
        generation++
        if(job?.isActive==true){if(started)provider.cancel();job?.cancel()}
        // Keep the old job reference: the next request must join its native drain.
        started=false;attemptEdge=null;busyRetries=0;busyAttempts=0
        if(resetFailure)failedEdge=null
        if(clear){cancelWarmDeadline();direct=false;preparation?.cancel();clearReady(reason)}
        changed()
    }
    private fun cancelExpiry(){expiry?.cancel();expiry=null}
    private fun cancelWarmDeadline(){warmDeadline?.cancel();warmDeadline=null}
    private fun trimCaches() {
        if(!cachesInUse)return
        sourceAttempts=0
        cachesInUse=false
        provider.trimCaches()
    }
    private fun clearReady(reason:DetailRetirementReason=DetailRetirementReason.REPLACED) {
        val old=ready;val oldLease=lease
        awaitingDraw?.retiring(reason)
        awaitingDraw?.finish(DetailTimingTerminal.RETIRED)
        awaitingDraw=null
        interruptedMaximumMillis=0L
        ready=null;readyKey=null;readyEdge=0;readyTier=0;lease=null
        try{old?.takeUnless{it.isRecycled}?.recycle()}finally{oldLease?.close()}
    }
    override fun close() {
        if(closed)return
        closed=true;invalidate(clear=true,reason=DetailRetirementReason.CLOSED)
        val retiring=job;job=null
        val reading=preparation;preparation=null
        // Lifecycle scope may already be cancelled. Wait for synchronous JNI to
        // drain off main before closing the independent provider.
        CoroutineScope(Dispatchers.Default).launch {try{retiring?.join();reading?.join()}finally{provider.close()}}
    }
}
