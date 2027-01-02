package dev.filmroom

import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.FilmStockCard
import dev.filmroom.ui.FilmGuidePresenter
import dev.filmroom.ui.FilmPickerDragLayout
import dev.filmroom.model.FilmGuide
import dev.filmroom.ui.FilmStory
import dev.filmroom.ui.FilmStoryOverlay
import dev.filmroom.ui.StoryDeck
import dev.filmroom.border.Format135
import dev.filmroom.border.MediumFormat
import dev.filmroom.effects.*
import dev.filmroom.diagnostics.HomeMotionEvent
import dev.filmroom.diagnostics.HomeMotionReason
import dev.filmroom.diagnostics.HomeMotionLog
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.os.SystemClock

import android.app.AlertDialog
import android.content.Intent
import android.text.InputType
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import dev.filmroom.model.CropMode
import dev.filmroom.model.CropSettings
import dev.filmroom.ui.Haptic
import dev.filmroom.ui.HapticDetents
import dev.filmroom.ui.HapticRadioButton
import dev.filmroom.ui.haptic
import dev.filmroom.ui.showReadable
import dev.filmroom.ui.showPhotoExportPanel
import dev.filmroom.ui.presentSheet
import dev.filmroom.ui.ProcessingVisualStage
import dev.filmroom.ui.ProcessingAnimationView
import dev.filmroom.ui.RulerSeekBar
import dev.filmroom.ui.PhotoView
import dev.filmroom.ui.DiagnosticShareIntents
import dev.filmroom.diagnostics.Diagnostics
import dev.filmroom.ui.ExportQueueEntry
import dev.filmroom.ui.ExportQueueSummary
import dev.filmroom.export.DirectLiveExport
import dev.filmroom.export.ExportQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlin.math.roundToInt

class MainActivity:ComponentActivity() {
    private var previewBench:PreviewBench?=null
    private var startupUpdateUi:dev.filmroom.update.UpdateSettingsUi?=null
    private var zoomFrames:dev.filmroom.roi.ZoomFrameController?=null
    private var zoomExporting=false
    private var renderedLanguage="zh"
    override fun attachBaseContext(base:android.content.Context){super.attachBaseContext(dev.filmroom.i18n.L10n.wrap(base))}

