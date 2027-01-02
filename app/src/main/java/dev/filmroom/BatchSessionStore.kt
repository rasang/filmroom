package dev.filmroom

import android.content.SharedPreferences
import dev.filmroom.border.Format135
import dev.filmroom.border.IndependentBorderSelection
import dev.filmroom.border.MediumFormat
import dev.filmroom.model.BorderDrafts
import dev.filmroom.model.EditorState
import org.json.JSONArray
import org.json.JSONObject

/** Store references to existing private copies, never pixels, grants or export inputs.
 * Membership, per-photo edits and legacy current-photo keys share one preference write. */
internal object BatchSessionStore {
    const val KEY = "batchSessionV1"
    private const val EDIT = "batchEditV1:"
    private val sourceName = Regex("""source-[A-Za-z0-9]+\.image""")
    private val rawName = Regex("""(?:raw|heic)-source-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\.rgb""")

    fun validSource(key: String) = sourceName.matches(key)
    fun validSpool(key: String) = rawName.matches(key)

    data class Source(val id: String, val name: String, val raw: String?, val uri: String?,
                      val sha: String? = null, val stamp: String? = null,
                      val imprintTime: String? = null, val spoolStamp: String? = null)
    data class Photo(val source: Source, val parameters: EditorState, val drafts: BorderDrafts,
                     val baseline: EditorState, val retired: Boolean)

    fun encode(active: String, entries: List<BatchEntry>): String =
        manifest(active,entries.map { it.descriptor() })

    private fun BatchEntry.descriptor() = Source(
        id,source.name,source.rawCacheKey,source.originalUri,source.sessionSha,
        source.sessionStamp,source.imprintTime,source.sessionSpoolStamp)

    private fun manifest(active: String, rows: List<Source>): String {
        val items = JSONArray()
        for (p in rows) {
            items.put(JSONObject().put("source",p.id).put("name",p.name)
                .put("rawSource",p.raw).put("originalUri",p.uri)
                .put("sourceSha256",p.sha).put("sourceStamp",p.stamp)
                .put("imprintTime",p.imprintTime).put("spoolStamp",p.spoolStamp))
        }
        return JSONObject().put("active",active).put("items",items).toString()
    }

    private fun sources(session: Map<String,*>, key: String): List<Source> {
        val data = session[KEY] as? String ?: return emptyList()
        val manifest = try { JSONObject(data) } catch (_: Exception) { return emptyList() }
        if (manifest.optString("active") != key) return emptyList()
        val items = manifest.optJSONArray("items") ?: return emptyList()
        val photos = linkedMapOf<String,Source>()
        val activeRaw = (session["rawSource"] as? String)?.takeIf { rawName.matches(it) }
        val spools = hashSetOf<String>()
        for (i in 0 until items.length()) {
            val row = items.optJSONObject(i) ?: continue
            val id = row.optString("source")
            if (!sourceName.matches(id) || id in photos) continue
            val raw = if (id == key) activeRaw else (row.opt("rawSource") as? String)
                ?.takeIf { rawName.matches(it) && it != activeRaw && spools.add(it) }
            photos[id] = Source(id,row.optString("name"),raw,row.opt("originalUri") as? String,
                if (row.has("sourceSha256")) row.optString("sourceSha256", "") else null,
                row.opt("sourceStamp") as? String, row.opt("imprintTime") as? String,
                row.opt("spoolStamp") as? String)
        }
        return if (key in photos) photos.values.toList() else emptyList()
    }

    /** Startup cleanup reads just the compact manifest, without initializing the editor. */
    fun retained(session: Map<String,*>): Pair<Set<String>,Set<String>> {
        val key = session["source"] as? String
        val photos = key?.let { sources(session,it) }.orEmpty()
        val originals = photos.mapTo(hashSetOf()) { it.id }
        val raw = photos.mapNotNullTo(hashSetOf()) { it.raw }
        key?.takeIf { sourceName.matches(it) }?.let { originals.add(it) }
        (session["rawSource"] as? String)?.takeIf { rawName.matches(it) }?.let { raw.add(it) }
        return originals to raw
    }

    /** Keep the old single-photo format as a fallback for installations without a manifest. */
    fun read(session: Map<String,*>, key: String, fallbackName: String): List<Photo> {
        val active = Source(key,session["name"] as? String ?: fallbackName,
            (session["rawSource"] as? String)?.takeIf { rawName.matches(it) },session["originalUri"] as? String,
            if ("sourceSha256" in session) session["sourceSha256"] as? String ?: "" else null,
            session["sourceStamp"] as? String, session["imprintTime"] as? String, session["spoolStamp"] as? String)
        val ordered = sources(session,key).ifEmpty { listOf(active) }
        return ordered.map { source ->
            val current = source.id == key
            val record = (session[EDIT + source.id] as? String)?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            fun value(field: String) = (if (current) session[field] else record?.opt(field)) as? String
            val saved = runCatching { EditorState.fromJson(value("parameters") ?: "{}") }
                .getOrElse { EditorState() }
            val params = saved.forLiveSessionRestore()
            val baseline = (record?.opt("baseline") as? String)?.let {
                runCatching { EditorState.fromJson(it).forLiveSessionRestore() }.getOrNull()
            } ?: params
            val disabled = if (params.independentBorder == IndependentBorderSelection.Off) {
                value("disabledBorder")?.let {
                    runCatching { IndependentBorderSelection.fromJson(JSONObject(it)) as? IndependentBorderSelection.Template }.getOrNull()
                }
            } else null
            val drafts = BorderDrafts(disabled,
                Format135.entries.firstOrNull { it.name == value("inactive135") },
                MediumFormat.entries.firstOrNull { it.name == value("inactive120") })
            Photo(if (current) active else source, params, drafts, baseline, saved.filmBorder && !params.filmBorder)
        }
    }

