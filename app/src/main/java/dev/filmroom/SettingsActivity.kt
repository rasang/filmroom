package dev.filmroom

import dev.filmroom.ui.haptic
import dev.filmroom.ui.SheetChoices
import dev.filmroom.ui.presentSheet
import dev.filmroom.ui.sheetSurface
import dev.filmroom.ui.filmroomSwitch

import dev.filmroom.ui.FilmroomPalette
import dev.filmroom.ui.HistoryText
import dev.filmroom.model.ExportHistoryPreferences
import dev.filmroom.model.ExportHistoryAction
import dev.filmroom.model.ExportHistoryMode

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.filmroom.diagnostics.Diagnostics
import dev.filmroom.ui.DiagnosticShareIntents
import kotlinx.coroutines.*

/** Settings has no editor ViewModel: opening or leaving cannot replace editor state or cancel exports. */
class SettingsActivity : ComponentActivity() {
    private var renderedLanguage="zh"
    private lateinit var updateUi: dev.filmroom.update.UpdateSettingsUi
    private lateinit var backupUi: dev.filmroom.backup.BackupSettingsUi
    override fun attachBaseContext(base:android.content.Context){super.attachBaseContext(dev.filmroom.i18n.L10n.wrap(base))}

    private val ink=FilmroomPalette.ink
    private val muted=FilmroomPalette.muted
    private val accent=FilmroomPalette.accent
    private lateinit var radios:RadioGroup
    private lateinit var custom:RadioButton
    private lateinit var field:EditText
    private lateinit var share:Button
    private val values=listOf(5,15,30)
    private var ids=emptyList<Int>()
    private var shareJob:Job?=null
    private var pending:AlertDialog?=null
    private var logNotesExpanded=false
    private var subSheet: AlertDialog?=null
    private var openPanel: String?=null
    private fun dp(value:Int)=(value*resources.displayMetrics.density).toInt()
    private fun label(value:String,size:Float,color:Int=ink)=TextView(this).apply {
        text=value;textSize=size;setTextColor(color);setPadding(0,dp(8),0,dp(8))
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        backupUi=dev.filmroom.backup.BackupSettingsUi(this)
        updateUi=dev.filmroom.update.UpdateSettingsUi(this)
        renderedLanguage=dev.filmroom.i18n.L10n.language(this)
        logNotesExpanded=savedInstanceState?.getBoolean("logNotesExpanded") ?: false
        val root=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setBackgroundColor(FilmroomPalette.background)}
        root.setOnApplyWindowInsetsListener{v,i->v.setPadding(i.systemWindowInsetLeft,i.systemWindowInsetTop,i.systemWindowInsetRight,i.systemWindowInsetBottom);i}
        val header=LinearLayout(this).apply {orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(12),dp(8),dp(16),dp(8))}
        header.addView(ImageButton(this).apply {
            contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_16b38790d59b);setImageResource(R.drawable.ic_back);imageTintList=ColorStateList.valueOf(ink)
            setBackgroundColor(Color.TRANSPARENT);setPadding(dp(12),dp(12),dp(12),dp(12));setOnClickListener{finish()}
        },LinearLayout.LayoutParams(dp(48),dp(48)))
        header.addView(label(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_df3d58c7d84b),22f).apply {setTypeface(null,Typeface.BOLD)},LinearLayout.LayoutParams(0,-2,1f))
        root.addView(header)
        val content=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(8),dp(20),dp(24));tag="settings-content"}
        fun section(title:Int,key:String):LinearLayout {
            if(key!="language") content.addView(label(getString(title),13f,muted).apply{
                tag="settings-heading:$key";setTypeface(null,Typeface.BOLD);setPadding(dp(4),0,dp(4),dp(8))
                isAccessibilityHeading=true
            },LinearLayout.LayoutParams(-1,-2).apply{topMargin=if(content.childCount==0)dp(4) else dp(24)})
            return LinearLayout(this).apply{
                orientation=LinearLayout.VERTICAL;tag="settings-section:$key"
                if(key=="update")setPadding(dp(16),dp(8),dp(16),dp(8))
                else setPadding(dp(14),dp(1),dp(14),dp(1))
                background=GradientDrawable().apply{setColor(FilmroomPalette.surface);cornerRadius=dp(16).toFloat()}
                content.addView(this,LinearLayout.LayoutParams(-1,-2))
            }
        }
        fun divider(parent:LinearLayout){parent.addView(View(this).apply{
            tag="settings-divider";setBackgroundColor(FilmroomPalette.divider);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },LinearLayout.LayoutParams(-1,dp(1).coerceAtLeast(1)))}
        val languageSection=section(R.string.settings_group_language,"language")
        fun settingRow(title:String,value:TextView,key:String):LinearLayout {
            val stacked=resources.configuration.fontScale>1.35f || resources.configuration.screenWidthDp<340
            return LinearLayout(this).apply {
                tag=key; gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(54)
                orientation=if(stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                isClickable=true;isFocusable=true
                val name=label(title,16f)
                if(stacked) { addView(name);addView(value) }
                else {
                    addView(name,LinearLayout.LayoutParams(0,-2,1f))
                    value.gravity=Gravity.END or Gravity.CENTER_VERTICAL
                    value.maxWidth=dp((resources.configuration.screenWidthDp.coerceAtMost(640)-70)*46/100)
                    addView(value,LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(10)})
                }
            }
        }
        val current=dev.filmroom.i18n.L10n.nativeNames[dev.filmroom.i18n.L10n.supported.indexOf(renderedLanguage)]
        languageSection.addView(settingRow(getString(R.string.review_language),label(current,15f,accent),"language-setting").apply {
            contentDescription=dev.filmroom.i18n.L10n.multilingualTitle+" · "+current
            setOnClickListener { if(pending?.isShowing!=true) pending=dev.filmroom.i18n.LanguagePicker.show(this@SettingsActivity,false){pending=null;recreate()} }
        })
        val preferences=dev.filmroom.model.EditorPreferences(this)
        val photoSection=section(R.string.settings_group_photos,"photos")
        fun preferenceRow(title:String,description:String,checked:Boolean,onChange:(Boolean)->Unit){
            val row=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(54);tag="settings-preference-row"}
            val reset=title==getString(R.string.text_2413c386102e)
            if(reset)row.minimumHeight=dp(68)
            val labels=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL
                addView(label(title,16f).apply{setPadding(0,dp(6),dp(4),dp(4));tag="settings-preference-title"})
                if(reset) addView(label(getString(R.string.review_reframe),13f,muted).apply{
                    setPadding(0,0,dp(4),dp(6));tag="settings-preference-description"
                })
            }
            row.addView(labels,LinearLayout.LayoutParams(0,-2,1f))
            val toggle=filmroomSwitch(title,checked,onChange=onChange).apply { tag="settings-preference-switch" }
            labels.setOnClickListener { toggle.toggle() }
            if(reset) row.addView(ImageButton(this).apply{
                tag="settings-reset-info"
                contentDescription=title+" · "+getString(R.string.review_more)
                setImageResource(R.drawable.ic_info); imageTintList=ColorStateList.valueOf(muted)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    haptic()
                    if(pending?.isShowing!=true) pending=AlertDialog.Builder(this@SettingsActivity)
                        .setPositiveButton(android.R.string.ok,null).create().presentSheet(title,label(description,15f,muted))
                }
            }, LinearLayout.LayoutParams(dp(48),dp(48)))
            row.addView(toggle,LinearLayout.LayoutParams(-2,dp(48)))
            photoSection.addView(row)
        }
        preferenceRow(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2413c386102e),dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_712623100497),preferences.resetOnImport){preferences.resetOnImport=it}
        divider(photoSection)
        preferenceRow(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_7daa923cc7e5),dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_5f08fa1da11e),preferences.restoreLastPhoto){preferences.restoreLastPhoto=it}
        divider(photoSection)
        val rawPreferences=dev.filmroom.model.RawBatchPreferences(this)
        val rawValue=label(getString(rawPreferences.mode.titleRes),14f,accent).apply{tag="raw-batch-value"}
        val rawRow=settingRow(getString(R.string.raw_batch_title),rawValue,"raw-batch-setting")
        fun updateRawValue(){
            rawValue.text=getString(rawPreferences.mode.titleRes)
            rawRow.contentDescription=getString(R.string.raw_batch_title)+" · "+rawValue.text
        }
        updateRawValue()
        rawRow.setOnClickListener {
            if(pending?.isShowing!=true){
                val modes=dev.filmroom.model.RawBatchMode.entries
                var selected=modes.indexOf(rawPreferences.mode)
                val choices=SheetChoices(this,modes.map{getString(it.titleRes)})
                val dialog=AlertDialog.Builder(this)
                    .setTitle(R.string.raw_batch_title)
                    .setSingleChoiceItems(choices,selected){_,which->selected=which}
                    .setPositiveButton(R.string.raw_batch_apply){_,_->rawPreferences.mode=modes[selected];updateRawValue()}
                    .setNegativeButton(R.string.text_2cd0f3be8738,null)
                    .create()
                dialog.setOnDismissListener{if(pending===dialog)pending=null}
                pending=dialog
                dialog.listView.addFooterView(label(getString(R.string.raw_batch_description),13f,muted),null,false)
                dialog.presentSheet(getString(R.string.raw_batch_title),dialog.listView)
            }
        }
        photoSection.addView(rawRow)
        content.addView(label(HistoryText.SETTINGS.text(this),13f,muted).apply{isAccessibilityHeading=true;tag="settings-heading:history"},LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(24)})
        val historySection=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;tag="settings-section:history";setPadding(dp(14),dp(1),dp(14),dp(1));background=GradientDrawable().apply{setColor(FilmroomPalette.surface);cornerRadius=dp(16).toFloat()}}
        content.addView(historySection,LinearLayout.LayoutParams(-1,-2))
        val historyPreferences=ExportHistoryPreferences(this)
        fun historyModeLabel(mode:ExportHistoryMode)=when(mode){ExportHistoryMode.ASK->HistoryText.ASK;ExportHistoryMode.RECORDS_ONLY->HistoryText.RECORDS;ExportHistoryMode.RECORDS_AND_PHOTOS->HistoryText.PHOTOS}.text(this)
        ExportHistoryAction.entries.forEachIndexed{index,action->
            if(index>0)divider(historySection)
            val title=(if(action==ExportHistoryAction.SINGLE)HistoryText.SINGLE_SETTING else HistoryText.CLEAR_SETTING).text(this)
            val value=label(historyModeLabel(historyPreferences.get(action)),14f,accent).apply{tag="history-value:${action.key}"}
            val row=settingRow(title,value,"history-setting:${action.key}")
            fun updateValue(){value.text=historyModeLabel(historyPreferences.get(action));row.contentDescription=title+" · "+value.text};updateValue()
            row.setOnClickListener{
                if(pending?.isShowing!=true){
                    val modes=ExportHistoryMode.entries;var selected=modes.indexOf(historyPreferences.get(action))
                    val dialog=AlertDialog.Builder(this).setTitle(title)
                        .setSingleChoiceItems(SheetChoices(this,modes.map{historyModeLabel(it)}),selected){_,which->selected=which}
                        .setNegativeButton(HistoryText.CANCEL.text(this),null)
                        .setPositiveButton(HistoryText.SAVE.text(this)){_,_->try{historyPreferences.set(action,modes[selected]);updateValue()}catch(_:Exception){Toast.makeText(this,HistoryText.SAVE_FAILED.text(this),Toast.LENGTH_LONG).show()}}
                        .create()
                    dialog.setOnDismissListener{if(pending===dialog)pending=null};pending=dialog
                    dialog.listView.addFooterView(label(HistoryText.SETTING_NOTE.text(this),13f,muted),null,false)
                    dialog.presentSheet(title,dialog.listView)
                }
            };historySection.addView(row)
        }
        val tip=label(HistoryText.SETTING_NOTE.text(this),13f,muted).apply{ visibility=View.GONE }
        content.addView(label(getString(R.string.review_confirm_each),13f,muted).apply { setPadding(0,dp(16),0,0) })
        content.addView(label(getString(R.string.review_history_help),13f).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_info,0,0,0)
            compoundDrawablePadding=dp(8)
            compoundDrawableTintList=ColorStateList.valueOf(muted)
            minHeight=dp(48); gravity=Gravity.CENTER_VERTICAL
            setOnClickListener{tip.visibility=if(tip.visibility==View.GONE) View.VISIBLE else View.GONE}
        })
        content.addView(tip)
        val backupSection=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        backupUi.addTo(backupSection)
        val diagnosticSection=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        diagnosticSection.addView(label(getString(R.string.review_log_period),13f,muted))

        val segmented = resources.configuration.fontScale<=1.3f && resources.configuration.screenWidthDp>=320
        radios=RadioGroup(this).apply{
            orientation=if(segmented) RadioGroup.HORIZONTAL else RadioGroup.VERTICAL
            background=sheetSurface(context,FilmroomPalette.inset,13)
            setPadding(dp(3),dp(3),dp(3),dp(3))
        }
        fun option(name:String)=RadioButton(this).apply{
            id=View.generateViewId(); text=name;textSize=13f; buttonDrawable=null
            setPadding(dp(3),dp(6),dp(3),dp(6)); minHeight=dp(48); gravity=Gravity.CENTER
            layoutParams=if(segmented) RadioGroup.LayoutParams(0,-2,1f) else RadioGroup.LayoutParams(-1,-2)
            setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(accent,muted)))
            background=android.graphics.drawable.StateListDrawable().apply{
                addState(intArrayOf(android.R.attr.state_checked),sheetSurface(context,0xff38332d.toInt(),10))
                addState(intArrayOf(),android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            radios.addView(this)
        }
        ids=values.map { option(getString(R.string.review_minutes,it)).id }
        custom=option(getString(R.string.review_custom))
        diagnosticSection.addView(radios,LinearLayout.LayoutParams(-1,-2))
        field=EditText(this).apply {
            inputType=InputType.TYPE_CLASS_NUMBER;hint="1–1440";contentDescription=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_75a879d2307c)
            setTextColor(ink);setHintTextColor(muted);minHeight=dp(48);isSaveEnabled=false
        }
        val minutesRow=LinearLayout(this).apply {
            gravity=Gravity.CENTER_VERTICAL
            addView(field,LinearLayout.LayoutParams(0,-2,1f))
            addView(label(getString(R.string.review_minutes_label),14f,muted))
        }
        diagnosticSection.addView(minutesRow)
        val saved=getSharedPreferences("diagnostic-ui",0).getInt("minutes",15).coerceIn(1,1440)
        val selected=savedInstanceState?.getInt("selection") ?: values.indexOf(saved)
        field.setText(savedInstanceState?.getString("custom") ?: if(saved !in values)saved.toString() else "")
        radios.check(if(selected in ids.indices)ids[selected] else custom.id)
        fun updateEnabled(){field.isEnabled=radios.checkedRadioButtonId==custom.id;minutesRow.visibility=if(field.isEnabled)View.VISIBLE else View.GONE;field.visibility=minutesRow.visibility}
        radios.setOnCheckedChangeListener{_,_->updateEnabled()};updateEnabled()
        diagnosticSection.addView(label(getString(R.string.review_log_summary),13f,muted).apply{tag="settings-log-summary";setLineSpacing(dp(3).toFloat(),1f)})
        val notes=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;tag="settings-log-notes"
            addView(label(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_1fdccd5c32ea),13f,muted).apply{setLineSpacing(dp(3).toFloat(),1f)})
            addView(label(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_546989732ef0),13f,muted).apply{setLineSpacing(dp(3).toFloat(),1f)})
        }
        val notesToggle=Button(this).apply{
            val info=context.getDrawable(R.drawable.ic_info)?.mutate()?.apply{
                setTint(muted)
                setBounds(0,0,dp(16),dp(16))
            }
            setCompoundDrawablesRelative(info,null,null,null)
            compoundDrawablePadding=dp(8)
            tag="settings-log-notes-toggle";isAllCaps=false;textSize=14f;setTextColor(muted);gravity=Gravity.START or Gravity.CENTER_VERTICAL
            minHeight=dp(48);minimumHeight=dp(48);setPadding(0,0,0,0);setBackgroundColor(Color.TRANSPARENT)
        }
        fun updateNotes(){
            notes.visibility=if(logNotesExpanded)View.VISIBLE else View.GONE
            notesToggle.text=getString(if(logNotesExpanded)R.string.settings_hide_log_notes else R.string.settings_show_log_notes)
        }
        notesToggle.setOnClickListener{logNotesExpanded=!logNotesExpanded;updateNotes()};updateNotes()
        diagnosticSection.addView(notesToggle,LinearLayout.LayoutParams(-1,-2));diagnosticSection.addView(notes)
        share=Button(this).apply {
            tag="settings-log-share"
            text=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_d09e99fe27d8);isAllCaps=false;textSize=16f;minHeight=dp(48);setTextColor(ink)
            background=sheetSurface(context,0xff343434.toInt())
            setOnClickListener {
                val index=ids.indexOf(radios.checkedRadioButtonId)
                val minutes=if(index>=0)values[index] else field.text.toString().toIntOrNull()
                if(minutes==null || minutes !in 1..1440){field.error=dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_dcc63884dad1);return@setOnClickListener}
                getSharedPreferences("diagnostic-ui",0).edit().putInt("minutes",minutes).apply()
                shareDiagnostics(minutes)
            }
        }
        diagnosticSection.addView(share,LinearLayout.LayoutParams(-1,-2).apply {topMargin=dp(8);bottomMargin=dp(8)})
        fun panelEntry(key:String,title:Int,body:LinearLayout) {
            val card=LinearLayout(this).apply {
                tag="settings-section:$key"
                background=sheetSurface(context,FilmroomPalette.surface,16)
            }
            val entry=LinearLayout(this).apply {
                tag="settings-$key-open"
                gravity=Gravity.CENTER_VERTICAL
                minimumHeight=dp(58);setPadding(dp(16),dp(4),dp(16),dp(4))
                addView(label(getString(title),16f).apply{tag="settings-heading:$key"},LinearLayout.LayoutParams(0,-2,1f))
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_flow_right)
                    imageTintList=ColorStateList.valueOf(muted)
                },LinearLayout.LayoutParams(dp(18),dp(18)))
                setOnClickListener {
                    if(subSheet?.isShowing==true || pending?.isShowing==true)return@setOnClickListener
                    haptic()
                    openPanel=key
                    val d=AlertDialog.Builder(this@SettingsActivity).setTitle(title).create()
                    subSheet=d
                    d.setOnDismissListener{
                        if(subSheet===d){openPanel=null;subSheet=null}
                    }
                    d.presentSheet(getString(title),body)
                }
            }
            card.addView(entry,LinearLayout.LayoutParams(-1,-2))
            content.addView(card,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(12)})
        }
        panelEntry("backup",R.string.backup_title,backupSection)
        panelEntry("diagnostics",R.string.settings_group_diagnostics,diagnosticSection)
        updateUi.addTo(content)
        root.addView(ScrollView(this).apply{isFillViewport=true;tag="settings-scroll";addView(content)},LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        val requested=savedInstanceState?.getString("openPanel")
            ?: if(savedInstanceState==null && intent.getBooleanExtra("showDiagnostics",false))"diagnostics" else null
        if(requested!=null)content.findViewWithTag<View>("settings-$requested-open")?.performClick()
    }
    override fun onSaveInstanceState(out:Bundle){
        out.putString("openPanel",openPanel)
        out.putBoolean("logNotesExpanded",logNotesExpanded)
        out.putInt("selection",ids.indexOf(radios.checkedRadioButtonId))
        out.putString("custom",field.text.toString())
        super.onSaveInstanceState(out)
    }
    private fun shareDiagnostics(minutes:Int){
        if(shareJob?.isCompleted==false)return
        share.isEnabled=false
        val dialog=AlertDialog.Builder(this).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f0922cbcaaa2)).setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_13e5bfcd9568, minutes))
            .setNegativeButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0f3be8738)){_,_->shareJob?.cancel()}.create()
        dialog.setOnCancelListener{shareJob?.cancel()};pending=dialog;dialog.show()
        shareJob=lifecycleScope.launch {
            try {
                val snapshot=Diagnostics.prepareShare(minutes);ensureActive()
                dialog.dismiss();pending=null
                startActivity(Intent.createChooser(DiagnosticShareIntents.create(this@SettingsActivity,snapshot.file,minutes),dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_2cd0039fff3b, minutes)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch(c:CancellationException){throw c}
            catch(_:Exception){if(!isFinishing&&!isDestroyed)AlertDialog.Builder(this@SettingsActivity).setTitle(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_b6ad51ea5ed7)).setMessage(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_f2df43642219)).setPositiveButton(dev.filmroom.i18n.L10n.text(dev.filmroom.R.string.text_de32e20193ad),null).show()}
            finally{dialog.dismiss();if(pending===dialog)pending=null;share.isEnabled=true}
        }
    }
    override fun onDestroy(){subSheet?.dismiss();subSheet=null;if(::updateUi.isInitialized)updateUi.close();if(::backupUi.isInitialized)backupUi.close();pending?.dismiss();pending=null;super.onDestroy()}
}
