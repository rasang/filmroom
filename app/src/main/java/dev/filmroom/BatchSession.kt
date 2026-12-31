package dev.filmroom

import android.graphics.Bitmap
import dev.filmroom.io.PhotoSource
import dev.filmroom.model.BorderDrafts
import dev.filmroom.model.EditHistory
import dev.filmroom.model.EditorState

/** A snapshot for the picker. Never use the thumbnail as a render or export input. */
internal data class BatchPhoto(
    val id: String,
    val source: PhotoSource,
    val parameters: EditorState,
    val thumbnail: Bitmap?,
    val edited: Boolean,
    val borderDrafts: BorderDrafts = BorderDrafts(),
    val originalThumbnail: Bitmap? = thumbnail
)

internal class BatchEntry(
    var source: PhotoSource,
    val history: EditHistory,
    var thumbnail: Bitmap?,
    val baseline: EditorState = history.current
) {
    val id get() = source.cacheKey
    private var proof: Bitmap? = null
    private var proofParameters: EditorState? = null
    private var cached: BatchPhoto? = null

    fun rendered(small: Bitmap, parameters: EditorState) {
        proof = small
        proofParameters = parameters
        cached = null
    }

    fun snapshot(): BatchPhoto {
        cached?.let { if (it.source === source && it.parameters === history.current &&
            it.borderDrafts === history.borderDrafts && it.originalThumbnail === thumbnail) return it }
        val displayed = proof?.takeIf { history.current == proofParameters } ?: thumbnail
        return BatchPhoto(id, source, history.current, displayed, history.current != baseline,
            history.borderDrafts, thumbnail).also { cached = it }
    }
}

/**
 * The edit payloads (including inactive film sizes) still live in the native histories.
 * Only transaction membership is global: sync N targets appears as one undo operation.
 * A new edit after undo also invalidates redo on photos that did not participate.
 */
internal class BatchTimeline {
    private val past = ArrayDeque<Set<String>>()
    private val future = ArrayDeque<Set<String>>()
    val canUndo get() = past.isNotEmpty()
    val canRedo get() = future.isNotEmpty()

    fun commit(ids: Set<String>, history: (String) -> EditHistory?) {
        if (ids.isEmpty()) return
        future.asSequence().flatten().distinct().forEach { history(it)?.clearRedo() }
        future.clear()
        past.addLast(ids)
        if (past.size > 50) past.removeFirst()
    }

    fun move(forward: Boolean, history: (String) -> EditHistory?): Set<String> {
        val from = if (forward) future else past
        val to = if (forward) past else future
        val ids = from.removeLastOrNull() ?: return emptySet()
        for (id in ids) history(id)?.let { if (forward) it.redo() else it.undo() }
        to.addLast(ids)
        return ids
    }

    fun forget(ids: Set<String>) {
        for (stack in listOf(past, future)) {
            val kept = stack.map { it - ids }.filter { it.isNotEmpty() }
            stack.clear()
            stack.addAll(kept)
        }
    }
}

internal fun batchThumbnail(src: Bitmap?): Bitmap? {
    if (src == null || src.isRecycled) return null
    return try {
        val scale = minOf(1.0, 152.0 / maxOf(src.width, src.height))
        val small = Bitmap.createScaledBitmap(src, maxOf(1, (src.width * scale).toInt()),
            maxOf(1, (src.height * scale).toInt()), true)
        if (small === src) src.copy(Bitmap.Config.ARGB_8888, false) else small
    } catch (_: OutOfMemoryError) { null }
}

internal fun BatchPhoto.edgeFor(limit: Int?) =
    limit?.takeIf { maxOf(source.originalWidth, source.originalHeight) > it }
