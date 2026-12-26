package io.panelassistant.android.dashboard

import io.panelassistant.android.testsupport.PowerCut
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.replace
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A start that finds a corrupt database keeps it until its settings are copied, hands its log files to no other
 * database, and leaves at most one set behind. `VAULT` stands for the place a new database is filled from.
 */
class DamagedDatabaseFilesTest {
    private val directory = scratchDirectory("damaged-database").toFile()

    @After fun clean() {
        directory.deleteRecursively()
    }

    @Test fun `a corrupt database gives its settings and is kept with its log files until a new one can be read`() {
        lay(DAMAGED)
        assertEquals(PrimaryDatabaseObservation.Missing, start(directory).primary)
        assertEquals(keptAs(1, ".saved") + VAULTED, contents(directory))

        lay(NEW)
        assertEquals(PrimaryDatabaseObservation.Readable(14), start(directory).primary)
        assertEquals(NEW + VAULTED, contents(directory))
    }

    @Test fun `a power cut at any step loses nothing and the next start finishes`() {
        PowerCut(prepare = { lay(DAMAGED, it) }) { root, files -> start(root, files) }.afterEveryStep { next ->
            assertEquals(PrimaryDatabaseObservation.Missing, start(next.root).primary)
            assertEquals(keptAs(1, ".saved") + VAULTED, contents(next.root))
        }
    }

    /** A new database could be created as soon as a start finds none: with older settings, or beside an old log. */
    @Test fun `a refused step loses nothing and that start is refused until the settings are copied`() {
        val unfinished = DAMAGED.mapKeys { (name, _) -> if (name == NAME) "$NAME.damaged-1.moving" else name }
        for (found in listOf(DAMAGED, unfinished, keptAs(1))) {
            PowerCut(prepare = { lay(found, it) }) { root, files -> start(root, files) }.whenEveryStepIsRefused { next ->
                val left = contents(next.root)
                assertEquals(DAMAGED.values.sorted(), left.filterKeys { it.startsWith(NAME) }.values.sorted())
                if (next.returned?.getOrThrow()?.primary == PrimaryDatabaseObservation.Missing) {
                    assertTrue(left.keys.none { it == NAME || it.startsWith("$NAME-") })
                    assertEquals(VAULTED.values.single(), left[VAULT])
                }
                assertEquals(PrimaryDatabaseObservation.Missing, start(next.root).primary)
                assertEquals(keptAs(1, ".saved") + VAULTED, contents(next.root))
            }
        }
    }

    /** Storage may reorder changes that were not synced, which the power cuts above do not show. */
    @Test fun `each part of the move is on storage before the next one starts`() {
        val order = PowerCut(prepare = { lay(DAMAGED, it) }) { root, files -> start(root, files) }.steps()
            .filter { it.startsWith("Rename") || it.startsWith("SyncDirectory") }
            .map { if (it.startsWith("Rename")) it.substringAfter("to=").removeSuffix(")") else "sync" }
        val logs = order.filter { it.startsWith("$NAME.damaged-1-") }
        assertEquals(3, logs.size)
        assertEquals(
            listOf("$NAME.damaged-1.moving", "sync") + logs +
                listOf("sync", "$NAME.damaged-1", "sync", VAULT, "sync", "$NAME.damaged-1.saved", "sync"),
            order,
        )
    }

    @Test fun `a second damaged database replaces the first set`() {
        for (older in listOf("", ".saved")) {
            lay(keptAs(1, older) + second(DAMAGED))
            start(directory)
            assertEquals(second(keptAs(2, ".saved") + VAULTED), contents(directory))
            clean()
            directory.mkdirs()
        }
    }

    /** The older set may be the only one that still holds settings, until the newer one is certain to be kept. */
    @Test fun `the first set stays while the second cannot be put aside`() {
        lay(keptAs(1) + second(DAMAGED))
        val stuck = object : DurableFiles by DeviceFiles {
            override fun atomicRename(source: File, target: File) =
                target.name != "$NAME.damaged-2" && DeviceFiles.atomicRename(source, target)
        }
        assertTrue(start(directory, stuck).primary is PrimaryDatabaseObservation.Unreadable)
        assertEquals(keptAs(1), contents(directory).filterKeys { "damaged-1" in it })
    }

    @Test fun `a set that does not give its settings stays only until a new database works`() {
        val unusable = DAMAGED + (NAME to "corrupt unusable")
        lay(unusable)
        repeat(2) {
            assertEquals(PrimaryDatabaseObservation.Missing, start(directory).primary)
            assertEquals(keptAs(1) + ("$NAME.damaged-1" to "corrupt unusable"), contents(directory))
        }
        lay(NEW)
        start(directory)
        assertEquals(NEW, contents(directory))
    }

    @Test fun `a set is not deleted before the new database is on storage`() {
        lay(keptAs(1, ".saved") + NEW)
        start(directory, checkpoint = { false })
        assertEquals(keptAs(1, ".saved") + NEW, contents(directory))
    }

