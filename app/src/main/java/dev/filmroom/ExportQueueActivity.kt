package dev.filmroom

import dev.filmroom.ui.Haptic
import dev.filmroom.ui.ExportPanelViews
import dev.filmroom.ui.haptic

import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.StillLifeView
import dev.filmroom.ui.DuskEmptyState

import dev.filmroom.ui.ExportHistoryRemovalController
import dev.filmroom.ui.HistoryText
import dev.filmroom.model.ExportHistoryAction
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.transition.ChangeScroll
import android.transition.TransitionSet
import android.transition.Transition
import android.transition.TransitionListenerAdapter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.view.doOnNextLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.filmroom.export.*
import dev.filmroom.ui.WrappingActionLayout
import dev.filmroom.ui.ExportStageRail
import dev.filmroom.ui.ExportPreviewView
import dev.filmroom.ui.ExportContourCache
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import java.io.File

/** A durable task list, independent of the editor Activity and its preview engine. */
class ExportQueueActivity : ComponentActivity() {
    private var renderedLanguage="zh"
    private var effectEntry:dev.filmroom.effects.EffectPreviewEntry?=null
    private lateinit var archivedPhotoAccess:dev.filmroom.ui.ArchivedPhotoAccessUi
    @Volatile private var archiveRelinkStore:ExportJobStore?=null
    override fun attachBaseContext(base:android.content.Context){super.attachBaseContext(dev.filmroom.i18n.L10n.wrap(base))}

