package dev.filmroom.ui

import android.app.Activity
import android.graphics.Canvas
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.view.Gravity
import android.widget.GridView
import android.widget.TextView
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[30])
class FilmPickerOverlayHostTest {
    @Test fun threeColumnsFilterWithoutChangingSelectionAndTapAppliesWithoutDone() {
        val a=Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor=View(a)
        val host=FrameLayout(a).apply{addView(editor,FrameLayout.LayoutParams(-1,-1))}
        a.setContentView(host)
        val all=listOf(FilmPickerChoice("none","No stock"),FilmPickerChoice("kodak_portra_400","Kodak Portra 400"),
            FilmPickerChoice("ilford_hp5_plus_400","Ilford HP5 Plus 400"),FilmPickerChoice("kodak_ektar_100","Kodak Ektar 100"))
        var chosen=all[1].id
        var confined=false
        var applies=0
        val view=FilmPickerOverlay(a,editor,{if(confined)all.takeLast(2)else all},{chosen},{true},
            { changed-> TextView(a).apply{tag="test-filter";setOnClickListener{confined=true;changed()}} },
            { chosen=it;applies++ },{})
        host.addView(view,FrameLayout.LayoutParams(-1,-1))
        view.expand(240f)
        val grid=view.findViewWithTag<GridView>("film-stock-grid")
        assertEquals(3,grid.numColumns)
        assertEquals(4,grid.count)
        view.findViewWithTag<View>("test-filter").performClick()
        assertEquals(2,grid.count)
        assertEquals(all[1].id,chosen)
        assertEquals(0,applies)
        val row=grid.adapter.getView(0,null,grid)
        assertTrue(grid.performItemClick(row,0,0))
        assertEquals(all[2].id,chosen)
        assertEquals(1,applies)
        assertFalse("Tapping a stock applies it and starts dismissing the sheet",view.isExpanded)
        grid.performItemClick(grid.adapter.getView(1,null,grid),1,1)
        assertEquals("A second tap during exit cannot apply a different stock",all[2].id,chosen)
        assertEquals(1,applies)
        view.dismiss(false)
        assertEquals(1,host.childCount)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,editor.importantForAccessibility)
    }

    @Test fun pullingDownAtTheTopClosesWithoutSelecting() {
        val a=Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor=View(a)
        val host=FrameLayout(a).apply{addView(editor,FrameLayout.LayoutParams(-1,-1))}
        a.setContentView(host)
        val one=FilmPickerChoice("kodak_portra_400","Kodak Portra 400")
        var applies=0
        val view=FilmPickerOverlay(a,editor,{listOf(one)},{one.id},{true},{View(a)},{applies++},{})
        host.addView(view,FrameLayout.LayoutParams(-1,-1));view.expand(200f)
        val grid=view.findViewWithTag<GridView>("film-stock-grid")
        val down=1000L
        fun touch(action:Int,y:Float,delta:Long){
            val e=MotionEvent.obtain(down,down+delta,action,36f,y,0)
            grid.dispatchTouchEvent(e);e.recycle()
        }
        touch(MotionEvent.ACTION_DOWN,22f,0)
        touch(MotionEvent.ACTION_MOVE,22f+120*a.resources.displayMetrics.density,32)
        touch(MotionEvent.ACTION_UP,22f+120*a.resources.displayMetrics.density,64)
        assertFalse(view.isExpanded)
        assertEquals(0,applies)
        view.dismiss(false)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,editor.importantForAccessibility)
    }
    @Test
    @Config(sdk=[29, 30])
    fun android10And11BlendBackdropOrKeepOnlyProgressiveScrim() {
        for (captureFails in listOf(false, true)) {
            val a=Robolectric.buildActivity(Activity::class.java).setup().get()
            val editor=object:View(a) {
                override fun draw(canvas:Canvas) {
                    if(captureFails) throw IllegalStateException("Snapshot not supported")
                    super.draw(canvas)
                }
            }
            val host=FrameLayout(a).apply{addView(editor,FrameLayout.LayoutParams(-1,-1))}
            a.setContentView(host)
            host.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720,View.MeasureSpec.EXACTLY))
            host.layout(0,0,360,720)
            val one=FilmPickerChoice("kodak_portra_400","Kodak Portra 400")
            val view=FilmPickerOverlay(a,editor,{listOf(one)},{one.id},{true},{View(a)},{},{})
            host.addView(view,FrameLayout.LayoutParams(-1,-1))
            view.preview(200f,50f)
            val frozen=view.findViewWithTag<ImageView>("film-stock-frozen")
            val scrim=view.findViewWithTag<View>("film-stock-scrim")
            if(captureFails){
                assertEquals(View.GONE,frozen.visibility)
                assertEquals(view.expansionProgress,scrim.alpha,.001f)
                assertTrue(scrim.alpha<.5f)
            }else{
                assertEquals(View.VISIBLE,frozen.visibility)
                assertNotNull(frozen.drawable)
                assertEquals(view.expansionProgress,frozen.alpha,.001f)
                view.preview(200f,10f)
                assertEquals(view.expansionProgress,frozen.alpha,.001f)
                assertTrue(frozen.alpha<.1f)
            }
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,editor.importantForAccessibility)
            view.dismiss(false)
            assertNull(frozen.drawable)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,editor.importantForAccessibility)
        }
    }

    @Test fun returnToTopNeverDismissesOrAppliesAStock() {
        val a=Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor=View(a)
        val host=FrameLayout(a).apply{addView(editor,FrameLayout.LayoutParams(-1,-1))}
        a.setContentView(host)
        val choices=(0..55).map{FilmPickerChoice("stock_$it","Test stock $it")}
        var applies=0
        val view=FilmPickerOverlay(a,editor,{choices},{choices[0].id},{true},{View(a)},{applies++},{})
        host.addView(view,FrameLayout.LayoutParams(-1,-1));view.expand(200f)
        val grid=view.findViewWithTag<GridView>("film-stock-grid")
        grid.setSelection(27)
        view.findViewWithTag<View>("film-stock-top").performClick()
        assertTrue(view.isExpanded)
        assertEquals(0,applies)
        view.dismiss(false)
    }

    @Test fun compactControlsAreTheSameLiveViewsDuringDragAndReturnOnCancellation() {
        val a=Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor=FrameLayout(a)
        val host=FrameLayout(a).apply{addView(editor,FrameLayout.LayoutParams(-1,-1))}
        fun layout(){
            host.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720,View.MeasureSpec.EXACTLY))
            host.layout(0,0,360,720)
        }
        val compact=LinearLayout(a).apply{orientation=LinearLayout.VERTICAL}
        editor.addView(compact,FrameLayout.LayoutParams(360,150,Gravity.BOTTOM))
        val stock=FilmPickerChoice("kodak_portra_400","Kodak Portra 400")
        val filter=HorizontalScrollView(a).apply{tag="film-filter-scroll";addView(TextView(a).apply{text="Existing"})}
        compact.addView(filter,LinearLayout.LayoutParams(315,40))
        val strip=LinearLayout(a).apply{orientation=LinearLayout.HORIZONTAL}
        val card=TextView(a).apply{tag=stock.id;text=stock.name;isClickable=true}
        strip.addView(card,LinearLayout.LayoutParams(100,95))
        compact.addView(HorizontalScrollView(a).apply{tag="film-picker-compact-cards";addView(strip)},
            LinearLayout.LayoutParams(360,95))
        a.setContentView(host)
        val overlay=FilmPickerOverlay(a,editor,{listOf(stock)},{stock.id},{true},
            {TextView(a).apply{text="Expanded filters"}},{},{})
        overlay.bindCompact(compact)
        host.addView(overlay,FrameLayout.LayoutParams(-1,-1))
        layout()
        val floating=overlay.findViewWithTag<FrameLayout>("film-stock-shared")
        val scrim=overlay.findViewWithTag<View>("film-stock-scrim")
        overlay.preview(570f,0f)
        assertEquals(0f,overlay.expansionProgress,.001f)
        assertEquals(0f,scrim.alpha,.001f)
        assertSame(floating,filter.parent)
        assertSame(floating,card.parent)
        val atRestY=card.translationY
        overlay.preview(570f,170f)
        assertEquals(170f/570f,overlay.expansionProgress,.001f)
        assertTrue(card.translationY<atRestY)
        assertEquals(overlay.expansionProgress,scrim.alpha,.001f)
        overlay.preview(570f,20f)
        assertTrue(card.translationY>atRestY-50f)
        overlay.dismiss(false)
        assertSame(compact,filter.parent)
        assertSame(strip,card.parent)
        assertTrue(card.isClickable)
        assertEquals(1,host.childCount)
    }
}
