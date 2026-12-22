package dev.filmroom.border

/** Measured along the moving 35 mm strip. The cross-film aperture is always 24 mm.
 * A half-frame camera exposes a portrait frame with the strip running horizontally. */
enum class Format135(val apertureMm: Double, val perforations: Int) {
    STANDARD(36.0, 8), HALF(18.0, 4), XPAN(65.0, 14);

    val widthMm get() = perforations * IndependentFull135.PITCH_MM
    val endMm get() = (widthMm - apertureMm) / 2
    internal val widthPx get() = (widthMm * IndependentFull135.UNITS_PER_MM).toInt()
    fun rotated(portrait: Boolean) = (this == HALF) xor portrait
    fun aspect(portrait: Boolean) = if (rotated(portrait)) 24.0 / apertureMm else apertureMm / 24.0
}
