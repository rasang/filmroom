package dev.filmroom.effects

import android.app.AlertDialog
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Size
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.filmroom.R
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.presentSheet
import dev.filmroom.ui.sheetSurface
import kotlinx.coroutines.*

/** Display-only preview. Association still validates the user-selected video. */
internal fun ComponentActivity.pairPrompt(image:String?, mismatch:Boolean, choose:()->Unit):AlertDialog {
    val c=this
    fun dp(value:Int)=(value*resources.displayMetrics.density+.5f).toInt()
    val body=LinearLayout(c).apply { orientation=LinearLayout.VERTICAL }
    val lead=LinearLayout(c).apply {
        gravity=Gravity.CENTER_VERTICAL
        setPadding(0,dp(9),0,dp(15))
    }
    val photo=ImageView(c).apply {
        visibility=View.GONE
        background=sheetSurface(c, FilmroomPalette.raised,7)
        clipToOutline=true
        scaleType=ImageView.ScaleType.CENTER_CROP
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    lead.addView(photo,LinearLayout.LayoutParams(dp(62),dp(76)).apply { marginEnd=dp(14) })
    val detail=LinearLayout(c).apply { orientation=LinearLayout.VERTICAL }
    val filename=TextView(c).apply {
        textSize=14f
        setPadding(0,dp(4),0,0)
        setTextColor(FilmroomPalette.muted)
        visibility=View.GONE
    }
    detail.addView(TextView(c).apply {
        setText(R.string.review_pair_title)
        textSize=16f
        setTextColor(FilmroomPalette.ink)
    })
    detail.addView(filename)
    lead.addView(detail,LinearLayout.LayoutParams(0,-2,1f))
    body.addView(lead)
    body.addView(TextView(c).apply {
        setText(if(mismatch)R.string.review_pair_mismatch else R.string.review_pair_prompt)
        textSize=14f
        setPadding(0,0,0,dp(5))
        setTextColor(if(mismatch)FilmroomPalette.accent else FilmroomPalette.muted)
    })
    val dialog=AlertDialog.Builder(this)
        .setNegativeButton(android.R.string.cancel,null)
        .setPositiveButton(if(mismatch)R.string.flow_choose_again else R.string.review_pair_choose){_,_->choose()}
        .create().presentSheet("Live Photo",body)
    if(image!=null) {
        val uri=Uri.parse(image)
        val load=lifecycleScope.launch {
            val name=withContext(Dispatchers.IO) {
                runCatching { contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                    if(it.moveToFirst()) it.getString(0) else null
                } }.getOrNull()
            }
            if(!dialog.isShowing)return@launch
            if(!name.isNullOrBlank()){filename.text=name;filename.visibility=View.VISIBLE}
            val preview=withContext(Dispatchers.IO) {
                try { contentResolver.loadThumbnail(uri,Size(dp(104),dp(104)),null) }
                catch(_:Exception){null}
                catch(_:OutOfMemoryError){null}
            }
            if(dialog.isShowing && preview!=null){photo.setImageBitmap(preview);photo.visibility=View.VISIBLE}
        }
        dialog.setOnDismissListener { load.cancel() }
    }
    return dialog
}
