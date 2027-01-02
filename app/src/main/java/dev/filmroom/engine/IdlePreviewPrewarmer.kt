package dev.filmroom.engine

import android.content.*
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import dev.filmroom.model.EditorState
import dev.filmroom.diagnostics.SpectralPrewarmInfo
import dev.filmroom.diagnostics.SpectralPrewarmResult as Warm
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicLong

/** Only speculative work uses this check. A visible original patch always
 * retains its normal admission path. Missing OS state disables speculation. */
internal fun backgroundPreviewAllowed(context:Context):Boolean=runCatching {
    val power=context.applicationContext.getSystemService(PowerManager::class.java) ?: return@runCatching false
    !power.isPowerSaveMode && power.isInteractive && power.currentThermalStatus==PowerManager.THERMAL_STATUS_NONE
}.getOrDefault(false)

/** One bounded decode-overlap opportunity, never a timer/polling loop. A short
 * import gets no speculative work. This does not schedule QUICK or REFINED. */
internal class IdlePreviewPrewarmer(
    context:Context,
    private val scope:CoroutineScope,
    private val prepare:suspend (EditorState,()->Boolean)->String,
    private val cancelNative:()->Unit,
    private val interactiveIdle:()->Boolean,
) : AutoCloseable {
    private val app=context.applicationContext
    private val power=runCatching{app.getSystemService(Context.POWER_SERVICE) as? PowerManager}.getOrNull()
    private var job:Job?=null
    private val epoch=AtomicLong()
    @Volatile private var foreground=false
    @Volatile private var closed=false
    private var selected:EditorState?=null
    private var window:ImportPrewarmWindow?=null
    private var pending=false
    internal suspend fun <T> selectedDecode(work:suspend ()->T):T {
        val current=window ?: return work()
        return withContext(current){work()}
    }
    private var candidate=false
    private var listening=false
    private val receiver=object:BroadcastReceiver(){
        override fun onReceive(context:Context?,intent:Intent?){
            stop(if(intent?.action==Intent.ACTION_SCREEN_OFF)Warm.SCREEN_OFF else Warm.POWER_SAVE)
        }
    }
    private val memory=object:ComponentCallbacks2 {
        override fun onConfigurationChanged(configuration:Configuration)=Unit
        override fun onLowMemory(){stop(Warm.MEMORY_PRESSURE)}
        override fun onTrimMemory(level:Int){if(level>=ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)stop(Warm.MEMORY_PRESSURE)}
    }
    private val thermal=if(Build.VERSION.SDK_INT>=29)PowerManager.OnThermalStatusChangedListener { status -> if(status!=PowerManager.THERMAL_STATUS_NONE)stop(Warm.THERMAL) }else null
    fun setForeground(value:Boolean){
        if(value==foreground)return
        foreground=value
        if(!value){if(candidate)end(Warm.BACKGROUND)else stop(Warm.BACKGROUND)}
        else if(selected!=null)schedule()
    }
    fun begin(parameters:EditorState){
        end(Warm.SUPERSEDED)
        if(closed)return
        selected=parameters
        window=ImportPrewarmWindow()
        if(listen())schedule()else {
            selected=null;window=null
            IdlePrewarmMetrics.record(false,Warm.UNAVAILABLE)
        }
    }
    /** One explicit, stationary film-card press. A scroll, release or
     * dismissal cancels the opportunity without touching an import. */
    fun candidate(parameters:EditorState?) {
        if(candidate)end(if(parameters==null)Warm.PICKER_RELEASED else Warm.SUPERSEDED)
        if(parameters==null || closed || !foreground || selected!=null)return
        selected=parameters
        candidate=true
        if(listen())schedule()else {
            IdlePrewarmMetrics.record(true,Warm.UNAVAILABLE)
            end()
        }
    }
    fun end(reason:Warm=Warm.IMPORT_ENDED){
        stop(reason)
        selected=null;candidate=false;window=null
        unlisten()
    }
    private fun blocked():Warm?=try {
        val manager=power
        when {
            closed->Warm.CLOSED
            !foreground->Warm.BACKGROUND
            manager==null->Warm.UNAVAILABLE
            else->IdlePrewarmPolicy.blocked(foreground,manager.isPowerSaveMode,manager.isInteractive,
                if(Build.VERSION.SDK_INT>=29)manager.currentThermalStatus else 0,
                ExportWorkAdmissions.prewarmBlocked,!interactiveIdle(),closed)
        }
    }catch(_:Exception){Warm.UNAVAILABLE}
    private fun complete(reason:Warm) {
        if(!pending)return
        pending=false
        IdlePrewarmMetrics.record(candidate,reason)
    }
    private fun schedule(){
        stop(Warm.SUPERSEDED)
        val parameters=selected ?: return
        val token=epoch.get()
        pending=true
        job=scope.launch(window ?: EmptyCoroutineContext) {
            try {
                // Only a decode still in flight after two normal input deadlines.
                delay(if(candidate)48L else DECODE_QUIET_MS)
                if(token!=epoch.get())return@launch
                blocked()?.let { complete(it);return@launch }
                IdlePrewarmMetrics.attempts.incrementAndGet()
                val outcome=Warm.native(prepare(parameters){token==epoch.get() && blocked()==null})
                if(token==epoch.get())complete(if(outcome==Warm.CANCELLED)blocked() ?: outcome else outcome)
            } catch(cancelled:CancellationException){
                if(token==epoch.get())complete(Warm.CANCELLED)
                throw cancelled
            } catch(_:Exception){if(token==epoch.get())complete(Warm.FAILED)}
            catch(_:LinkageError){if(token==epoch.get())complete(Warm.UNAVAILABLE)}
            catch(_:OutOfMemoryError){if(token==epoch.get())complete(Warm.MEMORY_PRESSURE)}
        }
    }
    fun stop(reason:Warm=Warm.INTERACTIVE){
        epoch.incrementAndGet()
        complete(reason)
        if(job?.isActive==true)runCatching{cancelNative()}
        job?.cancel();job=null
    }
    private fun listen():Boolean {
        if(listening)return true
        listening=true
        return try {
        app.registerComponentCallbacks(memory)
        val filter=IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply{addAction(Intent.ACTION_SCREEN_OFF)}
        if(Build.VERSION.SDK_INT>=33)app.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED)else app.registerReceiver(receiver,filter)
        if(Build.VERSION.SDK_INT>=29 && thermal!=null)power?.addThermalStatusListener(thermal)
        true
        } catch(_:Exception){unlisten();false}
    }
    private fun unlisten(){
        if(!listening)return
        listening=false
        runCatching{app.unregisterComponentCallbacks(memory)}
        runCatching{app.unregisterReceiver(receiver)}
        val listener=thermal
        if(Build.VERSION.SDK_INT>=29 && listener!=null)runCatching{power?.removeThermalStatusListener(listener)}
    }
    override fun close(){closed=true;end(Warm.CLOSED)}
    companion object {const val DECODE_QUIET_MS=128L}
}

