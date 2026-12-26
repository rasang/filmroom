package dev.filmroom.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** Take a ticket BEFORE checking a prerequisite. A change between a failed check and
 * suspension is then observable too. A wake-up is only a hint to retry admission. */
internal class PickerRetrySignal {
    private val revision = MutableStateFlow(0L)

    fun changed() = revision.update { it + 1 }
    fun ticket() = Ticket(revision, revision.value)

    class Ticket(private val revisions: StateFlow<Long>, private val observed: Long) {
        suspend fun awaitChange() {
            revisions.first { it != observed }
        }

        suspend fun await(timeoutMs: Long) {
            withTimeoutOrNull(timeoutMs) { awaitChange() }
        }
    }
}