    companion object {
        const val EXTRA_JOB_ID="export_job_id"
        // Presentation memory only; never part of durable export state or image data.
        private val seenIntro=android.util.LruCache<String,Boolean>(256)
        private val previewSequences=android.util.LruCache<String,dev.filmroom.ui.ExportPreviewSequence>(256)
    }
    private val ink=FilmroomPalette.ink
    private val muted=FilmroomPalette.muted
    private val accent=FilmroomPalette.accent
    private val stockNames:Map<String,String> by lazy{runCatching{
        val profiles=org.json.JSONObject(assets.open("engine-data/profile_catalog.json").bufferedReader().use{it.readText()}).getJSONArray("profiles")
        (0 until profiles.length()).associate{profiles.getJSONObject(it).let{p->p.getString("id") to p.getString("name")}}
    }.getOrDefault(emptyMap())}
    private var queue:ExportQueue?=null
    private val historyFlow=ExportHistoryRemovalController(this){queue?.jobs?.value?.let(::render)}
    internal var previewSequenceEnabled=true
    internal var previewClock:()->Long = { android.os.SystemClock.elapsedRealtime() }
    internal var previewWallClock:()->Long = { System.currentTimeMillis() }
    private var foregroundSince=Long.MAX_VALUE
    internal var thumbnailDecoder:suspend (File)->android.graphics.Bitmap? = { decodeThumbnail(it) }
    internal var savedThumbnailDecoder:suspend (String)->android.graphics.Bitmap? = { uri ->
        dev.filmroom.border.BorderMemoryAdmission.withBudget(ExportFinalPreview.WORKING_BYTES,
            {dev.filmroom.engine.NativeWorkReservations.snapshot(this)}) {ExportFinalPreview.decode(this,uri)}
    }
    private lateinit var rows:LinearLayout
    private lateinit var placeholder:FrameLayout
    private lateinit var clearHistory:Button
    private lateinit var summary:TextView
    private lateinit var scroll:ScrollView
    // Presentation recovery is separate from export completion/read-notification state.
    private fun presentationAttempt(id:String):String = queue?.store?.directory(id)?.let{ScanPreviewStore.token(it)} ?: "legacy"
    private fun pendingPresentation(id:String)=ExportPresentationStore.pending(this,id,presentationAttempt(id))
    private fun rememberPresentation(id:String,active:Boolean)=ExportPresentationStore.remember(this,id,presentationAttempt(id),active)
    private val cards=linkedMapOf<String,JobCard>()
    // A fast URI check can finish between two consecutive taps, before
    // the external viewer has paused this activity. Only guard a launch
    // which actually succeeded. A return or a different URI is a new action.
    private var lastOpenedUri:String?=null
    private var openedAt=0L
    private fun isRepeatOpen(uri:String?) =
        uri!=null && uri==lastOpenedUri &&
            android.os.SystemClock.elapsedRealtime()-openedAt < android.view.ViewConfiguration.getDoubleTapTimeout()
    private val batches=linkedMapOf<String,BatchCard>()
    private val orderedRows=linkedMapOf<String,View>()
    private val busyBatches=mutableSetOf<String>()
    private var receiving=emptySet<String>()
    private var protectedBatches = emptySet<String>()
    private fun updateVisibleImages() {
        cards.values.forEach { it.updateThumbnailVisibility() }
        batches.values.forEach { it.updateVisibility() }
    }
    private fun releaseBatchImages() { batches.values.forEach { it.release() } }
    private data class LeavingCard(val createdAt:Long,val view:View,val animator:android.animation.Animator)
    private val leavingCards=linkedMapOf<String,LeavingCard>()
    private fun finishCompletionAnimations(){if(::rows.isInitialized)android.transition.TransitionManager.endTransitions(rows)}
    private var detailTransition:Transition?=null
    private fun animateCardBounds(card:View,details:Boolean=false) {
        if(!android.animation.ValueAnimator.areAnimatorsEnabled() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            !card.isAttachedToWindow || !card.isLaidOut || card.width<=0 || card.height<=0 || leavingCards.isNotEmpty())return
        val visible=android.graphics.Rect()
        if(!card.getGlobalVisibleRect(visible) || visible.height()<=0)return
        // One scene-root transition batches simultaneous completions, including following rows.
        // The completed status/actions bind now; only bounds interpolate on the next frame.
        val bounds=android.transition.ChangeBounds().apply {
            val batch = card.tag?.toString()?.startsWith("export-batch:") == true
            duration=if (batch) 180L else 320L
            interpolator=if (batch) android.view.animation.DecelerateInterpolator()
                else android.view.animation.PathInterpolator(.2f,0f,0f,1f)
            if(details) {
                // Only the tapped subtree changes shape. Following rows just move as
                // units, including the ones that will enter the viewport on collapse.
                fun include(v:View) {
                    addTarget(v)
                    if(v is ViewGroup)for(i in 0 until v.childCount)include(v.getChildAt(i))
                }
                include(card)
                for(i in rows.indexOfChild(card)+1 until rows.childCount) {
                    val next=rows.getChildAt(i)
                    if(next.top>card.bottom+scroll.height)break
                    addTarget(next)
                }
            }
        }
        val motion=if(!details)bounds else TransitionSet().apply {
            // The ScrollView clamps its offset before pre-draw when the final card
            // shrinks. Animate that offset and the content extent with the card.
            val followBottom=rows.height>scroll.height && !scroll.canScrollVertically(1) &&
                rows.getChildAt(rows.childCount-1)===card
            if(followBottom)rows.doOnNextLayout { scroll.scrollTo(0,it.height-scroll.height) }
            bounds.addTarget(rows)
            bounds.targets.forEach { addTarget(it) }
            addTarget(scroll)
            addTransition(bounds)
            addTransition(ChangeScroll().addTarget(scroll))
            duration=bounds.duration
            interpolator=bounds.interpolator
            addListener(object:TransitionListenerAdapter(){
                override fun onTransitionStart(transition:Transition){detailTransition=transition}
                override fun onTransitionEnd(transition:Transition){
                    if(detailTransition===transition) {
                        // endTransitions may end the scroll animator before content bounds.
                        if(followBottom)scroll.scrollTo(0,rows.height-scroll.height)
                        detailTransition=null
                    }
                }
            })
        }
        android.transition.TransitionManager.beginDelayedTransition(rows,motion)
    }
    private fun finishRemovalAnimations(){leavingCards.values.toList().forEach{it.animator.end()}}
    private fun animateRemovedCard(id:String,card:JobCard,createdAt:Long):Boolean {
        if(id!=historyFlow.singleRemovalId || !android.animation.ValueAnimator.areAnimatorsEnabled() || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || !card.container.isAttachedToWindow || card.container.width<=0)return false
        finishCompletionAnimations()
        historyFlow.consumedRemovalAnimation(id)
        val view=card.container;card.pauseVisuals();view.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        fun disable(v:View){v.isEnabled=false;if(v is android.view.ViewGroup)(0 until v.childCount).forEach{disable(v.getChildAt(it))}};disable(view)
        val scrollAnchor=if(view.bottom<=scroll.scrollY)orderedRows.entries.firstOrNull{it.key!=id && it.value.bottom>scroll.scrollY}?.let{it.key to (scroll.scrollY-it.value.top)}else null
        val height=view.height;val originalMargin=(view.layoutParams as LinearLayout.LayoutParams).bottomMargin
        val slide=android.animation.ObjectAnimator.ofFloat(view,View.TRANSLATION_X,view.translationX,-(scroll.width+dp(32)).toFloat()).apply{duration=180;interpolator=android.view.animation.AccelerateInterpolator()}
        val collapse=android.animation.ValueAnimator.ofFloat(1f,0f).apply{duration=160;interpolator=android.view.animation.DecelerateInterpolator();addUpdateListener{a->val fraction=a.animatedValue as Float;view.layoutParams=(view.layoutParams as LinearLayout.LayoutParams).apply{this.height=(height*fraction).toInt();bottomMargin=(originalMargin*fraction).toInt()};scrollAnchor?.let{anchor->afterRowsLayout{orderedRows[anchor.first]?.let{scroll.scrollTo(0,it.top+anchor.second)}}}}}
        val sequence=android.animation.AnimatorSet().apply{playSequentially(slide,collapse)}
        var finished=false
        sequence.addListener(object:android.animation.AnimatorListenerAdapter(){override fun onAnimationEnd(animation:android.animation.Animator){if(finished)return;finished=true;leavingCards.remove(id);rows.removeView(view);if(!isDestroyed)render(renderedJobs)}})
        leavingCards[id]=LeavingCard(createdAt,view,sequence);sequence.start();return true
    }
    private fun refreshArchivedPhotos() {
        cards.values.forEach { card -> card.pauseVisuals();card.updateThumbnailVisibility() }
    }
    private var readRetryDelay=2_000L
    private val acknowledging=mutableSetOf<String>()
    private val completionDrawObserver=android.view.ViewTreeObserver.OnDrawListener {
        // onDraw proves the completed status has reached a foreground frame. Layout,
        // prefetch margins, Activity creation and offscreen binding are not a view.
        if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && hasWindowFocus()) {
            val displayed=(cards.values.mapNotNull{it.visibleCompletion()} +
                batches.values.flatMap { it.visibleCompletions() }).filter{it.id !in acknowledging}
            if(displayed.isNotEmpty()) {
                acknowledging.addAll(displayed.map{it.id})
                scroll.post {
                    lifecycleScope.launch {
                        try {withContext(Dispatchers.IO){queue?.store?.markCompletionsViewed(displayed)};readRetryDelay=2_000L}
                        catch(c:CancellationException){throw c}
                        catch(_:Exception){
                            // A completed-only screen may otherwise never redraw. Retry quietly
                            // with backoff; background windows do not acknowledge or poll disk.
                            val wait=readRetryDelay;readRetryDelay=(readRetryDelay*2).coerceAtMost(30_000L)
                            delay(wait)
                            if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && hasWindowFocus())scroll.invalidate()
                        }
                        finally {acknowledging.removeAll(displayed.map{it.id}.toSet())}
                    }
                }
            }
        }
    }
    private var focusId:String?=null
    private var restoreScroll:Int?=null
    private var restoreAnchor:String?=null
    private var restoreOffset=0
    private var expandedIds=mutableSetOf<String>()
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private fun label(value:String,size:Float=16f)=TextView(this).apply { text=value;textSize=size;setTextColor(ink);includeFontPadding=false;setPadding(0,dp(4),0,dp(4)) }
    private fun surface(color:Int,radius:Int=14)=GradientDrawable().apply{setColor(color);cornerRadius=dp(radius).toFloat()}
    private fun button(value:String,primary:Boolean=false,action:()->Unit)=Button(this).apply {
        text=value;isAllCaps=false;textSize=14f;setTextColor(if(primary)FilmroomPalette.onAccent else muted)
        minHeight=dp(48);minimumHeight=dp(48);minWidth=dp(64);minimumWidth=dp(64)
        setPadding(dp(14),dp(8),dp(14),dp(8));includeFontPadding=false;stateListAnimator=null;setBackgroundTintList(null)
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Color.argb(35,255,255,255)),surface(if(primary)ink else Color.TRANSPARENT,8),null)
        setOnClickListener{action()}
    }
    override fun onResume() {
        lastOpenedUri=null
        foregroundSince=previewWallClock()
        super.onResume()
        if(renderedLanguage!=dev.filmroom.i18n.L10n.language(this))recreate()
        // The first layout can precede the restarted jobs collector. Reconcile
        // completed attempts once here before old RUNNING cards request a
        // negative that expired while this Activity was stopped.
        if(cards.isNotEmpty())queue?.jobs?.value?.forEach { job ->
            if(job.state==ExportJobState.COMPLETED)cards[job.id]?.resumeCompleted(job)
        }
        if(::scroll.isInitialized)scroll.post{updateVisibleImages()}
    }
    override fun onPause(){finishCompletionAnimations();cards.values.forEach{it.pauseVisuals()};super.onPause()}
    override fun onTrimMemory(level:Int){super.onTrimMemory(level);if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW){effectEntry?.close();effectEntry=null;ExportContourCache.clear()}}
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        archivedPhotoAccess=dev.filmroom.ui.ArchivedPhotoAccessUi(this,
            onPermissionResult={_,_->refreshArchivedPhotos()},
            onRelink={id,uri->
                val success=withContext(Dispatchers.IO) {
                    val store=ExportQueue.get(this@ExportQueueActivity).store.also{archiveRelinkStore=it}
                    val job=store.get(id)?.takeIf{it.archivedHistory}
                    if(job==null || !BackupMediaLink.selectedMatches(this@ExportQueueActivity,job,uri))false
                    else BackupMediaLink.selectedName(this@ExportQueueActivity,uri)?.let { name->
                        store.relinkArchivedPhoto(id,job.mediaUri,uri.toString(),name)
                    } ?: false
                }
                if(success)refreshArchivedPhotos()
                success
            },isLinked={id,uri->archiveRelinkStore?.get(id)?.let{it.archivedHistory && it.mediaUri==uri.toString()}==true},
            destination={ id ->
                // Restoring a confirmation can precede the first list render after rotation.
                withContext(Dispatchers.IO) {
                    ExportQueue.get(applicationContext).store.get(id)?.takeIf { it.archivedHistory }?.let { record ->
                        val date=java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM,
                            java.util.Locale.forLanguageTag(dev.filmroom.i18n.L10n.language(this@ExportQueueActivity))).format(java.util.Date(record.exportMillis ?: record.createdAt))
                        "$date · "+(stockNames[record.parameters.filmStock] ?: record.parameters.filmStock)
                    }
                }
            })
        historyFlow.restore(savedInstanceState)
        renderedLanguage=dev.filmroom.i18n.L10n.language(this)
        savedInstanceState?.getStringArrayList("previewIntros")?.forEach{seenIntro.put(it,true)}
        focusId=savedInstanceState?.getString("focus") ?: intent.getStringExtra(EXTRA_JOB_ID)
        restoreAnchor=savedInstanceState?.getString("scrollAnchor");restoreOffset=savedInstanceState?.getInt("scrollOffset") ?: 0
        restoreScroll=savedInstanceState?.takeIf{it.containsKey("scrollY")}?.getInt("scrollY")
        expandedIds.addAll(savedInstanceState?.getStringArrayList("expanded") ?: emptyList())
        focusId?.let{expandedIds.add(it)}
        val root=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setBackgroundColor(FilmroomPalette.background);setPadding(dp(16),dp(8),dp(16),0)}
        val header=LinearLayout(this).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL
            addView(ImageButton(this@ExportQueueActivity).apply{
                contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_16b38790d59b);setImageResource(R.drawable.ic_back);imageTintList=android.content.res.ColorStateList.valueOf(ink)
                background=surface(Color.TRANSPARENT);setPadding(dp(12),dp(12),dp(12),dp(12))
                setOnClickListener{if(isTaskRoot)startActivity(Intent(this@ExportQueueActivity,MainActivity::class.java));finish()}
            },LinearLayout.LayoutParams(dp(48),dp(48)).apply{marginEnd=dp(8)})
            addView(LinearLayout(this@ExportQueueActivity).apply{orientation=LinearLayout.VERTICAL
                addView(label(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_88b41d5ab211),22f).apply{setTypeface(null,Typeface.BOLD)})
                summary=label("",11f).apply{setTextColor(muted);visibility=View.GONE}
                addView(summary)
            },LinearLayout.LayoutParams(0,-2,1f))
        }
        clearHistory=button(HistoryText.CLEAR.text(this)) { historyDialog(null) }.apply {
            tag="history-clear";contentDescription=HistoryText.CLEAR_SETTING.text(this@ExportQueueActivity);setTextColor(accent)
            setCompoundDrawablesRelative(HistoryActionIcon(accent,true).apply{setBounds(0,0,dp(19),dp(19))},null,null,null)
            compoundDrawablePadding=dp(6)
        }
        header.addView(clearHistory,LinearLayout.LayoutParams(-2,dp(48)))
        root.setOnApplyWindowInsetsListener{v,insets->v.setPadding(dp(16)+insets.systemWindowInsetLeft,dp(8)+insets.systemWindowInsetTop,dp(16)+insets.systemWindowInsetRight,insets.systemWindowInsetBottom);insets}
        root.addView(header)
        scroll=object:ScrollView(this) {
            override fun dispatchTouchEvent(event:android.view.MotionEvent):Boolean {
                // Automatic completion settles on touch. A second tap during a user
                // toggle must capture the live bounds, not jump to the previous end.
                if(event.actionMasked==android.view.MotionEvent.ACTION_DOWN && detailTransition==null)finishCompletionAnimations()
                return super.dispatchTouchEvent(event)
            }
            override fun onInterceptTouchEvent(event:android.view.MotionEvent):Boolean {
                val intercept=super.onInterceptTouchEvent(event)
                if(intercept && detailTransition!=null)finishCompletionAnimations()
                return intercept
            }
        }.apply {id=R.id.export_queue_scroll;isSaveEnabled=false;isFillViewport=true}
        rows=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(0,dp(12),0,dp(24))}
        placeholder = FrameLayout(this)
        placeholder.addView(label(dev.filmroom.i18n.L10n.text(R.string.text_f361f0328380)))
        rows.addView(placeholder, LinearLayout.LayoutParams(-1, -2))
        scroll.addView(rows)
        scroll.setOnScrollChangeListener { _,_,_,_,_->updateVisibleImages() }
        rows.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->updateVisibleImages()}
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f));setContentView(root)
        scroll.viewTreeObserver.addOnDrawListener(completionDrawObserver)
        loadQueue()
    }

    private var loading: Job?=null
    private fun loadQueue(retrying:Boolean=false) {
        if (loading?.isActive==true) return
        clearHistory.isEnabled=false
        loading=lifecycleScope.launch {
            try {
                val loaded=withContext(Dispatchers.IO){ExportQueue.get(applicationContext)};queue=loaded;historyFlow.attach(loaded)
                repeatOnLifecycle(Lifecycle.State.STARTED){
                    var previous=emptyList<ExportJob>()
                    loaded.jobs.combine(loaded.batchIntakes) { jobs, ids -> jobs to ids }.collect { (jobs, ids) ->
                        receiving = ids
                        if(hasWindowFocus() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            previous.any{old->old.state==ExportJobState.RUNNING && jobs.any{it.id==old.id && it.state==ExportJobState.COMPLETED}}){
                            scroll.haptic(Haptic.CONFIRM)
                        }
                        previous=jobs
                        render(jobs)
                    }
                }
            } catch(c:CancellationException){throw c}
            catch (e: Exception) {
                placeholder.removeAllViews()
                val ui=ExportPanelViews(this@ExportQueueActivity)
                val error=ui.column().apply {
                    gravity=Gravity.CENTER
                    setPadding(dp(8),dp(30),dp(8),dp(30))
                    addView(StillLifeView(this@ExportQueueActivity, StillLifeView.Scene.EXPORTS))
                    addView(ui.label(getString(R.string.flow_load_error),17f).apply {
                        setPadding(0,dp(8),0,0)
                        gravity=Gravity.CENTER
                        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
                    })
                    if (retrying) addView(ui.hint(getString(R.string.recipe_read_help)).apply { gravity=Gravity.CENTER })
                    addView(button(getString(R.string.flow_retry)) {
                        placeholder.removeAllViews()
                        placeholder.addView(label(getString(R.string.text_f361f0328380)))
                        loadQueue(retrying=true)
                    }.apply {
                        tag="queue-retry"
                        setTextColor(ink)
                        background=ui.shape(0xff343434.toInt(),13)
                    },LinearLayout.LayoutParams(-2,-2).apply { topMargin=dp(14) })
                }
                placeholder.addView(error,FrameLayout.LayoutParams(-1,-2))
                placeholder.visibility = View.VISIBLE
                rows.gravity=Gravity.CENTER_VERTICAL
            }
        }
    }
    override fun onDestroy(){
        finishCompletionAnimations();finishRemovalAnimations()
        historyFlow.close(isChangingConfigurations)
        if(::scroll.isInitialized && scroll.viewTreeObserver.isAlive)scroll.viewTreeObserver.removeOnDrawListener(completionDrawObserver)
        super.onDestroy()
    }
    override fun onWindowFocusChanged(hasFocus:Boolean){super.onWindowFocusChanged(hasFocus);if(hasFocus && ::scroll.isInitialized)scroll.invalidate()}
    override fun onStop() {
        effectEntry?.close()
        effectEntry = null
        finishRemovalAnimations()
        cards.values.forEach { it.pauseVisuals() }
        // The outgoing list is still visible during the system gallery's entrance.
        releaseBatchImages()
        super.onStop()
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);focusId=intent.getStringExtra(EXTRA_JOB_ID);focusId?.let{expandedIds.add(it)};queue?.jobs?.value?.let(::render)}
    override fun onSaveInstanceState(out:Bundle){
        historyFlow.save(out)
        out.putStringArrayList("previewIntros",ArrayList(cards.keys.filter{seenIntro.get(it)==true}))
        out.putInt("scrollY",scroll.scrollY)
        orderedRows.entries.firstOrNull{it.value.bottom>scroll.scrollY}?.let{(id,card)->
            out.putString("scrollAnchor",id);out.putInt("scrollOffset",scroll.scrollY-card.top)
        }
        out.putString("focus",focusId);out.putStringArrayList("expanded",ArrayList(expandedIds));super.onSaveInstanceState(out)
    }
    private var renderedJobs:List<ExportJob> = emptyList()
    private fun showEmptyQueue(show: Boolean) {
        // Keep slot zero stable for card ordering. Rebinding the same queue must not replay the animation.
        if (show) {
            if (placeholder.getChildAt(0) is DuskEmptyState) return
            placeholder.removeAllViews()
            placeholder.addView(DuskEmptyState(this, DuskEmptyState.Scene.EXPORTS), FrameLayout.LayoutParams(-1, -2))
            placeholder.visibility = View.VISIBLE
            rows.gravity = Gravity.CENTER_VERTICAL
        } else if (placeholder.visibility != View.GONE) {
            placeholder.visibility = View.GONE
            placeholder.removeAllViews()
            rows.gravity = Gravity.TOP
        }
    }
    private fun render(jobs:List<ExportJob>) {
        val readOnlyChange=jobs!=renderedJobs && jobs.map{it.copy(completionViewed=false)}==renderedJobs.map{it.copy(completionViewed=false)}
        val previousJobs=renderedJobs
        renderedJobs=jobs
        // A global clear must not cut completed children out of a still active batch.
        protectedBatches = receiving + jobs.mapNotNull { job ->
            job.batch?.id?.takeIf { job.batchCancellable || job.batchRetryable }
        }
        clearHistory.isEnabled=!historyFlow.busy && jobs.any{historyRemovable(it)}
        clearHistory.alpha=if(clearHistory.isEnabled)1f else .35f
        if (readOnlyChange && focusId == null && restoreScroll == null) {
            jobs.groupBy { it.queueRowId }.forEach { (id, members) ->
                if (members.first().batch == null) cards[id]?.bind(members.first())
                else batches[id]?.updateReadStatus(members)
            }
            return
        }

        val anchor=orderedRows.entries.firstOrNull{it.value.bottom>scroll.scrollY}?.let{it.key to (scroll.scrollY-it.value.top)}
        val processing=jobs.count{it.state==ExportJobState.RUNNING}
        val waiting=jobs.count{it.state in setOf(ExportJobState.PENDING,ExportJobState.RETRY)}
        val paused=jobs.count{it.state==ExportJobState.PAUSED}
        summary.text=listOfNotNull(if(processing>0)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5f44ac2035ae, processing)else null,if(waiting>0)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_24d163f0f56e, waiting)else null,if(paused>0)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e982159d21f2, paused)else null).joinToString(" · ")
        summary.visibility=if(summary.text.isEmpty())View.GONE else View.VISIBLE
        val grouped = jobs.groupBy { it.queueRowId }
        val ids = grouped.keys
        cards.keys.filter{it !in ids}.toList().forEach{id->cards.remove(id)?.let{card->ExportPresentationStore.clear(this,id);ExportContourCache.removeJob(id);if(!animateRemovedCard(id,card,previousJobs.firstOrNull{it.id==id}?.createdAt ?: 0L)){card.pauseVisuals();rows.removeView(card.container)}}}
        batches.keys.filter { it !in ids }.toList().forEach { id ->
            batches.remove(id)?.let { it.release(); rows.removeView(it.container) }
            expandedIds.remove(id)
        }
        showEmptyQueue(jobs.isEmpty() && leavingCards.isEmpty())
        val focusRow = focusId?.let { target -> jobs.firstOrNull { it.id == target }?.queueRowId }
        if (focusRow != null) expandedIds.add(focusRow)
        val views = grouped.entries.mapIndexed { index, (id, children) ->
            val first = children.first()
            val view = if (first.batch == null) {
                val single = cards.getOrPut(id) { JobCard(id,index+1).also { rows.addView(it.container) } }
                single.bind(first)
                single.container
            } else {
                val batch = batches.getOrPut(id) { BatchCard(id,index+1).also { rows.addView(it.container) } }
                batch.bind(BatchQueueRow(children))
                batch.container
            }
            Triple(id,first.createdAt,view as View)
        }
        // Keep FIFO underneath. The first accepted member anchors a batch as more photos arrive.
        orderedRows.clear()
        views.sortedByDescending { it.second }.forEach { orderedRows[it.first] = it.third }
        val displayCards = orderedRows.keys.mapNotNull { id -> cards[id]?.let { id to it } }.toMap()
        val orderedViews=(views+leavingCards.map{(id,leaving)->Triple(id,leaving.createdAt,leaving.view)}).sortedByDescending{it.second}
        orderedViews.forEachIndexed{index,entry->val position=index+1;val view=entry.third
            if(rows.indexOfChild(view)!=position){rows.removeView(view);rows.addView(view,position)}
        }
        // Anchors must follow visual order, not the order in which cards were first created.
        cards.clear();cards.putAll(displayCards)
        if(jobs.isNotEmpty())restoreScroll?.let{y->
            val anchor=restoreAnchor;val offset=restoreOffset;restoreScroll=null
            afterRowsLayout{
                val restored=anchor?.let{orderedRows[it]}?.let{it.top+offset.coerceIn(-dp(20),(it.height-1).coerceAtLeast(0))} ?: y
                scroll.scrollTo(0,restored);updateVisibleImages()
            }
        }
        if(restoreScroll==null && focusId==null && anchor!=null && scroll.scrollY>0)afterRowsLayout{orderedRows[anchor.first]?.let{scroll.scrollTo(0,it.top+anchor.second.coerceIn(-dp(20),(it.height-1).coerceAtLeast(0)))}}
        if (focusRow != null) {
            val target = focusId
            focusId = null
            afterRowsLayout {
                val row = orderedRows[focusRow] ?: return@afterRowsLayout
                val child = batches[focusRow]?.tileOffset(target) ?: 0
                scroll.smoothScrollTo(0, row.top + child)
            }
        }
    }
    private fun historyRemovable(job:ExportJob)=job.batch?.let { it.id in protectedBatches || job.queueRowId in busyBatches } != true && job.state in setOf(ExportJobState.COMPLETED,ExportJobState.FAILED,ExportJobState.CANCELLED)
    private fun historyDialog(job:ExportJob?) {
        val q=queue ?: return
        val ids=if(job==null)renderedJobs.filter{historyRemovable(it)}.map{it.id}.toSet()else setOf(job.id)
        val snapshots=q.historySnapshot(ids)
        val preview=job?.takeIf { it.mediaUri==snapshots.singleOrNull()?.mediaUri }
            ?.let { cards[it.id]?.historyPreview() }
        historyFlow.request(if(job==null)ExportHistoryAction.CLEAR else ExportHistoryAction.SINGLE,snapshots,preview)
    }
    private fun afterRowsLayout(action:()->Unit) {
        if(rows.isLaidOut && !rows.isLayoutRequested && scroll.isLaidOut && !scroll.isLayoutRequested){action();return}
        // The ScrollView clamps/restores focus after laying out rows. Restore our stable
        // job anchor only after that outer viewport pass, including rotation and compaction.
        val target:View=if(scroll.isLayoutRequested || !scroll.isLaidOut)scroll else rows
        target.addOnLayoutChangeListener(object:View.OnLayoutChangeListener {
            override fun onLayoutChange(v:View,l:Int,t:Int,r:Int,b:Int,ol:Int,ot:Int,or:Int,ob:Int){
                target.removeOnLayoutChangeListener(this);action()
            }
        })
    }
    private fun toast(text:String){Toast.makeText(this,text,Toast.LENGTH_LONG).show()}
    private fun action(id:String,retry:Boolean) {
        val q=queue ?: return
        val card=cards[id] ?: return
        if(card.working)return
        val job=q.jobs.value.firstOrNull{it.id==id} ?: return
        val presentation=ExportJobPresentation.from(job)
        val allowed=if(retry)presentation.canRetry else presentation.canCancel
        if(!allowed)return
        card.container.haptic()
        card.working=true;card.bind(job)
        lifecycleScope.launch {
            var started=false
            var intake:java.io.Closeable?=null
            try {
                if(retry){val lease=ExportQueue.beginIntake(this@ExportQueueActivity);intake=lease;withContext(Dispatchers.IO){q.retry(id,lease.generation)};started=true}
                else withContext(NonCancellable+Dispatchers.IO){q.cancel(id)}
            } catch(c:CancellationException){throw c}
            catch(e:Exception){toast(if(retry)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.toast_resume)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.toast_cancel_failed))}
            finally{
                if(retry && !started)withContext(NonCancellable+Dispatchers.IO){runCatching{q.store.change(id){
                    if(it.state==ExportJobState.RETRY)it.copy(state=ExportJobState.PAUSED,message=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2d968e781718))else it
                }}}
                intake?.close()
                card.working=false;q.jobs.value.firstOrNull{it.id==id}?.let{card.bind(it)}
            }
        }
    }
    private inner class BatchCard(private val key: String, number: Int) {
        private val host = this@ExportQueueActivity
        private lateinit var model: BatchQueueRow
        private val serial = number.toString().padStart(2, '0')
        val container = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            tag = "export-$key"
            background = surface(FilmroomPalette.surface, 12)
            setPadding(0, 0, 0, dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) }
        }
        private val title = label("", 12f).apply { letterSpacing = .035f }
        private val status = label("", 20f)
        private val meta = label("", 13f).apply { setTextColor(muted) }
        private val rail = BatchQueueRail(host)
        private val stack = FrameLayout(host).apply {
            tag = "batch-cover-stack:$key"
            clipChildren = false
            clipToPadding = false
        }
        private val info = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            tag = "batch-info:$key"
            addView(title)
            addView(status)
            addView(meta)
            addView(rail, LinearLayout.LayoutParams(-1,dp(4)).apply { topMargin = dp(8) })
        }
        private val body = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            clipChildren = false
            clipToPadding = false
        }
        private val covers = List(3) { tile(true) }
        private val tiles = linkedMapOf<String, BatchQueueTile>()
        private val grid = BatchQueueGrid(host).apply {
            setPadding(dp(12), dp(12), dp(12), 0)
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
        }
        private var expandedLayout: Boolean? = null
        private var pendingTogglePreDraw: android.view.ViewTreeObserver.OnPreDrawListener? = null
        private val more = button("") { toggle() }.apply { setTextColor(accent) }
        private val remove = button(HistoryText.DELETE.text(host)) { deleteRecords() }.apply {
            tag = "history-delete:$key"
            setCompoundDrawablesRelative(HistoryActionIcon(muted,false).apply { setBounds(0,0,dp(18),dp(18)) },null,null,null)
            compoundDrawablePadding = dp(6)
        }
        private val resume = button(getString(R.string.batch_queue_resume),true) { runBatchAction(true) }
        private val cancel = button(getString(R.string.batch_queue_cancel)) {
            android.app.AlertDialog.Builder(host).setTitle(R.string.batch_queue_confirm)
                .setMessage(R.string.batch_queue_message)
                .setNegativeButton(getString(R.string.text_670ec25af841),null)
                .setPositiveButton(R.string.batch_queue_cancel) { _,_ -> runBatchAction(false) }
                .show()
        }

        init {
            for (i in covers.indices.reversed()) {
                stack.addView(covers[i], FrameLayout.LayoutParams(dp(82),dp(90)).apply {
                    leftMargin = dp(i * 5)
                    topMargin = dp(10 - i * 5)
                })
            }
            stack.setOnClickListener { toggle() }
            info.setOnClickListener { toggle() }
            info.isFocusable = true
            body.addView(stack, LinearLayout.LayoutParams(dp(92),dp(100)))
            body.addView(grid, LinearLayout.LayoutParams(-1,-2))
            body.addView(info, LinearLayout.LayoutParams(0,-2,1f))
            container.addView(body, LinearLayout.LayoutParams(-1,-2))
            val actions = WrappingActionLayout(host,dp(4)).apply {
                setPadding(dp(8),dp(6),dp(8),0)
                for (b in listOf(resume,more,remove,cancel)) {
                    b.setPadding(dp(9),dp(8),dp(9),dp(8))
                    b.setSingleLine(false)
                    b.ellipsize = null
                    addView(b)
                }
            }
            container.addView(actions, LinearLayout.LayoutParams(-1,-2))
            container.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> updateVisibility() }
        }

        private fun tile(cover: Boolean) = BatchQueueTile(host,cover,{ queue?.store?.directory(it) }) { drawn ->
            val current = queue?.store?.get(drawn.id) ?: return@BatchQueueTile
            if (current.state != ExportJobState.COMPLETED || current.createdAt != drawn.createdAt ||
                current.mediaUri != drawn.mediaUri || current.batch != drawn.batch ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@BatchQueueTile
            val intent = current.batchPhotoIntent() ?: return@BatchQueueTile
            container.haptic()
            try {
                startActivity(intent)
            } catch (_: Exception) { toast(getString(R.string.toast_open)) }
        }

        private fun rectInContainer(view: View): android.graphics.Rect? {
            if (!view.isShown || view.width <= 0 || view.height <= 0) return null
            val rect = android.graphics.Rect(0, 0, view.width, view.height)
            return try {
                container.offsetDescendantRectToMyCoords(view, rect)
                rect
            } catch (_: IllegalArgumentException) { null }
        }

        private fun clearPendingTogglePreDraw() {
            pendingTogglePreDraw?.let { listener ->
                if (container.viewTreeObserver.isAlive) {
                    container.viewTreeObserver.removeOnPreDrawListener(listener)
                }
            }
            pendingTogglePreDraw = null
        }

        private fun resetTransforms() {
            clearPendingTogglePreDraw()
            for (c in covers) {
                c.animate().cancel()
                c.translationX = 0f; c.translationY = 0f; c.scaleX = 1f; c.scaleY = 1f; c.alpha = 1f
            }
            for (t in tiles.values) {
                t.animate().cancel()
                t.translationX = 0f; t.translationY = 0f; t.scaleX = 1f; t.scaleY = 1f; t.alpha = 1f
            }
            grid.animate().cancel()
            grid.alpha = 1f; grid.translationY = 0f
        }

        private fun applyExpansionLayout(open: Boolean) {
            if (expandedLayout == open) return
            expandedLayout = open
            val stacked = resources.configuration.fontScale >= 1.5f && resources.configuration.screenWidthDp < 600
            if (open) {
                container.setPadding(0, 0, 0, dp(16))
                body.orientation = LinearLayout.VERTICAL
                body.setPadding(0, 0, 0, 0)
                stack.visibility = View.GONE
                grid.visibility = View.VISIBLE
                info.setPadding(dp(16), dp(12), dp(16), 0)
                info.layoutParams = LinearLayout.LayoutParams(-1, -2)
            } else {
                container.setPadding(0, 0, 0, dp(12))
                body.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                body.setPadding(dp(12), dp(12), dp(16), 0)
                stack.visibility = View.VISIBLE
                grid.visibility = View.GONE
                if (stacked) {
                    info.setPadding(0, dp(8), 0, 0)
                    info.layoutParams = LinearLayout.LayoutParams(-1, -2)
                } else {
                    info.setPadding(dp(14), 0, 0, 0)
                    info.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                }
            }
        }

        private fun toggle() {
            resetTransforms()
            val opening = expandedIds.add(key)
            if (!opening) expandedIds.remove(key)
            val animEnabled = android.animation.ValueAnimator.areAnimatorsEnabled() &&
                container.isAttachedToWindow && container.width > 0
            val sourceRects = if (animEnabled) {
                if (opening) covers.map { rectInContainer(it) }
                else List(3) { i -> grid.getChildAt(i)?.let { rectInContainer(it) } }
            } else emptyList()
            val coverBitmaps = if (opening) covers.map { it.currentBitmap() }
                else List(3) { i -> (grid.getChildAt(i) as? BatchQueueTile)?.currentBitmap() }

            animateCardBounds(container, details = true)
            bind(model)

            if (opening) {
                for (i in 0 until minOf(3, grid.childCount)) {
                    (grid.getChildAt(i) as? BatchQueueTile)?.primeBitmap(coverBitmaps.getOrNull(i))
                }
            } else {
                for (i in covers.indices) {
                    covers[i].primeBitmap(coverBitmaps.getOrNull(i))
                }
            }

            if (animEnabled) {
                val ease = android.view.animation.PathInterpolator(.2f, 0f, 0f, 1f)
                val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (pendingTogglePreDraw === this) pendingTogglePreDraw = null
                        if (container.viewTreeObserver.isAlive) {
                            container.viewTreeObserver.removeOnPreDrawListener(this)
                        }
                        if ((key in expandedIds) != opening) return true
                        if (opening) {
                            for (i in 0 until grid.childCount) {
                                val tile = grid.getChildAt(i)
                                val src = sourceRects.getOrNull(i)
                                val dst = rectInContainer(tile)
                                if (src != null && dst != null && dst.width() > 0 && dst.height() > 0) {
                                    tile.pivotX = 0f
                                    tile.pivotY = 0f
                                    tile.translationX = (src.left - dst.left).toFloat()
                                    tile.translationY = (src.top - dst.top).toFloat()
                                    tile.scaleX = src.width().toFloat() / dst.width().toFloat()
                                    tile.scaleY = src.height().toFloat() / dst.height().toFloat()
                                    tile.alpha = 1f
                                    tile.animate()
                                        .translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                                        .setDuration(260L).setInterpolator(ease).start()
                                } else {
                                    tile.pivotX = tile.width / 2f
                                    tile.pivotY = tile.height / 2f
                                    tile.alpha = 0f
                                    tile.scaleX = 0.88f
                                    tile.scaleY = 0.88f
                                    tile.translationY = -dp(6).toFloat()
                                    val delayMs = ((i - 3).coerceIn(0, 6) * 18L)
                                    tile.animate()
                                        .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                                        .setStartDelay(delayMs).setDuration(220L).setInterpolator(ease).start()
                                }
                            }
                        } else {
                            for (i in covers.indices) {
                                val cover = covers[i]
                                if (cover.visibility != View.VISIBLE) continue
                                val src = sourceRects.getOrNull(i) ?: continue
                                val dst = rectInContainer(cover) ?: continue
                                if (dst.width() <= 0 || dst.height() <= 0) continue
                                cover.pivotX = 0f
                                cover.pivotY = 0f
                                cover.translationX = (src.left - dst.left).toFloat()
                                cover.translationY = (src.top - dst.top).toFloat()
                                cover.scaleX = src.width().toFloat() / dst.width().toFloat()
                                cover.scaleY = src.height().toFloat() / dst.height().toFloat()
                                cover.alpha = 1f
                                cover.animate()
                                    .translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                                    .setDuration(240L).setInterpolator(ease).start()
                            }
                        }
                        return true
                    }
                }
                pendingTogglePreDraw = listener
                container.viewTreeObserver.addOnPreDrawListener(listener)
            }
        }

        fun bind(row: BatchQueueRow) {
            model = row
            val receivingMore = row.tag.id in receiving
            val working = key in busyBatches || historyFlow.busy
            val active = row.running
            val open = key in expandedIds
            val ongoing = active != null || row.waiting || row.capturing || receivingMore
            title.setTextColor(if (active == null) muted else accent)
            val titleText = serial + "　" + getString(R.string.batch_queue_title, row.tag.total)
            if (title.text != titleText) title.text = titleText
            val statusText = when {
                row.complete -> getString(R.string.batch_queue_done)
                row.saved == 0 && active == null && row.waiting -> getString(R.string.text_8fb3a3261b43)
                row.saved == 0 && row.cancelled == row.jobs.size -> getString(R.string.batch_queue_cancelled,row.cancelled)
                else -> getString(R.string.batch_queue_saved,row.saved,row.tag.total)
            }
            if (status.text != statusText) status.text = statusText
            val first = row.first
            val format = when (first.format) {
                dev.filmroom.io.ExportFormat.TIFF16 -> "TIFF"
                dev.filmroom.io.ExportFormat.ULTRA_HDR -> "Ultra HDR"
                else -> first.format.name
            }
            val size = when (row.edge) {
                null -> getString(R.string.batch_queue_original)
                2560 -> getString(R.string.text_6bea77acefb3)
                4096 -> getString(R.string.flow_larger)
                else -> "${row.edge} px"
            }
            val details = buildList {
                if (active != null) add(getString(R.string.batch_queue_current,requireNotNull(active.batch).index+1,active.progress.label))
                else if (row.capturing || (receivingMore && !row.complete)) add(getString(R.string.text_544c342feaf0))
                if (row.paused > 0) add(getString(R.string.batch_queue_paused,row.paused))
                if (row.failed > 0) add(getString(R.string.batch_queue_failed,row.failed))
                if (row.failed + row.paused > 0) {
                    val reasons = mutableSetOf<String>()
                    for (item in row.jobs) {
                        if (item.state != ExportJobState.FAILED &&
                            !(item.state == ExportJobState.PAUSED && item.inputReady)) continue
                        val reason = item.localizedMessage?.takeIf { it.isNotBlank() } ?: continue
                        if (!reasons.add(reason)) continue
                        add(getString(R.string.batch_queue_current,requireNotNull(item.batch).index+1,reason))
                        if (!open) break
                    }
                }
                if (row.cancelled > 0 && row.cancelled != row.jobs.size) add(getString(R.string.batch_queue_cancelled,row.cancelled))
                if (!receivingMore && row.jobs.size < row.tag.total) add(getString(R.string.batch_queue_partial,row.tag.total-row.jobs.size))
                if (isEmpty()) add("$format · $size · ${first.parameters.outputColorSpace}")
            }.joinToString(" · ")
            if (meta.text != details) meta.text = details
            rail.visibility = if (ongoing && !row.complete) View.VISIBLE else View.GONE
            rail.show(row.fraction)
            applyExpansionLayout(open)
            if (open) {
                covers.forEach { it.release() }
                val ids = row.jobs.mapTo(hashSetOf()) { it.id }
                tiles.keys.filterNot { it in ids }.forEach { id ->
                    tiles.remove(id)?.let { it.release(); grid.removeView(it) }
                }
                for ((index, job) in row.jobs.withIndex()) {
                    val view = tiles.getOrPut(job.id) { tile(false) }
                    if (grid.getChildAt(index) !== view) {
                        if (view.parent === grid) grid.removeView(view)
                        grid.addView(view,index)
                    }
                    view.bind(job)
                }
            } else {
                for ((i,cover) in covers.withIndex()) {
                    val job = row.jobs.getOrNull(i)
                    cover.visibility = if (job == null) View.GONE else View.VISIBLE
                    if (job == null) cover.release() else cover.bind(job)
                }
                if (tiles.isNotEmpty()) {
                    tiles.values.forEach { it.release() }
                    tiles.clear()
                    grid.removeAllViews()
                }
            }
            val moreText = if (open) HistoryText.COLLAPSE.text(host) else getString(R.string.batch_queue_expand,row.jobs.size)
            if (more.text != moreText) {
                more.text = moreText
                more.setCompoundDrawablesRelative(BatchQueueChevron(accent,open).apply { setBounds(0,0,dp(18),dp(18)) },null,null,null)
                more.compoundDrawablePadding = dp(5)
            }
            cancel.visibility = if (row.canCancel || receivingMore && !row.complete) View.VISIBLE else View.GONE
            resume.visibility = if (row.canRetry && !ongoing) View.VISIBLE else View.GONE
            cancel.isEnabled = !working
            resume.isEnabled = !working
            // A recoverable failure survives global clear. Only this group's explicit,
            // warned deletion confirmation may discard that retry opportunity.
            remove.isEnabled = !working && !receivingMore && !row.canCancel
            remove.alpha = if (remove.isEnabled) 1f else .28f
            updateVisibility()
        }

        fun tileOffset(jobId: String?): Int {
            val tile = jobId?.let { tiles[it] } ?: return 0
            val base = body.top + grid.top
            val lower = base + tile.bottom
            return if (lower <= scroll.height) 0 else (base + tile.top - dp(12)).coerceAtLeast(0)
        }

        fun updateReadStatus(jobs: List<ExportJob>) {
            model = BatchQueueRow(jobs)
        }

        fun visibleCompletions(): List<ExportJob> {
            if (!::model.isInitialized || model.saved == 0 || !status.isShown) return emptyList()
            val visible = android.graphics.Rect()
            val viewport = android.graphics.Rect()
            if (!status.getGlobalVisibleRect(visible) || !scroll.getGlobalVisibleRect(viewport) ||
                !visible.intersect(viewport) || visible.height() < minOf(status.height,dp(16))) return emptyList()
            return model.jobs.filter { it.state == ExportJobState.COMPLETED && !it.completionViewed }
        }

        fun updateVisibility() {
            if (stack.visibility == View.VISIBLE) covers.forEach { it.updateVisibility() }
            if (grid.visibility == View.VISIBLE) tiles.values.forEach { it.updateVisibility() }
        }

        fun release() {
            resetTransforms()
            covers.forEach { it.release() }
            tiles.values.forEach { it.release() }
        }

        private fun runBatchAction(retry: Boolean) {
            val q = queue ?: return
            val row = model
            if (!busyBatches.add(key)) return
            bind(row)
            lifecycleScope.launch {
                var lease: ExportQueue.IntakeLease? = null
                try {
                    if (retry) {
                        val intake = ExportQueue.beginIntake(host)
                        lease = intake
                        withContext(NonCancellable + Dispatchers.IO) {
                            for (item in row.jobs) if (item.batchRetryable) q.retry(item.id,intake.generation)
                        }
                    } else q.cancelBatch(row.tag.id, allowResume = true)
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { toast(getString(if (retry) R.string.toast_resume else R.string.toast_cancel_failed)) }
                finally {
                    lease?.close()
                    busyBatches.remove(key)
                    if (!isDestroyed) render(q.jobs.value)
                }
            }
        }

        private fun deleteRecords() {
            val q = queue ?: return
            if (!remove.isEnabled) return
            val row = model
            val shown = row.jobs.associateBy { it.id }
            val snapshots = q.historySnapshot(shown.keys)
            // Never confirm a different set of saved photos from the one on screen.
            // The background "viewed" acknowledgement is not a change to the export.
            val current = q.jobs.value.filter { it.batch?.id == row.tag.id }
            if (snapshots.size != row.jobs.size || row.tag.id in q.batchIntakes.value ||
                current.size != row.jobs.size || current.any { job ->
                    val displayed = shown[job.id]
                    displayed !== job && displayed?.copy(completionViewed = job.completionViewed) != job
                }) {
                toast(HistoryText.PROTECTED.text(host))
                return
            }
            // A batch card is a single list entry. CLEAR has its own, independent preference.
            historyFlow.request(ExportHistoryAction.SINGLE, snapshots, batch = row)
        }
    }

    private inner class JobCard(private val id:String,private val number:Int) {
        var working=false
        private var latest:ExportJob?=null
        val container=LinearLayout(this@ExportQueueActivity).apply {
            orientation=LinearLayout.VERTICAL;tag="export-job:${this@JobCard.id}";setPadding(0,0,0,dp(16))
            background=surface(FilmroomPalette.surface,12)
            layoutParams=LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(20)}
        }
        private val title=label("",12f).apply{setTextColor(muted);letterSpacing=.04f}
        private val image=ExportPreviewView(this@ExportQueueActivity).apply{tag="job-thumbnail:${this@JobCard.id}";bindJob(this@JobCard.id)}
        private val previewPlaceholder=ImageView(this@ExportQueueActivity).apply{setImageResource(R.drawable.ic_gallery);imageTintList=android.content.res.ColorStateList.valueOf(muted);setPadding(dp(66),dp(66),dp(66),dp(66));contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_916bd97fb66f)}
        private val progress=label("",20f).apply{minLines=2;setTypeface(null,Typeface.NORMAL)}
        private val bar=ExportStageRail(this@ExportQueueActivity).apply{importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO}
        private val message=label("",13f).apply{setTextColor(muted)}
        private val facts=LinearLayout(this@ExportQueueActivity).apply {
            orientation=LinearLayout.VERTICAL
            tag="history-facts:${this@JobCard.id}"
        }
        private val diagnostics=label("",13f).apply {
            tag="history-raw:${this@JobCard.id}"
            setTextColor(muted)
            visibility=View.GONE
        }
        private val showDiagnostics=ExportPanelViews(this@ExportQueueActivity)
            .action(getString(R.string.queue_original_details)).apply {
                tag="history-diagnostics:${this@JobCard.id}"
                setOnClickListener {
                    it.haptic()
                    diagnostics.visibility=if(diagnostics.visibility==View.VISIBLE) View.GONE else View.VISIBLE
                }
            }
        private val retry=button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7c9691192f1b),true){action(id,true)}
        private val cancel=button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0f3be8738)){android.app.AlertDialog.Builder(this@ExportQueueActivity).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4c777c000d4a)).setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a008667aeb14)).setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_670ec25af841),null).setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_537d17f1c531)){_,_->action(id,false)}.show()}
        private val open=button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9c1ea2e60a71),true){}
        private val detail=button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_979a332955c8)){
            latest?.let { job ->
                animateCardBounds(container,details=true)
                if(!expandedIds.add(id))expandedIds.remove(id)
                bind(job)
            }
        }.apply{
            setCompoundDrawablesRelative(HistoryDetailIcon(muted).apply{setBounds(0,0,dp(18),dp(18))},null,null,null);compoundDrawablePadding=dp(6)
        }
        private val delete=button(HistoryText.DELETE.text(this@ExportQueueActivity)) { latest?.takeIf{historyRemovable(it)}?.let{historyDialog(it)} }.apply {
            tag="history-delete:${this@JobCard.id}"
            tooltipText=text
            setCompoundDrawablesRelative(HistoryActionIcon(muted,false).apply{setBounds(0,0,dp(18),dp(18))},null,null,null)
            compoundDrawablePadding=dp(6)
        }
        private val effect=button("") { latest?.let { job ->
            val names=arrayOf(getString(R.string.home_motion_table),getString(R.string.home_motion_finder))
            effectEntry?.close()
            val entry=dev.filmroom.effects.EffectPreviewEntry(this@ExportQueueActivity,job).also{effectEntry=it}
            var selected=false
            android.app.AlertDialog.Builder(this@ExportQueueActivity).setTitle(HistoryText.PHOTO_EFFECTS.text(this@ExportQueueActivity)).setAdapter(dev.filmroom.effects.EffectPickerAdapter(this@ExportQueueActivity,names)){dialog,which->
                (dialog as android.app.AlertDialog).listView.haptic()
                selected=true
                entry.launch(if(which==0)dev.filmroom.effects.EffectKind.LIGHT_TABLE else dev.filmroom.effects.EffectKind.OPTICAL_LEAK)
            }.setOnDismissListener{if(!selected)entry.close()}.show()
        }}.apply {
            tag="history-effects:${this@JobCard.id}"
            contentDescription=HistoryText.PHOTO_EFFECTS.text(this@ExportQueueActivity)
            tooltipText=contentDescription
            minWidth=dp(48);minimumWidth=dp(48);minHeight=dp(48);minimumHeight=dp(48)
            setPadding(dp(13),dp(13),dp(13),dp(13))
            backgroundTintList=null
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x30ffffff),surface(FilmroomPalette.raised,14),null)
            setCompoundDrawablesRelative(dev.filmroom.effects.EffectControlIcon("play",FilmroomPalette.accent).apply{setBounds(0,0,dp(22),dp(22))},null,null,null)
        }
        private lateinit var actions:WrappingActionLayout
        private var previewKey:String?=null
        private var previewVersion:String?=null
        private var previewCheckedAt=0L
        private var previewTask:Job?=null
        private var previewGeneration=0L
        private val sequence=previewSequences.get(id) ?: dev.filmroom.ui.ExportPreviewSequence().also{previewSequences.put(id,it)}
        private var sequenceTask:Job?=null
        private var introPending=false
        private var archivedUnavailable=false
        fun historyPreview() = image.currentFrame?.takeIf { !archivedUnavailable && previewPlaceholder.visibility!=View.VISIBLE }

        private var archivedOpenPending=false
        private fun presentingCompletion(job:ExportJob)=previewSequenceEnabled && sequence.active && job.state==ExportJobState.COMPLETED
        private fun presentVisuals(job:ExportJob) {
            // Finish every genuine image's visible dwell before showing Saved. This is
            // presentation only: durable completion, notifications and the next export
            // still follow the real save. The result action follows this card's status.
            val concise=updateCompactLayout(job)
            val finishing=presentingCompletion(job)
            val canOpen=job.state==ExportJobState.COMPLETED && (job.mediaUri!=null || job.archivedHistory) && !finishing
            val openVisibility=if(canOpen)View.VISIBLE else View.GONE
            // Timers and lifecycle recovery call this without another queue emission.
            // Bind the action with the rail/status so it cannot appear early or stay hidden.
            if(open.visibility!=openVisibility)open.visibility=openVisibility
            if(open.isEnabled!=canOpen)open.isEnabled=canOpen
            effect.visibility=openVisibility;effect.isEnabled=canOpen
            val completed=job.state==ExportJobState.COMPLETED && !job.archivedHistory
            val warning=completed && !job.metadataWarning.isNullOrBlank()
            val summary=when {
                job.archivedHistory && archivedUnavailable -> getString(R.string.backup_history_no_photos)
                completed -> listOfNotNull(
                    job.messageUi?.render()?.takeUnless { it==getString(R.string.text_1bd91a7d0c53) || it==getString(R.string.text_e0cc395f6b84) },
                    if(warning) getString(if(concise) R.string.flow_metadata else R.string.queue_metadata_warning) else null
                ).joinToString("\n")
                else -> job.localizedMessage.orEmpty()
            }
            if(message.text.toString()!=summary)message.text=summary
            message.setTextColor(when { warning->accent;job.state==ExportJobState.FAILED->ink;else->muted })
            val messageVisibility=if(!finishing && summary.isNotBlank())View.VISIBLE else View.GONE
            if(message.visibility!=messageVisibility)message.visibility=messageVisibility
            rememberPresentation(id,sequence.active)
            val (stage,percent)=sequence.constrainProgress(job.progress.displayStage,job.progress.displayPercent,job.progress.measured)
            val visibility=if(!job.archivedHistory && (finishing || job.state in setOf(ExportJobState.RUNNING,ExportJobState.PAUSED,ExportJobState.FAILED)))View.VISIBLE else View.GONE
            if(bar.visibility!=visibility)bar.visibility=visibility
            bar.bind(stage,percent,!sequence.active && job.state==ExportJobState.COMPLETED && job.progress.stage==8 && job.progress.percent==100,job.state==ExportJobState.RUNNING || finishing)
            // Failure, cancellation and pause are immediate. Success text follows the
            // same presentation clock as the rail and the final full-size photograph.
            val minLines=if(finishing || job.state in setOf(ExportJobState.RUNNING,ExportJobState.PAUSED,ExportJobState.FAILED))2 else 1
            if(progress.minLines!=minLines)progress.minLines=minLines
            val text=if(sequence.active && (job.state==ExportJobState.RUNNING || finishing))
                (if(stage==7)dev.filmroom.engine.ExportDisplayProgress(7,(percent ?: 0).toLong(),if(percent==null)0 else 100,measured=percent!=null)
                else dev.filmroom.engine.ExportDisplayProgress(stage,visual=dev.filmroom.engine.ExportVisualProgress(stage,percent))).compactText
                else ExportJobPresentation.from(job).progress
            // Called by layout/viewport observers: rewriting identical text would request
            // another layout and feed the observer forever, even with no progress change.
            if(progress.text.toString()!=text)progress.text=android.text.SpannableString(text).apply {
                val line=indexOf('\n')
                if(line>=0){setSpan(android.text.style.RelativeSizeSpan(.65f),line+1,length,0);setSpan(android.text.style.ForegroundColorSpan(muted),line+1,length,0)}
            }
        }
        private fun scheduleSequence(visible:Boolean) {
            sequenceTask?.cancel();sequenceTask=null
            if(!visible || !sequence.active)return
            val remaining=sequence.remaining(previewClock())
            sequenceTask=lifecycleScope.launch {
                // Poll genuine late previews while visible, including after actual completion.
                delay(if(remaining>0)remaining else 300)
                sequenceTask=null;sequence.finish(previewClock());previewKey=null
                latest?.let{presentVisuals(it)}
                updateThumbnailVisibility()
            }
        }
        private lateinit var previewFrame:FrameLayout
        private lateinit var info:LinearLayout
        private lateinit var body:LinearLayout
        private val wide=resources.configuration.screenWidthDp>=600
        private var compact:Boolean?=null
        init {
            // A fixed photographic frame: loading and real source/negative/final swaps never move text.
            previewFrame=FrameLayout(this@ExportQueueActivity).apply {
                background=surface(FilmroomPalette.inset,10);clipToOutline=true
                addView(image,FrameLayout.LayoutParams(-1,-1))
                addView(previewPlaceholder,FrameLayout.LayoutParams(-1,-1))
            }
            info=LinearLayout(this@ExportQueueActivity).apply {
                orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(12),dp(16),0)
                addView(title);addView(progress)
                addView(bar,LinearLayout.LayoutParams(-1,dp(4)).apply{topMargin=dp(10);bottomMargin=dp(8)})
                addView(message)

                addView(facts)
                addView(showDiagnostics)
                addView(diagnostics)
            }
            body=LinearLayout(this@ExportQueueActivity).apply {
                orientation=if(wide)LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                gravity=android.view.Gravity.TOP
                addView(previewFrame,LinearLayout.LayoutParams(if(wide)dp(224)else -1,dp(if(wide)180 else 176)))
                addView(info,if(wide)LinearLayout.LayoutParams(0,-2,1f)else LinearLayout.LayoutParams(-1,-2))
            }
            container.addView(body)
            actions=WrappingActionLayout(this@ExportQueueActivity,dp(4)).apply{
                val narrow=resources.configuration.screenWidthDp <= 340
                val inset=dp(if(narrow)8 else 12)
                setPadding(inset,dp(6),inset,0)
                // Preserve the label size, icons and minimum targets in both detail states.
                for (button in listOf(open,detail,delete)) {
                    val side=dp(if(narrow)7 else if(button===open)14 else 10)
                    button.setPadding(side,dp(8),side,dp(8))
                    button.setSingleLine(false)
                    button.ellipsize=null
                }
                addView(retry);addView(open);addView(detail);addView(delete);addView(effect);addView(cancel)
                keepWithNext=delete
            }
            container.addView(actions,LinearLayout.LayoutParams(-1,-2))
        }
        private fun updateCompactLayout(job:ExportJob):Boolean {
            val finishingPresentation=presentingCompletion(job)
            val concise=job.state in setOf(ExportJobState.PENDING,ExportJobState.RETRY,ExportJobState.COMPLETED,ExportJobState.CANCELLED) && id !in expandedIds && !finishingPresentation
            if(compact!=concise) {
                val anchor=if(compact!=null && scroll.scrollY>0 && container.bottom<=scroll.scrollY)
                    orderedRows.entries.firstOrNull{it.value.bottom>scroll.scrollY}?.let{it.key to (scroll.scrollY-it.value.top)} else null
                if(compact==false && concise && job.state==ExportJobState.COMPLETED && facts.visibility!=View.VISIBLE)
                    animateCardBounds(container)
                compact=concise
                val inset=dp(if(concise)24 else 66);previewPlaceholder.setPadding(inset,inset,inset,inset)
                val horizontal=wide || (concise && resources.configuration.fontScale<1.5f)
                body.orientation=if(horizontal)LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                // Compact photographs sit inside the card rather than sharing its outer edge.
                // Trade 12dp of image width for the inset, preserving the text/action column width.
                container.setPadding(0,0,0,dp(if(concise)12 else 16))
                previewFrame.layoutParams=LinearLayout.LayoutParams(if(horizontal)dp(if(concise)92 else 224)else -1,dp(if(concise)100 else if(wide)180 else 176)).apply {
                    if(concise){marginStart=dp(12);topMargin=dp(12);if(!horizontal)marginEnd=dp(12)}
                }
                info.layoutParams=if(horizontal)LinearLayout.LayoutParams(0,-2,1f)else LinearLayout.LayoutParams(-1,-2)
                anchor?.let{saved->afterRowsLayout{orderedRows[saved.first]?.let{scroll.scrollTo(0,it.top+saved.second)}}}
            }
            return concise
        }
        private fun detailLabel(){
            val expanded=id in expandedIds
            val full=dev.filmroom.i18n.L10n.text(if(expanded)R.string.text_0ae7312510f4 else R.string.text_979a332955c8)
            detail.text=if(expanded)HistoryText.COLLAPSE.text(this@ExportQueueActivity) else full
            detail.tooltipText=full
        }
        fun resumeCompleted(job:ExportJob) {
            val old=latest ?: return
            if(old.state!=ExportJobState.RUNNING || old.createdAt!=job.createdAt)return
            // Retire in-flight work before using the normal timeline, including
            // any genuine remaining negative or positive dwell.
            pauseVisuals()
            bind(job)
        }
        fun bind(job:ExportJob) {
            val previous=latest
            latest=job
            if(previous==null && sequence.active && !pendingPresentation(id))sequence.reset()
            if(job.state in setOf(ExportJobState.PENDING,ExportJobState.RETRY) ||
                (previous!=null && job.progress.stage<previous.progress.stage))sequence.reset()
            if(!job.archivedHistory && previewSequenceEnabled && !sequence.started && job.state in setOf(ExportJobState.RUNNING,ExportJobState.COMPLETED)) {
                val startedAt=queue?.store?.directory(id)?.let(ScanPreviewStore::startedAtMillis)
                // Unread alone does not start a replay. Recent background completion
                // recovers only the remainder proven by this attempt's real artifacts.
                if(job.state==ExportJobState.RUNNING || (!job.completionViewed && startedAt!=null)) {
                    sequence.start()
                    if(job.state==ExportJobState.RUNNING && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        (startedAt==null || startedAt>=foregroundSince))sequence.visibility(true,previewClock())
                }
            }
            refreshSequenceTimeline(job)
            sequence.finish(previewClock())
            if(!previewSequenceEnabled || job.state in setOf(ExportJobState.FAILED,ExportJobState.CANCELLED,ExportJobState.PAUSED)) {
                sequence.stop();sequenceTask?.cancel();sequenceTask=null
                if(job.state in setOf(ExportJobState.FAILED,ExportJobState.CANCELLED,ExportJobState.PAUSED)) {
                    previewGeneration++;previewTask?.cancel();previewKey=null
                }
            }
            if(job.state==ExportJobState.RUNNING && job.progress.displayStage==1 && seenIntro.get(id)!=true){introPending=true;seenIntro.put(id,true)}
            if(job.progress.displayStage>1)introPending=false
            if(previous!=null && previous!=job && previous.copy(completionViewed=job.completionViewed)==job)return
            val presentation=ExportJobPresentation.from(job)
            val stock=stockNames[job.parameters.filmStock] ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a97cb6107f92)
            val stateLabel=if(job.state in setOf(ExportJobState.COMPLETED,ExportJobState.CANCELLED,ExportJobState.FAILED,ExportJobState.PENDING,ExportJobState.RETRY))""else "${presentation.status} · "
            title.text="${number.toString().padStart(2,'0')}   $stateLabel$stock"
            title.setTextColor(if(job.state==ExportJobState.RUNNING)accent else muted)
            presentVisuals(job)
            progress.setTextColor(if(job.state==ExportJobState.FAILED)Color.rgb(239,181,157)else ink)
            retry.visibility=if(presentation.canRetry)View.VISIBLE else View.GONE;retry.text=if(job.state==ExportJobState.PAUSED)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7c9691192f1b)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b8784c8dd563)
            cancel.visibility=if(presentation.canCancel && !historyRemovable(job))View.VISIBLE else View.GONE
            delete.isEnabled=historyRemovable(job) && !working && !historyFlow.busy
            delete.alpha=if(delete.isEnabled)1f else .28f
            delete.contentDescription=HistoryText.DELETE_A11Y.text(this@ExportQueueActivity,number) + if(!delete.isEnabled) " · "+HistoryText.DISABLED.text(this@ExportQueueActivity) else ""
            retry.isEnabled=!working && queue?.store?.historyReserved(id)!=true;cancel.isEnabled=!working && queue?.store?.historyReserved(id)!=true;retry.alpha=if(working).45f else 1f;cancel.alpha=retry.alpha
            retry.contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_183e988f1288, number, retry.text);cancel.contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_38952e7e372e, number);open.contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3f3f6c8c5093, number);detail.contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a9e8a732c910, number)
            open.setOnClickListener {
                val ready=latest?.takeIf{it.state==ExportJobState.COMPLETED && (it.mediaUri!=null || it.archivedHistory) && !presentingCompletion(it)} ?: return@setOnClickListener
                if(archivedOpenPending || isRepeatOpen(ready.mediaUri)) return@setOnClickListener
                it.haptic()
                archivedOpenPending=true
                lifecycleScope.launch {
                    try {
                    val readable = !ready.archivedHistory || withContext(Dispatchers.IO) {
                        dev.filmroom.export.BackupMediaLink.inspectLogged(this@ExportQueueActivity, ready)==BackupMediaLink.Status.READABLE
                    }
                    if(cards[id] !== this@JobCard || latest?.mediaUri != ready.mediaUri || isRepeatOpen(ready.mediaUri) ||
                        !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
                    if(!readable) { archivedPhotoAccess.offer(ready.id); return@launch }
                    try{
                        startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(ready.mediaUri)).apply{addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)})
                        lastOpenedUri=ready.mediaUri
                        openedAt=android.os.SystemClock.elapsedRealtime()
                    }
                    catch(e:Exception){toast(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.toast_open))}
                    } finally { archivedOpenPending=false }
                }
            }
            val expanded=id in expandedIds
            facts.visibility=if(expanded)View.VISIBLE else View.GONE
            if(expanded)bindFacts(job,stock)
            val raw=job.originalDiagnostics
            if(!expanded || raw.isNullOrBlank() || raw!=previous?.originalDiagnostics)diagnostics.visibility=View.GONE
            diagnostics.text=raw.orEmpty()
            showDiagnostics.visibility=if(expanded && !raw.isNullOrBlank())View.VISIBLE else View.GONE
            detailLabel()
            updateThumbnailVisibility()
        }
        private fun bindFacts(job:ExportJob,stock:String) {
            val format=when(job.format){
                dev.filmroom.io.ExportFormat.ULTRA_HDR->getString(R.string.export_ultra_hdr)
                dev.filmroom.io.ExportFormat.TIFF16->"TIFF"
                else->job.format.name
            }
            val output=if(job.liveEffect!=null) "Live Photo"+(job.liveOutputSize?.let{" · ${it.width} × ${it.height}"} ?: "")
                else "${job.outputWidth} × ${job.outputHeight} · $format"
            val items=buildList<Pair<Int,String>> {
                if(job.archivedHistory) add(R.string.flow_source to getString(R.string.backup_history_archived))
                else if(job.state in setOf(ExportJobState.COMPLETED,ExportJobState.CANCELLED))
                    add(R.string.flow_progress to job.progress.compactText.replace('\n',' '))
                add(R.string.flow_output to output)
                add(R.string.flow_film to stock)
                if(!job.archivedHistory)add(R.string.flow_space to job.parameters.outputColorSpace)
                if(job.state==ExportJobState.PAUSED && job.inputReady)
                    add(R.string.flow_progress to getString(R.string.text_3be614977d5d).trim())
            }
            // Keep the same views while progress changes; only rebuild when the field set changes.
            if(facts.childCount!=items.size) {
                facts.removeAllViews()
                repeat(items.size) {
                    val stacked=resources.configuration.fontScale>1.45f
                    facts.addView(LinearLayout(this@ExportQueueActivity).apply {
                        orientation=if(stacked)LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                        addView(label("",13f).apply{setTextColor(muted)},if(stacked) LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(0,-2,.34f))
                        addView(label("",13f),if(stacked) LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(0,-2,.66f))
                    })
                }
            }
            items.forEachIndexed { index, (title,value) ->
                val row=facts.getChildAt(index) as LinearLayout
                (row.getChildAt(0) as TextView).text=getString(title)
                (row.getChildAt(1) as TextView).text=value
            }
        }
        fun visibleCompletion():ExportJob? {
            val job=latest ?: return null
            if(job.state!=ExportJobState.COMPLETED || presentingCompletion(job) || job.completionViewed || !progress.isShown)return null
            val visible=android.graphics.Rect()
            val viewport=android.graphics.Rect()
            // Require the status text, not just an edge of a thumbnail, to be visible.
            if(!progress.getGlobalVisibleRect(visible) || !scroll.getGlobalVisibleRect(viewport))return null
            return job.takeIf{visible.intersect(viewport) && visible.width()>0 && visible.height()>=minOf(progress.height,dp(16))}
        }
        private fun refreshSequenceTimeline(job:ExportJob) {
            if(!sequence.needsTimeline)return
            val dir=queue?.store?.directory(id) ?: return
            val start=ScanPreviewStore.startedAtMillis(dir)
            val now=previewClock();val wall=previewWallClock()
            fun clock(time:Long?)=time?.takeIf{it>0}?.let{now-(wall-it).coerceAtLeast(0)}
            val originalAt=start?.let { began ->
                File(dir,"original-preview.jpg").takeIf{it.isFile && it.length()>0}?.let{maxOf(began,it.lastModified())}
            }
            val negativeAt=NegativePreviewStore.readyAtMillis(dir)
            val scan=ScanPreviewStore.select(dir)
            val final=File(dir,"final-preview.jpg").takeIf{job.state==ExportJobState.COMPLETED && it.isFile && it.length()>0}
            val positiveAt=listOfNotNull(scan,final).map{it.lastModified()}.filter{start==null || it>=start}.minOrNull()
            sequence.timeline(clock(originalAt),clock(negativeAt),clock(positiveAt),
                !NegativePreviewStore.pending(dir) && (job.state==ExportJobState.COMPLETED || job.progress.displayStage>=6))
        }
        fun pauseVisuals(){sequence.visibility(false,previewClock());sequenceTask?.cancel();sequenceTask=null;bar.pause();image.setForeground(false);previewGeneration++;previewTask?.cancel();previewKey=null}
        private fun updateArchivedThumbnail(job: ExportJob) {
            if(container.height == 0) return
            val near = container.bottom >= scroll.scrollY-dp(160) && container.top <= scroll.scrollY+scroll.height+dp(160)
            if(!near || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                previewGeneration++; previewTask?.cancel(); previewTask=null; previewKey=null
                image.release(); previewPlaceholder.visibility=View.VISIBLE; return
            }
            val key="archive:${job.mediaUri}"
            if(previewKey == key) return
            previewKey=key; previewTask?.cancel(); val generation=++previewGeneration
            previewTask=lifecycleScope.launch {
                var owned:android.graphics.Bitmap?=null
                try {
                    withContext(Dispatchers.IO) {
                        owned=if(dev.filmroom.export.BackupMediaLink.readable(this@ExportQueueActivity,job)) {
                            try { savedThumbnailDecoder(job.mediaUri!!) } catch(_:OutOfMemoryError) { null }
                        } else null
                    }
                    if(generation != previewGeneration || latest?.mediaUri != job.mediaUri) return@launch
                    val bitmap=owned
                    archivedUnavailable=bitmap==null
                    if(bitmap != null) {
                        image.show(bitmap,key,false,0L); owned=null; image.setForeground(true)
                        previewPlaceholder.visibility=View.GONE; message.text=""; message.visibility=View.GONE
                    } else {
                        image.release(); previewPlaceholder.visibility=View.VISIBLE
                        previewPlaceholder.contentDescription=getString(R.string.backup_history_no_photos)
                        message.text=getString(R.string.backup_history_no_photos); message.visibility=View.VISIBLE
                    }
                } catch(c:CancellationException) { throw c }
                  catch(_:Exception) { if(generation==previewGeneration) { archivedUnavailable=true;message.text=getString(R.string.backup_history_no_photos);message.visibility=View.VISIBLE } }
                finally {owned?.recycle()}
            }
        }
        fun updateThumbnailVisibility() {
            val job=latest ?: return
            if(job.archivedHistory){
                updateArchivedThumbnail(job)
                return
            }
            if(container.height==0)return
            // Keep only viewport-adjacent thumbnails alive; long histories cannot retain one bitmap per job.
            val near=container.bottom>=scroll.scrollY-dp(160) && container.top<=scroll.scrollY+scroll.height+dp(160)
            val visible=container.bottom>scroll.scrollY && container.top<scroll.scrollY+scroll.height && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            bar.setViewportVisible(visible)
            image.setForeground(visible)
            refreshSequenceTimeline(job)
            sequence.visibility(visible,previewClock())
            sequence.finish(previewClock());presentVisuals(job);scheduleSequence(visible)
            if(job.state==ExportJobState.COMPLETED && !sequence.active && previewVersion?.contains("negative-preview")==true) {
                image.release();previewVersion=null;previewPlaceholder.visibility=View.VISIBLE
            }
            val visibleStage=sequence.constrain(job.progress.displayStage,job.progress.displayPercent).first
            image.setBreathing((job.state==ExportJobState.RUNNING || sequence.active) && visibleStage in 2..4 && previewVersion?.contains("negative-preview")!=true,visibleStage==3)
            if(!near){previewGeneration++;previewTask?.cancel();image.release();previewPlaceholder.visibility=View.VISIBLE;previewVersion=null;previewKey=null;return}
            if(!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))return
            if(job.state in setOf(ExportJobState.CANCELLED,ExportJobState.FAILED) && previewVersion!=null)return
            val dir=queue?.store?.directory(id) ?: return
            val stageFourComplete=job.progress.displayStage==4 && job.progress.displayPercent==100
            val sequenceActive=sequence.active
            val sequencePhase=sequence.phase
            val negativeName=sequence.negativeName
            val sequenceHolding=sequence.remaining(previewClock())>0
            val previewAttempt=ScanPreviewStore.token(dir)
            val finalFile=File(dir,"final-preview.jpg")
            val finalRevision="${finalFile.lastModified()}:${finalFile.length()}"
            val key="${job.state}:${job.progress.displayStage}:$stageFourComplete:$sequenceActive:$sequencePhase:$sequenceHolding:$previewAttempt:$finalRevision"
            val now=android.os.SystemClock.elapsedRealtime()
            if(previewKey!=key || now-previewCheckedAt>=1000){
                previewKey=key;previewCheckedAt=now;previewTask?.cancel()
                val generation=++previewGeneration
                previewTask=lifecycleScope.launch {
                    val knownVersion=previewVersion
                    var ownedBitmap:android.graphics.Bitmap?=null
                    try {
                    val (loadedPreview,positiveUnavailable,negativeAvailable)=withContext(Dispatchers.IO){
                        val diskSelection=ExportPreviewSelection.select(dir,job.state,job.progress.displayStage,stageFourComplete,negativeName)
                        fun positive(file:File?)=file?.name=="final-preview.jpg" || file?.name?.startsWith("scan-preview-")==true
                        // Missing final derivatives are repaired in memory from the saved photograph.
                        // Do not race the queue's atomic disk writer or use a negative as the result.
                        val newest=if(job.state==ExportJobState.COMPLETED && job.mediaUri!=null && !positive(diskSelection.file))
                            ExportPreviewSelection(finalFile,dev.filmroom.i18n.L10n.text(R.string.text_1a418b9270f7)) else diskSelection
                        var positiveUnavailable= !positive(newest.file)
                        val original=ExportPreviewSelection.select(dir,ExportJobState.RUNNING,1)
                        val negative=ExportPreviewSelection.select(dir,ExportJobState.RUNNING,5,negativeName=negativeName)
                        var negativeAvailable=NegativePreviewStore.isNegative(negative.file)
                        val pendingNegative= !NegativePreviewStore.isNegative(negative.file) && (NegativePreviewStore.pending(dir) || job.state==ExportJobState.RUNNING)
                        val selected=when {
                            sequenceActive && sequencePhase<=1 && pendingNegative && original.file?.name=="original-preview.jpg"->original
                            sequenceActive && sequencePhase<=1 && (sequencePhase==0 || sequenceHolding) && original.file?.name=="original-preview.jpg"->original
                            sequenceActive && sequencePhase<=2 && NegativePreviewStore.isNegative(negative.file) &&
                                ((sequencePhase==2 && (sequenceHolding || !positive(newest.file))) || (sequencePhase<2 && positive(newest.file)))->negative
                            else->newest
                        }
                        suspend fun load(selected:ExportPreviewSelection):Triple<ExportPreviewSelection,String,android.graphics.Bitmap?> {
                        val contour=selected.file?.name=="original-preview.jpg" && job.progress.displayStage>=1 && (sequenceActive || job.state !in setOf(ExportJobState.PENDING,ExportJobState.RETRY,ExportJobState.COMPLETED))
                        val version=selected.file?.let{"${it.name}:${it.lastModified()}:${it.length()}:${if(contour)"v${ExportContourCache.VERSION}:contour" else "photo"}"} ?: "absent"
                        currentCoroutineContext().ensureActive()
                        val cachedContour=if(contour && version!=knownVersion)ExportContourCache.find("$id:$version")else null
                        val bitmap=if(version!=knownVersion)cachedContour ?: selected.file?.let { file ->
                            try {((try{if(file.isFile && file.length()>0)thumbnailDecoder(file)else null}catch(c:CancellationException){throw c}catch(_:Exception){null}catch(_:OutOfMemoryError){null}) ?: if(positive(file) && job.state==ExportJobState.COMPLETED && job.mediaUri!=null)
                                try{savedThumbnailDecoder(job.mediaUri)}catch(c:CancellationException){throw c}catch(_:Exception){null}catch(_:OutOfMemoryError){null}
                                else null)?.let { decoded ->
                                // Old installations retain 240px final thumbnails. Read only a
                                // bounded display derivative from the saved media, off-thread;
                                // permission/decode/budget failures keep the old valid pixels.
                                val source=if(file.name=="final-preview.jpg" && job.state==ExportJobState.COMPLETED &&
                                    job.mediaUri!=null && maxOf(decoded.width,decoded.height)<ExportFinalPreview.MAX_EDGE) {
                                    val upgraded=try {savedThumbnailDecoder(job.mediaUri)}catch(c:CancellationException){decoded.recycle();throw c}catch(_:Exception){null}catch(_:OutOfMemoryError){null}
                                    if(upgraded!=null && maxOf(upgraded.width,upgraded.height)>maxOf(decoded.width,decoded.height)) {
                                        decoded.recycle();upgraded
                                    }else {upgraded?.takeUnless{it===decoded}?.recycle();decoded}
                                }else decoded
                                if(contour)try {
                                    val cacheKey="$id:$version"
                                    val context=currentCoroutineContext()
                                    context.ensureActive()
                                    ExportContourCache.find(cacheKey) ?: dev.filmroom.border.BorderMemoryAdmission.withBudget(
                                        ExportContourCache.WORKING_BYTES,{dev.filmroom.engine.NativeWorkReservations.snapshot(this@ExportQueueActivity)}
                                    ) {ExportContourCache.get(cacheKey,source){context.ensureActive()}}
                                } finally {source.recycle()} else source.also{ownedBitmap=it}
                            }}catch(c:CancellationException){throw c}catch(_:OutOfMemoryError){null}catch(_:Exception){null}
                        }else null
                        if(positive(selected.file) && version!=knownVersion)positiveUnavailable=bitmap==null
                        if(NegativePreviewStore.isNegative(selected.file))negativeAvailable=bitmap!=null || version==knownVersion
                        return Triple(selected,version,bitmap)
                        }
                        val alternatives=if(sequenceActive && sequencePhase<=2)NegativePreviewStore.alternatives(dir,negativeName).map{ExportPreviewSelection(it,negative.label)}else emptyList()
                        val candidates=(listOf(selected)+alternatives+listOfNotNull(newest.takeUnless{sequenceActive && sequencePhase<=1 && (pendingNegative || NegativePreviewStore.pending(dir))})).distinctBy{it.file}
                        var loaded=load(candidates.first())
                        for(candidate in candidates.drop(1)) {
                            if(loaded.third!=null || loaded.second==knownVersion)break
                            loaded=load(candidate)
                        }
                        Triple(loaded,positiveUnavailable,negativeAvailable)
                    }
                    val (selection,version,bitmap)=loadedPreview
                    val scanStillCurrent=ScanPreviewStore.token(dir)==previewAttempt && (selection.file?.let { file ->
                        when {NegativePreviewStore.isNegative(file)->NegativePreviewStore.current(dir,file)
                            file.name.startsWith("scan-preview-")->ScanPreviewStore.select(dir)?.name==file.name
                            else->true}
                    } ?: true)
                    val selectedPhase=when {version.endsWith(":contour")->1;NegativePreviewStore.isNegative(selection.file)->2;else->3}
                    if(scanStillCurrent && previewGeneration==generation && previewKey==key && version!=previewVersion && bitmap!=null && (!sequence.active || selectedPhase>=sequence.phase)){
                        val intro=(introPending || (sequence.active && sequence.phase==0)) && version.endsWith(":contour")
                        introPending=false;previewVersion=version
                        val shownPhase=selectedPhase
                        if(shownPhase==2)selection.file?.name?.let{sequence.rememberNegative(it)}
                        sequence.shown(shownPhase,previewClock())
                        // The fade is inside the 500ms phase, including a short remainder
                        // recovered after backgrounding, rotation or a late image decode.
                        val negativeFile=selection.file
                        val onDraw:(()->Unit)?=if(shownPhase==2 && previewAttempt!=null && negativeFile!=null)
                            ({ NegativePreviewDiagnostics.drawn(previewAttempt,negativeFile) }) else null
                        image.show(bitmap,version,intro,if(sequence.active)sequence.remaining(previewClock())else ExportPreviewView.FADE_DURATION_MS,onDraw)
                        presentVisuals(latest ?: job);scheduleSequence(visible)
                        ownedBitmap=null // Ownership transferred only after acceptance; cached contours are never owned.
                        val shownStage=sequence.constrain(job.progress.displayStage,job.progress.displayPercent).first
                        image.setBreathing((job.state==ExportJobState.RUNNING || sequence.active) && shownStage in 2..4 && !NegativePreviewStore.isNegative(selection.file),shownStage==3)
                        previewPlaceholder.visibility=View.GONE
                        image.contentDescription=if(version.endsWith(":contour"))dev.filmroom.i18n.L10n.text(R.string.export_progress_preview)else selection.label
                        // Fixed slot; a failed or cancelled load never clears an already visible frame.
                    }
                    // A held original/negative selection can return after its dwell
                    // expires. That does not mean the next real artifact is absent.
                    val noPositive=job.state==ExportJobState.COMPLETED && sequence.phase>=1 && sequence.remaining(previewClock())==0L &&
                        positiveUnavailable && (sequence.phase>=2 || !negativeAvailable)
                    if(scanStillCurrent && previewGeneration==generation && previewKey==key &&
                        (noPositive || (bitmap==null && version!=previewVersion)) && job.state==ExportJobState.COMPLETED && !NegativePreviewStore.pending(dir)) {
                        sequence.stop();sequenceTask?.cancel();sequenceTask=null;presentVisuals(job)
                        if(previewVersion?.contains("negative-preview")==true) {
                            image.release();previewVersion=null;previewPlaceholder.visibility=View.VISIBLE
                        }
                    }
                    } finally {ownedBitmap?.recycle()}
                }
            }
        }
    }
    private fun decodeThumbnail(file:File):android.graphics.Bitmap? {
        val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true};BitmapFactory.decodeFile(file.path,bounds)
        val edge=when {NegativePreviewStore.isNegative(file)->NegativePreviewStore.MAX_EDGE
            file.name=="final-preview.jpg"->ExportFinalPreview.MAX_EDGE
            file.name.startsWith("scan-preview-")->ScanPreviewStore.MAX_EDGE
            else->480}
        var sample=1;while(maxOf(bounds.outWidth,bounds.outHeight)/sample>edge)sample*=2
        return BitmapFactory.decodeFile(file.path,BitmapFactory.Options().apply{inSampleSize=sample})
    }
}

