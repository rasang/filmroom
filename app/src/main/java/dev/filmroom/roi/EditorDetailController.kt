package dev.filmroom.roi

import android.os.SystemClock
import dev.filmroom.engine.*
import dev.filmroom.diagnostics.*
import kotlin.coroutines.EmptyCoroutineContext
import dev.filmroom.io.PhotoSource
import dev.filmroom.io.PhotoLimits
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*

internal const val ORIGINAL_REGION_REVISION="owned-roi-api-v4-original-export-optics"
internal const val ORIGINAL_MIN_ZOOM=3.0

// Leave the original deadline alone for I/O, admission, or an old ready
// session. Only a recently finished native proof can need a few more frames.
internal fun firstDrawGraceMs(readyAt:Long?,now:Long,timeout:Long):Long {
    if(readyAt==null || readyAt>now || timeout<=0L)return 0L
    return (minOf(100L,timeout)-(now-readyAt)).coerceAtLeast(0L)
}
private const val STANDBY_SETTLE_MS=180L
private const val PINCH_PREPARE_MS=96L
private const val EARLY_PREPARE_MS=56L
private const val STANDBY_RETAIN_MS=6_000L
private const val INTERACTION_RETAIN_MS=2_000L

/** Shared by the view authorizing a refined underlay and the owner opening it.
 * Charge the actual on-screen footprint, including valid-image sampling gutters. */
internal fun originalVisibleRegion(photo:PhotoSource,warm:Boolean=false,
                                  visibleRegion:(RenderKey)->PixelRect?):PixelRect? {
    val w=photo.originalWidth
    val h=photo.originalHeight
    if(!PhotoLimits.validSource(w,h) || maxOf(w,h)<=1536)return null
    val geometry=RenderKey("open-hint","open-hint","open-hint","open-hint","open-hint",w,h)
    val visible=visibleRegion(geometry)?.takeIf{it.left>=0 && it.top>=0 && it.right<=w &&
        it.bottom<=h && it.width>0 && it.height>0} ?: return null
    val sample=visible.sampleRect(geometry)
    return visible.takeIf{warm || originalSampleFits(sample.width,sample.height)}
}

/** Ignore only a short dip from a sustained inward pinch. Check cumulative
 * travel from the peak so a series of tiny reverse steps cannot keep it alive. */
internal fun preserveInwardFocus(peak:Double,zoom:Double,elapsedMs:Long,dx:Double,dy:Double,tolerance:Double)=
    elapsedMs in 0L..80L && zoom>=peak*.985 && dx*dx+dy*dy<=tolerance*tolerance

/** Predict the future center without changing the working grid, metering or visible demand.
 * A 2x viewport can be larger than the original output allowance. Keep the hint inside
 * it and leave room for both one-pixel sampling gutters even at an image edge. */
internal fun PixelRect.warmHint(zoom:Double,focus:Pair<Double,Double>?=null):PixelRect {
    val largest=minOf(1.0,zoom/ORIGINAL_MIN_ZOOM,4094.0/width,4094.0/height,
        kotlin.math.sqrt(ORIGINAL_DETAIL_PIXELS.toDouble()/width/height))
    // Under a stationary pinch focus, center displacement is affine in
    // inverse zoom. Aim halfway between the earliest admissible view and
    // the 6x clamp. This halves the worst displacement of the old hint,
    // which always assumed the pinch stopped at the first eligible frame.
    val scale=(largest+minOf(largest,zoom/6.0))*.5
    val w=((width*scale).toInt()-2).coerceIn(1,width)
    val h=((height*scale).toInt()-2).coerceIn(1,height)
    // A further pinch around the same focal point shifts the visible center
    // towards that point. This hint affects the proof only, never the final grid.
    fun start(origin:Int,size:Int,span:Int,point:Double?):Int {
        val middle=origin+size/2
        val offset=if(point!=null && point.isFinite())((point-middle)*(1.0-scale)).toInt() else 0
        return (middle-span/2+offset).coerceIn(origin,origin+size-span)
    }
    val x=start(left,width,w,focus?.first)
    val y=start(top,height,h,focus?.second)
    return PixelRect(x,y,x+w,y+h)
}

