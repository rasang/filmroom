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
enum class ExportStageTime(val stage: String, val field: String, private val diskId: Int) {
    HASH("in_input_hash", "exportInputHashMs", 0),
    INPUT_WORKER("in_input_worker", "exportInputWorkerMs", 1),
    INPUT_TAIL("in_input_tail", "exportInputTailMs", 2),
    DIFFUSION("gpu_diffusion_prepass", "exportDiffusionMs", 3),
    PREFIX("gpu_film_log", "exportFilmLogMs", 4),
    SUFFIX("gpu_from_film_log", "exportFromFilmLogMs", 5),
    COMMIT("gpu_output_commit", "exportOutputCommitMs", 6),
    READ("in_io_read", "exportReadMs", 7),
    TAIL("in_io_tail", "exportIoTailMs", 8),
    READ_WORKER("in_read_worker", "exportReadWorkerMs", 9),
    WRITE_WORKER("in_write_worker", "exportWriteWorkerMs", 10),
    WAIT_READ("in_wait_read", "exportWaitReadMs", 11),
    WAIT_UPLOAD("in_wait_upload", "exportWaitUploadMs", 12),
    WAIT_WRITE("in_wait_write", "exportWaitWriteMs", 13),
    WAIT_BACKUP("in_wait_backup", "exportWaitBackupMs", 14),
    WAIT_JOIN("in_wait_join", "exportWaitJoinMs", 15),
    WAIT_FINAL("in_wait_final", "exportWaitFinalMs", 16),
    UPLOAD("in_upload_worker", "exportUploadWorkerMs", 17),
    // Worker intervals overlap the caller's waits. They are not additive.
    MAP_ACQUIRE("in_map_acquire", "exportMapAcquireMs", 18),
    MAP_FILL("in_map_fill", "exportMapFillMs", 19),
    SOURCE_IO("in_source_io", "exportSourceIoMs", 20),
    READBACK_WAIT("in_readback_wait", "exportReadbackWaitMs", 21),
    READBACK_COPY("in_readback_copy", "exportReadbackCopyMs", 22),
    QUEUE_CAPACITY("in_queue_capacity", "exportQueueCapacityMs", 23),
    BACKUP("in_backup_worker", "exportBackupWorkerMs", 24),
    LOG_WAIT("in_log_wait", "exportLogWaitMs", 25),
    FINISH_WAIT("in_finish_wait", "exportFinishWaitMs", 26),
    CACHE_HIT("gpu_film_log_cache_hit", "exportFilmLogHitMs", 27),
    CACHE_MISS("gpu_film_log_cache_miss", "exportFilmLogMissMs", 28),
    SETUP_FILES("in_setup_files", "exportFilesSetupMs", 29),
    SETUP_GPU("in_setup_gpu", "exportGpuSetupMs", 30),
    METERING("auto_exposure", "exportMeteringMs", 31),
    DISK_DIFFUSION("gpu_diffusion_disk_prepass", "exportDiskDiffusionMs", 32),
    FIELD_COLD("gpu_global_fields_cache_cold","exportFieldsColdMs", 33),
    FIELD_MISS("gpu_global_fields_cache_miss","exportFieldsMissMs", 34),
    FIELD_STAGED("gpu_global_fields_cache_staged","exportFieldsStagedMs", 35),
    FIELD_SKIPPED("gpu_global_fields_cache_unavailable","exportFieldsUnavailableMs", 36),
    FIELD_NOT_STORED("gpu_global_fields_cache_not_stored","exportFieldsNotStoredMs", 37),
    CACHE_SKIPPED("gpu_film_log_cache_unavailable","exportFilmLogUnavailableMs", 38),
    HASH_TAIL("in_hash_tail","exportHashTailMs", 39),
    COPY_TAIL("in_copy_tail","exportCopyTailMs", 40),
    HASH_RESULT("in_result_hash","exportResultHashMs", 41),
    COPY_RESULT("in_result_copy","exportResultCopyMs", 42),
    FIELD_HIT("gpu_global_fields_cache_hit", "exportFieldsHitMs", 43),
    FIELD_SAVED("gpu_global_fields_cache_committed", "exportFieldsSavedMs", 44),
    FIELD_DISCARDED("gpu_global_fields_cache_discarded", "exportFieldsDiscardedMs", 45),
    CACHE_REPLAY("gpu_film_log_cache_corrupt_replayed", "exportFilmLogCorruptMs", 46),
    CACHE_SAVED("gpu_film_log_cache_committed", "exportFilmLogSavedMs", 47),
    CACHE_RETAINED("gpu_film_log_cache_retained", "exportFilmLogRetainedMs", 48),
    CACHE_DISCARDED("gpu_film_log_cache_not_stored", "exportFilmLogNotStoredMs", 49),
    FRONT_STREAMED("in_front_streamed", "exportFrontStreamedMs", 50),
    CACHE_HIT_ONLY("gpu_film_log_cache_hit_only", "exportFilmLogHitOnlyMs", 51),
    CACHE_REJECTED_GRID("gpu_film_log_cache_rejected_grid", "exportFilmLogGridRejectedMs", 52),
    PRINT_FROM_LOG("in_print_from_log", "exportPrintFromLogMs", 53),
    PHYSICAL("in_physical", "exportPhysicalMs", 54),
    // Nested within PHYSICAL. Fused axes count once, never as two dispatches.
    PHYSICAL_H("in_physical_h", "exportPhysicalHMs", 55),
    PHYSICAL_V("in_physical_v", "exportPhysicalVMs", 56),
    PHYSICAL_HV("in_physical_hv", "exportPhysicalHVMs", 57),
    PHYSICAL_ACCUMULATE("in_physical_accumulate", "exportPhysicalAccumulateMs", 58),
    SPATIAL_ENDPOINTS("in_spatial_endpoints", "exportSpatialEndpointsMs", 59),
    DIRECT_WRITE("in_direct_write", "exportDirectWriteMs", 60),
    DIRECT_GAMUT("in_direct_gamut", "exportDirectGamutMs", 61),
    LOG_SYNC("in_log_sync", "exportFilmLogSyncMs", 62),
    OUTPUT_SYNC("in_result_sync", "exportResultSyncMs", 63),
    IO_SYNC("in_io_sync", "exportIoSyncMs", 64),
    SURFACE("in_surface", "exportSurfaceMs", 65),
    OPTICS_SETUP("in_optics_setup", "exportOpticsSetupMs", 66),
    DIR_SETUP("in_dir_setup", "exportDirSetupMs", 67),
    COMMANDS("in_commands", "exportCommandsMs", 68),
    DEVICE_UPLOAD("in_upload", "exportUploadMs", 69),
    READBACK("in_readback", "exportReadbackMs", 70),
    DENSITY("in_density", "exportDensityWaitMs", 71),
    DIR("in_dir", "exportDirWaitMs", 72),
    GRAIN("in_grain", "exportGrainWaitMs", 73),
    OUTPUT("in_output", "exportOutputWaitMs", 74),
    FULL_CHAIN("gpu_full_chain","exportFullChainMs", 75),
    TILE_CHAIN("gpu_tiled_chain","exportTiledChainMs", 76),
    SCAN_PREVIEW("gpu_scan_preview","exportScanPreviewMs", 77),
    NEGATIVE_PREVIEW("negative_preview","exportNegativePreviewMs", 78),
    // The following times belong to the queue, never to native input.
    CAPTURE("app_capture","exportIntakeMs", 79),
    SNAPSHOT("app_snapshot","exportSnapshotMs", 80),
    SOURCE_PREVIEW("app_source_preview","exportSourcePreviewMs", 81),
    QUEUE_WAIT("app_queue","exportQueueWaitMs", 82),
    SOURCE_HASH("app_hash","exportSourceHashMs", 83),
    LOOKUP("app_lookup", "exportCacheLookupMs", 84),
    REPLAY("app_replay", "exportCacheReplayMs", 85),
    PLAN("app_plan", "exportPlanMs", 86),
    RENDER("app_render", "exportRenderMs", 87),
    SAVE("app_save", "exportEncodeAndSaveMs", 88),
    SCAN("app_scan", "exportScanSampleMs", 89),
    CLEANUP("app_cleanup", "exportCleanupMs", 90),
    NEGATIVE_RETRY("negative_preview_retry","exportNegativeRetryLaunchMs", 91),
    HISTORY_RENDER("app_history_render_overlap","exportHistoryRenderOverlapMs", 92),
    HISTORY_SAVE("app_history_save_overlap","exportHistorySaveOverlapMs", 93),
    HISTORY_TAIL("app_history_tail", "exportHistoryAfterMediaMs", 94),
    REMAINING_PREVIEW("app_preview_retry", "exportDelayedSourcePreviewMs", 95),
    FINAL_THUMBNAIL("app_final_thumbnail", "exportFinalThumbnailMs", 96),
    SOURCE_DECODE("app_decode","exportSourceDecodeMs", 97),
    PRE_BORDER("app_border","exportPreBorderMs", 98),
    HDR("app_hdr","exportHdrRenderMs", 99),
    COMPOSE("app_compose","exportComposeMs", 100),
    CACHE_STAGE("app_cache_stage","exportCacheStageMs", 101),
    LIVE_STILL("app_live_still","exportLiveStillMs", 102),
    LIVE_PAIR("app_live_pair","exportLivePairMs", 103),
    MEDIA_PUBLISH("app_media_publish","exportMediaPublishMs", 104),
    WORKER_COMMIT("app_worker_commit","exportRunToMediaMs", 105),
    USER_COMMIT("app_user_commit","exportClickToMediaMs", 106),
    USER_STOP("app_user_stop", "exportClickToStopMs", 107),
    USER_COMPLETED("app_user_completed", "exportClickToCompletedMs", 108),
    USER_DONE("app_user_done","exportClickToDoneMs", 109);


    // Dense rows also carry per-pass write data. Stable, explicit ids keep
    // the journal below 4 KiB even with every stage present at once. Older
    // short keys and full names are still accepted after app upgrades.
    internal val diskKey get()="x"+diskId
    internal val legacyDiskKey get()="x"+field.removePrefix("export").removeSuffix("Ms")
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
