package dev.filmroom.effects

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import dev.filmroom.R
import dev.filmroom.ui.ExportPanelViews
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.presentSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared by editor output and both motion export actions in the effect viewer. */
internal suspend fun Activity.chooseEffectExportSize(
    live: Boolean,
    notificationRow: View? = null,
    preview: Bitmap? = null,
    estimate: suspend () -> List<EffectExportOption>
): EffectExportQuality? = coroutineScope {
    if (isFinishing || isDestroyed) return@coroutineScope null
    val host = this@chooseEffectExportSize
    val ui = ExportPanelViews(host)
    val decision = CompletableDeferred<EffectExportQuality?>()
    var selected = EffectExportQuality.ORIGINAL
    val message = ui.hint(getString(R.string.effect_export_size_estimating))
    val choices = RadioGroup(host).apply { tag = "motion-sizes" }
    val content = ui.column()
    // Snapshot the current preview only. No second source decode or motion playback.
    preview?.takeUnless { it.isRecycled }?.let { source ->
        val scale = minOf(1.0, ui.dp(400).coerceAtMost(1024).toDouble() / maxOf(source.width, source.height))
        val snapshot = try {
            val small = Bitmap.createScaledBitmap(source, (source.width*scale).toInt().coerceAtLeast(1),
                (source.height*scale).toInt().coerceAtLeast(1), true)
            if (small === source) source.copy(Bitmap.Config.ARGB_8888, false) else small
        } catch (_: OutOfMemoryError) { null }
        if (snapshot != null) {
            val height = (resources.configuration.screenHeightDp * .25f).toInt().coerceIn(96,180)
            content.addView(ImageView(host).apply {
                tag = "motion-size-preview"
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = ui.shape(FilmroomPalette.inset,12)
                clipToOutline = true
                setImageBitmap(snapshot)
            },LinearLayout.LayoutParams(-1,ui.dp(height)).apply {
                topMargin=ui.dp(8)
                bottomMargin=ui.dp(10)
            })
        }
    }
    content.addView(message)
    content.addView(choices)
    notificationRow?.let { content.addView(ui.line());content.addView(it) }
    val title = getString(if (live) R.string.effect_export_live_title else R.string.effect_export_video_title)
    val dialog = AlertDialog.Builder(host)
        .setTitle(title)
        .setNegativeButton(R.string.text_2cd0f3be8738, null)
        .setPositiveButton(R.string.text_76420433f22d) { _, _ -> decision.complete(selected) }
        .setOnDismissListener { decision.complete(null) }
        .create().presentSheet(title,content)
    val export = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    export.isEnabled = false
    val estimateJob = launch {
        val options = try {
            withContext(Dispatchers.IO) { estimate() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        } catch (_: OutOfMemoryError) {
            emptyList()
        }
        if (!dialog.isShowing || decision.isCompleted) return@launch
        val optionById = linkedMapOf<Int, EffectExportQuality>()
        fun addOption(quality: EffectExportQuality, size: EffectExportSize?) {
            val label = getString(when (quality) {
                EffectExportQuality.ORIGINAL -> R.string.effect_export_size_maximum
                EffectExportQuality.P3840 -> R.string.effect_export_size_large
                EffectExportQuality.P1920 -> R.string.effect_export_size_standard
                EffectExportQuality.P1080 -> R.string.effect_export_size_small
            })
            val option = ui.choice(if (size == null) label else getString(
                R.string.effect_export_size_option, label, size.width, size.height))
            if (choices.childCount > 0) choices.addView(ui.line())
            optionById[option.id] = quality
            choices.addView(option)
        }
        if (options.isEmpty()) {
            // Sizing is advisory. Let the export path retry the actual device and memory checks.
            message.setText(R.string.effect_export_size_unavailable)
            addOption(EffectExportQuality.ORIGINAL, null)
        } else {
            message.setText(R.string.effect_export_size_estimated)
            options.forEach { addOption(it.quality, it.size) }
        }
        selected = optionById.values.first()
        choices.check(optionById.keys.first())
        choices.setOnCheckedChangeListener { _, id -> optionById[id]?.let { selected = it } }
        export.isEnabled = true
    }
    try {
        decision.await()
    } finally {
        estimateJob.cancel()
        dialog.dismiss()
    }
}

internal data class EffectExportChoice(
    val kind: EffectKind,
    val quality: EffectExportQuality,
)

/**
 * V3 export sheet: displays explicit single/batch photo target, real estimated sizes,
 * and optional LIGHT_TABLE / OPTICAL_LEAK draft switching with strict epoch invalidation.
 * Never reuses stale size options from the previous effect or commits a draft on dismiss.
 */
internal suspend fun Activity.chooseEffectExport(
    live: Boolean,
    initialKind: EffectKind,
    targetTitle: String,
    targetSubtitle: String,
    preview: Bitmap? = null,
    allowEffectSwitch: Boolean = true,
    onPrepareKind: suspend (EffectKind) -> Boolean = { true },
    prepareFailureMessage: (EffectKind) -> String? = { null },
    estimate: suspend (EffectKind) -> List<EffectExportOption>,
): EffectExportChoice? = coroutineScope {
    if (isFinishing || isDestroyed) return@coroutineScope null
    val host = this@chooseEffectExport
    val ui = ExportPanelViews(host)
    val decision = CompletableDeferred<EffectExportChoice?>()
    var draftKind = initialKind
    var selectedQuality = EffectExportQuality.ORIGINAL
    var selectionEpoch = 0L
    var estimateJob: kotlinx.coroutines.Job? = null
    var preparedForEpoch = -1L

    val content = ui.column()

    // Explicit target card (shows exact photo thumbnail + single/batch "Photo N · Export this photo only")
    val targetRow = LinearLayout(host).apply {
        tag = "export-sheet-target"
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        background = ui.shape(0xff303030.toInt(), 12)
        setPadding(ui.dp(11), ui.dp(11), ui.dp(11), ui.dp(11))
    }
    var ownedSnapshot: Bitmap? = null
    preview?.takeUnless { it.isRecycled }?.let { source ->
        val scale = minOf(1.0, ui.dp(120).coerceAtMost(256).toDouble() / maxOf(source.width, source.height))
        ownedSnapshot = try {
            val small = Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true,
            )
            if (small === source) source.copy(Bitmap.Config.ARGB_8888, false) else small
        } catch (_: OutOfMemoryError) {
            null
        }
    }
    val thumb = ImageView(host).apply {
        tag = "export-sheet-thumb"
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        background = ui.shape(FilmroomPalette.inset, 7)
        clipToOutline = true
        ownedSnapshot?.let { setImageBitmap(it) } ?: setImageResource(R.drawable.ic_gallery)
    }
    targetRow.addView(thumb, LinearLayout.LayoutParams(ui.dp(51), ui.dp(51)).apply { marginEnd = ui.dp(12) })
    targetRow.addView(ui.column().apply {
        addView(ui.label(targetTitle, 15f, FilmroomPalette.ink).apply {
            tag = "export-sheet-target-title"
            setTypeface(null, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        addView(ui.label(targetSubtitle, 13f, FilmroomPalette.muted).apply {
            tag = "export-sheet-target-subtitle"
            setPadding(0, ui.dp(2), 0, 0)
        })
    }, LinearLayout.LayoutParams(0, -2, 1f))
    content.addView(targetRow, LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = ui.dp(8)
        bottomMargin = ui.dp(12)
    })

    // Optional Live effect switcher (LIGHT_TABLE / OPTICAL_LEAK)
    lateinit var tableBtn: android.widget.Button
    lateinit var finderBtn: android.widget.Button
    fun styleEffectOption(btn: android.widget.Button, iconKind: dev.filmroom.ui.ExportV3Icon.Kind, active: Boolean) {
        val inkColor = if (active) 0xffffbc76.toInt() else 0xffe0e0df.toInt()
        val fillColor = if (active) 0xff423529.toInt() else 0xff343434.toInt()
        btn.setTextColor(inkColor)
        btn.isSelected = active
        btn.backgroundTintList = null
        btn.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = ui.dp(10).toFloat()
            if (active) setStroke(ui.dp(1), 0xffdc9b54.toInt())
        }
        val icon = dev.filmroom.ui.ExportV3Icon(iconKind, inkColor).apply {
            setBounds(0, 0, ui.dp(18), ui.dp(18))
        }
        btn.setCompoundDrawablesRelative(icon, null, null, null)
        btn.compoundDrawablePadding = ui.dp(6)
    }

    val message = ui.hint(getString(R.string.effect_export_size_estimating))
    val choices = RadioGroup(host).apply { tag = "motion-sizes" }

    var startButton: android.widget.Button? = null
    lateinit var dialog: AlertDialog

    fun triggerEstimate(kind: EffectKind) {
        val epoch = ++selectionEpoch
        preparedForEpoch = -1L
        val previousJob = estimateJob
        previousJob?.cancel()
        choices.setOnCheckedChangeListener(null)
        choices.clearCheck()
        choices.removeAllViews()
        message.setText(R.string.effect_export_size_estimating)
        startButton?.isEnabled = false

        estimateJob = launch {
            previousJob?.join()
            if (!dialog.isShowing || decision.isCompleted || epoch != selectionEpoch) return@launch
            val prepared = try {
                onPrepareKind(kind)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!dialog.isShowing || decision.isCompleted || epoch != selectionEpoch) return@launch
            if (!prepared) {
                val customMsg = prepareFailureMessage(kind)
                if (!customMsg.isNullOrBlank()) message.text = customMsg
                else message.setText(R.string.review_missing_original)
                startButton?.isEnabled = false
                return@launch
            }
            val options = try {
                withContext(Dispatchers.IO) { estimate(kind) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            } catch (_: OutOfMemoryError) {
                emptyList()
            }
            if (!dialog.isShowing || decision.isCompleted || epoch != selectionEpoch) return@launch
            val optionById = linkedMapOf<Int, EffectExportQuality>()
            fun addOption(quality: EffectExportQuality, size: EffectExportSize?) {
                val label = getString(
                    when (quality) {
                        EffectExportQuality.ORIGINAL -> R.string.effect_export_size_maximum
                        EffectExportQuality.P3840 -> R.string.effect_export_size_large
                        EffectExportQuality.P1920 -> R.string.effect_export_size_standard
                        EffectExportQuality.P1080 -> R.string.effect_export_size_small
                    },
                )
                val option = ui.choice(
                    if (size == null) label
                    else getString(R.string.effect_export_size_option, label, size.width, size.height),
                )
                if (choices.childCount > 0) choices.addView(ui.line())
                optionById[option.id] = quality
                choices.addView(option)
            }
            if (options.isEmpty()) {
                message.setText(R.string.effect_export_size_unavailable)
                addOption(EffectExportQuality.ORIGINAL, null)
            } else {
                message.setText(R.string.effect_export_size_estimated)
                options.forEach { addOption(it.quality, it.size) }
            }
            selectedQuality = optionById.values.first()
            choices.check(optionById.keys.first())
            choices.setOnCheckedChangeListener { _, id -> optionById[id]?.let { selectedQuality = it } }
            preparedForEpoch = epoch
            startButton?.isEnabled = true
        }
    }

    if (allowEffectSwitch) {
        content.addView(ui.label(dev.filmroom.ui.ExportV3Text.LIVE_EFFECT_HEADER.text(host), 14f, 0xffe0dedb.toInt()).apply {
            setPadding(ui.dp(2), ui.dp(2), ui.dp(2), ui.dp(6))
        })
        val effectRow = LinearLayout(host).apply {
            tag = "export-sheet-effect-group"
            orientation = LinearLayout.HORIZONTAL
        }
        fun makeEffectBtn(kind: EffectKind, label: String, iconKind: dev.filmroom.ui.ExportV3Icon.Kind, btnTag: String) =
            android.widget.Button(host).apply {
                tag = btnTag
                text = label
                isAllCaps = false
                textSize = 14f
                minHeight = ui.dp(48)
                minimumHeight = ui.dp(48)
                minWidth = 0
                minimumWidth = 0
                gravity = android.view.Gravity.CENTER
                setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
                stateListAnimator = null
                styleEffectOption(this, iconKind, draftKind == kind)
                setOnClickListener {
                    if (draftKind == kind) return@setOnClickListener
                    draftKind = kind
                    styleEffectOption(tableBtn, dev.filmroom.ui.ExportV3Icon.Kind.TABLE, draftKind == EffectKind.LIGHT_TABLE)
                    styleEffectOption(finderBtn, dev.filmroom.ui.ExportV3Icon.Kind.FOCUS, draftKind == EffectKind.OPTICAL_LEAK)
                    triggerEstimate(draftKind)
                }
            }
        tableBtn = makeEffectBtn(
            EffectKind.LIGHT_TABLE,
            dev.filmroom.ui.ExportV3Text.LIGHT_TABLE.text(host),
            dev.filmroom.ui.ExportV3Icon.Kind.TABLE,
            "export-sheet-effect-table",
        )
        finderBtn = makeEffectBtn(
            EffectKind.OPTICAL_LEAK,
            dev.filmroom.ui.ExportV3Text.VIEWFINDER.text(host),
            dev.filmroom.ui.ExportV3Icon.Kind.FOCUS,
            "export-sheet-effect-finder",
        )
        effectRow.addView(tableBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(8) })
        effectRow.addView(finderBtn, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(effectRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
    }

    content.addView(message)
    content.addView(choices)

    val title = getString(if (live) R.string.effect_export_live_title else R.string.effect_export_video_title)
    dialog = AlertDialog.Builder(host)
        .setTitle(title)
        .setNegativeButton(R.string.text_2cd0f3be8738, null)
        .setPositiveButton(R.string.text_76420433f22d) { _, _ ->
            if (preparedForEpoch == selectionEpoch) {
                decision.complete(EffectExportChoice(draftKind, selectedQuality))
            }
        }
        .setOnDismissListener { decision.complete(null) }
        .create().presentSheet(title, content)
    startButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply { isEnabled = false }
    triggerEstimate(draftKind)

    try {
        decision.await()
    } finally {
        estimateJob?.cancel()
        thumb.setImageDrawable(null)
        ownedSnapshot = null
        dialog.dismiss()
    }
}
