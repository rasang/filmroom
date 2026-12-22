package dev.filmroom.border

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Version 3. All six designs share the same physical perforations. Coordinates are
 * in the original 38 x 35 mm landscape atlas, before the optional 90° rotation. */
internal object IndependentFull135 {
    const val VERSION = 3
    const val UNITS_PER_MM = 40.0
    const val WIDTH = 1520
    const val HEIGHT = 1400
    const val RAIL = 220
    const val PITCH_MM = 4.75
    const val CENTER_GAP_MM = 4 * PITCH_MM

    // ISO 1007:2000, table 2. The short dimension runs along the film.
    private const val PITCH = PITCH_MM * UNITS_PER_MM
    private const val HALF_WIDTH = 1.98 * UNITS_PER_MM / 2
    private const val HALF_HEIGHT = 2.80 * UNITS_PER_MM / 2
    private const val RADIUS = .50 * UNITS_PER_MM
    private const val CENTER = 2.00 * UNITS_PER_MM + HALF_HEIGHT

    /** Rounded rectangle in film coordinates, with a one-output-pixel transition.
     * Evaluating at the output resolution also keeps large exports smooth. */
    fun opacity(x: Double, y: Double, unitsPerPixel: Double): Int {
        val dy = abs(minOf(y, HEIGHT - y) - CENTER)
        if (dy >= HALF_HEIGHT + unitsPerPixel * .5) return 255
        val dx = abs(x % PITCH - PITCH * .5)
        if (dx >= HALF_WIDTH + unitsPerPixel * .5) return 255
        val u = dx - (HALF_WIDTH - RADIUS)
        val v = dy - (HALF_HEIGHT - RADIUS)
        val distance = if (u <= 0 || v <= 0) maxOf(u, v) else sqrt(u * u + v * v)
        return ((.5 + (distance - RADIUS) / unitsPerPixel) * 255).roundToInt().coerceIn(0, 255)
    }

    /** Only the print band is refitted. The two old barcodes extend into the
     * holes. Take intact rows below the old cutouts and leave a 5 px gutter. */
    private fun sourceY(style: IndependentBorderTemplate, y: Int): Int {
        if (style == IndependentBorderTemplate.SIMPLE_135) return when (y) {
            in 218..219 -> 217
            in 1180..1181 -> 1182
            else -> y
        }
        if (y < 1298) return y
        val first = when (style) {
            IndependentBorderTemplate.BARCODE_135 -> 1320
            IndependentBorderTemplate.COLOR_LINES_135 -> 1305
            else -> return y
        }
        if (y < 1325) return 1204 // blank emulsion before the barcode
        return first + ((y - 1325 + .5) * (HEIGHT - first) / (HEIGHT - 1325)).toInt()
    }

    inline fun sample(
        style: IndependentBorderTemplate, point: Pair<Double, Double>, unitsPerPixel: Double,
        read: (Int, Int) -> Int,
    ) = sample(style, point, unitsPerPixel, WIDTH, read)

    inline fun sample(
        style: IndependentBorderTemplate, point: Pair<Double, Double>, unitsPerPixel: Double,
        width: Int, read: (Int, Int) -> Int,
    ): Int {
        val x = point.first.toInt().coerceIn(0, width - 1)
        val y = point.second.toInt().coerceIn(0, HEIGHT - 1)
        val a = opacity(point.first, point.second, unitsPerPixel)
        if (a == 0) return 0
        val sy = sourceY(style, y)
        val original = read(x, sy)
        // Fill the former hole fringes from the adjacent unpunched part of the
        // same scanline. This also restores both stripes on the colour-line film.
        val ink = if (original ushr 24 == 255) original else {
            val gap = (x / PITCH).toInt() * PITCH.toInt() + 160
            read(gap, sy)
        }
        return (a shl 24) or (ink and 0x00ffffff)
    }
}
