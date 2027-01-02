package dev.filmroom.effects

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.filmroom.R
import dev.filmroom.export.ExportFinalPreview
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportQueue
import dev.filmroom.exportui.ExportListImageLoader
import dev.filmroom.exportui.ExportPreviewTarget
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.ExportPanelViews
import dev.filmroom.ui.ExportV3Icon
import dev.filmroom.ui.ExportV3Text
import dev.filmroom.ui.FilmroomPalette as Palette
import dev.filmroom.ui.Haptic
import dev.filmroom.ui.StillLifeView
import dev.filmroom.ui.haptic
import dev.filmroom.ui.sheetSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * FIT_CENTER finished-photo view for STATIC mode.
 * Never stretches or crops borders/sprockets. Supports 1x <-> 1.85x zoom + pan in fullscreen.
 */
internal class StaticZoomImageView(context: Context) : ImageView(context) {
    var zoomScale: Float = 1f
        private set
    private var panX = 0f
    private var panY = 0f
    var zoomEnabled: Boolean = false
    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!zoomEnabled) return false
                val next = (zoomScale * detector.scaleFactor).coerceIn(1f, 3f)
                applyZoom(next, animate = false)
                return true
            }
        },
    )

    init {
        scaleType = ScaleType.FIT_CENTER
        adjustViewBounds = false
    }

    val isZoomed: Boolean get() = zoomScale > 1.02f

    fun toggleZoom(): Boolean {
        if (!zoomEnabled) return false
        val target = if (isZoomed) 1f else 1.85f
        applyZoom(target, animate = true)
        return isZoomed
    }

    fun resetZoom() {
        animate().cancel()
        zoomScale = 1f
        panX = 0f
        panY = 0f
        scaleX = 1f
        scaleY = 1f
        translationX = 0f
        translationY = 0f
    }

    fun panBy(dx: Float, dy: Float) {
        if (!isZoomed) return
        val maxX = ((width * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
        val maxY = ((height * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
        panX = (panX + dx).coerceIn(-maxX, maxX)
        panY = (panY + dy).coerceIn(-maxY, maxY)
        translationX = panX
        translationY = panY
    }

    fun onTouchScale(event: MotionEvent): Boolean {
        if (!zoomEnabled) return false
        return scaleDetector.onTouchEvent(event)
    }

    private fun applyZoom(target: Float, animate: Boolean) {
        zoomScale = target.coerceIn(1f, 3f)
        if (zoomScale <= 1.01f) {
            zoomScale = 1f
            panX = 0f
            panY = 0f
        } else {
            val maxX = ((width * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
            val maxY = ((height * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
            panX = panX.coerceIn(-maxX, maxX)
            panY = panY.coerceIn(-maxY, maxY)
        }
        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            animate()
                .scaleX(zoomScale)
                .scaleY(zoomScale)
                .translationX(panX)
                .translationY(panY)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            animate().cancel()
            scaleX = zoomScale
            scaleY = zoomScale
            translationX = panX
            translationY = panY
        }
    }
}

/** Explicit host bridge so EffectStageController never nests an Activity or reflects private fields. */
internal interface EffectStageHost {
    val activity: ComponentActivity
    val stage: EffectPreviewStage
    val staticImageView: StaticZoomImageView
    val statusView: TextView
    val replayButton: Button
    val exportButton: Button
    val livePhotoButton: Button
    val controlsContainer: View
    val liveOriginalAudioSwitch: Switch?
    val pairVideoButton: Button?
    val imageLoader: ExportListImageLoader

    fun currentJobs(): List<ExportJob>
    fun stockNameFor(job: ExportJob): String
    fun formatSummaryFor(job: ExportJob): String
    fun isFullscreen(): Boolean
    fun onModeChanged(mode: EffectStageMode)
    fun onCommitExportMode(mode: EffectStageMode)
    fun onPhotoNavigated(job: ExportJob, userInitiated: Boolean)
    fun onStaticPhotoTapped()
    fun onExportBusyChanged(busy: Boolean)
    fun onOverlayVisibilityChanged(visible: Boolean)
    fun onLeaveAfterExportCancel()
    fun onArchivedAccessNeeded(jobId: String)
    fun onStyleControls(
        mode: EffectStageMode,
        ready: Boolean,
        working: Boolean,
        liveUnavailable: Boolean,
        liveDeviceBlocked: Boolean,
    )
    fun onLiveInitialized()
}

/**
 * Shared embeddable preview & motion controller for V3 Export History.
 * Mounted once inside ExportPreviewPane; switches cleanly between right-pane and fullscreen
 * without detaching the EffectPreview GLSurfaceView or duplicating export/encoding logic.
 */
internal class EffectStageController(
    private val host: EffectStageHost,
) {
    private val activity: ComponentActivity get() = host.activity
    private val stage: EffectPreviewStage get() = host.stage
    private val status: TextView get() = host.statusView
    private val replayButton: Button get() = host.replayButton
    private val exportButton: Button get() = host.exportButton
    private val livePhotoButton: Button get() = host.livePhotoButton
    private val liveOriginalAudioSwitch: Switch? get() = host.liveOriginalAudioSwitch
    private val pairVideoButton: Button? get() = host.pairVideoButton

    var activeMode: EffectStageMode = EffectStageMode.STATIC
        private set
    private var kind: EffectKind = EffectKind.LIGHT_TABLE
    private var currentScope: EffectNavigationScope = EffectNavigationScope.GlobalHistory
    private var activeTarget: ExportPreviewTarget? = null
    private var activeJobId: String? = null
    private var loadedMotionJobId: String? = null
    private var currentRecord: ExportJob? = null
    private var resultUri: String? = null
    private var sourceUri: String? = null
    private var recordSourceUri: String? = null
    private var recordResultUri: String? = null
    private var sourceTemporary = false
    private var resultTemporary = false
    private var sourceComposition: EffectSourceComposition? = null
    private var cameraReadout = EffectCameraReadout()

    private var source: Bitmap? = null
    private var result: Bitmap? = null
    private var preview: EffectPreview? = null
    private var staticJobId: String? = null
    private var boundStaticRev: String? = null
    private var staticLoadJob: Job? = null
    private var staticGeneration = 0L
    private var staticOwnedCopy: Bitmap? = null
    private var sessionEpoch = 0L

    private var holdReplay: EffectHoldReplayGesture? = null
    private var pairPickerSource: String? = null
    private var pairAssociating = false
    private var pairPermissionSource: String? = null
    private val pairPermissionAttempts = linkedSetOf<String>()
    private var pairAccessSnapshot: Int? = null
    @Volatile private var liveOriginalAudioEnabled = true
    @Volatile private var selectedSlow = false

    private var sourceMotionFile: File? = null
        set(value) {
            field = value
            updateAudioAndPairVisibility()
        }

    // Lazy so STATIC mode never constructs EffectPreviewAudio.
    private var previewAudioInstance: EffectPreviewAudio? = null
    private val previewAudio: EffectPreviewAudio
        get() = previewAudioInstance ?: EffectPreviewAudio(activity).also { previewAudioInstance = it }
    private val audioEpoch = AtomicInteger()
    private fun stopPreviewAudio() {
        audioEpoch.incrementAndGet()
        previewAudioInstance?.stop()
    }

    private var pageLoad: Job? = null
    private var prefetchJob: Job? = null
    private val prefetchWorkers = mutableSetOf<Job>()
    private val adjacentPhotos = EffectAdjacentCache<EffectPagePhoto> { it.close() }
    private var gestureNeighbours = emptyMap<Int, ExportJob>()
    private var adjacentEpoch = 0
    private var retentionEpoch = 0
    private val pendingRetirements = mutableSetOf<() -> Unit>()
    private var pageCommitPending = false
    private val pageWorkers = mutableSetOf<Job>()
    private var pageEpoch = 0
    private var incomingPhoto: EffectPagePhoto? = null
    private var incomingPreview: EffectPreview? = null
    private var incomingReady = false
    private var incomingId: String? = null
    private var pageDirection = 0
    private var pageDrag = 0f
    private var displayedPageOffset = 0f
    private var draggingPage = false
    private var pageRequested = false
    private var pageAnimator: ValueAnimator? = null
    private val pageBusy: Boolean get() = draggingPage || pageRequested || pageAnimator != null || pageCommitPending

    private data class EffectPagePhoto(
        val kind: EffectKind,
        val record: ExportJob,
        val input: Bitmap,
        val output: Bitmap,
        val composition: EffectSourceComposition?,
        val readout: EffectCameraReadout,
        val motionFile: File? = null,
        val correlationId: Long = EffectCorrelation.next(),
    ) {
        fun close() {
            motionFile?.delete()
            if (!input.isRecycled) input.recycle()
            if (output !== input && !output.isRecycled) output.recycle()
        }
    }

    private var correlationId: Long = EffectCorrelation.next()
    private var selectionJob: Job? = null
    private var loadJob: Job? = null
    private var livePreflight: EffectLivePhotoExporter.Preflight? = null
    private var liveSupportChecked = false
    var working: Boolean = false
        private set
    private var liveExport = false
    var exportChecking: Boolean = false
        private set
    private var needsReloadAfterExport = false
    private var pendingLeaveAfterCancel = false
    private val cancelled = AtomicBoolean(false)
    private var exportPanel: MotionExportPanel? = null
    private var resultBar: View? = null
    private var recoveryView: View? = null
    private var recoveryChooser = false
    private var leavePrompt: AlertDialog? = null
    private var pairDialog: AlertDialog? = null
    private var liveMessageDialog: AlertDialog? = null
    private val removeResult = Runnable { clearResult() }

    // Test-observable counters to guarantee STATIC dual-lock has zero side effects.
    internal var exportAttemptsBlockedInStatic = 0
        private set
    internal var replayAttemptsBlockedInStatic = 0
        private set
    internal var exportPreflightCalls = 0
        private set
    internal var exportDialogCalls = 0
        private set

    val isExportBusy: Boolean get() = working || exportChecking
    fun canChangeTarget(): Boolean = !working && !exportChecking && !pageBusy && !pairAssociating && pairPermissionSource == null
    fun currentBoundJobId(): String? = activeJobId
    private fun hasActiveOverlay(): Boolean = exportPanel != null || resultBar != null || recoveryView != null
    private fun notifyOverlayState() = host.onOverlayVisibilityChanged(hasActiveOverlay())

    // Register ActivityResult launchers ONCE during Activity.onCreate (before STARTED).
    private val sourcePicker = activity.activityResultRegistry.register(
        "v3-effect-source-photo",
        activity,
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) selectPhoto(true, uri) else if (recoveryChooser) missing(true)
    }
    private val resultPicker = activity.activityResultRegistry.register(
        "v3-effect-result-photo",
        activity,
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) selectPhoto(false, uri) else if (recoveryChooser) missing(false)
    }
    private val pairVideoPermission = activity.activityResultRegistry.register(
        "v3-effect-pair-permission",
        activity,
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val image = pairPermissionSource
        pairPermissionSource = null
        pairAccessSnapshot = currentPairAccess()
        if (image != null && image == sourceUri && activeMode == EffectStageMode.OPTICAL_LEAK && !working && !pageBusy) {
            if (EffectMotionPairAccess.canQueryVideos(activity)) {
                clearAdjacentPhotos()
                loadMotion(autoPlay = true)
            } else {
                Toast.makeText(
                    activity,
                    t("未获得视频读取权限，可手动选择原 Live 视频。", "Video access was not granted. You can select the original Live video manually."),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    private val pairVideoPicker = activity.activityResultRegistry.register(
        "v3-effect-pair-video",
        activity,
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val image = pairPickerSource
        pairPickerSource = null
        if (uri == null && image != null && image == sourceUri && activeMode == EffectStageMode.OPTICAL_LEAK && !working && !pageBusy) {
            missingPair()
        }
        if (uri != null && image != null && image == sourceUri && activeMode == EffectStageMode.OPTICAL_LEAK && !working && !pageBusy) {
            selectionJob?.cancel()
            selectionJob = activity.lifecycleScope.launch {
                pairAssociating = true
                updateAudioAndPairVisibility()
                try {
                    val matched = withContext(Dispatchers.IO) {
                        try {
                            EffectMotionInput.associate(activity, image, uri) { ensureActive() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                    }
                    if (image != sourceUri || activeMode != EffectStageMode.OPTICAL_LEAK) return@launch
                    if (matched) {
                        val persistent = runCatching {
                            activity.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
                        }.getOrDefault(false)
                        if (!persistent) {
                            Toast.makeText(
                                activity,
                                t("视频仅本次可用，重开后可能需要重新选择。", "Video access is temporary. You may need to select it again after reopening."),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        clearAdjacentPhotos()
                        loadMotion(autoPlay = true)
                    } else {
                        missingPair(mismatch = true)
                    }
                } finally {
                    pairAssociating = false
                    updateAudioAndPairVisibility()
                }
            }
        }
    }

    private val previewHost = object : EffectPreviewHost {
        override val context: Context get() = activity
        override val effectKind: EffectKind get() = kind
        override val isSlowSelected: Boolean get() = selectedSlow
        override val isOriginalAudioEnabled: Boolean get() = liveOriginalAudioEnabled
        override val previewAudio: EffectPreviewAudio get() = this@EffectStageController.previewAudio
        override val audioEpoch: AtomicInteger get() = this@EffectStageController.audioEpoch
        override val isExportWorking: Boolean get() = working
        override fun isHostResumed(): Boolean = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        override fun isPrimaryPreview(view: EffectPreview): Boolean = preview === view
        override fun isIncomingPreview(view: EffectPreview): Boolean = incomingPreview === view
        override fun isPagingOrIncoming(): Boolean = pageBusy || incomingId != null
        override fun runOnMain(action: () -> Unit) { activity.runOnUiThread(action) }
        override fun stopPreviewAudio() { this@EffectStageController.stopPreviewAudio() }
        override fun onCancelPageTransition() { cancelPageTransition() }
        override fun onPrepareFilmFailed(photo: Bitmap) { if (incomingPhoto?.output === photo) failedPage() }
        override fun onPreviewRenderError(view: EffectPreview) {
            if (incomingPreview === view || (preview === view && pageBusy)) {
                failedPage()
                return
            }
            if (preview !== view) return
            stopPreviewAudio()
            status.visibility = View.VISIBLE
            status.text = t("当前设备无法显示此效果", "This device could not display the effect")
            applyControlsState()
        }
        override fun onRestoreFrameError() {
            if (activeMode == EffectStageMode.STATIC || preview == null) return
            status.visibility = View.VISIBLE
            status.text = t("当前设备无法显示此效果", "This device could not display the effect")
            applyControlsState()
        }
    }

    init {
        liveOriginalAudioEnabled = EffectOriginalAudioPreference.read(activity)
        liveOriginalAudioSwitch?.apply {
            isChecked = liveOriginalAudioEnabled
            visibility = View.GONE
            setOnCheckedChangeListener { button, enabled ->
                if (enabled == liveOriginalAudioEnabled) return@setOnCheckedChangeListener
                if (activeMode != EffectStageMode.OPTICAL_LEAK || working || exportChecking || pageBusy) {
                    button.isChecked = liveOriginalAudioEnabled
                    return@setOnCheckedChangeListener
                }
                button.haptic()
                liveOriginalAudioEnabled = enabled
                EffectOriginalAudioPreference.write(activity, enabled)
                replay()
            }
        }
        pairVideoButton?.apply {
            visibility = View.GONE
            setOnClickListener { selectPairVideo() }
        }
        holdReplay = EffectHoldReplayGesture(
            ViewConfiguration.get(activity).scaledTouchSlop.toFloat(),
            { task, delay -> stage.postDelayed(task, delay); Unit },
            { task -> stage.removeCallbacks(task); Unit },
            { activeMode != EffectStageMode.STATIC && canDragPage() && !pageBusy },
            {
                stage.haptic(Haptic.HOLD)
                motionTouchCancelDrag()
                preview?.replay()
            },
            {
                stopPreviewAudio()
                preview?.reset()
            },
        )
        applyControlsState()
    }

    // --- Touch handling delegated from ExportPreviewPane's EffectPreviewStage ---
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchTracking = false
    private var touchHorizontal = false
    private var touchDragged = false
    private var touchingResultBar = false
    private var touchVelocity: VelocityTracker? = null
    private val maxFlingVelocity = ViewConfiguration.get(activity).scaledMaximumFlingVelocity.toFloat()
    private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()

    private fun clearVelocity() {
        touchVelocity?.recycle()
        touchVelocity = null
    }

    private fun motionTouchCancelDrag() {
        touchTracking = false
        touchHorizontal = false
        clearVelocity()
    }

    fun onStageDetached() {
        holdReplay?.cancel()
        clearVelocity()
    }

    fun onStageSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w != oldw && oldw > 0) cancelPageTransition()
        fitPreview()
        incomingPhoto?.let { incomingPreview?.layoutParams = pageLayout(it.output) }
        if (activeMode == EffectStageMode.STATIC && w > 0 && h > 0) {
            currentRecord?.let { maybeUpgradeStaticHighRes(it) }
        }
    }

    fun maybeUpgradeStaticHighRes(job: ExportJob? = currentRecord) {
        if (activeMode != EffectStageMode.STATIC || job == null || job.id != activeJobId) return
        val wantHighRes = maxOf(stage.width, stage.height) > ExportFinalPreview.MAX_EDGE || host.staticImageView.isZoomed
        if (!wantHighRes) return
        val nextRev = staticRevision(job, highRes = true)
        if (boundStaticRev != nextRev) {
            bindStaticPhoto(job)
        }
    }

    fun handleStageTouchEvent(event: MotionEvent, superDispatch: (MotionEvent) -> Boolean): Boolean {
        if (exportPanel != null || recoveryView != null) return superDispatch(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val bar = resultBar
            if (bar != null && event.y >= bar.top) {
                touchingResultBar = true
                touchTracking = false
                return superDispatch(event)
            }
            touchingResultBar = false
            clearResult()
        } else if (touchingResultBar) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                touchingResultBar = false
            }
            return superDispatch(event)
        }

        if (activeMode == EffectStageMode.STATIC) {
            if (activeJobId == null) return superDispatch(event)
            host.staticImageView.zoomEnabled = host.isFullscreen()
            val wasZoomed = host.staticImageView.isZoomed
            host.staticImageView.onTouchScale(event)
            if (!wasZoomed && host.staticImageView.isZoomed) {
                maybeUpgradeStaticHighRes()
            }
            val handledChild = superDispatch(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    lastTouchX = event.x
                    lastTouchY = event.y
                    touchDragged = false
                    touchHorizontal = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    touchDragged = true
                    touchHorizontal = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount > 1) {
                        touchDragged = true
                        touchHorizontal = false
                    } else {
                        val dx = event.x - touchDownX
                        val dy = event.y - touchDownY
                        if (host.staticImageView.isZoomed) {
                            if (abs(dx) > touchSlop || abs(dy) > touchSlop) touchDragged = true
                            host.staticImageView.panBy(event.x - lastTouchX, event.y - lastTouchY)
                        } else if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            touchDragged = true
                            if (EffectPhotoNavigation.swipeDirection(dx, dy, dp(14).toFloat()) != 0) {
                                touchHorizontal = true
                                stage.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                        }
                    }
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    val dx = event.x - touchDownX
                    val dy = event.y - touchDownY
                    if (!host.staticImageView.isZoomed && touchHorizontal) {
                        val dir = EffectPhotoNavigation.swipeDirection(dx, dy, dp(42).toFloat())
                        if (dir != 0) navigateByStep(dir)
                    } else if (!touchDragged && !handledChild) {
                        host.onStaticPhotoTapped()
                        if (host.staticImageView.isZoomed) maybeUpgradeStaticHighRes()
                    }
                    touchDragged = false
                    touchHorizontal = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    touchDragged = false
                    touchHorizontal = false
                }
            }
            return true
        }

        // Motion mode (LIGHT_TABLE / OPTICAL_LEAK)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            clearVelocity()
            touchVelocity = VelocityTracker.obtain()
        }
        touchVelocity?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                touchTracking = canDragPage()
                touchHorizontal = false
                touchDragged = false
                holdReplay?.down(event.x, event.y)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                holdReplay?.cancel()
                touchTracking = false
                if (touchHorizontal) releasePage(false)
                touchHorizontal = false
                touchDragged = false
                clearVelocity()
            }
            MotionEvent.ACTION_MOVE -> {
                holdReplay?.move(event.x, event.y)
                val dx = event.x - touchDownX
                val dy = event.y - touchDownY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) touchDragged = true
                if (touchTracking) {
                    if (!touchHorizontal && abs(dy) > dp(12) && abs(dy) > abs(dx)) {
                        holdReplay?.cancel()
                        touchTracking = false
                        clearVelocity()
                    } else if (touchHorizontal || EffectPhotoNavigation.swipeDirection(dx, dy, dp(10).toFloat()) != 0) {
                        holdReplay?.cancel()
                        touchHorizontal = true
                        stage.parent?.requestDisallowInterceptTouchEvent(true)
                        dragPage(dx)
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val holdEnded = holdReplay?.finish() == true
                if (!holdEnded && touchTracking && touchHorizontal) {
                    dragPage(event.x - touchDownX)
                    touchVelocity?.computeCurrentVelocity(1000, maxFlingVelocity)
                    releasePage(true, touchVelocity?.xVelocity ?: 0f, touchVelocity?.yVelocity ?: 0f)
                } else if (!holdEnded && !touchDragged && !touchHorizontal && !pageBusy) {
                    // Single tap on motion photo replays (V3 section 2.1).
                    replay()
                }
                touchTracking = false
                touchHorizontal = false
                touchDragged = false
                clearVelocity()
            }
        }
        superDispatch(event)
        return true
    }

    private fun staticRevision(job: ExportJob, highRes: Boolean): String =
        "${job.id}:${job.state}:${job.mediaUri}:${job.archivedHistory}:${job.inputReady}:$highRes"

    // --- Public binding API ---
    fun bindTarget(
        target: ExportPreviewTarget?,
        mode: EffectStageMode,
        autoPlay: Boolean,
        userInitiated: Boolean,
    ) {
        if (working || exportChecking) {
            // Never mutate inputs or mode while export preflight or encoding is running.
            return
        }
        activeTarget = target
        val job = target?.activeJob
        val nextScope = when {
            target == null || job == null -> EffectNavigationScope.GlobalHistory
            target.isBatch && target.batchId != null -> EffectNavigationScope.Batch(target.batchId, wrap = true)
            else -> EffectNavigationScope.Single(job.id)
        }
        currentScope = nextScope

        if (job == null) {
            sessionEpoch++
            activeMode = EffectStageMode.STATIC
            activeJobId = null
            currentRecord = null
            sourceUri = null
            resultUri = null
            boundStaticRev = null
            staticJobId = null
            cancelStaticLoad()
            clearMotionPreview()
            host.staticImageView.resetZoom()
            host.staticImageView.setImageDrawable(null)
            staticOwnedCopy = null
            host.staticImageView.visibility = View.GONE
            status.visibility = View.GONE
            applyControlsState()
            return
        }

        val jobChanged = activeJobId != job.id
        val modeChanged = activeMode != mode

        if (jobChanged) {
            clearResult()
            clearRecovery()
            host.staticImageView.resetZoom()
            sourceTemporary = false
            resultTemporary = false
        }

        activeJobId = job.id
        currentRecord = job
        // Preserve session-recovered temporary URIs on same-job rebinds (progress ticks / rotation / mode toggle).
        if (jobChanged || !sourceTemporary || recordSourceUri != job.originalUri) {
            sourceUri = job.originalUri
        }
        if (jobChanged || !resultTemporary || recordResultUri != job.mediaUri) {
            resultUri = job.mediaUri
        }
        recordSourceUri = job.originalUri
        recordResultUri = job.mediaUri

        if (mode == EffectStageMode.STATIC) {
            val wantHighRes = maxOf(stage.width, stage.height) > ExportFinalPreview.MAX_EDGE || host.staticImageView.isZoomed
            val nextStaticRev = staticRevision(job, wantHighRes)
            if (!jobChanged && !modeChanged && boundStaticRev == nextStaticRev &&
                (staticJobId == job.id || staticLoadJob?.isActive == true)
            ) {
                // Idempotent STATIC rebind (e.g., 16ms background queue progress ticks): never cancel/restart static decode.
                host.staticImageView.zoomEnabled = host.isFullscreen()
                applyControlsState()
                return
            }
            val previousMode = activeMode
            activeMode = EffectStageMode.STATIC
            sessionEpoch++
            // Snapshot current motion result ONLY if it belongs to this exact job (prevents cross-photo flash/swap).
            if (!jobChanged && previousMode != EffectStageMode.STATIC && loadedMotionJobId == job.id) {
                snapshotMotionResultForStatic(job.id)
            }
            clearMotionPreview()
            status.visibility = View.GONE
            applyControlsState()
            bindStaticPhoto(job)
            return
        }

        // Motion mode (LIGHT_TABLE / OPTICAL_LEAK)
        val requestedKind = requireNotNull(mode.effectKind())
        val sameLoadedMotion = !jobChanged && !modeChanged &&
            kind == requestedKind &&
            loadedMotionJobId == job.id &&
            preview != null &&
            preview?.effectKind == requestedKind &&
            source != null &&
            result != null &&
            preview?.hasFailed() != true &&
            recoveryView == null

        if (sameLoadedMotion) {
            applyControlsState()
            if (autoPlay && userInitiated) {
                preview?.replay()
            }
            return
        }

        if (kind != requestedKind) {
            clearAdjacentPhotos()
        }
        activeMode = mode
        kind = requestedKind
        boundStaticRev = null
        sessionEpoch++
        cancelStaticLoad()
        if (!liveSupportChecked) {
            liveSupportChecked = true
            refreshLiveSupport()
        }
        // Keep matching static frame visible as backdrop while GL warms up; clear mismatched static frame.
        if (staticJobId != job.id) {
            val quick = host.imageLoader.findQuickFinishedThumb(job)
            if (quick != null) {
                host.staticImageView.setImageBitmap(quick)
                staticOwnedCopy = null
                host.staticImageView.visibility = View.VISIBLE
                staticJobId = job.id
            } else {
                host.staticImageView.setImageDrawable(null)
                staticOwnedCopy = null
                host.staticImageView.visibility = View.GONE
                staticJobId = null
            }
        }
        applyControlsState()
        loadMotion(autoPlay = autoPlay && userInitiated)
    }

    fun navigateByStep(step: Int) {
        if (!canChangeTarget()) return
        val current = activeJobId ?: return
        val next = EffectPhotoNavigation.neighborInScope(host.currentJobs(), current, step, currentScope) ?: return
        host.onPhotoNavigated(next, userInitiated = true)
    }

    fun replay() {
        if (activeMode == EffectStageMode.STATIC) {
            replayAttemptsBlockedInStatic++
            return
        }
        if (working || exportChecking || pageBusy || preview == null || preview?.hasFailed() == true) return
        clearResult()
        holdReplay?.cancel()
        replayButton.haptic()
        preview?.replay()
    }

    fun chooseExport(live: Boolean) {
        // Dual-lock: STATIC mode NEVER triggers preflight, dialog, haptic, or encoder.
        if (activeMode == EffectStageMode.STATIC) {
            exportAttemptsBlockedInStatic++
            return
        }
        val currentKind = activeMode.effectKind() ?: run {
            exportAttemptsBlockedInStatic++
            return
        }
        holdReplay?.cancel()
        if (working || exportChecking || pageBusy || pairAssociating || pairPermissionSource != null || loadJob?.isActive == true) return
        if (source == null || result == null) return
        if (currentKind == EffectKind.OPTICAL_LEAK && missingPair()) return

        val boundJobId = activeJobId ?: return
        val boundEdited = resultUri ?: return
        val boundOriginal = sourceUri
        val boundComposition = sourceComposition
        val boundRecord = currentRecord ?: return
        val boundEpoch = sessionEpoch
        val parentCorrelationId = correlationId
        val exportCorrelationId = EffectCorrelation.next()
        val button = if (live) livePhotoButton else exportButton

        clearResult()
        button.haptic()
        exportChecking = true
        host.onExportBusyChanged(true)
        applyControlsState()

        activity.lifecycleScope.launch {
            var draftMotionFile: File? = null
            var draftMotionKind: EffectKind? = null
            var draftFailureMsg: String? = null
            try {
                val support = if (live) {
                    exportPreflightCalls++
                    checkLiveExport(exportCorrelationId, parentCorrelationId) ?: return@launch
                } else null

                if (activity.isFinishing || activity.isDestroyed ||
                    activeMode == EffectStageMode.STATIC || activeJobId != boundJobId || sessionEpoch != boundEpoch
                ) return@launch

                val targetTitle = host.stockNameFor(boundRecord)
                val targetSubtitle = if (boundRecord.batch != null) {
                    ExportV3Text.BATCH_ONLY_CURRENT.text(activity, boundRecord.batch.index + 1)
                } else {
                    host.formatSummaryFor(boundRecord)
                }

                exportDialogCalls++
                val choice = activity.chooseEffectExport(
                    live = live,
                    initialKind = currentKind,
                    targetTitle = targetTitle,
                    targetSubtitle = targetSubtitle,
                    preview = result,
                    allowEffectSwitch = true,
                    onPrepareKind = { draftKind ->
                        draftFailureMsg = null
                        if (draftKind == currentKind) {
                            true
                        } else if (draftKind == EffectKind.LIGHT_TABLE) {
                            !boundEdited.isNullOrBlank()
                        } else {
                            // Switching LIGHT_TABLE -> OPTICAL_LEAK inside export sheet:
                            // verify originalUri is genuinely readable & prepare optional Live motion clip.
                            if (boundOriginal.isNullOrBlank()) {
                                draftFailureMsg = activity.getString(R.string.review_missing_original)
                                return@chooseEffectExport false
                            }
                            // EffectExportDialog joins previous estimateJob sequentially before invoking onPrepareKind,
                            // so mutating draftMotionFile here on Main after withContext(IO) is race-free.
                            val (readable, preparedMotion) = withContext(Dispatchers.IO) {
                                val ok = try {
                                    EffectImageDecoder(activity, exportCorrelationId, sourceRecord = boundRecord, preferNativeRaw = true).use { dec ->
                                        val bmp = dec.read(boundOriginal, 320, allowRawFallback = true)
                                        bmp.recycle()
                                        true
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    false
                                } catch (_: OutOfMemoryError) {
                                    false
                                }
                                if (!ok) return@withContext Pair(false, null)
                                val clip = EffectMotionInput.prepare(activity, boundOriginal, exportCorrelationId) { ensureActive() }
                                Pair(true, clip)
                            }
                            if (!readable) {
                                preparedMotion?.delete()
                                draftFailureMsg = activity.getString(R.string.review_missing_original)
                                return@chooseEffectExport false
                            }
                            draftMotionFile?.delete()
                            draftMotionFile = preparedMotion
                            draftMotionKind = EffectKind.OPTICAL_LEAK
                            if (preparedMotion == null && EffectMotionInput.needsPair(boundOriginal)) {
                                draftFailureMsg = ExportV3Text.LIVE_PAIR_MISSING_IN_SHEET.text(activity)
                                return@chooseEffectExport false
                            }
                            true
                        }
                    },
                    prepareFailureMessage = { draftFailureMsg },
                    estimate = { draftKind ->
                        EffectExportImages.exportOptions(
                            activity,
                            draftKind,
                            boundOriginal,
                            boundEdited,
                            live,
                            boundComposition,
                            boundRecord,
                        )
                    },
                ) ?: return@launch

                // Final re-verification after user confirms Start.
                if (activity.isFinishing || activity.isDestroyed ||
                    activeMode == EffectStageMode.STATIC ||
                    activeJobId != boundJobId ||
                    resultUri != boundEdited ||
                    sourceUri != boundOriginal ||
                    sessionEpoch != boundEpoch
                ) return@launch

                val chosenKind = choice.kind
                val motionForExport = if (chosenKind == EffectKind.OPTICAL_LEAK) {
                    if (draftMotionKind == EffectKind.OPTICAL_LEAK && draftMotionFile != null) {
                        val adopted = draftMotionFile
                        draftMotionFile = null
                        adopted
                    } else {
                        sourceMotionFile
                    }
                } else null

                if (chosenKind != currentKind) {
                    clearAdjacentPhotos()
                    kind = chosenKind
                    activeMode = EffectStageMode.from(chosenKind)
                    if (chosenKind == EffectKind.LIGHT_TABLE) {
                        sourceMotionFile?.delete()
                        sourceMotionFile = null
                    } else if (motionForExport != null && motionForExport !== sourceMotionFile) {
                        sourceMotionFile?.delete()
                        sourceMotionFile = motionForExport
                    }
                    needsReloadAfterExport = true
                    host.onCommitExportMode(activeMode)
                }

                if (support != null) {
                    startLiveExport(
                        exportKind = chosenKind,
                        check = support,
                        quality = choice.quality,
                        correlationId = exportCorrelationId,
                        parentCorrelationId = parentCorrelationId,
                        motionFile = motionForExport,
                    )
                } else {
                    startVideoExport(
                        exportKind = chosenKind,
                        quality = choice.quality,
                        correlationId = exportCorrelationId,
                        parentCorrelationId = parentCorrelationId,
                        motionFile = motionForExport,
                    )
                }
            } finally {
                draftMotionFile?.delete()
                exportChecking = false
                if (!working) {
                    host.onExportBusyChanged(false)
                }
                applyControlsState()
            }
        }
    }

    fun handleBack(): Boolean {
        holdReplay?.cancel()
        if (!working || cancelled.get() || exportPanel?.completed == true) return false
        if (leavePrompt?.isShowing == true) return true
        leavePrompt = AlertDialog.Builder(activity)
            .setMessage(t("取消导出并返回？", "Cancel export and return?"))
            .setNegativeButton(t("继续导出", "Keep exporting"), null)
            .setPositiveButton(t("返回", "Leave")) { _, _ ->
                pendingLeaveAfterCancel = true
                cancelled.set(true)
            }
            .setOnDismissListener { leavePrompt = null }
            .show()
        return true
    }

    fun onResume() {
        scheduleResultTimeout()
        if (activeMode != EffectStageMode.STATIC) {
            preview?.onResume()
            refreshPairAccessOnResume()
            requestPairPermissionIfNeeded()
            if (source != null) preloadAdjacentPhotos()
        }
    }

    fun onPause() {
        stage.removeCallbacks(removeResult)
        holdReplay?.cancel()
        cancelPageTransition()
        clearAdjacentPhotos()
        stopPreviewAudio()
        preview?.reset()
        preview?.onPause()
    }

    fun onTrimMemory(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            clearAdjacentPhotos()
            host.imageLoader.cancelPrefetch()
        }
    }

    fun onDestroy() {
        pairDialog?.dismiss()
        pairDialog = null
        leavePrompt?.dismiss()
        leavePrompt = null
        liveMessageDialog?.dismiss()
        liveMessageDialog = null
        endProgress()
        cancelStaticLoad()
        clearMotionPreview()
        host.staticImageView.setImageDrawable(null)
        staticOwnedCopy = null
        stopPreviewAudio()
        cancelled.set(true)
    }

    fun saveState(out: Bundle) {
        pairAccessSnapshot?.let { out.putInt("v3_pair_access_snapshot", it) }
        out.putString("v3_pair_permission_source", pairPermissionSource)
        out.putStringArrayList("v3_pair_permission_attempts", ArrayList(pairPermissionAttempts))
        out.putString("v3_pair_picker_source", pairPickerSource)
        out.putBoolean("v3_effect_slow", selectedSlow)
        out.putString("v3_stage_job_id", activeJobId)
        out.putString("v3_stage_mode", activeMode.name)
        out.putString("v3_stage_source_uri", sourceUri)
        out.putString("v3_stage_result_uri", resultUri)
        out.putString("v3_stage_record_source_uri", recordSourceUri)
        out.putString("v3_stage_record_result_uri", recordResultUri)
        out.putBoolean("v3_stage_source_temp", sourceTemporary)
        out.putBoolean("v3_stage_result_temp", resultTemporary)
        out.putBoolean("v3_stage_recovery_chooser", recoveryChooser)
    }

    fun restoreState(state: Bundle?) {
        if (state == null) return
        pairAccessSnapshot = state.takeIf { it.containsKey("v3_pair_access_snapshot") }?.getInt("v3_pair_access_snapshot")
        pairPermissionSource = state.getString("v3_pair_permission_source")
        pairPermissionAttempts.addAll(state.getStringArrayList("v3_pair_permission_attempts").orEmpty())
        pairPickerSource = state.getString("v3_pair_picker_source")
        selectedSlow = state.getBoolean("v3_effect_slow", false)
        activeJobId = state.getString("v3_stage_job_id")
        state.getString("v3_stage_mode")?.let { raw ->
            EffectStageMode.entries.firstOrNull { it.name == raw }?.let { restoredMode ->
                activeMode = restoredMode
                restoredMode.effectKind()?.let { kind = it }
            }
        }
        sourceUri = state.getString("v3_stage_source_uri")
        resultUri = state.getString("v3_stage_result_uri")
        recordSourceUri = state.getString("v3_stage_record_source_uri")
        recordResultUri = state.getString("v3_stage_record_result_uri")
        sourceTemporary = state.getBoolean("v3_stage_source_temp", false)
        resultTemporary = state.getBoolean("v3_stage_result_temp", false)
        recoveryChooser = state.getBoolean("v3_stage_recovery_chooser", false)
    }

    // --- Static photo presentation ---
    private fun snapshotMotionResultForStatic(jobId: String) {
        val current = result?.takeUnless { it.isRecycled } ?: return
        val copy = try {
            current.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: OutOfMemoryError) {
            null
        } ?: return
        // Swap ImageView drawable BEFORE dropping previous owned reference so RenderThread never reads a recycled bitmap.
        host.staticImageView.setImageBitmap(copy)
        staticOwnedCopy = copy
        staticJobId = jobId
        host.staticImageView.visibility = View.VISIBLE
    }

    private fun cancelStaticLoad() {
        staticGeneration++
        staticLoadJob?.cancel()
        staticLoadJob = null
    }

    private fun showArchivedStaticRecovery(jobId: String) {
        clearRecovery()
        val ui = ExportPanelViews(activity)
        val lane = ui.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(
                ui.label(activity.getString(R.string.backup_history_no_photos), 15f, Palette.ink).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, dp(12))
                },
            )
            addView(
                Button(activity).apply {
                    tag = "preview-archived-restore"
                    text = ExportV3Text.ARCHIVED_RESTORE_ACCESS.text(activity)
                    isAllCaps = false
                    textSize = 14f
                    setTextColor(Palette.onAccent)
                    minHeight = dp(48)
                    minimumHeight = dp(48)
                    minWidth = dp(120)
                    setPadding(dp(18), dp(8), dp(18), dp(8))
                    stateListAnimator = null
                    backgroundTintList = null
                    background = GradientDrawable().apply {
                        setColor(Palette.accent)
                        cornerRadius = dp(10).toFloat()
                    }
                    setOnClickListener {
                        it.haptic()
                        host.onArchivedAccessNeeded(jobId)
                    }
                },
            )
        }
        val box = FrameLayout(activity).apply {
            setBackgroundColor(0xd9101010.toInt())
            addView(lane, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        recoveryView = box
        stage.addView(box, FrameLayout.LayoutParams(-1, -1))
        notifyOverlayState()
    }

    private fun bindStaticPhoto(job: ExportJob) {
        cancelStaticLoad()
        clearRecovery()
        host.staticImageView.visibility = View.VISIBLE
        host.staticImageView.zoomEnabled = host.isFullscreen()

        // Immediate matching thumbnail placeholder to eliminate blank frames during switches.
        if (staticJobId != job.id) {
            val quick = host.imageLoader.findQuickFinishedThumb(job)
            if (quick != null) {
                host.staticImageView.setImageBitmap(quick)
            } else {
                host.staticImageView.setImageDrawable(null)
            }
            staticOwnedCopy = null
            staticJobId = job.id
        }

        val gen = ++staticGeneration
        val wantHighRes = maxOf(stage.width, stage.height) > ExportFinalPreview.MAX_EDGE || host.staticImageView.isZoomed
        boundStaticRev = staticRevision(job, wantHighRes)
        staticLoadJob = host.imageLoader.loadStaticPreview(
            job = job,
            highResolution = wantHighRes,
            isCurrent = { gen == staticGeneration && activeMode == EffectStageMode.STATIC && activeJobId == job.id },
        ) { bitmap, readable ->
            if (gen != staticGeneration || activeMode != EffectStageMode.STATIC || activeJobId != job.id) return@loadStaticPreview
            if (bitmap != null && !bitmap.isRecycled) {
                host.staticImageView.setImageBitmap(bitmap)
                staticOwnedCopy = null
                host.staticImageView.visibility = View.VISIBLE
                status.visibility = View.GONE
                clearRecovery()
            } else if (!readable && job.archivedHistory) {
                status.visibility = View.GONE
                showArchivedStaticRecovery(job.id)
            } else if (host.staticImageView.drawable == null) {
                status.visibility = View.VISIBLE
                status.text = activity.getString(R.string.batch_queue_missing)
            }
        }

        // Bounded neighbor prefetch (max 1 per side) for instant batch static switching.
        if (currentScope is EffectNavigationScope.Batch) {
            val neighbors = EffectPhotoNavigation.uniqueNeighbors(host.currentJobs(), job.id, currentScope)
            host.imageLoader.prefetchStaticNeighbors(neighbors)
        } else {
            host.imageLoader.cancelPrefetch()
        }
    }

    // --- Controls dual-lock styling ---
    private fun updateAudioAndPairVisibility() {
        val showAudio = activeMode == EffectStageMode.OPTICAL_LEAK && sourceMotionFile != null
        liveOriginalAudioSwitch?.visibility = if (showAudio) View.VISIBLE else View.GONE
        liveOriginalAudioSwitch?.isEnabled = showAudio && !working && !exportChecking && !pageBusy
        val showPair = activeMode == EffectStageMode.OPTICAL_LEAK && sourceMotionFile == null && EffectMotionInput.needsPair(sourceUri)
        pairVideoButton?.visibility = if (showPair) View.VISIBLE else View.GONE
        pairVideoButton?.isEnabled = showPair && !working && !exportChecking && !pageBusy && !pairAssociating
    }

    private fun applyControlsState() {
        updateAudioAndPairVisibility()
        if (activeMode == EffectStageMode.STATIC || activeJobId == null) {
            replayButton.isEnabled = false
            exportButton.isEnabled = false
            livePhotoButton.isEnabled = false
            replayButton.isClickable = false
            exportButton.isClickable = false
            livePhotoButton.isClickable = false
            if (Build.VERSION.SDK_INT >= 30) {
                val lockDesc = ExportV3Text.STATIC_EXPORT_LOCKED.text(activity)
                replayButton.stateDescription = lockDesc
                exportButton.stateDescription = lockDesc
                livePhotoButton.stateDescription = lockDesc
            }
            host.onStyleControls(
                mode = EffectStageMode.STATIC,
                ready = false,
                working = false,
                liveUnavailable = livePreflight?.unsupported == true,
                liveDeviceBlocked = livePreflight?.deviceUnsupported == true,
            )
            return
        }

        val ready = !working && !exportChecking && !pageBusy && loadJob?.isActive != true &&
            source != null && result != null && preview?.hasFailed() != true
        replayButton.isEnabled = ready
        exportButton.isEnabled = ready
        livePhotoButton.isEnabled = ready
        replayButton.isClickable = ready
        exportButton.isClickable = ready
        livePhotoButton.isClickable = ready
        if (Build.VERSION.SDK_INT >= 30) {
            replayButton.stateDescription = null
            exportButton.stateDescription = null
            livePhotoButton.stateDescription = null
        }
        host.onStyleControls(
            mode = activeMode,
            ready = ready,
            working = working || exportChecking,
            liveUnavailable = livePreflight?.unsupported == true,
            liveDeviceBlocked = livePreflight?.deviceUnsupported == true,
        )
    }

    // --- Motion loading, paging, adjacent cache, recovery & export ---
    private suspend fun decode(
        uri: String,
        maxEdge: Int = 1600,
        diagnosticId: Long = correlationId,
        allowRawFallback: Boolean = true,
        sourceRecord: ExportJob? = null,
        onSize: (EffectExportSize) -> Unit = {},
    ): Bitmap = EffectInputFormat.decode(diagnosticId) { report ->
        EffectImageDecoder(activity, diagnosticId, sourceRecord = sourceRecord, preferNativeRaw = true).use {
            it.read(uri, maxEdge, allowRawFallback = allowRawFallback, report = report, onSize = onSize)
        }
    }

    private fun loadMotion(refreshLinks: Boolean = true, autoPlay: Boolean = false) {
        val expectedMode = activeMode
        val expectedKind = expectedMode.effectKind() ?: return
        val expectedJobId = activeJobId ?: return
        val expectedEpoch = sessionEpoch
        val flowId = EffectCorrelation.next()
        correlationId = flowId

        loadJob?.cancel()
        clearRecovery()
        applyControlsState()
        status.visibility = View.VISIBLE
        status.text = t("加载照片…", "Loading photo…")

        loadJob = activity.lifecycleScope.launch {
            var ownedOutput: Bitmap? = null
            var ownedInput: Bitmap? = null
            var ownedMotion: File? = null
            try {
                val record = withContext(Dispatchers.IO) {
                    runCatching { ExportQueue.get(activity).store.get(expectedJobId) }.getOrNull()
                } ?: currentRecord
                if (sessionEpoch != expectedEpoch || activeMode != expectedMode || activeJobId != expectedJobId) return@launch

                sourceComposition = EffectSourceComposition.from(record)
                if (refreshLinks) {
                    if (record != null) {
                        recordSourceUri = record.originalUri
                        recordResultUri = record.mediaUri
                    }
                    val links = EffectPhotoAccess.restoredLinks(record, sourceUri, resultUri, sourceTemporary, resultTemporary)
                    sourceUri = links.source
                    resultUri = links.result
                }

                cameraReadout = withContext(Dispatchers.IO) {
                    EffectCameraReadout.read(activity.contentResolver, sourceUri, record?.photoMetadata)
                }

                withContext(Dispatchers.IO) {
                    ownedOutput = runCatching {
                        decode(requireNotNull(resultUri), diagnosticId = flowId, allowRawFallback = false, sourceRecord = record)
                    }.getOrNull()
                }
                ensureActive()
                if (sessionEpoch != expectedEpoch || activeMode != expectedMode || activeJobId != expectedJobId) return@launch

                val output = ownedOutput
                if (output == null) {
                    if (record?.liveEffect != null && resultUri == record.mediaUri) missingCleanResult()
                    else missing(false)
                    return@launch
                }

                if (expectedKind == EffectKind.OPTICAL_LEAK) {
                    withContext(Dispatchers.IO) {
                        ownedInput = runCatching {
                            val raw = decode(requireNotNull(sourceUri), diagnosticId = flowId, sourceRecord = record)
                            try {
                                (sourceComposition?.apply(raw) { ensureActive() } ?: raw).also { if (it !== raw) raw.recycle() }
                            } catch (t: Throwable) {
                                raw.recycle()
                                throw t
                            }
                        }.getOrNull()
                    }
                } else {
                    ownedInput = output
                }
                ensureActive()
                if (sessionEpoch != expectedEpoch || activeMode != expectedMode || activeJobId != expectedJobId) return@launch

                val input = ownedInput
                if (input == null) {
                    missing(true)
                    return@launch
                }

                if (expectedKind == EffectKind.OPTICAL_LEAK) {
                    withContext(Dispatchers.IO) {
                        ownedMotion = EffectMotionInput.prepare(activity, sourceUri, flowId) { ensureActive() }
                    }
                }
                ensureActive()
                if (sessionEpoch != expectedEpoch || activeMode != expectedMode || activeJobId != expectedJobId) return@launch

                clearMotionPreview(keepLoadJob = true)
                kind = expectedKind
                correlationId = flowId
                currentRecord = record
                loadedMotionJobId = expectedJobId
                result = output
                source = input
                sourceMotionFile = ownedMotion
                ownedOutput = null
                ownedInput = null
                ownedMotion = null

                val glView = EffectPreview(
                    host = previewHost,
                    a = input,
                    b = output,
                    readout = cameraReadout,
                    autoPlay = autoPlay,
                    motionFile = sourceMotionFile,
                    composition = sourceComposition,
                    diagnosticCorrelationId = flowId,
                ) {
                    if (preview === it) {
                        host.staticImageView.visibility = View.GONE
                    }
                }
                preview = glView
                stage.addView(glView, pageLayout(output))
                fitPreview()
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    glView.onPause()
                }
                host.onLiveInitialized()
                status.text = ""
                status.visibility = View.GONE
                loadJob = null
                applyControlsState()
                updatePairControl()
                preloadAdjacentPhotos()
            } finally {
                ownedMotion?.delete()
                ownedInput?.takeUnless { it.isRecycled }?.recycle()
                if (ownedOutput !== ownedInput) ownedOutput?.takeUnless { it.isRecycled }?.recycle()
            }
        }
    }

    private fun pageLayout(photo: Bitmap): FrameLayout.LayoutParams =
        EffectPreviewStage.PageParams(EffectGeometry.sceneAspect(kind, photo.width.toFloat() / photo.height))

    private fun fitPreview() {
        if (stage.width <= 0 || stage.height <= 0) return
        val photo = result ?: return
        preview?.layoutParams = pageLayout(photo)
    }

    private fun clearRecovery() {
        val prev = recoveryView ?: return
        stage.removeView(prev)
        recoveryView = null
        recoveryChooser = false
        notifyOverlayState()
    }

    private fun clearMotionPreview(keepLoadJob: Boolean = false) {
        if (!keepLoadJob) {
            loadJob?.cancel()
            loadJob = null
        }
        selectionJob?.cancel()
        selectionJob = null
        loadedMotionJobId = null
        clearResult()
        clearRecovery()
        cancelPageTransition()
        clearAdjacentPhotos()
        stopPreviewAudio()
        preview?.let {
            it.onPause()
            stage.removeView(it)
        }
        preview = null
        pendingRetirements.toList().also { pendingRetirements.clear() }.forEach { it() }
        pageCommitPending = false
        sourceMotionFile?.delete()
        sourceMotionFile = null
        val oldSource = source
        val oldResult = result
        source = null
        result = null
        oldSource?.takeUnless { it.isRecycled }?.recycle()
        if (oldResult !== oldSource) oldResult?.takeUnless { it.isRecycled }?.recycle()
    }

    // --- Adjacent cache & scoped circular paging (keys include EffectKind!) ---
    private fun adjacentKey(effect: EffectKind, jobId: String): String = "${effect.name}:$jobId"

    private fun clearAdjacentPhotos() {
        retentionEpoch++
        adjacentEpoch++
        prefetchWorkers.toList().forEach { it.cancel() }
        prefetchJob = null
        adjacentPhotos.clear()
    }

    private fun retainPhoto(photo: EffectPagePhoto, epoch: Int) {
        if (activeMode == EffectStageMode.STATIC || photo.kind != kind) {
            photo.close()
            return
        }
        val neighbours = EffectPhotoNavigation.uniqueNeighbors(host.currentJobs(), activeJobId, currentScope)
        val available = Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory() + Runtime.getRuntime().freeMemory()
        if (epoch == retentionEpoch && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            available >= 24L * 1024 * 1024 &&
            photo.record.id != activeJobId &&
            photo.record.id != incomingId &&
            neighbours.any { it == photo.record }
        ) {
            adjacentPhotos.retain(neighbours.map { adjacentKey(photo.kind, it.id) }.toSet())
            adjacentPhotos.put(adjacentKey(photo.kind, photo.record.id), photo)
        } else {
            photo.close()
        }
    }

    private fun preloadAdjacentPhotos() {
        if (activeMode == EffectStageMode.STATIC) return
        val current = activeJobId ?: return
        val preloadKind = kind
        val neighbours = EffectPhotoNavigation.uniqueNeighbors(host.currentJobs(), current, currentScope)
        if (neighbours.isEmpty()) {
            adjacentPhotos.clear()
            return
        }
        adjacentPhotos.retain(neighbours.map { adjacentKey(preloadKind, it.id) }.toSet())
        val previous = prefetchWorkers.toList()
        previous.forEach { it.cancel() }
        val epoch = ++adjacentEpoch
        val worker = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                previous.joinAll()
                ensureActive()
                for (record in neighbours) {
                    val cacheKey = adjacentKey(preloadKind, record.id)
                    if (record.id == incomingId || adjacentPhotos.contains(cacheKey)) continue
                    val available = Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory() + Runtime.getRuntime().freeMemory()
                    val edge = EffectPageMotion.prefetchEdge(available)
                    if (edge == 0) break
                    var photo: EffectPagePhoto? = null
                    try {
                        photo = decodePage(preloadKind, record, edge)
                        ensureActive()
                        if (epoch == adjacentEpoch && activeMode.effectKind() == preloadKind && activeJobId == current &&
                            record.id != incomingId && !adjacentPhotos.contains(cacheKey)
                        ) {
                            adjacentPhotos.put(cacheKey, photo)
                            photo = null
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    } catch (_: OutOfMemoryError) {
                        break
                    } finally {
                        photo?.close()
                    }
                }
            } finally {
                prefetchWorkers.remove(coroutineContext[Job])
            }
        }
        prefetchJob = worker
        prefetchWorkers.add(worker)
        worker.start()
    }

    private suspend fun decodePage(pageKind: EffectKind, record: ExportJob, edge: Int): EffectPagePhoto {
        val corrId = EffectCorrelation.next()
        var output: Bitmap? = null
        var input: Bitmap? = null
        var motionFile: File? = null
        try {
            val composition = EffectSourceComposition.from(record)
            val readout = withContext(Dispatchers.IO) {
                EffectCameraReadout.read(activity.contentResolver, record.originalUri, record.photoMetadata)
            }
            withContext(Dispatchers.IO) {
                output = decode(requireNotNull(record.mediaUri), edge, corrId, allowRawFallback = false, sourceRecord = record)
            }
            if (pageKind == EffectKind.OPTICAL_LEAK) {
                withContext(Dispatchers.IO) {
                    val raw = decode(requireNotNull(record.originalUri), edge, corrId, sourceRecord = record)
                    try {
                        input = composition?.apply(raw) { ensureActive() } ?: raw
                        if (input !== raw) raw.recycle()
                    } catch (t: Throwable) {
                        raw.recycle()
                        throw t
                    }
                }
                withContext(Dispatchers.IO) {
                    motionFile = EffectMotionInput.prepare(activity, record.originalUri, corrId) { ensureActive() }
                }
            } else {
                input = output
            }
            currentCoroutineContext().ensureActive()
            return EffectPagePhoto(pageKind, record, requireNotNull(input), requireNotNull(output), composition, readout, motionFile, corrId).also {
                input = null
                output = null
                motionFile = null
            }
        } finally {
            motionFile?.delete()
            input?.takeUnless { it.isRecycled }?.recycle()
            if (output !== input) output?.takeUnless { it.isRecycled }?.recycle()
        }
    }

    private fun canDragPage(): Boolean =
        activeMode != EffectStageMode.STATIC &&
            preview?.isFrameReady() == true &&
            pairPermissionSource == null &&
            !pageCommitPending &&
            !working &&
            !exportChecking &&
            pageAnimator == null &&
            !pageRequested &&
            loadJob?.isActive != true &&
            selectionJob?.isActive != true

    private fun dragPage(dx: Float) {
        if (!draggingPage) {
            if (!canDragPage()) return
            val jobs = host.currentJobs()
            val neighbors = listOf(-1, 1).mapNotNull { d ->
                EffectPhotoNavigation.neighborInScope(jobs, activeJobId, d, currentScope)?.let { d to it }
            }.toMap()
            if (neighbors.isEmpty()) return
            draggingPage = true
            stopPreviewAudio()
            preview?.reset()
            applyControlsState()
            gestureNeighbours = neighbors
        }
        pageDrag = dx
        val direction = if (dx < 0) 1 else -1
        val next = gestureNeighbours[direction]
        if (pageDirection != direction || incomingId != next?.id) {
            discardIncoming()
            pageDirection = direction
            if (next != null) prepareIncoming(next)
        }
        applyPageDrag()
    }

    private fun pageWidth(): Float =
        (if (kind == EffectKind.LIGHT_TABLE) preview?.width?.takeIf { it > 0 } ?: stage.width else stage.width)
            .toFloat().coerceAtLeast(1f)

    private fun applyPageDrag() {
        val width = pageWidth()
        val offset = EffectPageMotion.dragOffset(pageDrag, width, incomingId != null)
        movePage(offset, width)
    }

    private fun movePage(offset: Float, width: Float) {
        if (kind == EffectKind.LIGHT_TABLE) {
            preview?.translationX = 0f
            preview?.slideFilm(offset / width.coerceAtLeast(1f), pageDirection)
        } else {
            preview?.translationX = offset
            incomingPreview?.translationX = offset + pageDirection * width
        }
        displayedPageOffset = offset
    }

    private fun prepareIncoming(record: ExportJob) {
        incomingId = record.id
        val epoch = pageEpoch
        val expectedKind = kind
        val predecessors = pageWorkers.toList()
        val worker = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                predecessors.joinAll()
                ensureActive()
                val cached = adjacentPhotos.take(adjacentKey(expectedKind, record.id)) { it.record == record && it.kind == expectedKind }
                val speculative = prefetchWorkers.toList()
                speculative.forEach { it.cancel() }
                prefetchJob = null
                val photo = cached ?: run {
                    speculative.joinAll()
                    ensureActive()
                    val avail = Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory() + Runtime.getRuntime().freeMemory()
                    decodePage(expectedKind, record, EffectPageMotion.decodeEdge(avail))
                }
                if (epoch != pageEpoch || activeMode.effectKind() != expectedKind) {
                    photo.close()
                    return@launch
                }
                incomingPhoto = photo
                if (expectedKind == EffectKind.LIGHT_TABLE) {
                    preview?.prepareFilm(photo.output) {
                        if (epoch == pageEpoch && incomingPhoto === photo) {
                            incomingReady = true
                            if (pageRequested) settlePage(true) else if (draggingPage) applyPageDrag()
                        }
                    }
                } else {
                    val view = EffectPreview(
                        host = previewHost,
                        a = photo.input,
                        b = photo.output,
                        readout = photo.readout,
                        autoPlay = false,
                        motionFile = photo.motionFile,
                        composition = photo.composition,
                        diagnosticCorrelationId = photo.correlationId,
                    ) { rendered ->
                        if (epoch == pageEpoch && incomingPreview === rendered) {
                            incomingReady = true
                            if (pageRequested) settlePage(true) else if (draggingPage) applyPageDrag()
                        }
                    }
                    incomingPreview = view
                    view.setZOrderMediaOverlay(true)
                    view.translationX = stage.width.toFloat() * pageDirection
                    stage.addView(view, pageLayout(photo.output))
                    if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (epoch == pageEpoch) failedPage()
            } catch (_: OutOfMemoryError) {
                if (epoch == pageEpoch) failedPage()
            } finally {
                pageWorkers.remove(coroutineContext[Job])
            }
        }
        pageLoad = worker
        pageWorkers.add(worker)
        worker.start()
    }

    private fun failedPage() {
        val interrupted = pageAnimator
        pageAnimator = null
        interrupted?.cancel()
        pageRequested = false
        draggingPage = false
        preview?.restoreCurrentFrame()
        status.visibility = View.GONE
        Toast.makeText(
            activity,
            t("无法读取这张照片，请在导出记录中重新选择照片。", "Cannot load this photo. Select it again from its export record."),
            Toast.LENGTH_SHORT,
        ).show()
        settlePage(false)
    }

    private fun releasePage(allowCommit: Boolean, velocityX: Float = 0f, velocityY: Float = 0f) {
        if (!draggingPage) return
        draggingPage = false
        val commit = allowCommit && incomingId != null && EffectPageMotion.shouldCommit(
            pageDrag,
            pageWidth(),
            dp(64).toFloat(),
            velocityX,
            velocityY,
            dp(600).toFloat(),
            dp(16).toFloat(),
        )
        pageRequested = commit
        if (!(commit && !incomingReady)) settlePage(commit)
    }

    private fun settlePage(commit: Boolean) {
        if (pageAnimator != null) return
        if (commit && (!incomingReady || incomingPhoto == null || (kind != EffectKind.LIGHT_TABLE && incomingPreview == null))) return
        val width = pageWidth()
        if (preview == null) return
        val from = displayedPageOffset
        val target = if (commit) -pageDirection * width else 0f
        val epoch = pageEpoch
        val animator = ValueAnimator.ofFloat(from, target)
        pageAnimator = animator
        animator.duration = 220L
        animator.interpolator = DecelerateInterpolator()
        animator.addUpdateListener { movePage(it.animatedValue as Float, width) }
        animator.addListener(object : AnimatorListenerAdapter() {
            private var animCancelled = false
            override fun onAnimationCancel(animation: Animator) { animCancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (pageAnimator !== animator) return
                pageAnimator = null
                if (animCancelled || epoch != pageEpoch) return
                if (commit) commitPage()
                else {
                    movePage(0f, width)
                    discardIncoming()
                    pageRequested = false
                    applyControlsState()
                    preloadAdjacentPhotos()
                }
            }
        })
        animator.start()
    }

    private fun commitPage() {
        val photo = incomingPhoto ?: return
        val lightTable = kind == EffectKind.LIGHT_TABLE
        val nextPreview = if (lightTable) preview else incomingPreview
        if (nextPreview == null) return
        stage.haptic(Haptic.DETENT)
        stopPreviewAudio()
        if (!lightTable) preview?.let { it.onPause(); stage.removeView(it) }
        val oldSource = source
        val oldResult = result
        val oldMotion = sourceMotionFile
        val oldRecord = currentRecord?.takeIf {
            !sourceTemporary && !resultTemporary && it.originalUri == sourceUri && it.mediaUri == resultUri
        }
        val departed = if (oldRecord != null && oldSource != null && oldResult != null) {
            EffectPagePhoto(kind, oldRecord, oldSource, oldResult, sourceComposition, cameraReadout, oldMotion, correlationId)
        } else null
        val retainEpoch = retentionEpoch
        val commitEpoch = pageEpoch
        correlationId = photo.correlationId
        if (lightTable) nextPreview.useDiagnosticPage(correlationId)
        currentRecord = photo.record
        loadedMotionJobId = photo.record.id
        source = photo.input
        result = photo.output
        sourceComposition = photo.composition
        cameraReadout = photo.readout
        sourceMotionFile = photo.motionFile
        activeJobId = photo.record.id
        sourceUri = photo.record.originalUri
        resultUri = photo.record.mediaUri
        recordSourceUri = sourceUri
        recordResultUri = resultUri
        sourceTemporary = false
        resultTemporary = false
        preview = nextPreview
        preview?.translationX = 0f
        incomingPhoto = null
        incomingPreview = null
        incomingId = null
        incomingReady = false
        pageRequested = false
        pageDrag = 0f
        val disposeOld = {
            oldMotion?.delete()
            oldSource?.takeUnless { it.isRecycled }?.recycle()
            if (oldResult !== oldSource) oldResult?.takeUnless { it.isRecycled }?.recycle()
            Unit
        }
        pendingRetirements.add(disposeOld)
        val releaseOld = {
            activity.runOnUiThread {
                if (pendingRetirements.remove(disposeOld)) {
                    if (departed != null) retainPhoto(departed, retainEpoch) else disposeOld()
                }
                if (preview === nextPreview && !activity.isDestroyed) {
                    pageCommitPending = false
                    if (commitEpoch == pageEpoch && loadJob?.isActive != true) {
                        applyControlsState()
                        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            preloadAdjacentPhotos()
                        }
                        // V3 active swipe in motion mode plays target effect.
                        if (activeMode != EffectStageMode.STATIC) nextPreview.replay()
                    }
                }
            }
            Unit
        }
        displayedPageOffset = 0f
        pageCommitPending = lightTable
        status.text = ""
        status.visibility = View.GONE
        updatePairControl()
        applyControlsState()
        host.onPhotoNavigated(photo.record, userInitiated = false)
        if (lightTable) nextPreview.replaceFilm(photo.input, photo.output, photo.readout, releaseOld) else releaseOld()
    }

    private fun discardIncoming() {
        pageEpoch++
        pageLoad?.cancel()
        pageLoad = null
        incomingPreview?.let { it.onPause(); stage.removeView(it) }
        incomingPreview = null
        val unused = incomingPhoto
        val retainEpoch = retentionEpoch
        incomingPhoto = null
        incomingReady = false
        incomingId = null
        if (unused != null) {
            val dispose = { unused.close() }
            pendingRetirements.add(dispose)
            val returned = {
                activity.runOnUiThread {
                    if (pendingRetirements.remove(dispose)) retainPhoto(unused, retainEpoch)
                }
                Unit
            }
            if (kind == EffectKind.LIGHT_TABLE) {
                preview?.clearFilmPage(returned) ?: returned()
            } else {
                returned()
            }
        } else if (kind == EffectKind.LIGHT_TABLE) {
            preview?.clearFilmPage()
        }
    }

    private fun cancelPageTransition() {
        holdReplay?.cancel()
        val animator = pageAnimator
        pageAnimator = null
        animator?.cancel()
        discardIncoming()
        preview?.translationX = 0f
        displayedPageOffset = 0f
        draggingPage = false
        pageRequested = false
        pageDrag = 0f
        if (!working && !exportChecking && loadJob?.isActive != true) applyControlsState()
    }

    // --- Missing photo recovery (does NOT prevent switching back to STATIC) ---
    private fun missingCleanResult() = recovery(false, R.string.review_missing_clean, true)
    private fun missing(original: Boolean, reason: Int = if (original) R.string.review_missing_original else R.string.review_missing_output) =
        recovery(original, reason, false)

    private fun recovery(original: Boolean, reason: Int, clean: Boolean) {
        clearMotionPreview(keepLoadJob = true)
        loadJob = null
        applyControlsState()
        status.visibility = View.GONE
        recoveryChooser = !clean
        val lane = LinearLayout(activity).apply {
            tag = "motion-recovery"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(20), dp(16), dp(20))
        }
        if (clean) lane.addView(StillLifeView(activity, StillLifeView.Scene.CLEAN))
        else lane.addView(MissingPhotoPrint(activity), LinearLayout.LayoutParams(dp(200), dp(102)))
        lane.addView(TextView(activity).apply {
            setText(reason)
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Palette.ink)
            setPadding(dp(12), dp(12), dp(12), dp(10))
        })
        if (clean) {
            lane.addView(TextView(activity).apply {
                setText(R.string.review_missing_clean_note)
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Palette.muted)
                setPadding(dp(12), 0, dp(12), dp(12))
            })
        }
        lane.addView(Button(activity).apply {
            tag = "motion-reselect"
            setText(
                when {
                    clean -> R.string.review_back_exports
                    reason == R.string.review_missing_wrong || reason == R.string.review_missing_bad -> R.string.flow_choose_again
                    original -> R.string.review_pick_original
                    else -> R.string.review_pick_output
                },
            )
            textSize = 14f
            isAllCaps = false
            minimumHeight = dp(48)
            setTextColor(Palette.onAccent)
            backgroundTintList = null
            background = sheetSurface(context, Palette.accent)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setOnClickListener {
                haptic()
                if (clean) {
                    // Return cleanly to STATIC mode so finished photo remains viewable.
                    activeTarget?.let { bindTarget(it, EffectStageMode.STATIC, autoPlay = false, userInitiated = true) }
                    host.onModeChanged(EffectStageMode.STATIC)
                } else {
                    try {
                        (if (original) sourcePicker else resultPicker).launch(arrayOf("image/*"))
                    } catch (_: Exception) {
                        missing(original, R.string.review_missing_bad)
                    }
                }
            }
        })
        val scroller = ScrollView(activity).apply {
            isFillViewport = true
            setBackgroundColor(0xe6101010.toInt())
            addView(lane, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        recoveryView = scroller
        stage.addView(scroller, FrameLayout.LayoutParams(-1, -1))
        notifyOverlayState()
    }

    private fun selectPhoto(original: Boolean, uri: Uri) {
        if (activeMode == EffectStageMode.STATIC || activeJobId == null) return
        selectionJob?.cancel()
        loadJob?.cancel()
        stage.findViewWithTag<Button>("motion-reselect")?.isEnabled = false
        val expected = if (original) recordSourceUri else recordResultUri
        status.visibility = View.VISIBLE
        status.text = t("正在保留照片访问权限…", "Remembering photo access…")
        val id = activeJobId
        val flow = correlationId
        val viewfinder = kind == EffectKind.OPTICAL_LEAK
        val epoch = sessionEpoch
        selectionJob = activity.lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                EffectPhotoAccess.select(
                    uri,
                    original,
                    viewfinder,
                    flow,
                    decode = { onSize -> decode(uri.toString(), diagnosticId = flow, allowRawFallback = original, onSize = onSize).recycle() },
                    remember = { info ->
                        val store = ExportQueue.get(activity).store
                        EffectPhotoAccess.remember(activity, store, id, expected, uri, info)
                    },
                )
            }
            if (sessionEpoch != epoch || activeMode == EffectStageMode.STATIC) return@launch
            if (saved == EffectPhotoAccess.Status.DECODE_FAILED) {
                missing(original, R.string.review_missing_bad)
                return@launch
            }
            if (saved == EffectPhotoAccess.Status.INVALID_RESULT) {
                missing(false, R.string.review_missing_wrong)
                return@launch
            }
            if (saved == EffectPhotoAccess.Status.SAVED) {
                if (original) recordSourceUri = uri.toString() else recordResultUri = uri.toString()
            }
            if (original) {
                sourceUri = uri.toString()
                sourceTemporary = saved != EffectPhotoAccess.Status.SAVED
            } else {
                resultUri = uri.toString()
                resultTemporary = saved != EffectPhotoAccess.Status.SAVED
            }
            if (saved != EffectPhotoAccess.Status.SAVED) {
                val warning = when (saved) {
                    EffectPhotoAccess.Status.TEMPORARY_PERMISSION ->
                        t("未能保留权限，照片仅本次可用，重开可能需再选。", "Photo available for this session only: persistent access could not be retained. You may need to select it again.")
                    else ->
                        t("记录更新失败，照片仅本次可用，重开可能需再选。", "Photo available for this session only: the record could not be updated. You may need to select it again.")
                }
                Toast.makeText(activity, warning, Toast.LENGTH_LONG).show()
            }
            loadMotion(refreshLinks = false, autoPlay = true)
        }
    }

    // --- Live pair permission & picker ---
    private fun currentPairAccess(): Int = when {
        EffectMotionPairAccess.hasFullVideoAccess(activity) -> 2
        EffectMotionPairAccess.canQueryVideos(activity) -> 1
        else -> 0
    }

    private fun refreshPairAccessOnResume() {
        if (exportPanel != null || activeMode != EffectStageMode.OPTICAL_LEAK) return
        val access = currentPairAccess()
        val changed = EffectPairPermissionPolicy.shouldReloadAfterAccessChange(
            pairAccessSnapshot,
            access,
            EffectMotionInput.needsPair(sourceUri),
            sourceMotionFile != null,
        )
        pairAccessSnapshot = access
        if (changed && source != null && result != null &&
            !working && !exportChecking && !pageBusy && !pairAssociating &&
            pairPermissionSource == null && loadJob?.isActive != true
        ) {
            clearAdjacentPhotos()
            loadMotion(autoPlay = true)
        }
    }

    private fun requestPairPermissionIfNeeded() {
        if (exportPanel != null || activeMode != EffectStageMode.OPTICAL_LEAK) return
        val image = sourceUri ?: return
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            working || exportChecking || pageBusy || pairAssociating ||
            loadJob?.isActive == true || source == null || result == null
        ) return
        if (!EffectPairPermissionPolicy.shouldRequest(
                true,
                EffectMotionInput.needsPair(image),
                sourceMotionFile != null,
                EffectMotionPairAccess.hasFullVideoAccess(activity),
                pairPermissionAttempts.isNotEmpty(),
                pairPermissionSource != null,
            )
        ) return
        pairPermissionAttempts.add(image)
        pairPermissionSource = image
        pairVideoPermission.launch(EffectMotionPairAccess.requiredPermissions())
    }

    private fun selectPairVideo() {
        if (activeMode != EffectStageMode.OPTICAL_LEAK || working || exportChecking || pageBusy ||
            pairAssociating || pairPermissionSource != null || sourceUri == null
        ) return
        pairPickerSource = sourceUri
        try {
            pairVideoPicker.launch(arrayOf("video/mp4"))
        } catch (_: Exception) {
            pairPickerSource = null
            stage.post { missingPair(mismatch = true) }
        }
    }

    private fun updatePairControl() {
        updateAudioAndPairVisibility()
        if (activeMode == EffectStageMode.OPTICAL_LEAK) {
            stage.post { requestPairPermissionIfNeeded() }
        }
    }

    private fun missingPair(mismatch: Boolean = false): Boolean {
        if (activeMode != EffectStageMode.OPTICAL_LEAK || sourceMotionFile != null || !EffectMotionInput.needsPair(sourceUri)) return false
        val image = sourceUri
        if (!activity.isDestroyed && !activity.isFinishing && pairDialog?.isShowing != true) {
            pairDialog = activity.pairPrompt(image, mismatch) { if (image == sourceUri) selectPairVideo() }
        }
        return true
    }

    // --- Export preflight, progress, execution & result bar ---
    private fun refreshLiveSupport() {
        activity.lifecycleScope.launch {
            livePreflight = runCatching {
                EffectLivePhotoExporter.preflight(activity, correlationId = correlationId)
            }.getOrNull()
            if (activity.isDestroyed) return@launch
            // Never override STATIC disabled state; applyControlsState enforces priority.
            applyControlsState()
        }
    }

    private suspend fun checkLiveExport(corrId: Long, parentCorrId: Long): EffectLivePhotoExporter.Preflight? {
        val check = try {
            EffectLivePhotoExporter.preflight(activity, correlationId = corrId, parentCorrelationId = parentCorrId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (activity.isFinishing || activity.isDestroyed) return null
        livePreflight = check
        applyControlsState()
        if (check == null) {
            showLiveMessage(t("无法检查 Live Photo 支持情况，请重试", "Unable to check Live Photo support. Try again"))
            return null
        }
        if (check.deviceUnsupported) {
            Toast.makeText(
                activity,
                t("当前设备未满足 Live 导出条件，请导出视频。", "This device does not meet the Live export requirements. Export a video instead."),
                Toast.LENGTH_SHORT,
            ).show()
            return null
        }
        if (LivePhotoExportNotice(activity.applicationContext).consumeFirstNotice()) {
            Toast.makeText(
                activity,
                t("部分设备可能不支持。可导出视频，尝试相册的转实况功能。", "Playback may vary. Try video export and gallery conversion if available."),
                Toast.LENGTH_LONG,
            ).show()
        }
        if (check.selection.selectedProfile == null) {
            showLiveMessage(t("暂无可生成的 Live Photo 格式，请导出视频", "No Live Photo format can be generated. Export a video instead"))
            return null
        }
        return check
    }

    private fun beginProgress(live: Boolean): MotionExportPanel {
        clearResult()
        holdReplay?.cancel()
        stopPreviewAudio()
        preview?.reset()
        working = true
        liveExport = live
        pendingLeaveAfterCancel = false
        cancelled.set(false)
        status.visibility = View.GONE
        host.onExportBusyChanged(true)
        applyControlsState()
        val panel = MotionExportPanel(activity, preview, live) { cancelled.set(true) }
        exportPanel = panel
        stage.addView(panel, FrameLayout.LayoutParams(-1, -1))
        notifyOverlayState()
        return panel
    }

    private fun endProgress() {
        val panel = exportPanel ?: return
        exportPanel = null
        stage.removeView(panel)
        working = false
        liveExport = false
        val shouldReload = needsReloadAfterExport
        needsReloadAfterExport = false
        val shouldLeave = pendingLeaveAfterCancel && cancelled.get()
        pendingLeaveAfterCancel = false
        host.onExportBusyChanged(false)
        applyControlsState()
        notifyOverlayState()
        if (shouldLeave && !activity.isDestroyed && !activity.isFinishing) {
            host.onLeaveAfterExportCancel()
            return
        }
        // If user switched effect inside export sheet, recreate EffectPreview so replay & paging match the committed effect.
        if (shouldReload && activeMode != EffectStageMode.STATIC && preview?.effectKind != kind &&
            !activity.isDestroyed && !activity.isFinishing
        ) {
            loadMotion(refreshLinks = false, autoPlay = false)
        }
    }

    private fun clearResult() {
        val bar = resultBar ?: return
        stage.removeCallbacks(removeResult)
        stage.removeView(bar)
        resultBar = null
        touchingResultBar = false
        notifyOverlayState()
    }

    private fun showResult(panel: MotionExportPanel, live: Boolean, open: (() -> Unit)?) {
        if (activity.isDestroyed || activity.isFinishing || panel !== exportPanel || panel.completed) return
        leavePrompt?.dismiss()
        val saved = open != null
        val stopped = !saved && cancelled.get()
        val leaving = stopped && pendingLeaveAfterCancel
        val message = status.text
        panel.finish(saved)
        fun restore() {
            if (activity.isDestroyed || activity.isFinishing || panel !== exportPanel) return
            endProgress()
            if (leaving) return
            val row = LinearLayout(activity).apply {
                tag = "v3-export-result-row"
                gravity = Gravity.CENTER_VERTICAL
                background = sheetSurface(context, Palette.raised)
                setPaddingRelative(dp(14), dp(4), dp(8), dp(4))
                isClickable = true
            }
            row.addView(
                TextView(activity).apply {
                    text = message
                    textSize = 13f
                    setTextColor(Palette.ink)
                    setPaddingRelative(0, dp(8), dp(6), dp(8))
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            if (!stopped) {
                row.addView(
                    Button(activity).apply {
                        tag = "motion-result-action"
                        text = when {
                            !saved -> activity.getString(R.string.flow_retry)
                            live -> ExportV3Text.SYSTEM_GALLERY.text(activity)
                            else -> ExportV3Text.SYSTEM_PLAYER.text(activity)
                        }
                        isAllCaps = false
                        textSize = 13f
                        setTextColor(Palette.accent)
                        setSingleLine(false)
                        minHeight = dp(48)
                        minimumHeight = dp(48)
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        background = null
                        if (saved) {
                            val startIcon = ExportV3Icon(
                                if (live) ExportV3Icon.Kind.ALBUM else ExportV3Icon.Kind.PLAYER,
                                Palette.accent,
                            ).apply { setBounds(0, 0, dp(18), dp(18)) }
                            val endIcon = ExportV3Icon(ExportV3Icon.Kind.OUTGOING, Palette.accent).apply {
                                setBounds(0, 0, dp(13), dp(13))
                            }
                            setCompoundDrawablesRelative(startIcon, null, endIcon, null)
                            compoundDrawablePadding = dp(5)
                        }
                        setOnClickListener {
                            if (resultBar == null || working || pageBusy) return@setOnClickListener
                            clearResult()
                            if (open != null) open() else chooseExport(live)
                        }
                    },
                )
            }
            val bar = ScrollView(activity).apply { addView(row, FrameLayout.LayoutParams(-1, -2)) }
            resultBar = bar
            stage.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            notifyOverlayState()
            if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                scheduleResultTimeout()
                refreshPairAccessOnResume()
                requestPairPermissionIfNeeded()
            }
        }
        if (saved && ValueAnimator.areAnimatorsEnabled()) panel.postDelayed({ restore() }, 320)
        else restore()
    }

    private fun scheduleResultTimeout() {
        val bar = resultBar ?: return
        val hasAction = bar.findViewWithTag<View>("motion-result-action") != null
        val accessibility = activity.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        val timeout = accessibility?.getRecommendedTimeoutMillis(
            if (hasAction) 6500 else 2600,
            android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT or
                android.view.accessibility.AccessibilityManager.FLAG_CONTENT_CONTROLS,
        ) ?: if (hasAction) 6500 else 2600
        stage.removeCallbacks(removeResult)
        stage.postDelayed(removeResult, timeout.toLong())
    }

    private fun startLiveExport(
        exportKind: EffectKind,
        check: EffectLivePhotoExporter.Preflight,
        quality: EffectExportQuality,
        correlationId: Long,
        parentCorrelationId: Long,
        motionFile: File?,
    ) {
        if (working) return
        val panel = beginProgress(true)
        var viewSaved: (() -> Unit)? = null
        val motionAudio = EffectOriginalAudioPreference.source(exportKind, liveOriginalAudioEnabled, motionFile)
        val boundOriginal = sourceUri
        val boundEdited = requireNotNull(resultUri)
        val boundRecord = currentRecord
        val boundComposition = sourceComposition
        val boundReadout = cameraReadout
        activity.lifecycleScope.launch {
            var report: EffectExportReport? = null
            var motion: EffectMotionSource? = null
            try {
                val captureMetadata = withContext(Dispatchers.IO) {
                    EffectCaptureMetadata.read(activity.contentResolver, boundRecord?.photoMetadata, boundOriginal, boundEdited)
                }
                withContext(Dispatchers.IO) {
                    motion = openExportMotion(exportKind, motionFile, boundComposition)
                }
                val saved = EffectLivePhotoExporter.export(
                    activity.applicationContext,
                    exportKind,
                    check,
                    loadImages = { limit ->
                        load(
                            activity,
                            exportKind,
                            boundOriginal,
                            boundEdited,
                            quality,
                            live = true,
                            composition = boundComposition,
                            correlationId = correlationId,
                            parentCorrelationId = parentCorrelationId,
                            sourceRecord = boundRecord,
                            maxLongEdge = limit,
                        ) { cancelled.get() || !isActive }
                    },
                    slow = selectedSlow,
                    cancelled = { cancelled.get() },
                    onProgress = { p -> activity.runOnUiThread { if (!activity.isDestroyed && panel === exportPanel) panel.update(p) } },
                    quality = quality,
                    onResolution = { report = it },
                    readout = boundReadout,
                    motionSource = motion,
                    motionAudioFile = motionAudio,
                    photoMetadata = captureMetadata,
                    correlationId = correlationId,
                    parentCorrelationId = parentCorrelationId,
                )
                if (!isActive || activity.isDestroyed || activity.isFinishing) return@launch
                status.text = t("Live Photo 已保存，请在相册确认播放效果", "Live Photo saved. Check playback in your gallery") + resolutionMessage(report)
                if (activity.hasWindowFocus()) stage.haptic(Haptic.CONFIRM)
                viewSaved = {
                    saved.publishedUris.firstOrNull()?.let { uri ->
                        runCatching {
                            activity.startActivity(
                                Intent(Intent.ACTION_VIEW)
                                    .setDataAndType(uri, "image/jpeg")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    .apply { saved.selection?.environment?.galleryPackage?.let { setPackage(it) } },
                            )
                        }.onFailure {
                            showLiveMessage(t("请打开系统相册查看", "Open your gallery to view it"))
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (!isActive) throw e
                status.text = t("已取消导出", "Export cancelled")
            } catch (_: EffectMotionExportException) {
                status.text = t("原 Live 视频解码失败，未保存，请重试", "Original Live video could not be decoded. Nothing was saved; please retry")
            } catch (_: OutOfMemoryError) {
                status.text = t("内存不足，请选择较低清晰度后重试", "Not enough memory. Choose a lower quality and retry")
            } catch (_: Exception) {
                status.text = if (cancelled.get()) t("已取消导出", "Export cancelled")
                else t("Live Photo 导出失败，请重试或导出视频", "Live Photo export failed. Retry or export a video")
            } finally {
                withContext(NonCancellable) { withContext(Dispatchers.IO) { motion?.close() } }
                showResult(panel, true, viewSaved)
            }
        }
    }

    private fun startVideoExport(
        exportKind: EffectKind,
        quality: EffectExportQuality,
        correlationId: Long,
        parentCorrelationId: Long,
        motionFile: File?,
    ) {
        val slow = selectedSlow
        if (working) return
        val panel = beginProgress(false)
        var viewSaved: (() -> Unit)? = null
        val motionAudio = EffectOriginalAudioPreference.source(exportKind, liveOriginalAudioEnabled, motionFile)
        val boundOriginal = sourceUri
        val boundEdited = requireNotNull(resultUri)
        val boundRecord = currentRecord
        val boundComposition = sourceComposition
        val boundReadout = cameraReadout
        activity.lifecycleScope.launch {
            val images = EffectExportImages()
            var report: EffectExportReport? = null
            var motion: EffectMotionSource? = null
            try {
                val uri = withContext(Dispatchers.IO) {
                    images.load(
                        activity,
                        exportKind,
                        boundOriginal,
                        boundEdited,
                        quality,
                        composition = boundComposition,
                        correlationId = correlationId,
                        parentCorrelationId = parentCorrelationId,
                        sourceRecord = boundRecord,
                    ) { cancelled.get() || !isActive }
                    motion = openExportMotion(exportKind, motionFile, boundComposition)
                    EffectVideoExporter.export(
                        activity.applicationContext,
                        exportKind,
                        images.source,
                        images.result,
                        { p -> activity.runOnUiThread { if (!activity.isDestroyed && panel === exportPanel) panel.update(p) } },
                        { cancelled.get() || !isActive },
                        slow = slow,
                        quality = quality,
                        requestedSize = images.requested,
                        onResolution = { report = it },
                        readout = boundReadout,
                        motionSource = motion,
                        motionAudioFile = motionAudio,
                        correlationId = correlationId,
                        parentCorrelationId = parentCorrelationId,
                        sizeLimit = images.sizeLimit,
                    )
                }
                if (!isActive || activity.isDestroyed || activity.isFinishing) return@launch
                status.text = t("视频已保存到相册", "Video saved to gallery") + resolutionMessage(report)
                if (activity.hasWindowFocus()) stage.haptic(Haptic.CONFIRM)
                viewSaved = {
                    runCatching {
                        activity.startActivity(
                            Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri, "video/mp4")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        )
                    }.onFailure {
                        Toast.makeText(activity, t("没有可播放视频的应用", "No video player available"), Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: CancellationException) {
                if (!isActive) throw e
                status.text = t("已取消导出", "Export cancelled")
            } catch (_: EffectMotionExportException) {
                status.text = t("原 Live 视频解码失败，未保存，请重试", "Original Live video could not be decoded. Nothing was saved; please retry")
            } catch (_: OutOfMemoryError) {
                status.text = t("内存不足，请选择较低清晰度后重试", "Not enough memory. Choose a lower quality and retry")
            } catch (_: Exception) {
                status.text = if (cancelled.get()) t("已取消导出", "Export cancelled")
                else t("视频导出失败，请重试", "Video export failed. Try again")
            } finally {
                withContext(NonCancellable) { withContext(Dispatchers.IO) { motion?.close() } }
                images.close()
                showResult(panel, false, viewSaved)
            }
        }
    }

    private fun openExportMotion(
        exportKind: EffectKind,
        file: File?,
        composition: EffectSourceComposition?,
    ): EffectMotionSource? {
        if (exportKind != EffectKind.OPTICAL_LEAK || file == null) return null
        return try {
            EffectMotionSource(file, composition)
        } catch (e: Exception) {
            throw EffectMotionExportException(e)
        }
    }

    private fun resolutionMessage(report: EffectExportReport?): String {
        if (report == null) return ""
        return "\n${report.actual.width} × ${report.actual.height}"
    }

    private fun showLiveMessage(message: String) {
        if (activity.isDestroyed || activity.isFinishing) return
        liveMessageDialog?.dismiss()
        liveMessageDialog = AlertDialog.Builder(activity)
            .setMessage(message)
            .setPositiveButton(t("完成", "Done"), null)
            .setOnDismissListener { liveMessageDialog = null }
            .show()
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun t(cn: String, en: String): String {
        val language = L10n.language(activity)
        if (language.startsWith("zh")) return cn
        val labels = mapOf(
            "Loading photo…" to ("写真を読み込み中…" to "사진 불러오는 중…"),
            "Video saved to gallery" to ("動画を保存しました" to "동영상을 갤러리에 저장했습니다"),
            "Export cancelled" to ("書き出しを中止しました" to "내보내기를 취소했습니다"),
            "Video export failed. Try again" to ("動画を書き出せませんでした。再試行してください" to "동영상을 내보내지 못했습니다. 다시 시도하세요"),
            "Done" to ("完了" to "완료"),
            "Keep exporting" to ("書き出しを続ける" to "계속 내보내기"),
            "Leave" to ("戻る" to "나가기"),
            "Cancel export and return?" to ("書き出しを中止して戻りますか？" to "내보내기를 취소하고 돌아갈까요?"),
            "Unable to check Live Photo support. Try again" to ("Live Photoの対応状況を確認できませんでした。再試行してください" to "Live Photo 지원 여부를 확인하지 못했습니다. 다시 시도하세요"),
            "No Live Photo format can be generated. Export a video instead" to ("生成できるLive Photo形式がありません。動画を書き出してください" to "생성할 수 있는 Live Photo 형식이 없습니다. 동영상으로 내보내세요"),
            "Live Photo saved. Check playback in your gallery" to ("Live Photoを保存しました。ギャラリーで再生を確認してください" to "Live Photo를 저장했습니다. 갤러리에서 재생을 확인하세요"),
            "Open your gallery to view it" to ("ギャラリーを開いて確認してください" to "갤러리를 열어 확인하세요"),
            "Live Photo export failed. Retry or export a video" to ("Live Photoを書き出せませんでした。再試行してください" to "Live Photo 내보내기에 실패했습니다. 다시 시도하세요"),
            "This device could not display the effect" to ("この端末では効果を表示できません" to "이 기기에서 효과를 표시할 수 없습니다"),
            "No video player available" to ("動画を再生するアプリがありません" to "동영상 재생 앱이 없습니다"),
        )
        val label = labels[en]
        if (label != null) {
            if (language.startsWith("ja")) return label.first
            if (language.startsWith("ko")) return label.second
        }
        return en
    }
}
