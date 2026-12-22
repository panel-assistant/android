package io.panelassistant.android

import android.os.Handler
import android.os.SystemClock
import android.webkit.WebView
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.dashboard.AutoScopeVerification
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime.CapturedDependencies
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnector
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real Activity reload, paired publication factory and Gate; only Android registration is a port. */
@OptIn(ExperimentalCoroutinesApi::class)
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

    @Test fun mountedExplicitDashboardReloadsWhenTheFirstFilterGrantArrives() = runTest {
        mountedDashboardOnSuccessorGrant("/lovelace", initiallyGranted = false)
    }

    @Test fun retainedServerManagedIdsStillNeedTheFirstGrantToCaptureTheDocument() = runTest {
        mountedDashboardOnSuccessorGrant(home = "", initiallyGranted = false, serverManaged = true)
    }

    @Test fun mountedServerManagedDashboardKeepsItsPageWhenTheGrantReturnsAfterASessionReset() = runTest {
        mountedDashboardOnSuccessorGrant("", initiallyGranted = true, serverManaged = true)
    }

    @Test fun mountedLocalDashboardRestoresItsLearnerOnGrantLossAndRecapturesOnReconnect() = runTest {
        mountedDashboardOnSuccessorGrant("/lovelace", initiallyGranted = true)
    }

    @Test fun mountedLocalDashboardKeepsItsPageWhenLossAndReturnReachTheRendererTogether() = runTest {
        mountedDashboardOnSuccessorGrant("/lovelace", initiallyGranted = true, coalesced = true)
    }

    @Test fun mountedDashboardWithLearningOffDoesNotReloadForAFilterGrant() = runTest {
        mountedDashboardOnSuccessorGrant("/lovelace", initiallyGranted = false, learningEnabled = false)
    }

    @Test fun grantLossReloadThatNeverConnectsIsRetriedByTheHandshakeWatchdog() = runTest {
        val initial = NativeSocket(granted = true, source = ORIGINAL_SOURCE)
        val successor = NativeSocket(granted = true, source = FRESH_SOURCE)
        val sockets = ArrayDeque(listOf(initial, successor))
        val reporter = PanelAssistantFilterReporter()
        val loads = PanelAssistantFilterLoadOwner(reporter, monotonicMillis = { testScheduler.currentTime })
        val credential = HaAuthOwner(DashboardRendererRig.HA, "", "", "token")
        val demand = PanelAssistantTransportDemand(credential, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession(DashboardRendererRig.HA, "token", owner = credential) },
            connector = PanelAssistantTransportConnector { _, _ -> sockets.removeFirst() },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime }, jitter = { it }, log = {},
            observeForHello = { true }, filterReporter = reporter, filterLoads = loads,
            onFilterGrantChanged = BuiltinDashboard::onEntityFilterGrantChanged,
        )
        val publication = PanelAssistantFilterObserverRuntime.Publication.forManagedLoads(
            owner, loads, appliedAuthority = { EntityFilterAppliedAuthority("panel", null) }, available = { true },
        )
        SystemClock.beginSensorTest()
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            owner.replaceDemand(demand)
            runCurrent()
            Fixture(home = "/lovelace", captureNative = PanelAssistantFilterObserverRuntime::captureDependencies).use { f ->
                val watchdog = WatchdogClock()
                f.rig.setPaced("postWatchdog", watchdog.post)
                f.rig.setPaced("cancelWatchdog", watchdog.cancel)
                f.mountForGrantChanges(serverManaged = false)
                beginAndCapture(requireNotNull(f.documents.singleOrNull()), ORIGINAL_SOURCE)
                assertTrue(f.view.calls.isEmpty())
                assertFalse("a healthy connected dashboard has no handshake pending", watchdog.pending)

                // The Panel Assistant session drops (Home Assistant shutting down) and retires the grant.
                // The reload for the retired grant is refused, so the frontend never reports connected.
                initial.disconnect()
                runCurrent()
                SystemClock.advanceSensorTest(0)
                assertEquals("reload", f.view.calls.first())
                assertTrue("the grant reload must arm the handshake watchdog", watchdog.pending)
                f.view.calls.clear()

                watchdog.advanceBy(DashboardRendererPacer.INITIAL_HANDSHAKE_MS)
                assertTrue(
                    "an unconnected grant reload must be retried without a wake: ${f.view.calls}",
                    f.view.calls.any { it == "reload" || it == "loadData" || it.startsWith("loadUrl ") },
                )
            }
        } finally {
            SystemClock.endSensorTest()
            AutoScopeVerification.invalidate()
            PanelAssistantFilterObserverRuntime.uninstall(publication)
            owner.close()
            runCurrent()
        }
    }

    private class WatchdogClock {
        private var now = 0L
        private val tasks = mutableListOf<Pair<Runnable, Long>>()
        val pending get() = tasks.isNotEmpty()
        val post: (Runnable, Long) -> Boolean = { task, delay -> tasks.add(task to now + delay) }
        val cancel: (Runnable) -> Unit = { task -> tasks.removeAll { it.first === task } }

        fun advanceBy(elapsed: Long) {
            val end = now + elapsed
            while (true) {
                val next = tasks.minByOrNull { it.second }?.takeIf { it.second <= end } ?: break
                tasks.remove(next)
                now = next.second
                next.first.run()
            }
            now = end
        }
    }

    private suspend fun TestScope.mountedDashboardOnSuccessorGrant(
        home: String,
        initiallyGranted: Boolean,
        serverManaged: Boolean = false,
        learningEnabled: Boolean = true,
        coalesced: Boolean = false,
    ) {
        val initial = NativeSocket(initiallyGranted, ORIGINAL_SOURCE)
        // A kept page loaded nothing new, so Panel Assistant still serves the source it captured.
        val kept = initiallyGranted && (serverManaged || coalesced)
        val successor = NativeSocket(granted = true, source = if (kept) ORIGINAL_SOURCE else FRESH_SOURCE)
        val sockets = ArrayDeque(listOf(initial, successor))
        val reporter = PanelAssistantFilterReporter()
        val loads = PanelAssistantFilterLoadOwner(reporter, monotonicMillis = { testScheduler.currentTime })
        val credential = HaAuthOwner(DashboardRendererRig.HA, "", "", "token")
        val demand = PanelAssistantTransportDemand(credential, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession(DashboardRendererRig.HA, "token", owner = credential) },
            connector = PanelAssistantTransportConnector { _, _ -> sockets.removeFirst() },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime }, jitter = { it }, log = {},
            observeForHello = { true }, filterReporter = reporter, filterLoads = loads,
            onFilterGrantChanged = BuiltinDashboard::onEntityFilterGrantChanged,
        )
        val publication = PanelAssistantFilterObserverRuntime.Publication.forManagedLoads(
            owner, loads, appliedAuthority = { EntityFilterAppliedAuthority("panel", null) }, available = { true },
        )
        SystemClock.beginSensorTest()
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            owner.replaceDemand(demand)
            runCurrent()
            Fixture(
                home = home,
                learningEnabled = learningEnabled,
                captureNative = PanelAssistantFilterObserverRuntime::captureDependencies,
            ).use { f ->
                f.mountForGrantChanges(serverManaged)
                if (!learningEnabled) {
                    initial.disconnect()
                    advanceTimeBy(1_100)
                    runCurrent()
                    assertNotNull(PanelAssistantFilterObserverRuntime.currentGrantLife())
                    SystemClock.advanceSensorTest(0)
                    assertTrue(f.view.calls.isEmpty())
                    assertTrue(successor.contexts.isEmpty())
                    return@use
                }
                val initialDocument = f.documents.singleOrNull()
                val initialHandle = if (initiallyGranted) {
                    beginAndCapture(requireNotNull(initialDocument), ORIGINAL_SOURCE)
                } else {
                    assertNull(initialDocument)
                    assertTrue(initial.contexts.isEmpty())
                    null
                }
                // A retained server filter has no local learner to install before the first grant.
                val initialScripts = f.platform.active
                assertEquals(if (serverManaged && !initiallyGranted) 0 else 1, initialScripts.size)
                val documentCount = f.documents.size
                assertTrue(f.view.calls.isEmpty())

                // Drop only the Panel Assistant socket. The dashboard WebView, Core route and panel identity stay put.
                initial.disconnect()
                runCurrent()
                if (coalesced) {
                    // The renderer thread was busy through the reset and sees only the grant that returned.
                    advanceTimeBy(1_100)
                    runCurrent()
                    SystemClock.advanceSensorTest(0)
                    assertKeptAndRebound(f, initialDocument!!, initialHandle!!, initialScripts.single(), documentCount, successor)
                    return@use
                }
                SystemClock.advanceSensorTest(0)
                val localFallback = initiallyGranted && !serverManaged
                val afterLoss = f.platform.active
                if (localFallback) {
                    // The pacer's load-start path resumes the owner's timers and arms the handshake watchdog.
                    assertEquals(listOf("reload", "countCards", "resumeTimers"), f.view.calls)
                    assertTrue(initialScripts.all { it.removed })
                    assertNotSame(initialScripts.single(), afterLoss.single())
                } else {
                    assertTrue(f.view.calls.isEmpty())
                    assertEquals(initialScripts, afterLoss)
                }
                f.view.calls.clear()
                assertEquals(documentCount, f.documents.size)
                assertEquals(serverManaged, f.config.dashboardEntityServerManaged)
                assertEquals(PREPARED.ids, f.config.dashboardEntityFilterIds)
                if (initialDocument != null && initialHandle != null) {
                    val retired = rpc(initialDocument, 3, "callback", callback(initialHandle, "light.retired"))
                    if (localFallback) {
                        assertEquals("closed", retired.getString("error"))
                    } else {
                        assertFalse(retired.getJSONObject("result").getBoolean("accepted"))
                    }
                }
                advanceTimeBy(1_100)
                runCurrent()
                assertTrue("the native grant must post to the renderer thread", f.view.calls.isEmpty())
                SystemClock.advanceSensorTest(0)

                if (initialDocument != null && initialHandle != null && serverManaged) {
                    assertKeptAndRebound(f, initialDocument, initialHandle, initialScripts.single(), documentCount, successor)
                    return@use
                }
                // The pacer's load-start path resumes the owner's timers and arms the handshake watchdog.
                // A page still loading from the fallback above has no picture of a dashboard to hold.
                assertEquals(if (localFallback) listOf("reload", "resumeTimers") else listOf("reload", "countCards", "resumeTimers"), f.view.calls)
                assertTrue(initialScripts.all { it.removed })
                assertTrue(afterLoss.all { it.removed })
                assertEquals(1, f.filterRegistrations)
                assertEquals(1, f.platform.active.size)
                assertEquals(documentCount + 1, f.documents.size)
                val fresh = f.documents.last()
                assertNotEquals(initialDocument?.document, fresh.document)
                assertTrue("native must wait for the new document's actual Core-load callback", successor.contexts.isEmpty())
                assertTrue(successor.reports.isEmpty())
                if (initialDocument != null && initialHandle != null) {
                    val stale = rpc(initialDocument, 4, "callback", callback(initialHandle, "light.retired"))
                    assertEquals("closed", stale.getString("error"))
                    assertTrue(successor.reports.isEmpty())
                }

                val freshHandle = beginAndCapture(fresh, FRESH_SOURCE)
                assertNotEquals(initialHandle, freshHandle)
                if (initialHandle != null) {
                    val misplaced = rpc(fresh, 3, "callback", callback(initialHandle, "light.retired"))
                    assertFalse(misplaced.getJSONObject("result").getBoolean("accepted"))
                }
                val received = rpc(fresh, 4, "callback", callback(freshHandle, "light.named"))
                assertTrue(received.getJSONObject("result").getBoolean("accepted"))
                runCurrent()
                val context = successor.contexts.single()
                assertEquals("same-token", context.getString("session"))
                assertEquals("lovelace", context.getString("dashboard"))
                assertEquals("main", context.getString("view"))
                val report = successor.reports.single { it.getJSONArray("read").length() > 0 }
                assertEquals("light.named", report.getJSONArray("read").getString(0))
                assertFalse(report.getBoolean("complete"))
            }
        } finally {
            SystemClock.endSensorTest()
            AutoScopeVerification.invalidate()
            PanelAssistantFilterObserverRuntime.uninstall(publication)
            owner.close()
            runCurrent()
        }
    }

    /** The same Home Assistant granted the filter again: the page stays and its script rebinds the load. */
    private suspend fun TestScope.assertKeptAndRebound(
        f: Fixture,
        document: EntityObserverDocumentBridge,
        lostHandle: String,
        registration: Registration,
        documentCount: Int,
        successor: NativeSocket,
    ) {
        assertTrue("a reset whose grant returns must keep the page: ${f.view.calls}", f.view.calls.isEmpty())
        assertSame(registration, f.platform.active.single())
        assertEquals(documentCount, f.documents.size)
        val stale = rpc(document, 5, "callback", callback(lostHandle, "light.retired"))
        assertFalse(stale.getJSONObject("result").getBoolean("accepted"))
        // As entity-observer-load.mjs does on that refusal: begin and capture again with the source it loaded.
        val rebound = beginAndCapture(document, ORIGINAL_SOURCE, firstId = 6)
        assertNotEquals(lostHandle, rebound)
        val received = rpc(document, 8, "callback", callback(rebound, "light.named"))
        assertTrue(received.getJSONObject("result").getBoolean("accepted"))
        runCurrent()
        assertEquals("lovelace", successor.contexts.single().getString("dashboard"))
        val report = successor.reports.single { it.getJSONArray("read").length() > 0 }
        assertEquals("light.named", report.getJSONArray("read").getString(0))
    }

    private suspend fun beginAndCapture(document: EntityObserverDocumentBridge, hash: String, firstId: Long = 1): String {
        val handle = rpc(document, firstId, "begin", JSONObject()
            .put("request", "core-request")
            .put("dashboard", "lovelace")
            .put("view", "main"))
            .getJSONObject("result").getString("handle")
        val captured = rpc(document, firstId + 1, "capture", JSONObject().put("handle", handle)
            .put("source", JSONObject().put("version", SOURCE_VERSION).put("hash", hash)))
        assertTrue(captured.getJSONObject("result").getBoolean("accepted"))
        return handle
    }

    private suspend fun rpc(document: EntityObserverDocumentBridge, id: Long, method: String, params: JSONObject): JSONObject =
        JSONObject(requireNotNull(document.receive(JSONObject().put("v", 1).put("document", document.document)
            .put("id", id).put("method", method).put("params", params).toString())))

    private fun callback(handle: String, entity: String) = JSONObject()
        .put("handle", handle)
        .put("raw", JSONObject().put("type", "entityLearningAccesses").put("payload", JSONObject()
            .put("accessed", JSONObject().put(entity, 1)).put("missing", JSONArray())).toString())

    private class NativeSocket(private val granted: Boolean, private val source: String) : PanelAssistantTransportConnection {
        private val inbound = Channel<String>(Channel.UNLIMITED)
        val contexts = mutableListOf<JSONObject>()
        val reports = mutableListOf<JSONObject>()

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            val id = frame.getLong("id")
            val result = when (frame.getString("type")) {
                "panel_assistant/hello" -> JSONObject().put("protocol", 5).put("session", "same-token")
                    .put("capabilities", if (granted) JSONArray(listOf("entity_filter")) else JSONArray())
                    .put("integration", JSONObject().put("version", "1.1.0"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))
                "panel_assistant/filter_context" -> {
                    contexts += frame
                    JSONObject().put("context", "lease-" + source.take(8))
                        .put("dashboard", frame.getString("dashboard")).put("view", frame.getString("view"))
                        .put("incarnation", "incarnation").put("generation", 1).put("audit_eligible", false)
                        .put("source", JSONObject().put("version", SOURCE_VERSION).put("hash", source).put("revision", 1))
                }
                "panel_assistant/filter_report" -> {
                    reports += frame
                    JSONObject().put("accepted", 0).put("audit", JSONObject()
                        .put("status", "incomplete").put("reason", "evidence_only"))
                }
                else -> error("Unexpected native request")
            }
            inbound.trySend(JSONObject().put("id", id).put("type", "result")
                .put("success", true).put("result", result).toString())
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        fun disconnect() { inbound.close() }
        override suspend fun close() = disconnect()
    }

    private class Fixture(
        injected: Boolean = true,
        home: String? = null,
        learningEnabled: Boolean = true,
        captureNative: (() -> CapturedDependencies?)? = null,
    ) : AutoCloseable {
        val rig = DashboardRendererRig(DashboardRendererRig.SIGNED_IN + ("dashboard_entity_learning" to learningEnabled) +
            if (home == null) emptyMap() else mapOf("home_dashboard" to home))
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
                    if (captureNative != null) captureNative() else if (!available) null else CapturedDependencies(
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
            val register: (DashboardSurface, String, Set<String>) -> Unit = { _, _, _ -> filterRegistrations++ }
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
                    override fun prepareObserverDocument(view: DashboardSurface, lease: EntityFilterTelemetry.Lease?) =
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

        fun mountForGrantChanges(serverManaged: Boolean) {
            val configuredHome = config.homeDashboard
            val authOwner = config.haAuthSnapshot().stableOwner()
            val source = if (configuredHome.isBlank()) {
                AutoScopeVerification.markVerified(configuredHome)
                EntityLearningProtocol.HomeDashboardSource.USER_DEFAULT
            } else EntityLearningProtocol.HomeDashboardSource.EXPLICIT
            val instance = "mounted-dashboard-instance"
            assertEquals(instance, config.prepareDashboardEntityInstance(DashboardRendererRig.HA, "/lovelace", instance))
            if (config.dashboardEntityLearningEnabled) {
                assertTrue(config.commitDashboardEntitySubscription(true, PREPARED.ids, applied = true))
            }
            if (serverManaged) {
                assertEquals(ServedEntityFilterStatus.APPLIED, config.commitServedEntityFilter(
                    instance, PREPARED.ids, PREPARED.hash,
                ).status)
            }
            assertEquals(serverManaged, config.dashboardEntityServerManaged)
            gate.configureEntityFilter(config, PREPARED)
            rig.set("homeDashboardResolution", OwnedHomeDashboardResolution(
                HomeDashboardResolutionOwner(authOwner, configuredHome),
                EntityLearningProtocol.HomeDashboardResolution("lovelace", source),
            ))
            rig.set("compatibilityReadyUrl", DashboardRendererRig.HA)
            rig.set("rendererRoute", HaConnectionRoutes.current(config))
            rig.set("builtAuthOwner", authOwner)
            rig.phase = RendererPhase.CONNECTED
            rig.call("attachEntityFilterGrantListener")
            create()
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

    private class Registration : SurfaceScript {
        var removed = false
        override fun remove() { removed = true }
    }

    private class Platform(val beforeRegistration: () -> Unit) : ObserverWebView() {
        val registrations = mutableListOf<Registration>()
        val active get() = registrations.filter { !it.removed }
        var assetReads = 0
        var failRegistration = false
        override fun supported(view: DashboardSurface, feature: String) = true
        // Source-text reason: exercise the actual packaged host source through the production builder.
        override fun source(view: DashboardSurface, asset: String): String {
            assetReads++
            return File("src/main/assets/$asset").readText()
        }
        override fun script(view: DashboardSurface, source: String, origins: Set<String>): SurfaceScript {
            beforeRegistration()
            check(!failRegistration) { "optional script registration failed" }
            assertTrue(source.isNotBlank())
            return Registration().also { registrations += it }
        }
        override fun listener(view: DashboardSurface, origins: Set<String>, listener: SurfaceMessageListener) {}
        override fun removeListener(view: DashboardSurface) {}
    }

    companion object {
        private const val SOURCE_VERSION = "pa-lovelace-source-v1"
        // Codec output for the original Core reply: one main view with an entity card for light.named.
        // The successor changes the view title from Original to Fresh, producing a different source.
        private const val ORIGINAL_SOURCE = "66d3632bba9e9b96db7c7e8ebbe5db980a2e07732df62b39aaf4f391ce859bfe"
        private const val FRESH_SOURCE = "4c4a56c627aad83003c95724c4b8f5ab7d8befe361b1443fd08bae5698939979"
        private val ORIGINS = setOf(DashboardRendererRig.HA)
        private val PREPARED = PreparedEntityFilter(
            "enabled:reload", listOf("light.named"), EntityFilterProtocol.hash(listOf("light.named")), Result.success("prepared script"),
        )
        private fun set(target: Any, field: String, value: Any?) = target.javaClass.getDeclaredField(field)
            .apply { isAccessible = true }.set(target, value)
    }
}
