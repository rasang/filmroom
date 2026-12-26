package dev.filmroom.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import dev.filmroom.R
import dev.filmroom.export.ExportService
import dev.filmroom.i18n.L10n
import java.lang.ref.WeakReference

/** The permission request is always initiated by the inline action, never by opening the queue. */
class ExportNotificationPermission(private val activity:ComponentActivity) {
    private val preferences by lazy { activity.getSharedPreferences("export-notification-ui",0) }
    private var action: WeakReference<TextView>? = null
    private val launcher=activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    private val settings=activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }

    private enum class Route { REQUEST, APP, CHANNEL }

    private fun route(): Route? {
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // A previous request is not a grant. When Android cannot prompt again,
            // leave an explicit route to the app's notification settings.
            return if (!preferences.getBoolean("offered", false) ||
                activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))
                Route.REQUEST else Route.APP
        }
        val manager = activity.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return Route.APP
        if (manager.getNotificationChannel(ExportService.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
            return Route.CHANNEL
        return null
    }

    private fun refresh() {
        val status = action?.get()
        action = null
        if (status == null) return
        val enabled = route() == null
        status.text = L10n.text(if (enabled) R.string.flow_notify_on else R.string.flow_notify_enable)
        status.setTextColor(if (enabled) FilmroomPalette.muted else FilmroomPalette.accent)
        (status.parent as? View)?.isEnabled = !enabled
    }

    private fun openSettings(channel: Boolean) {
        val intent = Intent(if (channel) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        if (channel) intent.putExtra(Settings.EXTRA_CHANNEL_ID, ExportService.CHANNEL)
        try {
            settings.launch(intent)
        } catch (_: RuntimeException) {
            settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
        }
    }

    internal fun row(): View? {
        if (action?.get() != null || route() == null) return null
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
                action=WeakReference(status)
                try {
                    when (route()) {
                        Route.REQUEST -> {
                            preferences.edit().putBoolean("offered",true).apply()
                            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        Route.APP -> openSettings(channel = false)
                        Route.CHANNEL -> openSettings(channel = true)
                        null -> refresh()
                    }
                } catch (_: RuntimeException) {
                    action=null
                    target.isEnabled=true
                    status.text=L10n.text(R.string.flow_notify_off)
                }
            }
        }
    }
}
