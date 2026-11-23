package io.panelassistant.android.http

import io.panelassistant.android.storage.DISPOSABLE_ORPHAN_MINIMUM_AGE_MS
import io.panelassistant.android.storage.DisposableDataClass
import io.panelassistant.android.storage.DisposableFileSweeper
import io.panelassistant.android.storage.appOwnedDisposableFileRules
import java.io.Closeable
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupStagingCleanupTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun sweeperRemovesOnlyAbandonedServedEntityPayloads() {
        val cache = temporary.newFolder("cache")
        val files = temporary.newFolder("files")
        val now = 1_800_000_000_000L
        val processStart = now - 10L * 60L * 1000L
        fun payload(name: String, modified: Long) = File(cache, name).apply {
            writeText("private entity selection")
            assertTrue(setLastModified(modified))
        }
        val old = processStart - 2L * DISPOSABLE_ORPHAN_MINIMUM_AGE_MS
        val abandoned = listOf(
            payload("entity-served-backup-1.payload", old),
            payload("entity-served-restore-2.payload", old),
        )
        val young = payload("entity-served-backup-3.payload", processStart - 1_000L)
        val live = payload("entity-served-restore-4.payload", processStart + 1_000L)
        val unrelated = payload("entity-served-backup-unknown.payload", old)
        val rule = appOwnedDisposableFileRules(cache, files) { false }
            .single { it.dataClass == DisposableDataClass.CACHES }

        val result = DisposableFileSweeper(processStart, nowMillis = { now }).sweep(rule)

        abandoned.forEach { assertFalse("${it.name} is an abandoned served selection", it.exists()) }
        assertEquals(2, result.filesDeleted)
        assertTrue(young.exists())
        assertTrue(live.exists())
        assertTrue(unrelated.exists())
    }

    @Test fun acquiredCaptureIsReleasedWhenTheFollowingAllocationFails() {
        var releases = 0
        val capture = Closeable { releases++ }

        val failure = assertThrows(IOException::class.java) {
            withBackupCaptureAndPlaintext(
                capture,
                createPlaintext = { throw IOException("plain staging allocation failed") },
            ) { _, _ -> error("allocation failure must prevent the backup build") }
        }

        assertEquals("plain staging allocation failed", failure.message)
        assertEquals(1, releases)
    }

    @Test fun retainedFailureRemainsPrimaryAcrossLaterCleanupFailures() {
        val retained = BackupStagingRetainedException()
        val generic = IOException("generic cleanup failed")
        val sealed = IOException("sealed cleanup failed")
        val owned = IOException("owned cleanup failed")
        val attempted = mutableListOf<String>()
        fun failingFile(name: String, failure: IOException): File = object : File(name) {
            override fun delete(): Boolean {
                attempted += name
                throw failure
            }
        }

        val failure = assertThrows(BackupStagingRetainedException::class.java) {
            withBackupArtifactCleanup(
                plain = failingFile("generic", generic),
                sealed = { failingFile("sealed", sealed) },
                ownedFiles = { listOf(failingFile("owned", owned)) },
            ) { throw retained }
        }

        assertSame(retained, failure)
        assertEquals(listOf("generic", "sealed", "owned"), attempted)
        assertEquals(listOf(generic, sealed, owned), failure.suppressed.toList())
    }

    @Test fun encryptedArtifactIsReturnedOnlyAfterPlaintextRemoval() {
        val plain = temporary.newFile("backup.zip").apply { writeText("secret") }
        val sealed = temporary.newFile("backup.hpb").apply { writeText("sealed") }

        val artifact = encryptedBackupArtifact(plain, sealed)

        assertFalse(plain.exists())
        assertSame(sealed, artifact.file)
    }

    @Test fun survivingPlaintextWithdrawsTheEncryptedArtifact() {
        val source = temporary.newFile("retained.zip").apply { writeText("secret") }
        val retained = object : File(source.path) {
            override fun delete(): Boolean = false
        }
        val sealed = temporary.newFile("withdrawn.hpb").apply { writeText("sealed") }

        assertThrows(BackupStagingRetainedException::class.java) {
            encryptedBackupArtifact(retained, sealed)
        }

        assertTrue(source.exists())
        assertFalse(sealed.exists())
    }
}
