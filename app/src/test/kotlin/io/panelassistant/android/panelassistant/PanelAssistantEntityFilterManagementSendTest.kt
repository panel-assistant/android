package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.adoptDashboardEntityInstance
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantEntityFilterManagementSendTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun appliedAnswersRefreshOnlyAfterTheirExactMessageIsSentOnce() = runTest {
        for (operation in listOf(APPLY, RELEASE)) {
            Fixture(backgroundScope).use { fixture ->
                var refreshes = 0
                val requests = fixture.requests { refreshes++ }
                requests.onRequest(event(operation))
                runCurrent()
                val reply = JSONObject(requireNotNull(requests.next(7)))
                assertEquals("applied", reply.getString("outcome"))
                assertEquals(0, refreshes)
                requests.onSent(8)
                assertEquals(0, refreshes)
                requests.onSent(7)
                requests.onSent(7)
                assertEquals(1, refreshes)
            }
        }
    }

    @Test fun repeatedSuccessfulReplyResamplesWithoutRepeatingTheStoredMutation() = runTest {
        Fixture(backgroundScope).use { fixture ->
            var refreshes = 0
            val requests = fixture.requests { refreshes++ }
            requests.onRequest(event(APPLY))
            runCurrent()
            val first = JSONObject(requireNotNull(requests.next(2)))
            requests.onSent(2)
            val persisted = fixture.preferences.values.toMap()
            requests.onRequest(event(APPLY).copy(args = JSONObject()))
            runCurrent()
            val repeated = JSONObject(requireNotNull(requests.next(3)))
            assertEquals(first.getJSONObject("result").toString(), repeated.getJSONObject("result").toString())
            assertEquals(persisted, fixture.preferences.values)
            assertEquals(1, refreshes)
            requests.onSent(3)
            assertEquals(2, refreshes)
        }
    }

    @Test fun refusedAndUnrelatedAppliedAnswersCannotRefreshFilterStatus() = runTest {
        Fixture(backgroundScope).use { fixture ->
            var refreshes = 0
            val requests = fixture.requests { refreshes++ }
            requests.onRequest(event(APPLY, "invalid").copy(args = JSONObject()))
            requests.onRequest(event("snapshot", "snapshot"))
            requests.onRequest(event("other.route", "other"))
            runCurrent()
            val outcomes = (2L..4L).map { id ->
                JSONObject(requireNotNull(requests.next(id))).getString("outcome").also { requests.onSent(id) }
            }
            assertEquals(listOf("refused", "applied", "applied"), outcomes)
            assertEquals(0, refreshes)
        }
    }

    @Test fun supersededAndClosedQueuedMessagesCannotInvokeTheirOldCompletion() = runTest {
        Fixture(backgroundScope).use { fixture ->
            var refreshes = 0
            val requests = fixture.requests { refreshes++ }
            requests.onRequest(event(APPLY))
            requests.onRequest(event("snapshot", "snapshot"))
            runCurrent()
            assertEquals("applied", JSONObject(requireNotNull(requests.next(2))).getString("outcome"))
            assertEquals("snapshot", JSONObject(requireNotNull(requests.next(3))).getString("command_id"))
            requests.onSent(2)
            requests.onSent(3)
            assertEquals(0, refreshes)
            requests.onRequest(event(APPLY))
            runCurrent()
            assertEquals("applied", JSONObject(requireNotNull(requests.next(4))).getString("outcome"))
            requests.close()
            requests.onSent(4)
            assertEquals(0, refreshes)
            assertNull(requests.next(5))
        }
    }

    @Test fun transportWaitsForTheActualSendBeforeRefreshingAndKeepsItsSingleAllocator() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val connection = Connection(holdReply = CompletableDeferred())
            var refreshes = 0
            val owner = transport(fixture, connection) { refreshes++ }
            try {
                owner.replaceDemand(DEMAND)
                runCurrent()
                connection.manage(APPLY)
                runCurrent()
                assertTrue(connection.replyStarted.isCompleted)
                assertTrue(connection.replies().isEmpty())
                assertEquals(0, refreshes)
                connection.holdReply!!.complete(Unit)
                runCurrent()
                assertEquals(1, refreshes)
                connection.manage("snapshot", "snapshot")
                runCurrent()
                assertEquals(listOf("apply", "snapshot"), connection.replies().map { it.getString("command_id") })
                val ids = connection.sent.map { it.getLong("id") }
                assertEquals(ids.sorted().distinct(), ids)
                assertEquals(1, refreshes)
            } finally { owner.close() }
        }
    }

    @Test fun failedTransportSendCannotRefreshAnAppliedButUnsentReply() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val connection = Connection(failReply = true)
            var refreshes = 0
            val owner = transport(fixture, connection) { refreshes++ }
            try {
                owner.replaceDemand(DEMAND)
                runCurrent()
                connection.manage(APPLY)
                runCurrent()
                assertTrue(connection.replyStarted.isCompleted)
                assertTrue(connection.replies().isEmpty())
                assertEquals(0, refreshes)
                assertEquals(PanelAssistantTransportPhase.WAITING, owner.status.phase)
            } finally { owner.close() }
        }
    }

    @Test fun closingTheOwnerDuringSendCannotRefreshTheRetiredSession() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val connection = Connection(holdReply = CompletableDeferred())
            var refreshes = 0
            val owner = transport(fixture, connection) { refreshes++ }
            owner.replaceDemand(DEMAND)
            runCurrent()
            connection.manage(APPLY)
            runCurrent()
            assertTrue(connection.replyStarted.isCompleted)
            owner.close()
            connection.holdReply!!.complete(Unit)
            runCurrent()
            assertEquals(0, refreshes)
            assertTrue(connection.replies().isEmpty())
        }
    }

    @Test fun aThrowingStatusRefreshLeavesTheConnectionAndLaterRepliesUsable() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val connection = Connection()
            var refreshes = 0
            val owner = transport(fixture, connection) {
                refreshes++
                throw IllegalStateException("status unavailable")
            }
            try {
                owner.replaceDemand(DEMAND)
                runCurrent()
                connection.manage(APPLY)
                runCurrent()
                connection.manage("snapshot", "snapshot")
                runCurrent()
                assertEquals(1, refreshes)
                assertEquals(listOf("apply", "snapshot"), connection.replies().map { it.getString("command_id") })
                assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
                assertFalse(connection.closed)
            } finally { owner.close() }
        }
    }

    private inner class Fixture(private val scope: CoroutineScope) : AutoCloseable {
        val preferences = fakePreferences(initial = mapOf(
            "panel_id" to "management-send",
            "ha_url" to ORIGIN,
            "home_dashboard" to "/office-panel",
            "dashboard_entity_learning" to true,
        ))
        val config = Config(preferences.instance)
        private val directory = temporary.newFolder()
        private val manager: EntityLearningManager
        private val queues = mutableListOf<PanelAssistantManagementRequests>()
        val management: PanelAssistantManagement

        init {
            assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office-panel", INSTANCE))
            assertTrue(config.adoptDashboardEntityInstance(ORIGIN, "/office-panel", UUID, INSTANCE, INSTANCE))
            assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
            val context = object : ContextWrapper(null) {
                override fun getFilesDir(): File = directory
                override fun getNoBackupFilesDir(): File = directory
                override fun getDatabasePath(name: String): File = File(directory, name)
                override fun getApplicationContext() = this
            }
            manager = EntityLearningManager(context, config, scope, onFilterChanged = {})
            management = PanelAssistantManagement.of(
                read = { PanelAssistantManagementSnapshot("healthy", "{}") },
                write = { _, _ -> error("Unexpected settings write") },
                entityFilters = PanelAssistantEntityFilterManagement(config, manager),
                serve = { _, _, _ -> PanelAssistantManageReply("applied", null, JSONObject()) },
            )
        }

        fun requests(applied: () -> Unit) = PanelAssistantManagementRequests(
            scope, management, PanelAssistantSession(5, TOKEN, GRANTS, "1", connection = ADVERTISEMENT), { 0L },
            onEntityFilterApplied = applied,
        ).also { queues += it }

        override fun close() {
            queues.forEach { it.close() }
            manager.close()
        }
    }

    private fun TestScope.transport(fixture: Fixture, connection: Connection, applied: () -> Unit): PanelAssistantTransportOwner {
        var connected = false
        return PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession(ORIGIN, "token", owner = AUTH) },
            connector = PanelAssistantTransportConnector { _, _ ->
                if (connected) throw IOException("No replacement connection")
                connected = true
                connection
            },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime },
            jitter = { it },
            log = {},
            observeForHello = { true },
            management = fixture.management,
            filterReporter = PanelAssistantFilterReporter(),
            onFilterApplied = applied,
        )
    }

    private class Connection(
        val holdReply: CompletableDeferred<Unit>? = null,
        private val failReply: Boolean = false,
    ) : PanelAssistantTransportConnection {
        private val inbound = Channel<String>(Channel.UNLIMITED)
        val replyStarted = CompletableDeferred<Unit>()
        val sent = mutableListOf<JSONObject>()
        var closed = false
            private set

        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            if (frame.getString("type") == "panel_assistant/command_result") {
                replyStarted.complete(Unit)
                holdReply?.await()
                if (failReply) throw IOException("Reply send failed")
            }
            check(!closed)
            sent += frame
            val result = if (frame.getString("type") == "panel_assistant/hello") {
                JSONObject().put("protocol", 5).put("session", TOKEN).put("capabilities", JSONArray(GRANTS))
                    .put("integration", JSONObject().put("version", "1"))
                    .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))
                    .put("connection", JSONObject().put("instance_id", UUID).put("user_id", USER_UUID)
                        .put("urls", JSONArray(listOf(ORIGIN))))
            } else JSONObject()
            inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "result")
                .put("success", true).put("result", result).toString())
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        override suspend fun close() {
            closed = true
            inbound.close()
        }

        fun replies() = sent.filter { it.getString("type") == "panel_assistant/command_result" }

        fun manage(operation: String, command: String = "apply") {
            val request = event(operation, command)
            inbound.trySend(JSONObject().put("id", 1).put("type", "event").put("event", JSONObject()
                .put("kind", "manage").put("command_id", request.commandId).put("session", TOKEN)
                .put("op", request.op).put("deadline_ms", request.deadlineMs).put("args", request.args)).toString())
        }
    }

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val UUID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val USER_UUID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val TOKEN = "current-session"
        const val APPLY = "entity_filter.apply"
        const val RELEASE = "entity_filter.release"
        val GRANTS = listOf("management", "entity_filter")
        val IDS = listOf("light.office", "sensor.office")
        val INSTANCE = EntityLearningProtocol.hash("ha-instance:$UUID")
        val ADVERTISEMENT = HaConnectionAdvertisement(UUID, USER_UUID, listOf(ORIGIN))
        val AUTH = HaAuthOwner(ORIGIN, "refresh", "", "")
        val DEMAND = PanelAssistantTransportDemand(AUTH, PanelAssistantHelloIdentity("0".repeat(64), "1", 1))

        fun event(operation: String, command: String = "apply") = PanelAssistantSessionEvent.Manage(
            command, TOKEN, operation, null, 10_000L,
            if (operation == APPLY) JSONObject().put("entity_ids", JSONArray(IDS)).put("hash", EntityFilterProtocol.hash(IDS))
            else JSONObject(),
        )
    }
}
