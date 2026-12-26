package dev.filmroom.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.*
import dev.filmroom.R

/** Local demonstration only. Changing the example never writes the user's exposure. */
internal class MeteringHelp(context: Context, bitmap: Bitmap?, metering: String) : LinearLayout(context) {
    private val options = AutoExposureChoice.options.drop(1)
    private var mode = options.indexOfFirst { it.first == metering }.coerceAtLeast(0)
    private val density = resources.displayMetrics.density
    private fun dp(i: Int) = (density * i).toInt()

    init {
        orientation = VERTICAL
        val example = object : ImageView(context) {
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = density * 1.5f }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val x = width / 2f
                val y = height / 2f
                stroke.color = 0xbaffffff.toInt()
                stroke.style = Paint.Style.STROKE
                when (mode) {
                    2, 3, 5 -> {
                        val radii = when (mode) {
                            2 -> listOf(.84f)
                            3 -> listOf(.44f)
                            else -> listOf(.84f, .53f, .23f)
                        }
                        radii.forEach { canvas.drawCircle(x, y, y * it, stroke) }
                    }
                    4 -> for (i in 1..4) {
                        canvas.drawLine(x * .4f * i, 0f, x * .4f * i, y * 2f, stroke)
                        canvas.drawLine(0f, y * .4f * i, x * 2f, y * .4f * i, stroke)
                    }
                    6 -> {
                        stroke.shader = LinearGradient(0f,0f,x,y,0x88ffffff.toInt(),0,Shader.TileMode.CLAMP)
                        stroke.style = Paint.Style.FILL
                        canvas.drawRect(0f,0f,x*2,y*2,stroke)
                        stroke.shader = null
                    }
                }
            }
        }.apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(bitmap) }
        addView(example, -1, dp(148))
        val tips = listOf(R.string.ed_meter,R.string.ed_median,R.string.ed_center,R.string.ed_partial,
            R.string.ed_matrix,R.string.ed_zones,R.string.ed_high)
        val tip = TextView(context).apply { textSize = 15f; setTextColor(FilmroomPalette.ink) }
        val title = TextView(context).apply {
            setPadding(0,dp(10),0,dp(6)); textSize = 13f; setTextColor(FilmroomPalette.accent)
        }
        val buttons = mutableListOf<TextView>()
        fun select(i: Int) {
            mode = i
            example.invalidate()
            title.text = context.getString(R.string.ed_demo, options[i].second)
            tip.setText(tips[i])
            buttons.forEachIndexed { index, button ->
                button.isSelected = index == i
                button.setTextColor(if (button.isSelected) FilmroomPalette.accent else FilmroomPalette.ink)
                button.background = GradientDrawable().apply {
                    setColor(if (button.isSelected) 0xff483626.toInt() else 0xff343434.toInt())
                    cornerRadius = dp(18).toFloat()
                }
            }
        }
        options.indices.chunked(4).forEach { indices ->
            val line = LinearLayout(context)
            indices.forEach { i ->
                val button = TextView(context).apply {
                    text = options[i].second
                    textSize = 12f
                    minimumHeight = dp(38)
                    gravity = Gravity.CENTER
                    setOnClickListener { select(i) }
                }
                buttons += button
                line.addView(button, LayoutParams(0, -2, 1f).apply { setMargins(dp(2),dp(6),dp(2),0) })
            }
            addView(line,-1,-2)
        }
        addView(title)
        addView(tip)
        addView(TextView(context).apply {
            setPadding(0,dp(12),0,dp(4)); textSize = 13f; setTextColor(FilmroomPalette.muted)
            setText(R.string.ed_exposure)
        })
        select(mode)
    }
}
