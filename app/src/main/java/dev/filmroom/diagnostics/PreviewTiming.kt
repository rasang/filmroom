package dev.filmroom.diagnostics

import android.os.SystemClock
import kotlinx.coroutines.*

/** Monotonic offsets from parameter callback (or scheduled request) entry, NOT hardware input or display timestamps. */
enum class PreviewTimingPoint { SCHEDULED, DEBOUNCE_END, RENDER_QUEUED, MUTEX_ACQUIRED, WORKER_STARTED, SOURCE_READY, ASSETS_START, ASSETS_READY, METER_READY, HANDLE_START, HANDLE_READY, PREPARED, RESERVATION_REQUESTED, JNI_ENTER, JNI_EXIT, COMPOSITION_START, ADOPTED, NEXT_DRAW }
enum class PreviewTimingTerminal { DRAW_CALLBACK, DRAW_NOT_OBSERVED, CANCELLED, FAILED, STALE_SOURCE, STALE_GENERATION, CACHE_ONLY }
enum class PreviewHandleState { COLD_HANDLE, WARM_HANDLE, CACHED, UNKNOWN }
enum class SliderFramePhase { MOVE, SAMPLED, RELEASE }

/** One gesture contains no coordinates, slider values, source IDs or UI labels.
 * The move index includes changes coalesced by the editor mailbox. */
internal class SliderGesture {
    val id=next.incrementAndGet()
    @Volatile var moves=0
        private set
    private var lastDraw:Long?=null
    fun moved(){if(moves<1_000_000)moves++}
    @Synchronized fun interval(drawnAt:Long):Long? {
        val previous=lastDraw
        if(previous==null || drawnAt>=previous)lastDraw=drawnAt
        return previous?.let{drawnAt-it}?.takeIf{it in 0..604_800_000L}
    }
    companion object { private val next=java.util.concurrent.atomic.AtomicLong() }
}
data class SliderFrame(val gesture:Long,val move:Int,val phase:SliderFramePhase,val intervalMs:Long?=null)

data class PreviewTimingSnapshot(val offsets:Map<PreviewTimingPoint,Long>,val terminal:PreviewTimingTerminal,val handle:PreviewHandleState,
                                 val renderOperation:Long?,val releaseToDrawMs:Long?=null,val slider:SliderFrame?=null) {
    fun fields():Map<String,Any> = buildMap {
        offsets.forEach { (k,v)->if(v in 0..604_800_000L)put("previewTiming"+k.name,v) }
        put("previewTimingTerminal",terminal.name);put("previewTimingHandle",handle.name)
        renderOperation?.takeIf{it>0}?.let{put("previewTimingOperation",it)}
        slider?.takeIf{it.gesture>0 && it.move in 1..1_000_000}?.let { frame->
            put("previewSliderGesture",frame.gesture)
            put("previewSliderMove",frame.move)
            put("previewSliderPhase",frame.phase.name)
            if(terminal==PreviewTimingTerminal.DRAW_CALLBACK && PreviewTimingPoint.NEXT_DRAW in offsets)
                frame.intervalMs?.takeIf{it in 0..604_800_000L}?.let{put("previewSliderFrameIntervalMs",it)}
        }
        if(terminal==PreviewTimingTerminal.DRAW_CALLBACK && PreviewTimingPoint.NEXT_DRAW in offsets)
            releaseToDrawMs?.takeIf{it in 0..604_800_000L}?.let{put("previewReleaseToDrawMs",it)}
    }
    companion object {
        fun parse(fields:Map<String,String>):PreviewTimingSnapshot? {
            val terminal=PreviewTimingTerminal.entries.firstOrNull{it.name==fields["previewTimingTerminal"]} ?: return null
            val handle=PreviewHandleState.entries.firstOrNull{it.name==fields["previewTimingHandle"]} ?: PreviewHandleState.UNKNOWN
            val offsets=PreviewTimingPoint.entries.mapNotNull { k->fields["previewTiming"+k.name]?.toLongOrNull()?.takeIf{it in 0..604_800_000L}?.let{k to it} }.toMap()
            val release=fields["previewReleaseToDrawMs"]?.toLongOrNull()?.takeIf {
                terminal==PreviewTimingTerminal.DRAW_CALLBACK && PreviewTimingPoint.NEXT_DRAW in offsets && it in 0..604_800_000L
            }
            val gesture=fields["previewSliderGesture"]?.toLongOrNull()?.takeIf{it>0}
            val move=fields["previewSliderMove"]?.toIntOrNull()?.takeIf{it in 1..1_000_000}
            val phase=SliderFramePhase.entries.firstOrNull{it.name==fields["previewSliderPhase"]}
            val interval=fields["previewSliderFrameIntervalMs"]?.toLongOrNull()?.takeIf {
                terminal==PreviewTimingTerminal.DRAW_CALLBACK && PreviewTimingPoint.NEXT_DRAW in offsets && it in 0..604_800_000L
            }
            val slider=if(gesture!=null && move!=null && phase!=null)SliderFrame(gesture,move,phase,interval) else null
            return PreviewTimingSnapshot(offsets,terminal,handle,fields["previewTimingOperation"]?.toLongOrNull()?.takeIf{it>0},release,slider)
        }
    }
}
/** One small in-memory accumulator per attempt; one bounded asynchronous terminal record.
 * Warm means engine handle reuse, not a guarantee of warm driver/shader/source caches.
 * NEXT_DRAW is a View draw callback, NEVER proof of compositor or panel presentation. */
