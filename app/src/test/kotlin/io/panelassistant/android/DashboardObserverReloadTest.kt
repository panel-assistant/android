package io.panelassistant.android

import android.os.Handler
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime.CapturedDependencies
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

/** Real Activity reload, paired publication factory and Gate; only Android registration is a port. */
class DashboardObserverReloadTest {
    @Test fun ordinaryReloadRecapturesBeforeNavigationWithoutReinstallingTheFilter() = Fixture().use { f ->
        f.create()
        val lease = f.gate.entityFilterLease
        val first = f.documents.single()
        repeat(2) { index ->
            f.reload()
            assertEquals(index + 2, f.captures)
            assertEquals(listOf("reload"), f.view.calls)
            assertEquals(1, f.filterRegistrations)
            assertEquals(1, f.platform.active.size)
            assertSame(lease, f.gate.entityFilterLease)
            assertEquals(PREPARED.hash, f.supplied.last()()?.hash)
            assertNull(f.supplied.first()())
            first.close()
            assertEquals(PREPARED.hash, f.supplied.last()()?.hash)
        }
        assertEquals(3, f.documents.map { it.document }.distinct().size)
    }

    @Test fun existingLegacyReloadStaysSingleThenYieldsToAFreshNativePublication() = Fixture().use { f ->
        f.available = false
        f.create()
        val legacy = f.platform.active.single()
        f.reload()
        assertEquals(listOf(legacy), f.platform.active)
        assertEquals(0, f.platform.assetReads)
        f.available = true
        f.reload()
        assertTrue(legacy.removed)
        assertEquals(1, f.platform.active.size)
        assertNotSame(legacy, f.platform.active.single())
        assertEquals(3, f.captures)
        assertEquals(1, f.documents.size)
        assertEquals(1, f.filterRegistrations)
    }

    @Test fun lossOfTheObserverRestoresOnlyTheLocallyOwnedLearner() = Fixture().use { f ->
        f.create()
        f.available = false
        f.reload()
        val local = f.platform.active.single()
        val instance = "managed-instance"
        val ids = listOf("light.named")
        assertEquals(instance, f.config.prepareDashboardEntityInstance(DashboardRendererRig.HA, "/lovelace", instance))
        assertTrue(f.config.commitDashboardEntitySubscription(true, ids, applied = true))
        assertEquals(ServedEntityFilterStatus.APPLIED,
            f.config.commitServedEntityFilter(instance, ids, EntityFilterProtocol.hash(ids)).status)
        f.reload()
        assertTrue(local.removed)
        assertTrue(f.platform.active.isEmpty())
        assertEquals(ids, f.config.dashboardEntityFilterIds)
        assertTrue(f.config.dashboardEntityServerManaged)
    }

    @Test fun optionalFactoryOrRegistrationFailureDoesNotBlockReloadAndTheNextLoadCanRecover() {
        for (failure in listOf("factory", "registration")) Fixture().use { f ->
            f.create()
            f.throwFactory = failure == "factory"
            f.platform.failRegistration = failure == "registration"
            f.reload()
            assertEquals(listOf("reload"), f.view.calls)
            // A refused optional factory restores the still-local learner. If all script registration
            // fails, navigation completes and the next prospective load can recover.
            assertEquals(if (failure == "factory") 1 else 0, f.platform.active.size)
            assertNull(f.supplied.first()())
            f.throwFactory = false
            f.platform.failRegistration = false
            f.reload()
            assertEquals(1, f.platform.active.size)
            assertEquals(PREPARED.hash, f.supplied.last()()?.hash)
            assertEquals(1, f.filterRegistrations)
        }
    }

    @Test fun latePageStartOnlyRetiresButTheNextProspectiveReloadCanRearm() = Fixture().use { f ->
        f.create()
        f.bridge.beginDocument(f.view, f.config, f.generation)
        assertEquals(1, f.captures)
        assertTrue(f.platform.active.isEmpty())
        assertNull(f.supplied.first()())
        f.reload()
        assertEquals(2, f.captures)
        assertEquals(1, f.platform.active.size)
        assertEquals(PREPARED.hash, f.supplied.last()()?.hash)
        assertEquals(1, f.filterRegistrations)
    }

    @Test fun defaultNullFactoryKeepsLegacyAcrossReloadAndLocalRecoveryWithoutAssetReads() = Fixture(injected = false).use { f ->
        f.create()
        val legacy = f.platform.active.single()
        f.bridge.suspend(f.view)
        // The ordinary V2 listener reattachment is Android's boundary, already present in this rig.
        set(f.bridge, "v2ListenerView", f.view)
        f.reload()
        assertEquals(listOf(legacy), f.platform.active)
        assertEquals(0, f.captures)
        assertEquals(0, f.platform.assetReads)
        assertEquals(listOf("reload"), f.view.calls)
    }

