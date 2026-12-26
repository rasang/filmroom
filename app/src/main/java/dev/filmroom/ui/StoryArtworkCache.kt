package dev.filmroom.ui

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.IOException

/** Shared by both decks. Key by the full asset path, independently of the picker thumbnails. */
internal object StoryArtworkCache {
    private val details = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun cached(path: String): Bitmap? = details.get(path)

    /** Worker thread only. Callers keep the thumbnail on any failure. */
    fun load(assets: AssetManager, path: String): Bitmap? = details.get(path) ?: try {
        assets.open(path).use { BitmapFactory.decodeStream(it) }?.also { it.prepareToDraw(); details.put(path, it) }
    } catch (_: IOException) {
        null
    } catch (_: OutOfMemoryError) {
        details.evictAll()
        null
    }
}
