package dev.filmroom.i18n

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.TextView
import dev.filmroom.ui.SheetChoices
import dev.filmroom.ui.presentSheet
import android.content.res.Resources

/** Choices use their native names so users can recover from choosing an unfamiliar language. */
object LanguagePicker {
    private fun defaultIndex(context: Context, required: Boolean): Int {
        val tag = if (required && !L10n.hasChosen(context)) {
            // Activity resources already use Filmroom's locale. Only the first system language counts.
            Resources.getSystem().configuration.locales[0]?.language.orEmpty()
        } else {
            L10n.language(context)
        }
        val index = L10n.supported.indexOf(tag)
        return if (index >= 0) index else L10n.supported.indexOf("en")
    }

    fun show(context:Context,required:Boolean,initialSelection:Int?=null,onApplied:()->Unit):AlertDialog {
        var selected = initialSelection?.takeIf { it in L10n.supported.indices }
            ?: defaultIndex(context, required)
        val titles = listOf("选择语言","Choose a language","言語を選択","언어 선택")
        val dialog=AlertDialog.Builder(context)
            .setTitle(titles[selected])
            .setSingleChoiceItems(SheetChoices(context,L10n.nativeNames),selected){d,which->
                selected=which
                (d as AlertDialog).window?.decorView?.findViewWithTag<TextView>("film-sheet-title")?.text=titles[selected]
                d.getButton(AlertDialog.BUTTON_POSITIVE).text=confirmNames[selected]
            }
            .setPositiveButton(confirmNames[selected],null)
            .apply { if(!required)setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0f3be8738),null) }
            .create()
        dialog.setCancelable(!required);dialog.setCanceledOnTouchOutside(!required)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                L10n.choose(context,L10n.supported[selected]);dialog.dismiss();onApplied()
            }
        }
        val list=dialog.listView.apply {
            setPadding(0,0,0,0)
            divider=android.graphics.drawable.ColorDrawable(dev.filmroom.ui.FilmroomPalette.divider)
            dividerHeight=1
        }
        // A short sheet keeps the editor in view. A first launch still requires explicit consent.
        return dialog.presentSheet(titles[selected],list,maxHeight=.70f,
            headerAction=if (required) View(context).apply { visibility=View.GONE } else null)
    }
    private val confirmNames=listOf("继续","Continue","続ける","계속")
}