/** Immutable source/parameter generation is independent of viewport revisions. */
interface EditorDetailSession : AutoCloseable {
    val key: RenderKey
    val regionOutput:Boolean get()=false
    val regionGrid:OriginalRegionGrid? get()=null
    val diagnosticContext:Long? get()=null
    fun onRetired(listener: () -> Unit) {}
    suspend fun awaitRetired() {}
    suspend fun tile(x: Int, y: Int): TileResult
    suspend fun region(rect:PixelRect,cancelled:()->Boolean):TileResult = throw UnsupportedOperationException("Region provider required")
}
fun interface EditorDetailProvider {
    fun prefetchAllowed():Boolean=true
    suspend fun open(source: PhotoSource, parameters: EditorState): EditorDetailSession
    suspend fun openLegacy(source:PhotoSource,parameters:EditorState):EditorDetailSession = open(source,parameters)
    suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession =
        throw DetailUnavailable("UNSUPPORTED")
    /** Geometry-only warmup hint; never part of the immutable science key. */
    suspend fun openWithInitialRegion(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect?):EditorDetailSession = open(source,parameters)
}
class RealEditorDetailProvider(private val provider: OwnedDetailProvider) : EditorDetailProvider {
    override fun prefetchAllowed()=provider.prefetchAllowed()
    override suspend fun open(source: PhotoSource, parameters: EditorState): EditorDetailSession {
        val preferRegion=withContext(Dispatchers.IO){provider.supportsRegions()}
        return openWithPolicy(source,parameters,preferRegion)
    }
    override suspend fun openLegacy(source:PhotoSource,parameters:EditorState):EditorDetailSession = openWithPolicy(source,parameters,false)
    override suspend fun openWithInitialRegion(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect?):EditorDetailSession {
        val preferRegion=withContext(Dispatchers.IO){provider.supportsRegions()}
        return openWithPolicy(source,parameters,preferRegion,initialRegion)
    }
    override suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession =
        openWithPolicy(source,parameters,true,initialRegion,originalGrid=true)
    private suspend fun openWithPolicy(source:PhotoSource,parameters:EditorState,preferRegion:Boolean,
        initialRegion:PixelRect?=null,originalGrid:Boolean=false):EditorDetailSession {
        val session = provider.open(source, parameters, 1536,preferRegion=preferRegion,initialRegion=initialRegion?.let{DetailRect(it.left,it.top,it.width,it.height)},
            originalGrid=originalGrid,preferPatches=originalGrid)
        try { return object : EditorDetailSession {
            override val regionOutput=session.regionOutput
            override val regionGrid=session.regionGrid
            override val diagnosticContext=session.diagnosticContext
            override val key = session.key.toRenderKey(regionOutput,originalGrid)
            override suspend fun tile(x: Int, y: Int): TileResult {
                val tile = session.tile(x,y)
                try { return TileResult(tile.key.toRenderKey(regionOutput,originalGrid), tile.core.toPixels(), tile.sample.toPixels(), tile.bitmap, TileQuality.Exact,tile.diagnosticTiming) }
                catch(t:Throwable) { if(!tile.bitmap.isRecycled)tile.bitmap.recycle();throw t }
            }
            override suspend fun region(rect:PixelRect,cancelled:()->Boolean):TileResult {
                val tile=session.region(DetailRect(rect.left,rect.top,rect.width,rect.height),cancelled)
                try{return TileResult(tile.key.toRenderKey(regionOutput,originalGrid),tile.core.toPixels(),tile.sample.toPixels(),tile.bitmap,TileQuality.Exact,tile.diagnosticTiming)}
                catch(t:Throwable){if(!tile.bitmap.isRecycled)tile.bitmap.recycle();throw t}
            }
            override fun onRetired(listener: () -> Unit) = session.setRetirementListener(listener)
            override suspend fun awaitRetired() = session.awaitRetired()
            override fun close() = session.close()
        } } catch(t:Throwable) {
            withContext(NonCancellable+Dispatchers.IO){session.close();session.awaitRetired()}
            throw t
        }
    }
}
private fun DetailKey.toRenderKey(region:Boolean,original:Boolean) = RenderKey(source,parameters,if(original)ORIGINAL_REGION_REVISION else if(region)"owned-roi-api-v2-visible-region-cap1536" else "owned-roi-api-v1-grid256-cap1536",data,mapping,width,height)
private fun DetailRect.toPixels() = PixelRect(x,y,x+width,y+height)

/** Main-confined editor owner. Native context creation and retirement never run on main.
 * No source replacement, export input, or global engine cancellation here.
 */
