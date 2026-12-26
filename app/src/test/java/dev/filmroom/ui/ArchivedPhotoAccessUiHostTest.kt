package dev.filmroom.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import dev.filmroom.R
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowContentResolver
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class ArchivedPhotoAccessUiHostTest {
    internal class Host:ComponentActivity() {
        lateinit var access:ArchivedPhotoAccessUi
        var linked=0
        var permissionResults=0
        val destination=CompletableDeferred<String?>()
        var requestedId:String?=null
        override fun onCreate(state:Bundle?) {
            setTheme(dev.filmroom.R.style.AppTheme)
            super.onCreate(state)
            access=ArchivedPhotoAccessUi(this,{_,_->permissionResults++},{_,_->linked++;true},
                destination={ id -> requestedId=id; destination.await() })
        }
    }
    private class PhotoProvider:ContentProvider() {
        override fun onCreate()=true
        override fun getType(uri:Uri)="image/jpeg"
        override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf("selected.jpg")) }
        override fun insert(uri:Uri,values:ContentValues?):Uri?=error("unexpected insert")
        override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?)=error("unexpected update")
        override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?)=error("unexpected delete")
    }
    private fun selectPhoto(a:Host,id:String):Uri {
        ShadowContentResolver.registerProviderInternal("archive-photos",PhotoProvider())
        a.access.offer(id)
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val request=shadowOf(a).nextStartedActivityForResult
        val uri=Uri.parse("content://archive-photos/document/selected")
        a.activityResultRegistry.dispatchResult(request.requestCode,Activity.RESULT_OK,Intent().setData(uri))
        return uri
    }
    private fun awaitPhoto():AlertDialog {
        val loop=shadowOf(Looper.getMainLooper())
        repeat(150) {
            loop.idle()
            val dialog=ShadowAlertDialog.getLatestAlertDialog()
            if(dialog.isShowing && dialog.window!!.decorView.findViewWithText("selected.jpg")) return dialog
            Thread.sleep(10)
        }
        error("Selected image metadata never appeared")
    }
    private fun android.view.View.findViewWithText(label:String):Boolean =
        (this is TextView && text.toString()==label) ||
            (this is android.view.ViewGroup && (0 until childCount).any { getChildAt(it).findViewWithText(label) })
    private fun AlertDialog.summary()=window!!.decorView.findViewWithTag<TextView>("archive-destination").text.toString()

    @Test fun rotationWaitsForTheSameArchiveRecordBeforeEnablingConfirmation() {
        Robolectric.buildActivity(Host::class.java).setup().use { host ->
            val id=UUID.randomUUID().toString()
            val a=host.get()
            a.destination.complete("Portra 160")
            val uri=selectPhoto(a,id)
            val first=awaitPhoto()
            assertEquals("Portra 160",first.summary())
            assertTrue(first.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
            host.recreate()
            val restored=host.get()
            val dialog=awaitPhoto()
            assertNotSame(first,dialog)
            assertEquals(id,restored.requestedId)
            val confirm=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            assertFalse(confirm.isEnabled)
            restored.destination.complete("Portra 160")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Portra 160",dialog.summary())
            assertTrue(confirm.isEnabled)
            assertEquals(0,restored.linked)
            assertTrue(restored.contentResolver.persistedUriPermissions.none { it.uri==uri })
            confirm.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1,restored.linked)
        }
    }
    @Test fun missingOrUnreadableRecordCannotBeLinkedEvenWithAValidSelection() {
        for(failed in listOf(false,true)) {
            Robolectric.buildActivity(Host::class.java).setup().use { host ->
                val a=host.get()
                if(failed) a.destination.completeExceptionally(java.io.IOException("archive unavailable"))
                else a.destination.complete(null)
                val uri=selectPhoto(a,UUID.randomUUID().toString())
                val dialog=awaitPhoto()
                assertEquals(a.getString(R.string.flow_load_error),dialog.summary())
                assertFalse(dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
                dialog.cancel()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(a.access.busy)
                assertEquals(0,a.linked)
                assertTrue(a.contentResolver.persistedUriPermissions.none { it.uri==uri })
            }
        }
    }
    @Test fun permissionStatesDistinguishFullPartialAndDenied() {
        val app=ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertEquals(ArchivedPhotoAccessUi.Access.DENIED,ArchivedPhotoAccessUi.currentAccess(app))
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertEquals(ArchivedPhotoAccessUi.Access.PARTIAL,ArchivedPhotoAccessUi.currentAccess(app))
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertEquals(ArchivedPhotoAccessUi.Access.GRANTED,ArchivedPhotoAccessUi.currentAccess(app))
        assertArrayEquals(arrayOf(Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED),ArchivedPhotoAccessUi.requestedPermissions())
    }
    @Test @Config(sdk=[31]) fun olderAndroidRequestsOnlyReadExternalStorage() {
        assertArrayEquals(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),ArchivedPhotoAccessUi.requestedPermissions())
    }
    @Test fun noPromptOnConstructionAndRepeatedOfferDoesNotLaunchAnythingUntilChoice() {
        Robolectric.buildActivity(Host::class.java).setup().use { host ->
            val a=host.get()
            assertFalse(a.access.busy);assertNull(shadowOf(a).lastRequestedPermission)
            a.access.offer("../invalid");assertFalse(a.access.busy)
            a.access.offer(UUID.randomUUID().toString())
            val dialog=ShadowAlertDialog.getLatestAlertDialog()
            a.access.offer(UUID.randomUUID().toString())
            assertSame(dialog,ShadowAlertDialog.getLatestAlertDialog())
            assertNull(shadowOf(a).nextStartedActivity);assertNull(shadowOf(a).lastRequestedPermission)
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick();shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(a.access.busy);assertEquals(0,a.linked);assertEquals(0,a.permissionResults)
        }
    }
    @Test fun pickedImageNeedsConfirmationAndCancelDoesNotKeepGrantOrLink() {
        Robolectric.buildActivity(Host::class.java).setup().use { host ->
            val a=host.get();a.access.offer(UUID.randomUUID().toString())
            ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick();shadowOf(android.os.Looper.getMainLooper()).idle()
            val request=shadowOf(a).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT,request.intent.action)
            val uri=Uri.parse("content://photos/document/selected-image")
            a.activityResultRegistry.dispatchResult(request.requestCode,Activity.RESULT_OK,Intent().setData(uri))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(0,a.linked)
            assertTrue(a.contentResolver.persistedUriPermissions.none{it.uri==uri})
            ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick();shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(a.access.busy);assertEquals(0,a.linked)
            assertTrue(a.contentResolver.persistedUriPermissions.none{it.uri==uri})
        }
    }
    @Test fun pickerCancellationAfterRotationClearsPendingWithoutReplaying() {
        Robolectric.buildActivity(Host::class.java).setup().use { host ->
            val a=host.get();a.access.offer(UUID.randomUUID().toString())
            ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_NEUTRAL).performClick();shadowOf(android.os.Looper.getMainLooper()).idle()
            val request=shadowOf(a).nextStartedActivityForResult
            shadowOf(a).nextStartedActivity // drain the original launch from the separate started-activity queue
            host.recreate()
            val restored=host.get()
            assertTrue(restored.access.busy)
            assertNull(shadowOf(restored).nextStartedActivity)
            restored.activityResultRegistry.dispatchResult(request.requestCode,Activity.RESULT_CANCELED,null)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(restored.access.busy);assertEquals(0,restored.linked)
        }
    }
}
