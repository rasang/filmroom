package dev.filmroom

import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import dev.filmroom.border.BorderCatalog
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.time.Duration

internal class FilmPickerHost(private val activity: MainActivity) {
    private val host get() = activity.findViewById<ViewGroup>(android.R.id.content)
    val entry: View get() = host.findViewWithTag("film-picker-entry")
    val picker: ViewGroup? get() = host.findViewWithTag("film-roll-picker")
    val scroll: ScrollView get() = requireNotNull(picker).findViewWithTag("film-picker-scroll")

    fun open(started: Boolean = true): ViewGroup {
        assertTrue(entry.isEnabled)
        assertTrue(entry.performClick())
        val screen = requireNotNull(picker)
        if (started) waitForEntrance()
        return screen
    }

    fun layout() {
        val screen = picker ?: return
        val editor = host.getChildAt(0)
        val metrics = activity.resources.displayMetrics
        val width = editor.width.takeIf { it > 0 } ?: metrics.widthPixels
        val height = editor.height.takeIf { it > 0 } ?: metrics.heightPixels
        repeat(2) {
            screen.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            screen.layout(0, 0, width, height)
        }
        screen.viewTreeObserver.dispatchOnPreDraw()
    }

    fun waitForEntrance() {
        until { picker?.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_YES }
    }

    fun card(id: String): View = requireNotNull(picker).findViewWithTag("film-picker-stock:$id")

    fun choose(id: String) {
        val selected = card(id)
        assertNotNull(selected)
        assertTrue(selected.performClick())
        waitForDismissal()
    }

    fun back() {
        activity.onBackPressedDispatcher.onBackPressed()
        waitForDismissal()
    }

    fun waitForDismissal() {
        until { picker == null }
        assertEquals(1, host.childCount)
    }

    fun until(done: () -> Boolean) {
        val looper = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < deadline) {
            layout()
            if (done()) return
            looper.idleFor(Duration.ofMillis(16))
            Thread.sleep(4)
        }
        assertTrue("Film picker did not reach the requested state", done())
    }
}

/** Identity scientific stub with the current pre-imaging delivery contract.
 * Real snapshot/catalog/compositor remain active; no native film-colour claim. */
internal suspend fun stubPreviewWithBorder(source:Bitmap,params:EditorState,photo:PhotoSource?):Bitmap {
    if(!params.preImagingBorder)return source.copy(Bitmap.Config.ARGB_8888,false)
    val original=checkNotNull(photo)
    val presentation=checkNotNull(kotlinx.coroutines.currentCoroutineContext()[dev.filmroom.engine.PreviewPresentationContext])
    return dev.filmroom.border.BorderPreview.owned {
        val border=dev.filmroom.border.PreImagingInput.snapshot(params,source.width,source.height,
            original.originalWidth,original.originalHeight)
        val raster=BorderCatalog.resolve(border)
        dev.filmroom.border.BorderPreview.compose(source,border,raster).also{presentation.border=border}
    }
}
