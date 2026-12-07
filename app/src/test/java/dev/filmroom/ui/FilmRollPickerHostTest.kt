package dev.filmroom.ui

import android.animation.AnimatorSet
import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-port-mdpi")
class FilmRollPickerHostTest {
    private val stocks = listOf(
        FilmPickerStock("kodak_portra_400", "Kodak Portra 400", "negative"),
        FilmPickerStock("fujifilm_c200", "Fujifilm C200", "negative"),
        FilmPickerStock("kodak_gold_200", "Kodak Gold 200", "negative"),
        FilmPickerStock("ilford_hp5_plus_400", "Ilford HP5 Plus 400", "negative"),
        FilmPickerStock("fujifilm_provia_100f", "Fujifilm Provia 100F", "reversal"),
        FilmPickerStock("none", "None", "none"),
    )

    @Test fun fullScreenPickerReflowsAndOnlySelectingAStockChangesTheEntry() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val host = FrameLayout(activity)
            activity.setContentView(host)
            val chip = FilmStockChip(activity).apply { bind(stocks.first()) }
            host.addView(chip, FrameLayout.LayoutParams(145, 48))
            var chosen: String? = null
            var closes = 0
            val picker = FilmRollPicker(activity, stocks, stocks.first().id, chip, onPick = { id, _ ->
                chosen = id
                chip.bind(stocks.single { it.id == id })
                true
            }, onClose = { closes++ })
            host.addView(picker, FrameLayout.LayoutParams(-1, -1))

            fun layout(width: Int) {
                repeat(3) {
                    descendants(host).forEach(View::forceLayout)
                    host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
                    host.layout(0, 0, width, 640)
                }
                host.viewTreeObserver.dispatchOnPreDraw()
            }
            fun cards() = descendants(picker).filter { (it.tag as? String)?.startsWith("film-picker-stock:") == true }

            layout(360)
            val first = cards().first() as ViewGroup
            assertEquals(1, (first.parent as ViewGroup).childCount)
            assertTrue(first.isSelected)
            val copy = first.getChildAt(0)
            assertEquals(0f, copy.alpha, 0f)
            val firstCard = (field(picker, "cards") as List<*>).first()!!
            val entrance = field(firstCard, "entrance") as AnimatorSet
            assertEquals(135L, entrance.startDelay)
            assertEquals(340L, entrance.childAnimations[0].duration)
            assertEquals(240L, entrance.childAnimations[1].startDelay)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            val scroll = picker.findViewWithTag<ScrollView>("film-picker-scroll")
            scroll.scrollTo(0, 52)
            assertEquals(0f, first.getChildAt(1).alpha, 0f)
            assertTrue((cards()[1] as ViewGroup).getChildAt(1).alpha > 0f)

            layout(960)
            assertEquals(3, (cards().first().parent as ViewGroup).childCount)
            picker.findViewWithTag<View>("film-picker-filter:BW").performClick()
            layout(960)
            assertEquals(listOf("film-picker-stock:ilford_hp5_plus_400"), cards().map { it.tag })
            assertNull(chosen)
            assertEquals("kodak_portra_400", chip.stockId)

            cards().single().performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertEquals("ilford_hp5_plus_400", chosen)
            assertEquals("HP5 Plus 400", chip.label.text.toString())
            assertNull(picker.parent)
            assertEquals(1, closes)
        }
    }

    private fun field(instance: Any, name: String): Any? = instance.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(instance)

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else emptyList()
}
