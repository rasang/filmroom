package dev.filmroom.presets

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.Result
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.camera.CameraInstance
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import dev.filmroom.model.EditorState
import dev.filmroom.resetAndroidViewModelFactoryForHostTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],application=Application::class,qualifiers="w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecipeScannerHostTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        resetAndroidViewModelFactoryForHostTest()
        L10n.choose(app, "zh")
    }

    private fun all(v:View):List<View> = listOf(v)+if(v is ViewGroup)(0 until v.childCount).flatMap{all(v.getChildAt(it))} else emptyList()
    private fun album(a: RecipeScannerActivity) =
        all(a.findViewById<ViewGroup>(android.R.id.content)).single { it.tag == "recipe-camera-album" } as Button

    private fun await(description: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            if (done()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        fail("Timed out waiting for $description")
    }

    private fun qrPng(payload: String): ByteArray {
        val bitmap = PresetQrImage.render(app, payload)
        return try {
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun pickImage(a: RecipeScannerActivity, path: String, bytes: ByteArray) {
        val uri = Uri.parse("content://fixture/$path.png")
        shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())
        val button = album(a)
        assertTrue(button.isEnabled)
        button.performClick()
        val launch = checkNotNull(shadowOf(a).nextStartedActivityForResult)
        assertEquals("image/*", launch.intent.type)
        assertTrue(a.activityResultRegistry.dispatchResult(launch.requestCode, Activity.RESULT_OK, Intent().setData(uri)))
    }

    private fun assertAlbumSuccess(a: RecipeScannerActivity, token: Long) {
        val before = SavedPresetStore(app).list()
        val payload = PresetQrCodec.encode("暮色海岸", EditorState(brightness = .35f))
        pickImage(a, "recipe", qrPng(payload))
        await("validated album result") { a.isFinishing }
        assertEquals(Activity.RESULT_OK, shadowOf(a).resultCode)
        val result = checkNotNull(shadowOf(a).resultIntent)
        assertNull(result.data)
        assertNull(result.clipData)
        assertEquals(0, result.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(payload, result.getStringExtra(RecipeScannerActivity.EXTRA_QR_TEXT))
        assertTrue(result.getBooleanExtra(RecipeScannerActivity.EXTRA_FROM_ALBUM, false))
        assertEquals(token, result.getLongExtra(RecipeScannerActivity.EXTRA_CORRELATION, 0))
        assertEquals(before, SavedPresetStore(app).list())
    }

    private fun assertAlbumFailure(a: RecipeScannerActivity) {
        val root = a.findViewById<ViewGroup>(android.R.id.content)
        await("album error on the camera-unavailable sheet") {
            val panel = root.findViewWithTag<View>("recipe-camera-sheet")
            val title = panel?.findViewWithTag<TextView>("recipe-camera-status")
            title?.text?.toString() == L10n.text(R.string.recipe_qr_invalid_short) && album(a).isEnabled
        }
        assertFalse(a.isFinishing)
        assertFalse(all(root).single { it.tag == "recipe-camera-preview" }.isShown)
        assertNull(shadowOf(a).nextStartedActivityForResult)
    }

    private fun denyCamera(a:RecipeScannerActivity) {
        val request=shadowOf(a).nextStartedActivityForResult
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS",request.intent.action)
        a.activityResultRegistry.dispatchResult(request.requestCode,Activity.RESULT_OK,android.content.Intent()
            .putExtra("androidx.activity.result.contract.extra.PERMISSIONS",arrayOf(android.Manifest.permission.CAMERA))
            .putExtra("androidx.activity.result.contract.extra.PERMISSION_GRANT_RESULTS",intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED)))
        shadowOf(Looper.getMainLooper()).idle()
    }
    @Test fun deniedCameraStillOffersAlbumAndCancelResumesWithNoSecondPermissionPrompt() {
        Robolectric.buildActivity(RecipeScannerActivity::class.java).setup().use { host ->
            val a=host.get()
            val root=a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            assertFalse(all(root).any { it.tag=="recipe-camera-status" || it.tag=="recipe-camera-album" || it.tag=="recipe-camera-sheet" })
            denyCamera(a)
            root.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(780,View.MeasureSpec.EXACTLY));root.layout(0,0,360,780)
            val album=all(root).single{it.tag=="recipe-camera-album"} as Button
            val close = all(root).single { it.tag == "recipe-camera-close" }
            val panel = all(root).single { it.tag == "recipe-camera-sheet" }
            val message = all(panel).single { it.tag == "recipe-camera-status" } as TextView
            assertEquals(L10n.text(R.string.recipe_camera_off), message.text.toString())
            assertFalse(all(root).single { it.tag == "recipe-camera-preview" }.isShown)
            assertTrue(album.isEnabled);assertTrue(album.height>=48)
            assertSame(close.parent,album.parent);assertTrue(album.width>close.width)
            assertTrue(close.left<album.left)
            val bounds = Rect()
            panel.getDrawingRect(bounds)
            root.offsetDescendantRectToMyCoords(panel, bounds)
            assertTrue("Sheet should be at the bottom: $bounds", bounds.top > root.height / 2 &&
                bounds.bottom in (root.height * 9 / 10)..root.height)
            assertFalse(album.contentDescription.isNullOrBlank())
            val image=Bitmap.createBitmap(360,780,Bitmap.Config.ARGB_8888);root.draw(Canvas(image))
            val output=File("build/ui-host-renders/recipe-camera-denied.png");output.parentFile!!.mkdirs();output.outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)};image.recycle()
            album.performClick();assertFalse(album.isEnabled)
            val launch=shadowOf(a).nextStartedActivityForResult
            assertNotNull(launch)
            album.performClick();assertNull(shadowOf(a).nextStartedActivityForResult)
            a.activityResultRegistry.dispatchResult(launch.requestCode,Activity.RESULT_CANCELED,null)
            shadowOf(Looper.getMainLooper()).idle();assertTrue(album.isEnabled);assertFalse(a.isFinishing)
            host.pause().stop().start().resume();assertTrue(album.isEnabled)
            assertNull(shadowOf(a).nextStartedActivityForResult)
        }
    }
    @Test fun albumSelectionReturnsValidatedPayloadWithoutUriOrSave() {
        val token = RecipeCorrelation.next()
        val intent = Intent(app, RecipeScannerActivity::class.java)
            .putExtra(RecipeScannerActivity.EXTRA_CORRELATION, token)
        Robolectric.buildActivity(RecipeScannerActivity::class.java, intent).setup().use { host ->
            val a = host.get()
            denyCamera(a)
            assertAlbumSuccess(a, token)
        }
    }

    @Test fun badImageKeepsDeniedSheetAndAllowsPickingAValidRecipe() {
        val store = SavedPresetStore(app)
        val existing = store.save("Keep", EditorState(brightness = .2f))
        val token = RecipeCorrelation.next()
        val intent = Intent(app, RecipeScannerActivity::class.java)
            .putExtra(RecipeScannerActivity.EXTRA_CORRELATION, token)
        Robolectric.buildActivity(RecipeScannerActivity::class.java, intent).setup().use { host ->
            val a = host.get()
            denyCamera(a)
            pickImage(a, "broken", byteArrayOf(1, 2, 3))
            assertAlbumFailure(a)
            assertEquals(listOf(existing), store.list())
            assertAlbumSuccess(a, token)
        }
    }

    @Test fun readableQrWithInvalidRecipeStaysInScanner() {
        val before = SavedPresetStore(app).list()
        Robolectric.buildActivity(RecipeScannerActivity::class.java).setup().use { host ->
            val a = host.get()
            denyCamera(a)
            // Valid image and QR. Only the recipe payload is invalid.
            pickImage(a, "invalid-recipe", qrPng("FILMROOM:2:INVALID PAYLOAD"))
            assertAlbumFailure(a)
            assertEquals(before, SavedPresetStore(app).list())
        }
    }

    @Test fun recreationKeepsAnonymousTokenForScannerLaunchedWithoutExtra() {
        Robolectric.buildActivity(RecipeScannerActivity::class.java).setup().use { host ->
            val before = host.get(); denyCamera(before)
            val saved = android.os.Bundle()
            host.saveInstanceState(saved)
            val token = saved.getLong(RecipeScannerActivity.EXTRA_CORRELATION)
            assertTrue(token > 0)
            host.recreate()
            val restored = host.get()
            assertAlbumSuccess(restored, token)
        }
    }
    @Test fun recreationDoesNotLaunchAlbumTwice() {
        Robolectric.buildActivity(RecipeScannerActivity::class.java).setup().use { host ->
            val a=host.get();denyCamera(a);all(a.findViewById<ViewGroup>(android.R.id.content)).single{it.tag=="recipe-camera-album"}.performClick()
            assertNotNull(shadowOf(a).nextStartedActivityForResult)
            host.recreate()
            val restored=host.get();val album=all(restored.findViewById<ViewGroup>(android.R.id.content)).single{it.tag=="recipe-camera-album"}
            assertFalse(album.isEnabled);assertNull(shadowOf(restored).nextStartedActivityForResult)
        }
    }

    @Test fun cameraControlsTrackTheDecoderCropAndKeepActionsOutOfTheCode() {
        val insets = androidx.core.graphics.Insets.of(0, 32, 0, 24)
        for ((w, h) in listOf(390 to 844, 320 to 568, 800 to 960)) {
            for (language in L10n.supported) {
                L10n.choose(app, language)
                val calls = mutableListOf<String>()
                val view = RecipeScanControls(app, true,
                    { calls.add("close") }, { calls.add("pick") }, { calls.add("flash") }, { calls.add("retry") })
                fun layout() {
                    view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, w, h)
                }
                fun bounds(tag: String): Rect {
                    val child = view.findViewWithTag<View>("recipe-camera-$tag")
                    return Rect().also { child.getDrawingRect(it); view.offsetDescendantRectToMyCoords(child, it) }
                }
                view.updateInsets(insets)
                layout()
                val size = (w * .8f).toInt()
                val default = Rect((w-size)/2, (h-size)/2, (w+size)/2, (h+size)/2)
                val viewport = Rect(0, 0, w, h)
                val crop = view.fitFrame(default, viewport, viewport)
                assertTrue(viewport.contains(crop))
                assertEquals(crop.width(), crop.height())
                if (w == 390) assertEquals(default, crop)
                view.showFrame(crop)
                layout()
                val album = bounds("album")
                assertTrue(kotlin.math.abs(w/2 - album.centerX()) <= 1)
                assertTrue(album.bottom <= h - insets.bottom && album.height() >= 48)
                assertTrue(bounds("close").top >= insets.top)
                assertTrue(bounds("torch").bottom < crop.top)
                assertTrue(bounds("status").top >= crop.bottom)
                val image = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
                image.eraseColor(android.graphics.Color.WHITE)
                view.draw(Canvas(image))
                assertEquals(android.graphics.Color.WHITE, image.getPixel(crop.centerX(), crop.centerY()))
                assertNotEquals(android.graphics.Color.WHITE, image.getPixel(10, crop.centerY()))
                if (language == "zh" && w == 390) {
                    val output = File("build/ui-host-renders/recipe-camera-scan.png")
                    output.parentFile!!.mkdirs()
                    output.outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
                }
                image.recycle()
                val torch = view.findViewWithTag<View>("recipe-camera-torch")
                torch.performClick()
                view.setTorch(true)
                assertEquals(L10n.text(R.string.recipe_scan_light_off), torch.contentDescription.toString())
                view.render(R.string.recipe_qr_invalid_short, false, false)
                layout()
                assertTrue("Retry must not cover the code $language / $w", bounds("retry").top >= crop.bottom)
                assertTrue(bounds("retry").bottom < album.top)
                for (tag in listOf("retry", "album", "close"))
                    view.findViewWithTag<View>("recipe-camera-$tag").performClick()
                assertEquals(listOf("flash","retry","pick","close"), calls)
            }
        }
    }

    @Test fun noFlashDeviceAndPendingReadKeepOnlyAvailableActions() {
        val view = RecipeScanControls(app, false, {}, {}, {}, {})
        assertNotEquals(View.VISIBLE, view.findViewWithTag<View>("recipe-camera-torch").visibility)
        view.render(null, true, false)
        assertFalse(view.findViewWithTag<View>("recipe-camera-album").isEnabled)
        assertTrue(view.findViewWithTag<View>("recipe-camera-close").isEnabled)
        assertNotEquals(View.VISIBLE, view.findViewWithTag<View>("recipe-camera-retry").visibility)
    }

    @Test fun shortWideWindowKeepsDecoderAndActionsApart() {
        val view = RecipeScanControls(app, true, {}, {}, {}, {})
        val viewport = Rect(0, 0, 740, 320)
        view.updateInsets(androidx.core.graphics.Insets.of(0, 24, 0, 48))
        view.render(R.string.recipe_qr_invalid_short, false, false)
        view.measure(View.MeasureSpec.makeMeasureSpec(740, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY))
        val frame = view.fitFrame(Rect(32, 32, 708, 288), viewport, viewport)
        view.showFrame(frame)
        view.layout(0, 0, 740, 320)
        assertTrue(frame.width() >= 220)
        assertEquals(frame.width(), frame.height())
        for (tag in listOf("close", "retry", "album", "torch", "status")) {
            val child = view.findViewWithTag<View>("recipe-camera-$tag")
            val bounds = Rect()
            child.getDrawingRect(bounds)
            view.offsetDescendantRectToMyCoords(child, bounds)
            assertTrue("$tag $bounds outside $frame", bounds.left >= frame.right)
            assertTrue(bounds.top >= 24 && bounds.bottom <= 272)
        }
    }

    /** Leave the activity, decoder callback and the IO path real. No physical lens is opened. */
    @Implements(value = CameraInstance::class, isInAndroidSdk = false)
    class TestLens {
        @Implementation fun open() = Unit
        @Implementation fun configureCamera() = Unit
        @Implementation fun setTorch(enabled: Boolean) { light = enabled }
        @Implementation fun close() = Unit
        companion object { var light = false }
    }

    @Test
    @Config(shadows = [TestLens::class], instrumentedPackages = ["com.journeyapps.barcodescanner.camera"])
    fun badCameraCodeRequiresRetryAndAlbumCancelPreservesLight() {
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
        shadowOf(app.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_FLASH, true)
        Robolectric.buildActivity(RecipeScannerActivity::class.java).setup().use { host ->
            val a = host.get()
            val root = a.findViewById<ViewGroup>(android.R.id.content)
            val camera = root.findViewWithTag<BarcodeView>("recipe-camera-preview")
            fun report(text: String) {
                val callback = ReflectionHelpers.getField<BarcodeCallback>(camera, "callback")
                callback.barcodeResult(BarcodeResult(Result(text, null, null, BarcodeFormat.QR_CODE), null))
                camera.stopDecoding() // mirrors ZXing after a single-shot match
            }
            root.findViewWithTag<View>("recipe-camera-torch").performClick()
            assertTrue(TestLens.light)
            album(a).performClick()
            assertFalse(TestLens.light)
            val picker = shadowOf(a).nextStartedActivityForResult
            a.activityResultRegistry.dispatchResult(picker.requestCode, Activity.RESULT_CANCELED, null)
            assertTrue(TestLens.light)
            report("ordinary QR")
            val retry = root.findViewWithTag<View>("recipe-camera-retry")
            await("retry control") { retry.visibility == View.VISIBLE }
            assertFalse(a.isFinishing)
            assertNull(ReflectionHelpers.getField<BarcodeCallback?>(camera, "callback"))
            retry.performClick()
            val code = PresetQrCodec.encode("Camera", EditorState())
            report(code)
            await("camera import") { a.isFinishing }
            val data = shadowOf(a).resultIntent
            assertEquals(code, data.getStringExtra(RecipeScannerActivity.EXTRA_QR_TEXT))
            assertFalse(data.getBooleanExtra(RecipeScannerActivity.EXTRA_FROM_ALBUM, true))
            assertFalse(TestLens.light)
            assertTrue(SavedPresetStore(app).list().isEmpty())
        }
    }
}
