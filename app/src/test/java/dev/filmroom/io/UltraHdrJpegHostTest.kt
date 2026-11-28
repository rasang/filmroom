package dev.filmroom.io

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UltraHdrJpegHostTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun jpegRPreservesTheBaseAndIndexesTheAuxiliaryJpegAndItsGain() {
        val width = 64
        val height = 32
        val sdr = linear(width, height) { x -> if (x < 32) .18f else 1f }
        val hdr = linear(width, height) { x -> if (x < 32) .18f else (1 + (x - 32) * .08f) }
        val base = files.newFile()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val pixels = IntArray(width * height) { index ->
                val level = OutputColorSpace.SRGB.encode8(if (index % width < 32) .18f else 1f)
                0xff000000.toInt() or (level * 0x010101)
            }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            base.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 93, it)) }
        } finally {
            bitmap.recycle()
        }
        val metadata = PhotoMetadata.fromAttributes(mapOf("Make" to "Test Camera"))
        PhotoMetadataContainer.inject(base, ExportFormat.JPEG, metadata.exifBytes(width, height, "sRGB", 1000))

        val gain = files.newFile()
        val stops = UltraHdrJpeg.encodeGainMap(sdr, hdr, width, height, OutputColorSpace.SRGB, gain, {}) {}
        assertTrue(stops in 1.5f..2f)
        val output = files.newFile()
        output.outputStream().use { UltraHdrJpeg.write(base, gain, stops, it, {}, { _, _ -> }) }
        val sdrDecoded = checkNotNull(BitmapFactory.decodeFile(base.path))
        assertEquals("Test Camera", ExifInterface(output.path).getAttribute("Make"))

        val decoded = checkNotNull(BitmapFactory.decodeFile(output.path))
        try {
            assertEquals(width, decoded.width)
            assertEquals(height, decoded.height)
            val expected = IntArray(width * height)
            val pixels = IntArray(width * height)
            sdrDecoded.getPixels(expected, 0, width, 0, 0, width, height)
            decoded.getPixels(pixels, 0, width, 0, 0, width, height)
            assertArrayEquals(expected, pixels)
            val bytes = output.readBytes()
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val tiff = bytes.location("MPF\u0000", 0) + 4
            val baseSize = data.getInt(tiff + 54)
            val gainSize = data.getInt(tiff + 70)
            assertEquals(baseSize, tiff + data.getInt(tiff + 74))
            assertEquals(bytes.size, baseSize + gainSize)
            val iso = "urn:iso:std:iso:ts:21496:-1\u0000"
            val descriptor = bytes.location(iso, baseSize) + iso.length
            assertEquals(.0f, data.getInt(descriptor + 5).toFloat(), .0f)
            assertEquals(stops, data.getInt(descriptor + 13).toFloat() / data.getInt(descriptor + 17), .000001f)
            // The Robolectric native bitmap shadow does not extract platform Gainmap objects.
            val samples = checkNotNull(BitmapFactory.decodeByteArray(bytes, baseSize, gainSize))
            try {
                assertEquals(16, samples.width)
                assertEquals(8, samples.height)
                val shadow = samples.getPixel(0, 4) and 255
                val bright = samples.getPixel(15, 4) and 255
                assertTrue("Shadows must have unit gain, got $shadow", shadow <= 2)
                assertTrue("Upper highlight must keep the measured gain, got $bright", bright >= 250)
            } finally {
                samples.recycle()
            }
        } finally {
            sdrDecoded.recycle()
            decoded.recycle()
        }
    }

    private fun ByteArray.location(text: String, start: Int): Int {
        val prefix = text.toByteArray(Charsets.US_ASCII)
        return (start..size - prefix.size).first { offset ->
            prefix.indices.all { this[offset + it] == prefix[it] }
        }
    }

    @Test fun sdrSourceUsesThePreBrightnessClipAndOrdinaryInputHasNeutralGain() {
        val render = linear(3, 2) { x -> listOf(.10f, .5f, 1.3f)[x] }
        val base = files.newFile()
        UltraHdrJpeg.writeSdrSource(render, base, 3, 2, -1.0, {}, {})
        val row = ByteBuffer.wrap(base.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        repeat(2) {
            for (expected in listOf(.10f, .5f, .5f)) repeat(3) { assertEquals(expected, row.float, 0f) }
        }
        val gain = files.newFile()
        UltraHdrJpeg.encodeGainMap(base, base, 3, 2, OutputColorSpace.DISPLAY_P3, gain, {}) {}
        val map = checkNotNull(BitmapFactory.decodeFile(gain.path))
        try {
            assertEquals(1, map.width)
            assertEquals(1, map.height)
            assertEquals(0, map.getPixel(0, 0) and 0x00ffffff)
        } finally {
            map.recycle()
        }
    }

    @Test fun restoringAboveWhiteLeavesTheSdrShoulderAlone() {
        val sdr = linear(32, 16) { .7f }
        val hdr = linear(32, 16) { if (it < 16) .9f else 1.7f }
        val gain = files.newFile()
        val stops = UltraHdrJpeg.encodeGainMap(sdr, hdr, 32, 16, OutputColorSpace.SRGB, gain, {}, highlightWhite = 1f) {}
        assertEquals(1f, stops, .001f)
        val map = checkNotNull(BitmapFactory.decodeFile(gain.path))
        try {
            assertEquals(0, map.getPixel(0, 0) and 255)
            assertTrue((map.getPixel(7, 0) and 255) >= 253)
        } finally {
            map.recycle()
        }
    }

    private fun linear(width: Int, height: Int, brightness: (Int) -> Float): File {
        val pixels = ByteBuffer.allocate(width * height * 12).order(ByteOrder.LITTLE_ENDIAN)
        repeat(height) { for (x in 0 until width) repeat(3) { pixels.putFloat(brightness(x)) } }
        return files.newFile().apply { writeBytes(pixels.array()) }
    }
}
