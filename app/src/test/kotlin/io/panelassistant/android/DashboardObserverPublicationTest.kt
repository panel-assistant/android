package io.panelassistant.android

import android.webkit.WebView
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverFactory
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime.CapturedDependencies
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import org.junit.Assert.*
import org.junit.Test

/** Drives the Activity's prospective factory and the Gate's real document registration boundary. */
class DashboardObserverPublicationTest {
    @Test fun eachProspectiveDocumentCapturesItsFactoryAndAuthorityTogetherOnlyOnce() {
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        val supplied = mutableMapOf<String, () -> PanelAssistantFilterReporter.Applied?>()
        val factories = mutableListOf<String>()
        val authorityLeases = mutableListOf<Pair<String, EntityFilterTelemetry.Lease>>()
        var captures = 0
        fun publication(name: String, authority: String, wanted: String?) = CapturedDependencies(
            factory = { status ->
                factories += name
                supplied[name] = status
                PanelAssistantFilterObserverPort(loads, status)
            },
            appliedAuthority = { lease ->
                authorityLeases += name to lease
                EntityFilterAppliedAuthority(authority, wanted)
            },
        )
        val first = publication("A", "server", PENDING)
        val second = publication("B", "panel", null)
        var selected = first
        Fixture({ captures++; selected }).use { fixture ->
            val factory = factory(fixture.rig.activity)!!
            assertEquals(0, captures)
            fixture.gate.configureEntityFilter(fixture.config, PREPARED)
            val firstLease = fixture.gate.entityFilterLease!!
            val old = factory(firstLease)!!
            try {
                assertEquals(1, captures)
                assertEquals(listOf("A"), factories)
                assertNull(supplied.getValue("A")())
                assertTrue(authorityLeases.isEmpty())
                selected = second
                fixture.install()
                assertEquals(
                    PanelAssistantFilterReporter.Applied(PREPARED.hash, 1, "server", "filtered", PENDING),
                    supplied.getValue("A")(),
                )
                assertEquals(listOf("A" to firstLease), authorityLeases)
                assertEquals(1, captures)

                fixture.gate.configureEntityFilter(fixture.config, PREPARED.copy(signature = "enabled:successor", hash = NEXT_HASH))
                val nextLease = fixture.gate.entityFilterLease!!
                val fresh = factory(nextLease)!!
                try {
                    fixture.install()
                    old.close()
                    assertNull(supplied.getValue("A")())
                    assertEquals(PanelAssistantFilterReporter.Applied(NEXT_HASH, 1, "panel", "filtered"), supplied.getValue("B")())
                    assertEquals(listOf("A", "B"), factories)
                    assertEquals(listOf("A" to firstLease, "B" to nextLease), authorityLeases)
                    assertEquals(2, captures)
                } finally { fresh.close() }
                assertNull(supplied.getValue("B")())
                assertNull(fixture.gate.captureObserverApplied(nextLease) { EntityFilterAppliedAuthority("panel", null) })
            } finally { old.close() }
        }
        loads.close()
    }

