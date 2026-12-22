package dev.filmroom.border

import kotlin.math.floor
import kotlin.math.roundToInt

/** One strip per 120 style. All atlas coordinates are in tenths of a millimetre. */
internal object IndependentMediumRailPlan {
    const val WINDOW_WIDTH = 720
    const val CONTINUOUS_WIDTH = 8200
    const val HALF_HEIGHT = 25
    const val HEIGHT = HALF_HEIGHT * 2
    const val STRIP_VERSION = 2
    const val OUTPUT_INK_VERSION = 4
    // The reference name PRO400H uses only part of the blank space after the
    // arrow. Six more millimetres fit even the last complete group on 6×6.
    const val SINGLE_RAIL_EXTRA = 60
    const val PIXELS_PER_MM = 10

    data class Span(val start: Int, val end: Int) {
        init { require(start in 0 until end && end <= WINDOW_WIDTH) }
        val width get() = end - start
    }

    data class Piece(val source: Span, val left: Int, val right: Int, val fixed: Boolean)

    fun spanMm(longitudinalMm: Double) = longitudinalMm + 6.0
    fun cropWidth(longitudinalMm: Double) = (spanMm(longitudinalMm) * PIXELS_PER_MM).roundToInt()

    /** First complete group in the editable asset and its translations into the
     * continuous asset. Upper/lower pitches need not match on the same film. */
    class Repeat(val source: Span, vararg val offsets: Int)
    class Strip(
        val upper: Repeat, val lower: Repeat?,
        val starts: Map<MediumFormat,Int>, val arrows: List<IntRange> = emptyList(),
    )
    class Crop(val strip: Strip, format: MediumFormat) {
        val left = strip.starts.getValue(format)
        val width = cropWidth(format.longitudinalMm)
        val repeats: Int
        val clearStartMm: Double
        val clearEndMm: Double

        init {
            val end = left + width
            require(left >= 0 && end <= CONTINUOUS_WIDTH)
            // Every cut includes the same first editable group. No partial groups
            // or hidden sequence increments when changing format or orientation.
            fun visible(run: Repeat) = run.offsets.asList().mapNotNull { dx ->
                val start = run.source.start + dx
                if (start >= end) null else {
                    require(start >= left && run.source.end + dx <= end)
                    start until run.source.end + dx
                }
            }
            val top = visible(strip.upper)
            val bottom = strip.lower?.let { visible(it) }.orEmpty()
            require(top.isNotEmpty() && (strip.lower == null || bottom.isNotEmpty()))
            repeats = maxOf(top.size,bottom.size)

            // Place capture data in the widest blank interval. Prefer the central
            // one on ties. Include the factory arrows, even those without numbers.
            val marks = (bottom + strip.arrows.filter { it.first in left until end }).sortedBy { it.first }
            val gaps = (listOf(left) + marks.map { it.last+1 }).zip(marks.map { it.first } + end)
            val (a,b) = gaps.maxWith(compareBy<Pair<Int,Int>> { it.second-it.first }
                .thenBy { -kotlin.math.abs(it.first+it.second-left-end) })
            val pad = 4
            require(b-a > 2*pad)
            clearStartMm = (a-left+pad).toDouble()/PIXELS_PER_MM
            clearEndMm = (b-left-pad).toDouble()/PIXELS_PER_MM
        }
    }

    private fun starts(m645: Int, m66: Int, m67: Int, m69: Int, m617: Int) = mapOf(
        MediumFormat.MF645 to m645, MediumFormat.MF66 to m66, MediumFormat.MF67 to m67,
        MediumFormat.MF69 to m69, MediumFormat.MF617 to m617,
    )

    // Absolute registrations measured in the shipped continuous PNGs. Only the
    // cut position and physical length vary by format. Never resize an arrow,
    // plate, factory code or the space between two successive frame numbers.
    private val crops = mapOf(
        IndependentBorderTemplate.SPLIT_MARKS_120 to Strip(
            Repeat(Span(220,424),3244,3740,4234), Repeat(Span(64,134),3740,4363),
            starts(3434,3298,3426,3326,3198), listOf(3479..3503,4099..4123,4753..4777)),
        IndependentBorderTemplate.SINGLE_RAIL_120 to Strip(
            Repeat(Span(70,274),3740,4148,4556,4964), null,
            starts(3674,3806,3736,3666,3654)),
        IndependentBorderTemplate.DOUBLE_RAIL_120 to Strip(
            Repeat(Span(154,296),3740,4157,4574,4991), Repeat(Span(154,285),3740,4157,4574,4991),
            starts(3828,3863,3793,3723,3720)),
        IndependentBorderTemplate.REVERSE_PLATE_120 to Strip(
            Repeat(Span(24,202),3313,3829,4346,4862), Repeat(Span(244,362),3313,3829,4346),
            starts(3220,3191,3304,3313,3326)),
    ).mapValues { (_,strip) -> MediumFormat.entries.associateWith { Crop(strip,it) } }

