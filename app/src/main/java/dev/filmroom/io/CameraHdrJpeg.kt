package dev.filmroom.io

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import dev.filmroom.border.FinalImageSampling
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/** Reads an indexed JPEG gain map without decoding the primary image or motion video. */
internal object CameraHdrJpeg {
    private const val MAX_MAP_BYTES = 8 * 1024 * 1024
    private const val MAX_HEADER_BYTES = 2 * 1024 * 1024
    private const val MAX_MAP_PIXELS = 4_194_304
    private const val MAX_MAP_SIDE = 3072
    private const val GAIN_NS = "http://ns.adobe.com/hdr-gain-map/1.0/"
    private const val XMP = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val ISO = "urn:iso:std:iso:ts:21496:-1\u0000"

    internal data class Curve(val min: Float, val max: Float, val gamma: Float, val offset: Float)

    private data class Metadata(val curves: List<Curve>, val lowHeadroom: Float, val highHeadroom: Float) {
        init {
            require(curves.size == 3 && curves.all {
                it.min in -8f..8f && it.max in it.min..8f && it.gamma in .01f..20f &&
                    it.offset in 0f..1f && it.offset == curves.first().offset
            })
            require(lowHeadroom in 0f..8f && highHeadroom in (lowHeadroom + .001f)..8f)
        }
    }

    internal class Gain(
        private val mapping: ExifMapping,
        private val pixels: IntArray,
        curves: List<Curve>,
        internal val range: UltraHdrJpeg.GainRange,
        private val sample: Int,
    ) {
        private val codes = curves.map { curve ->
            FloatArray(256) { code ->
                val t = (code / 255f).pow(1f / curve.gamma)
                (255f * (curve.min + (curve.max - curve.min) * t).coerceAtLeast(0f) / range.maxGainStops)
            }
        }

        /** Use the camera's usual integer JPEG sampling ratio, bounded for large outputs. */
        fun dimensions(width: Int, height: Int): Pair<Int, Int> {
            var step = sample
            fun reduced(size: Int) = (size + step - 1) / step
            while (maxOf(reduced(width), reduced(height)) > MAX_MAP_SIDE ||
                reduced(width).toLong() * reduced(height) > MAX_MAP_PIXELS) step *= 2
            return reduced(width) to reduced(height)
        }

        /** The codec expects linear RGB and emits sRGB codes. Feed it inverse-transferred map codes. */
        fun writeSpool(destination: File, width: Int, height: Int, presentation: FinalImageSampling?,
                       photoMask: BooleanArray?, checkActive: () -> Unit, onRow: (Int) -> Unit) {
            val (mapWidth, mapHeight) = dimensions(width, height)
            require(photoMask == null || photoMask.size == mapWidth * mapHeight)
            val row = ByteArray(mapWidth * 12)
            val out = ByteBuffer.wrap(row).order(ByteOrder.LITTLE_ENDIAN)
            val point = DoubleArray(2)
            destination.outputStream().buffered().use { stream ->
                for (y in 0 until mapHeight) {
                    checkActive()
                    out.clear()
                    val dstY = (y + .5) * height / mapHeight
                    for (x in 0 until mapWidth) {
                        if (photoMask?.get(y * mapWidth + x) == false) {
                            repeat(3) { out.putFloat(0f) }
                            continue
                        }
                        val dstX = (x + .5) * width / mapWidth
                        if (presentation == null) {
                            point[0] = dstX / width
                            point[1] = dstY / height
                        } else {
                            presentation.normalizedSourcePoint(dstX, dstY, point)
                        }
                        writePixel(point[0], point[1], out)
                    }
                    stream.write(row)
                    onRow(y + 1)
                }
            }
            checkActive()
        }

        private fun writePixel(u: Double, v: Double, out: ByteBuffer) {
            val sx = (u * mapping.width - .5).coerceIn(0.0, mapping.width - 1.0)
            val sy = (v * mapping.height - .5).coerceIn(0.0, mapping.height - 1.0)
            val x = sx.toInt()
            val y = sy.toInt()
            val nextX = minOf(x + 1, mapping.width - 1)
            val nextY = minOf(y + 1, mapping.height - 1)
            val a = pixel(x, y)
            val b = pixel(nextX, y)
            val c = pixel(x, nextY)
            val d = pixel(nextX, nextY)
            val fx = (sx - x).toFloat()
            val fy = (sy - y).toFloat()
            for (channel in 0..2) {
                val shift = 16 - 8 * channel
                val top = ((a ushr shift) and 255) * (1f - fx) + ((b ushr shift) and 255) * fx
                val bottom = ((c ushr shift) and 255) * (1f - fx) + ((d ushr shift) and 255) * fx
                val value = (top * (1f - fy) + bottom * fy).coerceIn(0f, 255f)
                val code = value.toInt()
                val table = codes[channel]
                val encoded = table[code] + (value - code) * (table[minOf(code + 1, 255)] - table[code])
                out.putFloat(LinearRgb.srgb8ToLinear[encoded.roundToInt().coerceIn(0, 255)])
            }
        }

        private fun pixel(x: Int, y: Int) =
            pixels[mapping.rawY(x, y) * mapping.rawWidth + mapping.rawX(x, y)]
    }

