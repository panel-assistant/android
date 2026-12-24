package io.panelassistant.android.dashboard

import io.panelassistant.android.testsupport.PowerCut
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A start that finds a corrupt database keeps every byte of it, and hands its log files to no other database. */
class DamagedDatabaseFilesTest {
    private val directory = scratchDirectory("damaged-database").toFile()

    @After fun clean() {
        directory.deleteRecursively()
    }

    @Test fun `a corrupt database is kept with its log files and the start finds none`() {
        lay(DAMAGED)
        assertEquals(PrimaryDatabaseObservation.Missing, start(directory).primary)
        assertEquals(keptAs(1), contents(directory))
    }

    @Test fun `a power cut at any step loses nothing and the next start finishes the move`() {
        PowerCut(prepare = { lay(DAMAGED, it) }) { root, files -> start(root, files) }.afterEveryStep { next ->
            assertEquals(PrimaryDatabaseObservation.Missing, start(next.root).primary)
            assertEquals(keptAs(1), contents(next.root))
        }
    }

    /** A new database could be created as soon as a start finds none, so no old log may come back after that. */
    @Test fun `a refused step loses nothing and that start is refused until the move is certain`() {
        val unfinished = DAMAGED.mapKeys { (name, _) -> if (name == NAME) "$NAME.damaged-1.moving" else name }
        for (found in listOf(DAMAGED, unfinished)) {
            PowerCut(prepare = { lay(found, it) }) { root, files -> start(root, files) }.whenEveryStepIsRefused { next ->
                assertEquals(DAMAGED.values.sorted(), contents(next.root).values.sorted())
                if (next.returned?.getOrThrow()?.primary == PrimaryDatabaseObservation.Missing) {
                    assertTrue(contents(next.root).keys.none { it == NAME || it.startsWith("$NAME-") })
                }
                assertEquals(PrimaryDatabaseObservation.Missing, start(next.root).primary)
                assertEquals(keptAs(1), contents(next.root))
            }
        }
    }

    /** Storage may reorder changes that were not synced, which the power cuts above do not show. */
    @Test fun `each part of the move is on storage before the next one starts`() {
        val order = PowerCut(prepare = { lay(DAMAGED, it) }) { root, files -> start(root, files) }.steps()
            .map { if (it.startsWith("Rename")) it.substringAfter("to=").removeSuffix(")") else "sync" }
        val logs = order.filter { it.startsWith("$NAME.damaged-1-") }
        assertEquals(3, logs.size)
        assertEquals(listOf("$NAME.damaged-1.moving", "sync") + logs + listOf("sync", "$NAME.damaged-1", "sync"), order)
    }

    @Test fun `a second damaged database gets the next number and the first set is unchanged`() {
        lay(keptAs(1) + DAMAGED.mapValues { (_, content) -> content.replace("old", "second") })
        start(directory)
        assertEquals(
            keptAs(1) + keptAs(2).mapValues { (_, content) -> content.replace("old", "second") }, contents(directory),
        )
    }

    /** Without its own marker a finished set is closed: the log below belongs to a later database. */
    @Test fun `a log without its database is refused and is not given to an older set`() {
        val files = mapOf("$NAME.damaged-1" to "corrupt old database", "$NAME-wal" to "a later log")
        lay(files)
        assertTrue(start(directory).primary is PrimaryDatabaseObservation.Unreadable)
        assertEquals(files, contents(directory))
    }

    /** An older version of the app can create a database while a move is unfinished. */
    @Test fun `a new database keeps its own log when an unfinished move is completed`() {
        lay(mapOf("$NAME.damaged-1.moving" to "corrupt old database", NAME to "healthy", "$NAME-wal" to "its log"))
        assertEquals(PrimaryDatabaseObservation.Readable(14), start(directory).primary)
        assertEquals(
            mapOf("$NAME.damaged-1" to "corrupt old database", NAME to "healthy", "$NAME-wal" to "its log"),
            contents(directory),
        )
    }

    /** Two unfinished moves at once could not tell whose log files are left. */
    @Test fun `no second move begins while an earlier one cannot be finished`() {
        val files = mapOf("$NAME.damaged-1.moving" to "corrupt old database") +
            DAMAGED.mapValues { (_, content) -> content.replace("old", "second") }
        lay(files)
        val stuck = object : DurableFiles by DeviceFiles {
            override fun atomicRename(source: File, target: File) =
                source.name != "$NAME.damaged-1.moving" && DeviceFiles.atomicRename(source, target)
        }
        val reported = mutableListOf<Throwable>()
        assertTrue(start(directory, stuck, reported::add).primary is PrimaryDatabaseObservation.Unreadable)
        assertEquals(files, contents(directory))
        assertEquals(1, reported.size)
    }

    @Test fun `damage that Android would not delete is left where it is`() {
        lay(mapOf(NAME to "unreadable", "$NAME-wal" to "its log"))
        assertTrue(start(directory).primary is PrimaryDatabaseObservation.Unreadable)
        assertEquals(mapOf(NAME to "unreadable", "$NAME-wal" to "its log"), contents(directory))
    }

    private fun start(
        root: File,
        files: DurableFiles = DeviceFiles,
        report: (Throwable) -> Unit = {},
    ): DatabaseCompatibilityObservation {
        val target = File(root, NAME)
        return DamagedDatabaseFiles(target, files, report).observeKeepingDamage {
            observeDatabaseCompatibility(target) { file ->
                val content = file.readText()
                DatabaseFileInspection(14, content == "healthy", reportedCorrupt = content.startsWith("corrupt"))
            }
        }
    }

    private fun lay(files: Map<String, String>, root: File = directory) =
        files.forEach { (name, content) -> File(root, name).writeText(content) }

    private fun contents(root: File) = checkNotNull(root.listFiles()).associate { it.name to it.readText() }

    private companion object {
        const val NAME = "ha-paneld.db"
        val DAMAGED = mapOf(
            NAME to "corrupt old database",
            "$NAME-wal" to "old log",
            "$NAME-shm" to "old index",
            "$NAME-journal" to "old journal",
        )
        fun keptAs(number: Int) = DAMAGED.mapKeys { (name, _) -> name.replace(NAME, "$NAME.damaged-$number") }
    }
}
