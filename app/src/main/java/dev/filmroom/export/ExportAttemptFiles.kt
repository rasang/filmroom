package dev.filmroom.export

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Only called by the exclusive queue worker, before checking free space on retry. */
internal object ExportAttemptFiles {
    private const val ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val result = Regex("""film-result-$ID\.(?:rgb(?:\.part)?|gpu-film-log-[0-9]+-[0-9]+-[0-9]+\.rgb)""")
    private val encoded = Regex("""(?:(?:codec-output|codec-reused)-$ID\.(?:jpg|tif|png)|hdr-gain-$ID\.jpg)""")
    private val stale = setOf("prepared-input.part", "pre-imaging-input.rgb", "pre-imaging-input.rgb.part",
        "clean-encode.part", "border-output.rgb", "border-output.rgb.part")
    private val legacyRestore = Regex("""\.gpu-restore-[0-9]+-[0-9]+""")

    private fun removeRegular(path: Path) {
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) Files.deleteIfExists(path)
    }

    fun clear(job: File) {
        val root = job.toPath()
        check(Files.isDirectory(root, NOFOLLOW_LINKS))
        for (child in job.listFiles().orEmpty()) {
            val path = child.toPath()
            if (result.matches(child.name) || encoded.matches(child.name) || child.name in stale) removeRegular(path)
            if (legacyRestore.matches(child.name) && Files.isDirectory(path, NOFOLLOW_LINKS)) {
                removeRegular(path.resolve("output"))
                child.delete() // Only removes an empty directory.
            }
        }
        // A killed writer leaves either an extra hard link to the RGB file
        // or a partial copy. No committed stage refers to this scratch name.
        val checkpoints = root.resolve("checkpoint")
        if (!Files.isDirectory(checkpoints, NOFOLLOW_LINKS)) return
        for (version in 7..10) {
            val gpu = checkpoints.resolve("gpu-v41-approx-filmlog-ae-v$version")
            if (!Files.isDirectory(gpu, NOFOLLOW_LINKS)) continue
            removeRegular(gpu.resolve("staging-output.tmp"))
            // The plane moves from staging to pending to stage-6 before
            // manifest publication. Never discard a possibly committed plane.
            val pending = gpu.resolve("pending")
            if (Files.isDirectory(pending, NOFOLLOW_LINKS)) removeRegular(pending.resolve("0.bin"))
            val stage = gpu.resolve("stage-6")
            if (Files.notExists(gpu.resolve("manifest.json"), NOFOLLOW_LINKS) &&
                Files.isDirectory(stage, NOFOLLOW_LINKS)) removeRegular(stage.resolve("0.bin"))
        }
    }
}
