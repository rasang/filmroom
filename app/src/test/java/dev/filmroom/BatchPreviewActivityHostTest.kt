package dev.filmroom

import android.app.Application
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.GridView
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.i18n.L10n
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditHistory
import dev.filmroom.model.EditorState
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.PhotoView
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

/** Exercise real Android measurement, gesture dispatch, ViewModel collection and button bindings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatchPreviewActivityHostTest {
    @Before fun setup() {
        resetAndroidViewModelFactoryForHostTest()
        val app = RuntimeEnvironment.getApplication()
        L10n.choose(app, "zh")
        app.getSharedPreferences("local-session",0).edit().clear().commit()
    }

    private fun field(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    private fun waitFor(ready: () -> Boolean) {
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            if (ready()) return
            Thread.sleep(3)
        }
        error("Preview did not settle")
    }

    @Test @Config(qualifiers = "w400dp-h820dp-port-mdpi")
    fun phoneMovesOnlyTheBottomPanel() = exercise(400, 820, false)

    @Test @Config(qualifiers = "w360dp-h400dp-port-mdpi")
    fun shortSplitWindowLeavesRoomForTheImageAndScrollsTheTools() = exercise(360, 400, false)

    @Test @Config(qualifiers = "w820dp-h660dp-land-mdpi")
    fun tabletMovesOnlyTheSidePanel() = exercise(820, 660, true)

    @Test @Config(qualifiers = "w360dp-h400dp-port-mdpi")
    fun compactSelectionOverlaysTheThumbnail() = exercise(360, 400, false, checkSelection = true)

    @Test @Config(qualifiers = "w820dp-h660dp-land-mdpi")
    fun wideSelectionOverlaysTheThumbnail() = exercise(820, 660, true, checkSelection = true)

    @Test @Config(qualifiers = "w320dp-h680dp-port-mdpi")
    fun longPressTargetsOnlyTheHeldThumbnail() = exercise(320, 680, false, checkMenu = true)

    @Test @Config(qualifiers = "w820dp-h660dp-land-mdpi")
    fun widePaneKeepsThumbnailActionsInOneColumn() = exercise(820, 660, true, checkMenu = true)

    @Test @Config(qualifiers = "w680dp-h810dp-port-mdpi")
    fun foldableKeepsTheMenuInsideThePreview() = exercise(680, 810, true, checkMenu = true)

    @Test @Config(qualifiers = "w680dp-h810dp-port-mdpi")
    fun openedFoldableAlsoUsesHorizontalMotion() = exercise(680, 810, true)

    @Test @Config(qualifiers = "w680dp-h810dp-port-mdpi")
    fun managementRestoresSelectionOnRecreateAndClearsItOnCancel() =
        exercise(680, 810, true, checkManagement = true)

    @Suppress("UNCHECKED_CAST")
    private fun exercise(width: Int, height: Int, wide: Boolean, checkManagement: Boolean = false,
                         checkMenu: Boolean = false, checkSelection: Boolean = false) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val host = controller.get()
            val vm = MainActivity::class.java.getDeclaredMethod("getModel").apply {
                isAccessible = true
            }.invoke(host) as EditorViewModel
            waitFor { (field(vm,"operationJob") as? Job)?.isCompleted == true }
            vm.localDetailEnabled = false
            val root = field(host,"root") as ViewGroup
            val photo = field(host,"photo") as PhotoView
            val panel = field(host,"batchPanel") as BatchPreviewPanel
            val compare = field(host,"compare") as View
            val strip = root.findViewWithTag<View>("batch-strip")
            val fold = root.findViewWithTag<View>("batch-fold")
            val state = field(vm,"mutable") as MutableStateFlow<EditorUiState>
            val entries = field(vm,"entries") as MutableMap<String,BatchEntry>
            val image = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888)
            val params = EditorState(useGpu=false)
            fun add(index: Int): PhotoSource {
                val file = File(host.cacheDir, "source-batch$index.image").apply { writeText("owned source") }
                val source = PhotoSource(file, file.name, "image/jpeg", 120, 160, file.length())
                entries[source.cacheKey] = BatchEntry(source, EditHistory(params), image)
                return source
            }
            val src = add(1)
            state.value = EditorUiState(photo=src, original=image, rendered=image,
                parameters=params, renderedParameters=params)
            waitFor { photo.bitmap === image }
            fun layout() {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(420))
                root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
                root.layout(0,0,width,height)
            }
            fun bounds(view: View) = Rect(0,0,view.width,view.height).also {
                root.offsetDescendantRectToMyCoords(view,it)
            }
            fun swipe(dx: Float, dy: Float, cancel: Boolean = false) {
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, t: Long, p: Float) {
                    val event = MotionEvent.obtain(down,down+t,action,112f + p*dx,90f + p*dy,0)
                    try { photo.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN,0,0f)
                send(MotionEvent.ACTION_MOVE,45,.6f)
                if ((wide && dx != 0f) || (!wide && dy != 0f)) assertTrue(panel.resizing)
                send(if(cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP,90,1f)
                layout()
                assertFalse(panel.resizing)
            }
            layout()
            assertEquals(View.GONE,strip.visibility)
            assertEquals(View.GONE,fold.visibility)
            val second = add(2)
            add(3)
            if (checkSelection) {
                image.eraseColor(Color.BLUE)
                entries[second.cacheKey] = BatchEntry(second, EditHistory(params), image, params.copy(useGpu = true))
            }
            state.value = state.value.copy(batchRevision=1L)
            waitFor { fold.visibility == View.VISIBLE }
            layout()
            val toolbar = field(host,"importButton") as View
            val initialTop = bounds(toolbar)
            val initialPhoto = bounds(photo)
            val initialCompare = bounds(compare)
            assertTrue(photo.height > 0 && photo.width > 0)
            assertNull(root.findViewWithTag<View>("batch-sync"))
            assertFalse(Rect.intersects(bounds(fold),bounds(field(host,"recipeButton") as View)))
            fun checkChevron(expanded: Boolean): Rect {
                val icon = checkNotNull(fold.findViewWithTag<View>("batch-fold-chevron"))
                assertFalse(icon is TextView)
                assertTrue(icon.isShown && bounds(fold).contains(bounds(icon)))
                assertEquals(bounds(fold).centerY(), bounds(icon).centerY())
                val content = (icon.parent as ViewGroup).getChildAt(1)
                assertTrue("arrow must precede its sibling", icon.right < content.left)
                val bitmap = Bitmap.createBitmap(icon.width, icon.height, Bitmap.Config.ARGB_8888)
                icon.draw(Canvas(bitmap))
                // Check the painted V in both directions, independently of font metrics.
                fun peak(x: Int) = (0 until icon.height).maxBy { Color.alpha(bitmap.getPixel(x, it)) }
                val center = peak(icon.width / 2)
                for (edge in listOf(peak(icon.width / 4), peak(3 * icon.width / 4))) {
                    assertTrue(if (expanded) center > edge else center < edge)
                }
                if (expanded) assertEquals(host.getString(R.string.bp_collapse), (content as TextView).text.toString())
                return bounds(icon)
            }
            val chevronBounds = checkChevron(false)
            fold.performClick()
            layout()
            assertTrue(vm.stripExpanded)
            assertEquals(chevronBounds, checkChevron(true))
            if (checkSelection) {
                fun checkThumb(source: PhotoSource, selected: Boolean) {
                    val tile = root.findViewWithTag<ViewGroup>("batch-photo:" + source.cacheKey)
                    assertEquals(selected, tile.isSelected)
                    assertEquals(bounds(tile), bounds(tile.getChildAt(0)))
                    val pixels = Bitmap.createBitmap(tile.width, tile.height, Bitmap.Config.ARGB_8888)
                    tile.draw(Canvas(pixels))
                    val accent = FilmroomPalette.accent
                    assertEquals(if (selected) accent else Color.BLUE, pixels.getPixel(tile.width / 2, 1))
                    assertEquals(Color.BLUE, pixels.getPixel(tile.width / 2, tile.height / 2))
                    assertEquals(if (source === second) accent else Color.BLUE, pixels.getPixel(8, 8))
                    pixels.recycle()
                }
                for (active in listOf(src, second, src)) {
                    state.value = state.value.copy(photo = active)
                    layout()
                    checkThumb(src, active === src)
                    checkThumb(second, active === second)
                }
                return
            }
            if (checkMenu) {
                fun menu() = host.window.decorView.findViewWithTag<View>("batch-thumbnail-popup")
                fun hold(i: Int) {
                    val target = vm.batchPhotos[i]
                    assertTrue(root.findViewWithTag<View>("batch-photo:" + target.id).performLongClick())
                    layout()
                    assertNotNull(menu())
                    assertEquals(src.cacheKey, vm.currentPhotoId)
                }
                hold(0)
                host.onBackPressedDispatcher.onBackPressed()
                assertNull(menu())
                assertTrue(vm.stripExpanded)
                hold(1)
                menu().performClick()
                assertNull(menu())
                assertEquals(3, vm.batchPhotos.size)
                hold(1)
                val copy = menu().findViewWithTag<TextView>("batch-thumbnail-copy")
                assertEquals("复制参数…",copy.text.toString())
                val remove = menu().findViewWithTag<TextView>("batch-thumbnail-delete")
                assertEquals("移除", remove.text.toString())
                assertSame(copy.parent, remove.parent)
                assertTrue("Copy above remove", copy.bottom < remove.top)
                assertEquals(copy.left, remove.left)
                assertEquals(copy.right, remove.right)
                assertEquals(copy.compoundPaddingStart, remove.compoundPaddingStart)
                assertTrue("Menu should wrap its actions", copy.width in host.bpDp(144)..host.bpDp(180))
                assertTrue(remove.height >= host.bpDp(48))
                val previewBounds = Rect()
                assertTrue(photo.getGlobalVisibleRect(previewBounds))
                for (button in listOf(copy,remove)) {
                    val glyph = checkNotNull(button.compoundDrawablesRelative[0])
                    assertTrue(glyph.bounds.width() > 0 && glyph.bounds.height() > 0)
                    val visible = Rect()
                    assertTrue(button.getGlobalVisibleRect(visible))
                    assertTrue(visible.left >= previewBounds.left && visible.right <= previewBounds.right)
                    assertEquals(button.width, visible.width())
                    assertEquals(button.height, visible.height())
                    assertTrue(button.width > button.compoundPaddingLeft + button.compoundPaddingRight)
                }
                assertTrue(copy.height >= host.bpDp(48))
                copy.performClick()
                layout()
                assertNull(menu())
                val dialog = checkNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
                assertTrue(dialog.isShowing)
                assertEquals(src.cacheKey, vm.currentPhotoId)
                val session = ViewModelProvider(host)[BatchSyncSession::class.java]
                assertEquals(vm.batchPhotos[1].id, session.sourceId)
                fun target(index: Int) = dialog.window!!.decorView.findViewWithTag<View>(
                    "batch-sync-target:" + vm.batchPhotos[index].id)
                assertNotNull(target(0))
                assertNull(target(1))
                assertNotNull(target(2))
                dialog.dismiss()
                layout()
                assertFalse(session.active)
                val keep = vm.batchPhotos.take(2).map { it.id }
                val survivingView = root.findViewWithTag<View>("batch-photo:" + keep[1])
                hold(2)
                val delete = menu().findViewWithTag<View>("batch-thumbnail-delete")
                assertTrue(delete.height >= host.bpDp(48))
                assertTrue(delete.left >= 0 && delete.right <= menu().width)
                delete.performClick()
                layout()
                assertNull(menu())
                assertEquals(keep, vm.batchPhotos.map { it.id })
                assertEquals(src.cacheKey, vm.currentPhotoId)
                assertTrue("Removing one of 3 photos must keep expanded strip open", vm.stripExpanded)
                assertTrue("Expanded strip must stay visible without collapsing", strip.isShown && strip.height > 0)
                assertSame("Surviving thumbnail views must stay in place to slide smoothly",
                    survivingView, root.findViewWithTag<View>("batch-photo:" + keep[1]))
                return
            }
            if (checkManagement) {
                fun management() = field(field(controller.get(), "batchStrip")!!, "management") as? Dialog
                fun removeButton(dialog: Dialog) = dialog.window!!.decorView.findViewWithTag<View>("batch-remove")
                val session = ViewModelProvider(host)[BatchManagementSession::class.java]
                root.findViewWithTag<View>("batch-manage").performClick()
                val first = checkNotNull(management())
                val grid = first.window!!.decorView.findViewWithTag<GridView>("batch-manage-grid")
                waitFor { grid.childCount > 1 }
                assertFalse(removeButton(first).isEnabled)
                grid.performItemClick(grid.getChildAt(1), 1, 1L)
                assertTrue(removeButton(first).isEnabled)
                controller.recreate()
                waitFor { management()?.isShowing == true }
                assertFalse(first.isShowing)
                val restored = checkNotNull(management())
                assertTrue(removeButton(restored).isEnabled)
                val newGrid = restored.window!!.decorView.findViewWithTag<GridView>("batch-manage-grid")
                waitFor { newGrid.childCount > 1 }
                newGrid.performItemClick(newGrid.getChildAt(1), 1, 1L)
                assertFalse(removeButton(restored).isEnabled)
                newGrid.performItemClick(newGrid.getChildAt(0), 0, 0L)
                restored.cancel()
                assertFalse(session.active)
                assertEquals(3, vm.batchPhotos.size)
                val newRoot = field(controller.get(), "root") as ViewGroup
                newRoot.findViewWithTag<View>("batch-manage").performClick()
                assertFalse(removeButton(checkNotNull(management())).isEnabled)
                management()?.dismiss()
                return
            }
            assertTrue(strip.height > 0 && strip.isShown)
            assertEquals(initialPhoto.height() - strip.height,photo.height)
            assertEquals(initialCompare,bounds(compare))
            assertTrue(bounds(photo).bottom <= bounds(strip).top)
            if (height < 490) {
                val scroll = panel.findViewWithTag<android.widget.ScrollView>("batch-short-tools")
                assertTrue("photo can receive a swipe", photo.height >= 64)
                assertTrue("short panel scrolls vertically", scroll.canScrollVertically(1))
                assertTrue("full control band is visible", bounds(compare).bottom <= bounds(panel).top)
            }
            val dragX = if (wide) 90f else 0f
            val dragY = if (wide) 0f else 90f
            swipe(dragX,dragY,cancel=true)
            assertFalse(vm.toolsCollapsed)
            swipe(dragX,dragY)
            assertTrue(vm.toolsCollapsed)
            assertFalse(panel.isShown)
            assertTrue(strip.isShown)
            assertTrue(if (wide) photo.width > initialPhoto.width() else photo.height > initialPhoto.height())
            assertEquals(initialTop,bounds(toolbar))
            for (name in listOf("histogram","infoButton","recipeButton","homeMotionButton","compare")) {
                assertTrue(name,(field(host,name) as View).isShown)
            }
            assertTrue(fold.isShown && compare.isEnabled)
            compare.performClick()
            waitFor { state.value.compare }
            compare.performClick()
            waitFor { !state.value.compare }
            assertTrue(vm.toolsCollapsed)
            fold.performClick()
            layout()
            assertFalse(vm.stripExpanded)
            assertEquals(View.GONE,strip.visibility)
            assertTrue(vm.toolsCollapsed)
            swipe(-dragX,-dragY)
            assertFalse(vm.toolsCollapsed)
            assertTrue(panel.isShown)
            assertEquals(initialPhoto,bounds(photo))
            assertEquals(initialCompare,bounds(compare))
            assertEquals(initialTop,bounds(toolbar))
            assertEquals(src.cacheKey,vm.currentPhotoId)

            // A tap initiated while folded cannot collapse a strip opened before confirmation.
            val tapDown = SystemClock.uptimeMillis()
            fun tap(action: Int, time: Long) {
                val e = MotionEvent.obtain(tapDown,time,action,110f,30f,0)
                try { photo.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            tap(MotionEvent.ACTION_DOWN,tapDown)
            tap(MotionEvent.ACTION_UP,tapDown+40)
            fold.performClick()
            layout()
            assertTrue(vm.stripExpanded)

            // Back restores controls, then the actual viewport, then the strip.
            swipe(dragX, dragY)
            photo.pinch(2.0, 90.0, 46.0)
            assertTrue(photo.viewport.zoom > 1.0)
            host.onBackPressedDispatcher.onBackPressed()
            layout()
            assertFalse(vm.toolsCollapsed)
            assertTrue(photo.viewport.zoom > 1.0 && vm.stripExpanded)
            host.onBackPressedDispatcher.onBackPressed()
            layout()
            assertEquals(1.0, photo.viewport.zoom, 0.0001)
            assertTrue(vm.stripExpanded)
            host.onBackPressedDispatcher.onBackPressed()
            layout()
            assertFalse(vm.stripExpanded)
            assertFalse(host.isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
