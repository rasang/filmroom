package dev.filmroom.backup

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import dev.filmroom.SettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29])
class BackupSettingsUiHostTest {
    private fun all(v:View):List<View> = listOf(v)+(if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))}else emptyList())
    private fun enter(activity: SettingsActivity): View {
        val main=activity.findViewById<ViewGroup>(android.R.id.content)
        assertTrue(all(main).none { it.tag=="backup-export" || it.tag=="backup-import" })
        assertTrue(all(main).single { it.tag=="settings-backup-open" }.performClick())
        val dialog=ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        return requireNotNull(dialog.window).decorView
    }
    private fun button(panel:View,tag:String)=all(panel).single { it.tag==tag } as Button
    @Test fun exportUsesCreateDocumentWithoutBroadStorageAccess() {
        Robolectric.buildActivity(SettingsActivity::class.java).setup().use { controller ->
            val activity=controller.get()
            button(enter(activity),"backup-export").performClick()
            val intent=shadowOf(activity).nextStartedActivity
            assertEquals(Intent.ACTION_CREATE_DOCUMENT,intent.action)
            assertEquals("application/zip",intent.type)
            assertTrue(intent.getStringExtra(Intent.EXTRA_TITLE)!!.startsWith("Filmroom-backup-"))
            assertNull(intent.data)
        }
    }
    @Test fun restoreShowsPreviewAndCancelDoesNotWrite() {
        Robolectric.buildActivity(SettingsActivity::class.java).setup().use { controller ->
            val activity=controller.get()
            enter(activity)
            val prefs=activity.getSharedPreferences("editor-preferences",0)
            prefs.edit().putBoolean("reset-on-import",false).commit()
            val model=androidx.lifecycle.ViewModelProvider(activity)[AppBackupViewModel::class.java]
            val field=AppBackupViewModel::class.java.getDeclaredField("mutable").apply{isAccessible=true}
            @Suppress("UNCHECKED_CAST")
            val state=field.get(model) as kotlinx.coroutines.flow.MutableStateFlow<AppBackupViewModel.State>
            state.value=AppBackupViewModel.State.Preview(AppBackupCodec.Document(
                org.json.JSONObject().put("resetOnImport",true),emptyList(),org.json.JSONArray()))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val dialog=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(dialog)
            val labels=all(requireNotNull(dialog.window).decorView).filterIsInstance<android.widget.TextView>()
            val expected=listOf(
                activity.getString(dev.filmroom.R.string.review_restore_settings,1),
                activity.getString(dev.filmroom.R.string.review_restore_warn),
                activity.getString(dev.filmroom.R.string.review_restore_recipes,0),
                activity.getString(dev.filmroom.R.string.review_restore_same),
                activity.getString(dev.filmroom.R.string.review_restore_history,0),
                activity.getString(dev.filmroom.R.string.review_restore_skip),
                activity.getString(dev.filmroom.R.string.review_restore_grant)
            )
            assertEquals(expected,labels.map{it.text.toString()}.filter{it in expected})
            assertEquals(dev.filmroom.ui.FilmroomPalette.accent,labels.single { it.text.toString()==expected[1] }.currentTextColor)
            assertFalse(prefs.getBoolean("reset-on-import",true))
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(prefs.getBoolean("reset-on-import",true))
            assertEquals(AppBackupViewModel.State.Idle,model.state.value)
        }
    }
    @Test fun importUsesSystemOpenDocument() {
        Robolectric.buildActivity(SettingsActivity::class.java).setup().use { controller ->
            val activity=controller.get()
            button(enter(activity),"backup-import").performClick()
            val intent=shadowOf(activity).nextStartedActivity
            assertEquals(Intent.ACTION_OPEN_DOCUMENT,intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
            assertNull(intent.data)
        }
    }

    @Test fun pendingPickerRejectsRepeatedAndOppositeActionClicks() {
        for (tag in listOf("backup-export", "backup-import")) {
            Robolectric.buildActivity(SettingsActivity::class.java).setup().use { host ->
                val activity = host.get()
                val panel=enter(activity)
                button(panel, tag).performClick()
                val first = shadowOf(activity).nextStartedActivityForResult
                assertNotNull(first)
                assertFalse(button(panel, "backup-export").isEnabled)
                assertFalse(button(panel, "backup-import").isEnabled)
                // performClick also exercises the listener's explicit guard, not just touch disabling.
                button(panel, "backup-export").performClick()
                button(panel, "backup-import").performClick()
                assertNull(shadowOf(activity).nextStartedActivityForResult)
                assertEquals(AppBackupViewModel.State.Idle,
                    androidx.lifecycle.ViewModelProvider(activity)[AppBackupViewModel::class.java].state.value)
            }
        }
    }

    @Test fun cancelledPickerReenablesBothActionsAndAllowsAnotherLaunch() {
        for (tag in listOf("backup-export", "backup-import")) {
            Robolectric.buildActivity(SettingsActivity::class.java).setup().use { host ->
                val activity = host.get()
                val panel=enter(activity)
                button(panel, tag).performClick()
                val first = shadowOf(activity).nextStartedActivityForResult
                activity.activityResultRegistry.dispatchResult(first.requestCode, android.app.Activity.RESULT_CANCELED, null)
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertTrue(button(panel, "backup-export").isEnabled)
                assertTrue(button(panel, "backup-import").isEnabled)
                assertEquals(AppBackupViewModel.State.Idle,
                    androidx.lifecycle.ViewModelProvider(activity)[AppBackupViewModel::class.java].state.value)
                button(panel, tag).performClick()
                assertNotNull(shadowOf(activity).nextStartedActivityForResult)
            }
        }
    }

    @Test fun recreationKeepsPickerPendingUntilItsCancelledResult() {
        for (tag in listOf("backup-export", "backup-import")) {
            Robolectric.buildActivity(SettingsActivity::class.java).setup().use { host ->
                button(enter(host.get()), tag).performClick()
                val first = shadowOf(host.get()).nextStartedActivityForResult
                host.recreate()
                val restored = host.get()
                shadowOf(android.os.Looper.getMainLooper()).idle()
                val reopened = ShadowAlertDialog.getLatestAlertDialog()
                assertTrue(reopened.isShowing)
                val panel=requireNotNull(reopened.window).decorView
                assertFalse(button(panel, "backup-export").isEnabled)
                assertFalse(button(panel, "backup-import").isEnabled)
                button(panel, tag).performClick()
                assertNull(shadowOf(restored).nextStartedActivityForResult)
                restored.activityResultRegistry.dispatchResult(first.requestCode, android.app.Activity.RESULT_CANCELED, null)
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertTrue(button(panel, "backup-export").isEnabled)
                assertTrue(button(panel, "backup-import").isEnabled)
                button(panel, tag).performClick()
                assertNotNull(shadowOf(restored).nextStartedActivityForResult)
            }
        }
    }

    @Test fun launchFailureReleasesPendingWithoutStartingBackupWork() {
        Robolectric.buildActivity(SettingsActivity::class.java).setup().use { host ->
            val activity = host.get()
            val panel=enter(activity)
            val ui = SettingsActivity::class.java.getDeclaredField("backupUi").apply { isAccessible = true }
                .get(activity) as BackupSettingsUi
            ui.launchPicker {
                assertFalse(button(panel, "backup-export").isEnabled)
                assertFalse(button(panel, "backup-import").isEnabled)
                throw android.content.ActivityNotFoundException("test picker unavailable")
            }
            assertTrue(button(panel, "backup-export").isEnabled)
            assertTrue(button(panel, "backup-import").isEnabled)
            assertEquals(AppBackupViewModel.State.Idle,
                androidx.lifecycle.ViewModelProvider(activity)[AppBackupViewModel::class.java].state.value)
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                .getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
            button(panel, "backup-import").performClick()
            assertNotNull(shadowOf(activity).nextStartedActivityForResult)
        }
    }
}
