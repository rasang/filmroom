package dev.filmroom.ui

import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Moves the actual, visible compact controls into a temporary, unclipped layer. */
internal class FilmPickerSharedViews(private val layer: FrameLayout) {
    private data class Moving(
        val key: String,
        val view: View,
        val parent: ViewGroup,
        val placeholder: View,
        val params: ViewGroup.LayoutParams,
        val start: RectF,
        val originalClip: Rect?,
        val visibleClip: Rect,
        val wasClickable: Boolean,
        val wasFocusable: Boolean,
        val originalAlpha: Float,
        val originalAccessibility: Int,
    )
    private val moving = arrayListOf<Moving>()
    val keys: Set<String> get() = moving.mapTo(hashSetOf()) { it.key }
    val hasViews get() = moving.isNotEmpty()

    fun take(key: String, view: View, viewport: View) {
        val p = view.parent as? ViewGroup ?: return
        if (!view.isShown || view.width == 0 || view.height == 0) return
        val where = IntArray(2); val base = IntArray(2)
        val bounds = IntArray(2)
        view.getLocationInWindow(where); layer.getLocationInWindow(base); viewport.getLocationInWindow(bounds)
        val s = RectF((where[0] - base[0]).toFloat(), (where[1] - base[1]).toFloat(),
            (where[0] - base[0] + view.width).toFloat(), (where[1] - base[1] + view.height).toFloat())
        val clip = Rect(0, 0, view.width, view.height)
        if (!clip.intersect(bounds[0] - where[0], bounds[1] - where[1],
                bounds[0] - where[0] + viewport.width, bounds[1] - where[1] + viewport.height)) return
        // Placeholder keeps the layout and the user's horizontal scroll unchanged.
        val placeholder = View(view.context).apply {
            minimumWidth = view.width; minimumHeight = view.height
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val params = view.layoutParams
        val index = p.indexOfChild(view)
        moving.add(Moving(key, view, p, placeholder, params, s, view.clipBounds, clip,
            view.isClickable, view.isFocusable, view.alpha, view.importantForAccessibility))
        p.removeViewAt(index)
        p.addView(placeholder, index, params)
        layer.addView(view, FrameLayout.LayoutParams(s.width().roundToInt(), s.height().roundToInt()))
        view.pivotX = 0f; view.pivotY = 0f
        view.isClickable = false; view.isFocusable = false
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.translationX = s.left; view.translationY = s.top
        view.clipBounds = clip
    }

    fun place(progress: Float, target: (String)->RectF?, handoff: Float) {
        for (item in moving) {
            val s = item.start
            val t = target(item.key) ?: s
            val v = item.view
            v.translationX = FilmPickerMotion.lerp(s.left, t.left, progress)
            v.translationY = FilmPickerMotion.lerp(s.top, t.top, progress)
            v.scaleX = FilmPickerMotion.lerp(1f, t.width()/s.width(), progress)
            v.scaleY = FilmPickerMotion.lerp(1f, t.height()/s.height(), progress)
            val clip = item.visibleClip
            fun jump(a: Int,b: Int) = FilmPickerMotion.lerp(a.toFloat(),b.toFloat(),progress).roundToInt()
            v.clipBounds = if (progress >= 1f) null else Rect(jump(clip.left,0), jump(clip.top,0),
                jump(clip.right,s.width().roundToInt()), jump(clip.bottom,s.height().roundToInt()))
            v.alpha = item.originalAlpha * (1f - handoff)
        }
    }

    fun returnToCompact() {
        for (item in moving.reversed()) {
            val v = item.view
            layer.removeView(v)
            v.translationX = 0f; v.translationY = 0f
            v.scaleX = 1f; v.scaleY = 1f
            v.resetPivot()
            v.clipBounds = item.originalClip; v.alpha = item.originalAlpha
            v.isClickable = item.wasClickable; v.isFocusable = item.wasFocusable
            v.importantForAccessibility = item.originalAccessibility
            val i = item.parent.indexOfChild(item.placeholder)
            if (i >= 0) {
                item.parent.removeViewAt(i)
                item.parent.addView(v, i, item.params)
            }
        }
        moving.clear()
    }
}
