package dev.filmroom.effects

import dev.filmroom.engine.NativeMemoryPolicy
import kotlin.math.*

/** Resolution is the scene canvas, not a claim of lossless video or gallery compatibility. */
enum class EffectExportQuality(val longEdge: Int) { ORIGINAL(0), P3840(3840), P1920(1920), P1080(1080) }
data class EffectExportSize(val width: Int, val height: Int) {
    val longEdge get() = max(width,height)
    internal val pixelCount get() = width.toLong() * height

    internal fun limitedTo(edge: Int): EffectExportSize {
        if (longEdge <= edge) return this
        val scale = edge.toDouble() / longEdge
        return EffectExportSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
    }
}
data class EffectExportReport(val requested: EffectExportSize, val actual: EffectExportSize,
    val inputLimited: Boolean, val fallback: Boolean) {
    val reduced get() = inputLimited || fallback || actual.width < requested.width || actual.height < requested.height
}
internal data class EffectExportOption(val quality: EffectExportQuality, val size: EffectExportSize)

internal data class EffectExportBounds(val source: EffectExportSize?, val result: EffectExportSize,
                                       val composedSource: EffectExportSize? = source) {
    fun requested(kind: EffectKind, quality: EffectExportQuality): EffectExportSize {
        val input = composedSource ?: result
        return EffectExportResolution.desired(kind, input.width, input.height, result.width, result.height, quality)
    }
}

object EffectExportResolution {
    private const val MIN_FALLBACK_EDGE = 240

    fun desired(kind: EffectKind, sourceWidth: Int, sourceHeight: Int, resultWidth: Int, resultHeight: Int,
                quality: EffectExportQuality): EffectExportSize {
        require(minOf(sourceWidth,sourceHeight,resultWidth,resultHeight)>0)
        val photoAspect = resultWidth.toFloat() / resultHeight
        val aspect = EffectGeometry.sceneAspect(kind, photoAspect).toDouble()
        val (photoWidth, photoHeight) = apertureFractions(kind, photoAspect)
        // Scene fractions match the renderer's contain() image viewport, including its bezel.
        val width = if (kind == EffectKind.LIGHT_TABLE) resultWidth else max(sourceWidth, resultWidth)
        val height = if (kind == EffectKind.LIGHT_TABLE) resultHeight else max(sourceHeight, resultHeight)
        val fullWidth = max(width / photoWidth, height / photoHeight * aspect)
        val nativeEdge=max(fullWidth,fullWidth/aspect)
        val edge=if(quality==EffectExportQuality.ORIGINAL)nativeEdge else min(nativeEdge,quality.longEdge.toDouble())
        return fit(aspect,edge.toInt().coerceAtLeast(2))
    }

    internal fun imageScale(kind: EffectKind, canvas: EffectExportSize, result: EffectExportSize, image: EffectExportSize): Double {
        val (widthFraction, heightFraction) = apertureFractions(kind, result.width.toFloat() / result.height)
        return minOf(1.0, canvas.width * widthFraction / image.width, canvas.height * heightFraction / image.height)
    }

    private fun apertureFractions(kind: EffectKind, resultAspect: Float): Pair<Double, Double> {
        if (kind == EffectKind.LIGHT_TABLE) return (.93 * .916) to (.88 * .866)
        val layout = EffectGeometry.opticalLayout(resultAspect)
        return (1 - 2 * layout.padX).toDouble() to (1 - 2 * layout.padY).toDouble()
    }

    fun fit(aspect:Double,longEdge:Int):EffectExportSize {
        fun even(v:Double)=max(2,v.toInt()/2*2)
        return if(aspect>=1)EffectExportSize(even(longEdge.toDouble()),even(longEdge/aspect))
               else EffectExportSize(even(longEdge*aspect),even(longEdge.toDouble()))
    }

