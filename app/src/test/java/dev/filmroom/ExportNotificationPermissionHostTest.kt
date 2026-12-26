package dev.filmroom

import android.Manifest
import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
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
    @Test fun anExplicitTapAloneRequestsPermissionAndIsNotRepeated(){
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use {
            shadowOf(c.get().application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            c.get().getSharedPreferences("export-notification-ui",0).edit().clear().commit()
            val row=requireNotNull(prompt.row())
            assertNull(shadowOf(c.get()).lastRequestedPermission)
            row.performClick()
            assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS),shadowOf(c.get()).lastRequestedPermission.requestedPermissions)
            assertNull(prompt.row())
        }
    }
    @Test @Config(sdk=[29]) fun olderAndroidContinuesWithoutPermissionDialog(){
        val c=Robolectric.buildActivity(ComponentActivity::class.java)
        val prompt=ExportNotificationPermission(c.get())
        c.setup().use { assertNull(prompt.row()) }
    }
}
