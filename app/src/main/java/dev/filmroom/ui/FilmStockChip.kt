package dev.filmroom.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.filmroom.R
import kotlin.math.roundToInt

internal data class FilmPickerStock(val id: String, val name: String, val kind: String) {
    val brand = FilmCatalogFilter.brand(id)
    val modelName: String = brand?.let {
        val prefix = FilmCatalogFilter.label(it, "en") + " "
        if (name.startsWith(prefix, ignoreCase = true)) name.substring(prefix.length) else name
    } ?: name
}

/** The current film keeps a compact preview-bar entry, even at large font sizes. */
internal class FilmStockChip(context: Context) : LinearLayout(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private val mark = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        setSingleLine(true)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val label = TextView(context).apply {
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(FilmroomPalette.ink)
        includeFontPadding = false
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    var stockId: String? = null
        private set

    init {
        tag = "film-picker-entry"
        gravity = Gravity.CENTER_VERTICAL
        orientation = HORIZONTAL
        isFocusable = true
        val surface = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(FilmroomPalette.surface)
            setStroke(dp(1), FilmroomPalette.divider)
        }
        background = RippleDrawable(ColorStateList.valueOf(0x22ffffff), surface, null)
        setPaddingRelative(dp(6), 0, dp(8), 0)
        addView(mark, LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(5) })
        addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    fun bind(stock: FilmPickerStock) {
        if (stock.id == stockId) return
        stockId = stock.id
        label.text = stock.modelName
        contentDescription = context.getString(R.string.film_picker_current, stock.name)
        tooltipText = context.getString(R.string.film_picker_title)
        val (glyph, backgroundColor, foregroundColor) = when (stock.brand) {
            "kodak" -> Triple("K", Color.rgb(237, 178, 70), FilmroomPalette.onAccent)
            "fujifilm" -> Triple("F", Color.rgb(35, 105, 77), Color.WHITE)
            "ilford" -> Triple("I", FilmroomPalette.ink, FilmroomPalette.onAccent)
            "cinestill" -> Triple("CS", FilmroomPalette.divider, FilmroomPalette.ink)
            else -> Triple("–", FilmroomPalette.divider, FilmroomPalette.ink)
        }
        mark.text = glyph
        mark.setTextColor(foregroundColor)
        mark.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(backgroundColor)
        }
    }
}
