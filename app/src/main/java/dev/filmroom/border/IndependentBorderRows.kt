package dev.filmroom.border

import kotlin.math.floor

/**
 * Shared final-output row operation. [Photo] supplies linear pixels in the chosen output
 * colour space. [ArtColor] converts only sRGB border pixels into that space. Neither
 * receives film settings. The photo is never quantized, clamped or passed through sRGB.
 */
internal object IndependentBorderRows {
    fun interface Photo {
        /** Bilinearly sample linear output pixels at source index coordinates. */
        fun sample(x: Double, y: Double, rgb: FloatArray)
    }

    fun interface ArtColor {
        fun convert(rgb: FloatArray)
    }

    /** A straight ARGB image. Only exact art locations receive the matte. */
    class Atlas(val width: Int, val height: Int, private val pixels: IntArray) {
        init { require(width > 0 && height > 0 && pixels.size.toLong() == width.toLong() * height) }
        fun argb(x: Int, y: Int): Int = pixels[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]
    }

    fun row(
        layout: IndependentBorderLayout,
        atlas: Atlas,
        y: Int,
        photo: Photo,
        normalizedSrgb: FloatArray,
        artColor: ArtColor,
        output: FloatArray,
    ) {
        require(normalizedSrgb.size == 256 && output.size == layout.outputWidth * 3)
        val medium = layout.selection.mediumFormat != null
        val matte = if (layout.selection.whiteHoles) 1f else 0f
        val rel = FloatArray(3)
        val source = FloatArray(3)
        for (x in 0 until layout.outputWidth) {
            val inside = (x to y) in layout.aperture
            val p = layout.artworkPoint(x, y)
            val argb = if (medium) mediumAtlasArgb(layout, atlas, p)
                       else if (layout.full135) {
                           if (inside) 0 else IndependentFull135.sample(layout.selection.style,p,layout.unitsPerPixel,layout.selection.format135.widthPx,atlas::argb)
                       }
                       else if (layout.compact135) {
                           if (inside) 0 else IndependentCompact135.sample(layout.selection.style,p,atlas::argb)
                       } else atlas.argb(floor(p.first).toInt(), floor(p.second).toInt())
            val a = (argb ushr 24) / 255f
            val at = 3 * x
            val frameAlpha = if (medium && inside) 0f else a
            if (inside && frameAlpha < 1f) {
                val src = layout.sourcePoint(x, y)
                photo.sample(src.first, src.second, source)
            } else source.fill(matte)
            if (frameAlpha == 0f) {
                for (c in 0..2) output[at + c] = source[c]
                continue
            }
            rel[0] = normalizedSrgb[argb ushr 16 and 255]
            rel[1] = normalizedSrgb[argb ushr 8 and 255]
            rel[2] = normalizedSrgb[argb and 255]
            artColor.convert(rel)
            for (c in 0..2) output[at + c] = rel[c] * frameAlpha + source[c] * (1f - frameAlpha)
        }
    }

    private fun mediumAtlasArgb(
        layout: IndependentBorderLayout, atlas: Atlas, point: Pair<Double, Double>,
    ): Int {
        require(atlas.height == 50)
        val format = checkNotNull(layout.selection.mediumFormat)
        val across = point.second
        // The unprinted end rails share the same material as the bottom edge, not the image.
        if (across in 2.5..58.5) return atlas.argb(0, 25)
        val atlasX = IndependentMediumRailPlan.sampleX(point.first, format.longitudinalMm, atlas.width,
            layout.selection.style == IndependentBorderTemplate.REVERSE_PLATE_120)
        val atlasY = if (across < 2.5) floor(across * 10).toInt().coerceIn(0, 24)
                     else (25 + floor((across - 58.5) * 10).toInt()).coerceIn(25, 49)
        return atlas.argb(atlasX, atlasY)
    }
}
