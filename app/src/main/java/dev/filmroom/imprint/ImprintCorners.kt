package dev.filmroom.imprint

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.haptic

/** Keep persisted order (bottom right first), but lay out choices in reading order. */
internal class ImprintCorners(context: Context, labels: List<String>, start: Int) : LinearLayout(context) {
    private val d = resources.displayMetrics.density
    private val cycle = TextView(context)
    var selectedItemPosition = start.coerceIn(labels.indices)
        private set
    var onChange: () -> Unit = {}

    init {
        tag = "imprint-corner"
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(context).apply {
            tag = "imprint-corner-label"
            text = ImprintText.CORNER_LABEL.text(context)
            contentDescription = ImprintText.POSITION.text(context)
            textSize = 13f
            setTextColor(FilmroomPalette.muted)
        }, LayoutParams(0,-2,1.4f))
        fun choose(index: Int) {
            if (!isEnabled) return
            selectedItemPosition = index
            cycle.text = labels[index]
            labels.indices.forEach { (getChildAt(labels.size-it) as RadioButton).isChecked = it == index }
            haptic()
            onChange()
        }
        for (i in labels.indices.reversed()) {
            val button = object : RadioButton(context) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                override fun onDraw(canvas: Canvas) {
                    val x = width / 2f
                    val y = height / 2f
                    val a = minOf(13*d,x-2*d)
                    val b = a * .72f
                    paint.style = Paint.Style.STROKE
                    paint.color = if (isChecked) FilmroomPalette.accent else FilmroomPalette.muted
                    paint.strokeWidth = 1.4f*d
                    canvas.drawRoundRect(x-a,y-b,x+a,y+b,3*d,3*d,paint)
                    paint.style = Paint.Style.FILL
                    val left = if (i%2 == 1) x-a*.78f else x+a*.12f
                    val top = if (i>=2) y-b*.66f else y+b*.34f
                    canvas.drawRoundRect(left,top,left+a*.66f,top+b*.32f,d,d,paint)
                }
            }.apply {
                buttonDrawable = null
                tag = "imprint-corner:" + ImprintSettings.CORNERS[i]
                contentDescription = labels[i]
                isChecked = i == selectedItemPosition
                setOnClickListener { choose(i) }
            }
            addView(button,LayoutParams(0,(48*d).toInt(),1f))
        }
        addView(cycle.apply {
            text = labels[selectedItemPosition]
            textSize = 12f
            setTextColor(FilmroomPalette.accent)
            gravity = Gravity.CENTER
            minimumHeight = (48*d).toInt()
            setOnClickListener { choose((selectedItemPosition+labels.lastIndex)%labels.size) }
        },LayoutParams(0,-2,1.65f))
    }
}
