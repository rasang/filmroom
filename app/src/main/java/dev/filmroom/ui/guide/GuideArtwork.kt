package dev.filmroom.ui.guide

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.PathParser
import kotlin.math.min

/** Only paints the spotlight and gesture. Coordinates are local to the full-screen overlay. */
internal class GuideArtwork(context: Context, private val marker: GuideMarker) {
    private val d = context.resources.displayMetrics.density
    private val titleSize = 18 * d * context.resources.configuration.fontScale.coerceIn(.9f, 1.4f)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(4 * d, 0f, d, 0xcc000000.toInt())
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val path = Path()
    private val hole = RectF()
    private val room = RectF()
    private var veil: LinearGradient? = null
    private var veilHeight = 0f
    private var caption: StaticLayout? = null
    private var captionHeight = 0
    // Both the path origin and the scale/rotation pivot are at the index fingertip.
    private val hand = PathParser.createPathFromPathData(
        "M-2.9 0 C-2.9 -4.4 3 -4.4 3 0 V12.5 V11.1 C3 8.2 8.1 8.3 8.1 11.8 V12.8 V12.5" +
        " C8.1 10.2 12.4 10.5 12.4 14 V14.9 V14.6 C12.4 12.9 16.6 13.1 16.5 17.3" +
        " C16.3 24.5 15.5 27.85 12.65 30.45 C11.35 31.65 11.4 32.2 11.4 33.7 Q11.4 36 9.1 36" +
        " H-.5 Q-2.85 36 -2.85 33.8 C-2.85 32 -3 31.5 -4.3 30.65" +
        " C-9.6 27 -7.7 23.7 -12.7 19 C-16.1 15.9 -11.1 10.3 -5.4 16.65" +
        " C-3.9 18.3 -2.9 17.7 -2.9 15.1 Z"
    )
    private val gesturePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val gold = 0xffffb45c.toInt()

    fun draw(
        canvas: Canvas, safe: RectF, focus: RectF, target: RectF, alternate: RectF?, gesture: GuideGesture,
        label: String, index: Int, count: Int, motion: GuideMotion, lift: Float, touch: PointF?, holdProgress: Float
    ) {
        if (focus.isEmpty || safe.isEmpty) return
        val browse = gesture == GuideGesture.SWIPE_HORIZONTAL
        val up = gesture == GuideGesture.SWIPE_UP
        hole.set(focus)
        if (!up) hole.inset(-4 * d, -4 * d)
        shade(canvas, alternate, up, browse, lift)
        if (touch != null) {
            if (gesture == GuideGesture.LONG_PRESS) ring(canvas, touch.x, touch.y, 26 * d, holdProgress, 1f, 3f)
            return
        }

        // Keep the caption still while the strip rises or the card shifts sideways.
        hole.offset(0f, -lift)
        if (browse) {
            hole.set(target)
            hole.offset(safe.centerX() - target.centerX(), 0f)
        }
        val above = placeCaption(safe, browse)
        if (up && above) {
            val radius = min(focus.centerX() - room.left, room.right - focus.centerX())
            if (radius >= 140 * d) {
                room.left = focus.centerX() - radius
                room.right = focus.centerX() + radius
            }
        }
        if (!room.isEmpty) {
            val layout = fit(label)
            val gap = if (count > 1 && (20 * count - 4) * d <= room.width() &&
                room.height() >= layout.height + 15 * d) 15 * d else 0f
            val scale = min(1f, room.height() / layout.height)
            val height = layout.height * scale + gap
            val x = room.centerX()
            val y = when {
                up && above -> (min(room.bottom, focus.top - lift - 140 * d) - height).coerceAtLeast(room.top)
                !browse && !above -> min(room.centerY() - height / 2, room.top + 36 * d)
                else -> room.centerY() - height / 2
            }
            if (gap > 0f) steps(canvas, x, y + height - 2*d, index, count)
            val save = canvas.save()
            canvas.translate(x - layout.width * scale / 2f, y)
            canvas.scale(scale, scale)
            layout.draw(canvas)
            canvas.restoreToCount(save)
        }

        val cx = target.left + target.width() * marker.x.coerceIn(.1f, .9f)
        val cy = target.top + target.height() * marker.y.coerceIn(.1f, .9f)
        when (gesture) {
            GuideGesture.SWIPE_HORIZONTAL -> {
                if (!motion.animated) {
                    val half = min(48*d, target.width() / 3)
                    arrow(canvas, cx - half, cy, -90f, 1f)
                    arrow(canvas, cx + half, cy, 90f, 1f)
                }
                val scale = min(.89f, target.height() / (360 * d))
                drawHand(canvas, cx - 1.35f*d*scale, cy - 16.4f*d*scale, scale, motion.handAlpha)
            }
            GuideGesture.SWIPE_UP -> {
                val start = target.bottom - lift - 38*d
                val end = maxOf(target.top + 8*d, start - 76*d)
                arrow(canvas, cx, target.top + 10*d, 0f, motion.arrowAlpha)
                drawHand(canvas, cx, start + (end - start) * motion.swipe, .96f, motion.handAlpha)
            }
            GuideGesture.LONG_PRESS, GuideGesture.TAP -> {
                if (gesture == GuideGesture.LONG_PRESS) ring(canvas, cx, cy, 12*d, motion.ring, motion.handAlpha, 2.2f)
                drawHand(canvas, cx, cy, 1.06f - .14f * motion.progress, motion.handAlpha)
            }
        }
    }

