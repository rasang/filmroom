package dev.filmroom.border

import org.json.JSONObject

/**
 * The artwork is display-referred and independent of the film and paper profiles.
 * Absence of this setting in a persisted recipe is not [Off]; it means legacy behavior.
 */
sealed class IndependentBorderSelection {
    data object Off : IndependentBorderSelection()

    data class Template(
        val style: IndependentBorderTemplate,
        val frame: Int? = null,
        val modelMark: String? = null,
        val shortMark: String? = null,
        val portrait: Boolean = false,
        val whiteHoles: Boolean = !style.isMedium,
        val artworkVersion: Int = style.currentArtworkVersion,
        val mediumFormat: MediumFormat? = if (style.isMedium) MediumFormat.MF67 else null,
        val format135: Format135 = Format135.STANDARD,
    ) : IndependentBorderSelection() {
        init {
            require(frame == null || frame in 1..99)
            require(modelMark == null || modelMark.length <= 32 && modelMark.all { it in ' '..'~' || it == 'Ⅲ' })
            require(shortMark == null || shortMark.length <= 12 && shortMark.all { it in ' '..'~' || it == 'Ⅲ' })
            require(artworkVersion in 1..style.currentArtworkVersion)
            require(style.isMedium == (mediumFormat != null))
            require(format135 == Format135.STANDARD || (!style.isMedium && artworkVersion >= style.modelOnlyVersion))
            require(!style.isMedium || !whiteHoles) // 120 has no perforations
            require(style.hasShortMark || shortMark == null)
        }

        /** Upgrade only the resolved rendering. Keep recipes and queued snapshots on their own versions. */
        fun withCurrentRenderGeometry(): Template =
            if (artworkVersion == style.currentArtworkVersion) this else copy(artworkVersion = style.currentArtworkVersion)

        internal val usesContinuous120 get() = style.isMedium &&
            artworkVersion >= IndependentMediumRailPlan.STRIP_VERSION
        internal val usesOutputInk get() = style.isMedium &&
            artworkVersion >= IndependentMediumRailPlan.OUTPUT_INK_VERSION
        internal val usesModelOnlyArtwork get() = artworkVersion >= style.modelOnlyVersion
        internal val usesSquareRail get() = style == IndependentBorderTemplate.SOLID_SQUARES_135 && artworkVersion >= 5
        internal val displayedFrame get() = frame ?: style.firstFrame

        internal val hasInkOverrides get() = frame != null || modelMark != null || shortMark != null

        /** Frozen snapshots may materialize Auto ink; explicit user inputs must match verbatim. */
        internal fun allowsFrozenInk(frozen: Template): Boolean =
            style == frozen.style &&
                (modelMark == null || modelMark == frozen.modelMark) &&
                (shortMark == null || shortMark == frozen.shortMark) &&
                // An older editor selection can have been frozen by a newer renderer.
                frozen.artworkVersion >= artworkVersion &&
                frozen.copy(modelMark = modelMark, shortMark = shortMark, artworkVersion = artworkVersion) == this
    }

    fun json(): JSONObject = JSONObject().apply {
        put("schema", 1)
        when (val s = this@IndependentBorderSelection) {
            Off -> put("mode", "off")
            is Template -> {
                put("mode", "template")
                put("style", s.style.wireId)
                put("artworkVersion", s.artworkVersion)
                s.frame?.let { put("frame", it) }
                s.modelMark?.let { put("modelMark", it) }
                s.shortMark?.let { put("shortMark", it) }
                put("portrait", s.portrait)
                put("whiteHoles", s.whiteHoles)
                s.mediumFormat?.let { put("mediumFormat", it.name) }
                if (s.format135 != Format135.STANDARD) put("format135", s.format135.name)
            }
        }
    }

    companion object {
        fun fromJson(json: JSONObject): IndependentBorderSelection {
            require(json.get("schema") == 1 || json.get("schema") == 1L)
            return when (json.getString("mode")) {
                "off" -> { require(json.keys().asSequence().toSet()==setOf("schema","mode")); Off }
                "template" -> {
                    require(json.keys().asSequence().all{it in setOf("schema","mode","style","artworkVersion","frame",
                        "modelMark","shortMark","portrait","whiteHoles","mediumFormat","format135")})
                    for(k in listOf("style","modelMark","shortMark","mediumFormat","format135"))if(json.has(k))require(json.get(k) is String)
                    for(k in listOf("portrait","whiteHoles"))if(json.has(k))require(json.get(k) is Boolean)
                    val style = IndependentBorderTemplate.parse(json.getString("style"))
                    val rev = integer(json, "artworkVersion", 1..style.currentArtworkVersion) ?: error("Missing artworkVersion")
                    val format = if (json.has("mediumFormat")) MediumFormat.valueOf(json.getString("mediumFormat")) else null
                    Template(
                        style = style,
                        artworkVersion = rev,
                        frame = integer(json, "frame", 1..99),
                        modelMark = if (json.has("modelMark")) json.getString("modelMark") else null,
                        shortMark = if (json.has("shortMark")) json.getString("shortMark") else null,
                        portrait = if (json.has("portrait")) json.getBoolean("portrait") else false,
                        whiteHoles = if (json.has("whiteHoles")) json.getBoolean("whiteHoles") else false,
                        mediumFormat = format,
                        format135 = if (json.has("format135")) Format135.valueOf(json.getString("format135")) else Format135.STANDARD,
                    )
                }
                else -> error("Unknown independent border selection mode")
            }
        }

        private fun integer(json: JSONObject, key: String, range: IntRange): Int? =
            if (!json.has(key)) null else json.get(key).let {
                require(it is Int || it is Long) { "$key must be an integer" }
                val n = (it as Number).toLong()
                require(n >= range.first && n <= range.last) { "$key out of range" }
                n.toInt()
            }
    }
}

enum class IndependentBorderTemplate(
    val wireId: String,
    val assetKey: String,
    val isMedium: Boolean = false,
    val hasShortMark: Boolean = false,
    val firstFrame: Int = 25,
) {
    BARCODE_135("135.barcode", "01-bar"),
    COLOR_LINES_135("135.color-lines", "02-line", firstFrame = 17),
    SOLID_SQUARES_135("135.solid-squares", "03-square", firstFrame = 29),
    SIMPLE_135("135.simple", "04-plain"),
    OUTLINE_ARROW_135("135.outline-arrow", "05-arrow"),
    REVERSE_PLATE_135("135.reverse-plate", "06-plate", firstFrame = 8),
    SPLIT_MARKS_120("120.split-marks", "07-split", isMedium = true, firstFrame = 8),
    SINGLE_RAIL_120("120.single-rail", "08-one", isMedium = true, firstFrame = 10),
    DOUBLE_RAIL_120("120.double-rail", "09-both", isMedium = true, hasShortMark = true, firstFrame = 10),
    REVERSE_PLATE_120("120.reverse-plate", "10-mplate", isMedium = true, hasShortMark = true, firstFrame = 9);

    // Earlier snapshots include stock-specific codes baked into the template scans.
    internal val modelOnlyVersion get() = if (isMedium) 3 else 4
    // The positions of the four 160NC squares were baked in through v4.
    internal val currentArtworkVersion get() = when {
        isMedium -> IndependentMediumRailPlan.OUTPUT_INK_VERSION
        this == SOLID_SQUARES_135 -> IndependentSquare135.VERSION
        else -> modelOnlyVersion
    }

    companion object {
        fun parse(wireId: String): IndependentBorderTemplate = entries.firstOrNull { it.wireId == wireId }
            ?: error("Unknown independent border template: $wireId")
    }
}
