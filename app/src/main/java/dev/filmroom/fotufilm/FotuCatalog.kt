package dev.filmroom.fotufilm

import android.content.Context
import android.content.res.AssetManager
import dev.filmroom.R
import dev.filmroom.i18n.L10n
import org.json.JSONArray
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class FotuStock(
    val id: String,
    val name: String,
    val subtitle: String,
    val monochrome: Boolean,
    val reversal: Boolean,
    val media: Set<String>,
    val pushStops: List<Float>,
)

internal data class FotuMedium(val label: String, val calibration: String, val labelRes: Int? = null) {
    fun display() = labelRes?.let { L10n.text(it) } ?: label
}

internal object FotuCatalog {
    val nonPaper = setOf("screen", "negative", "cineon-log")
    val projected = setOf("vision-2383", "vision-2393", "eterna-cp", "eterna-cp-3521xd", "exr-5386", "agfa-cp30")
    val media = linkedMapOf(
        "screen" to FotuMedium("", "paper_ektacolor_edge.bin", R.string.fotu_screen),
        "crystal-archive" to FotuMedium("Crystal Archive", "paper_crystal_archive.bin"),
        "ektacolor-edge" to FotuMedium("Ektacolor Edge", "paper_ektacolor_edge.bin"),
        "endura-premier" to FotuMedium("Endura Premier", "paper_endura_premier.bin"),
        "vision-2383" to FotuMedium("Vision 2383", "paper_vision_2383.bin"),
        "vision-2393" to FotuMedium("Vision 2393", "paper_vision_2393.bin"),
        "eterna-cp" to FotuMedium("Eterna CP", "paper_eterna_cp.bin"),
        "eterna-cp-3521xd" to FotuMedium("Eterna CP 3521XD", "paper_eterna_cp_3521xd.bin"),
        "exr-5386" to FotuMedium("EXR 5386", "paper_exr_5386.bin"),
        "agfa-cp30" to FotuMedium("Agfa CP30", "paper_agfa_cp30.bin"),
        "ilfochrome-cps-1k" to FotuMedium("Ilfochrome CPS-1K", "paper_ilfochrome_cps1k.bin"),
        "ilfochrome-clm-1k" to FotuMedium("Ilfochrome CLM-1K", "paper_ilfochrome_clm1k.bin"),
        "negative" to FotuMedium("", "negative", R.string.fotu_negative),
        "cineon-log" to FotuMedium("", "cineon-log", R.string.fotu_cineon),
    )

    fun artwork(id:String):String = when(id){
        "portra400" -> "kodak_portra_400"
        "gold200" -> "kodak_gold_200"
        "ultramax400" -> "kodak_ultramax_400"
        "ektar100" -> "kodak_ektar_100"
        "doublex5222" -> "kodak_doublex"
        "c200" -> "fujifilm_c200"
        "superia400" -> "fujifilm_xtra_400"
        "pro400h" -> "fujifilm_pro_400h"
        "provia100f" -> "fujifilm_provia_100f"
        "ektachromee100" -> "kodak_ektachrome_100"
        "kodachrome64" -> "kodak_kodachrome_64"
        "vision250d" -> "kodak_vision3_250d"
        "vision500t" -> "kodak_vision3_500t"
        "verita200d" -> "kodak_verita_200d"
        "trix400" -> "kodak_tri_x_400"
        "tmax100" -> "kodak_tmax_100"
        "hp5plus400" -> "ilford_hp5_plus_400"
        "acros100" -> "fujifilm_neopan_acros_100_ii"
        "cinestill800t" -> "cinestill_800t"
        else -> id
    }

    @Volatile private var loaded: List<FotuStock>? = null

