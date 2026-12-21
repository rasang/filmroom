package dev.filmroom.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.widget.Switch
import kotlin.math.roundToInt

/** Keep the framework's thumb, track geometry, drag handling and ripple. */
internal fun Context.filmroomSwitch(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
): Switch = Switch(this).apply {
    useFilmroomStyle()
    contentDescription = label
    isChecked = checked
    isEnabled = enabled
    alpha = if (enabled) 1f else .38f
    setOnCheckedChangeListener { button, value ->
        if (button.isEnabled) {
            button.haptic()
            onChange(value)
        } else if (value != checked) {
            button.isChecked = checked
        }
    }
}

internal fun Switch.useFilmroomStyle() {
    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
    minimumHeight = (48 * resources.displayMetrics.density).roundToInt()
    minimumWidth = minimumHeight
    showText = false
    thumbTintList = ColorStateList(states, intArrayOf(FilmroomPalette.accent, FilmroomPalette.muted))
    trackTintList = ColorStateList(states, intArrayOf(Color.rgb(104, 76, 46), FilmroomPalette.track))
}
