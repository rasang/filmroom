package dev.filmroom.diagnostics

import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.atomic.AtomicLong

/** One process-local attempt number. It never survives a restart or identifies
 * a photo. Retries get a new number even when they reuse the same manifest. */
internal class ExportDiagnosticContext : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ExportDiagnosticContext> {
        private val counter = AtomicLong()
    }
    val attempt = counter.incrementAndGet()
    fun enrich(info: SafeInfo) = info.copy(exportAttempt = attempt)
}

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
    // Worker intervals overlap the caller's waits. They are not additive.
    MAP_ACQUIRE("in_map_acquire", "exportMapAcquireMs"),
    MAP_FILL("in_map_fill", "exportMapFillMs"),
    SOURCE_IO("in_source_io", "exportSourceIoMs"),
    READBACK_WAIT("in_readback_wait", "exportReadbackWaitMs"),
    READBACK_COPY("in_readback_copy", "exportReadbackCopyMs"),
    QUEUE_CAPACITY("in_queue_capacity", "exportQueueCapacityMs"),
    BACKUP("in_backup_worker", "exportBackupWorkerMs"),
    LOG_WAIT("in_log_wait", "exportLogWaitMs"),
    FINISH_WAIT("in_finish_wait", "exportFinishWaitMs"),
    CACHE_HIT("gpu_film_log_cache_hit", "exportFilmLogHitMs"),
    CACHE_MISS("gpu_film_log_cache_miss", "exportFilmLogMissMs"),
    SETUP_FILES("in_setup_files", "exportFilesSetupMs"),
    SETUP_GPU("in_setup_gpu", "exportGpuSetupMs"),
    METERING("auto_exposure", "exportMeteringMs"),
    DISK_DIFFUSION("gpu_diffusion_disk_prepass", "exportDiskDiffusionMs"),
    FIELD_COLD("gpu_global_fields_cache_cold","exportFieldsColdMs"),
    FIELD_MISS("gpu_global_fields_cache_miss","exportFieldsMissMs"),
    FIELD_STAGED("gpu_global_fields_cache_staged","exportFieldsStagedMs"),
    FIELD_SKIPPED("gpu_global_fields_cache_unavailable","exportFieldsUnavailableMs"),
    FIELD_NOT_STORED("gpu_global_fields_cache_not_stored","exportFieldsNotStoredMs"),
    CACHE_SKIPPED("gpu_film_log_cache_unavailable","exportFilmLogUnavailableMs"),
    HASH_TAIL("in_hash_tail","exportHashTailMs"),
    COPY_TAIL("in_copy_tail","exportCopyTailMs"),
    HASH_RESULT("in_result_hash","exportResultHashMs"),
    COPY_RESULT("in_result_copy","exportResultCopyMs"),
    FIELD_HIT("gpu_global_fields_cache_hit", "exportFieldsHitMs"),
    FIELD_SAVED("gpu_global_fields_cache_committed", "exportFieldsSavedMs"),
    FIELD_DISCARDED("gpu_global_fields_cache_discarded", "exportFieldsDiscardedMs"),
    CACHE_REPLAY("gpu_film_log_cache_corrupt_replayed", "exportFilmLogCorruptMs"),
    CACHE_SAVED("gpu_film_log_cache_committed", "exportFilmLogSavedMs"),
    CACHE_RETAINED("gpu_film_log_cache_retained", "exportFilmLogRetainedMs"),
    CACHE_DISCARDED("gpu_film_log_cache_not_stored", "exportFilmLogNotStoredMs"),
    FRONT_STREAMED("in_front_streamed", "exportFrontStreamedMs"),
    CACHE_HIT_ONLY("gpu_film_log_cache_hit_only", "exportFilmLogHitOnlyMs"),
    CACHE_REJECTED_GRID("gpu_film_log_cache_rejected_grid", "exportFilmLogGridRejectedMs"),
    PRINT_FROM_LOG("in_print_from_log", "exportPrintFromLogMs"),
    PHYSICAL("in_physical", "exportPhysicalMs"),
    // Nested within PHYSICAL. Fused axes count once, never as two dispatches.
    PHYSICAL_H("in_physical_h", "exportPhysicalHMs"),
    PHYSICAL_V("in_physical_v", "exportPhysicalVMs"),
    PHYSICAL_HV("in_physical_hv", "exportPhysicalHVMs"),
    PHYSICAL_ACCUMULATE("in_physical_accumulate", "exportPhysicalAccumulateMs"),
    SPATIAL_ENDPOINTS("in_spatial_endpoints", "exportSpatialEndpointsMs"),
    DIRECT_WRITE("in_direct_write", "exportDirectWriteMs"),
    DIRECT_GAMUT("in_direct_gamut", "exportDirectGamutMs"),
    LOG_SYNC("in_log_sync", "exportFilmLogSyncMs"),
    OUTPUT_SYNC("in_result_sync", "exportResultSyncMs"),
    IO_SYNC("in_io_sync", "exportIoSyncMs"),
    SURFACE("in_surface", "exportSurfaceMs"),
    OPTICS_SETUP("in_optics_setup", "exportOpticsSetupMs"),
    DIR_SETUP("in_dir_setup", "exportDirSetupMs"),
    COMMANDS("in_commands", "exportCommandsMs"),
    DEVICE_UPLOAD("in_upload", "exportUploadMs"),
    READBACK("in_readback", "exportReadbackMs"),
    DENSITY("in_density", "exportDensityWaitMs"),
    DIR("in_dir", "exportDirWaitMs"),
    GRAIN("in_grain", "exportGrainWaitMs"),
    OUTPUT("in_output", "exportOutputWaitMs"),
    FULL_CHAIN("gpu_full_chain","exportFullChainMs"),
    TILE_CHAIN("gpu_tiled_chain","exportTiledChainMs"),
    SCAN_PREVIEW("gpu_scan_preview","exportScanPreviewMs"),
    NEGATIVE_PREVIEW("negative_preview","exportNegativePreviewMs"),
    // The following times belong to the queue, never to native input.
    CAPTURE("app_capture","exportIntakeMs"),
    SNAPSHOT("app_snapshot","exportSnapshotMs"),
    SOURCE_PREVIEW("app_source_preview","exportSourcePreviewMs"),
    QUEUE_WAIT("app_queue","exportQueueWaitMs"),
    SOURCE_HASH("app_hash","exportSourceHashMs"),
    LOOKUP("app_lookup", "exportCacheLookupMs"),
    REPLAY("app_replay", "exportCacheReplayMs"),
    PLAN("app_plan", "exportPlanMs"),
    RENDER("app_render", "exportRenderMs"),
    SAVE("app_save", "exportEncodeAndSaveMs"),
    SCAN("app_scan", "exportScanSampleMs"),
    CLEANUP("app_cleanup", "exportCleanupMs"),
    REMAINING_PREVIEW("app_preview_retry", "exportDelayedSourcePreviewMs"),
    FINAL_THUMBNAIL("app_final_thumbnail", "exportFinalThumbnailMs"),
    SOURCE_DECODE("app_decode","exportSourceDecodeMs"),
    PRE_BORDER("app_border","exportPreBorderMs"),
    HDR("app_hdr","exportHdrRenderMs"),
    COMPOSE("app_compose","exportComposeMs"),
    CACHE_STAGE("app_cache_stage","exportCacheStageMs"),
    LIVE_STILL("app_live_still","exportLiveStillMs"),
    LIVE_PAIR("app_live_pair","exportLivePairMs"),
    MEDIA_PUBLISH("app_media_publish","exportMediaPublishMs"),
    WORKER_COMMIT("app_worker_commit","exportRunToMediaMs"),
    USER_COMMIT("app_user_commit","exportClickToMediaMs"),
    USER_STOP("app_user_stop", "exportClickToStopMs"),
    USER_COMPLETED("app_user_completed", "exportClickToCompletedMs"),
    USER_DONE("app_user_done","exportClickToDoneMs");

    // Only compact the on-disk line for unusually dense stage sets. The
    // semantic stem is stable if a stage is reordered. JSON always uses field.
    internal val diskKey get()="x"+field.removePrefix("export").removeSuffix("Ms")
    companion object {
        private val compactKeys by lazy { entries.associate { it.field to it.diskKey } }
        internal fun diskKey(field:String)=compactKeys[field] ?: field
        private val nativeStages by lazy { ExportStageTime.entries.filterNot { it.stage.startsWith("app_") }.associateBy { it.stage } }

        fun fromNative(metrics: JSONObject): Map<ExportStageTime, Double> {
            val stages = metrics.optJSONArray("stages") ?: return emptyMap()
            return buildMap {
                for (i in 0 until minOf(stages.length(), 128)) {
                    val row = stages.optJSONObject(i) ?: continue
                    val key = nativeStages[row.opt("stage") as? String ?: continue] ?: continue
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
        val stages = ExportStageTime.fromNative(metrics)
        val execution = metrics.optJSONObject("exportExecution") ?: return base.copy(exportStageTimes = stages)
        fun count(key: String, max: Long = 1_800_000_000L): Long? {
            val raw = execution.opt(key)
            val value = when (raw) { is Int -> raw.toLong(); is Long -> raw; else -> return null }
            return value.takeIf { it in 0..max }
        }
        fun duration(key: String) = (execution.opt(key) as? Number)?.toDouble()
            ?.takeIf { it.isFinite() && it in 0.0..604_800_000.0 }
        return base.copy(
            exportStageTimes = stages,
            exportPoolStatus = ExportPoolStatus.entries.firstOrNull { it.id == execution.opt("poolStatus") },
            exportWorkers = count("activePoolWorkers", 6),
            exportParallelChunks = count("parallelParticleChunks"),
            exportSerialChunks = count("serialParticleChunks"),
            exportInteractiveWaitMs = duration("interactiveWaitMs"),
            exportAdmissionWaitMs = duration("admissionWaitMs"),
            exportWorkerCap = count("workerCap", 6),
            exportInteractiveWaits = count("interactiveWaits"),
            exportInteractiveSerialChunks = count("interactiveSerialChunks"),
        )
    }
}
