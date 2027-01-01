package dev.filmroom.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import dev.filmroom.engine.FilmPickerEngine
import dev.filmroom.engine.FilmPickerRefiner
import dev.filmroom.engine.PreviewMeteringResult
import dev.filmroom.engine.pickerParameters
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.CropSettings
import dev.filmroom.model.CompositionTransform
import dev.filmroom.model.EditorState
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class FilmPickerPreviewHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val portra = "kodak_portra_400"
    private val gold = "kodak_gold_200"
    private val bw = "kodak_doublex"
    private val slide = "fujifilm_provia_100f"
    private val editor = EditorState()
    private fun image(c: Int) = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(c) }
    private fun waitFor(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!done() && System.nanoTime() < deadline) {
            Thread.sleep(5)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        }
        assertTrue("picker result timed out", done())
    }

    private fun snapshot(
        params: EditorState = editor,
        original: Bitmap = image(0xff61503a.toInt()),
        current: Bitmap? = null,
        renderer: FilmPickerRefiner? = null,
    ) = FilmPickerPhoto(original, original.width, original.height, params, current, renderer) { id ->
        params.selectFilm(id, if (id == bw) "kodak_2302" else "kodak_portra_endura",
            if (id == slide) "direct" else "print", "kodak_portra_endura")
    }

    private fun meter(ev: Double) = PreviewMeteringResult(
        "revision", "mapping", "data", "owner", "matrix", 256, 128, ev
    )

    @Test fun cameraAndOutputEvAreAppliedOnOppositeSidesOfTheLut() {
        fun sample(p: EditorState, renderer: FilmPickerRefiner? = null): Int {
            val card = FilmStockCard(app, gold)
            val grid = FilmPickerPreviews(app.assets, snapshot(p, renderer = renderer))
            try {
                grid.show(listOf(card), 1)
                waitFor { card.thumbnail != null }
                return card.thumbnail!!.getPixel(60, 60)
            } finally { grid.close() }
        }
        val base = sample(editor)
        val exposed = sample(editor.copy(filmExposure = 1f))
        val brighter = sample(editor.copy(brightness = 1f))
        val expected = intArrayOf(base)
        PickerExposure(1.0).applyTo(expected)
        assertEquals(expected[0], brighter)
        assertTrue((brighter and 255) > (base and 255))
        assertNotEquals(base, exposed)
        assertNotEquals(brighter, exposed)
        val fake = object : FilmPickerRefiner {
            override fun meter(method: String) = if (method == "matrix") meter(-1.0) else null
            override suspend fun render(params: EditorState): Bitmap? = error("No idle admission")
            override fun interrupt() = Unit
        }
        assertEquals(base, sample(editor.copy(autoExposure = true, metering = "matrix", filmExposure = 1f), fake))
    }

    @Test fun lateMeterUpdatesAlreadyVisibleDraftsWithoutReplacingTheMainPhotoOrNeedingIdle() {
        val reading = kotlinx.coroutines.CompletableDeferred<PreviewMeteringResult>()
        val fake = object : FilmPickerRefiner {
            override fun meter(method: String) = if (reading.isCompleted) meter(-1.0) else null
            override suspend fun awaitMeter(method: String) = reading.await()
            override suspend fun render(params: EditorState): Bitmap = error("No idle admission")
            override fun interrupt() = Unit
        }
        val p = editor.copy(autoExposure = true, metering = "matrix", printExposureEv = -.5f)
        val cards = listOf(portra, gold, bw).map { FilmStockCard(app, it) }
        val grid = FilmPickerPreviews(app.assets, snapshot(p, current = image(0xff807060.toInt()), renderer = fake))
        try {
            grid.show(cards, cards.size)
            waitFor { cards.all { it.thumbnail != null } }
            val before = cards.map { it.thumbnail!! }
            reading.complete(meter(-1.0))
            waitFor { (1..2).all { cards[it].thumbnail != null && cards[it].thumbnail !== before[it] } }
            assertSame(before[0], cards[0].thumbnail)
            for (i in 1..2) assertNotEquals(before[i].getPixel(60, 60), cards[i].thumbnail!!.getPixel(60, 60))
        } finally { grid.close() }
    }

    @Test fun draftRespectsPaperExposureBeforeAnyIdleWorkAndDoesNotRegradeSlides() {
        val original = image(0xff818181.toInt())
        fun sample(ev: Float): List<Int> {
            val cards = listOf(gold, bw, slide).map { FilmStockCard(app, it) }
            val grid = FilmPickerPreviews(app.assets, snapshot(editor.copy(printExposureEv = ev), original))
            try {
                grid.show(cards, cards.size)
                waitFor { cards.all { it.thumbnail != null } }
                return cards.map { it.thumbnail!!.getPixel(96,96) and 255 }
            } finally { grid.close() }
        }
        val dark = sample(1f)
        val light = sample(-1f)
        assertTrue(dark[0] < light[0])
        assertTrue(dark[1] < light[1])
        assertEquals(light[2], dark[2])
    }

    @Test fun aCustomPaperCannotStarveOtherDraftsOrReceiveTheDefaultColor() {
        val params = editor.copy(printExposureEv = .5f)
        val original = image(0xffb45a33.toInt())
        val renderer = object : FilmPickerRefiner {
            override fun meter(method: String) = null
            override fun interrupt() = Unit
            override suspend fun render(params: EditorState) = image(0xff999999.toInt())
        }
        val photo = FilmPickerPhoto(original,48,32,params,refiner=renderer) { id ->
            params.copy(filmStock=id,paperStock=if(id==gold) "kodak_2302" else params.paperStock)
        }
        val cards = listOf(gold,portra).map { FilmStockCard(app, it) }
        val grid = FilmPickerPreviews(app.assets,photo)
        try {
            grid.show(cards, 2)
            waitFor { cards.all { it.thumbnail != null } }
            val silver = cards[0].thumbnail!!.getPixel(96,96)
            assertEquals(silver and 255, silver ushr 8 and 255)
            assertEquals(silver and 255, silver ushr 16 and 255)
            assertNotEquals(silver, cards[1].thumbnail!!.getPixel(96,96))
            assertFalse(cards[0].hasRefinedThumbnail)
            grid.refineVisible()
            waitFor { cards[0].hasRefinedThumbnail }
            assertEquals(0xff999999.toInt(),cards[0].thumbnail!!.getPixel(96,96))
        } finally { grid.close() }
    }

    @Test fun reducedSaturationNeverFlashesTheDefaultStockBeforeRefinementOrOnReopen() {
        val original = image(0xffcf4519.toInt())
        val main = image(0xff70514d.toInt())
        val result = 0xff594573.toInt()
        val cache = FilmPickerCache()
        val calls = CopyOnWriteArrayList<EditorState>()
        val renderer = object : FilmPickerRefiner {
            override fun meter(method: String) = null
            override fun interrupt() = Unit
            override suspend fun render(params: EditorState): Bitmap {
                calls.add(params)
                return image(result)
            }
        }
        fun open(p: EditorState, cards: List<FilmStockCard>): FilmPickerPreviews {
            val photo = FilmPickerPhoto(original, 48, 32, p, main, renderer, cache = cache) { id ->
                p.selectFilm(id, "kodak_portra_endura", "print", "kodak_portra_endura")
            }
            return FilmPickerPreviews(app.assets, photo).also { it.show(cards, cards.size) }
        }
        val p = editor.copy(saturation = .52f, brightness = -.18f)
        val selected = FilmStockCard(app, portra)
        val color = FilmStockCard(app, gold)
        val grid = open(p, listOf(selected, color))
        val exact: Bitmap
        val draft: Int
        try {
            waitFor { selected.thumbnail != null && color.thumbnail != null }
            assertFalse(color.hasRefinedThumbnail)
            draft = color.thumbnail!!.getPixel(60,60)
            assertNotEquals(main.getPixel(0,0), draft)
            assertNotEquals(original.getPixel(0,0), draft)
            assertTrue(calls.isEmpty())
            assertEquals(main.getPixel(0, 0), selected.thumbnail!!.getPixel(60, 60))
            grid.refineVisible()
            waitFor { color.hasRefinedThumbnail }
            exact = color.thumbnail!!
            assertEquals(result, exact.getPixel(60, 60))
            assertEquals(p.selectFilm(gold, "kodak_portra_endura", "print", "kodak_portra_endura"), calls.single())
        } finally { grid.close() }

        val restored = FilmStockCard(app, gold)
        val same = open(p, listOf(restored))
        try {
            waitFor { restored.hasRefinedThumbnail }
            assertSame(exact, restored.thumbnail)
            same.refineVisible()
            assertEquals(1, calls.size)
        } finally { same.close() }

        val changed = FilmStockCard(app, gold)
        val different = open(p.copy(saturation = .7f), listOf(changed))
        try {
            waitFor { changed.thumbnail != null }
            assertFalse(changed.hasRefinedThumbnail)
            assertNotSame(exact,changed.thumbnail)
            assertNotEquals(draft, changed.thumbnail!!.getPixel(60,60))
        } finally { different.close() }
    }

    @Test fun bothCubesRespectEffectiveDirWhileSilverAndOmittedFilmIgnoreColorSaturation() {
        fun checkDraft(p: EditorState, id: String): Int {
            val card = FilmStockCard(app, id)
            val grid = FilmPickerPreviews(app.assets, snapshot(p))
            try {
                grid.show(listOf(card), 1)
                waitFor { card.thumbnail != null }
                assertFalse(card.hasRefinedThumbnail)
                return card.thumbnail!!.getPixel(60,60)
            } finally { grid.close() }
        }
        val reduced = editor.copy(saturation = .52f)
        val printed = editor.copy(printExposureEv = .5f)
        assertNotEquals(checkDraft(printed, gold), checkDraft(reduced.copy(printExposureEv = .5f), gold))
        assertNotEquals(checkDraft(editor, slide), checkDraft(reduced, slide))
        assertEquals(checkDraft(editor, bw), checkDraft(reduced.copy(dirInterLayer = 0f), bw))
        assertEquals(checkDraft(editor, "none"), checkDraft(reduced.copy(dirAmount = 0f), "none"))
        assertEquals(checkDraft(editor, gold), checkDraft(editor.copy(saturation = .5f, dirAmount = 2f), gold))
        assertNotEquals(checkDraft(editor, gold), checkDraft(editor.copy(dirAmount = .5f), gold))
        checkDraft(editor.copy(dirSameLayer = .5f), bw)
        checkDraft(editor.copy(dirInterLayer = .5f), slide)
        checkDraft(editor.copy(dirDiffusionUm = 50f), gold)
        val direct=editor.selectOutputRoute("direct")
        assertNotEquals(checkDraft(editor,gold),checkDraft(direct,gold))
        assertNotEquals(checkDraft(direct,gold),checkDraft(direct.copy(paperStock="none"),gold))
        assertEquals(checkDraft(editor,slide),checkDraft(direct,slide))
    }

    @Test fun aLateMainFrameWinsAndOnlyReplacesTheSelectedCard() {
        val photo = snapshot()
        val cards = listOf(portra,gold).map { FilmStockCard(app,it) }
        val grid = FilmPickerPreviews(app.assets,photo)
        try {
            grid.show(cards,2)
            waitFor { cards.all { it.thumbnail != null } }
            val untouched = cards[1].thumbnail
            for (color in listOf(0xff123456.toInt(),0xff987654.toInt())) {
                val frame = image(color)
                assertTrue(photo.adopt(frame))
                grid.frameChanged()
                waitFor { cards[0].thumbnail?.getPixel(96,96)==color }
                assertFalse(photo.adopt(frame))
                assertSame(untouched,cards[1].thumbnail)
            }
        } finally { grid.close() }
    }

    @Test fun nativeUsesTheSelectedRecipeAndFullPhotoMeterWithoutPresentationOrGrain() {
        val params = editor.copy(brightness = .5f, filmExposure = -1f, contrast = 1.25f, warmth = .5f,
            saturation = .75f, autoExposure = true, metering = "matrix", printExposureEv = .25f,
            paperStock = "kodak_2393", grain = 1.8f, scanSharpenAmount = .5f, scanBlur = 1f,
            printYellow = 6f, paperGamma = 1.1f, halation = .4f, highlightBoostEv = 1f,
            diffusionFilter = "glimmerglass", scanBlackCorrection = true)
        val pick = snapshot(params)
        assertSame(params, pick.candidate(portra))
        assertEquals("kodak_2302", snapshot().candidate(bw).paperStock)
        assertEquals("direct", pick.candidate(slide).outputRoute)
        assertEquals("kodak_2393", pick.candidate(bw).paperStock)
        assertEquals("kodak_2393", pick.candidate("none").paperStock)
        val candidate = pick.candidate(gold)
        val fields = JSONObject(pickerParameters(candidate, meter(1.25), 192))
        val actual = JSONObject(candidate.json(includePresentation = false))
        for (key in actual.keys()) {
            if (key !in setOf("grainAmount", "scanSharpenAmount", "scanBlur", "useGpu"))
                assertEquals(key, actual.get(key), fields.get(key))
        }
        assertFalse(fields.getBoolean("useGpu"))
        assertEquals(0, fields.getInt("grainAmount"))
        assertEquals(0, fields.getInt("scanSharpenAmount"))
        assertEquals(0, fields.getInt("scanBlur"))
        assertFalse(fields.has("imprint") || fields.has("crop") || fields.has("filmBorder"))
        assertEquals(1.25, fields.getJSONObject("previewMetering").getDouble("ev"), 0.0)
        assertThrows(IllegalArgumentException::class.java) { pickerParameters(candidate, null, 192) }
        val direct = editor.copy(scanWhiteCorrection = true).selectOutputRoute("direct")
        val d = JSONObject(pickerParameters(snapshot(direct).candidate(gold), null, 192))
        assertFalse(d.getBoolean("scanWhiteCorrection"))
        assertFalse(d.has("previewMetering"))
    }

    @Test fun cacheReadRequiresTheSamePhotoRevisionAndMethod() = runBlocking {
        val file = File.createTempFile("test-meter", ".jpg", app.cacheDir)
        val photo = PhotoSource(file, "test.jpg", "image/jpeg", 48, 32, 0)
        val engine = FilmPickerEngine(app, photo, image(-1))
        assertNull(engine.meter("matrix"))
        val reading = meter(-1.0).copy(sourceRevision = photo.previewSourceRevision())
        photo.previewMetering.get("key", "matrix") { reading }
        assertSame(reading, engine.meter("matrix"))
        assertNull(engine.meter("average"))
        file.appendText("new input")
        assertNull(engine.meter("matrix"))
        photo.previewMetering.close()
        assertNull(engine.meter("matrix"))
    }

    @Test fun originalCropAppliesOnceAndDisplayedSelectionIsNeverGradedAgain() {
        val photo = image(0xff112233.toInt())
        val selected = image(0xffabc123.toInt())
        val params = editor.copy(brightness = -1f, filmExposure = 1f,
            crop = CropSettings.fromRect(CompositionTransform.Rect(.5, .0, .5, 1.0), 48, 32))
        val card = FilmStockCard(app, portra)
        val input = snapshot(params, photo, selected)
        val grid = FilmPickerPreviews(app.assets, input)
        try {
            grid.show(listOf(card), 1)
            waitFor { card.thumbnail != null }
            assertEquals(0xffabc123.toInt(), card.thumbnail!!.getPixel(96, 96))
            for (x in 24 until 48) for (y in 0 until 32) photo.setPixel(x, y, -1)
            val cropped = runBlocking { input.tile(photo, 32) }
            assertEquals(-1, cropped.getPixel(8, 16))
        } finally { grid.close() }
        assertNull(card.thumbnail)
        assertFalse(selected.isRecycled || photo.isRecycled)
    }

    @Test fun idleRendersVisibleOnlyAndLateNativeResultCannotOverwriteANewerViewport() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<String>()
        val cancelled = CountDownLatch(1)
        val result = 0xff22aa88.toInt()
        val fake = object : FilmPickerRefiner {
            override fun meter(method: String): PreviewMeteringResult? = null
            override suspend fun render(params: EditorState): Bitmap {
                check(Looper.myLooper() != Looper.getMainLooper())
                calls.add(params.filmStock)
                if (calls.size == 1) {
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return image(result)
            }
            override fun interrupt() { cancelled.countDown() }
        }
        val cards = listOf(portra, gold, bw, slide).map { FilmStockCard(app, it) }
        val grid = FilmPickerPreviews(app.assets, snapshot(renderer = fake))
        try {
            grid.show(cards, 2)
            waitFor { cards.all { it.thumbnail != null } }
            assertTrue(calls.isEmpty())
            val draft = cards.first().thumbnail
            grid.refineVisible()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            grid.show(cards.drop(2), 1)
            assertTrue(cancelled.await(1, TimeUnit.SECONDS))
            release.countDown()
            grid.refineVisible()
            waitFor { cards[2].thumbnail?.getPixel(30, 30) == result }
            assertNull(cards.first().thumbnail)
            assertEquals(listOf(portra, bw), calls)
            grid.show(cards, 1)
            assertSame(draft, cards.first().thumbnail)
            grid.show(cards.drop(2), 1)
            grid.refineVisible()
            assertEquals(listOf(portra, bw), calls)
        } finally { release.countDown(); grid.close() }
        assertTrue(cards.all { it.thumbnail == null })
    }
}
