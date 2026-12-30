package dev.filmroom.roi

import dev.filmroom.engine.*
import dev.filmroom.diagnostics.*
import kotlin.coroutines.EmptyCoroutineContext
import dev.filmroom.io.PhotoSource
import dev.filmroom.io.PhotoLimits
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*

internal const val ORIGINAL_REGION_REVISION="owned-roi-api-v4-original-export-optics"
private const val ORIGINAL_MIN_ZOOM=3.0
private const val STANDBY_SETTLE_MS=180L
private const val STANDBY_RETAIN_MS=6_000L

/** Predict the future center without changing the working grid, metering or visible demand.
 * A 2x viewport can be larger than the original output allowance. Keep the hint inside
 * it and leave room for both one-pixel sampling gutters even at an image edge. */
internal fun PixelRect.warmHint(zoom:Double):PixelRect {
    val scale=minOf(1.0,zoom/ORIGINAL_MIN_ZOOM,4094.0/width,4094.0/height,
        kotlin.math.sqrt(ORIGINAL_DETAIL_PIXELS.toDouble()/width/height))
    val w=((width*scale).toInt()-2).coerceIn(1,width)
    val h=((height*scale).toInt()-2).coerceIn(1,height)
    val x=left+width/2-w/2
    val y=top+height/2-h/2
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
    suspend fun open(source: PhotoSource, parameters: EditorState): EditorDetailSession
    suspend fun openLegacy(source:PhotoSource,parameters:EditorState):EditorDetailSession = open(source,parameters)
    suspend fun openOriginal(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect):EditorDetailSession =
        throw DetailUnavailable("UNSUPPORTED")
    /** Geometry-only warmup hint; never part of the immutable science key. */
    suspend fun openWithInitialRegion(source:PhotoSource,parameters:EditorState,initialRegion:PixelRect?):EditorDetailSession = open(source,parameters)
}
class RealEditorDetailProvider(private val provider: OwnedDetailProvider) : EditorDetailProvider {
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
    private var settlingRegion: PixelRect? = null
    private var openingStarted = false
    private var latestMoving = false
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
    private var warmAttempted=false
    private var expiry:Job?=null
    val displayingOriginalGrid get()=originalGrid && !standby && session!=null && allowed && foreground && !comparing
    private val retirementJobs=mutableListOf<Job>()
    val status:DetailStatus get() {
        if(!foreground || disposed)return DetailStatus(DetailPhase.Paused)
        if(comparing)return DetailStatus(DetailPhase.Comparing)
        if(!allowed || source==null)return DetailStatus(DetailPhase.WaitingForPreview)
        if(effectiveZoom()<1.15)return DetailStatus(DetailPhase.ZoomRequired)
        // A skipped speculative overlay leaves the already complete zoom frame visible.
        if(failedGeneration==generation) {
            if(originalGrid && fallbackReason!=DetailFailure.GpuCompletionUncertain)return DetailStatus(DetailPhase.Ready)
            return DetailStatus(DetailPhase.Fallback,failure=fallbackReason ?: DetailFailure.RenderFailed)
        }
        if(originalGrid && (standby || (session==null && opening==null)))return DetailStatus(DetailPhase.ZoomRequired)
        val active=session
        if(active!=null){
            val ready=scheduler?.drawableTiles()?.size ?: 0
            val phase=if(scheduler?.hasDemand==false || (scheduler?.ready==true && scheduler?.runningCount==0))DetailPhase.Ready else DetailPhase.Refining
            return DetailStatus(phase,active.key.virtualFullWidth,active.key.virtualFullHeight,ready)
        }
        return DetailStatus(if(openingStarted)DetailPhase.Preparing else DetailPhase.Settling)
    }
    val key get() = if(comparing || standby)null else session?.key
    val cacheBytes get() = scheduler?.cacheBytes ?: 0L
    val viewportRevision get() = scheduler?.viewportRevision ?: 0L
    fun bind(photo: PhotoSource?, params: EditorState, eligible: Boolean, compareOriginal:Boolean=false, originalGrid:Boolean=false) {
        if (disposed) return
        // Compare exactly the parameter representation sent to native. Imprint,
        // framing, crop and output preferences do not invalidate scientific work.
        val nextScience=if(parameters==params)science ?: params.json("preview",includePresentation=false) else params.json("preview",includePresentation=false)
        val scienceChanged=source !== photo || science != nextScience || this.originalGrid!=originalGrid
        if (scienceChanged || allowed != eligible) {
            if(scienceChanged){retryAttempts=0;forceLegacy=false;warmAttempted=false}
            retire(reason=when {source !== photo->DetailRetirementReason.SOURCE_CHANGED;scienceChanged->DetailRetirementReason.SCIENCE_CHANGED;else->DetailRetirementReason.ELIGIBILITY_CHANGED})
        }
        source=photo;parameters=params;science=nextScience;allowed=eligible
        comparing=compareOriginal;this.originalGrid=originalGrid
        demand(latestMoving);changed()
    }
    fun foreground(value: Boolean) {
        if (foreground == value || disposed) return
        foreground=value
        if(!value)latestMoving=false
        if (!value) retire(reason=DetailRetirementReason.BACKGROUND) else demand(false)
    }
    fun demand(moving: Boolean) {
        latestMoving=moving
        if (disposed) return
        if (!allowed || !foreground || source == null) {
            if (session != null || opening != null) retire(reason=DetailRetirementReason.ELIGIBILITY_CHANGED)
            return
        }
        val photo=source ?: return
        val zoom=effectiveZoom()
        val visible=if(originalGrid && !comparing && zoom>=ORIGINAL_MIN_ZOOM)initialRegion(photo) else null
        val hidden=originalGrid && visible==null
        if(hidden) {
            if(comparing || !zoom.isFinite() || zoom<2.0 || photo.linearFile==null || !warmUnderlay()) {
                if(session!=null || opening!=null)retire(reason=DetailRetirementReason.ZOOM_OUT)
                return
            }
            if(session!=null || openingStarted) {
                if(!standby) {
                    // Downgrading an already open visible context consumes the
                    // same one-shot allowance as an explicit speculative build.
                    warmAttempted=true
                    standby=true
                    firstPresentation?.finish(DetailTimingTerminal.RETIRED)
                    firstPresentation=null
                    scheduler?.let { s -> s.setPaused(true);s.key?.let { s.update(it,null) } }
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
                firstPresentation=DetailTiming(DetailAttemptKind.FIRST_PRESENTATION,context).apply {
                    mark(if(session!=null)DetailTimingPoint.WARM_READY else DetailTimingPoint.WARM_IN_PROGRESS)
                }
            }
        }
        if(effectiveZoom() < 1.15) {
            if(retainContextWhileEditing()) {
                // The full-source crop editor temporarily zooms out. Keep same-science ownership,
                // but admit no new tiles/context builds while that editor does not need detail.
                scheduler?.setPaused(true)
                if(!openingStarted){openingTiming?.retiring(DetailRetirementReason.ZOOM_OUT);opening?.cancel();opening=null;openingTiming=null}
            } else if(session!=null || opening!=null)retire(reason=DetailRetirementReason.ZOOM_OUT)
            return
        }
        if(comparing) {
            scheduler?.setPaused(true)
            // Keep an already-running same-key context build/result, but do not start work.
            if(!openingStarted){openingTiming?.retiring(DetailRetirementReason.COMPARING);opening?.cancel();opening=null;openingTiming=null}
            changed();return
        }
        scheduler?.let { active ->
            // A same-key rebind isn't a gesture. Avoid cancelling the stationary
            // prefetch timer. On motion pause before updating a changed rectangle.
            if(moving || !originalGrid)active.setPaused(true)
            active.key?.let { active.update(it,if(originalGrid)visible else visibleRegion(it)) }
            if(!moving)active.setPaused(false)
            return
        }
        // Once native context construction starts, same-key pans only update demand.
        // Cancel/restart the settle timer, never a valid in-progress build for viewport motion.
        if(opening != null && openingStarted) return
        // Repeated UI binds with the same science and visible demand do not
        // restart the existing settle timer. Motion or a changed rect still does.
        val requestedRegion=when {
            hidden -> initialRegion(photo,warm=true)?.warmHint(zoom)
            originalGrid -> visible
            else -> initialRegion(photo)
        }
        if(opening!=null && !moving && settlingRegion==requestedRegion &&
            (openingTiming?.kind==DetailAttemptKind.PREWARM)==hidden)return
        openingTiming?.retiring(DetailRetirementReason.MOTION);opening?.cancel(); opening=null;openingTiming=null
        if (moving || failedGeneration == generation || (hidden && requestedRegion==null)) return
        val params=parameters ?: return; val request=generation
        standby=hidden
        val timing=DetailTiming(if(hidden)DetailAttemptKind.PREWARM else DetailAttemptKind.OPEN)
        openingTiming=timing;settlingRegion=requestedRegion
        opening=scope.launch(timing) {
            var opened: EditorDetailSession? = null
            try {
                // The whole-frame owner has already settled and drained before this
                // original request. Keep a short quiet window after the final gesture.
                delay(when {
                    hidden -> STANDBY_SETTLE_MS
                    originalGrid -> minOf(settleMillis,48L)
                    else -> settleMillis
                })
                timing.mark(DetailTimingPoint.SETTLE_END)
                if(forceLegacy || originalGrid)while(!retirementReady()){retirementJobs.toList().forEach{it.join()}}
                ensureActive()
                if(hidden) {
                    if(!warmUnderlay() || !retryIdle())return@launch
                    warmAttempted=true
                }
                openingStarted=true;changed()
                // Resolve the current viewport after settling, on Main. This key
                // carries geometry only and is never published or used in a cache.
                val firstRegion=if(hidden)requestedRegion else initialRegion(photo)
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
                session=adopted; opened=null
                timing.finish(DetailTimingTerminal.OPEN_READY)
                if(!standby && firstPresentation==null)firstPresentation=timing.presentation()
                val created=DetailOutputScheduler(object:TileProvider {
                    override fun startTiming()=adopted.diagnosticContext?.let{DetailTiming(if(adopted.regionOutput)DetailAttemptKind.REGION else DetailAttemptKind.TILE,it)}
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
                created.update(adopted.key,if(standby)null else visibleRegion(adopted.key))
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
            catch(e: Exception) { openingFailed(timing,request,e) }
            catch(e: LinkageError) { openingFailed(timing,request,e) }
            catch(e: OutOfMemoryError) { openingFailed(timing,request,e) }
            finally { opened?.let(::closeOffMain); if(opening === currentCoroutineContext()[Job]) {opening=null;openingStarted=false;openingTiming=null} }
        }.also(timing::monitor)
    }
    private fun expireStandby() {
        expiry?.cancel()
        val request=generation
        expiry=scope.launch {
            delay(STANDBY_RETAIN_MS)
            if(request==generation && standby)retire(reason=DetailRetirementReason.ZOOM_OUT)
        }
    }
    private fun openingFailed(timing:DetailTiming,request:Long,error:Throwable) {
        timing.failed(error)
        if(request!=generation)return
        val failure=detailFailure(error)
        fallbackReason=failure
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
        val size=if(originalGrid) {
            if(!PhotoLimits.validSource(photo.originalWidth,photo.originalHeight) ||
                maxOf(photo.originalWidth,photo.originalHeight)<=1536)return null
            PhotoLimits.Dimensions(photo.originalWidth,photo.originalHeight)
        } else photo.outputSize(1536)
        val geometry=RenderKey("open-hint","open-hint","open-hint","open-hint","open-hint",size.width,size.height)
        val visible=visibleRegion(geometry)?.takeIf{it.left>=0 && it.top>=0 && it.right<=size.width && it.bottom<=size.height && it.width>0 && it.height>0} ?: return null
        if(originalGrid && !warm) {
            val sample=visible.sampleRect(geometry)
            if(!originalSampleFits(sample.width,sample.height))return null
        }
        return visible
    }
    fun onTileDrawn(output:DetailTiming?=null) {
        firstPresentation?.let{it.drawnOutput(output);it.drawn()}
        firstPresentation=null
        scheduler?.onTileDrawn()
    }
    fun forEachDrawable(draw: (TileResult)->Unit) { if(!comparing && !standby)scheduler?.forEachDrawable(draw) }
    fun releaseForPressure() { fallbackReason=DetailFailure.MemoryPressure;retire(resetFailure=false,reason=DetailRetirementReason.EXTERNAL_INVALIDATION) }
    private fun closeOffMain(value: EditorDetailSession) {
        retirementJobs.removeAll{it.isCompleted}
        retirementJobs+=retirement.launch { runCatching { try{value.close()}finally{value.awaitRetired()} } }
    }
    private fun retirementReady():Boolean {retirementJobs.removeAll{it.isCompleted};return retirementJobs.isEmpty()}
    private fun retire(resetFailure: Boolean = true,reason:DetailRetirementReason=DetailRetirementReason.PROVIDER_ERROR) {
        expiry?.cancel();expiry=null;standby=false
        openingTiming?.retiring(reason);openingTiming=null;settlingRegion=null
        firstPresentation?.retiring(reason)
        firstPresentation?.finish(DetailTimingTerminal.RETIRED);firstPresentation=null
        retryJob?.cancel();retryJob=null
        generation++
        val retiringOpen=opening
        retiringOpen?.cancel()
        if(retiringOpen!=null && !retiringOpen.isCompleted)retirementJobs+=retiringOpen
        opening=null;openingStarted=false
        scheduler?.close(); scheduler=null
        session?.let(::closeOffMain); session=null
        if(resetFailure) {failedGeneration=-1;fallbackReason=null} else failedGeneration=generation
        changed()
        if(!resetFailure)scheduleRecovery()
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
