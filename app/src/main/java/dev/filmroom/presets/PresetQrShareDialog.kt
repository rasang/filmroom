package dev.filmroom.presets

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import dev.filmroom.R
import dev.filmroom.diagnostics.Outcome
import dev.filmroom.diagnostics.RecipeAction
import dev.filmroom.diagnostics.RecipeReason
import dev.filmroom.diagnostics.RecipeStep
import dev.filmroom.i18n.L10n
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Prepare the verified recipe poster off the UI thread and open only the Android sharesheet. */
internal class PresetQrShareDialog(
    private val activity: ComponentActivity,
    private val renderQr: (Context, String) -> Bitmap = PresetQrImage::render,
) {
    suspend fun show(item: SavedPresetStore.Preset, stillOpen: () -> Boolean): Boolean {
        val log = RecipeLog(RecipeAction.QR_SHARE)
        try {
            val uri = posterUri(item, log)
            if (!stillOpen() || activity.isFinishing || activity.isDestroyed ||
                !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                log.end(Outcome.CANCELLED, RecipeReason.INACTIVE)
                return false
            }
            log.at(RecipeStep.SHARE_CHOOSER)
            val send = Intent(Intent.ACTION_SEND).setType("image/png")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newRawUri("Filmroom recipe", uri) }
            activity.startActivity(Intent.createChooser(send, L10n.text(R.string.preset_qr_share_image)))
            // Success records opening the chooser, never the user's choice of recipient.
            log.end(Outcome.SUCCESS)
            return true
        } catch (error: Throwable) {
            log.failed(error)
            throw error
        }
    }

    private suspend fun posterUri(item: SavedPresetStore.Preset, log: RecipeLog): Uri = withContext(Dispatchers.IO) {
        log.at(RecipeStep.QR_ENCODE)
        val parameters = item.parameters()
        val payload = PresetQrCodec.encode(item.name, parameters)
        log.at(RecipeStep.QR_RENDER)
        val qr = renderQr(activity, payload)
        // Keep both bitmaps on this worker, including when the list closes during rendering.
        val poster = try {
            ensureActive()
            log.at(RecipeStep.POSTER)
            PresetQrPoster.render(activity, qr, item.name, parameters)
        } finally { qr.recycle() }
        try {
            ensureActive()
            log.at(RecipeStep.QR_DECODE)
            check(PresetQrImage.decode(poster) == payload)
            ensureActive()
            log.at(RecipeStep.FILE_WRITE)
            val folder = File(activity.cacheDir, "preset-qr-shares").apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - 86_400_000L
            folder.listFiles()?.filter {
                it.isFile && it.name.startsWith("preset-") && it.extension == "png" && it.lastModified() < cutoff
            }?.forEach { it.delete() }
            val file = File(folder, "preset-${UUID.randomUUID()}.png")
            try {
                file.outputStream().use { check(poster.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                ensureActive()
                FileProvider.getUriForFile(activity, "${activity.packageName}.presetqr", file)
            } catch (error: Throwable) {
                file.delete()
                throw error
            }
        } finally { poster.recycle() }
    }
}
