package io.panelassistant.android.util

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.test.mock.MockPackageManager
import io.panelassistant.android.guardDbOrdinaryHandoffDue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * A fresh maintenance-service startup after a reboot, through the production acknowledgement over real
 * receipt and prepared-proof stores, the startup gate, and the service's ordinary-successor handoff test.
 * An INTENT never reached helper custody, and the mounted commit and cancel actions accept only later states
 * (GuardDbMaintenanceServerRoutesTest), so an INTENT that is not settled here keeps the panel off its dashboard.
 */
class GuardDbEarlierBootIntentStartupTest {
    @get:Rule val temporary = TemporaryFolder()

    private val thisBoot = "3".repeat(64)
    private val earlierBoot = "2".repeat(64)
    private val session = "1".repeat(64)

    private val intent = GuardDbStartupSentinel(
        state = GuardDbSentinelState.INTENT,
        session = session,
        bootNonce = earlierBoot,
        aSha256 = "a".repeat(64),
        aVersionCode = 568L,
        aSchema = 14,
        bSha256 = "b".repeat(64),
        bVersionCode = 569L,
        bSchema = 15,
        settingsAuthorityVersion = GuardDbSettingsAuthority.VERSION,
        settingsAuthorityBytes = 3L,
        settingsAuthoritySha256 = "c".repeat(64),
        securityAuthorityEpoch = 41L,
        httpPort = 8888,
    )

    private val prepared = GuardDbPreparedArm(
        session = session,
        bootNonce = earlierBoot,
        aBytes = 4L,
        aSha256 = "a".repeat(64),
        aVersionCode = 568L,
        aContractMinimum = 11,
        aContractMaximum = 14,
        aSchema = 14,
        bBytes = 4L,
        bSha256 = "b".repeat(64),
        bVersionCode = 569L,
        bContractMinimum = 11,
        bContractMaximum = 15,
        bSchema = 15,
        databaseBytes = 4096L,
        databaseSha256 = "3".repeat(64),
        databaseSchema = 14,
        appStateRows = 37L,
        orderedAppStateSha256 = "4".repeat(64),
        settingsSemanticSha256 = "5".repeat(64),
        overallBudgetMs = 1_800_000L,
        settingsAuthorityVersion = GuardDbSettingsAuthority.VERSION,
        settingsAuthorityBytes = 3L,
        settingsAuthoritySha256 = "c".repeat(64),
        securityAuthorityEpoch = 41L,
    )

    private enum class Proof { NONE, DURABLE, CUT_SHORT_WRITE, LEGACY_SHORT_WRITE, LEGACY_EMPTY, OTHER_SESSION }

    private class Row(
        val name: String,
        val sentinel: GuardDbStartupSentinel,
        val proof: Proof,
        val bootNonce: String?,
        val probe: GuardDbMaintenanceClient.StatusProbe,
        val expected: String,
        val probes: Int,
    )

    @After fun resetAdmission() = GuardDbProcessAdmission.update(GuardDbSentinelLoad.Absent)