    private fun ring(canvas: Canvas, x: Float, y: Float, r: Float, fill: Float, opacity: Float, width: Float) {
        canvas.drawCircle(x, y, r, ink(Color.WHITE, 1.5f).apply { alpha = (120 * opacity).toInt() })
        val stroke = ink(gold, width)
        stroke.alpha = (255 * opacity).toInt()
        canvas.drawArc(x-r, y-r, x+r, y+r, -90f, fill * 360f, false, stroke)
    }

    private fun shade(canvas: Canvas, alternate: RectF?, up: Boolean, browse: Boolean, lift: Float) {
        path.rewind()
        val radius = min(16 * d, min(hole.width(), hole.height()) / 2)
        if (up) path.addRect(hole, Path.Direction.CW) else path.addRoundRect(hole, radius, radius, Path.Direction.CW)
        if (alternate != null) {
            path.addRoundRect(alternate, radius, radius, Path.Direction.CW)
            hole.union(alternate)
        }
        path.fillType = Path.FillType.INVERSE_WINDING
        // The story already blurs and dims its own background. Keep neighboring pages legible.
        val scrim = ink(if (browse) 0x30040404 else 0xca020203.toInt())
        if (up && hole.top - lift >= 340 * d) {
            val h = (hole.top - lift).coerceAtLeast(1f)
            if (veil == null || kotlin.math.abs(h - veilHeight) > 1f) {
                veilHeight = h
                veil = LinearGradient(0f, 0f, 0f, h,
                    intArrayOf(0xcd050505.toInt(), 0x66000000, 0xf7060606.toInt(), 0xb8060606.toInt()),
                    floatArrayOf(0f, .38f, .81f, 1f), Shader.TileMode.CLAMP)
            }
            scrim.shader = veil
            scrim.alpha = 255
        }
        canvas.drawPath(path, scrim)
        scrim.shader = null
        path.fillType = Path.FillType.WINDING
    }