    private data class Item(val start: Long, val bytes: Int)
    private data class Header(var width: Int = 0, var height: Int = 0, var items: List<Item> = emptyList(),
                              var iso: ByteArray? = null, var xmp: String? = null)

    fun read(file: File, sourceWidth: Int, sourceHeight: Int, checkActive: () -> Unit): Gain? {
        return try {
            RandomAccessFile(file, "r").use { input ->
                val base = header(input, 0, input.length(), checkActive) ?: return null
                if (base.items.isEmpty() || base.width < 1 || base.height < 1) return null
                val orientation = ExifInterface(file.absolutePath)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, 1).takeIf { it in 1..8 } ?: 1
                val baseMapping = ExifMapping(base.width, base.height, orientation)
                if (baseMapping.width != sourceWidth || baseMapping.height != sourceHeight) return null
                for (item in base.items) {
                    val auxiliary = header(input, item.start, item.start + item.bytes, checkActive) ?: continue
                    val metadata = auxiliary.iso?.let(::isoMetadata) ?: auxiliary.xmp?.let(::xmpMetadata) ?: continue
                    return decode(input, item, base, auxiliary, metadata, orientation, checkActive)
                }
                null
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.BufferUnderflowException) {
            null
        } catch (_: XmlPullParserException) {
            null
        }
    }