internal data class ExportJobPresentation(val status:String,val progress:String,val canRetry:Boolean,val canCancel:Boolean) {
    companion object {
        fun from(job:ExportJob):ExportJobPresentation {
            if(job.archivedHistory)return ExportJobPresentation(dev.filmroom.i18n.L10n.text(R.string.backup_history_archived),dev.filmroom.i18n.L10n.text(R.string.backup_history_archived),false,false)
            return ExportJobPresentation(when(job.state){
            ExportJobState.PENDING,ExportJobState.RETRY->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8fb3a3261b43)
            ExportJobState.RUNNING->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9aaf67962338)
            ExportJobState.PAUSED->if(job.inputReady)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_eb0c326b60ae)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_544c342feaf0)
            ExportJobState.COMPLETED->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1bd91a7d0c53)
            ExportJobState.FAILED->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6e4445df6957)
            ExportJobState.CANCELLED->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a37778f17c5f)
        },when(job.state){
            ExportJobState.PENDING,ExportJobState.RETRY->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8fb3a3261b43)
            ExportJobState.COMPLETED->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1bd91a7d0c53)
            ExportJobState.CANCELLED->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a37778f17c5f)
            ExportJobState.FAILED->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a15bc3b4bd3e, job.progress.label, job.progress.displayStage)+(job.progress.displayPercent?.let{" · $it%"} ?: "")
            else->job.progress.compactText
        },job.canRetry && job.state in setOf(ExportJobState.PAUSED,ExportJobState.FAILED),!job.terminal)
        }
    }
}
internal data class ExportPreviewSelection(val file:File?,val label:String) {
    companion object {
        fun select(dir:File,state:ExportJobState,stage:Int=8,stageFourComplete:Boolean=false,negativeName:String?=null):ExportPreviewSelection {
            val scan=if((state==ExportJobState.RUNNING && stage>=6) || state==ExportJobState.COMPLETED)ScanPreviewStore.select(dir)else null
            val final=File(dir,"final-preview.jpg");val negative=NegativePreviewStore.select(dir,negativeName);val original=File(dir,"original-preview.jpg")
            return when {
                state==ExportJobState.COMPLETED && final.isFile && final.length()>0->ExportPreviewSelection(final,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1a418b9270f7))
                scan!=null->ExportPreviewSelection(scan,dev.filmroom.i18n.L10n.text(R.string.export_progress_preview))
                (stage>=5 || (stage==4 && stageFourComplete)) && state !in setOf(ExportJobState.CANCELLED,ExportJobState.COMPLETED) && negative!=null->ExportPreviewSelection(negative,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_37eb7c18d5ef))
                original.isFile && original.length()>0->ExportPreviewSelection(original,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0b00a78a5faa))
                else->ExportPreviewSelection(null,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e3c1f7706839))
            }
        }
    }
}

