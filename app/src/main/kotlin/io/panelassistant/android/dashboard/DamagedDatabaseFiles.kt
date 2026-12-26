package io.panelassistant.android.dashboard

import android.util.Log
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.replace
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Ample for a new database with its log; both take well under 2 MiB. */
internal const val NEW_DATABASE_BYTES = 8L * 1024 * 1024

/**
 * Keeps a damaged database, which Android would delete, until its settings are safe.
 *
 * The file becomes `<name>.damaged-<n>`, with its log files beside it. [saveSettings] copies its settings to where a new
 * database is filled from, and the main file then gets `.saved` behind its name. The next start that can read the new
 * database deletes the set, also when it did not give its settings: panels have little storage, and nobody can reach the
 * file without root. For the same reason only the newest set is kept.
 *
 * Only for a start that has no connection to the database yet. One would go on saving into the renamed file.
 *
 * `.moving` behind the main file's new name is the only sign of a move that was interrupted. A log without its main
 * file is no such sign: it can belong to a later database, and would spoil the set it was given to.
 *
 * The running app has connections, so when it meets damage it only leaves a [mark] for the next start.
 */
internal class DamagedDatabaseFiles(
    private val target: File,
    /**
     * False when the file does not give its settings. Throws when the storage refuses the copy. The text is what
     * [mark] was given.
     */
    private val saveSettings: (File, String?) -> Boolean,
    /** Whether the copy that [saveSettings] made last can be read back. */
    private val copyReadable: () -> Boolean,
    /** Puts the whole of the new database on storage. */
    private val checkpoint: (File) -> Boolean,
    /** Deletes what the app can make again, for a disk too full to copy the settings. */
    private val clearCache: () -> Unit = {},
    private val files: DurableFiles = DeviceFiles,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    private val report: (Throwable) -> Unit = {},
) {
    private val directory = checkNotNull(target.absoluteFile.parentFile)
    private val mark = File(directory, "${target.name}.damaged")
    private val name = Regex("^" + Regex.escape("${target.name}.damaged-") + "(\\d{1,9})(.*)$")

    /** One file of a set; [rest] is what follows the number. */
    private class Kept(val file: File, val number: Int, val rest: String)

    /**
     * What this start finds, with a corrupt database out of the way. When the storage refuses a step, that is
     * [report]ed and this start is refused, unless a newer database is already in place: one may only be created once
     * the settings are copied, and once it is certain that no old log can come back beside it. The next start goes on.
     */
    fun observeKeepingDamage(
        observe: () -> DatabaseCompatibilityObservation,
    ): DatabaseCompatibilityObservation {
        val settled = attempt {
            kept().filter { it.rest == MOVING }.forEach(::finish)
            // The check below can pass a file that the running app could not read, so it is not asked.
            if (marked() && exists(target)) setAside()
        }
        attempt(::deleteUnfinishedMark)
        var found = observe()
        val corrupt = (found.primary as? PrimaryDatabaseObservation.Unreadable)?.reportedCorrupt == true
        if (settled && corrupt && attempt(::setAside)) found = observe()
        attempt(::deleteOlderSets)
        if (found.primary == PrimaryDatabaseObservation.Missing) attempt(::makeRoomToCopy)
        if (found.primary == PrimaryDatabaseObservation.Missing && !(settled && attempt { copySettings(); unmark() })) {
            return found.copy(primary = PrimaryDatabaseObservation.Unreadable("a damaged database is not put aside yet"))
        }
        if (found.primary == PrimaryDatabaseObservation.Missing) attempt(::makeRoom)
        if (found.primary is PrimaryDatabaseObservation.Readable) attempt(::retireSet)
        return found
    }

    /** Whether a damaged database is what a start without a database is missing. */
    fun present(): Boolean = newestSet() != null

    /**
     * Makes the next start put the database aside, whatever its own check says of it, and use [settings], which the
     * file may lack. One write for both, so that neither is there without the other.
     */
    fun mark(settings: String) = files.replace(mark, settings.toByteArray())

    /** What the database was last marked with. Throws when a later start may read what this one could not. */
    fun markedSettings(): String? = if (!marked()) null else runCatching { mark.readText() }
        .getOrElse { if (ConfigVault.mayPass(it)) throw it else null }

    fun marked(): Boolean = exists(mark)

    /** Before a new database exists: the mark would put that one aside too. */
    private fun unmark() {
        if (!marked()) return
        remove(mark)
        files.syncDirectory(directory)
    }

    /** A write of the mark that was cut off leaves this, and it holds every setting. */
    private fun deleteUnfinishedMark() {
        val unfinished = File(directory, ".${mark.name}.tmp")
        if (exists(unfinished)) remove(unfinished)
    }

    /** Whether a new database must be filled from the copy that [saveSettings] made. */
    fun settingsCopied(): Boolean = newestSet()?.rest == SAVED

    private fun setAside() {
        val last = kept().maxOfOrNull { it.number } ?: 0
        val moving = File(directory, "${target.name}.damaged-${last + 1}$MOVING")
        rename(target, moving)
        // The log files may only follow a main file that is certain to have moved.
        files.syncDirectory(directory)
        finish(Kept(moving, last + 1, MOVING))
    }

    /** With a main file in place again, the log files beside it are its own, and only the name is left to finish. */
    private fun finish(moving: Kept) {
        val set = File(directory, moving.file.name.removeSuffix(MOVING))
        if (!exists(target)) {
            LOG_SUFFIXES.map { File(target.path + it) to File(set.path + it) }
                .filter { (log, _) -> exists(log) }
                .forEach { (log, beside) -> rename(log, beside) }
        }
        files.syncDirectory(directory)
        rename(moving.file, set)
        files.syncDirectory(directory)
        Log.w(TAG, "kept a damaged database as ${set.name}")
    }

    /**
     * A copy that cannot be read is no copy. The set gets its old name back and this start is refused, so that the next
     * one reads the set again. An emptied set gives nothing then, and that start does with what the copies still hold:
     * a bad place in the flash must not keep the panel off for good.
     */
    private fun copySettings() {
        val set = newestSet() ?: return
        if (set.rest == SAVED) {
            if (copyReadable()) return
            rename(set.file, File(set.file.path.removeSuffix(SAVED)))
            files.syncDirectory(directory)
            throw IOException("the settings copied out of ${set.file.name} cannot be read")
        }
        if (!saveSettings(set.file, markedSettings())) return
        rename(set.file, File(set.file.path + SAVED))
        files.syncDirectory(directory)
        Log.w(TAG, "copied the settings out of ${set.file.name}")
    }

    private fun makeRoomToCopy() {
        if (freeSpace(directory) < NEW_DATABASE_BYTES && newestSet() != null) clearCache()
    }

    /**
     * On a full disk the set holds the space the new database needs, and its settings are on storage already. The main
     * file stays, empty: it still says what a start without a database is missing.
     */
    private fun makeRoom() {
        val saved = newestSet()?.takeIf { it.rest == SAVED } ?: return
        if (freeSpace(directory) >= NEW_DATABASE_BYTES || !copyReadable()) return
        files.writeAndSync(saved.file, ByteArray(0))
        delete(kept().filter { it.number == saved.number && it.rest.startsWith("-") })
        Log.w(TAG, "emptied ${saved.file.name} to make room for a new database")
    }

    /** Whatever an older set held was copied, or found unreadable, before the newer database was created. */
    private fun deleteOlderSets() {
        val all = kept()
        if (all.any { it.rest == MOVING }) return
        val newest = all.maxOfOrNull { it.number }
        delete(all.filter { it.number != newest })
    }

    /**
     * From here on the new database holds newer settings than the set, which has no use left. A set that was never read,
     * because an older version of the app created the database, goes too: its settings would replace newer ones.
     */
    private fun retireSet() {
        val set = newestSet() ?: return
        if (!checkpoint(target)) return
        files.syncDirectory(directory)
        delete(kept().filter { it.number == set.number })
    }

    /** The main file goes last: it is what tells the next start to finish an interrupted deletion. */
    private fun delete(unused: List<Kept>) = unused.sortedBy { !it.rest.startsWith("-") }.forEach {
        remove(it.file)
        Log.w(TAG, "deleted ${it.file.name}")
    }

    private fun remove(file: File) {
        if (!files.delete(file)) throw IOException("could not delete ${file.name}")
    }

    /** The set a missing database went to; none once a new database was read. */
    private fun newestSet(): Kept? = kept().filter { it.rest.isEmpty() || it.rest == SAVED }.maxByOrNull { it.number }

    private fun kept(): List<Kept> {
        if (!exists(directory)) return emptyList()
        return (directory.listFiles() ?: throw IOException("cannot list the databases")).mapNotNull { file ->
            name.matchEntire(file.name)?.destructured?.let { (number, rest) -> Kept(file, number.toInt(), rest) }
        }
    }

    private fun rename(from: File, to: File) {
        if (exists(to) || !files.atomicRename(from, to)) throw IOException("could not rename ${from.name} to ${to.name}")
    }

    private fun exists(file: File) = !Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun attempt(step: () -> Unit): Boolean = runCatching(step).onFailure(report).isSuccess

    private companion object {
        const val TAG = "DamagedDatabaseFiles"
        const val MOVING = ".moving"
        const val SAVED = ".saved"
        val LOG_SUFFIXES = listOf("-wal", "-shm", "-journal")
    }
}
