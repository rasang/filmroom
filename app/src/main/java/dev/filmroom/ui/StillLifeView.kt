package dev.filmroom.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import androidx.core.graphics.PathParser
import dev.filmroom.R
import java.util.WeakHashMap
import kotlin.math.roundToInt

/** Four distinct states from the review. Normal empty lists keep their own DuskEmptyState. */
internal class StillLifeView(context: Context, private val scene: Scene) : View(context) {
    enum class Scene { FILTER, RECIPES, EXPORTS, CLEAN }
    private companion object {
        // Rebinding the same picker or retrying a failed list should not replay the illustration.
        val played = WeakHashMap<Context, MutableSet<Scene>>()
    }

    private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sky = LinearGradient(0f,0f,0f,70f,
        intArrayOf(0xff535461.toInt(),0xffdd8f61.toInt(),0xfff5c481.toInt()),
        floatArrayOf(0f,.6f,1f),Shader.TileMode.CLAMP)
    private val edge = LinearGradient(0f,0f,250f,0f,
        intArrayOf(Color.TRANSPARENT,Color.BLACK,Color.BLACK,Color.TRANSPARENT),
        floatArrayOf(0f,.34f,.66f,1f),Shader.TileMode.CLAMP)
    private val mask = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    private val coast = if (scene == Scene.EXPORTS) context.getDrawable(R.drawable.dusk_coast)?.mutate() else null
    private fun shape(data: String) = PathParser.createPathFromPathData(data)
    private val ridge = shape("M0 35Q27 28 50 40T120 33V70H0Z")
    private val hills = shape("M0 44L22 34 51 43 75 39 120 46V70H0Z")
    private val shore = shape("M0 42L23 44 64 64 120 67V70H0Z")
    private val water = shape("M0 49H120M72 52h19m-16 5h20m-19 5h13")
    private val corners = shape("M96 43v-9h10m41 0h10v9m-61 35v9h10m41 0h10v-9")
    private val torn = shape("M117 29l9 12-11 9 12 9-10 18h25V29Z")
    private val loose = shape("M135 32h46v45h-47l8-17-11-10 11-8Z")
    private val thread = shape("M64 89q20 16 70 6t70-1")
    private val rulerMarks = shape("M73 92h104m-104-3v6m104-6v6")
    private var fraction = 1f
    private var animation: ValueAnimator? = null

