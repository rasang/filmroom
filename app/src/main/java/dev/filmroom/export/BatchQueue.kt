package dev.filmroom.export

import java.util.UUID

/** Only a presentation relationship. Every photo still has its own journal, source and output. */
data class BatchTag(val id: String, val index: Int, val total: Int) {
    init {
        require(UUID.fromString(id).toString() == id)
        require(total >= 2 && index in 0 until total)
    }
}

internal val ExportJob.queueRowId: String
    get() = batch?.let { "batch:${it.id}" } ?: id

internal val ExportJob.retainedAfterStop: Boolean
    get() = batch != null && state == ExportJobState.CANCELLED && retainedBatchInput && canRetry

internal val ExportJob.batchRetryable: Boolean
    get() = canRetry && (state == ExportJobState.PAUSED || state == ExportJobState.FAILED || retainedAfterStop)

internal val ExportJob.batchCancellable: Boolean
    get() = !archivedHistory && !terminal && state != ExportJobState.FAILED

/** Never infer membership from creation time, film, filename or the number of surviving jobs. */
internal class BatchQueueRow(input: List<ExportJob>) {
    val jobs = input.sortedBy { it.batch?.index }
    val first = jobs.first()
    val tag = requireNotNull(first.batch)
    // Small sources carry a null per-photo edge even when the group chose a cap.
    val edge = jobs.firstNotNullOfOrNull { it.maxEdge }
    val saved = jobs.count { it.state == ExportJobState.COMPLETED }
    val cancelled = jobs.count { it.state == ExportJobState.CANCELLED }
    val failed = jobs.count { it.state == ExportJobState.FAILED }
    val paused = jobs.count { it.state == ExportJobState.PAUSED && it.inputReady }
    val capturing = jobs.any { it.state == ExportJobState.PAUSED && !it.inputReady }
    val running = jobs.firstOrNull { it.state == ExportJobState.RUNNING }
    val waiting = jobs.any { it.state == ExportJobState.PENDING || it.state == ExportJobState.RETRY }
    val canRetry = jobs.any { it.batchRetryable }
    val canCancel = jobs.any { it.batchCancellable }
    val complete = saved == tag.total && saved == jobs.size &&
        jobs.withIndex().all { (index, job) -> job.batch == tag.copy(index = index) }

    /** Measured work only. Unknown progress retains the last certified photo count. */
    val fraction: Float get() {
        val progress = running?.progress
        val part = if (progress == null) 0f else
            (progress.displayStage - 1 + (progress.displayPercent ?: 0) / 100f) / 7f
        return ((saved + part) / tag.total).coerceIn(0f, if (complete) 1f else .999f)
    }
}
