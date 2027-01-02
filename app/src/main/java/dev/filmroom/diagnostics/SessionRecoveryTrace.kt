package dev.filmroom.diagnostics

import dev.filmroom.OperationTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** A cold-start attempt has its own lifetime, including cancellation or a disabled switch. */
internal class SessionRecoveryTrace(private val enabled: Boolean, private val saved: Boolean) {
    private var id: OperationId? = null
    var result = SessionRecoveryInfo.Result.FAILED
    var retryable = false

    suspend fun begin() = withContext(NonCancellable + Dispatchers.IO) {
        id = Diagnostics.begin(Operation.RESTORE,
            SafeInfo(sessionRecovery = SessionRecoveryInfo(enabled = enabled, saved = saved)))
    }

    fun observe(info: SessionRecoveryInfo) {
        id?.let { Diagnostics.event(it, Stage.IMPORT_INPUT, SafeInfo(sessionRecovery = info)) }
    }

    suspend fun failure(cause: Exception) = withContext(Dispatchers.IO) {
        id?.let { Diagnostics.event(it, Stage.ERROR,
            OperationTrace.failureInfo(cause, 0).copy(durationMs = null), OperationTrace.errorCode(cause)) }
    }

    suspend fun end() = withContext(NonCancellable + Dispatchers.IO) {
        val outcome = when (result) {
            SessionRecoveryInfo.Result.FAILED -> Outcome.FAILED
            SessionRecoveryInfo.Result.CANCELLED -> Outcome.CANCELLED
            else -> Outcome.SUCCESS
        }
        id?.let { Diagnostics.end(it, outcome,
            SafeInfo(sessionRecovery = SessionRecoveryInfo(result = result, retryable = retryable))) }
    }
}
