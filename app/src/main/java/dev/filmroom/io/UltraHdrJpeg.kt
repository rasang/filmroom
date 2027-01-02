package dev.filmroom.io

import android.graphics.Bitmap
import dev.filmroom.codec.NativeCodecBridge
import dev.filmroom.imprint.ImprintPlan
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Full-size JPEG/R with an independently encoded, bounded luminance gain map. */
internal object UltraHdrJpeg {
    private const val MAX_GAIN_STOPS = 2f
    private const val MAX_GAIN_RATIO = 4f
    private const val MIN_METADATA_STOPS = .05f
    private const val MAX_GAIN_SIDE = 1536
    private const val MAX_GAIN_PIXELS = 1_048_576
    private const val HIGHLIGHT_KNEE = .60f
    private const val KNEE_HALF_WIDTH = .05f
    private const val HIGHLIGHT_SLOPE = 2.3f
    private const val MPF_PAYLOAD_BYTES = 86
    private const val XMP_NAMESPACE = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val GAIN_NAMESPACE = "http://ns.adobe.com/hdr-gain-map/1.0/"
    private const val ISO_NAMESPACE = "urn:iso:std:iso:ts:21496:-1\u0000"

    data class GainRange(
        val maxGainStops: Float,
        val displayHeadroomStops: Float,
        val displayMinStops: Float = 0f,
        val offset: Float = 0f,
        val rgb: Boolean = false,
    )

    private fun scanCeiling(brightnessEv: Double) = 2.0.pow(brightnessEv).toFloat()

    fun referenceWhite(brightnessEv: Double) = minOf(1f, scanCeiling(brightnessEv))

    /** Restores the same pre-brightness white clip as the normal engine output. */
    fun writeSdrSource(source: File, destination: File, width: Int, height: Int, brightnessEv: Double,
                       checkActive: () -> Unit, onRow: (Int) -> Unit) {
        require(source.length() == LinearRgb.byteCount(width, height))
        val ceiling = scanCeiling(brightnessEv)
        require(ceiling.isFinite() && ceiling > 0f)
        val row = ByteArray(width * 12)
        val values = ByteBuffer.wrap(row).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val floats = FloatArray(width * 3)
        DataInputStream(source.inputStream().buffered(512 * 1024)).use { input ->
            destination.outputStream().buffered(512 * 1024).use { out ->
                repeat(height) { y ->
                    checkActive()
                    input.readFully(row)
                    values.position(0)
                    values.get(floats)
                    var clamped = false
                    for (i in floats.indices) {
                        val value = floats[i]
                        if (!value.isFinite()) throw IOException("Nonfinite HDR render")
                        if (value > ceiling) {
                            floats[i] = ceiling
                            clamped = true
                        }
                    }
                    if (clamped) {
                        values.position(0)
                        values.put(floats)
                    }
                    out.write(row)
                    onRow(y + 1)
                }
            }
        }
        checkActive()
    }

    internal fun gainMapDimensions(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val scale = minOf(1.0, MAX_GAIN_SIDE.toDouble() / maxOf(width, height),
            sqrt(MAX_GAIN_PIXELS / (width.toDouble() * height)))
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }

