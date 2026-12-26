package dev.filmroom.effects

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.filmroom.R
import dev.filmroom.ui.FilmroomPalette as Palette
import dev.filmroom.ui.haptic
import dev.filmroom.ui.sheetSurface
import kotlin.math.roundToInt

/** Only borrows the already decoded still. Progress never outruns the encoder or MediaStore. */
internal class MotionExportPanel(
    context:Context, image:Bitmap?, private val live:Boolean, onCancel:()->Unit
): LinearLayout(context) {
    private fun dp(n:Int)=(resources.displayMetrics.density*n).roundToInt()
    private val title=TextView(context).apply {
        textSize=18f;setTextColor(Palette.ink);gravity=Gravity.CENTER
        isAccessibilityHeading=true;accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
        setText(if(live) R.string.review_live_exporting else R.string.review_video_exporting)
    }
    private val progress=object:View(context){
        val frame=RectF()
        val clip=Path()
        val dark=Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter=ColorMatrixColorFilter(ColorMatrix().apply{
                setSaturation(.55f);postConcat(ColorMatrix().apply{setScale(.45f,.45f,.45f,1f)})
            })
        }
        val clear=Paint(Paint.FILTER_BITMAP_FLAG)
        val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply{ strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND }
        val tick=Path()
        val dst=RectF()
        override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
            val fw=minOf(w.toFloat(),h*.8f)
            frame.set((w-fw)/2,(h-fw*1.25f)/2,(w+fw)/2,(h+fw*1.25f)/2)
            clip.reset();clip.addRoundRect(frame,dp(5).toFloat(),dp(5).toFloat(),Path.Direction.CW)
            val cx=w/2f;val cy=h/2f
            val sx=image?.width?.toFloat()?:1f;val sy=image?.height?.toFloat()?:1f
            val scale=maxOf(fw/sx,frame.height()/sy)
            dst.set(cx-sx*scale/2,cy-sy*scale/2,cx+sx*scale/2,cy+sy*scale/2)
            tick.reset();tick.moveTo(cx-dp(12),cy);tick.lineTo(cx-dp(4),cy+dp(8));tick.lineTo(cx+dp(12),cy-dp(9))
        }
        override fun onDraw(canvas:Canvas) {
            val cx=width/2f;val cy=height/2f
            val edge=frame.left+frame.width()*percent/100f
            canvas.save();canvas.clipPath(clip)
            canvas.drawColor(Palette.raised)
            if (image!=null && !image.isRecycled) {
                canvas.drawBitmap(image,null,dst,dark)
                if(!stopped){
                    canvas.save();canvas.clipRect(frame.left,frame.top,edge,frame.bottom)
                    canvas.drawBitmap(image,null,dst,clear);canvas.restore()
                }
            }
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
                val size=minOf(dp(52).toFloat(),frame.width()*.18f)
                pen.color=Color.WHITE;pen.textSize=size;pen.setShadowLayer(dp(9).toFloat(),0f,1f,0x99000000.toInt())
                val number=percent.toString()
                val w=pen.measureText(number)
                val left=cx-(w+size*.54f)/2
                canvas.drawText(number,left,cy+size*.34f,pen)
                pen.textSize=size*.53f
                canvas.drawText("%",left+w+dp(3),cy+size*.34f,pen)
            }
            canvas.restore()
        }
    }
    private val buttons=LinearLayout(context).apply{isBaselineAligned=false;gravity=Gravity.CENTER}
    private var percent=0
    private var stopped=false
    var completed=false
        private set
    init{
        tag="motion-export-panel"
        orientation=VERTICAL;isClickable=true;isFocusable=true
        setBackgroundColor(Palette.inset)
        fun pad(l:Int,t:Int,r:Int,b:Int){
            val x=dp(if(resources.configuration.screenHeightDp<480)16 else 26)
            val y=dp(if(resources.configuration.screenHeightDp<480)10 else 24)
            setPadding(l+x,t+y,r+x,b+y)
        }
        pad(0,0,0,0)
        setOnApplyWindowInsetsListener { _,i -> pad(i.systemWindowInsetLeft,i.systemWindowInsetTop,i.systemWindowInsetRight,i.systemWindowInsetBottom);i }
        val short=resources.configuration.screenHeightDp<480
        val gap=dp(if(short)8 else 22)
        addView(ScrollView(context).apply{ addView(title,FrameLayout.LayoutParams(-1,-2)) },LayoutParams(-1,-2))
        addView(progress,LayoutParams(-1,0,1f).apply{topMargin=gap;bottomMargin=gap})
        addView(buttons,LayoutParams(-1,-2))
        progress.contentDescription="0%"
        button(R.string.review_cancel_video,false) {
            isEnabled=false;setText(R.string.review_cancel_wait);onCancel()
        }
    }
    private fun button(label:Int,primary:Boolean,click:Button.()->Unit){
        val b=Button(context).apply{
            setText(label);setSingleLine(false);isAllCaps=false;maxLines=Int.MAX_VALUE;ellipsize=null
            textSize=15f;minimumHeight=dp(48);minHeight=dp(48);minWidth=0;minimumWidth=0
            setTextColor(if(primary)Palette.onAccent else Palette.ink)
            backgroundTintList=null
            background=RippleDrawable(ColorStateList.valueOf(0x22FFFFFF),sheetSurface(context,if(primary)Palette.accent else Palette.raised),null)
            setPadding(dp(8),dp(10),dp(8),dp(10))
            setOnClickListener { haptic();click() }
        }
        buttons.addView(b,LayoutParams(0,-1,1f).apply{if(buttons.childCount>0)marginStart=dp(9)})
    }
    fun update(fraction:Float){
        if(completed || !fraction.isFinite())return
        val next=(fraction.coerceIn(0f,1f)*100).toInt().coerceIn(percent,99)
        if(next==percent)return
        percent=next;progress.contentDescription="$percent%";progress.invalidate()
    }
    fun finish(message:CharSequence,success:Boolean,failed:Boolean,done:()->Unit,action:()->Unit){
        if(completed)return
        completed=true;stopped=!success
        if(success)percent=100
        title.text=message;progress.contentDescription=if(success)"100%" else null
        progress.invalidate()
        buttons.removeAllViews()
        button(R.string.review_finish,false){done()}
        button(when {
            !success -> if (failed) R.string.flow_retry else R.string.review_export_again
            live -> R.string.review_play_live
            else -> R.string.review_play_video
        },true){action()}
    }
}
