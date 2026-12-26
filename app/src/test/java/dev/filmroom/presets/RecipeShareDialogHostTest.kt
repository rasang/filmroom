package dev.filmroom.presets

import android.content.Intent
import android.app.Application
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.os.Looper
import androidx.activity.ComponentActivity
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class,qualifiers="w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecipeShareDialogHostTest {
    @org.junit.Before fun reset() {
        val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (field.get(null) as MutableMap<*, *>).clear()
        L10n.choose(RuntimeEnvironment.getApplication(), "zh")
    }

    private fun await(done: () -> Boolean) {
        repeat(2000) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (done()) return
            Thread.sleep(5)
        }
        fail("Timed out preparing recipe share")
    }

    @Test(timeout = 60000) fun directChooserPostersDecodeDefaultAndFull89FieldRecipes() {
        for (index in listOf(0, 6)) {
            val (name, parameters) = PresetQrCompactHostTest().samples()[index]
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
                val activity = host.get()
                activity.setTheme(R.style.AppTheme)
                val item = SavedPresetStore.Preset("fixture-$index", name, 0, SavedPresetStore.snapshot(parameters))
                val job = activity.lifecycleScope.launch {
                    assertTrue(PresetQrShareDialog(activity).show(item) { true })
                }
                await { job.isCompleted }
                assertFalse(job.isCancelled)
                assertNull(ShadowAlertDialog.getLatestAlertDialog())
                val chooser = shadowOf(activity).nextStartedActivity
                assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
                assertEquals(Intent.ACTION_SEND, send.action)
                val uri = send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!
                assertEquals("image/png", send.type)
                assertEquals("${activity.packageName}.presetqr", uri.authority)
                assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                assertEquals(uri, send.clipData!!.getItemAt(0).uri)
                assertEquals(PresetQrCodec.Draft(name, parameters), PresetQrCodec.decode(PresetQrImage.read(activity, uri)))
                assertNull(shadowOf(activity).nextStartedActivity)
            }
        }
    }

    @Test(timeout = 30000) fun cancelledRenderRecyclesBitmapAndDoesNotLaunch() = interruptedShare(cancel = true)

    @Test(timeout = 30000) fun inactiveRenderRecyclesBitmapAndDoesNotLaunch() = interruptedShare(cancel = false)

    private fun interruptedShare(cancel: Boolean) {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { host ->
            val activity = host.get()
            activity.setTheme(R.style.AppTheme)
            val created = CountDownLatch(1)
            val release = CountDownLatch(1)
            val produced = AtomicReference<Bitmap>()
            val presenter = PresetQrShareDialog(activity) { context, payload ->
                PresetQrImage.render(context, payload).also {
                    produced.set(it)
                    created.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            val item = SavedPresetStore.Preset("fixture", "Recipe", 0,
                SavedPresetStore.snapshot(dev.filmroom.model.EditorState()))
            val job = activity.lifecycleScope.launch { assertFalse(presenter.show(item) { true }) }
            try {
                await { created.count == 0L }
                if (cancel) job.cancel() else host.pause().stop()
            } finally { release.countDown() }
            await { job.isCompleted }
            assertEquals(cancel, job.isCancelled)
            assertTrue(produced.get().isRecycled)
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test fun scannerAloneIsPortraitInPhoneAndLargeWindowManifest() {
        val app=RuntimeEnvironment.getApplication()
        for(qualifiers in listOf("w360dp-h780dp-mdpi","w600dp-h840dp-mdpi")) {
            RuntimeEnvironment.setQualifiers(qualifiers)
            val scan=app.packageManager.getActivityInfo(ComponentName(app,"com.journeyapps.barcodescanner.CaptureActivity"),0)
            val importer=app.packageManager.getActivityInfo(ComponentName(app,PresetQrActivity::class.java),0)
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,scan.screenOrientation)
            assertNotEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,importer.screenOrientation)
        }
    }
}