    @Test fun `an INTENT from an earlier boot with an EMPTY helper hands over to an ordinary process`() {
        val empty = GuardDbMaintenanceClient.StatusProbe.Valid(
            GuardDbMaintenanceProtocol.parseStatus("OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0")!!,
        )
        val unreachable = GuardDbMaintenanceClient.StatusProbe.Unreachable
        val baseline = intent.copy(state = GuardDbSentinelState.BASELINE_READY)
        val rows = listOf(
            Row("earlier-boot INTENT, no proof, helper EMPTY", intent, Proof.NONE, thisBoot, empty, "ordinary", 1),
            // An earlier release's writer exposed bytes at the pending name; the cut left a prefix there.
            Row("earlier-boot INTENT, earlier release's proof write cut after 64 bytes, helper EMPTY",
                intent, Proof.LEGACY_SHORT_WRITE, thisBoot, empty, "ordinary", 1),
            Row("earlier-boot INTENT, earlier release's proof write cut before any bytes, helper EMPTY",
                intent, Proof.LEGACY_EMPTY, thisBoot, empty, "ordinary", 1),
            Row("earlier-boot INTENT, readable proof for another session, helper EMPTY",
                intent, Proof.OTHER_SESSION, thisBoot, empty, "maintenance", 1),
            Row("same-boot BASELINE_READY, earlier release's cut proof write, helper EMPTY",
                baseline.copy(bootNonce = thisBoot), Proof.LEGACY_SHORT_WRITE, thisBoot, empty, "maintenance", 1),
            // A Cancel removed the proof and was cut before it removed the record.
            Row("same-boot BASELINE_READY, proof already cleared, helper EMPTY",
                baseline.copy(bootNonce = thisBoot), Proof.NONE, thisBoot, empty, "ordinary", 1),
            Row("same-boot BASELINE_READY, proof already cleared, helper unreachable",
                baseline.copy(bootNonce = thisBoot), Proof.NONE, thisBoot, unreachable, "maintenance", 1),
            Row("earlier-boot BASELINE_READY, proof already cleared, helper EMPTY",
                baseline, Proof.NONE, thisBoot, empty, "maintenance", 0),
            Row("earlier-boot INTENT, proof written before the promotion, helper EMPTY",
                intent, Proof.DURABLE, thisBoot, empty, "ordinary", 1),
            Row("earlier-boot INTENT, boot identity unreadable, helper EMPTY",
                intent, Proof.NONE, null, empty, "ordinary", 1),
            Row("same-boot INTENT, helper EMPTY (control)",
                intent.copy(bootNonce = thisBoot), Proof.DURABLE, thisBoot, empty, "ordinary", 1),
            Row("same-boot INTENT, earlier release's proof write cut after 64 bytes, helper EMPTY",
                intent.copy(bootNonce = thisBoot), Proof.LEGACY_SHORT_WRITE, thisBoot, empty, "ordinary", 1),
            Row("same-boot INTENT, earlier release's proof write cut before any bytes, helper EMPTY",
                intent.copy(bootNonce = thisBoot), Proof.LEGACY_EMPTY, thisBoot, empty, "ordinary", 1),
            Row("same-boot INTENT, readable proof for another session, helper EMPTY",
                intent.copy(bootNonce = thisBoot), Proof.OTHER_SESSION, thisBoot, empty, "maintenance", 1),
            Row("earlier-boot INTENT, helper unreachable", intent, Proof.DURABLE, thisBoot, unreachable, "maintenance", 1),
            Row("earlier-boot BASELINE_READY stays bound to its boot",
                baseline, Proof.DURABLE, thisBoot, empty, "maintenance", 0),
            Row("same-boot BASELINE_READY, helper EMPTY waits for the second approval (control)",
                baseline.copy(bootNonce = thisBoot), Proof.DURABLE, thisBoot, empty, "maintenance", 1),
        )
        rows.forEachIndexed { index, row -> runRow(temporary.newFolder("row-$index"), row) }
    }

    @Test fun `an INTENT whose proof write was killed mid-write hands over to an ordinary process`() {
        val empty = GuardDbMaintenanceClient.StatusProbe.Valid(
            GuardDbMaintenanceProtocol.parseStatus("OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0")!!,
        )
        runRow(
            temporary.newFolder("cut-proof"),
            Row("earlier-boot INTENT, proof publisher killed after a short write, helper EMPTY",
                intent, Proof.CUT_SHORT_WRITE, thisBoot, empty, "ordinary", 1),
        )
        runRow(
            temporary.newFolder("cut-proof-same-boot"),
            Row("same-boot INTENT, proof publisher killed after a short write, helper EMPTY",
                intent.copy(bootNonce = thisBoot), Proof.CUT_SHORT_WRITE, thisBoot, empty, "ordinary", 1),
        )
    }