    fun stocks(context: Context): List<FotuStock> = loaded ?: synchronized(this) {
        loaded ?: context.assets.open("fotufilm/catalog.json").bufferedReader().use { input ->
            val rows = JSONArray(input.readText())
            List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val papers = row.getJSONArray("media")
                val push = row.getJSONArray("push")
                FotuStock(
                    row.getString("id"), row.getString("name"), row.getString("subtitle"),
                    row.getBoolean("monochrome"), row.getBoolean("reversal"),
                    (0 until papers.length()).map(papers::getString).filter(media::containsKey).toSet(),
                    List(push.length()) { push.getDouble(it).toFloat() },
                )
            }
        }.also { loaded = it }
    }

    fun supported(context:Context, settings:FotuSettings):Boolean =
        stocks(context).any { it.id==settings.stock && settings.medium in it.media && settings.push in it.pushStops }

    fun names(context:Context,settings:FotuSettings):Pair<String,String> =
        (stocks(context).firstOrNull { it.id==settings.stock }?.name ?: settings.stock) to
            media.getValue(settings.medium).display()

    fun arguments(context: Context, root: File, settings: FotuSettings): Array<String> {
        require(supported(context, settings))
        val stock = stocks(context).first { it.id == settings.stock }
        val medium = media.getValue(settings.medium)
        val cache = File(context.cacheDir, "fotufilm-v116-tables").apply { mkdirs() }
        return buildList {
            add(File(root, "cfg/" + stock.id + "/" + settings.medium).path + "/")
            addAll(listOf("--self-tables", root.path, "--stock", stock.id, "--paper", medium.calibration, "--table-cache", cache.path))
            if (settings.medium == "screen") add("--screen")
            fun option(id: String, value: Any) { add("--" + id); add(value.toString()) }
            if (settings.push != 0f) option("push", settings.push)
            val tileGrain = settings.choice("grain-model") == "film"
            for (slider in FotuSettings.sliders) {
                val id = slider.id
                val value = settings.value(slider)
                if (!settings.active(id) || value == slider.default) continue
                when (id) {
                    "strength", "grain-red", "grain-green", "grain-blue", "fringe-radius" -> Unit
                    "fringe" -> { option(id,value); option("fringe-radius",settings.value("fringe-radius")) }
                    "camera-preflash" -> option("slot", "18032=$value")
                    "grain-amount" -> for (slot in 30..32) option("mul", "$slot=$value")
                    "grain-size" -> option(if (tileGrain) "grain-size" else "grain-scale", value)
                    "couplers" -> {
                        val scale = if (value <= 1f) value else 2f - 1f / value
                        option("mul", "58=$scale")
                        option("mul", "59=$scale")
                        option("mulrange", "66-449=$scale")
                    }
                    "halation" -> for (channel in 0..2) option("physmul", "halationSigmaMM_" + channel + "=" + value)
                    else -> option(id, value)
                }
            }
            if (tileGrain) {
                option("grain", File(root, "records-" + stock.id + ".txt").path)
                option("grain-layers", listOf("grain-red", "grain-green", "grain-blue").joinToString(",") {
                    settings.value(it).toString()
                })
            }
            for (choice in FotuSettings.choices) {
                val selected = settings.choice(choice)
                if (selected == choice.default || !settings.active(choice.id)) continue
                when (choice.id) {
                    "grain-model" -> Unit
                    "printer" -> option("printer", 1)
                    else -> option(choice.id, selected)
                }
            }
        }.toTypedArray()
    }
}

internal object FotuAssets {
    private const val VERSION = "fotufilm-v116-1.7.4t"

    fun prepare(context: Context): File = synchronized(this) {
        val parent = context.filesDir
        val root = File(parent, VERSION)
        if (File(root, ".complete").isFile && File(root, "stocks.bin").isFile) return@synchronized root
        val temp = Files.createTempDirectory(parent.toPath(), VERSION).toFile()
        try {
            copy(context.assets, "fotufilm", temp)
            File(temp, ".complete").writeText(VERSION)
            if (root.exists()) check(root.deleteRecursively())
            Files.move(temp.toPath(), root.toPath(), StandardCopyOption.ATOMIC_MOVE)
            root
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun copy(assets: AssetManager, path: String, out: File) {
        val children = assets.list(path).orEmpty()
        if (children.isEmpty()) {
            assets.open(path).use { input -> out.outputStream().use(input::copyTo) }
        } else {
            check(out.isDirectory || out.mkdir())
            for (child in children) copy(assets, "$path/$child", File(out, child))
        }
    }
}
