package dev.filmroom.effects

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the real preview and result controls without starting an encoder or publishing media. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], application = Application::class, qualifiers = "w360dp-h780dp-mdpi")
class InlineExportActivityHostTest {
    private val main = StandardTestDispatcher()
    private val type = PhotoEffectActivity::class.java
    private val boolean = Boolean::class.javaPrimitiveType!!

    @Before fun setup() {
        Dispatchers.setMain(main)
        L10n.choose(RuntimeEnvironment.getApplication(), "zh")
    }

    @After fun cleanup() {
        Dispatchers.resetMain()
    }

    private fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    private fun method(name: String, vararg args: Class<*>) =
        type.getDeclaredMethod(name, *args).apply { isAccessible = true }

    private fun views(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    @Test fun videoSuccessRestoresPreviewAndOpensTheSavedMedia() = exercise(live = false, saved = true)
    @Test fun liveSuccessRestoresPreviewAndOpensTheSavedMedia() = exercise(live = true, saved = true)
    @Test fun cancellingLiveExportRestoresPreviewWithOnlyAStatusMessage() = exercise(live = true, cancel = true)
    @Test fun failedVideoRestoresPreviewAndCanStartAnotherExport() = exercise(live = false)

    private fun exercise(live: Boolean, saved: Boolean = false, cancel: Boolean = false) {
        val intent = Intent(RuntimeEnvironment.getApplication(), type)
            .putExtra(PhotoEffectActivity.KIND, EffectKind.OPTICAL_LEAK.name)
        Robolectric.buildActivity(type, intent).setup().use { host ->
            val activity = host.get()
            main.scheduler.runCurrent()
            activity.lifecycleScope.coroutineContext.cancelChildren()
            main.scheduler.runCurrent()
            // Unwind the missing-input screen too if its startup read completed before cancellation.
            method("clearPreview").invoke(activity)
            val original = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
            val edited = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
            field("source").set(activity, original)
            field("result").set(activity, edited)
            field("resultUri").set(activity, "content://photos/edited")
            method("setSourceMotionFile", File::class.java).invoke(activity, File(activity.cacheDir, "test-live.mp4"))
            method("setPageControls", boolean).invoke(activity, true)
            val status = field("status").get(activity) as TextView
            status.text = ""
            status.visibility = View.GONE
            val stage = field("stage").get(activity) as ViewGroup
            val controls = listOf("replayButton", "exportButton", "livePhotoButton", "liveOriginalAudioSwitch")
                .map { field(it).get(activity) as View }
            assertTrue(controls.all { it.isShown && it.isEnabled })
            val panel = method("beginProgress", boolean).invoke(activity, live) as MotionExportPanel
            assertSame(stage, panel.parent)
            assertTrue(panel.isShown)
            assertEquals(true, field("working").get(activity))
            assertTrue(controls.all { !it.isEnabled })
            val stop = panel.findViewWithTag<Button>("motion-export-cancel")
            assertTrue(stop.isEnabled && stop.isShown)
            if (cancel) {
                assertTrue(stop.performClick())
                assertFalse(stop.isEnabled)
                assertTrue((field("cancelled").get(activity) as AtomicBoolean).get())
                assertTrue(controls.all { !it.isEnabled })
            }
            val message = when {
                cancel -> "已取消导出"
                !saved -> "视频导出失败，请重试"
                live -> "Live Photo 已保存"
                else -> "视频已保存到相册"
            }
            status.text = message
            var opened = 0
            val open: (() -> Unit)? = if (saved) ({ opened++ }) else null
            method("showResult", MotionExportPanel::class.java, boolean, Function0::class.java)
                .invoke(activity, panel, live, open)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(750))
            main.scheduler.advanceTimeBy(750)
            main.scheduler.runCurrent()
            assertFalse(activity.isFinishing)
            assertNull(panel.parent)
            assertNull(field("exportPanel").get(activity))
            assertEquals(false, field("working").get(activity))
            assertTrue(controls.all { it.isShown && it.isEnabled })
            assertSame(original, field("source").get(activity))
            assertSame(edited, field("result").get(activity))
            assertFalse(original.isRecycled || edited.isRecycled)
            val visible = views(activity.window.decorView).filter { it.isShown }
            assertFalse(visible.any { it is MotionExportPanel })
            assertFalse(visible.filterIsInstance<Button>().any { it.text == L10n.text(R.string.review_finish) })
            val bar = field("resultBar").get(activity) as View
            assertSame(stage, bar.parent)
            val feedback = views(bar).filter { it.isShown }
            assertTrue(feedback.filterIsInstance<TextView>().any { it.text.contains(message) })
            assertEquals(0, opened)
            if (cancel) {
                assertTrue(feedback.none { it is Button })
            } else {
                val action = feedback.filterIsInstance<Button>().single()
                assertEquals("motion-result-action", action.tag)
                val expected = when {
                    !saved -> R.string.flow_retry
                    live -> R.string.review_play_live
                    else -> R.string.review_play_video
                }
                assertEquals(activity.getString(expected), action.text.toString())
                assertTrue(action.isEnabled && action.performClick())
                assertNull(bar.parent)
                if (saved) assertEquals(1, opened)
                else {
                    // The click must enter the existing export-size flow. Stop before I/O.
                    assertEquals(true, field("exportChecking").get(activity))
                    activity.lifecycleScope.coroutineContext.cancelChildren()
                }
            }
        }
        main.scheduler.runCurrent()
    }
}
