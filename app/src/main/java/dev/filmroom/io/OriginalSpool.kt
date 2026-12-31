package dev.filmroom.io

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Rect
import android.media.ExifInterface
import dev.filmroom.engine.NativeFilmBridge
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.engine.NativeWorkUnavailable
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext

/** Region-decoded RGB spool. Never decodes the complete original into a Bitmap. */
internal object OriginalSpool {
    private const val MAX_STRIP_PIXELS = 1_048_576 // 4MiB Bitmap + 4MiB IntArray.

    // Bitmap, Java ARGB and native copy each use at most 16 MiB. Allow space
    // for the row batches and decoder overhead in the shared memory ledger.
    const val FAST_STRIP_BYTES = 64L * 1024 * 1024
    private const val FAST_STRIP_PIXELS = 4 * 1024 * 1024

    /** Large stripes are active work. Fall back only if admission itself was refused. */
    internal suspend fun <T> withStripAdmission(memory: () -> NativeMemorySnapshot, write: (Boolean) -> T): T {
        var started = false
        return try {
            NativeWorkReservations.run(FAST_STRIP_BYTES, memory) {
                started = true
                write(true)
            }
        } catch (failure: NativeWorkUnavailable) {
            if (started) throw failure
            currentCoroutineContext().ensureActive()
            write(false)
        }
    }

    internal fun stripRows(width: Int, height: Int, heapFree: Long, reserved: Boolean): Int {
        val small = minOf(height, 64, maxOf(1, MAX_STRIP_PIXELS / width))
        if (!reserved || heapFree < 96L * 1024 * 1024) return small
        val aligned = FAST_STRIP_PIXELS / width / 64 * 64
        return maxOf(small, minOf(1024, height, aligned))
    }

    @JvmStatic
    private external fun nativeStripe(
        pixels: IntArray, width: Int, rows: Int, orientation: Int,
        output: BufferedOutputStream, job: CoroutineContext, table: FloatArray,
    ): Long

    private fun writeStripe(
        pixels: IntArray, width: Int, rows: Int, orientation: Int,
        output: BufferedOutputStream, job: CoroutineContext,
    ): Boolean {
        // Only a missing symbol or a pre-write rejection permits replay in Kotlin.
        // Never retry a partial write, cancellation or other JNI error.
        val status = try {
            nativeStripe(pixels, width, rows, orientation, output, job, LinearRgb.srgb8ToLinear)
        } catch (_: UnsatisfiedLinkError) {
            return false
        }
        if (status == -1L) return false
        if (status < 0) throw IOException("Could not prepare original RGB stripe")
        return true
    }

    @Suppress("DEPRECATION")
    fun write(source: File, expectedWidth: Int, expectedHeight: Int, destination: File, job: CoroutineContext, reserved: Boolean = false, sync: Boolean = true, onProgress: ((Int, Int) -> Unit)? = null): PhotoLimits.Dimensions {
        job.ensureActive()
        val orientation = ExifInterface(source.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            .let { if (it in 1..8) it else 1 }
        val decoder = BitmapRegionDecoder.newInstance(source.absolutePath, false)
            ?: throw IOException("This device cannot region-decode the original image")
        try {
            val mapping = ExifMapping(decoder.width, decoder.height, orientation)
            if (!PhotoLimits.validSource(mapping.width, mapping.height) ||
                mapping.width != expectedWidth || mapping.height != expectedHeight) {
                throw IOException("Original dimensions or EXIF orientation changed")
            }
            val runtime = Runtime.getRuntime()
            val heapFree = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
            val fast = reserved && NativeFilmBridge.loadError == null
            val small = stripRows(mapping.width, mapping.height, heapFree, false)
            var band = stripRows(mapping.width, mapping.height, heapFree, fast)
            val pixels = try {
                IntArray(mapping.width * band)
            } catch (oom: OutOfMemoryError) {
                if (band == small) throw oom
                band = small
                IntArray(mapping.width * band)
            }
            val rowBytes = ByteArray(mapping.width * 12)
            val rowFloats = ByteBuffer.wrap(rowBytes).order(ByteOrder.LITTLE_ENDIAN)
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            }
            FileOutputStream(destination).use { file ->
                file.buffered(512 * 1024).use { output ->
                    onProgress?.invoke(0, mapping.height)
                    var y = 0
                    while (y < mapping.height) {
                        job.ensureActive()
                        val rows = minOf(band, mapping.height - y)
                        val ax = mapping.rawX(0, y)
                        val ay = mapping.rawY(0, y)
                        val bx = mapping.rawX(mapping.width - 1, y + rows - 1)
                        val by = mapping.rawY(mapping.width - 1, y + rows - 1)
                        val region = Rect(minOf(ax, bx), minOf(ay, by), maxOf(ax, bx) + 1, maxOf(ay, by) + 1)
                        val bitmap = try {
                            decoder.decodeRegion(region, options)
                        } catch (oom: OutOfMemoryError) {
                            if (band <= small) throw oom
                            null
                        }
                        if (bitmap == null) {
                            if (band <= small) throw IOException("Could not decode an original image stripe")
                            band = small
                            continue
                        }
                        try {
                            if (bitmap.width != region.width() || bitmap.height != region.height()) {
                                throw IOException("Region decoder unexpectedly rescaled a stripe")
                            }
                            // getPixels returns unpremultiplied sRGB ARGB8 values.
                            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                            if (fast && writeStripe(pixels, mapping.width, rows, orientation, output, job)) {
                                onProgress?.invoke(y + rows, mapping.height)
                            } else for (localY in 0 until rows) {
                                job.ensureActive()
                                rowFloats.position(0)
                                val outputY = y + localY
                                for (x in 0 until mapping.width) {
                                    val rawX = mapping.rawX(x, outputY) - region.left
                                    val rawY = mapping.rawY(x, outputY) - region.top
                                    val argb = pixels[rawY * bitmap.width + rawX]
                                    val alpha = argb ushr 24
                                    val inverse = 255 - alpha
                                    // Same opaque-white policy as preview, before sRGB inverse transfer.
                                    val red = (((argb ushr 16) and 255) * alpha + 255 * inverse + 127) / 255
                                    val green = (((argb ushr 8) and 255) * alpha + 255 * inverse + 127) / 255
                                    val blue = ((argb and 255) * alpha + 255 * inverse + 127) / 255
                                    rowFloats.putFloat(LinearRgb.srgb8ToLinear[red])
                                    rowFloats.putFloat(LinearRgb.srgb8ToLinear[green])
                                    rowFloats.putFloat(LinearRgb.srgb8ToLinear[blue])
                                }
                                output.write(rowBytes)
                                onProgress?.invoke(outputY + 1, mapping.height)
                            }
                        } finally { bitmap.recycle() }
                        y += rows
                    }
                    job.ensureActive()
                    output.flush()
                    if (sync) file.fd.sync()
                }
            }
            if (destination.length() != LinearRgb.byteCount(mapping.width, mapping.height)) {
                throw IOException("Incomplete original RGB spool")
            }
            job.ensureActive()
            return PhotoLimits.Dimensions(mapping.width, mapping.height)
        } finally { decoder.recycle() }
    }
}
