package dev.filmroom.effects

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

/** exp6 uses one full-size Surface, with a centered GL viewport for the effect scene. */
internal object HomeMotionLayout {
    const val COVER_TIME_MS = 2900L
    fun fit(width: Int, height: Int, kind: EffectKind, resultWidth: Int, resultHeight: Int): EffectExportSize {
        require(resultWidth > 0 && resultHeight > 0)
        val aspect = EffectGeometry.sceneAspect(kind, resultWidth.toFloat() / resultHeight)
        val fittedWidth = minOf(width.coerceAtLeast(1).toFloat(), height.coerceAtLeast(1) * aspect)
        return EffectExportSize(fittedWidth.toInt().coerceAtLeast(1), (fittedWidth / aspect).toInt().coerceAtLeast(1))
    }
}

/** Resize the Surface only at rest. During a tools gesture the compositor moves
 * the same Live frame, fitted to the changing preview area without stretching. */
internal class HomeMotionStage(
    context: Context, private val player: View, private val sceneAspect: () -> Float
) : FrameLayout(context) {
    // Either animation can finish first. A playing viewfinder also needs its
    // original buffer until the last frame, even after the UI has settled.
    fun updateResize(toolsMoving: Boolean, stripMoving: Boolean, playing: Boolean, zoom: Float) {
        // A zoomed surface has already clipped part of the scene. Scaling that
        // clipped buffer into a larger viewport would expose black margins.
        deferResize = zoom <= 1f && (toolsMoving || stripMoving || playing)
    }

    var deferResize = false
        set(value) {
            if (field == value) return
            field = value
            // Also restore after a reversal where the parent already has its final bounds.
            if (!value && (player.width != width || player.height != height)) requestLayout()
        }

    init {
        setBackgroundColor(Color.rgb(24,24,24))
        addView(player, LayoutParams(1,1))
        isClickable = false
    }

    private val inverse = Matrix()

    // Touch comes from the sibling PhotoView. A new pinch or double tap can
    // arrive before the final native resize, while the surface is transformed.
    fun forwardTouch(event: MotionEvent, accept: (MotionEvent) -> Boolean): Boolean {
        if (player.left == 0 && player.top == 0 && player.matrix.isIdentity) return accept(event)
        if (!player.matrix.invert(inverse)) return false
        val copy = MotionEvent.obtain(event)
        return try {
            copy.offsetLocation(-player.left.toFloat(), -player.top.toFloat())
            copy.transform(inverse)
            accept(copy)
        } finally { copy.recycle() }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        setMeasuredDimension(w,h)
        val hold = deferResize && player.width > 0 && player.height > 0 && w > 0 && h > 0
        player.measure(
            MeasureSpec.makeMeasureSpec(if (hold) player.width else w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(if (hold) player.height else h, MeasureSpec.EXACTLY)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = player.measuredWidth
        val h = player.measuredHeight
        // Keep physical SurfaceView bounds stable. Its matrix moves the buffer
        // and is also the inverse transform used for a new pinch or tap.
        player.layout(0, 0, w, h)
        player.translationX = (width - w) * .5f
        player.translationY = (height - h) * .5f
        // The surface includes letterboxing. Fit the actual scene, not the outer surface.
        val factor = if (deferResize && w > 0 && h > 0 && width > 0 && height > 0) {
            val aspect = sceneAspect()
            minOf(width.toFloat(), height * aspect) / minOf(w.toFloat(), h * aspect)
        } else 1f
        player.scaleX = factor
        player.scaleY = factor
    }
}
