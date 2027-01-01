package dev.filmroom.codec

import dev.filmroom.diagnostics.CodecErrorCode
import dev.filmroom.diagnostics.CodecStage
import dev.filmroom.io.PhotoException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Import remains cache-only. Persistent exports authorize one immutable queue job, never app dataDir. */
internal object CodecExportScope {
    internal const val GPU_CHECKPOINT_DIR = "gpu-v41-approx-filmlog-ae-v10"

    /** Returns the queue job directory that owns a committed Stage-6 checkpoint plane, or null. */
    fun committedCheckpointJob(file: File): File? {
        if (file.name != "0.bin") return null
        val stage = file.parentFile?.takeIf { it.name == "stage-6" } ?: return null
        val gpu = stage.parentFile?.takeIf { it.name == GPU_CHECKPOINT_DIR } ?: return null
        val checkpoint = gpu.parentFile?.takeIf { it.name == "checkpoint" } ?: return null
        return checkpoint.parentFile
    }

    /** Returns the job directory for scratch codec outputs (parent of film-result or job root of stage-6/0.bin). */
    fun workDirectory(input: File): File? = committedCheckpointJob(input) ?: input.parentFile

    fun select(cacheRoot:File,configuredJobs:File?,input:File,output:File):File {
        fun rejected():Nothing=throw PhotoException(PhotoException.Reason.EXPORT,
            dev.filmroom.i18n.UiMessage.of(dev.filmroom.R.string.text_b64913db4f1d),
            codecCode=CodecErrorCode.INVALID_PATH,codecStage=CodecStage.VALIDATE)
        val cache=cacheRoot.canonicalFile
        val source=input.canonicalFile
        val destination=output.canonicalFile
        if(source.toPath().startsWith(cache.toPath()) && destination.toPath().startsWith(cache.toPath()))return cache
        val configured=configuredJobs?:rejected()
        val jobs=configured.canonicalFile
        val app=cache.parentFile?:rejected()
        val files=File(app,"files").canonicalFile
        // A configured or parent symlink must not expand authorization outside the app.
        if(cache.name!="cache" || files.parentFile!=app || files.name!="files" || jobs.parentFile!=files || jobs.name!="export-jobs")rejected()
        if(Files.isSymbolicLink(configured.toPath()) || Files.isSymbolicLink(input.toPath()) || Files.isSymbolicLink(output.toPath()))rejected()
        if(!destination.name.matches(Regex("codec-output-[0-9a-f-]{36}\\.(jpg|tif)")))rejected()
        val committedJob=committedCheckpointJob(source)
        val job=if(committedJob!=null) {
            // Verify every lexical segment from job down to stage-6/0.bin is non-symlink and committed.
            val reqStage=input.absoluteFile.parentFile?:rejected()
            val reqGpu=reqStage.parentFile?:rejected()
            val reqCheckpoint=reqGpu.parentFile?:rejected()
            val reqJob=reqCheckpoint.parentFile?:rejected()
            if(reqStage.name!="stage-6" || reqGpu.name!=GPU_CHECKPOINT_DIR || reqCheckpoint.name!="checkpoint")rejected()
            if(Files.isSymbolicLink(reqStage.toPath()) || Files.isSymbolicLink(reqGpu.toPath()) ||
                Files.isSymbolicLink(reqCheckpoint.toPath()) || Files.isSymbolicLink(reqJob.toPath()))rejected()
            if(!Files.isRegularFile(input.toPath(), NOFOLLOW_LINKS))rejected()
            if(!Files.isRegularFile(File(reqGpu,"manifest.json").toPath(), NOFOLLOW_LINKS))rejected()
            if(reqJob.canonicalFile!=committedJob)rejected()
            committedJob
        } else {
            val directJob=source.parentFile?:rejected()
            val requestedJob=input.absoluteFile.parentFile?:rejected()
            if(Files.isSymbolicLink(requestedJob.toPath()))rejected()
            if(!source.name.matches(Regex("film-result-[0-9a-f-]{36}\\.rgb")))rejected()
            directJob
        }
        val id=runCatching{UUID.fromString(job.name).toString()}.getOrNull()
        if(id!=job.name || job.parentFile!=jobs || destination.parentFile!=job)rejected()
        return job
    }
}