    /** Work in final output coordinates so the same mask can protect both render passes. */
    fun photoMask(width: Int, height: Int, isPhoto: ((Double, Double) -> Boolean)?,
                  imprint: ImprintPlan?, dimensions: Pair<Int, Int> = gainMapDimensions(width, height),
                  checkActive: () -> Unit): BooleanArray? {
        val stamps = imprint?.stamps.orEmpty()
        if (isPhoto == null && stamps.isEmpty()) return null
        val (mapWidth, mapHeight) = dimensions
        val accepted = BooleanArray(mapWidth * mapHeight)
        val cellWidth = width.toDouble() / mapWidth
        val cellHeight = height.toDouble() / mapHeight
        val fullSize = mapWidth == width && mapHeight == height
        // Some CPU decoders sample at the grid origin and use the horizontal
        // scale for both axes when the aspect ratios are close.
        val decoderHeight = if (abs(cellHeight - cellWidth) <= .01 * cellWidth) cellWidth else cellHeight
        for (y in 0 until mapHeight) {
            checkActive()
            val top = if (fullSize) y + .5 else minOf((y - .5) * cellHeight, (y - 1) * decoderHeight + .5)
            val bottom = if (fullSize) y + .5 else maxOf((y + 1.5) * cellHeight, (y + 1) * decoderHeight + .5)
            for (x in 0 until mapWidth) {
                val left = if (fullSize) x + .5 else minOf((x - .5) * cellWidth, (x - 1) * cellWidth + .5)
                val right = if (fullSize) x + .5 else (x + 1.5) * cellWidth
                if (isPhoto != null) {
                    if (!isPhoto(left, top)) continue
                    if (!fullSize && (!isPhoto(right, top) || !isPhoto(left, bottom) || !isPhoto(right, bottom))) continue
                }
                if (stamps.isNotEmpty()) {
                    val firstX = ceil(left - .5).toInt()
                    val firstY = ceil(top - .5).toInt()
                    val lastX = floor(right - .5).toInt()
                    val lastY = floor(bottom - .5).toInt()
                    if (stamps.any {
                        it.raster.hasInk(firstX - it.left, firstY - it.top, lastX - it.left, lastY - it.top)
                    }) continue
                }
                accepted[y * mapWidth + x] = true
            }
        }
        return accepted
    }

    // ITU-R BT.2446-1 §5.1.3 display-light knee and slope, relative to the JPEG/R
    // base white. The quadratic transition matches the value and slope on both sides.
    private fun highlightGain(level: Float): Float {
        val x = minOf(level, 1f)
        if (x <= HIGHLIGHT_KNEE - KNEE_HALF_WIDTH) return 1f
        val above = x - HIGHLIGHT_KNEE
        val shoulder = if (above >= KNEE_HALF_WIDTH) above else {
            val rise = above + KNEE_HALF_WIDTH
            rise * rise / (4f * KNEE_HALF_WIDTH)
        }
        return 1f + (HIGHLIGHT_SLOPE - 1f) * shoulder / level
    }

    private fun mapIndex(pixel: Int, size: Int, mapSize: Int) = (2 * pixel + 1) * mapSize / (2 * size)

    // Local luminance distinguishes colored lights from broad patches of the same
    // color. A rolling box uses every valid sample with only one row of scratch.
    private fun weightColoredHighlights(gain: FloatArray, luminance: FloatArray, columns: IntArray,
                                        rows: IntArray, photoMask: BooleanArray?, checkActive: () -> Unit) {
        val width = columns.size
        val radius = maxOf(1, maxOf(width, rows.size) / 64)
        val columnLuminance = DoubleArray(width)
        val columnSamples = IntArray(width)
        fun includeRow(row: Int, direction: Int) {
            for (x in columns.indices) {
                val at = row * width + x
                if (photoMask?.get(at) == false) continue
                columnLuminance[x] += direction * luminance[at].toDouble()
                columnSamples[x] += direction * columns[x] * rows[row]
            }
        }
        for (y in 0 until minOf(radius, rows.size)) includeRow(y, 1)
        for (y in rows.indices) {
            checkActive()
            if (y + radius in rows.indices) includeRow(y + radius, 1)
            if (y > radius) includeRow(y - radius - 1, -1)

            var localLuminance = 0.0
            var localSamples = 0
            for (x in 0 until minOf(radius, width)) {
                localLuminance += columnLuminance[x]
                localSamples += columnSamples[x]
            }
            for (x in columns.indices) {
                val right = x + radius
                if (right < width) {
                    localLuminance += columnLuminance[right]
                    localSamples += columnSamples[right]
                }
                if (x > radius) {
                    val left = x - radius - 1
                    localLuminance -= columnLuminance[left]
                    localSamples -= columnSamples[left]
                }
                val at = y * width + x
                if (gain[at] > 0f) {
                    val center = luminance[at].toDouble() / (columns[x] * rows[y])
                    val surround = localLuminance / localSamples
                    gain[at] *= (1.0 - surround / center).coerceIn(0.0, 1.0).toFloat()
                }
            }
        }
    }