    init {
        tag="still-life:${scene.name}"
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
        val d=resources.displayMetrics.density
        val width=if (resources.configuration.screenHeightDp<490) 120 else 196
        layoutParams=LinearLayout.LayoutParams((width*d).roundToInt(),(width*.48f*d).roundToInt())
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible || !isAttachedToWindow || !played.getOrPut(context) { mutableSetOf() }.add(scene)) return
        if (!ValueAnimator.areAnimatorsEnabled()) return
        fraction=0f
        animation=ValueAnimator.ofFloat(0f,1f).apply {
            duration=when (scene) {
                Scene.FILTER -> 1350L
                Scene.RECIPES -> 1200L
                Scene.EXPORTS -> 1600L
                Scene.CLEAN -> 1400L
            }
            interpolator=DecelerateInterpolator(1.6f)
            addUpdateListener { fraction=it.animatedValue as Float;invalidate() }
            start()
        }
    }
    override fun onDetachedFromWindow() {
        animation?.cancel()
        animation=null
        fraction=1f
        super.onDetachedFromWindow()
    }
    private fun pen(color:Int,width:Float=0f):Paint = brush.apply {
        this.color=color
        style=if(width>0) Paint.Style.STROKE else Paint.Style.FILL
        strokeWidth=width
        strokeCap=Paint.Cap.ROUND
    }
    private fun Canvas.landscape(i:Int,x:Int,y:Int,w:Int,h:Int) {
        val saved=save()
        translate(x.toFloat(),y.toFloat())
        scale(w/120f,h/70f)
        pen(Color.WHITE).shader=sky
        drawRect(0f,0f,120f,70f,brush)
        brush.shader=null
        drawCircle(if (i%2==0)84f else 38f,if(i%2==0)27f else 33f,8f,pen(0xffffdf9b.toInt()))
        drawPath(ridge,pen(0xff8e7267.toInt()))
        drawPath(hills,pen(0xff5a5852.toInt()))
        drawRect(0f,48f,120f,70f,pen(0xff595e60.toInt()))
        drawPath(water,pen(0xffefbb7d.toInt(),1.1f))
        drawPath(shore,pen(0xff2c3437.toInt()))
        restoreToCount(saved)
    }
    private fun Canvas.reel(x:Float,y:Float,width:Int) {
        drawRect(x,y,x+width,y+45,pen(0xff44372d.toInt()))
        repeat(width/7) {
            val start=x+it*7+2
            drawRect(start,y+2,start+4,y+5,pen(0xff1e1e1e.toInt()))
            drawRect(start,y+40,start+4,y+43,brush)
        }
    }
    private fun Canvas.print(x:Float,y:Float,angle:Float,second:Boolean) {
        val saved=save()
        translate(x,y)
        rotate(angle)
        drawRoundRect(0f,0f,75f,58f,1f,1f,pen(0xffcebfa7.toInt()))
        if(second && coast!=null) {
            coast.setBounds(3,3,72,51)
            coast.draw(this)
        } else landscape(1,3,3,69,48)
        drawRect(3f,3f,72f,51f,pen(Color.argb(((1-fraction)*215).roundToInt(),80,75,69)))
        restoreToCount(saved)
    }
    override fun onDraw(canvas:Canvas) = with(canvas) {
        val saved=save()
        val width=this@StillLifeView.width
        val height=this@StillLifeView.height
        val factor=minOf(width/250f,height/120f)
        translate((width-factor*250)/2,(height-factor*120)/2)
        scale(factor,factor)
        val drift=1f-fraction
        val fading=scene==Scene.FILTER || scene==Scene.CLEAN
        if(fading) saveLayer(0f,0f,250f,120f,null)
        val original=save()
        when(scene) {
            Scene.FILTER -> {
                rotate(-5f,125f,60f)
                translate(-54*drift,0f)
                reel(-65f,39f,385)
                repeat(7){ if(it!=3) landscape(it,-62+54*it,46,50,31) }
            }
            Scene.RECIPES -> {
                rotate(-8f,126f,60f)
                reel(53f,32f,86)
                landscape(0,57,39,53,31)
                drawPath(torn,pen(FilmroomPalette.surface))
                translate(-13*drift,-6*drift)
                drawPath(loose,pen(0xff46362b.toInt()))
                landscape(1,145,39,33,31)
            }
            Scene.EXPORTS -> {
                print(76f,35f,-10f,false)
                print(117f-13*drift,34f-6*drift,10f,true)
            }
            Scene.CLEAN -> {
                rotate(5f,125f,60f)
                reel(10f,31f,228)
                repeat(4){landscape(it+1,26+51*it,38,47,31)}
                drawRect(128f,38f,175f,69f,pen(Color.argb((fraction*255).roundToInt(),68,55,45)))
            }
        }
        restoreToCount(original)
        if(fading) {
            pen(Color.WHITE).shader=edge
            brush.xfermode=mask
            drawRect(0f,0f,250f,120f,brush)
            brush.xfermode=null
            brush.shader=null
            restore()
        }
        when(scene) {
            Scene.FILTER -> drawPath(corners,pen(0xffdfb576.toInt(),1.3f))
            Scene.RECIPES -> drawPath(thread,pen(0xffab8f6c.toInt(),.75f))
            Scene.EXPORTS -> drawLine(65f,95f,195f,95f,pen(0xff54483c.toInt(),.7f))
            Scene.CLEAN -> {
                drawPath(rulerMarks,pen(0xffab8f6c.toInt(),.85f))
                drawLine(147f-54*drift,86f,147f-54*drift,98f,pen(0xfffcbb74.toInt(),2f))
            }
        }
        restoreToCount(saved)
    }
}
