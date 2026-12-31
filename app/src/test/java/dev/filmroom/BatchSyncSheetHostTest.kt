package dev.filmroom

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29], application=Application::class, qualifiers="w393dp-h852dp-mdpi")
class BatchSyncSheetHostTest {
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(420, TimeUnit.MILLISECONDS)

    private class Sheet(val dialog: Dialog, val submissions: List<Map<String,EditorState>>) {
        private val root = dialog.window!!.decorView
        fun view(tag: String): View = checkNotNull(root.findViewWithTag<View>("batch-sync-$tag")) { tag }
        fun tap(tag: String) {
            val item = view(tag)
            assertTrue("Enabled: $tag", item.isEnabled)
            assertTrue("Click: $tag", item.performClick())
        }
        fun list(tag: String) = view(tag) as ScrollView
    }

    private fun withSheet(extra: Int = 0, block: Sheet.() -> Unit) {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val calls = mutableListOf<Map<String, EditorState>>()
            fun photo(name: String, state: EditorState = EditorState()) = BatchPhoto(name,
                PhotoSource(File(activity.cacheDir, name), name, "image/jpeg", 800, 1200, 1), state, null, false)
            val photos = listOf(photo("A", EditorState(filmExposure = 1.0f, grain = 1.4f)),
                photo("B", EditorState(warmth = .35f)), photo("C")) + List(extra) { photo("extra$it") }
            showBatchSync(activity, photos, "A") { calls.add(it) }
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            try {
                settle()
                Sheet(dialog, calls).block()
            } finally {
                dialog.dismiss()
                settle()
            }
        }
    }

    @Test fun sameWindowAndStableRowsDiscardTemporarySelectionThenApplyOnce() = withSheet {
        assertTrue(view("target:B").isSelected)
        tap("target:C")
        tap("choose")
        settle()
        assertSame(dialog, ShadowDialog.getLatestDialog())
        assertTrue(view("details").isShown)
        tap("expand:1")
        tap("clear")
        assertFalse(view("done").isEnabled)
        val field = view("field:filmExposure")
        tap("field:filmExposure")
        assertTrue(field.isSelected)
        assertSame(field, view("field:filmExposure"))
        assertFalse(view("field:brightness").isSelected)
        tap("done")
        settle()
        assertTrue(view("photos").isShown)
        assertFalse(view("target:C").isSelected)
        tap("choose")
        settle()
        assertSame(field, view("field:filmExposure"))
        assertTrue(field.isSelected)
        tap("group:1")
        assertTrue(view("field:brightness").isSelected)
        tap("back")
        settle()
        assertTrue(submissions.isEmpty())
        tap("apply")
        assertEquals(listOf(mapOf("B" to EditorState(warmth = .35f, filmExposure = 1.0f))), submissions)
        assertFalse(dialog.isShowing)
    }

    @Test fun shortPhotoListCanLiftAndBackFromDetailsDoesNotSubmit() = withSheet {
        val list = list("targets")
        val gap = list.getChildAt(0).paddingTop
        assertTrue(gap > 0)
        assertEquals(0,list.scrollY)
        tap("handle")
        settle()
        assertEquals(gap,list.scrollY)
        tap("choose")
        settle()
        assertEquals(gap,list("fields").scrollY)
        tap("clear")
        tap("detail-handle")
        settle()
        assertEquals(0,list("fields").scrollY)
        dialog.cancel()
        settle()
        assertTrue(dialog.isShowing)
        assertTrue(view("photos").isShown)
        assertTrue(view("apply").isEnabled)
        tap("toggle-targets")
        assertFalse(view("apply").isEnabled)
        tap("cancel")
        assertFalse(dialog.isShowing)
        assertTrue(submissions.isEmpty())
    }

    @Test fun bothPagesScrollIndependentlyAndEveryFieldHasARealControl() = withSheet(30) {
        val first = list("targets")
        val second = list("fields")
        val gap = first.getChildAt(0).paddingTop
        first.scrollTo(0, gap + 70)
        assertEquals(gap + 70, first.scrollY)
        tap("choose")
        settle()
        assertEquals(gap, second.scrollY)
        BatchSync.groups.indices.forEach { tap("expand:$it") }
        settle()
        BatchSync.fields.keys.forEach { assertTrue(it,view("field:$it").isSelected) }
        second.scrollTo(0, gap + 130)
        tap("done")
        settle()
        assertEquals(gap + 70, first.scrollY)
        tap("choose")
        settle()
        assertEquals(gap + 130, second.scrollY)
        assertTrue(submissions.isEmpty())
    }
}
