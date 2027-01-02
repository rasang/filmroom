package dev.filmroom

import android.app.Application
import android.content.Context
import dev.filmroom.lifecycle.PrivateWorkRecovery
import dev.filmroom.lifecycle.StartupRecoveryGate
import dev.filmroom.diagnostics.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

open class FilmroomApplication:Application() {
    private val processScope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    lateinit var recoveryGate:StartupRecoveryGate; private set
    val recoveryReport:PrivateWorkRecovery.Report? get()=when(val s=recoveryGate.state.value){
        is StartupRecoveryGate.State.Ready->s.report
        is StartupRecoveryGate.State.Failed->s.report
        StartupRecoveryGate.State.Running->null
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        dev.filmroom.io.ParkedPreviewGrids.clear()
        // UI_HIDDEN and memory pressure are best-effort boundaries, not shutdown
        // guarantees. The bounded timer also covers idle foreground diagnostics.
        processScope.launch { Diagnostics.flush() }
    }

    private val protectionMutex = kotlinx.coroutines.sync.Mutex()
    private val sessionSources = java.util.WeakHashMap<dev.filmroom.io.PhotoSource, Unit>()
    private val protectionChanges = java.util.concurrent.atomic.AtomicLong()
    internal val protectionGeneration get() = protectionChanges.get()
    private val restoreListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // Settings and backup restoration both write this preference.
        if (key == null || key == "restore-last-photo") {
            protectionChanges.incrementAndGet()
            reconcileSessionProtection()
        }
    }

    internal fun observeSessionSource(source: dev.filmroom.io.PhotoSource) {
        synchronized(sessionSources) { sessionSources[source] = Unit }
    }

    /** A switch change may happen after the current batch was already opened.
     * Never race startup cleanup or let a delayed earlier toggle win. */
    internal fun reconcileSessionProtection() {
        processScope.launch {
            if (recoveryGate.awaitAttempt() !is StartupRecoveryGate.State.Ready) return@launch
            protectionMutex.withLock {
                val prefs = getSharedPreferences("local-session", Context.MODE_PRIVATE)
                val settings = dev.filmroom.model.EditorPreferences(this@FilmroomApplication)
                val provider = dev.filmroom.io.SessionOriginals(this@FilmroomApplication)
                val snapshot = prefs.all
                val key = snapshot["source"] as? String ?: return@withLock
                val enabled = settings.restoreLastPhoto
                val job = currentCoroutineContext()
                val manifest = snapshot[BatchSessionStore.KEY]
                for (photo in BatchSessionStore.read(snapshot, key, "")) {
                    job.ensureActive()
                    if (settings.restoreLastPhoto != enabled) break
                    if (prefs.getString("source", null) != key ||
                        prefs.getString(BatchSessionStore.KEY, null) != manifest) {
                        if (photo.source.id !in BatchSessionStore.retained(prefs.all).first) continue
                    }
                    try {
                        val pin = provider.reconcile(photo.source, enabled, job)
                        val current = synchronized(sessionSources) {
                            sessionSources.keys.filter { it.cacheKey == photo.source.id }
                        }
                        for (source in current) {
                            source.sessionStamp = pin?.let { dev.filmroom.io.SessionOriginals.stamp(source.localFile) }
                            source.sessionPin = pin
                        }
                        // Removal can win while a fallback copy is being staged.
                        if (pin != null && !java.io.File(cacheDir, "photo-sources/" + photo.source.id).exists() &&
                            photo.source.id !in BatchSessionStore.retained(prefs.all).first)
                            dev.filmroom.io.SessionOriginals.release(pin)
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Best-effort migration. Keep the editor's original. */ }
                }
            }
        }
    }

    override fun onCreate(){
        super.onCreate()
        // Keep the Application base context system-owned; only UI/scoped lookup contexts override locale.
        dev.filmroom.i18n.L10n.initialize(this)
        // Never wait for filesystem work on the main thread. The gate is process-owned,
        // not Activity-owned, and stays closed on failure. No live worker can race it.
        recoveryGate=StartupRecoveryGate(processScope){
            Diagnostics.initialize(this@FilmroomApplication)
            val cleanup=Diagnostics.begin(Operation.CLEANUP)
            val report=runCatching{recoverPrivateWork()}
                .getOrElse{PrivateWorkRecovery.Report(0,1)}
            Diagnostics.event(cleanup,Stage.CLEANUP,SafeInfo(cleanupRemoved=report.removed.toLong(),cleanupUnresolved=report.failed.toLong(),sessionRecovery=report.categories),if(report.failed>0)ErrorCode.CLEANUP_UNCERTAIN else null)
            Diagnostics.end(cleanup,if(report.failed==0)Outcome.SUCCESS else Outcome.FAILED)
            // Warm verified engine assets in the background so IdlePreviewPrewarmer and the
            // first photo render never block or race on assets_not_ready.
            processScope.launch { runCatching { dev.filmroom.engine.VersionedEngineAssets.prepare(this@FilmroomApplication) } }
            report
        }
        getSharedPreferences("editor-preferences", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(restoreListener)
    }
}

/** The restore switch controls opening the editor. Turning it off must not erase a saved session. */
internal fun Application.recoverPrivateWork(): PrivateWorkRecovery.Report {
    val session = getSharedPreferences("local-session", Context.MODE_PRIVATE).all
    val (sources, linearFiles) = BatchSessionStore.retained(session)
    val sourceRoot = java.io.File(cacheDir, "photo-sources")
    val exportBorrowed = dev.filmroom.export.ExportJobStore.retainedBorrowedSpools(java.io.File(filesDir, "export-jobs")) { job, name ->
        if (!java.nio.file.Files.isSymbolicLink(sourceRoot.toPath())) {
            dev.filmroom.io.RawDevelopmentCache.retainForExport(job, java.io.File(sourceRoot,name), orphan = name !in linearFiles)
        }
    }
    return PrivateWorkRecovery.recover(cacheDir, filesDir, sources, linearFiles + exportBorrowed, noBackupFilesDir)
}