    @Test fun unavailablePairDoesNotAcquireOrRetireTheProspectiveInstallation() {
        var captures = 0
        Fixture({ captures++; null }).use { fixture ->
            fixture.gate.configureEntityFilter(fixture.config, PREPARED)
            val witness = fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease) { EntityFilterAppliedAuthority("manual", null) }!!
            try {
                assertNull(factory(fixture.rig.activity)!!(fixture.gate.entityFilterLease))
                fixture.install()
                assertEquals(PREPARED.hash, witness()?.hash)
                assertEquals("manual", witness()?.authority)
                assertEquals(1, captures)
            } finally { witness.close() }
        }
    }

    @Test fun reentrantPairCaptureCannotRetargetTheOriginalDocumentLease() {
        var factories = 0
        lateinit var fixture: Fixture
        val pair = CapturedDependencies(
            { factories++; error("the original lease must refuse before native construction") },
            { EntityFilterAppliedAuthority("panel", null) },
        )
        fixture = Fixture({
            fixture.gate.configureEntityFilter(fixture.config, PREPARED.copy(signature = "enabled:reentrant", hash = NEXT_HASH))
            pair
        })
        fixture.use {
            fixture.gate.configureEntityFilter(fixture.config, PREPARED)
            val original = fixture.gate.entityFilterLease
            assertNull(factory(fixture.rig.activity)!!(original))
            assertEquals(0, factories)
            assertNotSame(original, fixture.gate.entityFilterLease)
            val witness = fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease, pair.appliedAuthority)!!
            try {
                fixture.install()
                assertEquals(NEXT_HASH, witness()?.hash)
            } finally { witness.close() }
        }
    }

    @Test fun refusedOrThrowingPairedFactoryRetiresOnlyItsCapturedInstallation() {
        for (throws in listOf(false, true)) {
            var supplied: (() -> PanelAssistantFilterReporter.Applied?)? = null
            var reads = 0
            val pair = CapturedDependencies(
                { status -> supplied = status; if (throws) error("native construction failed") else null },
                { reads++; EntityFilterAppliedAuthority("server", PENDING) },
            )
            Fixture({ pair }).use { fixture ->
                fixture.gate.configureEntityFilter(fixture.config, PREPARED)
                assertNull(factory(fixture.rig.activity)!!(fixture.gate.entityFilterLease))
                assertNotNull(supplied)
                fixture.install()
                assertNull(supplied!!())
                assertNull(fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease, pair.appliedAuthority))
                assertEquals(PREPARED.signature, fixture.gate.entityFilterSignature)
                assertEquals(0, reads)
            }
        }
    }

    @Test fun failedDocumentRegistrationCannotPublishAppliedFactsFromThePairedAuthority() {
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        var supplied: (() -> PanelAssistantFilterReporter.Applied?)? = null
        var reads = 0
        val pair = CapturedDependencies(
            { status -> supplied = status; PanelAssistantFilterObserverPort(loads, status) },
            { reads++; EntityFilterAppliedAuthority("server", PENDING) },
        )
        Fixture({ pair }, automaticLearning = true, register = { error("document-start registration refused") }).use { fixture ->
            fixture.gate.configureEntityFilter(fixture.config, PREPARED)
            val document = factory(fixture.rig.activity)!!(fixture.gate.entityFilterLease)!!
            try {
                assertThrows(EntityFilterInterceptorUnavailable::class.java) { fixture.install() }
                assertNull(supplied!!())
                assertEquals(0, reads)
            } finally { document.close() }
            assertNull(fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease, pair.appliedAuthority))
        }
        loads.close()
    }

    @Test fun absentPairedSelectionKeepsTheExistingUninjectedActivityFactoryInert() {
        val activity = DashboardRendererRig.allocate(DashboardActivity::class.java)
        assertNull(factory(activity))
        assertNotNull(DashboardActivity::class.java.getConstructor())
        assertNotNull(DashboardActivity::class.java.getDeclaredConstructor(Function1::class.java, Function0::class.java))
        assertNotNull(DashboardActivity::class.java.getDeclaredConstructor(Function0::class.java))
    }

    private class Fixture(
        capture: () -> CapturedDependencies?,
        automaticLearning: Boolean = false,
        register: () -> Unit = {},
    ) : AutoCloseable {
        val rig = DashboardRendererRig()
        val config = Config(fakePreferences(mapOf("dashboard_entity_learning" to automaticLearning)).instance)
        val gate: DashboardEntityGate

        init {
            rig.set("captureObserverDependencies", capture)
            // A paired admission must not accidentally fall back to the legacy independent sources.
            rig.set("observerAppliedAuthority", { _: EntityFilterTelemetry.Lease -> error("legacy authority was sampled") })
            rig.set("captureObserverNativeFactory", { error("legacy factory was captured") })
            gate = DashboardActivity::class.java.getDeclaredMethod("createEntityGate").apply { isAccessible = true }
                .invoke(rig.activity) as DashboardEntityGate
            rig.set("entityGate", gate)
            set(gate, "documentStartSupported", { true })
            val registration: (WebView, String, Set<String>) -> Unit = { _, script, origins ->
                assertEquals("prepared script", script)
                assertEquals(ORIGINS, origins)
                register()
            }
            set(gate, "registerDocumentStart", registration)
        }

        fun install() = gate.installDocumentStartFilter(DashboardRendererRig.allocate(SystemDashboardSurface::class.java), config, ORIGINS)
        override fun close() { gate.stopLease(); rig.close() }
    }

    companion object {
        private val ORIGINS = setOf("https://ha.example")
        private val PENDING = "b".repeat(16)
        private val NEXT_HASH = "c".repeat(16)
        private val PREPARED = PreparedEntityFilter(
            "enabled:paired", listOf("light.named"), EntityFilterProtocol.hash(listOf("light.named")), Result.success("prepared script"),
        )

        @Suppress("UNCHECKED_CAST")
        private fun factory(activity: DashboardActivity) = DashboardActivity::class.java.getDeclaredMethod("createObserverFactory")
            .apply { isAccessible = true }.invoke(activity) as ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)?

        private fun set(target: Any, field: String, value: Any?) = target.javaClass.getDeclaredField(field)
            .apply { isAccessible = true }.set(target, value)
    }
}
