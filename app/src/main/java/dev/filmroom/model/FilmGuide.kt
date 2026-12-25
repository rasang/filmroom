package dev.filmroom.model

import android.content.Context

/** The current lesson follows the editor across rotation, but never follows a saved photo. */
internal class FilmGuide(context: Context) {
    enum class Step { EXPAND, DETAILS }

    private val prefs = context.getSharedPreferences("film-picker-ui", Context.MODE_PRIVATE)
    private val key = "first-photo-imported"
    private var viewedDetails = false
    var step: Step? = null
        private set

    init {
        // Older versions kept a source even with automatic restore off. Check before recovery
        // can discard an unreadable session, so an upgrade never starts a first-import lesson.
        if (!prefs.contains(key) && context.getSharedPreferences("local-session", Context.MODE_PRIVATE).contains("source")) {
            prefs.edit().putBoolean(key, true).apply()
        }
    }

    fun imported() {
        step = if (prefs.getBoolean(key, false)) null else Step.EXPAND
        if (step != null) prefs.edit().putBoolean(key, true).apply()
    }

    fun expanded() {
        if (step == Step.EXPAND) step = if (viewedDetails) null else Step.DETAILS
    }

    fun openedDetails() {
        // Long press also works before expanding the strip.
        viewedDetails = true
        if (step == Step.DETAILS) dismiss()
    }

    fun dismiss() { step = null }
}
