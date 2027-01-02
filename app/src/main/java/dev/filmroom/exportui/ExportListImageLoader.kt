package dev.filmroom.exportui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import dev.filmroom.border.BorderMemoryAdmission
import dev.filmroom.effects.EffectCorrelation
import dev.filmroom.effects.EffectImageDecoder
import dev.filmroom.engine.NativeWorkReservations
import dev.filmroom.export.BackupMediaLink
import dev.filmroom.export.ExportFinalPreview
import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import dev.filmroom.export.ScanPreviewStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight instrumentation counters for verification & virtualization benchmarks.
 * Never logs photo URIs or metadata.
 */
internal class ExportV3Metrics {
    val createdHolders = AtomicInteger(0)
    val fullBinds = AtomicInteger(0)
    val payloadBinds = AtomicInteger(0)
    val cancelledRequests = AtomicInteger(0)
    val staleDrops = AtomicInteger(0)
    val cacheHits = AtomicInteger(0)
    val decodes = AtomicInteger(0)
    val liveInits = AtomicInteger(0)

    fun reset() {
        createdHolders.set(0)
        fullBinds.set(0)
        payloadBinds.set(0)
        cancelledRequests.set(0)
        staleDrops.set(0)
        cacheHits.set(0)
        decodes.set(0)
        liveInits.set(0)
    }
}

/**
 * Bounded, viewport-driven image loader for list covers, batch grids, filmstrips, and static previews.
 *
 * Ownership contract:
 * - Cache entries are shared read-only Bitmaps and are NEVER explicitly recycled on LRU eviction
 *   because a visible ImageView may still reference them (matching ExportContourCache).
 * - Uncached temporary Bitmaps decoded during fallback/scaling are cleaned up immediately.
 * - Completed jobs NEVER fall back to unedited originals or negatives.
 */
