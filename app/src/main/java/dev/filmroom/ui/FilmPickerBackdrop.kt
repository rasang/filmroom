package dev.filmroom.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ComposeShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.BlendMode
import android.graphics.LinearGradient
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Modern Android blurs the live editor; older devices use one bounded, progressively blended capture. */
internal class FilmPickerBackdrop(
    private val editor: View,
    private val fallback: FilmPickerFallback,
    private val uniform: Boolean = false,
) {
    private var captured = false
    private var live: Live? = null
    private var liveUnavailable = false

    fun setProgress(progress: Float, radius: Float, sheetTop: Float) {
        val edge = sheetTop.coerceIn(0f, editor.height.toFloat())
        if (progress <= 0f || edge <= 0f) {
            if (Build.VERSION.SDK_INT >= 31) live?.clear()
            fallback.show(0f, 0f, uniform)
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && !liveUnavailable && editor.isHardwareAccelerated) {
            try {
                val filter = live ?: Live(editor, uniform).also { live = it }
                filter.show(progress.coerceIn(0f,1f) * radius, edge)
                return
            } catch (_: RuntimeException) {
                live?.clear()
                liveUnavailable = true
            }
        }
        if (!captured && editor.width > 0 && editor.height > 0) {
            captured = true
            capture(editor, radius)?.let {
                fallback.setImage(it)
            }
        }
        fallback.show(progress.coerceIn(0f, 1f), edge, uniform)
    }

    /** Preserve the defocused grid while its buttons move back to the editor.
     * The legacy path already holds this small capture. */
    fun freeze(radius: Float) {
        if (!captured) {
            captured = true
            capture(editor, radius)?.let { fallback.setImage(it) }
        }
        if (Build.VERSION.SDK_INT >= 31) live?.clear()
        liveUnavailable = true
        fallback.show(1f, editor.height.toFloat(), uniform)
    }

    fun clear() {
        if (Build.VERSION.SDK_INT >= 31) live?.clear()
        fallback.setImage(null)
    }

    @RequiresApi(31)
    private class Live(private val editor:View, private val uniform: Boolean) {
        private var applied=false
        private var lastRadius=-1f
        private var lastEdge=-1f
        private val sharp=RenderEffect.createOffsetEffect(0f,0f)

        fun show(radius:Float,edge:Float){
            if(applied && lastRadius==radius && lastEdge==edge)return
            val r=radius.coerceAtLeast(.02f)
            if (uniform) {
                editor.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
                applied = true
                lastRadius = radius
                lastEdge = edge
                return
            }
            val medium=RenderEffect.createBlurEffect(r*.44f,r*.44f,Shader.TileMode.CLAMP)
            val strong=RenderEffect.createBlurEffect(r,r,Shader.TileMode.CLAMP)
            val midMasked=RenderEffect.createBlendModeEffect(medium,
                RenderEffect.createShaderEffect(mask(edge,true)),BlendMode.DST_IN)
            val strongMasked=RenderEffect.createBlendModeEffect(strong,
                RenderEffect.createShaderEffect(mask(edge,false)),BlendMode.DST_IN)
            val clearer=RenderEffect.createBlendModeEffect(sharp,midMasked,BlendMode.SRC_OVER)
            editor.setRenderEffect(RenderEffect.createBlendModeEffect(clearer,strongMasked,BlendMode.SRC_OVER))
            applied=true;lastRadius=radius;lastEdge=edge
        }

        fun clear(){
            if(applied)editor.setRenderEffect(null)
            applied=false
        }
    }

    private fun capture(view: View, radius: Float): Bitmap? = try {
        val factor = min(1f, 326f / max(view.width, view.height))
        val w = (view.width * factor).roundToInt().coerceAtLeast(1)
        val h = (view.height * factor).roundToInt().coerceAtLeast(1)
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.scale(w.toFloat() / view.width, h.toFloat() / view.height)
        c.drawColor(FilmroomPalette.background)
        view.draw(c)
        val pixels = IntArray(w * h)
        val tmp = IntArray(w * h)
        image.getPixels(pixels, 0, w, 0, 0, w, h)
        val kernel = run {
            val sigma = (radius * factor / 2f).coerceIn(.42f, 5f)
            val rad = ceil(sigma * 2).toInt()
            FloatArray(rad * 2 + 1) { k -> exp(-((k - rad) * (k - rad)) / (2 * sigma * sigma)) }
                .also { v -> val total = v.sum(); for (i in v.indices) v[i] /= total }
        }
        fun pass(input: IntArray, output: IntArray, horizontal: Boolean) {
            for (y in 0 until h) {
                val rad = kernel.size / 2
                for (x in 0 until w) {
                    var r = 0f; var g = 0f; var b = 0f
                    for (k in -rad..rad) {
                        val xx = if (horizontal) (x + k).coerceIn(0, w - 1) else x
                        val yy = if (horizontal) y else (y + k).coerceIn(0, h - 1)
                        val p = input[yy * w + xx]
                        val a = kernel[k + rad]
                        r += ((p ushr 16) and 255) * a
                        g += ((p ushr 8) and 255) * a
                        b += (p and 255) * a
                    }
                    output[y * w + x] = Color.rgb(r.roundToInt(), g.roundToInt(), b.roundToInt())
                }
            }
        }
        pass(pixels, tmp, true)
        pass(tmp, pixels, false)
        image.setPixels(pixels, 0, w, 0, 0, w, h)
        image
    } catch (_: RuntimeException) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}


/** Legacy devices blend one softened snapshot spatially, leaving the live editor below it. */
internal class FilmPickerFallback(context: Context) : View(context) {
    private var image:Bitmap?=null
    private var imageShader:BitmapShader?=null
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var edge=0f
    private var progress=0f
    private var shaderEdge=-1f
    private var uniform=false

    init{visibility=GONE;importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO}

    fun setImage(bitmap:Bitmap?){
        image=bitmap
        imageShader=bitmap?.let{BitmapShader(it,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP)}
        updateScale()
        shaderEdge=-1f
        show(progress,edge,uniform)
    }

    fun show(amount:Float,sheetTop:Float,uniform:Boolean){
        if (this.uniform != uniform) shaderEdge = -1f
        this.uniform = uniform
        progress=amount;edge=sheetTop
        val capture=imageShader
        if(amount<=0f||sheetTop<=0f||capture==null){
            visibility=GONE;paint.shader=null;shaderEdge=-1f
            return
        }
        if(shaderEdge!=sheetTop){
            paint.shader=if (uniform) capture else ComposeShader(capture,mask(sheetTop,false),PorterDuff.Mode.DST_IN)
            shaderEdge=sheetTop
        }
        paint.alpha=(255*amount).roundToInt()
        visibility=VISIBLE
        invalidate()
    }

    private fun updateScale(){
        val bitmap=image ?:return
        imageShader?.setLocalMatrix(Matrix().apply{
            setScale(width.toFloat()/bitmap.width,height.toFloat()/bitmap.height)
        })
    }

    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        updateScale()
        shaderEdge=-1f
        show(progress,edge,uniform)
    }

    override fun onDraw(canvas:Canvas){
        if(paint.shader!=null)canvas.drawRect(0f,0f,width.toFloat(),height.toFloat(),paint)
    }
}

// Both scales compete over one sharp source, and both reach zero at the screen top.
private fun mask(edge:Float,medium:Boolean)=LinearGradient(0f,0f,0f,edge,
    FilmPickerMotion.blurStopColors(medium),FilmPickerMotion.blurStops,Shader.TileMode.CLAMP)
