package dev.filmroom.ui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/** The parent supplies a scrollable viewport for short screens and larger text. */
internal class DuskEmptyState(activity: ComponentActivity, scene: Scene) : LinearLayout(activity) {
    enum class Scene(val title: Int, val hint: Int) {
        RECIPES(R.string.empty_recipes_title, R.string.empty_recipes_hint),
        EXPORTS(R.string.empty_exports_title, R.string.empty_exports_hint),
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        val export = scene == Scene.EXPORTS
        val config = resources.configuration
        fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
        val heightDp = if (export) minOf(200, config.screenWidthDp * 52 / 100, config.screenHeightDp / 3)
                       else minOf(166, config.screenWidthDp * 44 / 100, config.screenHeightDp / 5)
        val inset = if (export) minOf(76, config.screenHeightDp / 10) else 0
        setPadding(dp(16), dp(6), dp(16), dp(6 + inset))
        addView(DuskIllustration(activity, scene), LayoutParams(-1, dp(heightDp)))
        addView(TextView(activity).apply {
            text = L10n.text(scene.title)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = if (export) 19f else 18f
            includeFontPadding = false
            setTextColor(FilmroomPalette.ink)
            setPadding(0, dp(if (export) 18 else 15), 0, dp(7))
        }, LayoutParams(-1, -2))
        addView(TextView(activity).apply {
            text = L10n.text(scene.hint)
            gravity = Gravity.CENTER
            textSize = 14f
            includeFontPadding = false
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(FilmroomPalette.muted)
        }, LayoutParams(-1, -2))
    }
}

private class DuskIllustration(
    private val activity: ComponentActivity,
    scene: DuskEmptyState.Scene,
) : View(activity) {
    private val hanging = scene == DuskEmptyState.Scene.EXPORTS
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val bounds = RectF()
    private val monochrome = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
    private val inks = intArrayOf(0xffd08a43.toInt(), 0xffb9583e.toInt(), 0xff496965.toInt())
    private val stops = floatArrayOf(44f, 70f, 52f)
    private val offsets = floatArrayOf(22f, -26f, 17f)
    private var layers: Map<Int, Bitmap>? = null
    private var loading: Job? = null
    private var motion: ValueAnimator? = null
    private var ms = 1500f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (layers != null) return
        loading = activity.lifecycleScope.launch {
            val ids = if (hanging) listOf(R.drawable.dusk_line, R.drawable.dusk_peg)
                      else listOf(R.drawable.dusk_card)
            layers = withContext(Dispatchers.Default) {
                (ids + R.drawable.dusk_print + R.drawable.dusk_coast).associateWith { id ->
                    BitmapFactory.decodeResource(resources, id) ?: return@withContext null
                }
            } ?: return@launch
            if (isShown && windowVisibility == VISIBLE && ValueAnimator.areAnimatorsEnabled()) {
                ms = 0f
                motion = ValueAnimator.ofFloat(0f, 1500f).apply {
                    duration = 1500L
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        ms = it.animatedFraction * 1500f
                        invalidate()
                    }
                    start()
                }
            }
            invalidate()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible && motion?.isStarted == true) motion?.end()
    }

    override fun onDetachedFromWindow() {
        loading?.cancel()
        motion?.cancel()
        ms = 1500f
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (layers == null) return
        // All coordinates, pivots and transparent shadow margins use the 240 x 180 artboard.
        val scale = minOf(width / 240f, height / 180f)
        canvas.save()
        canvas.translate((width - 240f * scale) / 2, (height - 180f * scale) / 2)
        canvas.scale(scale, scale)
        if (hanging) canvas.drawHangingPrint() else canvas.drawRecipe()
        canvas.restore()
    }

    private fun ease(t: Float): Float {
        val x = 1f - t.coerceIn(0f, 1f)
        return 1f - x * x * x
    }

    private fun smooth(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    private fun Canvas.image(id: Int, left: Float, top: Float, right: Float, bottom: Float, opacity: Float) {
        if (opacity <= 0f) return
        val bitmap = layers?.get(id) ?: return
        bounds.set(left, top, right, bottom)
        paint.alpha = (opacity * 255).roundToInt().coerceIn(0, 255)
        drawBitmap(bitmap, null, bounds, paint)
    }

    private fun Canvas.drawPrint(w: Float, h: Float, opacity: Float) {
        val padX = 28 * w / 128
        val padY = 28 * h / 117
        image(R.drawable.dusk_print, -padX, -padY, w + padX, h + padY, opacity)
        // Develop the image in two passes. Detail appears before colour.
        val progress = if (hanging) (ms - 231f) / 1210f else (ms - 30f) / 850f
        val colour = smooth((progress - .29f) / .71f)
        if (progress > 0 && colour < 1f) {
            paint.colorFilter = monochrome
            image(R.drawable.dusk_coast, 7.2f, 7.1f, w - 7.2f, h - 17.9f, opacity * smooth(progress / .68f))
            paint.colorFilter = null
        }
        image(R.drawable.dusk_coast, 7.2f, 7.1f, w - 7.2f, h - 17.9f, opacity * colour)
    }

    private fun Canvas.drawHangingPrint() {
        image(R.drawable.dusk_line, -8f, -8f, 248f, 72f, ease(ms / 300f))
        val phase = ((ms - 40f) / 1450f).coerceIn(0f, 1f)
        val swing = 8.7 * cos(phase * 3.7 * PI) * exp(-3.9 * phase) * (1 - phase)
        val opacity = ease((ms - 35f) / 357f)
        translate(116f, 38.5f)
        rotate(-4.3f + swing.toFloat())
        save()
        translate(-64f, 0f)
        drawPrint(128f, 117f, opacity)
        restore()
        rotate(8.7f)
        image(R.drawable.dusk_peg, -20f, -32f, 20f, 19f, opacity)
    }

    private fun Canvas.drawRecipe() {
        val sheet = ease(ms / 630f)
        save()
        translate(91.5f + 12 * (1 - sheet), 85f + 6 * (1 - sheet))
        rotate(-10.5f * sheet)
        translate(-57.5f, -53f)
        drawPrint(115f, 106f, ease(ms / 265f))
        restore()

        val card = ease((ms - 149f) / 665f)
        val opacity = ease((ms - 149f) / 312f)
        if (opacity <= 0f) return
        translate(157f - 17 * (1 - card), 112f + 9 * (1 - card))
        rotate(8.5f * card)
        translate(-47.5f, -34f)
        image(R.drawable.dusk_card, -20f, -20f, 115f, 88f, opacity)
        for (i in inks.indices) {
            val travel = smooth((ms - 377 - i * 112) / 700f)
            val x = stops[i] + offsets[i] * (1 - travel).pow(1.65f)
            val y = 15.5f + 18.6f * i
            paint.color = inks[i]
            paint.alpha = (opacity * 255).roundToInt()
            paint.strokeWidth = 2.16f
            drawLine(27f, y, x, y, paint)
            paint.style = Paint.Style.FILL
            paint.color = 0xffeddfc7.toInt()
            paint.alpha = (opacity * 255).roundToInt()
            drawCircle(x, y, 5.7f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.03f
            paint.color = inks[i]
            paint.alpha = (opacity * 255).roundToInt()
            drawCircle(x, y, 4.24f, paint)
        }
        paint.style = Paint.Style.FILL
    }
}