    /** Same accumulation as the scalar loop. Each native worker owns complete
     * gain cells. A split row continues its sum in the next input band. */
    internal fun accumulateNative(
        sdr: File, hdr: File, width: Int, height: Int, mapWidth: Int, mapHeight: Int,
        weights: FloatArray, clip: Float, white: Float, restore: Boolean, mask: BooleanArray?,
        sdrY: FloatArray, hdrY: FloatArray, color: FloatArray, peak: FloatArray,
        checkActive: () -> Unit, onRow: (Int) -> Unit,
    ): Boolean {
        if (!NativeCodecBridge.available || !(1f / white).isFinite()) return false
        val stride = width * 12
        val batch = minOf(64, 512 * 1024 / stride)
        LinearSpoolInput(sdr).use { first ->
            (if (sdr == hdr) null else LinearSpoolInput(hdr)).use { second ->
                val firstFd = first.fdAtStart
                val secondFd = second?.fdAtStart ?: -1
                val base = if (firstFd < 0) ByteArray(stride * batch) else null
                val extended = if (second != null && secondFd < 0) ByteArray(stride * batch) else null
                for (y in 0 until height step batch) {
                    checkActive()
                    val rows = minOf(height - y, batch)
                    if (base != null) first.readFully(base, 0, stride * rows)
                    if (extended != null) second!!.readFully(extended, 0, stride * rows)
                    val ok = try {
                        NativeCodecBridge.nativeGainRows(base, extended, firstFd,
                            secondFd, width, height, mapWidth, mapHeight, y, rows,
                            weights, clip, white, restore, mask, sdrY, hdrY, color, peak)
                    } catch (e: UnsatisfiedLinkError) {
                        // No band published yet, so the scalar reader can start at zero.
                        if (y == 0) return false
                        throw e
                    }
                    if (!ok && y == 0) return false
                    if (!ok) throw IOException("Invalid HDR luminance data")
                    for (completed in y + 1..y + rows) {
                        checkActive()
                        onRow(completed)
                    }
                }
            }
        }
        return true
    }

