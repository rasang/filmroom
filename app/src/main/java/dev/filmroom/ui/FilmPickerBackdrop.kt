package dev.filmroom.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.BlendMode
import android.graphics.LinearGradient
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.widget.ImageView
import androidx.annotation.RequiresApi
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Modern Android blurs the live editor; older devices use one bounded, progressively blended capture. */
internal class FilmPickerBackdrop(private val editor: View, private val fallback: ImageView) {
    private var captured = false
    private var live: Live? = null
    private var liveUnavailable = false

    fun setProgress(progress: Float, radius: Float) {
        if (progress <= 0f) {
            if (Build.VERSION.SDK_INT >= 31) live?.clear()
            fallback.alpha = 0f
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && !liveUnavailable && editor.isHardwareAccelerated) {
            try {
                val filter = live ?: Live(editor).also { live = it }
                filter.show(progress.coerceIn(0f,1f) * radius)
                return
            } catch (_: RuntimeException) {
                live?.clear()
                liveUnavailable = true
            }
        }
        if (!captured && editor.width > 0 && editor.height > 0) {
            captured = true
            capture(editor, radius)?.let {
                fallback.setImageBitmap(it)
                fallback.visibility = View.VISIBLE
            }
        }
        fallback.alpha = progress
    }

    fun clear() {
        if (Build.VERSION.SDK_INT >= 31) live?.clear()
        fallback.setImageDrawable(null)
        fallback.visibility = View.GONE
    }

    @RequiresApi(31)
    private class Live(private val editor:View) {
        private var applied=false
        private var lastRadius=-1f
        private var maskHeight=0
        private var mask:RenderEffect?=null

        fun show(radius:Float){
            val h=editor.height
            if(h<=0 || radius<=0f){clear();return}
            if(applied && lastRadius==radius && maskHeight==h)return
            if(mask==null || maskHeight!=h){
                mask=RenderEffect.createShaderEffect(LinearGradient(0f,0f,0f,h.toFloat(),
                    intArrayOf(0x00ffffff,0x21ffffff,0x9cffffff.toInt(),0xffffffff.toInt()),
                    floatArrayOf(0f,.25f,.68f,1f),Shader.TileMode.CLAMP))
                maskHeight=h
            }
            val r=radius.coerceAtLeast(.02f)
            val weak=RenderEffect.createBlurEffect(r*.30f,r*.30f,Shader.TileMode.CLAMP)
            val strong=RenderEffect.createBlurEffect(r,r,Shader.TileMode.CLAMP)
            val lower=RenderEffect.createBlendModeEffect(strong,checkNotNull(mask),BlendMode.DST_IN)
            // Both branches share the same editor surface, after the selector has been lifted.
            // A continuous Y mask combines two native Gaussian scales, not separated image taps.
            editor.setRenderEffect(RenderEffect.createBlendModeEffect(weak,lower,BlendMode.SRC_OVER))
            applied=true;lastRadius=radius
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
        val kernels = Array(h) { y ->
            val f = FilmPickerMotion.blurAt(1f, y.toFloat() / (h - 1).coerceAtLeast(1))
            val sigma = (radius * factor * f / 2f).coerceIn(.42f, 5f)
            val rad = ceil(sigma * 2).toInt()
            FloatArray(rad * 2 + 1) { k -> exp(-((k - rad) * (k - rad)) / (2 * sigma * sigma)) }
                .also { v -> val total = v.sum(); for (i in v.indices) v[i] /= total }
        }
        fun pass(input: IntArray, output: IntArray, horizontal: Boolean) {
            for (y in 0 until h) {
                val kernel = kernels[y]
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
