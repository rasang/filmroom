package dev.filmroom.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.filmroom.R
import kotlin.math.roundToInt

internal data class FilmRoll(val id: String, val name: String, val kind: String) {
    val brand = FilmCatalogFilter.brand(id)
    val modelName = brand?.let { name.removePrefix(FilmCatalogFilter.label(it, "en") + " ") } ?: name
}

internal class FilmRollEntry(context: Context) : LinearLayout(context) {
    private val mark = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 10f
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        setSingleLine()
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val model = TextView(context).apply {
        tag = "film-picker-model"
        textSize = 13f
        setTextColor(FilmroomPalette.ink)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private var boundRoll: FilmRoll? = null

    init {
        tag = "film-picker-entry"
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        isFocusable = true
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(FilmroomPalette.surface)
            setStroke(dp(1), FilmroomPalette.divider)
        }
        setPaddingRelative(dp(6), 0, dp(10), 0)
        addView(mark, LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(6) })
        addView(model, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        tooltipText = context.getString(R.string.film_picker_title)
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    fun bind(roll: FilmRoll) {
        if (roll == boundRoll) return
        boundRoll = roll
        model.text = roll.modelName
        contentDescription = context.getString(R.string.film_picker_current, roll.name)
        val (letter, color) = when (roll.brand) {
            "kodak" -> "K" to Color.rgb(237, 178, 70)
            "fujifilm" -> "F" to Color.rgb(35, 105, 77)
            "ilford" -> "I" to FilmroomPalette.ink
            "cinestill" -> "CS" to Color.rgb(151, 39, 36)
            else -> "–" to FilmroomPalette.divider
        }
        mark.text = letter
        mark.setTextColor(if (roll.brand == "kodak" || roll.brand == "ilford") FilmroomPalette.onAccent else FilmroomPalette.ink)
        mark.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(color)
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
