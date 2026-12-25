package io.panelassistant.android.util

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Looper
import android.test.mock.MockPackageManager
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.GuardDbMaintenanceService
import io.panelassistant.android.dashboard.DatabaseRestoreGuardBinding
import io.panelassistant.android.dashboard.DatabaseRestoreResult
import io.panelassistant.android.dashboard.DatabaseRestoreTransaction
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.guardDbOrdinaryHandoffDue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A fresh maintenance-service startup after a reboot, through the production acknowledgement over real
 * receipt and prepared-proof stores, the startup gate, and the service's ordinary-successor handoff test.
 * An INTENT never reached helper custody, and the mounted commit and cancel actions accept only later states
 * (GuardDbMaintenanceServerRoutesTest), so an INTENT that is not settled here keeps the panel off its dashboard.
 * One case is the fresh process after a finished run instead, in the same boot.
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

    /** The service's own startup: only the helper's replies, the alarm and the process exit are substituted. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `the maintenance service settles its run with the helper before it restarts`() {
        fun start(status: String, keepsFence: Boolean = true): Triple<List<String>, Boolean, List<String>> {
            val directory = temporary.newFolder()
            val cutProof = File(directory, "guard-db-prepared-arm.v1").apply { writeText("cut") }
            val asked = mutableListOf<String>()
            val restart = mutableListOf<String>()
            GuardDbProcessAdmission.update(GuardDbSentinelLoad.Valid(intent))
            val service = GuardDbMaintenanceService().apply {
                publishSuccessorAlarm = { restart += "alarm" }
                exitProcess = { restart += "exit" }
            }
            withHelper({ command ->
                asked += command
                if (!keepsFence) GuardDbProcessAdmission.update(GuardDbSentinelLoad.Absent)
                status
            }) {
                service.startup.promoted()
                runBlocking {
                    service.settleStartup(object : ContextWrapper(null) {
                        override fun getNoBackupFilesDir() = directory
                    }, intent).join()
                }
            }
            return Triple(asked, cutProof.exists(), restart)
        }
        val empty = "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0"
        Looper.beginMainLooperTest()
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            assertEquals("settled", Triple(listOf("GUARDSTATUS"), false, listOf("alarm", "exit")), start(empty))
            assertEquals("not settled", Triple(listOf("GUARDSTATUS"), true, emptyList<String>()), start("unreadable"))
            assertEquals("settled, but the fence is no longer this process's",
                Triple(listOf("GUARDSTATUS"), false, emptyList<String>()), start(empty, keepsFence = false))
        } finally {
            Dispatchers.resetMain()
            Looper.endMainLooperTest()
        }
    }

    /** Answers the process-wide helper client, which production reaches without a parameter. */
    private fun withHelper(reply: (String) -> String?, block: () -> Unit) {
        val field = GuardDbMaintenanceClient::class.java.getDeclaredField("transport").apply { isAccessible = true }
        val real = field.get(GuardDbMaintenance.client) as GuardDbMaintenanceTransport
        field.set(GuardDbMaintenance.client, object : GuardDbMaintenanceTransport by real {
            override fun send(command: String) = reply(command)
        })
        try { block() } finally { field.set(GuardDbMaintenance.client, real) }
    }

    @Test fun `a foreign pending proof keeps the INTENT even when another record prevents reconciliation`() {
        val foreign = encodeGuardDbPreparedArm(prepared.copy(session = "9".repeat(64)))
        val local = encodeGuardDbPreparedArm(prepared)
        val empty = GuardDbMaintenanceClient.StatusProbe.Valid(
            GuardDbMaintenanceProtocol.parseStatus("OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0")!!,
        )
        for (bytes in listOf(local, local.copyOf(64))) {
            val directory = temporary.newFolder()
            val receipts = GuardDbSentinelStore(directory, syncDirectory = { true }, validateMarker = { it.isFile })
            val proofs = GuardDbPreparedArmStore(directory, syncDirectory = { true }, validateFile = { it.isFile })
            assertTrue(receipts.write(intent))
            val record = File(directory, "guard-db-prepared-arm.v1").apply { writeBytes(bytes) }
            val pending = File(directory, ".guard-db-prepared-arm.v1.pending").apply { writeBytes(foreign) }
            GuardDbProcessAdmission.update(receipts.load())

            var probes = 0
            val ordinary = GuardDbStartupAcknowledger.reconcileBeforeMaintenanceServer(
                ContextWrapper(null), receipts, proofs, thisBoot, reacquireStatus = { probes++; empty },
            )
            assertEquals(1, probes)
            assertEquals(false, ordinary)
            assertEquals(GuardDbSentinelLoad.Valid(intent), receipts.load())
            assertTrue(record.readBytes().contentEquals(bytes))
            assertTrue(pending.readBytes().contentEquals(foreign))
        }
    }

    /**
     * The helper finished and version A is installed again. This start may lift the fence only when the installed
     * APK, the database restore receipt and the prepared proof all belong to the run that raised it.
     */
    @Test fun `a finalized run hands over to an ordinary process only when everything on disk belongs to it`() {
        val otherSession = "9".repeat(64)
        fun start(
            case: String,
            ordinary: Boolean,
            installedApk: String = "version A",
            restoreSession: String = session,
            proofSession: String = session,
        ) {
            val directory = temporary.newFolder()
            val apk = File(directory, "base.apk").apply { writeText("version A") }
            val versionA = BuildConfig.VERSION_CODE.toLong()
            val armed = intent.copy(
                state = GuardDbSentinelState.ARMED, bootNonce = thisBoot,
                aSha256 = BundledHelperShellFixtures.sha256(apk), aVersionCode = versionA, bVersionCode = versionA + 1,
            )
            val proof = prepared.copy(
                session = proofSession, bootNonce = thisBoot,
                aSha256 = armed.aSha256, aVersionCode = versionA, bVersionCode = versionA + 1,
            )
            apk.writeText(installedApk)
            fun receipts() = GuardDbSentinelStore(directory, syncDirectory = { true }, validateMarker = { it.isFile })
            fun proofs() = GuardDbPreparedArmStore(directory, syncDirectory = { true }, validateFile = { it.isFile })
            assertTrue(case, receipts().write(armed.copy(state = GuardDbSentinelState.INTENT)))
            assertTrue(case, proofs().write(proof))
            assertTrue(case, receipts().promoteBaselineReady(session) && receipts().promoteArmed(session))
            val database = File(directory, EntityCatalogStore.DATABASE_NAME).apply { writeText("schema15") }
            val recovery = File(directory, "recovery").apply { writeText("schema14") }
            val restored = DatabaseRestoreTransaction(database, DatabaseRestoreGuardBinding(restoreSession, 16L))
                .restore(recovery, sourceSchema = 15, stagedSchema = 14, checkpoint = { true })
            assertTrue(case, restored is DatabaseRestoreResult.Restored)
            GuardDbProcessAdmission.update(receipts().load())
            val context = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
                override fun getApplicationInfo() = ApplicationInfo().apply { sourceDir = apk.path }
                override fun getDatabasePath(name: String) = File(directory, name)
            }
            val finalized = GuardDbMaintenanceProtocol.Status(
                generation = 20L,
                phase = GuardDbMaintenanceProtocol.Phase.FINALIZED,
                session = session,
                bootNonce = thisBoot,
                role = GuardDbMaintenanceProtocol.Role.A,
                apkSha256 = armed.aSha256,
                versionCode = versionA,
                schema = 14,
                baselineAppStateCount = 37L,
                error = null,
                outcome = GuardDbMaintenanceProtocol.Outcome.CANARY_PASSED,
                overallDeadlineElapsedMs = 1_800_000L,
                forwardDeadlineElapsedMs = 1_320_000L,
            )

            val left = GuardDbStartupAcknowledger.reconcileBeforeMaintenanceServer(
                context, receipts(), proofs(), thisBoot,
                reacquireStatus = { GuardDbMaintenanceClient.StatusProbe.Valid(finalized) },
            )

            assertEquals("$case: startup leaves maintenance", ordinary, left)
            assertEquals("$case: ordinary process is due", ordinary,
                guardDbOrdinaryHandoffDue(receipts().load(), GuardDbProcessAdmission.current()))
            assertEquals(case, if (ordinary) GuardDbSentinelLoad.Absent else GuardDbSentinelLoad.Valid(armed), receipts().load())
            assertEquals(case, if (ordinary) GuardDbPreparedArmLoad.Absent else GuardDbPreparedArmLoad.Valid(proof), proofs().load())
            // The restore receipt settles before the proof is judged, so a foreign proof says nothing about it.
            if (proofSession == session) {
                assertEquals("$case: restore receipt remains", !ordinary, DatabaseRestoreTransaction(database).hasRestoreEvidence())
            }
        }

        start("everything belongs to the finished run", ordinary = true)
        start("the installed APK is not the finalized A", ordinary = false, installedApk = "another build")
        start("the restore receipt belongs to another run", ordinary = false, restoreSession = otherSession)
        start("the prepared proof belongs to another run", ordinary = false, proofSession = otherSession)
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
                            val record = fixture.root.resolve("data/local/.hapaneld-helper.legacy-takeover")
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
        // Wait for --supervise to publish its PID atomically before GUARDSELF fails, so stop_spawned
        // cannot race ahead of --supervise startup under load while polls=1 stays fast.
        val helper = BundledHelperShellFixtures.fakeHelper(build, candidate = true, starts = true)
            .replace("#!/bin/sh\n", """#!/bin/sh
                if [ "${'$'}1" = --supervise ]; then
                  printf '%s\n' "${'$'}${'$'}" > '${pidFile.absolutePath}.tmp' &&
                    mv '${pidFile.absolutePath}.tmp' '${pidFile.absolutePath}'
                  exec sleep 30
                fi
                if [ "${'$'}1" = --request ] && [ "${'$'}2" = GUARDSELF ]; then
                  waited=0
                  while [ ! -s '${pidFile.absolutePath}' ] && [ "${'$'}waited" -lt 200 ]; do
                    sleep 0.05
                    waited=${'$'}((waited + 1))
                  done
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
            var spawnedPid = ""
            try {
                assertEquals(1, BundledHelperShellFixtures.runTakeoverCommand(command))
                assertTrue("resume must have spawned --supervise before failing GUARDSELF", pidFile.isFile)
                spawnedPid = pidFile.readText().trim()
                assertTrue(spawnedPid.isNotEmpty() && spawnedPid.all(Char::isDigit))
                assertFalse("failed resume must stop its own spawned supervisor", File("/proc/$spawnedPid").isDirectory)
                assertFalse("failed resume must release the helper transaction lock",
                    File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())
            } finally {
                if (spawnedPid.isNotEmpty() && spawnedPid.all(Char::isDigit)) {
                    ProcessBuilder("kill", "-9", spawnedPid).start().waitFor()
                }
            }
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
                  printf '%s\n' "${'$'}${'$'}" > '${pidFile.absolutePath}.tmp' &&
                    mv '${pidFile.absolutePath}.tmp' '${pidFile.absolutePath}'
                  if [ -f '${allowReady.absolutePath}' ]; then exit 0; fi
                  exec sleep 30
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
                assertTrue(spawnedPid.isNotEmpty() && spawnedPid.all(Char::isDigit))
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
                  printf '%s\n' "${'$'}${'$'}" > '${pidFile.absolutePath}.tmp' &&
                    mv '${pidFile.absolutePath}.tmp' '${pidFile.absolutePath}'
                  if [ -f '${allowReady.absolutePath}' ]; then exit 0; fi
                  exec sleep 30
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
                  if [ -n "${'$'}sp" ] && [ -d "/proc/${'$'}sp" ]; then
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
                assertTrue(spawnedPid.isNotEmpty() && spawnedPid.all(Char::isDigit))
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
                GuardDbWriteCut.run(temporary.root, directory, GuardDbProofCutMain::class.java, row.sentinel.bootNonce, bytes = 64)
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
        GuardDbWriteCut.run(temporary.root, directory, GuardDbProofCutMain::class.java, earlierBoot, bytes = 64)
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
