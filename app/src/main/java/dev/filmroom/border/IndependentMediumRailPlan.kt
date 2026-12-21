package dev.filmroom.border

import kotlin.math.floor
import kotlin.math.roundToInt

/** Fit the gaps between ink slots, not the ink itself. The rail uses ten atlas pixels/mm. */
internal object IndependentMediumRailPlan {
    const val WINDOW_WIDTH = 720
    const val CONTINUOUS_WIDTH = 8200
    const val HALF_HEIGHT = 25
    const val HEIGHT = HALF_HEIGHT * 2
    private const val PIXELS_PER_MM = 10

    data class Span(val start: Int, val end: Int) {
        init { require(start in 0 until end && end <= WINDOW_WIDTH) }
        val width get() = end - start
    }

    data class Piece(val source: Span, val left: Int, val right: Int, val fixed: Boolean)

    fun spanMm(longitudinalMm: Double) = longitudinalMm + 6.0
    fun cropWidth(longitudinalMm: Double) = (spanMm(longitudinalMm) * PIXELS_PER_MM).roundToInt()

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
