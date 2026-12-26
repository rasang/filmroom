package dev.filmroom

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import dev.filmroom.export.ExportService
import dev.filmroom.ui.ExportNotificationPermission
import dev.filmroom.ui.ExportBackgroundGuidance
import dev.filmroom.ui.ExportBackgroundStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class ExportNotificationPermissionHostTest {
    @Test fun optionalPermissionIsInlineAndContinuingDoesNotRequestIt(){
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use {
            val host=c.get()
            shadowOf(host.application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            host.getSharedPreferences("export-notification-ui",0).edit().clear().commit()
            host.getSharedPreferences("export-background-guidance",0).edit().clear().commit()
            var continued=0
            val guidance=ExportBackgroundGuidance(host,{ExportBackgroundStatus.UNKNOWN},{false},{continued++})
            guidance.optionalNotifications=prompt
            guidance.offer()
            val dialog=ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(dialog.window!!.decorView.findViewWithTag<View>("export-notifications"))
            assertNull(shadowOf(host).lastRequestedPermission)
            assertNull(guidance.optionsNotification())
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(1,continued)
            assertNull(shadowOf(host).lastRequestedPermission)
            assertFalse(dialog.isShowing)
            guidance.finish()
            assertNotNull(guidance.optionsNotification())
        }
    }
    @Test fun onlyExplicitTapsRequestPermissionAndDenialKeepsTheActionAvailable(){
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use {
            shadowOf(c.get().application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            c.get().getSharedPreferences("export-notification-ui",0).edit().clear().commit()
            val row=requireNotNull(prompt.row())
            assertNull(shadowOf(c.get()).lastRequestedPermission)
            row.performClick()
            val request=shadowOf(c.get()).lastRequestedPermission
            assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS),request.requestedPermissions)
            // The first tap launches Android's permission controller.
            assertEquals(request.requestCode,shadowOf(c.get()).nextStartedActivityForResult.requestCode)
            assertNull(prompt.row())
            assertFalse(row.isEnabled)
            row.performClick()
            assertSame(request,shadowOf(c.get()).lastRequestedPermission)
            c.get().onRequestPermissionsResult(request.requestCode,request.requestedPermissions,
                intArrayOf(PackageManager.PERMISSION_DENIED))
            assertTrue(row.isEnabled && row.isClickable)
            assertNotNull(prompt.row())
            assertNull(shadowOf(c.get()).nextStartedActivityForResult)
            assertSame(request,shadowOf(c.get()).lastRequestedPermission)
        }
    }
    @Test @Config(sdk=[29]) fun olderAndroidContinuesWithoutPermissionDialog(){
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use { assertNull(prompt.row()) }
    }

    @Test fun previouslyDeniedNotificationsCanStillBeEnabledAfterOptingOut() {
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use {
            val host=c.get()
            shadowOf(host.application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            host.getSharedPreferences("export-notification-ui",0).edit().putBoolean("offered",true).commit()
            host.getSharedPreferences("export-background-guidance",0).edit().clear().commit()
            var options:View?=null
            lateinit var guidance:ExportBackgroundGuidance
            guidance=ExportBackgroundGuidance(host,{ExportBackgroundStatus.RESTRICTED},{false},
                { options=guidance.optionsNotification() })
            guidance.optionalNotifications=prompt
            guidance.offer()
            val warning=ShadowAlertDialog.getLatestAlertDialog()
            warning.window!!.decorView.findViewWithTag<View>(R.string.export_background_always_ignore).performClick()
            assertFalse(warning.isShowing)
            val row=requireNotNull(options)
            assertNull(shadowOf(host).nextStartedActivityForResult)
            assertNull(shadowOf(host).lastRequestedPermission)
            row.performClick()
            val settings=shadowOf(host).nextStartedActivityForResult.intent
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS,settings.action)
            assertEquals(host.packageName,settings.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            assertNull(shadowOf(host).lastRequestedPermission)
            shadowOf(host).receiveResult(settings, Activity.RESULT_CANCELED, Intent())
            assertTrue(row.isEnabled)
            row.performClick()
            val retry=shadowOf(host).nextStartedActivityForResult.intent
            shadowOf(host.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(host).receiveResult(retry,Activity.RESULT_OK,Intent())
            assertFalse(row.isEnabled)
            assertNull(prompt.row())
        }
    }

    @Test fun enabledNotificationsDoNotLeaveAnActionAfterOptingOut() {
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use {
            val host=c.get()
            host.getSharedPreferences("export-background-guidance",0).edit().clear().commit()
            shadowOf(host.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            var continued=0
            val guidance=ExportBackgroundGuidance(host,{ExportBackgroundStatus.UNKNOWN},{false},{continued++})
            guidance.optionalNotifications=prompt
            guidance.offer()
            val warning=ShadowAlertDialog.getLatestAlertDialog()
            assertNull(warning.window!!.decorView.findViewWithTag<View>("export-notifications"))
            warning.window!!.decorView.findViewWithTag<View>(R.string.export_background_always_ignore).performClick()
            assertEquals(1,continued)
            assertNull(guidance.optionsNotification())
            assertNull(shadowOf(host).lastRequestedPermission)
        }
    }

    @Test @Config(sdk=[29]) fun disabledAppAndExportChannelOpenTheirOwnSettingsWithoutAPermissionRequest() {
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use {
            val host=c.get()
            val manager=host.getSystemService(NotificationManager::class.java)
            shadowOf(manager).setNotificationsEnabled(false)
            requireNotNull(prompt.row()).performClick()
            val settings=shadowOf(host).nextStartedActivityForResult.intent
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS,settings.action)
            shadowOf(manager).setNotificationsEnabled(true)
            shadowOf(host).receiveResult(settings,Activity.RESULT_OK,Intent())
            assertNull(prompt.row())
            manager.createNotificationChannel(NotificationChannel(ExportService.CHANNEL, "Export", NotificationManager.IMPORTANCE_NONE))
            requireNotNull(prompt.row()).performClick()
            val channel=shadowOf(host).nextStartedActivityForResult.intent
            assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,channel.action)
            assertEquals(ExportService.CHANNEL,channel.getStringExtra(Settings.EXTRA_CHANNEL_ID))
            assertNull(shadowOf(host).lastRequestedPermission)
        }
    }
}
