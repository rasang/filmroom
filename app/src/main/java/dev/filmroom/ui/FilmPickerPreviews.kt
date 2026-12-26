package dev.filmroom.ui

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.LruCache
import dev.filmroom.crop.CropPreview
import dev.filmroom.crop.CropSnapshot
import dev.filmroom.engine.FilmPickerRefiner
import dev.filmroom.io.LinearRgb
import dev.filmroom.model.CropMode
import dev.filmroom.model.CropSettings
import dev.filmroom.model.EditorState
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.Executors
import kotlin.math.pow

/** One immutable editor snapshot per grid. The selected frame, when available, is already cropped. */
internal class FilmPickerPhoto(
    val original: Bitmap,
    private val canonicalWidth: Int,
    private val canonicalHeight: Int,
    val parameters: EditorState,
    private val currentFrame: Bitmap? = null,
    val refiner: FilmPickerRefiner? = null,
    private val select: (String) -> EditorState,
) {
    // A border changes the visible aperture. Preserve its framing but never draw the rails.
    private val crop by lazy {
        if (parameters.filmBorder || parameters.activeIndependentBorder != null)
            CropSettings(CropMode.FREE, parameters.presentationTransform(canonicalWidth, canonicalHeight))
        else parameters.crop
    }

    fun candidate(id: String) = if (id == parameters.filmStock) parameters else select(id)

    fun selected(id: String): Bitmap? = currentFrame?.takeIf { id == parameters.filmStock && !it.isRecycled }

    suspend fun tile(photo: Bitmap, edge: Int, cropped: Boolean = false): Bitmap {
        val job = currentCoroutineContext()
        job.ensureActive()
        val frame = if (cropped) null else CropSnapshot.create(
            photo.width, photo.height, canonicalWidth, canonicalHeight, crop
        )
        val source = if (frame == null || frame.isIdentity) photo else CropPreview.compose(photo, frame) { job.ensureActive() }
        try {
            val side = minOf(source.width, source.height)
            val left = (source.width - side) / 2
            val top = (source.height - side) / 2
            return Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888).also { tile ->
                Canvas(tile).drawBitmap(source, Rect(left, top, left + side, top + side),
                    Rect(0, 0, edge, edge), Paint(Paint.FILTER_BITMAP_FLAG))
            }
        } finally {
            if (source !== photo) source.recycle()
        }
    }
}

/** Fast SDR approximation only. Camera EV precedes the stock response. Brightness follows it.
 * Both operate in linear light. The idle pass uses the actual film and print compensation. */
internal class PickerExposure(ev: Double) {
    private val table = if (ev == 0.0) null else {
        val scale = 2.0.pow(ev).toFloat()
        IntArray(256) { LinearRgb.toSrgb8(LinearRgb.srgb8ToLinear[it] * scale) }
    }

    fun applyTo(pixels: IntArray) {
        val codes = table ?: return
        for (i in pixels.indices) {
            val c = pixels[i]
            pixels[i] = (c and -0x1000000) or (codes[c ushr 16 and 255] shl 16) or
                (codes[c ushr 8 and 255] shl 8) or codes[c and 255]
        }
    }
}

/** A conflated, cheap viewport pass and one interruptible idle pass. Only immutable LUTs
 * outlive the grid. A final tile replaces its draft in the same bounded cache. */
