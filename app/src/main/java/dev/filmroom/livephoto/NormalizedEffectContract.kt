package dev.filmroom.livephoto

import dev.filmroom.livephoto.core.SdkLimits

/** Restricted input contract for the native, audio-bearing three-second effect exporter. */
internal object NormalizedEffectContract {
    fun validate(durationUs: Long, width: Int, height: Int, rotation: Int, hasAudio: Boolean, maxLongEdge: Int) {
        require(width in 1..SdkLimits.MAX_JPEG_EDGE && height in 1..SdkLimits.MAX_JPEG_EDGE &&
            maxOf(width, height).toLong() <= maxLongEdge.toLong() + 16 && width.toLong() * height <= SdkLimits.MAX_JPEG_PIXELS
        ) { "Unexpected video dimensions" }
        require(rotation == 0) { "Effect video must contain upright pixels" }
        require(hasAudio) { "Effect video must contain its sound track" }
        require(durationUs in 2_900_000..3_100_000) { "Effect video must be three seconds" }
    }
}
