package dev.filmroom.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import dev.filmroom.R
import dev.filmroom.i18n.L10n

/** Public Android signals only. STANDARD_ALLOWED is deliberately not an OEM guarantee. */
internal enum class ExportBackgroundStatus { STANDARD_ALLOWED, RESTRICTED, UNKNOWN }
internal object ExportBackgroundPolicy {
    fun assess(restricted:Boolean?, dozeExempt:Boolean?):ExportBackgroundStatus = when {
        restricted == true -> ExportBackgroundStatus.RESTRICTED
        restricted == false && dozeExempt == true -> ExportBackgroundStatus.STANDARD_ALLOWED
        else -> ExportBackgroundStatus.UNKNOWN
    }
    fun helpResource(manufacturer:String, brand:String):Int {
        val names=listOf(manufacturer,brand).map { it.lowercase(java.util.Locale.ROOT) }
        return when {
            names.any { it in setOf("vivo","iqoo") } -> R.string.export_background_help_vivo
            names.any { it in setOf("oppo","realme","oneplus") } -> R.string.export_background_help_oppo
            names.any { it in setOf("xiaomi","redmi","poco") } -> R.string.export_background_help_xiaomi
            else -> R.string.export_background_help_generic
        }
    }
    fun read(context:Context):ExportBackgroundStatus = assess(
        runCatching { context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted }.getOrNull(),
        runCatching { context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull()
    )
}

/** Only standard, public Settings routes; no private OEM components, permission requests or grants. */
internal object ExportBackgroundSettings {
    fun candidates(packageName:String)=listOf(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        Intent(Settings.ACTION_SETTINGS)
    )
    fun open(activity:Activity):Boolean = open(activity.packageName,
        { it.resolveActivity(activity.packageManager) != null }, { activity.startActivity(it) })
    internal fun open(packageName:String, resolves:(Intent)->Boolean, launch:(Intent)->Unit):Boolean {
        for (intent in candidates(packageName)) {
            try {
                if (!resolves(intent)) continue
                launch(intent)
                return true // Navigation only. This never changes or infers permission state.
            } catch (_: RuntimeException) { /* OEM route missing, inaccessible or removed: try next. */ }
        }
        return false
    }
}

/** Owns one pre-options request. Configuration changes preserve the decision, never an export job. */
class ExportBackgroundGuidance internal constructor(
    private val activity:Activity,
    private val status:()->ExportBackgroundStatus,
    private val openSettings:()->Boolean,
    private val proceed:()->Unit,
    private val verifiedProceed:()->Unit=proceed
) {
    constructor(activity:Activity, proceed:()->Unit):this(activity,
        { ExportBackgroundPolicy.read(activity) }, { ExportBackgroundSettings.open(activity) }, proceed)

    constructor(activity:Activity, proceed:()->Unit, verifiedProceed:()->Unit):this(activity,
        { ExportBackgroundPolicy.read(activity) }, { ExportBackgroundSettings.open(activity) }, proceed, verifiedProceed)

    private enum class Phase { IDLE, WARNING, SETTINGS_PENDING, RETURN_CONFIRM, CONTINUING }
    private var phase=Phase.IDLE
    private var dialog:AlertDialog?=null
    private val preferences by lazy { activity.getSharedPreferences("export-background-guidance",Context.MODE_PRIVATE) }
    private fun text(id:Int)=L10n.text(id)

    fun restore(state:Bundle?) {
        phase=when(state?.getString(STATE_KEY)) {
            Phase.WARNING.name -> Phase.WARNING
            Phase.SETTINGS_PENDING.name -> Phase.SETTINGS_PENDING
            Phase.RETURN_CONFIRM.name -> Phase.RETURN_CONFIRM
            else -> Phase.IDLE // Never recreate a continuation or enqueue work after process death.
        }
    }
    fun save(state:Bundle) { state.putString(STATE_KEY,phase.name) }
    fun offer() {
        if(phase!=Phase.IDLE)return
        if(preferences.getBoolean(IGNORE_KEY,false) || status()==ExportBackgroundStatus.STANDARD_ALLOWED)continueOnce()
        else { phase=Phase.WARNING; showWarning() }
    }
    fun onResume() {
        if(dialog!=null)return
        when(phase) {
            Phase.WARNING -> showWarning()
            Phase.SETTINGS_PENDING -> {
                // A successful navigation is not a grant. Re-read only on this explicit pending return.
                if(status()==ExportBackgroundStatus.STANDARD_ALLOWED)continueOnce(verified=true)
                else { phase=Phase.RETURN_CONFIRM;showReturnConfirmation() }
            }
            Phase.RETURN_CONFIRM -> showReturnConfirmation()
            else -> Unit
        }
    }
    /** Called when the existing options flow is dismissed (or the editor is no longer eligible). */
    fun finish() { phase=Phase.IDLE; notificationShown=false }
    fun close() { dialog?.setOnCancelListener(null);dialog?.dismiss();dialog=null }
    private fun cancel() = finish()
    private fun continueOnce(verified:Boolean=false) {
        if(phase==Phase.CONTINUING)return
        phase=Phase.CONTINUING
        if(verified) {
            Toast.makeText(activity,text(R.string.export_background_verified_toast),Toast.LENGTH_SHORT).show()
            verifiedProceed() // Opens configuration only; never creates an export job.
        } else proceed()
    }
    internal var optionalNotifications: ExportNotificationPermission? = null
    private var notificationShown = false
    internal fun optionsNotification() = if (notificationShown) null else optionalNotifications?.row()

    private fun showWarning() {
        if (activity.isFinishing || activity.isDestroyed) return
        val ui = ExportPanelViews(activity)
        val body = ui.column()
        val warning = ui.card()
        val ignored = ui.hint(text(R.string.flow_bg_ignored))
        val restricted = status()==ExportBackgroundStatus.RESTRICTED
        val heading = text(if (restricted) R.string.flow_bg_limited else R.string.flow_bg_unknown)
        val message = android.text.SpannableString(heading+"\n"+text(R.string.flow_bg_risk)).apply {
            setSpan(android.text.style.ForegroundColorSpan(ui.muted),heading.length+1,length,0)
            setSpan(android.text.style.RelativeSizeSpan(.87f),heading.length+1,length,0)
        }
        val open = ui.action(message,ui.ink).apply {
            tag = R.string.export_background_open
            setPadding(0,ui.dp(12),0,ui.dp(8))
            setLineSpacing(ui.dp(3).toFloat(),1f)
            setCompoundDrawablesRelative(activity.getDrawable(R.drawable.ic_warning)?.mutate()?.apply {
                setTint(ui.muted)
                setBounds(0,0,ui.dp(19),ui.dp(19))
            },null,activity.getDrawable(R.drawable.ic_flow_right)?.mutate()?.apply {
                setBounds(0,0,ui.dp(16),ui.dp(16))
            },null)
            compoundDrawablePadding = ui.dp(9)
            setOnClickListener {
                if (phase!=Phase.WARNING) return@setOnClickListener
                it.haptic()
                phase=Phase.SETTINGS_PENDING
                dialog?.dismiss()
                dialog=null
                if (!openSettings()) {
                    phase=Phase.RETURN_CONFIRM
                    Toast.makeText(activity,text(R.string.export_background_settings_missing),Toast.LENGTH_LONG).show()
                    showReturnConfirmation()
                }
            }
        }
        val info = ImageButton(activity).apply {
            background = null
            setImageResource(R.drawable.ic_info)
            setColorFilter(ui.muted)
            contentDescription = text(R.string.export_background_title)
            setPadding(ui.dp(15),ui.dp(15),ui.dp(15),ui.dp(15))
        }
        val help = ui.hint(text(ExportBackgroundPolicy.helpResource(Build.MANUFACTURER,Build.BRAND))+
            "\n"+text(R.string.export_background_help)).apply { visibility=View.GONE }
        info.setOnClickListener { it.haptic();help.visibility=if (help.visibility==View.VISIBLE) View.GONE else View.VISIBLE }
        warning.addView(open)
        warning.addView(ui.line())
        warning.addView(LinearLayout(activity).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(ui.action(text(R.string.flow_bg_ignore)).apply {
                tag = R.string.export_background_always_ignore
                setOnClickListener {
                    if (phase!=Phase.WARNING) return@setOnClickListener
                    it.haptic()
                    preferences.edit().putBoolean(IGNORE_KEY,true).apply()
                    warning.visibility=View.GONE
                    ignored.visibility=View.VISIBLE
                }
            },LinearLayout.LayoutParams(0,-2,1f))
            addView(info,LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        })
        warning.addView(help)
        val suppressed=preferences.getBoolean(IGNORE_KEY,false)
        warning.visibility=if (suppressed) View.GONE else View.VISIBLE
        ignored.visibility=if (suppressed) View.VISIBLE else View.GONE
        body.addView(warning,LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8);bottomMargin=ui.dp(8) })
        body.addView(ignored)
        optionalNotifications?.row()?.let { body.addView(it);notificationShown=true }
        showPanel(text(R.string.text_cef4e28b1774),body,Phase.WARNING)
    }

    private fun showReturnConfirmation() {
        if (activity.isFinishing || activity.isDestroyed) return
        val ui=ExportPanelViews(activity)
        val body=ui.column().apply {
            addView(ui.label(text(if (status()==ExportBackgroundStatus.RESTRICTED)
                R.string.flow_bg_limited else R.string.flow_bg_unknown)))
            addView(ui.hint(text(R.string.flow_bg_risk)))
            optionalNotifications?.row()?.let { addView(it);notificationShown=true }
        }
        showPanel(text(R.string.export_background_return_title),body,Phase.RETURN_CONFIRM)
    }

    private fun showPanel(title:String,body:View,expected:Phase) {
        val returning=expected==Phase.RETURN_CONFIRM
        val builder=AlertDialog.Builder(activity).setTitle(title)
            .setOnCancelListener { cancel() }
            .setPositiveButton(text(R.string.flow_bg_next)) { current,_ ->
                if (phase!=expected || dialog!==current) return@setPositiveButton
                dialog=null
                continueOnce()
            }
        if (returning) builder.setNegativeButton(text(R.string.export_background_cancel)) { _,_ -> cancel() }
        val shown=builder.create()
        dialog=shown
        shown.setOnDismissListener { if (dialog===shown) dialog=null }
        shown.presentSheet(title,body)
        shown.getButton(AlertDialog.BUTTON_POSITIVE).tag=if (returning) R.string.export_background_continue else R.string.export_background_ignore
        if (returning) shown.getButton(AlertDialog.BUTTON_NEGATIVE).tag=R.string.export_background_cancel
    }

    companion object {
        internal const val STATE_KEY="exportBackgroundGuidancePhase"
        internal const val IGNORE_KEY="permanentlyIgnore"
    }
}
