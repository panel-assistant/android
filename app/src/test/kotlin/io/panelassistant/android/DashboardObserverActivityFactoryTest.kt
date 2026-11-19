package io.panelassistant.android

import android.webkit.WebView
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverFactory
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Modifier

/** Executes the Activity's own composition methods without constructing Android framework objects. */
class DashboardObserverActivityFactoryTest {
    @Test fun publicNoArgumentAndroidConstructorRemainsAvailable() {
        val constructor = DashboardActivity::class.java.getConstructor()
        assertTrue(Modifier.isPublic(constructor.modifiers))
        // Availability does not claim that an Android Activity was instantiated or resumed here.
    }

    @Test fun missingEitherExplicitDependencyLeavesSelectionOffWithoutResolvingGateOrNative() {
        var captures = 0
        val authority: (EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority? = {
            error("disabled selection must not sample status")
        }
        val native: () -> PanelAssistantFilterObserverFactory? = { captures++; error("disabled selection must not capture") }
        for ((facts, capture) in listOf(null to null, authority to null, null to native)) {
            val activity = DashboardRendererRig.allocate(DashboardActivity::class.java)
            set(activity, "observerAppliedAuthority", facts)
            set(activity, "captureObserverNativeFactory", capture)
            assertNull(factory(activity))
        }
        assertEquals(0, captures)
    }

    @Test fun actualActivityCompositionDefersCaptureAndBeginSamplesOnlyItsRegisteredIndependentFacts() = runBlocking {
        var authorityReads = 0
        var nativeCaptures = 0
        var registrations = 0
        val observed = mutableListOf<PanelAssistantFilterReporter.Applied?>()
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        var port: PanelAssistantFilterObserverPort? = null
        Fixture(authority = { authorityReads++; EntityFilterAppliedAuthority("server", PENDING) }, capture = {
            nativeCaptures++
            { supplied -> PanelAssistantFilterObserverPort(loads) { supplied().also { observed += it } }.also { port = it } }
        }, register = { registrations++ }).use { fixture ->
            val gate = fixture.gate
            fixture.rig.set("entityGate", null) // The bridge property precedes the Gate property.
            val factory = factory(fixture.rig.activity)!!
            assertEquals(0, nativeCaptures)
            assertEquals(0, authorityReads)
            fixture.rig.set("entityGate", gate)
            gate.configureEntityFilter(fixture.config, PREPARED)
            val document = factory(gate.entityFilterLease)!!
            try {
                assertEquals(1, nativeCaptures)
                assertEquals(0, authorityReads)
                assertNull(port!!.begin("before-registration", "test", "main"))
                assertEquals(listOf<PanelAssistantFilterReporter.Applied?>(null), observed)
                assertEquals(0, authorityReads)
                fixture.install()
                assertEquals(1, registrations)
                assertEquals(0, authorityReads)
                assertNull(port!!.begin("after-registration", "test", "main"))
                assertEquals(PanelAssistantFilterReporter.Applied(PREPARED.hash, 1, "server", "filtered", PENDING), observed.last())
                assertEquals(1, authorityReads)
                assertEquals(1, nativeCaptures)
                // The real native port has no accepted connection in this fixture: no lease/ACK is claimed.
            } finally { document.close() }
        }
        loads.close()
    }

    @Test fun unavailableNativePublicationDoesNotAcquireOrRetireThePreparedInstallation() {
        var captures = 0
        var authorityReads = 0
        Fixture(authority = { authorityReads++; EntityFilterAppliedAuthority("manual", null) }, capture = { captures++; null }).use { fixture ->
            fixture.gate.configureEntityFilter(fixture.config, PREPARED)
            val witness = fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease)!!
            try {
                val selected = factory(fixture.rig.activity)!!(fixture.gate.entityFilterLease)
                assertNull(selected)
                assertEquals(1, captures)
                assertEquals(0, authorityReads)
                fixture.install()
                assertEquals("manual", witness()!!.authority)
                assertEquals(PREPARED.hash, witness()!!.hash)
            } finally { witness.close() }
        }
    }

