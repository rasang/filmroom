package dev.filmroom.ui

import android.content.Context
import android.content.res.AssetManager
import dev.filmroom.R
import dev.filmroom.model.FilmProfileCapabilities
import org.json.JSONObject
import java.util.Locale

internal enum class StoryDeck(val folder: String) { FILM("film-stories"), PRINT("print-stories") }

/** Identified by the engine profile, not the list position or a shared packaging render. */
internal data class FilmStory(
    val id: String, val serial: String, val brand: String, val model: String,
    val line1: String, val line2: String, val ink: String, val kind: String,
    val speed: String, val process: String, val type: String, val code: String,
    val doc: String, val url: String, val title: String, val body: String,
    val deck: StoryDeck = StoryDeck.FILM, val feature: String = ""
) {
    val name get() = "$brand $model"
    val isNone get() = id == "none"
    val isPrint get() = deck == StoryDeck.PRINT

    fun facts(c: Context): List<Pair<Int, String>> {
        if (isPrint && isNone) return emptyList()
        if (isNone) return listOf(
            R.string.film_story_capture to c.getString(R.string.film_story_digital),
            R.string.film_story_chamber to c.getString(R.string.film_story_empty),
            R.string.film_story_light to c.getString(R.string.film_story_as_shot)
        )
        val processLabel = when (process) {
            "D-94A" -> R.string.film_story_first_developer
            "D-96", "D-97" -> R.string.film_story_developer
            else -> R.string.film_story_process
        }
        val processing = processLabel to if (process == "B&W") c.getString(R.string.film_story_bw) else process
        if (isPrint) {
            val bw = id in FilmProfileCapabilities.monochromePrints
            val material = when (type) {
                "cine_print" -> if (bw) R.string.print_story_film_bw else R.string.print_story_film
                else -> if (bw) R.string.print_story_paper_bw else R.string.print_story_paper
            }
            return listOf(R.string.print_story_material to c.getString(material), processing,
                R.string.print_story_feature to feature)
        }
        val detail = when (type) {
            "pan" -> R.string.film_story_sensitivity to c.getString(R.string.film_story_pan)
            "orthopan" -> R.string.film_story_sensitivity to c.getString(R.string.film_story_orthopan)
            "ortho" -> R.string.film_story_sensitivity to c.getString(R.string.film_story_ortho)
            "red" -> R.string.film_story_sensitivity to c.getString(R.string.film_story_red)
            "plus1", "plus2" -> R.string.film_story_rating to c.getString(R.string.film_story_push, type.last().digitToInt())
            "aps" -> R.string.film_story_format to "APS"
            "tungsten" -> R.string.film_story_light to c.getString(R.string.film_story_tungsten)
            else -> R.string.film_story_light to c.getString(R.string.film_story_daylight)
        }
        return listOf(
            (if (speed.startsWith("EI")) R.string.film_story_ei else R.string.film_story_speed) to speed,
            processing,
            if (code.isEmpty()) detail else R.string.film_story_code to code
        )
    }

    fun reference(c: Context): String = listOfNotNull(doc, when {
        code == "5222" -> c.getString(R.string.film_story_mono_speed, 250, 200)
        code == "7266" -> c.getString(R.string.film_story_mono_speed, 200, 160)
        code.isEmpty() -> null
        type == "tungsten" -> c.getString(R.string.film_story_tungsten)
        else -> c.getString(R.string.film_story_daylight)
    }).joinToString("\n")

    companion object {
        /** Called on the IO dispatcher, once per editor. Only the current language is read. */
        fun load(assets: AssetManager, language: String, deck: StoryDeck = StoryDeck.FILM): Map<String, FilmStory> {
            fun json(name: String) = assets.open("${deck.folder}/$name.json")
                .bufferedReader().use { JSONObject(it.readText()) }
            val catalog = json("catalog")
            val strings = json(language)
            fun serial(no: Int) = String.format(Locale.ROOT, "Nº %03d / %03d", no, catalog.length())
            return buildMap {
                // A frontispiece outside the numbered film catalog. No fictitious stock or datasheet.
                val empty = strings.getJSONArray("none")
                val print = deck == StoryDeck.PRINT
                val name = if (print) "No Print" else "Original"
                put("none", FilmStory(
                    id = "none", serial = serial(0), brand = "Filmroom", model = name,
                    line1 = name, line2 = "000", ink = if (print) "blank" else "original",
                    kind = if (print) "NO PRINT MEDIUM" else "DIGITAL ORIGINAL",
                    speed = "", process = "", type = if (print) "none" else "digital", code = "", doc = "", url = "",
                    title = empty.getString(0), body = empty.getString(1), deck = deck
                ))
                for (key in catalog.keys()) {
                    val item = catalog.getJSONObject(key)
                    val text = strings.optJSONArray(key) ?: continue
                    val lines = item.getJSONArray("lines")
                    put(key, FilmStory(
                        key, serial(item.getInt("no")), item.getString("brand"), item.getString("model"),
                        lines.getString(0), lines.getString(1), item.getString("ink"), item.getString("kind"),
                        if (print) "" else item.getString("speed"), item.getString("process"), item.getString("type"),
                        item.optString("code"), item.getString("doc"), item.optString("url"),
                        text.getString(0), text.getString(1), deck, if (print) text.getString(2) else ""
                    ))
                }
            }
        }
    }
}
