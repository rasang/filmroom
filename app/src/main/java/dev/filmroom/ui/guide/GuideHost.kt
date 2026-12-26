package dev.filmroom.ui.guide

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.StringRes

/** One reusable host per sequence. Rebind after layout changes and hide when leaving a screen. */
internal open class GuideHost<T : Any>(
    private val host: FrameLayout,
    private val editor: View,
    private val guide: GuideSequence<T>,
    private val tagPrefix: String
) {
    protected var layer: GuideOverlay? = null
        private set
    private var anchor: View? = null

    protected fun takeLayer(): GuideOverlay? {
        val previous = layer
        layer = null
        anchor = null
        return previous
    }

    fun hide(animated: Boolean = false) {
        val previous = takeLayer() ?: return
        if (animated) previous.retire() else host.removeView(previous)
    }

    fun skip(): Boolean {
        if (layer == null) return false
        dismiss()
        return true
    }

    /** End the sequence even if its controls are between two screens. */
    fun dismiss() {
        guide.dismiss()
        hide(animated = true)
    }

    protected fun show(
        targets: List<View>, gesture: GuideGesture, @StringRes text: Int,
        alternate: View? = null, swipeHost: ViewGroup? = null, marker: GuideMarker = GuideMarker(),
        preview: GuidePreview? = null
    ) {
        val step = guide.step ?: return
        val tag = "$tagPrefix-${step.toString().lowercase()}"
        if (targets.firstOrNull() === anchor && layer?.tag == tag) return
        hide()
        if (targets.isEmpty()) {
            guide.dismiss()
            return
        }
        anchor = targets.first()
        val overlay = GuideOverlay(editor, gesture, targets, host.context.getString(text),
            guide.index, guide.count, alternate, swipeHost, marker, preview) { skip() }
        overlay.tag = tag
        layer = overlay
        host.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        guide.markShown()
    }
}