class EditorDetailController(
    private val provider: EditorDetailProvider,
    private val viewport: Viewport,
    private val changed: () -> Unit,
    private val settleMillis: Long = 180,
    private val visibleRegion: (RenderKey)->PixelRect? = { viewport.visibleRect(it) },
    private val effectiveZoom: ()->Double = { viewport.zoom },
    private val retainContextWhileEditing: ()->Boolean = { false },
    private val retryIdle: ()->Boolean = { NativeWorkReservations.detailRetryIdle() },
    private val retryDelays: List<Long> = listOf(5_000L,20_000L),
    private val warmUnderlay: ()->Boolean = { false },
    private val warmFocus: ()->Pair<Double,Double>? = { null },
    private val originalFailed: (DetailFailure)->Unit = {},
    private val firstDrawTimeoutMillis:Long=2_500,
    private val awaitIdle:suspend (Long)->Boolean={ NativeWorkReservations.awaitIdle(it) },
    private val visibleGesture:()->Long?={null},
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val retirement = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var source: PhotoSource? = null
    private var parameters: EditorState? = null
    private var science: String? = null
    private var allowed = false
    private var comparing = false
    private var foreground = true
    private var disposed = false
    private var generation = 0L
    private var opening: Job? = null
    private var openingTiming: DetailTiming? = null
    private var openingBuild:OriginalBuildProgress?=null
    private var settlingRegion: PixelRect? = null
    private var openingStarted = false
    private var latestMoving = false
    private var lastGestureEnd:Long?=null
    private var revision:String?=null
    private var direct=false
    private var firstDraw=false
    private var proofCompletedAt:Long?=null
    private var deadline:Job?=null
    private var openingWait:Job?=null
    private var suspended=false
    private var suspensionExpiry:Job?=null
    private var busyRetry:Job?=null
    private var busyAttempts=0
    private data class BusyOrigin(val requestedAt:Long,val workerMs:Long,val exportMs:Long)
    private var busyOrigin:BusyOrigin?=null
    private var session: EditorDetailSession? = null
    private var firstPresentation:DetailTiming?=null
    private var scheduler: DetailOutputScheduler? = null
    private var failedGeneration = -1L
    private var fallbackReason:DetailFailure?=null
    private var retryJob:Job?=null
    private var retryAttempts=0
    private var forceLegacy=false
    private var originalGrid=false
    // One original context owns both roles. Standby can hold a charge and the proof
    // tile, but can never draw, request visible work, or show a spinner.
    private var standby=false
    // Before adoption only an in-flight promotion has a presentation clock.
    // An ordinary open may also be hidden and promoted during a quick pinch.
    private val promotedWhileOpening get()=originalGrid && !standby && session==null && firstPresentation!=null
    // A whole-frame upgrade temporarily revokes eligibility. That is not a
    // new photo or a new scientific render and must not buy a second prewarm.
    private var warmedRevision:String?=null
    private var gpuUncertain=false
    private val warmAttempted get()=warmedRevision!=null && warmedRevision==revision
    // Do not use provider.prefetchAllowed() to renew a grant. It tests the
    // idle worker and would reject the very open we need to keep at UP.
    internal fun mayWarmOriginal()=standby || warmedRevision==null
    private var expiry:Job?=null
    val displayingOriginalGrid get()=originalGrid && !standby && !suspended && session!=null && allowed && foreground && !comparing
    private val retirementJobs=mutableListOf<Job>()
    val status:DetailStatus get() {
        if(!foreground || disposed || suspended)return DetailStatus(DetailPhase.Paused)
        if(comparing)return DetailStatus(DetailPhase.Comparing)
        if(gpuUncertain)return DetailStatus(DetailPhase.Fallback,failure=DetailFailure.GpuCompletionUncertain)
        if(!allowed || source==null)return DetailStatus(DetailPhase.WaitingForPreview)
        if(effectiveZoom()<1.15)return DetailStatus(DetailPhase.ZoomRequired)
        // A skipped speculative overlay leaves the already complete zoom frame visible.
        if(failedGeneration==generation) {
            if(originalGrid && fallbackReason!=DetailFailure.GpuCompletionUncertain)return DetailStatus(DetailPhase.Ready)
            return DetailStatus(DetailPhase.Fallback,failure=fallbackReason ?: DetailFailure.RenderFailed)
        }
        if(busyRetry!=null)return DetailStatus(DetailPhase.Settling)
        if(originalGrid && (standby || (session==null && opening==null)))return DetailStatus(DetailPhase.ZoomRequired)
        val active=session
        if(active!=null){
            val ready=scheduler?.drawableCount ?: 0
            val phase=if(scheduler?.hasDemand==false || (scheduler?.ready==true && scheduler?.runningCount==0))DetailPhase.Ready else DetailPhase.Refining
            return DetailStatus(phase,active.key.virtualFullWidth,active.key.virtualFullHeight,ready)
        }
        return DetailStatus(if(openingStarted)DetailPhase.Preparing else DetailPhase.Settling)
    }
    val key get() = if(comparing || standby || suspended)null else session?.key
    val cacheBytes get() = scheduler?.cacheBytes ?: 0L
    val viewportRevision get() = scheduler?.viewportRevision ?: 0L
    fun bind(photo: PhotoSource?, params: EditorState, eligible: Boolean, compareOriginal:Boolean=false, originalGrid:Boolean=false,
             directOriginal:Boolean=false,suspendPresentation:Boolean=false,moving:Boolean=latestMoving) {
        if (disposed) return
        // Compare exactly the parameter representation sent to native. Imprint,
        // framing, crop and output preferences do not invalidate scientific work.
        val nextScience=if(parameters==params)science ?: params.json("preview",includePresentation=false) else params.json("preview",includePresentation=false)
        val nextRevision=if(originalGrid)photo?.previewSourceRevision() else null
        val scienceChanged=source !== photo || science != nextScience || this.originalGrid!=originalGrid || revision!=nextRevision
        if (scienceChanged || allowed != eligible) {
            if(source!==photo || science!=nextScience ||
                (nextRevision!=null && nextRevision!=warmedRevision))warmedRevision=null
            if(scienceChanged){retryAttempts=0;busyAttempts=0;forceLegacy=false}
            retire(reason=when {source !== photo->DetailRetirementReason.SOURCE_CHANGED;scienceChanged->DetailRetirementReason.SCIENCE_CHANGED;else->DetailRetirementReason.ELIGIBILITY_CHANGED})
        }
        source=photo;parameters=params;science=nextScience;allowed=eligible
        comparing=compareOriginal;this.originalGrid=originalGrid;revision=nextRevision
        direct=originalGrid && directOriginal
        suspended=suspendPresentation && eligible && !compareOriginal
        if(!suspended){suspensionExpiry?.cancel();suspensionExpiry=null}
        demand(moving);changed()
    }
    fun foreground(value: Boolean) {
        if (foreground == value || disposed) return
        foreground=value
        if(!value)latestMoving=false
        if (!value) retire(reason=DetailRetirementReason.BACKGROUND) else demand(false)
    }
    private fun armFirstDrawDeadline() {
        if(direct && !latestMoving && !standby && !suspended && !comparing && !firstDraw &&
            openingWait?.isActive!=true && deadline==null && failedGeneration!=generation) {
            val request=generation
            deadline=scope.launch {
                var waits=scheduler?.exportWaits ?: 0L
                while(true) {
                    delay(firstDrawTimeoutMillis)
                    val count=scheduler?.exportWaits ?: 0L
                    if(count==waits)break
                    // Only an actual visible patch blocked by an export earns
                    // this wait. Its existing busy retry cap still applies.
                    waits=count
                    ExportWorkAdmissions.awaitQueueRelease()
                }
                // Never stack grace with the extension for a still-running
                // proof. Retirement always cancels this generation's deadline.
                if(openingStarted && openingBuild?.inNativeBuild==true)
                    delay(2*firstDrawTimeoutMillis)
                else delay(firstDrawGraceMs(openingBuild?.completedAt ?: proofCompletedAt,
                    SystemClock.uptimeMillis(),firstDrawTimeoutMillis))
                if(request==generation && direct && !firstDraw && !suspended && !latestMoving) {
                    fallbackReason=DetailFailure.RenderFailed
                    retire(resetFailure=false,reason=DetailRetirementReason.TIMEOUT)
                }
            }
        }
    }
    fun demand(moving: Boolean) {
        if(latestMoving && !moving)lastGestureEnd=SystemClock.uptimeMillis()
        latestMoving=moving
        if (disposed || gpuUncertain) return
        if(moving || suspended || !direct){deadline?.cancel();deadline=null}
        if (!allowed || !foreground || source == null) {
            if (session != null || opening != null) retire(reason=DetailRetirementReason.ELIGIBILITY_CHANGED)
            return
        }
        if(suspended) {
            // A control DOWN or picker can end without a science change. Yield
            // immediately but keep only an existing, evictable, paid session.
            if(opening!=null || busyRetry!=null)retire(reason=DetailRetirementReason.INTERACTION)
            scheduler?.yieldToInteraction()
            if(session!=null && suspensionExpiry==null) {
                val request=generation
                suspensionExpiry=scope.launch {
                    delay(INTERACTION_RETAIN_MS)
                    if(request==generation && suspended)retire(reason=DetailRetirementReason.INTERACTION)
                }
            }
            return
        }
        if(busyRetry!=null) {
            if(!moving && !comparing && effectiveZoom()>=ORIGINAL_MIN_ZOOM)return
            retire(reason=when {
                comparing -> DetailRetirementReason.COMPARING
                moving -> DetailRetirementReason.MOTION
                else -> DetailRetirementReason.ZOOM_OUT
            })
        }
        val photo=source ?: return
        val zoom=effectiveZoom()
        val visible=if(originalGrid && !comparing && zoom>=ORIGINAL_MIN_ZOOM)initialRegion(photo) else null
        // During the global pass, a valid release can still correct the proof.
        // Never reuse a tap from an old transform or steer on a prediction alone.
        openingBuild?.takeIf{openingStarted}?.let { progress ->
            if(!moving && visible!=null && visibleGesture()!=null && dev.filmroom.PreviewExperiment.scheduling())
                progress.target(visible.left+visible.width/2,visible.top+visible.height/2)
            else progress.retract()
        }
        // Below the visible threshold, only a separately qualified inward
        // pinch can borrow the idle lane. Its bounded hint never drives tiles.
        val pinchWarm=direct && moving && zoom>=2.0 && (visible!=null || warmUnderlay()) && photo.linearFile!=null &&
            session==null && !openingStarted && !warmAttempted && warmFocus()!=null
        val hidden=originalGrid && (visible==null || pinchWarm)
        if(hidden) {
            if(direct && moving && !comparing && !pinchWarm && session==null && !openingStarted) {
                scheduler?.setPaused(true)
                if(!openingStarted && opening!=null)retire(reason=DetailRetirementReason.MOTION)
                return
            }
            val hold=direct && moving && (session!=null || openingStarted)
            if(comparing || !zoom.isFinite() || zoom<2.0 || photo.linearFile==null || (!hold && !pinchWarm && !warmUnderlay())) {
                if(session!=null || opening!=null)retire(reason=DetailRetirementReason.ZOOM_OUT)
                return
            }
            if(session!=null || openingStarted) {
                if(!standby) {
                    // Downgrading an already open visible context consumes the
                    // same one-shot allowance as an explicit speculative build.
                    warmedRevision=revision
                    standby=true
                    firstPresentation?.retiring(DetailRetirementReason.ZOOM_OUT)
                    firstPresentation?.finish(DetailTimingTerminal.RETIRED)
                    firstPresentation=null
                    scheduler?.let { s -> s.setPaused(true,DetailRetirementReason.ZOOM_OUT);s.key?.let { s.update(it,null) } }
                    if(session!=null)expireStandby()
                }
                return
            }
            if(warmAttempted || failedGeneration==generation) {
                if(opening!=null)retire(reason=DetailRetirementReason.ZOOM_OUT)
                return
            }
        } else if(standby) {
            // A pinch that just crosses the threshold can still change center. The
            // in-flight full-grid preparation remains useful even if the proof moves.
            if(moving && (session!=null || openingStarted))return
            // A shifted view can cross more grid boundaries than the hint.
            // Give the normal planner one opportunity to pick a fitting shape.
            if(visible!=null && (session?.regionGrid?.cellCount(visible) ?: 0L)>MAX_VISIBLE_CELLS) {
                retire(reason=DetailRetirementReason.MOTION)
                demand(false)
                return
            }
            standby=false
            expiry?.cancel();expiry=null
            if(session!=null || openingStarted) {
                val context=session?.diagnosticContext ?: openingTiming?.context
                firstPresentation=DetailTiming(DetailAttemptKind.FIRST_PRESENTATION,context,record=DetailDiagnostics.forRecipe(parameters)).apply {
                    mark(if(session!=null)DetailTimingPoint.WARM_READY else DetailTimingPoint.WARM_IN_PROGRESS)
                }
            }
        }
        if(effectiveZoom() < 1.15) {
            if(retainContextWhileEditing()) {
                // The full-source crop editor temporarily zooms out. Keep same-science ownership,
                // but admit no new tiles/context builds while that editor does not need detail.
                scheduler?.setPaused(true,DetailRetirementReason.ZOOM_OUT)
                if(!openingStarted){openingTiming?.retiring(DetailRetirementReason.ZOOM_OUT);opening?.cancel();opening=null;openingTiming=null}
            } else if(session!=null || opening!=null)retire(reason=DetailRetirementReason.ZOOM_OUT)
            return
        }
        if(comparing) {
            scheduler?.setPaused(true,DetailRetirementReason.COMPARING)
            // Keep an already-running same-key context build/result, but do not start work.
            if(!openingStarted){openingTiming?.retiring(DetailRetirementReason.COMPARING);opening?.cancel();opening=null;openingTiming=null}
            changed();return
        }
        if(!hidden)armFirstDrawDeadline()
        scheduler?.let { active ->
            // A same-key rebind isn't a gesture. Avoid cancelling the stationary
            // prefetch timer. On motion pause before updating a changed rectangle.
            if(moving || !originalGrid)active.setPaused(true)
            active.key?.let { active.update(it,if(originalGrid)visible else visibleRegion(it)) }
            if(!moving && !missingDirectDemand(active))active.setPaused(false)
            return
        }
        // Once native context construction starts, same-key pans only update demand.
        // Cancel/restart the settle timer, never a valid in-progress build for viewport motion.
        if(opening != null && openingStarted) return
        // Repeated UI binds with the same science and visible demand do not
        // restart the existing settle timer. Motion or a changed rect still does.
        if(pinchWarm && opening!=null && openingTiming?.kind==DetailAttemptKind.PREWARM)return
        val requestedRegion=when {
            pinchWarm && visible!=null -> visible
            hidden -> initialRegion(photo,warm=true)?.warmHint(zoom,warmFocus())
            originalGrid -> visible
            else -> initialRegion(photo)
        }
        if(opening!=null && !moving && settlingRegion==requestedRegion &&
            (openingTiming?.kind==DetailAttemptKind.PREWARM)==hidden)return
        openingTiming?.retiring(DetailRetirementReason.MOTION);opening?.cancel(); opening=null;openingTiming=null
        if ((moving && !pinchWarm) || failedGeneration == generation || (hidden && requestedRegion==null)) return
        val params=parameters ?: return; val request=generation
        val requestedOriginal=originalGrid
        standby=hidden
        val origin=busyOrigin?.takeUnless{hidden}
        val recordDetail=DetailDiagnostics.forRecipe(params)
        val timing=DetailTiming(if(hidden)DetailAttemptKind.PREWARM else DetailAttemptKind.OPEN,
            started=origin?.requestedAt ?: SystemClock.elapsedRealtime(),record=recordDetail)
        origin?.let {
            timing.increment(DetailNativeMetric.BUSY_RETRIES,busyAttempts)
            timing.increment(DetailNativeMetric.WORKER_BUSY_MS,it.workerMs.coerceIn(0,604_800_000L).toInt())
            timing.increment(DetailNativeMetric.EXPORT_WAIT_MS,it.exportMs.coerceIn(0,604_800_000L).toInt())
        }
        openingTiming=timing;settlingRegion=requestedRegion
        val progress=if(originalGrid)OriginalBuildProgress() else null
        openingBuild=progress
        opening=scope.launch(timing + (progress ?: EmptyCoroutineContext)) {
            var opened: EditorDetailSession? = null
            try {
                // The whole-frame owner has already settled and drained before this
                // original request. Keep a short quiet window after the final gesture.
                delay(when {
                    hidden && direct && visible==null -> EARLY_PREPARE_MS
                    pinchWarm -> PINCH_PREPARE_MS
                    hidden -> STANDBY_SETTLE_MS
                    originalGrid -> {
                        // A validated UP already has a stable viewport. Count
                        // the native handoff toward one quiet display frame.
                        val up=if(direct)visibleGesture() else null
                        val elapsed=lastGestureEnd?.let{SystemClock.uptimeMillis()-it} ?: 0L
                        if(up!=null)(minOf(settleMillis,16L)-(SystemClock.elapsedRealtime()-up)).coerceAtLeast(1L)
                        else (minOf(settleMillis,48L)-elapsed).coerceAtLeast(1L)
                    }
                    else -> settleMillis
                })
                timing.mark(DetailTimingPoint.SETTLE_END)
                if(forceLegacy || originalGrid)awaitRetirement()
                ensureActive()
                if(originalGrid && !hidden && ExportWorkAdmissions.prewarmBlocked) {
                    // Do not start an expensive planner or spend the 2.5 s
                    // watchdog waiting for a much longer gallery publication.
                    // Motion, retirement or a new photo cancels this same job.
                    deadline?.cancel();deadline=null
                    val waiting=currentCoroutineContext()[Job]
                    openingWait=waiting
                    try { timing.awaitExportForDetail() }
                    finally { if(openingWait===waiting)openingWait=null }
                    ensureActive()
                    if(request!=generation || disposed || !foreground || !allowed || latestMoving ||
                        comparing || suspended || effectiveZoom()<ORIGINAL_MIN_ZOOM)return@launch
                }
                if(originalGrid && !hidden)armFirstDrawDeadline()
                if(hidden) {
                    if(!retryIdle() || !provider.prefetchAllowed())return@launch
                    if(pinchWarm) {
                        // UP can leave the same pending prediction in place.
                        // Retain its elapsed settle only with a valid underlay.
                        if(!direct || (!latestMoving && !warmUnderlay()) ||
                            warmFocus()==null || effectiveZoom()<2.0)return@launch
                    } else if(!warmUnderlay())return@launch
                }
                // Resolve the current viewport after settling, on Main. This key
                // carries geometry only and is never published or used in a cache.
                val firstRegion=when {
                    !hidden -> initialRegion(photo)
                    !pinchWarm -> requestedRegion
                    else -> {
                        val z=effectiveZoom()
                        val current=if(z>=ORIGINAL_MIN_ZOOM)initialRegion(photo) else null
                        current ?: if(warmUnderlay())initialRegion(photo,true)?.warmHint(z,warmFocus()) else null
                    }
                }
                if(originalGrid && firstRegion==null)return@launch
                if(hidden)warmedRevision=revision
                openingStarted=true;changed()
                opened=when {
                    originalGrid -> provider.openOriginal(photo,params,firstRegion ?: return@launch)
                    forceLegacy -> provider.openLegacy(photo,params)
                    else -> provider.openWithInitialRegion(photo,params,firstRegion)
                }
                ensureActive()
                if (disposed || request != generation || !foreground || !allowed) return@launch
                val adopted=opened
                if(originalGrid) {
                    require(adopted.regionOutput && adopted.key.algorithmRevision==ORIGINAL_REGION_REVISION &&
                        adopted.key.virtualFullWidth==photo.originalWidth && adopted.key.virtualFullHeight==photo.originalHeight)
                    if(promotedWhileOpening && initialRegion(photo)?.let { region ->
                        (adopted.regionGrid?.cellCount(region) ?: 0L)>MAX_VISIBLE_CELLS
                    }==true)throw DetailUnavailable("BUDGET_EXCEEDED")
                } else require(maxOf(adopted.key.virtualFullWidth,adopted.key.virtualFullHeight)<=1536)
                proofCompletedAt=progress?.completedAt
                session=adopted; opened=null;busyAttempts=0;busyOrigin=null
                timing.finish(DetailTimingTerminal.OPEN_READY)
                if(!standby && firstPresentation==null)firstPresentation=timing.presentation()
                val created=DetailOutputScheduler(object:TileProvider {
                    override fun prefetchAllowed()=provider.prefetchAllowed()
                    override fun firstPresentationTiming()=firstPresentation
                    override fun originalPrediction()=firstRegion
                    override fun visibleGestureAtMs()=if(originalGrid && !latestMoving && !standby &&
                        !suspended && foreground && allowed && !comparing)visibleGesture() else null
                    override fun startTiming()=adopted.diagnosticContext?.let{DetailTiming(if(adopted.regionOutput)DetailAttemptKind.REGION else DetailAttemptKind.TILE,it,record=recordDetail)}
                    override fun render(k:RenderKey,rect:PixelRect,cancelled:()->Boolean)=renderTimed(k,rect,cancelled,null)
                    override fun renderTimed(k:RenderKey,rect:PixelRect,cancelled:()->Boolean,timing:DetailTiming?):TileResult {
                        timing?.mark(DetailTimingPoint.WORKER_STARTED)
                        if (cancelled()) throw CancellationException("Retired detail")
                        check(k == adopted.key)
                        return runBlocking(timing ?: EmptyCoroutineContext) { if(adopted.regionOutput)adopted.region(rect,cancelled) else adopted.tile(rect.left/256,rect.top/256) }
                    }
                },regionOutput=adopted.regionOutput,originalGrid=originalGrid,grid=adopted.regionGrid,onChanged={
                    // A provider failure (including native pressure retirement) releases idle ownership.
                    if (scheduler?.lastError != null) {
                        val failure=scheduler?.lastFailure
                        if(!originalGrid && session?.regionOutput==true && failure is NativeWorkUnavailable)forceLegacy=true
                        fallbackReason=detailFailure(failure);failedGeneration=generation;retire(resetFailure=false,reason=DetailRetirementReason.PROVIDER_ERROR)
                    }
                    changed()
                })
                scheduler=created
                created.setPaused(standby || latestMoving || comparing || (effectiveZoom()<1.15 && retainContextWhileEditing()))
                created.update(adopted.key,when {
                    standby -> null
                    originalGrid -> initialRegion(photo)
                    else -> visibleRegion(adopted.key)
                })
                if(!standby && !latestMoving && missingDirectDemand(created))return@launch
                if(standby)expireStandby()
                adopted.onRetired {
                    scope.launch {
                        if(session === adopted) { fallbackReason=DetailFailure.MemoryPressure;retire(resetFailure=standby,reason=DetailRetirementReason.RESOURCE_PRESSURE) }
                    }
                }
                changed()
            } catch(c: CancellationException) {
                timing.failed(c)
                // An idle child (e.g. the JPEG stripe reader) can be preempted
                // while its owner remains active. Clear Preparing and permit a
                // bounded retry only for that still-current viewport.
                if(originalGrid && isActive && request==generation && opening===currentCoroutineContext()[Job]) {
                    fallbackReason=DetailFailure.MemoryPressure
                    retire(resetFailure=standby,reason=DetailRetirementReason.RESOURCE_PRESSURE)
                }
                throw c
            }
            catch(e: Exception) { openingFailed(timing,request,e,requestedOriginal) }
            catch(e: LinkageError) { openingFailed(timing,request,e,requestedOriginal) }
            catch(e: OutOfMemoryError) { openingFailed(timing,request,e,requestedOriginal) }
            finally { opened?.let(::closeOffMain); if(opening === currentCoroutineContext()[Job]) {opening=null;openingStarted=false;openingTiming=null;openingBuild=null} }
        }.also(timing::monitor)
    }
    private fun missingDirectDemand(active:DetailOutputScheduler):Boolean {
        if(!direct || scheduler!==active || active.hasDemand)return false
        // Even a valid pixel footprint can span more than MAX_VISIBLE_CELLS
        // after a pan or size change. An empty planner is not a sharp frame.
        fallbackReason=DetailFailure.MemoryBudget
        retire(resetFailure=false,reason=DetailRetirementReason.PROVIDER_ERROR)
        return true
    }
    private fun expireStandby() {
        expiry?.cancel()
        val request=generation
        expiry=scope.launch {
            delay(STANDBY_RETAIN_MS)
            if(request==generation && standby)retire(reason=DetailRetirementReason.ZOOM_OUT)
        }
    }
    private fun openingFailed(timing:DetailTiming,request:Long,error:Throwable,requestedOriginal:Boolean) {
        timing.failed(error)
        val failure=detailFailure(error)
        if(request!=generation) {
            // A cancelled build can report a lost fence while the next whole
            // frame is joining this job. Quarantine before releasing that
            // waiter. All ordinary failures belong to the old generation.
            if(requestedOriginal && failure==DetailFailure.GpuCompletionUncertain && !disposed && !gpuUncertain) {
                gpuUncertain=true
                retire(reason=DetailRetirementReason.PROVIDER_ERROR)
                originalFailed(failure)
            }
            return
        }
        fallbackReason=failure
        if(originalGrid && !standby && failure==DetailFailure.WorkerBusy && busyAttempts<2) {
            // One release is one retry opportunity. No lease or watchdog
            // is held while the worker or queue remains occupied. Preserve
            // the original visible start, including failed opens and waits.
            val previous=busyOrigin
            retire(reason=DetailRetirementReason.WORKER_BUSY)
            val token=generation
            val backoff=24L shl busyAttempts++
            busyRetry=scope.launch {
                delay(backoff)
                val queue=SystemClock.elapsedRealtime()
                ExportWorkAdmissions.awaitQueueRelease()
                val worker=SystemClock.elapsedRealtime()
                if(!awaitIdle(350L))NativeWorkReservations.awaitIdle()
                if(token!=generation || disposed)return@launch
                busyOrigin=BusyOrigin(timing.requestedAt,
                    (previous?.workerMs ?: 0L)+(SystemClock.elapsedRealtime()-worker),
                    (previous?.exportMs ?: 0L)+(worker-queue))
                busyRetry=null
                demand(latestMoving)
                changed()
            }
            return
        }
        // A speculative geometry/admission miss is not a failed user request.
        // A GPU with unknown completion remains quarantined even while hidden.
        val optional=standby && failure!=DetailFailure.GpuCompletionUncertain
        val retryVisible=promotedWhileOpening &&
            (failure==DetailFailure.MemoryAdmission || failure==DetailFailure.MemoryBudget ||
                failure==DetailFailure.Unsupported)
        retire(resetFailure=optional || retryVisible,reason=DetailRetirementReason.PROVIDER_ERROR)
        // Once promoted, a failed prediction must not blacklist the real,
        // often smaller region. Its normal OPEN can never take this branch.
        if(retryVisible)demand(latestMoving)
    }
    private fun initialRegion(photo:PhotoSource,warm:Boolean=false):PixelRect? {
        if(originalGrid)return originalVisibleRegion(photo,warm,visibleRegion)
        val size=photo.outputSize(1536)
        val geometry=RenderKey("open-hint","open-hint","open-hint","open-hint","open-hint",size.width,size.height)
        return visibleRegion(geometry)?.takeIf{it.left>=0 && it.top>=0 && it.right<=size.width && it.bottom<=size.height && it.width>0 && it.height>0}
    }
    fun onTileDrawn(output:DetailTiming?=null,tile:TileResult?=null) {
        if(originalGrid && (latestMoving || standby || suspended || comparing || !foreground || !allowed))return
        firstDraw=true
        deadline?.cancel();deadline=null
        firstPresentation?.let{it.drawnOutput(output);it.drawn()}
        firstPresentation=null
        scheduler?.onTileDrawn(tile)
    }
    fun onFrameDrawn(){scheduler?.onFrameDrawn()}
    fun forEachDrawable(draw: (TileResult)->Unit) { if(!comparing && !standby && !suspended)scheduler?.forEachDrawable(draw) }
    fun releaseForPressure() { fallbackReason=DetailFailure.MemoryPressure;retire(resetFailure=false,reason=DetailRetirementReason.EXTERNAL_INVALIDATION) }
    private fun closeOffMain(value: EditorDetailSession) {
        retirementJobs.removeAll{it.isCompleted}
        retirementJobs+=retirement.launch { runCatching { try{value.close()}finally{value.awaitRetired()} } }
    }
    private fun retirementReady():Boolean {retirementJobs.removeAll{it.isCompleted};return retirementJobs.isEmpty()}
    internal suspend fun resetTestSession() {
        // A crop, border or rounded preview aspect changes the effective
        // content scale even at fit. Reset checks the actual viewer transform.
        check(dev.filmroom.PreviewExperiment.running && !disposed && viewport.zoom==1.0)
        retire(reason=DetailRetirementReason.ZOOM_OUT)
        awaitRetirement()
        check(!gpuUncertain && !holdsNativeDetail)
        warmedRevision=null
        lastGestureEnd=null
        retryAttempts=0
        busyAttempts=0
    }
    internal val holdsNativeDetail get()=session!=null || openingStarted
    internal suspend fun awaitRetirement() {
        // A cancelled provider may still return a session, adding a close
        // while its original opening job is being joined.
        while(!retirementReady())retirementJobs.toList().forEach{it.join()}
    }
    private fun retire(resetFailure: Boolean = true,reason:DetailRetirementReason=DetailRetirementReason.PROVIDER_ERROR) {
        deadline?.cancel();deadline=null;firstDraw=false;proofCompletedAt=null
        suspensionExpiry?.cancel();suspensionExpiry=null
        busyRetry?.cancel();busyRetry=null
        if(reason!=DetailRetirementReason.WORKER_BUSY){busyOrigin=null;busyAttempts=0}
        expiry?.cancel();expiry=null;standby=false
        openingTiming?.retiring(reason);openingTiming=null;settlingRegion=null
        firstPresentation?.retiring(reason)
        firstPresentation?.finish(DetailTimingTerminal.RETIRED);firstPresentation=null
        retryJob?.cancel();retryJob=null
        generation++
        openingBuild?.retract()
        val retiringOpen=opening
        retiringOpen?.cancel()
        if(retiringOpen!=null && !retiringOpen.isCompleted)retirementJobs+=retiringOpen
        opening=null;openingStarted=false;openingBuild=null;openingWait=null
        scheduler?.retire(reason); scheduler=null
        session?.let(::closeOffMain); session=null
        if(resetFailure) {failedGeneration=-1;fallbackReason=null} else failedGeneration=generation
        changed()
        if(!resetFailure) {
            val failure=fallbackReason ?: DetailFailure.RenderFailed
            if(originalGrid && (direct || failure==DetailFailure.GpuCompletionUncertain)) {
                if(failure==DetailFailure.GpuCompletionUncertain)gpuUncertain=true
                // The ordinary overlay reports Ready on many errors because its
                // HD underlay is complete. A refined underlay must resume HD.
                // Avoid re-entering bind/retire inside a scheduler callback.
                val token=generation
                scope.launch {
                    yield()
                    if(!disposed && (failure==DetailFailure.GpuCompletionUncertain ||
                            (token==generation && allowed && foreground)) &&
                        reason!=DetailRetirementReason.EXTERNAL_INVALIDATION)originalFailed(failure)
                }
            } else scheduleRecovery()
        }
    }
    private fun scheduleRecovery() {
        if(disposed || retryAttempts>=retryDelays.size || fallbackReason !in setOf(DetailFailure.MemoryAdmission,DetailFailure.MemoryPressure))return
        val request=generation
        retryJob=scope.launch {
            delay(retryDelays[retryAttempts])
            // At most two attempts per science binding; movement does not replenish
            // this budget. Wait quietly up to two minutes for competing work.
            var waited=0L
            while(request==generation && !disposed && waited<120_000L){
                if(foreground && allowed && !comparing && !latestMoving && effectiveZoom()>=1.15 && retirementReady() && retryIdle()){
                    retryAttempts++;failedGeneration=-1;fallbackReason=null;retryJob=null
                    demand(false);changed();return@launch
                }
                delay(1_000L);waited+=1_000L
            }
            retryJob=null
        }
    }
    override fun close() { if(disposed)return; disposed=true; retire(reason=DetailRetirementReason.CLOSED); scope.cancel() }
}
