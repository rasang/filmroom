package dev.filmroom

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import dev.filmroom.i18n.L10n
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

/** The actual import chooser label changes; document-picker contract stays unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class ImportDescriptionHostTest {
    @Test fun fourLocalesShowPhotoRawDescriptionAndKeepDocumentPickerMimeContract() {
        val app=RuntimeEnvironment.getApplication()
        val expected=mapOf("zh" to "从文件选择照片/RAW","en" to "Choose a photo/RAW from files",
            "ja" to "ファイルから写真／RAWを選択","ko" to "파일에서 사진/RAW 선택")
        try { for((tag,label) in expected) {
            resetAndroidViewModelFactoryForHostTest();L10n.choose(app,tag)
            app.getSharedPreferences("local-session",0).edit().clear().commit()
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity=controller.get();val model=ViewModelProvider(activity)[EditorViewModel::class.java]
                val operation=EditorViewModel::class.java.getDeclaredField("operationJob").apply{isAccessible=true}
                val deadline=System.nanoTime()+10_000_000_000L
                while((operation.get(model) as? Job)?.isCompleted==false && System.nanoTime()<deadline) {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10));Thread.sleep(5)
                }
                assertTrue(model.state.value.startupReady);assertNull(model.state.value.busy)
                MainActivity::class.java.getDeclaredMethod("importDialog").apply{isAccessible=true}.invoke(activity)
                val dialog=ShadowAlertDialog.getLatestAlertDialog()
                assertTrue(dialog.isShowing)
                val root=dialog.window!!.decorView
                val file=root.findViewWithTag<android.widget.TextView>("import-file")
                val album=root.findViewWithTag<android.widget.TextView>("import-album")
                val info=root.findViewWithTag<android.view.View>("import-location-info")
                val details=root.findViewWithTag<android.view.View>("import-location-details")
                assertEquals(label,file.text.toString().substringBefore('\n'))
                assertEquals(L10n.text(R.string.text_543b8fb9aa67),album.text)
                assertSame(file.parent,info.parent)
                assertEquals(android.view.View.GONE,details.visibility)
                info.performClick()
                assertEquals(android.view.View.VISIBLE,details.visibility)
                assertTrue(dialog.isShowing)
                val permission=app.getSharedPreferences("photo-location-permission",0)
                val original=permission.getBoolean("asked",false)
                permission.edit().putBoolean("asked",true).commit()
                try { file.performClick() } finally { permission.edit().putBoolean("asked",original).commit() }
                val intent=shadowOf(activity).nextStartedActivity
                assertEquals(Intent.ACTION_OPEN_DOCUMENT,intent.action)
                assertArrayEquals(arrayOf("image/*","application/octet-stream"),intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
                assertNull(model.state.value.photo)
            }
        }}finally{L10n.choose(app,"zh")}
    }
}
