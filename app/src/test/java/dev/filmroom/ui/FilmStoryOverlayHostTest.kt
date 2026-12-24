package dev.filmroom.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmStoryOverlayHostTest {
    @Test fun fullBackdropStaysUniformAcrossWindowResize() {
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val layer = FilmPickerFallback(active.get())
            val source = Bitmap.createBitmap(12, 16, Bitmap.Config.ARGB_8888)
            source.eraseColor(0xff315577.toInt())
            layer.layout(0, 0, 120, 160)
            layer.setImage(source)
            layer.show(1f, 160f, uniform = true)
            layer.layout(0, 0, 160, 120)
            val frame = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
            layer.draw(Canvas(frame))
            assertEquals(source.getPixel(0, 0), frame.getPixel(80, 1))
            assertEquals(source.getPixel(0, 0), frame.getPixel(80, 118))
            layer.setImage(null)
            source.recycle()
            frame.recycle()
        }
    }

    @Test fun filteredListRestoresVisibilityAndNeverAppliesOnCancel() {
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val a = active.get()
            val stories = FilmStory.load(a.assets, "zh")
            val host = FrameLayout(a)
            val editor = LinearLayout(a).apply {
                setBackgroundColor(FilmroomPalette.background)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            host.addView(editor)
            a.setContentView(host)
            fun layout() {
                host.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
                host.layout(0, 0, 360, 800)
            }
            val origin = FilmStockCard(a, "kodak_portra_400").apply { text = "Portra" }
            editor.addView(TextView(a).apply { text = "group" })
            editor.addView(FilmStockCard(a, "none"), LinearLayout.LayoutParams(80, 100))
            editor.addView(origin, LinearLayout.LayoutParams(100, 120))
            layout()
            var finishes = 0
            fun show(): FilmStoryOverlay {
                val layer = FilmStoryOverlay(origin, editor, editor, stories) {
                    finishes++
                    assertNull(it)
                }
                host.addView(layer)
                layout()
                assertEquals(View.INVISIBLE, origin.visibility)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, editor.importantForAccessibility)
                assertNull(layer.findViewWithTag<View>("film-story-next"))
                return layer
            }
            val interrupted = show()
            interrupted.dismiss(false)
            assertEquals(1, finishes)
            assertEquals(View.VISIBLE, origin.visibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, editor.importantForAccessibility)
            val layer = show()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800))
            layout()
            layer.findViewWithTag<View>("film-story-backdrop").performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertEquals(2, finishes)
            assertEquals(1, host.childCount)
            assertEquals(View.VISIBLE, origin.visibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, editor.importantForAccessibility)
            assertEquals(2, editor.indexOfChild(origin))
        }
    }

    @Test @Config(sdk = [35])
    fun longNamesFitAndDetailsScrollIndependentlyOfActions() {
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val a = active.get()
            val card = FilmStoryCard(a) {}
            val records = FilmStory.load(a.assets, "zh")
            a.setContentView(card)
            val ids = listOf("kodak_portra_400", "kodak_vision2_expression_500t", "cinestill_800t",
                "fujifilm_velvia_50", "kodak_kodachrome_64", "ilford_hp5_plus_400", "kodak_elite_chrome_extra_color_100")
            for ((w, h) in listOf(324 to 462, 510 to 340)) for (id in ids) {
                val record = records.getValue(id)
                card.bind(record, id == ids.first())
                card.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                card.layout(0, 0, w, h)
                val scroll = card.findViewWithTag<ViewGroup>("film-story-scroll")
                assertTrue(scroll.height > 90)
                assertTrue(card.findViewWithTag<View>("film-story-apply").height >= 44)
                assertEquals(record.title, card.findViewWithTag<TextView>("film-story-title").text)
                assertEquals(record.body, card.findViewWithTag<TextView>("film-story-text").text)
                System.getProperty("filmroom.filterReviewDir")?.let { out ->
                    val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    card.draw(Canvas(image))
                    File(out).mkdirs()
                    File(out, "card-$w-$id.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    image.recycle()
                }
            }
        }
    }
}
