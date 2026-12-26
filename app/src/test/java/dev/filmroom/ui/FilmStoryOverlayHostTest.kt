package dev.filmroom.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.filmroom.ui.guide.GuideGesture
import dev.filmroom.ui.guide.GuideMarker
import dev.filmroom.ui.guide.GuideOverlay
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmStoryOverlayHostTest {
    @Test @Config(sdk = [35])
    fun guideNeighboursSlideInOnceAndCanBeInterrupted() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val a = active.get()
            val host = FrameLayout(a)
            val deck = LinearLayout(a)
            host.addView(deck)
            a.setContentView(host)
            val catalog = FilmStory.load(a.assets, "zh")
            val tiles = listOf("kodak_gold_200", "kodak_portra_160", "kodak_portra_400").map {
                FilmStockCard(a, it).also { tile -> deck.addView(tile, LinearLayout.LayoutParams(108, 148)) }
            }
            fun step() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            fun open(): FilmStoryOverlay {
                val story = FilmStoryOverlay(tiles[1], deck, deck, catalog, { error("Selected") }) {}
                host.addView(story)
                host.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
                host.layout(0, 0, 360, 800)
                repeat(48) { step() }
                return story
            }
            fun sides(story: FilmStoryOverlay) = (0 until story.childCount)
                .map { story.getChildAt(it) }.filterIsInstance<FilmStoryCard>()
                .filter { it !== story.visibleCard }.sortedBy { it.x }
            val story = open()
            val center = story.visibleCard
            assertTrue(sides(story).none { it.isShown })
            story.previewPaging(0f)
            val (left, right) = sides(story)
            val widths = (0..24).map { i ->
                if (i > 0) step()
                story.previewPaging(0f)
                assertEquals(0f, center.translationX, 0f)
                assertEquals(left.x + left.width, story.width - right.x, .01f)
                left.x + left.width
            }
            assertEquals(0f, widths.first(), .01f)
            assertTrue(widths.last() in 14f..16f)
            assertTrue(widths.zipWithNext().all { (a, b) -> a <= b })
            assertTrue(widths.distinct().size >= 10)
            assertTrue(widths[7] > widths.last() / 2 && widths[7] < widths.last())
            // Another demonstration starts at zero without pulling the edges away.
            story.previewPaging(-48f)
            assertEquals(-48f, center.translationX, .01f)
            story.previewPaging(0f)
            assertEquals(widths.last(), left.x + left.width, .01f)
            story.dismiss(false)

            val skipped = open()
            skipped.previewPaging(0f)
            repeat(4) { step() }
            skipped.previewPaging(null)
            repeat(22) { step() }
            assertTrue(sides(skipped).none { it.isShown })
            assertEquals(0f, skipped.visibleCard.translationX, 0f)
            skipped.dismiss(false)

            val early = open()
            val original = early.visibleCard
            early.previewPaging(0f)
            val next = sides(early).last()
            val start = android.os.SystemClock.uptimeMillis()
            fun drag(action: Int, x: Float) {
                val event = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, x, 380f, 0)
                try { early.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            drag(android.view.MotionEvent.ACTION_DOWN, 316f)
            step()
            drag(android.view.MotionEvent.ACTION_MOVE, 12f)
            assertEquals(1f, next.alpha, .01f)
            assertTrue(kotlin.math.abs(next.translationX) < 16f)
            drag(android.view.MotionEvent.ACTION_UP, 12f)
            repeat(40) { step() }
            assertNotSame(original, early.visibleCard)
            assertEquals(0f, early.visibleCard.translationX, 0f)
            assertTrue(sides(early).none { it.isShown })
            early.dismiss(false)
        }
    }

    @Test @Config(sdk = [35])
    fun openingKeepsOneBackLayerThroughTheTurnAndReleasesItOnRestOrBack() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val a = active.get()
            val host = FrameLayout(a)
            val deck = LinearLayout(a)
            val tile = FilmStockCard(a, "kodak_portra_160")
            deck.addView(tile, LinearLayout.LayoutParams(104, 152))
            deck.addView(FilmStockCard(a, "kodak_portra_400"), LinearLayout.LayoutParams(104, 152))
            host.addView(deck)
            a.setContentView(host)
            val catalog = FilmStory.load(a.assets, "zh")
            fun advance(ms: Int) {
                repeat(ms / 16) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
            }
            advance(48)
            repeat(2) { index ->
                val story = FilmStoryOverlay(tile, deck, deck, catalog, { false }) {}
                story.prepare(360, 800)
                val back = story.visibleCard
                assertEquals(View.LAYER_TYPE_NONE, back.layerType)
                var recorded = false
                back.overlay.add(object : android.graphics.drawable.ColorDrawable(Color.TRANSPARENT) {
                    override fun draw(canvas: Canvas) { recorded = recorded || canvas.isHardwareAccelerated }
                }.apply { setBounds(0, 0, 1, 1) })
                host.addView(story)
                story.layout(0, 0, 360, 800)
                val node = android.graphics.RenderNode("story-frame")
                val frame = node.beginRecording(360, 800)
                try { story.draw(frame) } finally { node.endRecording() }
                assertTrue("The detail face must be recorded before the turn", recorded)
                advance(80)
                assertEquals(View.LAYER_TYPE_HARDWARE, back.layerType)
                assertTrue(back.x >= story.width)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, back.importantForAccessibility)
                if (index == 0) {
                    advance(240)
                    assertSame(back, story.visibleCard)
                    assertEquals(View.LAYER_TYPE_HARDWARE, back.layerType)
                    assertEquals(0f, back.translationX, 0f)
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, back.importantForAccessibility)
                    advance(480)
                    assertEquals(View.LAYER_TYPE_NONE, back.layerType)
                }
                story.dismiss()
                advance(600)
                assertNull(story.parent)
                assertEquals(View.LAYER_TYPE_NONE, back.layerType)
                assertTrue(tile.isShown)
            }
        }
    }

    @Test @Config(sdk = [35])
    fun lastHighlightedTileDoesNotFlashTheBackgroundDuringTheFlip() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val a = active.get()
            val host = FrameLayout(a)
            val deck = FrameLayout(a).apply { setBackgroundColor(Color.rgb(192, 192, 192)) }
            val tile = FilmStockCard(a, "kodak_portra_400")
            deck.addView(tile, FrameLayout.LayoutParams(104, 152).apply { topMargin = 100 })
            host.addView(deck)
            a.setContentView(host)
            val guide = GuideOverlay(deck, GuideGesture.LONG_PRESS, listOf(tile), "Hold", 1, 3,
                null, null, GuideMarker(), null) {}
            host.addView(guide)
            val image = Bitmap.createBitmap(360, 800, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            fun sample(ms: Long): Int {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
                host.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
                host.layout(0, 0, 360, 800)
                host.viewTreeObserver.dispatchOnPreDraw()
                host.draw(canvas)
                return Color.red(image.getPixel(50, 750))
            }
            val before = sample(32)
            val story = FilmStoryOverlay(tile, deck, deck, FilmStory.load(a.assets, "zh"), { false }) {}
            story.continueFromPress(1f, checkNotNull(guide.retire(handoff = true)))
            host.addView(story)
            assertEquals(before, sample(0))
            val peak = (1..32).maxOf { sample(16) }
            val after = sample(320)
            assertTrue(after > before)
            assertTrue("Background peaked at $peak instead of $after", peak <= after + 2)
            assertNull(guide.parent)
            story.dismiss(false)
        }
    }

    @Test @Config(sdk = [35])
    fun descendersLeaveClearSpaceAboveTheSecondLine() {
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val sleeve = FilmStorySleeve(active.get())
            val stories = FilmStory.load(active.get().assets, "zh")
            for ((w, h) in listOf(779 to 477, 302 to 185, 387 to 615)) {
                sleeve.layout(0, 0, w, h)
                val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                for (id in listOf("none", "fujifilm_superia_200", "kodak_royal_gold_100")) {
                    sleeve.bind(stories.getValue(id))
                    sleeve.draw(Canvas(image))
                    // Scan only the printed area between the header rule and the stripe or roll.
                    val paper = image.getPixel(0, w / 5)
                    val rows = (w * 12 / 100 until minOf(w * 55 / 100, h - w * 13 / 100)).filter { y ->
                        (w / 20 until w * 45 / 100).any { x -> image.getPixel(x, y) != paper }
                    }
                    val gaps = rows.zipWithNext { a, b -> b - a - 1 }.filter { it > 0 }
                    assertTrue("$id at ${w}x$h has gaps $gaps", gaps.size == 2 && gaps.last() >= w / 100)
                }
                image.recycle()
            }
        }
    }

    @Test fun liftedTileCarriesItsBackingWithoutChangingThePicker() {
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val tile = FilmStockCard(active.get(), "kodak_portra_400").apply {
                layoutParams = LinearLayout.LayoutParams(112, 128)
                background = filmPickerCardBackground(context)
                setPadding(0, 0, 0, 0)
                layout(0, 0, 112, 128)
            }
            fun draw(lifted: Boolean): Bitmap {
                tile.jumpDrawablesToCurrentState()
                val image = Bitmap.createBitmap(tile.width, tile.height, Bitmap.Config.ARGB_8888)
                if (lifted) tile.drawStoryFront(Canvas(image)) else tile.draw(Canvas(image))
                return image
            }
            val idle = draw(false)
            assertEquals(0, idle.getPixel(56, 64))
            val lifted = draw(true)
            assertEquals(FilmroomPalette.surface, lifted.getPixel(56, 64))
            assertEquals(0, lifted.getPixel(0, 0))
            assertTrue(idle.sameAs(draw(false)))
            tile.isSelected = true
            val selected = draw(true)
            assertEquals(FilmroomPalette.raised, selected.getPixel(56, 64))
            assertEquals(FilmroomPalette.accent, selected.getPixel(56, 0))
            assertTrue(selected.sameAs(draw(false)))
            tile.isSelected = false
            tile.text = "Kodak\nPortra 400"
            tile.placement(1f, 112, 128, 44)
            assertTrue(draw(false).sameAs(draw(true)))
            tile.thumbnail = Bitmap.createBitmap(12, 9, Bitmap.Config.ARGB_8888).apply {
                eraseColor(0xff486284.toInt())
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            assertTrue(draw(false).sameAs(draw(true)))
        }
    }

    @Test fun storyArtworkCoversEveryPhysicalStockAndLeavesTheEmptyChamberVectorAlone() {
        val assets = org.robolectric.RuntimeEnvironment.getApplication().assets
        val ids = FilmStory.load(assets, "zh").keys - "none"
        val files = ids.map { FilmStockArtwork.assetPath(it)!!.substringAfterLast('/') }.toSet()
        assertEquals(files, assets.list("film-rolls-hd")!!.toSet())
        for (file in files) {
            val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            assets.open("film-rolls-hd/$file").use { android.graphics.BitmapFactory.decodeStream(it, null, size) }
            assertTrue(file, minOf(size.outWidth, size.outHeight) > 0)
            assertEquals(file, 480, maxOf(size.outWidth, size.outHeight))
        }
        assertNull(FilmStockArtwork.detailDrawable(assets, "none"))
        assertNull(FilmStockArtwork.detailDrawable(assets, "missing"))
        assertNotNull(FilmStockArtwork.detailDrawable(assets, "kodak_portra_800_push2"))
        assertNotNull(FilmStockArtwork.cachedDetail("kodak_portra_800_push2"))
    }

    @Test fun recycledCardRestoresTheReferenceActionWhenLeavingTheEmptyChamber() {
        Robolectric.buildActivity(Activity::class.java).setup().use { active ->
            val a = active.get()
            val stories = FilmStory.load(a.assets, "zh")
            val card = FilmStoryCard(a) {}
            a.setContentView(card)
            val info = card.findViewWithTag<View>("film-story-info")
            val link = card.findViewWithTag<View>("film-story-link")
            val action = card.findViewWithTag<TextView>("film-story-apply")
            card.bind(stories.getValue("kodak_portra_400"), false)
            info.performClick()
            assertEquals(View.VISIBLE, link.visibility)
            card.bind(stories.getValue("none"), true)
            assertEquals(View.GONE, info.visibility)
            assertEquals(View.GONE, link.visibility)
            assertEquals("✓  " + a.getString(dev.filmroom.R.string.film_story_no_film_active), action.text)
            card.measure(View.MeasureSpec.makeMeasureSpec(302, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(474, View.MeasureSpec.EXACTLY))
            card.layout(0, 0, 302, 474)
            val barcode = (action.parent as ViewGroup).getChildAt(0)
            assertTrue("Keep the barcode clear of the button", action.left - barcode.right >= 10)
            card.bind(stories.getValue("none"), false)
            assertEquals(a.getString(dev.filmroom.R.string.film_story_no_film_select) + "  →", action.text)
            card.bind(stories.getValue("cinestill_800t"), false)
            assertEquals(View.VISIBLE, info.visibility)
            info.performClick()
            assertEquals(View.VISIBLE, link.visibility)
        }
    }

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
                val layer = FilmStoryOverlay(origin, editor, editor, stories, { error("Unexpected selection") }) {
                    finishes++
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
