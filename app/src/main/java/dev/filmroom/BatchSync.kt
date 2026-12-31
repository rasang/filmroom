package dev.filmroom

import dev.filmroom.border.Format135
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.IndependentBorderSelection.Template
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat
import dev.filmroom.model.BorderDrafts
import dev.filmroom.model.CropMode
import dev.filmroom.model.EditorState

/** The explicit allowlist is shared by the two pages. No reflection or preset deserialization. */
internal data class BatchSyncField(val key: String, val label: Int, val value: (EditorState) -> Any?)
internal data class BatchSyncGroup(val title: Int, val icon: Int, val fields: List<BatchSyncField>)

internal object BatchSync {
    val groups = listOf(
        BatchSyncGroup(R.string.text_a97cb6107f92, R.drawable.ic_film, listOf(
            BatchSyncField("filmStock", R.string.text_c4d38d9c07cc) { it.filmStock },
            BatchSyncField("filmFormatMm", R.string.text_9b7a0bf8b525) { it.filmFormatMm },
            BatchSyncField("filmDevelopmentTime", R.string.bw_film_development) { it.filmDevelopmentTime },
            BatchSyncField("autoExposure", R.string.text_3c14663c1cfa) { if (it.autoExposure) it.metering else "off" },
            BatchSyncField("highlightBoostEv", R.string.text_be94f251df06) { it.highlightBoostEv },
            BatchSyncField("highlightBoostRange", R.string.text_7db1278a003a) { it.highlightBoostRange },
            BatchSyncField("highlightProtectEv", R.string.text_1eb299c92ae4) { it.highlightProtectEv },
        )),
        BatchSyncGroup(R.string.text_f65c42a2540b, R.drawable.ic_tool_exposure, listOf(
            BatchSyncField("filmExposure", R.string.text_aacf040ce88a) { it.filmExposure },
            BatchSyncField("brightness", R.string.text_8e2f643ad160) { it.brightness },
            BatchSyncField("contrast", R.string.text_4cbc753240e5) { it.contrast },
            BatchSyncField("warmth", R.string.text_90f74b4ac6f1) { it.warmth },
            BatchSyncField("saturation", R.string.text_6045e74dcfa7) { it.saturation },
            BatchSyncField("profileCorrections", R.string.tool_profile_corrections) { it.profileCorrections },
        )),
        BatchSyncGroup(R.string.text_83219449b5eb, R.drawable.ic_tool_halo, listOf(
            BatchSyncField("diffusionFilter", R.string.text_cda1ea706d23) { it.diffusionFilter },
            BatchSyncField("diffusionStrength", R.string.text_7351ad023c8d) { it.diffusionStrength },
            BatchSyncField("diffusionSize", R.string.text_dfe1ad62ec51) { it.diffusionSize },
            BatchSyncField("halation", R.string.text_e8b4d7c5c3d2) { it.halation },
            BatchSyncField("halationSize", R.string.text_f08d365f119c) { it.halationSize },
            BatchSyncField("lensBlurUm", R.string.text_35d9afa371aa) { it.lensBlurUm },
            BatchSyncField("scatterAmount", R.string.text_1ecfa7339d9b) { it.scatterAmount },
            BatchSyncField("scatterSize", R.string.text_27360875f5af) { it.scatterSize },
            BatchSyncField("halationColor", R.string.text_67eec7fc23cb) { it.halationColor },
            BatchSyncField("halationBounces", R.string.text_96dc8a905d84) { it.halationBounces },
            BatchSyncField("halationDecay", R.string.text_d8d39aadba89) { it.halationDecay },
            BatchSyncField("halationNormalize", R.string.text_901dc35db60c) { it.halationNormalize },
        )),
        BatchSyncGroup(R.string.text_b82bd426d236, R.drawable.ic_grain, listOf(
            BatchSyncField("grain", R.string.text_5acbd63667a0) { it.grain },
            BatchSyncField("grainSize", R.string.text_065f01b65731) { it.grainSize },
            BatchSyncField("grainRedScale", R.string.text_1ac007c4cc44) { it.grainRedScale },
            BatchSyncField("grainGreenScale", R.string.text_4178263a7543) { it.grainGreenScale },
            BatchSyncField("grainBlueScale", R.string.text_bf4fa10b9092) { it.grainBlueScale },
            BatchSyncField("grainSublayers", R.string.text_0932a36c793c) { it.grainSublayers },
            BatchSyncField("grainLayers", R.string.text_032a197cbdc1) { it.grainLayers },
            BatchSyncField("grainBlur", R.string.text_10822132628a) { it.grainBlur },
            BatchSyncField("grainDyeCloud", R.string.text_7642681245ee) { it.grainDyeCloud },
            BatchSyncField("grainUniformity", R.string.text_21fab82784d2) { it.grainUniformity },
            BatchSyncField("grainClumpSizeUm", R.string.text_bf9837ba9fec) { it.grainClumpSizeUm },
            BatchSyncField("grainClumpStrengthNm", R.string.text_c95615254a6d) { it.grainClumpStrengthNm },
        )),
        BatchSyncGroup(R.string.text_1b5d3d55ef48, R.drawable.ic_tool_curve, listOf(
            BatchSyncField("filmGamma", R.string.text_9f9d03c837c2) { it.filmGamma },
            BatchSyncField("dirAmount", R.string.text_febdf6716d8a) { it.dirAmount },
            BatchSyncField("dirDiffusionUm", R.string.text_d16c830dd6b9) { it.dirDiffusionUm },
            BatchSyncField("dirSameLayer", R.string.text_b52f4f0476c1) { it.dirSameLayer },
            BatchSyncField("dirInterLayer", R.string.text_cad65c0c8168) { it.dirInterLayer },
        )),
        BatchSyncGroup(R.string.text_499e8c373806, R.drawable.ic_tool_paper, listOf(
            BatchSyncField("paperStock", R.string.text_813cd5bf9234) { it.paperStock },
            BatchSyncField("printExposureEv", R.string.text_05af46cca01b) { it.printExposureEv },
            BatchSyncField("printYellow", R.string.text_3fe7b9f3a996) { it.printYellow },
            BatchSyncField("printMagenta", R.string.text_5f542cc5a3de) { it.printMagenta },
            BatchSyncField("preflash", R.string.text_469f85e3c561) { it.preflash },
            BatchSyncField("paperDevelopmentTime", R.string.bw_print_development) { it.paperDevelopmentTime },
            BatchSyncField("outputRoute", R.string.text_abc2bcc3191e) { it.outputRoute },
            BatchSyncField("printDiffusionFilter", R.string.text_6a36379e12c4) { it.printDiffusionFilter },
            BatchSyncField("printDiffusionStrength", R.string.text_30e570b25ae8) { it.printDiffusionStrength },
            BatchSyncField("printDiffusionSize", R.string.text_884a4b4a9697) { it.printDiffusionSize },
            BatchSyncField("neutralFiltersFromDatabase", R.string.text_cf53a2dacdff) { it.neutralFiltersFromDatabase },
            BatchSyncField("neutralCyan", R.string.text_3369277a249a) { it.neutralCyan },
            BatchSyncField("neutralMagenta", R.string.text_d74d21d856e9) { it.neutralMagenta },
            BatchSyncField("neutralYellow", R.string.text_402b841befae) { it.neutralYellow },
            BatchSyncField("paperGamma", R.string.text_7304135c5662) { it.paperGamma },
            BatchSyncField("paperGammaFast", R.string.text_6de4ace73d5d) { it.paperGammaFast },
            BatchSyncField("paperGammaSlow", R.string.text_948834ada56f) { it.paperGammaSlow },
            BatchSyncField("paperGammaRed", R.string.text_350e57d09710) { it.paperGammaRed },
            BatchSyncField("paperGammaGreen", R.string.text_3ddbae16e340) { it.paperGammaGreen },
            BatchSyncField("paperGammaBlue", R.string.text_bd27c57099e9) { it.paperGammaBlue },
            BatchSyncField("paperDeveloperExhaustion", R.string.text_6dfc6e921ae6) { it.paperDeveloperExhaustion },
            BatchSyncField("printIlluminant", R.string.text_2311d090000f) { it.printIlluminant },
            BatchSyncField("printCompensation", R.string.text_6535e9c39c2a) { it.printCompensation },
            BatchSyncField("normalizePrintExposure", R.string.text_99e0c3ab5f84) { it.normalizePrintExposure },
            BatchSyncField("preflashYellow", R.string.text_9d35c4a1f0c8) { it.preflashYellow },
            BatchSyncField("preflashMagenta", R.string.text_01894cdc79b1) { it.preflashMagenta },
        )),
        BatchSyncGroup(R.string.text_c2a291b64f6b, R.drawable.ic_tool_sharpen, listOf(
            BatchSyncField("scanSharpenAmount", R.string.text_23cc75747b5a) { it.scanSharpenAmount },
            BatchSyncField("scanSharpenRadius", R.string.text_e9c8b36e09c7) { it.scanSharpenRadius },
            BatchSyncField("scanBlur", R.string.text_1a8fd554611b) { it.scanBlur },
            BatchSyncField("scanGlarePercent", R.string.text_c08900693d28) { it.scanGlarePercent },
            BatchSyncField("scanGlareRoughness", R.string.text_f40402359b27) { it.scanGlareRoughness },
            BatchSyncField("scanGlareBlur", R.string.text_65863fca9aa3) { it.scanGlareBlur },
            BatchSyncField("scanWhiteCorrection", R.string.text_9c6c44727001) { it.scanWhiteCorrection },
            BatchSyncField("scanBlackCorrection", R.string.text_391a41ace427) { it.scanBlackCorrection },
            BatchSyncField("scanWhiteLevel", R.string.text_a4e50b0ef643) { it.scanWhiteLevel },
            BatchSyncField("scanBlackLevel", R.string.text_6654107ffef8) { it.scanBlackLevel },
            BatchSyncField("outputGamut", R.string.text_646130986822) { it.outputGamut },
        )),
        BatchSyncGroup(R.string.border_panel_tool, R.drawable.ic_border, listOf(
            BatchSyncField("independentBorder.enabled", R.string.batch_sync_enabled) { it.activeIndependentBorder != null },
            BatchSyncField("independentBorder.format", R.string.batch_sync_format) { it.activeIndependentBorder?.let { b -> if (b.style.isMedium) "120" else "135" } },
            BatchSyncField("independentBorder.portrait", R.string.batch_sync_portrait) { it.activeIndependentBorder?.portrait },
            BatchSyncField("independentBorder.style", R.string.batch_sync_style) { it.activeIndependentBorder?.style },
            BatchSyncField("independentBorder.whiteHoles", R.string.batch_sync_whiteholes) { it.activeIndependentBorder?.takeUnless { b -> b.style.isMedium }?.whiteHoles },
            BatchSyncField("independentBorder.modelMark", R.string.batch_sync_modelmark) { it.activeIndependentBorder?.let { b -> b.modelMark ?: AutoMark } },
            BatchSyncField("independentBorder.frame", R.string.batch_sync_frame) { it.activeIndependentBorder?.displayedFrame },
            BatchSyncField("imprint.exposure", R.string.batch_sync_exposure) { it.imprint.exposure },
        )),
        BatchSyncGroup(R.string.batch_sync_date, R.drawable.ic_gallery, listOf(
            BatchSyncField("imprint.dateEnabled", R.string.batch_sync_dateenabled) { it.imprint.dateEnabled },
            BatchSyncField("imprint.dateStyle", R.string.batch_sync_datestyle) { it.imprint.selectedDateStyle },
            BatchSyncField("imprint.datePlacement", R.string.batch_sync_dateplacement) { it.imprint.datePlacement },
            BatchSyncField("imprint.corner", R.string.batch_sync_corner) { it.imprint.corner },
            BatchSyncField("imprint.size", R.string.batch_sync_size) { it.imprint.size },
            BatchSyncField("imprint.glow", R.string.batch_sync_glow) { it.imprint.glow },
        )),
        BatchSyncGroup(R.string.text_f02806d5dc08, R.drawable.ic_composition, listOf(
            BatchSyncField("independentBorder.format135", R.string.batch_sync_format135) { it.activeIndependentBorder?.takeUnless { b -> b.style.isMedium }?.format135 },
            BatchSyncField("independentBorder.mediumFormat", R.string.batch_sync_mediumformat) { it.activeIndependentBorder?.mediumFormat },
            BatchSyncField("crop.mode", R.string.batch_sync_mode) { it.crop.mode },
            BatchSyncField("composition.center", R.string.batch_sync_center) { it.crop.transform.run { centerX to centerY } },
            BatchSyncField("composition.zoom", R.string.batch_sync_zoom) { it.crop.transform.zoom },
            BatchSyncField("composition.straightenDegrees", R.string.batch_sync_straightendegrees) { it.crop.transform.straightenDegrees },
        )),

    )
    internal object AutoMark
    val fields = groups.flatMap { it.fields }.associateBy { it.key }

