package dev.filmroom.ui

import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import dev.filmroom.R
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat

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

    fun edit(c:Context,s:IndependentBorderSelection.Template,accept:(IndependentBorderSelection.Template)->Unit) {
        val fields=LinearLayout(c).apply {
            orientation=LinearLayout.VERTICAL
            val pad=(24*resources.displayMetrics.density).toInt()
            setPadding(pad,0,pad,0)
        }
        fun field(label:Int,len:Int,value:String?,numeric:Boolean=false)=EditText(c).apply{
            setHint(label)
            setSingleLine(true)
            filters=arrayOf(InputFilter.LengthFilter(len))
            inputType=if(numeric)InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
            setText(value.orEmpty());fields.addView(this)
        }
        val formats=if(s.style.isMedium) Spinner(c).apply{
            adapter=ArrayAdapter(c,android.R.layout.simple_spinner_dropdown_item,MediumFormat.entries.map{it.label})
            setSelection(MediumFormat.entries.indexOf(checkNotNull(s.mediumFormat)))
            contentDescription=c.getString(R.string.independent_border_format)
            fields.addView(this)
        } else null
        val mark=field(R.string.independent_border_model,32,s.modelMark)
        val short=if(s.style.hasShortMark)field(R.string.independent_border_short,12,s.shortMark)else null
        val frame=field(R.string.independent_border_number,2,s.frame?.toString(),true)
        val hideName=CheckBox(c).apply{setText(R.string.independent_border_hide_model);isChecked=s.modelMark=="";fields.addView(this)}
        val portrait=CheckBox(c).apply{setText(R.string.independent_border_portrait);isChecked=s.portrait;fields.addView(this)}
        val white=if(s.style.isMedium)null else CheckBox(c).apply{setText(R.string.independent_border_white_holes);isChecked=s.whiteHoles;fields.addView(this)}
        val dialog=AlertDialog.Builder(c).setTitle(title(c,s.style)).setView(ScrollView(c).apply{addView(fields)})
            .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok,null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val v=frame.text.toString()
                val n=v.toIntOrNull()
                if(v.isNotEmpty() && (n==null || n !in 1..99)){frame.setError(c.getString(R.string.independent_border_number_invalid));return@setOnClickListener}
                val format=formats?.let{MediumFormat.entries[it.selectedItemPosition]}
                val edited=runCatching{s.copy(frame=n,modelMark=if(hideName.isChecked)"" else mark.text.toString().trim().ifEmpty{null},
                    shortMark=short?.text?.toString()?.trim()?.ifEmpty{null},portrait=portrait.isChecked,
                    whiteHoles=white?.isChecked ?: false,mediumFormat=format)}.getOrElse{
                    mark.setError(c.getString(R.string.independent_border_mark_invalid));return@setOnClickListener
                }
                if(!edited.hasEditedSlots && (edited.frame!=null || edited.modelMark!=null || edited.shortMark!=null)){
                    mark.setError(c.getString(R.string.independent_border_crop_edit_limit));return@setOnClickListener
                }
                accept(edited);dialog.dismiss()
            }
        }
        dialog.show()
    }
}