internal class FilmPickerPreviews(private val assets: AssetManager, private val photo: FilmPickerPhoto) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private data class Tile(val image: Bitmap, val refined: Boolean)
    private val cache = LruCache<String, Tile>(36)
    private var wanted = emptyList<FilmStockCard>()
    private var visible = 0
    private val failed = mutableSetOf<String>()
    private var refining: Job? = null
    private val background = Executors.newSingleThreadExecutor { task ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            task.run()
        }, "film-picker-idle")
    }.asCoroutineDispatcher()

    init {
        scope.launch {
            var worker: Worker? = null
            for (signal in changes) {
                while (isActive) {
                    val card = wanted.firstOrNull { it.isSelected && it.thumbnail == null && it.stockId !in failed }
                        ?: wanted.firstOrNull { it.thumbnail == null && it.stockId !in failed } ?: break
                    val id = card.stockId
                    try {
                        val selected = photo.selected(id)
                        val tile = withContext(Dispatchers.Default) {
                            if (selected != null) Tile(photo.tile(selected, EDGE, cropped = true), true)
                            else {
                                val source = worker ?: prepare().also { worker = it }
                                ensureActive()
                                Tile(source.make(id), false)
                            }
                        }
                        ensureActive()
                        // A slow draft must never replace a completed native result.
                        if (cache.get(id)?.refined != true) publish(card, tile) else tile.image.recycle()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failure(id, worker == null)
                    } catch (_: OutOfMemoryError) {
                        cache.evictAll()
                        failure(id, true)
                    }
                }
            }
        }
    }

    private suspend fun prepare(): Worker {
        val tile = photo.tile(photo.original, EDGE)
        val pixels = IntArray(EDGE * EDGE)
        try {
            tile.getPixels(pixels, 0, EDGE, 0, 0, EDGE, EDGE)
        } finally {
            tile.recycle()
        }
        val p = photo.parameters
        val metered = if (p.autoExposure) photo.refiner?.meter(p.metering)?.ev ?: 0.0 else 0.0
        PickerExposure(p.filmExposure + metered).applyTo(pixels)
        return Worker(pixels, colors(assets), PickerExposure(p.brightness.toDouble()))
    }

    private fun publish(card: FilmStockCard, tile: Tile) {
        cache.put(card.stockId, tile)
        if (card in wanted) {
            if (failed.remove(card.stockId)) card.retry = null
            card.thumbnail = tile.image
        }
    }

    /** Called only after expansion, touches, flings and regroup animations have settled. */
    fun refineVisible() {
        val engine = photo.refiner ?: return
        if (refining?.isActive == true || visible == 0) return
        val cards = wanted.take(visible).sortedByDescending { it.isSelected }
        refining = scope.launch {
            for (card in cards) {
                val id = card.stockId
                if (cache.get(id)?.refined == true) continue
                var backoff = 160L
                while (isActive) {
                    val result = try {
                        withContext(background) {
                            val frame = engine.render(photo.candidate(id)) ?: return@withContext null
                            try { photo.tile(frame, EDGE) } finally { frame.recycle() }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: LinkageError) {
                        return@launch
                    } catch (_: OutOfMemoryError) {
                        cache.evictAll()
                        return@launch
                    } catch (_: Exception) {
                        // One unsupported combination must not hide its draft or block later cards.
                        break
                    }
                    ensureActive()
                    if (result != null) {
                        publish(card, Tile(result, true))
                        break
                    }
                    // Admission was busy. Do not queue a render for each remaining card.
                    if (backoff > 3000L) return@launch
                    delay(backoff)
                    backoff *= 2
                }
            }
        }
    }

    fun pause() {
        val job = refining ?: return
        refining = null
        if (job.isActive) {
            job.cancel()
            photo.refiner?.interrupt()
        }
    }

    private fun failure(id: String, shared: Boolean) {
        failed.add(id)
        for (card in wanted) if (card.thumbnail == null && (shared || card.stockId == id)) {
            failed.add(card.stockId)
            bind(card)
        }
    }

    private fun bind(card: FilmStockCard) {
        if (card.stockId !in failed) { card.retry = null; return }
        card.retry = {
            failed.remove(card.stockId)
            card.retry = null
            changes.trySend(Unit)
            Unit
        }
    }

    fun show(cards: List<FilmStockCard>, visibleCount: Int) {
        if (wanted == cards && visible == visibleCount) return
        pause()
        for (card in wanted) if (card !in cards) { card.thumbnail = null; card.retry = null }
        wanted = cards
        visible = visibleCount
        for (card in cards) if (card.thumbnail == null) {
            card.thumbnail = cache.get(card.stockId)?.image
            bind(card)
        }
        changes.trySend(Unit)
    }

    fun close() {
        pause()
        scope.cancel()
        changes.close()
        background.close()
        for (card in wanted) { card.thumbnail = null; card.retry = null }
        wanted = emptyList()
        visible = 0
        cache.evictAll()
    }

    private class Worker(val original: IntArray, val colors: FilmPickerColors, val brightness: PickerExposure) {
        private val points = FilmPickerColors.prepare(original)
        private val buffer = IntArray(original.size)
        fun make(id: String): Bitmap {
            if (id == "none") original.copyInto(buffer) else colors.render(id, points, buffer)
            brightness.applyTo(buffer)
            return Bitmap.createBitmap(buffer, EDGE, EDGE, Bitmap.Config.ARGB_8888)
        }
    }

    companion object {
        private const val EDGE = 192
        // About 2.3 MiB shared by all openings. Only stock data, never photo data.
        private var bank: FilmPickerColors? = null
        @Synchronized private fun colors(assets: AssetManager): FilmPickerColors =
            bank ?: FilmPickerColors.read(assets.open("film-picker.lut")).also { bank = it }
    }
}