    /** Merge once per target, keeping capture data, manual dates, GPU, export settings and legacy
     * geometry out of the selection. Dormant values remain dormant until their controls apply. */
    fun merge(
        source: EditorState, target: EditorState, keys: Set<String>, width: Int, height: Int,
        drafts: BorderDrafts = BorderDrafts()
    ): EditorState {
        if (keys.isEmpty() || source == target) return target
        val route = "outputRoute" in keys
        val filmChanged = "filmStock" in keys && source.filmStock != target.filmStock
        val preference = when {
            route -> source.preferredOutputRoute
            filmChanged && target.preferredOutputRoute == null && target.hasFilm &&
                !target.isReversalFilm && target.outputRoute == "direct" -> "direct"
            else -> target.preferredOutputRoute
        }
        val selected = target.copy(
            filmStock = if ("filmStock" in keys) source.filmStock else target.filmStock,
            filmFormatMm = if ("filmFormatMm" in keys) source.filmFormatMm else target.filmFormatMm,
            filmDevelopmentTime = if ("filmDevelopmentTime" in keys) source.filmDevelopmentTime else target.filmDevelopmentTime,
            autoExposure = if ("autoExposure" in keys) source.autoExposure else target.autoExposure,
            highlightBoostEv = if ("highlightBoostEv" in keys) source.highlightBoostEv else target.highlightBoostEv,
            highlightBoostRange = if ("highlightBoostRange" in keys) source.highlightBoostRange else target.highlightBoostRange,
            highlightProtectEv = if ("highlightProtectEv" in keys) source.highlightProtectEv else target.highlightProtectEv,
            filmExposure = if ("filmExposure" in keys) source.filmExposure else target.filmExposure,
            brightness = if ("brightness" in keys) source.brightness else target.brightness,
            contrast = if ("contrast" in keys) source.contrast else target.contrast,
            warmth = if ("warmth" in keys) source.warmth else target.warmth,
            saturation = if ("saturation" in keys) source.saturation else target.saturation,
            profileCorrections = if ("profileCorrections" in keys) source.profileCorrections else target.profileCorrections,
            diffusionFilter = if ("diffusionFilter" in keys) source.diffusionFilter else target.diffusionFilter,
            diffusionStrength = if ("diffusionStrength" in keys) source.diffusionStrength else target.diffusionStrength,
            diffusionSize = if ("diffusionSize" in keys) source.diffusionSize else target.diffusionSize,
            halation = if ("halation" in keys) source.halation else target.halation,
            halationSize = if ("halationSize" in keys) source.halationSize else target.halationSize,
            lensBlurUm = if ("lensBlurUm" in keys) source.lensBlurUm else target.lensBlurUm,
            scatterAmount = if ("scatterAmount" in keys) source.scatterAmount else target.scatterAmount,
            scatterSize = if ("scatterSize" in keys) source.scatterSize else target.scatterSize,
            halationColor = if ("halationColor" in keys) source.halationColor else target.halationColor,
            halationBounces = if ("halationBounces" in keys) source.halationBounces else target.halationBounces,
            halationDecay = if ("halationDecay" in keys) source.halationDecay else target.halationDecay,
            halationNormalize = if ("halationNormalize" in keys) source.halationNormalize else target.halationNormalize,
            grain = if ("grain" in keys) source.grain else target.grain,
            grainSize = if ("grainSize" in keys) source.grainSize else target.grainSize,
            grainRedScale = if ("grainRedScale" in keys) source.grainRedScale else target.grainRedScale,
            grainGreenScale = if ("grainGreenScale" in keys) source.grainGreenScale else target.grainGreenScale,
            grainBlueScale = if ("grainBlueScale" in keys) source.grainBlueScale else target.grainBlueScale,
            grainSublayers = if ("grainSublayers" in keys) source.grainSublayers else target.grainSublayers,
            grainLayers = if ("grainLayers" in keys) source.grainLayers else target.grainLayers,
            grainBlur = if ("grainBlur" in keys) source.grainBlur else target.grainBlur,
            grainDyeCloud = if ("grainDyeCloud" in keys) source.grainDyeCloud else target.grainDyeCloud,
            grainUniformity = if ("grainUniformity" in keys) source.grainUniformity else target.grainUniformity,
            grainClumpSizeUm = if ("grainClumpSizeUm" in keys) source.grainClumpSizeUm else target.grainClumpSizeUm,
            grainClumpStrengthNm = if ("grainClumpStrengthNm" in keys) source.grainClumpStrengthNm else target.grainClumpStrengthNm,
            filmGamma = if ("filmGamma" in keys) source.filmGamma else target.filmGamma,
            dirAmount = if ("dirAmount" in keys) source.dirAmount else target.dirAmount,
            dirDiffusionUm = if ("dirDiffusionUm" in keys) source.dirDiffusionUm else target.dirDiffusionUm,
            dirSameLayer = if ("dirSameLayer" in keys) source.dirSameLayer else target.dirSameLayer,
            dirInterLayer = if ("dirInterLayer" in keys) source.dirInterLayer else target.dirInterLayer,
            paperStock = if ("paperStock" in keys) source.paperStock else target.paperStock,
            printExposureEv = if ("printExposureEv" in keys) source.printExposureEv else target.printExposureEv,
            printYellow = if ("printYellow" in keys) source.printYellow else target.printYellow,
            printMagenta = if ("printMagenta" in keys) source.printMagenta else target.printMagenta,
            preflash = if ("preflash" in keys) source.preflash else target.preflash,
            paperDevelopmentTime = if ("paperDevelopmentTime" in keys) source.paperDevelopmentTime else target.paperDevelopmentTime,
            printDiffusionFilter = if ("printDiffusionFilter" in keys) source.printDiffusionFilter else target.printDiffusionFilter,
            printDiffusionStrength = if ("printDiffusionStrength" in keys) source.printDiffusionStrength else target.printDiffusionStrength,
            printDiffusionSize = if ("printDiffusionSize" in keys) source.printDiffusionSize else target.printDiffusionSize,
            neutralFiltersFromDatabase = if ("neutralFiltersFromDatabase" in keys) source.neutralFiltersFromDatabase else target.neutralFiltersFromDatabase,
            neutralCyan = if ("neutralCyan" in keys) source.neutralCyan else target.neutralCyan,
            neutralMagenta = if ("neutralMagenta" in keys) source.neutralMagenta else target.neutralMagenta,
            neutralYellow = if ("neutralYellow" in keys) source.neutralYellow else target.neutralYellow,
            paperGamma = if ("paperGamma" in keys) source.paperGamma else target.paperGamma,
            paperGammaFast = if ("paperGammaFast" in keys) source.paperGammaFast else target.paperGammaFast,
            paperGammaSlow = if ("paperGammaSlow" in keys) source.paperGammaSlow else target.paperGammaSlow,
            paperGammaRed = if ("paperGammaRed" in keys) source.paperGammaRed else target.paperGammaRed,
            paperGammaGreen = if ("paperGammaGreen" in keys) source.paperGammaGreen else target.paperGammaGreen,
            paperGammaBlue = if ("paperGammaBlue" in keys) source.paperGammaBlue else target.paperGammaBlue,
            paperDeveloperExhaustion = if ("paperDeveloperExhaustion" in keys) source.paperDeveloperExhaustion else target.paperDeveloperExhaustion,
            printIlluminant = if ("printIlluminant" in keys) source.printIlluminant else target.printIlluminant,
            printCompensation = if ("printCompensation" in keys) source.printCompensation else target.printCompensation,
            normalizePrintExposure = if ("normalizePrintExposure" in keys) source.normalizePrintExposure else target.normalizePrintExposure,
            preflashYellow = if ("preflashYellow" in keys) source.preflashYellow else target.preflashYellow,
            preflashMagenta = if ("preflashMagenta" in keys) source.preflashMagenta else target.preflashMagenta,
            scanSharpenAmount = if ("scanSharpenAmount" in keys) source.scanSharpenAmount else target.scanSharpenAmount,
            scanSharpenRadius = if ("scanSharpenRadius" in keys) source.scanSharpenRadius else target.scanSharpenRadius,
            scanBlur = if ("scanBlur" in keys) source.scanBlur else target.scanBlur,
            scanGlarePercent = if ("scanGlarePercent" in keys) source.scanGlarePercent else target.scanGlarePercent,
            scanGlareRoughness = if ("scanGlareRoughness" in keys) source.scanGlareRoughness else target.scanGlareRoughness,
            scanGlareBlur = if ("scanGlareBlur" in keys) source.scanGlareBlur else target.scanGlareBlur,
            scanWhiteCorrection = if ("scanWhiteCorrection" in keys) source.scanWhiteCorrection else target.scanWhiteCorrection,
            scanBlackCorrection = if ("scanBlackCorrection" in keys) source.scanBlackCorrection else target.scanBlackCorrection,
            scanWhiteLevel = if ("scanWhiteLevel" in keys) source.scanWhiteLevel else target.scanWhiteLevel,
            scanBlackLevel = if ("scanBlackLevel" in keys) source.scanBlackLevel else target.scanBlackLevel,
            outputGamut = if ("outputGamut" in keys) source.outputGamut else target.outputGamut,
            metering = if ("autoExposure" in keys && source.autoExposure) source.metering else target.metering,
            preferredOutputRoute = preference,
            imprint = target.imprint.copy(
                exposure = if ("imprint.exposure" in keys) source.imprint.exposure else target.imprint.exposure,
                dateEnabled = if ("imprint.dateEnabled" in keys) source.imprint.dateEnabled else target.imprint.dateEnabled,
                dateStyle = if ("imprint.dateStyle" in keys) source.imprint.dateStyle else target.imprint.dateStyle,
                datePlacement = if ("imprint.datePlacement" in keys) source.imprint.datePlacement else target.imprint.datePlacement,
                corner = if ("imprint.corner" in keys) source.imprint.corner else target.imprint.corner,
                size = if ("imprint.size" in keys) source.imprint.size else target.imprint.size,
                glow = if ("imprint.glow" in keys) source.imprint.glow else target.imprint.glow,
            ),
        )
        val output = when {
            !route && !filmChanged -> target.outputRoute
            selected.isReversalFilm -> "direct"
            route -> source.outputRoute
            target.isReversalFilm -> target.preferredOutputRoute ?: "print"
            else -> target.outputRoute
        }
        val routed = if (output == selected.outputRoute) selected else selected.copy(outputRoute = output)
        val framed = if (keys.any { it.startsWith("independentBorder.") }) {
            mergeBorder(source, routed, keys, drafts, height > width)
        } else routed
        val mode = "crop.mode" in keys
        val center = "composition.center" in keys
        val zoom = "composition.zoom" in keys
        val straighten = "composition.straightenDegrees" in keys
        if (!mode && !center && !zoom && !straighten) return framed
        val a = source.crop.transform
        val b = target.crop.transform
        val crop = target.crop.copy(
            mode = if (mode) source.crop.mode else target.crop.mode,
            transform = b.copy(
                centerX = if (center) a.centerX else b.centerX,
                centerY = if (center) a.centerY else b.centerY,
                zoom = if (zoom) a.zoom else b.zoom,
                straightenDegrees = if (straighten) a.straightenDegrees else b.straightenDegrees,
                targetAspect = when {
                    !mode -> b.targetAspect
                    source.crop.mode == CropMode.FREE -> a.targetAspect
                    else -> source.crop.mode.aspect
                },
            ),
        )
        if (!center || crop == target.crop || width <= 0 || height <= 0) return framed.copy(crop = crop)
        // Clamp the transferred center against this photo's aperture, never the source dimensions.
        val result = framed.copy(crop = crop)
        val fit = result.presentationTransform(width, height)
        return result.copy(crop = crop.copy(transform = crop.transform.copy(centerX = fit.centerX, centerY = fit.centerY)))
    }

