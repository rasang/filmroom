package dev.filmroom.presets

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import dev.filmroom.R
import dev.filmroom.diagnostics.Outcome
import dev.filmroom.diagnostics.RecipeAction
import dev.filmroom.diagnostics.RecipeInput
import dev.filmroom.diagnostics.RecipeReason
import dev.filmroom.diagnostics.RecipeStep
import dev.filmroom.i18n.L10n
import dev.filmroom.ui.drawBehindDarkNavigation
import kotlinx.coroutines.launch

/** The scanner owns capture and validation only. Saving still requires confirmation in the editor. */
class RecipeScannerActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[PresetQrViewModel::class.java] }
    private lateinit var root: FrameLayout
    private lateinit var camera: BarcodeView
    private lateinit var log: RecipeLog
    private var controls: RecipeScanControls? = null
    private var sheet: RecipeCameraSheet? = null
    private var bars = Insets.NONE
    private var resumed = false
    private var cameraOpen = false
    private var cameraFailed = false
    private var decoding = false
    private var torch = false
    private var pickerPending = false
    private var permissionPending = false
    private var fromAlbum = false
    private var returned = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionPending = false
        if (!granted) log.note(RecipeReason.PERMISSION_DENIED)
        update()
    }
    private val picker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        pickerPending = false
        if (returned || isFinishing) return@registerForActivityResult
        if (uri != null) {
            fromAlbum = true
            model.read(uri, log.correlation)
        } else log.at(RecipeStep.CAMERA)
        update()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.drawBehindDarkNavigation()
        window.statusBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        val token = savedInstanceState?.getLong(EXTRA_CORRELATION) ?: intent.getLongExtra(EXTRA_CORRELATION, 0)
        log = RecipeLog(RecipeAction.SCAN, correlation = RecipeCorrelation.accept(token))
        log.at(RecipeStep.CAMERA)
        pickerPending = savedInstanceState?.getBoolean("pickerPending") ?: false
        permissionPending = savedInstanceState?.getBoolean("permissionPending") ?: false
        fromAlbum = savedInstanceState?.getBoolean(EXTRA_FROM_ALBUM) ?: false
        torch = pickerPending && savedInstanceState?.getBoolean("torch") == true
        root = FrameLayout(this)
        camera = object : BarcodeView(this) {
            override fun calculateFramingRect(container: Rect, surface: Rect): Rect {
                val frame = super.calculateFramingRect(container, surface)
                return controls?.fitFrame(frame, container, surface) ?: frame
            }
        }.apply {
            tag = "recipe-camera-preview"
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
        }
        camera.addStateListener(object : CameraPreview.StateListener {
            override fun previewSized() { controls?.showFrame(camera.framingRect) }
            override fun previewStarted() = Unit
            override fun previewStopped() = Unit
            override fun cameraClosed() = Unit
            override fun cameraError(error: Exception) {
                if (!cameraOpen || isFinishing || isDestroyed) return
                log.note(RecipeReason.CAMERA_ERROR)
                cameraFailed = true
                update()
            }
        })
        root.addView(camera, -1, -1)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            controls?.updateInsets(bars)
            sheet?.updateInsets(bars)
            insets
        }
        setContentView(root)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { update() }
            }
        }

        // Keep the editor visible until Android has actually answered the permission request.
        if (!hasPermission() && savedInstanceState == null) {
            permissionPending = true
            try { permission.launch(Manifest.permission.CAMERA) }
            catch (error: RuntimeException) {
                permissionPending = false
                log.note(RecipeLog.reason(error))
            }
        }
    }

    private fun hasPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    private fun openAlbum() {
        if (pickerPending || returned || isFinishing || model.state.value.phase == "working") return
        pickerPending = true
        log.at(RecipeStep.ALBUM)
        update()
        try { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        catch (error: RuntimeException) {
            log.note(RecipeLog.reason(error))
            pickerPending = false
            Toast.makeText(this, L10n.text(R.string.recipe_scan_picker_error), Toast.LENGTH_SHORT).show()
            update()
        }
    }

    private fun toggleTorch() {
        if (!cameraOpen || pickerPending || !resumed) return
        torch = !torch
        camera.setTorch(torch)
        controls?.setTorch(torch)
    }

    private fun retry() {
        if (pickerPending || model.state.value.error == null) return
        log.at(RecipeStep.CAMERA)
        model.home()
        update()
    }

    private val callback = object : BarcodeCallback {
        override fun barcodeResult(result: BarcodeResult) {
            if (!decoding || !cameraOpen || !resumed || pickerPending || returned || isFinishing) return
            decoding = false
            fromAlbum = false
            model.read(result.text.orEmpty(), RecipeInput.CAMERA, log.correlation)
        }
    }

    private fun stopCamera() {
        if (!cameraOpen) return
        cameraOpen = false
        decoding = false
        camera.stopDecoding()
        if (torch) camera.setTorch(false)
        camera.pause()
    }

    private fun showCamera(): RecipeScanControls {
        controls?.let { return it }
        sheet?.let(root::removeView)
        sheet = null
        camera.visibility = View.VISIBLE
        root.setBackgroundColor(Color.BLACK)
        val hasFlash = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
        return RecipeScanControls(this, hasFlash, ::finish, ::openAlbum, ::toggleTorch, ::retry).also {
            controls = it
            it.updateInsets(bars)
            it.setTorch(torch)
            root.addView(it, -1, -1)
        }
    }

    private fun showSheet(): RecipeCameraSheet {
        sheet?.let { return it }
        stopCamera()
        torch = false
        camera.visibility = View.GONE
        controls?.let(root::removeView)
        controls = null
        root.setBackgroundColor(0xb3000000.toInt())
        return RecipeCameraSheet(this, ::finish, ::openAlbum).also {
            sheet = it
            root.addView(it, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            it.updateInsets(bars)
        }
    }

    /** Picker results may arrive before onResume. Never start the camera from a result callback
     * unless the activity is foreground, and never decode behind an error or the picker. */
    private fun update() {
        if (!resumed || permissionPending || returned || isFinishing || isDestroyed) return
        val state = model.state.value
        if (state.phase == "confirm") {
            returned = true
            stopCamera()
            log.end(Outcome.SUCCESS)
            setResult(Activity.RESULT_OK, Intent()
                .putExtra(EXTRA_QR_TEXT, checkNotNull(state.payload))
                .putExtra(EXTRA_FROM_ALBUM, fromAlbum)
                .putExtra(EXTRA_CORRELATION, log.correlation))
            finish()
            return
        }
        val working = state.phase == "working"
        val error = state.error?.let {
            if (it is PresetQrCodec.Failure && it.problem == PresetQrCodec.Problem.INCOMPATIBLE)
                R.string.recipe_scan_incompatible else R.string.recipe_qr_invalid_short
        }
        if (cameraFailed || !hasPermission()) {
            showSheet().render(error, working, pickerPending)
            return
        }
        showCamera().render(error, working, pickerPending)
        if (pickerPending) {
            stopCamera()
            return
        }
        // A single-shot decode holds the preview still open on a bad QR without re-reading it.
        if (!cameraOpen && !working) {
            cameraOpen = true
            camera.resume()
            if (torch) camera.setTorch(true)
        }
        if (!decoding && !working && error == null) {
            decoding = true
            camera.decodeSingle(callback)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // A competing camera client may have released the lens while we were away.
        cameraFailed = false
        update()
    }

    override fun onPause() {
        resumed = false
        stopCamera()
        if (!pickerPending && torch) {
            torch = false
            controls?.setTorch(false)
        }
        super.onPause()
    }

    override fun onDestroy() {
        log.end(Outcome.CANCELLED)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong(EXTRA_CORRELATION, log.correlation)
        outState.putBoolean("pickerPending", pickerPending)
        outState.putBoolean("permissionPending", permissionPending)
        outState.putBoolean(EXTRA_FROM_ALBUM, fromAlbum)
        outState.putBoolean("torch", torch)
        super.onSaveInstanceState(outState)
    }

    companion object {
        const val EXTRA_CORRELATION = "recipeDiagnosticCorrelation"
        const val EXTRA_QR_TEXT = "recipeQrText"
        const val EXTRA_FROM_ALBUM = "recipeFromAlbum"
        internal fun input(data: Intent) =
            if (data.getBooleanExtra(EXTRA_FROM_ALBUM, false)) RecipeInput.ALBUM else RecipeInput.CAMERA
    }
}
