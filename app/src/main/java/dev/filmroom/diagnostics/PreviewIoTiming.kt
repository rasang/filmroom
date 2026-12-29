package dev.filmroom.diagnostics

import org.json.JSONObject

/** Native bitmap I/O outside the pipeline timer. Absent stages stay unknown. */
@JvmInline
value class PreviewIoTiming private constructor(private val values: Map<String, Long>) {
    fun fields(): Map<String, Long> = values

    companion object {
        private val timingKeys = listOf("previewCopyUs", "previewLinearizeUs", "previewLutBuildUs",
            "previewRgbaUs", "previewBitmapAccessUs")

        private fun read(value: (String) -> Long?): PreviewIoTiming? {
            val times = buildMap {
                for (key in timingKeys) value(key)?.takeIf { it in 0..604_800_000_000L }?.let { put(key, it) }
            }
            return if (times.isEmpty()) null else PreviewIoTiming(times)
        }

        fun fromNative(io: JSONObject?): PreviewIoTiming? = io?.let {
            read { key ->
                when (val raw = io.opt(key)) {
                    is Long -> raw
                    is Int -> raw.toLong()
                    else -> null
                }
            }
        }

        fun parse(fields: Map<String, String>): PreviewIoTiming? = read { fields[it]?.toLongOrNull() }
    }
}
