package dev.filmroom.ui

import android.content.Context
import dev.filmroom.R
import dev.filmroom.border.IndependentBorderTemplate

internal object IndependentBorderUi {
    fun title(c:Context,t:IndependentBorderTemplate):String = "${if(t.isMedium)120 else 135} · "+c.getString(when(t){
        IndependentBorderTemplate.BARCODE_135->R.string.independent_style_barcode
        IndependentBorderTemplate.COLOR_LINES_135->R.string.independent_style_color_lines
        IndependentBorderTemplate.SOLID_SQUARES_135->R.string.independent_style_squares
        IndependentBorderTemplate.SIMPLE_135->R.string.independent_style_simple
        IndependentBorderTemplate.OUTLINE_ARROW_135->R.string.independent_style_outline
        IndependentBorderTemplate.REVERSE_PLATE_135,IndependentBorderTemplate.REVERSE_PLATE_120->R.string.independent_style_plate
        IndependentBorderTemplate.SPLIT_MARKS_120->R.string.independent_style_split
        IndependentBorderTemplate.SINGLE_RAIL_120->R.string.independent_style_single
        IndependentBorderTemplate.DOUBLE_RAIL_120->R.string.independent_style_double
    })
}
