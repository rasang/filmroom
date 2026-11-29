package dev.filmroom.io

import android.app.Application
import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import dev.filmroom.border.BorderSampling
import dev.filmroom.border.BorderSnapshot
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
class CameraHdrJpegHostTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun rgbCameraGainSurvivesAnAppendedVideoAndKeepsTheFinalBorderNeutral() {
        val source = camera(160, 96, xmpOnly = true)
        val gain = checkNotNull(CameraHdrJpeg.read(source, 160, 96) {})
        assertEquals(2.3f, gain.range.maxGainStops, .00001f)
        assertEquals(2.6f, gain.range.displayHeadroomStops, .00001f)
        assertTrue(gain.range.rgb)
        assertEquals(80 to 48, gain.dimensions(160, 96))
        val border = BorderSnapshot.create("test", "test", 160, 96, .2, .03, 0.0)
        val dimensions = gain.dimensions(border.outputWidth, border.outputHeight)
        val mask = UltraHdrJpeg.photoMask(border.outputWidth, border.outputHeight, { x, y ->
            x >= border.apertureLeft && x < border.apertureLeft + border.photoWidth &&
                y >= border.apertureTop && y < border.apertureTop + border.photoHeight
        }, null, dimensions) {}
        val spool = files.newFile()
        gain.writeSpool(spool, border.outputWidth, border.outputHeight, BorderSampling(border), mask, {}, {})
        val sample = pixels(spool, dimensions.first)
        val x = ((border.apertureLeft + 44) * dimensions.first / border.outputWidth).toInt()
        val y = ((border.apertureTop + 20) * dimensions.second / border.outputHeight).toInt()
        assertArrayEquals(intArrayOf(227, 116, 48), sample(x, y), 4)
        assertArrayEquals(intArrayOf(0, 0, 0), sample(x, 0))
        assertArrayEquals(intArrayOf(0, 0, 0), sample(dimensions.first - 1, y))
    }

    @Test fun rawGainMapFollowsExifRotationAndIsoRgbMetadata() {
        val source = camera(160, 96, orientation = ExifInterface.ORIENTATION_ROTATE_90)
        val gain = checkNotNull(CameraHdrJpeg.read(source, 96, 160) {})
        assertNull(CameraHdrJpeg.read(source, 160, 96) {})
        val spool = files.newFile()
        gain.writeSpool(spool, 96, 160, null, null, {}, {})
        val sample = pixels(spool, 48)
        assertArrayEquals(intArrayOf(227, 116, 48), sample(37, 22), 4)
        assertArrayEquals(intArrayOf(0, 0, 0), sample(22, 37), 3)
    }

    private fun camera(width: Int, height: Int, orientation: Int = 1, xmpOnly: Boolean = false): File {
        val base = jpeg(width, height) { _, _ -> 0xff555555.toInt() }
        if (orientation != 1) ExifInterface(base.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
        val map = jpeg(width / 2, height / 2) { x, y ->
            if (x in 15..28 && y in 4..16) 0xffe37430.toInt() else 0xff000000.toInt()
        }
        val out = files.newFile()
        out.outputStream().use {
            UltraHdrJpeg.write(base, map, UltraHdrJpeg.GainRange(2.3f, 2.6f, rgb = true), it, {}, { _, _ -> })
            it.write(byteArrayOf(0, 0, 0, 24, 0x66, 0x74, 0x79, 0x70))
        }
        if (xmpOnly) {
            val bytes = out.readBytes()
            val iso = "urn:iso:std:iso:ts:21496:-1\u0000".toByteArray(Charsets.US_ASCII)
            for (at in 4..bytes.size - iso.size) {
                if (bytes[at - 4].toInt() and 255 == 0xff && bytes[at - 3].toInt() and 255 == 0xe2 &&
                    iso.indices.all { bytes[at + it] == iso[it] }) bytes[at - 3] = 0xed.toByte()
            }
            out.writeBytes(bytes)
        }
        return out
    }

    private fun jpeg(width: Int, height: Int, pixel: (Int, Int) -> Int): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val values = IntArray(width * height) { pixel(it % width, it / width) }
            bitmap.setPixels(values, 0, width, 0, 0, width, height)
            return files.newFile().apply {
                outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
            }
        } finally { bitmap.recycle() }
    }

    private fun pixels(file: File, width: Int): (Int, Int) -> IntArray {
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return { x, y -> IntArray(3) { OutputColorSpace.SRGB.encode8(buffer.getFloat((y * width + x) * 12 + 4 * it)) } }
    }

    private fun assertArrayEquals(expected: IntArray, actual: IntArray, tolerance: Int) {
        for (i in expected.indices) assertEquals(expected[i].toDouble(), actual[i].toDouble(), tolerance.toDouble())
    }
}
