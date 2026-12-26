package dev.filmroom.effects

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.filmroom.R
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.presentSheet
import kotlinx.coroutines.*

/** The filename is display-only. Pair association must still validate the selected file. */
internal fun ComponentActivity.pairPrompt(image:String?, mismatch:Boolean, choose:()->Unit):AlertDialog {
    val c=this
    val body=LinearLayout(c).apply { orientation=LinearLayout.VERTICAL }
    fun label(id:Int,size:Float,subdued:Boolean=false)=TextView(c).apply {
        setText(id);textSize=size
        val dp=resources.displayMetrics.density
        setPadding(0,(4*dp).toInt(),0,(5*dp).toInt())
        setTextColor(if(subdued)FilmroomPalette.muted else FilmroomPalette.ink)
        body.addView(this)
    }
    label(R.string.review_pair_title,17f)
    val filename=label(R.string.app_name,14f,true).apply{visibility=android.view.View.GONE}
    label(if(mismatch)R.string.review_pair_mismatch else R.string.review_pair_prompt,14f,true)
        .apply{if(mismatch) setTextColor(FilmroomPalette.accent)}
    val dialog=AlertDialog.Builder(this)
        .setNegativeButton(android.R.string.cancel,null)
        .setPositiveButton(if(mismatch)R.string.flow_choose_again else R.string.review_pair_choose){_,_->choose()}
        .create().presentSheet("Live Photo",body)
    if(image!=null) lifecycleScope.launch {
        val name=withContext(Dispatchers.IO) {
            runCatching { contentResolver.query(Uri.parse(image),arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if(it.moveToFirst()) it.getString(0) else null
            } }.getOrNull()
        }
        if(dialog.isShowing && !name.isNullOrBlank()){filename.text=name;filename.visibility=android.view.View.VISIBLE}
    }
    return dialog
}
