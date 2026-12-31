package io.panelassistant.android

import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.OfflineRelayAccess
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies the mains-relay safety invariants of [OfflineRelayController], [RelayControllerOfflineAccess],
 * and [OfflineRelayControls] without requiring a Home Assistant session.
 */
class OfflineRelayControlsTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeRelayAccess(
        override val declaredCount: Int,
        private val readFn: (Int) -> Boolean?,
        private val setFn: (Int, Boolean) -> Boolean,
    ) : OfflineRelayAccess {
        val reads = mutableListOf<Int>()
        val writes = mutableListOf<Pair<Int, Boolean>>()
        override fun read(n: Int): Boolean? {
            reads += n
            return readFn(n)
        }
        override fun set(n: Int, on: Boolean): Boolean {
            writes += n to on
            return setFn(n, on)
        }
    }

    @Test fun `profile without relays declares zero offline buttons`() {
        val profile = BundledProfileFixtures.profile("nspanel-pro")
        val relay = RelayController(profile)
        val access = RelayControllerOfflineAccess({ profile }, relay)
        assertEquals(0, access.declaredCount)
    }

    @Test fun `refresh reads every declared relay and never writes at startup`() = runBlocking {
        val state = mutableMapOf(1 to false, 2 to true)
        val access = FakeRelayAccess(
            declaredCount = 2,
            readFn = { state[it] },
            setFn = { n, on -> state[n] = on; true },
        )
        val observed = mutableMapOf<Int, OfflineRelaySlotState>()
        val controller = OfflineRelayController(
            access = access,
            scope = this,
            io = Dispatchers.Unconfined,
            main = Dispatchers.Unconfined,
        ) { n, slot, _ -> observed[n] = slot }

        controller.refreshAll()?.join()

        assertEquals(listOf(1, 2), access.reads)
        assertTrue("startup refresh must never switch a relay", access.writes.isEmpty())
        assertEquals(OfflineRelaySlotState.Known(false), observed[1])
        assertEquals(OfflineRelaySlotState.Known(true), observed[2])
    }

    @Test fun `unreadable relay shows no ON or OFF state and refuses to switch`() = runBlocking {
        var readable = false
        val access = FakeRelayAccess(
            declaredCount = 1,
            readFn = { if (readable) false else null },
            setFn = { _, _ -> true },
        )
        val observed = mutableMapOf<Int, OfflineRelaySlotState>()
        val controller = OfflineRelayController(
            access = access,
            scope = this,
            io = Dispatchers.Unconfined,
            main = Dispatchers.Unconfined,
        ) { n, slot, _ -> observed[n] = slot }

        controller.refreshAll()?.join()
        assertEquals(OfflineRelaySlotState.Unavailable, observed[1])
        val text = OfflineRelayControls.buttonText(
            label = "Ceiling",
            state = observed[1]!!,
            onWord = "On",
            offWord = "Off",
            unavailableWord = "Unavailable",
        )
        assertEquals("Ceiling · Unavailable", text)
        assertFalse(text.contains("On"))
        assertFalse(text.contains("Off"))

        controller.toggle(1)?.join()
        assertTrue("must refuse to switch an unreadable relay", access.writes.isEmpty())
    }

    @Test fun `relay that becomes unreadable before tap refuses write and clears state`() = runBlocking {
        var readable = true
        val access = FakeRelayAccess(
            declaredCount = 1,
            readFn = { if (readable) false else null },
            setFn = { _, _ -> true },
        )
        val observed = mutableMapOf<Int, OfflineRelaySlotState>()
        val controller = OfflineRelayController(
            access = access,
            scope = this,
            io = Dispatchers.Unconfined,
            main = Dispatchers.Unconfined,
        ) { n, slot, _ -> observed[n] = slot }

        controller.refreshAll()?.join()
        assertEquals(OfflineRelaySlotState.Known(false), observed[1])

        // Relay stops reading back right before the user taps.
        readable = false
        controller.toggle(1)?.join()

        assertTrue("must never call set when live pre-write read-back fails", access.writes.isEmpty())
        assertEquals(OfflineRelaySlotState.Unavailable, observed[1])
    }

    @Test fun `shown state comes solely from post-write read-back, never assumed from write`() = runBlocking {
        // Hardware ignores the write (stays false even when set(1, true) returns true).
        val access = FakeRelayAccess(
            declaredCount = 1,
            readFn = { false },
            setFn = { _, _ -> true },
        )
        val observed = mutableMapOf<Int, OfflineRelaySlotState>()
        val controller = OfflineRelayController(
            access = access,
            scope = this,
            io = Dispatchers.Unconfined,
            main = Dispatchers.Unconfined,
        ) { n, slot, _ -> observed[n] = slot }

        controller.refreshAll()?.join()
        controller.toggle(1)?.join()

        assertEquals(listOf(1 to true), access.writes)
        assertEquals(
            "UI must display actual read-back (false), not optimistic !current (true)",
            OfflineRelaySlotState.Known(false),
            observed[1],
        )
    }

    @Test fun `real RelayController toggles sysfs relay offline and reconciles`() = runBlocking {
        val sysfs = temp.newFolder("strelay")
        val relay1 = File(sysfs, "relay1").apply { writeText("0") }
        val relay2 = File(sysfs, "relay2").apply { writeText("1") }
        val profile = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        val controller = RelayController(
            profile = profile,
            relayFile = { path ->
                if (path == "/sys/class/strelay") sysfs
                else File(sysfs, path.removePrefix("/sys/class/strelay/"))
            },
        )
        val reconciled = mutableListOf<Int>()
        val access = RelayControllerOfflineAccess({ profile }, controller) { reconciled += it }
        assertEquals(2, access.declaredCount)

        val observed = mutableMapOf<Int, OfflineRelaySlotState>()
        val ui = OfflineRelayController(
            access = access,
            scope = this,
            io = Dispatchers.Unconfined,
            main = Dispatchers.Unconfined,
        ) { n, slot, _ -> observed[n] = slot }

        ui.refreshAll()?.join()
        assertEquals(OfflineRelaySlotState.Known(false), observed[1])
        assertEquals(OfflineRelaySlotState.Known(true), observed[2])
        assertEquals("0", relay1.readText().trim())
        assertEquals("1", relay2.readText().trim())
        assertTrue(reconciled.isEmpty())

        ui.toggle(1)?.join()
        assertEquals("1", relay1.readText().trim())
        assertEquals(OfflineRelaySlotState.Known(true), observed[1])
        assertEquals(listOf(1), reconciled)

        ui.toggle(2)?.join()
        assertEquals("0", relay2.readText().trim())
        assertEquals(OfflineRelaySlotState.Known(false), observed[2])
        assertEquals(listOf(1, 2), reconciled)
    }

    @Test fun `labels use cached Panel Assistant label and fall back to Relay N`() {
        val cached = mapOf(1 to "Ceiling light", 2 to "  ")
        assertEquals("Ceiling light", OfflineRelayControls.labelFor(1, cached) { "Relay $it" })
        assertEquals("Relay 2", OfflineRelayControls.labelFor(2, cached) { "Relay $it" })
        assertEquals("Relay 3", OfflineRelayControls.labelFor(3, cached) { "Relay $it" })
    }

    @Test fun `offline admission eligibility covers unreachable outcomes and excludes auth or version gates`() {
        assertTrue(OfflineRelayControls.showOnAdmissionOutcome(AdmissionOutcome.TRANSPORT_FAILED))
        assertTrue(OfflineRelayControls.showOnAdmissionOutcome(AdmissionOutcome.DASHBOARD_LIST_UNREADABLE))
        assertTrue(OfflineRelayControls.showOnAdmissionOutcome(AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED))
        assertTrue(OfflineRelayControls.showOnAdmissionOutcome(AdmissionOutcome.VERSION_UNVERIFIABLE))
        assertFalse(OfflineRelayControls.showOnAdmissionOutcome(AdmissionOutcome.SIGN_IN_REQUIRED))
        assertFalse(OfflineRelayControls.showOnAdmissionOutcome(AdmissionOutcome.CREDENTIAL_REFUSED))
        assertFalse(OfflineRelayControls.showOnAdmissionOutcome(null))
    }

    @Test fun `cold offline mount rebinds when BuiltinDashboard publishes relays later`() = runBlocking {
        BuiltinDashboard.setOfflineRelays(null)
        val mounted = mutableListOf<Int>()
        var labelRefreshes = 0
        val access = FakeRelayAccess(
            declaredCount = 2,
            readFn = { it == 1 },
            setFn = { _, _ -> true },
        )
        val lifecycle = OfflineRelayMountLifecycle(
            parentScope = this,
            readAccess = BuiltinDashboard::offlineRelays,
            main = Dispatchers.Unconfined,
            onMount = { bound, _ -> mounted += bound.declaredCount },
            onLabelsChanged = { labelRefreshes++ },
        )
        try {
            lifecycle.onAttached()
            assertTrue("nothing mounted before service publishes relays", mounted.isEmpty())

            BuiltinDashboard.setOfflineRelays(access)
            assertEquals("late publication mounts buttons once", listOf(2), mounted)

            // Repeated publication does not double-mount.
            BuiltinDashboard.setOfflineRelays(access)
            assertEquals(listOf(2), mounted)
        } finally {
            lifecycle.onDetached()
            BuiltinDashboard.setOfflineRelays(null)
        }
    }

    @Test fun `discarded mount registers no listeners and detach unsubscribes cleanly`() = runBlocking {
        val factListeners = mutableSetOf<(Set<String>) -> Unit>()
        val accessListeners = mutableSetOf<(OfflineRelayAccess?) -> Unit>()
        var labelRefreshes = 0
        val access = FakeRelayAccess(declaredCount = 1, readFn = { false }, setFn = { _, _ -> true })
        val lifecycle = OfflineRelayMountLifecycle(
            parentScope = this,
            readAccess = { access },
            subscribeAccess = { accessListeners += it },
            unsubscribeAccess = { accessListeners -= it },
            subscribeFacts = { factListeners += it },
            unsubscribeFacts = { factListeners -= it },
            main = Dispatchers.Unconfined,
            onMount = { _, _ -> },
            onLabelsChanged = { labelRefreshes++ },
        )

        // Never attached: zero listeners retained.
        assertTrue(factListeners.isEmpty())
        assertTrue(accessListeners.isEmpty())

        lifecycle.onAttached()
        assertEquals(1, factListeners.size)
        val afterAttach = labelRefreshes
        factListeners.toList().forEach { it(setOf(PanelAssistantHaFactsProtocol.RELAY_LABELS)) }
        assertEquals(afterAttach + 1, labelRefreshes)

        lifecycle.onDetached()
        assertTrue("detach must remove facts listener", factListeners.isEmpty())
        assertTrue("detach must remove access listener", accessListeners.isEmpty())
    }
}
