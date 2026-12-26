package dev.filmroom.ui

import dev.filmroom.model.EditorState
import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * Picker-only SDR approximation. FRP2 is baked by film-engine/examples/picker_print.rs.
 * Each negative is calibrated with its own paper and enlarger filters. Apply EV to
 * *unclipped* log paper exposure, then develop and scan. Rebuild only 17³ samples
 * and reuse the existing prepared image coordinates for all pixels.
 */
internal class FilmPickerPrint private constructor(private val films: Map<String, Film>) {
    private class Paper(val id: String, val curves: IntArray, val scan: IntArray)
    private class Film(val paper: Paper, val compensation: ShortArray, val raw: ByteArray)
    internal val ids get() = films.keys

    companion object {
        const val SIZE = 17 * 17 * 17
        private const val SIDE = 33
        private const val KNOTS = 1025
        private const val RB = 0xff00ff
        private const val G = 0xff00

        fun read(stream: InputStream): FilmPickerPrint = DataInputStream(stream.buffered(65536)).use { input ->
            require(input.readInt() == 0x46525032 && input.readUnsignedByte() == 17 && input.readUnsignedByte() == SIDE)
            val papers = input.readUnsignedByte()
            val count = input.readUnsignedByte()
            require(papers in 1..16 && count in 1..160)
            fun name(): String {
                val bytes = ByteArray(input.readUnsignedByte())
                input.readFully(bytes)
                return String(bytes, Charsets.US_ASCII).also { require(it.isNotBlank()) }
            }
            val stocks = List(papers) {
                val id = name()
                val curves = IntArray(3 * KNOTS) { input.readUnsignedShort().also { require(it <= (SIDE - 1) * 256) } }
                val bytes = ByteArray(SIDE * SIDE * SIDE * 3)
                input.readFully(bytes)
                var r = 0
                var g = 0
                var b = 0
                val scan = IntArray(bytes.size / 3) { i ->
                    r = (r + bytes[3*i]) and 255
                    g = (g + bytes[3*i+1]) and 255
                    b = (b + bytes[3*i+2]) and 255
                    (r shl 16) or (g shl 8) or b
                }
                Paper(id, curves, scan)
            }
            val films = mutableMapOf<String, Film>()
            repeat(count) {
                val id = name()
                val index = input.readUnsignedByte()
                require(index < papers && id !in films)
                val offsets = ShortArray(33) { input.readShort() }
                val raw = ByteArray(SIZE * 6)
                input.readFully(raw)
                films[id] = Film(stocks[index], offsets, raw)
            }
            require(input.read() == -1)
            FilmPickerPrint(films)
        }
    }

    private fun delta(bytes: ByteArray, i: Int): Int =
        (bytes[i].toInt() shl 8) or (bytes[i + 1].toInt() and 255)

    private fun density(curve: IntArray, channelStart: Int, exposure: Int): Int {
        val x = exposure.coerceIn(0, 32767)
        val lower = channelStart + (x ushr 5)
        val fraction = x and 31
        return (curve[lower] * (32 - fraction) + curve[lower + 1] * fraction + 16) ushr 5
    }

    /** Tetrahedral interpolation in scanner density space, coordinates in Q8. */
    private fun scan(table: IntArray, r: Int, g: Int, b: Int): Int {
        val i = minOf(r ushr 8, SIDE - 2)
        val j = minOf(g ushr 8, SIDE - 2)
        val k = minOf(b ushr 8, SIDE - 2)
        val start = i + SIDE * (j + SIDE * k)
        var x = ((r - i * 256) shl 16) or 1
        var y = ((g - j * 256) shl 16) or SIDE
        var z = ((b - k * 256) shl 16) or (SIDE * SIDE)
        if (x < y) { val t = x; x = y; y = t }
        if (y < z) { val t = y; y = z; z = t }
        if (x < y) { val t = x; x = y; y = t }
        val first = start + (x and 65535)
        val second = first + (y and 65535)
        val a = x ushr 16
        val m = y ushr 16
        val c = z ushr 16
        val c0 = table[start]
        val c1 = table[first]
        val c2 = table[second]
        val c3 = table[second + (z and 65535)]
        val rb = 0x800080 + (c0 and RB) * (256-a) + (c1 and RB) * (a-m) + (c2 and RB) * (m-c) + (c3 and RB) * c
        val green = 0x8000 + (c0 and G) * (256-a) + (c1 and G) * (a-m) + (c2 and G) * (m-c) + (c3 and G) * c
        return ((rb ushr 8) and RB) or ((green ushr 8) and G)
    }

    fun build(p: EditorState, output: IntArray): Boolean {
        val film = films[p.filmStock] ?: return false
        if ((p.hasFilm && p.outputRoute != "print") || p.paperStock != film.paper.id || p.printIlluminant != "TH-KG3" ||
            !p.normalizePrintExposure || p.preflash != 0f || p.printYellow != 0f || p.printMagenta != 0f ||
            p.warmth != 0f || !p.neutralFiltersFromDatabase || p.contrast != 1f ||
            p.filmGamma != 1f || p.filmDevelopmentTime != 0f || p.paperGamma != 1f ||
            p.paperGammaFast != 1f || p.paperGammaSlow != 1f || p.paperGammaRed != 1f ||
            p.paperGammaGreen != 1f || p.paperGammaBlue != 1f || p.paperDeveloperExhaustion != 0f ||
            p.paperDevelopmentTime != 0f || p.scanWhiteCorrection || p.scanBlackCorrection) return false
        require(output.size == SIZE)
        // Only manual camera EV participates in the enlarger's mid-grey compensation.
        val index = (p.filmExposure * 4 + 16).coerceIn(0f, 32f)
        val lo = minOf(index.toInt(), 31)
        val correction = if (!p.printCompensation) 0f else
            film.compensation[lo] + (index - lo) * (film.compensation[lo+1] - film.compensation[lo])
        val shift = (p.printExposureEv * 1024f + correction).roundToInt()
        val curves = film.paper.curves
        val raw = film.raw
        var r = 0
        var g = 0
        var b = 0
        for (i in output.indices) {
            r = (r + delta(raw, i*6)) and 65535
            g = (g + delta(raw, i*6+2)) and 65535
            b = (b + delta(raw, i*6+4)) and 65535
            output[i] = scan(film.paper.scan, density(curves, 0, r + shift),
                density(curves, KNOTS, g + shift), density(curves, KNOTS*2, b + shift))
        }
        return true
    }
}
