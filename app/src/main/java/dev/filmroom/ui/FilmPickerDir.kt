package dev.filmroom.ui

import dev.filmroom.model.EditorState
import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Display-only differences from the native stock cube (picker_luts --dir)
 * and absolute negative scanner samples (picker_luts --scan).
 * DIR acts on the density curves, so a reduction to zero still leaves colour.
 * Interpolate the two inhibitor strengths on a triangular mesh. The denser
 * diagonal at 0.5 follows the saturation slider's most visible curvature.
 * The native idle worker supplies the complete spatial response and custom
 * paper calibration. Neither draft nor its cache is ever an export input.
 */
internal class FilmPickerDir private constructor(private val tables: Map<String, ByteArray>, private val isScanner: Boolean) {
    companion object {
        private const val SIDE = 9
        private const val COUNT = SIDE * SIDE * SIDE
        private const val CHANNELS = COUNT * 3

        fun read(stream: InputStream, scan: Boolean = false): FilmPickerDir = DataInputStream(stream.buffered(65536)).use { input ->
            val format = if (scan) 0x46524e31 else 0x46524431
            require(input.readInt() == format && input.readUnsignedByte() == SIDE)
            val tables = mutableMapOf<String, ByteArray>()
            repeat(input.readUnsignedByte()) {
                val name = ByteArray(input.readUnsignedByte())
                input.readFully(name)
                val id = String(name, Charsets.US_ASCII)
                require(id.isNotBlank() && id !in tables)
                val data = ByteArray(CHANNELS * (if (scan) 6 else 9))
                input.readFully(data)
                // Scanner cubes are independently delta-coded per RGB channel.
                if (scan) for (offset in data.indices step CHANNELS) {
                    for (k in offset+3 until offset+CHANNELS) data[k] = (data[k] + data[k-3]).toByte()
                }
                tables[id] = data
            }
            require(tables.isNotEmpty() && input.read() == -1)
            FilmPickerDir(tables, scan)
        }

        fun manualScan(p: EditorState) = p.hasFilm && !p.isReversalFilm && (!p.hasPaper || p.outputRoute == "direct")

        fun needed(p: EditorState): Boolean {
            if (!p.hasFilm) return false
            val amount = p.dirAmount * if (p.isMonochromeFilm) 1f else p.saturation
            return amount * p.dirSameLayer != 1f || (!p.isMonochromeFilm && amount * p.dirInterLayer != 1f)
        }
    }

    internal val ids get() = tables.keys

    /** One reusable workspace per open grid. Coarse knots match every second
     * FRP1 lattice site. Interpolate residuals only, preserving its finer detail. */
    class Workspace {
        internal val delta = IntArray(FilmPickerPrint.SIZE * 3)
    }

    fun apply(p: EditorState, base: IntArray, output: IntArray, workspace: Workspace) {
        check(!isScanner)
        val bytes = tables.getValue(p.filmStock)
        val amount = p.dirAmount * if (p.isMonochromeFilm) 1f else p.saturation
        val x = (amount * p.dirSameLayer).coerceIn(0f, 2f)
        val y = if (p.isMonochromeFilm) 1f else (amount * p.dirInterLayer).coerceIn(0f, 2f)
        val left = minOf(1, x.toInt())
        val top = minOf(1, y.toInt())
        val fx = x - left
        val fy = y - top
        val index = left + 3 * top
        // Vertex 4 is the original stock, implicit zero. Vertex 9 is (.5,.5).
        val weights = FloatArray(10)
        weights[index] = 1f - maxOf(fx, fy)
        weights[index + if (fx >= fy) 1 else 3] = abs(fx - fy)
        weights[index + 4] = minOf(fx, fy)
        val center = (1f - maxOf(abs(2*x-1), abs(2*y-1))).coerceAtLeast(0f)
        weights[0] -= 0.5f * center
        weights[4] -= 0.5f * center
        weights[9] = center
        val knots = weights.indices.filter { it != 4 && weights[it] > 0f }.toIntArray()
        val delta = workspace.delta
        for (k in 0 until COUNT) {
            val i = (k % SIDE + (k / SIDE % SIDE + k / (SIDE*SIDE) * 17) * 17) * 2
            for (c in 0..2) {
                val code = base[i] ushr (16 - 8*c) and 255
                var value = 0f
                for (knot in knots) {
                    val offset = (if (knot < 4) knot else knot - 1) * CHANNELS + k*3 + c
                    val sample = (code + bytes[offset]) and 255
                    value += weights[knot] * (sample - code)
                }
                delta[3*i+c] = (value * 256).roundToInt()
            }
        }
        interpolate(delta, output)
    }

    /** FRN1 stores absolute scanner codes at inhibitor strengths 0, 1 and 2.
     * A paperless negative is a positive. The manual direct route with paper
     * instead retains the negative's orange or silver base. */
    fun scan(p: EditorState, output: IntArray, workspace: Workspace) {
        check(isScanner && manualScan(p))
        val bytes = tables.getValue(p.filmStock)
        val factor = if (p.isMonochromeFilm) p.dirSameLayer else p.saturation * (p.dirSameLayer+p.dirInterLayer)/2f
        val amount = (p.dirAmount*factor).coerceIn(0f, 2f)
        val lo = minOf(1, amount.toInt())
        val offset = ((if (p.hasPaper) 0 else 3) + lo)*CHANNELS
        val hiWeight = ((amount-lo)*256).roundToInt()
        val delta = workspace.delta
        for (k in 0 until COUNT) {
            val i = (k % SIDE + (k / SIDE % SIDE + k / (SIDE*SIDE) * 17) * 17) * 2
            for (c in 0..2) {
                val index = offset+k*3+c
                val a = bytes[index].toInt() and 255
                val b = bytes[index+CHANNELS].toInt() and 255
                delta[3*i+c] = a*(256-hiWeight) + b*hiWeight
            }
        }
        output.fill(0)
        interpolate(delta, output)
    }

    private fun interpolate(delta: IntArray, output: IntArray) {
        // Three separable midpoint passes, preserving signed Q8 until the end.
        for (b in 0..16 step 2) for (g in 0..16 step 2) for (r in 1..15 step 2) {
            val start = (r + 17*(g + 17*b))*3
            for (i in start..start+2) delta[i] = (delta[i-3] + delta[i+3]) / 2
        }
        for (b in 0..16 step 2) for (g in 1..15 step 2) {
            val start = (g + 17*b)*51
            for (i in start until start+51) delta[i] = (delta[i-51] + delta[i+51]) / 2
        }
        for (b in 1..15 step 2) {
            val start = b * 867
            for (i in start until start+867) delta[i] = (delta[i-867] + delta[i+867]) / 2
        }
        for (i in output.indices) {
            val rgb = output[i]
            var result = 0
            for (c in 0..2) {
                val value = (rgb ushr (16 - 8*c) and 255) + ((delta[3*i+c] + 128) shr 8)
                result = (result shl 8) or value.coerceIn(0, 255)
            }
            output[i] = result
        }
    }
}
