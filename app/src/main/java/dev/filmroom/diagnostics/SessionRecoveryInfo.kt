package dev.filmroom.diagnostics

/** Only categorical facts and bounded counts may cross into the diagnostic journal.
 * Source keys, content hashes and provider locators stay in private editor state. */
data class SessionRecoveryInfo(
    val enabled: Boolean? = null, val saved: Boolean? = null,
    val original: Original? = null, val spool: Spool? = null,
    val result: Result? = null, val retryable: Boolean? = null,
    val originalsRemoved: Int? = null, val spoolsRemoved: Int? = null,
    val recordsRemoved: Int? = null, val exportRemoved: Int? = null,
) {
    enum class Original { CACHE, PROTECTED, PERSISTED_URI, MISSING, UNAUTHORIZED, IDENTITY_MISMATCH, INVALID_REFERENCE }
    enum class Spool { NONE, PRESENT, MISSING, INVALID, MISSING_RECORD, REBUILT }
    enum class Result { DISABLED, EMPTY, RESTORED, PARTIAL, FAILED, CANCELLED, RESELECTED, PROTECTED, CACHE_ONLY }

    internal fun fields(): Map<String, Any> = buildMap {
        enabled?.let { put("restoreEnabled", it) }
        saved?.let { put("restoreSessionPresent", it) }
        original?.let { put("restoreOriginal", it.name) }
        spool?.let { put("restoreSpool", it.name) }
        result?.let { put("restoreResult", it.name) }
        retryable?.let { put("restoreRetryable", it) }
        fun count(key: String, n: Int?) { if (n != null && n in 0..1_000_000) put(key, n) }
        count("cleanupOriginals", originalsRemoved)
        count("cleanupSpools", spoolsRemoved)
        count("cleanupDescriptors", recordsRemoved)
        count("cleanupExportFiles", exportRemoved)
    }

    internal companion object {
        fun fromFields(fields: Map<String,String>): SessionRecoveryInfo? {
            fun count(key: String) = fields[key]?.takeIf { it.length in 1..7 && it.all { ch -> ch in '0'..'9' } }
                ?.toIntOrNull()?.takeIf { it <= 1_000_000 }
            val value = SessionRecoveryInfo(
                fields["restoreEnabled"]?.toBooleanStrictOrNull(), fields["restoreSessionPresent"]?.toBooleanStrictOrNull(),
                Original.entries.firstOrNull { it.name == fields["restoreOriginal"] },
                Spool.entries.firstOrNull { it.name == fields["restoreSpool"] },
                Result.entries.firstOrNull { it.name == fields["restoreResult"] },
                fields["restoreRetryable"]?.toBooleanStrictOrNull(),
                count("cleanupOriginals"), count("cleanupSpools"), count("cleanupDescriptors"), count("cleanupExportFiles"),
            )
            return value.takeIf { it.fields().isNotEmpty() }
        }
    }
}