    @Test fun `earlier INTENT reacquires the exact fresh helper before leaving maintenance`() {
        val ready = File(temporary.root, "serving")
        val build = BundledHelperShellFixtures.stagedBuild
        val helper = BundledHelperShellFixtures.fakeHelper(build, candidate = true, starts = true)
            .replace("#!/bin/sh\n", """#!/bin/sh
                if [ "${'$'}1" = --supervise ]; then : > '${ready.absolutePath}'; fi
                [ -f '${ready.absolutePath}' ] || exit 1
            """.trimIndent() + "\n")
        BundledHelperShellFixtures.withFreshFiles(helper) { fixture ->
            val root = fixture.root.absolutePath
            val hash = BundledHelperShellFixtures.sha256(fixture.stage)
            val identity = GuardDbMaintenanceProtocol.SelfIdentity(fixture.stage.length(), hash, build)
            val installedAtMs = System.currentTimeMillis()
            val retiredMtimeMs = 1_000_000_000_000L
            val retiredJournal = fixture.root.resolve("data/local/.hapaneld-helper-manual-upgrade").apply {
                writeText("retired-installer-journal\n")
                setLastModified(retiredMtimeMs)
            }
            fun run(command: String) = BundledHelperShellFixtures.runTakeoverCommand(command) == 0
            assertTrue(run(bundledFreshHelperInstallCommand(
                hash, build, root, polls = 3, appInstalledAtEpochSeconds = installedAtMs / 1000,
            )))
            val receipt = GuardDbSentinelStore(temporary.root, syncDirectory = { true }, validateMarker = { it.isFile })
            val proof = GuardDbPreparedArmStore(temporary.root, syncDirectory = { true }, validateFile = { it.isFile })
            assertTrue(receipt.write(intent))
            // A reboot loses the socket. No takeover record or staged download accompanies this install.
            assertTrue(ready.delete())
            assertFalse(fixture.stage.exists())
            GuardDbProcessAdmission.update(receipt.load())
            val probe = {
                val reply = BundledHelperShellFixtures.runCommand("'${fixture.live}' --request GUARDSTATUS")
                GuardDbMaintenanceProtocol.parseStatus(reply.output.trim())?.let {
                    GuardDbMaintenanceClient.StatusProbe.Valid(it)
                } ?: GuardDbMaintenanceClient.StatusProbe.Unreachable
            }
            fun acknowledge(context: Context = installedContext(installedAtMs)) =
                GuardDbStartupAcknowledger.reconcileBeforeMaintenanceServer(
                    context, receipt, proof, thisBoot,
                ) {
                    reacquireGuardDbStartupStatus(
                        statusProbe = probe,
                        resumeRetainedCurrent = {
                            val record = File(fixture.live.parentFile, ".hapaneld-helper.legacy-takeover")
                            resumeBundledHelper(
                                probe(), if (record.exists()) parseBundledLegacyTakeoverRecord(record.readText()) else null,
                                build, bundledIdentity = { identity }, rebind = { _, _ -> error("no record") },
                                resume = { error("no legacy takeover") },
                                resumeFresh = {
                                    assertFalse(GuardDbProcessAdmission.ordinaryMutationsAllowed())
                                    run(bundledFreshHelperResumeCommand(context, it, root, polls = 3))
                                },
                            ) == true
                        },
                        pause = {},
                    )
                }
            val custody = fixture.root.resolve("data/local").resolve(".hapaneld-guard-db").apply { mkdir() }
            val journal = custody.resolve("manifest.v1").apply { writeText("retained") }
            assertFalse(acknowledge())
            assertFalse(ready.exists())
            assertTrue(journal.delete())
            fixture.stage.writeText(helper)
            BundledHelperShellFixtures.setMode(fixture.stage, 700)
            assertFalse(acknowledge())
            assertEquals(helper, fixture.stage.readText())
            assertTrue(fixture.stage.delete())
            fixture.live.appendText("# different build\n")
            assertFalse(acknowledge())
            assertFalse(ready.exists())
            assertEquals(GuardDbSentinelLoad.Valid(intent), receipt.load())
            fixture.live.writeText(helper)
            // A current-boot or post-install journal still refuses, and a missing install time (0) refuses a retired one.
            retiredJournal.setLastModified(installedAtMs)
            assertFalse(acknowledge())
            assertFalse(ready.exists())
            retiredJournal.setLastModified(retiredMtimeMs)
            assertFalse(acknowledge(installedContext(0L)))
            assertFalse(ready.exists())
            assertTrue(acknowledge())
            assertTrue(ready.exists())
            assertEquals("retired-installer-journal\n", retiredJournal.readText())
            assertEquals(retiredMtimeMs, retiredJournal.lastModified())
            assertTrue(guardDbOrdinaryHandoffDue(receipt.load(), GuardDbProcessAdmission.current()))
        }
    }

