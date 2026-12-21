package dev.filmroom.ui

import android.app.Activity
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
import android.widget.TextView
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
    private class Fixture(shared:Boolean=false,carouselWidth:Int=360) {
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
        val cards=(0..20).associate{
            val k="sample_$it";k to TextView(a).apply{
                tag=k;text=k;layoutParams=LinearLayout.LayoutParams(108,100)
                if(shared){
                    text=when(it){0->"Kodak\nHigh Definition 400";1->"Kodak\nPro Image 100";else->k}
                    gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    setPadding(8,4,8,4)
                    background=filmPickerCardBackground(a)
                }
            }
        }
        var rows=cards.keys.map{FilmPickerChoice(it,it)}
        var chosen=rows[0].id
        var applies=0
        val source=FilmPickerCompactSource(compact,filterRow,filters,toggle,carousel,strip,cards,TextView(a))
        private val hostLayout=FrameLayout.LayoutParams(360,160,Gravity.BOTTOM)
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
            {chosen=it;applies++},{})
        fun attach(){host.addView(picker,FrameLayout.LayoutParams(-1,-1));layout()}
        fun layout(){
            host.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720,View.MeasureSpec.EXACTLY))
            host.layout(0,0,360,720)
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

    @Test fun stickyHeaderIsOpaqueAndScrolledCardsStayInsideTheViewport(){
        val f=Fixture()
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
        grid.scrollTo(0,200)
        assertTrue(grid.scrollY>0)
        assertEquals(android.graphics.Rect(0,0,grid.width,grid.height),grid.clipBounds)
        assertEquals(grid.top,header.bottom)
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
        assertTrue(top.performClick())
        assertTrue(f.picker.isExpanded)
        assertEquals(0,f.applies)
    }
}