internal class ExportListImageLoader(
    private val context: Context,
    private val scope: CoroutineScope,
    private val directoryForJob: (String) -> File?,
    private val fileDecoder: suspend (File) -> Bitmap?,
    private val savedDecoder: suspend (String) -> Bitmap?,
    val metrics: ExportV3Metrics = ExportV3Metrics(),
) {
    enum class Tier(val maxEdge: Int) {
        /** Compact card cover (92x100dp), 3-layer batch cover, 3-col grid cell, filmstrip thumb. */
        THUMB(288),
        /** Low-res neighbor prefetch (never poisons STATIC_STANDARD). */
        STATIC_PREFETCH(640),
        /** Static main preview initial/standard display (up to ExportFinalPreview.MAX_EDGE). */
        STATIC_STANDARD(ExportFinalPreview.MAX_EDGE),
        /** Static main preview zoomed / wide Pad high-resolution display (controlled EffectImageDecoder). */
        STATIC_HIGH(1600),
    }

    private val cacheLock = Any()
    private val thumbBudgetBytes: Int = run {
        val maxMem = Runtime.getRuntime().maxMemory().coerceAtLeast(32L * 1024 * 1024)
        (maxMem / 16L).coerceIn(4L * 1024 * 1024, 20L * 1024 * 1024).toInt()
    }
    private val cache = object : LruCache<String, Bitmap>(thumbBudgetBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            if (value.isRecycled) 1 else value.allocationByteCount.coerceAtLeast(1)
    }
    // Populated strictly on Dispatchers.IO so main-thread cacheKey() performs ZERO disk I/O.
    private val diskRevisionByJob = ConcurrentHashMap<String, String>()

    // Bounded IO concurrency: thumbnails share 3 permits; primary static preview gets its own urgent lane.
    private val thumbSemaphore = Semaphore(3)
    private val previewSemaphore = Semaphore(2)
    private val prefetchJobs = ConcurrentHashMap<String, Job>()
    private val generationSeq = AtomicLong(0L)

    fun nextGeneration(): Long = generationSeq.incrementAndGet()

    suspend fun <T> withThumbPermit(block: suspend () -> T): T = thumbSemaphore.withPermit { block() }

    /** Pure in-memory cache key (zero disk I/O on main thread). */
    fun cacheKey(job: ExportJob, tier: Tier, diskRev: String? = diskRevisionByJob[job.id]): String =
        "${tier.name}:${job.id}:${job.state}:${job.inputReady}:${job.archivedHistory}:${job.mediaUri}:${diskRev ?: "mem"}"

    private fun readDiskRevisionIo(jobId: String): String {
        val dir = directoryForJob(jobId) ?: return "nodir"
        val fp = File(dir, "final-preview.jpg")
        val rev = "${ScanPreviewStore.token(dir)}:${fp.lastModified()}:${fp.length()}"
        diskRevisionByJob[jobId] = rev
        return rev
    }

    fun getCached(key: String): Bitmap? = synchronized(cacheLock) {
        cache.get(key)?.takeUnless { it.isRecycled }
    }

    /**
     * Instant placeholder match for the SAME job's already-decoded COMPLETED bitmap.
     * Strictly requires job.state == COMPLETED and exact URI/state/archive key match —
     * NEVER returns a RUNNING unedited original or pre-relink archived thumbnail.
     */
    fun findQuickFinishedThumb(job: ExportJob): Bitmap? {
        if (job.state != ExportJobState.COMPLETED) return null
        val rev = diskRevisionByJob[job.id]
        for (tier in listOf(Tier.STATIC_HIGH, Tier.STATIC_STANDARD, Tier.STATIC_PREFETCH, Tier.THUMB)) {
            getCached(cacheKey(job, tier, rev))?.let { return it }
        }
        return null
    }

    private fun putCached(key: String, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        synchronized(cacheLock) {
            cache.put(key, bitmap)
        }
    }

    fun evictJob(jobId: String) {
        synchronized(cacheLock) {
            cache.snapshot().keys
                .filter { it.contains(":$jobId:") }
                .forEach { cache.remove(it) }
        }
        diskRevisionByJob.remove(jobId)
    }

    fun cancelPrefetch() {
        val copy = prefetchJobs.values.toList()
        prefetchJobs.clear()
        copy.forEach {
            if (it.isActive) metrics.cancelledRequests.incrementAndGet()
            it.cancel()
        }
    }

    fun clearAll() {
        cancelPrefetch()
        synchronized(cacheLock) { cache.evictAll() }
        diskRevisionByJob.clear()
    }

    /**
     * Load a thumbnail for a batch cover, grid cell, or filmstrip item.
     * Caller provides [isCurrent] (evaluated on caller/Main dispatcher ONLY to avoid cross-thread races).
     */
    fun loadThumbnail(
        job: ExportJob,
        isCurrent: () -> Boolean,
        onResult: (Bitmap?) -> Unit,
    ): Job {
        val fastKey = cacheKey(job, Tier.THUMB)
        getCached(fastKey)?.let { hit ->
            metrics.cacheHits.incrementAndGet()
            if (isCurrent()) onResult(hit) else metrics.staleDrops.incrementAndGet()
            return Job().apply { complete() }
        }
        return scope.launch {
            val bitmap = try {
                thumbSemaphore.withPermit {
                    if (!isCurrent()) return@withPermit null
                    withContext(Dispatchers.IO) {
                        val ioRev = readDiskRevisionIo(job.id)
                        val key = cacheKey(job, Tier.THUMB, ioRev)
                        getCached(key)?.let {
                            metrics.cacheHits.incrementAndGet()
                            return@withContext it
                        }
                        metrics.decodes.incrementAndGet()
                        decodeThumbnailForJob(job, Tier.THUMB.maxEdge)?.also { bmp ->
                            putCached(key, bmp)
                        }
                    }
                }
            } catch (e: CancellationException) {
                metrics.cancelledRequests.incrementAndGet()
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            if (isCurrent()) {
                onResult(bitmap)
            } else {
                metrics.staleDrops.incrementAndGet()
            }
        }
    }

    /**
     * Load a static finished photo for the main preview stage.
     * Priority lane (not blocked behind thumbnail scrolling).
     * Never falls back to an unedited original or negative for COMPLETED jobs.
     */
    fun loadStaticPreview(
        job: ExportJob,
        highResolution: Boolean,
        isCurrent: () -> Boolean,
        onResult: (Bitmap?, Boolean) -> Unit,
    ): Job {
        val tier = if (highResolution) Tier.STATIC_HIGH else Tier.STATIC_STANDARD
        val fastKey = cacheKey(job, tier)
        getCached(fastKey)?.let { hit ->
            metrics.cacheHits.incrementAndGet()
            if (isCurrent()) onResult(hit, true) else metrics.staleDrops.incrementAndGet()
            return Job().apply { complete() }
        }
        return scope.launch {
            val (bitmap, readable) = try {
                previewSemaphore.withPermit {
                    if (!isCurrent()) return@withPermit Pair<Bitmap?, Boolean>(null, true)
                    withContext(Dispatchers.IO) {
                        val ioRev = readDiskRevisionIo(job.id)
                        val key = cacheKey(job, tier, ioRev)
                        getCached(key)?.let {
                            metrics.cacheHits.incrementAndGet()
                            return@withContext Pair(it, true)
                        }
                        metrics.decodes.incrementAndGet()
                        decodeStaticFinishedPhoto(job, tier).also { (bmp, _) ->
                            if (bmp != null) putCached(key, bmp)
                        }
                    }
                }
            } catch (e: CancellationException) {
                metrics.cancelledRequests.incrementAndGet()
                throw e
            } catch (_: Exception) {
                Pair(null, false)
            } catch (_: OutOfMemoryError) {
                Pair(null, true)
            }
            if (isCurrent()) {
                onResult(bitmap, readable)
            } else {
                metrics.staleDrops.incrementAndGet()
            }
        }
    }

    /** Bounded low-res prefetch of at most 1 neighbor on each side into dedicated STATIC_PREFETCH tier. */
    fun prefetchStaticNeighbors(neighbors: List<ExportJob>) {
        val keepIds = neighbors.take(2).map { it.id }.toSet()
        for ((id, job) in prefetchJobs.entries.toList()) {
            if (id !in keepIds) {
                if (job.isActive) metrics.cancelledRequests.incrementAndGet()
                job.cancel()
                prefetchJobs.remove(id)
            }
        }
        val avail = Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory() + Runtime.getRuntime().freeMemory()
        if (avail < 32L * 1024 * 1024) return
        for (record in neighbors.take(2)) {
            if (record.state != ExportJobState.COMPLETED) continue
            if (getCached(cacheKey(record, Tier.STATIC_STANDARD)) != null ||
                getCached(cacheKey(record, Tier.STATIC_HIGH)) != null ||
                getCached(cacheKey(record, Tier.STATIC_PREFETCH)) != null ||
                prefetchJobs.containsKey(record.id)
            ) continue
            val task = scope.launch {
                try {
                    thumbSemaphore.withPermit {
                        withContext(Dispatchers.IO) {
                            val ioRev = readDiskRevisionIo(record.id)
                            val key = cacheKey(record, Tier.STATIC_PREFETCH, ioRev)
                            if (getCached(key) != null) return@withContext
                            val (bmp, _) = decodeStaticFinishedPhoto(record, Tier.STATIC_PREFETCH)
                            if (bmp != null) putCached(key, bmp)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                } catch (_: OutOfMemoryError) {
                } finally {
                    prefetchJobs.remove(record.id)
                }
            }
            prefetchJobs[record.id] = task
        }
    }

    private suspend fun decodeThumbnailForJob(job: ExportJob, maxEdge: Int): Bitmap? {
        if (job.archivedHistory) {
            if (job.mediaUri == null || !BackupMediaLink.readable(context, job)) return null
            return try {
                savedDecoder(job.mediaUri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
        val dir = directoryForJob(job.id)
        val file = if (dir != null) {
            if (job.state != ExportJobState.COMPLETED) {
                File(dir, "original-preview.jpg")
            } else {
                File(dir, "final-preview.jpg").takeIf { it.isFile && it.length() > 0 }
                    ?: ScanPreviewStore.select(dir)
            }
        } else null

        if (file != null && file.isFile && file.length() > 0) {
            val fromFile = try {
                decodeSampledFile(file, maxEdge, rgb565 = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            if (fromFile != null) return fromFile
        }

        // An unedited input must never stand in for a saved photograph.
        if (job.state == ExportJobState.COMPLETED && !job.mediaUri.isNullOrBlank()) {
            return try {
                BorderMemoryAdmission.withBudget(
                    4L * 1024 * 1024,
                    { NativeWorkReservations.snapshot(context) },
                ) {
                    ExportFinalPreview.decode(context, job.mediaUri, maxEdge.coerceAtMost(ExportFinalPreview.MAX_EDGE))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
        return null
    }

    private suspend fun decodeStaticFinishedPhoto(
        job: ExportJob,
        tier: Tier,
        maxEdgeOverride: Int? = null,
    ): Pair<Bitmap?, Boolean> {
        val edge = (maxEdgeOverride ?: tier.maxEdge).coerceAtLeast(240)
        if (job.archivedHistory) {
            if (job.mediaUri == null || !BackupMediaLink.readable(context, job)) {
                return Pair(null, false)
            }
            val bmp = try {
                if (edge > ExportFinalPreview.MAX_EDGE) {
                    decodeControlledMediaUri(job, edge) ?: savedDecoder(job.mediaUri)
                } else {
                    savedDecoder(job.mediaUri)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            return Pair(bmp, bmp != null)
        }

        // For high-resolution (zoomed / wide Pad > 1024px), prefer the saved finished media via controlled decoder.
        if (edge > ExportFinalPreview.MAX_EDGE && !job.mediaUri.isNullOrBlank()) {
            val hi = decodeControlledMediaUri(job, edge)
            if (hi != null) return Pair(hi, true)
        }

        val dir = directoryForJob(job.id)
        val local = dir?.let {
            File(it, "final-preview.jpg").takeIf { f -> f.isFile && f.length() > 0 }
                ?: ScanPreviewStore.select(it)
        }
        if (local != null && local.isFile && local.length() > 0) {
            val decoded = try {
                if (tier == Tier.STATIC_PREFETCH || maxEdgeOverride != null) decodeSampledFile(local, edge, rgb565 = false)
                else fileDecoder(local)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            if (decoded != null) {
                // Upgrade legacy 240px final-preview.jpg from saved media when possible.
                if (local.name == "final-preview.jpg" && !job.mediaUri.isNullOrBlank() &&
                    maxOf(decoded.width, decoded.height) < minOf(edge, ExportFinalPreview.MAX_EDGE)
                ) {
                    val upgraded = try {
                        savedDecoder(job.mediaUri)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } catch (_: OutOfMemoryError) {
                        null
                    }
                    if (upgraded != null && maxOf(upgraded.width, upgraded.height) > maxOf(decoded.width, decoded.height)) {
                        if (upgraded !== decoded && !decoded.isRecycled) decoded.recycle()
                        return Pair(upgraded, true)
                    } else if (upgraded != null && upgraded !== decoded && !upgraded.isRecycled) {
                        upgraded.recycle()
                    }
                }
                return Pair(decoded, true)
            }
        }

        if (!job.mediaUri.isNullOrBlank()) {
            val fromUri = try {
                if (maxEdgeOverride != null && edge <= ExportFinalPreview.MAX_EDGE) {
                    BorderMemoryAdmission.withBudget(
                        ExportFinalPreview.WORKING_BYTES,
                        { NativeWorkReservations.snapshot(context) },
                    ) { ExportFinalPreview.decode(context, job.mediaUri, edge) }
                } else {
                    savedDecoder(job.mediaUri)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            if (fromUri != null) return Pair(fromUri, true)
            // Fallback to controlled EffectImageDecoder (handles TIFF16 / Ultra HDR / direct Live clean result).
            val fallback = decodeControlledMediaUri(job, edge.coerceAtMost(ExportFinalPreview.MAX_EDGE))
            if (fallback != null) return Pair(fallback, true)
        }
        return Pair(null, false)
    }

    private suspend fun decodeControlledMediaUri(job: ExportJob, maxEdge: Int): Bitmap? {
        val uri = job.mediaUri ?: return null
        val heapAvail = Runtime.getRuntime().let { it.maxMemory() - it.totalMemory() + it.freeMemory() }
        if (heapAvail < ExportFinalPreview.WORKING_BYTES + BorderMemoryAdmission.HEAP_MARGIN_BYTES) return null
        val lease = try {
            NativeWorkReservations.retain(ExportFinalPreview.WORKING_BYTES, {
                NativeWorkReservations.snapshot(context)
            })
        } catch (_: Exception) {
            return null
        }
        return try {
            EffectImageDecoder(
                context = context,
                correlationId = EffectCorrelation.next(),
                sourceRecord = job,
                preferNativeRaw = false,
            ).use { decoder ->
                decoder.read(uri, maxEdge, allowRawFallback = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            lease.close()
        }
    }

    private fun decodeSampledFile(file: File, maxEdge: Int, rgb565: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxEdge) sample *= 2
        return BitmapFactory.decodeFile(
            file.path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                if (rgb565) inPreferredConfig = Bitmap.Config.RGB_565
            },
        )
    }
}
