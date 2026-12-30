package io.panelassistant.android.device.profile

import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.*
import org.junit.Test

class ManagedRollbackReassignmentTest {
    @Test fun healthyRestoredPinCanBeReassigned() {
        val directory = scratchDirectory("reassigned-pin").toFile()
        try {
            val preferences = TransientProfilePreferences()
            val facts = DeviceFacts("test-panel", "test-device", "fw-1")
            val bundled = mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true)))
            fun registry() = RuntimeProfileRegistry(directory, preferences, { bundled }, facts, "1.1.0", { 0L })
            val working = ProfileYaml.serialize(testProfileDocument(version = "1.0.0", facts = facts))
            val upgrade = ProfileYaml.serialize(testProfileDocument(version = "1.0.1", facts = facts))
            var owner = registry()
            var restarts = 0
            fun assign(sequence: Long, body: String) = owner.managedApply(
                "installation:panel", sequence.toString().repeat(64), sequence, body, null,
                { true }, { true }, { restarts += 1; true },
            ).receipt!!

            owner.resolveForStartup()
            assertTrue(owner.markResolvedStartupHealthy())
            val first = assign(1, working)
            assertEquals("pending", first.state)
            owner = registry()
            val start = owner.resolveForStartup()
            assertEquals(first.ref, start.summary.ref)
            assertTrue(owner.markActivationHealthy(start.activationGeneration!!))
            assertEquals("applied", assign(2, working).state)
            assertEquals(1, restarts)

            val next = assign(3, upgrade)
            assertEquals("pending", next.state)
            owner = registry()
            val attempted = owner.resolveForStartup()
            assertEquals(next.ref, attempted.summary.ref)
            assertNotNull(attempted.activationGeneration)
            // Lose the process before its startup health report.
            owner = registry()
            assertEquals(first.ref, owner.resolveForStartup().summary.ref)
            assertTrue(owner.markResolvedStartupHealthy())
            assertEquals("rolled_back", owner.managedStatus().receipt!!.state)
            assertEquals(first.ref, owner.status().active!!.ref)
            assertEquals(ProfileSelection.Pinned(start.summary.ref), owner.status().selection)

            // A restored revision with no recorded healthy start proves nothing.
            val proven = preferences.getString("active_ref", "")
            assertTrue(preferences.put("active_ref" to null))
            assertEquals("rejected", assign(4, working).state)
            assertEquals(ProfileActivationPhase.ROLLED_BACK, owner.status().activation.phase)
            assertTrue(preferences.put("active_ref" to proven))

            val reply = assign(5, working)
            assertEquals(2, restarts)
            val persisted = registry().managedStatus().receipt!!
            assertEquals(reply, persisted)
            assertEquals(5L, persisted.sequence)
            assertEquals(first.ref, persisted.ref)
            assertEquals("reassigning the healthy running revision, error=${persisted.error}", "applied", persisted.state)
            assertEquals(ProfileActivationPhase.ACTIVE, owner.status().activation.phase)
        } finally {
            directory.deleteRecursively()
        }
    }
}