    @Test fun `a failed fresh resume stops the supervisor it spawned and releases the lock`() {
        val build = BundledHelperShellFixtures.stagedBuild
        val pidFile = File(temporary.root, "spawned-supervisor.pid")
        // Rejects GUARDSELF after starting --supervise so the resume path must clean up its own spawn.
        val helper = BundledHelperShellFixtures.fakeHelper(build, candidate = true, starts = true)
            .replace("#!/bin/sh\n", """#!/bin/sh
                if [ "${'$'}1" = --supervise ]; then
                  echo ${'$'}${'$'} > '${pidFile.absolutePath}'
                  sleep 30
                  exit 0
                fi
                exit 1
            """.trimIndent() + "\n")
        BundledHelperShellFixtures.withFreshFiles(helper) { fixture ->
            val root = fixture.root.absolutePath
            val hash = BundledHelperShellFixtures.sha256(fixture.stage)
            val identity = GuardDbMaintenanceProtocol.SelfIdentity(fixture.stage.length(), hash, build)
            assertTrue(fixture.stage.renameTo(fixture.live))
            val command = bundledFreshHelperResumeCommand(
                installedContext(System.currentTimeMillis()), identity, root, polls = 1,
            )
            assertEquals(1, BundledHelperShellFixtures.runTakeoverCommand(command))
            assertTrue("resume must have spawned --supervise before failing GUARDSELF", pidFile.isFile)
            val spawnedPid = pidFile.readText().trim()
            assertTrue(spawnedPid.isNotEmpty() && spawnedPid.all(Char::isDigit))
            assertFalse("failed resume must stop its own spawned supervisor", File("/proc/$spawnedPid").isDirectory)
            assertFalse("failed resume must release the helper transaction lock",
                File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())
        }
    }

