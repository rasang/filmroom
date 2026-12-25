package dev.filmroom.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.filmroom.R
import dev.filmroom.model.FilmGuide
import kotlin.math.roundToInt

/** Inline so the real cards, filters and expansion button remain usable. */
internal class FilmGuideBar(context: Context, val step: FilmGuide.Step, dismiss: () -> Unit) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()

    init {
        val expand = step == FilmGuide.Step.EXPAND
        tag = if (expand) "film-guide-expand" else "film-guide-details"
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(0x19e5a35d)
            cornerRadius = dp(12).toFloat()
        }
        addView(Gesture(context, expand), LayoutParams(dp(24), dp(24)).apply {
            marginStart = dp(10)
            marginEnd = dp(8)
        })
        addView(TextView(context).apply {
            textSize = 14f
            setTextColor(FilmroomPalette.ink)
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            setText(if (expand) R.string.film_guide_expand else R.string.film_guide_details)
            setPadding(0, dp(6), 0, dp(6))
        }, LayoutParams(0, -2, 1f))
        addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            tag = "film-guide-dismiss"
            isAllCaps = false
            setPadding(dp(10), 0, dp(10), 0)
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(48)
            minimumHeight = dp(48)
            textSize = 13f
            setTextColor(FilmroomPalette.accent)
            setText(if (expand) R.string.film_guide_skip else R.string.text_de32e20193ad)
            setOnClickListener { dismiss() }
        }, LayoutParams(-2, -2))
    }

    /** Two brief demonstrations, then leave a static gesture glyph. */
    private class Gesture(context: Context, private val swipe: Boolean) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FilmroomPalette.accent
            strokeWidth = 1.8f
            strokeCap = Paint.Cap.ROUND
        }
        private var phase = 0f
        private var motion: ValueAnimator? = null

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) {
                motion?.cancel()
                phase = 0f
            } else if (motion == null && ValueAnimator.areAnimatorsEnabled()) {
                motion = ValueAnimator.ofFloat(0f, 1f, 1f, 0f).apply {
                    startDelay = 200
                    duration = 1350
                    repeatCount = 1
                    addUpdateListener { phase = it.animatedValue as Float; invalidate() }
                    start()
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            val scale = width / 24f
            canvas.scale(scale, scale)
            paint.style = Paint.Style.STROKE
            if (swipe) {
                canvas.drawLine(7f, 8f, 12f, 3f, paint)
                canvas.drawLine(12f, 3f, 17f, 8f, paint)
                canvas.drawLine(12f, 4f, 12f, 13f - 6f * phase, paint)
            } else {
                canvas.drawCircle(12f, 12f, 7f + 3f * phase, paint)
            }
            paint.style = Paint.Style.FILL
            canvas.drawCircle(12f, if (swipe) 18f - 6f * phase else 12f, 3.5f, paint)
        }
    }
}
