package dev.filmroom.diagnostics

import org.json.JSONObject

/** The copy stages measure non-overlapping work on the importing thread.
 * JOURNAL ends just before the terminal event's own write. Missing means not measured. */
enum class ImportStageTime(val key: String) {
    QUERY("importQueryMs"), OPEN("importOpenMs"), READ("importReadMs"), WRITE("importWriteMs"),
    DIGEST("importDigestMs"), SYNC("importSyncMs"), PROBE("importProbeMs"),
    METADATA("importMetadataMs"), PROTECT("importProtectMs"), JOURNAL("importJournalMs"),
}

internal class ImportTiming {
    private val elapsed = LongArray(ImportStageTime.entries.size) { -1L }

    inline fun <T> measure(stage: ImportStageTime, work: () -> T): T {
        val start = System.nanoTime()
        try { return work() }
        finally {
            elapsed[stage.ordinal] = elapsed[stage.ordinal].coerceAtLeast(0L) +
                (System.nanoTime() - start).coerceAtLeast(0L)
        }
    }

    fun snapshot(): Map<ImportStageTime, Long> = buildMap {
        for (stage in ImportStageTime.entries) {
            val nanos = elapsed[stage.ordinal]
            if (nanos >= 0L) put(stage, nanos / 1_000_000L)
        }
    }
}

/** Direct output is included in the SDK render interval. The extra output
 * interval applies only to the separate writer. Slab writes sum worker time.
 * gainUs covers a Stage 2 list with consecutive gain maps within linearizeUs.
 * It includes other operations in the list, even if no maps could be fused. */
data class DngTiming(
    val readUs: Long, val linearizeUs: Long, val developUs: Long, val renderUs: Long,
    val outputUs: Long?, val workers: Int, val direct: Boolean,
    val gainUs: Long? = null, val slabWriteUs: Long? = null,
) {
    private fun valid(): Boolean = readUs in 0..MAX_US && linearizeUs in 0..MAX_US &&
        developUs in 0..MAX_US && renderUs in 0..MAX_US && workers in 1..8 &&
        (gainUs == null || gainUs in 0..MAX_US) && (slabWriteUs == null || direct && slabWriteUs in 0..MAX_US) &&
        if (direct) outputUs == null else outputUs != null && outputUs in 0..MAX_US

    internal fun fields(): Map<String, Any> = buildMap {
        if (!valid()) return@buildMap
        put("importDngReadUs", readUs)
        put("importDngLinearizeUs", linearizeUs)
        put("importDngDevelopUs", developUs)
        put("importDngRenderUs", renderUs)
        outputUs?.let { put("importDngOutputUs", it) }
        put("importDngWorkers", workers)
        put("importDngDirect", direct)
        gainUs?.let { put("importDngGainUs", it) }
        slabWriteUs?.let { put("importDngSlabWriteUs", it) }
    }

    internal companion object {
        private const val MAX_US = 86_400_000_000L

        fun fromNative(json: JSONObject): DngTiming? {
            val timing = json.optJSONObject("dngTiming") ?: return null
            fun number(field: String): Long? = when (val n = timing.opt(field)) {
                is Long -> n
                is Int -> n.toLong()
                else -> null
            }
            val direct = timing.opt("direct") as? Boolean ?: return null
            if (direct && timing.has("outputUs")) return null
            return DngTiming(number("readUs") ?: return null, number("linearizeUs") ?: return null,
                number("developUs") ?: return null, number("renderUs") ?: return null,
                number("outputUs"), number("workers")?.takeIf { it in 1..8 }?.toInt() ?: return null,
                direct, number("gainUs"), number("slabWriteUs"))
                .takeIf { it.valid() }
        }

        fun fromFields(fields: Map<String, String>): DngTiming? {
            val direct = fields["importDngDirect"]?.toBooleanStrictOrNull() ?: return null
            if (direct && "importDngOutputUs" in fields) return null
            fun number(field: String) = fields[field]?.takeIf { it.length in 1..11 &&
                it.all { c -> c in '0'..'9' } }?.toLongOrNull()
            return DngTiming(number("importDngReadUs") ?: return null, number("importDngLinearizeUs") ?: return null,
                number("importDngDevelopUs") ?: return null, number("importDngRenderUs") ?: return null,
                number("importDngOutputUs"), number("importDngWorkers")?.takeIf { it in 1..8 }?.toInt() ?: return null,
                direct, number("importDngGainUs"), number("importDngSlabWriteUs"))
                .takeIf { it.valid() }
        }
    }
}
