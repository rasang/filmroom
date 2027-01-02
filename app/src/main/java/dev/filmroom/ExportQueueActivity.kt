package dev.filmroom

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import dev.filmroom.border.BorderMemoryAdmission
import dev.filmroom.effects.EffectKind
import dev.filmroom.effects.EffectStageMode
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.export.BackupMediaLink
import dev.filmroom.export.BatchQueueRow
import dev.filmroom.export.ExportFinalPreview
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportJobStore
import dev.filmroom.export.ExportPresentationStore
import dev.filmroom.export.ExportQueue
import dev.filmroom.export.NegativePreviewStore
import dev.filmroom.export.ScanPreviewStore
import dev.filmroom.export.batchRetryable
import dev.filmroom.export.queueRowId
import dev.filmroom.exportui.ExportListImageLoader
import dev.filmroom.exportui.ExportPreviewPane
import dev.filmroom.exportui.ExportPreviewPaneCallbacks
import dev.filmroom.exportui.ExportProjection
import dev.filmroom.exportui.ExportQueueAdapter
import dev.filmroom.exportui.ExportQueueItemCallbacks
import dev.filmroom.exportui.ExportQueueProjector
import dev.filmroom.exportui.ExportResponsiveSpec
import dev.filmroom.exportui.ExportRuntimeFlags
import dev.filmroom.exportui.ExportUiState
import dev.filmroom.exportui.ExportV3Metrics
import dev.filmroom.exportui.isBatchMemberPreviewable
import dev.filmroom.exportui.isSinglePreviewable
import dev.filmroom.i18n.L10n
import dev.filmroom.model.ExportHistoryAction
import dev.filmroom.ui.ArchivedPhotoAccessUi
import dev.filmroom.ui.DuskEmptyState
import dev.filmroom.ui.ExportContourCache
import dev.filmroom.ui.ExportHistoryRemovalController
import dev.filmroom.ui.ExportPanelViews
import dev.filmroom.ui.ExportPreviewSequence
import dev.filmroom.ui.ExportV3Icon
import dev.filmroom.ui.ExportV3Text
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.Haptic
import dev.filmroom.ui.HistoryText
import dev.filmroom.ui.StillLifeView
import dev.filmroom.ui.haptic
import dev.filmroom.ui.presentSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Filmroom Export History & Finished-Photo Preview (A+B V3).
 *
 * Durable task list independent of the editor Activity and its preview engine.
 * - Single persistent 2-child container (`queuePane` + `previewPane`) keeps GL preview attached
 *   across split-pane <-> fullscreen transitions and configuration changes.
 * - Viewport-virtualized RecyclerView for both main cards and expanded 3-column batch grids.
 * - All generation, encoding, audio, EXIF, color space, MediaStore publishing, archive relink,
 *   deletion consent, and background queue scheduling remain unchanged.
 */
