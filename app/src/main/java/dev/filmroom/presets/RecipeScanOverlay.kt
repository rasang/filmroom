package dev.filmroom.presets

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import android.view.View
import dev.filmroom.ui.FilmroomPalette

/** Static camera chrome. The scanner supplies its decode bounds in this view's coordinates. */
internal class RecipeScanOverlay(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val frame = Rect()
    private val outside = Path()
    private val corners = Path()
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x450b0906 }
    private val gradient = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FilmroomPalette.accent
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        setShadowLayer(2f * density, 0f, density, 0x401b0e00)
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setFrame(rect: Rect) {
        if (frame == rect) return
        frame.set(rect)
        rebuildPaths()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && h != oldh) {
            gradient.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(0xb3060504.toInt(), 0x4a060504, 0x00060504, 0x00060504,
                    0x96060504.toInt(), 0xd9060504.toInt()),
                floatArrayOf(0f, .15f, .34f, .63f, .76f, .98f),
                Shader.TileMode.CLAMP
            )
        }
        rebuildPaths()
    }

    private fun rebuildPaths() {
        outside.rewind()
        outside.fillType = Path.FillType.EVEN_ODD
        corners.rewind()
        outside.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        if (frame.isEmpty) return

        val l = frame.left.toFloat()
        val t = frame.top.toFloat()
        val r = frame.right.toFloat()
        val b = frame.bottom.toFloat()
        // Keep each 38 dp arm within one fifth of the shorter edge on small windows.
        val unit = minOf(density, minOf(r - l, b - t) / (38f * 5))
        val radius = 24f * unit
        outside.addRoundRect(l, t, r, b, radius, radius, Path.Direction.CW)

        accent.strokeWidth = 3.5f * unit
        val arm = 38f * unit
        val bend = 20f * unit
        fun corner(x: Float, y: Float, dx: Float, dy: Float) {
            corners.moveTo(x, y + dy * arm)
            corners.lineTo(x, y + dy * bend)
            corners.quadTo(x, y, x + dx * bend, y)
            corners.lineTo(x + dx * arm, y)
        }
        corner(l, t, 1f, 1f)
        corner(r, t, -1f, 1f)
        corner(r, b, -1f, -1f)
        corner(l, b, 1f, -1f)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(outside, gradient)
        canvas.drawPath(outside, scrim)
        canvas.drawPath(corners, accent)
    }
}
