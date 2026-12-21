package dev.filmroom.ui

import android.content.Context
import android.content.res.ColorStateList
import android.animation.ValueAnimator
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.animation.PathInterpolator
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.filmroom.R
import kotlin.math.max
import kotlin.math.roundToInt

internal data class FilmPickerChoice(val id:String,val name:String)

/** The selector shares the editor's filter and stock identity; this view owns only presentation. */
internal class FilmPickerOverlay(
    context:Context,
    private val editor:View,
    private val choices:()->List<FilmPickerChoice>,
    private val current:()->String,
    private val editable:()->Boolean,
    private val filterBar:(()->Unit)->View,
    private val choose:(String)->Unit,
    private val dismissed:()->Unit,
):FrameLayout(context) {
    private fun dp(n:Int)=(n*resources.displayMetrics.density).roundToInt()
    private val ease=PathInterpolator(.22f,.69f,.20f,1f)
    private val scrim=View(context).apply{tag="film-stock-scrim";alpha=0f;setBackgroundColor(0x6615120f)}
    private val frozen=ImageView(context).apply{tag="film-stock-frozen";scaleType=ImageView.ScaleType.FIT_XY;visibility=GONE}
    private val pane=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;alpha=0f}
    private val floating=FrameLayout(context).apply{clipChildren=false;clipToPadding=false;tag="film-stock-shared"}
    private val shared=FilmPickerSharedViews(floating)
    private val backdrop=FilmPickerBackdrop(editor,frozen)
    private val borrowed=hashSetOf<String>()
    private var compact: View?=null
    private var originY=0f
    private var fraction=0f
    private var animator:ValueAnimator?=null
    private var sharedStarted=false
    private var alignedInitially=false
    private val filters=FrameLayout(context)
    private val close=android.widget.ImageButton(context).apply{
        contentDescription=context.getString(R.string.film_picker_close)
        setImageResource(R.drawable.ic_film_picker_collapse)
        imageTintList=ColorStateList.valueOf(FilmroomPalette.ink)
        scaleType=ImageView.ScaleType.CENTER;background=tile(0xe13a352f.toInt(),18,0x12ffffff)
        tag="film-stock-close"
    }
    private val top=action(context.getString(R.string.film_picker_top),false).apply{visibility=GONE;tag="film-stock-top"}
    private val count=label(12f,FilmroomPalette.muted)
    private val empty=label(14f,FilmroomPalette.muted).apply{gravity=Gravity.CENTER;visibility=GONE}
    private val hint=label(11f,FilmroomPalette.muted).apply{gravity=Gravity.CENTER}
    private val drag=FilmPickerGestures(ViewConfiguration.get(context).scaledTouchSlop.toFloat(),dp(70).toFloat())
    private val grid=object:GridView(context){
        private var ownPull=false
        private var skipPull=false
        private var consumeUntilEnd=false
        override fun dispatchTouchEvent(e:MotionEvent):Boolean{
            val action=e.actionMasked
            if(consumeUntilEnd && action!=MotionEvent.ACTION_DOWN){
                if(action==MotionEvent.ACTION_UP || action==MotionEvent.ACTION_CANCEL)consumeUntilEnd=false
                return true
            }
            when(action){
                MotionEvent.ACTION_DOWN->{
                    ownPull=false;skipPull=false;consumeUntilEnd=false
                    drag.begin(e.rawX,e.rawY,!canScrollVertically(-1))
                }
                MotionEvent.ACTION_MOVE->if(committed && !closing && !skipPull && e.pointerCount==1){
                    val distance=drag.expandedDistance(e.rawX,e.rawY,!canScrollVertically(-1))
                    if(distance>dp(6)||ownPull){
                        if(!ownPull){
                            val cancel=MotionEvent.obtain(e).apply{this.action=MotionEvent.ACTION_CANCEL}
                            super.dispatchTouchEvent(cancel);cancel.recycle()
                            ownPull=true
                        }
                        showPull(distance)
                        return true
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN->{
                    skipPull=true
                    if(ownPull){
                        ownPull=false;consumeUntilEnd=true
                        stopPull(false)
                        return true
                    }
                }
                MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->if(ownPull){
                    val closeNow=action==MotionEvent.ACTION_UP && drag.dismiss()
                    ownPull=false;stopPull(closeNow)
                    return true
                }
            }
            return super.dispatchTouchEvent(e)
        }
    }
    private var selectedId=""
    private var rows=emptyList<FilmPickerChoice>()
    private var committed=false
    val isExpanded get()=committed && !closing
    val didOpen get()=committed
    private var closing=false
    private var closed=false
    private var shadeStarted=false
    private var priorAccessibility=IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var priorDescendantFocus:Int?=null
    private val adapter=object:BaseAdapter(){
        override fun getCount()=rows.size
        override fun getItem(position:Int)=rows[position]
        override fun getItemId(position:Int)=position.toLong()
        override fun isEnabled(position:Int)=editable()
        override fun getView(position:Int,convertView:View?,parent:ViewGroup):View{
            val card=convertView as? TextView ?: TextView(context).apply{
                layoutParams=AbsListView.LayoutParams(-1,-2)
                minHeight=dp(114);gravity=Gravity.CENTER;setPadding(dp(5),dp(7),dp(5),dp(7))
                textSize=12f;maxLines=3;minLines=3;ellipsize=TextUtils.TruncateAt.END
                compoundDrawablePadding=dp(3)
            }
            val item=rows[position];val on=item.id==selectedId
            card.tag="film-stock-cell:${item.id}";card.alpha=if(shared.hasViews && item.id in borrowed)unit((fraction-.83f)/.17f) else unit((fraction-.12f)/.70f);card.text=FilmStockArtwork.cardLabel(item.id,item.name)
            card.contentDescription=item.name;card.isSelected=on
            card.isEnabled=editable()
            card.setTextColor(if(on)FilmroomPalette.accent else FilmroomPalette.ink)
            card.background=tile(if(on)0xdf44362a.toInt() else 0xb82a2825.toInt(),12,
                if(on)0xcce2a66a.toInt() else 0x16ffffff)
            val icon=FilmStockArtwork.drawable(context,item.id)
            icon.setBounds(0,0,dp(65),dp(65))
            card.setCompoundDrawables(null,icon,null,null)
            return card
        }
    }

    init {
        tag="film-stock-expanded";isClickable=true;isFocusable=true
        addView(frozen,LayoutParams(-1,-1));addView(scrim,LayoutParams(-1,-1))
        addView(pane,LayoutParams(-1,-1));addView(floating,LayoutParams(-1,-1))
        pane.isClickable=true
        pane.background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x96211f1d.toInt(),0xa91d1c1a.toInt(),0xf222211f.toInt()))
        val header=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(0xb5252321.toInt())}
        val grip=View(context).apply{background=round(0xff76716a.toInt(),4)}
        header.addView(FrameLayout(context).apply{addView(grip,LayoutParams(dp(29),dp(3),Gravity.CENTER))},
            LinearLayout.LayoutParams(-1,dp(14)))
        val titleRow=LinearLayout(context).apply{
            gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),0,dp(12),0)
            val title=label(23f,FilmroomPalette.ink).apply{text=context.getString(R.string.film_picker_title);typeface=Typeface.DEFAULT_BOLD;isAccessibilityHeading=true}
            addView(title,LinearLayout.LayoutParams(-2,-2));addView(count,LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(8)})
            addView(close,LinearLayout.LayoutParams(dp(48),dp(48)))
        }
        header.addView(titleRow,LinearLayout.LayoutParams(-1,-2))
        header.addView(filters,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(5);bottomMargin=dp(5);marginStart=dp(12);marginEnd=dp(12)})
        pane.addView(header,LinearLayout.LayoutParams(-1,-2))
        hint.text=context.getString(R.string.film_picker_pull_hint)
        pane.addView(hint,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(6);bottomMargin=dp(2)})
        val body=FrameLayout(context)
        grid.apply{
            tag="film-stock-grid";numColumns=3;stretchMode=GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing=dp(7);verticalSpacing=dp(7);setPadding(dp(12),dp(6),dp(12),dp(19))
            clipToPadding=false;overScrollMode=OVER_SCROLL_NEVER;isVerticalScrollBarEnabled=false
            this.adapter=this@FilmPickerOverlay.adapter
            setOnItemClickListener{_,view,position,_->
                val item=rows.getOrNull(position) ?: return@setOnItemClickListener
                if(!committed || closing || !editable())return@setOnItemClickListener
                if(current()!=item.id){view.haptic();choose(item.id)}
                sync()
                dismiss()
            }
            setOnScrollListener(object:AbsListView.OnScrollListener{
                override fun onScrollStateChanged(view:AbsListView?,scrollState:Int)=Unit
                override fun onScroll(view:AbsListView?,firstVisibleItem:Int,visibleItemCount:Int,totalItemCount:Int){
                    this@FilmPickerOverlay.top.visibility=if(firstVisibleItem>=max(3,visibleItemCount/2) && canScrollVertically(-1))VISIBLE else GONE
                }
            })
        }
        body.addView(grid,LayoutParams(-1,-1));body.addView(empty,LayoutParams(-1,-1))
        body.addView(top,LayoutParams(-2,dp(48),Gravity.BOTTOM or Gravity.END).apply{bottomMargin=dp(10);marginEnd=dp(15)})
        pane.addView(body,LinearLayout.LayoutParams(-1,0,1f))
        close.setOnClickListener{it.haptic();dismiss()}
        top.setOnClickListener{it.haptic();grid.smoothScrollToPosition(0)}
        setAccessibilityPaneTitle(context.getString(R.string.film_picker_title))
        // The editor receives system-bar padding; copy it so the overlay respects the same insets.
        copyInsets()
        addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->
            copyInsets()
            if(shadeStarted && !closed){captureCompact();render(fraction)}
        }
        grid.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->if(shadeStarted && !closed)renderShared(fraction)}
        filters.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->if(shadeStarted && !closed)renderShared(fraction)}
        var headerPull=true
        header.setOnTouchListener{_,e->
            when(e.actionMasked){
                MotionEvent.ACTION_DOWN->{headerPull=true;drag.begin(e.rawX,e.rawY,true)}
                MotionEvent.ACTION_POINTER_DOWN->{headerPull=false;stopPull(false)}
                MotionEvent.ACTION_MOVE->if(headerPull && committed && !closing)
                    showPull(drag.expandedDistance(e.rawX,e.rawY,true))
                MotionEvent.ACTION_UP->stopPull(headerPull && drag.dismiss())
                MotionEvent.ACTION_CANCEL->stopPull(false)
            }
            true
        }
        refreshFilters()
    }

    private fun copyInsets(){
        if(pane.paddingLeft!=editor.paddingLeft || pane.paddingTop!=editor.paddingTop ||
            pane.paddingRight!=editor.paddingRight || pane.paddingBottom!=editor.paddingBottom)
            pane.setPadding(editor.paddingLeft,editor.paddingTop,editor.paddingRight,editor.paddingBottom)
    }

    private fun label(sp:Float,tint:Int)=TextView(context).apply{textSize=sp;setTextColor(tint)}
    private fun round(color:Int,radius:Int)=GradientDrawable().apply{setColor(color);cornerRadius=dp(radius).toFloat()}
    private fun tile(color:Int,radius:Int,stroke:Int)=RippleDrawable(ColorStateList.valueOf(0x30ffffff),
        round(color,radius).apply{setStroke(dp(1),stroke)},null)
    private fun action(title:String,primary:Boolean)=Button(context).apply{
        text=title;isAllCaps=false;setSingleLine(true);textSize=13f;minWidth=dp(48);minHeight=dp(48)
        setPadding(dp(13),0,dp(13),0)
        background=tile(if(primary)FilmroomPalette.accent else 0xe13a352f.toInt(),14,0x12ffffff)
        setTextColor(if(primary)FilmroomPalette.onAccent else FilmroomPalette.ink)
    }

    private fun refreshFilters(){
        filters.removeAllViews();filters.addView(filterBar(::refreshFilters),LayoutParams(-1,-2))
        rows=choices()
        count.text=context.getString(R.string.film_picker_count,rows.size)
        empty.text=FilmCatalogFilter.label("empty",dev.filmroom.i18n.L10n.language(context))
        empty.visibility=if(rows.isEmpty())VISIBLE else GONE
        adapter.notifyDataSetChanged();grid.setSelection(0)
        top.visibility=GONE
        sync()
    }

    fun sync(){
        if(closing)return
        val id=current()
        if(selectedId!=id){selectedId=id;adapter.notifyDataSetChanged()}
    }

    fun bindCompact(view:View?) { if(compact==null)compact=view }

    private fun travel()=originY.coerceAtLeast(dp(220).toFloat())
    private fun unit(v:Float)=v.coerceIn(0f,1f)

    private fun captureCompact(){
        if(sharedStarted || width==0 || floating.width==0)return
        val source=compact?.takeIf{it.isAttachedToWindow} ?: return
        sharedStarted=true
        val compactFilter=source.findViewWithTag<View>("film-filter-scroll")
        if(compactFilter!=null)shared.take(FILTER,compactFilter,compactFilter)
        val scroller=source.findViewWithTag<android.widget.HorizontalScrollView>("film-picker-compact-cards")
        val strip=scroller?.getChildAt(0) as? ViewGroup
        if(scroller!=null && strip!=null){
            val ids=rows.mapTo(hashSetOf()){it.id}
            val cards=(0 until strip.childCount).map{strip.getChildAt(it)}
            for(card in cards){
                val key=card.tag as? String ?: continue
                if(key in ids)shared.take(key,card,scroller)
            }
        }
        borrowed.clear()
        borrowed.addAll(shared.keys)
        if(!alignedInitially) {
            alignedInitially=true
            val first=rows.indexOfFirst{it.id in borrowed}
            if(first>0)grid.setSelection(first/3*3)
        }
    }

    internal val expansionProgress get()=fraction

    private fun target(view:View):RectF?{
        if(!view.isLaidOut || view.width==0 || view.height==0)return null
        val l=IntArray(2); val b=IntArray(2)
        view.getLocationInWindow(l);floating.getLocationInWindow(b)
        val x=(l[0]-b[0]).toFloat()
        val y=l[1]-b[1]-pane.translationY
        return RectF(x,y,x+view.width,y+view.height)
    }

    private fun renderShared(p:Float) {
        val mix=unit((p-.83f)/.17f)
        val matching=hashMapOf<String,RectF>()
        for(i in 0 until grid.childCount){
            val child=grid.getChildAt(i)
            val key=(child.tag as? String)?.removePrefix("film-stock-cell:") ?: continue
            child.alpha=if(key in borrowed && shared.hasViews)mix else unit((p-.12f)/.70f)
            if(key in borrowed)target(child)?.let{matching[key]=it}
        }
        filters.alpha=if(FILTER in borrowed && shared.hasViews)mix else unit((p-.12f)/.70f)
        target(filters.getChildAt(0) ?: filters)?.let{matching[FILTER]=it}
        shared.place(p,{matching[it]},mix)
    }

    private fun render(value:Float){
        fraction=unit(value)
        val p=fraction
        pane.translationY=originY*(1f-p)
        pane.alpha=unit(p*1.32f)
        scrim.alpha=p
        backdrop.setProgress(p,pane.translationY,dp(25).toFloat())
        renderShared(p)
    }

    private fun settle(to:Float,duration:Int,after:()->Unit={}){
        animator?.cancel()
        if(fraction==to){after();return}
        var interrupted=false
        animator=ValueAnimator.ofFloat(fraction,to).apply{
            this.duration=duration.toLong()
            interpolator=ease
            addUpdateListener{render(it.animatedValue as Float)}
            addListener(object:android.animation.AnimatorListenerAdapter(){
                override fun onAnimationCancel(animation:android.animation.Animator){interrupted=true}
                override fun onAnimationEnd(animation:android.animation.Animator){if(!interrupted)after()}
            })
            start()
        }
    }

    fun preview(origin:Float,distance:Float){
        if(committed||closing)return
        originY=origin
        ensureShade()
        captureCompact()
        animator?.cancel()
        render(FilmPickerMotion.dragProgress(distance,travel()))
    }

    fun completeDrag(releaseOpened:Boolean){
        if(releaseOpened && fraction>=.17f)expand(originY) else dismiss()
    }

    fun expand(origin:Float){
        if(committed||closing)return
        if(!shadeStarted)originY=origin
        ensureShade()
        captureCompact()
        committed=true
        render(fraction)
        settle(1f,290){
            shared.returnToCompact()
            render(1f)
            if(committed && !closing){
                if(!isInTouchMode)close.requestFocus()
                close.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            }
        }
    }

    fun dismiss(animated:Boolean=true){
        if(closed || closing&&animated)return
        closing=true
        animator?.cancel()
        if(!animated){finishDismiss();return}
        prepareReverse()
        settle(0f,260,::finishDismiss)
    }

    private fun prepareReverse(){
        if(!shared.hasViews){
            sharedStarted=false
            captureCompact()
        }
    }

    private fun showPull(distance:Float){
        if(!closing && distance>0f){
            animator?.cancel()
            prepareReverse()
            render(1f-FilmPickerMotion.dragProgress((distance-dp(6)).coerceAtLeast(0f),travel()))
            hint.text=context.getString(if(drag.dismiss())R.string.film_picker_release_to_close else R.string.film_picker_pull_hint)
        }else if(!closing && shared.hasViews){
            render(1f)
        }
    }

    private fun stopPull(closeNow:Boolean){
        if(closing)return
        if(closeNow){haptic();dismiss();return}
        settle(1f,180){shared.returnToCompact();render(1f)}
        hint.text=context.getString(R.string.film_picker_pull_hint)
    }

    private fun ensureShade(){
        if(shadeStarted)return
        shadeStarted=true
        priorAccessibility=editor.importantForAccessibility
        editor.importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        (editor as? ViewGroup)?.let{
            priorDescendantFocus=it.descendantFocusability
            it.descendantFocusability=ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
    }

    private fun finishDismiss(){
        if(closed)return
        closed=true
        shared.returnToCompact()
        if(shadeStarted){
            editor.importantForAccessibility=priorAccessibility
            priorDescendantFocus?.let{(editor as? ViewGroup)?.descendantFocusability=it}
        }
        backdrop.clear()
        (parent as? ViewGroup)?.removeView(this)
        dismissed()
    }
    private companion object { const val FILTER="__filters" }
}
