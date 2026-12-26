package dev.filmroom.presets

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import android.widget.TextView
import dev.filmroom.ui.FilmroomPalette
import androidx.activity.ComponentActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.Haptic
import dev.filmroom.ui.haptic
import kotlinx.coroutines.launch

/** Scanner returns to the editor; importing never applies parameters to its photo. */
internal class RecipeImportDialog(
    private val activity: ComponentActivity,
    private val showReadable: (AlertDialog) -> Unit,
    private val onSaved: (RecipeSheet?) -> Unit,
) {
    private val model = ViewModelProvider(activity)[PresetQrViewModel::class.java]
    private data class Confirmation(val sheet: RecipeSheet, val input: EditText, val draft: PresetQrCodec.Draft)
    private var confirmation: Confirmation? = null
    private var restoredName: Pair<String, String>? = null
    private var feedbackOnRead = false
    init {
        val restored = activity.savedStateRegistry.consumeRestoredStateForKey("recipe-import")
        activity.savedStateRegistry.registerSavedStateProvider("recipe-import") {
            Bundle().apply {
                if (model.state.value.phase == "confirm") {
                    putString("payload", model.state.value.payload)
                    putString("name", model.nameDraft)
                }
            }
        }
        if (model.state.value.phase == "home") restored?.getString("payload")?.let { payload ->
            restoredName = restored.getString("name")?.let { payload to it }
            model.read(payload)
        }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try { model.state.collect(::render) }
                finally { dismissPreserving() }
            }
        }
    }
    fun accept(resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK || model.state.value.phase == "working") return
        when {
            data?.data != null -> {
                feedbackOnRead = true
                model.read(data.data!!, data.getLongExtra(RecipeScannerActivity.EXTRA_CORRELATION, 0))
            }
            data?.getStringExtra(RecipeScannerActivity.EXTRA_QR_TEXT) != null -> {
                feedbackOnRead = true
                model.read(data.getStringExtra(RecipeScannerActivity.EXTRA_QR_TEXT)!!, dev.filmroom.diagnostics.RecipeInput.CAMERA, data.getLongExtra(RecipeScannerActivity.EXTRA_CORRELATION, 0))
            }
        }
    }
    private fun text(id: Int) = L10n.text(id)
    private fun dismissPreserving() {
        // Android can deliver onDismiss after a replacement sheet has already opened.
        val previous = confirmation
        confirmation = null
        previous?.sheet?.dismiss()
    }
    private fun render(screen: PresetQrViewModel.Screen) {
        val scanned = feedbackOnRead && screen.phase == "confirm" && screen.error == null
        if (screen.phase != "working") feedbackOnRead = false
        if (screen.phase == "saved") {
            val host = confirmation?.sheet?.takeIf { it.isShowing }
            host?.window?.decorView?.takeIf { it.hasWindowFocus() }?.haptic(Haptic.CONFIRM)
            confirmation?.input?.finishRecipeTyping()
            confirmation = null
            model.home()
            Toast.makeText(activity, text(R.string.saved_preset_saved), Toast.LENGTH_SHORT).show()
            host?.setCancelable(true)
            host?.setCanceledOnTouchOutside(true)
            onSaved(host)
            return
        }
        if (screen.draft == null) {
            if (screen.error != null) {
                restoredName = null
                Toast.makeText(activity, problem(screen.error), Toast.LENGTH_SHORT).show()
                model.home()
            }
            return
        }
        if (screen.phase != "confirm" && screen.phase != "working") return
        // A second result may arrive while a previous confirmation is still mounted.
        // Reuse the window, but replace all fields and callbacks as a single binding.
        if (confirmation?.draft !== screen.draft) {
            val target = confirmation?.sheet ?: RecipeSheet(activity)
            confirmation?.input?.finishRecipeTyping()
            val name = EditText(activity).apply {
                recipeField()
                tag = "recipe-import-name"
                hint = text(R.string.saved_preset_name)
                setSingleLine(true)
                // The decoder supplies the initial name. A cleared field is also a valid draft.
                setText(restoredName?.takeIf { it.first == screen.payload }?.second ?: model.nameDraft)
                restoredName = null
                model.nameDraft = this.text.toString()
                setSelection(length())
            }
            val binding = Confirmation(target, name, screen.draft)
            confirmation = binding
            name.doAfterTextChanged {
                if (confirmation === binding && model.state.value.draft === binding.draft) model.nameDraft = it.toString()
            }
            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(RecipeLead(activity).apply { bind(null, screen.summary) }, LinearLayout.LayoutParams(-1, -2))
                addView(TextView(activity).apply {
                    text = text(R.string.recipe_import_brief)
                    setTextColor(FilmroomPalette.muted); textSize = 13f
                    setPadding(0, recipeDp(10), 0, recipeDp(12))
                }, LinearLayout.LayoutParams(-1, -2))
                addView(name, LinearLayout.LayoutParams(-1, -2))
                setPadding(0, 0, 0, recipeDp(12))
            }
            target.setOnDismissListener {
                if (confirmation === binding) {
                    confirmation = null
                    model.home()
                }
            }
            target.page(R.string.preset_qr_save_new, body, R.string.saved_preset_save, R.string.saved_preset_cancel)
            target.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { if (model.state.value.phase != "working") target.cancel() }
            target.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val current = model.state.value
                if (confirmation === binding && target.isShowing && current.phase == "confirm" &&
                    current.draft === binding.draft) model.save(name.text.toString())
            }
        }
        val bound = checkNotNull(confirmation)
        if (scanned) bound.sheet.window?.decorView?.haptic(Haptic.CONFIRM)
        val busy = screen.phase == "working"
        bound.sheet.let {
            it.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !busy
            it.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = !busy
            it.setCancelable(!busy); it.setCanceledOnTouchOutside(!busy)
        }
        bound.input.isEnabled = !busy
        bound.input.error = screen.error?.let(::problem)
    }
    private fun problem(error: Exception) = text(when (error) {
        is SavedPresetStore.Failure -> when (error.problem) {
            SavedPresetStore.Problem.INVALID_NAME -> R.string.saved_preset_invalid_name
            SavedPresetStore.Problem.DUPLICATE_NAME -> R.string.saved_preset_duplicate_name
            SavedPresetStore.Problem.FULL -> R.string.saved_preset_full
            else -> R.string.saved_preset_write_failed
        }
        is PresetQrCodec.Failure -> when (error.problem) {
            PresetQrCodec.Problem.INCOMPATIBLE -> R.string.preset_qr_incompatible
            PresetQrCodec.Problem.TOO_LARGE -> R.string.preset_qr_too_large
            else -> R.string.recipe_qr_invalid_short
        }
        else -> R.string.recipe_qr_invalid_short
    })
}