    private val model:EditorViewModel by viewModels()
    private val exportNotifications=dev.filmroom.ui.ExportNotificationPermission(this)
    private val exportBackgroundGuidance=dev.filmroom.ui.ExportBackgroundGuidance(this,
        proceed={if(model.state.value.canExport)exportOptionsDialog() else exportBackgroundGuidanceFinished()},
        verifiedProceed={exportOptionsDialog()}).apply { optionalNotifications = exportNotifications }
    private fun exportBackgroundGuidanceFinished(){exportBackgroundGuidance.finish()}
    private val ink=FilmroomPalette.ink; private val muted=FilmroomPalette.muted
    private val accent=FilmroomPalette.accent;private val surface=FilmroomPalette.surface;private val raised=FilmroomPalette.raised
    private lateinit var root:LinearLayout;private lateinit var photo:PhotoView;private lateinit var tools:LinearLayout
    private lateinit var categoryBar:LinearLayout;private lateinit var badge:TextView
    private lateinit var histogram:dev.filmroom.ui.PreviewHistogramView
    private var batchExportPanel: AlertDialog? = null
    private lateinit var batchStrip:BatchPreviewStrip
    private lateinit var batchPanel:BatchPreviewPanel
    private var comparePress:Pair<String,Boolean>?=null
    private var lastToastMessage:String?=null
    private var lastToastAttempt:Long=0
    private var lastEngineNotice:String?=null
    private var recoveryDialog:AlertDialog?=null
    private var presetDialog:AlertDialog?=null
    private val savedPresetDialogs: dev.filmroom.presets.SavedPresetDialogs by lazy { dev.filmroom.presets.SavedPresetDialogs(this,{model.state.value},model::applySavedPreset,{recipeScanner.launch(Intent(this,dev.filmroom.presets.RecipeScannerActivity::class.java))}) }
    private var pendingSavedPreset:Bundle?=null
    private lateinit var homeMotionButton:Button
    private lateinit var homeMotionFrame:FrameLayout
    private var homeMotionKind:EffectKind?=null
    private var homeMotionMissingPair=false
    private var homeLiveChecking=false
    private val homePairAccess=HomeMotionPairAccess(this,{model.state.value.photo?.originalUri},{homeMotionKind==EffectKind.OPTICAL_LEAK}){
        stopHomeMotion();homeMotionInputOwner?.close();homeMotionInputOwner=null;homeMotionInputKey=null
        homeMotionKind?.let{playHomeMotion(it)}
    }
    private var homeMotion:HomeMotionPreview?=null
    private var homeMotionStage:HomeMotionStage?=null
    private var homeMotionState:EditorUiState?=null
    private var homeMotionPreparingState:EditorUiState?=null
    private var homeMotionPrepare:Job?=null
    private var homeMotionInputOwner:HomeMotionInputOwner?=null
    private var homeMotionInputKey:String?=null
    private var homeMotionPhotoKey:String?=null
    private var homeMotionAutoSource:String?=null
    private var homeMotionRequestedAutoplay=false
    private var homeMotionRefreshPosted=false
    private var homeMotionChooser:PopupWindow?=null
    private var homeMotionHold:Runnable?=null
    private var homeMotionHeld=false
    private var homeMotionWaiting=false
    private class HoldTarget(val photo: dev.filmroom.io.PhotoSource, val parameters: EditorState, val kind: EffectKind)
    private var homeHoldTarget: HoldTarget? = null
    private var homeMotionDownX=0f
    private var homeMotionDownY=0f
    private var homeMotionEpoch=0L
    private var homeMotionDetailJob:Job?=null
    private var homeMotionDetailBitmap:android.graphics.Bitmap?=null
    private var homeMotionDetailPending:android.graphics.Bitmap?=null
    private var homeMotionDetailToken=0L
    private var homeMotionViewportMoving=false
    private data class PausedMotionViewport(val photoKey:String, val kind:EffectKind, val viewport:dev.filmroom.effects.HomeMotionViewport.State)
    private var pausedMotionViewport:PausedMotionViewport?=null
    private lateinit var recipeButton:Button
    private var languageDialog:AlertDialog?=null
    private lateinit var resetPresetButton:Button
    private lateinit var queueEntry:ExportQueueEntry
    private lateinit var importButton:Button;private lateinit var exportButton:Button;private lateinit var undo:Button;private lateinit var redo:Button;private lateinit var compare:Button
    private lateinit var refreshCancel: FrameLayout
    private lateinit var compositionButton:Button;private lateinit var infoButton:Button;private lateinit var welcomeScroll:ScrollView;private lateinit var welcome:LinearLayout;private lateinit var loading:LinearLayout;private lateinit var loadingText:TextView
    private data class Stock(val id:String,val name:String,val paper:String,val kind:String="negative",val route:String="print")
    private val catalog:List<Stock> by lazy{
        val rows=org.json.JSONObject(assets.open("engine-data/profile_catalog.json").bufferedReader().use{it.readText()}).getJSONArray("profiles")
        (0 until rows.length()).map{index->rows.getJSONObject(index).let{Stock(it.getString("id"),it.getString("name"),it.getString("defaultPaper"),it.getString("kind"),it.getString("defaultRoute"))}}
    }
    private val films get()=listOf(Stock("none",getString(R.string.film_none),"none","none","print"))+catalog.filter{it.kind=="negative"||it.kind=="reversal"}
    private val papers get()=catalog.filter{it.kind=="paper"||it.kind=="cine_print"}.map{it.id to it.name}
    private var filmFilterCategory=dev.filmroom.ui.FilmCatalogFilter.Category.ALL
    private var filmFilterBrand:String?=null
    private var filmFilterScrollX=0
    private lateinit var editorHost:FrameLayout
    private lateinit var filmGuide: FilmGuidePresenter
    private var filmPicker:dev.filmroom.ui.FilmPickerOverlay?=null
    private val filmPickerCache = dev.filmroom.ui.FilmPickerCache()
    private var printPickerWarmupStarted = false
    private var filmStory: FilmStoryOverlay? = null
    private var storyRequest: Job? = null
    private var preparingStory: Job? = null
    private var preparedStory: FilmStoryOverlay? = null
    private val filmStories by stories(StoryDeck.FILM)
    private val printStories by stories(StoryDeck.PRINT)
    private fun stories(deck: StoryDeck) = lazy {
        lifecycleScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                FilmStory.load(assets, dev.filmroom.i18n.L10n.language(this@MainActivity), deck)
            } catch (_: java.io.IOException) {
                emptyMap()
            } catch (_: org.json.JSONException) {
                emptyMap()
            }
        }
    }
    private var filmPickerReturnScroll:Int?=null
    private var restoringFilmPicker=false
    private var restoringPickerStock: String? = null
    private val lastTool=mutableMapOf<String,String>()
    private var toolPhoto:String?=null
    private var group="film";private var selected="brightness"
    private var sliderDrag:EditorViewModel.ParameterDrag?=null
    private val dragging get()=sliderDrag!=null
    private val landscapeEditor get()=dev.filmroom.ui.EditorLayoutPolicy.usesTwoPanes(resources.configuration.screenWidthDp,resources.configuration.screenHeightDp,isInMultiWindowMode)
    private var renderedTwoPane=false
    private var landscapeScroll:ScrollView?=null
    private var landscapeBuiltGroup:String?=null
    private val landscapePositions=mutableMapOf<String,Int>()
    private data class ParameterSection(val view:LinearLayout,var key:List<Any?>)
    private val landscapeSections=linkedMapOf<String,ParameterSection>()
    private fun rememberLandscapeScroll(){landscapeBuiltGroup?.let{key->landscapeScroll?.let{landscapePositions[key]=it.scrollY}}}

    private data class StripPosition(val x:Int,val width:Int,val anchor:String?,val offset:Int,val selection:String?)
    private data class StripBinding(val view:HorizontalScrollView,val row:LinearLayout,val key:String,val selection:String,var ready:Boolean=false)
    private val stripPositions=mutableMapOf<String,StripPosition>()
    private val visibleStrips=mutableListOf<StripBinding>()
    private var exportProgressDialog:AlertDialog?=null
    private var exportProgressText:TextView?=null
    private var exportDetailsText:TextView?=null
    private lateinit var toolHost:FrameLayout
    private val independentBorderPanel by lazy {
        dev.filmroom.ui.IndependentBorderPanel(this, { model.state.value }, { next ->
            if (model.state.value.editable) {
                photo.finishCompositionGesture()
                model.parameters(next, true)
            }
        }, openDate = { openImprintDialog(Bundle().apply { putBoolean("imprint-date-only", true) }) },
            beforeEdit = ::commitComposition, previewStates = model.state)
    }
    private var expandedTools:AlertDialog?=null
    private var expandedToolId:String?=null
    private var exportAnimation:ProcessingAnimationView?=null
    private var exportCancelButton:Button?=null
    private val invalidateDetail:()->Unit={
        // Invalidate on the input callback, before StateFlow can schedule the
        // next draw. The foreground preview never waits for HD to finish.
        dev.filmroom.engine.NativeWorkReservations.preemptIdle()
        if(::photo.isInitialized)photo.releaseDetail()
    }
    private lateinit var detailLoading:ProgressBar
    private var detailFeedback=dev.filmroom.ui.DetailFeedback()
    private var detailForeground=false
    private var restoredViewer:FloatArray?=null;private var restoredZoom:FloatArray?=null;private var restoredSource:String?=null
    private var compositionReturnTool:String?=null;private var compositionReturnGroup:String?=null
    private var straightenDial:dev.filmroom.ui.StraightenDialView?=null
    private var straightenReset:Button?=null
    private var builtCompositionEditing=false;private var builtCompositionAspect:Double?=null;private var boundCompositionEditing:Boolean?=null;private var boundCompare:Boolean?=null;private var builtParameters:EditorState?=null;private var builtRawSource:Boolean?=null;private var lastBitmap:android.graphics.Bitmap?=null
    private var shownPhoto: dev.filmroom.io.PhotoSource? = null
    private val shownSource get() = shownPhoto?.cacheKey
    private val recipeImport: dev.filmroom.presets.RecipeImportDialog by lazy { dev.filmroom.presets.RecipeImportDialog(this,{it.showReadable()},{host -> savedPresetDialogs.open(host = host)}) }
    private val recipeScanner: androidx.activity.result.ActivityResultLauncher<Intent> =registerForActivityResult(ActivityResultContracts.StartActivityForResult()){result->recipeImport.accept(result.resultCode,result.data)}
    private val picker = registerForActivityResult(object :
        androidx.activity.result.contract.ActivityResultContract<PickVisualMediaRequest, List<android.net.Uri>>() {
        private val delegate = ActivityResultContracts.PickMultipleVisualMedia()
        override fun createIntent(context: android.content.Context, input: PickVisualMediaRequest): Intent =
            dev.filmroom.io.PhotoLocationAccess.requestPickerMetadata(delegate.createIntent(context, input))
        override fun parseResult(resultCode: Int, intent: Intent?) = delegate.parseResult(resultCode, intent)
    }) { uris -> model.importPhotos(uris, dev.filmroom.diagnostics.ImportOrigin.PHOTO_PICKER) }
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        model.importPhotos(uris, dev.filmroom.diagnostics.ImportOrigin.FILES_PICKER)
    }
    private val photoLocationPermission=dev.filmroom.ui.PhotoLocationPermission(this){filePicker.launch(arrayOf("image/*", "application/octet-stream"))}
    private fun dp(n:Int)=(n*resources.displayMetrics.density).roundToInt()
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        photoLocationPermission.restore(savedInstanceState)
        homePairAccess.restore(savedInstanceState)
        homeMotionKind=savedInstanceState?.getString("homeMotionKind")?.let{runCatching{EffectKind.valueOf(it)}.getOrNull()}
        homeMotionAutoSource=savedInstanceState?.getString("homeMotionAutoSource")
        readPausedMotionViewport(savedInstanceState)

        recipeImport // Register restoration before STARTED; scanner results return to this editor.
        renderedLanguage=dev.filmroom.i18n.L10n.language(this)
        compositionReturnTool=savedInstanceState?.getString("compositionReturnTool");compositionReturnGroup=savedInstanceState?.getString("compositionReturnGroup")
        toolPhoto=savedInstanceState?.getString("toolPhoto")
        savedInstanceState?.getBundle("lastTools")?.let { saved ->
            saved.keySet().forEach { key -> saved.getString(key)?.let { lastTool[key]=it } }
        }
        group=savedInstanceState?.getString("group") ?: "film";selected=savedInstanceState?.getString("selected") ?: "brightness"
        filmFilterCategory=dev.filmroom.ui.FilmCatalogFilter.restoreCategory(savedInstanceState?.getString("filmFilterCategory"))
        filmFilterBrand=dev.filmroom.ui.FilmCatalogFilter.restoreBrand(savedInstanceState?.getString("filmFilterBrand"))
        filmFilterScrollX=savedInstanceState?.getInt("filmFilterScrollX") ?: 0
        restoringFilmPicker=savedInstanceState?.getBoolean("filmPickerOpen") ?: false
        restoringPickerStock=savedInstanceState?.getString("filmPickerStock")
        // A two-pane editor can open the grid while a different compact tool
        // is selected. The folded layout needs the film strip as its host.
        if (restoringFilmPicker && !landscapeEditor) {
            group = "film"
            selected = "filmStock"
        }
        pendingSavedPreset=savedInstanceState?.getBundle("savedPresetDialog")
        savedInstanceState?.let(independentBorderPanel::restore)
        pendingImprintDraft=savedInstanceState?.getBundle("imprintDraft");pendingImprintSource=savedInstanceState?.getString("imprintSource")
        restoredViewer=savedInstanceState?.getFloatArray("viewerNormalized");restoredZoom=savedInstanceState?.getFloatArray("zoom");restoredSource=savedInstanceState?.getString("zoomSource")
        lastToastAttempt=savedInstanceState?.getLong("lastToastAttempt") ?: 0
        lastToastMessage=savedInstanceState?.getString("lastToastMessage");lastEngineNotice=savedInstanceState?.getString("lastEngineNotice")
        savedInstanceState?.getBundle("stripPositions")?.let{saved->for(key in saved.keySet())saved.getBundle(key)?.let{
            stripPositions[key]=StripPosition(it.getInt("x"),it.getInt("width"),it.getString("anchor"),it.getInt("offset"),it.getString("selection"))
        }}
        savedInstanceState?.getBundle("landscapePositions")?.let{saved->for(key in saved.keySet())landscapePositions[key]=saved.getInt(key)}
        detailFeedback=dev.filmroom.ui.DetailFeedback(savedInstanceState?.getStringArrayList("detailToastKeys").orEmpty())
        buildScreen()
        exportBackgroundGuidance.restore(savedInstanceState)
        if(!dev.filmroom.i18n.L10n.hasChosen(this)) languageDialog=dev.filmroom.i18n.LanguagePicker.show(this,true, savedInstanceState?.takeIf { it.containsKey("languageDraft") }?.getInt("languageDraft")){
            languageDialog=null
            if(renderedLanguage!=dev.filmroom.i18n.L10n.language(this))recreate()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if(previewBench?.stop()==true)return
                if (filmGuide.skip()) return
                filmStory?.let { it.dismiss(); return }
                if (storyRequest?.isActive == true) { storyRequest?.cancel(); return }
                filmPicker?.let { it.dismiss(); return }
                val state = model.state.value
                when {
                    !state.startupReady -> delegateBack()
                    state.compositionEditing -> { photo.discardCompositionGesture(); model.cancelComposition() }
                    state.busy != null && !state.exporting -> confirmReadCancel(state)
                    state.busy != null -> AlertDialog.Builder(this@MainActivity)
                        .setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_dde174726d3f))
                        .setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_aa7d5766b326))
                        .setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a7084fcb218d)) { _, _ -> model.cancel() }
                        .setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7c9691192f1b), null)
                        .showReadable()
                    state.photo != null && model.toolsCollapsed -> batchPanel.restoreTools()
                    else -> if(!restoreBatchPreview(state))delegateBack()
                }
            }

            private fun delegateBack() {
                // Back can background the launcher task and later resume this very activity.
                isEnabled = false
                try {
                    onBackPressedDispatcher.onBackPressed()
                } finally {
                    isEnabled = true
                }
            }
        })
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED){model.state.collect{bind(it)}} }
        if (savedInstanceState != null) root.post {
            if (!isFinishing && !isDestroyed && model.batchPhotos.size > 1) {
                if (model.exportDraft?.sourceId == model.currentPhotoId && model.state.value.canExport)
                    exportOptionsDialog()
                else openEditorSync(this, model, restore = true)
            }
        }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED){model.batchNotice.collect{toast(it)}} }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED){model.exportQueued.collect{root.haptic(Haptic.CONFIRM)}} }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                queueEntry.setForeground(true)
                try {
                    val queue = withContext(Dispatchers.IO) { ExportQueue.get(applicationContext) }
                    queue.jobs.map(ExportQueueSummary::from).distinctUntilChanged().collect { queueEntry.bind(it) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { queueEntry.bind(null) }
                finally { queueEntry.setForeground(false) }
            }
        }
    }
    override fun onTrimMemory(level:Int){super.onTrimMemory(level);if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)previewBench?.stop();if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW){filmPickerCache.clear();zoomFrames?.releaseForPressure();dev.filmroom.border.BorderCatalog.clearCache();if(::photo.isInitialized){model.trimRefinedCache();photo.releaseDetail()}}}
    override fun onStart(){super.onStart();if(::photo.isInitialized)photo.setForeground(!model.filmPickerExpanded);if(::histogram.isInitialized)histogram.setForeground(true)}
    override fun onResume(){
        super.onResume()
        // Do not race a pending picker restoration with a deferred whole-photo render.
        model.filmPickerExpanded = filmPicker?.isExpanded == true || (restoringFilmPicker && canOpenFilmPicker())
        model.setPrewarmForeground(true)
        model.setPreviewForeground(true)
        if(renderedLanguage!=dev.filmroom.i18n.L10n.language(this)){recreate();return};settingsOpening=false;if(startupUpdateUi==null){startupUpdateUi=dev.filmroom.update.UpdateSettingsUi(this).also{it.checkOnColdStart()}};exportBackgroundGuidance.onResume();homeMotionInputOwner?.close();homeMotionInputOwner=null;homeMotionInputKey=null;dev.filmroom.ui.EditorSystemBars.apply(this);detailForeground=true
        updateViewportVisibility()
        if(::photo.isInitialized)updateDetailStatus(photo.detailStatus)
        refreshHomeMotion()
    }
    override fun onWindowFocusChanged(hasFocus:Boolean){
        super.onWindowFocusChanged(hasFocus)
        if(hasFocus)dev.filmroom.ui.EditorSystemBars.apply(this)
        else cancelPreviewInput()
    }
    override fun onMultiWindowModeChanged(inMultiWindowMode:Boolean,newConfig:android.content.res.Configuration){super.onMultiWindowModeChanged(inMultiWindowMode,newConfig);dev.filmroom.ui.EditorSystemBars.apply(this);if(::photo.isInitialized && renderedTwoPane!=landscapeEditor){recreate();return};androidx.core.view.ViewCompat.requestApplyInsets(window.decorView)}
    override fun onPause(){cancelPreviewInput();previewBench?.stop();if(::homeMotionButton.isInitialized)HomeLiveIconPulse.reset(homeMotionButton);detailForeground=false;homeMotionChooser?.dismiss();homeMotionHeld=false;homeMotionRequestedAutoplay=false;pauseHomeMotion();zoomFrames?.foreground(false);model.setPrewarmForeground(false);model.setPreviewForeground(false);if(::photo.isInitialized)photo.finishCompositionGesture();detailForeground=false;if(::detailLoading.isInitialized)detailLoading.visibility=View.INVISIBLE;super.onPause()}
    override fun onDestroy(){
        batchExportPanel?.dismiss()
        batchExportPanel = null
        if(::batchStrip.isInitialized)batchStrip.close()
        if (::filmGuide.isInitialized) filmGuide.hide()
        clearFilmStory()
        independentBorderPanel.dismiss()
        val picker=filmPicker
        filmPicker=null
        picker?.dismiss(false)
        filmPickerCache.clear()
        stopHomeMotion()
        model.filmPickerExpanded=false
        homeMotionInputOwner?.close();homeMotionInputOwner=null;startupUpdateUi?.close();startupUpdateUi=null;zoomFrames?.close();zoomFrames=null;imprintDialog?.dismiss();imprintDialog=null;exportBackgroundGuidance.close();languageDialog?.dismiss();languageDialog=null;detailForeground=false;if(model.detailInvalidator===invalidateDetail)model.detailInvalidator=null;if(::photo.isInitialized)photo.close();super.onDestroy()}
    override fun onStop(){
        if(::photo.isInitialized)photo.setForeground(false)
        if(::histogram.isInitialized)histogram.setForeground(false)
        recoveryDialog?.dismiss();recoveryDialog=null
        presetDialog?.dismiss();presetDialog=null
        if(isChangingConfigurations || savedPresetDialogs.chooserPending)pendingSavedPreset=savedPresetDialogs.capture() ?: pendingSavedPreset
        savedPresetDialogs.close()
        expandedTools?.dismiss()
        dismissExportProgress()
        if(!isChangingConfigurations)model.processingScreenLeft()
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }
    override fun onSaveInstanceState(outState:Bundle){
        outState.putString("toolPhoto",toolPhoto)
        outState.putBundle("lastTools",Bundle().apply { lastTool.forEach { (key,value)->putString(key,value) } })
        photoLocationPermission.save(outState)
        homePairAccess.save(outState)
        savePausedMotionViewport(outState)
        outState.putString("homeMotionKind",homeMotionKind?.name);outState.putString("homeMotionAutoSource",homeMotionAutoSource)
        outState.putString("filmFilterCategory",filmFilterCategory.name);outState.putString("filmFilterBrand",filmFilterBrand);outState.putInt("filmFilterScrollX",filmFilterScrollX)
        outState.putBoolean("filmPickerOpen",filmPicker?.isExpanded==true || restoringFilmPicker)
        outState.putString("filmPickerStock",filmPicker?.viewportStockId() ?: restoringPickerStock)
        (savedPresetDialogs.capture() ?: pendingSavedPreset)?.let{outState.putBundle("savedPresetDialog",it)}
        independentBorderPanel.save(outState)
        imprintDialog?.takeIf{it.isShowing}?.let{outState.putBundle("imprintDraft",dev.filmroom.imprint.ImprintDialog.capture(it));outState.putString("imprintSource",imprintDialogSource)}
        exportBackgroundGuidance.save(outState)
        languageDialog?.takeIf{it.isShowing}?.let { outState.putInt("languageDraft",it.listView.checkedItemPosition) }
        photo.finishCompositionGesture();outState.putFloatArray("viewerNormalized",photo.viewerState())
        outState.putStringArrayList("detailToastKeys",detailFeedback.savedKeys())
        rememberLandscapeScroll()
        outState.putBundle("landscapePositions",Bundle().apply{landscapePositions.forEach{(key,value)->putInt(key,value)}})
        visibleStrips.forEach(::rememberStrip)
        outState.putBundle("stripPositions",Bundle().apply{for((key,p) in stripPositions)putBundle(key,Bundle().apply{putInt("x",p.x);putInt("width",p.width);putString("anchor",p.anchor);putInt("offset",p.offset);putString("selection",p.selection)})})
        outState.putString("lastToastMessage",lastToastMessage);outState.putLong("lastToastAttempt",lastToastAttempt);outState.putString("lastEngineNotice",lastEngineNotice);outState.putString("compositionReturnTool",compositionReturnTool);outState.putString("compositionReturnGroup",compositionReturnGroup);outState.putString("group",group);outState.putString("selected",selected);outState.putFloatArray("zoom",photo.transform());outState.putString("zoomSource",model.state.value.photo?.cacheKey);super.onSaveInstanceState(outState)}
    private fun text(value:String,size:Float=14f,color:Int=ink)=TextView(this).apply{text=value;textSize=size;setTextColor(color);gravity=Gravity.CENTER_VERTICAL;includeFontPadding=true}
    private fun shape(color:Int,stroke:Int?=null)=GradientDrawable().apply{setColor(color);cornerRadius=dp(12).toFloat();if(stroke!=null)setStroke(dp(1),stroke)}
    private fun button(label:String,icon:Int?=null,primary:Boolean=false,action:Button.()->Unit)=Button(this).apply{
        text=label;textSize=14f;isAllCaps=false;minHeight=dp(48);minimumHeight=dp(48);minWidth=dp(48);minimumWidth=dp(48);setPadding(dp(12),dp(10),dp(12),dp(10));ellipsize=null;maxLines=Int.MAX_VALUE;setHorizontallyScrolling(false)
        setTextColor(if(primary)FilmroomPalette.onAccent else ink);background=shape(if(primary)accent else raised)
        if(icon!=null){val d=getDrawable(icon)!!.mutate();d.setTint(if(primary)FilmroomPalette.onAccent else ink);d.setBounds(0,0,dp(24),dp(24));setCompoundDrawables(d,null,null,null);compoundDrawablePadding=dp(6)}
        setOnClickListener{action(this)}
    }
    private fun iconButton(label:String,icon:Int,action:Button.()->Unit)=button("",icon,action=action).apply{
        contentDescription=label;tooltipText=label;setPadding(dp(12),dp(10),dp(12),dp(10));background=shape(Color.TRANSPARENT)
    }
    private fun toolButton(label:String,icon:Int,chosen:Boolean,action:Button.()->Unit)=button(label,action=action).apply{
        textSize=12f;maxLines=1;setHorizontallyScrolling(false);setPadding(dp(10),dp(8),dp(10),dp(8));minimumWidth=dp(64)
        if(!landscapeEditor){
            val drawable=getDrawable(icon)!!.mutate();drawable.setTint(if(chosen)accent else ink);drawable.setBounds(0,0,dp(24),dp(24))
            setCompoundDrawables(null,drawable,null,null);compoundDrawablePadding=dp(6)
        }
        setTextColor(if(chosen)accent else ink);background=shape(if(chosen)raised else Color.TRANSPARENT)
        isSelected=chosen
    }
    private fun row()=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
    private fun buildScreen(){
        val editorRoot = dev.filmroom.ui.EditorRoot(this)
        root=editorRoot
        dev.filmroom.ui.EditorSystemBars.attach(this,root)
        editorHost=FrameLayout(this).apply{addView(root,FrameLayout.LayoutParams(-1,-1))}
        filmGuide = FilmGuidePresenter(editorHost, root, model.filmGuide, ::prepareGuidedStory)
        setContentView(editorHost)
        if(PreviewExperiment.available)editorHost.post {
            if(!isDestroyed && !isFinishing && ::photo.isInitialized && previewBench==null)
                previewBench=PreviewBench(this,editorHost,model,photo,zoomFrames,
                    ready={detailForeground && !dragging && !liveOwnsViewport() && !zoomExporting &&
                        !model.filmPickerExpanded && model.filmGuide.step==null})
        }
        // Keep seven semantic touch targets; use compact visual glyphs and spend spare
        // space at group boundaries, rather than squeezing seven painted tiles together.
        fun toolbarGlyph(view:Button,label:String,icon:Int) {
            view.contentDescription=label;view.tooltipText=label
            if(view.text.isNotEmpty())view.text=""
            if(view.tag!=icon){
                view.tag=icon
                view.setCompoundDrawables(getDrawable(icon)!!.mutate().apply{
                    setTint(if(view===exportButton)FilmroomPalette.onAccent else ink)
                    setBounds(0,0,dp(22),dp(22))
                },null,null,null)
            }
            view.compoundDrawablePadding=0;view.setSingleLine(true);view.setHorizontallyScrolling(false)
        }
        var paintedTarget=0
        val top=object:LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
                val width=View.MeasureSpec.getSize(widthMeasureSpec)
                // Do not switch to 48dp until there is also a useful whitespace budget.
                val target=if(width>=dp(384))dp(48) else dp(44)
                val preferredInset=dp(if(width>=dp(600))16 else if(width>=dp(384))12 else if(width>=dp(344))8 else 4)
                val side=minOf(preferredInset,((width-target*7)/2).coerceAtLeast(0))
                setPadding(side,dp(8),side,dp(8))
                val spare=(width-side*2-target*7).coerceAtLeast(0)
                val inner=minOf(dp(4),spare/12)
                val group=minOf(dp(16),(spare-inner*3)/3)
                // import | undo redo reset | export queue | settings
                val gaps=intArrayOf(group,inner,inner,group,inner,group)
                // On landscape this becomes an elastic central space, keeping the
                // import/edit group left and export/settings group right.
                gaps[3]+=spare-gaps.sum()
                for(index in 1 until childCount){
                    (getChildAt(index).layoutParams as LinearLayout.LayoutParams).apply{
                        marginStart=gaps[if(index==5)5 else index-1];resolveLayoutDirection(layoutDirection)
                    }
                }
                (queueEntry.layoutParams as LinearLayout.LayoutParams).apply{marginStart=gaps[4];resolveLayoutDirection(layoutDirection)}
                toolbarGlyph(importButton,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_576d81bb0631),R.drawable.ic_import)
                toolbarGlyph(exportButton,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_76420433f22d),R.drawable.ic_export)
                toolbarGlyph(undo,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_926a50b98ece),R.drawable.ic_undo)
                toolbarGlyph(redo,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_03717b6f1070),R.drawable.ic_redo)
                toolbarGlyph(resetPresetButton,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ae384296a4ac),R.drawable.ic_restore_preset)
                val settings=getChildAt(childCount-1) as Button
                toolbarGlyph(settings,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_df3d58c7d84b),R.drawable.ic_settings)
                // InsetDrawable replaces the button padding. Center the glyph after applying it.
                if(paintedTarget!=target){
                    paintedTarget=target
                    val inset=(target-dp(36))/2
                    exportButton.background=android.graphics.drawable.InsetDrawable(shape(accent),inset,dp(6),inset,dp(6))
                }
                val iconInset=(target-dp(22))/2
                listOf(importButton,undo,redo,resetPresetButton,exportButton,queueEntry,settings).forEach{view->
                    view.minimumWidth=target;view.minWidth=target
                    view.setPadding(iconInset,dp(8),iconInset,dp(8))
                    view.layoutParams.width=target;view.layoutParams.height=dp(48)
                }
                super.onMeasure(widthMeasureSpec,heightMeasureSpec)
            }
        }.apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        importButton=button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_576d81bb0631)){haptic();importDialog()}.apply{setPadding(dp(10),dp(8),dp(10),dp(8))}
        undo=iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_926a50b98ece),R.drawable.ic_undo){if(model.state.value.canUndo)haptic();photo.finishCompositionGesture();model.undo()}.apply{compoundDrawablePadding=0}
        redo=iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_03717b6f1070),R.drawable.ic_redo){if(model.state.value.canRedo)haptic();photo.finishCompositionGesture();model.redo()}.apply{compoundDrawablePadding=0}
        resetPresetButton=iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ae384296a4ac),R.drawable.ic_restore_preset){confirmPresetReset()}.apply{compoundDrawablePadding=0}
        exportButton=button("",R.drawable.ic_export,true){if(!homeLiveChecking&&model.state.value.canExport)haptic();photo.finishCompositionGesture();exportDialog()}.apply{compoundDrawablePadding=0;setPadding(dp(12),dp(8),dp(12),dp(8));contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_76420433f22d);tooltipText=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_76420433f22d)}
        importButton.background=shape(Color.TRANSPARENT)
        queueEntry=ExportQueueEntry(this).apply {
            background=shape(Color.TRANSPARENT)
            setOnClickListener { it.haptic();startActivity(Intent(this@MainActivity,ExportQueueActivity::class.java)) }
        }
        // Export and its compact queue entry are immediate neighbours on the same row.
        val exportActions=row().apply {
            addView(exportButton)
            addView(queueEntry,LinearLayout.LayoutParams(-2,-2).apply { marginStart=dp(12) })
        }
        top.addView(importButton)
        listOf(undo,redo,resetPresetButton,exportActions,iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_df3d58c7d84b),R.drawable.ic_settings){if(!settingsOpening)haptic();diagnosticsDialog()}.apply{compoundDrawablePadding=0}).forEach {
            top.addView(it,LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(12)})
        }
        root.addView(top,LinearLayout.LayoutParams(-1,-2))
        val wideLayout=landscapeEditor
        renderedTwoPane=wideLayout
        val body=LinearLayout(this).apply{orientation=if(wideLayout)LinearLayout.HORIZONTAL else LinearLayout.VERTICAL}
        root.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        val imageColumn=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        body.addView(imageColumn,if(body.orientation==LinearLayout.HORIZONTAL)LinearLayout.LayoutParams(0,-1,1f) else LinearLayout.LayoutParams(-1,0,1f))
        val frame=dev.filmroom.ui.PhotoPreviewFrame(this);homeMotionFrame=frame;imageColumn.addView(frame,LinearLayout.LayoutParams(-1,0,1f))
        photo=PhotoView(this);photo.setOnTouchListener{_,event->handlePreviewTouch(event)};model.detailInvalidator=invalidateDetail;if(model.localDetailEnabled)photo.configureDetail(model.detailProviderFactory());frame.addView(photo,FrameLayout.LayoutParams(-1,-1))
        welcome=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;setPadding(dp(if(wideLayout)20 else 28),dp(if(wideLayout)8 else 12),dp(if(wideLayout)20 else 28),dp(if(wideLayout)8 else 12))}
        welcome.addView(ImageView(this).apply{setImageResource(R.drawable.welcome_cplift)},LinearLayout.LayoutParams(dp(if(wideLayout)40 else 76),dp(if(wideLayout)40 else 76)))
        welcome.addView(text(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1f14f4b50d0b),if(wideLayout)18f else 25f).apply{gravity=Gravity.CENTER;setPadding(0,dp(if(wideLayout)6 else 20),0,dp(if(wideLayout)4 else 10))})
        welcome.addView(text(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_95c277eafaea),if(wideLayout)12f else 14f,muted).apply{gravity=Gravity.CENTER})
        welcome.addView(button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a7fc4b2dbd50),R.drawable.ic_import,true){if(model.state.value.startupReady&&model.state.value.busy==null)haptic();importDialog()}.apply{minimumHeight=dp(48);minHeight=dp(48)},LinearLayout.LayoutParams(-2,-2).apply{topMargin=dp(if(wideLayout)8 else 24)})
        welcomeScroll=ScrollView(this).apply{isFillViewport=true;addView(welcome,FrameLayout.LayoutParams(-1,-2))}
        frame.addView(welcomeScroll,FrameLayout.LayoutParams(-1,-1))
        val readouts=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;isClickable=false;isFocusable=false}
        frame.addView(readouts,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply{leftMargin=dp(12);rightMargin=dp(48);topMargin=dp(12)})
        histogram=dev.filmroom.ui.PreviewHistogramView(this)
        readouts.addView(histogram,LinearLayout.LayoutParams(dp(100),dp(44)))
        badge=text(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c37117eec876),12f).apply{setPadding(dp(10),dp(5),dp(10),dp(5));background=shape(surface)}
        readouts.addView(badge,LinearLayout.LayoutParams(-2,-2).apply{topMargin=dp(6)})
        // A fixed, text-free image overlay. Hidden states never resize the photo or tools.
        detailLoading=ProgressBar(this,null,android.R.attr.progressBarStyleSmall).apply{
            isIndeterminate=true;indeterminateDrawable=dev.filmroom.ui.SmallLoadingDrawable(accent,resources.displayMetrics.density)
            minimumWidth=0;minimumHeight=0;visibility=View.INVISIBLE
            contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_002e7216c97a);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable=false;isFocusable=false
        }
        frame.addView(detailLoading,FrameLayout.LayoutParams(dp(24),dp(24),Gravity.TOP or Gravity.END).apply{rightMargin=dp(12);topMargin=dp(12)})
        photo.onDetailStatusChanged={status->updateDetailStatus(status)}
        val zoomEngine=model.createZoomEngine()
        zoomFrames=dev.filmroom.roi.ZoomFrameController(object:dev.filmroom.roi.ZoomFrameProvider {
            override suspend fun prepareSource(photo:dev.filmroom.io.PhotoSource,revision:String) {
                zoomEngine.prepareZoomSource(photo,revision)
            }
            override suspend fun maximumZoomSample()=zoomEngine.maximumZoomSample()
            override fun zoomSourceReady(photo:dev.filmroom.io.PhotoSource,revision:String)=
                zoomEngine.zoomSourceReady(photo,revision)
            override suspend fun render(photo:dev.filmroom.io.PhotoSource,parameters:EditorState,baseBitmap:android.graphics.Bitmap,edge:Int,automatic:Boolean)=
                zoomEngine.renderZoom(baseBitmap,photo,parameters,edge,automatic)
            override fun cancel()=zoomEngine.cancel()
            override fun trimCaches()=zoomEngine.trimRefinedStagesForExport()
            override suspend fun retireForOriginalDetail()=zoomEngine.retireRefinedCaches(forOriginal=true)
            override suspend fun awaitDetailRetirement()=photo.awaitDetailRetirement()
            override fun close()=zoomEngine.close()
        },lifecycleScope,changed={
            presentZoomFrame()
            refreshHomeMotionDetail()
            updateDetailStatus(photo.detailStatus)
        },retain={bitmap,evict->dev.filmroom.engine.NativeWorkReservations.retain(bitmap.allocationByteCount.toLong(),
            {dev.filmroom.engine.NativeWorkReservations.snapshot(applicationContext)},evict)},
            directViewport={source,parameters,base->!liveOwnsViewport() && photo.canStartOriginal(source,parameters,base)},
            warmViewport={source,parameters,base->!liveOwnsViewport() && photo.canWarmOriginal(source,parameters,base)})
        photo.onZoomFrameDrawn={frame->zoomFrames?.onFrameDrawn(frame)}
        photo.onOriginalFailure={reason->zoomFrames?.originalFailed(reason)}
        photo.onZoomViewportChanged={zoom,moving->if(!liveOwnsViewport())zoomFrames?.viewport(zoom,moving)}
        lifecycleScope.launch {
            dev.filmroom.engine.ExportWorkAdmissions.active.collect { active->
                zoomExporting=active;bindZoomFrame(model.state.value)
            }
        }
        loading=row().apply{background=shape(surface);setPadding(dp(12),dp(8),dp(8),dp(8))}
        loading.addView(ProgressBar(this),LinearLayout.LayoutParams(dp(24),dp(24)))
        loadingText=text(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1663134e88db),14f).apply{setPadding(dp(10),0,dp(10),0)};loading.addView(loadingText,LinearLayout.LayoutParams(0,-2,1f))
        loading.addView(button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0f3be8738)){
            val current=model.state.value
            if(current.startupReady && current.busy!=null && !current.exporting)confirmReadCancel(current)
            else if(current.updating && current.busy==null)model.cancel()
        },LinearLayout.LayoutParams(-2,-2))
        frame.addView(loading,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply{leftMargin=dp(12);rightMargin=dp(12);bottomMargin=dp(12)})
        refreshCancel = FrameLayout(this).apply {
            tag="cancel-preview-update"
            visibility=View.GONE
            contentDescription=getString(R.string.ed_cancel_update)
            isFocusable=true
            addView(ProgressBar(context).apply {
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                indeterminateTintList=ColorStateList.valueOf(accent)
            },FrameLayout.LayoutParams(dp(34),dp(34),Gravity.CENTER))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList=ColorStateList.valueOf(ink)
            },FrameLayout.LayoutParams(dp(16),dp(16),Gravity.CENTER))
            setOnClickListener {
                val current=model.state.value
                if(current.updating && !current.exporting && current.busy==null){haptic();model.cancel()}
            }
        }
        frame.addView(refreshCancel,FrameLayout.LayoutParams(dp(48),dp(48),Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin=dp(8)
        })
        compare=iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_36c69988127e),R.drawable.ic_compare){haptic();photo.finishCompositionGesture();model.compare()}
        frame.addView(compare,FrameLayout.LayoutParams(dp(48),dp(48),Gravity.BOTTOM or Gravity.END).apply{rightMargin=dp(12);bottomMargin=dp(8)})
        recipeButton=iconButton(dev.filmroom.i18n.L10n.text(R.string.saved_preset_import),R.drawable.ic_recipe_bottle){haptic();settleHomeMotion();photo.finishCompositionGesture();model.settleBatchSelection();savedPresetDialogs.open()}.apply{tag="saved-recipes"}
        frame.addView(recipeButton,FrameLayout.LayoutParams(dp(48),dp(48),Gravity.BOTTOM or Gravity.END).apply{rightMargin=dp(124);bottomMargin=dp(8)})
        homeMotionButton=iconButton(dev.filmroom.i18n.L10n.text(R.string.home_motion_label),R.drawable.ic_home_motion){if(HomeMotionSnapshot.ready(model.state.value))haptic();chooseHomeMotion()}.apply{tag="home-live-photo"}
        frame.addView(homeMotionButton,FrameLayout.LayoutParams(dp(48),dp(48),Gravity.BOTTOM or Gravity.END).apply{rightMargin=dp(68);bottomMargin=dp(8)})
        updateHomeMotionButton()
        // A reusable film-tool action, never an image overlay or a parameter selection.
        compositionButton=toolButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f02806d5dc08),R.drawable.ic_composition,false){
            val current=model.state.value
            val ready=if(current.parameters.activeIndependentBorder!=null)current.parameters.matchesIndependentSnapshot(current.presentation)
                else if(current.parameters.filmBorder)current.presentation!=null && current.renderedParameters?.filmBorder==true && current.renderedParameters.filmBorderStage==current.parameters.filmBorderStage && current.presentation.mediumFormat==current.parameters.effectiveMediumFormat && current.presentation.mediumPortrait==current.parameters.effectiveMediumPortrait
                else current.cropPresentation!=null && current.renderedParameters?.filmBorder==false
            if(current.editable && current.rendered!=null && ready && !current.compare && !current.compositionEditing){
                // The landscape action forwards to this button, which is detached in that layout.
                root.haptic()
                expandedTools?.dismiss()
                compositionReturnTool=selected;compositionReturnGroup=group
                selected="composition";group="film"
                photo.finishCompositionGesture();model.beginComposition()
            }
        }.apply{tag="composition";contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f02806d5dc08)}
        infoButton=iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7c3154414c11),R.drawable.ic_info){settleHomeMotion();photoInfo()}
        frame.addView(infoButton,FrameLayout.LayoutParams(dp(48),dp(48),Gravity.BOTTOM or Gravity.START).apply{leftMargin=dp(12);bottomMargin=dp(8)})
        frame.avoidControls(photo,infoButton,recipeButton,homeMotionButton,compare)
        frame.liveStage={homeMotionStage}
        compare.setOnTouchListener { _,event->handleCompareTouch(event) }
        batchStrip=BatchPreviewStrip(this,model,frame,infoButton,recipeButton,homeMotionButton,compare,
            refreshCancel,addPhotos={settleHomeMotion();importDialog()},copyParameters={ sourceId ->
                val state=model.state.value
                if(state.editable && !state.compositionEditing && !dragging){
                    settleHomeMotion()
                    openEditorSync(this, model, sourceId = sourceId)
                }
            })
        batchPanel=BatchPreviewPanel(this,wideLayout,model,photo,batchStrip::step)
        batchPanel.onResizeChanged = { updateLiveResize() }
        batchStrip.onResizeChanged = ::updateLiveResize
        photo.onPreviewTap={if(batchPanel.canFoldOnTap() && canSwipePreview())batchStrip.collapse()}

        val toolColumn=object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (wideLayout || !inlineScrollableTools || MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.AT_MOST) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }
                // The body already excludes system bars and IME. Keep space for
                // the photo plus its controls, and at least a field, error and tabs below.
                val available = MeasureSpec.getSize(heightMeasureSpec)
                val preview = minOf(available * 38 / 100, (available - dp(176)).coerceAtLeast(0))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available - preview, MeasureSpec.AT_MOST))
            }
        }.apply { orientation=LinearLayout.VERTICAL;setBackgroundColor(surface);setPadding(dp(12),dp(8),dp(12),dp(8)) }
        batchPanel.attachTools(toolColumn)
        editorRoot.toolColumn = batchPanel
        body.addView(batchPanel,if(wideLayout)LinearLayout.LayoutParams(dp((resources.configuration.screenWidthDp*0.45f).roundToInt().coerceAtLeast(240)),-1)else LinearLayout.LayoutParams(-1,-2))
        // Measure the category strip at its natural height. Only the weighted editor
        // above it can shrink in the second pass, including after an inline error appears.
        toolHost=FrameLayout(this)
        if(!wideLayout)toolColumn.addView(toolHost,LinearLayout.LayoutParams(-1,-2,1f))
        tools=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(0,0,0,dp(8))}
        val categories=HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false;background=shape(raised);isFillViewport=true}
        categoryBar=row().apply{setPadding(dp(4),dp(4),dp(4),dp(4))};categories.addView(categoryBar)
        toolColumn.addView(categories,LinearLayout.LayoutParams(-1,-2))
        if(wideLayout){
            landscapeScroll=ScrollView(this).apply{tag="landscape-parameters-scroll";isFillViewport=false;addView(tools)}
            toolColumn.addView(landscapeScroll,LinearLayout.LayoutParams(-1,0,1f))
        }
        buildTools()
    }
    private fun enabled(view:View,value:Boolean){if(!value && ::homeMotionButton.isInitialized && view===homeMotionButton)HomeLiveIconPulse.reset(view);view.isEnabled=value;view.alpha=if(value)1f else 0.38f}
    private fun toast(message:String){Toast.makeText(this,message,Toast.LENGTH_SHORT).show()}
    /** Home preview mode also determines the queued export target. */
    private fun updateHomeMotionButton(){
        if(!::homeMotionButton.isInitialized)return
        val selected=homeMotionKind!=null
        homeMotionButton.isSelected=selected
        homeMotionButton.background=shape(Color.TRANSPARENT)
        HomeLiveIconPulse.install(homeMotionButton,if(selected)accent else Color.WHITE)
        homeMotionButton.contentDescription=dev.filmroom.i18n.L10n.text(if(selected)R.string.home_motion_enabled else R.string.home_motion_label)
    }
    private fun chooseHomeMotion(){
        if(!HomeMotionSnapshot.ready(model.state.value))return
        homeMotionChooser?.dismiss()
        val choices=listOf(null,EffectKind.LIGHT_TABLE,EffectKind.OPTICAL_LEAK)
        val names=listOf(R.string.home_motion_none,R.string.home_motion_table,R.string.home_motion_finder)
        val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=shape(raised);setPadding(dp(4),dp(4),dp(4),dp(4))}
        val popup=PopupWindow(content,dp(184),dp(152),true).apply{setBackgroundDrawable(shape(raised));elevation=dp(8).toFloat();isOutsideTouchable=true}
        choices.forEachIndexed{i,kind->content.addView(button(dev.filmroom.i18n.L10n.text(names[i])){
            val enabledChanged=(homeMotionKind!=null)!=(kind!=null)
            if(kind!=null || enabledChanged)haptic()
            popup.dismiss();if(homeMotionKind!=kind || kind==null)stopHomeMotion()
            homeMotionKind=kind;updateHomeMotionButton()
            if(enabledChanged)HomeLiveIconPulse.play(homeMotionButton)
            if(kind!=null)playHomeMotion(kind)
        }.apply{
            gravity=Gravity.START or Gravity.CENTER_VERTICAL
            val tint=if(kind==homeMotionKind)accent else ink
            setTextColor(tint);isSelected=kind==homeMotionKind
            setCompoundDrawablesRelative(dev.filmroom.effects.EffectPickerIcon(kind,tint).apply{setBounds(0,0,dp(28),dp(28))},null,null,null)
            compoundDrawablePadding=dp(12)
            background=shape(Color.TRANSPARENT)
        },LinearLayout.LayoutParams(-1,dp(48)))}
        popup.setOnDismissListener{if(homeMotionChooser===popup)homeMotionChooser=null}
        homeMotionChooser=popup;popup.showAsDropDown(homeMotionButton,-dp(68),-homeMotionButton.height-dp(156))
    }
    private fun cancelHomeMotionHold() {
        homeMotionHold?.let { photo.removeCallbacks(it) }
        homeMotionHold = null
        homeMotionWaiting = false
        homeHoldTarget = null
    }
    private fun mayHoldMotion(s: EditorUiState) = detailForeground && !model.filmPickerExpanded && s.editable && s.original != null &&
        !s.compare && !s.exporting && !s.compositionEditing
    private fun currentHold(s: EditorUiState): Boolean {
        val target = homeHoldTarget ?: return false
        val source = s.photo ?: return false
        if (!mayHoldMotion(s) || target.kind != homeMotionKind || target.parameters != s.parameters) return false
        if (target.photo === source) return true
        // RAW redevelopment replaces the spool and PhotoSource, but keeps this
        // import's unique private file. Never transfer a press to a new import.
        return !homeMotionHeld && target.photo.isRawSource && source.isRawSource &&
            target.photo.localFile == source.localFile &&
            target.photo.rawProfileCorrections != source.rawProfileCorrections &&
            source.rawProfileCorrections == s.parameters.profileCorrections
    }
    private fun startWaitingMotion() {
        if (!homeMotionWaiting) return
        val s = model.state.value
        if (!currentHold(s)) { cancelHomeMotionHold(); return }
        if (!HomeMotionSnapshot.ready(s, held = true)) return
        val kind = homeHoldTarget!!.kind
        homeHoldTarget = HoldTarget(checkNotNull(s.photo), s.parameters, kind)
        homeMotionWaiting = false
        homeMotionHeld = true
        HomeMotionLog.record(HomeMotionEvent.HOLD_TRIGGER, kind)
        homeMotion?.cancelViewportGesture()
        val cancel = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { photo.onTouchEvent(cancel) } finally { cancel.recycle() }
        playHomeMotion(kind)
    }
    private fun releaseHomeMotionHold(): Boolean {
        cancelHomeMotionHold()
        if (!homeMotionHeld) return false
        homeMotionHeld = false
        homeMotionRequestedAutoplay = false
        homeMotion?.showCover()
        refreshHomeMotion()
        return true
    }
    private fun liveOwnsViewport()=homeMotion!=null && homeMotionKind!=null && !model.state.value.compare
    /** Once the editor is visible, reset only the viewport that currently owns the image. */
    private fun restoreBatchPreview(state:EditorUiState):Boolean {
        if(state.photo==null || model.batchPhotos.size<2)return false
        val live=homeMotion.takeIf{liveOwnsViewport()}
        when {
            live!=null && live.saveViewport().scale>1f -> {
                batchPanel.cancelDrag()
                live.resetViewport()
            }
            live==null && photo.viewport.zoom>1.0 -> {
                batchPanel.cancelDrag()
                photo.resetZoom()
            }
            model.stripExpanded && state.editable && !state.exporting -> {
                batchPanel.cancelDrag()
                batchStrip.collapse()
            }
            else -> return false
        }
        return true
    }

    private fun canSwipePreview():Boolean {
        val state=model.state.value
        if(!state.editable || state.compositionEditing || state.exporting || dragging ||
            model.filmPickerExpanded || homeMotionHeld || homeMotionWaiting || comparePress!=null)return false
        return if(liveOwnsViewport())(homeMotion?.saveViewport()?.scale ?: 1f)<=1f
            else photo.viewport.zoom<=1.0
    }

    private fun handlePreviewTouch(event:MotionEvent):Boolean {
        val live=homeMotion.takeIf{liveOwnsViewport()}
        if(batchPanel.track(event,canSwipePreview())){
            val cancel=MotionEvent.obtain(event)
            try {
                cancel.action=MotionEvent.ACTION_CANCEL
                if(!handleHomeMotionTouch(cancel))photo.onTouchEvent(cancel)
            } finally { cancel.recycle() }
            return true
        }
        // A Live cover consumes the complete stream ahead of PhotoView. Observe taps only,
        // leaving its native double-tap, pinch, pan and playback recognizers in control.
        if(live!=null && model.stripExpanded)batchPanel.observeLiveTap(event,live){
            if(homeMotion===live && liveOwnsViewport())photo.onPreviewTap?.invoke()
        }
        return handleHomeMotionTouch(event)
    }

    // A tap still toggles comparison (including keyboard/accessibility clicks).
    // Holding shows the original immediately and restores the pre-press state.
    private fun finishComparePress(tap:Boolean=false) {
        val (key,wasOriginal)=comparePress ?: return
        comparePress=null
        compare.isPressed=false
        if(key!=model.currentPhotoId)return
        val target=if(tap)!wasOriginal else wasOriginal
        if(model.state.value.compare!=target){
            if(tap)compare.performClick() else model.compare()
        }
    }
    private fun handleCompareTouch(event:MotionEvent):Boolean {
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN->{
                if(!compare.isEnabled)return false
                val wasOriginal=model.state.value.compare
                comparePress=model.currentPhotoId to wasOriginal
                compare.isPressed=true
                if(!wasOriginal)compare.performClick()
            }
            MotionEvent.ACTION_UP->finishComparePress(event.eventTime-event.downTime<250L)
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN->finishComparePress()
            MotionEvent.ACTION_MOVE->{
                val slop=ViewConfiguration.get(this).scaledTouchSlop
                if(event.x < -slop || event.y < -slop || event.x>compare.width+slop || event.y>compare.height+slop)
                    finishComparePress()
            }
        }
        return true
    }
    private fun cancelPreviewInput(){
        if(::batchPanel.isInitialized)batchPanel.cancelDrag(immediate=true)
        finishComparePress()
    }

    private fun updateLiveResize() {
        val player = homeMotion ?: return
        homeMotionStage?.updateResize(batchPanel.resizing, batchStrip.resizing,
            player.isPlaying, player.saveViewport().scale)
    }

    private fun stopTouchPlayback() {
        homeMotionRequestedAutoplay = false
        homeMotion?.takeIf { it.isPlaying }?.showCover()
    }

    private fun handleHomeMotionTouch(event:MotionEvent):Boolean {
        if(model.state.value.compare){cancelHomeMotionHold();homeMotion?.cancelViewportGesture();return false}
        val live=homeMotion.takeIf{liveOwnsViewport()}
        live?.handleViewportTouch(event)
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN->{
                // A down can become a panel swipe. Let playback continue until
                // the tap is confirmed. A claimed swipe ends this stream with CANCEL.
                if (!canSwipePreview()) stopTouchPlayback()
                cancelHomeMotionHold()
                homeMotionHeld=false
                homeMotionDownX=event.x;homeMotionDownY=event.y
                val s = model.state.value
                val kind = homeMotionKind
                if (kind != null && mayHoldMotion(s) && s.photo != null) {
                    homeHoldTarget = HoldTarget(s.photo, s.parameters, kind)
                    // The finger owns playback, including the first frame of a new photo.
                    homeMotionAutoSource = s.photo.cacheKey
                    val hold = Runnable {
                        homeMotionHold = null
                        if (!currentHold(model.state.value)) { cancelHomeMotionHold(); return@Runnable }
                        photo.haptic(Haptic.HOLD)
                        homeMotionWaiting = true
                        startWaitingMotion()
                    }
                    homeMotionHold = hold
                    HomeMotionLog.record(HomeMotionEvent.HOLD_PENDING, kind)
                    photo.postDelayed(hold, 350)
                } else if (kind != null) {
                    HomeMotionLog.record(HomeMotionEvent.REJECT, kind, HomeMotionReason.NOT_READY)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if ((homeMotionHold != null || homeMotionWaiting) &&
                    (kotlin.math.abs(event.x - homeMotionDownX) > slop || kotlin.math.abs(event.y - homeMotionDownY) > slop)) {
                    HomeMotionLog.record(HomeMotionEvent.REJECT, homeMotionKind, HomeMotionReason.MOVED)
                    cancelHomeMotionHold()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (homeMotionHold != null || homeMotionWaiting)
                    HomeMotionLog.record(HomeMotionEvent.REJECT, homeMotionKind, HomeMotionReason.MULTITOUCH)
                if (!releaseHomeMotionHold()) stopTouchPlayback()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (releaseHomeMotionHold()) return true
                if (event.actionMasked == MotionEvent.ACTION_UP) stopTouchPlayback()
            }
        }
        // While a Live cover owns the picture, never pan/zoom an invisible ordinary preview.
        return homeMotionHeld || live!=null
    }
    private fun settleHomeMotion(){homeMotionRequestedAutoplay=false;homeMotion?.showCover();refreshHomeMotion()}
    private fun refreshHomeMotion(){
        if(homeMotionRefreshPosted || homeMotionKind==null || !detailForeground || model.filmPickerExpanded || !::photo.isInitialized)return
        homeMotionRefreshPosted=true
        photo.post{
            homeMotionRefreshPosted=false
            val s=model.state.value;val kind=homeMotionKind?:return@post
            if(!detailForeground || model.filmPickerExpanded || homeMotionHeld || HomeMotionSnapshot.matches(homeMotionState,s) || HomeMotionSnapshot.matches(homeMotionPreparingState,s) || !HomeMotionSnapshot.ready(s))return@post
            playHomeMotion(kind,homeMotionAutoSource!=s.photo?.cacheKey)
        }
    }
    private fun cancelHomeMotionPreparation(){
        if(homeMotionPreparingState!=null && homeMotion!=null)homeMotionState=null
        homeMotionEpoch++
        homeMotionDetailToken++;homeMotionDetailJob?.cancel();homeMotionDetailJob=null;homeMotionDetailBitmap=null;homeMotionDetailPending=null
        homeMotionPrepare?.cancel();homeMotionPrepare=null;homeMotionPreparingState=null;homeMotion?.cancelReplacement()
    }
    private fun playHomeMotion(kind:EffectKind,autoplay:Boolean=true){
        val s=model.state.value
        if(homeMotionKind==kind && HomeMotionSnapshot.matches(homeMotionPreparingState,s,homeMotionHeld)){homeMotionRequestedAutoplay=autoplay;return}
        val retained=homeMotion
        if(retained!=null && homeMotionKind==kind && HomeMotionSnapshot.matches(homeMotionState,s,homeMotionHeld)){
            if(autoplay){homeMotionDetailToken++;homeMotionDetailJob?.cancel();homeMotionDetailPending=null;retained.cancelReplacement();retained.replay()}else retained.showCover();return
        }
        cancelHomeMotionPreparation();retained?.showCover()
        if(!HomeMotionSnapshot.ready(s,homeMotionHeld))return
        HomeMotionLog.record(HomeMotionEvent.PREPARE,kind)
        val snapshot=try{HomeMotionSnapshot.capture(s,kind,false,held=homeMotionHeld)}catch(_:Exception){toast(dev.filmroom.i18n.L10n.text(R.string.home_motion_error));return}catch(_:OutOfMemoryError){toast(dev.filmroom.i18n.L10n.text(R.string.toast_memory));return}
        val motionOwner=if(kind==EffectKind.OPTICAL_LEAK && s.photo!=null){
            if(homeMotionInputKey!=s.photo.cacheKey){homeMotionMissingPair=false;homeMotionInputOwner?.close();homeMotionInputOwner=HomeMotionInputOwner(this,s.photo);homeMotionInputKey=s.photo.cacheKey}
            homeMotionInputOwner
        }else null
        homeMotionPreparingState=s;homeMotionRequestedAutoplay=autoplay;homeMotionAutoSource=s.photo?.cacheKey
        val epoch=homeMotionEpoch
        homeMotionPrepare=lifecycleScope.launch{
            var transferred=false
            try {
                val job=currentCoroutineContext()
                withContext(Dispatchers.Default){snapshot.prepare{job.ensureActive()};snapshot.motionInput=motionOwner?.acquire{job.ensureActive()}}
                ensureActive()
                if(epoch==homeMotionEpoch && HomeMotionSnapshot.matches(s,model.state.value,homeMotionHeld)){
                    homeMotionMissingPair=kind==EffectKind.OPTICAL_LEAK && snapshot.motionInput?.file==null && EffectMotionInput.needsPair(s.photo?.originalUri)
                    homeMotionFrame.post{homePairAccess.requestIfNeeded(homeMotionMissingPair)}
                }
                if(epoch!=homeMotionEpoch || homeMotionKind!=kind || !HomeMotionSnapshot.matches(s,model.state.value,homeMotionHeld))return@launch
                if(retained!=null && homeMotion===retained){
                    retained.replaceSnapshot(snapshot){applied->
                        if(epoch==homeMotionEpoch && homeMotion===retained){
                            homeMotionPreparingState=null
                            if(applied){
                                homeMotionState=s
                                if (homeMotionStage?.deferResize == true) homeMotionStage?.requestLayout()
                                if(homeMotionRequestedAutoplay)retained.replay()
                            }
                            else toast(dev.filmroom.i18n.L10n.text(R.string.home_motion_error))
                        }
                    }
                    transferred=true
                }else {
                    lateinit var player:HomeMotionPreview
                    player=HomeMotionPreview(this@MainActivity,kind,snapshot,homeMotionRequestedAutoplay){ok->
                        if(!ok && homeMotion===player){stopHomeMotion();toast(dev.filmroom.i18n.L10n.text(R.string.home_motion_error))}
                        else if(ok && homeMotion===player)refreshHomeMotionDetail()
                    }
                    restoreHomeMotionViewport(player,s.photo?.cacheKey,kind)
                    player.onPlaybackChanged = { if (homeMotion === player) updateLiveResize() }
                    player.onViewportChanged = { scale, moving ->
                        if (homeMotion === player) {
                            homeMotionViewportMoving = moving
                            updateLiveResize()
                            if (liveOwnsViewport()) {
                                zoomFrames?.viewport(scale.toDouble(),moving)
                                if (!moving) refreshHomeMotionDetail()
                            }
                        }
                    }
                    transferred=true;homeMotion=player;homeMotionState=s;homeMotionPreparingState=null;homeMotionPhotoKey=s.photo?.cacheKey
                    // Hide ordinary-photo detail and speculative prewarm, not the editor's
                    // whole-frame refinement: the visible Live cover also needs its sharp frame.
                    updateViewportVisibility();model.setPrewarmForeground(false)
                    val stage=HomeMotionStage(this@MainActivity,player) { player.sceneAspect }
                    homeMotionStage=stage
                    updateLiveResize()
                    homeMotionFrame.addView(stage,1,FrameLayout.LayoutParams(-1,-1).apply{bottomMargin=(photo.layoutParams as FrameLayout.LayoutParams).bottomMargin})
                    player.isClickable=false
                }
            }catch(e:CancellationException){throw e}
            catch(_:Exception){ensureActive();HomeMotionLog.record(HomeMotionEvent.FAIL,kind,HomeMotionReason.UNKNOWN);if(retained==null)stopHomeMotion();toast(dev.filmroom.i18n.L10n.text(R.string.home_motion_error))}
            catch(_:OutOfMemoryError){HomeMotionLog.record(HomeMotionEvent.FAIL,kind,HomeMotionReason.MEMORY);if(retained==null)stopHomeMotion();toast(dev.filmroom.i18n.L10n.text(R.string.toast_memory))}
            finally{if(!transferred){
                snapshot.close()
                if(epoch==homeMotionEpoch){homeMotionPreparingState=null;homeMotionPrepare=null}
            }}
        }
    }
    private fun restoreHomeMotionViewport(player:HomeMotionPreview,photoKey:String?,kind:EffectKind){
        pausedMotionViewport?.let { saved->
            if(saved.photoKey==photoKey && saved.kind==kind)player.restoreViewport(saved.viewport)
        }
        pausedMotionViewport=null
    }
    private fun currentMotionViewport():PausedMotionViewport? = homeMotion?.let { player->
        val key=homeMotionPhotoKey;val kind=homeMotionKind
        if(key!=null && kind!=null)PausedMotionViewport(key,kind,player.saveViewport()) else null
    } ?: pausedMotionViewport
    private fun savePausedMotionViewport(out:Bundle){
        currentMotionViewport()?.let { saved->
            out.putBundle("homeMotionViewport",Bundle().apply {
                putString("source",saved.photoKey);putString("kind",saved.kind.name)
                putFloatArray("transform",floatArrayOf(saved.viewport.scale,saved.viewport.offsetX,saved.viewport.offsetY))
            })
        }
    }
    private fun readPausedMotionViewport(saved:Bundle?){
        pausedMotionViewport=null
        val state=saved?.getBundle("homeMotionViewport") ?: return
        val key=state.getString("source") ?: return
        val kind=state.getString("kind")?.let{runCatching{EffectKind.valueOf(it)}.getOrNull()} ?: return
        val v=state.getFloatArray("transform") ?: return
        if(v.size!=3 || v.any{!it.isFinite()} || v[0]<=0f)return
        pausedMotionViewport=PausedMotionViewport(key,kind,dev.filmroom.effects.HomeMotionViewport.State(v[0],v[1],v[2]))
    }
    private fun pauseHomeMotion(){
        val saved=currentMotionViewport()
        stopHomeMotion()
        pausedMotionViewport=saved
    }
    private fun stopHomeMotion(){
        cancelHomeMotionHold()
        disposeHomeMotionPlayer()
    }
    private fun disposeHomeMotionPlayer(){
        pausedMotionViewport=null
        if(homeMotion!=null || homeMotionPrepare?.isActive==true)HomeMotionLog.record(HomeMotionEvent.STOP,homeMotionKind)
        homeMotionHeld=false;homeMotionRequestedAutoplay=false
        cancelHomeMotionPreparation();homeMotionState=null;homeMotionPhotoKey=null
        val old=homeMotion;homeMotion=null;homeMotionViewportMoving=false;old?.close()
        homeMotionStage?.let{(it.parent as? ViewGroup)?.removeView(it)};homeMotionStage=null
        updateHomeMotionButton()
        updateViewportVisibility()
        model.setPrewarmForeground(detailForeground);model.setPreviewForeground(detailForeground)
    }

    private fun updateViewportVisibility() {
        // A picker temporarily pauses the charged detail context. A real
        // background transition or Live takeover still destroys it.
        if (::photo.isInitialized) photo.setForeground(detailForeground && !liveOwnsViewport())
        zoomFrames?.setPickerCovered(model.filmPickerExpanded)
        zoomFrames?.foreground(detailForeground)
        if(::photo.isInitialized)bindZoomFrame(model.state.value)
    }

    private fun pickerCoverageChanged(expanded: Boolean) {
        if (expanded == model.filmPickerExpanded) return
        model.filmPickerExpanded = expanded
        if (expanded) {
            // A pending hold or late Live preparation must not play behind the grid.
            homeMotionRequestedAutoplay = false
            if (!releaseHomeMotionHold()) homeMotion?.showCover()
        }
        updateViewportVisibility()
        if (!expanded) {
            refreshHomeMotion()
            refreshHomeMotionDetail()
        }
    }

    private fun presentZoomFrame() {
        val frames=zoomFrames
        photo.presentZoomFrame(frames?.bitmap,frames?.ownsDetail==true,frames?.allowNativeDetail==true,
            frames?.allowFallbackWarmup==true,frames?.originalBase,
            paused=frames?.interactionPaused==true || dragging,
            blocked=liveOwnsViewport() || zoomExporting)
    }
    private fun bindZoomFrame(s:EditorUiState) {
        val allowed=model.localDetailEnabled && s.startupReady && s.busy==null && !s.updating && !s.previewRefining &&
            !s.compositionEditing && s.rendered!=null && s.parameters==s.renderedParameters
        if(!::photo.isInitialized)return
        val live=liveOwnsViewport()
        // Preserve gesture state. Do not let any intermediate ownership callback
        // open the previous science or the legacy grid during this commit.
        photo.updatePresentation {
            // Live consumes the whole bitmap without PhotoView's stamp mask.
            val liveStamp=live && !s.parameters.preImagingBorder && s.imprintPlan?.isEmpty==false
            zoomFrames?.bind(s.photo,s.parameters,s.rendered,allowed && !liveStamp,s.compare,s.exporting || zoomExporting,
                idleUpgrade=!live,viewportZoom=if(live)homeMotion!!.viewportScale.toDouble() else photo.viewport.zoom,
                viewportMoving=if(live)homeMotionViewportMoving else photo.zoomViewportMoving)
            presentZoomFrame()
        }
        refreshHomeMotionDetail()
    }
    private fun refreshHomeMotionDetail(){
        if (model.filmPickerExpanded) return
        val player=homeMotion?:return
        val kind=homeMotionKind?:return
        val state=model.state.value
        if(!state.parameters.preImagingBorder && state.imprintPlan?.isEmpty==false)return
        val detail=zoomFrames?.bitmap?:return
        if(!liveOwnsViewport() || player.isPlaying || homeMotionPreparingState!=null ||
            !HomeMotionSnapshot.matches(homeMotionState,state) || detail===homeMotionDetailBitmap || homeMotionDetailPending!=null || homeMotionDetailJob?.isActive==true)return
        val epoch=homeMotionEpoch
        val snapshot=try{HomeMotionSnapshot.capture(state,kind,false,detail)}catch(_:Exception){return}catch(_:OutOfMemoryError){return}
        val detailToken=++homeMotionDetailToken
        homeMotionDetailPending=detail
        homeMotionDetailJob=lifecycleScope.launch{
            var transferred=false
            try{
                val job=currentCoroutineContext()
                withContext(Dispatchers.Default){snapshot.prepare{job.ensureActive()};if(kind==EffectKind.OPTICAL_LEAK)snapshot.motionInput=homeMotionInputOwner?.acquire{job.ensureActive()}}
                ensureActive()
                if(detailToken!=homeMotionDetailToken || epoch!=homeMotionEpoch || homeMotion!==player || !liveOwnsViewport() || player.isPlaying ||
                    zoomFrames?.bitmap!==detail || !HomeMotionSnapshot.matches(homeMotionState,state) || !HomeMotionSnapshot.matches(state,model.state.value))return@launch
                player.replaceSnapshot(snapshot){applied->
                    if(detailToken==homeMotionDetailToken && epoch==homeMotionEpoch && homeMotion===player){
                        if(homeMotionDetailPending===detail)homeMotionDetailPending=null
                        if (applied) {
                            homeMotionDetailBitmap = detail
                            if (homeMotionStage?.deferResize == true) homeMotionStage?.requestLayout()
                        }
                        if(zoomFrames?.bitmap!==detail)photo.post{refreshHomeMotionDetail()}
                    }
                }
                transferred=true
            }catch(e:CancellationException){throw e}catch(_:Exception){}catch(_:OutOfMemoryError){}
            finally{if(!transferred){
                snapshot.close();if(detailToken==homeMotionDetailToken && homeMotionDetailPending===detail)homeMotionDetailPending=null
                if(detailToken==homeMotionDetailToken && epoch==homeMotionEpoch && zoomFrames?.bitmap!==detail)photo.post{refreshHomeMotionDetail()}
            }}
        }
    }
    private fun updateDetailStatus(status:dev.filmroom.roi.DetailStatus){
        if(!::detailLoading.isInitialized)return
        val state=model.state.value
        val key=state.photo?.cacheKey?.takeIf{it==shownSource}
        val scienceReady=if(state.parameters.filmBorder && state.parameters.filmBorderStage==1)state.renderedParameters==state.parameters else state.renderedParameters?.copy(imprint=state.parameters.imprint,filmBorder=state.parameters.filmBorder,negativeWhiteHoles=state.parameters.negativeWhiteHoles,composition=state.parameters.composition,crop=state.parameters.crop,mediumFormat=state.parameters.mediumFormat,mediumPortrait=state.parameters.mediumPortrait,independentBorder=state.parameters.independentBorder)==state.parameters
        val presentationChanged=state.renderedParameters?.let{it.filmBorder!=state.parameters.filmBorder || it.negativeWhiteHoles!=state.parameters.negativeWhiteHoles || it.composition!=state.parameters.composition || it.crop!=state.parameters.crop || it.mediumFormat!=state.parameters.mediumFormat || it.mediumPortrait!=state.parameters.mediumPortrait || it.independentBorder!=state.parameters.independentBorder}==true
        val compositionOnly=state.compositionSource!=null && scienceReady && (state.compositionEditing || presentationChanged)
        val eligible=!(state.parameters.filmBorder && state.parameters.filmBorderStage==1) && state.parameters.activeIndependentBorder==null && model.localDetailEnabled && state.startupReady && state.busy==null && !state.exporting && ((!state.updating && !state.previewRefining) || compositionOnly) && !state.compare && state.rendered!=null && scienceReady
        val wholeFrameRefining=state.parameters.preImagingBorder && state.previewRefining && state.startupReady && state.busy==null && !state.exporting && !state.compare && state.rendered!=null
        detailLoading.visibility=if(detailForeground && (zoomFrames?.loading==true || wholeFrameRefining || (!liveOwnsViewport() && detailFeedback.showLoading(status,key,eligible,detailForeground))))View.VISIBLE else View.INVISIBLE
        detailFeedback.takeFailureToast(status,key,eligible && !liveOwnsViewport(),detailForeground)?.let{
            Toast.makeText(this,it,Toast.LENGTH_SHORT).show()
        }
    }
    private fun bind(s:EditorUiState){
        if (!printPickerWarmupStarted && s.editable && s.parameters.printExposureEv != 0f) {
            printPickerWarmupStarted = true
            lifecycleScope.launch(Dispatchers.IO) {
                dev.filmroom.ui.FilmPickerPreviews.warmPrint(applicationContext.assets)
            }
        }
        if (!s.editable || s.compositionEditing || s.exporting || s.photo == null || shownPhoto !== s.photo) clearFilmStory()
        if(s.compositionEditing || s.exporting || s.photo==null || shownPhoto!==s.photo)filmPicker?.dismiss(false)
        else filmPicker?.let { picker ->
            picker.sync()
            picker.syncPreview(s.original, s.parameters, activeFrame = model.filmPickerFrame(s)) { filmPickerPhoto(s) }
        }
        if(restoringFilmPicker && s.editable && !s.compositionEditing && !s.exporting){
            editorHost.post {
                if (!restoringFilmPicker || isFinishing || isDestroyed) return@post
                val picker = buildFilmPicker(null) ?: run {
                    pickerCoverageChanged(false)
                    return@post
                }
                restoringFilmPicker = false
                picker.expand(restoringPickerStock)
                restoringPickerStock = null
            }
        }
        if (homeHoldTarget != null && !currentHold(s)) releaseHomeMotionHold()
        if(homeMotionInputKey!=s.photo?.cacheKey){homeMotionInputOwner?.close();homeMotionInputOwner=null;homeMotionInputKey=null}
        if(homeMotion!=null && (homeMotionPhotoKey!=s.photo?.cacheKey || s.compositionEditing || s.exporting))stopHomeMotion()
        // Compare brings the original in front of the retained Live stage. Never destroy/rebuild
        // the stage here: that exposes the ordinary processed photo while preparing it again.
        if(s.compare){homeMotion?.cancelViewportGesture();cancelHomeMotionHold();homeMotionHeld=false;homeMotionRequestedAutoplay=false;homeMotion?.showCover()}
        // Move behind the opaque PhotoView without hiding/removing the SurfaceView:
        // visibility changes would destroy its surface and flash on the return transition.
        homeMotionStage?.translationZ=if(s.compare)-1f else 0f
        homeMotionState?.let{old->
            if(!HomeMotionSnapshot.canRetain(old,s)) {
                // The old player's pixels are stale. A pending hold validated above
                // still owns the new RAW frame, including its original hold timer.
                if (currentHold(s) && !homeMotionHeld) disposeHomeMotionPlayer() else stopHomeMotion()
            }
            else if(!HomeMotionSnapshot.matches(old,s,homeMotionHeld))homeMotion?.showCover()
        }
        homeMotionPreparingState?.let{if(!HomeMotionSnapshot.matches(it,s,homeMotionHeld))cancelHomeMotionPreparation()}
        startWaitingMotion()
        refreshHomeMotion()
        if(s.exporting)window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val hasPhoto=s.photo!=null
        val sourceChanged=hasPhoto && shownSource!=s.photo?.cacheKey
        // A redeveloped RAW may retain its file key. Rebind photo-owned listeners
        // to the new source object without resetting zoom for the same file.
        s.photo?.cacheKey?.let { key ->
            if(key!=toolPhoto){
                if(toolPhoto!=null && !model.keepsBatchPhoto(toolPhoto) && selected!="composition"){
                    selected=""
                    landscapePositions.clear()
                }
                if (!model.keepsBatchPhoto(toolPhoto)) lastTool.clear()
                toolPhoto=key
            }
        }
        val photoChanged = shownPhoto !== s.photo
        if (photoChanged) {
            if(sourceChanged)cancelPreviewInput()
            filmPickerCache.clear()
            imprintDraftPreview = null
            if (shownPhoto != null) { independentBorderPanel.dismiss(); imprintDialog?.dismiss(); imprintDialog = null }
        }
        shownPhoto = s.photo
        welcomeScroll.visibility=if(hasPhoto)View.GONE else View.VISIBLE
        // The readout and original hint share one passive column, clear of the detail spinner.
        val showSourceBadge=hasPhoto && (s.compare || s.rendered==null)
        badge.visibility=if(showSourceBadge)View.VISIBLE else View.GONE
        badge.importantForAccessibility=if(showSourceBadge)View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val shown=if(s.compare)s.original else s.rendered ?: s.original
        histogram.bind(dev.filmroom.ui.PreviewHistogramInput.from(s),s.photo?.cacheKey?.let{"$it:${s.compare || s.rendered==null}"})
        // Never enter a new presentation kind through the previous bitmap's gesture adapter.
        val presentationReady=if(s.parameters.activeIndependentBorder!=null)s.parameters.matchesIndependentSnapshot(s.presentation)
            else if(s.parameters.filmBorder)s.presentation!=null && s.renderedParameters?.filmBorder==true && s.renderedParameters.filmBorderStage==s.parameters.filmBorderStage && s.presentation.mediumFormat==s.parameters.effectiveMediumFormat && s.presentation.mediumPortrait==s.parameters.effectiveMediumPortrait
            else s.cropPresentation!=null && s.renderedParameters?.filmBorder==false
        photo.updatePresentation {
            if(lastBitmap!==shown){
                photo.onNextPreviewDraw=null
                if(!s.compare && shown!=null && shown===s.rendered)s.renderedDiagnosticContext?.let { diagnostic ->
                    photo.onNextPreviewDraw={drawn->if(drawn===shown){
                        diagnostic.timing?.nextDraw(diagnostic)
                        previewBench?.draw(diagnostic.kind.name,s.renderedParameters)
                    }}
                }
                photo.bitmap=shown;lastBitmap=shown
                if(!s.compare && shown!=null && shown===s.rendered)s.renderedDiagnosticContext?.let(model::previewBound)
            }
            if(!model.localDetailEnabled)photo.disableDetail()
            val scienceReady=if(s.parameters.filmBorder && s.parameters.filmBorderStage==1)s.renderedParameters==s.parameters else s.renderedParameters?.copy(imprint=s.parameters.imprint,filmBorder=s.parameters.filmBorder,negativeWhiteHoles=s.parameters.negativeWhiteHoles,composition=s.parameters.composition,crop=s.parameters.crop,mediumFormat=s.parameters.mediumFormat,mediumPortrait=s.parameters.mediumPortrait,independentBorder=s.parameters.independentBorder)==s.parameters
            val presentationChanged=s.renderedParameters?.let{it.filmBorder!=s.parameters.filmBorder || it.negativeWhiteHoles!=s.parameters.negativeWhiteHoles || it.composition!=s.parameters.composition || it.crop!=s.parameters.crop || it.mediumFormat!=s.parameters.mediumFormat || it.mediumPortrait!=s.parameters.mediumPortrait || it.independentBorder!=s.parameters.independentBorder}==true
            val compositionOnly=s.compositionSource!=null && scienceReady && (s.compositionEditing || presentationChanged)
            photo.bindDetail(s.photo,s.parameters,!(s.parameters.filmBorder && s.parameters.filmBorderStage==1) && s.parameters.activeIndependentBorder==null && model.localDetailEnabled && s.startupReady && s.busy==null && ((!s.updating && !s.previewRefining) || compositionOnly) && !s.exporting && s.rendered!=null && scienceReady,s.compare,presentedBorder=!s.compare && s.rendered!=null && (s.renderedParameters?.filmBorder==true || s.renderedParameters?.activeIndependentBorder!=null || s.cropPresentation!=null))
            if(sourceChanged){if(restoredSource==s.photo?.cacheKey&&restoredViewer!=null)photo.restoreViewerState(restoredViewer!!)else if(restoredSource==s.photo?.cacheKey&&restoredZoom!=null)photo.restoreTransform(restoredZoom!!)else photo.resetZoom();restoredZoom=null;restoredViewer=null}
            photo.preImagingCompositionPreview=!s.compare && s.renderedParameters?.preImagingBorder==true
            if((s.parameters.activeIndependentBorder!=null && s.parameters.matchesIndependentSnapshot(s.presentation)) || (s.presentation!=null && s.renderedParameters?.filmBorder==true && s.renderedParameters.filmBorderStage==s.parameters.filmBorderStage && s.presentation.mediumFormat==s.parameters.effectiveMediumFormat && s.presentation.mediumPortrait==s.parameters.effectiveMediumPortrait) || (s.rendered==null && s.parameters.filmBorder))photo.bindComposition(if(s.compare)null else s.presentation,s.compositionSource,s.photo?.let{s.parameters.presentationTransform(it.originalWidth,it.originalHeight)} ?: s.parameters.composition,
                s.compositionEditing && presentationReady && !s.compare,interactiveBorder=s.interactiveBorder){transform,commit->model.composition(transform,commit)}
            else photo.bindCrop(if(s.compare)null else s.cropPresentation,s.compositionSource,s.parameters.crop,
                s.compositionEditing && presentationReady && !s.compare){transform,commit->model.composition(transform,commit)}
            bindImprintPreview(s)
            bindZoomFrame(s)
        }
        pendingImprintDraft?.takeIf{s.editable}?.let{draft->
            pendingImprintDraft=null
            if(pendingImprintSource==s.photo?.cacheKey)openImprintDialog(draft)
            pendingImprintSource=null
        }
        updateDetailStatus(photo.detailStatus)
        badge.text=if(s.compare)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1b0acbdaf172)else if(showSourceBadge)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c37117eec876)else ""
        enabled(resetPresetButton,s.editable && !s.compositionEditing)
        enabled(recipeButton,s.editable && !s.compositionEditing)
        pendingSavedPreset?.takeIf{s.editable}?.let{pendingSavedPreset=null;savedPresetDialogs.restore(it)}
        enabled(importButton,s.startupReady&&s.busy==null);enabled(exportButton,s.canExport);enabled(undo,s.editable&&s.canUndo);enabled(redo,s.editable&&s.canRedo);enabled(compare,s.rendered!=null&&s.busy==null)
        if(boundCompare!=s.compare){
            boundCompare=s.compare
            compare.contentDescription=if(s.compare)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a21efd19b7df)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_36c69988127e);compare.isSelected=s.compare;compare.background=shape(if(s.compare)accent else raised)
            compare.compoundDrawables.filterNotNull().forEach{it.setTint(if(s.compare)FilmroomPalette.onAccent else ink)}
        }
        loading.visibility=if(!s.exporting&&s.busy!=null)View.VISIBLE else View.GONE;loadingText.text=s.busyDisplay ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c3c12cabaae9)
        val refreshing=s.updating && s.busy==null && !s.exporting
        refreshCancel.visibility=if(refreshing)View.VISIBLE else View.GONE
        compare.visibility=if(s.photo==null || s.busy!=null)View.GONE else View.VISIBLE
        enabled(infoButton,!refreshing)
        if(refreshing){enabled(recipeButton,false);enabled(compare,false)}
        infoButton.visibility=if(s.photo!=null)compare.visibility else View.GONE
        recipeButton.visibility=compare.visibility
        homeMotionButton.visibility=compare.visibility;enabled(homeMotionButton,!refreshing && HomeMotionSnapshot.ready(s))
        batchStrip.bind(s)
        if(!compare.isEnabled || compare.visibility!=View.VISIBLE)finishComparePress()
        enabled(compositionButton,s.editable && s.rendered!=null && presentationReady && !s.compare)
        if(landscapeEditor)tools.findViewWithTag<View>("crop-adjust")?.let{enabled(it,compositionButton.isEnabled)}
        if(!s.compositionEditing && selected=="composition")restoreCompositionTool()
        if(boundCompositionEditing!=s.compositionEditing){
            boundCompositionEditing=s.compositionEditing
            compositionButton.isSelected=s.compositionEditing
            compositionButton.setTextColor(if(s.compositionEditing)accent else ink)
            compositionButton.background=shape(if(s.compositionEditing)raised else Color.TRANSPARENT)
            compositionButton.compoundDrawables.filterNotNull().forEach{it.setTint(if(s.compositionEditing)accent else ink)}
        }
        updateExportProgress(s)
        showStatus(s)
        // Tool values depend on scientific parameters and border ON/OFF, not the crop or edit mode.
        // Keep existing listeners/views during a gesture; every mutation reads current parameters.
        val rawSource=s.photo?.isRawSource==true
        val toolValues=builtParameters?.let{it.copy(composition=s.parameters.composition,crop=it.crop.copy(transform=s.parameters.crop.transform))}
        if(!dragging && filmPicker==null && (photoChanged || toolValues!=s.parameters || builtCompositionEditing!=s.compositionEditing ||
            (s.compositionEditing && builtCompositionAspect!=s.parameters.composition.targetAspect) || tools.tag!=s.editable || builtRawSource!=rawSource)){buildTools()}
        else syncFilmGuide()
        val straighten=if(s.parameters.filmBorder)s.parameters.composition.straightenDegrees else s.parameters.crop.transform.straightenDegrees
        straightenDial?.angle=straighten
        straightenReset?.let{enabled(it,s.editable && s.compositionEditing && straighten!=0.0)}
    }
    private var importErrorKey:String?=null
    private var importErrorView:View?=null
    private fun showImportError(s:EditorUiState){
        val failure=s.importFailure
        val engine=failure==null && s.engineUnavailableDisplay!=null && lastEngineNotice==null
        val key=if(engine)"engine" else failure?.let { "${s.importAttempt}:${it.key}" }
        if(importErrorView!=null && importErrorKey==key && s.busy==null)return
        importErrorView?.let { homeMotionFrame.removeView(it) }
        importErrorView=null
        if(key==null || s.busy!=null)return
        val code=if(engine)R.string.toast_engine else dev.filmroom.i18n.ToastText.resourceForKey(failure?.key)
        val diagnostics=code==R.string.toast_engine
        val smaller=code in listOf(R.string.toast_raw_pixel_limit,R.string.toast_raster_pixel_limit,
            R.string.toast_file_limit,R.string.toast_memory,R.string.toast_edge_limit_30000,R.string.toast_edge_limit_32768)
        val reason=if(engine)getString(code) else dev.filmroom.i18n.ToastText.forMessage(failure)
        val panel=row().apply {
            tag="import-failure"
            background=shape(surface)
            setPadding(dp(10),dp(8),dp(4),dp(8))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_info)
                imageTintList=ColorStateList.valueOf(accent)
            },LinearLayout.LayoutParams(dp(22),dp(22)).apply { marginEnd=dp(10) })
            addView(LinearLayout(context).apply {
                orientation=LinearLayout.VERTICAL
                isFocusable=true
                addView(text(reason,15f).apply { accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE })
                addView(text(getString(when {
                    diagnostics -> R.string.ed_diagnose
                    smaller -> R.string.ed_smaller
                    else -> R.string.ed_again
                }),13f,accent))
                setOnClickListener {
                    haptic()
                    if(diagnostics) {
                        if(!settingsOpening) {
                            settingsOpening=true
                            startActivity(Intent(this@MainActivity,SettingsActivity::class.java).putExtra("showDiagnostics",true))
                        }
                    } else importDialog()
                }
            },LinearLayout.LayoutParams(0,-2,1f))
            if(!diagnostics && !smaller && failure!=null)addView(button(getString(R.string.ed_reason)){
                val safe=failure.takeIf{it.args.isEmpty()}?.render() ?: getString(R.string.text_c976e3b99689)
                AlertDialog.Builder(this@MainActivity).create().presentSheet(reason,text(safe),.7f)
            })
            addView(iconButton(getString(R.string.review_close),R.drawable.ic_close){
                if(engine)lastEngineNotice=s.engineUnavailableDisplay
                else model.dismissImportFailure()
                showImportError(model.state.value)
            })
        }
        importErrorView=panel
        importErrorKey=key
        homeMotionFrame.addView(panel,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply{setMargins(dp(12),0,dp(12),dp(if(s.photo==null)8 else 64))})
    }
    private fun showStatus(s:EditorUiState){
        showImportError(s)
        if(s.recoveryFailed||s.restoreRetryAvailable){
            if(recoveryDialog==null)recoveryDialog=if(s.recoveryFailed) {
                AlertDialog.Builder(this).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_168ac579f2fb))
                    .setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_74edb00b2c95))
                    .setCancelable(false).setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_77b9d0a61b6d)){_,_->recoveryDialog=null;model.retryRecovery()}
                    .setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a558cf14eef8)){_,_->finish()}.showReadable()
            } else {
                AlertDialog.Builder(this).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.raw_restore_retry_title))
                    .setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.raw_restore_retry_message))
                    .setCancelable(false).setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.raw_restore_retry_action)){_,_->recoveryDialog=null;model.retryRestore()}
                    .setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.raw_restore_later_action)){_,_->recoveryDialog=null;model.postponeRestore()}.showReadable()
            }
        }else{recoveryDialog?.dismiss();recoveryDialog=null}
        if(s.legacyBorderRetiredNotice && model.consumeLegacyBorderRetiredNotice()){
            toast(getString(R.string.independent_border_legacy_retired_toast))
        }
        val message=s.messageDisplay?.takeUnless{it==s.photo?.developmentWarning||s.recoveryFailed||s.restoreRetryAvailable}
        if((s.importFailure==null || s.messageUi!=s.importFailure)&&message!=null&&(message!=lastToastMessage||s.messageAttempt!=lastToastAttempt))Toast.makeText(this,dev.filmroom.i18n.ToastText.forMessage(s.messageUi),Toast.LENGTH_LONG).show()
        lastToastMessage=message;lastToastAttempt=s.messageAttempt
        if(s.engineUnavailableDisplay==null)lastEngineNotice=null
    }
    private fun dismissExportProgress(){
        exportProgressDialog?.dismiss();exportProgressDialog=null
        exportProgressText=null;exportDetailsText=null;exportAnimation=null;exportCancelButton=null
    }
    private fun updateExportProgress(s:EditorUiState){
        if(!s.exporting){dismissExportProgress();return}
        if(exportProgressDialog==null){
            val dialogWidth=dp(minOf(resources.configuration.screenWidthDp-32,360))
            val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(20),dp(20),dp(16));setBackgroundResource(R.drawable.filmroom_dialog_background)}
            val animation=ProcessingAnimationView(this)
            val details=text("",13f,muted).apply{setPadding(0,dp(4),0,dp(12))}
            val logs=button(getString(R.string.text_bb1d19b85634)){diagnosticsDialog()}
            val detailPane=ScrollView(this).apply {
                visibility=View.GONE
                addView(LinearLayout(context).apply {
                    orientation=LinearLayout.VERTICAL
                    addView(details,LinearLayout.LayoutParams(-1,-2))
                    addView(logs,LinearLayout.LayoutParams(-2,-2).apply { gravity=Gravity.CENTER_HORIZONTAL })
                })
            }
            // Switching the preview never moves the progress text or the cancel target.
            content.addView(FrameLayout(this).apply {
                addView(animation,FrameLayout.LayoutParams(-1,-1))
                addView(detailPane,FrameLayout.LayoutParams(-1,-1))
            },LinearLayout.LayoutParams(-1,dp(148)))
            val progress=text("",18f).apply{gravity=Gravity.CENTER;minLines=2;accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE;setPadding(0,dp(8),0,dp(16))}
            content.addView(progress,LinearLayout.LayoutParams(-1,-2))
            val expand=getString(R.string.text_979a332955c8)
            val collapse=dev.filmroom.ui.HistoryText.COLLAPSE.text(this)
            fun Button.reserveLabel(alternate:String){
                val widest=maxOf(paint.measureText(text.toString()),paint.measureText(alternate))
                minimumWidth=maxOf(minimumWidth,widest.roundToInt()+compoundPaddingLeft+compoundPaddingRight+dp(2))
            }
            val cancel=button(getString(R.string.text_7eefaaff791f)){
                if(!model.state.value.cancelling){haptic();model.cancel()}
            }.apply { reserveLabel(getString(R.string.text_cd33cfaad6ad)) }
            val toggle=button(expand){
                val show=detailPane.visibility!=View.VISIBLE
                animation.visibility=if(show)View.GONE else View.VISIBLE
                detailPane.visibility=if(show)View.VISIBLE else View.GONE
                if(show)detailPane.scrollTo(0,0)
                text=if(show)collapse else expand
            }.apply{background=shape(Color.TRANSPARENT);setTextColor(muted);reserveLabel(collapse)}
            val actions=row().apply {
                gravity=Gravity.CENTER
                isBaselineAligned=false
                val stack=cancel.minimumWidth+toggle.minimumWidth+dp(8)>dialogWidth-content.paddingLeft-content.paddingRight
                if(stack)orientation=LinearLayout.VERTICAL
                addView(cancel,LinearLayout.LayoutParams(-2,-2))
                addView(toggle,LinearLayout.LayoutParams(-2,-2).apply {
                    if(stack)topMargin=dp(8) else marginStart=dp(8)
                })
            }
            content.addView(actions,LinearLayout.LayoutParams(-1,-2))
            exportAnimation=animation;exportProgressText=progress;exportDetailsText=details;exportCancelButton=cancel
            exportProgressDialog=AlertDialog.Builder(this)
                .setView(ScrollView(this).apply{isVerticalScrollBarEnabled=false;addView(content)}).setCancelable(false).create().apply{
                    setCanceledOnTouchOutside(false)
                    setOnKeyListener{_,key,event->
                        if(key==android.view.KeyEvent.KEYCODE_BACK){
                            if(event.action==android.view.KeyEvent.ACTION_UP&&!model.state.value.cancelling)model.cancel()
                            true
                        }else false
                    }
                    show()
                    window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                    window?.setLayout(dialogWidth,ViewGroup.LayoutParams.WRAP_CONTENT)
                }
        }
        val stage=s.busyDisplay ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_25e7efea7600)
        val display=s.exportProgress ?: dev.filmroom.engine.ExportDisplayProgress(1)
        exportProgressText?.text=if(s.cancelling)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_35e33ec9481e) else if (s.batchIntake) stage else display.compactText
        exportDetailsText?.text=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_461ec432d86f, stage)+(s.exportSpaceNote?.let{"\n\n$it"} ?: "")
        exportAnimation?.setPhoto(if (s.batchIntake) s.batchThumbnail else s.rendered ?: s.original)
        exportAnimation?.updateStage(if(s.cancelling)ProcessingVisualStage.CLEANING else ProcessingVisualStage.fromExportStep(display.stage))
        exportCancelButton?.let{enabled(it,!s.cancelling);it.text=if(s.cancelling)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_cd33cfaad6ad)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7eefaaff791f)}
    }
    private data class Control(val id:String,val label:String,val icon:Int,val help:String,
        val min:Float=0f,val max:Float=1f,val neutral:Float=0f,
        val read:(EditorState)->Float={0f},val write:(EditorState,Float)->EditorState={p,_->p},
        val active:(EditorState)->Boolean={true},val exactValue:Boolean=false,
        val parameterIds:Set<String> = setOf(id))
    private fun controls():List<Control> = controlsRaw().map(::capabilityControl)
    private fun extraControls():List<Control> = extraControlsRaw().map(::capabilityControl)
    private fun capabilityControl(c:Control)=c.copy(active={p->c.active(p)&&p.controlSupported(c.id)})
    private fun controlsRaw():List<Control> = when(group){
        "adjust"->listOf(
            Control("filmExposure",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_aacf040ce88a),R.drawable.ic_tool_exposure,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7ce0c0cf48da),-4f,4f,0f,{it.filmExposure},{p,v->p.copy(filmExposure=v)}),
            Control("brightness",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8e2f643ad160),R.drawable.ic_brightness,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8dbf138761d8),-2f,2f,0f,{it.brightness},{p,v->p.copy(brightness=v)}),
            Control("contrast",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4cbc753240e5),R.drawable.ic_tool_contrast,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0a746a522ab4),0.5f,1.5f,1f,{it.contrast},{p,v->p.copy(contrast=v)},{it.outputRoute=="print"}),
            Control("warmth",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_90f74b4ac6f1),R.drawable.ic_tool_warmth,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4bed17be043d),-1f,1f,0f,{it.warmth},{p,v->p.copy(warmth=v)},{it.outputRoute=="print"}),
            Control("saturation",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6045e74dcfa7),R.drawable.ic_tool_saturation,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_fa586db5f990),0f,2f,1f,{it.saturation},{p,v->p.copy(saturation=v)}),
            Control("profileCorrections",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.tool_profile_corrections),R.drawable.ic_tool_profile_corrections,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.tool_profile_corrections_help),exactValue=true)
        )
        "light"->listOf(
            Control("diffusionFilter",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_cda1ea706d23),R.drawable.ic_tool_diffusion,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_69c47fd991d5)),
            Control("diffusionStrength",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7351ad023c8d),R.drawable.ic_tool_diffusion,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_fc5315fbd6fd),0f,2f,0.5f,{it.diffusionStrength},{p,v->p.copy(diffusionStrength=v)},{it.diffusionFilter!="off"}),
            Control("diffusionSize",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_dfe1ad62ec51),R.drawable.ic_tool_radius,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_93ee12df430c),0.25f,2f,1f,{it.diffusionSize},{p,v->p.copy(diffusionSize=v)},{it.diffusionFilter!="off"}),
            Control("halation",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e8b4d7c5c3d2),R.drawable.ic_tool_halo,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b89612346534),0f,2f,1f,{it.halation},{p,v->p.copy(halation=v)}),
            Control("halationSize",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f08d365f119c),R.drawable.ic_tool_radius,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b5034bff2db9),0.25f,3f,1f,{it.halationSize},{p,v->p.copy(halationSize=v)},{it.halation>0})
        )
        "grain"->listOf(
            Control("grain",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5acbd63667a0),R.drawable.ic_grain,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7b7266f68310),0f,2f,1f,{it.grain},{p,v->p.copy(grain=v)}),
            Control("grainSize",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_065f01b65731),R.drawable.ic_tool_grain_size,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6c6bd5cb96c0),0.25f,3f,1f,{it.grainSize},{p,v->p.copy(grainSize=v)},{it.grain>0})
        )
        "print"->listOf(
            Control("paper",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_813cd5bf9234),R.drawable.ic_tool_paper,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_14e7fe83afcb)),
            Control("printExposureEv",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_05af46cca01b),R.drawable.ic_tool_exposure,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b2bf5f41cd45),-4f,4f,0f,{it.printExposureEv},{p,v->p.copy(printExposureEv=v)},{it.outputRoute=="print"},true),
            Control("printYellow",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3fe7b9f3a996),R.drawable.ic_tool_filter_yellow,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_15206742c3a6),-30f,30f,0f,{it.printYellow},{p,v->p.copy(printYellow=v)},{it.outputRoute=="print"}),
            Control("printMagenta",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5f542cc5a3de),R.drawable.ic_tool_filter_magenta,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0e5ad3c12a0e),-30f,30f,0f,{it.printMagenta},{p,v->p.copy(printMagenta=v)},{it.outputRoute=="print"}),
            Control("preflash",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_469f85e3c561),R.drawable.ic_tool_preflash,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7dd11c898748),0f,0.2f,0f,{it.preflash},{p,v->p.copy(preflash=v)},{it.outputRoute=="print"})
        )
        "scan"->listOf(
            Control("scanSharpenAmount",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_23cc75747b5a),R.drawable.ic_tool_sharpen,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_60d828125725),0f,2f,0f,{it.scanSharpenAmount},{p,v->p.copy(scanSharpenAmount=v)}),
            Control("scanSharpenRadius",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e9c8b36e09c7),R.drawable.ic_tool_radius,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_cff8983d8e70),0.2f,3f,0.7f,{it.scanSharpenRadius},{p,v->p.copy(scanSharpenRadius=v)},{it.scanSharpenAmount>0})
        )
        else->emptyList()
    }
    private fun extraControlsRaw():List<Control> = when(group){
        "film"->listOf(
            Control("filmStock",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c4d38d9c07cc),R.drawable.ic_film,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5f86d5d545f8)),
            Control("independentBorder",getString(R.string.border_panel_tool),R.drawable.ic_border,getString(R.string.independent_border_title)),
            Control("filmFormatMm",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9b7a0bf8b525),R.drawable.ic_tool_film_long_edge,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_13d6c864eb05),8f,120f,35f,{it.filmFormatMm},{p,v->p.copy(filmFormatMm=v)},exactValue=true),
            Control("filmDevelopmentTime",getString(R.string.bw_film_development),R.drawable.ic_tool_curve,getString(R.string.bw_development_help)),
            Control("autoExposure",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3c14663c1cfa),R.drawable.ic_tool_auto_exposure,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_eeb4cdfe3959),exactValue=true,parameterIds=setOf("autoExposure","metering")),
            Control("highlightBoostEv",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_be94f251df06),R.drawable.ic_tool_highlights,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7b779407bf2a),0f,3f,0f,{it.highlightBoostEv},{p,v->p.copy(highlightBoostEv=v)},exactValue=true),
            Control("highlightBoostRange",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7db1278a003a),R.drawable.ic_tool_radius,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f3e9a635edb2),0f,1f,0.3f,{it.highlightBoostRange},{p,v->p.copy(highlightBoostRange=v)},{it.highlightBoostEv>0},true),
            Control("highlightProtectEv",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1eb299c92ae4),R.drawable.ic_tool_protect,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_67ca9c11ac9c),0f,4f,4f,{it.highlightProtectEv},{p,v->p.copy(highlightProtectEv=v)},{it.highlightBoostEv>0},exactValue=true)
        )
        "light"->listOf(
            Control("lensBlurUm",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_35d9afa371aa),R.drawable.ic_tool_blur,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a19e8ff37742),0f,100f,0f,{it.lensBlurUm},{p,v->p.copy(lensBlurUm=v)},exactValue=true),
            Control("scatterAmount",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1ecfa7339d9b),R.drawable.ic_tool_scatter,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_df421b8d77b5),0f,2f,1f,{it.scatterAmount},{p,v->p.copy(scatterAmount=v)},exactValue=true),
            Control("scatterSize",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_27360875f5af),R.drawable.ic_tool_radius,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ff2824686803),0.25f,3f,1f,{it.scatterSize},{p,v->p.copy(scatterSize=v)},{it.scatterAmount>0},true),
            Control("halationColor",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_67eec7fc23cb),R.drawable.ic_tool_color,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_80a38a96456b),active={it.halation>0},exactValue=true),
            Control("halationBounces",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_96dc8a905d84),R.drawable.ic_tool_bounce,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_990e19e16b96),1f,5f,3f,{it.halationBounces.toFloat()},{p,v->p.copy(halationBounces=v.roundToInt())},{it.halation>0},true),
            Control("halationDecay",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d8d39aadba89),R.drawable.ic_tool_decay,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1b574ccb3dca),0f,1f,0.5f,{it.halationDecay},{p,v->p.copy(halationDecay=v)},{it.halation>0},true),
            Control("halationNormalize",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_901dc35db60c),R.drawable.ic_tool_normalize,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3aa08a91a7b7),active={it.halation>0},exactValue=true)
        )
        "grain"->listOf(
            Control("grainRedScale",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1ac007c4cc44),R.drawable.ic_tool_layer_red,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7ee55be9078d),0.25f,3f,1f,{it.grainRedScale},{p,v->p.copy(grainRedScale=v)},{it.grain>0},true),
            Control("grainGreenScale",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4178263a7543),R.drawable.ic_tool_layer_green,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7ee55be9078d),0.25f,3f,1f,{it.grainGreenScale},{p,v->p.copy(grainGreenScale=v)},{it.grain>0},true),
            Control("grainBlueScale",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bf4fa10b9092),R.drawable.ic_tool_layer_blue,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7ee55be9078d),0.25f,3f,1f,{it.grainBlueScale},{p,v->p.copy(grainBlueScale=v)},{it.grain>0},true),
            Control("grainSublayers",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0932a36c793c),R.drawable.ic_tool_layers,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_18a3261024a9),exactValue=true),
            Control("grainLayers",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_032a197cbdc1),R.drawable.ic_tool_layer_count,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bec5aa3e1052),1f,4f,1f,{it.grainLayers.toFloat()},{p,v->p.copy(grainLayers=v.roundToInt())},{it.grain>0&&!it.grainSublayers},true),
            Control("grainBlur",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_10822132628a),R.drawable.ic_tool_blur,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_703b12844fd9),0f,2f,0.65f,{it.grainBlur},{p,v->p.copy(grainBlur=v)},{it.grain>0},true),
            Control("grainDyeCloud",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7642681245ee),R.drawable.ic_tool_dye_cloud,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_697904f75f57),0f,3f,1f,{it.grainDyeCloud},{p,v->p.copy(grainDyeCloud=v)},{it.grain>0},true),
            Control("grainUniformity",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_21fab82784d2),R.drawable.ic_tool_uniform,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4e33ce2575ba),0.5f,1f,1f,{it.grainUniformity},{p,v->p.copy(grainUniformity=v)},{it.grain>0},true),
            Control("grainClumpSizeUm",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bf9837ba9fec),R.drawable.ic_tool_clump,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9dcf8c3eacb2),0f,100f,0.2f,{it.grainClumpSizeUm},{p,v->p.copy(grainClumpSizeUm=v)},{it.grain>0},true),
            Control("grainClumpStrengthNm",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c95615254a6d),R.drawable.ic_tool_clump,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c58fafa690cd),0f,1000f,30f,{it.grainClumpStrengthNm},{p,v->p.copy(grainClumpStrengthNm=v)},{it.grain>0},true)
        )
        "develop"->listOf(
            Control("filmGamma",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9f9d03c837c2),R.drawable.ic_tool_curve,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_43e5e3a7d83d),0.5f,2f,1f,{it.filmGamma},{p,v->p.copy(filmGamma=v)},{true},true),
            Control("dirAmount",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_febdf6716d8a),R.drawable.ic_tool_coupling,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2ea45ddd3494),0f,2f,1f,{it.dirAmount},{p,v->p.copy(dirAmount=v)}),
            Control("dirDiffusionUm",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d16c830dd6b9),R.drawable.ic_tool_scatter,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5add1c5c18cc),0f,100f,20f,{it.dirDiffusionUm},{p,v->p.copy(dirDiffusionUm=v)},exactValue=true),
            Control("dirSameLayer",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b52f4f0476c1),R.drawable.ic_tool_same_layer,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_57941e00a8a3),0f,2f,1f,{it.dirSameLayer},{p,v->p.copy(dirSameLayer=v)},exactValue=true),
            Control("dirInterLayer",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_cad65c0c8168),R.drawable.ic_tool_inter_layer,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_44e260b2da07),0f,2f,1f,{it.dirInterLayer},{p,v->p.copy(dirInterLayer=v)},exactValue=true)
        )
        "print"->listOf(
            Control("paperDevelopmentTime",getString(R.string.bw_print_development),R.drawable.ic_tool_curve,getString(R.string.bw_development_help)),
            Control("outputRoute",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_abc2bcc3191e),R.drawable.ic_tool_route,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0001b8c5d8e1),active={!it.isReversalFilm}),
            Control("printDiffusionFilter",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6a36379e12c4),R.drawable.ic_tool_diffusion,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_31b721f36494),active={it.outputRoute=="print"},exactValue=true),
            Control("printDiffusionStrength",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_30e570b25ae8),R.drawable.ic_tool_diffusion,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_35e2151edfde),0f,2f,0.5f,{it.printDiffusionStrength},{p,v->p.copy(printDiffusionStrength=v)},{it.outputRoute=="print"&&it.printDiffusionFilter!="off"},true),
            Control("printDiffusionSize",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_884a4b4a9697),R.drawable.ic_tool_radius,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c7fab338a3d7),0.25f,2f,1f,{it.printDiffusionSize},{p,v->p.copy(printDiffusionSize=v)},{it.outputRoute=="print"&&it.printDiffusionFilter!="off"},true),
            Control("neutralFiltersFromDatabase",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_cf53a2dacdff),R.drawable.ic_tool_neutral,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8adffac5e954),active={it.outputRoute=="print"},exactValue=true),
            Control("neutralCyan",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3369277a249a),R.drawable.ic_tool_filter_cyan,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b7bf91e866a3),0f,200f,0f,{it.neutralCyan},{p,v->p.copy(neutralCyan=v)},{it.outputRoute=="print"&&!it.effectiveNeutralFiltersFromDatabase},true),
            Control("neutralMagenta",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d74d21d856e9),R.drawable.ic_tool_filter_magenta,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b7bf91e866a3),0f,200f,65f,{it.neutralMagenta},{p,v->p.copy(neutralMagenta=v)},{it.outputRoute=="print"&&!it.effectiveNeutralFiltersFromDatabase},true),
            Control("neutralYellow",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_402b841befae),R.drawable.ic_tool_filter_yellow,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b7bf91e866a3),0f,200f,55f,{it.neutralYellow},{p,v->p.copy(neutralYellow=v)},{it.outputRoute=="print"&&!it.effectiveNeutralFiltersFromDatabase},true),
            Control("paperGamma",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7304135c5662),R.drawable.ic_tool_curve,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4362dbdb902d),0.5f,2f,1f,{it.paperGamma},{p,v->p.copy(paperGamma=v)},{it.outputRoute=="print"},true),
            Control("paperGammaFast",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6de4ace73d5d),R.drawable.ic_tool_curve,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d586866d607b),0.5f,2f,1f,{it.paperGammaFast},{p,v->p.copy(paperGammaFast=v)},{it.outputRoute=="print"},true),
            Control("paperGammaSlow",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_948834ada56f),R.drawable.ic_tool_curve,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_656f07b65ba1),0.5f,2f,1f,{it.paperGammaSlow},{p,v->p.copy(paperGammaSlow=v)},{it.outputRoute=="print"},true),
            Control("paperGammaRed",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_350e57d09710),R.drawable.ic_tool_layer_red,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6aae1486c3af),0.5f,2f,1f,{it.paperGammaRed},{p,v->p.copy(paperGammaRed=v)},{it.outputRoute=="print"},true),
            Control("paperGammaGreen",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3ddbae16e340),R.drawable.ic_tool_layer_green,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_87dcffd01b93),0.5f,2f,1f,{it.paperGammaGreen},{p,v->p.copy(paperGammaGreen=v)},{it.outputRoute=="print"},true),
            Control("paperGammaBlue",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_bd27c57099e9),R.drawable.ic_tool_layer_blue,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2d22a0ed76a2),0.5f,2f,1f,{it.paperGammaBlue},{p,v->p.copy(paperGammaBlue=v)},{it.outputRoute=="print"},true),
            Control("paperDeveloperExhaustion",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6dfc6e921ae6),R.drawable.ic_tool_exhaustion,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a04be1d22c78),0f,1f,0f,{it.paperDeveloperExhaustion},{p,v->p.copy(paperDeveloperExhaustion=v)},{it.outputRoute=="print"},true),
            Control("printIlluminant",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2311d090000f),R.drawable.ic_tool_illuminant,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_555843d03db0),active={it.outputRoute=="print"},exactValue=true),
            Control("printCompensation",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6535e9c39c2a),R.drawable.ic_tool_exposure,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ecb5cb67b187),active={it.outputRoute=="print"},exactValue=true),
            Control("normalizePrintExposure",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_99e0c3ab5f84),R.drawable.ic_tool_normalize,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a7d5a1c52f90),active={it.outputRoute=="print"},exactValue=true),
            Control("preflashYellow",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9d35c4a1f0c8),R.drawable.ic_tool_filter_yellow,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e5180d3737f5),-30f,30f,0f,{it.preflashYellow},{p,v->p.copy(preflashYellow=v)},{it.outputRoute=="print"&&it.preflash>0},true),
            Control("preflashMagenta",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_01894cdc79b1),R.drawable.ic_tool_filter_magenta,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d08a02a1d17f),-30f,30f,0f,{it.preflashMagenta},{p,v->p.copy(preflashMagenta=v)},{it.outputRoute=="print"&&it.preflash>0},true)
        )
        "scan"->listOf(
            Control("scanBlur",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1a8fd554611b),R.drawable.ic_tool_blur,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f45c23864553),0f,3f,0f,{it.scanBlur},{p,v->p.copy(scanBlur=v)},exactValue=true),
            Control("scanGlarePercent",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c08900693d28),R.drawable.ic_tool_glare,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_eeaba0ff1bbe),0f,5f,0f,{it.scanGlarePercent},{p,v->p.copy(scanGlarePercent=v)},exactValue=true),
            Control("scanGlareRoughness",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f40402359b27),R.drawable.ic_tool_roughness,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_56b172e2135b),0f,1f,0.7f,{it.scanGlareRoughness},{p,v->p.copy(scanGlareRoughness=v)},{it.scanGlarePercent>0},true),
            Control("scanGlareBlur",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_65863fca9aa3),R.drawable.ic_tool_diffusion,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_73339f074019),0f,20f,0.5f,{it.scanGlareBlur},{p,v->p.copy(scanGlareBlur=v)},{it.scanGlarePercent>0},true),
            Control("scanWhiteCorrection",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9c6c44727001),R.drawable.ic_tool_white_point,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e4d3654ef963),active={correctionSupported(it)},exactValue=true),
            Control("scanBlackCorrection",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_391a41ace427),R.drawable.ic_tool_black_point,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a4922750f39f),active={correctionSupported(it)},exactValue=true),
            Control("scanWhiteLevel",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a4e50b0ef643),R.drawable.ic_tool_white_point,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4d74dee109f4),0.5f,1f,0.98f,{it.scanWhiteLevel},{p,v->p.copy(scanWhiteLevel=v)},{it.scanWhiteCorrection&&correctionSupported(it)},true),
            Control("scanBlackLevel",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6654107ffef8),R.drawable.ic_tool_black_point,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f040ad2ae5b5),0f,0.2f,0.01f,{it.scanBlackLevel},{p,v->p.copy(scanBlackLevel=v)},{it.scanBlackCorrection&&correctionSupported(it)},true),
            Control("outputGamut",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_646130986822),R.drawable.ic_tool_gamut,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_192216b8cb6d),exactValue=true),
            Control("useGpu",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_6f16843acab7),R.drawable.ic_tool_gpu,dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8d80b85bbd7f),exactValue=true)
        )
        else->emptyList()
    }
    private fun correctionSupported(p:EditorState)=p.scannerCorrectionSupported
    private fun choiceValues(id:String):List<Pair<String,String>> = when(id){
        "filmDevelopmentTime","paperDevelopmentTime"->listOf("0.0" to getString(R.string.bw_development_default))+(if(id=="filmDevelopmentTime")listOf(4f,5f,6.5f,9f,12f)else listOf(2f,3.5f,5f,7f,9f)).map{it.toString() to "$it min"}
        "halationColor"->listOf("stock" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_683099bf5b6c),"red" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_789f61dbfcc7),"amber" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d5234258fd84),"neutral" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_574ce385b86d))
        "diffusionFilter","printDiffusionFilter"->listOf("off" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3fd47edce45b),"glimmerglass" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2eb88a373a7f),"black_pro_mist" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_adb439547ac9),"pro_mist" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3b339febf98c),"cinebloom" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_aaf1818f550f))
        "outputRoute"->listOf("print" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_499e8c373806),"direct" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b5ef62893e01))
        "printIlluminant"->listOf("TH-KG3","D50","D55","D65").map{it to it}
        "autoExposure"->dev.filmroom.ui.AutoExposureChoice.options
        "useGpu" -> listOf(
            "false" to dev.filmroom.i18n.L10n.text(R.string.text_3fd47edce45b),
            "true" to dev.filmroom.i18n.L10n.text(R.string.text_7eb336e42cb5)
        )
        "neutralFiltersFromDatabase","halationNormalize","grainSublayers","printCompensation","normalizePrintExposure","scanWhiteCorrection","scanBlackCorrection","outputGamut"->listOf("false" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3fd47edce45b),"true" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8da97ddda990))
        "profileCorrections"->listOf("false" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3fd47edce45b),"true" to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.profile_corrections_on))
        else->emptyList()
    }
    private fun choiceValue(p:EditorState,id:String):String=when(id){
        "filmDevelopmentTime"->p.filmDevelopmentTime.toString();"paperDevelopmentTime"->p.paperDevelopmentTime.toString()
        "neutralFiltersFromDatabase"->p.effectiveNeutralFiltersFromDatabase.toString();"halationColor"->p.halationColor;"diffusionFilter"->p.diffusionFilter;"printDiffusionFilter"->p.printDiffusionFilter
        "outputRoute"->p.outputRoute;"printIlluminant"->p.printIlluminant
        "halationNormalize"->p.halationNormalize.toString();"grainSublayers"->p.grainSublayers.toString();"autoExposure"->dev.filmroom.ui.AutoExposureChoice.value(p)
        "printCompensation"->p.printCompensation.toString();"normalizePrintExposure"->p.normalizePrintExposure.toString()
        "scanWhiteCorrection"->p.effectiveScanWhiteCorrection.toString();"scanBlackCorrection"->p.effectiveScanBlackCorrection.toString();"outputGamut"->p.outputGamut.toString()
        "useGpu" -> p.useGpu.toString()
        "profileCorrections"->p.profileCorrections.toString()
        else->""
    }
    private fun choose(p:EditorState,id:String,value:String):EditorState=when(id){
        "filmDevelopmentTime"->p.copy(filmDevelopmentTime=value.toFloat());"paperDevelopmentTime"->p.copy(paperDevelopmentTime=value.toFloat())
        "neutralFiltersFromDatabase"->p.copy(neutralFiltersFromDatabase=value.toBoolean());"halationColor"->p.copy(halationColor=value);"diffusionFilter"->p.copy(diffusionFilter=value);"printDiffusionFilter"->p.copy(printDiffusionFilter=value)
        "outputRoute"->p.selectOutputRoute(value)
        "printIlluminant"->p.copy(printIlluminant=value)
        "halationNormalize"->p.copy(halationNormalize=value.toBoolean());"grainSublayers"->p.copy(grainSublayers=value.toBoolean());"autoExposure"->dev.filmroom.ui.AutoExposureChoice.choose(p,value)
        "printCompensation"->p.copy(printCompensation=value.toBoolean());"normalizePrintExposure"->p.copy(normalizePrintExposure=value.toBoolean())
        "scanWhiteCorrection"->p.copy(scanWhiteCorrection=value.toBoolean());"scanBlackCorrection"->p.copy(scanBlackCorrection=value.toBoolean());"outputGamut"->p.copy(outputGamut=value.toBoolean())
        "useGpu" -> p.copy(useGpu = value.toBoolean())
        "profileCorrections"->p.copy(profileCorrections=value.toBoolean())
        else->p
    }
    // Either the first render or a return to the film tab can make the strip available.
    private fun syncFilmGuide() {
        if (filmPicker != null || filmStory != null) return
        val source = if (model.filmGuide.step == FilmGuide.Step.EXPAND && canOpenFilmPicker() &&
            model.state.value.rendered != null) {
            tools.findViewWithTag<FilmPickerDragLayout>("film-selector")?.compactSource
        } else null
        filmGuide.editorReady(source)
    }

    private fun buildTools(){
        // A confirmed story needs this layout's actual selected button as its destination.
        if (filmStory?.isApplying != true) clearFilmStory()
        if(!::tools.isInitialized)return
        if(landscapeEditor){buildLandscapeTools();syncFilmGuide();return}
        visibleStrips.forEach{rememberStrip(it);it.view.setOnScrollChangeListener(null)};visibleStrips.clear()
        val s=model.state.value
        // VM restoration/external entry must have the same single selected tool as a tap.
        if(s.compositionEditing && selected!="composition"){
            compositionReturnTool=selected;compositionReturnGroup=group;selected="composition";group="film"
        }
        if(!s.compositionEditing && selected=="composition")restoreCompositionTool()
        val p=s.parameters;tools.removeAllViews();builtParameters=p;builtCompositionEditing=s.compositionEditing;builtCompositionAspect=p.composition.targetAspect;builtRawSource=s.photo?.isRawSource==true;tools.tag=s.editable
        try {
        buildCategories()
        if(selected=="metering")selected="autoExposure" // Restore the legacy separate tool without changing parameters.
        val choices=controls()+extraControls();if(selected!="composition" && choices.none{it.id==selected})selected=choices.first().id
        val selector=HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false}
        val strip=row();selector.addView(strip)
        for(control in choices){
            strip.addView(toolButton(control.label,control.icon,selected==control.id){if(selected!=control.id)haptic();commitComposition();selected=control.id;buildTools()}.apply{tag=control.id},LinearLayout.LayoutParams(-2,-2).apply{marginEnd=dp(4)})
            if(control.id=="independentBorder"){
                (compositionButton.parent as? ViewGroup)?.removeView(compositionButton)
                strip.addView(compositionButton,LinearLayout.LayoutParams(-2,-2).apply{marginEnd=dp(4)})
            }
        }
        retainStrip(selector,strip,"tools:$group",selected)
        // Move part of the existing bottom padding below the tool strip. The
        // composition panel must keep the same height as the film-format panel.
        val gap = if (s.compositionEditing && p.activeIndependentBorder != null) dp(4) else 0
        tools.setPadding(0,0,0,dp(8) - gap)
        tools.addView(selector,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = gap })
        if(s.compositionEditing){buildCompositionTools(p,s.editable);return}
        val control=choices.first{it.id==selected}
        renderControl(control,p,s,tools)
        } finally { mountTools(); syncFilmGuide() }
    }
    private fun forgetSectionStrips(parent:View){
        fun contains(view:View):Boolean {var node:View?=view;while(node!=null){if(node===parent)return true;node=node.parent as? View};return false}
        val old=visibleStrips.filter{contains(it.view)}
        old.forEach{rememberStrip(it);it.view.setOnScrollChangeListener(null)};visibleStrips.removeAll(old.toSet())
    }
    private fun buildLandscapeTools(preserveSlider:String?=null){
        val s=model.state.value;val p=s.parameters
        if(s.compositionEditing && group!="film"){compositionReturnGroup=group;compositionReturnTool=selected;group="film";selected="composition"}
        if(!s.compositionEditing && selected=="composition")restoreCompositionTool()
        val groupChanged=landscapeBuiltGroup!=group
        if(groupChanged){
            rememberLandscapeScroll();forgetSectionStrips(tools);tools.removeAllViews();landscapeSections.clear()
            forgetSectionStrips(categoryBar.parent as View);buildCategories();landscapeBuiltGroup=group
        }
        val controls=controls()+extraControls()
        for(control in controls){
            val id=control.id
            val value=when(id){"independentBorder"->listOf(p.independentBorder,p.filmStock,p.imprint,s.photo,p.filmBorder,p.effectiveMediumFormat);"filmStock"->listOf(p.filmStock,p.filmBorder,p.negativeWhiteHoles,p.outputRoute,p.effectiveMediumFormat,p.effectiveMediumPortrait,p.independentBorder);"paper"->p.paperStock;else->if(choiceValues(id).isNotEmpty())choiceValue(p,id)else control.read(p)}
            val key=listOf(value,p.filmStock,p.paperStock,p.outputRoute,s.editable,control.active(p),if(group=="print")p.outputRoute else null,
                if(id=="independentBorder")s.compositionEditing else null,
                if(id=="outputRoute" || id=="scanWhiteCorrection" || id=="scanBlackCorrection")listOf(p.isReversalFilm,p.preferredOutputRoute,p.scannerCorrectionSupported,p.scanWhiteCorrection,p.scanBlackCorrection)else null,
                if(id=="profileCorrections")(s.photo?.isRawSource==true)else null)
            val section=landscapeSections.getOrPut(id){
                ParameterSection(LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;tag="parameter-section:$id";setPadding(0,dp(8),0,dp(12))},emptyList()).also{
                    tools.addView(it.view,LinearLayout.LayoutParams(-1,-2))
                }
            }
            if(section.key!=key){
                if(id!=preserveSlider){
                    forgetSectionStrips(section.view);section.view.removeAllViews()
                    if(id=="filmStock" || id=="paper")controlHeading(control,null,section.view)
                    renderControl(control,p,s,section.view)
                }
                section.key=key
            }
            if(id=="independentBorder"){
                val cropKey=listOf(s.compositionEditing,s.editable,p.frameStock,p.filmBorder,p.activeIndependentBorder,p.crop.mode,p.composition.targetAspect,p.effectiveMediumFormat,p.effectiveMediumPortrait)
                val crop=landscapeSections.getOrPut("composition"){
                    ParameterSection(LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;tag="parameter-section:composition";setPadding(0,dp(8),0,dp(12))},emptyList()).also{tools.addView(it.view,LinearLayout.LayoutParams(-1,-2))}
                }
                if(crop.key!=cropKey){
                    forgetSectionStrips(crop.view);crop.view.removeAllViews()
                    buildCompositionTools(p,s.editable,crop.view)
                    crop.key=cropKey
                }
            }
        }
        builtParameters=p;builtCompositionEditing=s.compositionEditing;builtCompositionAspect=p.composition.targetAspect;builtRawSource=s.photo?.isRawSource==true;tools.tag=s.editable
        if(groupChanged){
            val destination=landscapePositions[group] ?: 0
            landscapeScroll?.addOnLayoutChangeListener(object:View.OnLayoutChangeListener{
                override fun onLayoutChange(v:View,l:Int,t:Int,r:Int,b:Int,ol:Int,ot:Int,or:Int,ob:Int){
                    v.removeOnLayoutChangeListener(this);(v as ScrollView).scrollTo(0,destination)
                }
            });landscapeScroll?.requestLayout()
        }
    }
    private fun buildCategories(){
        categoryBar.removeAllViews()
        (categoryBar.parent as HorizontalScrollView).background=shape(raised)
        val groups=listOf(Triple("film",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_a97cb6107f92),R.drawable.ic_film),Triple("adjust",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f65c42a2540b),R.drawable.ic_adjust),Triple("light",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_83219449b5eb),R.drawable.ic_halation),Triple("grain",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b82bd426d236),R.drawable.ic_grain),Triple("develop",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1b5d3d55ef48),R.drawable.ic_adjust),Triple("print",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_499e8c373806),R.drawable.ic_film),Triple("scan",dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c2a291b64f6b),R.drawable.ic_gallery))
        if(groups.none{it.first==group})group="film"
        for((key,label,_) in groups)categoryBar.addView(button(label){if(group!=key || model.state.value.compositionEditing)haptic();rememberLandscapeScroll();commitComposition();if(selected!="composition" && selected.isNotBlank())lastTool[group]=selected;group=key;selected=lastTool[key].orEmpty();buildTools()}.apply{
            tag=key;setTextColor(if(group==key)accent else muted);background=shape(if(group==key)surface else Color.TRANSPARENT);isSelected=group==key
        })
        retainStrip(categoryBar.parent as HorizontalScrollView,categoryBar,"categories",group)
    }
    private fun finishCompositionForParameterEdit(){if(landscapeEditor && model.state.value.compositionEditing)commitComposition()}
    private fun renderControl(control:Control,p:EditorState,s:EditorUiState,target:LinearLayout){
        val optionValues=choiceValues(control.id)
        if(optionValues.isNotEmpty()){
            val rawCapable=control.id!="profileCorrections" || s.photo?.isRawSource==true
            controlHeading(control,null,target)
            target.addView(dev.filmroom.ui.SettledChoiceSelector(this).apply {
                bind(control.label,optionValues.map{it.second},optionValues.indexOfFirst{it.first==choiceValue(p,control.id)}) { which ->
                    finishCompositionForParameterEdit()
                    val now=model.state.value
                    if(now.editable&&control.active(now.parameters)&&(control.id!="profileCorrections"||now.photo?.isRawSource==true))
                        model.parameters(choose(now.parameters,control.id,optionValues[which].first),true)
                }
                enabled(this,s.editable&&control.active(p)&&rawCapable)
            },LinearLayout.LayoutParams(-1,-2))
            if(control.id=="profileCorrections" && s.photo!=null && !s.photo.isRawSource)
                target.addView(text(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.profile_corrections_raw_only),12f,muted))
            if(control.id=="outputRoute" && p.isReversalFilm){
                target.addView(text(getString(R.string.route_reversal_only),12f,muted))
                if(p.preferredOutputRoute=="print")target.addView(text(getString(R.string.route_print_preference_retained),12f,muted))
            }
            if((control.id=="scanWhiteCorrection" && p.scanWhiteCorrection || control.id=="scanBlackCorrection" && p.scanBlackCorrection) && !p.scannerCorrectionSupported)
                target.addView(text(getString(R.string.route_correction_preference_retained),12f,muted))
            return
        }
        when(control.id){
            "filmStock"->stockChoices(p,s,target)
            "independentBorder"->{
                val title = if (landscapeEditor) sectionTitle(control.label, control.icon) else null
                target.addView(independentBorderPanel.create(title),LinearLayout.LayoutParams(-1,-2))
            }
            "paper"->paperChoices(p,s,target)
            else->singleSlider(control,p,s.editable,target)
        }
    }
    private fun restoreCompositionTool(){
        selected=compositionReturnTool?.takeUnless{it=="composition"} ?: "filmStock"
        group=compositionReturnGroup ?: "film"
        compositionReturnTool=null;compositionReturnGroup=null
    }
    private fun commitComposition(){
        if (!model.state.value.compositionEditing) return
        tools.findViewWithTag<dev.filmroom.ui.SettledChoiceSelector>("composition-frame-format")?.finishPendingSelection()
        photo.finishCompositionGesture()
        model.confirmComposition()
        if(selected=="composition")restoreCompositionTool()
    }
    private fun buildCompositionTools(p:EditorState,editable:Boolean,target:LinearLayout=tools){
        val editing=model.state.value.compositionEditing
        val heading=dev.filmroom.ui.ResponsiveSectionHeading(this)
        val title = sectionTitle(getString(R.string.text_f02806d5dc08), R.drawable.ic_composition).apply {
            tag = "crop-title"
            if (!landscapeEditor) maxLines = 1
        }
        val independent = p.activeIndependentBorder
        val leading = if (editing && independent != null) row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title)
            val medium = independent.mediumFormat
            val options = if (medium != null) MediumFormat.entries.map { it.label } else
                Format135.entries.map { when (it) {
                    Format135.STANDARD -> getString(R.string.independent_border_standard)
                    Format135.HALF -> getString(R.string.independent_border_half)
                    Format135.XPAN -> "XPan"
                } }
            addView(dev.filmroom.ui.SettledChoiceSelector(this@MainActivity, compact = true).apply {
                bind(getString(R.string.independent_border_format), options, medium?.ordinal ?: independent.format135.ordinal) { index ->
                    photo.finishCompositionGesture()
                    if (medium != null) model.chooseIndependentFormat(medium = MediumFormat.entries[index])
                    else model.chooseIndependentFormat(format135 = Format135.entries[index])
                }
                tag = "composition-frame-format"
                enabled(this, editable)
            }, LinearLayout.LayoutParams(0,-2,1f).apply { marginStart = dp(6); marginEnd = dp(6) })
        } else title
        heading.addView(leading,LinearLayout.LayoutParams(0,-2,1f))
        target.addView(heading,LinearLayout.LayoutParams(-1,-2))
        if(p.filmBorder){
            buildFramedCompositionChoices(p,editable,editing,target)
        }else if(p.activeIndependentBorder==null){
            val choices=listOf(
                CropMode.ORIGINAL to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4b1db520af46),CropMode.FREE to dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d1047eed5dd5),CropMode.SQUARE to "1:1",
                CropMode.RATIO_3_2 to "3:2",CropMode.RATIO_2_3 to "2:3",CropMode.RATIO_4_3 to "4:3",
                CropMode.RATIO_3_4 to "3:4",CropMode.RATIO_16_9 to "16:9",CropMode.RATIO_9_16 to "9:16")
            val current=p.crop.mode
            val scroll=HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false;isVerticalScrollBarEnabled=false;tag="crop-modes-scroll"}
            val modes=row();scroll.addView(modes)
            for((mode,label)in choices)modes.addView(button(label){
                val state=model.state.value
                val crop=state.parameters.crop
                if(state.compositionEditing && (crop.mode!=mode || (mode==CropMode.ORIGINAL && crop!=CropSettings())))haptic()
                photo.finishCompositionGesture();model.chooseCompositionMode(mode)
            }.apply{
                tag="crop-mode:${mode.name}";maxLines=1;setHorizontallyScrolling(false);isSelected=current==mode;setTextColor(if(isSelected)accent else ink)
                val ratio=when(mode){
                    CropMode.RATIO_3_2->1.5;CropMode.RATIO_2_3->2.0/3.0;CropMode.RATIO_4_3->4.0/3.0;CropMode.RATIO_3_4->.75
                    CropMode.RATIO_16_9->16.0/9.0;CropMode.RATIO_9_16->9.0/16.0;CropMode.SQUARE->1.0
                    else->model.state.value.photo?.let{it.originalWidth.toDouble()/it.originalHeight.coerceAtLeast(1)} ?: 1.5
                }
                val icon=dev.filmroom.ui.CropAspectDrawable(ratio,when(mode){CropMode.FREE->"free";CropMode.ORIGINAL->"original";else->"ratio"},if(isSelected)accent else ink)
                icon.setBounds(0,0,dp(24),dp(24));setCompoundDrawables(null,icon,null,null);compoundDrawablePadding=dp(4)
                contentDescription=label
                background=shape(if(isSelected)raised else Color.TRANSPARENT);enabled(this,editable && editing)
            },LinearLayout.LayoutParams(-2,-2).apply{marginEnd=dp(4)})
            retainStrip(scroll,modes,"crop-modes:false","crop-mode:${current.name}")
            target.addView(scroll,LinearLayout.LayoutParams(-1,-2))
        }
        if(editing){
            val wheelRow=row().apply{gravity=Gravity.CENTER_VERTICAL;tag="composition-straighten-row"}
            val current=if(p.filmBorder)p.composition.straightenDegrees else p.crop.transform.straightenDegrees
            val dial=dev.filmroom.ui.StraightenDialView(this,ink,muted,accent).apply{
                tag="composition-straighten-dial";angle=current;isEnabled=editable
                onAngleChanged={angle,commit->photo.straighten(angle,commit)}
            }
            straightenDial=dial
            // An independent border already fixes the aspect ratio. Keep this row
            // the same height as the adjacent film-format ruler in the tab layout.
            val dialHeight=if(!landscapeEditor && p.activeIndependentBorder!=null) dp(48) else -2
            wheelRow.addView(dial,LinearLayout.LayoutParams(0,dialHeight,1f))
            val reset=iconButton(getString(R.string.composition_straighten_reset),R.drawable.ic_reset){
                if(dial.angle!=0.0)haptic(Haptic.DETENT)
                photo.straighten(0.0,true)
            }.apply{tag="composition-straighten-reset";enabled(this,editable && current!=0.0)}
            straightenReset=reset;wheelRow.addView(reset,LinearLayout.LayoutParams(dp(48),dp(48)))
            target.addView(wheelRow,LinearLayout.LayoutParams(-1,-2))
        }else{straightenDial=null;straightenReset=null}
        val actions=(if(landscapeEditor)dev.filmroom.ui.ResponsiveSectionHeading(this,false)else row()).also{heading.addView(it,LinearLayout.LayoutParams(-2,-2))}
        if(!editing){
            actions.addView(compositionAction(getString(R.string.composition_adjust_action),true){compositionButton.performClick()}.apply{
                tag="crop-adjust";enabled(this,editable && compositionButton.isEnabled)
            })
        }else{
            actions.addView(compositionAction(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0f3be8738),compactPortrait=true){if(model.state.value.compositionEditing)haptic();photo.discardCompositionGesture();model.cancelComposition()}.apply{tag="crop-cancel";enabled(this,editable)})
            actions.addView(compositionAction(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_36f33adaf094),true,compactPortrait=true){if(model.state.value.compositionEditing)haptic(Haptic.CONFIRM);commitComposition()}.apply{tag="crop-confirm";enabled(this,editable)},LinearLayout.LayoutParams(-2,-2).apply{if(!landscapeEditor)marginStart=dp(4)})
        }
    }
    private fun compositionPortrait(p:EditorState):Boolean = if(p.effectiveMediumFormat!=null)p.effectiveMediumPortrait
        else p.composition.targetAspect?.let{it<1.0} ?: (model.state.value.photo?.let{it.originalHeight>it.originalWidth} ?: false)
    private fun buildFramedCompositionChoices(p:EditorState,editable:Boolean,editing:Boolean,target:LinearLayout){
        val portrait=compositionPortrait(p)
        val label=dev.filmroom.i18n.L10n.text(if(portrait)R.string.text_cad49035a99d else R.string.text_61d5477ed69a)
        val nextLabel=dev.filmroom.i18n.L10n.text(if(portrait)R.string.text_61d5477ed69a else R.string.text_cad49035a99d)
        val controls=row().apply{tag="composition-frame-controls"}
        val toggle=button(label){
            // Read the live draft, not the captured binding: rapid taps must alternate.
            photo.finishCompositionGesture()
            val state=model.state.value
            if(state.editable && state.compositionEditing && state.parameters.filmBorder){
                haptic()
                model.chooseCompositionMode(if(compositionPortrait(state.parameters))CropMode.RATIO_3_2 else CropMode.RATIO_2_3)
            }
        }.apply{
            tag="composition-orientation-toggle";textSize=12f;maxLines=1
            setPadding(dp(10),dp(8),dp(10),dp(8));setTextColor(ink)
            background=android.graphics.drawable.InsetDrawable(shape(raised),0,dp(4),0,dp(4))
            // InsetDrawable supplies padding; restore the intended text bounds afterwards.
            setPadding(dp(10),dp(8),dp(10),dp(8))
            val icon=dev.filmroom.ui.OrientationToggleDrawable(portrait,ink)
            icon.setBounds(0,0,dp(24),dp(24));setCompoundDrawablesRelative(icon,null,null,null);compoundDrawablePadding=dp(6)
            contentDescription=getString(R.string.composition_orientation_toggle_description,label,nextLabel)
            androidx.core.view.ViewCompat.setStateDescription(this,label);tooltipText=contentDescription;enabled(this,editable && editing)
        }
        controls.addView(toggle,LinearLayout.LayoutParams(-2,-2))
        controls.addView(View(this).apply{setBackgroundColor(raised);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO},LinearLayout.LayoutParams(dp(1),dp(24)).apply{marginStart=dp(8);marginEnd=dp(8)})
        val hasMedium=p.frameFormats.has120
        val formats=p.frameFormats.formats
        val isMax8=p.frameStock==dev.filmroom.border.Cinema8Definitions.STOCK
        val fixedFormatKey=if(isMax8) "max8" else "135"
        val formatScroll=HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false;isVerticalScrollBarEnabled=false;clipToPadding=false}
        val formatChoices=row();formatScroll.addView(formatChoices)
        for(format in formats){
            val formatLabel=format?.label ?: if(isMax8) "Super 8 · Max8" else "135"
            formatChoices.addView(button(formatLabel){
                val state=model.state.value
                if(state.compositionEditing && state.parameters.effectiveMediumFormat!=format)haptic()
                photo.finishCompositionGesture();model.chooseCompositionFormat(format)
            }.apply{
                tag="composition-format:${format?.name ?: fixedFormatKey}";maxLines=1;setHorizontallyScrolling(false)
                isSelected=p.effectiveMediumFormat==format;setTextColor(if(isSelected)accent else ink)
                contentDescription=dev.filmroom.i18n.L10n.text(R.string.medium_format_label)+" · "+formatLabel
                background=android.graphics.drawable.InsetDrawable(shape(if(isSelected)raised else Color.TRANSPARENT),0,dp(4),0,dp(4))
                setPadding(dp(12),dp(8),dp(12),dp(8));enabled(this,editable && editing && hasMedium)
            },LinearLayout.LayoutParams(-2,-2).apply{marginEnd=dp(4)})
        }
        retainStrip(formatScroll,formatChoices,"composition-formats", "composition-format:${p.effectiveMediumFormat?.name ?: fixedFormatKey}")
        controls.addView(formatScroll,LinearLayout.LayoutParams(0,-2,1f))
        target.addView(controls,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(8);bottomMargin=dp(4)})
    }
    private fun compositionAction(label:String,primary:Boolean=false,compactPortrait:Boolean=false,action:Button.()->Unit)=button(label,primary=primary,action=action).apply{
        if(landscapeEditor){
            // The visual pill is smaller; the actual focus/touch bounds remain at least 48dp.
            textSize=12f
            background=android.graphics.drawable.InsetDrawable(shape(if(primary)accent else raised),dp(2),dp(7),dp(2),dp(7))
            // InsetDrawable installs its own padding, so set the text padding afterwards.
            setPadding(dp(10),dp(7),dp(10),dp(7))
        }else{
            maxLines=1
            if(compactPortrait){
                // Reduce only the visible pill height; retain text, width, padding and 48dp touch bounds.
                val insets=intArrayOf(paddingLeft,paddingTop,paddingRight,paddingBottom)
                background=android.graphics.drawable.InsetDrawable(shape(if(primary)accent else raised),0,dp(4),0,dp(4))
                setPadding(insets[0],insets[1],insets[2],insets[3])
            }
        }
    }
    private fun sectionTitle(label:String,icon:Int):TextView{
        if(!landscapeEditor)return text(label,14f)
        return dev.filmroom.ui.GlyphAlignedSectionTitleView(this).apply{
            text=label;textSize=14f;setTextColor(ink);gravity=Gravity.CENTER_VERTICAL;includeFontPadding=true
            val drawable=getDrawable(icon)!!.mutate();drawable.setTint(ink)
            setHeadingIcon(drawable,(textSize*1.15f).roundToInt(),dp(6))
        }
    }

    private val inlineScrollableTools get() = selected == "independentBorder" ||
        (selected == "filmStock" && (model.filmGuide.step != null || restoringFilmPicker) &&
            resources.configuration.fontScale > 1.35f)

    private fun mountTools(){
        if(landscapeEditor)return
        if(expandedTools?.isShowing==true){
            // The preceding tool's large-text dialog must not capture this inline panel.
            if(inlineScrollableTools){expandedTools?.dismiss();return}
            if(expandedToolId!=selected)(tools.parent as? ScrollView)?.scrollTo(0,0)
            expandedToolId=selected
            return
        }
        (tools.parent as? ViewGroup)?.removeView(tools);toolHost.removeAllViews()
        val largeText=resources.configuration.fontScale>1.35f && !inlineScrollableTools && !model.state.value.compositionEditing
        if(largeText){
            val label=if(model.state.value.compositionEditing)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f02806d5dc08) else (controls()+extraControls()).firstOrNull{it.id==selected}?.label ?: dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_9634fb0832be)
            toolHost.addView(button(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_06ea736a7066, label),R.drawable.ic_adjust){
                haptic()
                // Keep a stable viewport when a large-text tool is replaced by a shorter one.
                val scroll=object:ScrollView(this@MainActivity){
                    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
                        val target=(dp(resources.configuration.screenHeightDp)*.62f).roundToInt()
                        val height=if(MeasureSpec.getMode(heightMeasureSpec)==MeasureSpec.UNSPECIFIED)target
                            else minOf(target,MeasureSpec.getSize(heightMeasureSpec))
                        super.onMeasure(widthMeasureSpec,MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY))
                    }
                }.apply{setPadding(dp(12),dp(8),dp(12),dp(8));addView(tools)}
                expandedToolId=selected
                expandedTools=AlertDialog.Builder(this@MainActivity).setView(scroll).setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c0b3fbff51cc),null).create().apply{
                    setOnDismissListener{scroll.removeView(tools);expandedTools=null;mountTools()};showReadable()
                }
            },FrameLayout.LayoutParams(-1,-2))
        } else if (inlineScrollableTools) {
            toolHost.addView(ScrollView(this).apply {
                tag = if (selected == "filmStock") "film-tools-scroll" else "border-tools-scroll"
                addView(tools, FrameLayout.LayoutParams(-1, -2))
            }, FrameLayout.LayoutParams(-1, -2))
        } else toolHost.addView(tools,FrameLayout.LayoutParams(-1,-2))
    }
    private fun rememberStrip(binding:StripBinding){
        if(!binding.ready||binding.view.width<=0)return
        val x=binding.view.scrollX
        val anchor=(0 until binding.row.childCount).map{binding.row.getChildAt(it)}.firstOrNull{it.right>x}
        stripPositions[binding.key]=StripPosition(x,binding.view.width,anchor?.tag as? String,x-(anchor?.left ?: 0),binding.selection)
    }
    private fun retainStrip(view:HorizontalScrollView,items:LinearLayout,key:String,selectedId:String,returnScroll:Int?=null){
        val saved=stripPositions[key]
        // During asynchronous session recovery the default stock is not the restored choice yet.
        val selection=if(key=="films"&&model.state.value.photo==null)saved?.selection ?: selectedId else selectedId
        view.tag="strip:$key"
        val binding=StripBinding(view,items,key,selection);visibleStrips.add(binding)
        // Restore after child layout, before first drawing; never run an unconditional centering post.
        view.addOnLayoutChangeListener(object:View.OnLayoutChangeListener{
            override fun onLayoutChange(v:View,l:Int,t:Int,r:Int,b:Int,ol:Int,ot:Int,or:Int,ob:Int){
                if(binding !in visibleStrips){view.removeOnLayoutChangeListener(this);return}
                if(binding.ready||view.width<=0)return
                view.removeOnLayoutChangeListener(this)
                val children=(0 until items.childCount).map{items.getChildAt(it)}
                var x=returnScroll ?: if(saved==null)0 else if(saved.width==view.width)saved.x else
                    children.firstOrNull{it.tag==saved.anchor}?.let{it.left+saved.offset} ?: saved.x
                if(returnScroll==null&&(saved==null||saved.width!=view.width||saved.selection!=selection)){
                    children.firstOrNull{it.tag==selection}?.let{chosen->
                        if(chosen.left<x)x=chosen.left
                        else if(chosen.right>x+view.width)x=chosen.right-view.width
                    }
                }
                view.scrollTo(x.coerceAtLeast(0),0);binding.ready=true;rememberStrip(binding)
                view.setOnScrollChangeListener{_,_,_,_,_->rememberStrip(binding)}
            }
        })
        view.requestLayout()
    }
    private fun filteredFilms()=films.filter{
        dev.filmroom.ui.FilmCatalogFilter.matches(it.id,it.kind,filmFilterCategory,filmFilterBrand)
    }

    private fun filmFilterStrip(changed:()->Unit):HorizontalScrollView {
        val language=dev.filmroom.i18n.L10n.language(this)
        fun label(key:String)=dev.filmroom.ui.FilmCatalogFilter.label(key,language)
        val restoreTagsX=filmFilterScrollX
        val tags=row()
        val tagScroll=HorizontalScrollView(this).apply{
            tag="film-filter-scroll";isHorizontalScrollBarEnabled=false;isVerticalScrollBarEnabled=false
            addView(tags)
            setOnScrollChangeListener{_,x,_,_,_->filmFilterScrollX=x}
            post{scrollTo(restoreTagsX,0)}
        }
        fun refreshChips(){
            for(i in 0 until tags.childCount){
                val chip=tags.getChildAt(i) as? Button ?: continue
                val key=(chip.tag as? String)?.removePrefix("film-filter:") ?: continue
                val selected=if(key=="brand")filmFilterBrand!=null else key==filmFilterCategory.name && (key!="ALL"||filmFilterBrand==null)
                if(chip.isSelected!=selected){
                    chip.isSelected=selected
                    chip.setTextColor(if(selected)FilmroomPalette.onAccent else ink)
                    chip.background=shape(if(selected)accent else raised)
                }
                if(key=="brand")chip.text=label(filmFilterBrand ?: "brand")+" ▾"
            }
            changed()
        }
        tagScroll.setTag(R.id.ed_filter_action,Runnable {
            if(filmFilterBrand!=null){tagScroll.haptic();filmFilterBrand=null;refreshChips()}
        })
        fun addTag(key:String,title:String,chosen:Boolean,action:Button.()->Unit):Button {
            val chip=button(title,action=action).apply{
                tag="film-filter:$key";isSelected=chosen;textSize=12f
                minHeight=dp(40);minimumHeight=dp(40);setPadding(dp(12),0,dp(12),0)
                maxLines=1;setTextColor(if(chosen)FilmroomPalette.onAccent else ink)
                background=shape(if(chosen)accent else raised)
            }
            tags.addView(chip,LinearLayout.LayoutParams(-2,dp(40)).apply{marginEnd=dp(6)})
            return chip
        }
        val categories=dev.filmroom.ui.FilmCatalogFilter.Category.values()
        for(category in categories.filter{it!=dev.filmroom.ui.FilmCatalogFilter.Category.MOVIE}) {
            addTag(category.name,label(category.name),filmFilterCategory==category && (category!=dev.filmroom.ui.FilmCatalogFilter.Category.ALL || filmFilterBrand==null)){
                if(!isSelected)haptic()
                filmFilterCategory=category
                if(category==dev.filmroom.ui.FilmCatalogFilter.Category.ALL)filmFilterBrand=null
                refreshChips()
            }
        }
        lateinit var brandButton:Button
        brandButton=addTag("brand",label(filmFilterBrand ?: "brand")+" ▾",filmFilterBrand!=null){
            haptic()
            android.widget.PopupMenu(this@MainActivity,brandButton).apply{
                val available=dev.filmroom.ui.FilmCatalogFilter.brands.filter{brand->films.any{dev.filmroom.ui.FilmCatalogFilter.brand(it.id)==brand}}
                menu.add(0,0,0,label("allBrands")).apply{isCheckable=true;isChecked=filmFilterBrand==null}
                available.forEachIndexed{index,brand->menu.add(0,index+1,index+1,label(brand)).apply{isCheckable=true;isChecked=filmFilterBrand==brand}}
                menu.setGroupCheckable(0,true,true)
                setOnMenuItemClickListener{item->
                    val brand=available.getOrNull(item.itemId-1)
                    if(brand!=filmFilterBrand)brandButton.haptic()
                    filmFilterBrand=brand;refreshChips();true
                }
                show()
            }
        }
        addTag("MOVIE",label("MOVIE"),filmFilterCategory==dev.filmroom.ui.FilmCatalogFilter.Category.MOVIE){
            if(!isSelected)haptic()
            filmFilterCategory=dev.filmroom.ui.FilmCatalogFilter.Category.MOVIE;refreshChips()
        }
        return tagScroll
    }

    private fun selectFilmStock(film:Stock,source:View?=null){
        if(!model.state.value.editable)return
        finishCompositionForParameterEdit()
        val current=model.state.value.parameters
        if(current.filmStock==film.id)return
        source?.haptic()
        val old=films.firstOrNull{it.id==current.filmStock}
        model.parameters(current.selectFilm(film.id,film.paper,film.route,old?.paper))
    }

    private fun canOpenFilmPicker()=::editorHost.isInitialized && model.state.value.editable &&
        !model.state.value.compositionEditing && !model.state.value.exporting

    private fun filmPickerPhoto(state: EditorUiState): dev.filmroom.ui.FilmPickerPhoto? {
        val photo = state.photo ?: return null
        val original = state.original?.takeUnless { it.isRecycled } ?: return null
        val params = state.parameters
        val stocks = films
        val previousDefault = stocks.firstOrNull { it.id == params.filmStock }?.paper
        return dev.filmroom.ui.FilmPickerPhoto(
            original, photo.originalWidth, photo.originalHeight, params, model.filmPickerFrame(state),
            dev.filmroom.engine.FilmPickerEngine(applicationContext, photo, original),
            currentFrameCropped = state.pickerFrameCropped, cache = filmPickerCache, sourceIdentity = photo
        ) { id ->
            val stock = stocks.first { it.id == id }
            params.selectFilm(id, stock.paper, stock.route, previousDefault)
        }
    }

    private fun buildFilmPicker(anchor:dev.filmroom.ui.FilmPickerDragLayout?):dev.filmroom.ui.FilmPickerOverlay? {
        if(!canOpenFilmPicker())return null
        filmPicker?.let{return it}
        val selector=anchor ?: root.findViewWithTag<dev.filmroom.ui.FilmPickerDragLayout>("film-selector")
        val source=selector?.compactSource ?: return null
        homeMotion?.showCover()
        val preview = filmPickerPhoto(model.state.value)
        lateinit var picker:dev.filmroom.ui.FilmPickerOverlay
        picker=dev.filmroom.ui.FilmPickerOverlay(this,root,source,
            previewSource=preview,
            onExpansionChanged={ expanded -> if (filmPicker === picker) pickerCoverageChanged(expanded) },
            choices={filteredFilms().map{dev.filmroom.ui.FilmPickerChoice(it.id,it.name)}},
            current={model.state.value.parameters.filmStock},
            editable={model.state.value.editable},
            choose={id->films.firstOrNull{it.id==id}?.let{selectFilmStock(it)}},
            dismissed={
                if(filmPicker===picker){
                    filmPicker=null
                    pickerCoverageChanged(false)
                    if (model.filmGuide.step == FilmGuide.Step.DETAILS) filmGuide.skip()
                    if(!isDestroyed && !isFinishing){
                        val returnToLargeTextTools = !landscapeEditor && !inlineScrollableTools &&
                            toolHost.findViewWithTag<View>("film-tools-scroll") != null
                        if(picker.needsToolsRefresh || builtParameters!=model.state.value.parameters || returnToLargeTextTools){
                            // The rebuilt controls must use the closing animation's destination on their first layout.
                            filmPickerReturnScroll=picker.pickedCompactScroll
                            try{buildTools()}finally{filmPickerReturnScroll=null}
                        }
                        root.findViewWithTag<View>("film-stock-expand")?.let{
                            if(!it.isInTouchMode)it.requestFocus()
                            it.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                        }
                    }
                }
            }
        )
        if (model.filmGuide.step != null) {
            picker.onExpanded = {
                if (filmPicker === picker) filmGuide.expanded(picker)
            }
        }
        filmPicker=picker
        editorHost.addView(picker,FrameLayout.LayoutParams(-1,-1))
        return picker
    }

    private fun openFilmPicker(anchor:dev.filmroom.ui.FilmPickerDragLayout?){buildFilmPicker(anchor)?.expand()}

    private fun clearFilmStory() {
        prepareGuidedStory(null)
        storyRequest?.cancel()
        filmStory?.dismiss(animated = false)
    }

    private fun FilmStockCard.enableStory(deck: StoryDeck) {
        setOnLongClickListener { showFilmStory(this, deck) }
        androidx.core.view.ViewCompat.replaceAccessibilityAction(
            this, androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
            getString(if (deck == StoryDeck.PRINT) R.string.print_story_read else R.string.film_story_read)
        ) { v, _ -> v.performLongClick() }
    }

    private fun prepareGuidedStory(card: FilmStockCard?) {
        preparingStory?.cancel()
        preparingStory = null
        preparedStory = null
        if (card == null) return
        val picker = filmPicker ?: return
        preparingStory = lifecycleScope.launch {
            val catalog = filmStories.await()
            if (card.stockId !in catalog || filmStory != null || picker !== filmPicker ||
                !card.isAttachedToWindow || !card.isShown || !picker.isExpanded ||
                editorHost.width <= 0 || editorHost.height <= 0) return@launch
            val id = card.stockId
            launch(Dispatchers.IO) { dev.filmroom.ui.FilmStockArtwork.detailDrawable(assets, id) }
            preparedStory = storyOverlay(card, picker, catalog, false).apply {
                prepare(editorHost.width, editorHost.height)
            }
        }
    }

    private fun storyOverlay(card: FilmStockCard, picker: dev.filmroom.ui.FilmPickerOverlay?,
                             catalog: Map<String, FilmStory>, print: Boolean) =
        FilmStoryOverlay(card, picker ?: root, root, catalog, select = { pick ->
            if (card.readOnlyStory || picker !== filmPicker || !canOpenFilmPicker()) false
            else {
                if (picker == null) pick.performClick()
                else picker.pick(pick.stockId, pick, animated = false)
                val params = model.state.value.parameters
                (if (print) params.paperStock else params.filmStock) == pick.stockId
            }
        }) {
            filmStory = null
            picker?.setStoryVisible(false)
            if (!print && !isChangingConfigurations) filmGuide.dismiss()
        }

    private fun showFilmStory(card: FilmStockCard, deck: StoryDeck): Boolean {
        val print = deck == StoryDeck.PRINT
        val picker = filmPicker
        fun allowed() = filmStory == null && canOpenFilmPicker() && card.isEnabled && card.isAttachedToWindow &&
            card.width > 0 && card.height > 0 && card.isShown && picker === filmPicker &&
            (picker == null || !print && picker.isExpanded && picker.expansionProgress == 1f)
        if (!allowed()) return false
        val guided = !print && picker != null && model.filmGuide.step == dev.filmroom.model.FilmGuide.Step.DETAILS
        val prepared = preparedStory?.takeIf { guided && it.preparedFor(card, picker) }
        prepareGuidedStory(null)
        storyRequest?.cancel()
        storyRequest = lifecycleScope.launch {
            val catalog = (if (print) printStories else filmStories).await()
            if (!allowed() || (guided && model.filmGuide.step != dev.filmroom.model.FilmGuide.Step.DETAILS)) return@launch
            if (card.stockId !in catalog) {
                val message = if (print) R.string.print_story_missing else R.string.film_story_missing
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                return@launch
            }
            // Finish the held touch in its original ScrollView. A continuing finger must not
            // drag the picker or select a film underneath the new modal layer.
            val now = SystemClock.uptimeMillis()
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try { editorHost.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
            homeMotion?.showCover()
            val overlay = prepared ?: storyOverlay(card, picker, catalog, print)
            if (!print && picker != null && model.filmGuide.step != null) {
                filmGuide.storyOpening(overlay, card)
                overlay.onOpened = { if (filmStory === overlay) filmGuide.storyReady(overlay, card.stockId) }
                overlay.onPageChanged = filmGuide::pageChanged
            }
            filmStory = overlay
            picker?.setStoryVisible(true)
            editorHost.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        }
        return true
    }

    private fun stockChoices(p:EditorState,s:EditorUiState,target:LinearLayout=tools){
            if (s.editable) filmStories.start()
            // Keep the existing tool tabs intact; only compact the stock cards to make room for filters.
            val selector=dev.filmroom.ui.FilmPickerDragLayout(this).apply{
                orientation=LinearLayout.VERTICAL;tag="film-selector"
                allowed={canOpenFilmPicker()}
                progress={distance->if(distance>0f || filmPicker!=null)buildFilmPicker(this)?.preview(distance)}
                finish={open->filmPicker?.completeDrag(open)}
            }
            target.addView(selector,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(8)})
            fun drawSelector(){
                forgetSectionStrips(selector);selector.removeAllViews()
                val filterRow=row()
                val filter=filmFilterStrip{
                    val picker=filmPicker
                    if(picker?.isExpanded==true)picker.refreshChoices() else if(picker==null)drawSelector()
                }
                filterRow.addView(filter,LinearLayout.LayoutParams(0,dp(48),1f))
                val toggle=ImageButton(this).apply{
                    tag="film-stock-expand"
                    contentDescription=getString(R.string.film_picker_expand)
                    setImageResource(R.drawable.ic_film_picker_expand)
                    imageTintList=ColorStateList.valueOf(ink)
                    background=shape(raised);scaleType=ImageView.ScaleType.CENTER
                    setOnClickListener{
                        val picker=filmPicker
                        if(picker!=null){haptic();picker.dismiss()}
                        else if(canOpenFilmPicker()){haptic();openFilmPicker(selector)}
                    }
                    isEnabled=s.editable
                }
                filterRow.addView(toggle,LinearLayout.LayoutParams(dp(48),dp(48)).apply{marginStart=dp(3)})
                selector.addView(filterRow,LinearLayout.LayoutParams(-1,dp(48)))
                fun label(key:String)=dev.filmroom.ui.FilmCatalogFilter.label(key,dev.filmroom.i18n.L10n.language(this))
                val shown=filteredFilms()
                val cardWidth=dp(112)
                val labelLines=films.maxOf { dev.filmroom.ui.FilmStockArtwork.cardLabel(it.id,it.name).lines().size }
                val carousel=dev.filmroom.ui.FilmStockScrollView(this,cardWidth,56).apply{tag="film-picker-compact-cards";sharePickerCardSize=true;isHorizontalScrollBarEnabled=false;isVerticalScrollBarEnabled=false}
                val cards=row().apply{gravity=Gravity.TOP;isBaselineAligned=false};carousel.addView(cards)
                val referenceCards=LinkedHashMap<String,TextView>()
                for(film in films){
                    val chosen=p.filmStock==film.id
                    val stock=FilmStockCard(this,film.id).apply{
                        text=dev.filmroom.ui.FilmStockArtwork.cardLabel(film.id,film.name)
                        isAllCaps=false;ellipsize=null;minWidth=dp(48);minHeight=dp(48)
                        setOnClickListener{
                            val picker=filmPicker
                            if(picker==null)selectFilmStock(film,this) else picker.pick(film.id,this)
                        }
                        candidate={ active->
                            val current=model.state.value.parameters
                            model.pickerCandidate(if(active && current.filmStock!=film.id)
                                current.selectFilm(film.id,film.paper,film.route,films.firstOrNull{it.id==current.filmStock}?.paper)
                            else null)
                        }
                        enableStory(StoryDeck.FILM)
                        tag=film.id;isSelected=chosen;textSize=12f;minLines=labelLines;minimumWidth=dp(48);minimumHeight=dp(48)
                        gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        setPadding(dp(8),dp(4),dp(8),dp(4))
                        val art=dev.filmroom.ui.FilmStockArtwork.drawable(this@MainActivity,film.id)
                        val edge=dp(56);art.setBounds(0,0,edge,edge)
                        setCompoundDrawables(null,art,null,null);compoundDrawablePadding=dp(2)
                        setTextColor(if(chosen)accent else ink)
                        maxLines=Int.MAX_VALUE;setHorizontallyScrolling(false)
                        background=dev.filmroom.ui.filmPickerCardBackground(this@MainActivity)
                    }
                    stock.contentDescription="${film.name}，${if(film.kind=="none")"" else if(film.id in dev.filmroom.model.FilmProfileCapabilities.monochromeFilms)label("BW") else if(film.kind=="reversal")dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ed42cfc64f18)else dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d60c820b2be8)}"+if(chosen)dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_657a8c2de63c)else ""
                    enabled(stock,s.editable)
                    stock.layoutParams=LinearLayout.LayoutParams(cardWidth,-2).apply{marginEnd=dp(4)}
                    referenceCards[film.id]=stock
                    if(film in shown)cards.addView(stock)
                }
                carousel.heightReferenceCards=referenceCards.values.toList()
                val empty=dev.filmroom.ui.FilmCatalogFilter.emptyView(filter,false)
                if(shown.isEmpty())cards.addView(empty)
                retainStrip(carousel,cards,if(filmFilterCategory==dev.filmroom.ui.FilmCatalogFilter.Category.ALL && filmFilterBrand==null)"films" else "films:${filmFilterCategory.name}:${filmFilterBrand ?: "all"}",p.filmStock,filmPickerReturnScroll)
                selector.addView(carousel,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(4)})
                selector.compactSource=dev.filmroom.ui.FilmPickerCompactSource(selector,filterRow,filter,toggle,carousel,cards,referenceCards,empty)
            }
            drawSelector()
    }
    private fun paperChoices(p:EditorState,s:EditorUiState,target:LinearLayout){
        if (s.editable) printStories.start()
        val textPaint=android.text.TextPaint().apply{textSize=12f*resources.displayMetrics.scaledDensity}
        val longestLine=catalog.filter{it.kind=="paper"||it.kind=="cine_print"}
            .flatMap{dev.filmroom.ui.PrintMediumLabels.cardLabel(it.id,it.name,it.kind).lines()}
            .maxOfOrNull{textPaint.measureText(it)} ?: 0f
        val cardWidth=maxOf(dp(136),kotlin.math.ceil(longestLine+dp(20)).toInt())
        val carousel=dev.filmroom.ui.FilmStockScrollView(this,cardWidth).apply{
            isHorizontalScrollBarEnabled=false;isVerticalScrollBarEnabled=false
            contentDescription=getString(R.string.text_3691a3aa4ece)
        }
        val cards=row().apply{gravity=Gravity.TOP;isBaselineAligned=false};carousel.addView(cards)
        val choices=listOf("none" to getString(R.string.paper_none))+papers
        val labelLines=choices.maxOf{(id,name)->
            catalog.firstOrNull{it.id==id}?.let{dev.filmroom.ui.PrintMediumLabels.cardLabel(id,name,it.kind).lines().size} ?: 1
        }
        for((id,name) in choices){
            val chosen=p.paperStock==id
            val medium=catalog.firstOrNull{it.id==id}
            val label=if(medium==null)name else dev.filmroom.ui.PrintMediumLabels.label(id,name,medium.kind)
            val cardLabel=if(medium==null)name else dev.filmroom.ui.PrintMediumLabels.cardLabel(id,name,medium.kind)
            val stock=FilmStockCard(this,id).apply{
                text=cardLabel;isAllCaps=false;ellipsize=null;minWidth=dp(48);minHeight=dp(48)
                enableStory(StoryDeck.PRINT)
                setOnClickListener {
                    val current=model.state.value
                    if(current.editable && (current.parameters.outputRoute=="print" || !current.parameters.hasFilm || !current.parameters.hasPaper) && current.parameters.paperStock!=id){
                        haptic()
                        finishCompositionForParameterEdit()
                        model.parameters(model.state.value.parameters.selectPaper(id))
                    }
                }
                tag=id;isSelected=chosen;textSize=12f;minimumWidth=dp(48);minimumHeight=dp(48)
                gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL;minLines=labelLines
                setPadding(dp(8),dp(6),dp(8),dp(8))
                breakStrategy=android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
                hyphenationFrequency=android.text.Layout.HYPHENATION_FREQUENCY_NONE
                val art=dev.filmroom.ui.PrintMediumArtwork.drawable(this@MainActivity,id)
                val edge=dp(72);art.setBounds(0,0,edge,edge)
                setCompoundDrawables(null,art,null,null);compoundDrawablePadding=dp(2)
                setTextColor(if(chosen)accent else ink)
                maxLines=Int.MAX_VALUE;setHorizontallyScrolling(false)
                contentDescription=label+if(chosen)getString(R.string.text_657a8c2de63c)else ""
                background=shape(if(chosen)raised else Color.TRANSPARENT,if(chosen)accent else null)
                readOnlyStory=p.outputRoute!="print" && p.hasFilm && p.hasPaper
                enabled(this,s.editable)
                if(readOnlyStory){
                    alpha=.46f
                    setOnClickListener(null)
                    isClickable=false
                    contentDescription="$label · "+getString(R.string.ed_read_only)
                }
            }
            cards.addView(stock,LinearLayout.LayoutParams(cardWidth,-2).apply{marginEnd=dp(4)})
        }
        retainStrip(carousel,cards,"papers",p.paperStock)
        target.addView(carousel,LinearLayout.LayoutParams(-1,-2))
    }
    private val imprintPreviewSession=dev.filmroom.imprint.ImprintPreviewSession()
    private var imprintDraftPreview:dev.filmroom.imprint.ImprintSettings?=null
    private var imprintSample: PhotoView? = null
    // The date sheet needs a fitted, edited frame even while the main viewer
    // is zoomed or showing the original. Share the already rendered bitmaps.
    private fun PhotoView.bindSampleFrame(s: EditorUiState) {
        disableDetail()
        bitmap = s.rendered ?: s.original
        preImagingCompositionPreview = s.renderedParameters?.preImagingBorder == true
        val border = s.presentation
        if (border != null) {
            bindComposition(border, s.compositionSource, border.composition, false, s.interactiveBorder) { _, _ -> }
        } else {
            bindCrop(s.cropPresentation, s.compositionSource, s.cropPresentation?.settings ?: s.parameters.crop, false) { _, _ -> }
        }
    }
    private fun bindImprintPreview(s:EditorUiState, updateFrame: Boolean = true){
        val draft=imprintDraftPreview?.takeIf{imprintDialogSource==s.photo?.cacheKey}
        val border=s.presentation
        val crop=s.cropPresentation
        val plan=if(draft!=null && s.photo!=null && (border!=null || crop!=null)) {
            dev.filmroom.imprint.ImprintPlan.create(draft,s.photo.photoMetadata,
                border?.outputWidth ?: crop!!.outputWidth,border?.outputHeight ?: crop!!.outputHeight,border,s.parameters.isMonochromeFilm)
        }else s.imprintPlan
        photo.bindImprint(if (s.compare) null else plan, draftPreview = draft != null && !s.compare)
        imprintSample?.takeIf { imprintDialogSource == s.photo?.cacheKey }?.let { sample ->
            if (updateFrame) sample.bindSampleFrame(s)
            sample.bindImprint(plan, draftPreview = draft != null)
        }
    }
    private var imprintDialog:AlertDialog?=null
    private var imprintDialogSource:String?=null
    private var pendingImprintDraft:Bundle?=null
    private var pendingImprintSource:String?=null
    private fun openImprintDialog(draft:Bundle){
        if(imprintDialog?.isShowing==true)return
        val current=model.state.value;val source=current.photo ?: return
        if(!current.editable)return
        finishCompositionForParameterEdit()
        imprintDialogSource=source.cacheKey
        imprintSample = if (draft.getBoolean("imprint-date-only")) PhotoView(this).apply {
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnTouchListener { _, _ -> true }
            bindSampleFrame(current)
            doOnAttach {
                doOnDetach {
                    if (imprintSample === this) imprintSample = null
                    close()
                }
            }
        } else null
        val publishPreview=imprintPreviewSession.begin {settings->
            imprintDraftPreview=if(model.state.value.photo===source)settings else null
            bindImprintPreview(model.state.value, updateFrame = false)
        }
        imprintDialog=dev.filmroom.imprint.ImprintDialog.show(this,current.parameters,source.photoMetadata,draft,onPreview=publishPreview,previewSource=imprintSample){settings->
            val latest=model.state.value
            if (latest.editable && latest.photo === source) {
                val next = if (draft.getBoolean("imprint-date-only"))
                    settings.copy(exposure = latest.parameters.imprint.exposure) else settings
                if (latest.parameters.imprint != next) model.parameters(latest.parameters.copy(imprint = next))
            }
        }
    }
    private fun formatted(control:Control,value:Float):String=when(control.id){
        "brightness","filmExposure"->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ffd510bae3ad,value)
        "grain","halation","diffusionStrength","scanSharpenAmount"->"${(value*100).roundToInt()}%"
        "grainSize","halationSize","diffusionSize"->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5b1b0d1d80a6,value)
        "preflash"->dev.filmroom.i18n.L10n.format("%.1f%%",value*100)
        "scanSharpenRadius"->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b6a198a1e6c7,value)
        "printYellow","printMagenta"->dev.filmroom.i18n.L10n.format("%+.1f",value)
        "filmFormatMm"->dev.filmroom.i18n.L10n.format("%.1f mm",value)
        "lensBlurUm","dirDiffusionUm","grainClumpSizeUm"->dev.filmroom.i18n.L10n.format("%.2f μm",value)
        "grainClumpStrengthNm"->dev.filmroom.i18n.L10n.format("%.0f nm",value)
        "halationBounces","grainLayers"->value.roundToInt().toString()
        "printExposureEv","highlightBoostEv","highlightProtectEv"->dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_ffd510bae3ad,value)
        "scanGlarePercent"->dev.filmroom.i18n.L10n.format("%.2f%%",value)
        else->if(control.exactValue)dev.filmroom.i18n.L10n.format("%.2f",value)else dev.filmroom.i18n.L10n.format("%+.0f",(value-control.neutral)/(control.max-control.min)*100)
    }
    private fun controlHeading(control:Control,value:String?,target:LinearLayout=tools):TextView{
        val heading=dev.filmroom.ui.ResponsiveSectionHeading(this)
        heading.addView(sectionTitle(control.label,control.icon),LinearLayout.LayoutParams(0,-2,1f))
        val values=row()
        val params=model.state.value.parameters
        val type=when(control.id){
            "grainSize" -> if(params.grain<=0)"grain" else null
            "halationSize" -> if(params.halation<=0)"halation" else null
            "diffusionSize","diffusionStrength" -> if(params.diffusionFilter=="off")"diffusionFilter" else null
            "printDiffusionSize","printDiffusionStrength" -> if(params.printDiffusionFilter=="off" && params.outputRoute=="print")"printDiffusionFilter" else null
            else->null
        }
        if(type==null)heading.addView(values,LinearLayout.LayoutParams(-2,-2))
        else {
            val dependencyLabel=when(type) {
                "grain" -> getString(R.string.ed_zero,getString(R.string.text_5acbd63667a0))
                "halation" -> getString(R.string.ed_zero,getString(R.string.text_e8b4d7c5c3d2))
                else -> getString(R.string.ed_type)
            }
            val jump=button(dependencyLabel) {
                haptic()
                if(landscapeEditor)landscapeSections[type]?.view?.let{landscapeScroll?.smoothScrollTo(0,it.top)}
                else{selected=type;buildTools()}
            }.apply {
                tag=if(type=="grain" || type=="halation")"select-$type" else "select-diffusion-type"
                textSize=13f
                setTextColor(ink)
                stateListAnimator=null
                elevation=0f
                backgroundTintList=null
                // Inset only the surface so the whole 48dp button remains touchable.
                val fill=shape(raised,FilmroomPalette.track).apply { cornerRadius=dp(9).toFloat() }
                val ripple=android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x22FFFFFF),fill,null)
                background=android.graphics.drawable.InsetDrawable(ripple,0,dp(7),0,dp(7))
                setPadding(dp(12),dp(11),dp(12),dp(11))
            }
            // Keep the reading and its help action together when a long translation wraps.
            values.setPaddingRelative(dp(16),0,0,0)
            heading.addView(dev.filmroom.ui.ResponsiveSectionHeading(this,stretchLeading=false).apply {
                setPaddingRelative(dp(8),0,0,0)
                addView(jump)
                addView(values)
            },LinearLayout.LayoutParams(-2,-2))
        }
        val label=text(value ?: "",14f,accent)
        values.addView(label,LinearLayout.LayoutParams(-2,-2))
        values.addView(iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_4e3db4596715, control.label),R.drawable.ic_info){
            val content=if(control.id=="autoExposure") dev.filmroom.ui.MeteringHelp(this@MainActivity,
                model.state.value.rendered ?: model.state.value.original,params.metering) else text(control.help,15f)
            AlertDialog.Builder(this@MainActivity).create().presentSheet(control.label,content,.7f)
        })
        target.addView(heading,LinearLayout.LayoutParams(-1,-2));return label
    }
    private fun singleSlider(control:Control,p:EditorState,editable:Boolean,target:LinearLayout=tools){
        val active=control.active(p)&&!(group=="print"&&p.outputRoute!="print")
        val valueLabel=controlHeading(control,formatted(control,control.read(p)),target)
        val sliderRow=row()
        val reset=iconButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f94fbbaa8f93, control.label),R.drawable.ic_reset){
            finishCompositionForParameterEdit()
            val current=model.state.value.parameters
            val next=control.write(current,control.neutral)
            if(next!=current)haptic(Haptic.DETENT)
            model.parameters(next)
        }
        enabled(reset,editable&&active);sliderRow.addView(reset,LinearLayout.LayoutParams(dp(48),dp(48)))
        val seek=RulerSeekBar(this).apply{max=200;progress=((control.read(p)-control.min)/(control.max-control.min)*200).roundToInt();minimumHeight=dp(48);contentDescription="${control.label}，${formatted(control,control.read(p))}"}
        enabled(seek,editable&&active);sliderRow.addView(seek,LinearLayout.LayoutParams(0,dp(48),1f));target.addView(sliderRow,LinearLayout.LayoutParams(-1,-2))
        val neutralProgress=((control.neutral-control.min)/(control.max-control.min)*seek.max).roundToInt()
        val detents=HapticDetents(0,seek.max,seek.max/RulerSeekBar.DIVISIONS,neutralProgress)
        var previousProgress=seek.progress
        val tracking=object:SeekBar.OnSeekBarChangeListener,View.OnAttachStateChangeListener{
            private var gesture:EditorViewModel.ParameterDrag?=null
            private var gesturePhoto:dev.filmroom.io.PhotoSource?=null
            override fun onStartTrackingTouch(bar:SeekBar){
                finishCompositionForParameterEdit()
                gesturePhoto=model.state.value.photo
                gesture=model.beginParameterDrag()
                sliderDrag=gesture
                zoomFrames?.setParameterEditing(true)
            }
            override fun onProgressChanged(bar:SeekBar,n:Int,user:Boolean){
                val previous=previousProgress
                previousProgress=n
                if(!user || gesture!==sliderDrag)return
                detents.move(bar,previous,n,discrete=!dragging)
                finishCompositionForParameterEdit()
                val value=control.min+(control.max-control.min)*n/seek.max
                val current=control.write(model.state.value.parameters,value)
                val label=formatted(control,control.read(current))
                valueLabel.text=label
                bar.contentDescription=control.label+"，"+label
                val move=gesture
                if(move!=null)model.moveParameterDrag(move,current)
                else {
                    builtParameters=current
                    model.parameters(current)
                    if(landscapeEditor)buildLandscapeTools(control.id)
                }
            }
            override fun onStopTrackingTouch(bar:SeekBar){
                finishTracking(seek.handlingTouchUp,rebuild=true)
            }
            override fun onViewAttachedToWindow(view:View) {}
            override fun onViewDetachedFromWindow(view:View) {
                // Replacing a control can omit UP. End only its own drag and
                // do not rebuild the view hierarchy while it is detaching.
                finishTracking(touchUp=false,rebuild=false)
            }
            private fun finishTracking(touchUp:Boolean,rebuild:Boolean) {
                val released=gesture ?: return
                gesture=null
                val source=gesturePhoto
                gesturePhoto=null
                if(sliderDrag!==released)return
                // The active control already shows the latest value. A same-source
                // one-slider edit does not change the portrait tab hierarchy.
                // Set this before finishParameterDrag can synchronously emit state.
                val state=model.state.value
                val before=builtParameters
                val next=state.parameters
                val keep=rebuild && !isDestroyed && !isFinishing && seek.isAttachedToWindow &&
                    source===state.photo && state.editable && state.editable==tools.tag &&
                    !state.compositionEditing && !builtCompositionEditing &&
                    (landscapeEditor || selected==control.id) && before!=null &&
                    control.active(before)==control.active(next) && control.write(before,control.read(next))==next
                if(keep)builtParameters=next
                sliderDrag=null
                if(!isDestroyed && !isFinishing)model.finishParameterDrag(released,touchUp)
                zoomFrames?.setParameterEditing(false)
                if(keep) {
                    // Round discrete controls back to their canonical tick without
                    // sending another user event or quantizing an untouched recipe.
                    val actual=control.read(next)
                    seek.progress=((actual-control.min)/(control.max-control.min)*seek.max).roundToInt()
                    val label=formatted(control,actual)
                    valueLabel.text=label
                    seek.contentDescription=control.label+"，"+label
                    if(landscapeEditor)buildLandscapeTools(control.id)
                } else if(rebuild && !isDestroyed && !isFinishing)buildTools()
            }
        }
        seek.addOnAttachStateChangeListener(tracking)
        seek.setOnSeekBarChangeListener(tracking)
    }
    private fun confirmPresetReset(){
        val state=model.state.value
        val source=state.photo ?: return
        if(!state.editable || state.compositionEditing || presetDialog?.isShowing==true)return
        val dialog=AlertDialog.Builder(this).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f2961369ae98))
            .setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_c265e02073e5))
            .setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0f3be8738),null)
            .setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_e0534b8a4e46)){popup,_->
                if(!isFinishing&&!isDestroyed&&lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                    model.restorePreset(source.cacheKey,state.parameters)){
                    (popup as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).haptic(Haptic.CONFIRM)
                }
            }.create()
        resetPresetButton.haptic()
        presetDialog=dialog
        dialog.setOnDismissListener{if(presetDialog===dialog)presetDialog=null}
        dialog.showReadable()
    }
    private var settingsOpening=false
    private fun diagnosticsDialog(){
        if(settingsOpening)return
        settingsOpening=true
        startActivity(Intent(this,SettingsActivity::class.java))
    }
    private fun photoInfo(){
        val p=model.state.value.photo ?: return
        val detail=photo.detailStatus
        val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        val lead = row()
        lead.addView(ImageView(this).apply {
            scaleType=ImageView.ScaleType.CENTER_CROP
            setImageBitmap(model.state.value.rendered ?: model.state.value.original)
            background=shape(raised)
            clipToOutline=true
        },LinearLayout.LayoutParams(dp(56),dp(56)).apply { marginEnd=dp(12) })
        val format=p.mimeType.substringAfter('/').uppercase(java.util.Locale.ROOT)
        val bytes=android.text.format.Formatter.formatFileSize(this,p.encodedBytes)
        lead.addView(LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            addView(text(p.name,16f))
            addView(text("$format · $bytes",13f,muted))
        },LinearLayout.LayoutParams(0,-2,1f))
        content.addView(lead)
        val facts=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            background=shape(raised)
            setPadding(dp(14),dp(10),dp(14),dp(10))
        }
        fun fact(title:Int,value:String){
            facts.addView(row().apply {
                setPadding(0,dp(8),0,dp(8))
                addView(text(getString(title),13f,muted),LinearLayout.LayoutParams(0,-2,1f))
                addView(text(value,14f).apply { gravity=Gravity.END },LinearLayout.LayoutParams(0,-2,1.6f))
            })
        }
        fact(R.string.ed_original,"${p.originalWidth} × ${p.originalHeight}")
        val zoom=if(detail.width>0 && detail.height>0)"${detail.width} × ${detail.height}" else null
        fact(R.string.ed_zoom,if(detail.failure!=null || zoom==null)detail.label() else zoom)
        fact(R.string.ed_color,"sRGB · SDR")
        val batch=model.batchPhotos
        val index=batch.indexOfFirst{it.id==p.cacheKey}
        if(batch.size>1 && index>=0)fact(R.string.bp_position,"${index+1} / ${batch.size}")
        content.addView(facts,LinearLayout.LayoutParams(-1,-2).apply { setMargins(0,dp(14),0,dp(6)) })
        p.developmentWarning?.takeIf { it.isNotBlank() }?.let { warning ->
            content.addView(text(warning,13f).apply {
                tag = "photo-development-warning"
                setPadding(0,dp(6),0,dp(8))
            })
        }
        AlertDialog.Builder(this).setPositiveButton(R.string.text_de32e20193ad,null)
            .setNegativeButton(R.string.text_8824021eb6d7){_,_->photo.resetZoom()}
            .create().presentSheet(getString(R.string.text_7c3154414c11),content,.7f)
    }
    private fun filmInfo(){AlertDialog.Builder(this).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_685f5b4ebdf4)).setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_70e86d94f885, films.size, papers.size)) .setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_de32e20193ad),null).setNeutralButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_038ad816c53f)){_,_->showLicenses()}.showReadable()}
    private fun showLicenses(){
        val items=listOf(
            dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.spektralab_notices) to "licenses/spektralab/NOTICE.md",
            dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_070a076df57a) to "licenses/GPL-3.0.txt",
            dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_42cec9151c59) to "licenses/SPEKTRAFILM_LICENSE.txt",
            dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_0b3a85a2a436) to "licenses/THIRD_PARTY_RUST_NOTICES.txt",
            dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_334ca499fe26) to "licenses/CODEC_NOTICES.txt",
            dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.adobe_dng_sdk_notices) to "licenses/ADOBE_DNG_SDK_NOTICE.txt",
            dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_8150d89b6537) to "fixed135/PROVENANCE-AND-NOTICES.md",
        )
        val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(24),dp(8),dp(24),dp(8))}
        content.addView(text(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1a485ac7a998),14f,muted).apply{setPadding(0,0,0,dp(12))})
        for((title,file) in items){
            content.addView(button(title){
                val legal=runCatching{
                    val files=if(file=="licenses/spektralab/NOTICE.md")listOf(
                        "licenses/spektralab/ATTRIBUTION.txt",file,
                        "licenses/spektralab/EXPANSION-ATTRIBUTION.txt",
                        "licenses/spektralab/EXPANSION-PROFILES-NOTICE.md",
                    ) else if (file == "licenses/THIRD_PARTY_RUST_NOTICES.txt") {
                        listOf(file, "licenses/EXPORT_VERIFICATION.txt")
                    } else listOf(file)
                    files.joinToString("\n\n"){path->assets.open(path).bufferedReader().use{it.readText()}}
                }.getOrDefault(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_200ae4c1c12e))
                val label=text(legal,14f).apply{setPadding(dp(24),dp(16),dp(24),dp(16));setTextIsSelectable(true)}
                AlertDialog.Builder(this@MainActivity).setTitle(title).setView(ScrollView(this@MainActivity).apply{addView(label)}).setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3fd47edce45b),null).showReadable()
            },LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
        }
        AlertDialog.Builder(this).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_564eb6dfeaca)).setView(ScrollView(this).apply{addView(content)}).setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_3fd47edce45b),null).showReadable()
    }
    private fun choiceAdapter(labels:List<String>,singleChoice:Boolean=false)=object:ArrayAdapter<String>(this,
        if(singleChoice)android.R.layout.simple_list_item_single_choice else android.R.layout.simple_list_item_1,labels){
        override fun getView(position:Int,convertView:View?,parent:ViewGroup):View =
            (super.getView(position,convertView,parent) as TextView).apply{
                setSingleLine(false);maxLines=Int.MAX_VALUE;ellipsize=null;setHorizontallyScrolling(false)
                setPadding(dp(20),dp(12),dp(20),dp(12));minimumHeight=dp(48)
                layoutParams=AbsListView.LayoutParams(-1,-2)
            }
    }
    private fun importDialog(){
        if(!model.state.value.startupReady||model.state.value.busy!=null)return
        val dialog=AlertDialog.Builder(this).create()
        val body=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(0,dp(8),0,dp(8))
        }
        val details=text(getString(R.string.ed_location_details),13f,muted).apply {
            tag="import-location-details";visibility=View.GONE
            setPadding(dp(12),dp(8),dp(12),dp(12))
        }
        fun source(title:Int, file:Boolean) {
            val line=row().apply {
                background=shape(Color.rgb(48,48,48))
                clipToOutline=true
            }
            val label=text(getString(title),16f).apply {
                tag=if(file)"import-file" else "import-album"
                minimumHeight=dp(68)
                isFocusable=true
                setPaddingRelative(dp(16),dp(10),dp(8),dp(10))
                val symbol = getDrawable(if(file) R.drawable.ic_import_folder else R.drawable.ic_gallery)!!.mutate()
                symbol.setTint(accent)
                symbol.setBounds(0,0,dp(23),dp(23))
                setCompoundDrawables(symbol,null,null,null)
                compoundDrawablePadding=dp(14)
                background=android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x22FFFFFF),null,shape(Color.WHITE))
                if(file){
                    val note=getString(R.string.ed_location)
                    val caption=android.text.SpannableString("$text\n$note")
                    setLineSpacing(dp(2).toFloat(),1f)
                    caption.setSpan(android.text.style.RelativeSizeSpan(.84f),caption.length-note.length,caption.length,0)
                    caption.setSpan(android.text.style.ForegroundColorSpan(muted),caption.length-note.length,caption.length,0)
                    text=caption
                }
                setOnClickListener {
                    haptic();dialog.dismiss()
                    if(file)photoLocationPermission.pickFiles()
                    else picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            }
            line.addView(label,LinearLayout.LayoutParams(0,-2,1f))
            if(file)line.addView(iconButton(getString(R.string.ed_location),R.drawable.ic_info){
                details.visibility=if(details.visibility==View.VISIBLE)View.GONE else View.VISIBLE
            }.apply {
                tag="import-location-info"
                compoundDrawables[0]?.setTint(muted)
                background=android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x20FFFFFF),null,shape(Color.WHITE))
            },LinearLayout.LayoutParams(dp(48),dp(48)).apply { marginEnd=dp(4) })
            body.addView(line,LinearLayout.LayoutParams(-1,-2).apply { if(!file) bottomMargin=dp(12) })
        }
        source(R.string.text_543b8fb9aa67,false)
        source(R.string.text_85534f27f5d9,true)
        body.addView(details)
        dialog.presentSheet(getString(R.string.text_d6d466c03f8e),body,.7f)
    }
    private fun confirmReadCancel(state:EditorUiState){
        val task=state.busyUi?.key
        val action=if(task=="text_b3622bcacaaf")R.string.ed_stop_restore else R.string.ed_stop_import
        AlertDialog.Builder(this).setPositiveButton(R.string.ed_stop){_,_->
            val current=model.state.value
            if(current.busy!=null && current.busyUi?.key==task && current.messageAttempt==state.messageAttempt)model.cancel()
        }.setNegativeButton(R.string.ed_continue,null).create()
            .presentSheet(getString(action),View(this).apply { visibility=View.GONE },.7f)
    }
    private fun exportDialog(){model.settleBatchSelection();if(!homeLiveChecking && model.state.value.canExport)exportBackgroundGuidance.offer()}
    private fun exportOptionsDialog(){
        homeMotionKind?.let { kind ->
            // Snapshot the chosen effect in the job; later UI changes must not change this export.
            if(homePairAccess.busy){exportBackgroundGuidance.finish();return}
            if(kind==EffectKind.OPTICAL_LEAK && homePairAccess.requireCompanion(homeMotionMissingPair)){exportBackgroundGuidance.finish();return}
            if(homeLiveChecking){exportBackgroundGuidance.finish();return}
            val snapshot=model.state.value
            val photo=snapshot.photo
            if(photo==null || !snapshot.canExport){exportBackgroundGuidance.finish();return}
            homeLiveChecking=true
            lifecycleScope.launch {
                try {
                    val support=EffectLivePhotoExporter.preflight(this@MainActivity)
                    ensureActive()
                    if(support.unsupported){toast(getString(R.string.home_live_unsupported));return@launch}
                    val quality=chooseEffectExportSize(live=true,notificationRow=exportBackgroundGuidance.optionsNotification(),preview=snapshot.rendered) {
                        DirectLiveExport.exportOptions(photo,snapshot.parameters,kind)
                    } ?: return@launch
                    val current=model.state.value
                    if(current.photo!==photo || current.parameters!=snapshot.parameters || !current.canExport || homeMotionKind!=kind){
                        toast(getString(R.string.home_live_changed));return@launch
                    }
                    model.exportLive(kind,quality)
                } catch(e:CancellationException){throw e}
                catch(_:Exception){toast(getString(R.string.home_live_check_failed))}
                finally{homeLiveChecking=false;exportBackgroundGuidance.finish()}
            }
            return
        }
        val s=model.state.value;val p=s.photo
        if(p==null || !s.canExport){exportBackgroundGuidance.finish();return}
        val formats=model.availableExportFormats
        if(formats.isEmpty()){exportBackgroundGuidance.finish();return}
        val photos = model.batchPhotos
        if (photos.size > 1) {
            if (batchExportPanel?.isShowing == true) return
            // Keep only plain values across an Activity recreation. A cold start has
            // no draft and can never enqueue work or reopen a stale sheet.
            val draft = model.exportDraft?.takeIf { it.sourceId == model.currentPhotoId && it.revision == s.batchRevision }
                ?: dev.filmroom.ui.BatchExportDraft(model.currentPhotoId, s.batchRevision)
            model.exportDraft = draft
            val picker = dev.filmroom.ui.BatchExportPicker(this, photos, dev.filmroom.ui.ExportPanelViews(this), draft)
            batchExportPanel = dev.filmroom.ui.runBatchPhotoPanel(this, p, s.parameters, formats, exportBackgroundGuidance.optionsNotification(),
                picker, {
                    if (!isChangingConfigurations && model.exportDraft === draft) model.exportDraft = null
                    batchExportPanel = null
                    exportBackgroundGuidance.finish()
                }) { format, edge, quality, space ->
                if (model.currentPhotoId == draft.sourceId && model.state.value.batchRevision == draft.revision) {
                    model.exportDraft = null
                    model.exportSelection(picker.snapshot(), format, edge, quality, space)
                }
            }
            return
        }
        showPhotoExportPanel(p,s.parameters,s.rendered,formats,exportBackgroundGuidance.optionsNotification(),
            onDismiss = { exportBackgroundGuidance.finish() }) { format, edge, quality, space ->
            if(edge==null)model.exportOriginal(format,quality,space)
            else model.export(format,edge,quality,space)
        }
    }
}
