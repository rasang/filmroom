package dev.filmroom.effects

import dev.filmroom.export.ExportJob
import dev.filmroom.export.ExportJobState
import kotlin.math.abs

/** Presentation-layer preview mode. Never persisted into ExportJob.liveEffect or EffectKind. */
enum class EffectStageMode {
    STATIC,
    LIGHT_TABLE,
    OPTICAL_LEAK;

    fun effectKind(): EffectKind? = when (this) {
        STATIC -> null
        LIGHT_TABLE -> EffectKind.LIGHT_TABLE
        OPTICAL_LEAK -> EffectKind.OPTICAL_LEAK
    }

    companion object {
        fun from(kind: EffectKind): EffectStageMode = when (kind) {
            EffectKind.LIGHT_TABLE -> LIGHT_TABLE
            EffectKind.OPTICAL_LEAK -> OPTICAL_LEAK
        }
    }
}

/** Navigation scope for prev/next/swipe/prefetch in preview & effects. */
internal sealed interface EffectNavigationScope {
    /** Standalone PhotoEffectActivity: all completed jobs, createdAt desc, non-wrapping. */
    data object GlobalHistory : EffectNavigationScope

    /** Single-photo preview in V3: no neighbors. */
    data class Single(val jobId: String) : EffectNavigationScope

    /** Batch preview in V3: completed members of batchId sorted by batch.index, circular wrap. */
    data class Batch(val batchId: String, val wrap: Boolean = true) : EffectNavigationScope
}

/** Navigation is scoped to completed records in the same order as the export list. */
internal object EffectPhotoNavigation {
    fun neighbor(jobs:List<ExportJob>, currentId:String?, direction:Int):ExportJob? {
        if(currentId==null || direction !in listOf(-1,1))return null
        val photos=jobs.filter{it.state==ExportJobState.COMPLETED && !it.mediaUri.isNullOrBlank()}.sortedByDescending{it.createdAt}
        val index=photos.indexOfFirst{it.id==currentId}
        return if(index<0)null else photos.getOrNull(index+direction)
    }

    internal fun hasValidContentUri(uri: String?): Boolean {
        if (uri.isNullOrBlank()) return false
        val parsed = runCatching { android.net.Uri.parse(uri) }.getOrNull() ?: return false
        return parsed.scheme == "content" && !parsed.authority.isNullOrBlank()
    }

    fun scopedPhotos(jobs: List<ExportJob>, scope: EffectNavigationScope): List<ExportJob> = when (scope) {
        EffectNavigationScope.GlobalHistory ->
            jobs.filter { it.state == ExportJobState.COMPLETED && !it.mediaUri.isNullOrBlank() }
                .sortedByDescending { it.createdAt }
        is EffectNavigationScope.Single ->
            jobs.filter { it.id == scope.jobId && it.state == ExportJobState.COMPLETED && (!it.mediaUri.isNullOrBlank() || it.archivedHistory) }
        is EffectNavigationScope.Batch ->
            jobs.filter { it.batch?.id == scope.batchId && it.state == ExportJobState.COMPLETED && !it.archivedHistory && hasValidContentUri(it.mediaUri) }
                .sortedBy { it.batch?.index ?: Int.MAX_VALUE }
    }

    fun neighborInScope(
        jobs: List<ExportJob>,
        currentId: String?,
        direction: Int,
        scope: EffectNavigationScope
    ): ExportJob? {
        if (currentId == null || direction !in listOf(-1, 1)) return null
        if (scope === EffectNavigationScope.GlobalHistory) return neighbor(jobs, currentId, direction)
        if (scope is EffectNavigationScope.Single) return null
        val photos = scopedPhotos(jobs, scope)
        if (photos.size <= 1) return null
        val index = photos.indexOfFirst { it.id == currentId }
        if (index < 0) return null
        return if ((scope as EffectNavigationScope.Batch).wrap) {
            photos[Math.floorMod(index + direction, photos.size)]
        } else {
            photos.getOrNull(index + direction)
        }
    }

    fun uniqueNeighbors(
        jobs: List<ExportJob>,
        currentId: String?,
        scope: EffectNavigationScope
    ): List<ExportJob> = listOfNotNull(
        neighborInScope(jobs, currentId, 1, scope),
        neighborInScope(jobs, currentId, -1, scope),
    ).distinctBy { it.id }

    fun swipeDirection(dx:Float,dy:Float,minimumDistance:Float):Int = when {
        abs(dx)<minimumDistance || abs(dx)<=abs(dy)*1.5f -> 0
        dx<0 -> 1
        else -> -1
    }
}

/** An idle preview is the completed photo, never a hidden automatic replay. */
internal class EffectPreviewPlayback(autoPlay:Boolean) {
    var stopped=!autoPlay
        private set
    fun elapsed(now:Long,start:Long,duration:Long):Long = if(stopped)duration else (now-start).coerceIn(0,duration)
    fun rendered(time:Long,duration:Long){if(time>=duration)stopped=true}
    fun replay(){stopped=false}
    fun stop(){stopped=true}
}
