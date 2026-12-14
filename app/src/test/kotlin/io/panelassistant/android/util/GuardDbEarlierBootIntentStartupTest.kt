package io.panelassistant.android.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The fresh maintenance-service startup after a reboot: the startup gate runs the acknowledgement's custody
 * decision and then either resumes an ordinary process or opens the maintenance listener. An INTENT never
 * reached helper custody, and the maintenance commit and cancel actions accept only later states, so an
 * INTENT that opens the listener is a panel that cannot get back to its dashboard.
 */
class GuardDbEarlierBootIntentStartupTest {
    private val thisBoot = "3".repeat(64)
    private val earlierBoot = "2".repeat(64)

    private val intent = GuardDbStartupSentinel(
        state = GuardDbSentinelState.INTENT,
        session = "1".repeat(64),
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
        securityAuthorityEpoch = 42L,
        httpPort = 8888,
    )

    private class Row(
        val name: String,
        val sentinel: GuardDbStartupSentinel,
        val bootNonce: String?,
        val probe: GuardDbMaintenanceClient.StatusProbe,
        val clears: Boolean,
        val expected: String,
        val probes: Int,
        val cleared: Int,
    )

    @Test fun `an INTENT from an earlier boot with an EMPTY helper returns to the dashboard`() {
        val empty = GuardDbMaintenanceClient.StatusProbe.Valid(status(GuardDbMaintenanceProtocol.Phase.EMPTY))
        val custody = GuardDbMaintenanceClient.StatusProbe.Valid(status(GuardDbMaintenanceProtocol.Phase.STAGING))
        val baseline = intent.copy(state = GuardDbSentinelState.BASELINE_READY)
        val rows = listOf(
            Row("earlier-boot INTENT, helper EMPTY", intent, thisBoot, empty, true, "ordinary", 1, 1),
            Row("same-boot INTENT, helper EMPTY (control)", intent.copy(bootNonce = thisBoot), thisBoot, empty, true, "ordinary", 1, 1),
            Row("earlier-boot INTENT, boot identity unreadable", intent, null, empty, true, "ordinary", 1, 1),
            Row("earlier-boot INTENT, receipt cannot be cleared", intent, thisBoot, empty, false, "maintenance", 1, 1),
            Row("earlier-boot INTENT, helper not EMPTY", intent, thisBoot, custody, true, "maintenance", 1, 0),
            Row("earlier-boot INTENT, helper unreachable", intent, thisBoot,
                GuardDbMaintenanceClient.StatusProbe.Unreachable, true, "maintenance", 1, 0),
            Row("earlier-boot BASELINE_READY stays bound to its boot", baseline, thisBoot, empty, true, "maintenance", 0, 0),
            Row("same-boot BASELINE_READY with custody is held for reconciliation",
                baseline.copy(bootNonce = thisBoot), thisBoot, custody, true, "held", 1, 0),
        )
        rows.forEach { row ->
            var probes = 0
            var cleared = 0
            var outcome = "none"
            val decision = guardDbStartupCustody(
                sentinel = row.sentinel,
                currentBootNonce = row.bootNonce,
                reacquireStatus = { probes++; row.probe },
                clearSession = { session ->
                    assertEquals(row.name, row.sentinel.session, session)
                    cleared++
                    row.clears
                },
            )
            if (decision is GuardDbStartupCustody.Held) {
                outcome = "held"
            } else {
                val gate = GuardDbMaintenanceStartupGate(CoroutineScope(Dispatchers.Unconfined))
                gate.promoted()
                runBlocking {
                    gate.launch(
                        acknowledge = { (decision as GuardDbStartupCustody.Settled).resumeOrdinary },
                        startMaintenance = { outcome = "maintenance" },
                        resumeOrdinary = { outcome = "ordinary" },
                        onFailure = { throw it },
                    ).join()
                }
            }
            assertEquals(row.name, row.expected, outcome)
            assertEquals(row.name, row.probes, probes)
            assertEquals(row.name, row.cleared, cleared)
        }
    }

    private fun status(phase: GuardDbMaintenanceProtocol.Phase) = GuardDbMaintenanceProtocol.Status(
        generation = if (phase == GuardDbMaintenanceProtocol.Phase.EMPTY) 0L else 1L,
        phase = phase,
        session = null,
        bootNonce = null,
        role = null,
        apkSha256 = null,
        versionCode = null,
        schema = null,
        baselineAppStateCount = 0L,
        error = null,
    )
}