class PreviewTiming(private val start:Long=SystemClock.elapsedRealtime(),private val now:()->Long={SystemClock.elapsedRealtime()}) {
    private val points=java.util.EnumMap<PreviewTimingPoint,Long>(PreviewTimingPoint::class.java)
    private var finished=false
    private var handle=PreviewHandleState.UNKNOWN
    private var operation:Long?=null
    private var releasedAt:Long?=null
    private var gesture:SliderGesture?=null
    private var frame:SliderFrame?=null
    @Synchronized internal fun sliderMoved(current:SliderGesture) {
        if(finished || current.moves==0 || releasedAt!=null)return
        gesture=current
        frame=SliderFrame(current.id,current.moves,SliderFramePhase.MOVE)
    }
    @Synchronized internal fun sliderSampled() {
        if(!finished && releasedAt==null)frame=frame?.copy(phase=SliderFramePhase.SAMPLED)
    }
    @Synchronized internal fun releaseBound(elapsedMs:Long,current:SliderGesture) {
        if(gesture===current && frame?.move==current.moves)sliderReleased(elapsedMs,current)
    }
    @Synchronized internal fun sliderReleased(elapsedMs:Long,current:SliderGesture?) {
        if(finished || (gesture!=null && gesture!==current) || frame?.phase==SliderFramePhase.SAMPLED)return
        if(current!=null && current.moves>0){
            gesture=current
            frame=SliderFrame(current.id,current.moves,SliderFramePhase.RELEASE)
        }
        sliderReleased(elapsedMs)
    }
    // A drag can end after QUICK starts or before its cached frame is reused.
    // Keep the original request origin intact in either case.
    @Synchronized fun sliderReleased(elapsedMs:Long){if(!finished && releasedAt==null)releasedAt=elapsedMs}
    @Synchronized fun mark(point:PreviewTimingPoint){if(!finished)points.putIfAbsent(point,(now()-start).coerceAtLeast(0))}
    @Synchronized fun handle(cold:Boolean){if(!finished)handle=if(cold)PreviewHandleState.COLD_HANDLE else PreviewHandleState.WARM_HANDLE}
    @Synchronized fun cached(){if(!finished)handle=PreviewHandleState.CACHED}
    @Synchronized fun operation(id:Long){if(!finished)operation=id}
    @Synchronized fun snapshot(terminal:PreviewTimingTerminal):PreviewTimingSnapshot? {
        if(finished)return null
        // A sampled drag frame may already be bound when its request drains.
        // Only its matching draw or the observation timeout can close it.
        if(points.containsKey(PreviewTimingPoint.ADOPTED) &&
            terminal!=PreviewTimingTerminal.DRAW_CALLBACK && terminal!=PreviewTimingTerminal.DRAW_NOT_OBSERVED)return null
        finished=true
        val release=if(terminal==PreviewTimingTerminal.DRAW_CALLBACK)releasedAt?.let { up ->
            points[PreviewTimingPoint.NEXT_DRAW]?.let { start+it-up }?.takeIf{it in 0..604_800_000L}
        } else null
        val interval=if(terminal==PreviewTimingTerminal.DRAW_CALLBACK)
            points[PreviewTimingPoint.NEXT_DRAW]?.let { gesture?.interval(start+it) } else null
        return PreviewTimingSnapshot(points.toMap(),terminal,handle,operation,release,frame?.copy(intervalMs=interval))
    }
    fun finish(context:PreviewDiagnosticContext,terminal:PreviewTimingTerminal,disposition:PreviewDisposition) {
        val data=snapshot(terminal) ?: return
        PreviewAdoptionDiagnostics.record(PreviewAdoptionRecord(context,disposition,disposition==PreviewDisposition.ADOPTED && data.renderOperation!=null,timing=data))
    }
    fun adopted(context:PreviewDiagnosticContext) {
        mark(PreviewTimingPoint.ADOPTED)
        scope.launch { delay(1000);finish(context,PreviewTimingTerminal.DRAW_NOT_OBSERVED,PreviewDisposition.ADOPTED) }
    }
    fun nextDraw(context:PreviewDiagnosticContext) {
        mark(PreviewTimingPoint.NEXT_DRAW)
        finish(context,PreviewTimingTerminal.DRAW_CALLBACK,PreviewDisposition.ADOPTED)
    }
    companion object { private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default) }
}
