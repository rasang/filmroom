package dev.filmroom.io

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** Full-size JPEG/R with an independently encoded, bounded luminance gain map. */
internal object UltraHdrJpeg {
    private const val MAX_GAIN_STOPS = 2f
    private const val MAX_GAIN_SIDE = 1536
    private const val MAX_GAIN_PIXELS = 1_048_576
    private const val MPF_PAYLOAD_BYTES = 86
    private const val XMP_NAMESPACE = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val GAIN_NAMESPACE = "http://ns.adobe.com/hdr-gain-map/1.0/"
    private const val ISO_NAMESPACE = "urn:iso:std:iso:ts:21496:-1\u0000"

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
        DataInputStream(source.inputStream().buffered()).use { input ->
            destination.outputStream().buffered().use { out ->
                repeat(height) { y ->
                    checkActive()
                    input.readFully(row)
                    for (i in 0 until values.capacity()) {
                        val value = values.get(i)
                        if (!value.isFinite()) throw IOException("Nonfinite HDR render")
                        if (value > ceiling) values.put(i, ceiling)
                    }
                    out.write(row)
                    onRow(y + 1)
                }
            }
        }
        checkActive()
    }

    /** Average log gain over each map pixel. Shadows and unchanged luminance have unit gain. */
    fun encodeGainMap(sdr: File, hdr: File, width: Int, height: Int, colorSpace: OutputColorSpace,
                      jpeg: File, checkActive: () -> Unit, highlightWhite: Float? = null, onRow: (Int) -> Unit): Float {
        require(highlightWhite == null || highlightWhite in 0f..1f)
        val byteCount = LinearRgb.byteCount(width, height)
        require(sdr.length() == byteCount && hdr.length() == byteCount)
        var sample = 4
        fun reduced(size: Int) = (size + sample - 1) / sample
        while (maxOf(reduced(width), reduced(height)) > MAX_GAIN_SIDE ||
            reduced(width).toLong() * reduced(height) > MAX_GAIN_PIXELS) sample *= 2
        val mapWidth = reduced(width)
        val mapHeight = reduced(height)
        val columns = IntArray(width) { it * mapWidth / width }
        val columnCounts = IntArray(mapWidth)
        val rowCounts = IntArray(mapHeight)
        val stops = FloatArray(mapWidth * mapHeight)
        columns.forEach { columnCounts[it]++ }
        val (rY, gY, bY) = when (colorSpace) {
            OutputColorSpace.SRGB -> Triple(.2126f, .7152f, .0722f)
            OutputColorSpace.DISPLAY_P3 -> Triple(.228975f, .691739f, .079287f)
            OutputColorSpace.ADOBE_RGB -> Triple(.297345f, .627364f, .075291f)
        }
        val baseRow = ByteArray(width * 12)
        val base = ByteBuffer.wrap(baseRow).order(ByteOrder.LITTLE_ENDIAN)
        val hdrRow = if (sdr == hdr) null else ByteArray(width * 12)
        val extended = hdrRow?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
        DataInputStream(sdr.inputStream().buffered()).use { sdrInput ->
            hdrRow?.let { DataInputStream(hdr.inputStream().buffered()) }.use { hdrInput ->
                repeat(height) { y ->
                    checkActive()
                    sdrInput.readFully(baseRow)
                    hdrRow?.let { checkNotNull(hdrInput).readFully(it) }
                    base.rewind()
                    extended?.rewind()
                    val mapY = y * mapHeight / height
                    rowCounts[mapY]++
                    val rowOffset = mapY * mapWidth
                    for (x in 0 until width) {
                        val r = base.getFloat()
                        val g = base.getFloat()
                        val b = base.getFloat()
                        val hr = extended?.getFloat() ?: r
                        val hg = extended?.getFloat() ?: g
                        val hb = extended?.getFloat() ?: b
                        val sdrY = rY * r.coerceIn(0f, 1f) + gY * g.coerceIn(0f, 1f) + bY * b.coerceIn(0f, 1f)
                        val hdrY = rY * hr.coerceAtLeast(0f) + gY * hg.coerceAtLeast(0f) + bY * hb.coerceAtLeast(0f)
                        if (!sdrY.isFinite() || !hdrY.isFinite()) throw IOException("Nonfinite HDR luminance")
                        // An unrolled tone curve also changes the shoulder below white.
                        // Add only its above-white signal to the matching SDR rendition.
                        val targetY = if (highlightWhite == null) hdrY else sdrY + (hdrY - highlightWhite).coerceAtLeast(0f)
                        if (targetY > sdrY) {
                            stops[rowOffset + columns[x]] += log2((targetY / sdrY.coerceAtLeast(.0001f)).coerceIn(1f, 4f))
                        }
                    }
                    onRow(y + 1)
                }
            }
        }
        var peak = .05f // A neutral gain map still needs a nonzero metadata range.
        for (y in 0 until mapHeight) for (x in 0 until mapWidth) {
            val at = y * mapWidth + x
            stops[at] = (stops[at] / (rowCounts[y] * columnCounts[x])).coerceAtMost(MAX_GAIN_STOPS)
            peak = maxOf(peak, stops[at])
        }
        val bitmap = Bitmap.createBitmap(mapWidth, mapHeight, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(mapWidth)
            for (y in 0 until mapHeight) {
                checkActive()
                for (x in 0 until mapWidth) {
                    val level = (255 * stops[y * mapWidth + x] / peak).roundToInt()
                    pixels[x] = 0xff000000.toInt() or (level * 0x010101)
                }
                bitmap.setPixels(pixels, 0, mapWidth, 0, y, mapWidth, 1)
            }
            jpeg.outputStream().buffered().use {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 98, it)) throw IOException("Gain map JPEG encoding failed")
            }
        } finally {
            bitmap.recycle()
        }
        checkActive()
        return peak
    }

    /** Add metadata and an auxiliary JPEG without re-encoding either JPEG's image data. */
    fun write(base: File, gainMap: File, peak: Float, out: OutputStream,
              checkActive: () -> Unit, onBytes: (Long, Long) -> Unit) {
        require(peak.isFinite() && peak > 0f && peak <= MAX_GAIN_STOPS)
        val basePrefix = jpegMetadataEnd(base)
        val gainPrefix = jpegMetadataEnd(gainMap)
        val gainStops = peak.toString()
        val gainXmp = xmp("""
            <rdf:Description xmlns:hdrgm="$GAIN_NAMESPACE" hdrgm:Version="1.0"
                hdrgm:BaseRenditionIsHDR="False" hdrgm:GainMapMin="0" hdrgm:GainMapMax="$gainStops"
                hdrgm:Gamma="1" hdrgm:OffsetSDR="0" hdrgm:OffsetHDR="0"
                hdrgm:HDRCapacityMin="0" hdrgm:HDRCapacityMax="$gainStops"/>
        """.trimIndent())
        val gainIso = segment(0xe2, isoGainMetadata(peak))
        val gainBytes = gainMap.length() + gainXmp.size + gainIso.size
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
        fun copy(file: File, prefix: Long, metadata: List<ByteArray>) {
            file.inputStream().buffered().use { input ->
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
                bytes(prefix)
                for (part in metadata) {
                    checkActive()
                    out.write(part)
                    written += part.size
                }
                bytes(file.length() - prefix)
            }
        }
        copy(base, basePrefix, listOf(primaryXmp, primaryIso, index))
        copy(gainMap, gainPrefix, listOf(gainXmp, gainIso))
        check(written == total)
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

    private fun isoGainMetadata(peak: Float) = binary {
        writeBytes(ISO_NAMESPACE)
        writeInt(0) // Minimum and writer versions, each uint16.
        writeByte(0x40) // Single channel, in the primary image's color space.
        val denominator = 1_000_000
        fun fraction(n: Int, d: Int = 1) { writeInt(n); writeInt(d) }
        val peakNumerator = (peak * denominator).roundToInt()
        fraction(0) // Base headroom.
        fraction(peakNumerator, denominator) // Alternate headroom.
        fraction(0) // Minimum log2 gain.
        fraction(peakNumerator, denominator)
        fraction(1) // Gamma.
        fraction(0) // Base offset.
        fraction(0) // Alternate offset.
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