    @Test fun `on a full disk a set gives its space to the new database once its settings are copied`() {
        lay(DAMAGED)
        val emptied = mapOf("$NAME.damaged-1.saved" to "") + VAULTED
        assertEquals(PrimaryDatabaseObservation.Missing, start(directory, freeSpace = { 0 }).primary)
        assertEquals(emptied, contents(directory))
        assertEquals(PrimaryDatabaseObservation.Missing, start(directory, freeSpace = { 0 }).primary)
        assertEquals(emptied, contents(directory))

        PowerCut(prepare = { lay(DAMAGED, it) }) { root, files -> start(root, files, freeSpace = { 0 }) }.afterEveryStep { next ->
            val left = contents(next.root)
            assertTrue(DAMAGED.values.all { it in left.values } || left[VAULT] == VAULTED.values.single())
            start(next.root, freeSpace = { 0 })
            assertEquals(emptied, contents(next.root))
        }
    }

    @Test fun `a copy that cannot be read is made again, and no new database is created without it`() {
        lay(keptAs(1, ".saved"))
        assertTrue(start(directory, copyReadable = { false }).primary is PrimaryDatabaseObservation.Unreadable)
        assertEquals(keptAs(1), contents(directory))
        assertEquals(PrimaryDatabaseObservation.Missing, start(directory).primary)
        assertEquals(keptAs(1, ".saved") + VAULTED, contents(directory))
    }

    /** The emptied set has nothing left to copy, so waiting for a bad place in the flash would never end. */
    @Test fun `a copy that stays unreadable refuses one start after its set was emptied, not every start`() {
        lay(mapOf("$NAME.damaged-1.saved" to "unusable"))
        assertTrue(start(directory, copyReadable = { false }).primary is PrimaryDatabaseObservation.Unreadable)
        repeat(2) { assertEquals(PrimaryDatabaseObservation.Missing, start(directory, copyReadable = { false }).primary) }
    }

    @Test fun `on a full disk a set keeps its bytes while the copy cannot be read`() {
        lay(DAMAGED)
        start(directory, freeSpace = { 0 }, copyReadable = { false })
        assertEquals(keptAs(1, ".saved") + VAULTED, contents(directory))
    }

    @Test fun `on a full disk the cache makes room for the copy, and only then`() {
        var cached = true
        val refusesWhenFull = object : DurableFiles by DeviceFiles {
            override fun writeAndSync(file: File, bytes: ByteArray) {
                if (cached && bytes.isNotEmpty()) throw IOException("no space left")
                DeviceFiles.writeAndSync(file, bytes)
            }
        }
        lay(DAMAGED)
        assertTrue(start(directory, refusesWhenFull, clearCache = { cached = false }).primary is PrimaryDatabaseObservation.Unreadable)
        assertTrue("there is room elsewhere", cached)
        assertEquals(
            PrimaryDatabaseObservation.Missing,
            start(directory, refusesWhenFull, freeSpace = { 0 }, clearCache = { cached = false }).primary,
        )
        assertEquals(mapOf("$NAME.damaged-1.saved" to "") + VAULTED, contents(directory))

        clean()
        directory.mkdirs()
        cached = true
        start(directory, freeSpace = { 0 }, clearCache = { cached = false })
        assertTrue("nothing is damaged", cached)
    }

    /** The new database's own name may not be on storage yet, and the set is the only other copy. */
    @Test fun `the new database is certain to stay before the set is deleted`() {
        val order = PowerCut(prepare = { lay(keptAs(1, ".saved") + NEW, it) }) { root, files -> start(root, files) }.steps()
        assertTrue("$order", order.first().startsWith("SyncDirectory"))
    }

    @Test fun `a set whose settings were not copied keeps its bytes on a full disk`() {
        val unusable = DAMAGED + (NAME to "corrupt unusable")
        lay(unusable)
        start(directory, freeSpace = { 0 })
        assertEquals(unusable.values.sorted(), contents(directory).values.sorted())
    }

    @Test fun `a power cut or a refused step while a set is deleted leaves the rest to the next start`() {
        val writer = PowerCut(prepare = { lay(keptAs(1, ".saved") + NEW, it) }) { root, files -> start(root, files) }
        val finishes = { root: File ->
            assertEquals(PrimaryDatabaseObservation.Readable(14), start(root).primary)
            assertEquals(NEW, contents(root))
        }
        writer.afterEveryStep { finishes(it.root) }
        writer.whenEveryStepIsRefused {
            assertEquals(PrimaryDatabaseObservation.Readable(14), it.returned?.getOrThrow()?.primary)
            finishes(it.root)
        }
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
        lay(mapOf("$NAME.damaged-1.moving" to "corrupt old database") + NEW)
        assertEquals(PrimaryDatabaseObservation.Readable(14), start(directory).primary)
        assertEquals(NEW, contents(directory))
    }

