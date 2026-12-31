package dev.filmroom

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** Distances, panel travel and sample velocities use dp (and milliseconds), never panel pixels. */
internal class BatchPreviewMotion(
    val wide: Boolean,
    val hidden: Boolean,
    val travel: Float,
    startMs: Long
) {
    private data class Sample(val time: Long, val position: Float)
    private val samples = ArrayList<Sample>()
    private var start = startMs
    private var bias = 0f
    private var horizontal: Boolean? = null
    private var x = 0f
    private var y = 0f
    private var peak = 0f
    private var progress = 0f
    val panel get() = horizontal == wide
    val moved get() = horizontal != null || bias != 0f

    /** Returns the amount to subtract from the current open fraction, or null for other gestures. */
    fun track(dx: Float, dy: Float, time: Long): Float? {
        x = abs(dx)
        y = abs(dy)
        val distance = if (wide) dx else dy
        if (horizontal == null) {
            if (max(x, y) < 4f) return null
            if (max(x, y) < min(x, y) * 1.28f) {
                bias = distance
                start = time
                return null
            }
            horizontal = x > y
            if (panel) samples.add(Sample(start, 0f))
        }
        if (!panel) return null
        val p = distance - bias
        progress = if (hidden) -p else p
        peak = max(peak, progress)
        val last = samples.last()
        if (abs(progress - last.position) >= .8f) {
            if (time > last.time) samples.add(Sample(time, progress))
            else samples[samples.lastIndex] = Sample(last.time, progress)
            while (samples.size > 2 && samples[1].time < time - 120) samples.removeAt(0)
        }
        return p * min(1f, abs(p) / 10f) / travel.coerceAtLeast(1f)
    }

    fun changePhoto() = !wide && horizontal == true && x > 45f && x > y * 1.35f

    fun commit(now: Long): Boolean {
        if (!panel || progress < 13f) return false
        if (if (wide) x <= y * 1.14f else y <= x * 1.14f) return false
        val limit = (travel * .145f).coerceIn(40f, 52f)
        val momentum = momentum(now)
        val retreat = peak - progress
        if (retreat >= 10f && retreat - min(0f, momentum) >= limit) return false
        return progress + max(0f, momentum) >= limit
    }

    private fun momentum(now: Long): Float {
        val last = samples.last()
        val age = (now - last.time).coerceAtLeast(0)
        val span = min(100L, last.time - samples.first().time)
        if (span < 8 || age >= 150) return 0f
        // Interpolate at fixed times, including historical samples from batched Android MOVE events.
        fun at(ms: Float): Float {
            for (i in samples.lastIndex - 1 downTo 0) {
                val a = samples[i]
                val b = samples[i + 1]
                val delta = (last.time - a.time) - ms
                if (delta >= 0f) return a.position + (b.position - a.position) * delta / (b.time - a.time)
            }
            return samples.first().position
        }
        val half = span / 2f
        val middle = at(half)
        val before = (middle - at(span.toFloat())) / half
        val after = (last.position - middle) / half
        val velocity = .72f * after + .28f * before
        var bonus = 0f
        if (span >= 40 && samples.size >= 3 && abs(after) > .16f && after * velocity > 0) {
            val gain = (after - before) * sign(after)
            bonus = sign(after) * min(16f, .5f * max(0f, (gain - .06f) / half) * 62 * 62)
        }
        val fade = max(0f, (age - 50) / 100f)
        return (velocity.coerceIn(-1.6f, 1.6f) * 76 + bonus) * (1f - fade * fade)
    }
}
