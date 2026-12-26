package dev.filmroom.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.filmroom.R

/** CheckedTextView keeps ListView radio semantics and draws only the selected mark. */
internal class SheetChoices(context: Context, choices: List<String>) :
    ArrayAdapter<String>(context, android.R.layout.simple_list_item_single_choice, choices) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val density = context.resources.displayMetrics.density
        fun dp(i: Int) = (i*density+.5f).toInt()
        return (convertView as? CheckedTextView ?: CheckedTextView(context).apply {
            layoutParams = AbsListView.LayoutParams(-1,-2)
            gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(2),dp(10),dp(6),dp(10));textSize=16f
            checkMarkDrawable=StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked),context.getDrawable(R.drawable.ic_check)!!.mutate().apply { setTint(FilmroomPalette.accent) })
                addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
            }
            // Installing a check mark resets TextView's line minimum to the mark height.
            minimumHeight=dp(52)
            setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(FilmroomPalette.accent,FilmroomPalette.ink)))
        }).apply { text=getItem(position) }
    }
}
