package dev.filmroom

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.i18n.L10n
import dev.filmroom.model.FilmGuide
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

    @Test fun previousSessionAndSubsequentImportsNeverStartTheGuide() {
        val session = app.getSharedPreferences("local-session", 0)
        session.edit().putString("source", "old.jpg").commit()
        val guide = FilmGuide(app)
        session.edit().clear().commit()
        guide.imported()
        assertNull(guide.step)
        assertNull(FilmGuide(app).apply { imported() }.step)
    }

    @Test fun compactLongPressBeforeExpandingDoesNotTeachTheSameGestureTwice() {
        val guide = FilmGuide(app)
        guide.imported()
        guide.openedDetails()
        assertEquals(FilmGuide.Step.EXPAND, guide.step)
        guide.expanded()
        assertNull(guide.step)
        guide.imported()
        assertNull(guide.step)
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
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(image))
        File(dir, "guide-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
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
        // The host has no ARM engine. Supply the first processed frame after the real import.
        @Suppress("UNCHECKED_CAST")
        val flow = EditorViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
            .get(vm) as MutableStateFlow<EditorUiState>
        val s = flow.value
        flow.value = s.copy(engineUnavailable = null, rendered = s.original, renderedParameters = s.parameters)
        await { root().findViewWithTag<View>("film-guide-expand") != null }
        root().layoutEditor()
        return vm
    }

    @Test fun cancelledSwipeThenExpandAndHoldOpensDetailsWithoutSelecting() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
            val vm = host.get().importFirstPhoto()
            val before = vm.state.value.parameters
            val root = host.get().root()
            root.capture("expand")
            val selectorHeight = root.findViewWithTag<View>("film-selector").height
            vm.compare()
            advance()
            root.layoutEditor()
            assertEquals(selectorHeight, root.findViewWithTag<View>("film-selector").height)
            vm.compare()
            advance()
            val bar = root.findViewWithTag<View>("film-guide-expand")
            val location = IntArray(2)
            bar.getLocationInWindow(location)
            fun drag(distance: Float, end: Int) {
                val start = SystemClock.uptimeMillis()
                fun send(action: Int, up: Float) {
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                        120f, location[1] + bar.height / 2f - up, 0)
                    try { root.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0f)
                send(MotionEvent.ACTION_MOVE, 16f)
                send(MotionEvent.ACTION_MOVE, distance)
                send(end, distance)
                advance(550)
                root.layoutEditor()
            }
            drag(35f, MotionEvent.ACTION_CANCEL)
            assertTrue(bar.isShown)
            assertEquals(FilmGuide.Step.EXPAND, vm.filmGuide.step)
            drag(175f, MotionEvent.ACTION_UP)
            val picker = checkNotNull(root.findViewWithTag<View>("film-stock-expanded"))
            val hint = checkNotNull(picker.findViewWithTag<View>("film-guide-details"))
            assertTrue(hint.isShown)
            assertTrue(hint.y + hint.height <= picker.findViewWithTag<View>("film-stock-grid").y)
            root.capture("details")
            assertTrue(picker.findViewWithTag<View>("kodak_portra_400").performLongClick())
            await { root.findViewWithTag<View>("film-story-overlay") != null }
            assertNull(vm.filmGuide.step)
            assertEquals(before, vm.state.value.parameters)
            advance(900)
            host.get().onBackPressedDispatcher.onBackPressed()
            advance(650)
            assertFalse(hint.isShown)
            assertNull(FilmGuide(app).apply { imported() }.step)
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-port-mdpi")
    fun largeTextSkipEndsBothSteps() {
        RuntimeEnvironment.setFontScale(1.6f)
        try {
            L10n.choose(app, "ja")
            Robolectric.buildActivity(MainActivity::class.java).setup().use { host ->
                val vm = host.get().importFirstPhoto()
                val root = host.get().root()
                root.capture("large")
                val hint = root.findViewWithTag<View>("film-guide-expand")
                assertTrue(hint.getGlobalVisibleRect(android.graphics.Rect()))
                assertTrue(hint.findViewWithTag<View>("film-guide-dismiss").performClick())
                assertNull(vm.filmGuide.step)
                assertNull(root.findViewWithTag<View>("film-guide-expand"))
                root.findViewWithTag<View>("film-stock-expand").performClick()
                advance(550)
                assertNull(root.findViewWithTag<View>("film-guide-details"))
                assertNull(FilmGuide(app).apply { imported() }.step)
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
            host.get().root().capture("wide")
            host.get().root().findViewWithTag<View>("film-stock-expand").performClick()
            advance(600)
            assertEquals(FilmGuide.Step.DETAILS, vm.filmGuide.step)
            host.recreate()
            val root = host.get().root()
            root.layoutEditor()
            await { root.findViewWithTag<View>("film-stock-expanded")?.findViewWithTag<View>("film-guide-details")?.isShown == true }
            root.layoutEditor()
            root.capture("wide-details")
            val picker = root.findViewWithTag<View>("film-stock-expanded")
            picker.findViewWithTag<View>("film-guide-dismiss").performClick()
            assertNull(vm.filmGuide.step)
            host.get().onBackPressedDispatcher.onBackPressed()
            advance(600)
            assertNull(root.findViewWithTag<View>("film-guide-expand"))
            assertNull(root.findViewWithTag<View>("film-guide-details"))
        }
    }
}
