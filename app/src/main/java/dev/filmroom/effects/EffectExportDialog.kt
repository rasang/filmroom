package dev.filmroom.effects

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import dev.filmroom.R
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.HapticRadioButton
import dev.filmroom.ui.showReadable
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
    estimate: suspend () -> List<EffectExportOption>
): EffectExportQuality? = coroutineScope {
    if (isFinishing || isDestroyed) return@coroutineScope null
    fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    val decision = CompletableDeferred<EffectExportQuality?>()
    var selected = EffectExportQuality.ORIGINAL
    val message = TextView(this@chooseEffectExportSize).apply {
        setText(R.string.effect_export_size_estimating)
        textSize = 14f
        setTextColor(FilmroomPalette.muted)
        setPadding(0, dp(4), 0, dp(12))
    }
    val choices = RadioGroup(this@chooseEffectExportSize)
    val content = LinearLayout(this@chooseEffectExportSize).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(8), dp(24), dp(8))
        addView(message)
        addView(choices)
        notificationRow?.let { addView(it) }
    }
    val dialog = AlertDialog.Builder(this@chooseEffectExportSize)
        .setTitle(if (live) R.string.effect_export_live_title else R.string.effect_export_video_title)
        .setView(ScrollView(this@chooseEffectExportSize).apply { addView(content) })
        .setNegativeButton(R.string.text_2cd0f3be8738, null)
        .setPositiveButton(R.string.text_76420433f22d) { _, _ -> decision.complete(selected) }
        .setOnDismissListener { decision.complete(null) }
        .showReadable()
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
            val option = HapticRadioButton(this@chooseEffectExportSize).apply {
                id = View.generateViewId()
                text = if (size == null) label else getString(R.string.effect_export_size_option, label, size.width, size.height)
                minHeight = dp(48)
                textSize = 14f
                setTextColor(FilmroomPalette.ink)
            }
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
