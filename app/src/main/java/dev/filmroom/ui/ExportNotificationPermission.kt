package dev.filmroom.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import java.lang.ref.WeakReference

/** The permission request is always initiated by the inline action, never by opening the queue. */
class ExportNotificationPermission(private val activity:ComponentActivity) {
    private val preferences by lazy { activity.getSharedPreferences("export-notification-ui",0) }
    private var action: WeakReference<TextView>? = null
    private val launcher=activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        action?.get()?.apply {
            text = L10n.text(if (granted) R.string.flow_notify_on else R.string.flow_notify_off)
            setTextColor(FilmroomPalette.muted)
        }
        action = null
    }

    internal fun row(): View? {
        if (Build.VERSION.SDK_INT<33 || activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED ||
            preferences.getBoolean("offered",false)) return null
        val ui = ExportPanelViews(activity)
        val status = ui.label(L10n.text(R.string.flow_notify_enable),14f,ui.accent)
        return LinearLayout(activity).apply {
            tag = "export-notifications"
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0,ui.dp(12),0,ui.dp(12))
            minimumHeight = ui.dp(55)
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_flow_bell)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },LinearLayout.LayoutParams(ui.dp(18),ui.dp(18)).apply { marginEnd=ui.dp(10) })
            addView(ui.column().apply {
                addView(ui.label(L10n.text(R.string.flow_notify)))
                addView(ui.label(L10n.text(R.string.flow_notify_optional),12f,ui.muted).apply { setPadding(0,ui.dp(4),0,0) })
            }, LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd=ui.dp(9) })
            addView(status)
            isFocusable=true
            setOnClickListener { target ->
                if (!target.isEnabled || action?.get()!=null) return@setOnClickListener
                target.haptic()
                target.isEnabled=false
                preferences.edit().putBoolean("offered",true).apply()
                action=WeakReference(status)
                try {
                    launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } catch (_: RuntimeException) {
                    action=null
                    status.text=L10n.text(R.string.flow_notify_off)
                    status.setTextColor(ui.muted)
                }
            }
        }
    }
}
