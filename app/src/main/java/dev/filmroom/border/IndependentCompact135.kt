package dev.filmroom.border

import kotlin.math.floor

/** A 36 mm image opening with only the two long rails. Source atlas stays at 1520×1400. */
internal object IndependentCompact135 {
    const val VERSION = 2
    const val RAIL = 152.0
    const val HEIGHT = 960.0 + 2 * RAIL
    const val RAIL_MM = RAIL / 40.0
    const val HEIGHT_MM = HEIGHT / 40.0
    const val ALONG_SCALE = 1440.0 / 1520.0
    private const val SOURCE_RAIL = 220.0
    private const val LOWER_ATLAS = 1180
    private const val LOWER_START = RAIL + 960.0

    fun topRailMm(sourceMm: Double) = sourceMm * RAIL / SOURCE_RAIL

    /** Rows and interactive preview use the same mapping. The full along-rail print
     * is retained, including the labels near each end of the old atlas. */
    inline fun sample(style: IndependentBorderTemplate, point: Pair<Double, Double>, read: (Int, Int) -> Int): Int {
        val x = floor(point.first / ALONG_SCALE).toInt()
        if (point.second < RAIL) {
            return read(x, floor(point.second * SOURCE_RAIL / RAIL).toInt().coerceIn(0,217))
        }
        val y = (point.second - LOWER_START).coerceIn(0.0, RAIL)
        if (style != IndependentBorderTemplate.BARCODE_135) {
            return read(x, LOWER_ATLAS + floor(y * SOURCE_RAIL / RAIL).toInt().coerceIn(2,219))
        }

        // In the old atlas the first 19 scanlines of barcode pass through the lower
        // sprockets. Reuse the texture immediately above that intersection, keep the
        // authored hole alpha, then separate the holes from the intact barcode body
        // with four samples of the original blank outer margin.
        return when {
            y < 76.0 -> {
                val sy = LOWER_ATLAS + floor(y * 140.0 / 76.0).toInt()
                val argb = read(x, sy)
                if (sy < 1301) argb else {
                    // The last nominally clean row already has subpixel ink in the
                    // actual scan. Sample the verified opaque row before the holes.
                    (argb and 0xff000000.toInt()) or (read(x, 1204) and 0x00ffffff)
                }
            }
            y < 80.0 -> read(x, 1396 + floor(y - 76.0).toInt())
            else -> read(x, 1320 + floor((y - 80.0) * 80.0 / 72.0).toInt().coerceAtMost(79))
        }
    }
}
