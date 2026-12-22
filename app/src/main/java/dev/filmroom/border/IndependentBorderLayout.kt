package dev.filmroom.border

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Frozen display geometry; intentionally contains no film ID, paper ID or imaging route.
 * The renderer can run after processing without feeding border art into the film engine.
 * Width/height describe the processed source, not the border texture.
 */
class IndependentBorderLayout private constructor(
    val selection: IndependentBorderSelection.Template,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val aperture: Rect,
    internal val unitsPerPixel: Double,
    private val offsetX: Double,
    private val offsetY: Double,
    internal val rotated: Boolean,
    private val referenceHeight: Double,
) {
    internal val pixelsPerMm get()=(if(selection.style.isMedium)1.0 else 40.0)/unitsPerPixel
    internal val compact135 get() = !selection.style.isMedium && selection.artworkVersion == IndependentCompact135.VERSION
    internal val full135 get() = !selection.style.isMedium && selection.artworkVersion >= IndependentFull135.VERSION
    internal val frameOriginX get()=offsetX
    internal val frameOriginY get()=offsetY

    data class Rect(val left: Int, val top: Int, val rightExclusive: Int, val bottomExclusive: Int) {
        init { require(left < rightExclusive && top < bottomExclusive) }
        val width get() = rightExclusive - left
        val height get() = bottomExclusive - top
        operator fun contains(p: Pair<Int, Int>) =
            p.first in left until rightExclusive && p.second in top until bottomExclusive
    }

    /**
     * Pixel-center sample in landscape artwork coordinates. 135 uses atlas pixels;
     * 120 uses millimetres from the left end of the chosen crop. Rotate the artwork,
     * not the user's photo; the photo is independently cover-fit to the aperture.
     */
    fun artworkPoint(x: Int, y: Int): Pair<Double, Double> {
        require(x in 0 until outputWidth && y in 0 until outputHeight)
        val xx = (x + .5 - offsetX) * unitsPerPixel
        val yy = (y + .5 - offsetY) * unitsPerPixel
        return if (rotated) yy to (referenceHeight - xx) else xx to yy
    }

    /** Address the frozen photo independently of its output profile. */
    fun sourcePoint(x: Int, y: Int): Pair<Double, Double> {
        val scale = maxOf(aperture.width.toDouble() / sourceWidth, aperture.height.toDouble() / sourceHeight)
        return (sourceWidth * .5 + (x + .5 - aperture.left - aperture.width * .5) / scale - .5)
            .coerceIn(0.0, sourceWidth - 1.0) to
            (sourceHeight * .5 + (y + .5 - aperture.top - aperture.height * .5) / scale - .5)
                .coerceIn(0.0, sourceHeight - 1.0)
    }

    companion object {
        private const val MAX_DIMENSION = 30_000
        private const val MAX_AREA = 150_000_000L

        fun freeze(s: IndependentBorderSelection.Template, sourceWidth: Int, sourceHeight: Int): IndependentBorderLayout {
            require(sourceWidth in 1..MAX_DIMENSION && sourceHeight in 1..MAX_DIMENSION)
            require(sourceWidth.toLong() * sourceHeight <= MAX_AREA)
            val medium = s.mediumFormat
            val ref = if (medium == null) {
                if (s.artworkVersion == IndependentCompact135.VERSION)
                    Design(1440.0, IndependentCompact135.HEIGHT, 0.0, IndependentCompact135.RAIL,
                        1440.0, 960.0, s.portrait)
                else with(s.format135) {
                    Design(widthPx.toDouble(), 1400.0, endMm * 40.0, 220.0,
                        apertureMm * 40.0, 960.0, rotated(s.portrait))
                }
            } else Design(medium.longitudinalMm + 6, 61.0, 3.0, 2.5, medium.longitudinalMm,
                          56.0, medium.geometry(s.portrait).rotated)
            val aw = if (ref.rotate) ref.apertureHeight else ref.apertureWidth
            val ah = if (ref.rotate) ref.apertureWidth else ref.apertureHeight
            val fw = if (ref.rotate) ref.height else ref.width
            val fh = if (ref.rotate) ref.width else ref.height
            val left = if (ref.rotate) ref.height - ref.top - ref.apertureHeight else ref.left
            val top = if (ref.rotate) ref.left else ref.top
            val scale = minOf(sourceWidth / aw, sourceHeight / ah)
            val ow = maxOf(1, ceil(fw * scale - 1e-8).toInt())
            val oh = maxOf(1, ceil(fh * scale - 1e-8).toInt())
            require(ow in 1..MAX_DIMENSION && oh in 1..MAX_DIMENSION && ow.toLong() * oh <= MAX_AREA)
            val dx = (ow - fw * scale) * .5
            val dy = (oh - fh * scale) * .5
            val apw = (aw * scale).roundToInt().coerceIn(1, ow)
            val aph = (ah * scale).roundToInt().coerceIn(1, oh)
            val l = floor(dx + left * scale + .5).toInt().coerceIn(0, ow - apw)
            val t = floor(dy + top * scale + .5).toInt().coerceIn(0, oh - aph)
            return IndependentBorderLayout(s, sourceWidth, sourceHeight, ow, oh,
                Rect(l, t, l + apw, t + aph), 1.0 / scale, dx, dy, ref.rotate, ref.height)
        }

        private data class Design(
            val width: Double, val height: Double,
            val left: Double, val top: Double,
            val apertureWidth: Double, val apertureHeight: Double, val rotate: Boolean,
        )
    }
}
