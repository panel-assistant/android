package io.panelassistant.android

import android.os.Handler
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real document rotation; only the Android provider registration is a recording boundary. */
class DashboardObserverListenerLifetimeTest {
    @Test fun reloadRotatesDocumentsWithoutChangingTheLoadedViewsListenerRegistry() = Fixture().use { f ->
        f.create()
        val first = f.documents.single()
        repeat(2) { f.reload() }
        assertEquals(1, f.platform.listeners.size)
        assertEquals(0, f.platform.removals)
        assertEquals(3, f.documents.map { it.document }.distinct().size)
        assertEquals(1, f.platform.scripts.count { !it.removed })
        f.assertClosed(first)
        assertEquals(listOf("reload", "reload"), f.view.calls)
        assertTrue(f.platform.lateRegistryChanges.isEmpty())
    }

    @Test fun suspensionAndTerminalCleanupCloseCapturesWithoutRemovingProviderListeners() = Fixture().use { f ->
        f.create()
        val first = f.documents.single()
        f.bridge.suspend(f.view)
        f.assertClosed(first)
        assertTrue(f.platform.scripts.all { it.removed })
        f.reload()
        val next = f.documents.last()
        f.bridge.teardown()
        f.assertClosed(next)
        assertEquals(1, f.platform.listeners.size)
        assertEquals(0, f.platform.removals)
        assertTrue(f.platform.lateRegistryChanges.isEmpty())
    }

    @Test fun initialUnavailableCaptureStillInstallsAnInertReceiverBeforeTheFirstLoad() = Fixture().use { f ->
        f.available = false
        f.create()
        assertEquals(1, f.platform.listeners.size)
        assertTrue(f.documents.isEmpty())
        assertTrue(f.platform.scripts.isEmpty())
        f.available = true
        f.reload()
        assertEquals(1, f.documents.size)
        assertEquals(1, f.platform.listeners.size)
        assertEquals(0, f.platform.removals)
        assertTrue(f.platform.lateRegistryChanges.isEmpty())
        assertEquals(listOf("reload"), f.view.calls)
    }

    @Test fun aFailedOptionalRegistrationIsNotRetriedOnTheLoadedView() = Fixture().use { f ->
        f.platform.failListener = true
        f.create()
        f.assertClosed(f.documents.single())
        f.platform.failListener = false
        repeat(2) { f.reload() }
        assertEquals(1, f.platform.listenerAttempts)
        assertTrue(f.platform.scripts.isEmpty())
        assertTrue(f.platform.listeners.isEmpty())
        assertEquals(listOf("reload", "reload"), f.view.calls)
        assertTrue(f.platform.lateRegistryChanges.isEmpty())
    }

    @Test fun nullFactoryNeverAddsTheOptionalReceiverOrReadsItsAssets() = Fixture(injected = false).use { f ->
        f.create()
        f.bridge.suspend(f.view)
        f.reload()
        assertEquals(0, f.platform.listenerAttempts)
        assertEquals(0, f.platform.removals)
        assertEquals(0, f.platform.assetReads)
        assertTrue(f.documents.isEmpty())
        assertEquals(listOf("reload"), f.view.calls)
    }

    @Test fun staleDocumentMessagesCannotCloseOrConsumeTheSuccessorChannel() = Fixture().use { f ->
        f.create()
        val old = f.documents.single()
        f.reload()
        val next = f.documents.last()
        runBlocking {
            assertNull(next.receive(rpc(old.document, 1, "close")))
            assertNull(next.receive(" ".repeat(EntityObserverDocumentBridge.MAX_RPC_CHARS + 1)))
            val response = JSONObject(next.receive(rpc(next.document, 1, "begin"))!!)
            assertTrue(response.has("result"))
            assertEquals(1, f.statusReads)
        }
        assertEquals(1, f.platform.listeners.size)
        assertEquals(0, f.platform.removals)
    }

