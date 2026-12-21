package dev.filmroom.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** Tap-only browser: two whole cards and half the next card hint that more can be browsed. */
class FilmStockScrollView @JvmOverloads constructor(context:Context,private val preferredCardWidth:Int,private val artworkEdgeDp:Int=72):HorizontalScrollView(context) {
    /** Full, unfiltered catalog. Its tallest wrapped label determines every filter height. */
    var heightReferenceCards:List<View> = emptyList()
    internal var sharePickerCardSize=false
    internal var pickerCardWidth=0
        private set
    internal var pickerCardHeight=0
        private set
    internal var pickerSlotPitch=0f
        private set

    private var pickerRestoreX:Int?=null

    internal fun restoreAfterPicker(x:Int){
        pickerRestoreX=x
        requestLayout()
    }

    override fun onLayout(changed:Boolean,left:Int,top:Int,right:Int,bottom:Int){
        super.onLayout(changed,left,top,right,bottom)
        pickerRestoreX?.let{x->
            pickerRestoreX=null
            scrollTo(x,0)
        }
    }

    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
        val strip=getChildAt(0) as? ViewGroup
        if(strip?.childCount==1&&strip.getChildAt(0).tag=="film-picker-placeholder"){
            super.onMeasure(widthMeasureSpec,heightMeasureSpec)
            return
        }
        val available=if(View.MeasureSpec.getMode(widthMeasureSpec)==View.MeasureSpec.UNSPECIFIED)preferredCardWidth
            else (View.MeasureSpec.getSize(widthMeasureSpec)-paddingLeft-paddingRight).coerceAtLeast(1)
        (getChildAt(0) as? ViewGroup)?.let{cards->
            val first=heightReferenceCards.firstOrNull() ?: cards.getChildAt(0)
            val margins=first?.layoutParams as? ViewGroup.MarginLayoutParams
            val density=resources.displayMetrics.density
            fun dp(n:Int)=(n*density).roundToInt()
            val gap=if(sharePickerCardSize)dp(4) else (margins?.marginStart ?: 0)+(margins?.marginEnd ?: 0)
            // Centering space belongs to the scrolling contents, not to the card measurement.
            val viewport=if(sharePickerCardSize)available
                else (available-cards.paddingLeft-cards.paddingRight).coerceAtLeast(1)
            val scale=resources.configuration.fontScale
            // Large accessibility text may show fewer items rather than clipped or tiny labels.
            val readable=if(scale>1.35f)(112*density*scale).roundToInt() else (48*density).roundToInt()
            val ideal=((viewport-2*gap)/2.5f).coerceAtLeast(readable.toFloat()).coerceAtMost(viewport.toFloat())
            // Preserve the horizontal strip's familiar pitch, but give the actual card the
            // same bounds it will occupy in the three-column picker. Use the spare width
            // as margin, not as a wider text layout or a wider selected background.
            val sharedWidth=minOf(ideal.toInt(),(viewport-dp(24)-2*dp(7)).coerceAtLeast(3)/3).coerceAtLeast(1)
            if(sharePickerCardSize){
                pickerCardWidth=sharedWidth
                pickerSlotPitch=ideal+gap
                val hasStock=(0 until cards.childCount).any{cards.getChildAt(it).tag!="film-filter-empty"}
                val inset=if(hasStock)FilmPickerMotion.compactCenterInset(viewport,sharedWidth) else 0
                cards.clipToPadding=false
                if(cards.paddingLeft!=inset||cards.paddingRight!=inset)
                    cards.setPadding(inset,cards.paddingTop,inset,cards.paddingBottom)
            }
            fun sizeArtwork(card:View,width:Int){
                (card as? TextView)?.let { label ->
                    label.compoundDrawables[1]?.let { art ->
                        val edge=minOf((artworkEdgeDp*density).roundToInt(),(width-label.paddingLeft-label.paddingRight).coerceAtLeast(1))
                        if(art.bounds.width()!=edge){art.setBounds(0,0,edge,edge);label.setCompoundDrawables(null,art,null,null)}
                    }
                }
            }
            // Measure the whole catalog at the narrowest rounded slot. Filtering changes
            // neither the height nor the preview area; orientation/font changes remeasure it.
            val stableHeight=heightReferenceCards.maxOfOrNull { card ->
                val width=if(sharePickerCardSize)sharedWidth else ideal.toInt().coerceAtLeast(1)
                sizeArtwork(card,width)
                card.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
                card.measuredHeight
            }
            if(sharePickerCardSize)pickerCardHeight=stableHeight ?: 0
            for(index in 0 until cards.childCount){
                val card=cards.getChildAt(index)
                val empty=card.tag=="film-filter-empty"
                val slot=((index+1)*ideal).roundToInt()-(index*ideal).roundToInt()
                val width=if(empty)viewport else if(sharePickerCardSize)sharedWidth else slot
                val height=stableHeight ?: card.layoutParams.height
                val layout=card.layoutParams
                val margin=layout as? ViewGroup.MarginLayoutParams
                val endGap=if(empty)0 else gap+(slot-width).coerceAtLeast(0)
                val changeMargin=sharePickerCardSize&&margin!=null&&margin.marginEnd!=endGap
                if(layout.width!=width||layout.height!=height||changeMargin){
                    layout.width=width;layout.height=height
                    if(changeMargin)margin?.marginEnd=endGap
                    card.layoutParams=layout
                }
                sizeArtwork(card,width)
            }
        }
        super.onMeasure(widthMeasureSpec,heightMeasureSpec)
    }
}

/** The selection ring belongs to the card itself, in both layouts. */
internal fun filmPickerCardBackground(context:Context):StateListDrawable {
    val density=context.resources.displayMetrics.density
    fun tile(selected:Boolean)=GradientDrawable().apply{
        cornerRadius=12f*density
        setColor(if(selected)FilmroomPalette.raised else Color.TRANSPARENT)
        if(selected)setStroke(density.roundToInt().coerceAtLeast(1),FilmroomPalette.accent)
    }
    return StateListDrawable().apply{
        addState(intArrayOf(android.R.attr.state_selected),tile(true))
        addState(intArrayOf(),tile(false))
        setEnterFadeDuration(110)
        setExitFadeDuration(110)
    }
}
