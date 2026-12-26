package dev.filmroom.ui

import android.graphics.Bitmap
import android.util.LruCache
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.EditorState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class PickerTile(val image: Bitmap, val refined: Boolean)

/** Activity-owned. Keep at most 36 square 192px tiles (5.1 MiB) for a single edit.
 * A grid detached by trim or source replacement can only populate its own old table. */
internal class FilmPickerCache {
    private data class Snapshot(
        val source: Any, val revision: String?, val bitmap: Bitmap, val generation: Int,
        val params: EditorState,
    )
    private var key: Snapshot? = null
    private var table: LruCache<String, PickerTile>? = null
    private var epoch = 0L

    suspend fun open(photo: FilmPickerPhoto): LruCache<String, PickerTile> {
        val ticket = ++epoch
        val source = photo.sourceIdentity
        val revision = if (source is PhotoSource) withContext(Dispatchers.IO) {
            source.previewSourceRevision()
        } else null
        val next = Snapshot(source, revision, photo.original, photo.original.generationId, photo.parameters)
        if (ticket != epoch) return LruCache(36)
        if (key == next) table?.let { return it }
        clear()
        key = next
        return LruCache<String, PickerTile>(36).also { table = it }
    }

    fun clear() {
        epoch++
        key = null
        table?.evictAll()
        table = null
    }
}