class ExportQueueActivity : ComponentActivity() {
    private var renderedLanguage = "zh"
    private lateinit var archivedPhotoAccess: ArchivedPhotoAccessUi
    @Volatile private var archiveRelinkStore: ExportJobStore? = null

    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(L10n.wrap(base))
    }

    companion object {
        const val EXTRA_JOB_ID = "export_job_id"
        // Presentation memory only; never part of durable export state or image data.
        private val seenIntro = android.util.LruCache<String, Boolean>(256)
        private val previewSequences = android.util.LruCache<String, ExportPreviewSequence>(256)
    }

    private val ink = FilmroomPalette.ink
    private val muted = FilmroomPalette.muted
    private val accent = FilmroomPalette.accent

    private val stockNames: Map<String, String> by lazy {
        runCatching {
            val profiles = org.json.JSONObject(
                assets.open("engine-data/profile_catalog.json").bufferedReader().use { it.readText() },
            ).getJSONArray("profiles")
            (0 until profiles.length()).associate {
                profiles.getJSONObject(it).let { p -> p.getString("id") to p.getString("name") }
            }
        }.getOrDefault(emptyMap())
    }

    // Preserved reflection / host-test hooks
    private var queue: ExportQueue? = null
    private val historyFlow = ExportHistoryRemovalController(this) { queue?.jobs?.value?.let(::render) }
    internal var previewSequenceEnabled = true
    internal var previewClock: () -> Long = { SystemClock.elapsedRealtime() }
    internal var previewWallClock: () -> Long = { System.currentTimeMillis() }
    private var foregroundSince = Long.MAX_VALUE
    internal var thumbnailDecoder: suspend (File) -> Bitmap? = { decodeThumbnail(it) }
    internal var savedThumbnailDecoder: suspend (String) -> Bitmap? = { uri ->
        BorderMemoryAdmission.withBudget(
            ExportFinalPreview.WORKING_BYTES,
            { NativeWorkReservations.snapshot(this) },
        ) { ExportFinalPreview.decode(this, uri) }
    }
    private var readRetryDelay = 2_000L

    // Observable V3 instrumentation & test helpers
    internal val metrics = ExportV3Metrics()
    private lateinit var imageLoader: ExportListImageLoader
    private lateinit var rootContainer: SplitOrFullscreenContainer
    private lateinit var queuePane: LinearLayout
    private lateinit var headerBar: LinearLayout
    private lateinit var clearHistory: Button
    private lateinit var summary: TextView
    private lateinit var listHost: FrameLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var listLayoutManager: LinearLayoutManager
    internal lateinit var queueAdapter: ExportQueueAdapter
        private set
    private lateinit var placeholder: FrameLayout
    internal lateinit var previewPane: ExportPreviewPane
        private set

    internal var uiState: ExportUiState = ExportUiState()
        private set
    private var responsive: ExportResponsiveSpec = ExportResponsiveSpec.compute(412, 800, 1f)
    private var verticalHingeBoundsPx: Rect? = null
    private var insetLeft = 0
    private var insetTop = 0
    private var insetRight = 0
    private var insetBottom = 0

    // Runtime transient flags (never written into ExportJobStore)
    private var receiving = emptySet<String>()
    private val busySingleIds = mutableSetOf<String>()
    private val busyBatches = mutableSetOf<String>()
    private val archivedOpenPendingIds = mutableSetOf<String>()
    internal fun isArchivedOpenPending(jobId: String): Boolean = jobId in archivedOpenPendingIds
    private val presentingCompletionIds = mutableSetOf<String>()
    private val archivedUnavailableIds = mutableSetOf<String>()
    private val singleProgressOverrides = mutableMapOf<String, Triple<Int, Int?, String>>()
    private var renderedJobs: List<ExportJob> = emptyList()
    private var pendingCoalescedJobs: List<ExportJob>? = null
    private var pendingRenderAfterExport = false
    private var currentProjection: ExportProjection? = null
    private val projectionSeq = AtomicLong(0L)
    private var appliedProjectionVersion = 0L
    private var projectionTask: Job? = null
    private var progressCoalesceJob: Job? = null
    private var pendingAutoPlay = false
    private var pendingUserInitiated = false
    private var focusId: String? = null
    private var restoreAnchorPending = false
    private var activeSheetDialog: AlertDialog? = null
    private var lastOpenedUri: String? = null
    private var openedAt = 0L
    private var loading: Job? = null

    private fun isRepeatOpen(uri: String?): Boolean =
        uri != null && uri == lastOpenedUri &&
            SystemClock.elapsedRealtime() - openedAt < android.view.ViewConfiguration.getDoubleTapTimeout()

    private fun presentationAttempt(id: String): String =
        queue?.store?.directory(id)?.let { ScanPreviewStore.token(it) } ?: "legacy"

    private fun pendingPresentation(id: String): Boolean =
        ExportPresentationStore.pending(this, id, presentationAttempt(id))

    private fun rememberPresentation(id: String, active: Boolean) =
        ExportPresentationStore.remember(this, id, presentationAttempt(id), active)

    private val acknowledging = mutableSetOf<String>()
    private val completionDrawObserver = ViewTreeObserver.OnDrawListener {
        // Only acknowledge when RESUMED, focused, and the list itself is genuinely visible (not hidden by fullscreen preview!).
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            hasWindowFocus() &&
            !uiState.fullscreen &&
            ::queuePane.isInitialized &&
            queuePane.visibility == View.VISIBLE &&
            recyclerView.isShown
        ) {
            val viewport = Rect()
            if (!recyclerView.getGlobalVisibleRect(viewport)) return@OnDrawListener
            val displayed = queueAdapter.collectVisibleCompletions(viewport, dp(16))
                .filter { it.id !in acknowledging }
            if (displayed.isNotEmpty()) {
                acknowledging.addAll(displayed.map { it.id })
                recyclerView.post {
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { queue?.store?.markCompletionsViewed(displayed) }
                            readRetryDelay = 2_000L
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Exception) {
                            val wait = readRetryDelay
                            readRetryDelay = (readRetryDelay * 2).coerceAtMost(30_000L)
                            delay(wait)
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                hasWindowFocus() &&
                                !uiState.fullscreen
                            ) {
                                recyclerView.invalidate()
                            }
                        } finally {
                            acknowledging.removeAll(displayed.map { it.id }.toSet())
                        }
                    }
                }
            }
        }
    }

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).roundToInt()

    private fun label(value: String, size: Float = 16f) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(ink)
        includeFontPadding = false
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun surface(color: Int, radius: Int = 14) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 14f
        setTextColor(if (primary) FilmroomPalette.onAccent else muted)
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = dp(64)
        minimumWidth = dp(64)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        includeFontPadding = false
        stateListAnimator = null
        setBackgroundTintList(null)
        background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(35, 255, 255, 255)),
            surface(if (primary) ink else Color.TRANSPARENT, 8),
            null,
        )
        setOnClickListener { action() }
    }

    /**
     * Persistent 2-child container: holds `queuePane` (child 0) and `previewPane` (child 1).
     * Switching between list / split-pane / fullscreen changes visibility and measured bounds ONLY —
     * `previewPane` is NEVER detached from the view tree, preventing GL surface teardown/flicker.
     */
    private inner class SplitOrFullscreenContainer(context: android.content.Context) : ViewGroup(context) {
        private var currentBgColor = FilmroomPalette.background

        init {
            setBackgroundColor(currentBgColor)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val totalW = MeasureSpec.getSize(widthMeasureSpec)
            val totalH = MeasureSpec.getSize(heightMeasureSpec)
            val availW = (totalW - paddingLeft - paddingRight).coerceAtLeast(0)
            val availH = (totalH - paddingTop - paddingBottom).coerceAtLeast(0)

            recomputeResponsiveIfNeeded(availW, availH)

            val showFullscreen = uiState.fullscreen && currentProjection?.previewTarget?.isReady == true
            val showSplit = !showFullscreen && responsive.split && renderedJobs.isNotEmpty()
            val targetBg = if (showFullscreen) 0xff0e0e0e.toInt() else FilmroomPalette.background
            if (currentBgColor != targetBg) {
                currentBgColor = targetBg
                setBackgroundColor(targetBg)
            }

            if (showFullscreen) {
                queuePane.visibility = View.GONE
                previewPane.visibility = View.VISIBLE
                previewPane.measure(
                    MeasureSpec.makeMeasureSpec(availW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(availH, MeasureSpec.EXACTLY),
                )
            } else if (showSplit) {
                queuePane.visibility = View.VISIBLE
                previewPane.visibility = View.VISIBLE
                val leftW = dp(responsive.leftPaneWidthDp).coerceIn(0, availW)
                val gapW = dp(responsive.hingeGapDp).coerceAtLeast(0)
                val rightW = (availW - leftW - gapW).coerceAtLeast(0)
                queuePane.measure(
                    MeasureSpec.makeMeasureSpec(leftW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(availH, MeasureSpec.EXACTLY),
                )
                previewPane.measure(
                    MeasureSpec.makeMeasureSpec(rightW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(availH, MeasureSpec.EXACTLY),
                )
            } else {
                queuePane.visibility = View.VISIBLE
                previewPane.visibility = View.GONE
                queuePane.measure(
                    MeasureSpec.makeMeasureSpec(availW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(availH, MeasureSpec.EXACTLY),
                )
            }
            setMeasuredDimension(totalW, totalH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val left = paddingLeft
            val top = paddingTop
            val availH = (b - t - paddingTop - paddingBottom).coerceAtLeast(0)

            if (queuePane.visibility == View.VISIBLE && previewPane.visibility == View.VISIBLE) {
                val leftW = queuePane.measuredWidth
                val rightW = previewPane.measuredWidth
                val gapW = dp(responsive.hingeGapDp).coerceAtLeast(0)
                if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                    previewPane.layout(left, top, left + rightW, top + availH)
                    queuePane.layout(left + rightW + gapW, top, left + rightW + gapW + leftW, top + availH)
                } else {
                    queuePane.layout(left, top, left + leftW, top + availH)
                    previewPane.layout(left + leftW + gapW, top, left + leftW + gapW + rightW, top + availH)
                }
            } else if (previewPane.visibility == View.VISIBLE) {
                previewPane.layout(left, top, left + previewPane.measuredWidth, top + availH)
            } else if (queuePane.visibility == View.VISIBLE) {
                queuePane.layout(left, top, left + queuePane.measuredWidth, top + availH)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        archivedPhotoAccess = ArchivedPhotoAccessUi(
            this,
            onPermissionResult = { _, _ -> refreshArchivedPhotos() },
            onRelink = { id, uri ->
                val success = withContext(Dispatchers.IO) {
                    val store = ExportQueue.get(this@ExportQueueActivity).store.also { archiveRelinkStore = it }
                    val job = store.get(id)?.takeIf { it.archivedHistory }
                    if (job == null || !BackupMediaLink.selectedMatches(this@ExportQueueActivity, job, uri)) false
                    else BackupMediaLink.selectedName(this@ExportQueueActivity, uri)?.let { name ->
                        store.relinkArchivedPhoto(id, job.mediaUri, uri.toString(), name)
                    } ?: false
                }
                if (success) refreshArchivedPhotos()
                success
            },
            isLinked = { id, uri ->
                archiveRelinkStore?.get(id)?.let { it.archivedHistory && it.mediaUri == uri.toString() } == true
            },
            destination = { id ->
                withContext(Dispatchers.IO) {
                    ExportQueue.get(applicationContext).store.get(id)?.takeIf { it.archivedHistory }?.let { record ->
                        val date = java.text.DateFormat.getDateInstance(
                            java.text.DateFormat.MEDIUM,
                            java.util.Locale.forLanguageTag(L10n.language(this@ExportQueueActivity)),
                        ).format(java.util.Date(record.exportMillis ?: record.createdAt))
                        "$date · " + (stockNames[record.parameters.filmStock] ?: record.parameters.filmStock)
                    }
                }
            },
        )
        historyFlow.restore(savedInstanceState)
        renderedLanguage = L10n.language(this)
        savedInstanceState?.getStringArrayList("previewIntros")?.forEach { seenIntro.put(it, true) }
        uiState = ExportUiState.restore(savedInstanceState)
        focusId = savedInstanceState?.getString("focus") ?: intent.getStringExtra(EXTRA_JOB_ID)
        restoreAnchorPending = uiState.anchorKey != null

        val cfg = resources.configuration
        responsive = ExportResponsiveSpec.compute(
            availableWidthDp = cfg.screenWidthDp.coerceAtLeast(320),
            availableHeightDp = cfg.screenHeightDp.coerceAtLeast(480),
            fontScale = cfg.fontScale,
            density = resources.displayMetrics.density,
        )

        imageLoader = ExportListImageLoader(
            context = this,
            scope = lifecycleScope,
            directoryForJob = { id -> queue?.store?.directory(id) },
            fileDecoder = { file -> thumbnailDecoder(file) },
            savedDecoder = { uri -> savedThumbnailDecoder(uri) },
            metrics = metrics,
        )

        // --- Build left queuePane ---
        queuePane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "export-queue-pane"
        }

        headerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
            addView(
                ImageButton(this@ExportQueueActivity).apply {
                    contentDescription = L10n.text(R.string.text_16b38790d59b)
                    setImageResource(R.drawable.ic_back)
                    imageTintList = ColorStateList.valueOf(ink)
                    background = surface(Color.TRANSPARENT)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    setOnClickListener { handleBackNavigation() }
                },
                LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) },
            )
            addView(
                LinearLayout(this@ExportQueueActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(L10n.text(R.string.text_88b41d5ab211), 21f).apply {
                        setTypeface(null, Typeface.BOLD)
                        setPadding(0, 0, 0, 0)
                    })
                    summary = label("", 12f).apply {
                        setTextColor(muted)
                        setPadding(0, dp(2), 0, 0)
                        visibility = View.GONE
                    }
                    addView(summary)
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        clearHistory = button(HistoryText.CLEAR.text(this)) { historyDialog(null) }.apply {
            tag = "history-clear"
            contentDescription = HistoryText.CLEAR_SETTING.text(this@ExportQueueActivity)
            setTextColor(accent)
            setCompoundDrawablesRelative(
                HistoryActionIcon(accent, true).apply { setBounds(0, 0, dp(19), dp(19)) },
                null,
                null,
                null,
            )
            compoundDrawablePadding = dp(6)
        }
        headerBar.addView(clearHistory, LinearLayout.LayoutParams(-2, dp(48)))
        queuePane.addView(headerBar, LinearLayout.LayoutParams(-1, dp(responsive.headerHeightDp)))

        listLayoutManager = LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        queueAdapter = ExportQueueAdapter(this, lifecycleScope, imageLoader, itemCallbacks).apply {
            this.responsive = this@ExportQueueActivity.responsive
        }
        recyclerView = RecyclerView(this).apply {
            id = R.id.export_queue_scroll
            layoutManager = listLayoutManager
            adapter = queueAdapter
            itemAnimator = null // Avoid full-card blink on frequent progress ticks.
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(24))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        captureAnchor()
                    }
                }
            })
        }

        placeholder = FrameLayout(this).apply {
            setPadding(dp(16), dp(24), dp(16), dp(24))
            addView(
                label(L10n.text(R.string.text_f361f0328380)),
                FrameLayout.LayoutParams(-2, -2, Gravity.CENTER),
            )
        }

        listHost = FrameLayout(this).apply {
            addView(recyclerView, FrameLayout.LayoutParams(-1, -1))
            addView(placeholder, FrameLayout.LayoutParams(-1, -1))
        }
        queuePane.addView(listHost, LinearLayout.LayoutParams(-1, 0, 1f))

        // --- Build shared right/fullscreen previewPane ---
        previewPane = ExportPreviewPane(this, imageLoader, previewCallbacks).apply {
            tag = "export-preview-pane"
            stageController.restoreState(savedInstanceState)
        }

        // --- Mount both in persistent 2-child root ---
        rootContainer = SplitOrFullscreenContainer(this).apply {
            addView(queuePane)
            addView(previewPane)
            setOnApplyWindowInsetsListener { v, insets ->
                insetLeft = insets.systemWindowInsetLeft
                insetTop = insets.systemWindowInsetTop
                insetRight = insets.systemWindowInsetRight
                insetBottom = insets.systemWindowInsetBottom
                v.setPadding(insetLeft, insetTop, insetRight, insetBottom)
                v.requestLayout()
                insets
            }
        }
        setContentView(rootContainer)
        recyclerView.viewTreeObserver.addOnDrawListener(completionDrawObserver)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackNavigation()
                }
            },
        )

        observeFoldableHinge()
        loadQueue()
    }

    private fun observeFoldableHinge() {
        lifecycleScope.launch {
            runCatching {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    WindowInfoTracker.getOrCreate(this@ExportQueueActivity)
                        .windowLayoutInfo(this@ExportQueueActivity)
                        .collect { info ->
                            val verticalFeature = info.displayFeatures
                                .filterIsInstance<FoldingFeature>()
                                .firstOrNull { f ->
                                    f.orientation == FoldingFeature.Orientation.VERTICAL &&
                                        (f.isSeparating || f.state == FoldingFeature.State.HALF_OPENED)
                                }
                            val nextBounds = verticalFeature?.bounds?.let { Rect(it) }
                            if (nextBounds != verticalHingeBoundsPx) {
                                verticalHingeBoundsPx = nextBounds
                                if (::rootContainer.isInitialized) rootContainer.requestLayout()
                            }
                        }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
            }
        }
    }

    private fun handleBackNavigation() {
        if (activeSheetDialog?.isShowing == true) {
            activeSheetDialog?.dismiss()
            activeSheetDialog = null
            return
        }
        if (previewPane.stageController.handleBack()) {
            return
        }
        if (uiState.fullscreen) {
            exitFullscreen()
            return
        }
        exitActivity()
    }

    private fun exitActivity() {
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun exitFullscreen() {
        if (!uiState.fullscreen) return
        if (previewPane.stageController.isExportBusy) {
            previewPane.stageController.handleBack()
            return
        }
        uiState = uiState.copy(
            fullscreen = false,
            mode = if (responsive.split) uiState.mode else EffectStageMode.STATIC,
        )
        pendingAutoPlay = false
        pendingUserInitiated = false
        rootContainer.requestLayout()
        syncPreviewPane()
        if (!responsive.split) {
            recyclerView.post {
                restoreAnchorIfNeeded()
                recyclerView.invalidate()
            }
        }
    }

    private fun recomputeResponsiveIfNeeded(availWPx: Int, availHPx: Int) {
        if (availWPx <= 0 || availHPx <= 0) return
        val density = resources.displayMetrics.density.coerceAtLeast(0.5f)
        val wDp = (availWPx / density).roundToInt()
        val hDp = (availHPx / density).roundToInt()
        val containerLeftPx = if (verticalHingeBoundsPx != null && ::rootContainer.isInitialized) {
            val loc = IntArray(2)
            rootContainer.getLocationInWindow(loc)
            loc[0] + rootContainer.paddingLeft
        } else {
            insetLeft
        }
        val next = ExportResponsiveSpec.compute(
            availableWidthDp = wDp,
            availableHeightDp = hDp,
            fontScale = resources.configuration.fontScale,
            verticalHingeBoundsPx = verticalHingeBoundsPx,
            containerLeftPx = containerLeftPx,
            density = density,
        )
        if (next == responsive) return
        val splitChanged = next.split != responsive.split
        responsive = next
        val adapterLayoutChanged = queueAdapter.updateResponsive(next, dispatchPayload = false)
        post {
            if (isDestroyed) return@post
            val lp = headerBar.layoutParams as LinearLayout.LayoutParams
            val targetH = dp(next.headerHeightDp)
            if (lp.height != targetH) {
                lp.height = targetH
                headerBar.layoutParams = lp
            }
            val padS = dp(next.listPaddingStartDp).coerceAtLeast(dp(8))
            val padE = dp(next.listPaddingEndDp).coerceAtLeast(dp(8))
            headerBar.setPaddingRelative((padS - dp(4)).coerceAtLeast(0), dp(4), padE, dp(4))
            if (adapterLayoutChanged && queueAdapter.itemCount > 0 && !recyclerView.isComputingLayout) {
                queueAdapter.notifyItemRangeChanged(0, queueAdapter.itemCount, ExportQueueAdapter.PAYLOAD_LAYOUT)
            }
            if (splitChanged && renderedJobs.isNotEmpty()) {
                render(renderedJobs)
            } else {
                syncPreviewPane()
            }
        }
    }

    private fun post(block: () -> Unit) {
        if (::rootContainer.isInitialized) rootContainer.post(block)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureAnchor()
        restoreAnchorPending = true
        rootContainer.requestLayout()
        rootContainer.post {
            syncPreviewPane()
            restoreAnchorIfNeeded()
        }
    }

    override fun onResume() {
        lastOpenedUri = null
        foregroundSince = previewWallClock()
        super.onResume()
        if (renderedLanguage != L10n.language(this)) recreate()
        if (::queueAdapter.isInitialized) {
            queue?.jobs?.value?.let { latest ->
                if (renderedJobs.isNotEmpty() && latest.isNotEmpty()) {
                    val byId = latest.associateBy { it.id }
                    renderedJobs = renderedJobs.map { old ->
                        val fresh = byId[old.id]
                        if (old.state == ExportJobState.RUNNING &&
                            fresh != null &&
                            fresh.state == ExportJobState.COMPLETED &&
                            fresh.createdAt == old.createdAt
                        ) fresh else old
                    }
                }
                queueAdapter.reconcileResumeCompleted(latest)
            }
            recyclerView.post { queueAdapter.resumeVisibleVisuals() }
        }
        if (::previewPane.isInitialized && previewPane.visibility == View.VISIBLE) {
            previewPane.stageController.onResume()
        }
    }

    override fun onPause() {
        if (::queueAdapter.isInitialized) queueAdapter.pauseAllVisuals()
        if (::previewPane.isInitialized) previewPane.stageController.onPause()
        super.onPause()
    }

    override fun onStop() {
        if (::queueAdapter.isInitialized) queueAdapter.releaseOnStop()
        if (::imageLoader.isInitialized) imageLoader.cancelPrefetch()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            ExportContourCache.clear()
            if (::imageLoader.isInitialized) imageLoader.clearAll()
            if (::previewPane.isInitialized) previewPane.stageController.onTrimMemory(level)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::recyclerView.isInitialized && !uiState.fullscreen) {
            recyclerView.invalidate()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        focusId = intent.getStringExtra(EXTRA_JOB_ID)
        queue?.jobs?.value?.let(::render)
    }

    override fun onSaveInstanceState(out: Bundle) {
        captureAnchor()
        historyFlow.save(out)
        uiState.writeTo(out)
        out.putString("focus", focusId)
        val seenKeys = renderedJobs.mapNotNull { j -> j.id.takeIf { seenIntro.get(it) == true } }
        out.putStringArrayList("previewIntros", ArrayList(seenKeys))
        if (::previewPane.isInitialized) previewPane.stageController.saveState(out)
        super.onSaveInstanceState(out)
    }

    override fun onDestroy() {
        activeSheetDialog?.dismiss()
        activeSheetDialog = null
        projectionTask?.cancel()
        progressCoalesceJob?.cancel()
        historyFlow.close(isChangingConfigurations)
        if (::previewPane.isInitialized) previewPane.stageController.onDestroy()
        if (::imageLoader.isInitialized) imageLoader.clearAll()
        if (::recyclerView.isInitialized && recyclerView.viewTreeObserver.isAlive) {
            recyclerView.viewTreeObserver.removeOnDrawListener(completionDrawObserver)
        }
        super.onDestroy()
    }

    // --- Queue subscription (single source of truth) ---
    private fun loadQueue(retrying: Boolean = false) {
        if (loading?.isActive == true) return
        clearHistory.isEnabled = false
        loading = lifecycleScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { ExportQueue.get(applicationContext) }
                queue = loaded
                historyFlow.attach(loaded)
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    var previous = emptyList<ExportJob>()
                    var previousRunningIds = emptySet<String>()
                    loaded.jobs.combine(loaded.batchIntakes) { jobs, ids -> jobs to ids }.collect { (jobs, ids) ->
                        val prevIds = receiving
                        receiving = ids
                        if (hasWindowFocus() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            previousRunningIds.isNotEmpty() &&
                            jobs.any { it.state == ExportJobState.COMPLETED && it.id in previousRunningIds }
                        ) {
                            recyclerView.haptic(Haptic.CONFIRM)
                        }
                        previousRunningIds = jobs.mapNotNullTo(HashSet()) { j ->
                            j.id.takeIf { j.state == ExportJobState.RUNNING }
                        }
                        val pureProgress = prevIds == ids && isPureProgressOnlyChange(previous, jobs)
                        previous = jobs
                        if (pureProgress && focusId == null) {
                            scheduleCoalescedProgressRender(jobs)
                        } else {
                            progressCoalesceJob?.cancel()
                            pendingCoalescedJobs = null
                            render(jobs)
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                placeholder.removeAllViews()
                val ui = ExportPanelViews(this@ExportQueueActivity)
                val error = ui.column().apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(30), dp(8), dp(30))
                    addView(StillLifeView(this@ExportQueueActivity, StillLifeView.Scene.EXPORTS))
                    addView(ui.label(getString(R.string.flow_load_error), 17f).apply {
                        setPadding(0, dp(8), 0, 0)
                        gravity = Gravity.CENTER
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    })
                    if (retrying) addView(ui.hint(getString(R.string.recipe_read_help)).apply { gravity = Gravity.CENTER })
                    addView(
                        button(getString(R.string.flow_retry)) {
                            placeholder.removeAllViews()
                            placeholder.addView(
                                label(getString(R.string.text_f361f0328380)),
                                FrameLayout.LayoutParams(-2, -2, Gravity.CENTER),
                            )
                            loadQueue(retrying = true)
                        }.apply {
                            tag = "queue-retry"
                            setTextColor(ink)
                            background = ui.shape(0xff343434.toInt(), 13)
                        },
                        LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) },
                    )
                }
                placeholder.addView(error, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
                placeholder.visibility = View.VISIBLE
            }
        }
    }

    private fun isPureProgressOnlyChange(old: List<ExportJob>, new: List<ExportJob>): Boolean {
        if (old.isEmpty() || old.size != new.size) return false
        var anyProgressDiff = false
        for (i in old.indices) {
            val a = old[i]
            val b = new[i]
            if (a === b) continue
            if (a.id != b.id || a.state != b.state || a.mediaUri != b.mediaUri ||
                a.inputReady != b.inputReady || a.completionViewed != b.completionViewed ||
                a.batch != b.batch || a.archivedHistory != b.archivedHistory ||
                a.message != b.message || a.metadataWarning != b.metadataWarning
            ) return false
            if (a.progress != b.progress) anyProgressDiff = true
        }
        return anyProgressDiff
    }

    private fun isSameExceptCompletionViewed(a: ExportJob, b: ExportJob): Boolean {
        if (a === b) return true
        if (a.completionViewed == b.completionViewed) return a == b
        return a.id == b.id &&
            a.createdAt == b.createdAt &&
            a.state == b.state &&
            a.progress == b.progress &&
            a.mediaUri == b.mediaUri &&
            a.message == b.message &&
            a.inputReady == b.inputReady &&
            a.failure == b.failure &&
            a.metadataWarning == b.metadataWarning &&
            a.messageUi == b.messageUi &&
            a.archivedHistory == b.archivedHistory &&
            a.batch == b.batch &&
            a.outputName == b.outputName &&
            a.originalUri == b.originalUri &&
            a.liveEffect == b.liveEffect &&
            a.liveOutputSize == b.liveOutputSize &&
            a.parameters == b.parameters &&
            a.width == b.width &&
            a.height == b.height &&
            a.format == b.format &&
            a.quality == b.quality &&
            a.inputKind == b.inputKind &&
            a.sourceWidth == b.sourceWidth &&
            a.sourceHeight == b.sourceHeight &&
            a.maxEdge == b.maxEdge &&
            a.requestGeneration == b.requestGeneration &&
            a.photoMetadata == b.photoMetadata &&
            a.exportMillis == b.exportMillis &&
            a.border == b.border &&
            a.crop == b.crop &&
            a.archivedSourceState == b.archivedSourceState &&
            a.livePublishedUris == b.livePublishedUris &&
            a.livePublishedNames == b.livePublishedNames &&
            a.liveExportQuality == b.liveExportQuality &&
            a.retainedBatchInput == b.retainedBatchInput &&
            a.borrowedSourceSpool == b.borrowedSourceSpool
    }

    private fun scheduleCoalescedProgressRender(jobs: List<ExportJob>) {
        pendingCoalescedJobs = jobs
        if (progressCoalesceJob?.isActive == true) return
        progressCoalesceJob = lifecycleScope.launch {
            delay(16L)
            val latest = pendingCoalescedJobs ?: return@launch
            pendingCoalescedJobs = null
            render(latest)
        }
    }

    private fun showEmptyQueue(show: Boolean) {
        if (show) {
            if (placeholder.getChildAt(0) is DuskEmptyState) {
                placeholder.visibility = View.VISIBLE
                return
            }
            placeholder.removeAllViews()
            placeholder.addView(
                DuskEmptyState(this, DuskEmptyState.Scene.EXPORTS),
                FrameLayout.LayoutParams(-1, -2, Gravity.CENTER),
            )
            placeholder.visibility = View.VISIBLE
        } else if (placeholder.visibility != View.GONE) {
            placeholder.visibility = View.GONE
            placeholder.removeAllViews()
        }
    }

    private fun currentRuntimeFlags(reservedOverride: Set<String>? = null): ExportRuntimeFlags {
        // Prune presentingCompletionIds whose sequences already finished while scrolled off-screen.
        val now = previewClock()
        presentingCompletionIds.removeAll { id ->
            val seq = previewSequences.get(id)
            if (seq == null) true
            else {
                seq.finish(now)
                !seq.active
            }
        }
        val reserved = reservedOverride ?: queue?.store?.let { store ->
            renderedJobs.mapNotNullTo(HashSet()) { j -> j.id.takeIf { store.historyReserved(it) } }
        } ?: emptySet()
        return ExportRuntimeFlags(
            receivingBatchIds = receiving,
            busySingleIds = busySingleIds.toSet(),
            busyBatchKeys = busyBatches.toSet(),
            historyBusy = historyFlow.busy,
            historyReservedIds = reserved,
            presentingCompletionIds = presentingCompletionIds.toSet(),
            archivedUnavailableIds = archivedUnavailableIds.toSet(),
            singleProgressOverrides = singleProgressOverrides.toMap(),
        )
    }

    /** Preserved method name/signature for existing host tests. */
    private fun render(jobs: List<ExportJob>) {
        val previousJobs = renderedJobs
        var anyCompletionViewedChanged = false
        var readOnlyChange = jobs !== previousJobs && jobs.size == previousJobs.size
        if (readOnlyChange) {
            for (i in jobs.indices) {
                val a = jobs[i]
                val b = previousJobs[i]
                if (a === b) continue
                if (a.completionViewed != b.completionViewed) {
                    if (!isSameExceptCompletionViewed(a, b)) {
                        readOnlyChange = false
                        break
                    }
                    anyCompletionViewedChanged = true
                } else if (a != b) {
                    readOnlyChange = false
                    break
                }
            }
            if (!anyCompletionViewedChanged) readOnlyChange = false
        }
        renderedJobs = jobs

        // Clean presentation caches ONLY for genuinely removed job IDs (never on holder recycle!).
        if (previousJobs.isNotEmpty()) {
            val alive = jobs.mapTo(HashSet(jobs.size * 2)) { it.id }
            for (old in previousJobs) {
                if (old.id !in alive) {
                    ExportPresentationStore.clear(this, old.id)
                    ExportContourCache.removeJob(old.id)
                    presentingCompletionIds.remove(old.id)
                    archivedUnavailableIds.remove(old.id)
                    singleProgressOverrides.remove(old.id)
                    imageLoader.evictJob(old.id)
                }
            }
        }

        if (readOnlyChange && focusId == null && currentProjection != null) {
            // Read-only acknowledgment MUST NOT reload images or trigger full list re-diff,
            // but MUST update currentProjection + adapter holders so completionDrawObserver stops re-marking!
            val byId = jobs.associateBy { it.id }
            val updatedItems = currentProjection!!.items.map { item ->
                when (item) {
                    is dev.filmroom.exportui.ExportQueueItem.SingleCardItem ->
                        byId[item.jobId]?.let { item.copy(job = it) } ?: item
                    is dev.filmroom.exportui.ExportQueueItem.BatchCardItem -> {
                        val updatedMembers = item.row.jobs.map { byId[it.id] ?: it }
                        item.copy(row = BatchQueueRow(updatedMembers))
                    }
                    else -> item
                }
            }
            currentProjection = currentProjection!!.copy(items = updatedItems, jobsById = byId)
            queueAdapter.applyReadStatus(byId)
            return
        }

        val version = projectionSeq.incrementAndGet()
        val uiSnapshot = uiState
        val splitNow = responsive.split
        val exportBusy = ::previewPane.isInitialized && previewPane.stageController.isExportBusy
        if (exportBusy) pendingRenderAfterExport = true
        val targetFocus = if (exportBusy) null else focusId

        if (jobs.size <= 150) {
            val runtime = currentRuntimeFlags()
            projectionTask?.cancel()
            val projection = ExportQueueProjector.project(
                context = this,
                version = version,
                jobs = jobs,
                uiInput = uiSnapshot,
                runtime = runtime,
                stockNames = stockNames,
                split = splitNow,
                focusJobId = targetFocus,
            )
            val consumedFocusId = targetFocus?.takeIf { projection.focusPosition != null }
            applyProjection(projection, consumedFocusId = consumedFocusId)
        } else {
            // Large histories (300..1000+ rows): compute historyReserved + projection off the main thread.
            val baseRuntime = currentRuntimeFlags(reservedOverride = emptySet())
            val storeSnapshot = queue?.store
            projectionTask?.cancel()
            projectionTask = lifecycleScope.launch {
                val projection = withContext(Dispatchers.Default) {
                    val reserved = storeSnapshot?.let { store ->
                        jobs.mapNotNullTo(HashSet()) { j -> j.id.takeIf { store.historyReserved(it) } }
                    } ?: emptySet()
                    ExportQueueProjector.project(
                        context = this@ExportQueueActivity,
                        version = version,
                        jobs = jobs,
                        uiInput = uiSnapshot,
                        runtime = baseRuntime.copy(historyReservedIds = reserved),
                        stockNames = stockNames,
                        split = splitNow,
                        focusJobId = targetFocus,
                    )
                }
                if (projection.version >= appliedProjectionVersion && !isDestroyed) {
                    val consumedFocusId = targetFocus?.takeIf { projection.focusPosition != null }
                    applyProjection(projection, consumedFocusId = consumedFocusId)
                }
            }
        }
    }

    private fun applyProjection(projection: ExportProjection, consumedFocusId: String?) {
        if (projection.version < appliedProjectionVersion) return
        appliedProjectionVersion = projection.version
        val hadItems = currentProjection?.items?.isNotEmpty() == true
        currentProjection = projection
        uiState = projection.state

        clearHistory.isEnabled = !historyFlow.busy && projection.removableCount > 0
        clearHistory.alpha = if (clearHistory.isEnabled) 1f else 0.35f

        val summaryParts = buildList {
            if (projection.processingCount > 0) add(L10n.text(R.string.text_5f44ac2035ae, projection.processingCount))
            if (projection.waitingCount > 0) add(L10n.text(R.string.text_24d163f0f56e, projection.waitingCount))
            if (projection.pausedCount > 0) add(L10n.text(R.string.text_e982159d21f2, projection.pausedCount))
        }
        val summaryStr = when {
            summaryParts.isNotEmpty() -> summaryParts.joinToString(" · ")
            projection.rowCount > 0 -> ExportV3Text.RECORDS_COUNT.text(this, projection.rowCount)
            else -> ""
        }
        summary.text = summaryStr
        summary.visibility = if (summaryStr.isEmpty()) View.GONE else View.VISIBLE

        showEmptyQueue(projection.items.isEmpty())
        if (hadItems != projection.items.isNotEmpty()) {
            rootContainer.requestLayout()
        }

        val focusPos = projection.focusPosition
        val firstVisible = listLayoutManager.findFirstVisibleItemPosition()
        val firstView = if (firstVisible == 0) listLayoutManager.findViewByPosition(0) else null
        val wasAtTop = firstVisible == 0 && (firstView == null || firstView.top >= recyclerView.paddingTop - dp(2))
        val previousTopKey = queueAdapter.currentList.firstOrNull()?.stableKey
        val newTopKey = projection.items.firstOrNull()?.stableKey
        val prependedAtTop = wasAtTop && previousTopKey != null && newTopKey != null && newTopKey != previousTopKey
        queueAdapter.submitList(projection.items) {
            if (consumedFocusId != null && focusId == consumedFocusId) {
                focusId = null
            }
            if (focusPos != null) {
                listLayoutManager.scrollToPositionWithOffset(focusPos, dp(12))
            } else if (restoreAnchorPending) {
                restoreAnchorIfNeeded()
            } else if (prependedAtTop) {
                listLayoutManager.scrollToPositionWithOffset(0, 0)
            }
            queueAdapter.nudgeAttachedThumbnails()
        }

        rootContainer.requestLayout()
        syncPreviewPane()
    }

    private fun syncPreviewPane() {
        val projection = currentProjection
        val target = projection?.previewTarget
        val showFullscreen = uiState.fullscreen && target?.isReady == true
        val showPreview = showFullscreen || (responsive.split && renderedJobs.isNotEmpty())
        val autoPlay = pendingAutoPlay
        val userInitiated = pendingUserInitiated
        pendingAutoPlay = false
        pendingUserInitiated = false

        if (!showPreview) {
            // Ensure no background GL / audio runs when preview pane is hidden on phone list.
            previewPane.bind(
                target = null,
                mode = EffectStageMode.STATIC,
                fullscreen = false,
                responsive = responsive,
                autoPlay = false,
                userInitiated = false,
            )
            return
        }
        previewPane.bind(
            target = target,
            mode = uiState.mode,
            fullscreen = showFullscreen,
            responsive = responsive,
            autoPlay = autoPlay,
            userInitiated = userInitiated,
        )
    }

    private fun captureAnchor() {
        if (!::listLayoutManager.isInitialized || !::queueAdapter.isInitialized) return
        val pos = listLayoutManager.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION || pos >= queueAdapter.itemCount) return
        val item = queueAdapter.currentList.getOrNull(pos) ?: return
        val view = listLayoutManager.findViewByPosition(pos) ?: return
        uiState = uiState.copy(
            anchorKey = item.stableKey,
            anchorOffsetPx = view.top - recyclerView.paddingTop,
        )
    }

    private fun restoreAnchorIfNeeded() {
        if (!restoreAnchorPending) return
        val anchor = uiState.anchorKey ?: run {
            restoreAnchorPending = false
            return
        }
        val list = queueAdapter.currentList
        if (list.isEmpty()) return
        val idx = list.indexOfFirst { it.stableKey == anchor }
        restoreAnchorPending = false
        if (idx >= 0) {
            listLayoutManager.scrollToPositionWithOffset(idx, uiState.anchorOffsetPx)
        }
    }

    // --- Selection & Routing actions (V3 Section 2.1) ---
    private fun updateUiAndProject(
        autoPlay: Boolean = false,
        userInitiated: Boolean = false,
        transform: (ExportUiState) -> ExportUiState,
    ) {
        if (previewPane.stageController.isExportBusy) return
        uiState = transform(uiState)
        pendingAutoPlay = autoPlay
        pendingUserInitiated = userInitiated
        render(renderedJobs)
    }

    private fun selectSingle(jobId: String, mode: EffectStageMode, openFullscreen: Boolean, autoPlay: Boolean) {
        val job = currentProjection?.jobsById?.get(jobId) ?: return
        val previewable = job.isSinglePreviewable(jobId in presentingCompletionIds)
        if (!previewable) {
            if (responsive.split) {
                updateUiAndProject {
                    it.copy(
                        selectedRowKey = jobId,
                        selectedJobId = null,
                        mode = EffectStageMode.STATIC,
                        fullscreen = false,
                    )
                }
            } else {
                showDetailSheet(jobId)
            }
            return
        }
        updateUiAndProject(autoPlay = autoPlay, userInitiated = true) {
            it.copy(
                selectedRowKey = jobId,
                selectedJobId = jobId,
                mode = mode,
                lastEffect = mode.effectKind() ?: it.lastEffect,
                fullscreen = openFullscreen || !responsive.split,
            )
        }
    }

    private fun selectBatch(
        rowKey: String,
        explicitJobId: String?,
        mode: EffectStageMode?,
        openFullscreen: Boolean,
        autoPlay: Boolean,
    ) {
        val batchRow = currentProjection?.batchesByKey?.get(rowKey) ?: return
        val batchId = batchRow.tag.id
        val previewable = batchRow.jobs.filter { it.isBatchMemberPreviewable() }
        val targetJobId = when {
            explicitJobId != null && previewable.any { it.id == explicitJobId } -> explicitJobId
            else -> uiState.lastPhotoByBatchId[batchId]?.takeIf { mem -> previewable.any { it.id == mem } }
                ?: previewable.firstOrNull()?.id
        }
        if (targetJobId == null) {
            if (responsive.split) {
                updateUiAndProject {
                    it.copy(
                        selectedRowKey = rowKey,
                        selectedJobId = null,
                        mode = EffectStageMode.STATIC,
                        fullscreen = false,
                    )
                }
            } else {
                showDetailSheet(rowKey)
            }
            return
        }
        val sameBatch = uiState.selectedRowKey == rowKey
        val resolvedMode = mode ?: if (sameBatch && uiState.mode != EffectStageMode.STATIC) uiState.mode else EffectStageMode.STATIC
        val nextMem = uiState.lastPhotoByBatchId + (batchId to targetJobId)
        updateUiAndProject(
            autoPlay = autoPlay || (resolvedMode != EffectStageMode.STATIC && explicitJobId != null),
            userInitiated = true,
        ) {
            it.copy(
                selectedRowKey = rowKey,
                selectedJobId = targetJobId,
                lastPhotoByBatchId = nextMem,
                mode = resolvedMode,
                lastEffect = resolvedMode.effectKind() ?: it.lastEffect,
                fullscreen = openFullscreen || !responsive.split,
            )
        }
    }

    private fun toggleBatchExpanded(rowKey: String) {
        val opening = uiState.expandedBatchKey != rowKey
        val batchRow = currentProjection?.batchesByKey?.get(rowKey)
        updateUiAndProject(autoPlay = false, userInitiated = false) { state ->
            val nextExpanded = if (opening) rowKey else null
            if (responsive.split && opening && state.selectedRowKey != rowKey && batchRow != null) {
                val previewable = batchRow.jobs.filter { it.isBatchMemberPreviewable() }
                val remembered = state.lastPhotoByBatchId[batchRow.tag.id]?.takeIf { m -> previewable.any { it.id == m } }
                    ?: previewable.firstOrNull()?.id
                val nextMem = if (remembered != null) state.lastPhotoByBatchId + (batchRow.tag.id to remembered) else state.lastPhotoByBatchId
                state.copy(
                    expandedBatchKey = nextExpanded,
                    selectedRowKey = rowKey,
                    selectedJobId = remembered,
                    lastPhotoByBatchId = nextMem,
                    mode = EffectStageMode.STATIC,
                )
            } else {
                // Collapsing NEVER clears or jumps the active preview!
                state.copy(expandedBatchKey = nextExpanded)
            }
        }
    }

    // --- Adapter & PreviewPane callbacks ---
    private val itemCallbacks = object : ExportQueueItemCallbacks {
        override fun onSingleCardTap(jobId: String) {
            val mode = if (responsive.split && uiState.selectedRowKey == jobId && uiState.mode != EffectStageMode.STATIC) {
                uiState.mode
            } else {
                EffectStageMode.STATIC
            }
            selectSingle(jobId, mode, openFullscreen = false, autoPlay = false)
        }

        override fun onSinglePreviewClick(jobId: String) =
            selectSingle(jobId, EffectStageMode.STATIC, openFullscreen = !responsive.split, autoPlay = false)

        override fun onSingleLiveClick(jobId: String) {
            val mode = EffectStageMode.from(uiState.lastEffect)
            selectSingle(jobId, mode, openFullscreen = !responsive.split, autoPlay = true)
        }

        override fun onSingleTitleClick(jobId: String) = showDetailSheet(jobId)

        override fun onSingleMoreClick(jobId: String) = showOverflowMenu(jobId)

        override fun onSingleRetryClick(jobId: String) = runSingleAction(jobId, retry = true)

        override fun onSingleCancelClick(jobId: String) = confirmCancelSingle(jobId)

        override fun onBatchCardTap(rowKey: String) =
            selectBatch(rowKey, explicitJobId = null, mode = null, openFullscreen = false, autoPlay = false)

        override fun onBatchCoverTap(rowKey: String) {
            if (responsive.split) {
                selectBatch(rowKey, explicitJobId = null, mode = null, openFullscreen = false, autoPlay = false)
            } else {
                toggleBatchExpanded(rowKey)
            }
        }

        override fun onBatchTitleClick(rowKey: String) = showDetailSheet(rowKey)

        override fun onBatchToggleExpand(rowKey: String) = toggleBatchExpanded(rowKey)

        override fun onBatchLiveClick(rowKey: String) {
            val mode = EffectStageMode.from(uiState.lastEffect)
            selectBatch(rowKey, explicitJobId = null, mode = mode, openFullscreen = !responsive.split, autoPlay = true)
        }

        override fun onBatchMoreClick(rowKey: String) = showOverflowMenu(rowKey)

        override fun onBatchRetryClick(rowKey: String) = runBatchAction(rowKey, retry = true)

        override fun onBatchCancelClick(rowKey: String) = confirmCancelBatch(rowKey)

        override fun onBatchCellPreviewClick(rowKey: String, jobId: String) {
            if (responsive.split) {
                // In split pane: inherit motion mode if the same batch is already playing; otherwise STATIC.
                selectBatch(rowKey, explicitJobId = jobId, mode = null, openFullscreen = false, autoPlay = false)
            } else {
                selectBatch(rowKey, explicitJobId = jobId, mode = EffectStageMode.STATIC, openFullscreen = true, autoPlay = false)
            }
        }

        override fun onBatchCellLiveClick(rowKey: String, jobId: String) {
            val mode = EffectStageMode.from(uiState.lastEffect)
            selectBatch(rowKey, explicitJobId = jobId, mode = mode, openFullscreen = !responsive.split, autoPlay = true)
        }

        override fun onBatchCellNonReadyClick(rowKey: String, jobId: String) = showDetailSheet(rowKey)

        override fun previewSequenceFor(jobId: String): ExportPreviewSequence =
            previewSequences.get(jobId) ?: ExportPreviewSequence().also { previewSequences.put(jobId, it) }

        override fun isPreviewSequenceEnabled(): Boolean = previewSequenceEnabled
        override fun previewClock(): Long = this@ExportQueueActivity.previewClock()
        override fun previewWallClock(): Long = this@ExportQueueActivity.previewWallClock()
        override fun foregroundSince(): Long = this@ExportQueueActivity.foregroundSince
        override fun isHostResumed(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        override fun jobDirectory(jobId: String): File? = queue?.store?.directory(jobId)
        override fun seenIntro(jobId: String): Boolean = seenIntro.get(jobId) == true
        override fun markSeenIntro(jobId: String) { seenIntro.put(jobId, true) }
        override fun pendingPresentation(jobId: String): Boolean = this@ExportQueueActivity.pendingPresentation(jobId)
        override fun rememberPresentation(jobId: String, active: Boolean) = this@ExportQueueActivity.rememberPresentation(jobId, active)
        override suspend fun decodeThumbnailFile(file: File): Bitmap? = thumbnailDecoder(file)
        override suspend fun decodeSavedThumbnail(uri: String): Bitmap? = savedThumbnailDecoder(uri)

        override fun onSinglePresentationChanged(
            jobId: String,
            presentingCompletion: Boolean,
            seqActive: Boolean,
            stage: Int,
            percent: Int?,
            progressText: String,
        ) {
            val prevPresenting = jobId in presentingCompletionIds
            if (presentingCompletion) presentingCompletionIds.add(jobId) else presentingCompletionIds.remove(jobId)
            if (presentingCompletion || seqActive) {
                singleProgressOverrides[jobId] = Triple(stage, percent, progressText)
            } else {
                singleProgressOverrides.remove(jobId)
            }
            if (prevPresenting != presentingCompletion) {
                post { render(renderedJobs) }
            }
        }

        override fun onArchivedAvailabilityChanged(jobId: String, unavailable: Boolean) {
            val prev = jobId in archivedUnavailableIds
            if (unavailable) archivedUnavailableIds.add(jobId) else archivedUnavailableIds.remove(jobId)
            if (prev != unavailable) {
                post { render(renderedJobs) }
            }
        }
    }

    private val previewCallbacks = object : ExportPreviewPaneCallbacks {
        override fun currentJobs(): List<ExportJob> = renderedJobs

        override fun stockNameFor(job: ExportJob): String =
            stockNames[job.parameters.filmStock] ?: L10n.text(R.string.text_a97cb6107f92)

        override fun formatSummaryFor(job: ExportJob): String =
            "${ExportQueueProjector.formatLabel(this@ExportQueueActivity, job)} · ${job.parameters.outputColorSpace}"

        override fun onSelectMode(mode: EffectStageMode) {
            if (previewPane.stageController.isExportBusy) return
            val autoPlay = mode != EffectStageMode.STATIC
            updateUiAndProject(autoPlay = autoPlay, userInitiated = true) { state ->
                state.copy(
                    mode = mode,
                    lastEffect = mode.effectKind() ?: state.lastEffect,
                )
            }
        }

        override fun onCommitExportMode(mode: EffectStageMode) {
            // Update uiState directly without re-projecting while export is actively running.
            uiState = uiState.copy(
                mode = mode,
                lastEffect = mode.effectKind() ?: uiState.lastEffect,
            )
        }

        override fun onPickBatchPhoto(job: ExportJob, userInitiated: Boolean) {
            val batchId = job.batch?.id ?: return
            val rowKey = job.queueRowId
            val inMotion = uiState.mode != EffectStageMode.STATIC
            updateUiAndProject(autoPlay = inMotion && userInitiated, userInitiated = userInitiated) { state ->
                state.copy(
                    selectedRowKey = rowKey,
                    selectedJobId = job.id,
                    lastPhotoByBatchId = state.lastPhotoByBatchId + (batchId to job.id),
                )
            }
        }

        override fun onEnterFullscreen() {
            if (currentProjection?.previewTarget?.isReady != true) return
            captureAnchor()
            restoreAnchorPending = true
            uiState = uiState.copy(fullscreen = true)
            pendingAutoPlay = false
            pendingUserInitiated = false
            rootContainer.requestLayout()
            syncPreviewPane()
        }

        override fun onCloseFullscreen() = exitFullscreen()

        override fun onOpenSystemGallery(job: ExportJob) = openInSystemGallery(job)

        override fun onOpenDetails(rowKey: String) = showDetailSheet(rowKey)

        override fun onRetrySelected(rowKey: String) {
            if (currentProjection?.batchesByKey?.containsKey(rowKey) == true) {
                runBatchAction(rowKey, retry = true)
            } else {
                runSingleAction(rowKey, retry = true)
            }
        }

        override fun onExportBusyChanged(busy: Boolean) {
            if (!busy && (pendingRenderAfterExport || focusId != null)) {
                pendingRenderAfterExport = false
                render(renderedJobs)
            }
        }

        override fun onLeaveAfterExportCancel() {
            if (uiState.fullscreen && !responsive.split) {
                uiState = uiState.copy(
                    fullscreen = false,
                    mode = EffectStageMode.STATIC,
                )
                pendingAutoPlay = false
                pendingUserInitiated = false
                rootContainer.requestLayout()
                syncPreviewPane()
                recyclerView.post {
                    restoreAnchorIfNeeded()
                    recyclerView.invalidate()
                }
            } else {
                exitActivity()
            }
        }

        override fun onArchivedAccessNeeded(jobId: String) {
            archivedPhotoAccess.offer(jobId)
        }

        override fun onLiveInitialized() {
            metrics.liveInits.incrementAndGet()
        }
    }

    // --- Explicit external System Gallery launch (ONLY from "系统相册 ↗") ---
    private fun openInSystemGallery(job: ExportJob) {
        if (job.batch != null) {
            val current = queue?.store?.get(job.id) ?: return
            if (current.state != ExportJobState.COMPLETED ||
                current.createdAt != job.createdAt ||
                current.mediaUri != job.mediaUri ||
                current.batch != job.batch ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) return
            if (isRepeatOpen(current.mediaUri)) return
            val intent = current.batchPhotoIntent() ?: return
            rootContainer.haptic()
            try {
                startActivity(intent)
                lastOpenedUri = current.mediaUri
                openedAt = SystemClock.elapsedRealtime()
            } catch (_: Exception) {
                toast(getString(R.string.toast_open))
            }
            return
        }

        val current = queue?.store?.get(job.id) ?: job
        if (!current.isSinglePreviewable(current.id in presentingCompletionIds)) return
        if (current.id in archivedOpenPendingIds || isRepeatOpen(current.mediaUri)) return
        rootContainer.haptic()
        archivedOpenPendingIds.add(current.id)
        lifecycleScope.launch {
            try {
                val readable = !current.archivedHistory || withContext(Dispatchers.IO) {
                    BackupMediaLink.inspectLogged(this@ExportQueueActivity, current) == BackupMediaLink.Status.READABLE
                }
                val latest = currentProjection?.jobsById?.get(current.id)
                if (latest?.mediaUri != current.mediaUri ||
                    isRepeatOpen(current.mediaUri) ||
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) return@launch
                if (!readable) {
                    archivedPhotoAccess.offer(current.id)
                    return@launch
                }
                val uri = current.mediaUri ?: return@launch
                try {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    )
                    lastOpenedUri = uri
                    openedAt = SystemClock.elapsedRealtime()
                } catch (_: Exception) {
                    toast(L10n.text(R.string.toast_open))
                }
            } finally {
                archivedOpenPendingIds.remove(current.id)
            }
        }
    }

    // --- V3 Overflow Menu ("⋯") & Export Detail Sheet ---
    private fun showOverflowMenu(rowKey: String) {
        val projection = currentProjection ?: return
        val batchRow = projection.batchesByKey[rowKey]
        val singleJob = if (batchRow == null) projection.jobsById[rowKey] else null
        if (batchRow == null && singleJob == null) return

        val ui = ExportPanelViews(this)
        val content = ui.column()

        val title: String
        val hasSaved: Boolean
        val canRetry: Boolean
        val canCancel: Boolean
        val canDelete: Boolean
        val isBatch = batchRow != null

        if (batchRow != null) {
            val stock = stockNames[batchRow.first.parameters.filmStock] ?: L10n.text(R.string.text_a97cb6107f92)
            title = "$stock · ${ExportV3Text.BATCH_COUNT.text(this, batchRow.tag.total)}"
            val receivingMore = batchRow.tag.id in receiving
            val ongoing = batchRow.running != null || batchRow.waiting || batchRow.capturing || receivingMore
            hasSaved = batchRow.jobs.any { it.isBatchMemberPreviewable() }
            canRetry = batchRow.canRetry && !ongoing
            canCancel = batchRow.canCancel || (receivingMore && !batchRow.complete)
            canDelete = rowKey !in busyBatches && !historyFlow.busy && !receivingMore && !batchRow.canCancel
        } else {
            val job = singleJob!!
            title = stockNames[job.parameters.filmStock] ?: L10n.text(R.string.text_a97cb6107f92)
            val pres = ExportJobPresentation.from(job)
            val removable = historyRemovable(job)
            hasSaved = job.isSinglePreviewable(job.id in presentingCompletionIds)
            canRetry = pres.canRetry
            canCancel = pres.canCancel && !removable
            canDelete = removable && job.id !in busySingleIds && !historyFlow.busy
        }

        lateinit var dialog: AlertDialog
        fun addMenuRow(
            icon: ExportV3Icon.Kind,
            labelText: String,
            color: Int = ink,
            rowTag: String? = null,
            enabled: Boolean = true,
            onClick: () -> Unit,
        ) {
            val rowBtn = Button(this).apply {
                tag = rowTag
                text = labelText
                isAllCaps = false
                textSize = 15f
                setTextColor(color)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minHeight = dp(49)
                minimumHeight = dp(49)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                compoundDrawablePadding = dp(13)
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.35f
                stateListAnimator = null
                backgroundTintList = null
                background = RippleDrawable(ColorStateList.valueOf(0x20ffffff), null, surface(Color.WHITE, 10))
                val d = ExportV3Icon(icon, color).apply { setBounds(0, 0, dp(20), dp(20)) }
                setCompoundDrawablesRelative(d, null, null, null)
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }
            content.addView(rowBtn, LinearLayout.LayoutParams(-1, -2))
        }

        addMenuRow(ExportV3Icon.Kind.INFO, ExportV3Text.EXPORT_DETAILS.text(this), rowTag = "menu-details") {
            showDetailSheet(rowKey)
        }
        if (hasSaved) {
            addMenuRow(ExportV3Icon.Kind.EYE, ExportV3Text.FULLSCREEN_PREVIEW.text(this), rowTag = "menu-fullscreen") {
                if (isBatch) {
                    selectBatch(rowKey, explicitJobId = null, mode = EffectStageMode.STATIC, openFullscreen = true, autoPlay = false)
                } else {
                    selectSingle(rowKey, EffectStageMode.STATIC, openFullscreen = true, autoPlay = false)
                }
            }
            addMenuRow(ExportV3Icon.Kind.LIVE, ExportV3Text.PLAY_LIVE.text(this), rowTag = "menu-live") {
                val mode = EffectStageMode.from(uiState.lastEffect)
                if (isBatch) {
                    selectBatch(rowKey, explicitJobId = null, mode = mode, openFullscreen = !responsive.split, autoPlay = true)
                } else {
                    selectSingle(rowKey, mode, openFullscreen = !responsive.split, autoPlay = true)
                }
            }
        }
        if (isBatch) {
            val isExpanded = uiState.expandedBatchKey == rowKey
            addMenuRow(
                if (isExpanded) ExportV3Icon.Kind.UP else ExportV3Icon.Kind.GRID,
                if (isExpanded) ExportV3Text.COLLAPSE_PHOTOS.text(this) else ExportV3Text.EXPAND_PHOTOS.text(this),
                rowTag = "menu-expand",
            ) {
                toggleBatchExpanded(rowKey)
            }
        }
        if (canRetry) {
            val retryText = if (singleJob?.state == ExportJobState.PAUSED || (batchRow != null && batchRow.paused > 0 && batchRow.failed == 0)) {
                L10n.text(R.string.text_7c9691192f1b)
            } else {
                L10n.text(R.string.text_b8784c8dd563)
            }
            addMenuRow(ExportV3Icon.Kind.RESET, retryText, rowTag = "menu-retry") {
                if (isBatch) runBatchAction(rowKey, retry = true) else runSingleAction(rowKey, retry = true)
            }
        }
        if (canCancel) {
            addMenuRow(
                ExportV3Icon.Kind.STOP,
                if (isBatch) ExportV3Text.CANCEL_REMAINING.text(this) else ExportV3Text.CANCEL_EXPORT.text(this),
                color = 0xfff59884.toInt(),
                rowTag = "menu-cancel",
            ) {
                if (isBatch) confirmCancelBatch(rowKey) else confirmCancelSingle(rowKey)
            }
        } else {
            addMenuRow(
                ExportV3Icon.Kind.BIN,
                if (isBatch) ExportV3Text.DELETE_BATCH.text(this) else ExportV3Text.DELETE_RECORD.text(this),
                color = 0xfff59884.toInt(),
                rowTag = "history-delete:$rowKey",
                enabled = canDelete,
            ) {
                if (isBatch) deleteBatchRecords(rowKey) else singleJob?.let { historyDialog(it) }
            }
        }

        activeSheetDialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setNegativeButton(ExportV3Text.CLOSE.text(this), null)
            .create()
            .presentSheet(title, content)
        dialog.setOnDismissListener { if (activeSheetDialog === dialog) activeSheetDialog = null }
        activeSheetDialog = dialog
    }

    private fun showDetailSheet(rowKey: String) {
        val projection = currentProjection ?: return
        val batchRow = projection.batchesByKey[rowKey]
        val singleJob = if (batchRow == null) projection.jobsById[rowKey] else null
        if (batchRow == null && singleJob == null) return

        val ui = ExportPanelViews(this)
        val content = ui.column()

        val rep = batchRow?.first ?: singleJob!!
        val stock = stockNames[rep.parameters.filmStock] ?: L10n.text(R.string.text_a97cb6107f92)
        val format = ExportQueueProjector.formatLabel(this, rep)
        val time = ExportQueueProjector.fullTime(this, rep.exportMillis ?: rep.createdAt)

        // Lead thumbnail + status summary
        val lead = ui.lead()
        val thumbBmp = if (batchRow == null) queueAdapter.findSingleHistoryPreview(rep.id) ?: imageLoader.findQuickFinishedThumb(rep)
        else imageLoader.findQuickFinishedThumb(batchRow.jobs.firstOrNull { it.isBatchMemberPreviewable() } ?: rep)
        lead.show(thumbBmp)
        lead.title.text = if (batchRow != null) {
            if (batchRow.complete) getString(R.string.batch_queue_done)
            else getString(R.string.batch_queue_saved, batchRow.saved, batchRow.tag.total)
        } else {
            ExportJobPresentation.from(rep).status
        }
        lead.description.text = if (batchRow != null) {
            "$stock · ${ExportV3Text.BATCH_COUNT.text(this, batchRow.tag.total)}"
        } else stock
        content.addView(lead.root)
        content.addView(ui.line())

        val facts = buildList<Pair<String, String>> {
            add(getString(R.string.flow_film) to stock)
            if (batchRow != null) {
                val sizeLabel = when (batchRow.edge) {
                    null -> getString(R.string.batch_queue_original)
                    2560 -> getString(R.string.text_6bea77acefb3)
                    4096 -> getString(R.string.flow_larger)
                    else -> "${batchRow.edge} px"
                }
                add(getString(R.string.flow_output) to "$format · $sizeLabel")
                add(getString(R.string.flow_space) to rep.parameters.outputColorSpace)
                add(ExportV3Text.EXPORT_TIME.text(this@ExportQueueActivity) to time)
                batchRow.jobs.firstOrNull { it.state == ExportJobState.FAILED }?.localizedMessage?.let { reason ->
                    add(getString(R.string.batch_queue_failed, batchRow.failed) to reason)
                }
            } else {
                val job = singleJob!!
                if (job.archivedHistory) add(getString(R.string.flow_source) to getString(R.string.backup_history_archived))
                else if (job.state in setOf(ExportJobState.COMPLETED, ExportJobState.CANCELLED)) {
                    add(getString(R.string.flow_progress) to job.progress.compactText.replace('\n', ' '))
                }
                val output = if (job.liveEffect != null) {
                    "Live Photo" + (job.liveOutputSize?.let { " · ${it.width} × ${it.height}" } ?: "")
                } else {
                    "${job.outputWidth} × ${job.outputHeight} · $format"
                }
                add(getString(R.string.flow_output) to output)
                if (!job.archivedHistory) add(getString(R.string.flow_space) to job.parameters.outputColorSpace)
                add(ExportV3Text.EXPORT_TIME.text(this@ExportQueueActivity) to time)
                if (job.state == ExportJobState.PAUSED && job.inputReady) {
                    add(getString(R.string.flow_progress) to getString(R.string.text_3be614977d5d).trim())
                }
                job.localizedMessage?.takeIf { it.isNotBlank() && job.state != ExportJobState.COMPLETED }?.let { msg ->
                    add(getString(R.string.text_6e4445df6957) to msg)
                }
                job.metadataWarning?.takeIf { it.isNotBlank() }?.let {
                    add(getString(R.string.flow_metadata) to getString(R.string.queue_metadata_warning))
                }
            }
        }

        val factsBox = ui.column().apply { tag = "history-facts:$rowKey" }
        for ((k, v) in facts) {
            val stacked = resources.configuration.fontScale > 1.45f
            factsBox.addView(
                LinearLayout(this).apply {
                    orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, dp(6))
                    addView(
                        ui.label(k, 13f, muted),
                        if (stacked) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 0.36f),
                    )
                    addView(
                        ui.label(v, 13f, ink).apply { if (!stacked) gravity = Gravity.END },
                        if (stacked) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 0.64f),
                    )
                },
            )
        }
        content.addView(factsBox)

        // Preserved originalDiagnostics disclosure (never silently discarded on locale switch!)
        val rawDiag = if (batchRow != null) {
            batchRow.jobs.mapNotNull { it.originalDiagnostics }.distinct().joinToString("\n").takeIf { it.isNotBlank() }
        } else {
            singleJob?.originalDiagnostics
        }
        if (!rawDiag.isNullOrBlank()) {
            val diagView = ui.label(rawDiag, 13f, muted).apply {
                tag = "history-raw:$rowKey"
                visibility = View.GONE
            }
            val toggleDiag = ui.action(getString(R.string.queue_original_details)).apply {
                tag = "history-diagnostics:$rowKey"
                setOnClickListener {
                    it.haptic()
                    diagView.visibility = if (diagView.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            }
            content.addView(toggleDiag)
            content.addView(diagView)
        }

        // Action buttons row
        lateinit var dialog: AlertDialog
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val canCancel = if (batchRow != null) {
            batchRow.canCancel || (batchRow.tag.id in receiving && !batchRow.complete)
        } else {
            ExportJobPresentation.from(singleJob!!).canCancel && !historyRemovable(singleJob)
        }
        val canDelete = if (batchRow != null) {
            rowKey !in busyBatches && !historyFlow.busy && batchRow.tag.id !in receiving && !batchRow.canCancel
        } else {
            historyRemovable(singleJob!!) && singleJob.id !in busySingleIds && !historyFlow.busy
        }
        val hasSaved = if (batchRow != null) {
            batchRow.jobs.any { it.isBatchMemberPreviewable() }
        } else {
            singleJob!!.isSinglePreviewable(singleJob.id in presentingCompletionIds)
        }
        val canRetry = if (batchRow != null) {
            val ongoing = batchRow.running != null || batchRow.waiting || batchRow.capturing || batchRow.tag.id in receiving
            batchRow.canRetry && !ongoing
        } else {
            ExportJobPresentation.from(singleJob!!).canRetry
        }

        if (canCancel) {
            btnRow.addView(
                button(if (batchRow != null) ExportV3Text.CANCEL_REMAINING.text(this) else ExportV3Text.CANCEL_EXPORT.text(this)) {
                    dialog.dismiss()
                    if (batchRow != null) confirmCancelBatch(rowKey) else confirmCancelSingle(rowKey)
                }.apply {
                    background = surface(0xff373737.toInt(), 10)
                    setTextColor(0xfff59884.toInt())
                },
                LinearLayout.LayoutParams(0, dp(48), 1f),
            )
        } else if (canDelete) {
            btnRow.addView(
                button(HistoryText.DELETE.text(this)) {
                    dialog.dismiss()
                    if (batchRow != null) deleteBatchRecords(rowKey) else singleJob?.let { historyDialog(it) }
                }.apply {
                    tag = "history-delete:$rowKey"
                    background = surface(0xff373737.toInt(), 10)
                    setTextColor(0xfff59884.toInt())
                },
                LinearLayout.LayoutParams(0, dp(48), 1f),
            )
        }
        if (canRetry) {
            btnRow.addView(
                button(L10n.text(R.string.text_b8784c8dd563), primary = true) {
                    dialog.dismiss()
                    if (batchRow != null) runBatchAction(rowKey, retry = true) else runSingleAction(rowKey, retry = true)
                }.apply {
                    background = surface(0xff473629.toInt(), 10)
                    setTextColor(0xffffbd78.toInt())
                },
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (btnRow.childCount > 0) marginStart = dp(10) },
            )
        } else if (hasSaved) {
            btnRow.addView(
                button(ExportV3Text.LIVE.text(this), primary = true) {
                    dialog.dismiss()
                    val mode = EffectStageMode.from(uiState.lastEffect)
                    if (batchRow != null) {
                        selectBatch(rowKey, explicitJobId = null, mode = mode, openFullscreen = !responsive.split, autoPlay = true)
                    } else {
                        selectSingle(rowKey, mode, openFullscreen = !responsive.split, autoPlay = true)
                    }
                }.apply {
                    background = surface(FilmroomPalette.accent, 10)
                    setTextColor(FilmroomPalette.onAccent)
                },
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (btnRow.childCount > 0) marginStart = dp(10) },
            )
        }
        if (btnRow.childCount > 0) content.addView(btnRow)

        activeSheetDialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setNegativeButton(ExportV3Text.CLOSE.text(this), null)
            .create()
            .presentSheet(ExportV3Text.EXPORT_DETAILS.text(this), content)
        dialog.setOnDismissListener { if (activeSheetDialog === dialog) activeSheetDialog = null }
        activeSheetDialog = dialog
    }

    // --- Task & History Actions (preserved 100% from original ExportQueueActivity) ---
    private fun historyRemovable(job: ExportJob): Boolean {
        val protected = currentProjection?.protectedBatches ?: emptySet()
        return ExportQueueProjector.isHistoryRemovable(job, protected, busyBatches)
    }

    private fun historyDialog(job: ExportJob?) {
        val q = queue ?: return
        val ids = if (job == null) {
            renderedJobs.filter { historyRemovable(it) }.map { it.id }.toSet()
        } else {
            setOf(job.id)
        }
        val snapshots = q.historySnapshot(ids)
        val preview = job?.takeIf { it.mediaUri == snapshots.singleOrNull()?.mediaUri }
            ?.let { queueAdapter.findSingleHistoryPreview(it.id) ?: imageLoader.findQuickFinishedThumb(it) }
        historyFlow.request(
            if (job == null) ExportHistoryAction.CLEAR else ExportHistoryAction.SINGLE,
            snapshots,
            preview,
        )
    }

    private fun deleteBatchRecords(rowKey: String) {
        val q = queue ?: return
        val row = currentProjection?.batchesByKey?.get(rowKey) ?: return
        val receivingMore = row.tag.id in receiving
        if (rowKey in busyBatches || historyFlow.busy || receivingMore || row.canCancel) return
        val shown = row.jobs.associateBy { it.id }
        val snapshots = q.historySnapshot(shown.keys)
        val current = q.jobs.value.filter { it.batch?.id == row.tag.id }
        if (snapshots.size != row.jobs.size || row.tag.id in q.batchIntakes.value ||
            current.size != row.jobs.size || current.any { job ->
                val displayed = shown[job.id]
                displayed !== job && displayed?.copy(completionViewed = job.completionViewed) != job
            }
        ) {
            toast(HistoryText.PROTECTED.text(this))
            return
        }
        historyFlow.request(ExportHistoryAction.SINGLE, snapshots, batch = row)
    }

    private fun confirmCancelSingle(id: String) {
        activeSheetDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle(L10n.text(R.string.text_4c777c000d4a))
            .setMessage(L10n.text(R.string.text_a008667aeb14))
            .setNegativeButton(L10n.text(R.string.text_670ec25af841), null)
            .setPositiveButton(L10n.text(R.string.text_537d17f1c531)) { _, _ -> runSingleAction(id, retry = false) }
            .show()
        dialog.setOnDismissListener { if (activeSheetDialog === dialog) activeSheetDialog = null }
        activeSheetDialog = dialog
    }

    private fun confirmCancelBatch(rowKey: String) {
        activeSheetDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.batch_queue_confirm)
            .setMessage(R.string.batch_queue_message)
            .setNegativeButton(getString(R.string.text_670ec25af841), null)
            .setPositiveButton(R.string.batch_queue_cancel) { _, _ -> runBatchAction(rowKey, retry = false) }
            .show()
        dialog.setOnDismissListener { if (activeSheetDialog === dialog) activeSheetDialog = null }
        activeSheetDialog = dialog
    }

    private fun runSingleAction(id: String, retry: Boolean) {
        val q = queue ?: return
        if (!busySingleIds.add(id)) return
        val job = q.jobs.value.firstOrNull { it.id == id } ?: run {
            busySingleIds.remove(id)
            return
        }
        val presentation = ExportJobPresentation.from(job)
        val allowed = if (retry) presentation.canRetry else presentation.canCancel
        if (!allowed) {
            busySingleIds.remove(id)
            return
        }
        rootContainer.haptic()
        render(renderedJobs)
        lifecycleScope.launch {
            var started = false
            var intake: java.io.Closeable? = null
            try {
                if (retry) {
                    val lease = ExportQueue.beginIntake(this@ExportQueueActivity)
                    intake = lease
                    withContext(Dispatchers.IO) { q.retry(id, lease.generation) }
                    started = true
                } else {
                    withContext(NonCancellable + Dispatchers.IO) { q.cancel(id) }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                toast(L10n.text(if (retry) R.string.toast_resume else R.string.toast_cancel_failed))
            } finally {
                if (retry && !started) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
                            q.store.change(id) {
                                if (it.state == ExportJobState.RETRY) {
                                    it.copy(state = ExportJobState.PAUSED, message = L10n.text(R.string.text_2d968e781718))
                                } else it
                            }
                        }
                    }
                }
                intake?.close()
                busySingleIds.remove(id)
                if (!isDestroyed) render(q.jobs.value)
            }
        }
    }

    private fun runBatchAction(rowKey: String, retry: Boolean) {
        val q = queue ?: return
        val row = currentProjection?.batchesByKey?.get(rowKey) ?: return
        if (!busyBatches.add(rowKey)) return
        render(renderedJobs)
        lifecycleScope.launch {
            var lease: ExportQueue.IntakeLease? = null
            try {
                if (retry) {
                    val intake = ExportQueue.beginIntake(this@ExportQueueActivity)
                    lease = intake
                    withContext(NonCancellable + Dispatchers.IO) {
                        for (item in row.jobs) {
                            if (item.batchRetryable) q.retry(item.id, intake.generation)
                        }
                    }
                } else {
                    q.cancelBatch(row.tag.id, allowResume = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(getString(if (retry) R.string.toast_resume else R.string.toast_cancel_failed))
            } finally {
                lease?.close()
                busyBatches.remove(rowKey)
                if (!isDestroyed) render(q.jobs.value)
            }
        }
    }

    private fun refreshArchivedPhotos() {
        archivedUnavailableIds.clear()
        if (::queueAdapter.isInitialized) queueAdapter.refreshArchivedVisuals()
        render(renderedJobs)
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun decodeThumbnail(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val edge = when {
            NegativePreviewStore.isNegative(file) -> NegativePreviewStore.MAX_EDGE
            file.name == "final-preview.jpg" -> ExportFinalPreview.MAX_EDGE
            file.name.startsWith("scan-preview-") -> ScanPreviewStore.MAX_EDGE
            else -> 480
        }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > edge) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}

internal data class ExportJobPresentation(val status: String, val progress: String, val canRetry: Boolean, val canCancel: Boolean) {
    companion object {
        fun from(job: ExportJob): ExportJobPresentation {
            if (job.archivedHistory) {
                return ExportJobPresentation(
                    L10n.text(R.string.backup_history_archived),
                    L10n.text(R.string.backup_history_archived),
                    false,
                    false,
                )
            }
            return ExportJobPresentation(
                when (job.state) {
                    ExportJobState.PENDING, ExportJobState.RETRY -> L10n.text(R.string.text_8fb3a3261b43)
                    ExportJobState.RUNNING -> L10n.text(R.string.text_9aaf67962338)
                    ExportJobState.PAUSED -> if (job.inputReady) L10n.text(R.string.text_eb0c326b60ae) else L10n.text(R.string.text_544c342feaf0)
                    ExportJobState.COMPLETED -> L10n.text(R.string.text_1bd91a7d0c53)
                    ExportJobState.FAILED -> L10n.text(R.string.text_6e4445df6957)
                    ExportJobState.CANCELLED -> L10n.text(R.string.text_a37778f17c5f)
                },
                when (job.state) {
                    ExportJobState.PENDING, ExportJobState.RETRY -> L10n.text(R.string.text_8fb3a3261b43)
                    ExportJobState.COMPLETED -> L10n.text(R.string.text_1bd91a7d0c53)
                    ExportJobState.CANCELLED -> L10n.text(R.string.text_a37778f17c5f)
                    ExportJobState.FAILED -> L10n.text(R.string.text_a15bc3b4bd3e, job.progress.label, job.progress.displayStage) +
                        (job.progress.displayPercent?.let { " · $it%" } ?: "")
                    else -> job.progress.compactText
                },
                job.canRetry && job.state in setOf(ExportJobState.PAUSED, ExportJobState.FAILED),
                !job.terminal,
            )
        }
    }
}

internal data class ExportPreviewSelection(val file: File?, val label: String) {
    companion object {
        fun select(
            dir: File,
            state: ExportJobState,
            stage: Int = 8,
            stageFourComplete: Boolean = false,
            negativeName: String? = null,
        ): ExportPreviewSelection {
            val scan = if ((state == ExportJobState.RUNNING && stage >= 6) || state == ExportJobState.COMPLETED) {
                ScanPreviewStore.select(dir)
            } else null
            val final = File(dir, "final-preview.jpg")
            val negative = NegativePreviewStore.select(dir, negativeName)
            val original = File(dir, "original-preview.jpg")
            return when {
                state == ExportJobState.COMPLETED && final.isFile && final.length() > 0 ->
                    ExportPreviewSelection(final, L10n.text(R.string.text_1a418b9270f7))
                scan != null ->
                    ExportPreviewSelection(scan, L10n.text(R.string.export_progress_preview))
                (stage >= 5 || (stage == 4 && stageFourComplete)) &&
                    state !in setOf(ExportJobState.CANCELLED, ExportJobState.COMPLETED) &&
                    negative != null ->
                    ExportPreviewSelection(negative, L10n.text(R.string.text_37eb7c18d5ef))
                original.isFile && original.length() > 0 ->
                    ExportPreviewSelection(original, L10n.text(R.string.text_0b00a78a5faa))
                else ->
                    ExportPreviewSelection(null, L10n.text(R.string.text_e3c1f7706839))
            }
        }
    }
}

/** Original 24-unit vector paths, matched 1.7-unit round strokes. No borrowed glyphs. */
internal class HistoryActionIcon(private val color: Int, private val clear: Boolean) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 1.7f
        strokeCap = android.graphics.Paint.Cap.ROUND
        strokeJoin = android.graphics.Paint.Join.ROUND
        color = this@HistoryActionIcon.color
    }

    override fun draw(c: android.graphics.Canvas) {
        val save = c.save()
        c.translate(bounds.left.toFloat(), bounds.top.toFloat())
        c.scale(bounds.width() / 24f, bounds.height() / 24f)
        val p = android.graphics.Path()
        if (clear) {
            p.moveTo(4f, 5f); p.lineTo(20f, 5f)
            p.moveTo(4f, 10f); p.lineTo(17f, 10f)
            p.moveTo(4f, 15f); p.lineTo(10f, 15f)
            p.moveTo(4f, 20f); p.lineTo(9f, 20f)
            p.moveTo(15f, 15f); p.lineTo(21f, 21f)
            p.moveTo(21f, 15f); p.lineTo(15f, 21f)
        } else {
            p.moveTo(4f, 6f); p.lineTo(20f, 6f)
            p.moveTo(9f, 6f); p.lineTo(9f, 3f); p.lineTo(15f, 3f); p.lineTo(15f, 6f)
            p.moveTo(6f, 6f); p.lineTo(7f, 21f); p.lineTo(17f, 21f); p.lineTo(18f, 6f)
            p.moveTo(10f, 10f); p.lineTo(10.5f, 17f)
            p.moveTo(14f, 10f); p.lineTo(13.5f, 17f)
        }
        c.drawPath(p, paint)
        c.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
