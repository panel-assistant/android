package io.panelassistant.android.dashboard

import android.os.Handler
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityGate
import io.panelassistant.android.DashboardStatusScreens
import io.panelassistant.android.EntityHoldRig
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.PreparedEntityFilter
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverFactory
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnection
import io.panelassistant.android.panelassistant.PanelAssistantTransportConnector
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwner
import io.panelassistant.android.panelassistant.PanelAssistantTransportPhase
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class EntityObserverDocumentBridgeTest {
    @Test fun prospectiveGateCaptureStaysUnsampledUntilRegisteredAndActualBeginUsesThatSnapshot() = runTest {
        val rig = rig()
        var statusReads = 0
        var registrations = 0
        var factoryCalls = 0
        val gate = gate(authority = { statusReads++; EntityFilterAppliedAuthority("server", PENDING) }, register = { _, script, origins ->
            assertEquals("prepared script", script)
            assertEquals(ORIGINS, origins)
            registrations++
        })
        gate.configureEntityFilter(gateConfig(), PREPARED)
        val bridge = EntityObserverDocumentBridge.create(gate, gate.entityFilterLease) { applied ->
            factoryCalls++
            rig.owner.createFilterObserver(applied)
        }!!
        try {
            assertEquals(1, factoryCalls)
            assertEquals(0, statusReads)
            assertTrue(call(bridge, 1, "begin", beginParams("before-install", "main")).isNull("result"))
            assertEquals(0, statusReads)
            assertTrue(rig.socket.contexts().isEmpty())
            assertTrue(rig.socket.reports().isEmpty())
            install(gate)
            assertEquals(1, registrations)
            assertEquals(0, statusReads)
            val readyReply = call(bridge, 2, "begin", beginParams("request-2", "main"))
            assertFalse("registered capture must supply a fresh native begin", readyReply.isNull("result"))
            val ready = readyReply.getJSONObject("result")
            assertEquals(1, statusReads)
            assertTrue(call(bridge, 3, "capture", capture(ready.getString("handle"))).getJSONObject("result").getBoolean("accepted"))
            runCurrent()
            val report = rig.socket.reports().single()
            val applied = report.getJSONObject("applied")
            assertEquals(PREPARED.hash, applied.getString("hash"))
            assertEquals(1, applied.getInt("count"))
            assertEquals("server", applied.getString("authority"))
            assertEquals("filtered", applied.getString("stream"))
            assertEquals(PENDING, applied.getString("pending"))
            assertFalse(report.getBoolean("complete"))
            listOf("context", "loaded_source", "lifecycle").forEach { assertFalse(report.has(it)) }
        } finally { bridge.close(); gate.stopLease(); rig.owner.close(); runCurrent() }
    }

    @Test fun documentCloseRpcRevokesGateCaptureAndPendingNativeBeginBeforeLateResult() = runTest {
        val rig = rig(answerContexts = false)
        val gate = gate()
        gate.configureEntityFilter(gateConfig(), PREPARED)
        val witness = gate.captureObserverApplied(gate.entityFilterLease)!!
        val bridge = EntityObserverDocumentBridge.create(gate, gate.entityFilterLease, rig.owner::createFilterObserver)!!
        try {
            install(gate)
            assertNotNull(witness())
            val pending = async { bridge.receive(request(bridge, 1, "begin", beginParams("pending", "old"))) }
            runCurrent()
            val context = rig.socket.contexts().single()
            assertFalse(pending.isCompleted)
            assertTrue(call(bridge, 2, "close", JSONObject()).isNull("result"))
            assertNull(witness())
            assertNull(gate.captureObserverApplied(gate.entityFilterLease))
            runCurrent()
            assertEquals("closed", JSONObject(pending.await()!!).getString("error"))
            rig.socket.inbound.send(contextResult(context))
            runCurrent()
            assertFalse(rig.loads.snapshot().ready)
            assertTrue(rig.socket.reports().isEmpty())
            assertEquals("closed", call(bridge, 3, "begin", beginParams("late", "new")).getString("error"))
            bridge.close()
            assertEquals(1, rig.socket.contexts().size)
        } finally { bridge.close(); gate.stopLease(); rig.owner.close(); runCurrent() }
    }

    @Test fun unavailableDefaultOrExplicitNativeFactoryDoesNotRetireProspectiveRegistration() {
        PanelAssistantFilterObserverRuntime.install(null)
        var statusReads = 0
        val gate = gate(authority = { statusReads++; EntityFilterAppliedAuthority("server", PENDING) })
        gate.configureEntityFilter(gateConfig(), PREPARED)
        val witness = gate.captureObserverApplied(gate.entityFilterLease)!!
        try {
            assertNull(EntityObserverDocumentBridge.create(gate, gate.entityFilterLease))
            assertNull(EntityObserverDocumentBridge.create(gate, gate.entityFilterLease, null))
            assertEquals(0, statusReads)
            install(gate)
            assertEquals(PREPARED.hash, witness()?.hash)
            assertEquals(1, statusReads)
        } finally { witness.close(); gate.stopLease() }
    }

    @Test fun refusedOrThrowingNativeFactoryRevokesItsCapturedInstallationHarmlessly() {
        for (throws in listOf(false, true)) {
            var statusReads = 0
            var factories = 0
            val gate = gate(authority = { statusReads++; EntityFilterAppliedAuthority("server", PENDING) })
            gate.configureEntityFilter(gateConfig(), PREPARED)
            val witness = gate.captureObserverApplied(gate.entityFilterLease)!!
            try {
                val factory: PanelAssistantFilterObserverFactory = {
                    factories++
                    if (throws) error("native owner refused construction")
                    null
                }
                assertNull(EntityObserverDocumentBridge.create(gate, gate.entityFilterLease, factory))
                assertEquals(1, factories)
                assertEquals(0, statusReads)
                install(gate)
                assertEquals(PREPARED.signature, gate.entityFilterSignature)
                assertNull(witness())
                assertNull(gate.captureObserverApplied(gate.entityFilterLease))
                assertEquals(0, statusReads)
            } finally { witness.close(); gate.stopLease() }
        }
    }

    @Test fun wrongLeaseAndMissingIndependentAuthorityRefuseBeforeNativeConstruction() {
        var factories = 0
        val factory: PanelAssistantFilterObserverFactory = { factories++; error("untrusted status reached native construction") }
        for (authority in listOf<((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)?>(
            { EntityFilterAppliedAuthority("server", PENDING) }, null,
        )) {
            val gate = gate(authority)
            gate.configureEntityFilter(gateConfig(), PREPARED)
            try {
                if (authority == null) assertNull(EntityObserverDocumentBridge.create(gate, gate.entityFilterLease, factory))
                else {
                    assertNull(EntityObserverDocumentBridge.create(gate, null, factory))
                    assertNull(EntityObserverDocumentBridge.create(gate, EntityFilterTelemetry.Lease(-1), factory))
                }
                assertEquals(0, factories)
                install(gate)
                assertEquals(PREPARED.signature, gate.entityFilterSignature)
            } finally { gate.stopLease() }
        }
    }

    @Test fun lateDocumentCloseCannotRevokeSuccessorInstallationOrItsNativeCallbacks() = runTest {
        val rig = rig()
        val gate = gate()
        gate.configureEntityFilter(gateConfig(), PREPARED)
        val oldWitness = gate.captureObserverApplied(gate.entityFilterLease)!!
        val old = EntityObserverDocumentBridge.create(gate, gate.entityFilterLease, rig.owner::createFilterObserver)!!
        var fresh: EntityObserverDocumentBridge? = null
        try {
            install(gate)
            val oldHandle = bound(old, "old-document")
            assertNotNull(oldWitness())
            gate.configureEntityFilter(gateConfig(), PREPARED.copy(signature = "enabled:successor", hash = "d".repeat(16)))
            val freshWitness = gate.captureObserverApplied(gate.entityFilterLease)!!
            fresh = EntityObserverDocumentBridge.create(gate, gate.entityFilterLease, rig.owner::createFilterObserver)!!
            install(gate)
            val freshHandle = bound(fresh, "fresh-document")
            old.close()
            old.close()
            assertNull(oldWitness())
            assertEquals("d".repeat(16), freshWitness()?.hash)
            assertEquals("closed", call(old, 3, "callback", JSONObject().put("handle", oldHandle)
                .put("raw", wrapper("light.old_document"))).getString("error"))
            assertTrue(call(fresh, 3, "callback", JSONObject().put("handle", freshHandle)
                .put("raw", wrapper("light.fresh_document", listOf("sensor.fresh_missing"))))
                .getJSONObject("result").getBoolean("accepted"))
            advanceTimeBy(10_000)
            runCurrent()
            val freshData = rig.socket.dataReports().single()
            assertEquals("fresh-document", freshData.getString("view"))
            assertEquals(listOf("light.fresh_document"), freshData.getJSONArray("read").strings())
            assertEquals("d".repeat(16), freshData.getJSONObject("applied").getString("hash"))
            assertTrue(call(fresh, 4, "close", JSONObject()).isNull("result"))
            assertNull(freshWitness())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { old.close(); fresh?.close(); gate.stopLease(); rig.owner.close(); runCurrent() }
    }

    @Test fun capturedPublicationBindsItsDocumentAndLateRetirementCannotAffectSuccessor() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val rig = rig()
        var available = false
        var appliedReads = 0
        val oldPublication = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { available }
        val freshPublication = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { true }
        var oldBridge: EntityObserverDocumentBridge? = null
        var freshBridge: EntityObserverDocumentBridge? = null
        try {
            PanelAssistantFilterObserverRuntime.install(oldPublication)
            assertNull(PanelAssistantFilterObserverRuntime.captureFactory())
            assertEquals(0, appliedReads)
            available = true
            val capturedOldFactory = PanelAssistantFilterObserverRuntime.captureFactory()!!
            val oldPort = capturedOldFactory { appliedReads++; APPLIED }!!
            oldBridge = EntityObserverDocumentBridge.create(oldPort)
            assertEquals(0, appliedReads)
            val oldHandle = bound(oldBridge, "published-document")
            val raw = wrapper("light.published_document", listOf("sensor.published_missing"))
            val envelope = request(oldBridge, 3, "callback", JSONObject().put("handle", oldHandle).put("raw", raw))
            assertEquals(raw, JSONObject(envelope).getJSONObject("params").getString("raw"))
            assertTrue(JSONObject(oldBridge.receive(envelope)!!).getJSONObject("result").getBoolean("accepted"))
            runCurrent()
            val firstData = rig.socket.dataReports().single()
            assertEquals("published-document", firstData.getString("view"))
            assertEquals(listOf("light.published_document"), firstData.getJSONArray("read").strings())
            assertFalse(firstData.getBoolean("complete"))
            listOf("context", "loaded_source", "lifecycle").forEach { assertFalse(firstData.has(it)) }
            assertEquals(1, appliedReads)

            assertTrue(PanelAssistantFilterObserverRuntime.uninstall(oldPublication))
            assertNull(PanelAssistantFilterObserverRuntime.captureFactory())
            assertNull(capturedOldFactory { error("retired factory must not sample applied status") })
            assertFalse(call(oldBridge, 4, "callback", JSONObject().put("handle", oldHandle)
                .put("raw", wrapper("light.revoked_document"))).getJSONObject("result").getBoolean("accepted"))
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)

            PanelAssistantFilterObserverRuntime.install(freshPublication)
            val capturedFreshFactory = PanelAssistantFilterObserverRuntime.captureFactory()!!
            freshBridge = EntityObserverDocumentBridge.create(capturedFreshFactory { appliedReads++; APPLIED }!!)
            assertEquals(1, appliedReads)
            val freshHandle = bound(freshBridge, "successor-document")
            oldBridge.close()
            assertFalse(PanelAssistantFilterObserverRuntime.uninstall(oldPublication))
            assertSame(capturedFreshFactory, PanelAssistantFilterObserverRuntime.captureFactory())
            assertTrue(call(freshBridge, 3, "callback", JSONObject().put("handle", freshHandle)
                .put("raw", wrapper("light.successor_document", listOf("sensor.successor_missing"))))
                .getJSONObject("result").getBoolean("accepted"))
            advanceTimeBy(10_000)
            runCurrent()
            val successorData = rig.socket.dataReports().filter { it.getString("view") == "successor-document" }
            assertEquals(listOf("light.successor_document"), successorData.flatMap { it.getJSONArray("read").strings() })
            assertTrue(successorData.any { "sensor.successor_missing" in it.getJSONArray("missing").strings() })
            assertTrue(rig.socket.dataReports().none { "light.revoked_document" in it.getJSONArray("read").strings() })
            assertEquals(2, appliedReads)
            assertEquals(1, rig.socket.sent.count { it.getString("type") == "panel_assistant/hello" })
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally {
            oldBridge?.close(); freshBridge?.close()
            PanelAssistantFilterObserverRuntime.install(null)
            rig.owner.close(); runCurrent()
        }
    }

    @Test fun defaultAndStoppedOwnersPrepareNoBridgeAndNeverSampleAppliedStatus() = runTest {
        val rig = rig(enabled = false, connect = false)
        var reads = 0
        try {
            assertNull(EntityObserverDocumentBridge.create(rig.owner) { reads++; APPLIED })
            assertEquals(0, reads)
            assertTrue(rig.socket.sent.isEmpty())
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val hello = rig.socket.sent.single { it.getString("type") == "panel_assistant/hello" }
            assertFalse(hello.getJSONArray("capabilities").strings().contains("entity_filter"))
            assertNull(EntityObserverDocumentBridge.create(rig.owner) { reads++; APPLIED })
            rig.owner.close()
            assertNull(EntityObserverDocumentBridge.create(rig.owner) { reads++; APPLIED })
            assertEquals(0, reads)
        } finally { rig.owner.close(); runCurrent() }
    }

    @Test fun actualFactoryContextCaptureAndUnchangedTypedRawProduceDiagnosticData() = runTest {
        val rig = rig(connect = false)
        var reads = 0
        val bridge = EntityObserverDocumentBridge.create(rig.owner) { reads++; APPLIED }!!
        try {
            assertEquals(0, reads)
            assertTrue(rig.socket.sent.isEmpty())
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(0, reads)
            val ready = begin(bridge, 1, "actual-document")
            assertEquals(1, reads)
            assertEquals("request-1", ready.getString("request"))
            assertEquals("lease-${rig.socket.contexts().single().getLong("id")}", ready.getString("context"))
            assertFalse(ready.has("session"))
            assertFalse(ready.has("id"))
            val handle = ready.getString("handle")
            assertTrue(call(bridge, 2, "capture", capture(handle)).getJSONObject("result").getBoolean("accepted"))
            val raw = " \n{\"payload\":{\"missing\":[\"sensor.\\u0061bsent\"],\"accessed\":{\"light.\\u006bitchen\":3}},\"type\":\"entityLearningAccesses\"}\t"
            val envelope = request(bridge, 3, "callback", JSONObject().put("handle", handle).put("raw", raw))
            assertEquals(raw, JSONObject(envelope).getJSONObject("params").getString("raw"))
            val callback = JSONObject(bridge.receive(envelope)!!)
            assertTrue(callback.getJSONObject("result").getBoolean("accepted"))
            assertEquals(handle, callback.getJSONObject("result").getString("handle"))
            assertEquals(4L, rig.reporter.snapshot().currentActivity)
            runCurrent()
            val report = rig.socket.dataReports().single()
            assertEquals("actual-document", report.getString("view"))
            assertEquals(listOf("light.kitchen"), report.getJSONArray("read").strings())
            assertEquals(listOf("sensor.absent"), report.getJSONArray("missing").strings())
            assertFalse(report.getBoolean("complete"))
            listOf("context", "loaded_source", "lifecycle").forEach { assertFalse(report.has(it)) }
            assertFalse(rig.reporter.snapshot().outstanding)
            assertEquals((1L..rig.socket.sent.size.toLong()).toList(), rig.socket.sent.map { it.getLong("id") })
        } finally { bridge.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun oldDocumentRequestsAndTeardownCannotAcquireOrRetireSuccessor() = runTest {
        val rig = rig()
        val old = EntityObserverDocumentBridge.create(rig.owner) { APPLIED }!!
        val fresh = EntityObserverDocumentBridge.create(rig.owner) { APPLIED }!!
        try {
            val oldHandle = bound(old, "old-document")
            val freshHandle = bound(fresh, "current-document")
            assertNotEquals(old.document, fresh.document)
            assertNotEquals(oldHandle, freshHandle)
            val earlier = rig.socket.reports().toList()
            assertTrue("a prior empty status must not count as current data", earlier.all {
                it.getJSONArray("read").length() == 0 && it.getJSONArray("missing").length() == 0
            })
            val wrongDocument = request(old, 100, "close", JSONObject())
            assertNull(fresh.receive(wrongDocument))
            assertNull(fresh.receive(request(old, 101, "begin", beginParams("old-request", "old-document"))))
            old.close()
            val oldReply = JSONObject(old.receive(request(old, 102, "callback", JSONObject()
                .put("handle", oldHandle).put("raw", wrapper("light.old_document"))))!!)
            assertEquals("closed", oldReply.getString("error"))
            val result = call(fresh, 3, "callback", JSONObject().put("handle", freshHandle)
                .put("raw", wrapper("light.current_document", listOf("sensor.current_missing"))))
            assertTrue(result.getJSONObject("result").getBoolean("accepted"))
            runCurrent()
            val data = rig.socket.reports().drop(earlier.size).single { it.getJSONArray("read").length() > 0 }
            assertEquals("current-document", data.getString("view"))
            assertEquals(listOf("light.current_document"), data.getJSONArray("read").strings())
            assertFalse(data.toString().contains("light.old_document"))
            assertEquals(2, rig.socket.contexts().size)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { old.close(); fresh.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun closeCancelsCapturedPendingBeginAndItsLateResultCannotPublishOwnership() = runTest {
        val rig = rig(answerContexts = false)
        val bridge = EntityObserverDocumentBridge.create(rig.owner) { APPLIED }!!
        try {
            val pending = async { bridge.receive(request(bridge, 1, "begin", beginParams("pending", "old"))) }
            runCurrent()
            val context = rig.socket.contexts().single()
            assertFalse(pending.isCompleted)
            bridge.close()
            runCurrent()
            val reply = pending.await()
            assertNotNull(reply)
            assertEquals("closed", JSONObject(reply!!).getString("error"))
            rig.socket.inbound.send(contextResult(context))
            runCurrent()
            assertTrue(rig.socket.dataReports().isEmpty())
            assertFalse(rig.loads.snapshot().ready)
            assertEquals(0, rig.reporter.snapshot().trackedIds)
            assertEquals("closed", call(bridge, 2, "begin", beginParams("late", "new")).getString("error"))
            assertEquals(1, rig.socket.contexts().size)
        } finally { bridge.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun independentRpcTimeoutDoesNotBlessTheLaterNativeContextAnswer() = runTest {
        val rig = rig(answerContexts = false)
        val bridge = EntityObserverDocumentBridge.create(rig.owner) { APPLIED }!!
        try {
            val pending = async { bridge.receive(request(bridge, 1, "begin", beginParams("pending", "old"))) }
            runCurrent()
            val context = rig.socket.contexts().single()
            advanceTimeBy(1800)
            runCurrent()
            assertEquals("timeout", JSONObject(pending.await()!!).getString("error"))
            rig.socket.inbound.send(contextResult(context))
            runCurrent()
            assertFalse(rig.loads.snapshot().ready)
            assertTrue(rig.socket.dataReports().isEmpty())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
        } finally { bridge.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun completeRpcBudgetIsDistinctFromTheUnchangedRawCallbackBudget() = runTest {
        val rig = rig()
        val bridge = EntityObserverDocumentBridge.create(rig.owner) { APPLIED }!!
        try {
            val handle = bound(bridge, "bounded")
            val body = wrapper("light.bounded", listOf("sensor.absent"))
            val raw = "\t".repeat(66560 - body.length) + body
            assertEquals(66560, raw.length)
            val envelope = request(bridge, 3, "callback", JSONObject().put("handle", handle).put("raw", raw))
            assertTrue(envelope.length > 66560)
            assertTrue(envelope.length < 400000)
            assertTrue(JSONObject(bridge.receive(envelope)!!).getJSONObject("result").getBoolean("accepted"))
            runCurrent()
            assertEquals(listOf("light.bounded"), rig.socket.dataReports().single().getJSONArray("read").strings())

            val valid = request(bridge, 4, "sourceError", JSONObject().put("handle", "unknown"))
            val maximum = valid + " ".repeat(400000 - valid.length)
            assertEquals(400000, maximum.length)
            assertFalse(JSONObject(bridge.receive(maximum)!!).getJSONObject("result").getBoolean("accepted"))
            val tooLarge = request(bridge, 5, "close", JSONObject()).let { it + " ".repeat(400001 - it.length) }
            assertNull(bridge.receive(tooLarge))
            assertTrue(rig.loads.snapshot().ready)
            // Oversized RPC refusal does not consume its id or redirect a close into this port.
            assertTrue(call(bridge, 5, "callback", JSONObject().put("handle", handle)
                .put("raw", wrapper("light.after_rpc_refusal"))).getJSONObject("result").getBoolean("accepted"))
        } finally { bridge.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun invalidAndReusedRpcRequestsRefuseBeforeNativeDispatchAndDoNotEchoParams() = runTest {
        val rig = rig()
        val bridge = EntityObserverDocumentBridge.create(rig.owner) { APPLIED }!!
        try {
            val ready = begin(bridge, 1, "saved-view")
            val reused = call(bridge, 1, "begin", beginParams("reused", "other-view"))
            assertEquals("invalid_request", reused.getString("error"))
            assertEquals(1, rig.socket.contexts().size)
            val malformed = request(bridge, 2, "begin", beginParams("secret-request", "secret-view").put("extra", "sensitive-value"))
            val refusal = bridge.receive(malformed)!!
            assertEquals("invalid_request", JSONObject(refusal).getString("error"))
            assertFalse(refusal.contains("sensitive-value"))
            assertFalse(refusal.contains("secret-request"))
            assertEquals(1, rig.socket.contexts().size)
            assertEquals("invalid_request", call(bridge, 2, "begin", beginParams("repaired", "other-view")).getString("error"))
            assertEquals(1, rig.socket.contexts().size)
            val capture = call(bridge, 3, "capture", capture(ready.getString("handle")))
            assertTrue(capture.getJSONObject("result").getBoolean("accepted"))
            assertTrue(call(bridge, 4, "callback", JSONObject().put("handle", ready.getString("handle"))
                .put("raw", wrapper("light.still_owned"))).getJSONObject("result").getBoolean("accepted"))
        } finally { bridge.close(); rig.owner.close(); runCurrent() }
    }

    @Test fun nullTrustedAppliedSnapshotRefusesBeginWithoutInventingAStatusOrContext() = runTest {
        val rig = rig()
        var reads = 0
        val bridge = EntityObserverDocumentBridge.create(rig.owner) { reads++; null }!!
        try {
            assertEquals(0, reads)
            val reply = call(bridge, 1, "begin", beginParams("no-status", "main"))
            assertTrue(reply.isNull("result"))
            assertEquals(1, reads)
            assertTrue(rig.socket.contexts().isEmpty())
            assertTrue(rig.socket.reports().isEmpty())
        } finally { bridge.close(); rig.owner.close(); runCurrent() }
    }

    private data class Rig(
        val owner: PanelAssistantTransportOwner,
        val reporter: PanelAssistantFilterReporter,
        val loads: PanelAssistantFilterLoadOwner,
        val socket: Socket,
    )

    private fun gate(
        authority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)? = { EntityFilterAppliedAuthority("server", PENDING) },
        register: (WebView, String, Set<String>) -> Unit = { _, _, _ -> },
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
        documentStartSupported = { true }, appliedAuthority = authority, registerDocumentStart = register,
    )

    private fun gateConfig() = Config(fakePreferences(initial = mapOf("dashboard_entity_learning" to false)).instance)

    private fun install(gate: DashboardEntityGate) = gate.installDocumentStartFilter(
        EntityHoldRig.allocate(WebView::class.java), gateConfig(), ORIGINS,
    )

    private fun TestScope.rig(enabled: Boolean = true, connect: Boolean = true, answerContexts: Boolean = true): Rig {
        val reporter = PanelAssistantFilterReporter()
        var nonce = 0L
        val loads = PanelAssistantFilterLoadOwner(reporter, { testScheduler.currentTime }) { "nonce-${++nonce}" }
        val socket = Socket(answerContexts, if (enabled) listOf("entity_filter") else emptyList())
        var connected = false
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ ->
                if (connected) throw IOException("offline")
                connected = true
                socket
            },
            workerDispatcher = StandardTestDispatcher(testScheduler), monotonicMillis = { testScheduler.currentTime },
            jitter = { it }, log = {}, observeForHello = { true },
            filterReporter = reporter.takeIf { enabled }, filterLoads = loads.takeIf { enabled },
        )
        if (connect) { owner.replaceDemand(DEMAND); runCurrent() }
        return Rig(owner, reporter, loads, socket)
    }

    private suspend fun begin(bridge: EntityObserverDocumentBridge, id: Long, view: String): JSONObject =
        call(bridge, id, "begin", beginParams("request-$id", view)).getJSONObject("result")

    private suspend fun bound(bridge: EntityObserverDocumentBridge, view: String): String {
        val handle = begin(bridge, 1, view).getString("handle")
        assertTrue(call(bridge, 2, "capture", capture(handle)).getJSONObject("result").getBoolean("accepted"))
        return handle
    }

    private suspend fun call(bridge: EntityObserverDocumentBridge, id: Long, method: String, params: JSONObject): JSONObject =
        JSONObject(bridge.receive(request(bridge, id, method, params))!!)

    private class Socket(val answerContexts: Boolean, val capabilities: List<String>) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JSONObject>()
        fun contexts() = sent.filter { it.getString("type") == "panel_assistant/filter_context" }
        fun reports() = sent.filter { it.getString("type") == "panel_assistant/filter_report" }
        fun dataReports() = reports().filter { it.getJSONArray("read").length() > 0 || it.getJSONArray("missing").length() > 0 }
        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            val id = frame.getLong("id")
            when (frame.getString("type")) {
                "panel_assistant/hello" -> inbound.trySend(result(id, JSONObject().put("protocol", 5)
                    .put("session", "native-session").put("capabilities", JSONArray(capabilities))
                    .put("integration", JSONObject().put("version", "1.1.0"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))))
                "panel_assistant/filter_context" -> if (answerContexts) inbound.trySend(contextResult(frame))
                "panel_assistant/filter_report" -> inbound.trySend(result(id, JSONObject().put("accepted", 0)
                    .put("audit", JSONObject().put("status", "incomplete").put("reason", "evidence_only"))))
                "ping" -> inbound.trySend(JSONObject().put("id", id).put("type", "pong").toString())
            }
        }
        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }
        override suspend fun close() { inbound.close() }
    }

    companion object {
        private val CREDENTIAL = HaAuthOwner("https://ha.example", "refresh", "client", "")
        private val DEMAND = PanelAssistantTransportDemand(CREDENTIAL, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
        private val APPLIED = PanelAssistantFilterReporter.Applied()
        private val PENDING = "b".repeat(16)
        private val ORIGINS = setOf("https://ha.example")
        private val PREPARED = PreparedEntityFilter("enabled:prepared", listOf("light.one"),
            EntityFilterProtocol.hash(listOf("light.one")), Result.success("prepared script"))
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity("pa-lovelace-source-v1", "c".repeat(64))
        private fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun beginParams(request: String, view: String) = JSONObject().put("request", request).put("dashboard", "lovelace").put("view", view)
        private fun capture(handle: String) = JSONObject().put("handle", handle).put("source", JSONObject().put("version", SOURCE.version).put("hash", SOURCE.hash))
        private fun request(bridge: EntityObserverDocumentBridge, id: Long, method: String, params: JSONObject) =
            JSONObject().put("v", 1).put("document", bridge.document).put("id", id).put("method", method).put("params", params).toString()
        private fun wrapper(id: String, missing: List<String> = emptyList()) = JSONObject().put("type", "entityLearningAccesses")
            .put("payload", JSONObject().put("accessed", JSONObject().put(id, 1)).put("missing", JSONArray(missing))).toString()
        private fun result(id: Long, value: JSONObject) = JSONObject().put("id", id).put("type", "result")
            .put("success", true).put("result", value).toString()
        private fun contextResult(request: JSONObject) = result(request.getLong("id"), JSONObject()
            .put("context", "lease-${request.getLong("id")}").put("dashboard", request.getString("dashboard"))
            .put("view", request.getString("view")).put("incarnation", "incarnation-a")
            .put("source", JSONObject().put("version", SOURCE.version).put("hash", SOURCE.hash).put("revision", 1))
            .put("generation", 1).put("audit_eligible", false))
    }
}
