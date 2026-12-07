package dev.filmroom.fotufilm

import dev.filmroom.R
import org.json.JSONObject

enum class EditorEngine(val id: String) {
    FILMROOM("filmroom"),
    FOTUFILM("fotufilm");

    companion object {
        fun read(id: String): EditorEngine = entries.first { it.id == id }
    }
}

internal enum class FotuGroup(val label: Int, val icon: Int) {
    STOCK(R.string.fotu_stock, R.drawable.ic_film),
    TONE(R.string.fotu_tone, R.drawable.ic_adjust),
    COLOR(R.string.fotu_color, R.drawable.ic_tool_saturation),
    DEVELOPMENT(R.string.fotu_development, R.drawable.ic_adjust),
    GRAIN(R.string.fotu_grain, R.drawable.ic_grain),
    LIGHT(R.string.fotu_light, R.drawable.ic_halation),
    PRINT(R.string.fotu_print, R.drawable.ic_film),
}

internal data class FotuSlider(
    val id: String,
    val label: Int,
    val group: FotuGroup,
    val range: ClosedFloatingPointRange<Float>,
    val default: Float = 0f,
)

internal data class FotuChoice(
    val id: String,
    val label: Int,
    val group: FotuGroup,
    val options: List<Pair<String, Int>>,
) {
    val default get() = options.first().first
}

