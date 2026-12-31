package io.panelassistant.android.util

import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.BundledHelperShellFixtures.runCommandWithInput
import io.panelassistant.android.util.BundledHelperShellFixtures.sha256
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BundledHelperRecoveryTest {
    @Test fun `root legacy identity selects takeover while absent stays fresh and refusals block`() {
        val oldBuild = "b".repeat(64)
        val unreachable = GuardDbMaintenanceClient.StatusProbe.Unreachable
        val legacy = requireNotNull(bundledHelperReplacementProbe(unreachable) { BundledHelperLegacyProbe.Legacy(oldBuild) })
        assertEquals(BundledHelperReplacementMode.RELEASED_LEGACY_TAKEOVER, bundledHelperReplacementMode(legacy.status))
        assertEquals(oldBuild, legacy.incumbentBuildId)
        val absent = requireNotNull(bundledHelperReplacementProbe(unreachable) { BundledHelperLegacyProbe.Absent })
        assertEquals(BundledHelperReplacementMode.FRESH_INSTALL, bundledHelperReplacementMode(absent.status))
        assertEquals(null, absent.incumbentBuildId)
        assertEquals(null, bundledHelperReplacementProbe(unreachable) { BundledHelperLegacyProbe.Refused })
        for (status in listOf(GuardDbMaintenanceClient.StatusProbe.Malformed, GuardDbMaintenanceClient.StatusProbe.Unsupported,
                GuardDbMaintenanceClient.StatusProbe.Valid(requireNotNull(
                    GuardDbMaintenanceProtocol.parseStatus(BundledHelperShellFixtures.emptyStatus),
                )))) {
            assertEquals(BundledHelperReplacementProbe(status), bundledHelperReplacementProbe(status) {
                error("reachable helpers retain their existing authority")
            })
        }
    }

    private fun fixture(block: (File, File) -> Unit) {
        val root = scratchDirectory("helper-recovery-").toFile()
        try {
            File(root, "data/local").apply {
                mkdirs()
                Files.setPosixFilePermissions(toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-x--x"))
            }
            File(root, "dev").mkdirs()
            block(root, File(root, "asset"))
        } finally { root.deleteRecursively() }
    }

    private fun helper(root: File, asset: File, reply: String, code: Int = 0) {
        asset.writeText("""
            #!/bin/sh
            [ "${'$'}#" = 1 ] && [ "${'$'}1" = --reconcile-stale-replacement ] || exit 99
            [ ! -d '${root.absolutePath}/dev/.hapaneld-helper-transaction.lock' ] || exit 98
            printf '%s\n' '$reply'
            exit $code
        """.trimIndent() + "\n")
    }

    private fun reconcile(root: File, asset: File, hash: String = sha256(asset)): Boolean =
        reconcileBundledHelperReplacement(asset, hash, root.absolutePath) { command, input, timeout ->
            assertEquals(30_000L, timeout)
            val result = runCommandWithInput(command, input.readText())
            result.output.takeIf { result.exitCode == 0 }
        }

    @Test fun `live guarded helper retains its normal retirement authority without root reconciliation`() = fixture { _, asset ->
        val valid = GuardDbMaintenanceClient.StatusProbe.Valid(requireNotNull(
            GuardDbMaintenanceProtocol.parseStatus(BundledHelperShellFixtures.emptyStatus),
        ))
        for (status in listOf(valid)) {
            var probes = 0
            var recoveryAttempts = 0
            val observed = bundledHelperReplacementStatusAfterRecovery(asset, "a".repeat(64),
                statusProbe = { probes++; status },
                reconcile = { _, _ -> recoveryAttempts++; false },
            )
            assertEquals(status, observed)
            assertEquals(1, probes)
            assertEquals(0, recoveryAttempts)
        }
        assertEquals(BundledHelperReplacementMode.GUARDED_RETIRE, bundledHelperReplacementMode(valid))
    }

    @Test fun `unreachable and released legacy helper reacquire authority only after authenticated recovery`() = fixture { root, asset ->
        helper(root, asset, "STALE_REPLACEMENT RECONCILED")
        for (initial in listOf(GuardDbMaintenanceClient.StatusProbe.Unsupported, GuardDbMaintenanceClient.StatusProbe.Unreachable,
                GuardDbMaintenanceClient.StatusProbe.Malformed)) {
            var probes = 0
            val observed = bundledHelperReplacementStatusAfterRecovery(asset, sha256(asset),
                statusProbe = { if (probes++ == 0) initial else GuardDbMaintenanceClient.StatusProbe.Unreachable },
                reconcile = { input, hash -> reconcile(root, input, hash) },
            )
            assertEquals(2, probes)
            assertEquals(BundledHelperReplacementMode.FRESH_INSTALL, bundledHelperReplacementMode(requireNotNull(observed)))
        }
        helper(root, asset, "STALE_REPLACEMENT HOLD", 1)
        var probes = 0
        assertEquals(null, bundledHelperReplacementStatusAfterRecovery(asset, sha256(asset),
            statusProbe = { probes++; GuardDbMaintenanceClient.StatusProbe.Unsupported },
            reconcile = { input, hash -> reconcile(root, input, hash) },
        ))
        assertEquals(1, probes)
    }

    @Test fun `recovery that already brought up the canonical bundled helper finishes installed`() {
        val empty = GuardDbMaintenanceClient.StatusProbe.Valid(requireNotNull(
            GuardDbMaintenanceProtocol.parseStatus(BundledHelperShellFixtures.emptyStatus),
        ))
        val active = GuardDbMaintenanceClient.StatusProbe.Valid(
            empty.status.copy(phase = GuardDbMaintenanceProtocol.Phase.STAGING),
        )
        var cleanups = 0
        assertEquals(
            BundledHelperInstaller.Result.INSTALLED,
            bundledHelperReconciledCurrentResult(
                statusProbe = empty,
                bundledBuildMatches = { true },
                companionSupported = { true },
                guardSupported = { true },
                cleanup = { cleanups++; true },
            ),
        )
        assertEquals(1, cleanups)
        assertEquals(
            BundledHelperInstaller.Result.FAILED,
            bundledHelperReconciledCurrentResult(
                statusProbe = empty,
                bundledBuildMatches = { true },
                companionSupported = { true },
                guardSupported = { true },
                cleanup = { cleanups++; false },
            ),
        )
        assertEquals(2, cleanups)
        // Non-idle, unreachable, different-build, or non-canonical helpers fall through without cleanup.
        for ((probe, matches, companion, guard) in listOf(
            Quad(active, true, true, true),
            Quad(GuardDbMaintenanceClient.StatusProbe.Unreachable, true, true, true),
            Quad(empty, false, true, true),
            Quad(empty, true, false, true),
            Quad(empty, true, true, false),
        )) {
            assertEquals(
                null,
                bundledHelperReconciledCurrentResult(
                    statusProbe = probe,
                    bundledBuildMatches = { matches },
                    companionSupported = { companion },
                    guardSupported = { guard },
                    cleanup = { cleanups++; true },
                ),
            )
        }
        assertEquals(2, cleanups)
    }

    private data class Quad(
        val probe: GuardDbMaintenanceClient.StatusProbe,
        val matches: Boolean,
        val companion: Boolean,
        val guard: Boolean,
    )

    @Test fun `failed settlement retries once only after strict stalled recovery`() {
        var recoveries = 0
        var retries = 0
        fun run(result: BundledHelperInstaller.Result, allowed: Boolean, malformed: Boolean, accepted: Boolean) =
            retryBundledHelperAfterStalledReplacement(result, allowed,
                statusProbe = { if (malformed) GuardDbMaintenanceClient.StatusProbe.Malformed else GuardDbMaintenanceClient.StatusProbe.Unreachable },
                reconcile = { recoveries++; accepted },
                retry = { retries++; BundledHelperInstaller.Result.INSTALLED },
            )
        assertEquals(BundledHelperInstaller.Result.INSTALLED,
            run(BundledHelperInstaller.Result.FAILED, true, true, true))
        assertEquals(1, recoveries)
        assertEquals(1, retries)
        for (result in BundledHelperInstaller.Result.entries.filter { it != BundledHelperInstaller.Result.FAILED })
            assertEquals(result, run(result, true, true, true))
        assertEquals(BundledHelperInstaller.Result.FAILED, run(BundledHelperInstaller.Result.FAILED, false, true, true))
        assertEquals(BundledHelperInstaller.Result.FAILED, run(BundledHelperInstaller.Result.FAILED, true, false, true))
        assertEquals(1, recoveries)
        assertEquals(1, retries)
        assertEquals(BundledHelperInstaller.Result.FAILED, run(BundledHelperInstaller.Result.FAILED, true, true, false))
        assertEquals(2, recoveries)
        assertEquals(1, retries)
    }

    @Test fun `authenticated recovery runs fixed verb outside upload lock and preserves candidate custody`() = fixture { root, asset ->
        val local = File(root, "data/local")
        val retained = listOf("hapaneld-helper", ".hapaneld-helper.new", ".hapaneld-helper.replace.journal")
            .associateWith { "retained $it\n" }
        retained.forEach { (name, bytes) -> File(local, name).writeText(bytes) }
        for (reply in listOf("STALE_REPLACEMENT NONE", "STALE_REPLACEMENT RECONCILED")) {
            helper(root, asset, reply)
            assertTrue(reconcile(root, asset))
            val recovery = File(local, ".hapaneld-helper.recovery-${sha256(asset)}")
            assertEquals(asset.readText(), recovery.readText())
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(recovery.toPath())))
            retained.forEach { (name, bytes) -> assertEquals(bytes, File(local, name).readText()) }
            assertFalse(File(root, "dev/.hapaneld-helper-transaction.lock").exists())
        }
    }

    @Test fun `hold malformed and failed replies cannot authorize fresh staging`() = fixture { root, asset ->
        for ((reply, code) in listOf("STALE_REPLACEMENT HOLD" to 1, "STALE_REPLACEMENT NONE" to 17,
                "STALE_REPLACEMENT HOLD" to 0, "STALE_REPLACEMENT NONE extra" to 0, "" to 0)) {
            helper(root, asset, reply, code)
            assertFalse("$reply exit=$code", reconcile(root, asset))
        }
        helper(root, asset, "STALE_REPLACEMENT NONE")
        assertFalse(reconcileBundledHelperReplacement(asset, sha256(asset)) { _, _, _ -> null })
    }

    @Test fun `wrong authenticated bytes never execute and preserve existing stage`() = fixture { root, asset ->
        helper(root, asset, "STALE_REPLACEMENT NONE")
        val stage = File(root, "data/local/.hapaneld-helper.new").apply { writeText("original candidate") }
        assertFalse(reconcile(root, asset, "0".repeat(64)))
        assertEquals("original candidate", stage.readText())
        assertFalse(File(root, "data/local/.hapaneld-helper.recovery-${"0".repeat(64)}").exists())
        assertFalse(File(root, "dev/.hapaneld-helper-transaction.lock").exists())
    }

    @Test fun `foreign recovery slot and upload are preserved without executing them`() = fixture { root, asset ->
        helper(root, asset, "STALE_REPLACEMENT NONE")
        val recovery = File(root, "data/local/.hapaneld-helper.recovery-${sha256(asset)}")
        for (target in listOf(recovery, File(recovery.path + ".upload"))) {
            target.writeText("foreign custody")
            assertFalse(reconcile(root, asset))
            assertEquals("foreign custody", target.readText())
            assertTrue(target.delete())
        }
        val victim = File(root, "victim").apply { writeText("do not touch") }
        Files.createSymbolicLink(recovery.toPath(), victim.toPath())
        assertFalse(reconcile(root, asset))
        assertEquals("do not touch", victim.readText())
    }

    @Test fun `an empty transaction lock blocks the upload only until a writer could still own it`() = fixture { root, asset ->
        helper(root, asset, "STALE_REPLACEMENT NONE")
        val lock = File(root, "dev/.hapaneld-helper-transaction.lock").apply { mkdir() }
        assertFalse(reconcile(root, asset))
        assertTrue("a young empty lock is retained", lock.isDirectory)
        assertTrue(lock.setLastModified(System.currentTimeMillis() - (HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS + 10) * 1_000L))
        assertTrue(reconcile(root, asset))
        assertFalse(lock.exists())
    }

    @Test fun `existing transaction lock with dead pid or unknown siblings is never reclaimed by upload`() = fixture { root, asset ->
        helper(root, asset, "STALE_REPLACEMENT NONE")
        val lock = File(root, "dev/.hapaneld-helper-transaction.lock").apply { mkdir() }
        File(lock, "pid").writeText("2147483647\n")
        File(lock, "foreign").writeText("foreign custody")
        assertFalse(reconcile(root, asset))
        assertTrue("the preexisting pid is retained", File(lock, "pid").isFile)
        assertEquals("2147483647\n", File(lock, "pid").readText())
        assertEquals("foreign custody", File(lock, "foreign").readText())
    }

    @Test fun `foreign writable recovery parent cannot publish a privileged executable`() = fixture { root, asset ->
        helper(root, asset, "STALE_REPLACEMENT NONE")
        val local = File(root, "data/local")
        Files.setPosixFilePermissions(local.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"))
        assertFalse(reconcile(root, asset))
        assertTrue(local.listFiles().orEmpty().isEmpty())
        assertFalse(File(root, "dev/.hapaneld-helper-transaction.lock").exists())
    }
}
