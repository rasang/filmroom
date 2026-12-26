package dev.filmroom.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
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
import androidx.core.view.doOnPreDraw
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
    private var previewSource:FilmPickerPhoto?=null,
    private val onExpansionChanged:(Boolean)->Unit = {},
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
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(12, 22, 1, TypedValue.COMPLEX_UNIT_SP)
    }
    private val preferences = context.getSharedPreferences("film-picker-ui", Context.MODE_PRIVATE)
    private val groupSwitch = context.filmroomSwitch(
        context.getString(R.string.film_picker_group_by_style), preferences.getBoolean("groupByStyle", false)
    ) { grouped ->
        preferences.edit().putBoolean("groupByStyle", grouped).apply()
        regroup()
    }.apply {
        tag = "film-stock-group-by-style"
        text = contentDescription
        textSize = 14f
        setTextColor(FilmroomPalette.ink)
        switchPadding = dp(7)
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, TypedValue.COMPLEX_UNIT_SP)
        alpha = 0f
        isEnabled = false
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
        clipChildren=false;clipToPadding=false;addView(deck,FrameLayout.LayoutParams(-1,-2))
    }
    private val reflow = FilmPickerReflow(grid, deck)
    // The filtered, horizontal strip is always in catalog order. Only these slots are regrouped.
    private class Slot(val compactIndex: Int, val heading: Boolean = false, var y: Int = 0)
    private val slots = ArrayList<Slot>()
    private var pendingAnchor: Int? = null
    private var pickedOffset: PointF? = null
    private val noFilm = compact.cards["none"]
    private val noFilmArt = noFilm?.compoundDrawables?.get(1)
    private val noFilmLines = noFilm?.minLines ?: 1
    private val noFilmText = noFilm?.text
    private val noFilmBackground = noFilm?.background
    private var noFilmInHeading = false
    private val empty=android.widget.ScrollView(context).apply {
        tag="film-stock-empty-expanded"
        visibility=GONE
        addView(FilmCatalogFilter.emptyView(compact.filters,true).apply { tag=null })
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
    private data class GridBounds(val width: Int, val height: Int, val left: Int, val right: Int,
        val bottom: Int, val deckTop: Int, val hasPreview: Boolean)
    private var laidGrid: GridBounds? = null
    private var columns = 3
    private var cellWidth = 1
    private var restoredStockId: String? = null
    private val headingHeight get() = maxOf(dp(48), dp((30 * resources.configuration.fontScale).roundToInt()))
    private var toggleExpanded=false
    val didOpen get()=committed
    val needsToolsRefresh get()=filterChanged||selectionChanged
    val isExpanded get()=committed&&!closing
    private val rowHeight get()=maxOf(sharedCardHeight,dp((118*resources.configuration.fontScale.coerceAtLeast(1f)).roundToInt()))
    private val gap get()=dp(7)
    private val footerHeight get()=dp(8)+(44*resources.displayMetrics.scaledDensity).roundToInt()
    private val pitch get()=(if(previewSource!=null)cardHeight() else rowHeight)+gap
    private var previews:FilmPickerPreviews?=null
    private val headerTop get()=editor.paddingTop
    private val endRowY get()=headerTop+dp(51)
    private val endDeckY get()=endRowY+(startRow.height().roundToInt().coerceAtLeast(dp(40)))+dp(9)
    private val travel get()=(startRow.top-endRowY).coerceAtLeast(dp(170).toFloat())

    init{
        tag="film-stock-expanded";isClickable=true;isFocusable=true
        // Clip the translated grid at the parent. A fixed clipBounds on a scrolled view
        // crops the content itself when drawing to a software Canvas.
        clipChildren = true
        addView(frozen,LayoutParams(-1,-1));addView(scrim,LayoutParams(-1,-1));addView(sheet,LayoutParams(-1,-1))
        addView(grid,LayoutParams(-1,-1));addView(empty,LayoutParams(-1,-2));empty.minimumHeight=dp(96)
        addView(headerSurface,LayoutParams(-1,0))
        addView(title,LayoutParams(-1,dp(48)))
        addView(groupSwitch,LayoutParams(-2,dp(48)))
        addView(top,LayoutParams(dp(48),dp(48),Gravity.BOTTOM or Gravity.END).apply{marginEnd=dp(13);bottomMargin=dp(14)})
        grid.alpha=0f;title.alpha=0f
        top.setOnClickListener{it.haptic();grid.smoothScrollTo(0,0)}
        grid.setOnScrollChangeListener{_,_,_,_,_->updateTopVisibility();scheduleThumbnails()}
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

    private var guideLift = 0f
    private fun mount(){
        if(mounted||!isAttachedToWindow||compact.filterRow.width<=0)return
        mounted=true
        // Snapshot the resting layout, then start the transition at the visible strip height.
        if (onExpanded != null && compact.selector.translationY < 0f) {
            guideLift = -compact.selector.translationY
            compact.selector.translationY = 0f
        }
        previews=previewSource?.let{FilmPickerPreviews(context.assets,it)}
        val origin=IntArray(2)
        val location=IntArray(2)
        if(isLaidOut)getLocationInWindow(origin) else (parent as? View)?.getLocationInWindow(origin)
        fun bounds(view:View):RectF {
            view.getLocationInWindow(location)
            val left=(location[0]-origin[0]).toFloat()
            val top=(location[1]-origin[1]).toFloat()
            return RectF(left,top,left+view.width,top+view.height)
        }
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
        // render() or onLayout() places the cards once the drag or scroll offset is known.
    }

    // The compact strip keeps its own pitch for the fold animation.
    private fun cardWidth()=if(previewSource!=null)cellWidth
        else sharedCardWidth.takeIf{it>0}?.coerceAtMost(cellWidth) ?: cellWidth
    private fun compactHeight()=sharedCardHeight.takeIf{it>0} ?: rowHeight
    private fun cardHeight()=if(previewSource==null)compactHeight()
        else maxOf(compactHeight()+dp(12),minOf(cardWidth(),dp(184))+footerHeight)

    private var touching = false
    private var focused = true
    private var storyVisible = false
    private var regroupUntil = 0L
    private val refine = Runnable {
        if (canRefine()) previews?.refineVisible()
    }

    private fun canRefine() = committed && fraction == 1f && !closing && !closed &&
        focused && !touching && !storyVisible && isAttachedToWindow && windowVisibility == VISIBLE

    // The full-screen stock story shares this window, so the grid never loses window focus.
    fun setStoryVisible(visible: Boolean) {
        if (storyVisible == visible) return
        storyVisible = visible
        afterMotion()
    }

    private fun interruptRefinement() {
        removeCallbacks(refine)
        previews?.pause()
    }

    private fun afterMotion() {
        interruptRefinement()
        if (previews != null && canRefine()) {
            postDelayed(refine, maxOf(150L, regroupUntil - android.os.SystemClock.uptimeMillis()))
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touching = true
            interruptRefinement()
        }
        val handled = super.dispatchTouchEvent(event)
        if (!handled || event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            afterMotion()
        }
        return handled
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        focused = hasWindowFocus
        afterMotion()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (mounted) afterMotion()
    }

    /** An async restore or edit can change the recipe without changing the selected stock. */
    fun syncPreview(original: android.graphics.Bitmap?, params: dev.filmroom.model.EditorState, activeFrame: android.graphics.Bitmap? = null, make: () -> FilmPickerPhoto?) {
        // choose() can synchronously publish the new stock just before dismiss() starts the fold.
        if (selectionChanged || closing || closed) return
        if (previewSource?.original === original && previewSource?.parameters == params) {
            // A matching QUICK/REFINED frame may finish after the grid opened.
            if (activeFrame != null && previewSource?.adopt(activeFrame) == true) previews?.frameChanged()
            return
        }
        interruptRefinement()
        previews?.close()
        previewSource = make()
        previews = if (mounted) previewSource?.let { FilmPickerPreviews(context.assets, it) } else null
        if (laidGrid?.hasPreview != (previewSource != null)) requestLayout()
        scheduleThumbnails()
    }

    /** Keep the viewport ahead of a single prefetched row. No entire-catalog render on open. */
    private fun scheduleThumbnails(){
        val worker=previews ?: return
        if(!mounted || closed || closing || grid.height<=0)return
        val first=grid.scrollY
        val end=first+grid.height
        val height=cardHeight()
        val extra=pitch
        val visible=ArrayList<FilmStockCard>()
        val adjacent=ArrayList<FilmStockCard>()
        for((i,slot) in slots.withIndex()){
            if(slot.y>=end+extra)break
            if(slot.heading || slot.y+height<=first-extra)continue
            val card=deck.getChildAt(i) as? FilmStockCard ?: continue
            if(card===noFilm && noFilmInHeading)continue
            if(slot.y+height>first && slot.y<end)visible.add(card) else adjacent.add(card)
        }
        val visibleCount = visible.size
        visible.addAll(adjacent)
        worker.show(visible, visibleCount)
        afterMotion()
    }
    private fun applyChoices(updated:List<FilmPickerChoice>){
        choicesNow = updated.filter { it.id in compact.cards }
        buildDeck()
        val count = choicesNow.count { it.id != "none" }
        title.text = context.getString(R.string.film_picker_title) + "   " + context.getString(R.string.film_picker_count, count)
        empty.visibility = if (choicesNow.isEmpty()) VISIBLE else GONE
        if (choicesNow.isEmpty()) {
            FilmCatalogFilter.refreshEmptyView(empty,compact.filters)
            if (compact.empty is LinearLayout) FilmCatalogFilter.refreshEmptyView(compact.empty,compact.filters)
        }
        selectedId = ""
        sync()
    }

    private fun regroup() {
        if (!mounted || closing) return
        // At the top always show the first group. Farther down, keep a visible card in view.
        val visible = slots.filter { !it.heading && it.y >= grid.scrollY && it.y < grid.scrollY + grid.height }
        val selected = choicesNow.indexOfFirst { it.id == current() }
        pendingAnchor = if (grid.scrollY == 0) null else
            (visible.firstOrNull { it.compactIndex == selected } ?: visible.firstOrNull())?.compactIndex
        interruptRefinement()
        regroupUntil = android.os.SystemClock.uptimeMillis() + 310L
        reflow.capture()
        buildDeck()
        requestLayout()
    }

    private fun heading(style: FilmStyle, count: Int) = TextView(context).apply {
        tag = "film-style:" + style.name
        isAccessibilityHeading = true
        gravity = Gravity.CENTER_VERTICAL
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(FilmroomPalette.accent)
        val label = SpannableStringBuilder(context.getString(style.label))
        val start = label.length
        label.append("   ").append(context.getString(R.string.film_picker_count, count))
        label.setSpan(RelativeSizeSpan(.76f), start, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        label.setSpan(ForegroundColorSpan(FilmroomPalette.muted), start, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text = label
    }

    // "None" is an action, not a film style. Lend its existing button to the first heading.
    private fun styleNoFilm(inHeading: Boolean) {
        if (noFilmInHeading == inHeading) return
        noFilmInHeading = inHeading
        noFilm?.apply {
            if (inHeading) {
                background = filmPickerCardBackground(context, filled = true)
                setCompoundDrawables(null, null, null, null)
                text = context.getString(R.string.film_picker_no_film)
                gravity = Gravity.CENTER
                minLines = 1
            } else {
                background = noFilmBackground
                setCompoundDrawables(null, noFilmArt, null, null)
                text = noFilmText
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                minLines = noFilmLines
            }
        }
    }

    private fun buildDeck() {
        deck.removeAllViews()
        slots.clear()
        fun add(view: View, slot: Slot) {
            slots += slot
            deck.addView(view, LayoutParams(1, 1))
        }
        fun card(index: Int) = add(compact.cards.getValue(choicesNow[index].id), Slot(index))
        val none = choicesNow.indexOfFirst { it.id == "none" }
        val grouped = groupSwitch.isChecked && choicesNow.any { it.id != "none" }
        styleNoFilm(grouped && none >= 0)
        if (grouped) {
            val groups = choicesNow.indices.groupBy { FilmStyle.of(choicesNow[it].id) }
            for (style in FilmStyle.entries) {
                val indices = groups[style] ?: continue
                val first = slots.isEmpty()
                add(heading(style, indices.size), Slot(-1, heading = true))
                if (first && none >= 0) card(none)
                indices.forEach(::card)
            }
        } else {
            choicesNow.indices.forEach(::card)
        }
        laidGrid = null
        sizeDeck(if (width > 0) width else editor.width, if (height > 0) height else editor.height)
    }

    // Save a stock, never a row number. A wider window may pack that stock into another row.
    fun viewportStockId(): String? {
        if (initialScrollPending) return restoredStockId
        if (grid.scrollY == 0) return ""
        val slot = slots.firstOrNull { !it.heading && it.y >= grid.scrollY && it.y < grid.scrollY + grid.height }
            ?: slots.firstOrNull { !it.heading && it.y + cardHeight() > grid.scrollY }
        return slot?.let { choicesNow[it.compactIndex].id }
    }

    private fun sizeDeck(w: Int, h: Int) {
        if (!mounted || w <= 0 || h <= 0) return
        val bounds = GridBounds(w, h, editor.paddingLeft, editor.paddingRight, editor.paddingBottom, endDeckY, previewSource != null)
        if (laidGrid == bounds) return
        val usable = (w - bounds.left - bounds.right - dp(24)).coerceAtLeast(1)
        // Keep the normal phone layout and bound the number of simultaneous photo previews.
        val target = (dp(130) * resources.configuration.fontScale.coerceIn(1f, 1.4f)).roundToInt()
        val nextColumns = ((usable + gap) / (target + gap)).coerceIn(3, 8)
        val nextWidth = ((usable - (nextColumns - 1) * gap) / nextColumns).coerceAtLeast(1)
        // A viewport or inset update alone must not interrupt a regroup animation.
        if (laidGrid != null && !initialScrollPending) {
            if (columns != nextColumns) reflow.cancel()
            val rowsChanged = columns != nextColumns || laidGrid?.hasPreview != bounds.hasPreview ||
                (bounds.hasPreview && cellWidth != nextWidth)
            if (pendingAnchor == null && rowsChanged) {
                val anchor = viewportStockId()
                pendingAnchor = choicesNow.indexOfFirst { it.id == anchor }.takeIf { it >= 0 }
            }
        }
        laidGrid = bounds
        columns = nextColumns
        cellWidth = nextWidth
        val stride = cellWidth + gap
        val tileWidth = cardWidth()
        val tileHeight = cardHeight()
        val rowPitch = pitch
        val firstLeft = bounds.left + dp(12) + (cellWidth - tileWidth) / 2
        var y = 0
        var nextColumn = 0
        for ((i, slot) in slots.withIndex()) {
            val v = deck.getChildAt(i)
            val a = v.layoutParams as FrameLayout.LayoutParams
            val action = v === noFilm && noFilmInHeading
            if (slot.heading && nextColumn != 0) {
                y += rowPitch
                nextColumn = 0
            }
            slot.y = if (action) 0 else y
            val column = if (action) columns - 1 else nextColumn
            val reserved = if (slot.y == 0 && noFilmInHeading) stride else 0
            val targetWidth = if (slot.heading) (usable - dp(8) - reserved).coerceAtLeast(1) else tileWidth
            val targetHeight = if (slot.heading || action) headingHeight else tileHeight
            val left = if (slot.heading) bounds.left + dp(16) else firstLeft + column * stride
            if (a.width != targetWidth || a.height != targetHeight || a.leftMargin != left || a.topMargin != slot.y) {
                a.width = targetWidth
                a.height = targetHeight
                a.leftMargin = left
                a.topMargin = slot.y
                v.layoutParams = a
            }
            if (slot.heading) {
                y += headingHeight + dp(4)
            } else if (!action) {
                nextColumn++
                if (nextColumn == columns) {
                    nextColumn = 0
                    y += rowPitch
                }
            }
        }
        if (nextColumn != 0) y += rowPitch
        var deckHeight = y + dp(12) + bounds.bottom
        // Only a complete final row can sit under the floating back-to-top button.
        if (slots.isNotEmpty() && nextColumn == 0 && deckHeight > h - bounds.deckTop) {
            val button = top.layoutParams as LayoutParams
            deckHeight += button.height + button.bottomMargin - gap
        }
        deck.minimumHeight = deckHeight
    }

    fun refreshChoices(){
        if(!mounted||closing)return
        reflow.cancel()
        pendingAnchor = null
        interruptRefinement()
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

    fun pick(id:String,source:View,animated:Boolean=true){
        if(!isExpanded||fraction<1f||!editable())return
        val i=choicesNow.indexOfFirst{it.id==id}
        if(i<0)return
        // Carry an interrupted regroup into the normal fold without jumping to the final grid slot.
        pickedOffset = PointF(source.translationX, source.translationY)
        // The same card lands at its final horizontal offset; do not reveal the old strip first.
        val localStart=compactLocalLeft(i)
        val width=compactCardWidth()
        val viewport=compact.carousel.width-compact.carousel.paddingLeft-compact.carousel.paddingRight
        val contentWidth=if(!filterChanged)compactContentWidth else
            compact.strip.paddingLeft+compact.strip.paddingRight+compactSlotLeft(choicesNow.size)
        pickedCompactScroll=FilmPickerMotion.compactSelectionScroll(viewport,contentWidth,localStart,width)
        if(current()!=id){source.haptic();selectionChanged=true;choose(id)}
        sync();dismiss(animated)
    }

    override fun onMeasure(w:Int,h:Int){
        sizeDeck(MeasureSpec.getSize(w), MeasureSpec.getSize(h))
        super.onMeasure(w,h)
        val available = (measuredWidth - editor.paddingLeft - editor.paddingRight - dp(34)).coerceAtLeast(1)
        val headerHeight = MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY)
        groupSwitch.measure(MeasureSpec.makeMeasureSpec(available * 3 / 5, MeasureSpec.AT_MOST), headerHeight)
        title.measure(MeasureSpec.makeMeasureSpec(available - groupSwitch.measuredWidth, MeasureSpec.EXACTLY), headerHeight)
        // Keep the scroll viewport's real height separate from its deck content.
        val gridHeight=(measuredHeight-endDeckY).coerceAtLeast(1)
        grid.measure(MeasureSpec.makeMeasureSpec(measuredWidth,MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(gridHeight,MeasureSpec.EXACTLY))
        if (empty.visibility==VISIBLE) empty.measure(MeasureSpec.makeMeasureSpec(measuredWidth,MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(gridHeight,MeasureSpec.AT_MOST))
    }

    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int){
        super.onLayout(changed,l,t,r,b)
        if(!mounted)mount()
        grid.layout(0,endDeckY,width,height.coerceAtLeast(endDeckY))
        top.translationY=-editor.paddingBottom.toFloat()
        val titleLeft = editor.paddingLeft + dp(13)
        val end = width - editor.paddingRight - dp(13)
        title.layout(titleLeft, headerTop, titleLeft + title.measuredWidth, headerTop + dp(48))
        groupSwitch.layout(end - groupSwitch.measuredWidth, headerTop, end, headerTop + dp(48))
        empty.layout(0,endDeckY,width,endDeckY+empty.measuredHeight)
        if(initialFilterScrollPending){
            initialFilterScrollPending=false
            compact.filters.scrollTo(filterScroll,0)
        }
        if(initialScrollPending&&deck.height>1&&grid.height>0){
            initialScrollPending=false
            val first=choicesNow.indexOfFirst{c->start[c.id]?.let{it.right>startDeck.left&&it.left<startDeck.right}==true}
            val selected = choicesNow.indexOfFirst { it.id == current() }
            val restored = restoredStockId
            restoredStockId = null
            val restoredIndex = choicesNow.indexOfFirst { it.id == restored }
            pendingAnchor = when {
                restored == "" -> null
                restoredIndex >= 0 -> restoredIndex
                !groupSwitch.isChecked -> first
                filmScroll == 0 -> null
                start[current()]?.let { it.right > startDeck.left && it.left < startDeck.right } == true -> selected
                else -> first
            }
        }
        pendingAnchor?.let { index ->
            val slot = slots.firstOrNull { it.compactIndex == index && !it.heading }
            val y = slot?.y ?: 0
            val heading = slots.lastOrNull { it.heading && it.y <= y }
            // Show the group's name when it fits together with the anchored stock.
            val target = if (heading != null && y + cardHeight() - heading.y <= grid.height) heading.y else y
            grid.scrollTo(0, target)
            pendingAnchor = null
        }
        reflow.onLayout()
        updatePlacement()
        scheduleThumbnails()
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
            return RectF(x,startDeck.top,right,startDeck.top+compactHeight())
        }
        val original=start[id]
        if(original!=null)return original.takeIf{it.right>startDeck.left&&it.left<startDeck.right}
        if(!filterChanged)return null
        // A new category starts the original horizontal strip at its first card.
        val w=sharedCardWidth.takeIf{it>0}?.toFloat() ?: ((startDeck.width()-dp(8))/2.5f).coerceAtLeast(1f)
        val step=compactSlotPitch.takeIf{it>0f} ?: w+dp(4)
        val x=startDeck.left+compact.carousel.paddingLeft+compact.strip.paddingLeft+(i*step).roundToInt()
        if(x>=startDeck.right)return null
        return RectF(x,startDeck.top,x+w,startDeck.top+compactHeight())
    }

    // In a split editor the filters start inside the right pane. Expand the
    // same row to the grid margins, keeping the original strip scroll on return.
    private fun placeFilterRow(p: Float) {
        val row = compact.filterRow
        val margin = dp(12)
        val left = editor.paddingLeft + margin
        val available = (width - left - editor.paddingRight - margin).coerceAtLeast(1)
        val stretch = available > startRow.width() + dp(48) ||
            startRow.right > width - editor.paddingRight || startRow.left < editor.paddingLeft
        val rowW = (if (stretch) mix(startRow.width(), available.toFloat(), p) else startRow.width()).roundToInt()
        val rowH = startRow.height().roundToInt()
        row.translationX = if (stretch) mix(startRow.left, left.toFloat(), p) else startRow.left
        if (row.measuredWidth != rowW || row.measuredHeight != rowH) {
            row.measure(MeasureSpec.makeMeasureSpec(rowW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(rowH, MeasureSpec.EXACTLY))
        }
        if (row.left != 0 || row.top != 0 || row.width != rowW || row.height != rowH) {
            row.layout(0, 0, rowW, rowH)
        }
        if (stretch && p < 1f && !filterChanged) compact.filters.scrollTo(filterScroll, 0)
        if (stretch && p < 1f && filterChanged) {
            // A chip at the end may have been visible only on the expanded row.
            val track = compact.filters.getChildAt(0) as? ViewGroup ?: return
            val chip = (track.childCount - 1 downTo 0).firstNotNullOfOrNull {
                track.getChildAt(it).takeIf { child -> child.isSelected }
            } ?: return
            val x = compact.filters.scrollX
            val w = compact.filters.width
            if (chip.left < x) compact.filters.scrollTo(chip.left, 0)
            else if (chip.right > x + w) compact.filters.scrollTo(chip.right - w, 0)
        }
    }

    private fun updatePlacement(){
        if(!mounted||closed)return
        val p=fraction
        val rowY=mix(startRow.top,endRowY.toFloat(),p)
        val deckTop=endDeckY
        val gridY=mix(startDeck.top,deckTop.toFloat(),p)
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
        groupSwitch.alpha = title.alpha
        groupSwitch.translationY = title.translationY
        groupSwitch.isEnabled = isExpanded && p == 1f
        placeFilterRow(p)
        compact.filterRow.translationY=rowY
        val expandedIcon=p>=.50f
        if(expandedIcon!=toggleExpanded){
            toggleExpanded=expandedIcon
            compact.toggle.setImageResource(if(expandedIcon)R.drawable.ic_film_picker_collapse else R.drawable.ic_film_picker_expand)
            compact.toggle.contentDescription=context.getString(if(expandedIcon)R.string.film_picker_close else R.string.film_picker_expand)
        }
        backdrop.setProgress(p,dp(24).toFloat(),surfaceY)
        grid.translationY=gridY-deckTop;grid.alpha=1f
        empty.translationY=grid.translationY;empty.alpha=clamp((p-.32f)/.55f)
        val gridScroll=grid.scrollY
        val cw=cardWidth().toFloat()
        val compactW=compactCardWidth()
        val compactH=compactHeight()
        val footer=footerHeight
        val animatedHeight=mix(compactH.toFloat(),cardHeight().toFloat(),p).roundToInt()
        val enterOffset=dp(30)*(1f-p)
        val enterAlpha=clamp((p-.34f)/.58f)
        for ((position, slot) in slots.withIndex()) {
            val v = deck.getChildAt(position)
            if (slot.heading) {
                v.alpha = title.alpha
                continue
            }
            if(previewSource!=null && v is FilmStockCard){
                if(v===noFilm && noFilmInHeading)v.fold() else v.placement(p,compactW,compactH,footer)
            }
            val i = slot.compactIndex
            val start = startFor(choicesNow[i].id, i)
            val gx = (v.layoutParams as FrameLayout.LayoutParams).leftMargin.toFloat()
            val gy = deckTop + slot.y.toFloat() - gridScroll
            // The drawable is already sized in dp in both layouts. Move its center, never
            // stretch the whole TextView to a differently proportioned compact card.
            val dx=if(start!=null)mix(start.centerX()-cw/2f,gx,p) else gx
            val dy=if(start!=null)mix(start.top,gy,p) else gy+enterOffset
            v.translationX=dx-gx;v.translationY=dy-gy-grid.translationY
            if (v.isSelected) pickedOffset?.let {
                v.translationX += it.x * p
                v.translationY += it.y * p
            }
            v.alpha=if(start!=null)1f else enterAlpha
            v.clipBounds=if(start!=null&&p<1f){
                val compactX=start.centerX()-cw/2f
                val left=(startDeck.left-compactX).coerceIn(0f,cw)
                val right=(startDeck.right-compactX).coerceIn(left,cw)
                Rect(mix(left,0f,p).roundToInt(),0,mix(right,cw,p).roundToInt(),animatedHeight)
            }else null
        }
        reflow.applyFrame()
        updateTopVisibility()
    }

    private fun showsTopAt(y: Int): Boolean {
        val range = (deck.height - grid.height).coerceAtLeast(0)
        val threshold = minOf(pitch * 2, maxOf(pitch / 2, range * 2 / 3))
        return isExpanded && fraction >= 1f && y > 0 && y >= threshold
    }

    private fun updateTopVisibility() {
        val next = if (showsTopAt(grid.scrollY)) VISIBLE else GONE
        if (top.visibility != next) top.visibility = next
    }

    /** Return into the real grid without selecting a stock, regrouping or folding it. */
    fun revealStoryCard(tile: FilmStockCard) {
        if (tile.parent !== deck || grid.height <= 0) return
        val viewport = (grid.height - editor.paddingBottom).coerceAtLeast(1)
        var y = maxOf(grid.scrollY, tile.bottom - viewport).coerceAtMost(tile.top)
        // The floating button may appear as a result of the new scroll position.
        val button = top.layoutParams as LayoutParams
        val buttonLeft = width - button.marginEnd - button.width
        if (tile.right > buttonLeft && showsTopAt(y)) {
            val clearHeight = viewport - button.height - button.bottomMargin - gap
            y = maxOf(y, tile.bottom - clearHeight).coerceAtMost(tile.top)
        }
        grid.scrollTo(0, y)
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
        // Blend out the initial lift before the shortest possible committed drag (44 dp).
        val lift = guideLift * (1f - distance / dp(44)).coerceIn(0f, 1f)
        render(FilmPickerMotion.dragProgress(distance + lift,travel))
    }
    fun completeDrag(open:Boolean){
        // A swipe within the compact strip should be enough even on a tall display.
        val threshold = minOf(.17f, dp(64) / travel)
        if(open && fraction >= threshold) expand() else dismiss()
    }
    var onExpanded: (() -> Unit)? = null

    /** The first visible row may be offset by restored scroll, a group heading or "None". */
    fun firstVisibleRow(): List<FilmStockCard> {
        val row = ArrayList<FilmStockCard>(columns)
        for (i in 0 until deck.childCount) {
            val tile = deck.getChildAt(i) as? FilmStockCard ?: continue
            if (tile.stockId == "none" || tile.top < grid.scrollY || tile.top >= grid.scrollY + grid.height) continue
            if (row.isNotEmpty() && tile.top != row.first().top) break
            row += tile
        }
        return row
    }

    fun expand(restoreStockId: String? = null){
        if(committed||closing)return
        restoredStockId = restoreStockId
        mount()
        committed=true
        onExpansionChanged(true)
        render(maxOf(fraction, FilmPickerMotion.dragProgress(guideLift, travel)))
        between(1f,280){
            // Opening has already settled. Reserve the quiet period for actual motion.
            if (canRefine()) {
                removeCallbacks(refine)
                postDelayed(refine, 64L)
            }
            if(!isInTouchMode)compact.toggle.requestFocus()
            compact.toggle.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            if (onExpanded != null) {
                doOnPreDraw { if (isExpanded && !closed) onExpanded?.invoke() }
            }
        }
    }
    private fun showPull(distance:Float){
        if(closing||!committed)return
        reflow.cancel()
        animator?.cancel()
        render(1f-FilmPickerMotion.dragProgress((distance-dp(6)).coerceAtLeast(0f),travel))
    }
    private fun stopPull(closeNow:Boolean){
        if(closing||!committed)return
        if(closeNow){haptic();dismiss()}else between(1f,190) { afterMotion() }
    }
    fun dismiss(animated:Boolean=true){
        if(closed||closing&&animated)return
        reflow.cancel()
        closing=true
        interruptRefinement()
        if(animated&&mounted)between(0f,245,::finishDismiss)else finishDismiss()
    }

    private var coverageReleased = false
    private fun releaseCoverage() {
        if (committed && !coverageReleased) {
            coverageReleased = true
            onExpansionChanged(false)
        }
    }

    override fun onDetachedFromWindow(){
        interruptRefinement()
        releaseCoverage()
        previews?.close()
        previews=null
        super.onDetachedFromWindow()
    }

    private fun finishDismiss(){
        if(closed)return
        closed=true;animator?.cancel();backdrop.clear()
        previews?.close()
        previews=null
        if(mounted){
            placeFilterRow(0f)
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
            styleNoFilm(false)
            compact.cards.forEach{(key,v)->
                v.translationX=0f;v.translationY=0f
                v.clipBounds=null;v.alpha=1f
                (v as? FilmStockCard)?.fold()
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
        (parent as? ViewGroup)?.removeView(this)
        releaseCoverage()
        dismissed()
    }
}
