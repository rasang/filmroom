package dev.filmroom.lifecycle

import dev.filmroom.io.RawDevelopmentCache
import dev.filmroom.io.SessionOriginals
import dev.filmroom.diagnostics.SessionRecoveryInfo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes

/** Invoked once by Application.onCreate, before any editor worker in this process. */
object PrivateWorkRecovery {
    data class Report(val removed:Int,val failed:Int) {
        internal var categories: SessionRecoveryInfo? = null
    }
    private val uuid="[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    private val spoolPatterns=listOf(
        Regex("codec-output-$uuid\\.(?:jpg|tif)"),
        Regex("original-input-$uuid\\.rgb"),
        Regex("film-result-$uuid\\.rgb"),
        Regex("film-input-[A-Za-z0-9]+\\.rgb(?:\\.output)?"),
        Regex("original-spool-[A-Za-z0-9]+\\.part"),
    )
    private val nativeScratchPattern=Regex("film-native-v5-[0-9]{1,20}-[0-9]{1,39}-[0-9]{1,20}")
    private val rawPattern=Regex("(?:raw|heic)-source-$uuid\\.rgb")
    private val rawPolicyPattern=Regex("raw-source-$uuid\\.rgb"+Regex.escape(RawDevelopmentCache.SUFFIX))
    private val heicPrimaryPattern=Regex("heic-primary-[A-Za-z0-9]+\\.heic")
    private val sourcePattern=Regex("source-[A-Za-z0-9]+\\.image")
    private const val IMPRINT_SUFFIX=".imprint-time"
    private val imprintPattern=Regex(sourcePattern.pattern+Regex.escape(IMPRINT_SUFFIX))
    fun recover(cacheDir:File,filesDir:File,retainedSourceKey:String?,retainedRawKey:String?=null):Report =
        recover(cacheDir,filesDir,setOfNotNull(retainedSourceKey),setOfNotNull(retainedRawKey))

    internal fun recover(cacheDir:File,filesDir:File,retainedSourceKeys:Set<String>,retainedRawKeys:Set<String>,noBackupDir:File?=null):Report {
        if(Files.isSymbolicLink(cacheDir.toPath()) || Files.isSymbolicLink(filesDir.toPath()))return Report(0,1)
        var removed=0;var failed=0
        var originals=0;var spools=0;var descriptors=0;var exportFiles=0
        fun deleteKnown(file:File,parent:File) {
            // Unlink owned links themselves, never inspect or delete their targets.
            val path=file.toPath()
            if(file.parentFile?.canonicalFile!=parent.canonicalFile ||
                !(Files.isRegularFile(path,NOFOLLOW_LINKS) || Files.isSymbolicLink(path)))return
            if (file.delete()) {
                removed++
                when {
                    sourcePattern.matches(file.name) -> originals++
                    rawPolicyPattern.matches(file.name) || imprintPattern.matches(file.name) -> descriptors++
                    rawPattern.matches(file.name) || spoolPatterns.any { it.matches(file.name) } -> spools++
                }
            } else failed++
        }
        fun deleteNativeScratch(root:File) {
            if(root.parentFile?.canonicalFile!=cacheDir.canonicalFile)return
            // walkFileTree does not follow symbolic links unless explicitly requested.
            // Even a root link is unlinked itself; no target is opened or traversed.
            try {
                Files.walkFileTree(root.toPath(),object:SimpleFileVisitor<Path>() {
                    override fun visitFile(path:Path,attrs:BasicFileAttributes):FileVisitResult {
                        try {Files.delete(path);removed++} catch(_:IOException){failed++}
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFileFailed(path:Path,error:IOException):FileVisitResult {failed++;return FileVisitResult.CONTINUE}
                    override fun postVisitDirectory(path:Path,error:IOException?):FileVisitResult {
                        if(error!=null)failed++
                        try {Files.delete(path);removed++} catch(_:IOException){failed++}
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch(_:IOException) {failed++}
        }
        val cacheEntries=cacheDir.listFiles()
        if(cacheEntries==null)failed++
        cacheEntries?.forEach {file->
            if(spoolPatterns.any{it.matches(file.name)})deleteKnown(file,cacheDir)
            else if(nativeScratchPattern.matches(file.name))deleteNativeScratch(file)
        }
        val sources=File(cacheDir,"photo-sources")
        if(Files.isSymbolicLink(sources.toPath())) {
            // Do not let subsequent session reopening traverse a redirected source root.
            failed++
        } else if(Files.isDirectory(sources.toPath(),NOFOLLOW_LINKS)) {
            val sourceEntries=sources.listFiles()
            if(sourceEntries==null)failed++
            // Compare owned basenames only. Never construct a path from session data.
            // A sidecar survives only alongside its retained regular-file owner.
            val retained=hashSetOf<String>()
            sourceEntries?.forEach { file ->
                val name=file.name
                val suffix=when {
                    name in retainedSourceKeys && sourcePattern.matches(name) -> IMPRINT_SUFFIX
                    name in retainedRawKeys && rawPattern.matches(name) -> RawDevelopmentCache.SUFFIX
                    else -> return@forEach
                }
                if(Files.isRegularFile(file.toPath(),NOFOLLOW_LINKS)) {
                    retained.add(name)
                    retained.add(name+suffix)
                }
            }
            sourceEntries?.forEach { file ->
                val name=file.name
                if(name in retained && !Files.isSymbolicLink(file.toPath()))return@forEach
                if(sourcePattern.matches(name) || imprintPattern.matches(name) || rawPattern.matches(name) ||
                    rawPolicyPattern.matches(name) || heicPrimaryPattern.matches(name) ||
                    SessionOriginals.temporaryName.matches(name))deleteKnown(file,sources)
            }
        }
        // No Backup contains only immutable compressed originals and interrupted copies.
        // Never traverse links, derive names from a URI, or touch unrelated app files.
        if (noBackupDir != null) {
            val originalsDir = File(noBackupDir, SessionOriginals.DIRECTORY)
            if (Files.isSymbolicLink(noBackupDir.toPath()) || Files.isSymbolicLink(originalsDir.toPath())) {
                failed++
            } else if (SessionOriginals.trustedDirectory(originalsDir)) {
                val files = originalsDir.listFiles()
                if (files == null) failed++
                files?.forEach { file ->
                    if (file.name in retainedSourceKeys && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return@forEach
                    if (sourcePattern.matches(file.name) || SessionOriginals.temporaryName.matches(file.name))
                        deleteKnown(file, originalsDir)
                }
            }
        }
        val exportTrash=File(File(filesDir,"export-jobs"),".cleanup-trash")
        val exportJobsDir=File(filesDir,"export-jobs")
        if(Files.isDirectory(exportJobsDir.toPath(),NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(exportTrash.toPath()) &&
            Files.isDirectory(exportTrash.toPath(),NOFOLLOW_LINKS) &&
            exportTrash.parentFile?.canonicalFile==exportJobsDir.canonicalFile) {
            try {
                Files.walkFileTree(exportTrash.toPath(),object:SimpleFileVisitor<Path>() {
                    override fun visitFile(path:Path,attrs:BasicFileAttributes):FileVisitResult {
                        try {Files.delete(path);removed++;exportFiles++} catch(_:IOException){failed++}
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFileFailed(path:Path,error:IOException):FileVisitResult {failed++;return FileVisitResult.CONTINUE}
                    override fun postVisitDirectory(path:Path,error:IOException?):FileVisitResult {
                        if(error!=null)failed++
                        try {Files.delete(path);removed++} catch(_:IOException){failed++}
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch(_:IOException) {failed++}
        }
        val data=File(filesDir,"engine-data")
        if(Files.isDirectory(data.toPath(),NOFOLLOW_LINKS)) data.walkTopDown().maxDepth(4).onFail{_,_->failed++}.onEnter{Files.isDirectory(it.toPath(),NOFOLLOW_LINKS)&&it.canonicalFile.toPath().startsWith(data.canonicalFile.toPath())}.forEach {file->
            if(file.isFile&&file.name.matches(Regex("asset-[A-Za-z0-9]+\\.tmp")))deleteKnown(file,file.parentFile!!)
        }
        return Report(removed,failed).also {
            it.categories = SessionRecoveryInfo(originalsRemoved = originals, spoolsRemoved = spools,
                recordsRemoved = descriptors, exportRemoved = exportFiles)
        }
    }
}
