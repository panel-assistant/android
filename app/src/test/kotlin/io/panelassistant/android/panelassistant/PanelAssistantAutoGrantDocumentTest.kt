package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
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
class PanelAssistantAutoGrantDocumentTest {
    private val account = HaAuthOwner("https://ha.example", "refresh", "client", "")
    private val demand = PanelAssistantTransportDemand(account, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0", 1))
    private val applied = PanelAssistantFilterReporter.Applied()

    private class Socket(private val granted: Boolean) : PanelAssistantTransportConnection {
        private val inbound = Channel<String>(Channel.UNLIMITED)
        val contexts = mutableListOf<JSONObject>()

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            val id = frame.getLong("id")
            val result = when (frame.getString("type")) {
                "panel_assistant/hello" -> JSONObject().put("protocol", 5).put("session", "reused-token")
                    .put("capabilities", JSONArray(if (granted) listOf("entity_filter") else emptyList<String>()))
                    .put("integration", JSONObject().put("version", "1.1.0"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))
                "panel_assistant/filter_context" -> {
                    contexts += frame
                    JSONObject().put("context", "lease-$id").put("dashboard", frame.getString("dashboard"))
                        .put("view", frame.getString("view")).put("incarnation", "incarnation")
                        .put("source", JSONObject().put("version", "pa-lovelace-source-v1").put("hash", "d".repeat(64)).put("revision", 1))
                        .put("generation", 1).put("audit_eligible", false)
                }
                else -> return
            }
            inbound.trySend(JSONObject().put("id", id).put("type", "result").put("success", true).put("result", result).toString())
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }
        override suspend fun close() { inbound.close() }
    }

    private fun TestScope.owner(
        sockets: List<Socket>,
        loads: PanelAssistantFilterLoadOwner,
        accept: () -> Boolean = { true },
        prepare: suspend (PanelAssistantSession) -> (() -> Unit)?,
    ): PanelAssistantTransportOwner {
        val remaining = sockets.iterator()
        return PanelAssistantTransportOwner(
            backgroundScope,
            HaApiSessionProvider { HaApiSession(account.url, "access", owner = account) },
            PanelAssistantTransportConnector { _, _ -> if (remaining.hasNext()) remaining.next() else throw IOException("offline") },
            workerDispatcher = StandardTestDispatcher(testScheduler), monotonicMillis = { testScheduler.currentTime },
            log = {}, observeForHello = { true }, onConnection = { _, _, _ -> accept() },
            filterReporter = loads.reporter, filterLoads = loads,
            prepareFilterDocument = { _, session, _ -> prepare(session) },
        )
    }

    @Test fun firstGrantedAutoDocumentCanBeginOnTheSameOpenConnection() = runTest {
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter(), monotonicMillis = { testScheduler.currentTime })
        val socket = Socket(true)
        val order = mutableListOf<String>()
        lateinit var transport: PanelAssistantTransportOwner
        lateinit var begin: Deferred<JSONObject?>
        transport = owner(listOf(socket), loads, accept = { order += "bound"; true }) {
            order += "prepared"
            // This call would consume the only renderer reload on a closed load owner if run here.
            assertNull(loads.begin("office-panel", "dash", applied))
            val refreshed: () -> Unit = {
                order += "reload"
                val port = requireNotNull(transport.createFilterObserver { applied })
                begin = async(start = CoroutineStart.UNDISPATCHED) { port.begin("fresh", "office-panel", "dash") }
            }
            refreshed
        }
        try {
            transport.replaceDemand(demand)
            runCurrent()
            assertEquals(listOf("prepared", "bound", "reload"), order)
            assertNotNull(begin.await()?.getString("handle"))
            val request = socket.contexts.single()
            assertEquals("office-panel", request.getString("dashboard"))
            assertEquals("dash", request.getString("view"))
        } finally {
            transport.close()
            runCurrent()
        }
    }

    @Test fun noGrantOrRefusedConnectionCannotReloadADocument() = runTest {
        for (granted in listOf(false, true)) {
            val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter(), monotonicMillis = { testScheduler.currentTime })
            val socket = Socket(granted)
            var prepared = 0
            var reloads = 0
            val transport = owner(listOf(socket), loads, accept = { !granted }) {
                prepared++
                val action: () -> Unit = { reloads++ }
                action
            }
            try {
                transport.replaceDemand(demand)
                runCurrent()
                assertEquals(if (granted) 1 else 0, prepared)
                assertEquals(0, reloads)
                assertTrue(socket.contexts.isEmpty())
            } finally {
                transport.close()
                runCurrent()
            }
        }
    }

    @Test fun restartingDuringPreparationDoesNotReuseFirstHellosReload() = runTest {
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter(), monotonicMillis = { testScheduler.currentTime })
        val blocked = CompletableDeferred<Unit>()
        val reloads = mutableListOf<Int>()
        var attempt = 0
        val sockets = listOf(Socket(true), Socket(true))
        val transport = owner(sockets, loads) {
            val original = ++attempt
            if (original == 1) blocked.await()
            val action: () -> Unit = { reloads += original }
            action
        }
        try {
            transport.replaceDemand(demand)
            runCurrent()
            assertEquals(1, attempt)
            assertTrue(reloads.isEmpty())
            transport.replaceDemand(null)
            runCurrent()
            blocked.complete(Unit)
            transport.replaceDemand(demand)
            runCurrent()
            assertEquals(listOf(2), reloads)
        } finally {
            transport.close()
            runCurrent()
        }
    }
}