    @Test fun `SIGTERM during GUARDSELF verification stops the spawned supervisor and allows retry`() {
        val build = BundledHelperShellFixtures.stagedBuild
        val pidFile = File(temporary.root, "sigterm-supervisor.pid")
        val polling = File(temporary.root, "sigterm-polling")
        val allowReady = File(temporary.root, "sigterm-allow-ready")
        val helper = BundledHelperShellFixtures.fakeHelper(build, candidate = true, starts = true)
            .replace("#!/bin/sh\n", """#!/bin/sh
                if [ "${'$'}1" = --supervise ]; then
                  echo ${'$'}${'$'} > '${pidFile.absolutePath}'
                  if [ -f '${allowReady.absolutePath}' ]; then exit 0; fi
                  sleep 30
                  exit 0
                fi
                if [ ! -f '${allowReady.absolutePath}' ]; then
                  : > '${polling.absolutePath}'
                  sleep 0.2
                  exit 1
                fi
            """.trimIndent() + "\n")
        BundledHelperShellFixtures.withFreshFiles(helper) { fixture ->
            val root = fixture.root.absolutePath
            val hash = BundledHelperShellFixtures.sha256(fixture.stage)
            val identity = GuardDbMaintenanceProtocol.SelfIdentity(fixture.stage.length(), hash, build)
            assertTrue(fixture.stage.renameTo(fixture.live))
            val command = bundledFreshHelperResumeCommand(
                installedContext(System.currentTimeMillis()), identity, root, polls = 5,
            )
            val process = ProcessBuilder("bash", "-c", command).start()
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while ((!pidFile.isFile || !polling.isFile) && System.nanoTime() < deadline) Thread.sleep(20)
                assertTrue("resume must reach GUARDSELF polling", pidFile.isFile && polling.isFile)
                val spawnedPid = pidFile.readText().trim()
                assertTrue(File("/proc/$spawnedPid").isDirectory)
                process.destroy() // SIGTERM
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                assertEquals(74, process.exitValue())
                assertFalse("SIGTERM must stop the unverified supervisor", File("/proc/$spawnedPid").isDirectory)
                assertFalse("SIGTERM must release the lock",
                    File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())
            } finally {
                process.destroyForcibly().waitFor()
            }
            // Retry now succeeds cleanly.
            assertTrue(allowReady.createNewFile())
            assertEquals(0, BundledHelperShellFixtures.runTakeoverCommand(command))
        }
    }

    @Test fun `SIGKILL during GUARDSELF verification allows a retry to reclaim the lock and settle ownership`() {
        val build = BundledHelperShellFixtures.stagedBuild
        val pidFile = File(temporary.root, "sigkill-supervisor.pid")
        val polling = File(temporary.root, "sigkill-polling")
        val allowReady = File(temporary.root, "sigkill-allow-ready")
        val helper = BundledHelperShellFixtures.fakeHelper(build, candidate = true, starts = true)
            .replace("#!/bin/sh\n", """#!/bin/sh
                if [ "${'$'}1" = --supervise ]; then
                  echo ${'$'}${'$'} > '${pidFile.absolutePath}'
                  if [ -f '${allowReady.absolutePath}' ]; then exit 0; fi
                  sleep 30
                  exit 0
                fi
                if [ ! -f '${allowReady.absolutePath}' ]; then
                  : > '${polling.absolutePath}'
                  sleep 0.2
                  exit 1
                fi
            """.trimIndent() + "\n")
        BundledHelperShellFixtures.withFreshFiles(helper) { fixture ->
            val root = fixture.root.absolutePath
            val hash = BundledHelperShellFixtures.sha256(fixture.stage)
            val identity = GuardDbMaintenanceProtocol.SelfIdentity(fixture.stage.length(), hash, build)
            assertTrue(fixture.stage.renameTo(fixture.live))
            val command = bundledFreshHelperResumeCommand(
                installedContext(System.currentTimeMillis()), identity, root, polls = 5,
            )
            // On Android the helper is an ELF binary whose /proc/<pid>/exe matches $live's inode.
            val bin = File(fixture.root, "elf-stat-bin").apply { mkdir() }
            BundledHelperShellFixtures.writeExecutable(File(bin, "stat"), """
                #!/bin/sh
                /usr/bin/stat "${'$'}@"
                rc=${'$'}?
                if [ "${'$'}1" = -L ] && [ -f '${pidFile.absolutePath}' ]; then
                  sp=${'$'}(cat '${pidFile.absolutePath}')
                  if [ -d "/proc/${'$'}sp" ]; then
                    ino=${'$'}(/usr/bin/stat -c '%d:%i' '${fixture.live.absolutePath}' 2>/dev/null) &&
                      printf '/proc/%s/exe %s\n' "${'$'}sp" "${'$'}ino"
                  fi
                fi
                exit ${'$'}rc
            """.trimIndent() + "\n")
            fun runWithElfStat(): Int {
                val p = ProcessBuilder("bash", "-c", command).apply {
                    environment()["PATH"] = "${bin.absolutePath}:${System.getenv("PATH")}"
                }.start()
                assertTrue(p.waitFor(15, TimeUnit.SECONDS))
                return p.exitValue()
            }
            var spawnedPid = ""
            val process = ProcessBuilder("bash", "-c", command).start()
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while ((!pidFile.isFile || !polling.isFile) && System.nanoTime() < deadline) Thread.sleep(20)
                assertTrue("resume must reach GUARDSELF polling", pidFile.isFile && polling.isFile)
                spawnedPid = pidFile.readText().trim()
                assertTrue(File("/proc/$spawnedPid").isDirectory)
                process.destroyForcibly().waitFor() // SIGKILL
                assertTrue("SIGKILL leaves the lock for dead-PID reclaim",
                    File(fixture.root, "dev/.hapaneld-helper-transaction.lock").isDirectory)
                // Case 1: unverified leftover is stopped by stop_live on retry, then fails cleanly (still unready).
                assertEquals(1, runWithElfStat())
                assertFalse("retry must stop the unverified leftover supervisor", File("/proc/$spawnedPid").isDirectory)
                assertFalse("retry must release the reclaimed lock",
                    File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())
                // Case 2: once ready, retry succeeds cleanly.
                assertTrue(allowReady.createNewFile())
                assertEquals(0, runWithElfStat())
            } finally {
                process.destroyForcibly().waitFor()
                if (spawnedPid.isNotEmpty()) ProcessBuilder("kill", "-9", spawnedPid).start().waitFor()
            }
        }
    }

    @Suppress("DEPRECATION")
    private class InstalledPackages : MockPackageManager() {
        var lastUpdateTimeMs: Long = 0L

        @Suppress("DEPRECATION")
        override fun getPackageInfo(packageName: String, flags: Int): PackageInfo =
            PackageInfo().apply {
                this.packageName = packageName
                this.lastUpdateTime = lastUpdateTimeMs
            }
    }

    private fun installedContext(lastUpdateTimeMs: Long): Context {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocate = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        val packages = (allocate.invoke(unsafe, InstalledPackages::class.java) as InstalledPackages).apply {
            this.lastUpdateTimeMs = lastUpdateTimeMs
        }
        return object : ContextWrapper(null) {
            override fun getPackageName(): String = "io.panelassistant.android"
            override fun getPackageManager(): PackageManager = packages
        }
    }

    private fun runRow(directory: File, row: Row) {
        val sentinelStore = GuardDbSentinelStore(directory, syncDirectory = { true }, validateMarker = { it.isFile })
        val preparedStore = GuardDbPreparedArmStore(directory, syncDirectory = { true }, validateFile = { it.isFile })
        val staging = File(directory, ".guard-db-prepared-arm.v1.staging")
        assertTrue(row.name, sentinelStore.write(row.sentinel.copy(state = GuardDbSentinelState.INTENT)))
        when (row.proof) {
            Proof.NONE -> Unit
            Proof.DURABLE -> assertTrue(row.name, preparedStore.write(prepared.copy(bootNonce = row.sentinel.bootNonce)))
            Proof.LEGACY_SHORT_WRITE -> File(directory, ".guard-db-prepared-arm.v1.pending")
                .writeBytes(encodeGuardDbPreparedArm(prepared).copyOf(64))
            Proof.LEGACY_EMPTY -> File(directory, ".guard-db-prepared-arm.v1.pending").createNewFile()
            Proof.OTHER_SESSION -> assertTrue(row.name, preparedStore.write(prepared.copy(session = "9".repeat(64))))
            Proof.CUT_SHORT_WRITE -> {
                cutProofPublisher(directory, row.sentinel.bootNonce, bytes = 64)
                assertEquals(row.name, listOf(64L), proofResidueSizes(directory))
            }
        }
        if (row.sentinel.state == GuardDbSentinelState.BASELINE_READY) {
            assertTrue(row.name, sentinelStore.promoteBaselineReady(session))
        }
        // The new process was born under this receipt: attachBaseContext primed the admission fence.
        GuardDbProcessAdmission.update(sentinelStore.load())

        var probes = 0
        var outcome = "none"
        val gate = GuardDbMaintenanceStartupGate(CoroutineScope(Dispatchers.Unconfined))
        gate.promoted()
        runBlocking {
            gate.launch(
                acknowledge = {
                    GuardDbStartupAcknowledger.reconcileBeforeMaintenanceServer(
                        context = ContextWrapper(null),
                        sentinelStore = sentinelStore,
                        preparedStore = preparedStore,
                        currentBootNonce = row.bootNonce,
                        reacquireStatus = { probes++; row.probe },
                    )
                },
                startMaintenance = { outcome = "maintenance" },
                resumeOrdinary = {
                    val reopened = GuardDbSentinelStore(directory, syncDirectory = { true }, validateMarker = { it.isFile })
                    outcome = if (guardDbOrdinaryHandoffDue(reopened.load(), GuardDbProcessAdmission.current())) {
                        "ordinary"
                    } else {
                        "no-handoff"
                    }
                },
                onFailure = { throw it },
            ).join()
        }
        assertEquals(row.name, row.expected, outcome)
        assertEquals(row.name, row.probes, probes)
        val reopenedPrepared = GuardDbPreparedArmStore(directory, syncDirectory = { true }, validateFile = { it.isFile })
        if (row.expected == "ordinary") {
            assertEquals(row.name, GuardDbPreparedArmLoad.Absent, reopenedPrepared.load())
            assertEquals(row.name, false, staging.exists())
            // The fence stays up in this process; the ordinary successor is the one that runs.
            assertTrue(row.name, GuardDbProcessAdmission.current() is GuardDbSentinelLoad.Valid)
        } else {
            assertTrue(row.name, sentinelStore.load() is GuardDbSentinelLoad.Valid)
            when (row.proof) {
                Proof.DURABLE, Proof.OTHER_SESSION -> assertTrue(row.name, reopenedPrepared.load() is GuardDbPreparedArmLoad.Valid)
                Proof.LEGACY_SHORT_WRITE -> assertEquals(row.name, GuardDbPreparedArmLoad.Corrupt, reopenedPrepared.load())
                else -> assertEquals(row.name, GuardDbPreparedArmLoad.Absent, reopenedPrepared.load())
            }
        }
    }

    @Test fun `a cut proof write never blocks the next one after the receipt is cleared`() {
        val directory = temporary.newFolder("rearm")
        val preparedStore = GuardDbPreparedArmStore(directory, syncDirectory = { true }, validateFile = { it.isFile })
        val staging = File(directory, ".guard-db-prepared-arm.v1.staging")
        cutProofPublisher(directory, earlierBoot, bytes = 64)
        assertEquals(listOf(64L), proofResidueSizes(directory))

        assertEquals(GuardDbPreparedArmLoad.Absent, preparedStore.load())
        assertEquals(false, preparedStore.write(prepared))
        assertTrue(preparedStore.clear(session))
        assertTrue(preparedStore.write(prepared))
        assertEquals(GuardDbPreparedArmLoad.Valid(prepared), preparedStore.load())
        assertEquals(false, staging.exists())
    }

    @Test fun `a failed directory sync after the move leaves a successor's proof staging file alone`() {
        val directory = temporary.newFolder("post-move-sync")
        val successor = File(directory, ".guard-db-prepared-arm.v1.staging")
        // The sync runs after the move released the staging name; a successor publication takes it first.
        val store = GuardDbPreparedArmStore(
            directory,
            syncDirectory = { successor.createNewFile(); false },
            validateFile = { it.isFile },
        )

        assertEquals(false, store.write(prepared))
        assertTrue("the successor's staging file was deleted", successor.exists())
    }

    /** Sizes of every prepared-proof file other than the record itself, whatever name the writer used. */
    private fun proofResidueSizes(directory: File): List<Long> = directory.listFiles()!!
        .filter { it.name.startsWith(".guard-db-prepared-arm.v1.") }
        .map { it.length() }

    /**
     * Runs the real proof publisher in a child JVM whose libc write() is interposed: the first write into
     * [directory] transfers only [bytes] bytes and the process then gets SIGKILL, so it never cleans up.
     */
    private fun cutProofPublisher(directory: File, bootNonce: String, bytes: Int) {
        assumeTrue("the write cut interposes libc and reads /proc: Linux hosts only", File("/proc/self/fd").isDirectory)
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"),
            GuardDbProofCutMain::class.java.name, directory.absolutePath, bootNonce,
        ).apply {
            environment()["LD_PRELOAD"] = shim.absolutePath
            environment()["CUT_PATH"] = directory.absolutePath + "/"
            environment()["CUT_BYTES"] = bytes.toString()
            redirectErrorStream(true)
        }.start()
        try {
            assertTrue("publisher did not end within 60 s", process.waitFor(60, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().readText()
            // 128 + SIGKILL: the cut happened inside the publisher, before it could return or clean up.
            assertEquals("publisher was not cut: $output", 137, process.exitValue())
        } finally {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }

    private val shim: File by lazy {
        val source = temporary.newFile("write-cut.c").apply { writeText(WRITE_CUT_SHIM) }
        val library = File(temporary.root, "write-cut.so")
        val compile = ProcessBuilder("cc", "-shared", "-fPIC", "-o", library.absolutePath, source.absolutePath, "-ldl")
            .redirectErrorStream(true).start()
        try {
            assertTrue("cc did not end within 60 s", compile.waitFor(60, TimeUnit.SECONDS))
            val output = compile.inputStream.bufferedReader().readText()
            assertEquals("cc failed: $output", 0, compile.exitValue())
        } finally {
            compile.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
        library
    }

    private companion object {
        val WRITE_CUT_SHIM = """
            #define _GNU_SOURCE
            #include <dlfcn.h>
            #include <signal.h>
            #include <stdio.h>
            #include <stdlib.h>
            #include <string.h>
            #include <unistd.h>

            static int under_cut_path(int fd) {
                const char *want = getenv("CUT_PATH");
                char link[64], path[4096];
                if (!want) return 0;
                snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
                ssize_t n = readlink(link, path, sizeof path - 1);
                if (n <= 0) return 0;
                path[n] = 0;
                return strncmp(path, want, strlen(want)) == 0;
            }

            ssize_t write(int fd, const void *buf, size_t count) {
                static ssize_t (*real_write)(int, const void *, size_t);
                if (!real_write) real_write = (ssize_t (*)(int, const void *, size_t)) dlsym(RTLD_NEXT, "write");
                if (under_cut_path(fd)) {
                    size_t keep = (size_t) atoi(getenv("CUT_BYTES"));
                    size_t done = 0;
                    if (keep > count) _exit(3); /* the record is shorter than the requested cut */
                    while (done < keep) {
                        ssize_t n = real_write(fd, (const char *) buf + done, keep - done);
                        if (n <= 0) _exit(4);
                        done += (size_t) n;
                    }
                    kill(getpid(), SIGKILL);
                    pause();
                }
                return real_write(fd, buf, count);
            }
        """.trimIndent()
    }
}

/** The child JVM: writes the real prepared proof into the fixture directory until the write shim kills it. */
object GuardDbProofCutMain {
    @JvmStatic fun main(args: Array<String>) {
        val prepared = GuardDbPreparedArm(
            session = "1".repeat(64),
            bootNonce = args[1],
            aBytes = 4L,
            aSha256 = "a".repeat(64),
            aVersionCode = 568L,
            aContractMinimum = 11,
            aContractMaximum = 14,
            aSchema = 14,
            bBytes = 4L,
            bSha256 = "b".repeat(64),
            bVersionCode = 569L,
            bContractMinimum = 11,
            bContractMaximum = 15,
            bSchema = 15,
            databaseBytes = 4096L,
            databaseSha256 = "3".repeat(64),
            databaseSchema = 14,
            appStateRows = 37L,
            orderedAppStateSha256 = "4".repeat(64),
            settingsSemanticSha256 = "5".repeat(64),
            overallBudgetMs = 1_800_000L,
            settingsAuthorityVersion = GuardDbSettingsAuthority.VERSION,
            settingsAuthorityBytes = 3L,
            settingsAuthoritySha256 = "c".repeat(64),
            securityAuthorityEpoch = 41L,
        )
        val written = GuardDbPreparedArmStore(File(args[0]), syncDirectory = { true }, validateFile = { it.isFile })
            .write(prepared)
        println("publisher returned $written without being cut")
    }
}
