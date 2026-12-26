package dev.filmroom.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import dev.filmroom.engine.ExportWorkAdmissions
import dev.filmroom.engine.FilmPickerEngine
import dev.filmroom.engine.FilmPickerRefiner
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmPickerIdleRecoveryHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val file = File.createTempFile("picker", ".jpg", app.cacheDir)
    private val source = PhotoSource(file, "test.jpg", "image/jpeg", 64, 48, 0)
    private val bitmap = frame(0xff554433.toInt())
    private val cache = FilmPickerCache()
    private val cards = listOf("kodak_portra_400", "kodak_gold_200", "kodak_portra_160")
        .map { FilmStockCard(app, it) }
    private val main = shadowOf(Looper.getMainLooper())
    private val marker = 0xff326102.toInt()

    @After fun release() {
        cache.clear()
        source.discardWhenUnused()
    }

    private fun frame(color: Int) = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun displaying(color: Int) = cards.all { it.thumbnail?.getPixel(40, 40) == color }

    private fun open(engine: FilmPickerRefiner, ev: Float = 1f): FilmPickerPreviews {
        val p = EditorState(printExposureEv = ev)
        val photo = FilmPickerPhoto(bitmap, 64, 48, p, refiner = engine, cache = cache, sourceIdentity = source) {
            p.copy(filmStock = it)
        }
        return FilmPickerPreviews(app.assets, photo).also { it.show(cards, cards.size) }
    }

    private fun until(stepMs: Long = 0, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!done() && System.nanoTime() < deadline) {
            Thread.sleep(5)
            if (stepMs == 0L) main.idle() else main.idleFor(Duration.ofMillis(stepMs))
        }
        assertTrue("picker timed out", done())
    }

    @Test fun tabletViewportOutlivingTheLruDoesNotRecomputeVisibleNativeTiles() {
        val tiles = FilmPickerColors.read(app.assets.open("film-picker.lut")).ids.take(48)
            .map { FilmStockCard(app, it) }
        val renders = AtomicInteger()
        val engine = object : FilmPickerRefiner {
            override fun meter(method: String) = null
            override fun interrupt() = Unit
            override suspend fun render(params: EditorState): Bitmap {
                renders.incrementAndGet()
                return frame(marker)
            }
        }
        val p = EditorState()
        val grid = FilmPickerPreviews(app.assets, FilmPickerPhoto(bitmap, 64, 48, p, refiner = engine, cache = cache) {
            p.copy(filmStock = it)
        })
        try {
            grid.show(tiles, tiles.size)
            grid.refineVisible()
            until { tiles.all { it.hasRefinedThumbnail && it.thumbnail?.getPixel(40, 40) == marker } }
            grid.pause()
            cache.clear()
            grid.refineVisible()
            // Append one card as an observable barrier after all existing cards.
            val last = FilmStockCard(app, "none")
            grid.show(tiles + last, tiles.size + 1)
            grid.refineVisible()
            until { last.hasRefinedThumbnail }
            assertEquals(tiles.size + 1, renders.get())
        } finally { grid.close() }
    }

    @Test fun longEncodedExportWakesVisibleCardsWithoutAnotherTouchOrTimer() {
        val real = FilmPickerEngine(app, source, bitmap)
        val waits = AtomicInteger()
        val renders = AtomicInteger()
        val engine = object : FilmPickerRefiner by real {
            override suspend fun render(params: EditorState): Bitmap? {
                // Use the actual queue and engine gate. Substitute only the native pixels.
                if (ExportWorkAdmissions.prewarmBlocked) return real.render(params)
                renders.incrementAndGet()
                return frame(marker)
            }
            override suspend fun awaitReady(backoffMs: Long) {
                waits.incrementAndGet()
                real.awaitReady(backoffMs)
            }
        }
        val grid = open(engine)
        try {
            until { cards.all { it.thumbnail != null } }
            runBlocking {
                ExportWorkAdmissions.withQueueActivity {
                    grid.refineVisible()
                    until { waits.get() > 0 }
                    val start = SystemClock.uptimeMillis()
                    // Exceed the previous 4.96s retry cutoff. Allow a further timer to
                    // fire and suspend again to rule out coincidental timeout recovery.
                    until(50) { SystemClock.uptimeMillis() - start >= 6000 }
                    val before = waits.get()
                    until(50) { waits.get() > before }
                    assertEquals(0, renders.get())
                }
            }
            // No virtual-time advance. Only a change in queue availability can wake this grid.
            until { displaying(marker) }
            assertEquals(cards.size, renders.get())
        } finally { grid.close() }
    }

    @Test fun pausingWithdrawsPendingWakeAndResumingRetriesImmediately() {
        val real = FilmPickerEngine(app, source, bitmap)
        val waiting = CountDownLatch(1)
        val calls = AtomicInteger()
        val engine = object : FilmPickerRefiner by real {
            override suspend fun render(params: EditorState): Bitmap? {
                if (ExportWorkAdmissions.prewarmBlocked) return real.render(params)
                calls.incrementAndGet()
                return frame(marker)
            }
            override suspend fun awaitReady(backoffMs: Long) {
                waiting.countDown()
                real.awaitReady(backoffMs)
            }
        }
        val grid = open(engine)
        try {
            runBlocking {
                ExportWorkAdmissions.withQueueActivity {
                    grid.refineVisible()
                    until { waiting.count == 0L }
                    grid.pause()
                }
            }
            main.idleFor(Duration.ofSeconds(10))
            assertEquals(0, calls.get())
            grid.refineVisible()
            until { displaying(marker) }
            assertEquals(cards.size, calls.get())
        } finally { grid.close() }
    }

    @Test fun lateCompletionCannotReplaceReopenedTilesAndOnlyMatchingEditsReuseThem() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val hits = AtomicInteger()
        val other = 0xff734512.toInt()
        val engine = object : FilmPickerRefiner {
            override fun meter(method: String) = null
            override fun interrupt() = Unit
            override suspend fun render(params: EditorState): Bitmap {
                if (hits.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    val stale = frame(0xffefefef.toInt())
                    returned.countDown()
                    return stale
                }
                return frame(if (params.printExposureEv > 0f) marker else other)
            }
        }
        fun expand(ev: Float) = open(engine, ev).also { it.refineVisible() }
        try {
            val stale = expand(1f)
            try { until { entered.count == 0L } } finally { stale.close() }
            repeat(4) { expand(1f).close() }
            val fresh = expand(1f)
            try {
                until { displaying(marker) }
                release.countDown()
                until { returned.count == 0L }
                main.idle()
                assertTrue(displaying(marker))
            } finally { fresh.close() }
            val calls = hits.get()
            val same = expand(1f)
            try {
                until { displaying(marker) }
                assertEquals(calls, hits.get())
            } finally { same.close() }
            val changed = expand(-1f)
            try {
                until { displaying(other) }
                assertEquals(calls + cards.size, hits.get())
            } finally { changed.close() }
            file.appendText("new source revision")
            val revised = expand(-1f)
            try {
                until { displaying(other) }
                assertEquals(calls + 2 * cards.size, hits.get())
            } finally { revised.close() }
        } finally { release.countDown() }
    }
}
