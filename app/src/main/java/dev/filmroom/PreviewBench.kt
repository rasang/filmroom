package dev.filmroom

import android.app.AlertDialog
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock.elapsedRealtime
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import dev.filmroom.diagnostics.DetailTimingSnapshot
import dev.filmroom.engine.FilmEngine
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.roi.PreviewViewportEvents
import dev.filmroom.roi.ZoomFrameController
import dev.filmroom.ui.PhotoView
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONObject

/** Installed only on the separate QA application ID. No exported component,
 * receiver, network, gallery writer or access to the production preferences. */
internal class PreviewBench(
    private val activity:MainActivity,private val host:FrameLayout,
    private val model:EditorViewModel,private val photo:PhotoView,
    private val zoom:ZoomFrameController?,private val ready:()->Boolean
) {
    private val context=activity.applicationContext
    private val thermal=activity.getSystemService(PowerManager::class.java)
    private val report=File(context.cacheDir,"diagnostic-shares/Filmroom-Preview.txt")
    private val shield=FrameLayout(activity).apply { isClickable=true; isFocusable=true; keepScreenOn=true }
    private val button=Button(activity).apply {
        text="预览测速"
        textSize=12f
        setOnClickListener { if(!stop())menu() }
    }
    private var task:Job?=null
    private var exporting:FilmEngine?=null
    private var drawListener:((String,EditorState?,Long)->Unit)?=null
    private val results=linkedMapOf<String,MutableList<TrialSample>>()
    private var pending=StringBuilder()
    private val evidence=TrialEvidence()
    private var failures=0
    private var unmatched=0
    private var total=0
    private var done=0
    private var startedAt=0L
    private val paired=mutableMapOf<String,Int>()
    private val active get()=task?.isCompleted==false
    init {
        check(PreviewExperiment.available)
        val params=FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.END)
        params.topMargin=(activity.resources.displayMetrics.density*92).toInt()
        host.addView(button,params)
    }

    fun draw(kind:String,state:EditorState?) { drawListener?.invoke(kind,state,elapsedRealtime()) }
    fun stop():Boolean {
        if(!active)return false
        button.text="正在停止"
        task?.cancel()
        exporting?.cancel()
        return true
    }
    private fun menu() {
        val dialog=AlertDialog.Builder(activity).setTitle("原图预览测速")
            .setMessage("先导入一张原图并退出引导。同一进程内对照新旧预览路径，检查中心、整屏、高清、拖动和导出像素。请保持前台，点进度可停止。结果只保存在本机，不保存测试照片。\n\n完整对照约需几分钟，10 分钟后停止新增测试。长测额外对照 800T 35 mm、Tri-X 8 mm 和 800T 18.08 mm，最多 20 分钟。停止后仍需等待渲染释放。")
            .setPositiveButton("完整对照"){_,_->start(false)}
            .setNeutralButton("长测"){_,_->start(true)}
        if(report.isFile)dialog.setNegativeButton("分享上次报告"){_,_->share()}
        dialog.show()
    }
    private fun share() {
        if(!report.isFile)return
        val uri=FileProvider.getUriForFile(activity,activity.packageName+".diagnostics",report)
        val send=Intent(Intent.ACTION_SEND).apply {
            type="text/plain"
            putExtra(Intent.EXTRA_STREAM,uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(send,"分享测速报告"))
    }
    private fun start(longRun:Boolean) {
        val s=model.state.value
        val source=s.photo
        if(active || PreviewExperiment.running || !ready() || !s.canExport || s.previewRefining || s.compare ||
            source==null || maxOf(source.originalWidth,source.originalHeight)<=3072 || zoom==null) {
            Toast.makeText(activity,"请先导入长边超过 3072 的原图，退出引导并等待预览完成",Toast.LENGTH_LONG).show()
            return
        }
        val viewer=photo.viewerState()
        task=activity.lifecycleScope.launch {
            var restore:(()->Unit)?=null
            var outcome="已完成"
            var saved=false
            try {
                PreviewExperiment.begin()
                restore=model.beginPreviewTrial()
                shield.keepScreenOn=true
                host.addView(shield,FrameLayout.LayoutParams(-1,-1))
                button.bringToFront()
                button.text="准备中 · 点此停止"
                results.clear()
                paired.clear()
                total=PreviewTrial.attempts(longRun,source.linearFile==null)
                done=0
                startedAt=elapsedRealtime()
                failures=0
                unmatched=0
                pending=StringBuilder()
                line("Filmroom Preview Lab | base=428e8c6 | app=${BuildConfig.VERSION_NAME} sdk=${android.os.Build.VERSION.SDK_INT}")
                line("grid=${source.originalWidth}x${source.originalHeight} raw=${source.isRawSource} screen=${photo.width}x${photo.height} long=$longRun")
                line("A=${TrialArm.A.bits} F=${TrialArm.F.bits} cases=$total. All times ms. Cold = fresh optical session in existing process. Source decode/cache reported separately.")
                line("Both masks use this APK. They share the GPU backend, export fixes and timing code. No historical binary is timed.")
                line("No process restart. Screen ends at full VIEWPORT draw. P95 requires >=20 valid matched samples without missing draws. Export reads pre-encoding linear RGB.")
                flush(reset=true)
                saved=true
                delay(120)
                val limit=if(longRun)1_200_000L else 600_000L
                if(withTimeoutOrNull(limit){execute(source,s.parameters.profileCorrections,longRun);true}!=true) {
                    outcome="超时"
                    line("deadlineMs=$limit")
                    failures++
                }
            } catch(_:CancellationException) { outcome="已停止" }
              catch(e:Exception) { outcome="已中断";line("interrupted=${e.javaClass.simpleName}") }
              catch(e:LinkageError) { outcome="引擎不可用";line("linkage=${e.javaClass.simpleName}") }
            finally {
                // Remain in the same arm until even cancelled GPU calls have drained.
                withContext(NonCancellable) {
                    drawListener=null
                    PreviewViewportEvents.listener=null
                    photo.onTestHdDraw=null
                    photo.onTestOriginalFailure=null
                    if(restore!=null) {
                        runCatching{drain()}
                            .onFailure {line("drain=${it.javaClass.simpleName}");failures++}
                    }
                    if(PreviewExperiment.running)runCatching{PreviewExperiment.end()}
                    runCatching {
                        restore?.invoke()
                        if(!activity.isDestroyed && !activity.isFinishing && model.state.value.photo===source)
                            photo.restoreViewerState(viewer)
                    }.onFailure {line("restore=${it.javaClass.simpleName}");failures++}
                    if(saved) {
                        line("SUMMARY $outcome issues=$failures unmatchedPairs=$unmatched completed=$done/$total elapsedMs=${elapsedRealtime()-startedAt}")
                        results.forEach{(k,v)->line("$k paired=${paired[k] ?: 0} ${TrialStats.summary(v,paired[k]==v.size)}")}
                        saved=runCatching {flush()}.isSuccess
                    }
                    shield.keepScreenOn=false
                    host.removeView(shield)
                    button.text="预览测速"
                }
            }
            if(!activity.isDestroyed && !activity.isFinishing && activity.hasWindowFocus()) {
                val heavy=results.filterKeys{it.startsWith("F ${PreviewTrial.heavy.tag} cold ")}
                    .values.map{group->group.filter{it.good()}.mapNotNull{it.full}}.maxByOrNull{it.size}.orEmpty()
                val summary=if(heavy.isEmpty())"暂无有效冷开数据" else
                    "800T 18.08 黑柔，同温度和缓存状态最大组冷开整屏中位数 ${TrialStats.percentile(heavy,50)} ms，共 ${heavy.size} 次"
                val ui=AlertDialog.Builder(activity).setTitle("测速$outcome")
                    .setMessage("$summary\n异常记录 $failures 条，未配对 $unmatched 组。不同温度、缓存状态和失败项详见报告。")
                    .setNegativeButton("关闭",null)
                if(saved)ui.setPositiveButton("分享报告"){_,_->share()}
                ui.show()
            }
        }
    }

    private fun line(text:String){ pending.append(text).append('\n') }
    private suspend fun flush(reset:Boolean=false) {
        val text=pending.toString()
        withContext(Dispatchers.IO) {
            report.parentFile?.mkdirs()
            if(reset)report.writeText(text) else report.appendText(text)
        }
        pending.clear()
    }
    private suspend fun drain(coldSource:Boolean=false) {
        evidence.clear()
        try {photo.resetTestViewport(zoom,coldSource)} finally {model.drainPreviewTrial()}
    }
    private suspend fun select(arm:TrialArm,coldSource:Boolean=false) {
        drain(coldSource)
        currentCoroutineContext().ensureActive()
        check(ready())
        PreviewExperiment.select(arm)
    }
    private suspend fun settle(p:EditorState,apply:Boolean=true):Long {
        val start=elapsedRealtime()
        if(apply)model.parameters(p)
        withTimeout(45000) {
            do {
                delay(24)
                val s=model.state.value
                check(s.editable && s.parameters==p)
            } while(!s.canExport || s.previewRefining)
        }
        delay(50)
        return elapsedRealtime()-start
    }

    private suspend fun cool() {
        val start=elapsedRealtime()
        while((thermal?.currentThermalStatus ?: 0)>=PowerManager.THERMAL_STATUS_SEVERE) {
            if(elapsedRealtime()-start>120000)error("thermal")
            button.text="降温中 · 点此停止"
            delay(2000)
        }
        if(elapsedRealtime()-start>=2000)line("thermalPauseMs=${elapsedRealtime()-start}")
    }
    private suspend fun attempt(label:String,block:suspend ()->Unit) {
        cool()
        val eta=TrialStats.remainingSeconds(elapsedRealtime()-startedAt,done,total)
        button.text="${done+1}/$total · "+(eta?.let{"约 ${it}s · "}.orEmpty())+"停止"
        line("CASE $label thermal=${thermal?.currentThermalStatus}")
        try {block()}
        catch(e:TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            failures++
            line("timeout")
        }
        catch(e:CancellationException){throw e}
        catch(e:Exception){failures++;line("failed=${e.javaClass.simpleName}")}
        done++
        flush()
    }

    private data class Observation(val sample:TrialSample,val pixels:PreviewPixels?,val key:String)
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun viewport(arm:TrialArm,c:PreviewTrial,action:String,source:PhotoSource,
        capture:Boolean=false,gesture:suspend ()->Boolean):Observation {
        val events=Channel<DetailTimingSnapshot?>(128)
        val received=ArrayList<DetailTimingSnapshot>()
        val start=elapsedRealtime()
        val temp=thermal?.currentThermalStatus
        var entry="missing"
        var endTemp:Int?=null
        var sample=TrialSample(null,null,false)
        var pixels:PreviewPixels?=null
        val dropped=java.util.concurrent.atomic.AtomicInteger()
        PreviewViewportEvents.listener={if(events.trySend(it).isFailure)dropped.incrementAndGet()}
        photo.onTestOriginalFailure={reason->
            if(model.state.value.photo===source) {
                line("originalTerminal=$reason")
                events.trySend(null)
            }
        }
        try {
            if(gesture())withTimeoutOrNull(25000) {
                while(true) {
                    // A settled HD frame may have no admissible original
                    // rectangle. Wait for the matching recipe, never the old
                    // still-visible frame during a stock change.
                    // Select one winner without consuming a draw in a losing
                    // timeout branch at a 200 ms boundary.
                    var poll=false
                    val next=select<DetailTimingSnapshot?> {
                        events.onReceive{it}
                        onTimeout(200L){poll=true;null}
                    }
                    if(poll) {
                        val s=model.state.value
                        if(s.photo===source && s.canExport && !s.previewRefining &&
                            s.parameters==c.parameters(s.parameters.profileCorrections) &&
                            (zoom?.testStopped==true || (zoom?.testSettledEdge!=null && photo.testOriginalOversize(source)))) {
                            line("originalUnavailable=true")
                            break
                        }
                        continue
                    }
                    val event=next ?: break
                    received.add(event)
                    if(event.kind.name=="VIEWPORT" && event.terminal.name=="DRAW_CALLBACK") {
                        endTemp=thermal?.currentThermalStatus
                        val f=event.fields()
                        val same=received.filter{it.context==event.context}
                        val sourceHit=same.firstNotNullOfOrNull{it.sourceCacheHit}
                        val opticsHit=same.any{e->e.nativeMetrics.any{(m,v)->
                            m.name in setOf("MAXIMUM_HITS","CAMERA_FRONT_HITS","CAMERA_FIELD_HITS") && v>0}}
                        val route=f["detailEntry"]?.toString() ?: if(f["detailPan"]==true)"PAN" else "unknown"
                        entry="$route srcHit=$sourceHit opticsHit=$opticsHit"
                        val cold=action=="cold" || action=="cold-source"
                        val checked=evidence.accepts(received,source.originalWidth,source.originalHeight) &&
                            (!cold || (route=="DIRECT" && !opticsHit &&
                                TrialConditions(sourceHit,temp,endTemp).usable(action=="cold-source")))
                        val basis=if(action=="switch")"detailRequest" else "detailUp"
                        sample=TrialSample((f[basis+"ToCenterMs"] as? Number)?.toLong(),
                            (f[basis+"ToCompleteMs"] as? Number)?.toLong(),checked && dropped.get()==0)
                        if(capture)pixels=runCatching{PreviewPixels.capture(photo,source,compareLayouts=cold)}.getOrNull()
                        break
                    }
                    if(event.kind.name=="VIEWPORT" && event.terminal.name=="FAILED")break
                }
            } else line("gestureDeclined=true")
        } finally {
            PreviewViewportEvents.listener=null
            photo.onTestOriginalFailure=null
            events.close()
            if(!sample.good())line("target=${zoom?.testTargetEdge} stable=${zoom?.testSettledEdge} failed=${zoom?.testFailedEdge}")
            val key="$arm ${c.tag} $action $entry T$temp->$endTemp"
            results.getOrPut(key){mutableListOf()}.add(sample)
            if(!sample.good() || (capture && pixels==null))failures++
            line("$key wall=${elapsedRealtime()-start} draw=$sample samples=${pixels?.count} dropped=${dropped.get()}")
            received.forEach{line(JSONObject(it.fields()).toString())}
        }
        return Observation(sample,pixels,"$arm ${c.tag} $action $entry T$temp->$endTemp")
    }

    private suspend fun compare(source:PhotoSource,c:PreviewTrial,corrections:Boolean,index:Int,
        coldSource:Boolean=false) {
        val p=c.parameters(corrections)
        val action=if(coldSource)"cold-source" else "cold"
        val observed=mutableMapOf<TrialArm,Observation>()
        suspend fun run(arm:TrialArm) {
            attempt("$arm ${c.tag} $action") {
                select(arm,coldSource)
                val t=settle(p)
                line("settledAfterMs=$t")
                observed[arm]=viewport(arm,c,action,source,true){photo.testViewport(6.0)}
            }
        }
        PreviewTrial.order(index).forEach{run(it)}
        val a=observed[TrialArm.A]
        val f=observed[TrialArm.F]
        val baseline=a?.pixels
        val diff=f?.pixels?.let{baseline?.compare(it)}
        val match=a!=null && f!=null && a.sample.good() && f.sample.good() && diff!=null && diff<=1 &&
            a.key.substringAfter(' ')==f.key.substringAfter(' ')
        if(match)observed.values.forEach{paired[it.key]=(paired[it.key] ?: 0)+1}
        else unmatched++
        line("AB ${c.tag} $action maxRGB=$diff matched=$match checkTiming=${a!=null && f!=null && f.sample.isolateAgainst(a.sample)}")
        if(diff==null || diff>1)failures++
    }

    private suspend fun hd(arm:TrialArm,c:PreviewTrial,p:EditorState) {
        select(arm)
        val frames=linkedMapOf<Int,Long>()
        val begin=elapsedRealtime()
        drawListener={kind,state,time->if(state==p)line("baseDraw=$kind atMs=${time-begin}")}
        try {line("baseSettledMs=${settle(p)}")} finally {drawListener=null}
        val start=elapsedRealtime()
        photo.onTestHdDraw={edge,t->if(edge !in frames)frames[edge]=t-start}
        try {
            check(photo.testViewport(2.0))
            val tier=withTimeoutOrNull(22000) {
                var edge:Int?
                do {
                    delay(32)
                    if(zoom?.testStopped==true)return@withTimeoutOrNull null
                    edge=zoom?.testSettledEdge
                } while(edge==null || edge !in frames)
                edge
            }
            if(tier==null)failures++
            line("$arm ${c.tag} HDdrawMs=$frames target=${zoom?.testTargetEdge} stable=$tier failed=${zoom?.testFailedEdge}")
        } finally {photo.onTestHdDraw=null}
    }

    private suspend fun pan(arm:TrialArm,source:PhotoSource,p:EditorState) {
        val c=PreviewTrial.heavy
        select(arm)
        settle(p)
        viewport(arm,c,"prewarm",source){photo.testWarmViewport(6.0,.41,.55)}
        // Cross the prefetch deadline, then reverse direction to check reuse.
        for((index,offset) in listOf(.14 to .0,.0 to -.12,.0 to .12,-.14 to .0).withIndex()) {
            val (x,y)=offset
            val pause=listOf(240L,260L,900L,0L)[index]
            val idle=Channel<DetailTimingSnapshot>(32)
            PreviewViewportEvents.listener={idle.trySend(it)}
            try {delay(pause)} finally {
                PreviewViewportEvents.listener=null
                idle.close()
                line("panPauseMs=$pause")
                while(true) {
                    val event=idle.tryReceive().getOrNull() ?: break
                    line(JSONObject(event.fields()).toString())
                }
            }
            viewport(arm,c,"pan($x,$y)",source){photo.testViewport(6.0,panX=x,panY=y)}
        }
        // A new gesture supplies UP for the following warm revisit.
        check(photo.testViewport(1.0))
        delay(350)
        viewport(arm,c,"revisit",source){photo.testViewport(6.0,.41,.55)}
        for(next in listOf(PreviewTrial.trix,c)) {
            viewport(arm,next,"switch",source) {
                model.parameters(next.parameters(p.profileCorrections))
                true
            }
        }
        // Pressure testing uses the same retirement entry points as onTrimMemory,
        // without posting a fake system notification to the process.
        zoom?.releaseForPressure()
        photo.releaseDetail()
        photo.resetZoom()
        model.trimRefinedCache()
        delay(250)
        line("pressure handoff requested")
    }

    private suspend fun drag(arm:TrialArm,source:PhotoSource,p:EditorState,axis:String,wanted:String) {
        select(arm)
        settle(p)
        val hd=wanted.startsWith("hd")
        check(photo.testViewport(if(hd)2.0 else 6.0))
        val window=withTimeoutOrNull(if(wanted=="hd3072")12_000L else 7_500L) {
            var active:PreviewExperiment.NativeWindow?
            do {
                delay(4)
                if(zoom?.testStopped==true || (hd && zoom?.testSettledEdge!=null))return@withTimeoutOrNull null
                active=PreviewExperiment.window()
                if(active?.name==wanted) {
                    delay(12)
                    if(PreviewExperiment.window()!==active)active=null
                }
            } while(active?.name!=wanted)
            active
        }
        val sent=mutableMapOf<EditorState,Pair<Int,Long>>()
        val ages=mutableListOf<Long>()
        var sequence=0
        var stale=0
        val draw=mutableListOf<Long>()
        val frames=mutableListOf<Long>()
        var watching=true
        val sampler=object:Runnable {
            override fun run() {if(watching){frames.add(elapsedRealtime());photo.postOnAnimation(this)}}
        }
        val down=elapsedRealtime()
        var up=0L
        var final:Long?=null
        var quick:Long?=null
        var target=p
        drawListener={kind,s,time->
            if(up==0L) {
                if(kind=="QUICK" && s!=null)sent[s]?.let{(index,at)->
                    if(index>sequence) {
                        draw.add(time-down)
                        ages.add(time-at)
                        sequence=index
                    } else if(index<sequence)stale++
                }
            }
            else if(s==target)when(kind) {
                "QUICK" -> if(quick==null)quick=time-up
                "REFINED" -> if(final==null)final=time-up
            }
        }
        var late=0
        val canceled=Channel<DetailTimingSnapshot>(64)
        PreviewViewportEvents.listener={canceled.trySend(it)}
        val downNanos=System.nanoTime()
        val underway=window!=null && PreviewExperiment.window()===window
        val stroke=model.beginParameterDrag()
        zoom?.setParameterEditing(true)
        if(!underway)failures++
        line("preemptionWindow=$underway stage=$wanted")
        photo.postOnAnimation(sampler)
        try {
            try {
                for(i in 1..48) {
                    val d=(i-18.5f)/36f
                    target=when(axis) {
                        "brightness"->p.copy(brightness=d)
                        "print"->p.copy(printExposureEv=d)
                        else->p.copy(filmExposure=d)
                    }
                    sent[target]=i to elapsedRealtime()
                    model.moveParameterDrag(stroke,target)
                    delay(25)
                }
                up=elapsedRealtime()
            } finally {
                watching=false
                photo.removeCallbacks(sampler)
                model.finishParameterDrag(stroke,up!=0L)
                zoom?.setParameterEditing(false)
            }
            settle(target,false)
            if(final==null)withTimeoutOrNull(1500){while(final==null)delay(16)}
            if(draw.isEmpty() || final==null || stale!=0)failures++
            val intervals=draw.zipWithNext{a,b->b-a}
            val gaps=(listOf(0L)+draw+(up-down)).zipWithNext{a,b->b-a}
            val frameTimes=frames.zipWithNext{a,b->b-a}
            while(true) {
                val e=canceled.tryReceive().getOrNull() ?: break
                if(e.terminal.name=="DRAW_CALLBACK" && e.kind.name=="VIEWPORT")late++
                if(e.terminal.name=="CANCELLED" || e.kind.name=="VIEWPORT")line(JSONObject(e.fields()).toString())
            }
            val drainMs=if(underway)window?.endedNanos?.let{(it-downNanos)/1_000_000} else null
            line("stage=$wanted downToJniExitMs=$drainMs")
            line("drag=$axis from=${if(hd)"HD" else "original"} feedback=${draw.firstOrNull()} frames=${draw.size} "+
                "stale=$stale ageP50=${TrialStats.percentile(ages,50)} maxAge=${ages.maxOrNull()} "+
                "p50=${TrialStats.percentile(intervals,50)} p95=${if(intervals.size>=20)TrialStats.percentile(intervals,95) else "insufficient"} longestGap=${gaps.maxOrNull()} "+
                "upQuick=$quick upRefined=$final UIover32=${frameTimes.count{it>32}} maxUI=${frameTimes.maxOrNull()} viewportDraws=$late grid=${source.originalWidth}")
        } finally {
            drawListener=null
            PreviewViewportEvents.listener=null
            canceled.close()
        }
    }

    private suspend fun proof(c:PreviewTrial,source:PhotoSource,corrections:Boolean) {
        select(TrialArm.F)
        val p=c.parameters(corrections)
        settle(p)
        val observation=viewport(TrialArm.F,c,"export",source,true){photo.testViewport(6.0)}
        val pixels=checkNotNull(observation.pixels)
        drain()
        val engine=FilmEngine(context)
        exporting=engine
        try {
            val result=pixels.againstExport(context,source,p,engine)
            line(result)
            if(!result.endsWith("outside1=0"))failures++
        } finally {
            exporting=null
            withContext(Dispatchers.IO+NonCancellable){engine.close()}
        }
    }

    private suspend fun execute(source:PhotoSource,corrections:Boolean,longRun:Boolean) {
        val heavy=PreviewTrial.heavy
        val p=heavy.parameters(corrections)
        if(source.linearFile==null)compare(source,heavy,corrections,0,coldSource=true)
        else line("cold-source not applicable: existing full linear input")
        for((i,c) in PreviewTrial.common.withIndex())compare(source,c,corrections,i)
        for(arm in PreviewTrial.order(1)) {
            for(c in listOf(heavy,heavy.copy(mm=35f)))attempt("$arm 高清 ${c.mm}"){hd(arm,c,c.parameters(corrections))}
            attempt("$arm 预热和平移"){pan(arm,source,p)}
            for((axis,stage) in PreviewTrial.strokes)attempt("$arm 拖动 $axis $stage"){
                drag(arm,source,p,axis,stage)
            }
        }
        for(c in PreviewTrial.proofs)attempt("独立导出 ${c.film} ${c.mm} mm") {
            proof(c.copy(auto=false),source,corrections)
        }
        if(longRun) {
            // Rotate the heavy cases and counterbalance order independently.
            // A failed match only ends that recipe, never the other two.
            for(i in 1 until 20)for(c in PreviewTrial.longSeries) {
                if(paired.none{(key,n)->key.startsWith("F ${c.tag} cold ") && n==i})continue
                compare(source,c,corrections,PreviewTrial.common.indexOf(c)+i)
            }
        }
    }
}
