package dev.filmroom.ui

internal object FilmPickerMotion {
    fun dragProgress(distance: Float, travel: Float): Float =
        (distance / travel.coerceAtLeast(1f)).coerceIn(0f, 1f)

    fun lerp(from: Float, to: Float, progress: Float): Float =
        from + (to - from) * progress

    // Blur is mild far from the selector and strongest near its upper edge.
    fun blurAt(progress: Float, relativeY: Float): Float =
        progress * lerp(.16f, 1f, relativeY.coerceIn(0f, 1f))
}
