package dev.filmroom

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import dev.filmroom.i18n.L10n
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import dev.filmroom.ui.FilmStockCard
import dev.filmroom.ui.FilmStory
import dev.filmroom.ui.PhotoView
import dev.filmroom.ui.PrintMediumArtwork
import dev.filmroom.ui.StoryDeck
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmStoryActivityHostTest {
    private fun advance(ms: Long) {
        var remaining = ms
        while (remaining > 0) {
            val step = minOf(16L, remaining)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            remaining -= step
        }
    }

    private fun await(done: () -> Boolean) {
        repeat(1000) {
            advance(10)
            if (done()) return
            Thread.sleep(6)
        }
        fail("The editor did not reach the expected state")
    }

    @Test fun everyStockHasAnIndependentOfflineStory() {
        val assets = RuntimeEnvironment.getApplication().assets
        val catalog = assets.open("engine-data/profile_catalog.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONArray("profiles")
        }
        val ids = (0 until catalog.length()).map { catalog.getJSONObject(it) }
            .filter { it.getString("kind") in listOf("negative", "reversal") }.map { it.getString("id") }.toSet()
        for (language in L10n.supported) {
            val records = FilmStory.load(assets, language)
            assertEquals(ids + "none", records.keys)
            val empty = records.getValue("none")
            assertEquals("Nº 000 / 123", empty.serial)
            assertTrue(empty.doc.isEmpty() && empty.url.isEmpty())
            assertEquals((0..123).map { "Nº " + it.toString().padStart(3, '0') + " / 123" }.toSet(),
                records.values.map { it.serial }.toSet())
            assertEquals(ids.size + 1, records.values.map { it.body }.distinct().size)
            assertTrue(records.values.all { it.title.isNotBlank() && it.body.isNotBlank() })
            assertTrue(ids.all { records.getValue(it).let { r -> r.doc.isNotBlank() && r.url.startsWith("https://") } })
            assertEquals("EI 1600", records.getValue("kodak_portra_800_push1").speed)
            assertEquals("EI 3200", records.getValue("kodak_portra_800_push2").speed)
            assertEquals("EI 1600", records.getValue("fujifilm_neopan_1600").speed)
            assertEquals("orthopan", records.getValue("fujifilm_neopan_acros_100_ii").type)
            val eph = records.getValue("kodak_ektachrome_p1600")
            assertEquals("EI 1600", eph.speed)
            assertEquals("E-6P +2", eph.process)
            assertEquals("D-94A", records.getValue("kodak_trix").process)
            assertEquals("D-96", records.getValue("kodak_double_x_5222").process)
        }
    }

    @Test fun printDeckMatchesTheEngineInEveryLanguage() {
        val app = RuntimeEnvironment.getApplication()
        val catalog = app.assets.open("engine-data/profile_catalog.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONArray("profiles")
        }
        val media = (0 until catalog.length()).map { catalog.getJSONObject(it) }
            .filter { it.getString("kind") in listOf("paper", "cine_print") }
        val ids = media.map { it.getString("id") }.toSet()
        assertEquals(PrintMediumArtwork.profileIds, ids)
        val hd = app.assets.list("print-media-hd")!!.toSet()
        assertEquals(ids.map { "$it.webp" }.toSet(), hd)
        for (file in hd) {
            val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            app.assets.open("print-media-hd/$file").use { android.graphics.BitmapFactory.decodeStream(it, null, size) }
            assertTrue(file, minOf(size.outWidth, size.outHeight) > 0)
            assertEquals(file, 480, maxOf(size.outWidth, size.outHeight))
        }
        assertNull(PrintMediumArtwork.detailDrawable(app.assets, "none"))
        assertNotNull(PrintMediumArtwork.detailDrawable(app.assets, "kodak_2383"))
        for (language in L10n.supported) {
            val records = FilmStory.load(app.assets, language, StoryDeck.PRINT)
            assertEquals(ids + "none", records.keys)
            assertEquals(records.size, records.values.map { it.body }.distinct().size)
            assertTrue(records.values.all { it.isPrint && it.title.isNotBlank() && it.body.isNotBlank() })
            val empty = records.getValue("none")
            assertEquals("Nº 000 / 010", empty.serial)
            assertTrue(empty.facts(app).isEmpty() && empty.doc.isEmpty() && empty.url.isEmpty())
            media.forEachIndexed { i, item ->
                val entry = records.getValue(item.getString("id"))
                assertEquals("Nº " + (i + 1).toString().padStart(3, '0') + " / 010", entry.serial)
                assertEquals(item.getString("name"), entry.name)
                assertEquals(item.getString("kind"), entry.type)
                assertTrue(entry.url.startsWith("https://") && entry.doc.isNotBlank())
                assertEquals(entry.doc, entry.reference(app))
                assertEquals(3, entry.facts(app).size)
                assertTrue(entry.facts(app).all { it.second.isNotBlank() })
                assertEquals(R.string.print_story_material, entry.facts(app).first().first)
                assertTrue(entry.speed.isEmpty() && entry.code.isEmpty())
            }
            assertEquals("RA-4", records.getValue("kodak_portra_endura").process)
            assertEquals("ECP-2D", records.getValue("kodak_2393").process)
            assertEquals(R.string.film_story_developer to "D-97", records.getValue("kodak_2302").facts(app)[1])
            assertEquals("B&W", records.getValue("ilford_multigrade_iv_rc").process)
        }
    }

    @Test fun holdReleaseBrowseBackAndExplicitSelection() {
        resetAndroidViewModelFactoryForHostTest()
        // Observe frames during the hand-off, even when the host would finish all animations at once.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val app = RuntimeEnvironment.getApplication()
        L10n.choose(app, "zh")
        app.getSharedPreferences("local-session", 0).edit().clear().commit()
        app.getSharedPreferences("film-picker-ui", 0).edit().clear().commit()
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        // Simulate the launcher sending its task to the background instead of finishing it.
        var rootBacks = 0
        controller.get().onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { rootBacks++ }
        })
        controller.setup().use { host ->
            val a = host.get()
            val vm = MainActivity::class.java.getDeclaredMethod("getModel").apply { isAccessible = true }
                .invoke(a) as EditorViewModel
            @Suppress("UNCHECKED_CAST")
            val state = EditorViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
                .get(vm) as MutableStateFlow<EditorUiState>
            val operation = EditorViewModel::class.java.getDeclaredField("operationJob").apply { isAccessible = true }
            await { (operation.get(vm) as? Job)?.isCompleted == true }
            vm.localDetailEnabled = false
            (MainActivity::class.java.getDeclaredField("photo").apply { isAccessible = true }.get(a) as PhotoView)
                .disableDetail()
            vm.renderPreview = { src, _, _, _ -> src.copy(Bitmap.Config.ARGB_8888, false) }
            vm.detailPreviewEdge = { 96 }
            val original = EditorState(filmStock = "kodak_portra_400")
            val photo = android.graphics.BitmapFactory.decodeFile("src/test/resources/queue/public-source.jpg")!!
            state.value = EditorUiState(
                photo = PhotoSource(File(app.cacheDir, "film-story"), "fixture.jpg", "image/jpeg", 638, 480, 0),
                original = photo, rendered = photo.copy(Bitmap.Config.ARGB_8888, false),
                parameters = original, renderedParameters = original
            )
            val root = a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            fun find(tag: String) = root.findViewWithTag<View>(tag)
            fun get(tag: String) = checkNotNull(find(tag)) { "Missing $tag" }
            fun layout(w: Int = 360, h: Int = 800) {
                root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, w, h)
            }
            fun capture(name: String) {
                val out = System.getProperty("filmroom.filterReviewDir") ?: return
                val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(image))
                File(out).mkdirs()
                File(out, "story-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            fun touch(action: Int, x: Float, y: Float, start: Long) {
                val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
                try { root.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            val modal = "film-story-overlay"
            await { find("filmStock") != null }
            get("filmStock").performClick()
            await { find("film-selector") != null }
            layout()
            assertTrue(get("none").performLongClick())
            await { find(modal) != null }
            layout(); advance(850); layout()
            assertEquals("Filmroom Original", get(modal).accessibilityPaneTitle)
            assertEquals(View.GONE, get("film-story-info").visibility)
            assertEquals(original, state.value.parameters)
            capture("none")
            get("film-story-backdrop").performClick()
            advance(650); layout()
            assertNull(find(modal))
            val card = get("kodak_portra_400") as FilmStockCard
            val origin = IntArray(2)
            val container = IntArray(2)
            card.getLocationInWindow(origin)
            root.getLocationInWindow(container)
            val cx = (origin[0] - container[0] + card.width * .5f).coerceIn(10f, 332f)
            val cy = origin[1] - container[1] + card.height * .5f
            val start = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, cx, cy, start)
            advance(ViewConfiguration.getLongPressTimeout() + 120L)
            await { find(modal) != null }
            layout()
            touch(MotionEvent.ACTION_UP, cx, cy, start)
            advance(850); layout()
            assertEquals(original, state.value.parameters)
            assertEquals("Kodak Portra 400", get(modal).accessibilityPaneTitle)
            capture("portra")
            get("film-story-info").performClick()
            layout()
            assertEquals(View.VISIBLE, get("film-story-link").visibility)
            capture("source")
            for (action in listOf("prev", "next", "close")) assertNull(find("film-story-$action"))
            fun swipe(dx: Float, settleMs: Long = 480) {
                val time = SystemClock.uptimeMillis()
                touch(MotionEvent.ACTION_DOWN, 180f, 320f, time)
                touch(MotionEvent.ACTION_MOVE, 180f + dx * .45f, 320f, time)
                touch(MotionEvent.ACTION_MOVE, 180f + dx * .9f, 320f, time)
                touch(MotionEvent.ACTION_UP, 180f + dx, 320f, time)
                advance(settleMs); layout()
            }
            fun checkBrowseReturn(from: FilmStockCard, to: FilmStockCard, byBack: Boolean) {
                val prior = state.value.parameters
                val picker = find("film-stock-expanded")
                val viewport = to.parent.parent as View
                if (byBack) a.onBackPressedDispatcher.onBackPressed()
                else get("film-story-backdrop").performClick()
                advance(80); layout()
                assertNotNull(find(modal))
                assertEquals(View.VISIBLE, from.visibility)
                assertEquals("The flight must own the browsed tile", View.INVISIBLE, to.visibility)
                val pos = IntArray(2).also { to.getLocationInWindow(it) }
                val origin = IntArray(2).also { viewport.getLocationInWindow(it) }
                assertTrue(pos[0] >= origin[0] && pos[0] + to.width <= origin[0] + viewport.width)
                assertTrue(pos[1] >= origin[1] && pos[1] + to.height <= origin[1] + viewport.height)
                advance(550); layout()
                assertNull(find(modal))
                assertSame(picker, find("film-stock-expanded"))
                assertEquals(prior, state.value.parameters)
                assertTrue(get(if (find("strip:papers") != null) prior.paperStock else prior.filmStock).isSelected)
                assertEquals(View.VISIBLE, to.visibility)
                assertArrayEquals(pos, IntArray(2).also { to.getLocationInWindow(it) })
            }
            fun confirmAndCheckLanding(id: String) {
                val prior = state.value.parameters
                val print = find("strip:papers") != null
                get("film-story-apply").performClick()
                layout(); advance(80); layout()
                if (print) assertEquals(prior.selectPaper(id), state.value.parameters)
                else assertEquals(id, state.value.parameters.filmStock)
                assertNull(find("film-stock-expanded"))
                assertNotNull(find(modal))
                val target = get(id) as FilmStockCard
                val pos = IntArray(2).also { target.getLocationInWindow(it) }
                assertTrue(target.isSelected)
                assertEquals("Only the flying face should be visible", View.INVISIBLE, target.visibility)
                assertTrue(pos[0] >= 0 && pos[0] + target.width <= root.width)
                advance(550); layout()
                assertNull(find(modal))
                assertSame(target, get(id))
                assertEquals(View.VISIBLE, target.visibility)
                assertArrayEquals(pos, IntArray(2).also { target.getLocationInWindow(it) })
            }
            swipe(-30f)
            assertEquals("Kodak Portra 400", get(modal).accessibilityPaneTitle)
            swipe(-135f)
            val afterLeft = get(modal).accessibilityPaneTitle
            assertNotEquals("Kodak Portra 400", afterLeft)
            swipe(135f)
            assertEquals("Kodak Portra 400", get(modal).accessibilityPaneTitle)
            swipe(-135f)
            assertEquals(afterLeft, get(modal).accessibilityPaneTitle)
            advance(480); layout()
            assertNotEquals("Kodak Portra 400", get(modal).accessibilityPaneTitle)
            assertEquals(original, state.value.parameters)
            assertFalse((get("film-story-text") as TextView).text.isEmpty())
            layout(800, 360)
            capture("wide")
            layout()
            a.onBackPressedDispatcher.onBackPressed()
            advance(640); layout()
            assertNull(find(modal))
            assertEquals(View.VISIBLE, card.visibility)
            assertSame(card, get("kodak_portra_400"))
            assertEquals(original, state.value.parameters)

            assertEquals(0, rootBacks)
            a.onBackPressedDispatcher.onBackPressed()
            assertEquals(1, rootBacks)
            host.pause().stop().restart().start().resume()
            advance(400); layout()
            assertTrue(get("kodak_portra_400").performLongClick())
            await { find(modal) != null }
            layout(); advance(850)
            a.onBackPressedDispatcher.onBackPressed()
            assertEquals("Back must stay in the editor after task resume", 1, rootBacks)
            advance(650); layout()
            assertNull(find(modal))
            assertFalse(a.isFinishing)
            assertEquals(original, state.value.parameters)

            get("film-stock-expand").performClick()
            layout(); advance(520); layout()
            val grid = get("film-stock-grid") as ScrollView
            val deck = get("film-stock-deck") as ViewGroup
            val cine = get("cinestill_800t") as FilmStockCard
            grid.scrollTo(0, cine.top)
            val scroll = grid.scrollY
            assertTrue(cine.performLongClick())
            await { find(modal) != null }
            layout(); advance(800); layout()
            capture("cine")
            val tap = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, 180f, 220f, tap)
            touch(MotionEvent.ACTION_UP, 180f, 220f, tap)
            advance(600); layout()
            assertEquals("CineStill 800T", get(modal).accessibilityPaneTitle)
            val back = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, 180f, 735f, back)
            touch(MotionEvent.ACTION_UP, 180f, 735f, back)
            advance(650); layout()
            assertNull(find(modal))
            assertSame(grid, get("film-stock-grid"))
            assertEquals(scroll, grid.scrollY)
            assertEquals(original, state.value.parameters)
            assertTrue(cine.performLongClick())
            await { find(modal) != null }
            layout(); advance(850); layout()
            swipe(-130f, settleMs = 50)
            a.onBackPressedDispatcher.onBackPressed()
            advance(1000); layout()
            assertNull(find(modal))
            assertSame(grid, get("film-stock-grid"))
            assertEquals(scroll, grid.scrollY)
            assertEquals(1, rootBacks)
            assertEquals(original, state.value.parameters)
            // Wrap from the first card to a different row outside the viewport.
            grid.scrollTo(0, 0)
            val first = get("none") as FilmStockCard
            val last = (0 until deck.childCount).mapNotNull { deck.getChildAt(it) as? FilmStockCard }.last()
            assertTrue(first.performLongClick())
            await { find(modal) != null }
            layout(); advance(850); layout()
            swipe(130f)
            checkBrowseReturn(first, last, byBack = true)
            assertTrue(grid.scrollY > 0)
            assertEquals(1, rootBacks)
            grid.scrollTo(0, scroll)
            get("film-stock-group-by-style").performClick()
            layout(); advance(500); layout()
            val pos = deck.indexOfChild(cine)
            val next = (pos + 1 until deck.childCount).map { deck.getChildAt(it) }
                .filterIsInstance<FilmStockCard>().first { it.stockId != "none" }
            grid.scrollTo(0, cine.top)
            assertTrue(cine.performLongClick())
            layout(); advance(850); layout()
            swipe(-130f)
            assertEquals(original, state.value.parameters)
            confirmAndCheckLanding(next.stockId)
            get("film-stock-expand").performClick()
            layout(); advance(520); layout()
            assertTrue(get("none").performLongClick())
            await { find(modal) != null }
            layout(); advance(850); layout()
            assertEquals("Filmroom Original", get(modal).accessibilityPaneTitle)
            assertEquals(next.stockId, state.value.parameters.filmStock)
            confirmAndCheckLanding("none")

            // Reproduce a destination three swipes beyond the opening tile.
            get("kodak_ektar_100").performClick()
            advance(500); layout()
            assertTrue(get("kodak_ektar_100").performLongClick())
            await { find(modal) != null }
            layout(); advance(850); layout()
            repeat(3) { swipe(-130f) }
            assertEquals("Kodak Portra 160", get(modal).accessibilityPaneTitle)
            val ektar = get("kodak_ektar_100") as FilmStockCard
            val portra = get("kodak_portra_160") as FilmStockCard
            checkBrowseReturn(ektar, portra, byBack = false)
            assertTrue(ektar.isSelected)
            assertFalse(portra.isSelected)
            // Explicit selection is a separate path and still commits Portra.
            (ektar.parent.parent as android.widget.HorizontalScrollView).scrollTo(ektar.left, 0)
            assertTrue(ektar.performLongClick())
            await { find(modal) != null }
            layout(); advance(850); layout()
            repeat(3) { swipe(-130f) }
            confirmAndCheckLanding("kodak_portra_160")
            assertFalse(get("kodak_ektar_100").isSelected)

            // Stay in the same activity: the two "none" pages must never share a lookup or action.
            get("print").performClick()
            await { find("strip:papers") != null }
            // The previously chosen film determines the default paper. Set a known starting point.
            get("kodak_portra_endura").performClick()
            await { state.value.parameters.paperStock == "kodak_portra_endura" && state.value.canExport }
            layout(); advance(450); layout()
            val selected = get(state.value.parameters.paperStock) as FilmStockCard
            val prints = FilmStory.load(a.assets, "zh", StoryDeck.PRINT)
            fun read(tile: FilmStockCard) {
                assertTrue(tile.performLongClick())
                await { find(modal) != null }
                layout(); advance(850); layout()
                assertEquals(prints.getValue(tile.stockId).name, get(modal).accessibilityPaneTitle)
            }
            read(selected)
            capture("print")
            get("film-story-info").performClick()
            layout()
            assertEquals(prints.getValue(selected.stockId).doc, (get("film-story-text") as TextView).text)
            assertEquals(View.VISIBLE, get("film-story-link").visibility)
            repeat(3) { swipe(-130f) }
            val destination = get("kodak_2302") as FilmStockCard
            assertEquals(prints.getValue(destination.stockId).name, get(modal).accessibilityPaneTitle)
            checkBrowseReturn(selected, destination, byBack = true)
            assertEquals(1, rootBacks)
            read(destination)
            swipe(-130f)
            assertEquals("Ilford Multigrade IV RC", get(modal).accessibilityPaneTitle)
            confirmAndCheckLanding("ilford_multigrade_iv_rc")
            read(get("ilford_multigrade_iv_rc") as FilmStockCard)
            swipe(-130f)
            assertEquals("Filmroom No Print", get(modal).accessibilityPaneTitle)
            capture("print-none")
            confirmAndCheckLanding("none")
            read(get("none") as FilmStockCard)
            assertEquals(View.GONE, get("film-story-info").visibility)
            swipe(-130f)
            checkBrowseReturn(get("none") as FilmStockCard, get("fujifilm_crystal_archive_typeii") as FilmStockCard,
                byBack = false)
            assertEquals("none", state.value.parameters.paperStock)
            assertEquals("kodak_portra_160", state.value.parameters.filmStock)
            vm.cancel()
        }
    }
}