    private fun decode(input: RandomAccessFile, item: Item, base: Header, image: Header, metadata: Metadata,
                       orientation: Int, checkActive: () -> Unit): Gain? {
        if (image.width !in 1..base.width || image.height !in 1..base.height) return null
        val scale = maxOf(base.width.toDouble() / image.width, base.height.toDouble() / image.height)
        val aspect = image.width.toDouble() * base.height / (base.width.toDouble() * image.height)
        if (aspect !in .97..1.03) return null
        var decodeSample = 1
        while ((image.width.toLong() + decodeSample - 1) / decodeSample *
            ((image.height.toLong() + decodeSample - 1) / decodeSample) > MAX_MAP_PIXELS ||
            (maxOf(image.width, image.height) + decodeSample - 1) / decodeSample > MAX_MAP_SIDE) decodeSample *= 2
        val data = ByteArray(item.bytes)
        input.seek(item.start)
        input.readFully(data)
        if (data[data.lastIndex - 1] != 0xff.toByte() || data.last() != 0xd9.toByte()) return null
        checkActive()
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = decodeSample
            inScaled = false
        }) ?: return null
        try {
            checkActive()
            val width = bitmap.width
            val height = bitmap.height
            if (width.toLong() * height > MAX_MAP_PIXELS || maxOf(width, height) > MAX_MAP_SIDE) return null
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            var outputSample = decodeSample
            while (outputSample * 1.41421356237 < scale * decodeSample) outputSample *= 2
            val range = UltraHdrJpeg.GainRange(
                maxOf(.05f, metadata.curves.maxOf { it.max }), metadata.highHeadroom, metadata.lowHeadroom,
                metadata.curves.first().offset, rgb = true,
            )
            return Gain(ExifMapping(width, height, orientation), pixels, metadata.curves, range, outputSample)
        } finally {
            bitmap.recycle()
        }
    }

    private fun header(input: RandomAccessFile, start: Long, end: Long, checkActive: () -> Unit): Header? {
        if (start < 0 || start + 2 > end || end > input.length()) return null
        input.seek(start)
        if (input.readUnsignedShort() != 0xffd8) return null
        val result = Header()
        while (input.filePointer + 4 <= end && input.filePointer - start < MAX_HEADER_BYTES) {
            checkActive()
            if (input.readUnsignedByte() != 0xff) return null
            var marker = input.readUnsignedByte()
            while (marker == 0xff && input.filePointer < end && input.filePointer - start < MAX_HEADER_BYTES) {
                marker = input.readUnsignedByte()
            }
            if (marker == 0xda || marker == 0xd9) return result
            val bytes = input.readUnsignedShort() - 2
            val offset = input.filePointer
            if (bytes < 0 || offset + bytes > end) return null
            when (marker) {
                0xc0, 0xc1, 0xc2 -> if (bytes >= 6) {
                    input.readUnsignedByte()
                    result.height = input.readUnsignedShort()
                    result.width = input.readUnsignedShort()
                }
                0xe1, 0xe2 -> {
                    val payload = ByteArray(bytes).also { input.readFully(it) }
                    when {
                        marker == 0xe2 && start == 0L && payload.startsWith("MPF\u0000") ->
                            result.items = readMpf(payload, offset + 4, input.length())
                        marker == 0xe2 && payload.startsWith(ISO) && bytes > ISO.length + 4 ->
                            result.iso = payload.copyOfRange(ISO.length, bytes)
                        marker == 0xe1 && payload.startsWith(XMP) ->
                            result.xmp = String(payload, XMP.length, bytes - XMP.length, Charsets.UTF_8)
                    }
                }
            }
            input.seek(offset + bytes)
        }
        return null
    }

    private fun ByteArray.startsWith(prefix: String) =
        size >= prefix.length && prefix.indices.all { this[it] == prefix[it].code.toByte() }

    private fun readMpf(payload: ByteArray, tiffOffset: Long, fileSize: Long): List<Item> {
        val tiff = ByteBuffer.wrap(payload, 4, payload.size - 4).slice()
        if (tiff.capacity() < 10) return emptyList()
        when (tiff.short.toInt()) {
            0x4949 -> tiff.order(ByteOrder.LITTLE_ENDIAN)
            0x4d4d -> tiff.order(ByteOrder.BIG_ENDIAN)
            else -> return emptyList()
        }
        if (tiff.short.toInt() != 42) return emptyList()
        val ifd = tiff.int
        if (ifd !in 8..tiff.capacity() - 2) return emptyList()
        tiff.position(ifd)
        val count = tiff.short.toInt() and 0xffff
        if (count * 12 > tiff.remaining()) return emptyList()
        repeat(count) {
            val tag = tiff.short.toInt() and 0xffff
            val type = tiff.short.toInt() and 0xffff
            val bytes = tiff.int
            val records = tiff.int
            if (tag == 0xb002 && type == 7 && bytes in 32..512 && bytes % 16 == 0 &&
                records in 8..tiff.capacity() - bytes) {
                return (1 until bytes / 16).mapNotNull { i ->
                    val entry = records + i * 16
                    val length = tiff.getInt(entry + 4)
                    val offset = tiffOffset + (tiff.getInt(entry + 8).toLong() and 0xffffffffL)
                    if (length in 8..MAX_MAP_BYTES && offset > tiffOffset && offset + length <= fileSize) Item(offset, length)
                    else null
                }
            }
        }
        return emptyList()
    }

    private fun isoMetadata(payload: ByteArray): Metadata? {
        val data = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        if (data.short.toInt() != 0) return null
        data.short // Writer version.
        val flags = data.get().toInt() and 0xff
        if (flags and 0x40 == 0 || flags and 4 != 0) return null
        fun unsigned() = data.int.toLong() and 0xffffffffL
        val common = if (flags and 8 != 0) unsigned() else null
        fun fraction(signed: Boolean = false): Float {
            val numerator = if (signed) data.int.toLong() else unsigned()
            val denominator = common ?: unsigned()
            require(denominator > 0)
            return (numerator.toDouble() / denominator).toFloat()
        }
        val low = fraction()
        val high = fraction()
        val curves = List(if (flags and 0x80 == 0) 1 else 3) {
            val min = fraction(true)
            val max = fraction(true)
            val gamma = fraction()
            val first = fraction(true)
            val second = fraction(true)
            if (first != second) return null
            Curve(min, max, gamma, first)
        }
        return Metadata(if (curves.size == 1) List(3) { curves.first() } else curves, low, high)
    }

    private fun xmpMetadata(packet: String): Metadata? {
        if (packet.contains("<!DOCTYPE", ignoreCase = true)) return null
        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        parser.setInput(StringReader(packet.trimEnd('\u0000', ' ', '\n', '\r')))
        val fields = mutableMapOf<String, List<String>>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            for (i in 0 until parser.attributeCount) {
                if (parser.getAttributeNamespace(i) == GAIN_NS)
                    fields[parser.getAttributeName(i)] = listOf(parser.getAttributeValue(i))
            }
            if (parser.namespace == GAIN_NS) {
                val name = parser.name
                val depth = parser.depth
                val values = mutableListOf<String>()
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) break
                    if (parser.eventType == XmlPullParser.TEXT && !parser.isWhitespace) values += parser.text.trim()
                }
                fields[name] = values
            }
        }
        if (fields["Version"]?.singleOrNull() != "1.0" ||
            fields["BaseRenditionIsHDR"]?.singleOrNull()?.equals("False", ignoreCase = true) == false) return null
        fun channel(name: String, index: Int, fallback: Float): Float {
            val values = fields[name] ?: return fallback
            require(values.size == 1 || values.size == 3)
            return values[if (values.size == 1) 0 else index].toFloat()
        }
        val curves = List(3) { i ->
            val offset = channel("OffsetSDR", i, .015625f)
            if (offset != channel("OffsetHDR", i, .015625f)) return null
            Curve(channel("GainMapMin", i, 0f), channel("GainMapMax", i, Float.NaN),
                channel("Gamma", i, 1f), offset)
        }
        return Metadata(curves, channel("HDRCapacityMin", 0, 0f), channel("HDRCapacityMax", 0, Float.NaN))
    }
}