    private fun mergeBorder(
        source: EditorState, target: EditorState, keys: Set<String>, drafts: BorderDrafts, portrait: Boolean,
    ): EditorState {
        val src = source.activeIndependentBorder
        val active = target.activeIndependentBorder
        if (src == null) {
            return if ("independentBorder.enabled" in keys && active != null)
                target.selectIndependentBorder(IndependentBorderSelection.Off) else target
        }
        if (active == null && "independentBorder.enabled" !in keys) return target
        val previous = active ?: drafts.disabled
        val gauge = "independentBorder.format" in keys
        val chooseStyle = "independentBorder.style" in keys
        val medium = if (gauge || (previous == null && chooseStyle)) src.style.isMedium
            else previous?.style?.isMedium ?: false
        // A template always belongs to one gauge. A style-only edit never silently changes gauge.
        val default = if (medium) IndependentBorderTemplate.SINGLE_RAIL_120 else IndependentBorderTemplate.SOLID_SQUARES_135
        val style = when {
            chooseStyle && src.style.isMedium == medium -> src.style
            previous != null && previous.style.isMedium == medium -> previous.style
            else -> default
        }
        val base = previous?.takeIf { it.style.isMedium == medium }
            ?: drafts.applySize(Template(style, portrait = portrait))
        val mark = "independentBorder.modelMark" in keys
        val small = if (!medium && !src.style.isMedium && "independentBorder.format135" in keys)
            src.format135 else base.format135
        val size = if (medium && "independentBorder.mediumFormat" in keys)
            src.mediumFormat ?: base.mediumFormat else base.mediumFormat
        val next = Template(
            style = style,
            frame = if ("independentBorder.frame" in keys) src.frame else previous?.frame,
            modelMark = if (mark) src.modelMark else previous?.modelMark,
            // The legacy short code is not a selectable parameter. A changed
            // model mark resets it, exactly as in the single-picture border editor.
            shortMark = if (style.hasShortMark && (!mark || src.modelMark == previous?.modelMark))
                previous?.shortMark else null,
            portrait = if ("independentBorder.portrait" in keys) src.portrait else previous?.portrait ?: portrait,
            whiteHoles = !medium && if ("independentBorder.whiteHoles" in keys && !src.style.isMedium)
                src.whiteHoles else base.whiteHoles,
            mediumFormat = size,
            format135 = small,
            artworkVersion = if (style == base.style && small == base.format135) base.artworkVersion
                else style.currentArtworkVersion,
        )
        return target.selectIndependentBorder(next)
    }
}
