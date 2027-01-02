package dev.filmroom.io

import dev.filmroom.border.BorderCatalog
import dev.filmroom.border.BorderSnapshot
import dev.filmroom.border.BorderSampling
import dev.filmroom.border.FinalImageRows
import dev.filmroom.border.FinalImageSampling
import dev.filmroom.border.MediumFormat
import dev.filmroom.codec.NativeCodecBridge
import dev.filmroom.codec.PngStream
import dev.filmroom.model.CompositionTransform
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** Linux JNI differential tests. No Android bitmap or device-dependent goldens. */
class NativeOutputBandsTest {
    @get:Rule val files = TemporaryFolder()

    @Before fun host() {
        assumeTrue(System.getenv("FILMROOM_HOST_JNI_DIR") != null)
        assertTrue(NativeCodecBridge.available)
    }

    private fun descriptor(file: File) = File("/proc/self/fd").listFiles()!!.first {
        runCatching { it.canonicalFile == file.canonicalFile }.getOrDefault(false)
    }.name.toInt()

    private fun source(w: Int, h: Int, scale: Float = 1f) =
        ByteBuffer.allocate(w * h * 12).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(w * h * 3) { putFloat(((it * 127 % 1031) - 93) / 677f * scale) }
        }.array()

    @Test fun gainCellsMatchEveryBitAcrossOddBandSplitsMasksAndClip() {
        val (w, h) = 1031 to 103
        val (mw, mh) = 257 to 19
        val base = files.newFile().apply { writeBytes(source(w, h)) }
        val hdr = files.newFile().apply { writeBytes(source(w, h, 1.8f)) }
        val mask = BooleanArray(mw * mh) { it % 17 != 2 }
        for (extended in listOf(base, hdr)) for (restore in listOf(false, true)) {
            val expected = Array(4) { FloatArray(mw * mh) }
            val actual = Array(4) { FloatArray(mw * mh) }
            val weights = floatArrayOf(.228975f, .691739f, .079287f)
            val clip = if (extended == base && !restore) .71f else 1f
            val protect = if (clip == 1f) mask else null
            UltraHdrJpeg.accumulateScalar(base, extended, w, h, mw, mh, weights, clip, .71f, restore,
                protect, expected[0], expected[1], expected[2], expected[3], {}, {})
            var rows = 0
            assertTrue(UltraHdrJpeg.accumulateNative(base, extended, w, h, mw, mh, weights, clip, .71f, restore,
                protect, actual[0], actual[1], actual[2], actual[3], {}) { assertEquals(++rows, it) })
            assertEquals(h, rows)
            repeat(4) { c -> assertTrue("plane $c", expected[c].contentEquals(actual[c])) }
            val mapped = Array(4) { FloatArray(mw * mh) }
            base.inputStream().use {
                extended.inputStream().use {
                    val a = descriptor(base)
                    val b = if (extended == base) -1 else descriptor(extended)
                    for (y in 0 until h step 27) {
                        assertTrue(NativeCodecBridge.nativeGainRows(null, null, a, b, w, h, mw, mh,
                            y, minOf(h - y, 27), weights, clip, .71f, restore, protect,
                            mapped[0], mapped[1], mapped[2], mapped[3]))
                    }
                }
            }
            repeat(4) { c -> assertTrue("mapped plane $c", expected[c].contentEquals(mapped[c])) }
        }
    }

    @Test fun compressedPngStreamMatchesPlatformDeflaterAndPropagatesCallbackFailure() {
        val (w, h) = 1043 to 79
        val data = source(w, h)
        for (space in OutputColorSpace.entries) {
            val raw = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val expected = ByteArrayOutputStream()
            val deflater = Deflater(Deflater.BEST_SPEED)
            try {
                DeflaterOutputStream(expected, deflater).use { stream ->
                    val row = ByteArray(w * 3 + 1)
                    repeat(h) {
                        for (i in 1 until row.size) row[i] = space.transfer.encode(raw.float).toByte()
                        stream.write(row)
                    }
                }
            } finally { deflater.end() }
            val actual = ByteArrayOutputStream()
            var count = 0
            val reader = data.inputStream()
            val sink = object : PngStream {
                override fun readRows(buffer: ByteArray, length: Int) {
                    assertEquals(length, reader.read(buffer, 0, length))
                }
                override fun compressedRows(buffer: ByteArray, length: Int, completed: Int) {
                    actual.write(buffer, 0, length)
                    count = completed
                }
            }
            assertTrue(space.transfer.nativeStream(w, h, sink))
            assertEquals(h, count)
            assertArrayEquals(expected.toByteArray(), actual.toByteArray())
            actual.reset()
            val input = files.newFile().apply { writeBytes(data) }
            input.inputStream().use { rawFile ->
                assertTrue(space.transfer.nativeStream(w, h, sink, descriptor(input)))
                assertEquals(0L, rawFile.channel.position())
            }
            assertArrayEquals(expected.toByteArray(), actual.toByteArray())
            val failure = IOException("cancel")
            assertSame(failure, assertThrows(IOException::class.java) {
                space.transfer.nativeStream(w, h, object : PngStream by sink {
                    override fun readRows(buffer: ByteArray, length: Int) { throw failure }
                })
            })
        }
    }

    @Test fun alignedPixelsKeepDirectCopiesAndBothSamplingAxesAreDetected() {
        fun grid(dx: Double, dy: Double) = FinalImageSampling(
            128, 96, 64, CompositionTransform.Rect(.25 + dx, .25 + dy, .5, .5),
            0.0, 0.0, 64, 48, allRows = true,
        )
        assertFalse(FinalImageRows.needsInterpolation(grid(0.0, 0.0), 48))
        assertTrue(FinalImageRows.needsInterpolation(grid(.001, 0.0), 48))
        assertTrue(FinalImageRows.needsInterpolation(grid(0.0, .001), 48))
    }

    @Test fun reviewed135FeatherCanReadPastApertureEvenAcrossNativeBatches() {
        val (w, h) = 1441 to 960
        val frame = BorderSnapshot.fixed135("cinestill_800t",
            "reviewed135-v1-A-cinestill_800t-white-e40bcf1b510e", w, h, featherTotalAt3072 = 0.0)
        val map = BorderSampling(frame)
        assertTrue(FinalImageRows.needsInterpolation(map, frame.outputHeight))
        assertFalse(map.rowHasPhoto(1180))
        val raw = source(w, h)
        val src = files.newFile().apply { writeBytes(raw) }
        val floats = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val compose = { y: Int, a: FloatArray, b: FloatArray, fy: Double, out: FloatArray ->
            // The historical raster retains 240/255 photo coverage at (751,1180).
            if (y in 1179..1185) for (c in 0..2) {
                out[c] = (map.sample(a, b, fy, 751, c) * (240.0 / 255)).toFloat()
            }
        }
        val expected = mutableMapOf<Int, FloatArray>()
        FinalImageRows.walk(w, frame.outputWidth, frame.outputHeight, map, {}, read = { y, row ->
            floats.position(y * w * 3)
            floats.get(row)
        }, compose = compose, write = { y, row ->
            if (y in 1179..1185) expected[y] = row.copyOf(3)
        })
        assertTrue(expected.getValue(1180).any { it != 0f })
        src.inputStream().use {
            assertTrue(FinalImageRows.walkNative(descriptor(src), frame.outputHeight, map, {}, compose, { y, row ->
                if (y in 1179..1185) assertTrue("row $y", expected.remove(y)!!.contentEquals(row.copyOf(3)))
            }, null))
        }
        assertTrue(expected.isEmpty())
    }

    @Test fun mappedCropAndBothFrameFormatsKeepDoublePrecisionAtBlendedEdges() {
        val (w, h) = 181 to 137
        val raw = source(w, h)
        val source = files.newFile().apply { writeBytes(raw) }
        val floats = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val crop = FinalImageSampling(w, h, 107, CompositionTransform.Rect(.02, .09, .97, .99),
            0.0, 0.0, 107, 81, allRows = true)
        val layouts = listOf(null, MediumFormat.MF66, MediumFormat.MF645).map { format ->
            val frame = BorderCatalog.snapshot("cinestill_800t", w, h, w, h, CompositionTransform(),
                true, "direct", format, format == MediumFormat.MF645)
            BorderSampling(frame) to frame.outputHeight
        }
        source.inputStream().use { input ->
            // The open descriptor, never a path, is handed to the native sampler.
            val fd = descriptor(source)
            for ((map, rows) in layouts + (crop to 81)) {
                val width = map.x0.size
                val reference = ArrayList<FloatArray>()
                val compose = { y: Int, a: FloatArray, b: FloatArray, fy: Double, out: FloatArray ->
                    if (map === crop) map.copyCropRow(a, b, fy, out)
                    else for (i in out.indices) {
                        val v = map.sample(a, b, fy, i / 3, i % 3)
                        out[i] = (.125 * .3 + .7 * v).toFloat()
                    }
                }
                FinalImageRows.walk(w, width, rows, map, {}, read = { y, row ->
                    floats.position(y * w * 3)
                    floats.get(row)
                }, compose = compose, write = { _, row -> reference.add(row.copyOf()) })
                var done = 0
                assertTrue(FinalImageRows.walkNative(fd, rows, map, {}, compose, { y, row ->
                    assertTrue("row $y", reference[y].contentEquals(row))
                    done++
                }, null))
                assertEquals(rows, done)
            }
            assertEquals(0L, input.channel.position())
        }
    }
}
