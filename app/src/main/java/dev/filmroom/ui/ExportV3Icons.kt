package dev.filmroom.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 24x24 vector canvas drawables faithfully matching the confirmed Filmroom A+B V3 icon set.
 * UI chrome only; never used in image rendering.
 */
internal class ExportV3Icon(
    private val kind: Kind,
    private val color: Int,
) : Drawable() {

    enum class Kind {
        EYE,
        ALBUM,
        OUTGOING,
        PLAYER,
        MOVIE,
        LIVE,
        TABLE,
        FOCUS,
        PIC,
        GRID,
        UP,
        MORE,
        CLOSE,
        EXPAND,
        INFO,
        PREV,
        NEXT,
        RESET,
        STOP,
        BIN,
        WARNING,
        PLAY,
    }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.8f
        color = this@ExportV3Icon.color
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = this@ExportV3Icon.color
    }

    private val workPath = Path()
    private val workRect = RectF()

    companion object {
        private val LIVE_DASH_EFFECT = DashPathEffect(floatArrayOf(0.62f, 2.264f), 0f)
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(w / 24f, h / 24f)
        stroke.pathEffect = null
        stroke.strokeWidth = 1.8f
        stroke.alpha = paintAlpha
        fill.alpha = paintAlpha

        when (kind) {
            Kind.EYE -> {
                workPath.reset()
                workPath.moveTo(2f, 12f)
                workPath.cubicTo(4.2f, 8f, 7.6f, 5.3f, 12f, 5.3f)
                workPath.cubicTo(16.4f, 5.3f, 19.8f, 8f, 22f, 12f)
                workPath.cubicTo(19.8f, 16f, 16.4f, 18.7f, 12f, 18.7f)
                workPath.cubicTo(7.6f, 18.7f, 4.2f, 16f, 2f, 12f)
                workPath.close()
                canvas.drawPath(workPath, stroke)
                canvas.drawCircle(12f, 12f, 3f, stroke)
            }

            Kind.ALBUM -> {
                // Stacked top card edge (65% alpha)
                stroke.alpha = (paintAlpha * 0.65f).toInt()
                workPath.reset()
                workPath.moveTo(5.8f, 3.9f)
                workPath.cubicTo(6.4f, 3.1f, 7.3f, 2.8f, 8.5f, 2.8f)
                workPath.lineTo(15.5f, 2.8f)
                workPath.cubicTo(16.7f, 2.8f, 17.6f, 3.1f, 18.2f, 3.9f)
                canvas.drawPath(workPath, stroke)
                // Main rounded gallery frame + sun + mountains
                stroke.alpha = paintAlpha
                stroke.strokeWidth = 1.7f
                workRect.set(2.3f, 6.3f, 21.7f, 21.5f)
                canvas.drawRoundRect(workRect, 3.7f, 3.7f, stroke)
                canvas.drawCircle(8f, 11.25f, 1.65f, fill)
                workPath.reset()
                workPath.moveTo(3.4f, 19f)
                workPath.lineTo(7.1f, 15.4f)
                workPath.quadTo(8.25f, 14.3f, 9.4f, 15.4f)
                workPath.lineTo(10.9f, 16.85f)
                workPath.lineTo(15.6f, 12.15f)
                workPath.quadTo(16.8f, 11.0f, 18.0f, 12.15f)
                workPath.lineTo(21.6f, 15.75f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.OUTGOING -> {
                stroke.strokeWidth = 2.45f
                canvas.drawLine(5f, 19f, 19f, 5f, stroke)
                workPath.reset()
                workPath.moveTo(6.5f, 5f)
                workPath.lineTo(19f, 5f)
                workPath.lineTo(19f, 17.5f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.PLAYER -> {
                canvas.drawCircle(12f, 12f, 9.6f, stroke)
                workPath.reset()
                workPath.moveTo(10f, 8.4f)
                workPath.lineTo(15.8f, 12f)
                workPath.lineTo(10f, 15.6f)
                workPath.close()
                canvas.drawPath(workPath, fill)
            }

            Kind.MOVIE -> {
                workRect.set(2f, 5f, 16f, 19f)
                canvas.drawRoundRect(workRect, 2.5f, 2.5f, stroke)
                workPath.reset()
                workPath.moveTo(16f, 10f)
                workPath.lineTo(21f, 7f)
                workPath.quadTo(22f, 6.5f, 22f, 8f)
                workPath.lineTo(22f, 16f)
                workPath.quadTo(22f, 17.5f, 21f, 17f)
                workPath.lineTo(16f, 14f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.LIVE -> {
                stroke.strokeWidth = 1.45f
                stroke.pathEffect = LIVE_DASH_EFFECT
                canvas.drawCircle(12f, 12f, 10.1f, stroke)
                stroke.pathEffect = null
                stroke.strokeWidth = 1.6f
                canvas.drawCircle(12f, 12f, 6.55f, stroke)
                canvas.drawCircle(12f, 12f, 3.8f, fill)
            }

            Kind.TABLE -> {
                workRect.set(2f, 3f, 22f, 21f)
                canvas.drawRoundRect(workRect, 2.5f, 2.5f, stroke)
                canvas.drawRect(5.5f, 6.5f, 18.5f, 15.5f, stroke)
                canvas.drawLine(11f, 18f, 13f, 18f, stroke)
            }

            Kind.FOCUS -> {
                workPath.reset()
                workPath.moveTo(3f, 9f); workPath.lineTo(3f, 5f); workPath.quadTo(3f, 3f, 5f, 3f); workPath.lineTo(9f, 3f)
                workPath.moveTo(15f, 3f); workPath.lineTo(19f, 3f); workPath.quadTo(21f, 3f, 21f, 5f); workPath.lineTo(21f, 9f)
                workPath.moveTo(3f, 15f); workPath.lineTo(3f, 19f); workPath.quadTo(3f, 21f, 5f, 21f); workPath.lineTo(9f, 21f)
                workPath.moveTo(15f, 21f); workPath.lineTo(19f, 21f); workPath.quadTo(21f, 21f, 21f, 19f); workPath.lineTo(21f, 15f)
                canvas.drawPath(workPath, stroke)
                canvas.drawCircle(12f, 12f, 4f, stroke)
            }

            Kind.PIC -> {
                workRect.set(2.7f, 3.5f, 21.3f, 20.5f)
                canvas.drawRoundRect(workRect, 2.7f, 2.7f, stroke)
                canvas.drawCircle(8.5f, 9.1f, 1.65f, stroke)
                workPath.reset()
                workPath.moveTo(3.4f, 18f)
                workPath.lineTo(8.6f, 13.1f)
                workPath.lineTo(11.8f, 16.1f)
                workPath.lineTo(17.1f, 11f)
                workPath.lineTo(21.2f, 15f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.GRID -> {
                workRect.set(3f, 3f, 10f, 10f); canvas.drawRoundRect(workRect, 1.5f, 1.5f, stroke)
                workRect.set(14f, 3f, 21f, 10f); canvas.drawRoundRect(workRect, 1.5f, 1.5f, stroke)
                workRect.set(3f, 14f, 10f, 21f); canvas.drawRoundRect(workRect, 1.5f, 1.5f, stroke)
                workRect.set(14f, 14f, 21f, 21f); canvas.drawRoundRect(workRect, 1.5f, 1.5f, stroke)
            }

            Kind.UP -> {
                workPath.reset()
                workPath.moveTo(6f, 15f); workPath.lineTo(12f, 9f); workPath.lineTo(18f, 15f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.MORE -> {
                canvas.drawCircle(4.8f, 12f, 1.7f, fill)
                canvas.drawCircle(12f, 12f, 1.7f, fill)
                canvas.drawCircle(19.2f, 12f, 1.7f, fill)
            }

            Kind.CLOSE -> {
                canvas.drawLine(6f, 6f, 18f, 18f, stroke)
                canvas.drawLine(18f, 6f, 6f, 18f, stroke)
            }

            Kind.EXPAND -> {
                workPath.reset()
                workPath.moveTo(8.6f, 3.8f); workPath.lineTo(3.8f, 3.8f); workPath.lineTo(3.8f, 8.6f)
                workPath.moveTo(15.4f, 3.8f); workPath.lineTo(20.2f, 3.8f); workPath.lineTo(20.2f, 8.6f)
                workPath.moveTo(8.6f, 20.2f); workPath.lineTo(3.8f, 20.2f); workPath.lineTo(3.8f, 15.4f)
                workPath.moveTo(15.4f, 20.2f); workPath.lineTo(20.2f, 20.2f); workPath.lineTo(20.2f, 15.4f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.INFO -> {
                canvas.drawCircle(12f, 12f, 9f, stroke)
                canvas.drawLine(12f, 11f, 12f, 16.5f, stroke)
                canvas.drawPoint(12f, 7.5f, stroke)
            }

            Kind.PREV -> {
                workPath.reset()
                workPath.moveTo(15f, 5f); workPath.lineTo(8f, 12f); workPath.lineTo(15f, 19f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.NEXT -> {
                workPath.reset()
                workPath.moveTo(9f, 5f); workPath.lineTo(16f, 12f); workPath.lineTo(9f, 19f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.RESET -> {
                workRect.set(3.4f, 3.4f, 20.6f, 20.6f)
                canvas.drawArc(workRect, -135f, 295f, false, stroke)
                workPath.reset()
                workPath.moveTo(3.5f, 4f); workPath.lineTo(3.5f, 10f); workPath.lineTo(9.5f, 10f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.STOP -> {
                workRect.set(5f, 5f, 19f, 19f)
                canvas.drawRoundRect(workRect, 3f, 3f, stroke)
            }

            Kind.BIN -> {
                workPath.reset()
                workPath.moveTo(3.5f, 6.5f); workPath.lineTo(20.5f, 6.5f)
                workPath.moveTo(9f, 6f); workPath.lineTo(9f, 3f); workPath.lineTo(15f, 3f); workPath.lineTo(15f, 6f)
                workPath.moveTo(5f, 7f); workPath.lineTo(6.2f, 19.2f); workPath.quadTo(6.4f, 21f, 8.2f, 21f)
                workPath.lineTo(15.8f, 21f); workPath.quadTo(17.6f, 21f, 17.8f, 19.2f); workPath.lineTo(19f, 7f)
                workPath.moveTo(9.5f, 10.5f); workPath.lineTo(9.9f, 16.9f)
                workPath.moveTo(14.5f, 10.5f); workPath.lineTo(14.1f, 16.9f)
                canvas.drawPath(workPath, stroke)
            }

            Kind.WARNING -> {
                canvas.drawCircle(12f, 12f, 9f, stroke)
                canvas.drawLine(12f, 7f, 12f, 13f, stroke)
                canvas.drawPoint(12f, 16.7f, stroke)
            }

            Kind.PLAY -> {
                workPath.reset()
                workPath.moveTo(6.7f, 4.2f)
                workPath.lineTo(19.9f, 12f)
                workPath.lineTo(6.7f, 19.8f)
                workPath.close()
                canvas.drawPath(workPath, fill)
            }
        }
        canvas.restoreToCount(save)
    }

    private var paintAlpha = 255

    override fun setAlpha(alpha: Int) {
        paintAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(filter: ColorFilter?) {
        stroke.colorFilter = filter
        fill.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
