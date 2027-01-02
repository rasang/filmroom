package dev.filmroom.exportui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.filmroom.R
import dev.filmroom.effects.EffectActionBar
import dev.filmroom.effects.EffectControls
import dev.filmroom.effects.EffectPreviewStage
import dev.filmroom.effects.EffectStageController
import dev.filmroom.effects.EffectStageHost
import dev.filmroom.effects.EffectStageMode
import dev.filmroom.effects.StaticZoomImageView
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.ExportV3Icon
import dev.filmroom.ui.ExportV3Text
import dev.filmroom.ui.FilmroomPalette
import kotlin.math.roundToInt

internal interface ExportPreviewPaneCallbacks {
    fun currentJobs(): List<ExportJob>
    fun stockNameFor(job: ExportJob): String
    fun formatSummaryFor(job: ExportJob): String
    fun onSelectMode(mode: EffectStageMode)
    fun onCommitExportMode(mode: EffectStageMode)
    fun onPickBatchPhoto(job: ExportJob, userInitiated: Boolean)
    fun onEnterFullscreen()
    fun onCloseFullscreen()
    fun onOpenSystemGallery(job: ExportJob)
    fun onOpenDetails(rowKey: String)
    fun onRetrySelected(rowKey: String)
    fun onExportBusyChanged(busy: Boolean)
    fun onLeaveAfterExportCancel()
    fun onArchivedAccessNeeded(jobId: String)
    fun onLiveInitialized()
}

/**
 * Shared finished-photo preview and Live control pane.
 * Mounted once inside ExportQueueActivity's persistent root container so transitioning
 * between split right-pane and fullscreen NEVER detaches the EffectPreview GLSurfaceView.
 */
