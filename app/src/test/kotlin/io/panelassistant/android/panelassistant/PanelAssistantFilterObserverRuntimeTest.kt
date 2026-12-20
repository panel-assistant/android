package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantFilterObserverRuntimeTest {
    @Test fun `absent and unavailable publications do not expose a factory or sample applied state`() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val socket = Socket("lazy")
        val rig = rig(socket, connect = false)
        var available = false
        var appliedReads = 0
        val publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { available }
        try {
            assertNull(PanelAssistantFilterObserverRuntime.captureFactory())
            PanelAssistantFilterObserverRuntime.install(publication)
            assertNull(PanelAssistantFilterObserverRuntime.captureFactory())
            available = true
            val captured = PanelAssistantFilterObserverRuntime.captureFactory()!!
            available = false
            assertNull(captured.invoke { appliedReads++; APPLIED })
            assertNull(PanelAssistantFilterObserverRuntime.captureFactory())
            available = true
            assertNotNull(captured.invoke { appliedReads++; APPLIED })
            assertEquals(0, appliedReads)
            assertTrue(socket.sent.isEmpty())
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `captured publication lazily creates an observer on its exact accepted native owner`() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val socket = Socket("published-owner")
        val rig = rig(socket, connect = false)
        var appliedReads = 0
        val publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            val factory = PanelAssistantFilterObserverRuntime.captureFactory()!!
            val port = factory.invoke { appliedReads++; APPLIED }!!
            assertEquals(0, appliedReads)
            assertTrue(socket.sent.isEmpty())
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val handle = bound(port, "published", "saved-view")
            assertEquals(1, appliedReads)
            assertTrue(port.callback(handle, wrapper("light.published")).getBoolean("accepted"))
            runCurrent()
            val report = socket.reports().single()
            assertEquals("published-owner", report.getString("session"))
            assertEquals("lovelace", report.getString("dashboard"))
            assertEquals("saved-view", report.getString("view"))
            assertEquals(listOf("light.published"), report.getJSONArray("read").strings())
            assertFalse(report.getBoolean("complete"))
            assertFalse(report.has("context"))
            assertFalse(rig.reporter.snapshot().outstanding)
            assertEquals((1L..socket.sent.size.toLong()).toList(), socket.sent.map { it.getLong("id") })
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `uninstall revokes cached factories and bound ports without closing their native connection`() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val socket = Socket("revoked-publication")
        val rig = rig(socket)
        val publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            val factory = PanelAssistantFilterObserverRuntime.captureFactory()!!
            val old = factory.invoke { APPLIED }!!
            val oldHandle = bound(old, "old", "old-view")
            assertTrue(PanelAssistantFilterObserverRuntime.uninstall(publication))
            assertNull(PanelAssistantFilterObserverRuntime.captureFactory())
            assertNull(factory.invoke { error("revoked factory must not sample applied state") })
            assertFalse(old.callback(oldHandle, wrapper("light.revoked")).getBoolean("accepted"))
            assertNull(old.begin("closed", "lovelace", "old-view"))
            runCurrent()
            assertFalse(rig.loads.snapshot().ready)
            assertTrue(rig.loads.snapshot().active)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
            // Revocation refuses new reads; it does not roll back an already captured source status.
            val retiredStatus = socket.reports().single()
            assertEquals("old-view", retiredStatus.getString("view"))
            assertEquals(0, retiredStatus.getJSONArray("read").length())
            assertEquals(0, retiredStatus.getJSONArray("missing").length())

            val direct = rig.owner.createFilterObserver { APPLIED }!!
            try {
                val current = bound(direct, "direct", "current-view")
                assertTrue(direct.callback(current, wrapper("light.still_connected")).getBoolean("accepted"))
                runCurrent()
                assertEquals(listOf("light.still_connected"), socket.reports().drop(1).single().getJSONArray("read").strings())
                assertFalse(rig.reporter.snapshot().outstanding)
            } finally { direct.close() }
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `late uninstall of an old publication cannot clear or retarget its successor`() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val oldSocket = Socket("old-owner")
        val oldRig = rig(oldSocket)
        val nextSocket = Socket("next-owner")
        val nextRig = rig(nextSocket)
        val oldPublication = PanelAssistantFilterObserverRuntime.Publication(oldRig.owner) { true }
        val nextPublication = PanelAssistantFilterObserverRuntime.Publication(nextRig.owner) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(oldPublication)
            val oldFactory = PanelAssistantFilterObserverRuntime.captureFactory()!!
            val oldPort = oldFactory.invoke { APPLIED }!!
            val oldHandle = bound(oldPort, "old", "old-view")
            PanelAssistantFilterObserverRuntime.install(nextPublication)
            assertFalse(PanelAssistantFilterObserverRuntime.uninstall(oldPublication))
            assertNull(oldFactory.invoke { error("old closure cannot target the new owner") })
            assertFalse(oldPort.callback(oldHandle, wrapper("light.old")).getBoolean("accepted"))

            val current = PanelAssistantFilterObserverRuntime.captureFactory()!!.invoke { APPLIED }!!
            val currentHandle = bound(current, "next", "next-view")
            assertTrue(current.callback(currentHandle, wrapper("light.next")).getBoolean("accepted"))
            runCurrent()
            val retiredStatus = oldSocket.reports().single()
            assertEquals("old-view", retiredStatus.getString("view"))
            assertEquals(0, retiredStatus.getJSONArray("read").length())
            assertEquals(0, retiredStatus.getJSONArray("missing").length())
            val report = nextSocket.reports().single()
            assertEquals("next-owner", report.getString("session"))
            assertEquals("next-view", report.getString("view"))
            assertEquals(listOf("light.next"), report.getJSONArray("read").strings())
            assertFalse(nextRig.reporter.snapshot().outstanding)
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            oldRig.owner.close()
            nextRig.owner.close()
            runCurrent()
        }
    }

    @Test fun `reinstalling a permanently retired publication cannot replace a bound successor`() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val oldRig = rig(Socket("retired-owner"))
        val socket = Socket("current-owner")
        val rig = rig(socket)
        val retired = PanelAssistantFilterObserverRuntime.Publication(oldRig.owner) { true }
        val current = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(retired)
            val retiredFactory = PanelAssistantFilterObserverRuntime.captureFactory()!!
            assertTrue(PanelAssistantFilterObserverRuntime.uninstall(retired))
            PanelAssistantFilterObserverRuntime.install(current)
            val port = PanelAssistantFilterObserverRuntime.captureFactory()!!.invoke { APPLIED }!!
            val handle = bound(port, "current", "current-view")

            PanelAssistantFilterObserverRuntime.install(retired)
            assertNull(retiredFactory.invoke { error("retirement is permanent") })
            assertNotNull(PanelAssistantFilterObserverRuntime.captureFactory())
            assertTrue(rig.loads.snapshot().ready)
            assertTrue(port.callback(handle, wrapper("light.current")).getBoolean("accepted"))
            runCurrent()
            assertEquals(listOf("light.current"), socket.reports().single().getJSONArray("read").strings())
            assertFalse(rig.reporter.snapshot().outstanding)
            assertTrue(PanelAssistantFilterObserverRuntime.uninstall(current))
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            oldRig.owner.close()
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `revoking a pending begin cannot publish a port handle from its late native answer`() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val socket = Socket("late-answer", answerContext = false)
        val rig = rig(socket)
        val publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            val factory = PanelAssistantFilterObserverRuntime.captureFactory()!!
            val port = factory.invoke { APPLIED }!!
            val pending = async { port.begin("pending", "lovelace", "old-view") }
            runCurrent()
            val oldRequest = socket.contexts().single()
            assertFalse(pending.isCompleted)
            assertTrue(PanelAssistantFilterObserverRuntime.uninstall(publication))
            runCurrent()
            assertTrue(pending.isCancelled)
            socket.inbound.trySend(contextResult(oldRequest))
            runCurrent()
            assertFalse(rig.loads.snapshot().ready)
            assertTrue(socket.reports().isEmpty())
            assertNull(factory.invoke { error("late answer cannot revive a publication") })
            assertNull(port.begin("retry", "lovelace", "old-view"))
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)

            socket.answerContext = true
            val fresh = rig.owner.createFilterObserver { APPLIED }!!
            try {
                val handle = bound(fresh, "fresh", "fresh-view")
                assertTrue(fresh.callback(handle, wrapper("light.fresh")).getBoolean("accepted"))
                runCurrent()
                assertEquals(2, socket.contexts().size)
                assertEquals("fresh-view", socket.reports().single().getString("view"))
                assertEquals(listOf("light.fresh"), socket.reports().single().getJSONArray("read").strings())
                assertFalse(rig.reporter.snapshot().outstanding)
            } finally { fresh.close() }
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `publication refresh sends changed status through its existing native load only`() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        val socket = Socket("refresh-owner")
        val rig = rig(socket)
        var status = APPLIED
        var samples = 0
        val publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            val port = requireNotNull(PanelAssistantFilterObserverRuntime.captureFactory())
                .invoke { samples++; status }!!
            val handle = bound(port, "refresh", "saved-view")
            runCurrent()
            assertEquals(1, socket.reports().size)
            status = PanelAssistantFilterReporter.Applied("b".repeat(16), 1, "server", "filtered", "c".repeat(16))
            publication.refreshApplied()
            runCurrent()
            val reports = socket.reports()
            assertEquals(2, reports.size)
            val refreshed = reports.last()
            assertEquals("saved-view", refreshed.getString("view"))
            assertEquals("server", refreshed.getJSONObject("applied").getString("authority"))
            assertEquals("b".repeat(16), refreshed.getJSONObject("applied").getString("hash"))
            assertEquals("c".repeat(16), refreshed.getJSONObject("applied").getString("pending"))
            assertEquals(0, refreshed.getJSONArray("read").length())
            assertEquals(0, refreshed.getJSONArray("missing").length())
            assertEquals(1, socket.contexts().size)
            assertTrue(port.callback(handle, wrapper("light.same_load")).getBoolean("accepted"))

            assertTrue(PanelAssistantFilterObserverRuntime.uninstall(publication))
            val before = samples
            publication.refreshApplied()
            runCurrent()
            assertEquals(before, samples)
            assertFalse(port.callback(handle, wrapper("light.retired")).getBoolean("accepted"))
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `paired dependencies lazily use one captured native owner and applied supplier`() = runTest {
        val socket = Socket("paired-owner")
        val rig = rig(socket, connect = false)
        val lease = EntityFilterTelemetry.stopped()
        var samples = 0
        var sampledLease: EntityFilterTelemetry.Lease? = null
        val wanted = "a".repeat(16)
        val publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner, appliedAuthority = {
            samples++
            sampledLease = it
            EntityFilterAppliedAuthority("server", wanted)
        }) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            val captured = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            val port = requireNotNull(captured.factory {
                captured.appliedAuthority(lease)?.let { facts ->
                    PanelAssistantFilterReporter.Applied(authority = facts.authority, pending = facts.wantedHash)
                }
            })
            assertEquals(0, samples)
            assertTrue(socket.sent.isEmpty())
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val handle = bound(port, "paired-request", "paired-view")
            assertSame(lease, sampledLease)
            assertEquals(1, samples)
            assertTrue(port.callback(handle, wrapper("light.paired")).getBoolean("accepted"))
            runCurrent()
            val report = socket.reports().single()
            assertEquals("paired-owner", report.getString("session"))
            assertEquals("paired-view", report.getString("view"))
            assertEquals(listOf("light.paired"), report.getJSONArray("read").strings())
            assertEquals("server", report.getJSONObject("applied").getString("authority"))
            assertEquals(wanted, report.getJSONObject("applied").getString("pending"))
            assertFalse(report.getBoolean("complete"))
            assertFalse(rig.reporter.snapshot().outstanding)
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            EntityFilterTelemetry.stop(lease)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `paired dependencies never follow replacement and late teardown preserves successor`() = runTest {
        val first = rig(Socket("old"), connect = false)
        val second = rig(Socket("next"), connect = false)
        val lease = EntityFilterTelemetry.stopped()
        val old = PanelAssistantFilterObserverRuntime.Publication(first.owner,
            appliedAuthority = { EntityFilterAppliedAuthority("server", null) }) { true }
        val next = PanelAssistantFilterObserverRuntime.Publication(second.owner,
            appliedAuthority = { EntityFilterAppliedAuthority("manual", null) }) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(old)
            val captured = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertEquals("server", captured.appliedAuthority(lease)?.authority)
            PanelAssistantFilterObserverRuntime.install(next)
            assertNull(captured.appliedAuthority(lease))
            assertNull(captured.factory { error("retired factory must not sample") })
            val successor = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertEquals("manual", successor.appliedAuthority(lease)?.authority)
            assertFalse(PanelAssistantFilterObserverRuntime.uninstall(old))
            assertSame(successor, PanelAssistantFilterObserverRuntime.captureDependencies())
            assertNotNull(successor.factory { APPLIED })
            assertTrue(PanelAssistantFilterObserverRuntime.uninstall(next))
            assertNull(successor.appliedAuthority(lease))
            assertNull(successor.factory { APPLIED })
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            EntityFilterTelemetry.stop(lease)
            first.owner.close(); second.owner.close()
            runCurrent()
        }
    }

    @Test fun `managed documents can capture their observer only while native hello grants entity filtering`() = runTest {
        val ungranted = Socket("ungranted", capabilities = emptyList())
        val granted = Socket("granted")
        val downgraded = Socket("downgraded", capabilities = emptyList())
        val rig = rig(ungranted, granted, downgraded, connect = false)
        val lease = EntityFilterTelemetry.stopped()
        val authority = EntityFilterAppliedAuthority("panel", null)
        val publication = PanelAssistantFilterObserverRuntime.Publication.forManagedLoads(
            rig.owner, rig.loads, appliedAuthority = { authority }, available = { true },
        )
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())

            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(listOf("entity_filter"), ungranted.sent.first().getJSONArray("capabilities").strings())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())

            rig.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            val captured = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertEquals(authority, captured.appliedAuthority(lease))
            val port = requireNotNull(captured.factory { APPLIED })
            val handle = bound(port, "granted", "main")
            assertTrue(port.callback(handle, wrapper("light.granted")).getBoolean("accepted"))
            runCurrent()
            assertEquals("granted", granted.contexts().single().getString("session"))
            assertEquals(listOf("light.granted"), granted.reports().single().getJSONArray("read").strings())

            rig.owner.replaceDemand(DEMAND.copy(routeEpoch = 2))
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertNull(captured.appliedAuthority(lease))
            assertNull(captured.factory { error("revoked factory must not sample applied state") })
            runCurrent()
            assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertFalse(port.callback(handle, wrapper("light.retired")).getBoolean("accepted"))
            assertNull(port.begin("retired", "lovelace", "main"))
            assertTrue(ungranted.contexts().isEmpty())
            assertTrue(ungranted.reports().isEmpty())
            assertTrue(downgraded.contexts().isEmpty())
            assertTrue(downgraded.reports().isEmpty())
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            EntityFilterTelemetry.stop(lease)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `a successor grant with the same session token requires a fresh document capture`() = runTest {
        val initial = Socket("reused-token")
        val successor = Socket("reused-token")
        val rig = rig(initial, successor, connect = false)
        val lease = EntityFilterTelemetry.stopped()
        val authority = EntityFilterAppliedAuthority("panel", null)
        val publication = PanelAssistantFilterObserverRuntime.Publication.forManagedLoads(
            rig.owner, rig.loads, appliedAuthority = { authority }, available = { true },
        )
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            rig.owner.replaceDemand(DEMAND)
            runCurrent()
            val captured = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertSame(captured, PanelAssistantFilterObserverRuntime.captureDependencies())
            val previousPort = requireNotNull(captured.factory { APPLIED })
            val previousHandle = bound(previousPort, "initial", "main")
            assertEquals("reused-token", initial.contexts().single().getString("session"))

            // Replace the session after this port's admission read, before native begin reserves a load.
            val racingPort = requireNotNull(captured.factory {
                rig.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.CONNECTED, rig.owner.status.phase)
                assertEquals("panel_assistant/hello", successor.sent.first().getString("type"))
                APPLIED
            })
            assertNull(racingPort.begin("racing", "lovelace", "main"))
            assertTrue(successor.contexts().isEmpty())

            assertNull(captured.appliedAuthority(lease))
            assertNull(captured.factory { error("previous grant's factory must not revive") })
            val fresh = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertEquals(authority, fresh.appliedAuthority(lease))
            val port = requireNotNull(fresh.factory { APPLIED })
            val handle = bound(port, "fresh", "main")

            assertNull(previousPort.begin("stale", "lovelace", "main"))
            assertFalse(previousPort.callback(previousHandle, wrapper("light.retired")).getBoolean("accepted"))
            assertTrue(port.callback(handle, wrapper("light.fresh")).getBoolean("accepted"))
            runCurrent()
            assertEquals("reused-token", successor.contexts().single().getString("session"))
            assertEquals(listOf("light.fresh"), successor.reports().single().getJSONArray("read").strings())
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            EntityFilterTelemetry.stop(lease)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `paired authority refuses service unavailability before and during sampling`() = runTest {
        val rig = rig(Socket("unavailable"), connect = false)
        val lease = EntityFilterTelemetry.stopped()
        var available = true
        var samples = 0
        val publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner, appliedAuthority = {
            samples++
            available = false
            EntityFilterAppliedAuthority("server", null)
        }) { available }
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            val captured = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            available = false
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertNull(captured.appliedAuthority(lease))
            assertNull(captured.factory { error("unavailable factory must not sample") })
            assertEquals(0, samples)
            available = true
            assertNull(captured.appliedAuthority(lease))
            assertEquals(1, samples)
            assertNull(captured.factory { APPLIED })
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            EntityFilterTelemetry.stop(lease)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `paired authority discards a result retired reentrantly during sampling`() = runTest {
        val rig = rig(Socket("reentrant"), connect = false)
        val lease = EntityFilterTelemetry.stopped()
        lateinit var publication: PanelAssistantFilterObserverRuntime.Publication
        publication = PanelAssistantFilterObserverRuntime.Publication(rig.owner, appliedAuthority = {
            PanelAssistantFilterObserverRuntime.uninstall(publication)
            EntityFilterAppliedAuthority("server", null)
        }) { true }
        try {
            PanelAssistantFilterObserverRuntime.install(publication)
            val captured = requireNotNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertNull(captured.appliedAuthority(lease))
            assertNull(captured.factory { APPLIED })
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            EntityFilterTelemetry.stop(lease)
            rig.owner.close()
            runCurrent()
        }
    }

    @Test fun `load-only publication keeps legacy factory without inventing paired authority`() = runTest {
        val socket = Socket("load-only")
        val rig = rig(socket, connect = false)
        try {
            PanelAssistantFilterObserverRuntime.install(null)
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            PanelAssistantFilterObserverRuntime.install(PanelAssistantFilterObserverRuntime.Publication(rig.owner) { true })
            assertNull(PanelAssistantFilterObserverRuntime.captureDependencies())
            assertNotNull(requireNotNull(PanelAssistantFilterObserverRuntime.captureFactory()).invoke { APPLIED })
            assertTrue(socket.sent.isEmpty())
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            rig.owner.close()
            runCurrent()
        }
    }

    private data class Rig(
        val owner: PanelAssistantTransportOwner,
        val reporter: PanelAssistantFilterReporter,
        val loads: PanelAssistantFilterLoadOwner,
    )

    private fun TestScope.rig(vararg sockets: Socket, connect: Boolean = true): Rig {
        val reporter = PanelAssistantFilterReporter()
        var nonce = 0L
        val loads = PanelAssistantFilterLoadOwner(reporter,
            monotonicMillis = { testScheduler.currentTime }, nonce = { "nonce-${++nonce}" })
        val remaining = sockets.toMutableList()
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = CREDENTIAL) },
            connector = PanelAssistantTransportConnector { _, _ ->
                remaining.removeFirstOrNull() ?: throw IOException("offline")
            },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime }, jitter = { it }, log = {},
            observeForHello = { true }, filterReporter = reporter, filterLoads = loads,
        )
        if (connect) {
            owner.replaceDemand(DEMAND)
            runCurrent()
        }
        return Rig(owner, reporter, loads)
    }

    private suspend fun TestScope.bound(port: PanelAssistantFilterObserverPort, request: String, view: String): String {
        val beginning = async { port.begin(request, "lovelace", view) }
        runCurrent()
        val handle = beginning.await()!!.getString("handle")
        assertTrue(port.capture(handle, SOURCE).getBoolean("accepted"))
        return handle
    }

    private class Socket(
        val token: String,
        var answerContext: Boolean = true,
        val capabilities: List<String> = listOf("entity_filter"),
    ) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JSONObject>()
        fun contexts() = sent.filter { it.getString("type") == "panel_assistant/filter_context" }
        fun reports() = sent.filter { it.getString("type") == "panel_assistant/filter_report" }
        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            sent += frame
            val id = frame.getLong("id")
            when (frame.getString("type")) {
                "panel_assistant/hello" -> inbound.trySend(result(id, JSONObject().put("protocol", 5)
                    .put("session", token).put("capabilities", JSONArray(capabilities))
                    .put("integration", JSONObject().put("version", "1.1.0"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))))
                "panel_assistant/filter_context" -> if (answerContext) inbound.trySend(contextResult(frame))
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
        private val SOURCE = PanelAssistantFilterLoadOwner.SourceIdentity("pa-lovelace-source-v1", "c".repeat(64))
        private fun JSONArray.strings() = (0 until length()).map(::getString)
        private fun wrapper(id: String) = JSONObject().put("type", "entityLearningAccesses")
            .put("payload", JSONObject().put("accessed", JSONObject().put(id, 1)).put("missing", JSONArray())).toString()
        private fun result(id: Long, value: JSONObject) = JSONObject().put("id", id).put("type", "result")
            .put("success", true).put("result", value).toString()
        private fun contextResult(request: JSONObject) = result(request.getLong("id"),
            JSONObject().put("context", "lease-${request.getLong("id")}")
                .put("dashboard", request.getString("dashboard")).put("view", request.getString("view"))
                .put("incarnation", "incarnation-a").put("source", JSONObject().put("version", SOURCE.version)
                    .put("hash", SOURCE.hash).put("revision", 1))
                .put("generation", 1).put("audit_eligible", false))
    }
}
