package io.panelassistant.android

import android.os.Handler
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class DashboardEntityFilterAppliedTest {
    private val prepared = PreparedEntityFilter("enabled:prepared", listOf("light.one"), EntityFilterProtocol.hash(listOf("light.one")), Result.success("prepared script"))
    private val pending = "b".repeat(16)
    private val origins = setOf("https://ha.example")

    private fun gate(
        authority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)? = null,
        supported: Boolean = true,
        register: (DashboardSurface, String, Set<String>) -> Unit = { _, _, _ -> },
    ) = DashboardEntityGate(
        activity = EntityHoldRig.allocate(AppCompatActivity::class.java),
        main = EntityHoldRig.allocate(Handler::class.java),
        scope = CoroutineScope(Dispatchers.Unconfined),
        statusScreens = EntityHoldRig.allocate(DashboardStatusScreens::class.java),
        host = object : DashboardEntityGate.Host {
            override val activityOwner = 0L
            override val destroyed = false
            override val screenAwake = true
            override fun buildAndLoad(config: Config) = Unit
            override fun teardownWeb() = Unit
            override fun reconcile() = Unit
        },
        documentStartSupported = { supported },
        appliedAuthority = authority,
        registerDocumentStart = register,
    )

    private fun config(automatic: Boolean = false) = Config(fakePreferences(initial = mapOf(
        "dashboard_entity_learning" to automatic,
    )).instance)

    private fun install(gate: DashboardEntityGate, config: Config = config()) =
        gate.installDocumentStartFilter(EntityHoldRig.allocate(SystemDashboardSurface::class.java), config, origins)

    @Test fun missingIndependentAuthorityNeverPublishesEvenAfterSuccessfulRegistration() {
        val gate = gate()
        gate.configureEntityFilter(config(), prepared)
        install(gate)
        assertNull(gate.captureObserverApplied(gate.entityFilterLease))
        gate.stopLease()
    }

    @Test fun prospectiveSupplierUsesRegisteredPreparedSetAndIndependentCurrentFactsOffMain() {
        val facts = AtomicReference(EntityFilterAppliedAuthority("server", pending))
        val suppliedIds = prepared.ids.toMutableList()
        var registrations = 0
        val gate = gate(authority = { facts.get() }, register = { _, script, installedOrigins ->
            assertEquals("prepared script", script)
            assertEquals(origins, installedOrigins)
            registrations++
        })
        gate.configureEntityFilter(config(), prepared.copy(ids = suppliedIds))
        val supplier = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        assertNull(supplier()) // started telemetry is not a registration receipt.
        suppliedIds += "light.later"
        install(gate)
        assertEquals(1, registrations)
        val result = AtomicReference<PanelAssistantFilterReporter.Applied?>()
        Thread { result.set(supplier()) }.apply { start(); join(2_000); assertFalse(isAlive) }
        assertEquals(PanelAssistantFilterReporter.Applied(prepared.hash, 1, "server", "filtered", pending), result.get())
        facts.set(EntityFilterAppliedAuthority("manual", null))
        assertEquals(PanelAssistantFilterReporter.Applied(prepared.hash, 1, "manual", "filtered", null), supplier())
        assertThrows(IllegalArgumentException::class.java) { facts.set(EntityFilterAppliedAuthority("server", "b".repeat(64))) }
        assertEquals(PanelAssistantFilterReporter.Applied(prepared.hash, 1, "manual", "filtered", null), supplier())
        facts.set(null)
        assertNull(supplier())
        gate.stopLease()
    }

    @Test fun registrationFailureReportsOnlyAdmittedDirectFallbackAndHeldCreationStaysUnknown() {
        val config = config()
        val gate = gate(authority = { EntityFilterAppliedAuthority("manual", pending) }, register = { _, _, _ -> error("registration refused") })
        gate.configureEntityFilter(config, prepared)
        val supplier = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        install(gate, config)
        assertEquals(PanelAssistantFilterReporter.Applied("", 0, "manual", "unfiltered", pending), supplier())
        gate.stopLease()

        val automatic = config(automatic = true)
        val held = gate(authority = { EntityFilterAppliedAuthority("panel", null) }, register = { _, _, _ -> error("registration refused") })
        held.configureEntityFilter(automatic, prepared)
        val heldSupplier = requireNotNull(held.captureObserverApplied(held.entityFilterLease))
        assertThrows(EntityFilterInterceptorUnavailable::class.java) { install(held, automatic) }
        assertNull(heldSupplier())
        held.stopLease()
    }

    @Test fun disabledAndUnsupportedManualDocumentsPublishUnfilteredOnlyAfterTheirOwnInstallStep() {
        for ((prepared, supported) in listOf(PreparedEntityFilter("disabled") to true, prepared to false)) {
            var registrations = 0
            val gate = gate(authority = { EntityFilterAppliedAuthority("panel", null) }, supported = supported, register = { _, _, _ -> registrations++ })
            gate.configureEntityFilter(config(), prepared)
            val supplier = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
            assertNull(supplier())
            install(gate)
            assertEquals(0, registrations)
            assertEquals(PanelAssistantFilterReporter.Applied("", 0, "panel", "unfiltered", null), supplier())
            gate.stopLease()
        }
    }

    @Test fun unknownPreparationAndUnsupportedAutomaticHoldDoNotInventUnfilteredEvidence() {
        for ((prepared, automatic) in listOf(PreparedEntityFilter("unknown") to false, prepared to true)) {
            val gate = gate(authority = { EntityFilterAppliedAuthority("panel", null) }, supported = false)
            val config = config(automatic)
            gate.configureEntityFilter(config, prepared)
            val supplier = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
            install(gate, config)
            assertNull(supplier())
            gate.stopLease()
        }
    }

    @Test fun repeatedInstallAndReconfigurationCannotRetargetAnOldDocumentSupplier() {
        val gate = gate(authority = { EntityFilterAppliedAuthority("server", null) })
        gate.configureEntityFilter(config(), prepared)
        val oldLease = gate.entityFilterLease
        val old = requireNotNull(gate.captureObserverApplied(oldLease))
        install(gate)
        assertNotNull(old())
        install(gate)
        assertNull(old())
        assertNull(gate.captureObserverApplied(oldLease))
        gate.configureEntityFilter(config(), prepared.copy(hash = "c".repeat(16)))
        val successor = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        assertNull(gate.captureObserverApplied(oldLease))
        install(gate)
        assertEquals("c".repeat(16), successor()?.hash)
        assertNull(old())
        gate.stopLease()
        assertNull(successor())
    }

    @Test fun anotherGateSupersedesFilteredAndUnfilteredOwnersAndLateStopCannotRetireSuccessor() {
        val first = gate(authority = { EntityFilterAppliedAuthority("panel", null) })
        first.configureEntityFilter(config(), PreparedEntityFilter("disabled"))
        val old = requireNotNull(first.captureObserverApplied(first.entityFilterLease))
        install(first)
        assertNotNull(old())
        val second = gate(authority = { EntityFilterAppliedAuthority("server", null) })
        second.configureEntityFilter(config(), prepared)
        val successor = requireNotNull(second.captureObserverApplied(second.entityFilterLease))
        install(second)
        assertNull(old())
        first.stopLease()
        assertNotNull(successor())
        second.stopLease()
        assertNull(successor())
    }

    @Test fun authoritativeReadCanInvalidateFromAnotherThreadAndCannotReturnStaleEvidence() {
        lateinit var gate: DashboardEntityGate
        var invalidatedDuringRead = false
        gate = gate(authority = {
            val retirement = Thread { gate.stopLease() }.apply { start(); join(2_000) }
            invalidatedDuringRead = !retirement.isAlive
            EntityFilterAppliedAuthority("server", pending)
        })
        gate.configureEntityFilter(config(), prepared)
        val supplier = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        install(gate)
        assertNull(supplier())
        assertTrue("authority called under renderer lock", invalidatedDuringRead)
    }

    @Test fun exactCaptureCloseRetiresOnlyItsDocumentAndLateCloseCannotRetireReplacement() {
        val gate = gate(authority = { EntityFilterAppliedAuthority("server", null) })
        gate.configureEntityFilter(config(), prepared)
        val old = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        install(gate)
        assertNotNull(old())
        old.close()
        assertNull(old())
        gate.configureEntityFilter(config(), prepared)
        val successor = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        install(gate)
        old.close()
        assertNotNull(successor())
        successor.close()
        assertNull(successor())
        gate.stopLease()
    }

    @Test fun prospectiveReloadReusesOnlyItsInstalledFactsAndLateCloseCannotRevokeTheSuccessor() {
        for (preparation in listOf(prepared, PreparedEntityFilter("disabled"))) {
            var registrations = 0
            val gate = gate(authority = { EntityFilterAppliedAuthority("server", pending) }, register = { _, _, _ -> registrations++ })
            val config = config()
            gate.configureEntityFilter(config, preparation)
            val lease = gate.entityFilterLease
            val view = EntityHoldRig.allocate(SystemDashboardSurface::class.java)
            val old = requireNotNull(gate.captureObserverApplied(lease))
            assertFalse(gate.prepareObserverDocument(view, lease))
            assertNull(old())
            gate.installDocumentStartFilter(view, config, origins)
            val installed = requireNotNull(old())
            val installedRegistrations = registrations
            old.close()
            assertNull(old())
            assertNull(gate.captureObserverApplied(lease))

            assertTrue(gate.prepareObserverDocument(view, lease))
            val successor = requireNotNull(gate.captureObserverApplied(lease))
            assertEquals(installed, successor())
            old.close()
            assertEquals(installed, successor())
            assertNull(old())
            assertSame(lease, gate.entityFilterLease)
            assertEquals(installedRegistrations, registrations)
            successor.close()
            assertNull(gate.captureObserverApplied(lease))
            gate.stopLease()
            assertFalse(gate.prepareObserverDocument(view, lease))
        }
    }

    @Test fun prospectiveReloadRejectsAnotherViewOrLeaseWithoutDisturbingTheCurrentDocument() {
        val gate = gate(authority = { EntityFilterAppliedAuthority("panel", null) })
        val config = config()
        gate.configureEntityFilter(config, prepared)
        val oldLease = gate.entityFilterLease
        val view = EntityHoldRig.allocate(SystemDashboardSurface::class.java)
        gate.installDocumentStartFilter(view, config, origins)
        val capture = requireNotNull(gate.captureObserverApplied(oldLease))
        assertFalse(gate.prepareObserverDocument(EntityHoldRig.allocate(SystemDashboardSurface::class.java), oldLease))
        assertFalse(gate.prepareObserverDocument(view, null))
        assertEquals(prepared.hash, capture()?.hash)

        gate.configureEntityFilter(config, prepared.copy(signature = "enabled:successor", hash = "c".repeat(16)))
        val nextLease = gate.entityFilterLease
        assertFalse(gate.prepareObserverDocument(view, oldLease))
        assertFalse(gate.prepareObserverDocument(view, nextLease))
        assertNull(capture())
        gate.installDocumentStartFilter(view, config, origins)
        val successor = requireNotNull(gate.captureObserverApplied(nextLease))
        assertTrue(gate.prepareObserverDocument(view, nextLease))
        assertNull(successor())
        assertEquals("c".repeat(16), gate.captureObserverApplied(nextLease)?.invoke()?.hash)
        val anotherGate = gate()
        anotherGate.configureEntityFilter(config, PreparedEntityFilter("disabled"))
        assertFalse(gate.prepareObserverDocument(view, nextLease))
        gate.stopLease()
        anotherGate.stopLease()
    }

    @Test fun prospectiveReloadCannotCreateEvidenceForAHeldOrUnknownInstallation() {
        for (automatic in listOf(false, true)) {
            val gate = gate(authority = { EntityFilterAppliedAuthority("panel", null) }, register = { _, _, _ -> error("registration refused") })
            val config = config(automatic)
            gate.configureEntityFilter(config, if (automatic) prepared else PreparedEntityFilter("unknown"))
            val lease = gate.entityFilterLease
            val view = EntityHoldRig.allocate(SystemDashboardSurface::class.java)
            val capture = requireNotNull(gate.captureObserverApplied(lease))
            if (automatic) {
                assertThrows(EntityFilterInterceptorUnavailable::class.java) { gate.installDocumentStartFilter(view, config, origins) }
            } else gate.installDocumentStartFilter(view, config, origins)
            capture.close()
            assertFalse(gate.prepareObserverDocument(view, lease))
            assertNull(gate.captureObserverApplied(lease))
            gate.stopLease()
        }
    }

    @Test fun authorityFailureLeavesRegisteredRendererIntactAndRefusesStatus() {
        var fail = true
        var registrations = 0
        val gate = gate(authority = {
            if (fail) error("authoritative owner unavailable")
            EntityFilterAppliedAuthority("manual", null)
        }, register = { _, _, _ -> registrations++ })
        gate.configureEntityFilter(config(), prepared)
        val supplier = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        install(gate)
        assertNull(supplier())
        assertEquals(1, registrations)
        assertEquals(prepared.signature, gate.entityFilterSignature)
        fail = false
        assertEquals(prepared.hash, supplier()?.hash)
        assertEquals(1, registrations)
        gate.stopLease()
    }

    @Test fun acceptedWantedHashStaysPendingUntilThatExactSetIsRegistered() {
        val wanted = EntityFilterProtocol.hash(listOf("light.one", "light.two"))
        val gate = gate(authority = { EntityFilterAppliedAuthority("server", wanted) })
        gate.configureEntityFilter(config(), prepared)
        val old = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        install(gate)
        assertEquals(prepared.hash, old()?.hash)
        assertEquals(wanted, old()?.pending)

        gate.configureEntityFilter(config(), prepared.copy(ids = listOf("light.one", "light.two"), hash = wanted))
        val current = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        assertNull(current())
        install(gate)
        assertNull(old())
        assertEquals(wanted, current()?.hash)
        assertNull(current()?.pending)
        current.close()
        gate.stopLease()
    }

    @Test fun unfilteredDocumentKeepsAcceptedWantedHashPending() {
        val gate = gate(authority = { EntityFilterAppliedAuthority("server", prepared.hash) })
        val config = config()
        gate.configureEntityFilter(config, PreparedEntityFilter("disabled"))
        val capture = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
        install(gate, config)
        assertEquals("unfiltered", capture()?.stream)
        assertEquals("", capture()?.hash)
        assertEquals(prepared.hash, capture()?.pending)
        capture.close()
        gate.stopLease()
    }
}
