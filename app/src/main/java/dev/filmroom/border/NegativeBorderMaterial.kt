package dev.filmroom.border

import kotlin.math.roundToInt

/**
 * Map display artwork to a light-table view without touching the photo or hole alpha.
 * The base comes from the stock profile. The lettering is an approximation of dense
 * edge exposure, with coverage estimated from each template's blank and printed rails.
 */
internal class NegativeBorderMaterial(style: IndependentBorderTemplate, base: Int, monochrome: Boolean) {
    private val colors: IntArray
    private val stripes = !monochrome && style == IndependentBorderTemplate.COLOR_LINES_135

    init {
        // Peak sRGB channel of unprinted material / ordinary ink in the template.
        // Reverse plates already exchange ink and background within the label.
        val (blank, ink) = when (style) {
            IndependentBorderTemplate.BARCODE_135 -> 2 to 214
            IndependentBorderTemplate.COLOR_LINES_135 -> 16 to 198
            IndependentBorderTemplate.SOLID_SQUARES_135 -> 30 to 195
            IndependentBorderTemplate.SIMPLE_135 -> 8 to 126
            IndependentBorderTemplate.OUTLINE_ARROW_135 -> 1 to 244
            IndependentBorderTemplate.REVERSE_PLATE_135 -> 13 to 220
            IndependentBorderTemplate.SPLIT_MARKS_120 -> 8 to 220
            IndependentBorderTemplate.SINGLE_RAIL_120, IndependentBorderTemplate.DOUBLE_RAIL_120 -> 8 to 218
            IndependentBorderTemplate.REVERSE_PLATE_120 -> 8 to 209
        }
        val dark = if (monochrome) 0x141414 else 0x300e03
        colors = IntArray(256) { level ->
            val coverage = (level - blank).toFloat() / (ink - blank)
            fun channel(shift: Int): Int {
                val from = base ushr shift and 255
                val to = dark ushr shift and 255
                return (from + (to - from) * coverage).roundToInt().coerceIn(0, 255) shl shift
            }
            channel(16) or channel(8) or channel(0)
        }
    }

    fun argb(art: Int): Int {
        val alpha = art and 0xff000000.toInt()
        if (alpha == 0) return 0
        val r = art ushr 16 and 255
        val g = art ushr 8 and 255
        val b = art and 255
        // Keep the two coloured registration tracks distinct from amber lettering.
        val rgb = when {
            stripes && g > r && g > b -> art and 0xffffff
            stripes && r > b && b > g -> art and 0xffffff
            else -> colors[maxOf(r, g, b)]
        }
        return alpha or rgb
    }
}
