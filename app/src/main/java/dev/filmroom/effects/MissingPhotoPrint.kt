package dev.filmroom.effects

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import dev.filmroom.R

/** A print slips behind an empty mount once, without looping while the picker is open. */
internal class MissingPhotoPrint(context: Context) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val photo = context.getDrawable(R.drawable.dusk_coast)
    private val print = RectF(0f,0f,66f,51f)
    private val corners = Path().apply {
        moveTo(93f,49f);lineTo(93f,35f);lineTo(109f,35f)
        moveTo(163f,35f);lineTo(179f,35f);lineTo(179f,49f)
        moveTo(179f,81f);lineTo(179f,95f);lineTo(163f,95f)
        moveTo(109f,95f);lineTo(93f,95f);lineTo(93f,81f)
    }
    private var fade:ValueAnimator?=null
    private var remaining=0f
    private var played=false
    init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (played || !ValueAnimator.areAnimatorsEnabled()) return
        played=true
        remaining=1f
        fade=ValueAnimator.ofFloat(1f,0f).apply {
            duration=840
            addUpdateListener { remaining=it.animatedValue as Float; invalidate() }
            start()
        }
    }
    override fun onDetachedFromWindow() {
        fade?.cancel();fade=null;remaining=0f
        super.onDetachedFromWindow()
    }
    override fun onDraw(canvas:Canvas) {
        val scale=minOf(width/250f,height/128f)
        canvas.save()
        canvas.translate(width/2f,height/2f)
        canvas.scale(scale,scale)
        canvas.rotate(-6f)
        canvas.translate(-125f,-65f)
        canvas.save()
        canvas.translate(66f+20f*remaining,35f)
        canvas.rotate(-5f)
        ink.style=Paint.Style.FILL
        ink.color=0xffcebfa7.toInt()
        canvas.drawRoundRect(print,1f,1f,ink)
        photo?.apply { setBounds(3,3,63,44);alpha=220;draw(canvas) }
        canvas.restore()
        ink.color=0xff32312e.toInt()
        canvas.drawRect(89f,31f,183f,99f,ink)
        photo?.apply { setBounds(98,39,174,90);alpha=23+(142*remaining).toInt();draw(canvas) }
        ink.style=Paint.Style.STROKE
        ink.color=0xff897965.toInt();ink.strokeWidth=1f
        canvas.drawRect(89f,31f,183f,99f,ink)
        ink.color=0xffb39a77.toInt();ink.strokeWidth=2f
        canvas.drawPath(corners,ink)
        canvas.restore()
    }
}