    private class Fixture(injected: Boolean = true) : AutoCloseable {
        val view = RecordingWebView("https://ha.example/lovelace")
        val config = Config(fakePreferences(mapOf("ha_url" to "https://ha.example")).instance)
        val scope = CoroutineScope(Job())
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        val documents = mutableListOf<EntityObserverDocumentBridge>()
        val platform = Platform()
        var available = true
        var statusReads = 0
        val bridge: DashboardFrontendBridge

        init {
            val factory: ((EntityFilterTelemetry.Lease?) -> EntityObserverDocumentBridge?)? = if (!injected) null else {
                { _ -> if (!available) null else EntityObserverDocumentBridge.create(
                    PanelAssistantFilterObserverPort(loads) { statusReads++; null },
                ).also { documents += it } }
            }
            bridge = DashboardFrontendBridge(
                DashboardRendererRig.allocate(Handler::class.java), scope,
                object : DashboardFrontendBridge.Host {
                    override fun rendererCurrent(generation: Long) = true
                    override fun routeCurrent() = true
                    override fun currentWeb() = view
                    override fun frontendConnected() = true
                    override fun entityFilterLease(): EntityFilterTelemetry.Lease? = null
                    override fun prepareObserverDocument(view: WebView, lease: EntityFilterTelemetry.Lease?) = true
                    override fun onConnectionStatus(event: ExternalBusProtocol.ConnectionEvent, generation: Long, session: ExternalBusController.Session) {}
                    override fun onThemeUpdate(generation: Long, session: ExternalBusController.Session) {}
                    override fun onAuthRejected(generation: Long) {}
                    override fun openConfigScreen() {}
                }, factory, platform,
            )
            // Required V2 listeners are already supplied by the Android creation boundary in this JVM rig.
            DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView").apply { isAccessible = true }.set(bridge, view)
        }

        fun create() {
            bridge.openDocumentForCreate(config, 1)
            bridge.installLearningScripts(view, config)
            platform.loaded = true
        }

        fun reload() {
            // Base suspend clears its V2 field; this fixture supplies the same required Android boundary.
            DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView").apply { isAccessible = true }.set(bridge, view)
            bridge.openDocumentForNavigation(view, config, 1)
            view.reload()
        }

        fun assertClosed(document: EntityObserverDocumentBridge) = runBlocking {
            assertEquals("closed", JSONObject(document.receive(rpc(document.document, 1, "begin"))!!).getString("error"))
        }

        override fun close() { bridge.teardown(); loads.close(); scope.cancel() }
    }

    private class Registration : ScriptHandler {
        var removed = false
        override fun remove() { removed = true }
    }

    private class Platform : ObserverWebView() {
        var loaded = false
        var failListener = false
        var listenerAttempts = 0
        var removals = 0
        var assetReads = 0
        val listeners = mutableListOf<WebViewCompat.WebMessageListener>()
        val scripts = mutableListOf<Registration>()
        val lateRegistryChanges = mutableListOf<String>()
        override fun supported(feature: String) = true
        // Source-text reason: execute the packaged module through the real bootstrap source builder.
        override fun source(view: WebView, asset: String): String { assetReads++; return File("src/main/assets/$asset").readText() }
        override fun listener(view: WebView, origins: Set<String>, listener: WebViewCompat.WebMessageListener) {
            listenerAttempts++
            if (loaded) lateRegistryChanges += "add"
            assertEquals(setOf("https://ha.example"), origins)
            check(!failListener) { "provider registration refused" }
            listeners += listener
        }
        override fun removeListener(view: WebView) { removals++; if (loaded) lateRegistryChanges += "remove" }
        override fun script(view: WebView, source: String, origins: Set<String>): ScriptHandler {
            assertEquals(setOf("https://ha.example"), origins)
            assertTrue(source.isNotBlank())
            return Registration().also { scripts += it }
        }
    }

    companion object {
        private fun rpc(document: String, id: Int, method: String): String = JSONObject()
            .put("v", 1).put("document", document).put("id", id).put("method", method)
            .put("params", if (method == "begin") JSONObject().put("request", "actual-request").put("dashboard", "lovelace").put("view", "main") else JSONObject())
            .toString()
    }
}
