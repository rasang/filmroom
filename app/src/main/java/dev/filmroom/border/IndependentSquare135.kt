package dev.filmroom.border

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import kotlin.math.roundToInt

/** 03-square, in the original 40 px/mm landscape atlas. Reference frames
 * 26A, 27 and 27A: https://www.abroad-o.com/image/2color_nega1.jpg
 * The DX product belongs to this early 160NC design, independent of editable text.
 * This is a display reconstruction, not a machine-readability guarantee.
 */
internal object IndependentSquare135 {
    const val VERSION = 6
    private const val HALF_PITCH = 760 // 19 mm between successive full/half-frame marks
    private const val NUMBER_X = 428
    private const val STEP = 16 // 0.40 mm per clock element
    private const val START = NUMBER_X + 88
    private const val PRODUCT = "1001111" + "0" + "1011" // 79-11 as read on the reference
    private const val INK = 0xffc3925d.toInt()

    // ISO 1007:2000 §7.2, Table 5. Above 60A, use the product-only form
    // instead of inventing a half-frame code or wrapping back to frame zero.
    internal fun dataTrack(halfFrame: Int?): String {
        require(halfFrame == null || halfFrame in 0..121)
        val payload = if (halfFrame == null) PRODUCT
            else PRODUCT + halfFrame.toString(2).padStart(7, '0') + "0"
        val parity = payload.count { it == '1' } % 2
        return "101010" + payload + parity + "0101"
    }

    internal fun clockTrack(length: Int): String =
        "11111" + "01".repeat((length - 8) / 2) + "0" + "111"

    fun draw(canvas: Canvas, base: Bitmap, region: Rect, selection: IndependentBorderSelection.Template, frame: Int,
             numbers: Typeface, letters: Typeface) {
        val model = selection.modelMark
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; textSize = 128f }
        // The original model and numbers are already absent from the clean plate.
        // Extend adjacent unprinted emulsion over the baked bars and square pairs.
        fun clear(source: Rect, target: Rect) {
            if (!Rect.intersects(target, region)) return
            check(region.contains(source))
            source.offset(-region.left, -region.top)
            canvas.drawBitmap(base, source, target, null)
        }
        fun number(text: String, x: Int, y: Int, height: Int, maxWidth: Int) {
            ink.typeface = numbers
            val bounds = Rect()
            ink.getTextBounds(text, 0, text.length, bounds)
            val sy = height.toFloat() / bounds.height().coerceAtLeast(1)
            val sx = minOf(sy * 1.28f, maxWidth.toFloat() / bounds.width().coerceAtLeast(1))
            canvas.save()
            canvas.translate(x.toFloat(), y.toFloat())
            canvas.scale(sx, sy)
            canvas.drawText(text, -bounds.exactCenterX(), -bounds.exactCenterY(), ink)
            canvas.restore()
        }

        if (region.top < 60) {
            clear(Rect(500, 0, 710, 60), Rect(380, 0, 470, 60))
            if (frame <= 99) number(frame.toString(), NUMBER_X, 30, 36, 88)
            if (model != null) {
                clear(Rect(664, 5, 730, 59), Rect(740, 5, 1450, 59))
                if (model.isNotBlank()) {
                    ink.typeface = letters
                    val bounds = Rect()
                    ink.getTextBounds(model, 0, model.length, bounds)
                    val scale = minOf(35f / bounds.height().coerceAtLeast(1), 454f / bounds.width().coerceAtLeast(1))
                    val halfWidth = (bounds.width() * scale / 2).roundToInt()
                    val left = 1101 - halfWidth
                    val right = 1101 + halfWidth
                    // 39 × 37 marks, separated by 16 px and inset 20 px from the glyphs.
                    for (x in intArrayOf(left - 114, left - 59, right + 20, right + 75))
                        canvas.drawRect(x.toFloat(), 11f, x + 39f, 48f, ink)
                    canvas.save()
                    canvas.translate(1101f, 30f)
                    canvas.scale(scale, scale)
                    canvas.drawText(model, -bounds.exactCenterX(), -bounds.exactCenterY(), ink)
                    canvas.restore()
                }
            }
        }
        if (region.bottom <= 1325) return
        clear(Rect(0, 1324, 1520, 1344), Rect(0, 1325, 1520, 1400))
        // The two cropped ends belong to adjacent A marks, not a repeated whole code.
        for (offset in -1..1) {
            val halfFrame = frame * 2 + offset
            // Frozen v5 jobs chose one length for the whole image. In v6 the
            // left edge of 61 completes the numbered 60A started in frame 60.
            val numbered = if (selection.artworkVersion == 5) frame <= 60 else halfFrame in 0..121
            val data = dataTrack(if (numbered) halfFrame else null)
            val start = START + offset * HALF_PITCH + (31 - data.length) * STEP / 2
            fun track(bits: String, top: Float, bottom: Float) {
                for (i in bits.indices) if (bits[i] == '1') {
                    val x = (start + i * STEP).toFloat()
                    canvas.drawRect(x, top, x + STEP, bottom, ink)
                }
            }
            track(clockTrack(data.length), 1325f, 1363f)
            track(data, 1363f, 1400f)
        }
        if (frame > 99) return
        val halfX = NUMBER_X + HALF_PITCH
        number(frame.toString(), NUMBER_X, 1363, 48, 98)
        number("${frame}A", halfX, 1354, 32, 116)
        canvas.drawRect(halfX - 68f, 1387f, halfX + 44f, 1392f, ink)
        canvas.drawPath(Path().apply {
            moveTo(halfX + 34f, 1382f)
            lineTo(halfX + 70f, 1389.5f)
            lineTo(halfX + 34f, 1397f)
            close()
        }, ink)
    }
}