    internal fun codecLongEdge(requested: EffectExportSize, maxWidth: Int, maxHeight: Int): Int {
        val aspect = requested.width.toDouble() / requested.height
        return if (aspect >= 1.0) minOf(maxWidth, (maxHeight * aspect).toInt())
        else minOf(maxHeight, (maxWidth / aspect).toInt())
    }
    /** Probe sizes close together before decoding. Encoder fallbacks after a real failure are coarser. */
    internal fun inputCandidates(requested: EffectExportSize, sizeLimit: Int = requested.longEdge,
                                 maxPixels: Long = Long.MAX_VALUE): Sequence<EffectExportSize> {
        val aspect = requested.width.toDouble() / requested.height
        val pixelEdge = sqrt(maxPixels.toDouble() * maxOf(aspect, 1.0 / aspect)).toInt()
        return generateSequence(minOf(requested.longEdge, sizeLimit, pixelEdge)) { edge ->
            if (edge > MIN_FALLBACK_EDGE) (edge - 64).coerceAtLeast(MIN_FALLBACK_EDGE) else null
        }.map { fit(aspect, it) }.filter { it.pixelCount <= maxPixels }.distinct()
    }

    internal fun options(requested: (EffectExportQuality) -> EffectExportSize,
                         estimate: (EffectExportSize) -> EffectExportSize?): List<EffectExportOption> {
        val maximum = estimate(requested(EffectExportQuality.ORIGINAL)) ?: return emptyList()
        val sizes = mutableSetOf(maximum)
        return buildList {
            add(EffectExportOption(EffectExportQuality.ORIGINAL, maximum))
            for (quality in EffectExportQuality.entries) {
                if (quality.longEdge !in 1 until maximum.longEdge) continue
                val size = estimate(requested(quality)) ?: continue
                if (sizes.add(size)) add(EffectExportOption(quality, size))
            }
        }
    }

    fun candidates(requested:EffectExportSize, available:EffectExportSize, sizeLimit:Int):List<EffectExportSize> {
        val top = minOf(requested.longEdge, available.longEdge, sizeLimit)
        val largest = generateSequence(top) { edge ->
            if (edge > 6144) (edge * 7L / 8L).toInt().coerceAtLeast(6144) else null
        }.toList()
        val lower = listOf(5120,4096,3840,3200,2880,2560,1920,1280,1080,720,480,360,MIN_FALLBACK_EDGE)
        return (largest + lower.filter { it < largest.last() })
            .map{fit(requested.width.toDouble()/requested.height,it)}.distinct()
    }

    internal fun nextSmallerSize(actual: EffectExportSize): EffectExportSize? =
        candidates(actual, actual, actual.longEdge).firstOrNull { it.longEdge < actual.longEdge }
}

/** Estimate the largest phase while the export owns the decoded photos. */
internal object EffectExportMemory {
    fun peakBytes(canvas: EffectExportSize, result: EffectExportSize, source: EffectExportSize?,
                  composed: EffectExportSize?, live: Boolean): Long {
        fun rgba(size: EffectExportSize?) = size?.pixelCount?.times(4L) ?: 0L
        val resultBytes = rgba(result)
        val sourceBytes = rgba(source)
        val composedBytes = rgba(composed)
        val canvasBytes = rgba(canvas)
        val decodedBytes = resultBytes + sourceBytes
        val textureBytes = resultBytes + if (composed == null) sourceBytes else composedBytes
        // Decoder scratch or the source conversion can overlap the two decoded photographs.
        val decodePeak = decodedBytes + maxOf(resultBytes, sourceBytes) + composedBytes
        // Retained bitmaps, possible fitted copies, uploaded textures and encoder surfaces.
        val videoPeak = textureBytes * 3L + canvasBytes * 4L
        // The encoded video is rendered before the cover is decoded and copied to sRGB.
        val coverPeak = if (live) textureBytes + canvasBytes * 5L else 0L
        return 32L * NativeMemoryPolicy.MIB + maxOf(decodePeak, videoPeak, coverPeak)
    }
}
