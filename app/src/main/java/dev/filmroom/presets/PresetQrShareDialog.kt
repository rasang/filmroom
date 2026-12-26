package dev.filmroom.presets

import dev.filmroom.diagnostics.*
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import dev.filmroom.ui.sheetSurface
import android.widget.FrameLayout
import android.widget.ProgressBar
import dev.filmroom.ui.FilmroomPalette
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** A local, cancellable preview. Only the explicit Share image action opens the system chooser. */
internal class PresetQrShareDialog(
    private val activity: ComponentActivity,
    private val showReadable: (AlertDialog) -> Unit,
    private val onDismiss: () -> Unit,
) {
    internal var renderQr: (android.content.Context, String) -> Bitmap = PresetQrImage::render
    private var dialog: AlertDialog? = null
    private var renderJob: Job? = null
    private var shareJob: Job? = null
    private var bitmap: Bitmap? = null
    private var sharing = false
    private var hosted = false
    private var preview: ImageView? = null
    var presetId: String? = null
        private set
    val isShowing: Boolean get() = dialog?.isShowing == true
    private fun text(id: Int) = L10n.text(id)
    private fun qrWidth(bitmapWidth: Int, availablePixels: Int) =
        PresetQrImage.displayWidth(bitmapWidth, availablePixels, activity.resources.displayMetrics.density)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + .5f).toInt()
    private fun active(target: AlertDialog) = dialog === target && target.isShowing &&
        !activity.isFinishing && !activity.isDestroyed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    fun show(item: SavedPresetStore.Preset, host: RecipeSheet? = null, summary: RecipeSummary? = null) {
        if (dialog != null) return
        presetId = item.id
        val qr = ImageView(activity).apply {
            tag = "recipe-share-qr"
            contentDescription = text(R.string.preset_qr_image_description) + ". " + text(R.string.preset_qr_share_scope)
            adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
        }
        val status = TextView(activity).apply {
            tag = "recipe-share-status"
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextColor(FilmroomPalette.muted)
            textSize = 13f
            setPadding(0, dp(12), 0, dp(12))
        }
        val lead = RecipeLead(activity, sharing = true).apply {
            bind(item.name, summary)
            title.setTextIsSelectable(true)
        }
        val spinner = ProgressBar(activity).apply { contentDescription = text(R.string.preset_qr_working) }
        val frame = FrameLayout(activity).apply {
            tag = "recipe-share-frame"
            minimumHeight = minOf(dp(200), (resources.displayMetrics.widthPixels * .55f).toInt())
            addView(spinner, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
            addView(FrameLayout(activity).apply {
                tag = "recipe-share-square"
                background = sheetSurface(context, Color.WHITE, 10)
                setPadding(dp(5), dp(5), dp(5), dp(5))
                visibility = View.GONE
                addView(qr, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(lead, LinearLayout.LayoutParams(-1, -2))
            addView(frame, LinearLayout.LayoutParams(-1, -2))
            addView(status, LinearLayout.LayoutParams(-1, -2))
            setPadding(0, 0, 0, dp(12))
        }
        // Keep the quiet zone and align to whole pixels per module, even after a resize.
        fun sizeQr(image: Bitmap) {
            val bodyWidth = frame.width.takeIf { it > 0 }
                ?: (activity.resources.displayMetrics.widthPixels - dp(40))
            val desired = minOf(dp(215), ((bodyWidth + dp(40)) * .56f).toInt())
            val minForDensity = image.width / PresetQrImage.PIXELS_PER_MODULE * 3
            val width = qrWidth(image.width, minOf(bodyWidth - dp(10), maxOf(desired, minForDensity)))
            if (qr.maxWidth != width) qr.maxWidth = width
        }
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> bitmap?.let(::sizeQr) }
        val target = host ?: RecipeSheet(activity)
        hosted = host != null
        preview = qr
        dialog = target
        if (host == null) target.setOnDismissListener { release() }
        target.page(R.string.preset_qr_title, body, R.string.preset_qr_share_image, canGoBack = hosted)
        target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        target.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val image = bitmap ?: return@setOnClickListener
            if (!active(target) || sharing) return@setOnClickListener
            sharing = true
            target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            shareJob = activity.lifecycleScope.launch {
                val log = RecipeLog(RecipeAction.QR_SHARE)
                try {
                    val uri = withContext(Dispatchers.IO) {
                        val folder = File(activity.cacheDir, "preset-qr-shares").apply { mkdirs() }
                        folder.listFiles()?.filter { it.isFile && it.name.startsWith("preset-") && it.extension == "png" && System.currentTimeMillis() - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
                        val file = File(folder, "preset-${UUID.randomUUID()}.png")
                        log.at(RecipeStep.POSTER)
                        val poster = PresetQrPoster.render(activity, image, item.name, item.parameters())
                        try {
                            log.at(RecipeStep.QR_DECODE)
                            check(PresetQrImage.decode(poster) == PresetQrCodec.encode(item.name, item.parameters()))
                            log.at(RecipeStep.FILE_WRITE)
                            file.outputStream().use { check(poster.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        } finally { poster.recycle() }
                        FileProvider.getUriForFile(activity, "${activity.packageName}.presetqr", file)
                    }
                    if (!active(target)) { log.end(Outcome.CANCELLED, RecipeReason.INACTIVE); return@launch }
                    log.at(RecipeStep.SHARE_CHOOSER)
                    val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("Filmroom recipe", uri) }
                    activity.startActivity(Intent.createChooser(send, text(R.string.preset_qr_share_image)))
                    // Success means chooser opened, not that another app received the image.
                    log.end(Outcome.SUCCESS)
                } catch (cancelled: CancellationException) { log.failed(cancelled); throw cancelled }
                catch (error: Exception) { log.failed(error); if (active(target)) { status.text = text(R.string.preset_qr_share_failed); status.visibility = View.VISIBLE } }
                catch (error: OutOfMemoryError) { log.failed(error); throw error }
                finally { if (dialog === target) { sharing = false; target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = bitmap != null } }
            }
        }
        renderJob = activity.lifecycleScope.launch {
            // Own the result before crossing back to Main: prompt cancellation may discard
            // withContext's return value after Default has allocated the bitmap.
            var owned: Bitmap? = null
            val log = RecipeLog(RecipeAction.QR_SHARE)
            try {
                val (image, summary) = withContext(Dispatchers.Default) {
                    log.at(RecipeStep.QR_ENCODE)
                    val parameters = item.parameters()
                    val payload = PresetQrCodec.encode(item.name, parameters)
                    val description = RecipeSummary.read(activity, parameters)
                    log.at(RecipeStep.QR_RENDER)
                    renderQr(activity, payload).also { owned = it } to description
                }
                if (!active(target)) { log.end(Outcome.CANCELLED, RecipeReason.INACTIVE); return@launch }
                lead.bind(item.name, summary)
                sizeQr(image)
                qr.setImageBitmap(image)
                bitmap = image
                owned = null // The displayed/shareable bitmap now owns this allocation.
                (qr.drawable as? BitmapDrawable)?.paint?.isFilterBitmap = false
                qr.visibility = View.VISIBLE
                (qr.parent as View).visibility = View.VISIBLE
                target.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                log.end(Outcome.SUCCESS)
            } catch (cancelled: CancellationException) { log.failed(cancelled); throw cancelled }
            catch (error: Exception) { log.failed(error); if (active(target)) {
                frame.visibility = View.GONE
                status.visibility = View.VISIBLE
                status.text = text(when {
                error is PresetQrCodec.Failure && error.problem == PresetQrCodec.Problem.TOO_LARGE -> R.string.preset_qr_too_large
                error is SavedPresetStore.Failure && error.problem == SavedPresetStore.Problem.INCOMPATIBLE -> R.string.preset_qr_incompatible
                else -> R.string.preset_qr_share_failed
                })
            } }
            catch (error: OutOfMemoryError) { log.failed(error); throw error }
            finally { spinner.visibility = View.GONE; owned?.recycle() }
        }
    }

    // A hosted page must relinquish its jobs and footer before the list takes them back.
    private fun release() {
        if (dialog == null) return
        dialog = null
        renderJob?.cancel(); renderJob = null
        shareJob?.cancel(); shareJob = null
        preview?.setImageDrawable(null)
        preview = null
        // A worker writing the share poster may still hold the same bitmap.
        bitmap = null
        presetId = null
        sharing = false
        onDismiss()
    }

    fun close() {
        if (!hosted) dialog?.dismiss()
        release()
    }
}
