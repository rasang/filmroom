package dev.filmroom

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.i18n.L10n
import dev.filmroom.model.EditorPreferences
import dev.filmroom.model.FilmGuide
import dev.filmroom.ui.FilmPickerOverlay
import dev.filmroom.ui.FilmStockCard
import dev.filmroom.ui.FilmStoryCard
import dev.filmroom.ui.FilmStoryOverlay
import dev.filmroom.update.UpdateCooldown
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Before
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
@Config(sdk = [29], application = FilmroomApplication::class, qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmGuideHostTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        resetAndroidViewModelFactoryForHostTest()
        shadowOf(app).denyPermissions(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
        org.robolectric.shadows.ShadowStatFs.registerStats(app.filesDir.path,4096,1_000_000,1_000_000)
        L10n.choose(app, "zh")
        for (key in listOf("local-session", "film-picker-ui")) app.getSharedPreferences(key, 0).edit().clear().commit()
        UpdateCooldown(app.getSharedPreferences("update_auto_cooldown", 0))
            .claim(System.currentTimeMillis(), SystemClock.elapsedRealtime(), -1)
    }

    @Test fun upgradeWithoutRestoreWaitsForTheNextSuccessfulImport() {
        app.getSharedPreferences("local-session", 0).edit().putString("source", "old.jpg").commit()
        app.getSharedPreferences("film-picker-ui", 0).edit().putBoolean("first-photo-imported", true).commit()
        val prefs = EditorPreferences(app)
        val oldRestore = prefs.restoreLastPhoto
        prefs.restoreLastPhoto = false
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val vm = host.get().importFirstPhoto()
                val root = host.get().root()
                root.overlay("film-guide-expand")
                root.tap(root.required("guide-dismiss"))
                assertNull(vm.filmGuide.step)
            }
            assertNull(FilmGuide(app).apply { startOnce() }.step)
        } finally {
            prefs.restoreLastPhoto = oldRestore
        }
    }

    @Test fun upgradeShowsGuideOnRestoredPhotoOnceEvenWithLegacyImportFlag() {
        val key = Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            host.get().importFirstPhoto().state.value.photo!!.cacheKey
        }
        // Previous builds wrote this flag for any saved session, even without displaying the guide.
        app.getSharedPreferences("film-picker-ui", 0).edit().clear().putBoolean("first-photo-imported", true).commit()
        val prefs = EditorPreferences(app)
        val oldRestore = prefs.restoreLastPhoto
        prefs.restoreLastPhoto = true
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val vm = ViewModelProvider(host.get())[EditorViewModel::class.java]
                vm.localDetailEnabled = false
                val root = host.get().root()
                await { vm.state.value.photo != null && vm.state.value.busy == null }
                assertEquals(key, vm.state.value.photo!!.cacheKey)
                assertNull(root.findViewWithTag<View>("film-guide-expand"))
                vm.supplyPreview()
                await { root.findViewWithTag<View>("film-guide-expand") != null }
                root.layoutEditor()
                root.overlay("film-guide-expand")
                root.tap(root.required("guide-dismiss"))
                assertNull(vm.filmGuide.step)
                assertNull(root.findViewWithTag<View>("film-guide-expand"))
            }
            assertNull(FilmGuide(app).apply { startOnce() }.step)
        } finally {
            prefs.restoreLastPhoto = oldRestore
        }
    }

    private fun advance(ms: Long = 20) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun await(done: () -> Boolean) {
        repeat(1000) {
            advance()
            if (done()) return
            Thread.sleep(5)
        }
        fail("Editor did not reach the expected state")
    }

    private fun MainActivity.root() = findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
    private fun View.layoutEditor() {
        measure(View.MeasureSpec.makeMeasureSpec(resources.configuration.screenWidthDp, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(resources.configuration.screenHeightDp, View.MeasureSpec.EXACTLY))
        layout(0, 0, measuredWidth, measuredHeight)
    }

    private fun View.capture(name: String) {
        val dir = System.getProperty("filmroom.filterReviewDir") ?: return
        File(dir).mkdirs()
        viewTreeObserver.dispatchOnPreDraw()
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(image))
        File(dir, "mask-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    private fun MainActivity.importFirstPhoto(): EditorViewModel {
        val vm = ViewModelProvider(this)[EditorViewModel::class.java]
        val job = EditorViewModel::class.java.getDeclaredField("operationJob").apply { isAccessible = true }
        fun idle() = (job.get(vm) as? Job)?.isCompleted == true
        await { idle() }
        vm.localDetailEnabled = false
        val invalid = Uri.parse("content://media/picker/0/guide/media/1")
        shadowOf(app.contentResolver).registerInputStream(invalid, byteArrayOf(1, 2, 3).inputStream())
        vm.importPhoto(invalid)
        await { idle() }
        assertNull(vm.state.value.photo)
        assertNull(vm.filmGuide.step)
        assertNull(root().findViewWithTag<View>("film-guide-expand"))

        val uri = Uri.parse("content://guide/photo.png")
        val input = File(app.cacheDir, "first-photo.png")
        val source = android.graphics.BitmapFactory.decodeFile("src/test/resources/queue/public-source.jpg")
        input.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        source.recycle()
        shadowOf(app.contentResolver).registerInputStream(uri, input.inputStream())
        vm.importPhoto(uri)
        await { idle() }
        assertNotNull(vm.state.value.message, vm.state.value.photo)
        assertNull(root().findViewWithTag<View>("film-guide-expand"))
        vm.supplyPreview()
        await { root().findViewWithTag<View>("film-guide-expand") != null }
        root().layoutEditor()
        return vm
    }

    // The host has no ARM engine. Supply a frame only after a real import or session restore.
    private fun EditorViewModel.supplyPreview() {
        @Suppress("UNCHECKED_CAST")
        val flow = EditorViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
            .get(this) as MutableStateFlow<EditorUiState>
        val s = flow.value
        flow.value = s.copy(engineUnavailable = null, rendered = s.original, renderedParameters = s.parameters)
    }

    private fun ViewGroup.required(tag: String) = checkNotNull(findViewWithTag<View>(tag)) { "Missing $tag" }

    private fun ViewGroup.overlay(tag: String): View {
        val layer = required(tag)
        assertSame(this, layer.parent)
        assertTrue(layer.isShown)
        assertEquals(width, layer.width)
        assertEquals(height, layer.height)
        return layer
    }

    // Coordinates are relative to the editor host, including when the grid is already scrolled.
    private fun ViewGroup.visiblePart(view: View): Rect {
        val origin = Rect()
        check(getGlobalVisibleRect(origin))
        return Rect().apply {
            check(view.getGlobalVisibleRect(this)) { "Not visible: ${view.tag}" }
            offset(-origin.left, -origin.top)
        }
    }

    private fun ViewGroup.touch(start: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
        try { dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun ViewGroup.tap(view: View, hold: Boolean = false) {
        val r = visiblePart(view)
        val start = SystemClock.uptimeMillis()
        touch(start, MotionEvent.ACTION_DOWN, r.exactCenterX(), r.exactCenterY())
        advance(if (hold) ViewConfiguration.getLongPressTimeout() + 120L else 32L)
        touch(start, MotionEvent.ACTION_UP, r.exactCenterX(), r.exactCenterY())
        advance()
        layoutEditor()
    }

    private fun ViewGroup.swipe(
        target: View, dx: Float = 0f, dy: Float = 0f, cancel: Boolean = false,
        startX: Float = .5f, startY: Float = .5f
    ) {
        val r = visiblePart(target)
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, fraction: Float) {
            touch(start, action, r.left + r.width() * startX + dx * fraction, r.top + r.height() * startY + dy * fraction)
            advance(16)
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        send(MotionEvent.ACTION_MOVE, .45f)
        send(MotionEvent.ACTION_MOVE, .9f)
        send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, 1f)
        advance(550)
        layoutEditor()
    }

    private fun ViewGroup.openDetails(vm: EditorViewModel): FilmStoryOverlay {
        await { findViewWithTag<View>("film-guide-details")?.isShown == true }
        layoutEditor()
        overlay("film-guide-details")
        assertEquals(FilmGuide.Step.DETAILS, vm.filmGuide.step)
        val grid = required("film-stock-grid")
        val deck = required("film-stock-deck") as ViewGroup
        val card = (0 until deck.childCount).mapNotNull { deck.getChildAt(it) as? FilmStockCard }
            .first { it.stockId != "none" && !it.isSelected && it.top >= grid.scrollY && it.bottom <= grid.scrollY + grid.height }
        val before = vm.state.value.parameters
        tap(required("film-stock-expand"))
        advance(350)
        assertTrue(required("film-stock-expanded").isShown)
        overlay("film-guide-details")
        tap(card)
        assertNull(findViewWithTag<View>("film-story-overlay"))
        assertTrue(required("film-guide-details").isShown)
        assertEquals(before, vm.state.value.parameters)
        tap(card, hold = true)
        await { findViewWithTag<View>("film-story-overlay") != null }
        layoutEditor()
        advance(900)
        await { findViewWithTag<View>("film-guide-browse")?.isShown == true }
        layoutEditor()
        overlay("film-guide-browse")
        assertEquals(FilmGuide.Step.BROWSE, vm.filmGuide.step)
        assertEquals(before, vm.state.value.parameters)
        return required("film-story-overlay") as FilmStoryOverlay
    }

    private fun FilmStoryOverlay.shownCards() = (0 until childCount)
        .map { getChildAt(it) }.filterIsInstance<FilmStoryCard>().filter { it.isShown }

    private fun FilmStoryOverlay.awaitShiftedPreview() = await {
        viewTreeObserver.dispatchOnPreDraw()
        visibleCard.translationX < -42f
    }

    private fun MainActivity.preparedCard() =
        MainActivity::class.java.getDeclaredField("preparedStory").apply { isAccessible = true }
            .get(this) as? FilmStoryOverlay

    @Test fun backDuringTheOpeningFlipDoesNotLeaveAPendingGuide() {
        // Run individual frames so the opening flip cannot finish in the same turn as the hold.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val vm = host.get().importFirstPhoto()
            val root = host.get().root()
            root.tap(root.required("film-stock-expand"))
            await { vm.filmGuide.step == FilmGuide.Step.DETAILS }
            root.layoutEditor()
            val picker = root.required("film-stock-expanded") as FilmPickerOverlay
            val departing = root.required("film-guide-details")
            val tile = picker.firstVisibleRow().first()
            val r = root.visiblePart(tile)
            val start = SystemClock.uptimeMillis()
            root.touch(start, MotionEvent.ACTION_DOWN, r.exactCenterX(), r.exactCenterY())
            advance(ViewConfiguration.getLongPressTimeout() / 2L)
            val ready = requireNotNull(host.get().preparedCard())
            assertNull(ready.parent)
            assertTrue(ready.visibleCard.width > 0 && ready.visibleCard.height > 0)
            assertTrue(tile.isShown)
            advance(ViewConfiguration.getLongPressTimeout() / 2L + 120L)
            root.touch(start, MotionEvent.ACTION_UP, r.exactCenterX(), r.exactCenterY())
            root.layoutEditor()
            await { root.findViewWithTag<View>("film-story-overlay") != null }
            assertSame(ready, root.required("film-story-overlay"))
            assertNull(host.get().preparedCard())
            assertNull(root.findViewWithTag<View>("film-guide-browse"))
            host.get().onBackPressedDispatcher.onBackPressed()
            await { root.findViewWithTag<View>("film-story-overlay") == null }
            assertNull(vm.filmGuide.step)
            assertTrue(picker.isShown)
            assertNull(departing.parent)
            assertNull(root.findViewWithTag<View>("film-guide-details"))
        }
    }

    @Test fun cancellingAHoldRestoresTheTouchedTileWithoutOpeningOrSelectingIt() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val vm = host.get().importFirstPhoto()
            val root = host.get().root()
            root.tap(root.required("film-stock-expand"))
            await { vm.filmGuide.step == FilmGuide.Step.DETAILS }
            root.layoutEditor()
            val row = (root.required("film-stock-expanded") as FilmPickerOverlay).firstVisibleRow()
            val card = row.first()
            val before = vm.state.value.parameters
            val r = root.visiblePart(card)
            val start = SystemClock.uptimeMillis()
            root.touch(start, MotionEvent.ACTION_DOWN, r.exactCenterX(), r.exactCenterY())
            advance(35)
            root.viewTreeObserver.dispatchOnPreDraw()
            assertTrue(card.scaleX > .95f && card.scaleX < 1f)
            advance(ViewConfiguration.getLongPressTimeout() / 2L - 35)
            root.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(.95f, card.scaleX, .01f)
            assertEquals(card.scaleX, card.scaleY, .001f)
            assertTrue(row.drop(1).all { it.scaleX == 1f && it.scaleY == 1f })
            // The finger is still down, even in the last 80 ms before a long click.
            advance(ViewConfiguration.getLongPressTimeout() / 2L - 20)
            root.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(.95f, card.scaleX, .001f)
            assertNotNull(host.get().preparedCard())
            root.touch(start, MotionEvent.ACTION_CANCEL, r.exactCenterX(), r.exactCenterY())
            assertNull(host.get().preparedCard())
            advance(50)
            root.viewTreeObserver.dispatchOnPreDraw()
            assertTrue(card.scaleX > .95f && card.scaleX < 1f)
            advance(100)
            root.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(1f, card.scaleX, 0f)
            assertEquals(1f, card.scaleY, 0f)
            advance(ViewConfiguration.getLongPressTimeout().toLong())
            assertNull(root.findViewWithTag<View>("film-story-overlay"))
            assertEquals(FilmGuide.Step.DETAILS, vm.filmGuide.step)
            assertEquals(before, vm.state.value.parameters)
        }
    }

    @Test fun cancelledSwipeAndShortPressDoNotAdvanceAndBrowsingDoesNotSelect() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val vm = host.get().importFirstPhoto()
            val before = vm.state.value.parameters
            val root = host.get().root()
            root.overlay("film-guide-expand")
            advance(850)
            root.capture("expand")
            val strip = root.required("strip:films")
            val height = strip.height
            root.swipe(strip, dy = -175f, cancel = true)
            assertEquals(FilmGuide.Step.EXPAND, vm.filmGuide.step)
            root.overlay("film-guide-expand")
            assertNull(root.findViewWithTag<View>("film-stock-expanded"))
            assertEquals(height, root.required("strip:films").height)
            // Trace the demonstrated path from inside the strip, without starting on the button.
            root.swipe(root.required("strip:films"), dy = -82f, startX = .5f, startY = .72f)
            advance(500)
            root.capture("details")
            val story = root.openDetails(vm)
            advance(450)
            root.capture("browse")
            val title = story.accessibilityPaneTitle
            assertNotNull(title)
            root.swipe(story, dx = -22f)
            assertEquals(title, story.accessibilityPaneTitle)
            assertEquals(FilmGuide.Step.BROWSE, vm.filmGuide.step)
            root.overlay("film-guide-browse")
            root.swipe(story, dx = 115f, cancel = true)
            assertEquals(title, story.accessibilityPaneTitle)
            assertEquals(FilmGuide.Step.BROWSE, vm.filmGuide.step)
            // The caption below the card must not act like a second swipe surface.
            root.swipe(story, dx = -115f, startY = .92f)
            assertEquals(title, story.accessibilityPaneTitle)
            assertEquals(FilmGuide.Step.BROWSE, vm.filmGuide.step)
            root.swipe(story.visibleCard, dx = -42f, startX = .565f, startY = .325f)
            assertNotEquals(title, story.accessibilityPaneTitle)
            assertNull(vm.filmGuide.step)
            assertNull(root.findViewWithTag<View>("film-guide-browse"))
            assertEquals(listOf(story.visibleCard), story.shownCards())
            assertEquals(0f, story.visibleCard.translationX, 0f)
            root.swipe(story, dx = 115f)
            assertEquals(title, story.accessibilityPaneTitle)
            host.get().onBackPressedDispatcher.onBackPressed()
            advance(650)
            assertNull(root.findViewWithTag<View>("film-story-overlay"))
            assertNull(root.findViewWithTag<View>("film-guide-details"))
            assertEquals(before, vm.state.value.parameters)
            assertNull(FilmGuide(app).apply { startOnce() }.step)
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-port-mdpi")
    fun largeTextSkipEndsTheEntireGuide() {
        RuntimeEnvironment.setFontScale(1.6f)
        try {
            L10n.choose(app, "ja")
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val vm = host.get().importFirstPhoto()
                val root = host.get().root()
                root.capture("large")
                root.overlay("film-guide-expand")
                val selector = root.required("film-selector")
                await {
                    root.viewTreeObserver.dispatchOnPreDraw()
                    selector.translationY < -17f
                }
                root.tap(root.required("guide-dismiss"))
                advance(240)
                assertEquals(0f, selector.translationY, 0f)
                assertNull(vm.filmGuide.step)
                assertNull(root.findViewWithTag<View>("film-guide-expand"))
                root.required("film-stock-expand").performClick()
                advance(550)
                assertNull(root.findViewWithTag<View>("film-guide-details"))
                assertNull(FilmGuide(app).apply { startOnce() }.step)
            }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    fun landscapeButtonAndRecreationPreserveTheStepAndDismissal() {
        L10n.choose(app, "en")
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val vm = host.get().importFirstPhoto()
            val original = host.get().root()
            original.capture("wide")
            original.tap(original.required("film-stock-expand"))
            advance(600)
            assertEquals(FilmGuide.Step.DETAILS, vm.filmGuide.step)
            host.recreate()
            val root = host.get().root()
            root.layoutEditor()
            await { root.findViewWithTag<View>("film-guide-details")?.isShown == true }
            root.layoutEditor()
            root.overlay("film-guide-details")
            root.capture("wide-details")
            root.tap(root.required("guide-dismiss"))
            assertNull(vm.filmGuide.step)
            assertTrue(root.required("film-stock-expanded").isShown)
            host.get().onBackPressedDispatcher.onBackPressed()
            advance(600)
            assertNull(root.findViewWithTag<View>("film-guide-expand"))
            assertNull(root.findViewWithTag<View>("film-guide-details"))
        }
    }

    @Test(timeout = 120_000) fun rebuildingOnTheLastStepRestoresTheSameStoryAndRightSwipeFinishes() {
        val paused = ShadowChoreographer.isPaused()
        val delay = ShadowChoreographer.getFrameDelay()
        val clock = android.view.Choreographer.getInstance()
        val freeze = android.view.Choreographer.FrameCallback {
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            ShadowChoreographer.setPaused(true)
        }
        try {
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val vm = host.get().importFirstPhoto()
                val before = vm.state.value.parameters
                val original = host.get().root()
                original.tap(original.required("film-stock-expand"))
                advance(550)
                val title = original.openDetails(vm).accessibilityPaneTitle
                // Let recreate() attach the new window, then advance each frame
                // explicitly until teardown so a repeating animation cannot block idle().
                clock.postFrameCallback(freeze)
                host.recreate()
                val root = host.get().root()
                root.layoutEditor()
                await { root.findViewWithTag<View>("film-guide-browse")?.isShown == true }
                root.layoutEditor()
                val story = root.required("film-story-overlay") as FilmStoryOverlay
                assertEquals(title, story.accessibilityPaneTitle)
                // This sliver of the moving card is outside its original unshifted hit area.
                story.awaitShiftedPreview()
                root.capture("browse-shifted")
                root.swipe(story.visibleCard, dx = 48f, startX = .04f, startY = .36f)
                assertNotEquals(title, story.accessibilityPaneTitle)
                assertNull(vm.filmGuide.step)
                assertNull(root.findViewWithTag<View>("film-guide-browse"))
                assertEquals(before, vm.state.value.parameters)
            }
        } finally {
            clock.removeFrameCallback(freeze)
            ShadowChoreographer.setFrameDelay(delay)
            ShadowChoreographer.setPaused(paused)
        }
    }

    @Test fun skipOnLastStepLeavesTheStoryOpen() {
        L10n.choose(app, "ko")
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val vm = host.get().importFirstPhoto()
            val root = host.get().root()
            root.tap(root.required("film-stock-expand"))
            advance(550)
            val story = root.openDetails(vm)
            val title = story.accessibilityPaneTitle
            val before = vm.state.value.parameters
            await {
                root.viewTreeObserver.dispatchOnPreDraw()
                val adjacent = story.shownCards().filter { it !== story.visibleCard }
                story.visibleCard.translationX == 0f && adjacent.size == 2 &&
                    adjacent.all { it.x + it.width >= 14f && it.x <= story.width - 14f }
            }
            val neighbors = story.shownCards().filter { it !== story.visibleCard }
            val peeks = neighbors.map { root.visiblePart(it) }
            assertTrue(peeks.any { it.left == 0 })
            assertTrue(peeks.any { it.right == root.width })
            assertTrue(peeks.all { it.width() in 14..18 })
            // Skip mid-preview rather than only checking cleanup at rest.
            story.awaitShiftedPreview()
            root.tap(root.required("guide-dismiss"))
            assertNull(vm.filmGuide.step)
            assertNull(root.findViewWithTag<View>("film-guide-browse"))
            assertSame(story, root.required("film-story-overlay"))
            assertEquals(title, story.accessibilityPaneTitle)
            advance(240)
            assertEquals(listOf(story.visibleCard), story.shownCards())
            assertEquals(0f, story.visibleCard.translationX, 0f)
            assertEquals(before, vm.state.value.parameters)
            assertNull(FilmGuide(app).apply { startOnce() }.step)
        }
    }
}
