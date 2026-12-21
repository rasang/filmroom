package dev.filmroom.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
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

    fun setProgress(progress: Float, sheetY: Float, radius: Float) {
        if (progress <= 0f) {
            if (Build.VERSION.SDK_INT >= 33) live?.clear()
            fallback.alpha = 0f
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !liveUnavailable && editor.isHardwareAccelerated) {
            try {
                val filter = live ?: Live(editor).also { live = it }
                filter.show(progress * radius, sheetY.coerceAtLeast(editor.height * .22f))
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
        if (Build.VERSION.SDK_INT >= 33) live?.clear()
        fallback.setImageDrawable(null)
        fallback.visibility = View.GONE
    }

    @RequiresApi(33)
    private class Live(private val editor: View) {
        private val horizontal = RuntimeShader(KERNEL).apply { setFloatUniform("axis", 1f, 0f) }
        private val vertical = RuntimeShader(KERNEL).apply { setFloatUniform("axis", 0f, 1f) }
        private val passes = arrayOf(horizontal, vertical)
        private var applied = false
        private var lastRadius=-1f
        private var lastEnd=-1f
        private var lastWidth=0
        private var lastHeight=0
        fun show(radius: Float, endY: Float) {
            if(applied && lastRadius==radius && lastEnd==endY && lastWidth==editor.width && lastHeight==editor.height)return
            lastRadius=radius;lastEnd=endY;lastWidth=editor.width;lastHeight=editor.height
            for (shader in passes) {
                shader.setFloatUniform("radius", radius)
                shader.setFloatUniform("endY", endY.coerceAtLeast(1f))
                shader.setFloatUniform("bounds", editor.width.toFloat(), editor.height.toFloat())
            }
            val first = RenderEffect.createRuntimeShaderEffect(horizontal, "src")
            val last = RenderEffect.createRuntimeShaderEffect(vertical, "src")
            editor.setRenderEffect(RenderEffect.createChainEffect(last, first))
            applied = true
        }
        fun clear() {
            if (applied) editor.setRenderEffect(null)
            applied = false
        }
        companion object {
            // Separable Gaussian with bilinear taps; the radius varies with vertical position.
            private const val KERNEL = """
                uniform shader src;
                uniform float2 axis;
                uniform float2 bounds;
                uniform float radius;
                uniform float endY;
                half4 sampleAt(float2 p) {
                    return src.eval(clamp(p, float2(.5), max(float2(.5), bounds - float2(.5))));
                }
                half4 main(float2 p) {
                    float t = clamp(p.y / endY, 0.0, 1.0);
                    float2 s = axis * (radius * mix(.16, 1.0, t) / 3.0);
                    return sampleAt(p) * .227027 +
                        (sampleAt(p - 1.384615*s) + sampleAt(p + 1.384615*s)) * .316216 +
                        (sampleAt(p - 3.230769*s) + sampleAt(p + 3.230769*s)) * .070270;
                }
            """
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
