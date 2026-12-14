package io.panelassistant.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

class GuardDbTerminalRetirementTest {
    @get:Rule val temporary = TemporaryFolder()

    private val intent = GuardDbTerminalRetirement(
        state = GuardDbTerminalRetirementState.INTENT,
        session = "1".repeat(64),
        finalGeneration = 20L,
        bootNonce = "2".repeat(64),
        aSha256 = "a".repeat(64),
        aVersionCode = 568L,
        aSchema = 14,
        outcome = GuardDbMaintenanceProtocol.Outcome.CANARY_PASSED,
        evidenceSha256 = "e".repeat(64),
    )

    @Test fun `retirement record is exact identity bound and checksum protected`() {
        val encoded = encodeGuardDbTerminalRetirement(intent)
        assertEquals(intent, parseGuardDbTerminalRetirement(encoded))
        assertNull(parseGuardDbTerminalRetirement(encoded.toString(Charsets.US_ASCII)
            .replace("FINAL_GENERATION 20", "FINAL_GENERATION 020").toByteArray()))
        assertNull(parseGuardDbTerminalRetirement(encoded.toString(Charsets.US_ASCII)
            .replace("A ${"a".repeat(64)}", "A ${"b".repeat(64)}").toByteArray()))
        assertNull(parseGuardDbTerminalRetirement(encoded.toString(Charsets.US_ASCII)
            .replace("OUTCOME CANARY_PASSED", "OUTCOME AMBIGUOUS").toByteArray()))
        assertNull(parseGuardDbTerminalRetirement(encoded + "TRAILING\n".toByteArray()))
    }