internal class ExportPreviewPane(
    private val activity: ComponentActivity,
    private val imageLoader: ExportListImageLoader,
    private val callbacks: ExportPreviewPaneCallbacks,
) : LinearLayout(activity) {

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).roundToInt()

    private fun roundedShape(fill: Int, radiusDp: Int, strokeDp: Float = 0f, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusDp * resources.displayMetrics.density
            if (strokeDp > 0f && strokeColor != 0) {
                setStroke((strokeDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1), strokeColor)
            }
        }

    // Left vertical divider visible only in split right-pane mode.
    private val splitDivider = View(activity).apply {
        setBackgroundColor(0xff323232.toInt())
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val contentCol = LinearLayout(activity).apply {
        orientation = VERTICAL
    }

    // --- Header (adapts cleanly between Split right-pane and Fullscreen) ---
    private val headerBar = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val closeFullscreenBtn = ImageButton(activity).apply {
        tag = "preview-close"
        setImageDrawable(ExportV3Icon(ExportV3Icon.Kind.CLOSE, 0xfff4f3f1.toInt()))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = RippleDrawable(ColorStateList.valueOf(0x24ffffff), null, roundedShape(Color.WHITE, 24))
        contentDescription = ExportV3Text.CLOSE_PREVIEW.text(activity)
        visibility = GONE
        setOnClickListener { callbacks.onCloseFullscreen() }
    }
    private val summaryCol = LinearLayout(activity).apply {
        orientation = VERTICAL
    }
    private val headerTitle = TextView(activity).apply {
        tag = "preview-title"
        textSize = 17f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(0xfff4f3f1.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }
    private val headerSub = TextView(activity).apply {
        tag = "preview-subtitle"
        textSize = 13f
        setTextColor(0xffafafaf.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }
    private val fullscreenIndexBadge = TextView(activity).apply {
        tag = "preview-index"
        textSize = 14f
        setTextColor(0xffafafaf.toInt())
        includeFontPadding = false
        visibility = GONE
    }
    private val systemGalleryBtn = Button(activity).apply {
        tag = "preview-system-gallery"
        text = ExportV3Text.SYSTEM_GALLERY.text(activity)
        contentDescription = ExportV3Text.SYSTEM_GALLERY.text(activity)
        isAllCaps = false
        textSize = 13.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(0xffe8e8e6.toInt())
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        gravity = Gravity.CENTER
        includeFontPadding = false
        stateListAnimator = null
        elevation = 0f
        backgroundTintList = null
        val bg = roundedShape(0x0fffffff, 12, 1f, 0x12ffffff)
        background = InsetDrawable(RippleDrawable(ColorStateList.valueOf(0x28ffffff), bg, null), 0, dp(5), 0, dp(5))
        setPadding(dp(11), dp(6), dp(11), dp(6))
        compoundDrawablePadding = dp(5)
        val albumIcon = ExportV3Icon(ExportV3Icon.Kind.ALBUM, 0xffe8e8e6.toInt()).apply {
            setBounds(0, 0, dp(19), dp(19))
        }
        val outIcon = ExportV3Icon(ExportV3Icon.Kind.OUTGOING, 0xb8e8e8e6.toInt()).apply {
            setBounds(0, 0, dp(13), dp(13))
        }
        setCompoundDrawablesRelative(albumIcon, null, outIcon, null)
        setOnClickListener {
            val active = boundTarget?.activeJob ?: return@setOnClickListener
            callbacks.onOpenSystemGallery(active)
        }
    }
    private val infoBtn = ImageButton(activity).apply {
        tag = "preview-info"
        setImageDrawable(ExportV3Icon(ExportV3Icon.Kind.INFO, 0xffc1c1c1.toInt()))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(13), dp(13), dp(13), dp(13))
        background = RippleDrawable(ColorStateList.valueOf(0x24ffffff), null, roundedShape(Color.WHITE, 24))
        contentDescription = ExportV3Text.EXPORT_DETAILS.text(activity)
        setOnClickListener {
            boundTarget?.rowKey?.let { callbacks.onOpenDetails(it) }
        }
    }

    // --- Stage container (persistent single EffectPreviewStage!) ---
    private val stageFrame = FrameLayout(activity).apply {
        tag = "preview-stage-frame"
        background = roundedShape(0xff101010.toInt(), 15)
        clipToOutline = true
    }
    internal val staticImageView = StaticZoomImageView(activity).apply {
        tag = "preview-static-image"
    }
    private lateinit var controller: EffectStageController

    internal val previewStage: EffectPreviewStage = object : EffectPreviewStage(activity) {
        override fun onDetachedFromWindow() {
            if (::controller.isInitialized) controller.onStageDetached()
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (::controller.isInitialized) controller.onStageSizeChanged(w, h, oldw, oldh)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (!::controller.isInitialized) return super.dispatchTouchEvent(event)
            return controller.handleStageTouchEvent(event) { super.dispatchTouchEvent(it) }
        }
    }.apply { tag = "preview-effect-stage" }

    private val prevBtn = ImageButton(activity).apply {
        tag = "preview-prev"
        setImageDrawable(ExportV3Icon(ExportV3Icon.Kind.PREV, Color.WHITE))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(13), dp(13), dp(13), dp(13))
        background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(0x30ffffff), roundedShape(0xab282826.toInt(), 18, 1f, 0x0cffffff), null),
            dp(6),
            dp(6),
            dp(6),
            dp(6),
        )
        contentDescription = ExportV3Text.PREV_PHOTO.text(activity)
        visibility = GONE
        setOnClickListener { controller.navigateByStep(-1) }
    }
    private val nextBtn = ImageButton(activity).apply {
        tag = "preview-next"
        setImageDrawable(ExportV3Icon(ExportV3Icon.Kind.NEXT, Color.WHITE))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(13), dp(13), dp(13), dp(13))
        background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(0x30ffffff), roundedShape(0xab282826.toInt(), 18, 1f, 0x0cffffff), null),
            dp(6),
            dp(6),
            dp(6),
            dp(6),
        )
        contentDescription = ExportV3Text.NEXT_PHOTO.text(activity)
        visibility = GONE
        setOnClickListener { controller.navigateByStep(1) }
    }
    private val expandBtn = ImageButton(activity).apply {
        tag = "preview-expand"
        setImageDrawable(ExportV3Icon(ExportV3Icon.Kind.EXPAND, 0xffeeeeee.toInt()))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(13), dp(13), dp(13), dp(13))
        background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(0x30ffffff), roundedShape(0xb81e1e1d.toInt(), 11, 1f, 0x13ffffff), null),
            dp(5),
            dp(5),
            dp(5),
            dp(5),
        )
        contentDescription = ExportV3Text.FULLSCREEN_PREVIEW.text(activity)
        visibility = GONE
        setOnClickListener { callbacks.onEnterFullscreen() }
    }

    // Not-ready overlay when selected row has no saved finished photo (failed / running / cancelled / empty batch).
    private val notReadyBox = LinearLayout(activity).apply {
        tag = "preview-not-ready"
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(20), dp(20), dp(20))
        visibility = GONE
    }
    private val notReadyIcon = ImageView(activity).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val notReadyTitle = TextView(activity).apply {
        textSize = 18f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(0xfff4f3f1.toInt())
        gravity = Gravity.CENTER
    }
    private val notReadyDesc = TextView(activity).apply {
        textSize = 14f
        setTextColor(0xffcacaca.toInt())
        gravity = Gravity.CENTER
    }
    private val notReadyAction = Button(activity).apply {
        tag = "preview-not-ready-action"
        isAllCaps = false
        textSize = 14f
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(18), dp(8), dp(18), dp(8))
        stateListAnimator = null
        backgroundTintList = null
    }

    private val statusView = TextView(activity).apply {
        tag = "preview-status"
        setTextColor(FilmroomPalette.muted)
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        visibility = GONE
    }

    // --- Independent horizontal RecyclerView filmstrip ---
    private val filmstripAdapter = ExportFilmstripAdapter(activity, imageLoader) { picked ->
        callbacks.onPickBatchPhoto(picked, userInitiated = true)
    }
    private val filmstripLayoutManager = LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false)
    private val filmstripView = object : RecyclerView(activity) {
        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            return super.onInterceptTouchEvent(e)
        }
    }.apply {
        tag = "preview-filmstrip"
        layoutManager = filmstripLayoutManager
        adapter = filmstripAdapter
        itemAnimator = null
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        visibility = GONE
    }

    // --- Bottom controls (scrollable cap on short windows / huge fonts) ---
    private val liveOriginalAudioSwitch: Switch = EffectControls.audioToggle(
        activity,
        if (L10n.language(activity).startsWith("zh")) "Live 原声" else "Live original audio",
    ).apply {
        tag = "preview-live-audio"
        visibility = GONE
    }
    private val pairVideoButton: Button = EffectControls.button(
        activity,
        if (L10n.language(activity).startsWith("zh")) "选择原 Live 视频" else "Select original Live video",
        "live",
        false,
    ) {}.apply {
        tag = "preview-pair-video"
        visibility = GONE
    }
    private val extrasBar = EffectActionBar(activity).apply {
        addView(liveOriginalAudioSwitch)
        addView(pairVideoButton)
    }

    private val modeStaticBtn = createModeButton(EffectStageMode.STATIC, ExportV3Text.STILL.text(activity), "preview-mode-static")
    private val modeTableBtn = createModeButton(EffectStageMode.LIGHT_TABLE, ExportV3Text.LIGHT_TABLE.text(activity), "preview-mode-table")
    private val modeFinderBtn = createModeButton(EffectStageMode.OPTICAL_LEAK, ExportV3Text.VIEWFINDER.text(activity), "preview-mode-finder")
    private val modeGroup = LinearLayout(activity).apply {
        tag = "preview-mode-group"
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = InsetDrawable(roundedShape(0xff282828.toInt(), 12), 0, dp(2), 0, dp(2))
        setPadding(dp(3), 0, dp(3), 0)
        contentDescription = ExportV3Text.PREVIEW_MODE_GROUP.text(activity)
        addView(modeStaticBtn, LayoutParams(0, dp(48), 1f))
        addView(modeTableBtn, LayoutParams(0, dp(48), 1f).apply { marginStart = dp(2) })
        addView(modeFinderBtn, LayoutParams(0, dp(48), 1f).apply { marginStart = dp(2) })
    }

    internal val replayButton = Button(activity).apply {
        tag = "preview-replay"
        text = ExportV3Text.REPLAY.text(activity)
        contentDescription = ExportV3Text.REPLAY_LIVE.text(activity)
        isAllCaps = false
        textSize = 13.5f
        gravity = Gravity.CENTER
        includeFontPadding = false
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        compoundDrawablePadding = dp(5)
        stateListAnimator = null
        elevation = 0f
        backgroundTintList = null
        setOnClickListener { controller.replay() }
    }

    internal val exportVideoButton = Button(activity).apply {
        tag = "preview-export-video"
        text = ExportV3Text.EXPORT_VIDEO.text(activity)
        contentDescription = ExportV3Text.EXPORT_VIDEO.text(activity)
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        compoundDrawablePadding = dp(6)
        stateListAnimator = null
        elevation = 0f
        backgroundTintList = null
        setOnClickListener { controller.chooseExport(live = false) }
    }

    internal val exportLiveButton = Button(activity).apply {
        tag = "preview-export-live"
        text = ExportV3Text.EXPORT_LIVE_PHOTO.text(activity)
        contentDescription = ExportV3Text.EXPORT_LIVE_PHOTO.text(activity)
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        compoundDrawablePadding = dp(6)
        stateListAnimator = null
        elevation = 0f
        backgroundTintList = null
        setOnClickListener { controller.chooseExport(live = true) }
    }

    private val modesRow = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val outputsRow = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private var lastDockLayoutKey = ""
    private val dockContainer = object : LinearLayout(activity) {
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0) return
            val wDp = (w / resources.displayMetrics.density).roundToInt()
            if (isInLayout) {
                post {
                    if (width > 0) applyDockResponsive((width / resources.displayMetrics.density).roundToInt())
                }
            } else {
                applyDockResponsive(wDp)
            }
        }
    }.apply {
        tag = "preview-dock"
        orientation = VERTICAL
    }

    private val controlsInner = LinearLayout(activity).apply {
        orientation = VERTICAL
        addView(extrasBar, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        addView(dockContainer, LayoutParams(-1, -2))
    }

    private val controlsScroll = object : ScrollView(activity) {
        override fun onMeasure(w: Int, h: Int) {
            val availH = MeasureSpec.getSize(h)
            val cap = if (availH > 0) (availH * 0.45f).toInt().coerceAtLeast(dp(96)) else dp(240)
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        addView(controlsInner, FrameLayout.LayoutParams(-1, -2))
    }

    // Current bound presentation parameters
    private var boundTarget: ExportPreviewTarget? = null
    private var boundMode: EffectStageMode = EffectStageMode.STATIC
    private var boundFullscreen: Boolean = false
    private var boundResponsive: ExportResponsiveSpec = ExportResponsiveSpec.compute(412, 800, 1f)
    private var stageOverlayActive = false
    private var lastFilmstripBatchId: String? = null
    private var lastFilmstripActiveId: String? = null
    private var lastStyledMode: EffectStageMode = EffectStageMode.STATIC
    private var lastStyledReady = false
    private var lastStyledLiveUnavailable = false
    private var lastStyledLiveDeviceBlocked = false
    private var hideModeIcons = false
    private var hideReplayLabel = false

    val stageController: EffectStageController get() = controller

    init {
        orientation = HORIZONTAL
        setBackgroundColor(0xff1b1b1b.toInt())

        // Header layout
        summaryCol.addView(headerTitle, LayoutParams(-1, -2))
        summaryCol.addView(headerSub, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        headerBar.addView(closeFullscreenBtn, LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
        headerBar.addView(summaryCol, LayoutParams(0, -2, 1f))
        headerBar.addView(fullscreenIndexBadge, LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        headerBar.addView(systemGalleryBtn, LayoutParams(-2, dp(48)))
        headerBar.addView(infoBtn, LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })

        // Stage layout
        previewStage.addView(staticImageView, FrameLayout.LayoutParams(-1, -1))
        stageFrame.addView(previewStage, FrameLayout.LayoutParams(-1, -1))

        notReadyBox.addView(notReadyIcon, LayoutParams(dp(30), dp(30)))
        notReadyBox.addView(notReadyTitle, LayoutParams(-2, -2).apply { topMargin = dp(10) })
        notReadyBox.addView(notReadyDesc, LayoutParams(-2, -2).apply { topMargin = dp(6) })
        notReadyBox.addView(notReadyAction, LayoutParams(-2, dp(48)).apply { topMargin = dp(12) })
        stageFrame.addView(notReadyBox, FrameLayout.LayoutParams(-1, -1))

        stageFrame.addView(prevBtn, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.START).apply {
            marginStart = dp(6)
        })
        stageFrame.addView(nextBtn, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.END).apply {
            marginEnd = dp(6)
        })
        stageFrame.addView(expandBtn, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = dp(8)
            bottomMargin = dp(8)
        })
        stageFrame.addView(statusView, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        // Initial dock structure (2-row default, auto-adjusts to 1-row when width >= 620dp)
        modesRow.addView(modeGroup, LayoutParams(0, -2, 1f))
        modesRow.addView(replayButton, LayoutParams(-2, dp(48)).apply { marginStart = dp(6) })
        outputsRow.addView(exportVideoButton, LayoutParams(0, dp(48), 1f))
        outputsRow.addView(exportLiveButton, LayoutParams(0, dp(48), 1.18f).apply { marginStart = dp(8) })
        dockContainer.addView(modesRow, LayoutParams(-1, -2))
        dockContainer.addView(outputsRow, LayoutParams(-1, -2).apply { topMargin = dp(6) })

        contentCol.addView(headerBar, LayoutParams(-1, -2))
        contentCol.addView(stageFrame, LayoutParams(-1, 0, 1f))
        contentCol.addView(filmstripView, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        contentCol.addView(controlsScroll, LayoutParams(-1, -2).apply { topMargin = dp(8) })

        addView(splitDivider, LayoutParams(dp(1), -1))
        addView(contentCol, LayoutParams(0, -1, 1f))

        controller = EffectStageController(
            object : EffectStageHost {
                override val activity: ComponentActivity get() = this@ExportPreviewPane.activity
                override val stage: EffectPreviewStage get() = previewStage
                override val staticImageView: StaticZoomImageView get() = this@ExportPreviewPane.staticImageView
                override val statusView: TextView get() = this@ExportPreviewPane.statusView
                override val replayButton: Button get() = this@ExportPreviewPane.replayButton
                override val exportButton: Button get() = exportVideoButton
                override val livePhotoButton: Button get() = exportLiveButton
                override val controlsContainer: View get() = controlsScroll
                override val liveOriginalAudioSwitch: Switch get() = this@ExportPreviewPane.liveOriginalAudioSwitch
                override val pairVideoButton: Button get() = this@ExportPreviewPane.pairVideoButton
                override val imageLoader: ExportListImageLoader get() = this@ExportPreviewPane.imageLoader

                override fun currentJobs(): List<ExportJob> = callbacks.currentJobs()
                override fun stockNameFor(job: ExportJob): String = callbacks.stockNameFor(job)
                override fun formatSummaryFor(job: ExportJob): String = callbacks.formatSummaryFor(job)
                override fun isFullscreen(): Boolean = boundFullscreen
                override fun onModeChanged(mode: EffectStageMode) {
                    boundMode = mode
                    styleModeButtons()
                    callbacks.onSelectMode(mode)
                }
                override fun onCommitExportMode(mode: EffectStageMode) {
                    boundMode = mode
                    styleModeButtons()
                    callbacks.onCommitExportMode(mode)
                }
                override fun onPhotoNavigated(job: ExportJob, userInitiated: Boolean) {
                    callbacks.onPickBatchPhoto(job, userInitiated = userInitiated)
                }
                override fun onStaticPhotoTapped() {
                    if (boundFullscreen) {
                        staticImageView.toggleZoom()
                    } else {
                        callbacks.onEnterFullscreen()
                    }
                }
                override fun onExportBusyChanged(busy: Boolean) {
                    val navAlpha = if (busy) 0.35f else 1f
                    prevBtn.isEnabled = !busy
                    nextBtn.isEnabled = !busy
                    expandBtn.isEnabled = !busy
                    prevBtn.alpha = navAlpha
                    nextBtn.alpha = navAlpha
                    expandBtn.alpha = navAlpha
                    modeStaticBtn.isEnabled = !busy
                    modeTableBtn.isEnabled = !busy
                    modeFinderBtn.isEnabled = !busy
                    filmstripView.isEnabled = !busy
                    filmstripView.alpha = navAlpha
                    callbacks.onExportBusyChanged(busy)
                }
                override fun onOverlayVisibilityChanged(visible: Boolean) {
                    stageOverlayActive = visible
                    updateStageOverlayChrome()
                }
                override fun onLeaveAfterExportCancel() {
                    callbacks.onLeaveAfterExportCancel()
                }
                override fun onArchivedAccessNeeded(jobId: String) {
                    callbacks.onArchivedAccessNeeded(jobId)
                }
                override fun onStyleControls(
                    mode: EffectStageMode,
                    ready: Boolean,
                    working: Boolean,
                    liveUnavailable: Boolean,
                    liveDeviceBlocked: Boolean,
                ) {
                    lastStyledMode = mode
                    lastStyledReady = ready
                    lastStyledLiveUnavailable = liveUnavailable
                    lastStyledLiveDeviceBlocked = liveDeviceBlocked
                    applyDockButtonVisuals()
                }
                override fun onLiveInitialized() {
                    callbacks.onLiveInitialized()
                }
            },
        )
        styleModeButtons()
        applyDockButtonVisuals()
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        val dirScale = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
        prevBtn.scaleX = dirScale
        nextBtn.scaleX = dirScale
    }

    private fun createModeButton(mode: EffectStageMode, label: String, viewTag: String): Button =
        Button(activity).apply {
            tag = viewTag
            text = label
            contentDescription = label
            isAllCaps = false
            textSize = 13.5f
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            compoundDrawablePadding = dp(5)
            stateListAnimator = null
            elevation = 0f
            backgroundTintList = null
            setOnClickListener {
                if (controller.isExportBusy) return@setOnClickListener
                if (boundMode == mode && mode != EffectStageMode.STATIC) {
                    controller.replay()
                } else {
                    callbacks.onSelectMode(mode)
                }
            }
        }

    fun bind(
        target: ExportPreviewTarget?,
        mode: EffectStageMode,
        fullscreen: Boolean,
        responsive: ExportResponsiveSpec,
        autoPlay: Boolean,
        userInitiated: Boolean,
    ) {
        val prevFullscreen = boundFullscreen
        if (controller.isExportBusy) {
            // Preserve the exporting job, mode, title, filmstrip, and controls until export finishes;
            // only adapt split/fullscreen chrome and zoom capability.
            boundFullscreen = fullscreen
            boundResponsive = responsive
            applyPresentationChrome(fullscreen, responsive)
            closeFullscreenBtn.visibility = if (fullscreen) VISIBLE else GONE
            infoBtn.visibility = if (fullscreen || boundTarget == null) GONE else VISIBLE
            updateStageOverlayChrome()
            if (prevFullscreen != fullscreen && !fullscreen) {
                staticImageView.resetZoom()
            }
            staticImageView.zoomEnabled = fullscreen
            return
        }

        boundTarget = target
        boundMode = mode
        boundFullscreen = fullscreen
        boundResponsive = responsive

        applyPresentationChrome(fullscreen, responsive)
        bindHeaderAndOverlays(target, fullscreen, responsive)
        bindFilmstrip(target, fullscreen, responsive)
        styleModeButtons()

        val ready = target?.isReady == true
        controlsScroll.visibility = if (ready) VISIBLE else GONE
        if (prevFullscreen != fullscreen && !fullscreen) {
            staticImageView.resetZoom()
        }
        staticImageView.zoomEnabled = fullscreen

        controller.bindTarget(
            target = target,
            mode = mode,
            autoPlay = autoPlay,
            userInitiated = userInitiated,
        )
        applyDockButtonVisuals()
    }

    private fun estimatedDockWidthDp(fullscreen: Boolean, responsive: ExportResponsiveSpec): Int =
        if (fullscreen) {
            (responsive.availableWidthDp - 32).coerceAtLeast(240)
        } else {
            val rightPaneDp = (responsive.availableWidthDp - responsive.leftPaneWidthDp - responsive.hingeGapDp).coerceAtLeast(240)
            val padH = if (responsive.narrowSplit) 14 else 20
            (rightPaneDp - padH * 2).coerceAtLeast(240)
        }

    private fun applyPresentationChrome(fullscreen: Boolean, responsive: ExportResponsiveSpec) {
        setBackgroundColor(if (fullscreen) 0xff0e0e0e.toInt() else 0xff1b1b1b.toInt())
        splitDivider.visibility = if (fullscreen || !responsive.split) GONE else VISIBLE

        val dirScale = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
        prevBtn.scaleX = dirScale
        nextBtn.scaleX = dirScale

        val hPad = when {
            fullscreen -> 0
            responsive.narrowSplit -> dp(14)
            else -> dp(20)
        }
        val bPad = when {
            fullscreen -> 0
            responsive.shortWindow -> dp(8)
            else -> dp(16)
        }
        contentCol.setPadding(hPad, 0, hPad, bPad)

        val headerH = when {
            fullscreen && responsive.shortWindow -> dp(46)
            fullscreen -> dp(60)
            responsive.shortWindow -> dp(55)
            else -> dp(76)
        }
        val headerLp = headerBar.layoutParams as LayoutParams
        if (headerLp.height != headerH) {
            headerLp.height = headerH
            headerBar.layoutParams = headerLp
        }
        if (fullscreen) {
            headerBar.setPaddingRelative(dp(8), 0, dp(12), 0)
        } else {
            headerBar.setPaddingRelative(dp(2), 0, 0, 0)
        }

        stageFrame.background = if (fullscreen) {
            roundedShape(0xff0e0e0e.toInt(), 0)
        } else {
            roundedShape(0xff101010.toInt(), 15)
        }

        val dockPadH = if (fullscreen) dp(16) else 0
        val dockPadB = if (fullscreen) dp(if (responsive.shortWindow) 8 else 14) else 0
        controlsInner.setPadding(dockPadH, 0, dockPadH, dockPadB)
        applyDockResponsive(estimatedDockWidthDp(fullscreen, responsive))
    }

    private fun updateStageOverlayChrome() {
        val target = boundTarget
        val ready = target?.isReady == true
        val hasMulti = target != null && target.isBatch && target.previewableMembers.size > 1
        val allowChrome = ready && !stageOverlayActive
        prevBtn.visibility = if (allowChrome && hasMulti) VISIBLE else GONE
        nextBtn.visibility = if (allowChrome && hasMulti) VISIBLE else GONE
        expandBtn.visibility = if (allowChrome && !boundFullscreen) VISIBLE else GONE
    }

    private fun bindHeaderAndOverlays(
        target: ExportPreviewTarget?,
        fullscreen: Boolean,
        responsive: ExportResponsiveSpec,
    ) {
        closeFullscreenBtn.visibility = if (fullscreen) VISIBLE else GONE
        infoBtn.visibility = if (fullscreen || target == null) GONE else VISIBLE

        if (target == null) {
            headerTitle.text = ExportV3Text.FILMROOM_PREVIEW.text(activity)
            headerSub.visibility = GONE
            fullscreenIndexBadge.visibility = GONE
            systemGalleryBtn.visibility = GONE
            notReadyBox.visibility = GONE
            updateStageOverlayChrome()
            return
        }

        val ready = target.isReady
        val posStr = if (target.isBatch && ready) "${target.activeOriginalIndex} / ${target.totalBatchCount}" else null

        if (fullscreen) {
            headerTitle.text = target.stockName
            headerTitle.textSize = 15.5f
            headerSub.visibility = GONE
            if (posStr != null) {
                fullscreenIndexBadge.visibility = VISIBLE
                fullscreenIndexBadge.text = posStr
            } else {
                fullscreenIndexBadge.visibility = GONE
            }
        } else {
            headerTitle.text = target.stockName
            headerTitle.textSize = if (responsive.narrowSplit) 16f else 18f
            fullscreenIndexBadge.visibility = GONE
            val hideSub = responsive.availableHeightDp <= 510
            headerSub.visibility = if (hideSub) GONE else VISIBLE
            headerSub.textSize = if (responsive.narrowSplit) 12f else 13f
            headerSub.text = listOfNotNull(posStr, target.formatLabel, target.colorSpaceLabel).joinToString(" · ")
        }

        systemGalleryBtn.visibility = if (ready) VISIBLE else GONE
        updateStageOverlayChrome()

        if (ready) {
            notReadyBox.visibility = GONE
            previewStage.visibility = VISIBLE
        } else {
            previewStage.visibility = GONE
            notReadyBox.visibility = VISIBLE
            val isFailed = target.rowJob.state == ExportJobState.FAILED || (target.batchRow?.failed ?: 0) > 0
            notReadyIcon.setImageDrawable(
                ExportV3Icon(
                    if (isFailed) ExportV3Icon.Kind.WARNING else ExportV3Icon.Kind.INFO,
                    if (isFailed) 0xfff59884.toInt() else 0xffafafaf.toInt(),
                ),
            )
            notReadyTitle.text = target.statusText
            notReadyDesc.text = target.detailText
            if (target.canRetry) {
                notReadyAction.text = if (target.rowJob.state == ExportJobState.PAUSED) {
                    L10n.text(R.string.text_7c9691192f1b)
                } else {
                    L10n.text(R.string.text_b8784c8dd563)
                }
                notReadyAction.setTextColor(0xffffbd78.toInt())
                notReadyAction.background = roundedShape(0xff473629.toInt(), 10)
                notReadyAction.setOnClickListener { callbacks.onRetrySelected(target.rowKey) }
            } else {
                notReadyAction.text = ExportV3Text.EXPORT_DETAILS.text(activity)
                notReadyAction.setTextColor(0xffededeb.toInt())
                notReadyAction.background = roundedShape(0xff343434.toInt(), 10)
                notReadyAction.setOnClickListener { callbacks.onOpenDetails(target.rowKey) }
            }
        }
    }

    private fun bindFilmstrip(
        target: ExportPreviewTarget?,
        fullscreen: Boolean,
        responsive: ExportResponsiveSpec,
    ) {
        val showStrip = target != null && target.isBatch && target.previewableMembers.size > 1
        filmstripView.visibility = if (showStrip) VISIBLE else GONE
        if (!showStrip) {
            lastFilmstripBatchId = null
            lastFilmstripActiveId = null
            filmstripAdapter.submitList(emptyList())
            return
        }
        val (thumbW, thumbH) = when {
            responsive.shortWindow -> 38 to 38
            fullscreen -> 49 to 53
            responsive.narrowSplit -> 54 to 54
            else -> 56 to 56
        }
        filmstripAdapter.updateThumbSize(thumbW, thumbH)
        val padH = if (fullscreen) dp(14) else dp(2)
        filmstripView.setPadding(padH, dp(2), padH, dp(2))
        filmstripView.clipToPadding = false

        val batchId = target!!.batchRow?.tag?.id ?: target.rowKey
        val activeId = target.activeJob?.id
        val shouldScroll = batchId != lastFilmstripBatchId || activeId != lastFilmstripActiveId
        lastFilmstripBatchId = batchId
        lastFilmstripActiveId = activeId

        val stripItems = target.previewableMembers.map { member ->
            ExportFilmstripAdapter.StripItem(
                jobId = member.id,
                displayIndex = requireNotNull(member.batch).index + 1,
                selected = member.id == activeId,
                revisionKey = "${member.id}:${member.state}:${member.inputReady}:${member.mediaUri}",
                job = member,
            )
        }
        val selectedPos = stripItems.indexOfFirst { it.selected }
        filmstripAdapter.submitList(stripItems) {
            if (!shouldScroll || selectedPos < 0) return@submitList
            if (filmstripView.width > 0) {
                val centerOffset = (filmstripView.width - dp(thumbW)) / 2
                filmstripLayoutManager.scrollToPositionWithOffset(selectedPos, centerOffset.coerceAtLeast(0))
            } else {
                filmstripView.scrollToPosition(selectedPos)
            }
        }
    }

    private fun applyDockResponsive(dockWidthDp: Int) {
        if (dockWidthDp <= 0) return
        val effectiveWidthDp = (dockWidthDp / boundResponsive.fontScale.coerceAtLeast(1f)).roundToInt()
        val singleRow = effectiveWidthDp >= 620
        val compactReplay = (singleRow && effectiveWidthDp <= 707) || (!singleRow && effectiveWidthDp <= 346)
        val noModeIcons = effectiveWidthDp <= 296
        val shortH = boundResponsive.shortWindow
        val key = "$singleRow:$compactReplay:$noModeIcons:$shortH"
        if (key == lastDockLayoutKey) return
        lastDockLayoutKey = key

        hideReplayLabel = compactReplay
        hideModeIcons = noModeIcons

        for (btn in listOf(modeStaticBtn, modeTableBtn, modeFinderBtn)) {
            val lp = btn.layoutParams as? LayoutParams ?: LayoutParams(0, dp(48), 1f)
            lp.height = dp(48)
            lp.width = if (singleRow) LayoutParams.WRAP_CONTENT else 0
            lp.weight = if (singleRow) 0f else 1f
            btn.layoutParams = lp
            btn.textSize = if (effectiveWidthDp <= 346) 13f else 13.5f
            val hPad = dp(if (effectiveWidthDp <= 346) 5 else if (singleRow && effectiveWidthDp <= 707) 9 else 11)
            btn.setPadding(hPad, dp(4), hPad, dp(4))
        }

        // Mutate container orientation and child LayoutParams in-place (never removeAllViews/addView).
        if (singleRow) {
            dockContainer.orientation = HORIZONTAL
            dockContainer.gravity = Gravity.CENTER_VERTICAL
            modeGroup.layoutParams = LayoutParams(-2, -2)
            replayButton.layoutParams = LayoutParams(-2, dp(48)).apply { marginStart = dp(6) }
            exportVideoButton.layoutParams = LayoutParams(-2, dp(48))
            exportLiveButton.layoutParams = LayoutParams(-2, dp(48)).apply { marginStart = dp(8) }
            modesRow.layoutParams = LayoutParams(0, -2, 1f)
            outputsRow.layoutParams = LayoutParams(-2, -2).apply { marginStart = dp(10) }
        } else {
            dockContainer.orientation = VERTICAL
            dockContainer.gravity = Gravity.NO_GRAVITY
            modeGroup.layoutParams = LayoutParams(0, -2, 1f)
            replayButton.layoutParams = LayoutParams(-2, dp(48)).apply { marginStart = dp(6) }
            exportVideoButton.layoutParams = LayoutParams(0, dp(48), 1f)
            exportLiveButton.layoutParams = LayoutParams(0, dp(48), 1.18f).apply { marginStart = dp(8) }
            modesRow.layoutParams = LayoutParams(-1, -2)
            outputsRow.layoutParams = LayoutParams(-1, -2).apply { topMargin = dp(if (shortH) 2 else 6) }
        }

        replayButton.text = if (hideReplayLabel) "" else ExportV3Text.REPLAY.text(activity)
        replayButton.compoundDrawablePadding = if (hideReplayLabel) 0 else dp(5)
        val replayPadH = dp(if (hideReplayLabel) 15 else 8)
        replayButton.setPadding(replayPadH, dp(6), replayPadH, dp(6))
        val outSize = if (effectiveWidthDp <= 296) 13f else 14f
        exportVideoButton.textSize = outSize
        exportLiveButton.textSize = outSize
        styleModeButtons()
        applyDockButtonVisuals()
    }

    private fun styleModeButtons() {
        val groupInsetV = dp(if (boundResponsive.shortWindow) 5 else 2)
        val btnInsetV = groupInsetV + dp(3)
        modeGroup.background = InsetDrawable(roundedShape(0xff282828.toInt(), 12), 0, groupInsetV, 0, groupInsetV)

        fun applyBtn(btn: Button, mode: EffectStageMode, iconKind: ExportV3Icon.Kind) {
            val active = boundMode == mode
            btn.isSelected = active
            val fill: Int
            val ink: Int
            if (active && mode == EffectStageMode.STATIC) {
                fill = 0xff454545.toInt()
                ink = Color.WHITE
            } else if (active) {
                fill = 0xff473829.toInt()
                ink = 0xffffbf7a.toInt()
            } else {
                fill = Color.TRANSPARENT
                ink = 0xffbfbebc.toInt()
            }
            btn.setTextColor(ink)
            btn.typeface = Typeface.create(if (active) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            val innerBg = if (fill != Color.TRANSPARENT) {
                roundedShape(fill, 9)
            } else {
                RippleDrawable(ColorStateList.valueOf(0x20ffffff), null, roundedShape(Color.WHITE, 9))
            }
            btn.background = InsetDrawable(innerBg, 0, btnInsetV, 0, btnInsetV)
            val icon = if (hideModeIcons) null else ExportV3Icon(iconKind, ink).apply {
                setBounds(0, 0, dp(16), dp(16))
            }
            btn.setCompoundDrawablesRelative(icon, null, null, null)
        }
        applyBtn(modeStaticBtn, EffectStageMode.STATIC, ExportV3Icon.Kind.PIC)
        applyBtn(modeTableBtn, EffectStageMode.LIGHT_TABLE, ExportV3Icon.Kind.TABLE)
        applyBtn(modeFinderBtn, EffectStageMode.OPTICAL_LEAK, ExportV3Icon.Kind.FOCUS)
    }

    private fun applyDockButtonVisuals() {
        val isStatic = lastStyledMode == EffectStageMode.STATIC
        val vInset = dp(if (boundResponsive.shortWindow) 5 else 2)

        if (isStatic) {
            // V3 strict STATIC styling: neutral gray fill, muted gray ink, alpha=1f, ZERO orange accent!
            val disabledBg = if (boundFullscreen) 0xff242424.toInt() else 0xff2a2a2a.toInt()
            val disabledInk = 0xff8f8f8f.toInt()
            val replayInk = 0xff808080.toInt()

            replayButton.alpha = 1f
            replayButton.setTextColor(replayInk)
            replayButton.background = null
            val rIcon = ExportV3Icon(ExportV3Icon.Kind.RESET, replayInk).apply { setBounds(0, 0, dp(17), dp(17)) }
            replayButton.setCompoundDrawablesRelative(rIcon, null, null, null)

            exportVideoButton.alpha = 1f
            exportVideoButton.setTextColor(disabledInk)
            exportVideoButton.background = InsetDrawable(roundedShape(disabledBg, 12), 0, vInset, 0, vInset)
            val mIcon = ExportV3Icon(ExportV3Icon.Kind.MOVIE, disabledInk).apply { setBounds(0, 0, dp(18), dp(18)) }
            exportVideoButton.setCompoundDrawablesRelative(mIcon, null, null, null)

            exportLiveButton.alpha = 1f
            exportLiveButton.setTextColor(disabledInk)
            exportLiveButton.background = InsetDrawable(roundedShape(disabledBg, 12), 0, vInset, 0, vInset)
            val lIcon = ExportV3Icon(ExportV3Icon.Kind.LIVE, disabledInk).apply { setBounds(0, 0, dp(19), dp(19)) }
            exportLiveButton.setCompoundDrawablesRelative(lIcon, null, null, null)
            return
        }

        // Motion mode (LIGHT_TABLE / OPTICAL_LEAK)
        val readyAlpha = if (lastStyledReady) 1f else 0.45f
        val replayInk = if (lastStyledReady) 0xffdad8d6.toInt() else 0xff808080.toInt()
        replayButton.alpha = 1f
        replayButton.setTextColor(replayInk)
        replayButton.background = RippleDrawable(ColorStateList.valueOf(0x20ffffff), null, roundedShape(Color.WHITE, 10))
        val rIcon = ExportV3Icon(ExportV3Icon.Kind.RESET, replayInk).apply { setBounds(0, 0, dp(17), dp(17)) }
        replayButton.setCompoundDrawablesRelative(rIcon, null, null, null)

        val videoPrimary = lastStyledLiveUnavailable
        val videoBg = if (videoPrimary) 0xffe8a662.toInt() else 0xff353535.toInt()
        val videoInk = if (videoPrimary) 0xff241a10.toInt() else 0xfff4f3f1.toInt()
        exportVideoButton.alpha = readyAlpha
        exportVideoButton.setTextColor(videoInk)
        exportVideoButton.background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(0x28ffffff), roundedShape(videoBg, 12), null),
            0,
            vInset,
            0,
            vInset,
        )
        val mIcon = ExportV3Icon(ExportV3Icon.Kind.MOVIE, videoInk).apply { setBounds(0, 0, dp(18), dp(18)) }
        exportVideoButton.setCompoundDrawablesRelative(mIcon, null, null, null)

        val livePrimary = !lastStyledLiveUnavailable && !lastStyledLiveDeviceBlocked
        val liveBg = if (livePrimary) 0xffe8a662.toInt() else 0xff353535.toInt()
        val liveInk = if (livePrimary) 0xff241a10.toInt() else 0xfff4f3f1.toInt()
        exportLiveButton.alpha = if (lastStyledLiveDeviceBlocked) 0.45f else readyAlpha
        exportLiveButton.setTextColor(liveInk)
        exportLiveButton.background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(0x28ffffff), roundedShape(liveBg, 12), null),
            0,
            vInset,
            0,
            vInset,
        )
        val lIcon = ExportV3Icon(ExportV3Icon.Kind.LIVE, liveInk).apply { setBounds(0, 0, dp(19), dp(19)) }
        exportLiveButton.setCompoundDrawablesRelative(lIcon, null, null, null)
    }
}
