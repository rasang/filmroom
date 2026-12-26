package dev.filmroom.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import dev.filmroom.model.EditorState
import org.robolectric.annotation.GraphicsMode
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import androidx.core.view.children
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[30])
class FilmPickerOverlayHostTest {
    private class Fixture(shared:Boolean=false,carouselWidth:Int=360,ids:List<String> = (0..20).map { "sample_$it" },photo:Bitmap?=null) {
        val a=Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor=FrameLayout(a)
        val host=FrameLayout(a).apply{addView(editor,FrameLayout.LayoutParams(-1,-1))}
        val compact=FilmPickerDragLayout(a).apply{orientation=LinearLayout.VERTICAL}
        val filterRow=LinearLayout(a)
        val track=LinearLayout(a)
        val filters=HorizontalScrollView(a).apply{tag="film-filter-scroll";addView(track)}
        val toggle=ImageButton(a)
        val strip=LinearLayout(a)
        val carousel=if(shared)FilmStockScrollView(a,112,56).apply{sharePickerCardSize=true;addView(strip)}
            else HorizontalScrollView(a).apply{addView(strip)}
        val cards=ids.withIndex().associate { (index, k) ->
            k to (if(photo==null) TextView(a) else FilmStockCard(a,k)).apply{
                tag=k;text=k;layoutParams=LinearLayout.LayoutParams(108,100)
                if(shared){
                    text=if (k=="none") k else when(index){0->"Kodak\nHigh Definition 400";1->"Kodak\nPro Image 100";else->k}
                    gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    setPadding(8,4,8,4)
                    background=filmPickerCardBackground(a)
                    if(photo!=null){
                        isAllCaps=false
                        text=FilmStockArtwork.cardLabel(k,k.replace('_',' '))
                        val roll=FilmStockArtwork.drawable(a,k).apply{setBounds(0,0,56,56)}
                        setCompoundDrawables(null,roll,null,null)
                    }
                }
            }
        }
        var rows=cards.keys.map{FilmPickerChoice(it,it)}
        var chosen=rows[0].id
        var applies=0
        var onChoose: (String) -> Unit = {}
        val source=FilmPickerCompactSource(compact,filterRow,filters,toggle,carousel,strip,cards,TextView(a))
        private val hostLayout=FrameLayout.LayoutParams(360,160,Gravity.BOTTOM)
        private var windowWidth = 360
        init{
            a.setContentView(host)
            editor.addView(compact,hostLayout)
            compact.addView(filterRow,LinearLayout.LayoutParams(360,48))
            filterRow.addView(filters,LinearLayout.LayoutParams(300,48))
            filterRow.addView(toggle,LinearLayout.LayoutParams(48,48))
            for(i in 0..9)track.addView(TextView(a).apply{text="Chip $i"},LinearLayout.LayoutParams(58,42))
            compact.addView(carousel,LinearLayout.LayoutParams(carouselWidth,100))
            cards.values.forEach{strip.addView(it)}
            if(carousel is FilmStockScrollView)carousel.heightReferenceCards=cards.values.toList()
            cards.getValue(chosen).isSelected=true
            layout()
        }
        val picker=FilmPickerOverlay(a,editor,source,{rows},{chosen},{true},
            {chosen=it;applies++;onChoose(it)},{},photo?.let{FilmPickerPhoto(it,it.width,it.height,EditorState()) { id -> EditorState(filmStock=id) }})
        fun attach(){host.addView(picker,FrameLayout.LayoutParams(-1,-1));layout()}
        fun layout(width: Int = windowWidth){
            windowWidth = width
            host.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720,View.MeasureSpec.EXACTLY))
            host.layout(0,0,width,720)
        }
        fun settle(){
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            layout()
        }
        fun countTag(v:View,tag:String):Int{
            var n=if(v.tag==tag)1 else 0
            if(v is ViewGroup)for(i in 0 until v.childCount)n+=countTag(v.getChildAt(i),tag)
            return n
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk=[35], qualifiers="w1200dp-h720dp-mdpi")
    fun expandedGridReflowsAcrossTabletFoldAndPhoneWithoutReopening() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val photo = checkNotNull(android.graphics.BitmapFactory.decodeResource(app.resources, dev.filmroom.R.drawable.dusk_coast))
        val profiles = app.assets.open("engine-data/profile_catalog.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONArray("profiles")
        }
        val names = (0 until profiles.length()).map { profiles.getJSONObject(it) }
            .associate { it.getString("id") to it.getString("name") }
        val stocks = FilmStyle.NATURAL.stockIds.take(24)
        val f = Fixture(shared = true, ids = listOf("none") + stocks, photo = photo)
        (f.compact.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.END or Gravity.BOTTOM
        f.filters.layoutParams = LinearLayout.LayoutParams(0, 48, 1f)
        val cards = stocks.map { id ->
            (f.cards.getValue(id) as FilmStockCard).apply {
                text = FilmStockArtwork.cardLabel(id, names.getValue(id))
                textSize = 12f
            }
        }
        val none = f.cards.getValue("none")
        f.layout(1200)
        f.filters.scrollTo(82, 0)
        // MainActivity expands immediately after attaching, before the next layout.
        f.host.addView(f.picker, FrameLayout.LayoutParams(-1, -1))
        f.picker.expand()
        f.layout()
        f.settle()
        val grid = f.picker.findViewWithTag<ScrollView>("film-stock-grid")
        val toggle = f.picker.findViewWithTag<Switch>("film-stock-group-by-style")
        fun verifyRows(tiles: List<View>, columns: Int) {
            val rows = tiles.chunked(columns)
            for (row in rows) {
                assertTrue("Expected $columns columns at ${grid.width}: " + row.map { "${it.left},${it.top} ${it.width}x${it.height}" },
                    row.all { it.top == row.first().top && it.height > 0 && it.width > 0 })
                assertTrue(row.first().left >= f.editor.paddingLeft && row.last().right <= grid.width - f.editor.paddingRight)
                row.zipWithNext().forEach { (left, right) -> assertEquals(7, right.left - left.right) }
            }
            rows.zipWithNext().forEach { (above, below) ->
                assertEquals("row spacing at ${grid.width}", 7, below.first().top - above.first().bottom)
            }
            assertTrue(tiles.last().bottom <= grid.getChildAt(0).height)
        }
        try {
            verifyRows(listOf(none) + cards, 8)
            assertEquals(12f, f.filterRow.x, 0.1f)
            assertEquals(1200 - 24, f.filterRow.width)
            assertEquals(0, f.filters.scrollX)
            toggle.performClick()
            assertTrue(toggle.isChecked)
            f.layout()
            f.settle()
            for ((width, columns) in listOf(1200 to 8, 840 to 6, 600 to 4, 360 to 3)) {
                f.layout(width)
                f.layout()
                assertEquals(width, grid.width)
                assertTrue(f.filterRow.x >= 0 && f.filterRow.x + f.filterRow.width <= width)
                verifyRows(cards, columns)
                val heading = grid.findViewWithTag<TextView>("film-style:NATURAL")
                assertEquals(heading.top, none.top)
                assertTrue(heading.right <= none.left && heading.bottom < cards.first().top)
                assertEquals("None belongs in the last column at $width", cards[columns - 1].left, none.left)
                assertEquals(cards[columns - 1].right, none.right)
                // Only capture the real grouped grid, excluding the fixture's synthetic filter chips.
                val visibleRows = cards.take(2 * columns)
                val deadline = System.nanoTime() + 10_000_000_000L
                while (visibleRows.any { it.thumbnail == null } && System.nanoTime() < deadline) {
                    Thread.sleep(5)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                    f.layout(width)
                }
                assertTrue("Loaded photo tiles at $width", visibleRows.all { it.thumbnail != null })
                val image = Bitmap.createBitmap(width, visibleRows.last().bottom + 7, Bitmap.Config.ARGB_8888)
                try {
                    image.eraseColor(FilmroomPalette.surface)
                    grid.draw(Canvas(image))
                    java.io.File("build/fold-window-renders").apply { mkdirs() }.resolve("grid-$width.png")
                        .outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                } finally { image.recycle() }
            }
            val middle = cards[12]
            grid.scrollTo(0, middle.top)
            assertEquals(middle.stockId, f.picker.viewportStockId())
            f.layout(600)
            f.layout()
            assertTrue(middle.top >= grid.scrollY && middle.bottom <= grid.scrollY + grid.height)
            f.picker.syncPreview(null, EditorState()) { null }
            f.layout()
            grid.scrollTo(0, cards[4].top)
            val restoredId = f.picker.viewportStockId()
            f.picker.syncPreview(photo, EditorState()) {
                FilmPickerPhoto(photo, photo.width, photo.height, EditorState()) { id -> EditorState(filmStock = id) }
            }
            f.layout()
            val restored = cards.first { it.stockId == restoredId }
            assertTrue(restored.top >= grid.scrollY && restored.bottom <= grid.scrollY + grid.height)
            grid.scrollTo(0, grid.getChildAt(0).height)
            val top = f.picker.findViewWithTag<View>("film-stock-top")
            assertTrue(cards.last().bottom - grid.scrollY + grid.top <= top.top)
            grid.scrollTo(0, 0)
            f.layout(360)
            f.layout()
            assertEquals(0, grid.scrollY)
            toggle.performClick()
            assertFalse(toggle.isChecked)
            f.layout()
            f.settle()
            verifyRows(listOf(none) + cards, 3)
            assertTrue(none.isSelected)
            assertEquals(0, f.applies)
        } finally { f.picker.dismiss(false) }
    }

    @Test @Config(sdk=[35], qualifiers="w840dp-h720dp-mdpi")
    fun wideFiltersReturnToOriginalCompactWidthAndPosition() {
        val f = Fixture()
        f.filters.layoutParams = LinearLayout.LayoutParams(0, 48, 1f)
        f.editor.setPadding(24, 0, 16, 0)
        f.layout(840)
        f.filters.scrollTo(82, 0)
        f.host.addView(f.picker, FrameLayout.LayoutParams(-1, -1))
        f.picker.expand()
        f.layout()
        f.settle()
        assertEquals(36f, f.filterRow.x, .1f)
        assertEquals(840 - 24 - 16 - 24, f.filterRow.width)
        assertEquals(0, f.filters.scrollX)
        f.picker.dismiss(false)
        f.layout()
        assertEquals(360, f.filterRow.width)
        assertEquals(82, f.filters.scrollX)
    }

    @Test @Config(sdk=[35], qualifiers="w840dp-h720dp-mdpi")
    fun lastFilterSelectedInExpandedGridRemainsVisibleOnReturnToPane() {
        val f = Fixture()
        f.filters.layoutParams = LinearLayout.LayoutParams(0, 48, 1f)
        f.layout(840)
        f.host.addView(f.picker, FrameLayout.LayoutParams(-1, -1))
        f.picker.expand()
        f.layout()
        f.settle()
        val last = f.track.getChildAt(f.track.childCount - 1)
        last.isSelected = true
        f.picker.refreshChoices()
        f.picker.dismiss(false)
        f.layout()
        assertTrue(last.right <= f.filters.width + f.filters.scrollX)
    }

    @Test fun emptyFiltersAndRetryAreIndependentFromPickingAStock() {
        val context=Robolectric.buildActivity(Activity::class.java).setup().get()
        val filters=LinearLayout(context)
        var brandCleared=false
        var allCleared=false
        filters.addView(TextView(context).apply { tag="film-filter:MOVIE";isSelected=true })
        filters.addView(TextView(context).apply { tag="film-filter:ALL";setOnClickListener { allCleared=true } })
        filters.setTag(dev.filmroom.R.id.ed_filter_action,Runnable { brandCleared=true })
        val empty=FilmCatalogFilter.emptyView(filters,true)
        empty.findViewWithTag<View>(dev.filmroom.R.string.ed_view_group).performClick()
        assertTrue(brandCleared)
        assertFalse(allCleared)
        empty.findViewWithTag<View>(dev.filmroom.R.string.ed_clear_all).performClick()
        assertTrue(allCleared)
        val card=FilmStockCard(context,"kodak_doublex")
        var retries=0
        var picks=0
        var reads=0
        card.setOnClickListener { picks++ }
        card.setOnLongClickListener { reads++; true }
        card.retry={ retries++ }
        assertTrue(card.performAccessibilityAction(dev.filmroom.R.id.ed_retry_action,null))
        assertEquals(1,retries)
        assertEquals(0,picks)
        card.performClick()
        assertEquals(1,picks)
        assertTrue(card.performLongClick())
        assertEquals(1,reads)
        card.readOnlyStory=true
        assertFalse(card.performClick())
        assertEquals(1,picks)
        assertTrue(card.performLongClick())
        assertEquals(2,reads)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk=[35],qualifiers="w360dp-h720dp-mdpi")
    fun photosOnlyLiveInTheExpandedViewportAndFollowTheStockThroughFiltering(){
        val photo=Bitmap.createBitmap(96,64,Bitmap.Config.ARGB_8888).apply{eraseColor(0xffb84016.toInt())}
        val ids=FilmPickerColors.read(java.io.File("src/main/assets/film-picker.lut").inputStream()).ids
        assertEquals(FilmStockArtwork.physicalStockByProfile.keys+FilmStockArtwork.expansionPhysicalStockByProfile.keys,ids)
        val first=listOf("kodak_portra_400","kodak_doublex","kodak_portra_800_push2")
        val f=Fixture(shared=true,ids=first+(ids-first.toSet()),photo=photo)
        val cards=f.cards.values.filterIsInstance<FilmStockCard>()
        val color=cards.first()
        val bw=cards[1]
        val originalHeight=color.height
        assertTrue(cards.all{it.thumbnail==null})
        // MainActivity attaches and opens before the next layout pass. Measuring
        // the empty overlay first would leave the manually laid-out deck at 0 px.
        f.host.addView(f.picker,FrameLayout.LayoutParams(-1,-1))
        f.picker.expand();f.layout();f.settle()
        fun waitFor(card:FilmStockCard){
            val deadline=System.nanoTime()+10_000_000_000L
            while(card.thumbnail==null && System.nanoTime()<deadline){
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            }
            assertNotNull(card.stockId,card.thumbnail)
            f.settle()
        }
        waitFor(bw)
        assertTrue("expanded=${color.height} compact=$originalHeight",color.height>originalHeight)
        assertEquals(color.layoutParams.height,color.height)
        assertEquals(color.top,cards[2].top)
        assertTrue(cards[3].top>=color.bottom)
        val neutral=bw.thumbnail!!.getPixel(96,96)
        assertEquals(neutral and 255,neutral ushr 16 and 255)
        assertNotEquals(neutral,color.thumbnail!!.getPixel(96,96))
        assertNull(cards.last().thumbnail)
        val surface=Bitmap.createBitmap(360,720,Bitmap.Config.ARGB_8888)
        f.picker.draw(Canvas(surface))
        val grid=f.picker.findViewWithTag<ScrollView>("film-stock-grid")
        grid.scrollTo(0,grid.getChildAt(0).height)
        waitFor(cards.last())
        assertNull(color.thumbnail)
        f.rows=listOf(FilmPickerChoice(bw.stockId,"Double-X"))
        f.picker.refreshChoices();f.layout();waitFor(bw)
        assertEquals(neutral,bw.thumbnail!!.getPixel(96,96))
        assertNull(cards.last().thumbnail)
        val beforeFold = bw.thumbnail
        f.onChoose = { id ->
            f.picker.syncPreview(photo, EditorState(filmStock = id)) { null }
            assertSame("keep the visible tile until the fold ends", beforeFold, bw.thumbnail)
        }
        f.picker.pick(bw.stockId,bw);f.settle()
        assertEquals(1,f.applies)
        assertSame(f.strip,bw.parent)
        assertTrue(cards.all{it.thumbnail==null})
        assertFalse(photo.isRecycled)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(sdk=[35],qualifiers="w360dp-h720dp-mdpi")
    fun openingAndContinuousScrollKeepNativeWorkIdleAndChangingOnlyBrightnessRefreshesTheSameCards() {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(-1) }
        val ids = FilmPickerColors.read(java.io.File("src/main/assets/film-picker.lut").inputStream()).ids.toList()
        val f = Fixture(shared = true, ids = ids, photo = bitmap)
        val calls = java.util.concurrent.CopyOnWriteArrayList<EditorState>()
        val engine = object : dev.filmroom.engine.FilmPickerRefiner {
            override fun meter(method: String) = null
            override fun interrupt() = Unit
            override suspend fun render(params: EditorState): Bitmap {
                calls.add(params)
                return Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(if (params.brightness > 0f) 0xff223344.toInt() else 0xff556677.toInt())
                }
            }
        }
        fun change(ev: Float) {
            val p = EditorState(filmStock = ids.first(), brightness = ev)
            f.picker.syncPreview(bitmap, p) {
                FilmPickerPhoto(bitmap, 64, 48, p, refiner = engine) { id -> p.copy(filmStock = id) }
            }
        }
        fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        fun awaitColor(card: FilmStockCard, color: Int) {
            val deadline = System.nanoTime() + 8_000_000_000L
            while (card.thumbnail?.getPixel(60, 60) != color && System.nanoTime() < deadline) {
                Thread.sleep(5)
                idle(20)
            }
            assertEquals(color, card.thumbnail?.getPixel(60, 60))
        }
        f.host.addView(f.picker, FrameLayout.LayoutParams(-1, -1))
        f.picker.preview(150f)
        f.layout()
        change(1f)
        try {
            idle(400)
            assertTrue(calls.isEmpty())
            f.picker.expand()
            f.layout()
            f.picker.onWindowFocusChanged(true)
            idle(320)
            val grid = f.picker.findViewWithTag<ScrollView>("film-stock-grid")
            repeat(12) {
                grid.scrollTo(0, (it + 1) * 180)
                idle(60)
                assertTrue("must not refine while scrolling", calls.isEmpty())
            }
            assertEquals("expected the viewport to move across twelve rows", 12 * 180, grid.scrollY)
            val cards = f.cards.values.filterIsInstance<FilmStockCard>()
            val visible = cards.filter { it.bottom > grid.scrollY && it.top < grid.scrollY + grid.height }
            val target = visible.first()
            assertNotEquals("expected the initial stock to have scrolled out", ids.first(), target.stockId)
            f.picker.setStoryVisible(true)
            idle(400)
            assertTrue("the story covers the grid", calls.isEmpty())
            f.picker.setStoryVisible(false)
            awaitColor(target, 0xff223344.toInt())
            assertTrue(calls.isNotEmpty())
            assertTrue(calls.all { p -> p.brightness == 1f && visible.any { it.stockId == p.filmStock } })
            change(-1f)
            awaitColor(target, 0xff556677.toInt())
            assertEquals(-1f, calls.last().brightness)
            assertEquals(0, f.applies)
        } finally {
            f.picker.dismiss(false)
        }
        assertTrue(f.cards.values.filterIsInstance<FilmStockCard>().all { it.thumbnail == null })
    }

    @Test fun aSingleTabAndTheSameCardSurviveDragExpandedAndClose(){
        val f=Fixture()
        f.filters.scrollTo(142,0)
        f.carousel.scrollTo(220,0)
        val card=f.cards.getValue("sample_3")
        f.attach()
        f.picker.preview(160f);f.layout()
        val deck=f.picker.findViewWithTag<FrameLayout>("film-stock-deck")
        assertSame(f.picker,f.filterRow.parent)
        assertSame(deck,card.parent)
        assertEquals(1,f.countTag(f.host,"film-filter-scroll"))
        assertEquals(1,f.countTag(f.host,"sample_3"))
        assertEquals(142,f.filters.scrollX)
        val dragY=f.filterRow.translationY
        f.picker.preview(240f)
        assertTrue(f.filterRow.translationY<dragY)
        f.picker.preview(120f)
        assertTrue(f.filterRow.translationY>dragY)

        f.picker.expand();f.settle()
        assertTrue(f.picker.isExpanded)
        assertSame(f.picker,f.filterRow.parent)
        assertSame(deck,card.parent)
        assertEquals(1,f.countTag(f.host,"film-filter-scroll"))
        assertEquals(142,f.filters.scrollX)
        f.picker.dismiss();f.settle()
        assertSame(f.compact,f.filterRow.parent)
        assertSame(f.strip,card.parent)
        assertEquals(1,f.countTag(f.host,"film-filter-scroll"))
        assertEquals(142,f.filters.scrollX)
        assertEquals(220,f.carousel.scrollX)
    }

    @Test fun compactTouchDispatchMovesTheOneFilterRowThenCommits(){
        val f=Fixture()
        f.filters.scrollTo(127,0)
        f.toggle.isClickable=true
        f.compact.progress={d->
            if(d>0f&&f.picker.parent==null)f.attach()
            if(f.picker.parent!=null)f.picker.preview(d)
        }
        f.compact.finish={f.picker.completeDrag(it)}
        val start=SystemClock.uptimeMillis()
        fun touch(action:Int,dy:Long,y:Float){
            val event=MotionEvent.obtain(start,start+dy,action,318f,y,0)
            try{f.compact.dispatchTouchEvent(event)}finally{event.recycle()}
        }
        touch(MotionEvent.ACTION_DOWN,0,25f)
        assertNull(f.picker.parent)
        touch(MotionEvent.ACTION_MOVE,16,0f)
        touch(MotionEvent.ACTION_MOVE,32,-130f)
        f.layout()
        assertTrue(f.picker.expansionProgress in 0.10f..0.95f)
        assertSame(f.picker,f.filterRow.parent)
        assertEquals(1,f.countTag(f.host,"film-filter-scroll"))
        assertEquals(127,f.filters.scrollX)
        touch(MotionEvent.ACTION_UP,48,-160f)
        f.settle()
        assertTrue(f.picker.isExpanded)
        assertEquals(1f,f.picker.expansionProgress,.01f)
    }

    @Test fun firstVisibleRollFollowsTheDragBothWaysWithoutFading(){
        val f=Fixture()
        val card=f.cards.getValue("sample_0")
        val start=IntArray(2)
        card.getLocationInWindow(start)
        f.attach()
        fun cardY():Int=IntArray(2).also{card.getLocationInWindow(it)}[1]
        f.picker.preview(100f);f.layout()
        val partialY=cardY()
        assertTrue(partialY<start[1])
        assertEquals(1f,card.alpha,0f)
        f.picker.preview(200f);f.layout()
        assertTrue(cardY()<partialY)
        assertEquals(1f,card.alpha,0f)
        f.picker.preview(100f);f.layout()
        assertEquals(partialY,cardY())
        assertEquals(1,f.countTag(f.host,"sample_0"))
        f.picker.completeDrag(false);f.settle()
        assertEquals(start[1],cardY())
    }

    @Test fun reachingFullKeepsGridAtThreeColumnsAndTapAppliesWithoutDone(){
        val f=Fixture()
        f.attach();f.picker.expand();f.settle()
        assertEquals(3,f.cards.values.take(3).map{it.left}.toSet().size)
        assertEquals(f.cards.getValue("sample_0").left,f.cards.getValue("sample_3").left)
        assertTrue(f.cards.getValue("sample_3").top>f.cards.getValue("sample_0").top)
        f.picker.pick("sample_4",f.cards.getValue("sample_4"))
        assertEquals("sample_4",f.chosen)
        assertEquals(1,f.applies)
        f.picker.pick("sample_5",f.cards.getValue("sample_5"))
        assertEquals(1,f.applies)
        f.settle()
        assertEquals(1,f.host.childCount)
    }

    @Test fun pickedCardReturnsDirectlyToTheCompactStripAfterExpandedScroll(){
        val f=Fixture(shared=true)
        f.filters.scrollTo(130,0)
        f.attach();f.picker.expand();f.settle()
        val grid=f.picker.findViewWithTag<ScrollView>("film-stock-grid")
        grid.scrollTo(0,360)
        val picked=f.cards.getValue("sample_15")
        f.picker.pick("sample_15",picked)
        assertEquals("sample_15",f.chosen)
        val destination=checkNotNull(f.picker.pickedCompactScroll)
        assertTrue(destination>0)
        f.settle()
        assertSame(f.strip,picked.parent)
        assertEquals(destination,f.carousel.scrollX)
        assertEquals(f.carousel.width/2f,(picked.left+picked.right)/2f-f.carousel.scrollX,1f)
        assertEquals(130,f.filters.scrollX)
        f.settle()
        assertEquals(destination,f.carousel.scrollX)
    }

    @Test fun pickingTheOnlyFilteredRollStaysAtStartWithoutBlankSlot(){
        val f=Fixture(shared=true)
        f.attach();f.picker.expand();f.settle()
        f.rows=f.rows.takeLast(1)
        f.picker.refreshChoices();f.layout()
        val id=f.rows.single().id
        val picked=f.cards.getValue(id)
        f.picker.pick(id,picked)
        f.settle()
        assertEquals(id,f.chosen)
        assertEquals(1,f.strip.childCount)
        assertEquals(0,f.carousel.scrollX)
        assertEquals(0,picked.left)
        assertTrue(picked.right<=f.carousel.width)
    }

    @Test fun firstAndLastRollsReturnToNaturalStripEdgesWithoutArtificialSlots(){
        for(first in listOf(true,false)){
            val f=Fixture(shared=true)
            assertEquals(0,f.strip.paddingLeft)
            assertEquals(0,f.strip.paddingRight)
            assertEquals(0,f.cards.values.first().left)
            f.attach();f.picker.expand();f.settle()
            val id=if(first)f.rows.first().id else f.rows.last().id
            val picked=f.cards.getValue(id)
            f.picker.pick(id,picked);f.settle()
            assertEquals(id,f.chosen)
            val limit=(f.strip.width-f.carousel.width).coerceAtLeast(0)
            val expected=if(first)0 else limit
            assertEquals(expected,f.picker.pickedCompactScroll)
            assertEquals(expected,f.carousel.scrollX)
            assertTrue(picked.left>=f.carousel.scrollX)
            assertTrue(picked.right<=f.carousel.scrollX+f.carousel.width)
            val trailingMargin=(picked.layoutParams as ViewGroup.MarginLayoutParams).marginEnd
            assertEquals(if(first)0 else trailingMargin,
                if(first)picked.left-f.carousel.scrollX else f.carousel.width-(picked.right-f.carousel.scrollX))
        }
    }

    @Test fun filteringReusesTheSameRowAndCardsAndDoesNotApplyStock(){
        val f=Fixture()
        f.filters.scrollTo(138,0)
        f.attach();f.picker.expand();f.settle()
        f.rows=f.rows.drop(5)
        f.picker.refreshChoices();f.layout()
        assertSame(f.picker,f.filterRow.parent)
        assertEquals(138,f.filters.scrollX)
        val deck=f.picker.findViewWithTag<FrameLayout>("film-stock-deck")
        assertEquals(16,deck.childCount)
        assertSame(deck,f.cards.getValue("sample_5").parent)
        assertEquals("sample_0",f.chosen)
        assertEquals(0,f.applies)
        f.picker.dismiss(false);f.layout()
        assertSame(f.filterRow,f.filters.parent)
        assertSame(f.strip,f.cards.getValue("sample_5").parent)
        assertEquals(138,f.filters.scrollX)
    }

    @Test fun cancellationAtSmallProgressRestoresViewsWithoutApplyingStock(){
        val f=Fixture()
        f.filters.scrollTo(94,0)
        f.attach()
        f.picker.preview(24f);f.layout()
        val scrim=f.picker.findViewWithTag<View>("film-stock-scrim")
        assertTrue(scrim.alpha<.12f)
        assertEquals(f.picker.expansionProgress,scrim.alpha,.001f)
        f.picker.completeDrag(false);f.settle()
        assertSame(f.compact,f.filterRow.parent)
        assertEquals(94,f.filters.scrollX)
        assertEquals(1,f.host.childCount)
        assertEquals(0,f.applies)
    }

    @Test fun pickerSurfaceCoversStatusInsetWhileTitleStaysInset(){
        val f=Fixture()
        f.editor.setPadding(0,42,0,0)
        f.layout()
        f.attach()
        val header=f.picker.findViewWithTag<View>("film-stock-header")
        val sheet=f.picker.findViewWithTag<View>("film-stock-sheet")
        val title=f.picker.findViewWithTag<View>("film-stock-title")
        val scrim=f.picker.findViewWithTag<View>("film-stock-scrim")
        f.picker.preview(120f);f.layout()
        assertTrue(header.top>0)
        assertEquals(header.top.toFloat(),f.picker.height*scrim.scaleY,1.01f)
        val partial=header.top
        f.picker.preview(200f);f.layout()
        assertTrue(header.top<partial)
        f.picker.preview(120f);f.layout()
        assertEquals(partial,header.top)
        f.picker.expand();f.settle()
        assertEquals(0,header.top)
        assertEquals(0f,sheet.y,0f)
        assertEquals(
            (header.background as android.graphics.drawable.ColorDrawable).color,
            (sheet.background as android.graphics.drawable.ColorDrawable).color
        )
        assertEquals(42f,title.y,.01f)
        assertEquals(0f,scrim.scaleY,0f)
    }

    @Test fun verticalScrollHasAnIndependentExpandedViewport(){
        val f=Fixture()
        f.filters.scrollTo(111,0)
        f.attach();f.picker.expand();f.settle()
        val grid=f.picker.findViewWithTag<ScrollView>("film-stock-grid")
        grid.scrollTo(0,460)
        assertTrue(grid.scrollY>0)
        assertEquals(111,f.filters.scrollX)
        assertSame(f.picker,f.filterRow.parent)
        f.picker.findViewWithTag<View>("film-stock-top").performClick()
        assertTrue(f.picker.isExpanded)
        assertEquals(0,f.applies)
        f.picker.dismiss(false)
    }

    @Test fun pullingDownKeepsTheArtworkScaleAndTheOriginalCard(){
        val f=Fixture()
        val card=f.cards.getValue("sample_0")
        val artwork=android.graphics.drawable.ColorDrawable(android.graphics.Color.RED).apply{setBounds(0,0,48,48)}
        card.setCompoundDrawables(null,artwork,null,null)
        f.attach();f.picker.expand();f.settle()
        val grid=f.picker.findViewWithTag<ScrollView>("film-stock-grid")
        val parent=card.parent
        val start=SystemClock.uptimeMillis()
        fun touch(action:Int,ms:Long,y:Float){
            val e=MotionEvent.obtain(start,start+ms,action,60f,y,0)
            try{grid.dispatchTouchEvent(e)}finally{e.recycle()}
        }
        fun cardY()=IntArray(2).also{card.getLocationInWindow(it)}[1]
        val openY=cardY()
        touch(MotionEvent.ACTION_DOWN,0,24f)
        touch(MotionEvent.ACTION_MOVE,20,124f)
        val partlyClosedY=cardY()
        assertTrue(f.picker.expansionProgress in 0.05f..0.95f)
        assertTrue(partlyClosedY>openY)
        touch(MotionEvent.ACTION_MOVE,40,175f)
        assertTrue(cardY()>partlyClosedY)
        assertSame(parent,card.parent)
        assertSame(artwork,card.compoundDrawables[1])
        assertEquals(48,artwork.bounds.width())
        assertEquals(48,artwork.bounds.height())
        assertEquals(1f,card.scaleX,0f)
        assertEquals(1f,card.scaleY,0f)
        touch(MotionEvent.ACTION_MOVE,60,124f)
        assertTrue(kotlin.math.abs(partlyClosedY-cardY())<=1)
        touch(MotionEvent.ACTION_CANCEL,80,124f)
        f.settle()
        assertTrue(kotlin.math.abs(openY-cardY())<=1)
        assertEquals(1f,card.scaleX,0f)
        assertEquals(1f,card.scaleY,0f)
        f.picker.dismiss();f.settle()
        assertSame(f.strip,card.parent)
        assertSame(artwork,card.compoundDrawables[1])
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun stickyHeaderIsOpaqueAndScrolledCardsStayInsideTheViewport(){
        val f=Fixture(ids=(0..56).map { "sample_$it" })
        f.attach();f.picker.expand();f.settle()
        val grid=f.picker.findViewWithTag<ScrollView>("film-stock-grid")
        val header=f.picker.findViewWithTag<View>("film-stock-header")
        val title=f.picker.findViewWithTag<View>("film-stock-title")
        val headerPaint=header.background as android.graphics.drawable.ColorDrawable
        assertEquals(255,android.graphics.Color.alpha(headerPaint.color))
        assertEquals(1f,header.alpha,0f)
        assertEquals(grid.top,header.bottom)
        assertTrue(header.top<=title.y)
        assertTrue(f.filterRow.y+f.filterRow.height<=header.bottom)
        assertTrue(f.picker.indexOfChild(grid)<f.picker.indexOfChild(header))
        assertTrue(f.picker.indexOfChild(header)<f.picker.indexOfChild(title))
        assertTrue(f.picker.indexOfChild(header)<f.picker.indexOfChild(f.filterRow))
        val card = f.cards.getValue("sample_30")
        card.setBackgroundColor(android.graphics.Color.MAGENTA)
        grid.scrollTo(0,card.top)
        assertTrue(grid.scrollY > grid.height)
        assertEquals(grid.top,header.bottom)
        val pixels = android.graphics.Bitmap.createBitmap(f.picker.width, f.picker.height, android.graphics.Bitmap.Config.ARGB_8888)
        f.picker.draw(android.graphics.Canvas(pixels))
        assertEquals(android.graphics.Color.MAGENTA, pixels.getPixel(card.left + 6, grid.top + card.height - 6))
        assertEquals(headerPaint.color, pixels.getPixel(card.left + 6, grid.top - 2))
        pixels.recycle()
    }

    @Test fun longLabelsAndSelectedRingUseExactlyTheSameBoxDuringAReversedGesture(){
        val f=Fixture(shared=true,carouselWidth=334)
        val initial=f.cards.getValue("sample_0")
        val initialBackground=initial.background
        val cardBox=initial.width to initial.height
        val lines=(0 until initial.lineCount).map{initial.layout.getLineEnd(it)}
        fun same(){
            assertEquals(cardBox,initial.width to initial.height)
            assertEquals(lines,(0 until initial.lineCount).map{initial.layout.getLineEnd(it)})
            assertSame(initialBackground,initial.background)
            assertTrue(initial.isSelected)
        }
        f.attach()
        f.picker.preview(25f);f.layout();same()
        f.picker.preview(160f);f.layout();same()
        f.picker.preview(25f);f.layout();same()
        f.picker.completeDrag(false);f.settle();same()
        assertSame(f.strip,initial.parent)
    }

    @Test fun pickingAnotherStockMovesTheSelectedStateWithoutRestoringTheOldRing(){
        val f=Fixture(shared=true)
        val old=f.cards.getValue("sample_0")
        val next=f.cards.getValue("sample_1")
        val oldSelected=old.background.current
        val nextUnselected=next.background.current
        f.attach();f.picker.expand();f.settle()
        f.picker.pick("sample_1",next);f.settle()
        assertFalse(old.isSelected)
        assertTrue(next.isSelected)
        assertSame(f.strip,next.parent)
        assertNotSame(oldSelected,old.background.current)
        assertNotSame(nextUnselected,next.background.current)
    }

    @Test fun backToTopIsAnAccessibleIconThatOnlyShowsAfterScrolling(){
        val f=Fixture(shared=true)
        f.attach();f.picker.expand();f.settle()
        val grid=f.picker.findViewWithTag<ScrollView>("film-stock-grid")
        val top=f.picker.findViewWithTag<ImageButton>("film-stock-top")
        assertEquals(View.GONE,top.visibility)
        assertNotNull(top.drawable)
        assertTrue(top.contentDescription.isNotBlank())
        assertEquals(FilmroomPalette.onAccent,top.imageTintList?.defaultColor)
        val plate=(top.background as android.graphics.drawable.RippleDrawable).getDrawable(0)
                as android.graphics.drawable.GradientDrawable
        assertEquals(FilmroomPalette.accent,plate.color?.defaultColor)
        grid.scrollTo(0,390)
        f.layout()
        assertTrue("scroll=${grid.scrollY} viewport=${grid.height}",grid.scrollY>0)
        assertEquals("scroll=${grid.scrollY} viewport=${grid.height}",View.VISIBLE,top.visibility)
        grid.scrollTo(0, grid.getChildAt(0).height)
        val last = f.cards.getValue("sample_20")
        assertTrue(grid.top + last.bottom - grid.scrollY <= top.y)
        assertTrue(top.performClick())
        assertTrue(f.picker.isExpanded)
        assertEquals(0,f.applies)
    }

    @Test fun allCatalogStocksHaveExactlyOneReviewedStyle() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val catalog = app.assets.open("engine-data/profile_catalog.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONArray("profiles")
        }
        val stocks = (0 until catalog.length()).map { catalog.getJSONObject(it) }
            .filter { it.getString("kind") in setOf("negative", "reversal") }.map { it.getString("id") }
        val mapped = FilmStyle.entries.flatMap { it.stockIds.toList() }
        assertEquals(stocks.sorted(), mapped.sorted())
        assertEquals(listOf(32, 30, 11, 8, 22, 8, 12, 0), FilmStyle.entries.map { it.stockIds.size })
        assertEquals(FilmStyle.NATURAL, FilmStyle.of("kodak_portra_160"))
        assertEquals(FilmStyle.NATURAL, FilmStyle.of("kodak_portra_800"))
        assertEquals(FilmStyle.BRIGHT, FilmStyle.of("cinestill_800t"))
        assertEquals(FilmStyle.OTHER, FilmStyle.of("future_stock"))
        assertNull(FilmStyle.of("none"))
        val bw = FilmStyle.SOFT_BW.stockIds.toSet() + FilmStyle.HARD_BW.stockIds
        assertEquals(dev.filmroom.model.FilmProfileCapabilities.monochromeFilms, bw)
    }

    private val mixed = listOf("none", "fujifilm_c200", "kodak_vision3_500t", "kodak_portra_400",
        "kodak_ektachrome_e100g", "ilford_delta_100", "kodak_portra_160", "kodak_portra_800",
        "kodak_tri_x_400", "fujifilm_superia_200", "ilford_hp5_plus_400", "kodak_tmax_400")

    @Test fun groupingLendsTheSameCardsAndOnlyReordersTheExpandedDeck() {
        val f = Fixture(shared = true, ids = mixed)
        f.attach()
        f.picker.expand()
        f.settle()
        val deck = f.picker.findViewWithTag<FrameLayout>("film-stock-deck")
        val toggle = f.picker.findViewWithTag<Switch>("film-stock-group-by-style")
        assertFalse(toggle.isChecked)
        assertEquals(mixed, deck.children.map { it.tag }.toList())
        toggle.performClick()
        f.layout()
        f.settle()
        val natural = deck.findViewWithTag<TextView>("film-style:NATURAL")
        val first = f.cards.getValue("kodak_portra_400")
        assertTrue(natural.isAccessibilityHeading)
        assertTrue(first.top > natural.bottom)
        assertEquals(first.top, f.cards.getValue("kodak_portra_800").top)
        assertTrue(f.cards.getValue("none").isSelected)
        assertEquals(7, deck.children.count { it.isAccessibilityHeading })
        assertEquals(mixed.size + 7, deck.childCount)
        assertEquals(0, f.applies)
        assertSame(deck, first.parent)
        assertEquals(1, f.countTag(f.host, "kodak_portra_400"))
        val last = f.cards.getValue(mixed.last())
        f.picker.pick(mixed.last(), last)
        f.settle()
        assertEquals(1, f.applies)
        assertTrue(last.isSelected)
        assertEquals(mixed, f.strip.children.map { it.tag }.toList())
        assertTrue(last.left >= f.carousel.scrollX && last.right <= f.carousel.scrollX + f.carousel.width)
        assertEquals("none", f.cards.getValue("none").text.toString())
        assertEquals(0, f.countTag(f.host, "film-stock-group-by-style"))
        val reopened = Fixture(ids = mixed)
        reopened.attach()
        reopened.picker.expand()
        reopened.settle()
        assertTrue(reopened.picker.findViewWithTag<Switch>("film-stock-group-by-style").isChecked)
        reopened.picker.dismiss(false)
    }

    @Test fun pickingDuringReflowRestoresTheTouchedStockAndRemovesAllTransforms() {
        val f = Fixture(shared = true, ids = mixed)
        f.attach()
        f.picker.expand()
        f.settle()
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        f.picker.findViewWithTag<Switch>("film-stock-group-by-style").performClick()
        f.layout()
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        val id = "kodak_portra_400"
        val card = f.cards.getValue(id)
        val before = card.y
        assertNotEquals(0f, card.translationY)
        f.picker.pick(id, card)
        assertEquals(before, card.y, 1f)
        repeat(24) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        f.settle()
        assertEquals(id, f.chosen)
        assertEquals(1, f.applies)
        assertEquals(mixed, f.strip.children.map { it.tag }.toList())
        assertTrue(f.strip.children.all { it.visibility == View.VISIBLE && it.alpha == 1f &&
            it.translationX == 0f && it.translationY == 0f && it.translationZ == 0f })
    }

    @Test fun switchingMidMotionAndFilteringNeverLeavesStaleCardsOrEmptyHeaders() {
        val f = Fixture(shared = true, ids = mixed)
        f.attach()
        f.picker.expand()
        f.settle()
        val deck = f.picker.findViewWithTag<FrameLayout>("film-stock-deck")
        val toggle = f.picker.findViewWithTag<Switch>("film-stock-group-by-style")
        val card = f.cards.getValue("kodak_portra_400")
        val initialY = card.y
        // Step vsync explicitly so the test observes intermediate, not just final, positions.
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        toggle.performClick()
        f.layout()
        repeat(4) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        assertTrue("Card moves between rows: $initialY -> ${card.y} -> ${card.top}",
            card.y > minOf(initialY,card.top.toFloat()) && card.y < maxOf(initialY,card.top.toFloat()))
        val midwayY = card.y
        toggle.performClick()
        f.layout()
        assertEquals(midwayY, card.y, 1f)
        repeat(24) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        f.settle()
        assertEquals(mixed, deck.children.map { it.tag }.toList())
        assertEquals(initialY, card.y, 0f)
        toggle.performClick()
        f.layout()
        f.rows = f.rows.filter { it.id.startsWith("ilford") }
        f.picker.refreshChoices()
        f.settle()
        assertEquals(listOf("film-style:HARD_BW", "ilford_delta_100", "ilford_hp5_plus_400"),
            deck.children.map { it.tag }.toList())
        assertTrue(deck.children.all { it.alpha == 1f && it.translationY == 0f })
        f.rows = emptyList()
        f.picker.refreshChoices()
        f.settle()
        assertEquals(0, deck.childCount)
        assertEquals(View.VISIBLE, f.picker.findViewWithTag<View>("film-stock-empty-expanded").visibility)
        f.picker.dismiss(false)
        assertEquals(0, f.applies)
    }
}
