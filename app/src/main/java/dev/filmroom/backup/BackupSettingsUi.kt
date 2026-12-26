package dev.filmroom.backup

import android.app.AlertDialog
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.presentSheet
import dev.filmroom.ui.sheetSurface
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import dev.filmroom.R
import kotlinx.coroutines.launch

/** Local SAF documents only. The system picker owns the destination/access grant. */
internal class BackupSettingsUi(private val activity: ComponentActivity) {
    private val model = ViewModelProvider(activity)[AppBackupViewModel::class.java]
    private var dialog: AlertDialog? = null
    private var buttons = emptyList<Button>()
    // A boolean only: never persist document URIs or backup contents in saved state.
    private var pickerPending = activity.savedStateRegistry
        .consumeRestoredStateForKey("backup-picker")?.getBoolean("pending") ?: false
    init {
        activity.savedStateRegistry.registerSavedStateProvider("backup-picker") {
            android.os.Bundle().apply { putBoolean("pending", pickerPending) }
        }
    }
    private val create = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { finishPicker(it, model::export) }
    private val open = activity.registerForActivityResult(object: ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: android.content.Context, input: Array<String>): android.content.Intent =
            super.createIntent(context,input).addCategory(android.content.Intent.CATEGORY_OPENABLE)
    }) { finishPicker(it, model::read) }
    fun addTo(parent: LinearLayout) {
        fun action(title:Int, hint:Int, icon:Int, id:String) = Button(activity).apply {
            val name = activity.getString(title)
            val caption = activity.getString(hint)
            text = SpannableString("$name\n$caption").apply {
                setSpan(RelativeSizeSpan(.82f),name.length+1,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(FilmroomPalette.muted),name.length+1,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            isAllCaps=false; tag=id; textSize=16f; setTextColor(FilmroomPalette.ink)
            gravity=Gravity.START or Gravity.CENTER_VERTICAL
            setSingleLine(false); maxLines=Int.MAX_VALUE; ellipsize=null; minHeight=dp(68)
            setPadding(0,dp(12),0,dp(12));setLineSpacing(dp(3).toFloat(),1f)
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x21FFFFFF),null,sheetSurface(activity,Color.WHITE,8))
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon,0,R.drawable.ic_flow_right,0)
            compoundDrawablePadding=dp(12); compoundDrawableTintList=android.content.res.ColorStateList.valueOf(FilmroomPalette.muted)
        }
        val export=action(R.string.backup_export,R.string.review_backup_out,R.drawable.ic_export,"backup-export").apply {
            setOnClickListener { launchPicker { create.launch("Filmroom-backup-${java.time.LocalDate.now()}.zip") } }
        }
        val import=action(R.string.backup_import,R.string.review_backup_in,R.drawable.ic_import,"backup-import").apply {
            setOnClickListener { launchPicker { open.launch(arrayOf("application/zip","application/x-zip-compressed","application/json","application/octet-stream","text/plain")) } }
        }
        buttons=listOf(export,import)
        parent.addView(LinearLayout(activity).apply{
            orientation=LinearLayout.VERTICAL
            setPadding(dp(14),0,dp(14),0)
            background=sheetSurface(activity,FilmroomPalette.raised)
            addView(export,LinearLayout.LayoutParams(-1,-2))
            addView(View(activity).apply{setBackgroundColor(FilmroomPalette.divider)},LinearLayout.LayoutParams(-1,1))
            addView(import,LinearLayout.LayoutParams(-1,-2))
        },LinearLayout.LayoutParams(-1,-2))
        val scope=note(R.string.backup_description).apply{visibility=View.GONE}
        parent.addView(LinearLayout(activity).apply {
            gravity=Gravity.CENTER_VERTICAL
            addView(note(R.string.review_backup_note),LinearLayout.LayoutParams(0,-2,1f))
            addView(android.widget.ImageButton(activity).apply{
                setImageResource(R.drawable.ic_info)
                imageTintList=android.content.res.ColorStateList.valueOf(FilmroomPalette.muted)
                setBackgroundColor(Color.TRANSPARENT)
                contentDescription=activity.getString(R.string.backup_title)+" · "+activity.getString(R.string.review_more)
                setOnClickListener{scope.visibility=if(scope.visibility==View.GONE)View.VISIBLE else View.GONE}
            },LinearLayout.LayoutParams(dp(48),dp(48)))
        })
        parent.addView(scope)
        updateButtons()
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { state ->
                    dialog?.setOnDismissListener(null); dialog?.dismiss(); dialog=null
                    updateButtons()
                    when(state) {
                        is AppBackupViewModel.State.Idle -> Unit
                        is AppBackupViewModel.State.Busy -> show(AlertDialog.Builder(activity).setView(LinearLayout(activity).apply {
                            gravity=Gravity.CENTER_VERTICAL;setPadding(dp(20),dp(20),dp(20),dp(20))
                            addView(android.widget.ProgressBar(activity),LinearLayout.LayoutParams(dp(26),dp(26)).apply{marginEnd=dp(14)})
                            addView(note(R.string.backup_working))
                        }).setCancelable(false))
                        is AppBackupViewModel.State.Preview -> preview(state)
                        is AppBackupViewModel.State.Finished -> show(AlertDialog.Builder(activity)
                            .setTitle(R.string.backup_done)
                            .setMessage(if(state.importing) activity.getString(R.string.backup_restored,state.recipes,state.history) else activity.getString(R.string.backup_exported))
                            .setPositiveButton(android.R.string.ok){_,_->model.dismiss();if(state.importing)activity.recreate()},dismiss=true,refresh=state.importing)
                        is AppBackupViewModel.State.Failed -> show(AlertDialog.Builder(activity).setTitle(R.string.backup_failed)
                            .setMessage(if(state.partial)R.string.backup_partial else R.string.backup_invalid)
                            .setPositiveButton(android.R.string.ok){_,_->model.dismiss()},dismiss=true)
                    }
                }
            }
        }
    }
    private fun dp(n:Int)=(n*activity.resources.displayMetrics.density+.5f).toInt()
    private fun note(id:Int)=TextView(activity).apply{
        setText(id);textSize=13f;setTextColor(FilmroomPalette.muted);setPadding(0,dp(10),0,dp(8))
    }
    private fun preview(state:AppBackupViewModel.State.Preview) {
        val body=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL}
        val group=LinearLayout(activity).apply{
            orientation=LinearLayout.VERTICAL
            setPadding(dp(14),dp(4),dp(14),dp(4))
            background=sheetSurface(activity,FilmroomPalette.raised)
        }
        fun line(title:Int,count:Int,detail:Int,warning:Boolean=false) {
            if(group.childCount>0)group.addView(View(activity).apply{setBackgroundColor(FilmroomPalette.divider)},LinearLayout.LayoutParams(-1,1))
            val row=LinearLayout(activity).apply {gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(52)}
            row.addView(TextView(activity).apply {
                text=activity.getString(title,count);textSize=15f;setTextColor(FilmroomPalette.ink)
                setPadding(0,dp(8),dp(8),dp(8))
            },LinearLayout.LayoutParams(0,-2,1f))
            row.addView(note(detail).apply{
                maxWidth=dp((resources.configuration.screenWidthDp-72).coerceIn(200,500)*44/100)
                gravity=Gravity.END
                if(warning)setTextColor(FilmroomPalette.accent)
            })
            group.addView(row)
        }
        val data=state.document
        line(R.string.review_restore_settings,data.settings.length(),R.string.review_restore_warn,true)
        line(R.string.review_restore_recipes,data.recipes.size,R.string.review_restore_same)
        line(R.string.review_restore_history,data.history.length(),R.string.review_restore_skip)
        body.addView(group)
        body.addView(note(R.string.review_restore_grant))
        dialog=AlertDialog.Builder(activity).setTitle(R.string.backup_import)
            .setNegativeButton(android.R.string.cancel){_,_->model.dismiss()}
            .setPositiveButton(R.string.backup_restore){_,_->model.restore()}
            .setOnCancelListener { model.dismiss() }.create()
            .presentSheet(activity.getString(R.string.backup_import),body)
    }
    private fun updateButtons() {
        buttons.forEach { it.isEnabled = !pickerPending && model.state.value !is AppBackupViewModel.State.Busy }
    }
    internal fun launchPicker(launch: () -> Unit) {
        // Guard even programmatic clicks, before the external activity can be launched.
        if (pickerPending || model.state.value is AppBackupViewModel.State.Busy) return
        pickerPending = true
        updateButtons()
        try {
            launch()
        } catch (_: Exception) {
            pickerPending = false
            updateButtons()
            show(AlertDialog.Builder(activity).setTitle(R.string.backup_failed)
                .setMessage(R.string.backup_invalid).setPositiveButton(android.R.string.ok, null))
        }
    }
    private fun finishPicker(uri: android.net.Uri?, accept: (android.net.Uri) -> Unit) {
        pickerPending = false
        // Busy is set synchronously by the model before the buttons can be enabled again.
        try { uri?.let(accept) } finally { updateButtons() }
    }
    private fun show(builder: AlertDialog.Builder, dismiss: Boolean=false, refresh: Boolean=false) {
        dialog=builder.create().also { d ->
            if(dismiss)d.setOnCancelListener { model.dismiss(); if(refresh)activity.recreate() }
            d.show();d.window?.setBackgroundDrawableResource(R.drawable.filmroom_dialog_background)
        }
    }
    fun close(){ dialog?.setOnDismissListener(null);dialog?.dismiss();dialog=null }
}
