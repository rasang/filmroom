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

/** One edit per grid. Only the matching main frame may be superseded while open. */
internal class FilmPickerPhoto(
    val original: Bitmap,
    private val canonicalWidth: Int,
    private val canonicalHeight: Int,
    val parameters: EditorState,
    private var currentFrame: Bitmap? = null,
    val refiner: FilmPickerRefiner? = null,
    val currentFrameCropped: Boolean = true,
    val cache: FilmPickerCache? = null,
    val sourceIdentity: Any = original,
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

    fun adopt(frame: Bitmap): Boolean {
        if (frame === currentFrame || frame.isRecycled) return false
        currentFrame = frame
        return true
    }

    fun discardFrame(frame: Bitmap) {
        if (currentFrame === frame) currentFrame = null
    }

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

/** Both picker cubes bake the stock's default DIR response. Saturation changes
 * the inhibitor matrix during development, so even zero does not mean greyscale.
 * Keep the roll artwork until the real render when that response differs. */
private fun EditorState.supportsPickerDirDraft(): Boolean {
    if (!hasFilm) return true
    // The cubes suppress spatial diffusion. Only the default approximation and
    // explicitly disabled diffusion can use them.
    if (dirSameLayer != 1f || (dirDiffusionUm != 20f && dirDiffusionUm != 0f)) return false
    if (isMonochromeFilm) return dirAmount == 1f
    return dirInterLayer == 1f && saturation.toDouble() * dirAmount.toDouble() == 1.0
}

/** A cheap viewport pass, the editor's own frame and a single idle worker.
 * Updates are serialized on Main; newer main frames always outrank both small renders. */
internal class FilmPickerPreviews(private val assets: AssetManager, private val photo: FilmPickerPhoto) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val ready = scope.async { photo.cache?.open(photo) ?: LruCache<String, PickerTile>(36) }
    private var cache: LruCache<String, PickerTile>? = null
    private var mainTile: Bitmap? = null
    private var rendering: String? = null
    private var wanted = emptyList<FilmStockCard>()
    private var visible = 0
    private val nativeOnly = mutableSetOf<String>()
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
            val table = ready.await()
            cache = table
            for (card in wanted) restore(card)
            var worker: Worker? = null
            var meterWatch: Job? = null
            var refreshMeter = false
            val stale = mutableSetOf<String>()
            fun needsDraft(card: FilmStockCard) =
                (card.thumbnail == null || card.stockId in stale) &&
                    card.stockId !in failed && card.stockId !in nativeOnly &&
                    photo.selected(card.stockId) == null
            for (signal in changes) {
                while (isActive) {
                    if (refreshMeter) {
                        // Keep the last pixels on screen, but replace unmetered drafts without
                        // waiting for per-stock native renders. Leave the main and refined tiles alone.
                        refreshMeter = false
                        worker = null
                        for ((id, tile) in table.snapshot()) if (!tile.refined) table.remove(id)
                        for (card in wanted) if (card.thumbnail != null && !card.hasRefinedThumbnail &&
                            photo.selected(card.stockId) == null) stale.add(card.stockId)
                    }
                    val card = wanted.firstOrNull {
                        mainTile == null && photo.selected(it.stockId) != null && it.stockId !in failed
                    } ?: wanted.firstOrNull { it.isSelected && needsDraft(it) }
                        ?: wanted.firstOrNull(::needsDraft) ?: break
                    val id = card.stockId
                    stale.remove(id)
                    val selected = photo.selected(id)
                    if (selected == null) {
                        if (card.hasRefinedThumbnail) continue
                        if (table.get(id)?.refined == true) {
                            // A main frame may have become unreadable since restore().
                            restore(card)
                            continue
                        }
                    }
                    try {
                        val image = withContext(Dispatchers.Default) {
                            if (selected != null) photo.tile(selected, EDGE, cropped = photo.currentFrameCropped)
                            else {
                                val candidate = photo.candidate(id)
                                if (!candidate.supportsPickerDirDraft()) return@withContext null
                                val source = worker ?: prepare().also { worker = it }
                                ensureActive()
                                source.make(candidate)
                            }
                        }
                        ensureActive()
                        if (meterWatch == null && worker?.waitingForMeter == true && photo.refiner != null) {
                            meterWatch = launch {
                                val reading = try {
                                    withContext(Dispatchers.IO) { photo.refiner.awaitMeter(photo.parameters.metering) }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) { null }
                                if (reading != null && reading.ev != 0.0) {
                                    refreshMeter = true
                                    changes.trySend(Unit)
                                }
                            }
                        }
                        when {
                            image == null -> {
                                // Unsupported combinations must not keep winning the draft queue.
                                nativeOnly.add(id)
                                if (card in wanted && card.thumbnail == null) card.waitingForNative = true
                            }
                            selected != null && selected === photo.selected(id) -> {
                                mainTile = image
                                if (card in wanted) {
                                    card.waitingForNative = false
                                    card.thumbnail = image
                                }
                            }
                            selected == null && photo.selected(id) == null && !card.hasRefinedThumbnail && table.get(id)?.refined != true ->
                                publish(card, PickerTile(image, false))
                            else -> image.recycle()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        if (selected != null) photo.discardFrame(selected) else failure(id, worker == null)
                    } catch (_: OutOfMemoryError) {
                        cache?.evictAll()
                        if (selected != null) photo.discardFrame(selected) else failure(id, true)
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
        val metered = if (p.autoExposure) photo.refiner?.meter(p.metering)?.ev else 0.0
        PickerExposure(p.filmExposure + (metered ?: 0.0)).applyTo(pixels)
        val print = if (p.printExposureEv != 0f) printColors(assets) else null
        return Worker(pixels, colors(assets), PickerExposure(p.brightness.toDouble()), print, metered == null)
    }

    fun frameChanged() {
        val selected = photo.parameters.filmStock
        mainTile = null
        failed.remove(selected)
        wanted.firstOrNull { it.stockId == selected }?.retry = null
        changes.trySend(Unit)
        // If we were waiting for this very card, continue with the next one now.
        if (rendering == selected && refining?.isActive == true) {
            pause()
            refineVisible()
        }
    }

    private fun restore(card: FilmStockCard) {
        val selected = photo.selected(card.stockId) != null
        val saved = if (selected) null else cache?.get(card.stockId)
        card.thumbnail = if (selected) mainTile else saved?.image
        card.hasRefinedThumbnail = saved?.refined == true
        card.waitingForNative = card.thumbnail == null && card.stockId in nativeOnly
        bind(card)
    }

    private fun publish(card: FilmStockCard, tile: PickerTile) {
        cache?.put(card.stockId, tile)
        if (card in wanted) {
            if (failed.remove(card.stockId)) card.retry = null
            card.waitingForNative = false
            card.thumbnail = tile.image
            card.hasRefinedThumbnail = tile.refined
        }
    }

    /** Called only after expansion, touches, flings and regroup animations have settled. */
    fun refineVisible() {
        val engine = photo.refiner ?: return
        if (refining?.isActive == true || visible == 0) return
        val cards = wanted.take(visible).sortedByDescending { it.isSelected }
        refining = scope.launch {
            val table = ready.await()
            for (card in cards) {
                val id = card.stockId
                if (photo.selected(id) != null || card.hasRefinedThumbnail || table.get(id)?.refined == true) continue
                rendering = id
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
                        cache?.evictAll()
                        return@launch
                    } catch (_: Exception) {
                        // One unsupported combination must not block later cards.
                        if (card.thumbnail == null) failure(id, false)
                        break
                    }
                    ensureActive()
                    if (result != null) {
                        if (photo.selected(id) == null) publish(card, PickerTile(result, true))
                        else result.recycle()
                        break
                    }
                    // One cancellable waiter for the viewport. Long exports must not strand it.
                    engine.awaitReady(backoff)
                    backoff = minOf(backoff * 2, 1000L)
                }
            }
        }
    }

    fun pause() {
        val job = refining ?: return
        refining = null
        rendering = null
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
            if (card.stockId in nativeOnly) refineVisible() else changes.trySend(Unit)
            Unit
        }
    }

    fun show(cards: List<FilmStockCard>, visibleCount: Int) {
        if (wanted == cards && visible == visibleCount) return
        pause()
        for (card in wanted) if (card !in cards) { card.thumbnail = null; card.retry = null; card.waitingForNative = false }
        wanted = cards
        visible = visibleCount
        for (card in cards) if (card.thumbnail == null) restore(card)
        changes.trySend(Unit)
    }

    fun close() {
        pause()
        scope.cancel()
        changes.close()
        background.close()
        for (card in wanted) { card.thumbnail = null; card.retry = null; card.waitingForNative = false }
        wanted = emptyList()
        visible = 0
        mainTile = null
        // Drafts can predate full-photo metering. Only native results survive a reopen.
        cache?.let { table ->
            if (photo.cache == null) table.evictAll()
            else for ((id, tile) in table.snapshot()) if (!tile.refined) table.remove(id)
        }
        cache = null
    }

    private class Worker(
        val original: IntArray, val colors: FilmPickerColors, val brightness: PickerExposure,
        val print: FilmPickerPrint?, val waitingForMeter: Boolean,
    ) {
        private val cube = if (print != null) IntArray(FilmPickerPrint.SIZE) else null
        private val points = FilmPickerColors.prepare(original)
        private val buffer = IntArray(original.size)
        fun make(candidate: EditorState): Bitmap? {
            val id = candidate.filmStock
            when {
                candidate.printExposureEv != 0f && candidate.hasPaper &&
                    (candidate.outputRoute == "print" || !candidate.hasFilm) -> {
                    if (print == null || cube == null || !print.build(candidate, cube)) return null
                    colors.render(cube, points, buffer)
                }
                id == "none" -> original.copyInto(buffer)
                // A negative scanned directly, or read without paper, is not its default print.
                print != null && id in print.ids -> return null
                else -> colors.render(id, points, buffer)
            }
            brightness.applyTo(buffer)
            return Bitmap.createBitmap(buffer, EDGE, EDGE, Bitmap.Config.ARGB_8888)
        }
    }

    companion object {
        private const val EDGE = 192
        // Only immutable stock data is process-wide. Zero EV never loads FRP2.
        private var printBank: FilmPickerPrint? = null
        @Synchronized private fun printColors(assets: AssetManager): FilmPickerPrint? = try {
            printBank ?: FilmPickerPrint.read(assets.open("picker-print.lut")).also { printBank = it }
        } catch (_: java.io.IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        /** Background only, never render speculative photos while the user moves a slider. */
        fun warmPrint(assets: AssetManager) {
            try {
                printColors(assets)
            } catch (_: OutOfMemoryError) {
                // The ordinary picker still has its bounded, cancellable native pass.
            }
        }

        private var bank: FilmPickerColors? = null
        @Synchronized private fun colors(assets: AssetManager): FilmPickerColors =
            bank ?: FilmPickerColors.read(assets.open("film-picker.lut")).also { bank = it }
    }
}