/** Process-local counts, no user/source/parameter identifiers. Native metrics
 * separately count fronts published, subsequently consumed and retired unused. */
internal object IdlePrewarmMetrics {
    val attempts=AtomicLong()
    val skipped=AtomicLong()
    @Volatile private var latest:SpectralPrewarmInfo?=null
    fun snapshot()=latest
    @Synchronized fun record(candidate:Boolean,reason:Warm) {
        if(!reason.success)skipped.incrementAndGet()
        val previous=latest
        latest=SpectralPrewarmInfo(previous?.firstImport ?: reason.takeUnless{candidate},
            reason,if(reason.success)previous?.lastMiss else reason)
    }
}

internal object IdlePrewarmPolicy {
    fun eligible(foreground:Boolean,powerSave:Boolean,interactive:Boolean,thermal:Int,exportActive:Boolean,interactiveBusy:Boolean,closed:Boolean)=
        blocked(foreground,powerSave,interactive,thermal,exportActive,interactiveBusy,closed)==null

    fun blocked(foreground:Boolean,powerSave:Boolean,interactive:Boolean,thermal:Int,exportActive:Boolean,interactiveBusy:Boolean,closed:Boolean)=when {
        closed->Warm.CLOSED
        !foreground->Warm.BACKGROUND
        powerSave->Warm.POWER_SAVE
        !interactive->Warm.SCREEN_OFF
        thermal!=0->Warm.THERMAL
        exportActive->Warm.EXPORT
        interactiveBusy->Warm.INTERACTIVE
        else->null
    }
}
