package dev.filmroom.diagnostics

import dev.filmroom.engine.PreviewStageCacheOwner
import org.json.JSONObject

/** Per-frame native stage measurements. Never retain source keys, driver
 * strings, or arbitrary fields from the native plan. */
@JvmInline
value class RefinedPreviewDiagnostics private constructor(private val values:Map<String,Any>) {
    internal fun fields():Map<String,Any> = values

    companion object {
        private val stageKeys=listOf("frontUs","halationUs","filmDensityUs","dirUs","grainUs",
            "printUs","scanUs","outputUs","readbackUs","keyUs","prepassUs","cacheReserveBytes",
            "planUs","allocateUs","tilesUs","tileSetupUs","tileUploadUs","tileWaitUs",
            "tileReadbackUs","finishUs","publishUs")
            .associateWith { "previewRefined"+it.replaceFirstChar(Char::uppercaseChar) }
        private const val SOURCE_MS="previewSourceAcquireMs"
        private const val PREFETCHED="previewSourcePrefetched"

        fun source(acquireMs:Long,prefetched:Boolean):RefinedPreviewDiagnostics =
            RefinedPreviewDiagnostics(buildMap {
                if(acquireMs in 0..604_800_000L)put(SOURCE_MS,acquireMs)
                put(PREFETCHED,prefetched)
            })

        private const val MODE="previewRefinedCacheMode"

        private fun read(mode:String?,number:(String,String)->Long?):RefinedPreviewDiagnostics? {
            val fields=buildMap<String,Any> {
                when(mode) { "off","miss","negative","brightness","optics" -> put(MODE,mode) }
                for((native,field) in stageKeys) {
                    val max=if(native=="cacheReserveBytes")PreviewStageCacheOwner.ZOOM_MAX_BYTES else 604_800_000_000L
                    number(native,field)?.takeIf { it in 0..max }?.let { put(field,it) }
                }
            }
            return if(fields.isEmpty())null else RefinedPreviewDiagnostics(fields)
        }

        fun fromNative(plan:JSONObject?):RefinedPreviewDiagnostics? = plan?.let {
            read(it.opt("cacheMode") as? String) { key,_ ->
                when(val raw=plan.opt(key)) {
                    is Long -> raw
                    is Int -> raw.toLong()
                    else -> null
                }
            }
        }

        fun parse(fields:Map<String,String>):RefinedPreviewDiagnostics? {
            val stages=read(fields[MODE]) { _,key -> fields[key]?.toLongOrNull() }
            if(SOURCE_MS !in fields && PREFETCHED !in fields)return stages
            val result=buildMap {
                stages?.let { putAll(it.fields()) }
                fields[SOURCE_MS]?.toLongOrNull()?.takeIf { it in 0..604_800_000L }?.let { put(SOURCE_MS,it) }
                fields[PREFETCHED]?.toBooleanStrictOrNull()?.let { put(PREFETCHED,it) }
            }
            return result.takeIf { it.isNotEmpty() }?.let { RefinedPreviewDiagnostics(it) }
        }
    }
}
