package dev.filmroom.ui

import kotlin.math.roundToInt

internal object FilmPickerMotion {
    fun dragProgress(distance: Float, travel: Float): Float =
        (distance / travel.coerceAtLeast(1f)).coerceIn(0f, 1f)

    fun lerp(from: Float, to: Float, progress: Float): Float =
        from + (to - from) * progress

    /** Symmetric room to center even the first, last, or only stock. */
    fun compactCenterInset(viewport: Int, cardWidth: Int): Int =
        ((viewport-cardWidth).coerceAtLeast(0)+1)/2

    fun compactSelectionScroll(viewport: Int, content: Int, left: Int, cardWidth: Int): Int =
        (left+(cardWidth-viewport)/2f).roundToInt().coerceIn(0,(content-viewport).coerceAtLeast(0))

    // Gradient samples used by both Android shaders; coordinates end at the exposed sheet edge.
    val blurStops = floatArrayOf(0f,.18f,.42f,.70f,1f)
    private val mediumAlpha = intArrayOf(0,16,88,176,255)
    private val strongAlpha = intArrayOf(0,3,39,138,255)
    private fun colors(alpha: IntArray) =
        IntArray(alpha.size) { (alpha[it] shl 24) or 0x00ffffff }
    private val mediumColors = colors(mediumAlpha)
    private val strongColors = colors(strongAlpha)
    fun blurStopColors(medium: Boolean): IntArray = if (medium) mediumColors else strongColors

    // Alpha of a branch at a location, independently testable with the same stops as the shader.
    fun blurAt(progress: Float, y: Float, sheetTop: Float = 1f, medium: Boolean = false): Float {
        if (sheetTop <= 0f) return 0f
        val t = (y / sheetTop).coerceIn(0f, 1f)
        val i = (1..blurStops.lastIndex).first { t <= blurStops[it] }
        val local = (t - blurStops[i - 1]) / (blurStops[i] - blurStops[i - 1])
        val alphas = if (medium) mediumAlpha else strongAlpha
        return progress.coerceIn(0f, 1f) * lerp(alphas[i - 1] / 255f, alphas[i] / 255f, local)
    }
}