class FotuSettings private constructor(
    val stock: String,
    val medium: String,
    val push: Float,
    private val values: Map<String, Float>,
    private val selections: Map<String, String>,
) {
    internal fun value(control: FotuSlider) = values[control.id] ?: control.default
    internal fun value(id: String) = value(sliderById.getValue(id))
    internal fun choice(control: FotuChoice) = selections[control.id] ?: control.default
    internal fun choice(id: String) = choice(choiceById.getValue(id))

    internal fun setting(control: FotuSlider, value: Float): FotuSettings {
        require(value.isFinite() && value in control.range)
        val next = if (value == control.default) values - control.id else values + (control.id to value)
        return FotuSettings(stock, medium, push, next, selections)
    }

    internal fun choosing(control: FotuChoice, value: String): FotuSettings {
        require(control.options.any { it.first == value })
        val next = if (value == control.default) selections - control.id else selections + (control.id to value)
        return FotuSettings(stock, medium, push, values, next)
    }

    internal fun selectStock(stock: FotuStock): FotuSettings {
        val output = medium.takeIf { it in stock.media } ?: "screen"
        return FotuSettings(stock.id, output, push.takeIf { it in stock.pushStops } ?: 0f, values, selections)
    }

    internal fun selectMedium(medium: String): FotuSettings {
        require(medium in FotuCatalog.media)
        return FotuSettings(stock, medium, push, values, selections)
    }

    internal fun selectPush(stops: Float): FotuSettings {
        require(stops.isFinite() && stops in -10f..10f)
        return FotuSettings(stock, medium, stops, values, selections)
    }

    internal fun reset() = FotuSettings(stock, medium, 0f, emptyMap(), emptyMap())

    internal fun active(id: String): Boolean = when (id) {
        "digital-reference" -> medium == "screen"
        "grain-colour", "grain-softness", "grain-red", "grain-green", "grain-blue" -> choice("grain-model") == "film"
        "fringe-radius" -> value("fringe") > 0f
        "printer" -> medium !in FotuCatalog.nonPaper
        "printer-red", "printer-green", "printer-blue" ->
            choice("printer") == "optical" && medium in FotuCatalog.projected
        "printer-lamp", "printer-magenta", "printer-yellow" ->
            choice("printer") == "optical" && medium !in FotuCatalog.nonPaper && medium !in FotuCatalog.projected
        "printer-exposure", "printer-preflash" ->
            choice("printer") == "optical" && medium !in FotuCatalog.nonPaper
        "enlarger", "print-light" -> medium !in FotuCatalog.nonPaper
        else -> true
    }

    internal fun json() = JSONObject()
        .put("stock", stock)
        .put("medium", medium)
        .put("push", push)
        .put("values", JSONObject(values.toSortedMap()))
        .put("choices", JSONObject(selections.toSortedMap()))

    override fun equals(other: Any?): Boolean = other is FotuSettings &&
        stock == other.stock && medium == other.medium && push == other.push &&
        values == other.values && selections == other.selections

    override fun hashCode(): Int = arrayOf(stock, medium, push, values, selections).contentHashCode()

    companion object {
        val DEFAULT = FotuSettings("portra400", "screen", 0f, emptyMap(), emptyMap())
        private val stockId = Regex("[a-z0-9-]{1,64}")

        internal fun read(json: JSONObject): FotuSettings {
            val stock = json.getString("stock").also { require(stockId.matches(it)) }
            val medium = json.getString("medium").also { require(it in FotuCatalog.media) }
            var result = FotuSettings(stock, medium, 0f, emptyMap(), emptyMap()).selectPush(
                (json.get("push") as Number).toFloat()
            )
            val numbers = json.getJSONObject("values")
            for (id in numbers.keys()) {
                result = result.setting(sliderById.getValue(id), (numbers.get(id) as Number).toFloat())
            }
            val choices = json.getJSONObject("choices")
            for (id in choices.keys()) {
                result = result.choosing(choiceById.getValue(id), choices.get(id) as String)
            }
            return result
        }

        internal val sliders = listOf(
            FotuSlider("strength", R.string.fotu_strength, FotuGroup.TONE, 0f..1f, 1f),
            FotuSlider("ev", R.string.fotu_exposure, FotuGroup.TONE, -2f..2f),
            FotuSlider("highlights", R.string.fotu_highlights, FotuGroup.TONE, -1f..1f),
            FotuSlider("shadows", R.string.fotu_shadows, FotuGroup.TONE, -1f..1f),
            FotuSlider("shadow-detail", R.string.fotu_shadow_detail, FotuGroup.TONE, 0f..1f),
            FotuSlider("highlight-detail", R.string.fotu_highlight_detail, FotuGroup.TONE, 0f..1f),
            FotuSlider("print-correction", R.string.fotu_print_correction, FotuGroup.TONE, 0f..1f),
            FotuSlider("black-point", R.string.fotu_black_point, FotuGroup.TONE, 0f..0.5f),
            FotuSlider("white-point", R.string.fotu_white_point, FotuGroup.TONE, 0.5f..1f, 1f),
            FotuSlider("saturation", R.string.fotu_saturation, FotuGroup.COLOR, 0f..2f, 1f),
            FotuSlider("vibrance", R.string.fotu_vibrance, FotuGroup.COLOR, -1f..1f),
            FotuSlider("warmth", R.string.fotu_warmth, FotuGroup.COLOR, -1f..1f),
            FotuSlider("tint", R.string.fotu_tint, FotuGroup.COLOR, -1f..1f),
            FotuSlider("couplers", R.string.fotu_couplers, FotuGroup.COLOR, 0f..2f, 1f),
            FotuSlider("grade-lift", R.string.fotu_grade_lift, FotuGroup.COLOR, -1f..1f),
            FotuSlider("grade-gain", R.string.fotu_grade_gain, FotuGroup.COLOR, -1f..1f),
            FotuSlider("camera-preflash", R.string.fotu_camera_preflash, FotuGroup.DEVELOPMENT, 0f..0.25f),
            FotuSlider("expired", R.string.fotu_expired, FotuGroup.DEVELOPMENT, 0f..20f),
            FotuSlider("bleach", R.string.fotu_bleach, FotuGroup.DEVELOPMENT, 0f..1f),
            FotuSlider("grain-amount", R.string.fotu_grain_amount, FotuGroup.GRAIN, 0f..2f, 1f),
            FotuSlider("grain-size", R.string.fotu_grain_size, FotuGroup.GRAIN, 0.5f..2f, 1f),
            FotuSlider("grain-colour", R.string.fotu_grain_colour, FotuGroup.GRAIN, 0f..1f, 1f),
            FotuSlider("grain-softness", R.string.fotu_grain_softness, FotuGroup.GRAIN, 0.5f..2f, 1f),
            FotuSlider("grain-red", R.string.fotu_grain_red, FotuGroup.GRAIN, 0f..2f, 1f),
            FotuSlider("grain-green", R.string.fotu_grain_green, FotuGroup.GRAIN, 0f..2f, 1f),
            FotuSlider("grain-blue", R.string.fotu_grain_blue, FotuGroup.GRAIN, 0f..2f, 1f),
            FotuSlider("mottle", R.string.fotu_mottle, FotuGroup.GRAIN, 0f..0.9f),
            FotuSlider("halation", R.string.fotu_halation, FotuGroup.LIGHT, 0f..4f, 1f),
            FotuSlider("halation-colour", R.string.fotu_halation_colour, FotuGroup.LIGHT, 0f..1f),
            FotuSlider("coupler-reach", R.string.fotu_coupler_reach, FotuGroup.LIGHT, 0f..3f, 1f),
            FotuSlider("coupler-rg", R.string.fotu_coupler_rg, FotuGroup.LIGHT, 0f..3f, 1f),
            FotuSlider("coupler-gb", R.string.fotu_coupler_gb, FotuGroup.LIGHT, 0f..3f, 1f),
            FotuSlider("coupler-self", R.string.fotu_coupler_self, FotuGroup.LIGHT, 0f..3f, 1f),
            FotuSlider("flare", R.string.fotu_flare, FotuGroup.LIGHT, 0f..1f),
            FotuSlider("fringe", R.string.fotu_fringe, FotuGroup.LIGHT, 0f..1f),
            FotuSlider("fringe-radius", R.string.fotu_fringe_radius, FotuGroup.LIGHT, 20f..300f, 100f),
            FotuSlider("printer-lamp", R.string.fotu_printer_lamp, FotuGroup.PRINT, 2800f..3600f, 3200f),
            FotuSlider("printer-magenta", R.string.fotu_printer_magenta, FotuGroup.PRINT, 0f..1.2f, 0.4f),
            FotuSlider("printer-yellow", R.string.fotu_printer_yellow, FotuGroup.PRINT, 0f..1.2f, 0.5f),
            FotuSlider("printer-exposure", R.string.fotu_printer_exposure, FotuGroup.PRINT, -6f..6f),
            FotuSlider("printer-red", R.string.fotu_printer_red, FotuGroup.PRINT, 1f..50f, 25f),
            FotuSlider("printer-green", R.string.fotu_printer_green, FotuGroup.PRINT, 1f..50f, 25f),
            FotuSlider("printer-blue", R.string.fotu_printer_blue, FotuGroup.PRINT, 1f..50f, 25f),
            FotuSlider("printer-preflash", R.string.fotu_printer_preflash, FotuGroup.PRINT, 0f..0.1f),
        )
        internal val choices = listOf(
            FotuChoice("digital-reference", R.string.fotu_digital_reference, FotuGroup.TONE, listOf(
                "" to R.string.fotu_auto_levels, "graded-print" to R.string.fotu_graded_print,
                "reference-exposure" to R.string.fotu_reference_exposure,
            )),
            FotuChoice("local-tone", R.string.fotu_local_tone, FotuGroup.TONE, listOf(
                "1" to R.string.fotu_on, "0" to R.string.fotu_off,
            )),
            FotuChoice("grade-space", R.string.fotu_grade_space, FotuGroup.COLOR, listOf(
                "0" to R.string.fotu_linear_grade, "1" to R.string.fotu_encoded_grade,
            )),
            FotuChoice("grain-model", R.string.fotu_grain_model, FotuGroup.GRAIN, listOf(
                "standard" to R.string.fotu_grain_standard, "film" to R.string.fotu_grain_film,
            )),
            FotuChoice("enlarger", R.string.fotu_enlarger, FotuGroup.PRINT, listOf(
                "" to R.string.fotu_diffuse, "condenser" to R.string.fotu_condenser,
            )),
            FotuChoice("printer", R.string.fotu_printer, FotuGroup.PRINT, listOf(
                "digital" to R.string.fotu_printer_digital, "optical" to R.string.fotu_printer_optical,
            )),
            FotuChoice("print-light", R.string.fotu_print_light, FotuGroup.PRINT, listOf(
                "" to R.string.fotu_light_d50, "d65" to R.string.fotu_light_d65,
                "tungsten" to R.string.fotu_light_tungsten,
            )),
        )
        internal val sliderById = sliders.associateBy { it.id }
        private val choiceById = choices.associateBy { it.id }
    }
}