/** Original 24-unit vector paths, matched 1.7-unit round strokes. No borrowed glyphs. */
internal class HistoryActionIcon(private val color:Int,private val clear:Boolean):android.graphics.drawable.Drawable(){
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{style=android.graphics.Paint.Style.STROKE;strokeWidth=1.7f;strokeCap=android.graphics.Paint.Cap.ROUND;strokeJoin=android.graphics.Paint.Join.ROUND;color=this@HistoryActionIcon.color}
    override fun draw(c:android.graphics.Canvas){
        val save=c.save();c.translate(bounds.left.toFloat(),bounds.top.toFloat());c.scale(bounds.width()/24f,bounds.height()/24f)
        val p=android.graphics.Path()
        if(clear){p.moveTo(4f,5f);p.lineTo(20f,5f);p.moveTo(4f,10f);p.lineTo(17f,10f);p.moveTo(4f,15f);p.lineTo(10f,15f);p.moveTo(4f,20f);p.lineTo(9f,20f);p.moveTo(15f,15f);p.lineTo(21f,21f);p.moveTo(21f,15f);p.lineTo(15f,21f)}
        else {p.moveTo(4f,6f);p.lineTo(20f,6f);p.moveTo(9f,6f);p.lineTo(9f,3f);p.lineTo(15f,3f);p.lineTo(15f,6f);p.moveTo(6f,6f);p.lineTo(7f,21f);p.lineTo(17f,21f);p.lineTo(18f,6f);p.moveTo(10f,10f);p.lineTo(10.5f,17f);p.moveTo(14f,10f);p.lineTo(13.5f,17f)}
        c.drawPath(p,paint);c.restoreToCount(save)
    }
    override fun setAlpha(alpha:Int){paint.alpha=alpha;invalidateSelf()}
    override fun setColorFilter(filter:android.graphics.ColorFilter?){paint.colorFilter=filter;invalidateSelf()}
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}

private class HistoryDetailIcon(private val color:Int):android.graphics.drawable.Drawable(){
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{style=android.graphics.Paint.Style.STROKE;strokeWidth=1.7f;strokeCap=android.graphics.Paint.Cap.ROUND;strokeJoin=android.graphics.Paint.Join.ROUND;color=this@HistoryDetailIcon.color}
    override fun draw(c:android.graphics.Canvas){val save=c.save();c.translate(bounds.left.toFloat(),bounds.top.toFloat());c.scale(bounds.width()/24f,bounds.height()/24f)
        c.drawRoundRect(4f,3f,20f,21f,2f,2f,paint);val p=android.graphics.Path();p.moveTo(8f,8f);p.lineTo(16f,8f);p.moveTo(8f,12f);p.lineTo(16f,12f);p.moveTo(8f,16f);p.lineTo(13f,16f);c.drawPath(p,paint);c.restoreToCount(save)}
    override fun setAlpha(alpha:Int){paint.alpha=alpha;invalidateSelf()};override fun setColorFilter(filter:android.graphics.ColorFilter?){paint.colorFilter=filter;invalidateSelf()}
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
