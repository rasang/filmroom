package dev.filmroom.ui

import android.content.Context
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.filmroom.R
import android.graphics.*
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.widget.Button
import kotlin.math.roundToInt

/** Same button, selection state, artwork, accessibility node and click target in both layouts. */
internal class FilmStockCard(context:Context,val stockId:String):Button(context) {
    private val density=resources.displayMetrics.density
    private fun dp(n:Float)=n*density
    private var progress=-1f
    private var compactWidth=0
    private var compactHeight=0
    private var footerHeight=0
    private var loaded=0L
    private var previousThumbnail:Bitmap?=null
    internal var waitingForNative = false
        set(value) { if (field != value) { field = value; invalidate() } }
    // A wide viewport can hold more images than the off-screen cache.
    internal var hasRefinedThumbnail = false
    internal var thumbnail:Bitmap?=null
        set(value){
            if(field===value)return
            hasRefinedThumbnail = false
            previousThumbnail = if (value == null) null else field
            field=value
            loaded=if(value==null)0 else SystemClock.uptimeMillis()
            invalidate()
        }

    internal var readOnlyStory=false
    internal var retry:(()->Unit)?=null
        set(value){field=value;invalidate()}
    internal var candidate:((Boolean)->Unit)?=null
    private var pressedCandidate=false
    private fun stopCandidate(){if(pressedCandidate){pressedCandidate=false;candidate?.invoke(false)}}
    private var downX=0f
    private var downY=0f
    private val slop=android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var retryTap=false
    private val retryBox=RectF()
    override fun onTouchEvent(event:MotionEvent):Boolean {
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN -> {
                retryTap=retry!=null && progress>=.99f && retryBox.contains(event.x,event.y)
                if(!retryTap && !readOnlyStory && isEnabled && progress>=.99f && candidate!=null){
                    downX=event.x;downY=event.y
                    pressedCandidate=true
                    candidate?.invoke(true)
                }
            }
            MotionEvent.ACTION_MOVE -> if(kotlin.math.abs(event.x-downX)>slop || kotlin.math.abs(event.y-downY)>slop)stopCandidate()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_DOWN -> stopCandidate()
            MotionEvent.ACTION_CANCEL -> {stopCandidate();retryTap=false}
        }
        return super.onTouchEvent(event)
    }
    override fun onDetachedFromWindow() {
        stopCandidate()
        retryTap=false
        super.onDetachedFromWindow()
    }
    override fun performLongClick():Boolean {stopCandidate();retryTap=false;return super.performLongClick()}
    override fun performClick():Boolean {
        if(readOnlyStory)return false
        if(!retryTap)return super.performClick()
        retryTap=false
        retry?.invoke()
        return true
    }
    override fun onInitializeAccessibilityNodeInfo(info:AccessibilityNodeInfo){
        super.onInitializeAccessibilityNodeInfo(info)
        if(retry!=null){
            info.contentDescription="$contentDescription, "+context.getString(R.string.ed_failed)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.ed_retry_action,context.getString(R.string.ed_retry)))
        }
    }
    override fun performAccessibilityAction(action:Int,arguments:android.os.Bundle?):Boolean{
        retryTap=false
        if(action==R.id.ed_retry_action && retry!=null){retry?.invoke();return true}
        return super.performAccessibilityAction(action,arguments)
    }
    private fun pending(canvas:Canvas,w:Float,h:Float){
        val x=w/2;val y=h/2
        brush.color=FilmroomPalette.accent
        if(retry==null){
            brush.style=Paint.Style.STROKE;brush.strokeWidth=dp(2f)
            val r=dp(9f)
            canvas.drawArc(x-r,y-r,x+r,y+r,(SystemClock.uptimeMillis()%1000)*.36f,255f,false,brush)
            postInvalidateOnAnimation()
        }else{
            retryBox.set(x-dp(36f),y-dp(6f),x+dp(36f),y+dp(42f))
            brush.style=Paint.Style.FILL
            brush.color=FilmroomPalette.raised
            canvas.drawRoundRect(x-dp(27f),y+dp(3f),x+dp(27f),y+dp(28f),dp(12f),dp(12f),brush)
            brush.color=FilmroomPalette.accent
            brush.textAlign=Paint.Align.CENTER
            brush.textSize=minOf(dp(12f),w/9)
            canvas.drawText(context.getString(R.string.ed_retry),x,y+dp(19f),brush)
            brush.color=FilmroomPalette.muted
            val label=context.getString(R.string.ed_failed)
            brush.textSize*=minOf(1f,(w-dp(8f))/brush.measureText(label))
            canvas.drawText(label,x,y-dp(4f),brush)
        }
        brush.style=Paint.Style.FILL
    }

    fun placement(p:Float,fromWidth:Int,fromHeight:Int,footer:Int){
        if(p==progress && compactWidth==fromWidth && compactHeight==fromHeight && footerHeight==footer)return
        compactWidth=fromWidth
        compactHeight=fromHeight
        footerHeight=footer
        progress=p
        invalidate()
    }
    fun fold(){
        retryTap=false
        progress=-1f
        thumbnail=null
        labels=null
        invalidate()
    }

    private class Labels(val width:Int,val caption:String,val brand:StaticLayout?,val name:StaticLayout)
    private var labels:Labels?=null
    private fun labels(space:Int):Labels {
        val caption=text.toString()
        labels?.takeIf{it.width==space && it.caption==caption}?.let{return it}
        // Keep the push value visible even when the model wraps on narrow phones.
        val lines=caption.replace(" · +1 PUSH"," +1").replace(" · +2 PUSH"," +2").split('\n',limit=2)
        fun line(label:String,sp:Float,bold:Boolean,limit:Int):StaticLayout {
            val brush=TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize=sp*resources.displayMetrics.scaledDensity
                typeface=Typeface.create(if(bold)"sans-serif-medium" else "sans-serif",Typeface.NORMAL)
            }
            // Keep a nearly fitting word such as Kodachrome intact. Cap the adjustment
            // so larger accessibility fonts can still wrap normally.
            val longest=label.split(' ').maxOf{brush.measureText(it)}
            if(longest>space)brush.textScaleX=((space-1)/longest).coerceAtLeast(.90f)
            return StaticLayout.Builder.obtain(label,0,label.length,brush,space)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE).setMaxLines(limit)
                .setEllipsize(TextUtils.TruncateAt.END).build()
        }
        return Labels(space,caption,if(lines.size>1)line(lines.first(),10f,false,1) else null,
            line(lines.last(),11.5f,true,2)).also{labels=it}
    }
    private val brush=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val box=RectF()
    private val image=RectF()
    private val clip=Path()
    private val tick=Path()

    /** Carry the panel color with a lifted transparent tile. The selected tile
     * already paints its own raised fill and outline, as does the expanded grid. */
    fun drawStoryFront(canvas: Canvas) {
        if (progress < 0f && !isSelected) {
            brush.style = Paint.Style.FILL
            brush.color = FilmroomPalette.surface
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), dp(12f), dp(12f), brush)
        }
        draw(canvas)
    }

    override fun draw(canvas:Canvas){
        if(progress<0f || width<=0 || height<=footerHeight){super.draw(canvas);return}
        val p=progress
        val radius=dp(12f)
        val w=width.toFloat()
        val h=FilmPickerMotion.lerp(compactHeight.toFloat(),height.toFloat(),p)
        val photoHeight=(height-footerHeight).toFloat()
        val rollOnly = thumbnail == null && retry == null && waitingForNative
        val reveal=((p-.15f)/.70f).coerceIn(0f,1f)
        val footer=((p-.48f)/.50f).coerceIn(0f,1f)
        val insetX=(w-compactWidth).coerceAtLeast(0f)*.5f*(1f-p)
        box.set(insetX,0f,w-insetX,h)
        brush.style=Paint.Style.FILL
        brush.color=FilmroomPalette.raised
        brush.alpha=if(isSelected)255 else (255*reveal).roundToInt()
        canvas.drawRoundRect(box,radius,radius,brush)

        if(reveal>0f){
            val checkpoint=canvas.save()
            clip.rewind()
            clip.addRoundRect(box,radius,radius,Path.Direction.CW)
            canvas.clipPath(clip)
            val bottom=(h-footerHeight).coerceAtLeast(0f)
            canvas.clipRect(0f,0f,w,bottom)
            brush.color=FilmroomPalette.inset
            brush.alpha=(reveal*255).roundToInt()
            canvas.drawRect(0f,0f,w,bottom,brush)
            if(thumbnail==null && !rollOnly && p>=.99f)pending(canvas,w,bottom)
            thumbnail?.let { bitmap ->
                val fade=((SystemClock.uptimeMillis()-loaded)/110f).coerceIn(0f,1f)
                if(fade<1f)postInvalidateOnAnimation()
                val size=maxOf(w,photoHeight)*(1f+.045f*(1f-p))
                image.set((w-size)/2f,(bottom-size)/2f,(w+size)/2f,(bottom+size)/2f)
                if (fade >= 1f) previousThumbnail = null
                previousThumbnail?.let { draft ->
                    brush.alpha = (255 * reveal).roundToInt()
                    canvas.drawBitmap(draft, null, image, brush)
                }
                brush.alpha=(255*fade*reveal).roundToInt()
                canvas.drawBitmap(bitmap,null,image,brush)
            }
            canvas.restoreToCount(checkpoint)
        }

        // Animate the original roll, not a stretched snapshot of the whole text button.
        val art=compoundDrawables[1]
        val edge=minOf(dp(36f),w*.32f)
        val inset=dp(3f)
        if(art!=null && art.bounds.width()>0){
            val initial=art.bounds.width().toFloat()
            val size=FilmPickerMotion.lerp(initial,if(rollOnly) minOf(initial,w*.6f) else edge,p)
            val cx=FilmPickerMotion.lerp(w/2f,if(rollOnly) w/2f else inset+edge/2f,p)
            val cy=FilmPickerMotion.lerp(paddingTop+initial/2f,if(rollOnly) (h-footerHeight)/2f else h-footerHeight/2f,p)
            val save=canvas.save()
            canvas.translate(cx-size/2f,cy-size/2f)
            canvas.scale(size/initial,size/initial)
            art.draw(canvas)
            canvas.restoreToCount(save)
        }
        if(p<.4f){
            val alpha=paint.alpha
            paint.color=currentTextColor
            paint.alpha=(255*(1f-p/.4f)).roundToInt()
            val save=canvas.save()
            canvas.translate(compoundPaddingLeft.toFloat(),compoundPaddingTop+dp(5f)*p)
            layout?.draw(canvas)
            canvas.restoreToCount(save)
            paint.alpha=alpha
        }
        if(footer>0f){
            val left=if(rollOnly) inset else edge+inset+dp(1f)
            val caption=labels((w-left-dp(5f)).toInt().coerceAtLeast(1))
            val gap=if(caption.brand==null)0f else dp(1f)
            val blockHeight=caption.name.height+(caption.brand?.height ?: 0)+gap
            val save=canvas.save()
            canvas.translate(left,h-(footerHeight+blockHeight)/2f+dp(4f)*(1f-footer))
            caption.brand?.let{
                it.paint.color=FilmroomPalette.muted
                it.paint.alpha=(255*footer).roundToInt()
                it.draw(canvas)
                canvas.translate(0f,it.height+gap)
            }
            caption.name.paint.color=if(isSelected)FilmroomPalette.accent else FilmroomPalette.ink
            caption.name.paint.alpha=(255*footer).roundToInt()
            caption.name.draw(canvas)
            canvas.restoreToCount(save)
        }
        if(isPressed || isFocused){
            brush.color=0x22ffffff
            canvas.drawRoundRect(box,radius,radius,brush)
        }
        if(isSelected){
            val stroke=dp(1f+p)
            brush.style=Paint.Style.STROKE
            brush.strokeWidth=stroke
            brush.color=FilmroomPalette.accent
            box.inset(stroke/2,stroke/2)
            canvas.drawRoundRect(box,radius-stroke/2,radius-stroke/2,brush)
            if(footer>0f){
                val cx=w-dp(15f);val cy=dp(15f)
                brush.style=Paint.Style.FILL
                brush.alpha=(255*footer).roundToInt()
                canvas.drawCircle(cx,cy,dp(9f),brush)
                tick.rewind()
                tick.moveTo(cx-dp(3.8f),cy)
                tick.lineTo(cx-dp(.9f),cy+dp(2.7f))
                tick.lineTo(cx+dp(4f),cy-dp(2.8f))
                brush.color=FilmroomPalette.onAccent
                brush.alpha=(255*footer).roundToInt()
                brush.style=Paint.Style.STROKE
                brush.strokeCap=Paint.Cap.ROUND
                brush.strokeWidth=dp(1.8f)
                canvas.drawPath(tick,brush)
            }
        }
    }
}
