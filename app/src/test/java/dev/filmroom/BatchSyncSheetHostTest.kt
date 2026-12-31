package dev.filmroom

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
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

    @Suppress("DEPRECATION")
    @Test @Config(sdk = [29, 35])
    fun dialogOwnsTransparentSystemBarsWithLightIcons() = withSheet {
        val win = requireNotNull(dialog.window)
        val flags = win.attributes.flags
        assertTrue(flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS != 0)
        assertEquals(0, flags and (WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION or
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS))
        assertEquals(Color.TRANSPARENT, win.navigationBarColor)
        assertEquals(Color.TRANSPARENT, win.navigationBarDividerColor)
        assertEquals(Color.TRANSPARENT, win.statusBarColor)
        assertFalse(win.isNavigationBarContrastEnforced)
        assertFalse(win.isStatusBarContrastEnforced)
        val bars = WindowCompat.getInsetsController(win, win.decorView)
        assertFalse(bars.isAppearanceLightNavigationBars)
        assertFalse(bars.isAppearanceLightStatusBars)
    }

    @Test @Config(sdk = [35])
    fun phoneSheetPaintsUnderBothBarsWithoutMovingControlsIntoThem() = checkSafeArea(0, 0, 26)

    @Test @Config(sdk = [35], qualifiers = "w840dp-h680dp-land-mdpi")
    fun wideSheetReservesSideAndTaskbarInsetsOnBothPages() = checkSafeArea(18, 42, 56)

    private fun checkSafeArea(left: Int, right: Int, bottom: Int) = withSheet {
        val sheet = view("sheet") as BatchSyncMotion
        val host = sheet.parent as View
        val top = 32
        fun applyInsets(nav: Int) {
            ViewCompat.dispatchApplyWindowInsets(host, WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, top, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(left, 0, right, nav))
                .build())
            settle()
        }
        fun checkPage(full: Boolean, details: Boolean, nav: Int) {
            assertEquals(0, sheet.top)
            assertEquals(host.height, sheet.bottom)
            assertEquals(Color.rgb(36,36,36), (sheet.background as ColorDrawable).color)
            assertTrue(sheet.clipToOutline)
            val outline = Outline()
            requireNotNull(sheet.outlineProvider).getOutline(sheet, outline)
            val clip = Rect()
            assertTrue(outline.getRect(clip))
            if (full) assertEquals(0, clip.top) else assertTrue(clip.top > top)
            assertTrue(clip.bottom >= host.height)
            assertEquals(top, sheet.paddingTop)
            assertEquals(nav, sheet.paddingBottom)
            val page = view(if (details) "details" else "photos")
            assertTrue(page.isShown)
            assertEquals(left, page.left)
            assertEquals(host.width - right, page.right)
            fun bounds(tag: String) = view(tag).let { child ->
                Rect(0, 0, child.width, child.height).also { sheet.offsetDescendantRectToMyCoords(child, it) }
            }
            assertTrue(bounds(if (details) "detail-handle" else "handle").top >= top)
            assertTrue(bounds(if (details) "done" else "apply").bottom <= host.height - nav)
        }
        applyInsets(bottom)
        checkPage(false, false, bottom)
        tap("handle")
        settle()
        checkPage(true, false, bottom)
        tap("choose")
        settle()
        checkPage(true, true, bottom)
        applyInsets(48)
        checkPage(true, true, 48)
        tap("detail-handle")
        settle()
        checkPage(false, true, 48)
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

    @Test fun recreationRetainsCommittedSelectionUnfinishedDraftAndBothScrollOffsets() {
        resetAndroidViewModelFactoryForHostTest()
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val calls = mutableListOf<Map<String,EditorState>>()
            val photos = List(34) { i ->
                val name = "image$i"
                val params = if (i == 0) EditorState(filmExposure = 1.25f, grain = 1.7f, brightness = .4f) else EditorState()
                BatchPhoto(name, PhotoSource(File(controller.get().cacheDir, name), name, "image/jpeg",
                    1200,800,1), params, null, false)
            }
            val scope = BatchSyncScope(photos.first().id, photos.map { it.id }, 7L)
            fun holder() = ViewModelProvider(controller.get())[BatchSyncSession::class.java]
            fun open(restore: Boolean): Sheet {
                holder().open(controller.get(), photos, scope, restore) { calls.add(it) }
                settle()
                return Sheet(checkNotNull(ShadowDialog.getLatestDialog()), calls)
            }
            val retained = holder()
            val original = open(false)
            original.tap("target:image2")
            val grid = original.list("targets")
            val gap = grid.getChildAt(0).paddingTop
            grid.scrollTo(0, gap + 45)
            original.tap("choose")
            settle()
            original.tap("expand:1")
            original.tap("clear")
            original.tap("field:filmExposure")
            original.tap("done")
            settle()
            original.tap("choose")
            settle()
            original.tap("field:brightness")
            original.tap("expand:5")
            settle()
            original.list("fields").scrollTo(0, gap + 117)
            controller.recreate()
            settle()
            assertFalse(original.dialog.isShowing)
            assertSame(retained, holder())
            assertTrue(retained.active)
            val restored = open(true)
            assertNotSame(original.dialog, restored.dialog)
            assertTrue(restored.view("details").isShown)
            assertTrue(restored.view("field:brightness").isSelected)
            assertTrue(restored.view("field:filmExposure").isSelected)
            assertFalse(restored.view("field:contrast").isSelected)
            assertTrue(restored.view("expand:5").isSelected)
            val newGap = restored.list("fields").getChildAt(0).paddingTop
            assertEquals(newGap + 117, restored.list("fields").scrollY)
            restored.tap("back")
            settle()
            assertEquals(newGap + 45, restored.list("targets").scrollY)
            assertFalse(restored.view("target:image2").isSelected)
            restored.tap("apply")
            assertFalse(retained.active)
            assertFalse(calls.single().containsKey("image2"))
            assertEquals(32, calls.single().size)
            assertEquals(EditorState(filmExposure = 1.25f), calls.single().getValue("image3"))
            val next = open(false)
            next.tap("cancel")
            assertFalse(retained.active)
            assertEquals(1, calls.size)
        }
    }

    @Test fun restoredSelectionRejectsStaleRevision() {
        resetAndroidViewModelFactoryForHostTest()
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val photos = listOf("a","b").map { id ->
                BatchPhoto(id, PhotoSource(File(controller.get().cacheDir,id),id,"image/jpeg",400,600,1),
                    EditorState(),null,false)
            }
            val scope = BatchSyncScope("a", listOf("a","b"), 5)
            val session = ViewModelProvider(controller.get())[BatchSyncSession::class.java]
            session.open(controller.get(), photos, scope, false) { fail() }
            settle()
            val old = checkNotNull(ShadowDialog.getLatestDialog())
            controller.recreate()
            settle()
            session.open(controller.get(), photos, scope.copy(revision = 6), true) { fail() }
            assertFalse(session.active)
            assertFalse(old.isShowing)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
        }
    }
}