    internal fun accumulateScalar(
        sdr: File, hdr: File, width: Int, height: Int, mapWidth: Int, mapHeight: Int,
        weights: FloatArray, clip: Float, referenceWhite: Float, restoreAboveReferenceWhiteOnly: Boolean,
        photoMask: BooleanArray?, sdrLuminance: FloatArray, hdrLuminance: FloatArray,
        coloredHighlights: FloatArray, peakChannel: FloatArray,
        checkActive: () -> Unit, onRow: (Int) -> Unit,
    ) {
        val (rY, gY, bY) = weights
        val columns = IntArray(width) { mapIndex(it, width, mapWidth) }
        val inverseWhite = 1f / referenceWhite
        // Bulk-convert little-endian RGB instead of three or six buffer calls
        // per pixel. Share one byte buffer and retain at most half a row per
        // float plane. Preserve map cell order, including odd-width tails.
        val single = sdr == hdr
        val chunk = ((width + 1) / 2).coerceAtMost(8192)
        val bytes = ByteArray(chunk * 12)
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val base = FloatArray(chunk * 3)
        val extended = if (single) base else FloatArray(chunk * 3)
        fun read(input: DataInputStream, dest: FloatArray, count: Int) {
            input.readFully(bytes, 0, count * 12)
            samples.position(0)
            samples.get(dest, 0, count * 3)
        }
        DataInputStream(sdr.inputStream().buffered(512 * 1024)).use { sdrInput ->
            (if (single) null else DataInputStream(hdr.inputStream().buffered(512 * 1024))).use { hdrInput ->
                repeat(height) { y ->
                    checkActive()
                    val rowOffset = mapIndex(y, height, mapHeight) * mapWidth
                    for (left in 0 until width step chunk) {
                        val count = minOf(chunk, width - left)
                        read(sdrInput, base, count)
                        if (hdrInput != null) read(hdrInput, extended, count)
                        for (i in 0 until count) {
                            val at = rowOffset + columns[left + i]
                            if (photoMask?.get(at) == false) continue
                            val pos = i * 3
                            val baseR = base[pos]
                            val baseG = base[pos + 1]
                            val baseB = base[pos + 2]
                            val hr = extended[pos]
                            val hg = extended[pos + 1]
                            val hb = extended[pos + 2]
                            val r = baseR.coerceIn(0f, clip)
                            val g = baseG.coerceIn(0f, clip)
                            val b = baseB.coerceIn(0f, clip)
                            val sdrY = rY * r + gY * g + bY * b
                            val hdrY = if (single && r == baseR && g == baseG && b == baseB) sdrY
                                else rY * hr.coerceAtLeast(0f) + gY * hg.coerceAtLeast(0f) + bY * hb.coerceAtLeast(0f)
                            if (!sdrY.isFinite() || !hdrY.isFinite()) throw IOException("Nonfinite HDR luminance")
                            sdrLuminance[at] += sdrY
                            val peak = maxOf(r, g, b)
                            peakChannel[at] = maxOf(peakChannel[at], peak)
                            // An unrolled tone curve also changes the shoulder below white.
                            // Add only its above-white signal to the matching SDR rendition.
                            val recoveredY = if (restoreAboveReferenceWhiteOnly) {
                                sdrY + (hdrY - maxOf(sdrY, referenceWhite)).coerceAtLeast(0f)
                            } else hdrY
                            // Below both knees the existing gain curve is
                            // exactly 1. No extra contribution can be added
                            // when the extended and base luminances agree.
                            if (recoveredY == sdrY && peak * inverseWhite <= HIGHLIGHT_KNEE - KNEE_HALF_WIDTH &&
                                sdrY * inverseWhite <= HIGHLIGHT_KNEE - KNEE_HALF_WIDTH) {
                                hdrLuminance[at] += sdrY
                                continue
                            }
                            val luminanceTarget = sdrY * highlightGain(sdrY * inverseWhite)
                            val targetY = maxOf(recoveredY, luminanceTarget)
                            val boundedY = targetY.coerceAtMost(MAX_GAIN_RATIO * sdrY)
                            hdrLuminance[at] += boundedY
                            val colorTarget = if (peak == sdrY) luminanceTarget else sdrY * highlightGain(peak * inverseWhite)
                            coloredHighlights[at] += (colorTarget - boundedY).coerceAtLeast(0f)
                        }
                    }
                    onRow(y + 1)
                }
            }
        }
    }

