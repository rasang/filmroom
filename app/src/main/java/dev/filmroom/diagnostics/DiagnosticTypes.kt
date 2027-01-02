package dev.filmroom.diagnostics

import dev.filmroom.engine.NativeMemoryPolicy
import dev.filmroom.engine.PreviewStageCacheOwner

/** No arbitrary messages, exceptions, filenames, URIs, or string key/value maps. */
enum class Operation { FINAL_PREVIEW, SESSION, RESTORE, IMPORT, PREVIEW_RENDER, PREVIEW_PRESENTATION, ORIGINAL_SPOOL, EXPORT_PLAN, EXPORT_RENDER, EXPORT_ENCODE, SHARE_DIAGNOSTICS, CLEANUP, ARCHIVED_PHOTO_ACCESS, RECIPE, BACKUP, HOME_MOTION, EXPORT_ATTEMPT }
enum class Stage { START, IMPORT_INPUT, DECODE_HEADER, DECODE_STRIPE, NATIVE_ENTER, NATIVE_PROGRESS, NATIVE_EXIT, ENCODE_START, ENCODE_PROGRESS, MEDIA_INSERTED, MEDIA_COMMITTED, CANCEL_REQUESTED, CLEANUP, ERROR, PREVIOUS_UNFINISHED, END }
enum class NegativeProducerStatus {
    PENDING, READY, SKIPPED_BUDGET, SKIPPED_GRID, SKIPPED_DISK, SKIPPED_BUSY, SKIPPED_KERNEL,
    FAILED, CANCELLED, NOT_APPLICABLE;
    companion object {
        fun fromFile(value:String?) = entries.firstOrNull { it.name.lowercase()==value }
    }
}
enum class NegativeFrame { EARLY, EXACT, LEGACY }
data class NegativePreviewDetails(
    val early:NegativeProducerStatus?=null,
    val exact:NegativeProducerStatus?=null,
    val drawn:NegativeFrame?=null
) {
    fun fields()=buildMap {
        early?.let{put("negativePreviewEarly",it.name)}
        exact?.let{put("negativePreviewExact",it.name)}
        drawn?.let{put("negativePreviewDrawn",it.name)}
    }
    companion object {
        fun parse(fields:Map<String,String>)=NegativePreviewDetails(
            NegativeProducerStatus.entries.firstOrNull{it.name==fields["negativePreviewEarly"]},
            NegativeProducerStatus.entries.firstOrNull{it.name==fields["negativePreviewExact"]},
            NegativeFrame.entries.firstOrNull{it.name==fields["negativePreviewDrawn"]}
        ).takeIf{it.early!=null || it.exact!=null || it.drawn!=null}
    }
}
enum class NegativePreviewOutcome { SUCCESS, BUDGET_SKIP, FAILURE, CANCELLED, NOT_APPLICABLE }
enum class Outcome { SUCCESS, CANCELLED, FAILED, ABANDONED }
enum class ErrorCode { GPU_COMPLETION_UNCERTAIN, ENGINE_UNAVAILABLE, INVALID_ARGUMENT, UNSUPPORTED_FORMAT, DECODE_FAILED, MEMORY_LIMIT, DISK_SPACE, RENDER_FAILED, ENCODE_FAILED, PERMISSION_LOST, CLEANUP_UNCERTAIN, CANCELLED, PREVIOUS_TERMINATION_UNCERTAIN, UNKNOWN, BACKUP_LINK_MISSING, BACKUP_MEDIA_MISSING, BACKUP_MEDIA_IDENTITY_MISMATCH }
enum class FilmProfile(val id: String) {
    KODAK_TRI_X_400("kodak_tri_x_400"),
    KODAK_TMAX_100("kodak_tmax_100"),
    FUJIFILM_NEOPAN_ACROS_100_II("fujifilm_neopan_acros_100_ii"),
    ILFORD_HP5_PLUS_400("ilford_hp5_plus_400"),
    CINESTILL_800T("cinestill_800t"),
    KODAK_DOUBLEX_5222("kodak_doublex"),
    KODAK_TRIX_7266("kodak_trix"),
    C200("fujifilm_c200"),
    FUJIFILM_PRO_400H("fujifilm_pro_400h"),
    FUJIFILM_PROVIA_100F("fujifilm_provia_100f"),
    FUJIFILM_VELVIA_100("fujifilm_velvia_100"),
    FUJIFILM_XTRA_400("fujifilm_xtra_400"),
    KODAK_EKTACHROME_100("kodak_ektachrome_100"),
    KODAK_EKTAR_100("kodak_ektar_100"),
    GOLD_200("kodak_gold_200"),
    KODAK_KODACHROME_64("kodak_kodachrome_64"),
    KODAK_PORTRA_160("kodak_portra_160"),
    PORTRA_400("kodak_portra_400"),
    KODAK_PORTRA_800("kodak_portra_800"),
    KODAK_PORTRA_800_PUSH1("kodak_portra_800_push1"),
    KODAK_PORTRA_800_PUSH2("kodak_portra_800_push2"),
    KODAK_ULTRAMAX_400("kodak_ultramax_400"),
    KODAK_VERITA_200D("kodak_verita_200d"),
    KODAK_VISION3_200T("kodak_vision3_200t"),
    KODAK_VISION3_250D("kodak_vision3_250d"),
    KODAK_VISION3_500T("kodak_vision3_500t"),
    KODAK_VISION3_50D("kodak_vision3_50d"),
    // BEGIN GENERATED IMPORTED DIAGNOSTIC IDS
    KODAK_PORTRA_160NC("kodak_portra_160nc"),
    KODAK_PORTRA_160VC("kodak_portra_160vc"),
    KODAK_PORTRA_400NC("kodak_portra_400nc"),
    KODAK_PORTRA_400VC("kodak_portra_400vc"),
    KODAK_ULTRA_COLOR_100UC("kodak_ultra_color_100uc"),
    KODAK_ULTRA_COLOR_400UC("kodak_ultra_color_400uc"),
    KODAK_EKTAPRESS_PJ100("kodak_ektapress_pj100"),
    KODAK_EKTAPRESS_PJ800("kodak_ektapress_pj800"),
    KODAK_PRO_100("kodak_pro_100"),
    KODAK_PRO_400MC("kodak_pro_400mc"),
    KODAK_SUPRA_200("kodak_supra_200"),
    KODAK_SUPRA_400("kodak_supra_400"),
    KODAK_ROYAL_SUPRA_200("kodak_royal_supra_200"),
    KODAK_ROYAL_SUPRA_400("kodak_royal_supra_400"),
    KODAK_ROYAL_GOLD_100("kodak_royal_gold_100"),
    KODAK_ROYAL_GOLD_200("kodak_royal_gold_200"),
    KODAK_ROYAL_GOLD_400("kodak_royal_gold_400"),
    KODAK_PORTRA_100T("kodak_portra_100t"),
    KODAK_PROFOTO_100("kodak_profoto_100"),
    KODAK_VERICOLOR_III("kodak_vericolor_iii"),
    KODAK_HIGH_DEFINITION_200("kodak_high_definition_200"),
    KODAK_HIGH_DEFINITION_400("kodak_high_definition_400"),
    KODAK_PRO_IMAGE_100("kodak_pro_image_100"),
    FUJIFILM_PRO_160S("fujifilm_pro_160s"),
    FUJIFILM_PRO_160C("fujifilm_pro_160c"),
    FUJIFILM_NPL_160("fujifilm_npl_160"),
    FUJIFILM_PRO_800Z("fujifilm_pro_800z"),
    FUJIFILM_SUPERIA_REALA("fujifilm_superia_reala"),
    FUJIFILM_SUPERIA_100("fujifilm_superia_100"),
    FUJIFILM_SUPERIA_200("fujifilm_superia_200"),
    FUJIFILM_TRUE_DEFINITION_400("fujifilm_true_definition_400"),
    FUJIFILM_SUPERIA_XTRA_800("fujifilm_superia_xtra_800"),
    FUJIFILM_SUPERIA_1600("fujifilm_superia_1600"),
    FUJIFILM_NEXIA_A200("fujifilm_nexia_a200"),
    FUJIFILM_NEXIA_400("fujifilm_nexia_400"),
    FUJIFILM_NEXIA_800("fujifilm_nexia_800"),
    FUJIFILM_200("fujifilm_200"),
    FUJIFILM_400("fujifilm_400"),
    KODAK_EKTACHROME_64("kodak_ektachrome_64"),
    KODAK_EKTACHROME_64T("kodak_ektachrome_64t"),
    KODAK_EKTACHROME_100_PLUS("kodak_ektachrome_100_plus"),
    KODAK_EKTACHROME_E100VS("kodak_ektachrome_e100vs"),
    KODAK_EKTACHROME_E100G("kodak_ektachrome_e100g"),
    KODAK_EKTACHROME_E200("kodak_ektachrome_e200"),
    KODAK_EKTACHROME_160T("kodak_ektachrome_160t"),
    KODAK_EKTACHROME_320T("kodak_ektachrome_320t"),
    KODAK_EKTACHROME_400X("kodak_ektachrome_400x"),
    KODAK_EKTACHROME_P1600("kodak_ektachrome_p1600"),
    KODAK_ELITE_CHROME_EXTRA_COLOR_100("kodak_elite_chrome_extra_color_100"),
    KODAK_ELITE_CHROME_200("kodak_elite_chrome_200"),
    KODAK_ELITE_CHROME_400("kodak_elite_chrome_400"),
    KODAK_KODACHROME_25("kodak_kodachrome_25"),
    KODAK_KODACHROME_200("kodak_kodachrome_200"),
    KODAK_EKTACHROME_E100_2("kodak_ektachrome_e100_2"),
    KODAK_EKTACHROME_100D_7294("kodak_ektachrome_100d_7294"),
    FUJIFILM_VELVIA_50("fujifilm_velvia_50"),
    FUJIFILM_VELVIA_100F("fujifilm_velvia_100f"),
    FUJIFILM_ASTIA_100F("fujifilm_astia_100f"),
    FUJIFILM_PROVIA_400F("fujifilm_provia_400f"),
    FUJIFILM_64T_TYPE_II("fujifilm_64t_type_ii"),
    FUJIFILM_SENSIA_100("fujifilm_sensia_100"),
    FUJIFILM_SENSIA_200("fujifilm_sensia_200"),
    FUJIFILM_SENSIA_400("fujifilm_sensia_400"),
    KODAK_VISION2_50D("kodak_vision2_50d"),
    KODAK_VISION2_100T("kodak_vision2_100t"),
    KODAK_VISION2_200T("kodak_vision2_200t"),
    KODAK_VISION2_250D("kodak_vision2_250d"),
    KODAK_VISION2_500T("kodak_vision2_500t"),
    KODAK_VISION2_EXPRESSION_500T("kodak_vision2_expression_500t"),
    KODAK_VISION_200T("kodak_vision_200t"),
    KODAK_VISION_250D("kodak_vision_250d"),
    KODAK_VISION_320T("kodak_vision_320t"),
    KODAK_VISION_500T("kodak_vision_500t"),
    KODAK_VISION_500T_5263("kodak_vision_500t_5263"),
    KODAK_VISION_800T("kodak_vision_800t"),
    FUJIFILM_ETERNA_250("fujifilm_eterna_250"),
    FUJIFILM_ETERNA_250D("fujifilm_eterna_250d"),
    FUJIFILM_F_64D("fujifilm_f_64d"),
    FUJIFILM_REALA_500D("fujifilm_reala_500d"),
    FUJIFILM_ETERNA_VIVID_160("fujifilm_eterna_vivid_160"),
    FUJIFILM_ETERNA_400("fujifilm_eterna_400"),
    FUJIFILM_ETERNA_500("fujifilm_eterna_500"),
    ILFORD_PAN_F_PLUS_50("ilford_pan_f_plus_50"),
    ILFORD_FP4_PLUS_125("ilford_fp4_plus_125"),
    ILFORD_DELTA_100("ilford_delta_100"),
    ILFORD_DELTA_400("ilford_delta_400"),
    ILFORD_DELTA_3200("ilford_delta_3200"),
    ILFORD_SFX_200("ilford_sfx_200"),
    ILFORD_XP2_SUPER_400("ilford_xp2_super_400"),
    ILFORD_ORTHO_PLUS_80("ilford_ortho_plus_80"),
    KODAK_TMAX_400("kodak_tmax_400"),
    KODAK_TMAX_P3200("kodak_tmax_p3200"),
    KODAK_PLUS_X_125("kodak_plus_x_125"),
    KODAK_DOUBLE_X_5222("kodak_double_x_5222"),
    FUJIFILM_NEOPAN_400("fujifilm_neopan_400"),
    FUJIFILM_NEOPAN_1600("fujifilm_neopan_1600"),
    // END GENERATED IMPORTED DIAGNOSTIC IDS
    ;
    companion object { fun fromId(id: String): FilmProfile? = entries.firstOrNull { it.id == id } }
}
enum class PaperProfile(val id: String) {
    ILFORD_MULTIGRADE_IV_RC("ilford_multigrade_iv_rc"),
    KODAK_2302("kodak_2302"),
    CRYSTAL_ARCHIVE_II("fujifilm_crystal_archive_typeii"),
    KODAK_2383("kodak_2383"),
    KODAK_2393("kodak_2393"),
    KODAK_EKTACOLOR_EDGE("kodak_ektacolor_edge"),
    KODAK_ENDURA_PREMIER("kodak_endura_premier"),
    PORTRA_ENDURA("kodak_portra_endura"),
    SUPRA_ENDURA("kodak_supra_endura"),
    KODAK_ULTRA_ENDURA("kodak_ultra_endura");
    companion object { fun fromId(id: String): PaperProfile? = entries.firstOrNull { it.id == id } }
}
enum class OutputColorProfile(val id:String) { SRGB("sRGB"), DISPLAY_P3("Display P3"), ADOBE_RGB("Adobe RGB (1998)"); companion object {fun fromId(id:String):OutputColorProfile?=entries.firstOrNull{it.id==id}} }
enum class PrintIlluminant(val id:String) { TH_KG3("TH-KG3"), D50("D50"), D55("D55"), D65("D65"); companion object {fun fromId(id:String):PrintIlluminant?=entries.firstOrNull{it.id==id}} }
enum class MeteringMode(val id:String) { AVERAGE("average"), MEDIAN("median"), CENTER_WEIGHTED("center_weighted"), PARTIAL("partial"), MATRIX("matrix"), MULTI_ZONE("multi_zone"), HIGHLIGHT_WEIGHTED("highlight_weighted"); companion object {fun fromId(id:String):MeteringMode?=entries.firstOrNull{it.id==id}} }
enum class OutputRoute(val id:String) { PRINT("print"), DIRECT("direct"); companion object {fun fromId(id:String):OutputRoute?=entries.firstOrNull{it.id==id}} }
enum class DiffusionProfile(val id:String) {
    OFF("off"), GLIMMERGLASS("glimmerglass"), BLACK_PRO_MIST("black_pro_mist"), PRO_MIST("pro_mist"), CINEBLOOM("cinebloom");
    companion object {fun fromId(id:String):DiffusionProfile?=entries.firstOrNull{it.id==id}}
}
enum class HalationColor(val id:String) { STOCK("stock"), RED("red"), AMBER("amber"), NEUTRAL("neutral"); companion object {fun fromId(id:String)=entries.firstOrNull{it.id==id}} }
enum class NativePhase(val id:String,private val labelId:Int) {
    SETUP("setup",dev.filmroom.R.string.text_652bd8e2b42a), AUTO_EXPOSURE("auto_exposure",dev.filmroom.R.string.text_7b5d2a09babd), HIGHLIGHT_BOOST("highlight_boost",dev.filmroom.R.string.text_6ff3e6e82562), CAMERA_BLUR("camera_blur",dev.filmroom.R.string.text_99ccd913c2c3), SCAN_BLUR("scan_blur",dev.filmroom.R.string.text_1a8fd554611b), SCAN_GLARE("scan_glare",dev.filmroom.R.string.text_c08900693d28), GRAIN_MICROSTRUCTURE("grain_microstructure",dev.filmroom.R.string.text_28dfadf63de0), PRINT_DIFFUSION("print_diffusion",dev.filmroom.R.string.text_6a36379e12c4), CAMERA_DIFFUSION("camera_diffusion",dev.filmroom.R.string.text_bab826d7cea1), FILM_EXPOSURE("film_exposure",dev.filmroom.R.string.text_ee5e1f321d0c),
    FILM_SCATTER("film_scatter",dev.filmroom.R.string.text_e29e511b19c8), FILM_HALATION("film_halation",dev.filmroom.R.string.text_0caa7cb6bf14),
    FILM_LOG("film_log",dev.filmroom.R.string.text_a3a8c53854e3), FILM_DENSITY("film_density",dev.filmroom.R.string.text_e010cca5a693),
    DIR_DIFFUSION("dir_diffusion",dev.filmroom.R.string.text_c3d62fb6dc52), DIR_DEVELOP("dir_develop",dev.filmroom.R.string.text_63dc46ef8527),
    GRAIN_SAMPLING("grain_sampling",dev.filmroom.R.string.text_6817024599e0), GRAIN_CLOUD("grain_cloud",dev.filmroom.R.string.text_b6ccbb59ff43),
    GRAIN_BLUR("grain_blur",dev.filmroom.R.string.text_465b9d003092), PRINTING_SCANNING("printing_scanning",dev.filmroom.R.string.text_6534faa7428f), SCAN_SHARPEN("scan_sharpen",dev.filmroom.R.string.text_6fb121b28fdd), GPU_FULL_CHAIN("gpu_full_chain",dev.filmroom.R.string.gpu_phase_full_chain), GPU_BANDED_CHAIN("gpu_banded_chain",dev.filmroom.R.string.gpu_phase_banded_chain), GPU_TILED_CHAIN("gpu_tiled_chain",dev.filmroom.R.string.gpu_phase_tiled_chain), GPU_DIFFUSION_PREPASS("gpu_diffusion_prepass",dev.filmroom.R.string.gpu_phase_prepass), COMPLETE("complete",dev.filmroom.R.string.text_93b5664a205f);
    val chinese:String get()=dev.filmroom.i18n.L10n.text(labelId)
    companion object {fun fromId(id:String):NativePhase?=entries.firstOrNull{it.id==id}}
}
class OperationId internal constructor(val value: Long)