    /** Two unfinished moves at once could not tell whose log files are left. */
    @Test fun `no second move begins while an earlier one cannot be finished`() {
        val files = mapOf("$NAME.damaged-1.moving" to "corrupt old database") + second(DAMAGED)
        lay(files)
        val stuck = object : DurableFiles by DeviceFiles {
            override fun atomicRename(source: File, target: File) =
                source.name != "$NAME.damaged-1.moving" && DeviceFiles.atomicRename(source, target)
        }
        val reported = mutableListOf<Throwable>()
        assertTrue(start(directory, stuck, report = reported::add).primary is PrimaryDatabaseObservation.Unreadable)
        assertEquals(files, contents(directory))
        assertEquals(1, reported.size)
    }

    /** The running app met damage that the check does not see, so a start that asked the check would open it again. */
    @Test fun `a marked database is put aside even when the check passes it`() {
        PowerCut(prepare = { lay(MARKED, it) }) { root, files -> start(root, files) }.afterEveryStep { next ->
            assertEquals(PrimaryDatabaseObservation.Missing, start(next.root).primary)
            assertEquals(MARKED_AND_SAVED, contents(next.root))
        }
    }

    /** A mark that stayed would put the new database aside at the start after it. */
    @Test fun `no new database is created while the mark is there`() {
        PowerCut(prepare = { lay(MARKED, it) }) { root, files -> start(root, files) }.whenEveryStepIsRefused { next ->
            if (next.returned?.getOrThrow()?.primary == PrimaryDatabaseObservation.Missing) {
                assertTrue(MARK !in contents(next.root))
            }
            assertEquals(PrimaryDatabaseObservation.Missing, start(next.root).primary)
            assertEquals(MARKED_AND_SAVED, contents(next.root))
        }
    }

    @Test fun `what a cut off write of the mark leaves is deleted`() {
        lay(NEW + (".$MARK.tmp" to "every setting"))
        assertEquals(PrimaryDatabaseObservation.Readable(14), start(directory).primary)
        assertEquals(NEW, contents(directory))
    }

    @Test fun `a file that cannot be checked at all is left where it is`() {
        lay(mapOf(NAME to "unreadable", "$NAME-wal" to "its log"))
        assertTrue(start(directory).primary is PrimaryDatabaseObservation.Unreadable)
        assertEquals(mapOf(NAME to "unreadable", "$NAME-wal" to "its log"), contents(directory))
    }

    private fun start(
        root: File,
        files: DurableFiles = DeviceFiles,
        checkpoint: (File) -> Boolean = { true },
        freeSpace: (File) -> Long = { Long.MAX_VALUE },
        clearCache: () -> Unit = {},
        copyReadable: () -> Boolean = { true },
        report: (Throwable) -> Unit = {},
    ): DatabaseCompatibilityObservation {
        val target = File(root, NAME)
        val saveSettings = { damaged: File, memory: String? ->
            val content = damaged.readText()
            if ("unusable" !in content) files.replace(File(root, VAULT), ("settings of $content" + memory?.let { " and memory of $it" }.orEmpty()).toByteArray())
            "unusable" !in content
        }
        return DamagedDatabaseFiles(target, saveSettings, copyReadable, checkpoint, clearCache, files, freeSpace, report).observeKeepingDamage {
            observeDatabaseCompatibility(target) { file ->
                val content = file.readText()
                DatabaseFileInspection(14, integrityValid = content == "healthy").takeIf { content != "unreadable" }
            }
        }
    }

    private fun lay(files: Map<String, String>, root: File = directory) =
        files.forEach { (name, content) -> File(root, name).writeText(content) }

    private fun contents(root: File) = checkNotNull(root.listFiles()).associate { it.name to it.readText() }

    private companion object {
        const val NAME = "ha-paneld.db"
        const val VAULT = "vault"
        val DAMAGED = mapOf(
            NAME to "corrupt old database",
            "$NAME-wal" to "old log",
            "$NAME-shm" to "old index",
            "$NAME-journal" to "old journal",
        )
        val VAULTED = mapOf(VAULT to "settings of corrupt old database")
        const val MARK = "$NAME.damaged"
        val MARKED = mapOf(NAME to "healthy", "$NAME-wal" to "its log", MARK to "123")
        val MARKED_AND_SAVED =
            mapOf("$NAME.damaged-1.saved" to "healthy", "$NAME.damaged-1-wal" to "its log", VAULT to "settings of healthy and memory of 123")
        val NEW = mapOf(NAME to "healthy", "$NAME-wal" to "its log")
        fun keptAs(number: Int, rest: String = "") = DAMAGED.mapKeys { (name, _) ->
            if (name == NAME) "$NAME.damaged-$number$rest" else name.replace(NAME, "$NAME.damaged-$number")
        }
        fun second(files: Map<String, String>) = files.mapValues { (_, content) -> content.replace("old", "second") }
    }
}
