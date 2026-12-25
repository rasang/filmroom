package dev.filmroom.model

import android.content.Context
import dev.filmroom.ui.guide.GuideSequence

internal class FilmGuide(context: Context) : GuideSequence<FilmGuide.Step>(
    context.getSharedPreferences("film-picker-ui", Context.MODE_PRIVATE),
    // Older builds also set "first-photo-imported" for existing sessions that never saw a guide.
    "film-gestures-shown",
    Step.entries
) {
    enum class Step { EXPAND, DETAILS, BROWSE }

    var storyId: String? = null
        internal set
}