/** Invalid numeric values are omitted, not logged or converted into arbitrary text. */
data class SafeInfo(
    val width: Int? = null, val height: Int? = null,
    val durationMs: Long? = null,
    val previewTiming: PreviewTimingSnapshot? = null,
    val previewIo: PreviewIoTiming? = null,
    val previewRefined: RefinedPreviewDiagnostics? = null,
    val detailTiming: DetailTimingSnapshot? = null,
    val previewFailureStage: PreviewFailureStage? = null,
    val previewExceptionType: PreviewExceptionType? = null,
    val previewFailureReason: PreviewFailureReason? = null,
    val previewCleanupExceptionType: PreviewExceptionType? = null,
    val negativePreviewOutcome: NegativePreviewOutcome? = null,
    val negativePreviewDetails: NegativePreviewDetails? = null,
    val previewPreparationMs: Long? = null, val previewAllocationMs: Long? = null, val previewJniWallMs: Long? = null,
    // Per-request constructor work and current bounded retained-cache bytes.
    val preparedPipelinePrepareMs:Long? = null,
    val preparedFrontHits:Long? = null,
    val preparedFrontMisses:Long? = null,
    val preparedFrontBuildNanoseconds:Long? = null,
    val preparedCalibrationHits:Long? = null,
    val preparedCalibrationMisses:Long? = null,
    val preparedCalibrationBuildNanoseconds:Long? = null,
    val preparedCacheLiveBytes:Long? = null,
    val preparedCacheRetainedBytes:Long? = null,
    val preparedCalibrationRetainedBytes:Long? = null,
    val prewarmAttempts:Long? = null,
    val prewarmSkipped:Long? = null,
    val prewarmNativeAttempts:Long? = null,
    val prewarmPublished:Long? = null,
    val prewarmUsed:Long? = null,
    val prewarmWasted:Long? = null,
    val prewarmNativeSkipped:Long? = null,
    val prewarmCancelled:Long? = null,
    val previewFilmLogCacheHit:Boolean? = null, val previewFilmLogRetained:Boolean? = null,
    val previewCorrectedDensityCacheHit:Boolean? = null, val previewCorrectedDensityRetained:Boolean? = null,
    val previewFilmLogPrefixMs:Long? = null, val previewFilmLogSuffixMs:Long? = null,
    val previewScienceCacheHit:Boolean? = null, val previewScienceCacheBytes:Long? = null,
    val previewNativePrepareMs:Long? = null, val previewNativeScienceMs:Long? = null, val previewNativeFinishMs:Long? = null,
    val javaUsedBytes: Long? = null, val javaMaxBytes: Long? = null, val nativeAllocatedBytes: Long? = null,
    val completedUnits: Long? = null, val totalUnits: Long? = null,
    val cleanupRemoved: Long? = null, val cleanupUnresolved: Long? = null,
    val memoryBudgetMiB: Int? = null, val estimatedWorkingBytes: Long? = null,
    val film: FilmProfile? = null, val paper: PaperProfile? = null,
    val brightness: Double? = null, val filmExposure: Double? = null,
    val meteredEv: Double? = null,
    val contrast: Double? = null, val warmth: Double? = null, val saturation: Double? = null,
    val grain: Double? = null, val grainSize: Double? = null,
    val halation: Double? = null, val halationSize: Double? = null,
    val diffusionFilter: DiffusionProfile? = null,
    val diffusionStrength: Double? = null, val diffusionSize: Double? = null,
    val printYellow: Double? = null, val printMagenta: Double? = null, val preflash: Double? = null,
    val scanSharpenAmount: Double? = null, val scanSharpenRadius: Double? = null,
    val filmFormatMm: Double? = null,
    val lensBlurUm: Double? = null,
    val scanBlur: Double? = null,
    val scatterAmount: Double? = null,
    val scatterSize: Double? = null,
    val halationBounces: Long? = null,
    val halationDecay: Double? = null,
    val halationNormalize: Boolean? = null,
    val dirAmount: Double? = null,
    val dirDiffusionUm: Double? = null,
    val dirSameLayer: Double? = null,
    val dirInterLayer: Double? = null,
    val grainSublayers: Boolean? = null,
    val grainLayers: Long? = null,
    val grainBlur: Double? = null,
    val grainDyeCloud: Double? = null,
    val grainUniformity: Double? = null,
    val outputRoute: OutputRoute? = null,
    val useGpu: Boolean? = null,
    val outputColorSpace: OutputColorProfile? = null,
    val outputGamut: Boolean? = null,
    val printExposureEv: Double? = null,
    val printIlluminant: PrintIlluminant? = null,
    val printCompensation: Boolean? = null,
    val normalizePrintExposure: Boolean? = null,
    val preflashYellow: Double? = null,
    val preflashMagenta: Double? = null,
    val scanWhiteCorrection: Boolean? = null,
    val scanBlackCorrection: Boolean? = null,
    val scanWhiteLevel: Double? = null,
    val scanBlackLevel: Double? = null,
    val autoExposure: Boolean? = null,
    val metering: MeteringMode? = null,
    val highlightBoostEv: Double? = null,
    val highlightBoostRange: Double? = null,
    val highlightProtectEv: Double? = null,
    val scanGlarePercent: Double? = null,
    val scanGlareRoughness: Double? = null,
    val scanGlareBlur: Double? = null,
    val grainClumpSizeUm: Double? = null,
    val grainClumpStrengthNm: Double? = null,
    val printDiffusionFilter: DiffusionProfile? = null,
    val printDiffusionStrength: Double? = null,
    val printDiffusionSize: Double? = null,
    val neutralFiltersFromDatabase: Boolean? = null,
    val neutralCyan: Double? = null,
    val neutralMagenta: Double? = null,
    val neutralYellow: Double? = null,
    val filmGamma: Double? = null,
    val paperGamma: Double? = null,
    val paperGammaFast: Double? = null,
    val paperGammaSlow: Double? = null,
    val paperGammaRed: Double? = null,
    val paperGammaGreen: Double? = null,
    val paperGammaBlue: Double? = null,
    val paperDeveloperExhaustion: Double? = null,
    val filmDevelopmentTime: Double? = null,
    val paperDevelopmentTime: Double? = null,
    val grainRedScale: Double? = null,
    val grainGreenScale: Double? = null,
    val grainBlueScale: Double? = null,
    val halationColor: HalationColor? = null,
    val exportAttempt: Long? = null,
    val exportStageTimes: Map<ExportStageTime, Double> = emptyMap(),
    val exportPoolStatus: ExportPoolStatus? = null,
    val exportWorkers: Long? = null,
    val exportWorkerCap: Long? = null,
    val exportAdmissionWaitMs: Double? = null,
    val exportInteractiveWaits: Long? = null,
    val exportInteractiveSerialChunks: Long? = null,
    val exportParallelChunks: Long? = null,
    val exportSerialChunks: Long? = null,
    val exportInteractiveWaitMs: Double? = null,
    val gpuRequested: Boolean? = null,
    val gpuActive: Boolean? = null,
    val gpuBackend: GpuBackend? = null,
    val gpuStage: GpuStage? = null,
    val gpuFamily: GpuFamily? = null,
    val gpuAdapterModel: Int? = null,
    val gpuBatches: Long? = null,
    val gpuBindGroups: GpuBindGroups? = null,
    val gpuExportCounters: GpuExportCounters? = null,
    val runtime: DiagnosticRuntime? = null,
    val spectralPrewarm: SpectralPrewarmInfo? = null,
    val gpuTileCoreWidth:Long?=null, val gpuTileCoreHeight:Long?=null,
    val gpuTileExpandedWidth:Long?=null, val gpuTileExpandedHeight:Long?=null,
    val gpuTilePhase:GpuTilePhase?=null, val gpuHalo:Long?=null, val gpuExpandedRatio:Double?=null, val gpuPlanBytes:Long?=null, val gpuReservedBytes:Long?=null,
    val gpuMapTimeoutElapsedMs:Double?=null, val gpuMapPollCount:Long?=null, val gpuMapMaxPollMs:Double?=null, val gpuMapMaxSleepMs:Double?=null, val gpuMapCompletedMaps:Long?=null, val gpuMapExpectedMaps:Long?=null, val gpuHalationComponent:Long?=null, val gpuHalationChannel:Long?=null, val gpuHalationRadius:Long?=null, val gpuHalationTileWidth:Long?=null, val gpuHalationTileHeight:Long?=null,
    val gpuFallbacks: Long? = null,
    val gpuReason: GpuReason? = null,
    val gpuSelfTest: Boolean? = null,
    val gpuNumericGuard: Boolean? = null,
    val gpuFailureKind:GpuFailureKind?=null, val gpuSubmitMs:Double?=null, val gpuPollMs:Double?=null, val gpuMapWaitMs:Double?=null,
    val gpuWorkPhase:GpuWorkPhase?=null, val gpuFailedPhase:GpuWorkPhase?=null,
    val gpuTileIndex:Long?=null, val gpuTileTotal:Long?=null, val gpuBatchIndex:Long?=null, val gpuCompletedSubmits:Long?=null,
    val gpuBatchElapsedMs:Double?=null, val gpuChainWaitMs:Double?=null, val gpuFailedElapsedMs:Double?=null,
    val seed: Long? = null,
    val previousOperation: Operation? = null,
    val nativePhase: NativePhase? = null,
    val nativePass: Long? = null,
    val nativeEngineCode: NativeEngineCode? = null,
    val nativeEngineStage: NativeEngineStage? = null,
    val codecCode: CodecErrorCode? = null,
    val codecStage: CodecStage? = null,
    val rawTechnical: RawTechnicalInfo? = null,
    val codecDetail: CodecDiagnosticDetail? = null,
    val importDiagnostic: ImportDiagnosticInfo? = null,
    val sessionRecovery: SessionRecoveryInfo? = null,
    val metadataIssues: List<MetadataIssue> = emptyList(),
    val metadataPhase: MetadataIssuePhase? = null,
    val gps: GpsDiagnosticInfo? = null,
    val captureTimeBasis: MetadataDateBasis? = null,
    val previewSourceToken: Long? = null,
    val previewGeneration: Long? = null,
    val previewOriginGeneration: Long? = null,
    val previewScienceFingerprint: Long? = null,
    val previewKind: PreviewFrameKind? = null,
    val previewOriginKind: PreviewFrameKind? = null,
    val previewDisposition: PreviewDisposition? = null,
    val previewNativeCompleted: Boolean? = null,
    val previewSuppressed: Long? = null,
    val previewObservedElapsedMs: Long? = null,
    val encodedPayloadCacheHit:Boolean?=null, val encodedPayloadCacheBytes:Long?=null,
    val encodedPayloadSourceBackend:GpuBackend?=null,
    val diagnosticSuppressedEvents: Long? = null,
    val diagnosticQueueRejectedEnqueues: Long? = null,
    val recipe: RecipeDiagnosticInfo? = null,
    val backup: BackupDiagnosticInfo? = null,
    val effectExport: EffectExportDiagnosticInfo? = null,
    val motionPreview: MotionPreviewDiagnosticInfo? = null,
    val motionInput: MotionInputDiagnosticInfo? = null,
    val homeMotion: HomeMotionDiagnosticInfo? = null,
    val photoRelink: PhotoRelinkDiagnosticInfo? = null,
) {
    internal fun fields(): Map<String, String> = typedFields().mapValues { it.value.toString() }

    /** Keep primitive types until JSON output; adding an enum cannot create bare JSON tokens. */
    internal fun typedFields(): Map<String, Any> = linkedMapOf<String, Any>().apply {
        fun integer(key: String, value: Long?, max: Long, min: Long = 0) { if (value != null && value in min..max) put(key, value) }
        fun decimal(key: String, value: Double?, min: Double, max: Double) {
            if (value != null && value.isFinite() && value in min..max) put(key, value)
        }
        integer("previewSourceToken",previewSourceToken,Long.MAX_VALUE,1)
        integer("previewGeneration",previewGeneration,Long.MAX_VALUE,1)
        integer("previewOriginGeneration",previewOriginGeneration,Long.MAX_VALUE,1)
        integer("previewScienceFingerprint",previewScienceFingerprint,Long.MAX_VALUE)
        integer("previewSuppressed",previewSuppressed,1_000_000)
        integer("previewObservedElapsedMs",previewObservedElapsedMs,Long.MAX_VALUE)
        previewKind?.let{put("previewKind",it.name)}
        previewOriginKind?.let{put("previewOriginKind",it.name)}
        previewDisposition?.let{put("previewDisposition",it.name)}
        previewNativeCompleted?.let{put("previewNativeCompleted",it)}
        integer("width", width?.toLong(), 30_000, 1); integer("height", height?.toLong(), 30_000, 1)
        integer("durationMs", durationMs, 7L * 24 * 60 * 60 * 1000)
        integer("diagnosticSuppressedEvents", diagnosticSuppressedEvents, 1_000_000)
        integer("diagnosticQueueRejectedEnqueues", diagnosticQueueRejectedEnqueues, 1_000_000)
        recipe?.fields()?.let { putAll(it) }
        backup?.fields()?.let { putAll(it) }
        effectExport?.fields()?.let { putAll(it) }
        motionPreview?.fields()?.let { putAll(it) }
        motionInput?.fields()?.let { putAll(it) }
        homeMotion?.fields()?.let { putAll(it) }
        photoRelink?.fields()?.let { putAll(it) }
        previewTiming?.fields()?.let { putAll(it) }
        previewIo?.fields()?.let { putAll(it) }
        previewRefined?.fields()?.let { putAll(it) }
        detailTiming?.fields()?.let { putAll(it) }
        previewFailureStage?.let { put("previewFailureStage",it.name) }
        previewExceptionType?.let { put("previewExceptionType",it.name) }
        previewFailureReason?.let { put("previewFailureReason",it.name) }
        previewCleanupExceptionType?.let { put("previewCleanupExceptionType",it.name) }
        negativePreviewOutcome?.let{put("negativePreviewOutcome",it.name)}
        negativePreviewDetails?.let{putAll(it.fields())}
        integer("preparedPipelinePrepareMs", preparedPipelinePrepareMs, 604_800_000)
        integer("preparedFrontHits", preparedFrontHits, 1_800_000_000)
        integer("preparedFrontMisses", preparedFrontMisses, 1_800_000_000)
        integer("preparedFrontBuildNanoseconds", preparedFrontBuildNanoseconds, 604_800_000_000_000)
        integer("preparedCalibrationHits", preparedCalibrationHits, 1_800_000_000)
        integer("preparedCalibrationMisses", preparedCalibrationMisses, 1_800_000_000)
        integer("preparedCalibrationBuildNanoseconds", preparedCalibrationBuildNanoseconds, 604_800_000_000_000)
        integer("preparedCacheLiveBytes", preparedCacheLiveBytes, dev.filmroom.engine.PreparedAssetsOwner.BYTES)
        integer("preparedCacheRetainedBytes", preparedCacheRetainedBytes, dev.filmroom.engine.PreparedAssetsOwner.BYTES)
        integer("preparedCalibrationRetainedBytes", preparedCalibrationRetainedBytes, 8L*1024*1024)
        integer("prewarmAttempts", prewarmAttempts, 1_800_000_000)
        integer("prewarmSkipped", prewarmSkipped, 1_800_000_000)
        integer("prewarmNativeAttempts", prewarmNativeAttempts, 1_800_000_000)
        integer("prewarmPublished", prewarmPublished, 1_800_000_000)
        integer("prewarmUsed", prewarmUsed, 1_800_000_000)
        integer("prewarmWasted", prewarmWasted, 1_800_000_000)
        integer("prewarmNativeSkipped", prewarmNativeSkipped, 1_800_000_000)
        integer("prewarmCancelled", prewarmCancelled, 1_800_000_000)
        integer("previewPreparationMs", previewPreparationMs, 604_800_000)
        integer("previewAllocationMs", previewAllocationMs, 604_800_000)
        integer("previewJniWallMs", previewJniWallMs, 604_800_000)
        encodedPayloadCacheHit?.let{put("encodedPayloadCacheHit",it)}
        integer("encodedPayloadCacheBytes",encodedPayloadCacheBytes,32L*1024*1024)
        encodedPayloadSourceBackend?.let{put("encodedPayloadSourceBackend",it.id)}
        previewFilmLogCacheHit?.let{put("previewFilmLogCacheHit",it)}
        previewFilmLogRetained?.let{put("previewFilmLogRetained",it)}
        previewCorrectedDensityCacheHit?.let{put("previewCorrectedDensityCacheHit",it)}
        previewCorrectedDensityRetained?.let{put("previewCorrectedDensityRetained",it)}
        integer("previewFilmLogPrefixMs",previewFilmLogPrefixMs,604_800_000)
        integer("previewFilmLogSuffixMs",previewFilmLogSuffixMs,604_800_000)
        previewScienceCacheHit?.let{put("previewScienceCacheHit",it)}
        integer("previewScienceCacheBytes",previewScienceCacheBytes,previewCacheLimit(get(REFINED_RESERVE) as? Long))
        integer("previewNativePrepareMs",previewNativePrepareMs,604_800_000)
        integer("previewNativeScienceMs",previewNativeScienceMs,604_800_000)
        integer("previewNativeFinishMs",previewNativeFinishMs,604_800_000)
        integer("javaUsedBytes", javaUsedBytes, 1L shl 40); integer("javaMaxBytes", javaMaxBytes, 1L shl 40)
        integer("nativeAllocatedBytes", nativeAllocatedBytes, 1L shl 40)
        integer("completedUnits", completedUnits, 1_800_000_000L); integer("totalUnits", totalUnits, 1_800_000_000L)
        integer("cleanupRemoved", cleanupRemoved, 1_000_000); integer("cleanupUnresolved", cleanupUnresolved, 1_000_000)
        integer("memoryBudgetMiB", memoryBudgetMiB?.takeIf{NativeMemoryPolicy.validRefinementBudget(it,NativeMemoryPolicy.ZOOM_REFINED_MAX_EDGE)}?.toLong(), 1024, 128)
        integer("estimatedWorkingBytes", estimatedWorkingBytes, 1L shl 40)
        film?.let { put("film", it.id) }; paper?.let { put("paper", it.id) }
        decimal("meteredEv", meteredEv, -64.0, 64.0)
        decimal("brightness", brightness, -2.0, 2.0); decimal("filmExposure", filmExposure, -4.0, 4.0)
        decimal("contrast", contrast, 0.5, 1.5); decimal("warmth", warmth, -1.0, 1.0); decimal("saturation", saturation, 0.0, 2.0)
        decimal("grain", grain, 0.0, 2.0); decimal("grainSize", grainSize, 0.25, 3.0)
        decimal("halation", halation, 0.0, 2.0); decimal("halationSize", halationSize, 0.25, 3.0)
        diffusionFilter?.let{put("diffusionFilter",it.id)}
        decimal("diffusionStrength",diffusionStrength,0.0,2.0);decimal("diffusionSize",diffusionSize,0.25,2.0)
        decimal("printYellow",printYellow,-30.0,30.0);decimal("printMagenta",printMagenta,-30.0,30.0)
        decimal("preflash",preflash,0.0,0.2)
        decimal("scanSharpenAmount",scanSharpenAmount,0.0,2.0);decimal("scanSharpenRadius",scanSharpenRadius,0.2,3.0)
        decimal("filmFormatMm",filmFormatMm,8.0,120.0)
        decimal("lensBlurUm",lensBlurUm,0.0,100.0)
        decimal("scanBlur",scanBlur,0.0,3.0)
        decimal("scatterAmount",scatterAmount,0.0,2.0)
        decimal("scatterSize",scatterSize,0.25,3.0)
        integer("halationBounces",halationBounces,5L,1L)
        decimal("halationDecay",halationDecay,0.0,1.0)
        halationNormalize?.let{put("halationNormalize",it)}
        decimal("dirAmount",dirAmount,0.0,2.0)
        decimal("dirDiffusionUm",dirDiffusionUm,0.0,100.0)
        decimal("dirSameLayer",dirSameLayer,0.0,2.0)
        decimal("dirInterLayer",dirInterLayer,0.0,2.0)
        grainSublayers?.let{put("grainSublayers",it)}
        integer("grainLayers",grainLayers,4L,1L)
        decimal("grainBlur",grainBlur,0.0,2.0)
        decimal("grainDyeCloud",grainDyeCloud,0.0,3.0)
        decimal("grainUniformity",grainUniformity,0.5,1.0)
        outputRoute?.let{put("outputRoute",it.id)}
        useGpu?.let{put("useGpu",it)}
        outputColorSpace?.let{put("outputColorSpace",it.id)}
        outputGamut?.let{put("outputGamut",it)}
        decimal("printExposureEv",printExposureEv,-4.0,4.0)
        printIlluminant?.let{put("printIlluminant",it.id)}
        printCompensation?.let{put("printCompensation",it)}
        normalizePrintExposure?.let{put("normalizePrintExposure",it)}
        decimal("preflashYellow",preflashYellow,-30.0,30.0)
        decimal("preflashMagenta",preflashMagenta,-30.0,30.0)
        scanWhiteCorrection?.let{put("scanWhiteCorrection",it)}
        scanBlackCorrection?.let{put("scanBlackCorrection",it)}
        decimal("scanWhiteLevel",scanWhiteLevel,0.5,1.0)
        decimal("scanBlackLevel",scanBlackLevel,0.0,0.2)
        autoExposure?.let{put("autoExposure",it)}
        metering?.let{put("metering",it.id)}
        decimal("highlightBoostEv",highlightBoostEv,0.0,3.0)
        decimal("highlightBoostRange",highlightBoostRange,0.0,1.0)
        decimal("highlightProtectEv",highlightProtectEv,0.0,4.0)
        decimal("scanGlarePercent",scanGlarePercent,0.0,5.0)
        decimal("scanGlareRoughness",scanGlareRoughness,0.0,1.0)
        decimal("scanGlareBlur",scanGlareBlur,0.0,20.0)
        decimal("grainClumpSizeUm",grainClumpSizeUm,0.0,100.0)
        decimal("grainClumpStrengthNm",grainClumpStrengthNm,0.0,1000.0)
        printDiffusionFilter?.let{put("printDiffusionFilter",it.id)}
        decimal("printDiffusionStrength",printDiffusionStrength,0.0,2.0)
        decimal("printDiffusionSize",printDiffusionSize,0.25,2.0)
        neutralFiltersFromDatabase?.let{put("neutralFiltersFromDatabase",it)}
        decimal("neutralCyan",neutralCyan,0.0,200.0)
        decimal("neutralMagenta",neutralMagenta,0.0,200.0)
        decimal("neutralYellow",neutralYellow,0.0,200.0)
        decimal("filmGamma",filmGamma,0.5,2.0)
        decimal("paperGamma",paperGamma,0.5,2.0)
        decimal("paperGammaFast",paperGammaFast,0.5,2.0)
        decimal("paperGammaSlow",paperGammaSlow,0.5,2.0)
        decimal("paperGammaRed",paperGammaRed,0.5,2.0)
        decimal("paperGammaGreen",paperGammaGreen,0.5,2.0)
        decimal("paperGammaBlue",paperGammaBlue,0.5,2.0)
        decimal("paperDeveloperExhaustion",paperDeveloperExhaustion,0.0,1.0)
        decimal("filmDevelopmentTime",filmDevelopmentTime,0.0,12.0)
        decimal("paperDevelopmentTime",paperDevelopmentTime,0.0,9.0)
        decimal("grainRedScale",grainRedScale,0.25,3.0)
        decimal("grainGreenScale",grainGreenScale,0.25,3.0)
        decimal("grainBlueScale",grainBlueScale,0.25,3.0)
        halationColor?.let{put("halationColor",it.id)}
        integer("exportAttempt", exportAttempt, Long.MAX_VALUE, 1)
        exportStageTimes.forEach { (stage, ms) -> decimal(stage.field, ms, 0.0, 604_800_000.0) }
        exportPoolStatus?.let { put("exportPoolStatus", it.id) }
        integer("exportWorkers", exportWorkers, 6)
        integer("exportWorkerCap", exportWorkerCap, 6)
        integer("exportInteractiveWaits", exportInteractiveWaits, 1_800_000_000)
        integer("exportInteractiveSerialChunks", exportInteractiveSerialChunks, 1_800_000_000)
        decimal("exportAdmissionWaitMs", exportAdmissionWaitMs, 0.0, 604_800_000.0)
        integer("exportParallelChunks", exportParallelChunks, 1_800_000_000)
        integer("exportSerialChunks", exportSerialChunks, 1_800_000_000)
        decimal("exportInteractiveWaitMs", exportInteractiveWaitMs, 0.0, 604_800_000.0)
        gpuRequested?.let{put("gpuRequested",it)}
        gpuActive?.let{put("gpuActive",it)}
        gpuBackend?.let{put("gpuBackend",it.id)}
        gpuStage?.let{put("gpuStage",it.id)}
        gpuFamily?.let{put("gpuFamily",it.id)}
        integer("gpuAdapterModel",gpuAdapterModel?.toLong(),9999, if(gpuFamily==GpuFamily.MALI || gpuFamily==GpuFamily.IMMORTALIS)10L else 100L)
        integer("gpuBatches",gpuBatches,1_800_000_000)
        gpuBindGroups?.let { putAll(it.fields()) }
        gpuExportCounters?.let { putAll(it.fields()) }
        runtime?.let { putAll(it.fields()) }
        spectralPrewarm?.let { putAll(it.fields()) }
        integer("gpuTileCoreWidth",gpuTileCoreWidth,40000,1)
        integer("gpuTileCoreHeight",gpuTileCoreHeight,40000,1)
        integer("gpuTileExpandedWidth",gpuTileExpandedWidth,40000,1)
        integer("gpuTileExpandedHeight",gpuTileExpandedHeight,40000,1)
        gpuTilePhase?.let{put("gpuTilePhase",it.id)}
        integer("gpuHalo",gpuHalo,40000L)
        decimal("gpuExpandedRatio",gpuExpandedRatio,1.0,1600000000.0)
        integer("gpuPlanBytes",gpuPlanBytes,68719476736L)
        integer("gpuReservedBytes",gpuReservedBytes,68719476736L)
        decimal("gpuMapTimeoutElapsedMs",gpuMapTimeoutElapsedMs,0.0,604800000.0)
        integer("gpuMapPollCount",gpuMapPollCount,1800000000L)
        decimal("gpuMapMaxPollMs",gpuMapMaxPollMs,0.0,604800000.0)
        decimal("gpuMapMaxSleepMs",gpuMapMaxSleepMs,0.0,604800000.0)
        integer("gpuMapCompletedMaps",gpuMapCompletedMaps,1000L)
        integer("gpuMapExpectedMaps",gpuMapExpectedMaps,1000L)
        integer("gpuHalationComponent",gpuHalationComponent,3L)
        integer("gpuHalationChannel",gpuHalationChannel,2L)
        integer("gpuHalationRadius",gpuHalationRadius,40000L)
        integer("gpuHalationTileWidth",gpuHalationTileWidth,40000L)
        integer("gpuHalationTileHeight",gpuHalationTileHeight,40000L)
        integer("gpuFallbacks",gpuFallbacks,1_800_000_000)
        gpuReason?.let{put("gpuReason",it.id)}
        gpuSelfTest?.let{put("gpuSelfTest",it)}
        gpuNumericGuard?.let{put("gpuNumericGuard",it)}
        gpuWorkPhase?.let{put("gpuWorkPhase",it.id)}
        gpuFailureKind?.let{put("gpuFailureKind",it.id)}
        decimal("gpuSubmitMs",gpuSubmitMs,0.0,604_800_000.0)
        decimal("gpuPollMs",gpuPollMs,0.0,604_800_000.0)
        decimal("gpuMapWaitMs",gpuMapWaitMs,0.0,604_800_000.0)
        gpuFailedPhase?.let{put("gpuFailedPhase",it.id)}
        integer("gpuTileIndex",gpuTileIndex,1_800_000_000)
        integer("gpuTileTotal",gpuTileTotal,1_800_000_000)
        integer("gpuBatchIndex",gpuBatchIndex,1_800_000_000)
        integer("gpuCompletedSubmits",gpuCompletedSubmits,1_800_000_000)
        decimal("gpuBatchElapsedMs",gpuBatchElapsedMs,0.0,604_800_000.0)
        decimal("gpuChainWaitMs",gpuChainWaitMs,0.0,604_800_000.0)
        decimal("gpuFailedElapsedMs",gpuFailedElapsedMs,0.0,604_800_000.0)

        integer("seed", seed, 0xffffffffL)
        previousOperation?.let { put("previousOperation", it.name) }
        nativePhase?.let { put("nativePhase", it.id) }
        integer("nativePass", nativePass, 1_000_000, 1)
        nativeEngineCode?.let { put("nativeEngineCode", it.name) }
        nativeEngineStage?.let { put("nativeEngineStage", it.id) }
        codecCode?.let { put("codecCode", it.name) }
        codecStage?.let { put("codecStage", it.id) }
        rawTechnical?.let { putAll(it.fields()) }
        codecDetail?.let { putAll(it.fields()) }
        importDiagnostic?.let { putAll(it.fields()) }
        sessionRecovery?.let { putAll(it.fields()) }
        gps?.let{putAll(it.fields())}
        captureTimeBasis?.let{put("captureTimeBasis",it.name)}
        MetadataIssues.encode(metadataIssues).takeIf{it.isNotEmpty()}?.let{put("metadataIssues",it);metadataPhase?.let{phase->put("metadataPhase",phase.name)}}
    }

    internal companion object {
        // QUICK and older records lack a staged reserve and retain their 64 MiB cap.
        private const val REFINED_RESERVE="previewRefinedCacheReserveBytes"
        private fun previewCacheLimit(reserve:Long?)=
            reserve?.takeIf{it in 0..PreviewStageCacheOwner.ZOOM_MAX_BYTES} ?: PreviewStageCacheOwner.MAX_BYTES

        /** Disk input is untrusted too: revalidate every key/value against the same typed schema. */
        fun parse(fields: Map<String, String>): SafeInfo = SafeInfo(
            nativeEngineCode = fields["nativeEngineCode"]?.let(NativeEngineCode::fromId),
            nativeEngineStage = fields["nativeEngineStage"]?.let(NativeEngineStage::fromId),
            codecCode = fields["codecCode"]?.let(CodecErrorCode::fromId),
            codecStage = fields["codecStage"]?.let(CodecStage::fromId),
            rawTechnical = RawTechnicalInfo.fromFields(fields),
            codecDetail = CodecDiagnosticDetail.fromFields(fields),
            importDiagnostic = ImportDiagnosticInfo.fromFields(fields),
            sessionRecovery = SessionRecoveryInfo.fromFields(fields),
            metadataIssues = MetadataIssues.parse(fields["metadataIssues"].orEmpty()),
            metadataPhase = MetadataIssuePhase.entries.firstOrNull{it.name==fields["metadataPhase"]},
            gps = GpsDiagnosticInfo.fromFields(fields),
            captureTimeBasis = MetadataDateBasis.entries.firstOrNull{it.name==fields["captureTimeBasis"]},
            previewSourceToken=fields["previewSourceToken"]?.toLongOrNull(),
            previewGeneration=fields["previewGeneration"]?.toLongOrNull(),
            previewOriginGeneration=fields["previewOriginGeneration"]?.toLongOrNull(),
            previewScienceFingerprint=fields["previewScienceFingerprint"]?.toLongOrNull(),
            previewSuppressed=fields["previewSuppressed"]?.toLongOrNull(),
            previewObservedElapsedMs=fields["previewObservedElapsedMs"]?.toLongOrNull(),
            previewKind=fields["previewKind"]?.let{v->PreviewFrameKind.entries.firstOrNull{it.name==v}},
            previewOriginKind=fields["previewOriginKind"]?.let{v->PreviewFrameKind.entries.firstOrNull{it.name==v}},
            previewDisposition=fields["previewDisposition"]?.let{v->PreviewDisposition.entries.firstOrNull{it.name==v}},
            previewNativeCompleted=fields["previewNativeCompleted"]?.toBooleanStrictOrNull(),
            width = fields["width"]?.toIntOrNull(), height = fields["height"]?.toIntOrNull(),
            diagnosticSuppressedEvents=fields["diagnosticSuppressedEvents"]?.toLongOrNull(),
            diagnosticQueueRejectedEnqueues=fields["diagnosticQueueRejectedEnqueues"]?.toLongOrNull(),
            recipe=RecipeDiagnosticInfo.fromFields(fields),
            backup=BackupDiagnosticInfo.parse(fields),
            effectExport=EffectExportDiagnosticInfo.parse(fields),
            motionPreview=MotionPreviewDiagnosticInfo.parse(fields),
            motionInput=MotionInputDiagnosticInfo.parse(fields),
            homeMotion=HomeMotionDiagnosticInfo.parse(fields),
            photoRelink=PhotoRelinkDiagnosticInfo.parse(fields),
            previewTiming=PreviewTimingSnapshot.parse(fields),
            previewIo=PreviewIoTiming.parse(fields),
            previewRefined=RefinedPreviewDiagnostics.parse(fields),
            detailTiming=DetailTimingSnapshot.parse(fields),
            previewFailureStage=PreviewFailureStage.entries.firstOrNull { it.name==fields["previewFailureStage"] },
            previewExceptionType=PreviewExceptionType.entries.firstOrNull { it.name==fields["previewExceptionType"] },
            previewFailureReason=PreviewFailureReason.entries.firstOrNull { it.name==fields["previewFailureReason"] },
            previewCleanupExceptionType=PreviewExceptionType.entries.firstOrNull { it.name==fields["previewCleanupExceptionType"] },
            negativePreviewDetails=NegativePreviewDetails.parse(fields),
            negativePreviewOutcome=NegativePreviewOutcome.entries.firstOrNull{it.name==fields["negativePreviewOutcome"]},
            preparedPipelinePrepareMs=fields["preparedPipelinePrepareMs"]?.toLongOrNull()?.takeIf{it in 0..604_800_000},
            preparedFrontHits=fields["preparedFrontHits"]?.toLongOrNull()?.takeIf{it in 0..1_800_000_000},
            preparedFrontMisses=fields["preparedFrontMisses"]?.toLongOrNull()?.takeIf{it in 0..1_800_000_000},
            preparedFrontBuildNanoseconds=fields["preparedFrontBuildNanoseconds"]?.toLongOrNull()?.takeIf{it in 0..604_800_000_000_000},
            preparedCalibrationHits=fields["preparedCalibrationHits"]?.toLongOrNull()?.takeIf{it in 0..1_800_000_000},
            preparedCalibrationMisses=fields["preparedCalibrationMisses"]?.toLongOrNull()?.takeIf{it in 0..1_800_000_000},
            preparedCalibrationBuildNanoseconds=fields["preparedCalibrationBuildNanoseconds"]?.toLongOrNull()?.takeIf{it in 0..604_800_000_000_000},
            preparedCacheLiveBytes=fields["preparedCacheLiveBytes"]?.toLongOrNull()?.takeIf{it in 0..dev.filmroom.engine.PreparedAssetsOwner.BYTES},
            preparedCacheRetainedBytes=fields["preparedCacheRetainedBytes"]?.toLongOrNull()?.takeIf{it in 0..dev.filmroom.engine.PreparedAssetsOwner.BYTES},
            preparedCalibrationRetainedBytes=fields["preparedCalibrationRetainedBytes"]?.toLongOrNull()?.takeIf{it in 0..8L*1024*1024},
            prewarmAttempts=fields["prewarmAttempts"]?.toLongOrNull(),
            prewarmSkipped=fields["prewarmSkipped"]?.toLongOrNull(),
            prewarmNativeAttempts=fields["prewarmNativeAttempts"]?.toLongOrNull(),
            prewarmPublished=fields["prewarmPublished"]?.toLongOrNull(),
            prewarmUsed=fields["prewarmUsed"]?.toLongOrNull(),
            prewarmWasted=fields["prewarmWasted"]?.toLongOrNull(),
            prewarmNativeSkipped=fields["prewarmNativeSkipped"]?.toLongOrNull(),
            prewarmCancelled=fields["prewarmCancelled"]?.toLongOrNull(),
            previewPreparationMs=fields["previewPreparationMs"]?.toLongOrNull(),
            previewAllocationMs=fields["previewAllocationMs"]?.toLongOrNull(),
            previewJniWallMs=fields["previewJniWallMs"]?.toLongOrNull(),
            encodedPayloadCacheHit=fields["encodedPayloadCacheHit"]?.toBooleanStrictOrNull(),
            encodedPayloadCacheBytes=fields["encodedPayloadCacheBytes"]?.toLongOrNull(),
            encodedPayloadSourceBackend=fields["encodedPayloadSourceBackend"]?.let{id->GpuBackend.entries.firstOrNull{it.id==id}},
            previewFilmLogCacheHit=fields["previewFilmLogCacheHit"]?.toBooleanStrictOrNull(),
            previewFilmLogRetained=fields["previewFilmLogRetained"]?.toBooleanStrictOrNull(),
            previewCorrectedDensityCacheHit=fields["previewCorrectedDensityCacheHit"]?.toBooleanStrictOrNull(),
            previewCorrectedDensityRetained=fields["previewCorrectedDensityRetained"]?.toBooleanStrictOrNull(),
            previewFilmLogPrefixMs=fields["previewFilmLogPrefixMs"]?.toLongOrNull(),
            previewFilmLogSuffixMs=fields["previewFilmLogSuffixMs"]?.toLongOrNull(),
            previewScienceCacheHit=fields["previewScienceCacheHit"]?.toBooleanStrictOrNull(),
            previewScienceCacheBytes=fields["previewScienceCacheBytes"]?.toLongOrNull()
                ?.takeIf{it in 0..previewCacheLimit(fields[REFINED_RESERVE]?.toLongOrNull())},
            previewNativePrepareMs=fields["previewNativePrepareMs"]?.toLongOrNull(),
            previewNativeScienceMs=fields["previewNativeScienceMs"]?.toLongOrNull(),
            previewNativeFinishMs=fields["previewNativeFinishMs"]?.toLongOrNull(),
            durationMs = fields["durationMs"]?.toLongOrNull(), javaUsedBytes = fields["javaUsedBytes"]?.toLongOrNull(),
            javaMaxBytes = fields["javaMaxBytes"]?.toLongOrNull(), nativeAllocatedBytes = fields["nativeAllocatedBytes"]?.toLongOrNull(),
            completedUnits = fields["completedUnits"]?.toLongOrNull(), totalUnits = fields["totalUnits"]?.toLongOrNull(),
            cleanupRemoved = fields["cleanupRemoved"]?.toLongOrNull(), cleanupUnresolved = fields["cleanupUnresolved"]?.toLongOrNull(),
            memoryBudgetMiB = fields["memoryBudgetMiB"]?.toIntOrNull(), estimatedWorkingBytes = fields["estimatedWorkingBytes"]?.toLongOrNull(),
            film = fields["film"]?.let(FilmProfile::fromId), paper = fields["paper"]?.let(PaperProfile::fromId),
            meteredEv = fields["meteredEv"]?.toDoubleOrNull(),
            brightness = fields["brightness"]?.toDoubleOrNull(), filmExposure = fields["filmExposure"]?.toDoubleOrNull(),
            contrast = fields["contrast"]?.toDoubleOrNull(), warmth = fields["warmth"]?.toDoubleOrNull(), saturation = fields["saturation"]?.toDoubleOrNull(),
            grain = fields["grain"]?.toDoubleOrNull(), grainSize = fields["grainSize"]?.toDoubleOrNull(),
            halation = fields["halation"]?.toDoubleOrNull(), halationSize = fields["halationSize"]?.toDoubleOrNull(),
            diffusionFilter=fields["diffusionFilter"]?.let(DiffusionProfile::fromId),
            diffusionStrength=fields["diffusionStrength"]?.toDoubleOrNull(), diffusionSize=fields["diffusionSize"]?.toDoubleOrNull(),
            printYellow=fields["printYellow"]?.toDoubleOrNull(), printMagenta=fields["printMagenta"]?.toDoubleOrNull(), preflash=fields["preflash"]?.toDoubleOrNull(),
            scanSharpenAmount=fields["scanSharpenAmount"]?.toDoubleOrNull(), scanSharpenRadius=fields["scanSharpenRadius"]?.toDoubleOrNull(),
            nativePhase = fields["nativePhase"]?.let(NativePhase::fromId), nativePass = fields["nativePass"]?.toLongOrNull(),
            filmFormatMm=fields["filmFormatMm"]?.toDoubleOrNull(),
            lensBlurUm=fields["lensBlurUm"]?.toDoubleOrNull(),
            scanBlur=fields["scanBlur"]?.toDoubleOrNull(),
            scatterAmount=fields["scatterAmount"]?.toDoubleOrNull(),
            scatterSize=fields["scatterSize"]?.toDoubleOrNull(),
            halationBounces=fields["halationBounces"]?.toLongOrNull(),
            halationDecay=fields["halationDecay"]?.toDoubleOrNull(),
            halationNormalize=fields["halationNormalize"]?.toBooleanStrictOrNull(),
            dirAmount=fields["dirAmount"]?.toDoubleOrNull(),
            dirDiffusionUm=fields["dirDiffusionUm"]?.toDoubleOrNull(),
            dirSameLayer=fields["dirSameLayer"]?.toDoubleOrNull(),
            dirInterLayer=fields["dirInterLayer"]?.toDoubleOrNull(),
            grainSublayers=fields["grainSublayers"]?.toBooleanStrictOrNull(),
            grainLayers=fields["grainLayers"]?.toLongOrNull(),
            grainBlur=fields["grainBlur"]?.toDoubleOrNull(),
            grainDyeCloud=fields["grainDyeCloud"]?.toDoubleOrNull(),
            grainUniformity=fields["grainUniformity"]?.toDoubleOrNull(),
            outputRoute=fields["outputRoute"]?.let(OutputRoute::fromId),
            useGpu=fields["useGpu"]?.toBooleanStrictOrNull(),
            outputColorSpace=fields["outputColorSpace"]?.let(OutputColorProfile::fromId),
            outputGamut=fields["outputGamut"]?.toBooleanStrictOrNull(),
            printExposureEv=fields["printExposureEv"]?.toDoubleOrNull(),
            printIlluminant=fields["printIlluminant"]?.let(PrintIlluminant::fromId),
            printCompensation=fields["printCompensation"]?.toBooleanStrictOrNull(),
            normalizePrintExposure=fields["normalizePrintExposure"]?.toBooleanStrictOrNull(),
            preflashYellow=fields["preflashYellow"]?.toDoubleOrNull(),
            preflashMagenta=fields["preflashMagenta"]?.toDoubleOrNull(),
            scanWhiteCorrection=fields["scanWhiteCorrection"]?.toBooleanStrictOrNull(),
            scanBlackCorrection=fields["scanBlackCorrection"]?.toBooleanStrictOrNull(),
            scanWhiteLevel=fields["scanWhiteLevel"]?.toDoubleOrNull(),
            scanBlackLevel=fields["scanBlackLevel"]?.toDoubleOrNull(),
            autoExposure=fields["autoExposure"]?.toBooleanStrictOrNull(),
            metering=fields["metering"]?.let(MeteringMode::fromId),
            highlightBoostEv=fields["highlightBoostEv"]?.toDoubleOrNull(),
            highlightBoostRange=fields["highlightBoostRange"]?.toDoubleOrNull(),
            highlightProtectEv=fields["highlightProtectEv"]?.toDoubleOrNull(),
            scanGlarePercent=fields["scanGlarePercent"]?.toDoubleOrNull(),
            scanGlareRoughness=fields["scanGlareRoughness"]?.toDoubleOrNull(),
            scanGlareBlur=fields["scanGlareBlur"]?.toDoubleOrNull(),
            grainClumpSizeUm=fields["grainClumpSizeUm"]?.toDoubleOrNull(),
            grainClumpStrengthNm=fields["grainClumpStrengthNm"]?.toDoubleOrNull(),
            printDiffusionFilter=fields["printDiffusionFilter"]?.let(DiffusionProfile::fromId),
            printDiffusionStrength=fields["printDiffusionStrength"]?.toDoubleOrNull(),
            printDiffusionSize=fields["printDiffusionSize"]?.toDoubleOrNull(),
            neutralFiltersFromDatabase=fields["neutralFiltersFromDatabase"]?.toBooleanStrictOrNull(),
            neutralCyan=fields["neutralCyan"]?.toDoubleOrNull(),
            neutralMagenta=fields["neutralMagenta"]?.toDoubleOrNull(),
            neutralYellow=fields["neutralYellow"]?.toDoubleOrNull(),
            filmGamma=fields["filmGamma"]?.toDoubleOrNull(),
            paperGamma=fields["paperGamma"]?.toDoubleOrNull(),
            paperGammaFast=fields["paperGammaFast"]?.toDoubleOrNull(),
            paperGammaSlow=fields["paperGammaSlow"]?.toDoubleOrNull(),
            paperGammaRed=fields["paperGammaRed"]?.toDoubleOrNull(),
            paperGammaGreen=fields["paperGammaGreen"]?.toDoubleOrNull(),
            paperGammaBlue=fields["paperGammaBlue"]?.toDoubleOrNull(),
            paperDeveloperExhaustion=fields["paperDeveloperExhaustion"]?.toDoubleOrNull(),
            filmDevelopmentTime=fields["filmDevelopmentTime"]?.toDoubleOrNull(),
            paperDevelopmentTime=fields["paperDevelopmentTime"]?.toDoubleOrNull(),
            grainRedScale=fields["grainRedScale"]?.toDoubleOrNull(),
            grainGreenScale=fields["grainGreenScale"]?.toDoubleOrNull(),
            grainBlueScale=fields["grainBlueScale"]?.toDoubleOrNull(),
            halationColor=fields["halationColor"]?.let(HalationColor::fromId),
            exportAttempt=fields["exportAttempt"]?.toLongOrNull()?.takeIf { it > 0 },
            exportStageTimes=ExportStageTime.entries.mapNotNull { key ->
                (fields[key.field] ?: fields[key.diskKey] ?: fields[key.legacyDiskKey])?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..604_800_000.0 }?.let { key to it }
            }.toMap(),
            exportPoolStatus=fields["exportPoolStatus"]?.let { id -> ExportPoolStatus.entries.firstOrNull { it.id == id } },
            exportWorkers=fields["exportWorkers"]?.toLongOrNull(),
            exportWorkerCap=fields["exportWorkerCap"]?.toLongOrNull(),
            exportInteractiveWaits=fields["exportInteractiveWaits"]?.toLongOrNull(),
            exportInteractiveSerialChunks=fields["exportInteractiveSerialChunks"]?.toLongOrNull(),
            exportAdmissionWaitMs=fields["exportAdmissionWaitMs"]?.toDoubleOrNull(),
            exportParallelChunks=fields["exportParallelChunks"]?.toLongOrNull(),
            exportSerialChunks=fields["exportSerialChunks"]?.toLongOrNull(),
            exportInteractiveWaitMs=fields["exportInteractiveWaitMs"]?.toDoubleOrNull(),
            gpuRequested=fields["gpuRequested"]?.toBooleanStrictOrNull(),
            gpuActive=fields["gpuActive"]?.toBooleanStrictOrNull(),
            gpuBackend=fields["gpuBackend"]?.let{id->GpuBackend.entries.firstOrNull{it.id==id}},
            gpuStage=fields["gpuStage"]?.let{id->GpuStage.entries.firstOrNull{it.id==id}},
            gpuFamily=fields["gpuFamily"]?.let{id->GpuFamily.entries.firstOrNull{it.id==id}},
            gpuAdapterModel=fields["gpuAdapterModel"]?.toIntOrNull(),
            gpuBatches=fields["gpuBatches"]?.toLongOrNull(),
            gpuBindGroups=GpuBindGroups.parse(fields),
            gpuExportCounters=GpuExportCounters.parse(fields),
            runtime=DiagnosticRuntime.parse(fields),
            spectralPrewarm=SpectralPrewarmInfo.parse(fields),
            gpuTileCoreWidth=fields["gpuTileCoreWidth"]?.toLongOrNull(),
            gpuTileCoreHeight=fields["gpuTileCoreHeight"]?.toLongOrNull(),
            gpuTileExpandedWidth=fields["gpuTileExpandedWidth"]?.toLongOrNull(),
            gpuTileExpandedHeight=fields["gpuTileExpandedHeight"]?.toLongOrNull(),
            gpuTilePhase=GpuTilePhase.fromId(fields["gpuTilePhase"]),
            gpuHalo=fields["gpuHalo"]?.toLongOrNull(),
            gpuExpandedRatio=fields["gpuExpandedRatio"]?.toDoubleOrNull(),
            gpuPlanBytes=fields["gpuPlanBytes"]?.toLongOrNull(),
            gpuReservedBytes=fields["gpuReservedBytes"]?.toLongOrNull(),
            gpuMapTimeoutElapsedMs=fields["gpuMapTimeoutElapsedMs"]?.toDoubleOrNull(),
            gpuMapPollCount=fields["gpuMapPollCount"]?.toLongOrNull(),
            gpuMapMaxPollMs=fields["gpuMapMaxPollMs"]?.toDoubleOrNull(),
            gpuMapMaxSleepMs=fields["gpuMapMaxSleepMs"]?.toDoubleOrNull(),
            gpuMapCompletedMaps=fields["gpuMapCompletedMaps"]?.toLongOrNull(),
            gpuMapExpectedMaps=fields["gpuMapExpectedMaps"]?.toLongOrNull(),
            gpuHalationComponent=fields["gpuHalationComponent"]?.toLongOrNull(),
            gpuHalationChannel=fields["gpuHalationChannel"]?.toLongOrNull(),
            gpuHalationRadius=fields["gpuHalationRadius"]?.toLongOrNull(),
            gpuHalationTileWidth=fields["gpuHalationTileWidth"]?.toLongOrNull(),
            gpuHalationTileHeight=fields["gpuHalationTileHeight"]?.toLongOrNull(),
            gpuFallbacks=fields["gpuFallbacks"]?.toLongOrNull(),
            gpuReason=fields["gpuReason"]?.let{id->GpuReason.entries.firstOrNull{it.id==id}},
            gpuSelfTest=fields["gpuSelfTest"]?.toBooleanStrictOrNull(),
            gpuNumericGuard=fields["gpuNumericGuard"]?.toBooleanStrictOrNull(),
            gpuWorkPhase=GpuWorkPhase.fromId(fields["gpuWorkPhase"]),
            gpuFailureKind=GpuFailureKind.fromId(fields["gpuFailureKind"]),gpuSubmitMs=fields["gpuSubmitMs"]?.toDoubleOrNull(),gpuPollMs=fields["gpuPollMs"]?.toDoubleOrNull(),gpuMapWaitMs=fields["gpuMapWaitMs"]?.toDoubleOrNull(),
            gpuFailedPhase=GpuWorkPhase.fromId(fields["gpuFailedPhase"]),
            gpuTileIndex=fields["gpuTileIndex"]?.toLongOrNull(),
            gpuTileTotal=fields["gpuTileTotal"]?.toLongOrNull(),
            gpuBatchIndex=fields["gpuBatchIndex"]?.toLongOrNull(),
            gpuCompletedSubmits=fields["gpuCompletedSubmits"]?.toLongOrNull(),
            gpuBatchElapsedMs=fields["gpuBatchElapsedMs"]?.toDoubleOrNull(),
            gpuChainWaitMs=fields["gpuChainWaitMs"]?.toDoubleOrNull(),
            gpuFailedElapsedMs=fields["gpuFailedElapsedMs"]?.toDoubleOrNull(),

            seed = fields["seed"]?.toLongOrNull(), previousOperation = fields["previousOperation"]?.let { runCatching { Operation.valueOf(it) }.getOrNull() },
        )
    }
}