    /** Prefer the space below a card, or the margin beside it in a short window. */
    private fun placeCaption(safe: RectF, browse: Boolean): Boolean {
        val left = hole.left - safe.left
        val right = safe.right - hole.right
        val below = safe.bottom - hole.bottom
        val above = hole.top - safe.top
        when {
            maxOf(left, right) >= 72 * d && maxOf(above, below) < 94 * d -> {
                if (browse && right >= 100 * d) {
                    // Reserve space for the neighboring page and the sweep of the current card.
                    room.set(hole.right, safe.top + 58 * d, safe.right - min(64*d, right * .34f), safe.bottom)
                } else if (left >= right) room.set(safe.left, safe.top, hole.left, safe.bottom)
                else room.set(hole.right, safe.top + 58 * d, safe.right, safe.bottom)
            }
            below >= above || browse && below >= 48 * d -> room.set(safe.left, hole.bottom, safe.right, safe.bottom)
            else -> {
                room.set(safe.left, safe.top, safe.right, hole.top)
                if (above >= 148 * d) room.top += 58 * d
                else if (room.width() > 550 * d) room.inset(112 * d, 0f)
                else room.right -= 112 * d
            }
        }
        room.inset(min(12 * d, room.width() * .07f), min(9 * d, room.height() * .09f))
        return room.bottom <= hole.top
    }

    // Layout only when the label or available space changes, never for the repeating gesture.
    private fun fit(label: String): StaticLayout {
        val width = room.width().toInt().coerceAtLeast(1)
        val height = room.height().toInt().coerceAtLeast(1)
        caption?.let { if (it.text == label && it.width == width && captionHeight == height) return it }
        text.textSize = titleSize
        while (true) {
            val made = StaticLayout.Builder.obtain(label, 0, label.length, text, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED).build()
            if (made.height <= height || text.textSize <= 13 * d) {
                caption = made
                captionHeight = height
                return made
            }
            text.textSize = maxOf(13 * d, text.textSize - 2 * d)
        }
    }

    private fun steps(canvas: Canvas, center: Float, y: Float, index: Int, count: Int) {
        var x = center - (20 * count - 4) * d / 2
        repeat(count) {
            val color = if (it == index) 0xfff4b46c.toInt() else 0x40ffffff
            canvas.drawRoundRect(x, y, x + 16*d, y + 2*d, d, d, ink(color))
            x += 20*d
        }
    }

    private fun arrow(canvas: Canvas, x: Float, y: Float, angle: Float, opacity: Float) {
        if (opacity <= 0f) return
        val saved = canvas.save()
        canvas.translate(x, y)
        canvas.rotate(angle)
        canvas.scale(d, d)
        path.rewind()
        path.moveTo(-6f, 6f)
        path.lineTo(0f, 0f)
        path.lineTo(6f, 6f)
        with(gesturePaint) {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 2f
            alpha = (255 * opacity).toInt()
            setShadowLayer(3f, 0f, 1f, 0xee000000.toInt())
            canvas.drawPath(path, this)
            clearShadowLayer()
        }
        canvas.restoreToCount(saved)
    }

    private fun drawHand(canvas: Canvas, x: Float, y: Float, scale: Float, opacity: Float) {
        if (opacity <= 0f) return
        val saved = canvas.save()
        canvas.translate(x, y)
        canvas.scale(d * scale, d * scale)
        with(gesturePaint) {
            style = Paint.Style.FILL
            color = 0xff383737.toInt()
            alpha = (187 * opacity).toInt()
            canvas.drawPath(hand, this)

            // A fine dark edge keeps the ivory stroke legible on pale film artwork.
            style = Paint.Style.STROKE
            strokeWidth = 3.2f
            color = 0xff242323.toInt()
            alpha = (166 * opacity).toInt()
            canvas.drawPath(hand, this)
            strokeWidth = 1.55f
            color = 0xfffff6e9.toInt()
            alpha = (255 * opacity).toInt()
            canvas.drawPath(hand, this)
        }
        canvas.restoreToCount(saved)
    }

    private fun ink(color: Int, stroke: Float = 0f) = paint.apply {
        this.color = color
        style = if (stroke == 0f) Paint.Style.FILL else Paint.Style.STROKE
        strokeWidth = stroke * d
    }
}
