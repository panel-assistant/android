package io.panelassistant.android.dashboard

import android.util.Log
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Keeps a database that SQLite reports as corrupt, where Android would delete it: the file becomes
 * `<name>.damaged-<n>`, with its log files beside it. Nothing here deletes or replaces a file, and no kept set is ever
 * removed by the app.
 *
 * Only for a start that has no connection to the database yet. One would go on saving into the renamed file.
 *
 * `.moving` behind the main file's new name is the only sign of a move that was interrupted. A log without its main
 * file is no such sign: it can belong to a later database, and would spoil the set it was given to.
 */
internal class DamagedDatabaseFiles(
    private val target: File,
    private val files: DurableFiles = DeviceFiles,
    private val report: (Throwable) -> Unit = {},
) {
    private val directory = checkNotNull(target.absoluteFile.parentFile)
    private val kept = Regex("^" + Regex.escape("${target.name}.damaged-") + "(\\d+)(.*)$")

    /**
     * What this start finds, with a corrupt database out of the way. When the storage refuses a step, that is
     * [report]ed and this start is refused, unless a newer database is already in place: one may only be created once
     * it is certain that no old log can come back beside it. The next start finishes the move.
     */
    fun observeKeepingDamage(
        observe: () -> DatabaseCompatibilityObservation,
    ): DatabaseCompatibilityObservation {
        val settled = attempt { entries().filter { it.name.endsWith(MOVING) && kept.matches(it.name) }.forEach(::finish) }
        val found = observe()
        val corrupt = (found.primary as? PrimaryDatabaseObservation.Unreadable)?.reportedCorrupt == true
        return when {
            !settled && found.primary == PrimaryDatabaseObservation.Missing ->
                found.copy(primary = PrimaryDatabaseObservation.Unreadable("a damaged database is not put aside yet"))
            settled && corrupt && attempt(::setAside) -> observe()
            else -> found
        }
    }

    private fun setAside() {
        val last = entries().mapNotNull { kept.matchEntire(it.name)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 0
        val moving = File(directory, "${target.name}.damaged-${last + 1}$MOVING")
        rename(target, moving)
        // The log files may only follow a main file that is certain to have moved.
        files.syncDirectory(directory)
        finish(moving)
    }

    /** With a main file in place again, the log files beside it are its own, and only the name is left to finish. */
    private fun finish(moving: File) {
        val set = File(directory, moving.name.removeSuffix(MOVING))
        if (!exists(target)) {
            LOG_SUFFIXES.map { File(target.path + it) to File(set.path + it) }
                .filter { (log, _) -> exists(log) }
                .forEach { (log, beside) -> rename(log, beside) }
        }
        files.syncDirectory(directory)
        rename(moving, set)
        files.syncDirectory(directory)
        Log.w("DamagedDatabaseFiles", "kept a damaged database as ${set.name}")
    }

    private fun rename(from: File, to: File) {
        if (exists(to) || !files.atomicRename(from, to)) throw IOException("could not rename ${from.name} to ${to.name}")
    }

    private fun entries(): List<File> = directory.listFiles()?.toList() ?: throw IOException("cannot list the databases")

    private fun exists(file: File) = !Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun attempt(step: () -> Unit): Boolean = runCatching(step).onFailure(report).isSuccess

    private companion object {
        const val MOVING = ".moving"
        val LOG_SUFFIXES = listOf("-wal", "-shm", "-journal")
    }
}
