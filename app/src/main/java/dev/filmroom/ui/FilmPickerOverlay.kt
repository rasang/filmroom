package dev.filmroom.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.animation.PathInterpolator
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.filmroom.R
import kotlin.math.roundToInt

internal data class FilmPickerChoice(val id:String,val name:String)

/**
 * The compact selector lends its real row and stock cards for the lifetime of this window.
 * An item's grid slot is its only attached view, even midway or at rest when fully open.
 */
internal class FilmPickerOverlay(
    context:Context,
    private val editor:View,
    private val compact:FilmPickerCompactSource,
    private val choices:()->List<FilmPickerChoice>,
    private val current:()->String,
    private val editable:()->Boolean,
    private val choose:(String)->Unit,
    private val dismissed:()->Unit,
):FrameLayout(context) {
    private fun dp(n:Int)=(n*resources.displayMetrics.density).roundToInt()
    private fun clamp(x:Float)=x.coerceIn(0f,1f)
    private fun mix(a:Float,b:Float,p:Float)=a+(b-a)*p
    private val ease=PathInterpolator(.22f,.69f,.20f,1f)
    private val frozen=FilmPickerFallback(context)
    private val backdrop=FilmPickerBackdrop(editor,frozen)
    private val scrim=View(context).apply{
        tag="film-stock-scrim";alpha=0f;pivotY=0f
        background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x00171310,0x38171310))
    }
    private val pickerSurface=0xff242220.toInt()
    private val sheet=View(context).apply{
        tag="film-stock-sheet";alpha=0f
        setBackgroundColor(pickerSurface)
    }
    // Keep the sticky controls on their own solid surface, above the scrolling cards.
    private val headerSurface=View(context).apply{
        tag="film-stock-header"
        setBackgroundColor(pickerSurface)
        alpha=0f
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title=TextView(context).apply{
        gravity=Gravity.CENTER_VERTICAL;textSize=22f;setTextColor(FilmroomPalette.ink)
        typeface=Typeface.DEFAULT_BOLD;isAccessibilityHeading=true;tag="film-stock-title"
    }
    private val top=ImageButton(context).apply{
        contentDescription=context.getString(R.string.film_picker_top)
        tooltipText=contentDescription
        setImageResource(R.drawable.ic_film_picker_top)
        scaleType=ImageView.ScaleType.CENTER
        imageTintList=ColorStateList.valueOf(FilmroomPalette.onAccent)
        background=RippleDrawable(ColorStateList.valueOf(0x22181818),GradientDrawable().apply{
            shape=GradientDrawable.OVAL
            setColor(FilmroomPalette.accent)
        },null)
        elevation=dp(3).toFloat()
        setPadding(0,0,0,0)
        visibility=GONE
        tag="film-stock-top"
    }
    private val deck=FrameLayout(context).apply{tag="film-stock-deck";clipChildren=false;clipToPadding=false}
    private val drag=FilmPickerGestures(ViewConfiguration.get(context).scaledTouchSlop.toFloat(),dp(70).toFloat())
    private val grid=object:ScrollView(context){
        private var ownPull=false
        private var skipPull=false
        override fun dispatchTouchEvent(e:MotionEvent):Boolean{
            when(e.actionMasked){
                MotionEvent.ACTION_DOWN->{
                    ownPull=false;skipPull=false
                    drag.begin(e.rawX,e.rawY,!canScrollVertically(-1))
                }
                MotionEvent.ACTION_MOVE->if(committed&&!closing&&!skipPull&&e.pointerCount==1){
                    val distance=drag.expandedDistance(e.rawX,e.rawY,!canScrollVertically(-1))
                    if(distance>dp(6)||ownPull){
                        if(!ownPull){
                            val cancel=MotionEvent.obtain(e).apply{action=MotionEvent.ACTION_CANCEL}
                            super.dispatchTouchEvent(cancel);cancel.recycle();ownPull=true
                        }
                        showPull(distance)
                        return true
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN->{
                    skipPull=true
                    if(ownPull){ownPull=false;stopPull(false);return true}
                }
                MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->if(ownPull){
                    ownPull=false
                    stopPull(e.actionMasked==MotionEvent.ACTION_UP&&drag.dismiss())
                    return true
                }
            }
            return super.dispatchTouchEvent(e)
        }
    }.apply{
        tag="film-stock-grid";isVerticalScrollBarEnabled=false;overScrollMode=OVER_SCROLL_NEVER
        clipChildren=false;clipToPadding=false;addView(deck,FrameLayout.LayoutParams(-1,1))
    }
    private val empty=TextView(context).apply{
        tag="film-stock-empty-expanded";gravity=Gravity.CENTER;textSize=14f;setTextColor(FilmroomPalette.muted)
        text=FilmCatalogFilter.label("empty",dev.filmroom.i18n.L10n.language(context));visibility=GONE
    }
    private val rowStub=View(context)
    private val stripStub=View(context).apply{tag="film-picker-placeholder"}
    private var rowIndex=0
    private var rowParams:ViewGroup.LayoutParams?=null
    private var originalCards=emptyList<View>()
    private val originalLayout=hashMapOf<View,ViewGroup.LayoutParams>()
    private val originalColors=hashMapOf<String,ColorStateList>()
    private val originalSelected=hashMapOf<String,Boolean>()
    private val start=hashMapOf<String,RectF>()
    private var startRow=RectF()
    private var startDeck=RectF()
    private var sharedCardWidth=0
    private var sharedCardHeight=0
    private var compactSlotPitch=0f
    private var compactContentWidth=0
    private var choicesNow=emptyList<FilmPickerChoice>()
    private var filterScroll=0
    private var filmScroll=0
    private var selectedId=""
    internal var pickedCompactScroll:Int?=null
        private set
    private var fraction=0f
    internal val expansionProgress get()=fraction
    private var animator:ValueAnimator?=null
    private var mounted=false
    private var closing=false
    private var closed=false
    private var committed=false
    private var initialScrollPending=false
    private var initialFilterScrollPending=false
    private var filterChanged=false
    private var selectionChanged=false
    private var priorAccessibility=IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var laidGridWidth=0
    private var priorDeckScroll=0
    private var toggleExpanded=false
    val didOpen get()=committed
    val needsToolsRefresh get()=filterChanged||selectionChanged
    val isExpanded get()=committed&&!closing
    private val rowHeight get()=maxOf(sharedCardHeight,dp((118*resources.configuration.fontScale.coerceAtLeast(1f)).roundToInt()))
    private val gap get()=dp(7)
    private val pitch get()=rowHeight+gap
    private val headerTop get()=editor.paddingTop
    private val endRowY get()=headerTop+dp(51)
    private val endDeckY get()=endRowY+(startRow.height().roundToInt().coerceAtLeast(dp(40)))+dp(9)
    private val travel get()=(startRow.top-endRowY).coerceAtLeast(dp(170).toFloat())

    init{
        tag="film-stock-expanded";isClickable=true;isFocusable=true;clipChildren=false
        addView(frozen,LayoutParams(-1,-1));addView(scrim,LayoutParams(-1,-1));addView(sheet,LayoutParams(-1,-1))
        addView(grid,LayoutParams(-1,-1));addView(empty,LayoutParams(-1,dp(56)))
        addView(headerSurface,LayoutParams(-1,0))
        addView(title,LayoutParams(-1,dp(48)));addView(top,LayoutParams(dp(48),dp(48),Gravity.BOTTOM or Gravity.END).apply{marginEnd=dp(13);bottomMargin=dp(14)})
        grid.alpha=0f;title.alpha=0f
        top.setOnClickListener{it.haptic();grid.smoothScrollTo(0,0)}
        grid.setOnScrollChangeListener{_,_,_,_,_->updateTopVisibility()}
        title.setOnTouchListener{_,e->
            when(e.actionMasked){
                MotionEvent.ACTION_DOWN->drag.begin(e.rawX,e.rawY,true)
                MotionEvent.ACTION_MOVE->if(committed&&!closing&&e.pointerCount==1)showPull(drag.expandedDistance(e.rawX,e.rawY,true))
                MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL->stopPull(false)
                MotionEvent.ACTION_UP->stopPull(drag.dismiss())
            }
            true
        }
        setAccessibilityPaneTitle(context.getString(R.string.film_picker_title))
    }

    private fun bounds(view:View):RectF {
        val a=IntArray(2);val b=IntArray(2)
        view.getLocationInWindow(a)
        if(isLaidOut)getLocationInWindow(b) else (parent as? View)?.getLocationInWindow(b)
        val left=(a[0]-b[0]).toFloat();val top=(a[1]-b[1]).toFloat()
        return RectF(left,top,left+view.width,top+view.height)
    }

    private fun mount(){
        if(mounted||!isAttachedToWindow||compact.filterRow.width<=0)return
        mounted=true
        startRow=bounds(compact.filterRow)
        startDeck=bounds(compact.carousel)
        (compact.carousel as? FilmStockScrollView)?.takeIf{it.sharePickerCardSize}?.let{
            sharedCardWidth=it.pickerCardWidth
            sharedCardHeight=it.pickerCardHeight
            compactSlotPitch=it.pickerSlotPitch
        }
        if(compactSlotPitch<=0f){
            val first=compact.strip.getChildAt(0)
            val second=compact.strip.getChildAt(1)
            compactSlotPitch=if(first!=null&&second!=null)(second.left-first.left).toFloat()
                else first?.width?.toFloat() ?: 0f
        }
        originalCards=(0 until compact.strip.childCount).map{compact.strip.getChildAt(it)}
        filterScroll=compact.filters.scrollX;filmScroll=compact.carousel.scrollX
        for(v in originalCards){
            val id=v.tag as? String ?: continue
            if(id in compact.cards)start[id]=bounds(v)
        }
        for((id,c) in compact.cards){
            originalLayout[c]=c.layoutParams
            originalColors[id]=c.textColors
            originalSelected[id]=c.isSelected
        }
        compactContentWidth=compact.strip.width
        val w=(compactContentWidth-compact.strip.paddingLeft-compact.strip.paddingRight).coerceAtLeast(1)
        val h=compact.carousel.height.coerceAtLeast(dp(96))
        compact.strip.removeAllViews()
        compact.strip.addView(stripStub,LinearLayout.LayoutParams(w,h))
        rowIndex=compact.selector.indexOfChild(compact.filterRow)
        rowParams=compact.filterRow.layoutParams
        if(rowIndex>=0){
            compact.selector.removeViewAt(rowIndex)
            compact.selector.addView(rowStub,rowIndex,rowParams)
        }
        addView(compact.filterRow,LayoutParams(startRow.width().roundToInt(),startRow.height().roundToInt()))
        initialFilterScrollPending=true
        priorAccessibility=editor.importantForAccessibility
        editor.importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        applyChoices(choices())
        initialScrollPending=true
        compact.filterRow.translationX=startRow.left
        compact.filterRow.translationY=startRow.top
        updatePlacement()
    }

    private fun cellWidth():Int=((if(width>0)width else editor.width)-editor.paddingLeft-editor.paddingRight-dp(24)-2*gap).coerceAtLeast(3)/3
    private fun cardWidth()=sharedCardWidth.takeIf{it>0}?.coerceAtMost(cellWidth()) ?: cellWidth()
    private fun cardHeight()=sharedCardHeight.takeIf{it>0} ?: rowHeight
    private fun cellX(i:Int)=editor.paddingLeft+dp(12)+(i%3)*(cellWidth()+gap)+(cellWidth()-cardWidth())/2
    private fun cellY(i:Int)=(i/3)*pitch

    private fun applyChoices(updated:List<FilmPickerChoice>){
        val next=updated.filter{it.id in compact.cards}
        if(next.map{it.id}!=choicesNow.map{it.id}){
            deck.removeAllViews()
            for(entry in next)deck.addView(compact.cards.getValue(entry.id),FrameLayout.LayoutParams(1,1))
        }
        choicesNow=next
        sizeDeck(if(width>0)width else editor.width)
        title.text=context.getString(R.string.film_picker_title)+"   "+context.getString(R.string.film_picker_count,next.size)
        empty.visibility=if(next.isEmpty())VISIBLE else GONE
        selectedId="";sync()
    }

    private fun sizeDeck(w:Int){
        if(w<=0)return
        val count=deck.childCount
        val content=((count+2)/3*pitch+dp(12)+editor.paddingBottom).coerceAtLeast(1)
        if(deck.layoutParams.height!=content)deck.layoutParams=deck.layoutParams.apply{height=content}
        for(i in 0 until count){
            val v=deck.getChildAt(i);val a=v.layoutParams as FrameLayout.LayoutParams
            if(a.width!=cardWidth()||a.height!=cardHeight()||a.leftMargin!=cellX(i)||a.topMargin!=cellY(i)){
                a.width=cardWidth();a.height=cardHeight();a.leftMargin=cellX(i);a.topMargin=cellY(i)
                v.layoutParams=a
            }
        }
    }

    fun refreshChoices(){
        if(!mounted||closing)return
        filterChanged=true;start.clear();filmScroll=0
        grid.scrollTo(0,0);top.visibility=GONE
        applyChoices(choices())
        updatePlacement()
    }

    fun sync(){
        if(closing||!mounted)return
        val id=current()
        if(selectedId==id)return
        selectedId=id
        compact.cards.forEach{(key,v)->
            v.isSelected=key==id
            v.setTextColor(if(key==id)FilmroomPalette.accent else FilmroomPalette.ink)
        }
    }

    fun pick(id:String,source:View){
        if(!isExpanded||fraction<1f||!editable())return
        val i=choicesNow.indexOfFirst{it.id==id}
        if(i<0)return
        // The same card lands at its final horizontal offset; do not reveal the old strip first.
        val localStart=compactLocalLeft(i)
        val width=compactCardWidth()
        val viewport=compact.carousel.width-compact.carousel.paddingLeft-compact.carousel.paddingRight
        val contentWidth=if(!filterChanged)compactContentWidth else
            compact.strip.paddingLeft+compact.strip.paddingRight+compactSlotLeft(choicesNow.size)
        pickedCompactScroll=FilmPickerMotion.compactSelectionScroll(viewport,contentWidth,localStart,width)
        if(current()!=id){source.haptic();selectionChanged=true;choose(id)}
        sync();dismiss()
    }

    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        if(w!=laidGridWidth){laidGridWidth=w;sizeDeck(w)}
    }

    override fun onMeasure(w:Int,h:Int){
        super.onMeasure(w,h)
        // Keep the scroll viewport's real height separate from its deck content.
        val gridHeight=(measuredHeight-endDeckY).coerceAtLeast(1)
        grid.measure(MeasureSpec.makeMeasureSpec(measuredWidth,MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(gridHeight,MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int){
        super.onLayout(changed,l,t,r,b)
        if(!mounted)mount()
        grid.layout(0,endDeckY,width,height.coerceAtLeast(endDeckY))
        // RenderNode clips the translated viewport itself, not individual deck children.
        // Scrolled rows must never draw into the stationary title/filter area.
        grid.clipBounds=Rect(0,0,grid.width,grid.height)
        top.translationY=-editor.paddingBottom.toFloat()
        title.layout(editor.paddingLeft+dp(13),headerTop,width-editor.paddingRight,headerTop+dp(48))
        empty.layout(0,endDeckY,width,endDeckY+dp(56))
        if(initialFilterScrollPending){
            initialFilterScrollPending=false
            compact.filters.scrollTo(filterScroll,0)
        }
        if(initialScrollPending&&deck.height>1&&grid.height>0){
            initialScrollPending=false
            val first=choicesNow.indexOfFirst{c->start[c.id]?.let{it.right>startDeck.left&&it.left<startDeck.right}==true}
            grid.scrollTo(0,(first.coerceAtLeast(0)/3)*pitch)
            priorDeckScroll=grid.scrollY
        }
        updatePlacement()
    }

    private fun compactCardWidth()=sharedCardWidth.takeIf{it>0} ?: start.values.firstOrNull()?.width()?.roundToInt()
        ?: cardWidth()
    private fun compactSlotLeft(i:Int)=(i*(compactSlotPitch.takeIf{it>0f} ?: (compactCardWidth()+dp(4)).toFloat())).roundToInt()
    private fun compactLocalLeft(i:Int):Int{
        if(!filterChanged){
            start[choicesNow[i].id]?.let{return (it.left-startDeck.left).roundToInt()+filmScroll-compact.carousel.paddingLeft}
        }
        return compact.strip.paddingLeft+compactSlotLeft(i)
    }

    private fun startFor(id:String,i:Int):RectF?{
        pickedCompactScroll?.let{scroll->
            val x=startDeck.left+compact.carousel.paddingLeft+compactLocalLeft(i)-scroll
            val right=x+compactCardWidth()
            if(x>=startDeck.right||right<=startDeck.left)return null
            return RectF(x,startDeck.top,right,startDeck.top+cardHeight())
        }
        val original=start[id]
        if(original!=null)return original.takeIf{it.right>startDeck.left&&it.left<startDeck.right}
        if(!filterChanged)return null
        // A new category starts the original horizontal strip at its first card.
        val w=sharedCardWidth.takeIf{it>0}?.toFloat() ?: ((startDeck.width()-dp(8))/2.5f).coerceAtLeast(1f)
        val step=compactSlotPitch.takeIf{it>0f} ?: w+dp(4)
        val x=startDeck.left+compact.carousel.paddingLeft+compact.strip.paddingLeft+(i*step).roundToInt()
        if(x>=startDeck.right)return null
        return RectF(x,startDeck.top,x+w,startDeck.top+cardHeight())
    }

    private fun updatePlacement(){
        if(!mounted||closed)return
        val p=fraction
        val rowY=mix(startRow.top,endRowY.toFloat(),p)
        val gridY=mix(startDeck.top,endDeckY.toFloat(),p)
        val panelY=mix(startRow.top,headerTop.toFloat(),p)
        // Fill the status-bar inset with the same surface, but leave controls inset.
        val surfaceY=mix(startRow.top,0f,p)
        sheet.translationY=surfaceY;sheet.alpha=clamp(p/.20f)
        scrim.scaleY=clamp(surfaceY/height.coerceAtLeast(1))
        scrim.alpha=p
        val headerY=surfaceY.roundToInt()
        val headerBottom=gridY.roundToInt().coerceAtLeast(headerY)
        if(headerSurface.top!=headerY||headerSurface.bottom!=headerBottom||headerSurface.width!=width)
            headerSurface.layout(0,headerY,width,headerBottom)
        headerSurface.alpha=clamp(p/.20f)
        title.alpha=clamp((p-.38f)/.62f)
        title.translationY=panelY-headerTop
        compact.filterRow.translationX=startRow.left
        compact.filterRow.translationY=rowY
        // Always lay the single row at the layer origin; only its translation changes.
        val rowW=startRow.width().roundToInt()
        val rowH=startRow.height().roundToInt()
        if(compact.filterRow.left!=0||compact.filterRow.top!=0||compact.filterRow.width!=rowW||compact.filterRow.height!=rowH)
            compact.filterRow.layout(0,0,rowW,rowH)
        val expandedIcon=p>=.50f
        if(expandedIcon!=toggleExpanded){
            toggleExpanded=expandedIcon
            compact.toggle.setImageResource(if(expandedIcon)R.drawable.ic_film_picker_collapse else R.drawable.ic_film_picker_expand)
            compact.toggle.contentDescription=context.getString(if(expandedIcon)R.string.film_picker_close else R.string.film_picker_expand)
        }
        backdrop.setProgress(p,dp(24).toFloat(),surfaceY)
        grid.translationY=gridY-endDeckY;grid.alpha=1f
        empty.translationY=grid.translationY;empty.alpha=clamp((p-.32f)/.55f)
        val gridScroll=if(initialScrollPending)priorDeckScroll else grid.scrollY
        val cw=cardWidth().toFloat()
        for(i in 0 until deck.childCount){
            val v=deck.getChildAt(i)
            val id=choicesNow.getOrNull(i)?.id ?: continue
            val start=startFor(id,i)
            val gx=cellX(i).toFloat()
            val gy=endDeckY+cellY(i).toFloat()-gridScroll
            // The drawable is already sized in dp in both layouts. Move its center, never
            // stretch the whole TextView to a differently proportioned compact card.
            val dx=if(start!=null)mix(start.centerX()-cw/2f,gx,p) else gx
            val dy=if(start!=null)mix(start.top,gy,p) else gy+dp(30)*(1f-p)
            v.translationX=dx-gx;v.translationY=dy-gy-grid.translationY
            v.alpha=if(start!=null)1f else clamp((p-.34f)/.58f)
            v.clipBounds=if(start!=null&&p<1f){
                val compactX=start.centerX()-cw/2f
                val left=(startDeck.left-compactX).coerceIn(0f,cw)
                val right=(startDeck.right-compactX).coerceIn(left,cw)
                Rect(mix(left,0f,p).roundToInt(),0,mix(right,cw,p).roundToInt(),cardHeight())
            }else null
        }
        updateTopVisibility()
    }

    private fun updateTopVisibility(){
        val range=(deck.height-grid.height).coerceAtLeast(0)
        val threshold=minOf(pitch*2,maxOf(pitch/2,range*2/3))
        val next=if(isExpanded&&fraction>=1f&&grid.scrollY>0&&grid.scrollY>=threshold)VISIBLE else GONE
        if(top.visibility!=next)top.visibility=next
    }

    private fun render(p:Float){fraction=clamp(p);mount();updatePlacement()}
    private fun between(to:Float,duration:Long,after:()->Unit={}){
        animator?.cancel()
        if(fraction==to){after();return}
        var aborted=false
        animator=ValueAnimator.ofFloat(fraction,to).apply{
            this.duration=duration;interpolator=ease
            addUpdateListener{render(it.animatedValue as Float)}
            addListener(object:AnimatorListenerAdapter(){
                override fun onAnimationCancel(animation:Animator){aborted=true}
                override fun onAnimationEnd(animation:Animator){if(!aborted)after()}
            })
            start()
        }
    }

    fun preview(distance:Float){
        if(committed||closing)return
        mount();animator?.cancel()
        render(FilmPickerMotion.dragProgress(distance,travel))
    }
    fun completeDrag(open:Boolean){if(open&&fraction>=.17f)expand()else dismiss()}
    fun expand(){
        if(committed||closing)return
        committed=true;render(fraction)
        between(1f,280){
            if(!isInTouchMode)compact.toggle.requestFocus()
            compact.toggle.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        }
    }
    private fun showPull(distance:Float){
        if(closing||!committed)return
        animator?.cancel()
        render(1f-FilmPickerMotion.dragProgress((distance-dp(6)).coerceAtLeast(0f),travel))
    }
    private fun stopPull(closeNow:Boolean){
        if(closing||!committed)return
        if(closeNow){haptic();dismiss()}else between(1f,190)
    }
    fun dismiss(animated:Boolean=true){
        if(closed||closing&&animated)return
        closing=true
        if(animated&&mounted)between(0f,245,::finishDismiss)else finishDismiss()
    }

    private fun finishDismiss(){
        if(closed)return
        closed=true;animator?.cancel();backdrop.clear()
        if(mounted){
            val lastTabs=compact.filters.scrollX
            removeView(compact.filterRow)
            compact.filterRow.translationX=0f;compact.filterRow.translationY=0f
            compact.toggle.setImageResource(R.drawable.ic_film_picker_expand)
            compact.toggle.contentDescription=context.getString(R.string.film_picker_expand)
            val index=compact.selector.indexOfChild(rowStub)
            if(index>=0){
                compact.selector.removeViewAt(index)
                compact.selector.addView(compact.filterRow,index,rowParams)
            }
            compact.filters.scrollTo(lastTabs,0)
            deck.removeAllViews();compact.strip.removeAllViews()
            compact.cards.forEach{(key,v)->
                v.translationX=0f;v.translationY=0f
                v.clipBounds=null;v.alpha=1f
                if(!selectionChanged){
                    originalColors[key]?.let{v.setTextColor(it)}
                    v.isSelected=originalSelected[key]==true
                }
            }
            val returning=if(!filterChanged)originalCards else choicesNow.mapNotNull{compact.cards[it.id]}.ifEmpty{listOf(compact.empty)}
            for(v in returning){
                val params=originalLayout[v] ?: v.layoutParams ?: LinearLayout.LayoutParams(-2,-2)
                (v.parent as? ViewGroup)?.removeView(v)
                compact.strip.addView(v,params)
            }
            val x=pickedCompactScroll ?: if(filterChanged)0 else filmScroll
            compact.carousel.scrollTo(x,0)
            (compact.carousel as? FilmStockScrollView)?.restoreAfterPicker(x)
            editor.importantForAccessibility=priorAccessibility
        }
        (parent as? ViewGroup)?.removeView(this);dismissed()
    }
}
