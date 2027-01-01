package dev.filmroom.io

import java.io.File

/** Within one owner of an immutable private file. A restored mtime still
 * changes ctime. Never use a stat as persistent or cross-job identity. */
@ConsistentCopyVisibility
internal data class SourceVersion private constructor(
    val device:Long,val inode:Long,val bytes:Long,
    val modified:java.nio.file.attribute.FileTime,
    val changed:java.nio.file.attribute.FileTime
) {
    companion object {
        // The installer exclusively replaces its marker by rename, where
        // inode is sufficient even on a coarse filesystem. In-place image
        // changes instead require full digest revalidation on such providers.
        fun capture(file:File,atomicReplacementOnly:Boolean=false):SourceVersion? {
            // Android NIO providers can truncate a nanosecond ctime to an
            // exact millisecond. lstat exposes the kernel timespec directly.
            if(android.os.Build.VERSION.SDK_INT>=29)try {
                val stat=android.system.Os.lstat(file.absolutePath)
                if(stat!=null && stat.st_ino!=0L && android.system.OsConstants.S_ISREG(stat.st_mode) &&
                    (atomicReplacementOnly || stat.st_ctim.tv_nsec%1_000_000L!=0L)) {
                    fun time(ts:android.system.StructTimespec)=java.nio.file.attribute.FileTime.from(
                        java.time.Instant.ofEpochSecond(ts.tv_sec,ts.tv_nsec))
                    return SourceVersion(stat.st_dev,stat.st_ino,stat.st_size,time(stat.st_mtim),time(stat.st_ctim))
                }
            } catch(_:Exception) { /* optional Android stat */ }
            return nio(file,atomicReplacementOnly)
        }
        private fun nio(file:File,atomicReplacementOnly:Boolean):SourceVersion? = try {
            val a=java.nio.file.Files.readAttributes(file.toPath(),"unix:dev,ino,size,lastModifiedTime,ctime,isRegularFile",
                java.nio.file.LinkOption.NOFOLLOW_LINKS)
            val ctime=a["ctime"] as java.nio.file.attribute.FileTime
            // Some Android providers only offer seconds or milliseconds.
            // Preserve full content revalidation on coarse/unknown filesystems.
            if(a["isRegularFile"]!=true || a["ino"]==0L || (!atomicReplacementOnly && ctime.toInstant().nano%1_000_000==0))null
            else SourceVersion(a["dev"] as Long,a["ino"] as Long,a["size"] as Long,
                a["lastModifiedTime"] as java.nio.file.attribute.FileTime,ctime)
        } catch(_:Exception) { null }
    }
}
