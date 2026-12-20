package io.panelassistant.android

import android.content.ContextWrapper
import android.os.Handler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.lifecycle.Lifecycle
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

/** The actual renderer-gone callback, with Android provider registrations as a recording port. */
class DashboardRendererGoneObserverCleanupTest {
    @Test fun nativeCaptureIsRetiredBeforeTheDeadWebViewIsDestroyed() = Fixture(native = true).use { f ->
        f.crash()
        f.assertRetiredBeforeDestroy()
        assertNull(f.supplied.single()())
    }

    @Test fun legacyRegistrationIsRetiredBeforeTheDeadWebViewIsDestroyed() = Fixture(native = false).use { f ->
        f.crash()
        f.assertRetiredBeforeDestroy()
    }

    @Test fun aLateCrashFromAnOldViewCannotRetireTheCurrentNativeCapture() = Fixture(native = true).use { f ->
        val old = DeadView()
        assertTrue(f.client.onRenderProcessGone(old, Detail()))
        assertTrue(old.destroyed)
        assertSame(f.view, f.rig.get("web"))
        assertTrue(f.renderer.owns(f.generation))
        assertEquals(1, f.platform.active)
        assertEquals(PREPARED.hash, f.supplied.single()()?.hash)
        assertTrue(f.platform.events.isEmpty())
    }

    @Test fun frameworkDestroyFailureCannotLeaveTheOwnedCaptureOrGenerationCurrent() = Fixture(native = true).use { f ->
        f.view.failDestroy = true
        val failure = runCatching { f.crash() }.exceptionOrNull()
        assertTrue("the framework failure must reach the caller", failure is IllegalStateException)
        assertEquals("destroy failed", failure?.message)
        f.assertRetiredBeforeDestroy()
        assertNull(f.supplied.single()())
    }

    private class Fixture(native: Boolean) : AutoCloseable {
        val rig = DashboardRendererRig(DashboardRendererRig.SIGNED_IN + ("dashboard_entity_learning" to true))
        val generation = rig.get("rendererGeneration") as Long
        val renderer = rig.get("rendererGate") as RendererGenerationGate
        val view = DeadView()
        val scope = CoroutineScope(Job())
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        val supplied = mutableListOf<() -> PanelAssistantFilterReporter.Applied?>()
        val platform = Platform()
        val gate: DashboardEntityGate
        val bridge: DashboardFrontendBridge
        val client: WebViewClient

        init {
            // Keep this callback's rebuild deferred, as in DashboardRendererHiddenCrashTest.
            rig.lifecycle.currentState = Lifecycle.State.CREATED
            rig.phase = RendererPhase.CONNECTED
            val capture: () -> CapturedDependencies? = {
                if (!native) null else CapturedDependencies(
                    { status -> supplied += status; PanelAssistantFilterObserverPort(loads, status) },
                    { EntityFilterAppliedAuthority("panel", null) },
                )
            }
            rig.set("captureObserverDependencies", capture)
            gate = DashboardActivity::class.java.getDeclaredMethod("createEntityGate").apply { isAccessible = true }
                .invoke(rig.activity) as DashboardEntityGate
            rig.set("entityGate", gate)
            set(gate, "documentStartSupported", { true })
            val register: (DashboardSurface, String, Set<String>) -> Unit = { _, _, _ -> }
            set(gate, "registerDocumentStart", register)
            @Suppress("UNCHECKED_CAST")
            val factory = DashboardActivity::class.java.getDeclaredMethod("createObserverFactory").apply { isAccessible = true }
                .invoke(rig.activity) as ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)?
            bridge = DashboardFrontendBridge(
                DashboardRendererRig.allocate(Handler::class.java), scope,
                object : DashboardFrontendBridge.Host {
                    override fun rendererCurrent(generation: Long) = renderer.owns(generation)
                    override fun routeCurrent() = true
                    override fun currentWeb() = view
                    override fun frontendConnected() = true
                    override fun entityFilterLease() = gate.entityFilterLease
                    override fun prepareObserverDocument(view: DashboardSurface, lease: EntityFilterTelemetry.Lease?) =
                        gate.prepareObserverDocument(view, lease)
                    override fun onConnectionStatus(event: ExternalBusProtocol.ConnectionEvent, generation: Long, session: ExternalBusController.Session) {}
                    override fun onThemeUpdate(generation: Long, session: ExternalBusController.Session) {}
                    override fun onAuthRejected(generation: Long) {}
                    override fun openConfigScreen() {}
                }, factory, platform,
            )
            rig.set("bridge", bridge)
            rig.set("web", view)
            set(bridge, "v2ListenerView", view)
            gate.configureEntityFilter(rig.config, PREPARED)
            bridge.openDocumentForCreate(rig.config, generation)
            gate.installDocumentStartFilter(view, rig.config, ORIGINS)
            bridge.installLegacyLearning(view, rig.config)
            bridge.installLearningScripts(view, rig.config)
            assertEquals(1, platform.active)
            if (native) assertEquals(PREPARED.hash, supplied.single()()?.hash)
            platform.events.clear()
            // Use createWebView's own client; its compiler ordinal is deliberately not fixed.
            val type = (1..9).mapNotNull {
                runCatching { Class.forName("io.panelassistant.android.DashboardActivity\$createWebView\$$it\$1") }.getOrNull()
            }.single { WebViewClient::class.java.isAssignableFrom(it) }
            val ctor = type.declaredConstructors.single().apply { isAccessible = true }
            val args = ctor.parameterTypes.map {
                when (it) {
                    DashboardActivity::class.java -> rig.activity
                    java.lang.Long.TYPE -> generation
                    else -> null
                }
            }
            client = ctor.newInstance(*args.toTypedArray()) as WebViewClient
        }

