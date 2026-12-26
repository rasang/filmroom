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