    /** Compute the highlight lift at source resolution before filtering to the gain map. */
    fun encodeGainMap(sdr: File, hdr: File, width: Int, height: Int, colorSpace: OutputColorSpace,
                      jpeg: File, checkActive: () -> Unit, referenceWhite: Float = 1f,
                      restoreAboveReferenceWhiteOnly: Boolean = false, photoMask: BooleanArray? = null,
                      sdrCeiling: Float? = null, onRow: (Int) -> Unit): GainRange {
        val clip = sdrCeiling ?: 1f
        require(clip > 0f && clip <= 1f)
        require(sdrCeiling == null || (sdr == hdr && clip == referenceWhite && !restoreAboveReferenceWhiteOnly && photoMask == null))
        require(referenceWhite > 0f && referenceWhite <= 1f)
        val byteCount = LinearRgb.byteCount(width, height)
        require(sdr.length() == byteCount && hdr.length() == byteCount)
        val (mapWidth, mapHeight) = gainMapDimensions(width, height)
        val cells = mapWidth * mapHeight
        require(photoMask == null || photoMask.size == cells)
        val samplesPerColumn = IntArray(mapWidth)
        val samplesPerRow = IntArray(mapHeight)
        for (x in 0 until width) samplesPerColumn[mapIndex(x, width, mapWidth)]++
        for (y in 0 until height) samplesPerRow[mapIndex(y, height, mapHeight)]++
        val sdrLuminance = FloatArray(cells)
        val hdrLuminance = FloatArray(cells)
        val coloredHighlights = FloatArray(cells)
        val peakChannel = FloatArray(cells)
        val weights = when (colorSpace) {
            OutputColorSpace.SRGB -> floatArrayOf(.2126f, .7152f, .0722f)
            OutputColorSpace.DISPLAY_P3 -> floatArrayOf(.228975f, .691739f, .079287f)
            OutputColorSpace.ADOBE_RGB -> floatArrayOf(.297345f, .627364f, .075291f)
        }
        if (width.toLong() * height < 1_048_576 ||
            !accumulateNative(sdr, hdr, width, height, mapWidth, mapHeight, weights,
                clip, referenceWhite, restoreAboveReferenceWhiteOnly, photoMask, sdrLuminance, hdrLuminance,
                coloredHighlights, peakChannel, checkActive, onRow)) {
            accumulateScalar(sdr, hdr, width, height, mapWidth, mapHeight, weights,
                clip, referenceWhite, restoreAboveReferenceWhiteOnly, photoMask, sdrLuminance, hdrLuminance,
                coloredHighlights, peakChannel, checkActive, onRow)
        }
        if (coloredHighlights.any { it > 0f }) weightColoredHighlights(coloredHighlights, sdrLuminance,
            samplesPerColumn, samplesPerRow, photoMask, checkActive)
        // Reuse the accumulated HDR array once each cell becomes a log gain.
        val stops = hdrLuminance
        var peak = MIN_METADATA_STOPS
        // A crop should also keep the same gain on a display with limited headroom.
        // Larger measured HDR peaks can still use a wider range.
        var displayPeak = highlightGain(1f)
        for (y in 0 until mapHeight) {
            checkActive()
            for (x in 0 until mapWidth) {
                val at = y * mapWidth + x
                val base = sdrLuminance[at]
                if (base <= 0f) continue
                val ratio = ((hdrLuminance[at] + coloredHighlights[at]) / base).coerceIn(1f, MAX_GAIN_RATIO)
                val gain = log2(ratio)
                stops[at] = gain
                peak = maxOf(peak, gain)
                if (ratio > 1f) displayPeak = maxOf(displayPeak, peakChannel[at] * ratio)
            }
        }
        val bitmap = Bitmap.createBitmap(mapWidth, mapHeight, Bitmap.Config.ARGB_8888)
        try {
            // Amortize bitmap JNI without allocating a full gain plane.
            val rows = minOf(16, (16384 / mapWidth).coerceAtLeast(1), mapHeight)
            val pixels = IntArray(mapWidth * rows)
            for (y in 0 until mapHeight step rows) {
                val count = minOf(rows, mapHeight - y)
                repeat(count) { row ->
                    checkActive()
                    for (x in 0 until mapWidth) {
                        val level = (255 * stops[(y+row) * mapWidth + x] / peak).roundToInt()
                        pixels[row*mapWidth+x] = 0xff000000.toInt() or (level * 0x010101)
                    }
                }
                bitmap.setPixels(pixels, 0, mapWidth, 0, y, mapWidth, count)
            }
            jpeg.outputStream().buffered().use {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 98, it)) throw IOException("Gain map JPEG encoding failed")
            }
        } finally {
            bitmap.recycle()
        }
        checkActive()
        return GainRange(peak, log2(displayPeak).coerceIn(MIN_METADATA_STOPS, MAX_GAIN_STOPS))
    }

    /** Add metadata and an auxiliary JPEG without re-encoding either JPEG's image data. */
    fun write(base: File, gainMap: File, range: GainRange, out: OutputStream,
              checkActive: () -> Unit, onBytes: (Long, Long) -> Unit) {
        require(range.maxGainStops in MIN_METADATA_STOPS..8f)
        require(range.displayMinStops in 0f..<range.displayHeadroomStops && range.displayHeadroomStops <= 8f)
        require(range.offset in 0f..1f)
        val basePrefix = jpegMetadataEnd(base)
        val gainPrefix = jpegMetadataEnd(gainMap)
        val gainHeader = if (range.rgb) gainHeaderWithoutProfile(gainMap, gainPrefix) else null
        val gainStops = range.maxGainStops
        val gainXmp = xmp("""
            <rdf:Description xmlns:hdrgm="$GAIN_NAMESPACE" hdrgm:Version="1.0"
                hdrgm:BaseRenditionIsHDR="False" hdrgm:GainMapMin="0" hdrgm:GainMapMax="$gainStops"
                hdrgm:Gamma="1" hdrgm:OffsetSDR="${range.offset}" hdrgm:OffsetHDR="${range.offset}"
                hdrgm:HDRCapacityMin="${range.displayMinStops}" hdrgm:HDRCapacityMax="${range.displayHeadroomStops}"/>
        """.trimIndent())
        val gainIso = segment(0xe2, isoGainMetadata(range))
        val gainBytes = gainMap.length() + gainXmp.size + gainIso.size +
            (gainHeader?.let { it.size - gainPrefix } ?: 0L)
        val primaryXmp = xmp("""
            <rdf:Description xmlns:Container="http://ns.google.com/photos/1.0/container/"
                xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                xmlns:hdrgm="$GAIN_NAMESPACE" hdrgm:Version="1.0">
              <Container:Directory><rdf:Seq>
                <rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/></rdf:li>
                <rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="GainMap" Item:Mime="image/jpeg" Item:Length="$gainBytes"/></rdf:li>
              </rdf:Seq></Container:Directory>
            </rdf:Description>
        """.trimIndent())
        val primaryIso = segment(0xe2, ISO_NAMESPACE.toByteArray(Charsets.US_ASCII) + ByteArray(4))
        val mpfPosition = basePrefix + primaryXmp.size + primaryIso.size
        val baseBytes = base.length() + primaryXmp.size + primaryIso.size + MPF_PAYLOAD_BYTES + 4
        val index = mpf(baseBytes, gainBytes, baseBytes - mpfPosition - 8)
        val total = baseBytes + gainBytes
        var written = 0L
        val buffer = ByteArray(64 * 1024)
        fun copy(file: File, prefix: Long, metadata: List<ByteArray>, newHeader: ByteArray? = null) {
            file.inputStream().let { stream ->
                if (newHeader != null) stream.channel.position(prefix)
                stream.buffered()
            }.use { input ->
                fun bytes(count: Long) {
                    var remaining = count
                    while (remaining > 0) {
                        checkActive()
                        val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (n <= 0) throw IOException("Truncated JPEG")
                        out.write(buffer, 0, n)
                        remaining -= n
                        written += n
                        onBytes(written, total)
                    }
                }
                if (newHeader == null) bytes(prefix) else {
                    checkActive()
                    out.write(newHeader)
                    written += newHeader.size
                }
                for (part in metadata) {
                    checkActive()
                    out.write(part)
                    written += part.size
                }
                bytes(file.length() - prefix)
            }
        }
        copy(base, basePrefix, listOf(primaryXmp, primaryIso, index))
        copy(gainMap, gainPrefix, listOf(gainXmp, gainIso), gainHeader)
        check(written == total)
    }

    /** Auxiliary samples are numeric gain codes and use the primary's gamut. */
    private fun gainHeaderWithoutProfile(jpeg: File, end: Long): ByteArray {
        require(end in 2..(2L * 1024 * 1024))
        val header = ByteArray(end.toInt())
        DataInputStream(jpeg.inputStream().buffered()).use { it.readFully(header) }
        val icc = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
        val output = ByteArrayOutputStream(header.size)
        output.write(header, 0, 2)
        var at = 2
        while (at < header.size) {
            val length = ((header[at + 2].toInt() and 255) shl 8) or (header[at + 3].toInt() and 255)
            val hasProfile = (header[at + 1].toInt() and 255) == 0xe2 && length >= 2 + icc.size &&
                icc.indices.all { header[at + 4 + it] == icc[it] }
            if (!hasProfile) output.write(header, at, length + 2)
            at += length + 2
        }
        return output.toByteArray()
    }

    private fun jpegMetadataEnd(file: File): Long = RandomAccessFile(file, "r").use { input ->
        require(input.length() >= 8 && input.readUnsignedShort() == 0xffd8)
        input.seek(input.length() - 2)
        require(input.readUnsignedShort() == 0xffd9)
        var offset = 2L
        input.seek(offset)
        while (true) {
            val marker = input.readUnsignedShort()
            require(marker ushr 8 == 0xff)
            if (marker !in 0xffe0..0xffef && marker != 0xfffe) break
            val length = input.readUnsignedShort()
            require(length >= 2 && offset + 2 + length < input.length() - 2)
            offset += 2 + length
            input.seek(offset)
        }
        offset
    }

    private fun xmp(description: String) = segment(0xe1, (XMP_NAMESPACE +
        """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">$description</rdf:RDF></x:xmpmeta>"""
        ).toByteArray(Charsets.UTF_8))

    private fun isoGainMetadata(range: GainRange) = binary {
        writeBytes(ISO_NAMESPACE)
        writeInt(0) // Minimum and writer versions, each uint16.
        writeByte(if (range.rgb) 0xc0 else 0x40) // Gain is applied in the primary color space.
        val denominator = 1_000_000
        fun fraction(n: Int, d: Int = 1) { writeInt(n); writeInt(d) }
        fraction((range.displayMinStops * denominator).roundToInt(), denominator)
        fraction((range.displayHeadroomStops * denominator).roundToInt(), denominator)
        val offset = (range.offset * denominator).roundToInt()
        repeat(if (range.rgb) 3 else 1) {
            fraction(0) // Minimum log2 gain.
            fraction((range.maxGainStops * denominator).roundToInt(), denominator)
            fraction(1) // Gamma.
            fraction(offset, denominator)
            fraction(offset, denominator)
        }
    }

    private fun mpf(baseBytes: Long, gainBytes: Long, gainOffset: Long): ByteArray {
        require(listOf(baseBytes, gainBytes, gainOffset).all { it in 1L..0xffffffffL })
        val payload = binary {
            writeBytes("MPF\u0000")
            writeShort(0x4d4d); writeShort(42); writeInt(8) // Big-endian TIFF, first IFD.
            writeShort(3)
            writeShort(0xb000); writeShort(7); writeInt(4); writeBytes("0100")
            writeShort(0xb001); writeShort(4); writeInt(1); writeInt(2)
            writeShort(0xb002); writeShort(7); writeInt(32); writeInt(50)
            writeInt(0) // No next IFD.
            writeInt(0x00030000); writeInt(baseBytes.toInt()); writeInt(0); writeInt(0)
            writeInt(0); writeInt(gainBytes.toInt()); writeInt(gainOffset.toInt()); writeInt(0)
        }
        check(payload.size == MPF_PAYLOAD_BYTES)
        return segment(0xe2, payload)
    }

    private fun segment(marker: Int, payload: ByteArray) = binary {
        require(payload.size <= 65533)
        writeShort(0xff00 or marker)
        writeShort(payload.size + 2)
        write(payload)
    }

    private fun binary(write: DataOutputStream.() -> Unit) =
        ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use(write) }.toByteArray()
}
