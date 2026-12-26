package dev.filmroom.ui

import android.view.View
import android.widget.FrameLayout
import dev.filmroom.R
import dev.filmroom.model.FilmGuide
import dev.filmroom.model.FilmGuide.Step
import dev.filmroom.ui.guide.GuideGesture
import dev.filmroom.ui.guide.GuideHost
import dev.filmroom.ui.guide.GuideMarker

/** Binds the three lessons to editor widgets only while those widgets are on screen. */
internal class FilmGuidePresenter(
    host: FrameLayout, editor: View, private val guide: FilmGuide,
    private val prepare: (FilmStockCard?) -> Unit
) : GuideHost<Step>(host, editor, guide, "film-guide") {
    private val density = editor.resources.displayMetrics.density

    fun editorReady(source: FilmPickerCompactSource?) {
        if (guide.step != Step.EXPAND || source == null || source.empty.parent != null) {
            hide()
            return
        }
        show(listOf(source.carousel), GuideGesture.SWIPE_UP, R.string.film_guide_expand,
            source.toggle, source.selector) { _, amount ->
            // The picker takes over the same filter row and cards when it starts expanding.
            source.selector.translationY = if (amount != null && source.filterRow.parent === source.selector)
                -18f * density * amount else 0f
        }
    }

    fun expanded(picker: FilmPickerOverlay) {
        guide.complete(Step.EXPAND)
        when (guide.step) {
            Step.DETAILS -> {
                show(picker.firstVisibleRow(), GuideGesture.LONG_PRESS, R.string.film_guide_details,
                    marker = GuideMarker(y = .43f)) { card, amount ->
                    val scale = 1f - .05f * (amount ?: 0f)
                    card.scaleX = scale
                    card.scaleY = scale
                }
                layer?.prepareHold = { prepare(it as? FilmStockCard) }
            }
            Step.BROWSE -> {
                // Re-attach to the same stock after the Activity and its grid have been recreated.
                val tile = guide.storyId?.let { picker.findViewWithTag<FilmStockCard>(it) }
                if (tile != null) picker.revealStoryCard(tile)
                if (tile?.performLongClick() != true) guide.dismiss()
            }
            else -> Unit
        }
    }

    fun storyOpening(story: FilmStoryOverlay, card: FilmStockCard) {
        val scale = card.scaleX
        // Retiring the lesson restores the live tile. Only the opening front keeps its pressed size.
        takeLayer()?.retire(handoff = true)?.let { story.continueFromPress(scale, it) }
    }

    fun storyReady(story: FilmStoryOverlay, stockId: String) {
        guide.storyId = stockId
        guide.complete(Step.DETAILS)
        if (guide.step != Step.BROWSE) return
        if (!story.canPage) {
            guide.dismiss()
            return
        }
        show(listOf(story.visibleCard), GuideGesture.SWIPE_HORIZONTAL, R.string.film_guide_browse,
            swipeHost = story, marker = GuideMarker(y = .36f)) { _, amount ->
            story.previewPaging(amount?.let { -48f * density * it })
        }
    }

    fun pageChanged() {
        guide.complete(Step.BROWSE)
        hide(animated = true)
    }
}
