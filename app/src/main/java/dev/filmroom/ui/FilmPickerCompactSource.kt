package dev.filmroom.ui

import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

/** The one set of actual selector views; never instantiate an expanded copy. */
internal class FilmPickerCompactSource(
    val selector:LinearLayout,
    val filterRow:LinearLayout,
    val filters:HorizontalScrollView,
    val toggle:ImageButton,
    val carousel:HorizontalScrollView,
    val strip:LinearLayout,
    val cards:Map<String,TextView>,
    val empty:View,
)