    @Test fun nativeCaptureCannotReplaceThePassedDocumentLeaseWithAReentrantSuccessor() {
        var nativeConstructions = 0
        lateinit var fixture: Fixture
        fixture = Fixture(authority = { EntityFilterAppliedAuthority("server", null) }, capture = {
            fixture.gate.configureEntityFilter(fixture.config, PREPARED.copy(signature = "enabled:successor", hash = "c".repeat(16)))
            val native: PanelAssistantFilterObserverFactory = { nativeConstructions++; error("stale lease reached native construction") }
            native
        })
        fixture.use {
            fixture.gate.configureEntityFilter(fixture.config, PREPARED)
            val oldLease = fixture.gate.entityFilterLease
            assertNull(factory(fixture.rig.activity)!!(oldLease))
            assertEquals(0, nativeConstructions)
            assertNotSame(oldLease, fixture.gate.entityFilterLease)
            val successor = fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease)!!
            try {
                fixture.install()
                assertEquals("c".repeat(16), successor()!!.hash)
            } finally { successor.close() }
        }
    }

    @Test fun eachDocumentCapturesOnePublicationAndOldCloseCannotFollowTheNewCapture() = runBlocking {
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        val supplied = mutableListOf<() -> PanelAssistantFilterReporter.Applied?>()
        val ports = mutableListOf<PanelAssistantFilterObserverPort>()
        var captures = 0
        var permitCapture = true
        Fixture(authority = { EntityFilterAppliedAuthority("panel", null) }, capture = {
            check(permitCapture)
            captures++
            { status -> supplied += status; PanelAssistantFilterObserverPort(loads, status).also { ports += it } }
        }).use { fixture ->
            val factory = factory(fixture.rig.activity)!!
            fixture.gate.configureEntityFilter(fixture.config, PREPARED)
            val old = factory(fixture.gate.entityFilterLease)!!
            fixture.install()
            assertEquals(PREPARED.hash, supplied.first()()!!.hash)
            fixture.gate.configureEntityFilter(fixture.config, PREPARED.copy(signature = "enabled:fresh", hash = "d".repeat(16)))
            val fresh = factory(fixture.gate.entityFilterLease)!!
            fixture.install()
            permitCapture = false
            try {
                old.close()
                assertNull(supplied.first()())
                assertEquals("d".repeat(16), supplied.last()()!!.hash)
                assertNull(ports.first().begin("old", "test", "old"))
                assertEquals(2, captures)
            } finally { old.close(); fresh.close() }
            assertNull(supplied.last()())
            assertEquals(2, captures)
        }
        loads.close()
    }

    private class Fixture(
        authority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)?,
        capture: (() -> PanelAssistantFilterObserverFactory?)?,
        register: () -> Unit = {},
    ) : AutoCloseable {
        val rig = DashboardRendererRig()
        val config = Config(fakePreferences(mapOf("dashboard_entity_learning" to false)).instance)
        val gate: DashboardEntityGate

        init {
            rig.set("observerAppliedAuthority", authority)
            rig.set("captureObserverNativeFactory", capture)
            gate = DashboardActivity::class.java.getDeclaredMethod("createEntityGate").apply { isAccessible = true }
                .invoke(rig.activity) as DashboardEntityGate
            rig.set("entityGate", gate)
            // Substitute only the Android feature/registration boundaries; the Activity and Gate are real.
            set(gate, "documentStartSupported", { true })
            val registration: (WebView, String, Set<String>) -> Unit = { _, script, origins ->
                assertEquals("prepared script", script)
                assertEquals(ORIGINS, origins)
                register()
            }
            set(gate, "registerDocumentStart", registration)
        }

        fun install() = gate.installDocumentStartFilter(DashboardRendererRig.allocate(WebView::class.java), config, ORIGINS)
        override fun close() { gate.stopLease(); rig.close() }
    }

    companion object {
        private val ORIGINS = setOf("https://ha.example")
        private val PENDING = "b".repeat(16)
        private val PREPARED = PreparedEntityFilter(
            "enabled:prepared", listOf("light.named"), EntityFilterProtocol.hash(listOf("light.named")), Result.success("prepared script"),
        )

        @Suppress("UNCHECKED_CAST")
        private fun factory(activity: DashboardActivity) = DashboardActivity::class.java.getDeclaredMethod("createObserverFactory")
            .apply { isAccessible = true }.invoke(activity) as ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)?

        private fun set(target: Any, field: String, value: Any?) = target.javaClass.getDeclaredField(field)
            .apply { isAccessible = true }.set(target, value)
    }
}
