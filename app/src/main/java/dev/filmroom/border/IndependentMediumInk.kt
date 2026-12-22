package dev.filmroom.border

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Only the lettering needs an output-resolution surface. Keep the scanned material
 * and the template registrations at 10 px/mm. Each visible slot owns a small A8
 * mask, in the unrotated output pixel grid, including the frame's fractional inset. */
internal class IndependentMediumInk(
    private val layout: IndependentBorderLayout,
    private val crop: IndependentMediumRailPlan.Crop,
) {
    private val scale = layout.pixelsPerMm / IndependentMediumRailPlan.PIXELS_PER_MM
    private val upper = ArrayList<Stamp>()
    private val lower = ArrayList<Stamp>()
    val residentBytes get() = upper.sumOf { it.alpha.size.toLong() } + lower.sumOf { it.alpha.size.toLong() }

    fun draw(index: Int, slot: Rect, color: Int, drawText: (Canvas) -> Unit) {
        val bottom = slot.top >= IndependentMediumRailPlan.HALF_HEIGHT
        val run = if (bottom) crop.strip.lower ?: return else crop.strip.upper
        val offset = (run.offsets.getOrNull(index) ?: return) - crop.left
        if (offset + run.source.start >= crop.width) return
        require(slot.left >= run.source.start && slot.right <= run.source.end)

        // Both rails share the strip's x origin, even when their repeats have
        // different pitches. The two 25px strips are packed without the 56mm gate.
        val x = (if (layout.rotated) layout.frameOriginY else layout.frameOriginX) + offset * scale
        val y = (if (layout.rotated) layout.frameOriginX else layout.frameOriginY) +
            if (bottom) 56.0 * layout.pixelsPerMm else 0.0
        val box = Rect((x + slot.left * scale).roundToInt(), (y + slot.top * scale).roundToInt(),
            (x + slot.right * scale).roundToInt(), (y + slot.bottom * scale).roundToInt())
        if (box.isEmpty) return
        val mask = Bitmap.createBitmap(box.width(), box.height(), Bitmap.Config.ALPHA_8)
        try {
            val canvas = Canvas(mask)
            canvas.translate((x - box.left).toFloat(), (y - box.top).toFloat())
            canvas.scale(scale.toFloat(), scale.toFloat())
            drawText(canvas)
            val alpha = ByteArray(mask.byteCount)
            mask.copyPixelsToBuffer(ByteBuffer.wrap(alpha))
            (if (bottom) lower else upper).add(Stamp(box, mask.rowBytes, alpha, color))
        } finally { mask.recycle() }
    }

    fun sample(x: Int, y: Int, bottom: Boolean, background: Int): Int {
        val col = if (layout.rotated) y else x
        val row = if (layout.rotated) layout.outputWidth - 1 - x else y
        val marks = if (bottom) lower else upper
        for (i in marks.indices) {
            val mark = marks[i]
            if (mark.box.contains(col, row)) return mark.over(col, row, background)
        }
        return background
    }

    private class Stamp(val box: Rect, val stride: Int, val alpha: ByteArray, val color: Int) {
        fun over(x: Int, y: Int, bg: Int): Int {
            val a = alpha[(y - box.top) * stride + x - box.left].toInt() and 255
            if (a == 0) return bg
            if (a == 255) return color
            // Match Canvas blending on the opaque sRGB rail before colour conversion.
            fun channel(shift: Int) = (((color ushr shift and 255) * a +
                (bg ushr shift and 255) * (255 - a) + 127) / 255) shl shift
            return (255 shl 24) or channel(16) or channel(8) or channel(0)
        }
    }
}
