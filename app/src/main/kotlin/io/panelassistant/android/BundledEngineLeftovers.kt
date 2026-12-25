package io.panelassistant.android

import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Removes what a build with the bundled engine left on a panel that now runs a build without it: over
 * 100 MB, with a copy of the Home Assistant sign-in, that nothing here reads. The engine names its cache
 * folder after its profile and both sit beside other writers' files, so only a folder that a profile
 * names is taken, and before the profile: a run that is cut short still finds it the next time.
 */
internal fun removeBundledEngineLeftovers(filesDir: File, cacheDir: File) {
    val engine = File(filesDir, "mozilla")
    val config = File(filesDir, "geckoview-config.yaml")
    if (!engine.exists() && !config.exists()) return
    val caches = engine.listFiles().orEmpty()
        .filter { it.name.endsWith(".default") }
        .map { File(cacheDir, it.name) }
    (caches + engine + config).forEach(::deleteTree)
}

/** Deletes [top] and all it holds; a link is removed, never followed. Throws when something stays. */
private fun deleteTree(top: File) {
    if (!Files.exists(top.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(top.toPath(), object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(directory: Path, error: java.io.IOException?): FileVisitResult {
            error?.let { throw it }
            Files.delete(directory)
            return FileVisitResult.CONTINUE
        }
    })
}
