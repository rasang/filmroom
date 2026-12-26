package dev.filmroom.effects

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.FilmroomPalette as Palette
import dev.filmroom.ui.haptic
import dev.filmroom.ui.sheetSurface
import kotlin.math.roundToInt

/** Scan over the settled GL scene, including its frame, without decoding or rendering a second image. */
internal class MotionExportPanel(
    context:Context, private val preview:View?, live:Boolean, onCancel:()->Unit
): FrameLayout(context) {
    private fun dp(n:Int)=(resources.displayMetrics.density*n).roundToInt()
    private val progress=object:View(context){
        val frame=RectF()
        val dark=Paint().apply { color=0x8c000000.toInt() }
        val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply{ strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND }
        val tick=Path()
        override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
            val cx=w/2f;val cy=h/2f
            tick.reset();tick.moveTo(cx-dp(12),cy);tick.lineTo(cx-dp(4),cy+dp(8));tick.lineTo(cx+dp(12),cy-dp(9))
        }
        override fun onDraw(canvas:Canvas) {
            // The page and this panel are siblings. Use the actual page bounds after resize
            // so the scan never crops the light table or paints the letterbox.
            val panel=this@MotionExportPanel
            val page=preview?.takeIf { it.parent===panel.parent && it.width>0 && it.height>0 }
            if(page==null)frame.set(0f,0f,width.toFloat(),height.toFloat())
            else {
                val x=page.x-panel.x;val y=page.y-panel.y
                frame.set(x,y,x+page.width,y+page.height)
            }
            val cx=width/2f;val cy=height/2f
            val edge=frame.left+frame.width()*percent/100f
            canvas.save();canvas.clipRect(frame)
            canvas.drawRect(if(stopped)frame.left else edge,frame.top,frame.right,frame.bottom,dark)
            pen.clearShadowLayer()
            if (completed && !stopped) {
                pen.color=0x99191919.toInt();pen.style=Paint.Style.FILL
                canvas.drawCircle(cx,cy,dp(28).toFloat(),pen)
                pen.style=Paint.Style.STROKE;pen.color=Color.WHITE;pen.strokeWidth=dp(3).toFloat()
                canvas.drawPath(tick,pen)
            } else if(!stopped){
                canvas.drawColor(0x22000000)
                pen.strokeWidth=dp(2).toFloat();pen.color=0xffffefcd.toInt()
                pen.setShadowLayer(dp(12).toFloat(),0f,0f,0x99f9bd67.toInt())
                canvas.drawLine(edge,frame.top,edge,frame.bottom,pen)
            }
            canvas.restore()
        }
    }
    private var percent=0
    private var stopped=false
    private var cancelling=false
    var completed=false
        private set

    private val number=TextView(context).apply {
        tag="motion-export-percent"
        gravity=Gravity.CENTER
        includeFontPadding=false
        setTextColor(Color.WHITE)
        setShadowLayer(dp(7).toFloat(),0f,dp(1).toFloat(),0xcc000000.toInt())
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO // Progress exposes the same value.
    }
    private val cancel=Button(context).apply {
        tag="motion-export-cancel"
        text=L10n.text(R.string.review_cancel_video)
        isAllCaps=false
        textSize=14f
        gravity=Gravity.CENTER
        minWidth=dp(96);minimumWidth=minWidth
        minHeight=dp(48);minimumHeight=minHeight
        setTextColor(Palette.ink)
        backgroundTintList=null
        stateListAnimator=null
        elevation=0f
        val pill=sheetSurface(context,0xb01a1a1a.toInt(),32).apply {
            setStroke(1,0x50ffffff)
        }
        // A light visual footprint with a full-height touch target.
        background=InsetDrawable(RippleDrawable(ColorStateList.valueOf(0x30ffffff),pill,null),
            0,dp(4),0,dp(4))
        setPadding(dp(18),dp(6),dp(18),dp(6))
        accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
        setOnClickListener {
            if(completed || cancelling)return@setOnClickListener
            cancelling=true
            isEnabled=false
            text=L10n.text(R.string.review_cancel_wait)
            haptic()
            onCancel()
        }
    }
    private val controls=object:LinearLayout(context) {
        init {
            orientation=VERTICAL
            gravity=Gravity.CENTER_HORIZONTAL
            addView(number,LinearLayout.LayoutParams(-1,-2))
            addView(cancel,LinearLayout.LayoutParams(-2,-2))
        }
        override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
            val w=MeasureSpec.getSize(widthMeasureSpec)
            val h=MeasureSpec.getSize(heightMeasureSpec)
            // Reserve the localized button first, including large-font line height.
            cancel.measure(MeasureSpec.makeMeasureSpec(w,MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))
            val gap=minOf(dp(12),h/24)
            (number.layoutParams as LinearLayout.LayoutParams).bottomMargin=gap
            val preferred=(minOf(w.toFloat(),h*.8f)*.18f).coerceIn(dp(22).toFloat(),dp(52).toFloat())
            val size=minOf(preferred, ((h-cancel.measuredHeight-gap)*.75f).coerceAtLeast(dp(12).toFloat()))
            if(number.textSize!=size)number.setTextSize(TypedValue.COMPLEX_UNIT_PX,size)
            super.onMeasure(widthMeasureSpec,heightMeasureSpec)
        }
    }

    init {
        tag="motion-export-panel"
        isClickable=true
        accessibilityPaneTitle=L10n.text(if(live) R.string.review_live_exporting else R.string.review_video_exporting)
        addView(progress,LayoutParams(-1,-1))
        addView(controls,LayoutParams(-1,-2,Gravity.CENTER))
        showPercent()
    }
    private fun showPercent(){
        val label="$percent%"
        number.text=SpannableString(label).apply {
            setSpan(RelativeSizeSpan(.53f),lastIndex,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        progress.contentDescription=label
        progress.invalidate()
    }
    fun update(fraction:Float){
        if(completed || !fraction.isFinite())return
        val next=(fraction.coerceIn(0f,1f)*100).toInt().coerceIn(percent,99)
        if(next==percent)return
        percent=next
        showPercent()
    }

    /** The activity owns the result and restores the same page after this final frame. */
    fun finish(success:Boolean){
        if(completed)return
        completed=true
        stopped=!success
        cancel.isEnabled=false
        cancel.setOnClickListener(null)
        removeView(controls)
        if(success)percent=100
        progress.contentDescription=if(success)"100%" else null
        progress.invalidate()
    }
}
