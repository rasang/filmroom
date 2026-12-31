package dev.filmroom

import android.content.Context
import dev.filmroom.border.Format135
import dev.filmroom.border.IndependentBorderTemplate
import dev.filmroom.border.MediumFormat
import dev.filmroom.i18n.L10n
import dev.filmroom.model.CropMode
import dev.filmroom.model.EditorState
import dev.filmroom.ui.AutoExposureChoice
import org.json.JSONObject

internal class BatchSyncValues(private val context: Context, private val source: EditorState) {
    private val defaults = EditorState()
    private fun text(id: Int) = context.getString(id)
    private val profiles by lazy {
        val rows = context.assets.open("engine-data/profile_catalog.json").bufferedReader()
            .use { JSONObject(it.readText()).getJSONArray("profiles") }
        (0 until rows.length()).associate { i ->
            val profile = rows.getJSONObject(i)
            profile.getString("id") to profile.getString("name")
        }
    }
    private fun stock(id: String) = if (id == "none") text(R.string.film_none) else profiles[id] ?: id
    fun film() = stock(source.filmStock)
    fun changed(field: BatchSyncField) = field.value(source) != field.value(defaults)
    fun display(field: BatchSyncField): String {
        val value = field.value(source) ?: return "—"
        fun number(pattern: String) = L10n.format(pattern, (value as Number).toDouble())
        return when (field.key) {
            "filmStock", "paperStock" -> stock(value.toString())
            "autoExposure" -> AutoExposureChoice.options.firstOrNull { it.first == value }?.second ?: value.toString()
            "filmDevelopmentTime", "paperDevelopmentTime" ->
                if (value == 0f) text(R.string.bw_development_default) else number("%.1f min")
            "filmExposure", "brightness", "highlightBoostEv", "highlightProtectEv", "printExposureEv" -> number("%+.1f EV")
            "filmFormatMm" -> number("%.1f mm")
            "lensBlurUm", "dirDiffusionUm", "grainClumpSizeUm" -> number("%.2f μm")
            "grainClumpStrengthNm" -> number("%.0f nm")
            "scanSharpenRadius" -> number("%.2f px")
            "scanGlarePercent" -> number("%.2f%%")
            "composition.center" -> source.crop.transform.run { L10n.format("%.1f%% · %.1f%%", centerX*100, centerY*100) }
            "composition.zoom" -> number("%.2f×")
            "composition.straightenDegrees" -> number("%+.1f°")
            "crop.mode" -> when (val mode = source.crop.mode) {
                CropMode.ORIGINAL -> text(R.string.batch_sync_original)
                CropMode.FREE -> text(R.string.text_d1047eed5dd5)
                CropMode.SQUARE -> "1:1"
                else -> mode.name.removePrefix("RATIO_").replace('_', ':')
            }
            "independentBorder.portrait" -> text(if (value == true) R.string.border_panel_portrait_short else R.string.border_panel_landscape_short)
            "independentBorder.modelMark" -> when (value) {
                BatchSync.AutoMark -> text(R.string.batch_sync_auto)
                "" -> text(R.string.border_panel_hidden)
                else -> value.toString()
            }
            "independentBorder.style" -> text(when (value as IndependentBorderTemplate) {
                IndependentBorderTemplate.BARCODE_135 -> R.string.batch_sync_barcode
                IndependentBorderTemplate.COLOR_LINES_135 -> R.string.batch_sync_lines
                IndependentBorderTemplate.SOLID_SQUARES_135 -> R.string.batch_sync_solid
                IndependentBorderTemplate.SIMPLE_135 -> R.string.batch_sync_simple
                IndependentBorderTemplate.OUTLINE_ARROW_135 -> R.string.batch_sync_arrow
                IndependentBorderTemplate.REVERSE_PLATE_135, IndependentBorderTemplate.REVERSE_PLATE_120 -> R.string.batch_sync_reverse
                IndependentBorderTemplate.SPLIT_MARKS_120 -> R.string.batch_sync_split
                IndependentBorderTemplate.SINGLE_RAIL_120 -> R.string.batch_sync_single
                IndependentBorderTemplate.DOUBLE_RAIL_120 -> R.string.batch_sync_double
            })
            "independentBorder.format135" -> when (value as Format135) {
                Format135.STANDARD -> text(R.string.independent_border_standard)
                Format135.HALF -> text(R.string.independent_border_half)
                Format135.XPAN -> "XPan"
            }
            "independentBorder.mediumFormat" -> (value as MediumFormat).label
            "imprint.datePlacement" -> text(if (value == "edge") R.string.border_panel_tool else R.string.text_7b50017ae47e)
            else -> when (value) {
                is Boolean -> text(if (value) R.string.text_8da97ddda990 else R.string.text_3fd47edce45b)
                is Float, is Double -> number("%.2f")
                "print" -> text(R.string.text_499e8c373806)
                "direct" -> text(R.string.text_b5ef62893e01)
                "stock" -> text(R.string.text_683099bf5b6c)
                "red" -> text(R.string.text_789f61dbfcc7)
                "amber" -> text(R.string.text_d5234258fd84)
                "neutral" -> text(R.string.text_574ce385b86d)
                "off" -> text(R.string.text_3fd47edce45b)
                "glimmerglass" -> text(R.string.text_2eb88a373a7f)
                "black_pro_mist" -> text(R.string.text_adb439547ac9)
                "pro_mist" -> text(R.string.text_3b339febf98c)
                "cinebloom" -> text(R.string.text_aaf1818f550f)
                "top_left" -> text(R.string.batch_sync_top_left)
                "top_right" -> text(R.string.batch_sync_top_right)
                "bottom_left" -> text(R.string.batch_sync_bottom_left)
                "bottom_right" -> text(R.string.batch_sync_bottom_right)
                "contax_t2" -> "CONTAX T2"
                "yashica_t4" -> "Yashica T4"
                "canon_data_back" -> "Canon Data Back"
                "canon_luna" -> "Canon Luna"
                else -> value.toString()
            }
        }
    }
}
