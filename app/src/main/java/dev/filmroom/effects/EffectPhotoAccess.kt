package dev.filmroom.effects

import android.content.Context
import android.net.Uri
import dev.filmroom.diagnostics.*
import dev.filmroom.export.BackupMediaLink
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ExportJobStore
import dev.filmroom.io.OriginalPhotoAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A URI is remembered only after a verified persistent read grant and a durable record write. */
internal object EffectPhotoAccess {
    data class Links(val source:String?,val result:String?)
    fun restoredLinks(record:ExportJob?,source:String?,result:String?,sourceTemporary:Boolean,resultTemporary:Boolean)=
        Links(if(record!=null && !sourceTemporary)record.originalUri else source,
              if(record!=null && !resultTemporary)record.mediaUri else result)

    enum class Status { SAVED, TEMPORARY_PERMISSION, RECORD_UNAVAILABLE, RECORD_CHANGED, SAVE_FAILED, INVALID_RESULT, DECODE_FAILED }
    data class Result(val status: Status, val info: PhotoRelinkDiagnosticInfo)

    /** One terminal event per selection, on IO. Header dimensions can differ from the oriented decode. */
    suspend fun select(
        selected: Uri, original: Boolean, viewfinder: Boolean, correlationId: Long,
        decode: suspend ((EffectExportSize) -> Unit) -> Unit,
        remember: (PhotoRelinkDiagnosticInfo) -> Result,
    ): Status {
        val uri = selected.toString()
        var info = PhotoRelinkDiagnosticInfo(
            target = if (original) RelinkTarget.ORIGINAL else RelinkTarget.OUTPUT,
            correlationId = correlationId, viewfinder = viewfinder,
            uriValid = if (original) BackupMediaLink.validOriginal(uri) else BackupMediaLink.validOutput(uri),
        )
        val trace = Diagnostics.begin(Operation.IMPORT, SafeInfo(photoRelink = info))
        var outcome = Outcome.FAILED
        try {
            info = info.copy(reason = RelinkReason.DECODE_FAILED)
            try {
                decode { info = info.copy(decodedWidth = it.width, decodedHeight = it.height) }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { return Status.DECODE_FAILED }
              catch (_: OutOfMemoryError) { return Status.DECODE_FAILED }
            currentCoroutineContext().ensureActive()
            info = info.copy(reason = RelinkReason.SAVE_FAILED)
            val result = try { remember(info) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { return Status.SAVE_FAILED }
                catch (_: OutOfMemoryError) { return Status.SAVE_FAILED }
            info = result.info
            if (result.status == Status.SAVED) outcome = Outcome.SUCCESS
            return result.status
        } catch (e: CancellationException) {
            info = info.copy(reason = RelinkReason.CANCELLED)
            outcome = Outcome.CANCELLED
            throw e
        } finally {
            Diagnostics.end(trace, outcome, SafeInfo(photoRelink = info))
        }
    }

    fun remember(
        context: Context, store: ExportJobStore, jobId: String?, expectedUri: String?, selected: Uri,
        selection: PhotoRelinkDiagnosticInfo,
        retain: () -> OriginalPhotoGrant = { OriginalPhotoAccess.retainRead(context, selected) },
        checkOutput: (ExportJob) -> BackupMediaLink.Selection = { BackupMediaLink.checkSelection(context, it, selected) },
    ): Result {
        val original = selection.target == RelinkTarget.ORIGINAL
        val grant = try { retain() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { OriginalPhotoGrant.REQUEST_FAILED }
        val verifiedRead = when (grant) {
            OriginalPhotoGrant.PERSISTED, OriginalPhotoGrant.ALREADY_PERSISTED -> true
            OriginalPhotoGrant.TEMPORARY_ONLY -> false
            else -> null
        }
        var info = selection.copy(grant = grant, persistedRead = verifiedRead)
        fun done(status: Status, reason: RelinkReason) = Result(status, info.copy(reason = reason))
        if (verifiedRead != true) return done(Status.TEMPORARY_PERMISSION,
            if (info.uriValid == false) RelinkReason.INVALID_URI else RelinkReason.PERMISSION_NOT_RETAINED)
        val job = jobId?.let(store::get)?.takeIf { it.state == ExportJobState.COMPLETED }
            ?: return done(Status.RECORD_UNAVAILABLE, RelinkReason.RECORD_UNAVAILABLE)
        if (!original) info = info.copy(expectedWidth = job.outputWidth, expectedHeight = job.outputHeight)
        val current = if (original) job.originalUri else job.mediaUri
        // Idempotent replay after a durable commit whose Activity callback was cancelled.
        if (current == selected.toString()) return done(Status.SAVED, RelinkReason.ALREADY_LINKED)
        if (current != expectedUri) return done(Status.RECORD_CHANGED, RelinkReason.RECORD_CHANGED)
        val name = if (original) null else {
            val check = checkOutput(job)
            info = info.copy(persistedRead = check.persistedRead, nameMatches = check.nameMatches,
                actualWidth = check.size?.first, actualHeight = check.size?.second)
            // A provider exception during grant verification has always allowed session-only access.
            if (check.failure == RelinkReason.PERMISSION_CHECK_FAILED) return done(Status.SAVE_FAILED, check.failure)
            check.verifiedName ?: return done(Status.INVALID_RESULT, check.failure ?: RelinkReason.UNKNOWN)
        }
        return try {
            if (store.relinkEffectPhoto(job.id, original, expectedUri, selected.toString(), name))
                done(Status.SAVED, RelinkReason.SAVED)
            else done(Status.RECORD_CHANGED, RelinkReason.RECORD_CHANGED)
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { done(Status.SAVE_FAILED, RelinkReason.SAVE_FAILED) }
    }
}
