package dev.filmroom.diagnostics

import org.json.JSONObject

/** Fixed enum/numeric telemetry only. Never retain native policy prose or paths. */
enum class ExportPoolStatus(val id: String) {
    PRIVATE_BOUNDED("private_bounded"),
    LOW_OR_UNKNOWN_CPU_SERIAL("low_or_unknown_cpu_serial_sampling"),
    POOL_UNAVAILABLE_SERIAL("pool_unavailable_serial_sampling")
}
/** Wall times and nested worker times overlap. Never add the two groups. */
enum class ExportStageTime(val stage: String, val field: String) {
    HASH("in_input_hash", "exportInputHashMs"),
    INPUT_WORKER("in_input_worker", "exportInputWorkerMs"),
    INPUT_TAIL("in_input_tail", "exportInputTailMs"),
    DIFFUSION("gpu_diffusion_prepass", "exportDiffusionMs"),
    PREFIX("gpu_film_log", "exportFilmLogMs"),
    SUFFIX("gpu_from_film_log", "exportFromFilmLogMs"),
    COMMIT("gpu_output_commit", "exportOutputCommitMs"),
    READ("in_io_read", "exportReadMs"),
    TAIL("in_io_tail", "exportIoTailMs"),
    READ_WORKER("in_read_worker", "exportReadWorkerMs"),
    WRITE_WORKER("in_write_worker", "exportWriteWorkerMs"),
    WAIT_READ("in_wait_read", "exportWaitReadMs"),
    WAIT_UPLOAD("in_wait_upload", "exportWaitUploadMs"),
    WAIT_WRITE("in_wait_write", "exportWaitWriteMs"),
    WAIT_BACKUP("in_wait_backup", "exportWaitBackupMs"),
    WAIT_JOIN("in_wait_join", "exportWaitJoinMs"),
    WAIT_FINAL("in_wait_final", "exportWaitFinalMs"),
    UPLOAD("in_upload_worker", "exportUploadWorkerMs"),
    BACKUP("in_backup_worker", "exportBackupWorkerMs"),
    LOG_WAIT("in_log_wait", "exportLogWaitMs"),
    FINISH_WAIT("in_finish_wait", "exportFinishWaitMs"),
    CACHE_HIT("gpu_film_log_cache_hit", "exportFilmLogHitMs"),
    CACHE_MISS("gpu_film_log_cache_miss", "exportFilmLogMissMs");

    companion object {
        fun fromNative(metrics: JSONObject): Map<ExportStageTime, Double> {
            val stages = metrics.optJSONArray("stages") ?: return emptyMap()
            return buildMap {
                for (i in 0 until minOf(stages.length(), 128)) {
                    val row = stages.optJSONObject(i) ?: continue
                    val key = ExportStageTime.entries.firstOrNull { it.stage == row.opt("stage") } ?: continue
                    val ms = (row.opt("elapsedMs") as? Number)?.toDouble() ?: continue
                    if (ms.isFinite() && ms in 0.0..604_800_000.0) put(key, ms)
                }
            }
        }
    }
}

object ExportExecutionInfo {
    fun fromNativeResult(result: JSONObject): SafeInfo {
        val base = GpuRuntimeInfo.fromNativeResult(result)
        val metrics = result.optJSONObject("metrics") ?: return base
        val execution = metrics.optJSONObject("exportExecution") ?: return base
        fun count(key: String, max: Long = 1_800_000_000L): Long? {
            val raw = execution.opt(key)
            val value = when (raw) { is Int -> raw.toLong(); is Long -> raw; else -> return null }
            return value.takeIf { it in 0..max }
        }
        fun duration(key: String) = (execution.opt(key) as? Number)?.toDouble()
            ?.takeIf { it.isFinite() && it in 0.0..604_800_000.0 }
        return base.copy(
            exportStageTimes = ExportStageTime.fromNative(metrics),
            exportPoolStatus = ExportPoolStatus.entries.firstOrNull { it.id == execution.opt("poolStatus") },
            exportWorkers = count("activePoolWorkers", 4),
            exportParallelChunks = count("parallelParticleChunks"),
            exportSerialChunks = count("serialParticleChunks"),
            exportInteractiveWaitMs = duration("interactiveWaitMs"),
            exportAdmissionWaitMs = duration("admissionWaitMs"),
            exportWorkerCap = count("workerCap", 4),
            exportInteractiveWaits = count("interactiveWaits"),
            exportInteractiveSerialChunks = count("interactiveSerialChunks"),
        )
    }
}
