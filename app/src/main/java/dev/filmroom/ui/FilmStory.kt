package dev.filmroom.ui

import android.content.Context
import android.content.res.AssetManager
import dev.filmroom.R
import org.json.JSONObject
import java.util.Locale

/** Identified by the engine profile, not the list position or a shared packaging render. */
internal data class FilmStory(
    val id: String, val serial: String, val brand: String, val model: String,
    val line1: String, val line2: String, val ink: String, val kind: String,
    val speed: String, val process: String, val type: String, val code: String,
    val doc: String, val url: String, val title: String, val body: String
) {
    val name get() = "$brand $model"

    fun facts(c: Context): List<Pair<Int, String>> {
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
        val processLabel = when (process) {
            "D-94A" -> R.string.film_story_first_developer
            "D-96" -> R.string.film_story_developer
            else -> R.string.film_story_process
        }
        return listOf(
            (if (speed.startsWith("EI")) R.string.film_story_ei else R.string.film_story_speed) to speed,
            processLabel to if (process == "B&W") c.getString(R.string.film_story_bw) else process,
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
        fun load(assets: AssetManager, language: String): Map<String, FilmStory> {
            fun json(name: String) = assets.open("film-stories/$name.json")
                .bufferedReader().use { JSONObject(it.readText()) }
            val catalog = json("catalog")
            val strings = json(language)
            return buildMap {
                for (key in catalog.keys()) {
                    val item = catalog.getJSONObject(key)
                    val text = strings.optJSONArray(key) ?: continue
                    val lines = item.getJSONArray("lines")
                    val serial = String.format(Locale.ROOT, "Nº %03d / %03d", item.getInt("no"), catalog.length())
                    put(key, FilmStory(
                        key, serial, item.getString("brand"), item.getString("model"),
                        lines.getString(0), lines.getString(1), item.getString("ink"), item.getString("kind"),
                        item.getString("speed"), item.getString("process"), item.getString("type"),
                        item.optString("code"), item.getString("doc"), item.optString("url"),
                        text.getString(0), text.getString(1)
                    ))
                }
            }
        }
    }
}
