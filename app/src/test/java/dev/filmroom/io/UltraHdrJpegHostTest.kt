package dev.filmroom.io

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import dev.filmroom.ArchivedToolbarBorders
import dev.filmroom.border.BorderCatalog
import dev.filmroom.border.BorderCompositor
import dev.filmroom.border.PreImagingInput
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.imprint.ImprintPlan
import dev.filmroom.imprint.ImprintSettings
import dev.filmroom.model.CompositionTransform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log2
import kotlin.math.pow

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
        val range = UltraHdrJpeg.encodeGainMap(sdr, hdr, width, height, OutputColorSpace.SRGB, gain, {}) {}
        assertTrue(range.maxGainStops in 1.5f..2f)
        val output = files.newFile()
        output.outputStream().use { UltraHdrJpeg.write(base, gain, range, it, {}, { _, _ -> }) }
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
            assertEquals(range.displayHeadroomStops, data.getInt(descriptor + 13).toFloat() / data.getInt(descriptor + 17), .000001f)
            assertEquals(range.maxGainStops, data.getInt(descriptor + 29).toFloat() / data.getInt(descriptor + 33), .000001f)
            // The Robolectric native bitmap shadow does not extract platform Gainmap objects.
            val samples = checkNotNull(BitmapFactory.decodeByteArray(bytes, baseSize, gainSize))
            try {
                assertEquals(width, samples.width)
                assertEquals(height, samples.height)
                val shadow = samples.getPixel(0, 4) and 255
                val bright = samples.getPixel(width - 1, 4) and 255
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
            assertEquals(3, map.width)
            assertEquals(2, map.height)
            assertEquals(0, map.getPixel(0, 0) and 0x00ffffff)
        } finally {
            map.recycle()
        }
    }

    @Test fun renderedHeadroomTakesPriorityOverTheSdrCurve() {
        val sdr = linear(32, 16) { .7f }
        val hdr = linear(32, 16) { if (it < 16) .9f else 1.7f }
        val gain = files.newFile()
        val range = UltraHdrJpeg.encodeGainMap(sdr, hdr, 32, 16, OutputColorSpace.SRGB, gain, {},
            restoreAboveReferenceWhiteOnly = true) {}
        assertEquals(1f, range.maxGainStops, .001f)
        val map = checkNotNull(BitmapFactory.decodeFile(gain.path))
        try {
            val synthetic = .7f * 2f.pow((map.getPixel(0, 0) and 255) / 255f * range.maxGainStops)
            assertEquals(.83f, synthetic, .01f)
            assertTrue((map.getPixel(31, 0) and 255) >= 253)
        } finally {
            map.recycle()
        }
    }

    @Test fun rolledOffPrintHighlightsReachHdrWithoutBoostingTheFrameOrShadows() {
        val width = 96
        val height = 32
        val sdr = linear(width, height) { x ->
            when (x) {
                in 0..11, in 84..95 -> 1f
                in 48..63 -> .38f
                in 64..79 -> .86f
                else -> .18f
            }
        }
        // This scan has no unclipped RGB signal above reference white.
        val gain = files.newFile()
        val photoMask = UltraHdrJpeg.photoMask(width, height, { x, _ -> x in 12.0..84.0 }, null) {}
        val range = UltraHdrJpeg.encodeGainMap(sdr, sdr, width, height, OutputColorSpace.SRGB, gain, {},
            restoreAboveReferenceWhiteOnly = true, photoMask = photoMask) {}
        assertEquals(log2(1.52f), range.displayHeadroomStops, .001f)
        val samples = checkNotNull(BitmapFactory.decodeFile(gain.path))
        try {
            fun level(x: Int) = samples.getPixel(x, 4) and 255
            assertTrue("White frame gained HDR brightness", level(1) <= 2)
            assertTrue("Shadow gained HDR brightness", level(24) <= 2)
            assertTrue("The highlight shoulder has no gradation", level(54) < level(69))
            val displayWeight = (log2(1.75f) / range.displayHeadroomStops).coerceAtMost(1f)
            val hdrY = .86f * 2f.pow((level(69) / 255f) * range.maxGainStops * displayWeight)
            assertEquals("The print highlight should reach the fixed HDR shoulder", 1.198f, hdrY, .015f)
        } finally {
            samples.recycle()
        }
    }

    @Test fun addingABrighterObjectDoesNotChangeAnExistingSdrHighlight() {
        fun gains(withWhiteWall: Boolean): Triple<Float, Float, Float> {
            val source = linear(96, 32) { x ->
                when (x) {
                    in 16..31 -> .40f
                    in 40..55 -> .88f
                    in 72..95 -> if (withWhiteWall) .98f else .15f
                    else -> .15f
                }
            }
            val gain = files.newFile()
            val range = UltraHdrJpeg.encodeGainMap(source, source, 96, 32, OutputColorSpace.SRGB, gain, {}) {}
            val bitmap = checkNotNull(BitmapFactory.decodeFile(gain.path))
            try {
                fun stops(x: Int) = (bitmap.getPixel(x, 16) and 255) / 255f * range.maxGainStops
                return Triple(stops(24), stops(47), range.displayHeadroomStops)
            } finally {
                bitmap.recycle()
            }
        }
        val before = gains(false)
        val after = gains(true)
        assertEquals(0f, before.first, .01f)
        assertEquals(0f, after.first, .01f)
        assertEquals(log2(1.244f / .88f), before.second, .01f)
        assertEquals(before.second, after.second, .01f)
        assertEquals(before.third, after.third, .001f)
    }

    @Test fun saturatedOrangeLightGainsMoreThanTheSameColorOnAFlatSurface() {
        val width = 128
        val height = 48
        val pixels = ByteBuffer.allocate(width * height * 12).order(ByteOrder.LITTLE_ENDIAN)
        repeat(height) { y ->
            for (x in 0 until width) {
                if ((x in 15..17 && y in 23..25) || x in 72..103)
                    pixels.putFloat(1f).putFloat(.20f).putFloat(.02f)
                else repeat(3) { pixels.putFloat(.06f) }
            }
        }
        val source = files.newFile().apply { writeBytes(pixels.array()) }
        val gain = files.newFile()
        val range = UltraHdrJpeg.encodeGainMap(source, source, width, height, OutputColorSpace.SRGB, gain, {}) {}
        val bitmap = checkNotNull(BitmapFactory.decodeFile(gain.path))
        try {
            fun stops(x: Int) = (bitmap.getPixel(x, 24) and 255) / 255f * range.maxGainStops
            assertTrue(stops(16) > .25f)
            assertEquals(0f, stops(88), .01f)
            assertEquals(0f, stops(20), .01f)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun thinLightsStayOnTheirPixelsAtOddDimensionsAndAlongTheAperture() {
        val width = 129
        val height = 73
        val sdr = linear(width, height) { x ->
            when (x) {
                in 0..15 -> 1f
                16, 47 -> .88f
                else -> .19f
            }
        }
        val gain = files.newFile()
        val mask = UltraHdrJpeg.photoMask(width, height, { x, _ -> x >= 16 }, null) {}
        UltraHdrJpeg.encodeGainMap(sdr, sdr, width, height, OutputColorSpace.SRGB, gain, {}, photoMask = mask) {}
        val map = checkNotNull(BitmapFactory.decodeFile(gain.path))
        try {
            assertEquals(width, map.width)
            assertEquals(height, map.height)
            fun level(x: Int) = map.getPixel(x, 37) and 255
            assertTrue("Light touching the aperture lost HDR", level(16) >= 250)
            assertTrue("White border was boosted", level(15) <= 4)
            assertTrue("Light shifted horizontally", level(47) >= 250)
            assertTrue("Gain spilled left into a midtone", level(46) <= 4)
            assertTrue("Gain spilled right into a midtone", level(48) <= 4)
        } finally {
            map.recycle()
        }
    }

    @Test fun highResolutionMapUsesTheFinestScaleWithinItsExistingBudget() {
        val (width, height) = UltraHdrJpeg.gainMapDimensions(6001, 4001)
        assertTrue(width * height in 1_040_000..1_048_576)
        assertEquals(height to width, UltraHdrJpeg.gainMapDimensions(4001, 6001))
        val (nearWidth, nearHeight) = UltraHdrJpeg.gainMapDimensions(1501, 769)
        assertTrue(nearWidth > 1400 && nearHeight > 700)
        assertTrue(nearWidth * nearHeight <= 1_048_576)
    }

    @Test fun actual135FrameKeepsHolesAndDateNeutralBeforeAndAfterImaging() {
        val app = RuntimeEnvironment.getApplication()
        val memory={ NativeMemorySnapshot(4L shl 30, 128L shl 20, false) }
        BorderCatalog.initialize(app.assets,memory)
        val fixture=ArchivedToolbarBorders(memory)
        val source = linear(180, 120) { x -> if (x in 87..92) .88f else .19f }
        val metadata = PhotoMetadata.fromAttributes(mapOf("DateTimeOriginal" to "2025:04:28 12:34:56"))
        try {
            for (aspect in listOf(1.5, 2.0 / 3.0)) {
                val border = BorderCatalog.snapshot("kodak_portra_400", 180, 120, 180, 120,
                    CompositionTransform(targetAspect = aspect), true, "direct")
                val raster = runBlocking { withContext(Dispatchers.Default) { fixture.resolve(border) } }
                val width = border.outputWidth
                val height = border.outputHeight
                val photo = BorderCompositor.hdrPhotoArea(border, raster)
                val imprint = ImprintPlan.create(ImprintSettings("contax_t2"), metadata, width, height, border)
                assertFalse("Fixture needs an actual in-photo date", imprint.isEmpty)
                val mask = checkNotNull(UltraHdrJpeg.photoMask(width, height, photo, imprint) {})
                for (preImaging in listOf(false, true)) {
                    val sdr = File(files.newFolder(), "framed.rgb")
                    if (preImaging) {
                        val frameInput = File(files.newFolder(), "pre-imaging.rgb")
                        PreImagingInput.file(source, frameInput, border, raster, imprint)
                        PreImagingInput.restoreHoles(frameInput, sdr, border, raster)
                    } else {
                        BorderCompositor.composite(source, sdr, border, raster, OutputColorSpace.SRGB, imprint)
                    }
                    val gain = files.newFile()
                    UltraHdrJpeg.encodeGainMap(sdr, sdr, width, height, OutputColorSpace.SRGB, gain, {},
                        photoMask = mask) {}
                    val map = checkNotNull(BitmapFactory.decodeFile(gain.path))
                    try {
                        var holes = 0
                        var datePixels = 0
                        var brightestPhoto = 0
                        for (y in 0 until height) for (x in 0 until width) {
                            val value = map.getPixel(x, y) and 255
                            if (raster.holeCoverage(border, x + .5, y + .5) >= .999) {
                                holes++
                                assertTrue("Perforation gained brightness ($preImaging, $aspect)", value <= 5)
                            }
                            if (photo(x + .5, y + .5) && !mask[y * width + x]) {
                                datePixels++
                                assertTrue("Date gained brightness ($preImaging, $aspect)", value <= 5)
                            }
                            if (mask[y * width + x]) brightestPhoto = maxOf(brightestPhoto, value)
                        }
                        assertTrue("Fixture has no perforations", holes > 0)
                        assertTrue("Fixture has no masked date pixels", datePixels > 0)
                        assertTrue("Photo highlight was lost", brightestPhoto >= 245)
                    } finally {
                        map.recycle()
                    }
                }
            }
        } finally {
            fixture.close()
            BorderCatalog.clearCache()
        }
    }

    @Test fun fusedNegativeExposureIsByteIdenticalToMaterializedSdr() {
        val w=127
        val h=31
        val ev=-1.37
        val clip=UltraHdrJpeg.referenceWhite(ev)
        val pixels=ByteBuffer.allocate(w*h*12).order(ByteOrder.LITTLE_ENDIAN)
        repeat(w*h*3) { i -> pixels.putFloat(when(i%7) {
            0 -> -0.1f
            1 -> clip
            2 -> java.lang.Math.nextDown(clip)
            3 -> java.lang.Math.nextUp(clip)
            else -> (i%83)/29f
        }) }
        val scan=files.newFile().apply { writeBytes(pixels.array()) }
        val sdr=files.newFile()
        UltraHdrJpeg.writeSdrSource(scan,sdr,w,h,ev,{}){}
        for(space in OutputColorSpace.entries) {
            val old=files.newFile()
            val fused=files.newFile()
            val expected=UltraHdrJpeg.encodeGainMap(sdr,scan,w,h,space,old,{},clip){}
            val actual=UltraHdrJpeg.encodeGainMap(scan,scan,w,h,space,fused,{},clip,sdrCeiling=clip){}
            assertEquals(expected,actual)
            assertArrayEquals(old.readBytes(),fused.readBytes())
        }
    }

    private fun linear(width: Int, height: Int, brightness: (Int) -> Float): File {
        val pixels = ByteBuffer.allocate(width * height * 12).order(ByteOrder.LITTLE_ENDIAN)
        repeat(height) { for (x in 0 until width) repeat(3) { pixels.putFloat(brightness(x)) } }
        return files.newFile().apply { writeBytes(pixels.array()) }
    }
}
