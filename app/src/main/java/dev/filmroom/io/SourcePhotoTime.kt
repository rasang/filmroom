package dev.filmroom.io

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Query the original provider, never the newly created private copy's filesystem clock. */
internal object SourcePhotoTime {
    data class Facts(val name: String, val sizeHint: Long?, val modified: String?)
    private val fields = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED, MediaStore.MediaColumns.DATE_MODIFIED)
    private val format = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)

    fun modified(resolver: ContentResolver, uri: Uri, zone: ZoneId = ZoneId.systemDefault()) =
        query(resolver, uri, zone).modified

    /** Prefer one Binder call. Some providers reject mixed projections, return fewer
     * columns than requested, or implement only single-column queries. A null in a
     * present column is a valid "unknown" and does not need a redundant query. */
    fun query(resolver: ContentResolver, uri: Uri, zone: ZoneId = ZoneId.systemDefault()): Facts {
        val values = mutableMapOf<String,Any?>()
        fun read(projection: Array<String>) {
            runCatching {
                resolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use
                    for (key in projection) runCatching {
                        val index = cursor.getColumnIndex(key)
                        if (index >= 0) values[key] = when {
                            cursor.isNull(index) -> null
                            key == OpenableColumns.DISPLAY_NAME -> cursor.getString(index)
                            else -> cursor.getLong(index)
                        }
                    }
                }
            }
        }
        read(fields.copyOf())
        fun get(key: String): Any? {
            if (key !in values) read(arrayOf(key))
            return values[key]
        }
        val name = PhotoLimits.safeDisplayName(get(fields[0]) as? String)
        val size = (get(fields[1]) as? Long)?.takeIf { it >= 0 }
        fun time(key: String, multiplier: Long) = runCatching {
            val millis = Math.multiplyExact(get(key) as? Long ?: return@runCatching null, multiplier)
            require(millis > 0)
            val date = Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()
            require(date.year in 1..9999)
            date.format(format)
        }.getOrNull()
        // DATE_ADDED is the gallery insertion time, not the photo's creation time.
        return Facts(name, size, time(fields[2], 1L) ?: time(fields[3], 1000L))
    }
}
