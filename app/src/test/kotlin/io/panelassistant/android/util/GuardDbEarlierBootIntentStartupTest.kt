package io.panelassistant.android.util

import android.content.ContextWrapper
import io.panelassistant.android.guardDbOrdinaryHandoffDue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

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

    private enum class Proof { NONE, DURABLE, CUT_SHORT_WRITE }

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
            Row("earlier-boot INTENT, proof written before the promotion, helper EMPTY",
                intent, Proof.DURABLE, thisBoot, empty, "ordinary", 1),
            Row("earlier-boot INTENT, proof write cut after a short write, helper EMPTY",
                intent, Proof.CUT_SHORT_WRITE, thisBoot, empty, "ordinary", 1),
            Row("earlier-boot INTENT, boot identity unreadable, helper EMPTY",
                intent, Proof.NONE, null, empty, "ordinary", 1),
            Row("same-boot INTENT, helper EMPTY (control)",
                intent.copy(bootNonce = thisBoot), Proof.CUT_SHORT_WRITE, thisBoot, empty, "ordinary", 1),
            Row("earlier-boot INTENT, helper unreachable", intent, Proof.DURABLE, thisBoot, unreachable, "maintenance", 1),
            Row("earlier-boot BASELINE_READY stays bound to its boot",
                baseline, Proof.DURABLE, thisBoot, empty, "maintenance", 0),
            Row("same-boot BASELINE_READY, helper EMPTY waits for the second approval (control)",
                baseline.copy(bootNonce = thisBoot), Proof.DURABLE, thisBoot, empty, "maintenance", 1),
        )
        rows.forEachIndexed { index, row ->
            val directory = temporary.newFolder("row-$index")
            val sentinelStore = GuardDbSentinelStore(directory, syncDirectory = { true }, validateMarker = { it.isFile })
            val preparedStore = GuardDbPreparedArmStore(directory, syncDirectory = { true }, validateFile = { it.isFile })
            val staging = File(directory, ".guard-db-prepared-arm.v1.staging")
            assertTrue(row.name, sentinelStore.write(row.sentinel.copy(state = GuardDbSentinelState.INTENT)))
            when (row.proof) {
                Proof.NONE -> Unit
                Proof.DURABLE -> assertTrue(row.name, preparedStore.write(prepared.copy(bootNonce = row.sentinel.bootNonce)))
                Proof.CUT_SHORT_WRITE -> writeFsynced(staging, encodeGuardDbPreparedArm(prepared).copyOf(64))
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
                assertEquals(row.name, row.proof == Proof.DURABLE, reopenedPrepared.load() is GuardDbPreparedArmLoad.Valid)
            }
        }
    }

    @Test fun `a cut proof write never blocks the next one after the receipt is cleared`() {
        val directory = temporary.newFolder("rearm")
        val preparedStore = GuardDbPreparedArmStore(directory, syncDirectory = { true }, validateFile = { it.isFile })
        val staging = File(directory, ".guard-db-prepared-arm.v1.staging")
        writeFsynced(staging, encodeGuardDbPreparedArm(prepared).copyOf(64))

        assertEquals(GuardDbPreparedArmLoad.Absent, preparedStore.load())
        assertEquals(false, preparedStore.write(prepared))
        assertTrue(preparedStore.clear(session))
        assertTrue(preparedStore.write(prepared))
        assertEquals(GuardDbPreparedArmLoad.Valid(prepared), preparedStore.load())
        assertEquals(false, staging.exists())
    }

    private fun writeFsynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    }
}
