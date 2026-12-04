package dev.filmroom.ui

import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

internal fun AlertDialog.Builder.showReadable(): AlertDialog = create().also { it.showReadable() }

internal fun AlertDialog.showReadable() {
    show()
    val resources = context.resources
    val titleId = resources.getIdentifier("alertTitle", "id", "android")
    if (titleId != 0) findViewById<TextView>(titleId)?.apply {
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setSingleLine(false)
    }
    val buttons = listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)
        .mapNotNull { getButton(it) }.filter { it.visibility == View.VISIBLE }
    val available = resources.displayMetrics.widthPixels - (80 * resources.displayMetrics.density).toInt()
    val needsStack = buttons.sumOf {
        (it.paint.measureText(it.text.toString()) + it.compoundPaddingLeft + it.compoundPaddingRight).toInt()
    } > available
    if (needsStack) {
        val bar = buttons.firstOrNull()?.parent as? LinearLayout
        if (bar != null && buttons.all { it.parent === bar }) {
            bar.orientation = LinearLayout.VERTICAL
            buttons.forEach { it.layoutParams = LinearLayout.LayoutParams(-1, -2) }
        }
    }
    buttons.forEach {
        it.setSingleLine(false)
        it.maxLines = Int.MAX_VALUE
        it.ellipsize = null
        it.setHorizontallyScrolling(false)
        it.layoutParams = it.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
    }
}