    fun crop(selection: IndependentBorderSelection.Template): Crop? =
        if (selection.usesContinuous120) crops.getValue(selection.style).getValue(checkNotNull(selection.mediumFormat)) else null

    /** Compatibility only. Pre-strip frozen exports fitted the gaps in the 6×7 window. */
    fun plan(targetWidth: Int, slots: List<Span>): List<Piece> {
        val ordered = slots.sortedBy { it.start }
        require(ordered.zipWithNext().all { (a, b) -> a.end <= b.start })
        val inkWidth = ordered.sumOf { it.width }
        val sourceGapWidth = WINDOW_WIDTH - inkWidth
        val targetGapWidth = targetWidth - inkWidth
        require(sourceGapWidth > 0 && targetGapWidth >= 0)
        val result = ArrayList<Piece>(ordered.size * 2 + 1)
        var sourceX = 0
        var targetX = 0
        var sourceGap = 0
        var targetGap = 0

        fun addGap(end: Int) {
            if (end == sourceX) return
            sourceGap += end - sourceX
            val next = (sourceGap.toDouble() * targetGapWidth / sourceGapWidth).roundToInt()
            val width = next - targetGap
            if (width > 0) result.add(Piece(Span(sourceX, end), targetX, targetX + width, false))
            sourceX = end
            targetX += width
            targetGap = next
        }
        for (slot in ordered) {
            addGap(slot.start)
            result.add(Piece(slot, targetX, targetX + slot.width, true))
            sourceX = slot.end
            targetX += slot.width
        }
        addGap(WINDOW_WIDTH)
        check(targetX == targetWidth)
        return result
    }

    /** The approved lower-rail manifest edit bounds. Checked when building the atlas. */
    fun lowerSlots(style: IndependentBorderTemplate): List<Span> = when (style) {
        IndependentBorderTemplate.SPLIT_MARKS_120 -> listOf(Span(94, 128))
        IndependentBorderTemplate.SINGLE_RAIL_120 -> emptyList()
        IndependentBorderTemplate.DOUBLE_RAIL_120 -> listOf(
            Span(159, 230), Span(253, 280), Span(578, 648), Span(669, 700),
        )
        IndependentBorderTemplate.REVERSE_PLATE_120 -> listOf(Span(249, 298), Span(326, 356))
        else -> error("Not a 120 template")
    }

    /** Map a verified, mark-free #54 physical lower-rail boundary into a live crop. */
    fun mapReviewedLowerRailMm(selection: IndependentBorderSelection.Template, reviewedMm: Double): Double {
        val originalMm=spanMm(MediumFormat.MF67.longitudinalMm)
        require(reviewedMm in 0.0..originalMm)
        val format=requireNotNull(selection.mediumFormat)
        val edited=selection.modelMark!=null || selection.shortMark!=null || selection.frame!=null
        if(format==MediumFormat.MF67 || !edited)return reviewedMm
        val x=reviewedMm/originalMm*WINDOW_WIDTH
        val pieces=plan(cropWidth(format.longitudinalMm),lowerSlots(selection.style))
        val piece=pieces.first { x<=it.source.end }
        val relative=(x-piece.source.start)/piece.source.width
        return (piece.left+(piece.right-piece.left)*relative)/PIXELS_PER_MM
    }

    /** Shared atlas sampling for preview, snapshot, and row-based export. Old windows are untouched. */
    fun sampleX(
        pointMm: Double, longitudinalMm: Double, width: Int, reversePlate: Boolean,
    ): Int {
        val span = spanMm(longitudinalMm)
        return when (width) {
            WINDOW_WIDTH -> floor(pointMm / span * width).toInt()
            CONTINUOUS_WIDTH -> {
                val centerMm = if (reversePlate) 418.9 else 410.0
                floor((centerMm - span / 2 + pointMm) * PIXELS_PER_MM).toInt()
            }
            else -> {
                require(width == cropWidth(longitudinalMm))
                floor(pointMm * PIXELS_PER_MM).toInt()
            }
        }
    }
}