        fun crash() { assertTrue(client.onRenderProcessGone(view, Detail())) }

        fun assertRetiredBeforeDestroy() {
            assertTrue(view.destroyed)
            assertFalse(renderer.owns(generation))
            assertEquals(0, platform.active)
            // Production retirement catches provider errors; inspect the recorded violations too.
            assertEquals("provider operations after WebView.destroy", emptyList<String>(), platform.violations)
            assertEquals(1, view.destroyCalls)
            assertTrue(platform.events.contains("script.remove"))
        }

        override fun close() {
            bridge.teardown()
            gate.stopLease()
            loads.close()
            scope.cancel()
            rig.close()
        }
    }

    private class DeadView : SystemDashboardSurface(ContextWrapper(null)) {
        var destroyed = false
        var destroyCalls = 0
        var failDestroy = false
        override fun destroy() {
            destroyed = true
            destroyCalls++
            check(!failDestroy) { "destroy failed" }
        }
    }

    private class Platform : ObserverWebView() {
        val events = mutableListOf<String>()
        val violations = mutableListOf<String>()
        var active = 0
        override fun supported(view: DashboardSurface, feature: String) = true
        // Source-text reason: run the packaged host source through its actual production builder.
        override fun source(view: DashboardSurface, asset: String) = File("src/main/assets/$asset").readText()
        override fun script(view: DashboardSurface, source: String, origins: Set<String>): SurfaceScript {
            active++
            return object : SurfaceScript {
                override fun remove() { record(view, "script.remove"); active-- }
            }
        }
        override fun listener(view: DashboardSurface, origins: Set<String>, listener: SurfaceMessageListener) {}
        override fun removeListener(view: DashboardSurface) { record(view, "listener.remove") }
        private fun record(view: DashboardSurface, operation: String) {
            events += operation
            if ((view as DeadView).destroyed) violations += operation
        }
    }

    private class Detail : RenderProcessGoneDetail() {
        override fun didCrash() = true
        override fun rendererPriorityAtExit() = 0
    }

    companion object {
        private val ORIGINS = setOf(DashboardRendererRig.HA)
        private val PREPARED = PreparedEntityFilter(
            "enabled:crash", listOf("light.named"), EntityFilterProtocol.hash(listOf("light.named")), Result.success("prepared script"),
        )
        private fun set(target: Any, field: String, value: Any?) = target.javaClass.getDeclaredField(field)
            .apply { isAccessible = true }.set(target, value)
    }
}
