package dev.filmroom

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.widget.ImageView
import dev.filmroom.export.BatchTag
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportJobStore
import dev.filmroom.export.ExportQueue
import dev.filmroom.io.ExportFormat
import dev.filmroom.model.EditorState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class, qualifiers = "w390dp-h850dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatchGalleryTransitionHostTest {
    private fun awaitFrame(ready: () -> Boolean) = runBlocking {
        val main = shadowOf(Looper.getMainLooper())
        withTimeout(10_000L) {
            while (true) {
                main.idleFor(Duration.ofMillis(16))
                if (ready()) break
                delay(5)
            }
        }
    }

    @Test fun galleryTransitionKeepsVisibleBatchImagesUntilStopAndReloadsOnReturn() {
        resetAndroidViewModelFactoryForHostTest()
        val app = RuntimeEnvironment.getApplication()
        dev.filmroom.i18n.L10n.choose(app, "zh")
        val singleton = ExportQueue::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previous = singleton.get(null)
        singleton.set(null, null)
        try {
            // Seed the real collector before launch. A manual render could race an empty queue.
            val batch = ExportJobStore.newId()
            val jobs = runBlocking(Dispatchers.IO) {
                val store = ExportQueue.get(app).store
                List(2) { i ->
                    val job = ExportJob(
                        ExportJobStore.newId(), 100L + i, EditorState(), 640, 480, ExportFormat.JPEG, 95,
                        state = ExportJobState.COMPLETED, completionViewed = true,
                        mediaUri = "content://media/external/images/media/${i + 1}", batch = BatchTag(batch, i, 2)
                    )
                    store.update(job)
                    val preview = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
                    preview.eraseColor(if (i == 0) Color.RED else Color.BLUE)
                    store.directory(job.id).resolve("final-preview.jpg").outputStream().use {
                        check(preview.compress(Bitmap.CompressFormat.JPEG, 95, it))
                    }
                    preview.recycle()
                    job
                }
            }
            val intent = Intent(app, ExportQueueActivity::class.java)
                .putExtra(ExportQueueActivity.EXTRA_JOB_ID, jobs.first().id)
            Robolectric.buildActivity(ExportQueueActivity::class.java, intent).setup().use { controller ->
                val activity = controller.get()
                val root = activity.window.decorView
                val tags = jobs.map { "batch-tile:${it.id}" }
                fun tile(tag: String) = root.findViewWithTag<BatchQueueTile>(tag)
                fun image(tile: BatchQueueTile) = tile.getChildAt(0) as ImageView
                fun awaitPreviews() = awaitFrame {
                    tags.all { tag ->
                        val view = tile(tag) ?: return@all false
                        val bitmap = (image(view).drawable as? BitmapDrawable)?.bitmap ?: return@all false
                        view.isShown && view.getGlobalVisibleRect(Rect()) && !bitmap.isRecycled &&
                            bitmap.width == 64 && bitmap.height == 48
                    }
                }
                awaitPreviews()
                jobs.forEach { job ->
                    assertFalse("expanded batch should not duplicate cover ${job.id}",
                        tile("batch-cover:${job.id}")?.isShown == true)
                }
                val visible = tags.map { tag -> requireNotNull(tile(tag)) }
                val drawn = visible.map { requireNotNull(image(it).drawable) }
                assertTrue(requireNotNull(tile("batch-tile:${jobs.first().id}")).performClick())
                val opened = shadowOf(activity).nextStartedActivity
                assertEquals(Intent.ACTION_VIEW, opened.action)
                assertEquals(jobs.first().mediaUri, opened.dataString)

                controller.pause()
                visible.forEachIndexed { i, view ->
                    assertSame("pause cleared ${view.tag}", drawn[i], image(view).drawable)
                    // Layout/scroll callbacks may still run while the gallery slides in.
                    view.updateVisibility()
                    assertSame("paused update cleared ${view.tag}", drawn[i], image(view).drawable)
                }
                controller.stop()
                visible.forEach { assertNull("stop retained ${it.tag}", image(it).drawable) }
                controller.restart().start().resume()
                awaitPreviews()
            }
        } finally {
            singleton.set(null, previous)
        }
    }
}