    @Test fun `store moves one exact intent forward to completion but never replaces it`() {
        val directory = temporary.newFolder("retirement")
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { true },
            validateFile = { it.isFile },
        )
        assertTrue(store.load() is GuardDbTerminalRetirementLoad.Absent)
        assertTrue(store.writeIntent(intent))
        assertEquals(intent, (store.load() as GuardDbTerminalRetirementLoad.Valid).retirement)
        assertTrue(store.writeIntent(intent))
        assertFalse(store.writeIntent(intent.copy(evidenceSha256 = "f".repeat(64))))
        assertTrue(store.markComplete(intent))
        val completed = (store.load() as GuardDbTerminalRetirementLoad.Valid).retirement
        assertEquals(GuardDbTerminalRetirementState.COMPLETE, completed.state)
        assertTrue(store.markComplete(intent))
        assertFalse(store.writeIntent(intent))
        val next = intent.copy(session = "9".repeat(64), evidenceSha256 = "9".repeat(64))
        assertTrue(store.writeIntent(next))
        assertEquals(next, (store.load() as GuardDbTerminalRetirementLoad.Valid).retirement)
        assertTrue(store.markRetryable(next))
        assertEquals(
            GuardDbTerminalRetirementState.RETRYABLE,
            (store.load() as GuardDbTerminalRetirementLoad.Valid).retirement.state,
        )
        assertTrue(store.writeIntent(next))
        assertEquals(next, (store.load() as GuardDbTerminalRetirementLoad.Valid).retirement)
    }

    @Test fun `corruption and failed parent sync never authorize a new retirement`() {
        val directory = temporary.newFolder("retirement-corrupt")
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { true },
            validateFile = { it.isFile },
        )
        assertTrue(store.writeIntent(intent))
        directory.resolve("guard-db-terminal-retirement.v1").appendText("corrupt")
        assertTrue(store.load() is GuardDbTerminalRetirementLoad.Corrupt)
        assertFalse(store.writeIntent(intent))

        val unsynced = GuardDbTerminalRetirementStore(
            temporary.newFolder("retirement-unsynced"),
            syncDirectory = { false },
            validateFile = { it.isFile },
        )
        assertFalse(unsynced.writeIntent(intent))
    }

    @Test fun `only unresolved intent and corrupt retirement state fence ordinary mutations`() {
        assertFalse(terminalRetirementBlocksOrdinaryMutations(GuardDbTerminalRetirementLoad.Absent))
        assertTrue(terminalRetirementBlocksOrdinaryMutations(GuardDbTerminalRetirementLoad.Corrupt))
        assertTrue(terminalRetirementBlocksOrdinaryMutations(GuardDbTerminalRetirementLoad.Valid(intent)))
        assertFalse(terminalRetirementBlocksOrdinaryMutations(
            GuardDbTerminalRetirementLoad.Valid(intent.copy(state = GuardDbTerminalRetirementState.RETRYABLE)),
        ))
        assertFalse(terminalRetirementBlocksOrdinaryMutations(
            GuardDbTerminalRetirementLoad.Valid(intent.copy(state = GuardDbTerminalRetirementState.COMPLETE)),
        ))
    }

    @Test fun `already visible completion must fsync its parent again before confirmation`() {
        val directory = temporary.newFolder("retirement-redurable")
        var syncCalls = 0
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = {
                syncCalls += 1
                syncCalls != 2
            },
            validateFile = { it.isFile },
        )
        assertTrue(store.writeIntent(intent))
        assertFalse(store.markComplete(intent))
        assertEquals(2, syncCalls)
        assertEquals(
            GuardDbTerminalRetirementState.COMPLETE,
            (store.load() as GuardDbTerminalRetirementLoad.Valid).retirement.state,
        )
        assertTrue(store.markComplete(intent))
        assertEquals(3, syncCalls)
    }

    @Test fun `restart resumes fsynced initial intent and exact terminal transitions`() {
        val directory = temporary.newFolder("retirement-restart")
        val pending = directory.resolve(".guard-db-terminal-retirement.v1.pending")
        fun restarted() = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { true },
            validateFile = { it.isFile },
        )

        writeFsynced(pending, encodeGuardDbTerminalRetirement(intent))
        assertEquals(intent, (restarted().load() as GuardDbTerminalRetirementLoad.Valid).retirement)

        val complete = intent.copy(state = GuardDbTerminalRetirementState.COMPLETE)
        writeFsynced(pending, encodeGuardDbTerminalRetirement(complete))
        assertEquals(complete, (restarted().load() as GuardDbTerminalRetirementLoad.Valid).retirement)

        val next = intent.copy(session = "9".repeat(64), evidenceSha256 = "9".repeat(64))
        writeFsynced(pending, encodeGuardDbTerminalRetirement(next))
        assertEquals(next, (restarted().load() as GuardDbTerminalRetirementLoad.Valid).retirement)

        val retryable = next.copy(state = GuardDbTerminalRetirementState.RETRYABLE)
        writeFsynced(pending, encodeGuardDbTerminalRetirement(retryable))
        assertEquals(retryable, (restarted().load() as GuardDbTerminalRetirementLoad.Valid).retirement)

        writeFsynced(pending, encodeGuardDbTerminalRetirement(next))
        assertEquals(next, (restarted().load() as GuardDbTerminalRetirementLoad.Valid).retirement)
        assertFalse(pending.exists())
    }

    @Test fun `mismatched terminal transition is fail closed and preserved`() {
        val directory = temporary.newFolder("retirement-pending-mismatch")
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { true },
            validateFile = { it.isFile },
        )
        assertTrue(store.writeIntent(intent))
        val pending = directory.resolve(".guard-db-terminal-retirement.v1.pending")
        writeFsynced(
            pending,
            encodeGuardDbTerminalRetirement(intent.copy(
                state = GuardDbTerminalRetirementState.COMPLETE,
                evidenceSha256 = "f".repeat(64),
            )),
        )

        assertTrue(store.load() is GuardDbTerminalRetirementLoad.Corrupt)
        assertTrue(pending.isFile)
        assertFalse(store.markComplete(intent))
        assertTrue(pending.isFile)
    }

    @Test fun `same terminal completion cannot be resurrected from pending intent`() {
        val directory = temporary.newFolder("retirement-pending-replay")
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { true },
            validateFile = { it.isFile },
        )
        assertTrue(store.writeIntent(intent))
        assertTrue(store.markComplete(intent))
        val pending = directory.resolve(".guard-db-terminal-retirement.v1.pending")
        writeFsynced(pending, encodeGuardDbTerminalRetirement(intent))

        assertTrue(store.load() is GuardDbTerminalRetirementLoad.Corrupt)
        assertTrue(pending.isFile)
        assertFalse(store.writeIntent(intent))
        assertTrue(pending.isFile)
    }

    @Test fun `a torn pending write is discarded unless the committed record is corrupt`() {
        val complete = intent.copy(state = GuardDbTerminalRetirementState.COMPLETE)
        data class Row(val name: String, val pending: ByteArray, val record: ByteArray?, val after: GuardDbTerminalRetirementLoad)
        listOf(
            Row("empty pending, no record", ByteArray(0), null, GuardDbTerminalRetirementLoad.Absent),
            Row("short pending, no record", encodeGuardDbTerminalRetirement(intent).copyOf(40), null,
                GuardDbTerminalRetirementLoad.Absent),
            Row("malformed pending, no record", "malformed\n".toByteArray(), null, GuardDbTerminalRetirementLoad.Absent),
            Row("short pending over a committed intent", encodeGuardDbTerminalRetirement(complete).copyOf(40),
                encodeGuardDbTerminalRetirement(intent), GuardDbTerminalRetirementLoad.Valid(intent)),
            Row("short pending over a corrupt record", encodeGuardDbTerminalRetirement(intent).copyOf(40),
                "corrupt\n".toByteArray(), GuardDbTerminalRetirementLoad.Corrupt),
        ).forEachIndexed { index, row ->
            val directory = temporary.newFolder("retirement-pending-torn-$index")
            val pending = directory.resolve(".guard-db-terminal-retirement.v1.pending")
            row.record?.let { writeFsynced(directory.resolve("guard-db-terminal-retirement.v1"), it) }
            writeFsynced(pending, row.pending)
            val store = GuardDbTerminalRetirementStore(
                directory,
                syncDirectory = { true },
                validateFile = { it.isFile },
            )

            assertEquals(row.name, row.after, store.load())
            val corrupt = row.after == GuardDbTerminalRetirementLoad.Corrupt
            assertEquals(row.name, corrupt, pending.isFile)
            if (row.after == GuardDbTerminalRetirementLoad.Absent) assertTrue(row.name, store.writeIntent(intent))
            if (corrupt) assertFalse(row.name, store.writeIntent(intent))
        }
    }

    @Test fun `a torn pending write whose discard sync fails answers corrupt once and then the record`() {
        val directory = temporary.newFolder("retirement-pending-sync")
        val pending = directory.resolve(".guard-db-terminal-retirement.v1.pending")
        writeFsynced(pending, encodeGuardDbTerminalRetirement(intent).copyOf(40))
        var syncs = 0
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { ++syncs > 1 },
            validateFile = { it.isFile },
        )

        assertTrue(store.load() is GuardDbTerminalRetirementLoad.Corrupt)
        assertFalse(pending.exists())
        assertEquals(GuardDbTerminalRetirementLoad.Absent, store.load())
        assertEquals(1, syncs)
        // A new command still needs a durable INTENT first.
        assertTrue(store.writeIntent(intent))
        assertEquals(GuardDbTerminalRetirementLoad.Valid(intent), store.load())
    }

    @Test fun `dangling retirement record is corrupt and cannot authorize replacement`() {
        val directory = temporary.newFolder("retirement-dangling")
        val record = directory.resolve("guard-db-terminal-retirement.v1").toPath()
        Files.createSymbolicLink(record, directory.resolve("missing-retirement").toPath())
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { true },
            validateFile = { it.isFile },
        )

        assertTrue(store.load() is GuardDbTerminalRetirementLoad.Corrupt)
        assertFalse(store.writeIntent(intent))
        assertTrue(Files.isSymbolicLink(record))
    }

    @Test fun `foreign retirement pending entry is never deleted or followed`() {
        val directory = temporary.newFolder("retirement-pending")
        val pending = directory.resolve(".guard-db-terminal-retirement.v1.pending").toPath()
        Files.createSymbolicLink(pending, directory.resolve("missing-pending-retirement").toPath())
        val store = GuardDbTerminalRetirementStore(
            directory,
            syncDirectory = { true },
            validateFile = { it.isFile },
        )

        assertFalse(store.writeIntent(intent))
        assertTrue(Files.isSymbolicLink(pending))
        assertTrue(store.load() is GuardDbTerminalRetirementLoad.Corrupt)
        assertTrue(Files.isSymbolicLink(pending))
    }

    private fun writeFsynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    }
}