    /** Only rows parsed from this one immutable preference snapshot can
     * authorize reconstruction. A caller of PhotoRepository.reopen has no ticket. */
    class Snapshot(session: Map<String,*>, key: String, fallbackName: String) {
        init { require(session["source"] == key) }
        val photos = read(session, key, fallbackName)
        private val rows = photos.associateBy { it.source.id }
        fun authorizes(row: Photo) = validSource(row.source.id) && rows[row.source.id] === row &&
            row.source.raw?.let { validSpool(it) } != false
    }

    /** A slider commit only serializes changed histories. Rows can share an initial preset. */
    class Writer {
        private val saved = mutableMapOf<String,Pair<EditorState,BorderDrafts>>()
        private var initialized = false
        private var deferred = emptyMap<String,Photo>()
        private val replaced = mutableSetOf<String>()
        private var order = emptyList<String>()

        // A failed row remains part of the saved batch even when none could open.
        // Keep the active row's full edits before a later import changes the legacy keys.
        fun defer(failed: List<Photo>, photos: List<Photo>) {
            deferred = failed.associateBy { it.source.id }
            order = if (failed.isEmpty()) emptyList() else photos.map { it.source.id }
        }
        val hasDeferred get() = deferred.isNotEmpty()

        // A name, URI, dimensions or a legacy row without a fingerprint cannot
        // identify an original. Identical imports with different edits are ambiguous.
        fun matches(): Map<String, Photo> = deferred.values.filter { it.source.sha != null }
            .groupBy { requireNotNull(it.source.sha) }.mapNotNull { (sha, rows) ->
                rows.singleOrNull()?.let { sha to it }
            }.toMap()

        fun adopt(replacements: Map<String,String>) {
            if (replacements.isEmpty()) return
            order = order.map { replacements[it] ?: it }
            replaced.addAll(replacements.keys)
            deferred = deferred - replacements.keys
        }

        fun restoreOrder(entries: LinkedHashMap<String, BatchEntry>) {
            val sorted = (order + entries.keys).distinct().mapNotNull(entries::get)
            entries.clear()
            sorted.forEach { entries[it.id] = it }
        }

        fun write(preferences: SharedPreferences, edit: SharedPreferences.Editor, active: String,
                  entries: Map<String,BatchEntry>, activeJson: String) {
            val multi = entries.size + deferred.size > 1 && active in entries
            for (old in replaced) edit.remove(EDIT + old)
            replaced.clear()
            if (!initialized) {
                preferences.all.keys.filter { it.startsWith(EDIT) && it.removePrefix(EDIT) !in deferred }.forEach { edit.remove(it) }
                for ((id, photo) in deferred) {
                    val data = JSONObject().put("parameters", photo.parameters.json())
                        .put("baseline", photo.baseline.json())
                        .put("disabledBorder", photo.drafts.disabled?.json()?.toString())
                        .put("inactive135", photo.drafts.inactive135?.name)
                        .put("inactive120", photo.drafts.inactive120?.name)
                    edit.putString(EDIT + id, data.toString())
                }
                initialized = true
            }
            for (id in saved.keys.toList()) if (!multi || id !in entries) {
                edit.remove(EDIT + id)
                saved.remove(id)
            }
            if (!multi) {
                edit.remove(KEY)
                return
            }
            val manifest = if (order.isEmpty()) encode(active,entries.values.toList()) else {
                val sources = (order + entries.keys).distinct().mapNotNull { entries[it]?.descriptor() ?: deferred[it]?.source }
                manifest(active,sources)
            }
            edit.putString(KEY,manifest)
            val encoded = java.util.IdentityHashMap<EditorState,String>()
            fun json(state: EditorState) = encoded.getOrPut(state) { state.json() }
            for ((id,entry) in entries) {
                val state = entry.history.current
                val drafts = entry.history.borderDrafts
                val old = saved[id]
                if (old != null && old.first === state && old.second === drafts) continue
                val data = JSONObject().put("parameters",if (id == active) activeJson else json(state))
                    .put("disabledBorder",drafts.disabled?.json()?.toString())
                    .put("inactive135",drafts.inactive135?.name)
                    .put("inactive120",drafts.inactive120?.name)
                if (state != entry.baseline) data.put("baseline",json(entry.baseline))
                edit.putString(EDIT+id,data.toString())
                saved[id] = state to drafts
            }
        }
    }
}
