package dev.filmroom.model

import android.content.Context
import dev.filmroom.ui.guide.GuideSequence

internal class FilmGuide(context: Context) : GuideSequence<FilmGuide.Step>(
    context.getSharedPreferences("film-picker-ui", Context.MODE_PRIVATE),
    "first-photo-imported",
    Step.entries
) {
    enum class Step { EXPAND, DETAILS, BROWSE }

    init {
        // Check before session recovery can discard a missing file on upgrade.
        if (context.getSharedPreferences("local-session", Context.MODE_PRIVATE).contains("source")) markSeen()
    }

    var storyId: String? = null
        internal set

    fun imported() = startOnce()
}
