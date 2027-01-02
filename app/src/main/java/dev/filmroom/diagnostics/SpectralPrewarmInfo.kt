package dev.filmroom.diagnostics

/** Closed vocabulary only. No selected stocks, source identifiers or native messages. */
enum class SpectralPrewarmResult {
    PUBLISHED, ALREADY_WARM, DISABLED, NO_FILM, ASSETS_NOT_READY, UNVERIFIED_ASSETS, INVALID_KEY,
    PASSIVE_BUDGET, ACTIVE_BUDGET, NOT_ADMITTED, PRIORITY_UNAVAILABLE, BUSY, FOREGROUND_PREEMPTED,
    NATIVE_REJECTED, CANCELLED, SUPERSEDED, IMPORT_ENDED, PICKER_RELEASED, BACKGROUND, EXPORT,
    INTERACTIVE, SCREEN_OFF, POWER_SAVE, THERMAL, MEMORY_PRESSURE, UNAVAILABLE, CLOSED, FAILED;
    internal val success get()=this==PUBLISHED || this==ALREADY_WARM
    companion object {
        internal fun native(value:String)=entries.firstOrNull { it.name.equals(value,ignoreCase=true) } ?: NATIVE_REJECTED
    }
}

/** Snapshot alongside cumulative prewarm counts. A picker press cannot hide
 * an earlier cancelled import and a later hit never overwrites the last miss. */
data class SpectralPrewarmInfo(
    val firstImport:SpectralPrewarmResult?=null,
    val latest:SpectralPrewarmResult?=null,
    val lastMiss:SpectralPrewarmResult?=null,
) {
    internal fun fields()=buildMap {
        firstImport?.let { put("prewarmFirstImport",it.name) }
        latest?.let { put("prewarmLastResult",it.name) }
        lastMiss?.takeUnless { it.success }?.let { put("prewarmLastMiss",it.name) }
    }
    companion object {
        internal fun parse(fields:Map<String,String>):SpectralPrewarmInfo? {
            fun result(key:String)=SpectralPrewarmResult.entries.firstOrNull { it.name==fields[key] }
            val value=SpectralPrewarmInfo(result("prewarmFirstImport"),result("prewarmLastResult"),
                result("prewarmLastMiss")?.takeUnless { it.success })
            return value.takeIf { it.firstImport!=null || it.latest!=null || it.lastMiss!=null }
        }
    }
}