    private class Fixture(injected: Boolean = true) : AutoCloseable {
        val rig = DashboardRendererRig(DashboardRendererRig.SIGNED_IN + ("dashboard_entity_learning" to true))
        val config = rig.config
        val view = RecordingWebView("${DashboardRendererRig.HA}/lovelace")
        val generation = rig.get("rendererGeneration") as Long
        val scope = CoroutineScope(Job())
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        var available = true
        var throwFactory = false
        var captures = 0
        var filterRegistrations = 0
        val supplied = mutableListOf<() -> PanelAssistantFilterReporter.Applied?>()
        val documents = mutableListOf<EntityObserverDocumentBridge>()
        val platform = Platform { assertTrue("registration must precede navigation", view.calls.isEmpty()) }
        val gate: DashboardEntityGate
        val bridge: DashboardFrontendBridge

        init {
            if (injected) {
                val capture: () -> CapturedDependencies? = {
                    assertTrue("publication capture must precede navigation", view.calls.isEmpty())
                    captures++
                    check(!throwFactory) { "optional native publication failed" }
                    if (!available) null else CapturedDependencies(
                        { status -> supplied += status; PanelAssistantFilterObserverPort(loads, status) },
                        { EntityFilterAppliedAuthority("panel", null) },
                    )
                }
                rig.set("captureObserverDependencies", capture)
            }
            gate = DashboardActivity::class.java.getDeclaredMethod("createEntityGate").apply { isAccessible = true }
                .invoke(rig.activity) as DashboardEntityGate
            rig.set("entityGate", gate)
            set(gate, "documentStartSupported", { true })
            val register: (WebView, String, Set<String>) -> Unit = { _, _, _ -> filterRegistrations++ }
            set(gate, "registerDocumentStart", register)
            @Suppress("UNCHECKED_CAST")
            val factory = DashboardActivity::class.java.getDeclaredMethod("createObserverFactory").apply { isAccessible = true }
                .invoke(rig.activity) as ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)?
            bridge = DashboardFrontendBridge(
                DashboardRendererRig.allocate(Handler::class.java), scope,
                object : DashboardFrontendBridge.Host {
                    override fun rendererCurrent(generation: Long) = true
                    override fun routeCurrent() = true
                    override fun currentWeb() = view
                    override fun frontendConnected() = true
                    override fun entityFilterLease() = gate.entityFilterLease
                    override fun prepareObserverDocument(view: WebView, lease: EntityFilterTelemetry.Lease?) =
                        gate.prepareObserverDocument(view, lease)
                    override fun onConnectionStatus(event: ExternalBusProtocol.ConnectionEvent, generation: Long, session: ExternalBusController.Session) {}
                    override fun onThemeUpdate(generation: Long, session: ExternalBusController.Session) {}
                    override fun onAuthRejected(generation: Long) {}
                    override fun openConfigScreen() {}
                }, factory?.let { selected -> { lease -> selected(lease)?.also { documents += it } } }, platform,
            )
            rig.set("bridge", bridge)
            rig.show(view)
            set(bridge, "v2ListenerView", view)
            gate.configureEntityFilter(config, PREPARED)
        }

        fun create() {
            bridge.openDocumentForCreate(config, generation)
            gate.installDocumentStartFilter(view, config, ORIGINS)
            bridge.installLegacyLearning(view, config)
            bridge.installLearningScripts(view, config)
        }

        fun reload() {
            view.calls.clear()
            rig.call("reloadTarget")
        }

        override fun close() {
            bridge.teardown()
            gate.stopLease()
            loads.close()
            scope.cancel()
            rig.close()
        }
    }

    private class Registration : ScriptHandler {
        var removed = false
        override fun remove() { removed = true }
    }

    private class Platform(val beforeRegistration: () -> Unit) : ObserverWebView() {
        val registrations = mutableListOf<Registration>()
        val active get() = registrations.filter { !it.removed }
        var assetReads = 0
        var failRegistration = false
        override fun supported(feature: String) = true
        // Source-text reason: exercise the actual packaged host source through the production builder.
        override fun source(view: WebView, asset: String): String {
            assetReads++
            return File("src/main/assets/$asset").readText()
        }
        override fun script(view: WebView, source: String, origins: Set<String>): ScriptHandler {
            beforeRegistration()
            check(!failRegistration) { "optional script registration failed" }
            assertTrue(source.isNotBlank())
            return Registration().also { registrations += it }
        }
        override fun listener(view: WebView, origins: Set<String>, listener: WebViewCompat.WebMessageListener) {}
        override fun removeListener(view: WebView) {}
    }

    companion object {
        private val ORIGINS = setOf(DashboardRendererRig.HA)
        private val PREPARED = PreparedEntityFilter(
            "enabled:reload", listOf("light.named"), EntityFilterProtocol.hash(listOf("light.named")), Result.success("prepared script"),
        )
        private fun set(target: Any, field: String, value: Any?) = target.javaClass.getDeclaredField(field)
            .apply { isAccessible = true }.set(target, value)
    }
}
