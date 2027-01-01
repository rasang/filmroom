package dev.filmroom

import android.app.Application
import android.content.Context
import dev.filmroom.lifecycle.PrivateWorkRecovery
import dev.filmroom.lifecycle.StartupRecoveryGate
import dev.filmroom.diagnostics.*
import kotlinx.coroutines.*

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
            Diagnostics.event(cleanup,Stage.CLEANUP,SafeInfo(cleanupRemoved=report.removed.toLong(),cleanupUnresolved=report.failed.toLong()),if(report.failed>0)ErrorCode.CLEANUP_UNCERTAIN else null)
            Diagnostics.end(cleanup,if(report.failed==0)Outcome.SUCCESS else Outcome.FAILED)
            // Warm verified engine assets in the background so IdlePreviewPrewarmer and the
            // first photo render never block or race on assets_not_ready.
            processScope.launch { runCatching { dev.filmroom.engine.VersionedEngineAssets.prepare(this@FilmroomApplication) } }
            report
        }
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
    return PrivateWorkRecovery.recover(cacheDir, filesDir, sources, linearFiles + exportBorrowed)
}
