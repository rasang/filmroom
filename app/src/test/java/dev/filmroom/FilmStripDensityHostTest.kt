package dev.filmroom

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import dev.filmroom.i18n.L10n
import dev.filmroom.io.PhotoSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmStripDensityHostTest {
    private data class LayoutCase(val width: Int, val height: Int, val fontScale: Float, val dpi: Int)

    @Suppress("UNCHECKED_CAST")
    @Test fun wholeArtworkSurvivesScrollAndColumnsFollowAvailableWidth() {
        resetAndroidViewModelFactoryForHostTest()
        val app = RuntimeEnvironment.getApplication()
        L10n.choose(app, "zh")
        app.getSharedPreferences("local-session", 0).edit().clear().commit()
        val layouts = listOf(
            LayoutCase(320, 640, 1f, 160),
            LayoutCase(393, 820, 1f, 440),
            LayoutCase(320, 780, 2f, 440),
            LayoutCase(600, 960, 1f, 160),
            LayoutCase(780, 393, 1f, 160),
            LayoutCase(1024, 800, 1f, 160),
        )
        try {
            for ((width, height, scale, dpi) in layouts) {
                RuntimeEnvironment.setQualifiers("w${width}dp-h${height}dp-${dpi}dpi")
                RuntimeEnvironment.setFontScale(scale)
                Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                    val activity = controller.get()
                    val host = FilmPickerHost(activity)
                    val model = MainActivity::class.java.getDeclaredMethod("getModel").apply { isAccessible = true }
                        .invoke(activity) as EditorViewModel
                    val op = EditorViewModel::class.java.getDeclaredField("operationJob").apply { isAccessible = true }
                    host.until { (op.get(model) as? Job)?.isCompleted == true }
                    val state = EditorViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
                        .get(model) as MutableStateFlow<EditorUiState>
                    val photo = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
                    state.value = EditorUiState(photo = PhotoSource(File(app.cacheDir, "density-fixture"),
                        "fixture.jpg", "image/jpeg", 24, 24, 0), original = photo, rendered = photo)
                    host.until { host.entry.isShown }
                    val density = activity.resources.displayMetrics.density
                    val editor = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                    val w = (width * density).toInt()
                    val h = (height * density).toInt()
                    editor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    editor.layout(0, 0, w, h)
                    val picker = host.open()
                    val viewport = host.scroll
                    val grid = viewport.getChildAt(0) as ViewGroup
                    val expectedColumns = when {
                        width >= 1000 -> 3
                        width >= 600 -> 2
                        else -> 1
                    }
                    val firstRow = grid.getChildAt(0) as ViewGroup
                    assertEquals("$width/$scale columns", expectedColumns, firstRow.childCount)
                    for (id in listOf("kodak_vision3_50d", "kodak_doublex", "kodak_trix", "kodak_tri_x_400")) {
                        val card = host.card(id) as ViewGroup
                        val art = card.findViewWithTag<ImageView>("film-picker-art:$id")
                        val label = (card.getChildAt(0) as ViewGroup).getChildAt(0) as TextView
                        assertNotNull(id, art.drawable)
                        assertEquals(id, 0f, art.translationX, 0f)
                        assertTrue("$id at $width/$scale, art ${art.width}x${art.height} bottom ${art.bottom}, card ${card.width}x${card.height}",
                            art.width > 0 && art.height > 0 && art.right <= card.width && art.bottom <= card.height)
                        assertTrue(id, label.layout.height <= label.height)
                        for (line in 0 until label.lineCount) {
                            assertTrue(id, label.layout.getLineMax(line) <= label.layout.width + 1)
                            assertEquals(id, 0, label.layout.getEllipsisCount(line))
                        }
                        val row = card.parent as View
                        viewport.scrollTo(0, row.top + row.height / 4)
                        assertEquals(id, 1f, art.alpha, 0f)
                        val rendered = Bitmap.createBitmap(art.width, art.height, Bitmap.Config.ARGB_8888)
                        try {
                            art.draw(Canvas(rendered))
                            var colored = 0
                            for (y in 0 until rendered.height) for (x in 0 until rendered.width) {
                                if (Color.alpha(rendered.getPixel(x, y)) != 0) {
                                    assertTrue(id, x > 0 && y > 0 && x + 1 < art.width && y + 1 < art.height)
                                    colored++
                                }
                            }
                            assertTrue(id, colored > rendered.width * rendered.height / 12)
                        } finally { rendered.recycle() }
                    }
                    if (dpi == 160 && scale == 1f) {
                        val stock = host.card("kodak_vision3_50d")
                        viewport.scrollTo(0, (stock.parent as View).top)
                        val snapshot = Bitmap.createBitmap(picker.width, picker.height, Bitmap.Config.ARGB_8888)
                        try {
                            picker.draw(Canvas(snapshot))
                            val output = File("build/ui-host-renders/roll-picker-$width.png")
                            requireNotNull(output.parentFile).mkdirs()
                            output.outputStream().use { snapshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        } finally { snapshot.recycle() }
                    }
                    host.back()
                }
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }
}
