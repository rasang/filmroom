package dev.filmroom.diagnostics

enum class RelinkTarget { ORIGINAL, OUTPUT }
enum class RelinkReason {
    START, DECODE_FAILED, INVALID_URI, PERMISSION_NOT_RETAINED, PERMISSION_LOST,
    PERMISSION_CHECK_FAILED, NAME_UNAVAILABLE, NAME_MISMATCH, SIZE_UNAVAILABLE,
    SIZE_MISMATCH, ALREADY_LINKED, SAVED, RECORD_UNAVAILABLE, RECORD_CHANGED,
    SAVE_FAILED, CANCELLED, UNKNOWN
}

/** Null means unobserved. Only comparisons and measurements leave the photo picker. */
data class PhotoRelinkDiagnosticInfo(
    val target: RelinkTarget,
    val reason: RelinkReason = RelinkReason.START,
    val correlationId: Long? = null,
    val viewfinder: Boolean? = null,
    val uriValid: Boolean? = null,
    val grant: OriginalPhotoGrant? = null,
    val persistedRead: Boolean? = null,
    val nameMatches: Boolean? = null,
    val expectedWidth: Int? = null, val expectedHeight: Int? = null,
    val actualWidth: Int? = null, val actualHeight: Int? = null,
    val decodedWidth: Int? = null, val decodedHeight: Int? = null,
) {
    internal fun fields(): Map<String, Any> = buildMap {
        put("relinkTarget", target.name)
        put("relinkReason", reason.name)
        correlationId?.takeIf { it > 0 }?.let { put("relinkCorrelationId", it) }
        viewfinder?.let { put("relinkViewfinder", it) }
        uriValid?.let { put("relinkUriValid", it) }
        grant?.let { put("relinkGrant", it.name) }
        persistedRead?.let { put("relinkPersistedRead", it) }
        nameMatches?.let { put("relinkNameMatches", it) }
        fun edge(key: String, value: Int?) {
            if (value != null && value in PIXELS) put(key, value)
        }
        edge("relinkExpectedWidth", expectedWidth)
        edge("relinkExpectedHeight", expectedHeight)
        edge("relinkActualWidth", actualWidth)
        edge("relinkActualHeight", actualHeight)
        edge("relinkDecodedWidth", decodedWidth)
        edge("relinkDecodedHeight", decodedHeight)
    }

    companion object {
        private val PIXELS = 1..1_000_000
        internal fun parse(fields: Map<String, String>): PhotoRelinkDiagnosticInfo? {
            val target = fields["relinkTarget"] ?: return null
            fun edge(key: String) = fields[key]?.toIntOrNull()?.takeIf { it in PIXELS }
            return PhotoRelinkDiagnosticInfo(
                target = RelinkTarget.entries.firstOrNull { it.name == target } ?: return null,
                reason = RelinkReason.entries.firstOrNull { it.name == fields["relinkReason"] } ?: RelinkReason.UNKNOWN,
                correlationId = fields["relinkCorrelationId"]?.toLongOrNull()?.takeIf { it > 0 },
                viewfinder = fields["relinkViewfinder"]?.toBooleanStrictOrNull(),
                uriValid = fields["relinkUriValid"]?.toBooleanStrictOrNull(),
                grant = OriginalPhotoGrant.entries.firstOrNull { it.name == fields["relinkGrant"] },
                persistedRead = fields["relinkPersistedRead"]?.toBooleanStrictOrNull(),
                nameMatches = fields["relinkNameMatches"]?.toBooleanStrictOrNull(),
                expectedWidth = edge("relinkExpectedWidth"), expectedHeight = edge("relinkExpectedHeight"),
                actualWidth = edge("relinkActualWidth"), actualHeight = edge("relinkActualHeight"),
                decodedWidth = edge("relinkDecodedWidth"), decodedHeight = edge("relinkDecodedHeight"),
            )
        }
    }
}
