package io.panelassistant.android.panelassistant

import io.panelassistant.android.Churn
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.LoopbackHa
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageFamily
import io.panelassistant.android.ManageKind
import io.panelassistant.android.ManageOperations
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageSink
import io.panelassistant.android.ManageTable
import io.panelassistant.android.panelassistant.KtorPanelAssistantTransportConnectorTest.FakePanelAssistantServer
import io.panelassistant.android.platform.HaTimePlatform
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaAuthenticationException
import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.AddressFamilyPolicy
import io.panelassistant.android.util.HaLink
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Months of sessions with Home Assistant, dropped in every way, leave nothing behind on the panel. */
@OptIn(ExperimentalCoroutinesApi::class)
class PanelAssistantSessionChurnTest : PanelAssistantTransportOwnerFixtures() {
    private enum class Ending {
        REFUSED, BAD_TOKEN, REPLACED_CONNECTING, NO_HELLO, SILENT_HELLO, SILENT, MID_SYNC, UNANSWERED, DROPPED, SUPERSEDED, CLOSED, REPLACED,
    }

    /** The command dispatcher's own door onto real operations, counting the sidebar connections opened against it. */
    private class CountedDoor : ManageDoor {
        @Volatile var health = "ok"
        val operations = ManageOperations(
            ManageTable().apply {
                register("health", ManageKind.READ) { ManageReply("applied", null, health) }
                register("change", ManageKind.COMMAND) { ManageReply("applied", null, "ok") }
            },
            mapOf("health" to ManageFamily("health", floorMs = 20, reads = listOf("health"))),
        )
        var connections = 0
        override fun manage(commandId: String, op: String, args: JSONObject, origin: CommandOrigin, blobs: ManageBlobs?, done: (ManageReply) -> Unit) =
            operations.manage(commandId, op, args, origin, blobs, done)
        override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) =
            done(PanelAssistantCommandResult.Applied)
        override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink) =
            operations.subscribe(family, origin, args, sink)
        override fun closeOrigin(origin: CommandOrigin) = operations.closeOrigin(origin)
        override fun onStopped(action: () -> Unit): AutoCloseable {
            connections++
            val handle = operations.onStopped(action)
            return AutoCloseable { connections--; handle.close() }
        }
        fun registered() = held(operations, "subscriptions", "operationLifetimes")
    }

    /** The production owner with everything a session carries, on virtual time. */
    private class Panel(private val test: TestScope, val job: Job = SupervisorJob(test.backgroundScope.coroutineContext[Job])) {
        private var asked = 0
        private var epoch = 0L
        var day = 0L
        var connect: suspend () -> PanelAssistantTransportConnection = { throw IOException("unreachable") }
        val connections = mutableListOf<FakeConnection>()
        /** Everyone waiting for an answer from a session. */
        val callers = mutableListOf<Deferred<*>>()
        val approvals = mutableSetOf<String>()
        /** Whether the panel's own workers finish what they are asked, or are still at it when the session ends. */
        var finishes = false
        val door = CountedDoor()
        var notificationRoutes = 0
        private val clock = { test.testScheduler.currentTime }
        val shadow = Shadow(listOf("relay1"))
        val requests = PanelAssistantSessionRequests(offer = { null })
        val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter(utcDay = { day }), clock)
        val owner = PanelAssistantTransportOwner(
            scope = CoroutineScope(test.backgroundScope.coroutineContext + job),
            auth = HaApiSessionProvider { HaApiSession(OWNER.url, "token", owner = OWNER) },
            connector = { _, _ -> connect() },
            workerDispatcher = StandardTestDispatcher(test.testScheduler),
            monotonicMillis = clock, jitter = { it }, log = {}, observeForHello = { true },
            reporter = shadow.reporter, requests = requests, filterReporter = loads.reporter, filterLoads = loads,
            management = PanelAssistantManagement.of(
                { error("no snapshot") }, { _, _ -> null }, { door }, unusedBlobs,
                serve = { _, _ -> if (finishes) PanelAssistantManageReply("applied", null, "ok") else awaitCancellation() },
            ),
            notifications = object : PanelNotificationSink {
                override suspend fun deliver(notification: PanelNotification, credential: HaAuthOwner, admit: () -> Boolean): String? =
                    if (finishes) null else awaitCancellation()
                override fun bindCallbacks(credential: HaAuthOwner, send: (PanelNotificationCallback) -> Boolean): () -> Unit {
                    notificationRoutes++
                    return { notificationRoutes-- }
                }
            },
            commands = object : PanelAssistantCommandSink {
                /** "On" is held for approval; "off" never finishes. */
                override fun submit(command: PanelAssistantCommand, done: (PanelAssistantCommandResult) -> Unit) {
                    if (finishes) return done(PanelAssistantCommandResult.Applied)
                    if (command.value != CommandValue.Switch(true)) return
                    approvals += command.requestId!!
                    done(PanelAssistantCommandResult.ApprovalPending(command.requestId!!))
                }
                override fun approvalState(approvalId: String) = ApprovalBroker.State.PENDING
                override fun withdrawApproval(approvalId: String) { approvals -= approvalId }
            },
            timeSync = PanelAssistantTimeSync(requests, unusedTime, enabled = { false }, monotonicMs = clock, onStatus = {}, log = {}),
        )

        /** Home Assistant accepts, and leaves every later request of the panel's unanswered but its state reports and pings. */
        fun accepting(silent: Boolean = false): FakeConnection {
            val answer = Ha.accepting(
                capabilities = CAPABILITIES, holdFullEnd = silent, answerPings = !silent, supportReport = Ha.HOLD, grantSupportReport = true,
            )
            return link { frame, connection -> if (frame.getString("type") != "panel_assistant/restart_notice") answer(frame, connection) }
        }

        fun link(respond: (JSONObject, FakeConnection) -> Unit) = FakeConnection(respond).also { connections += it }

        /** Leave something of every kind outstanding on the live session. */
        fun busy() {
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
            val live = connections.last()
            val n = ++asked
            shadow.sink("relay1", if (n % 2 == 0) "ON" else "OFF")
            live.inbound.trySend(Ha.command("running-$n", "relay1", false))
            live.inbound.trySend(Ha.command("held-$n", "relay1", true))
            live.inbound.trySend(Ha.manage("slow-$n", "slow"))
            live.inbound.trySend(relayed(Ha.manage("follow-$n", "subscribe", args = JSONObject().put("family", "health")), "page-$n"))
            live.inbound.trySend(notification("note-$n"))
            callers += checkNotNull(owner.sendSupportReport("report"))
            callers += owner.announceRestart("app", "update", 1_000)
            callers += test.backgroundScope.async { runCatching { requests.read("time", JSONObject(), 5_000) } }
            callers += test.backgroundScope.async { loads.begin("lovelace", "main", PanelAssistantFilterReporter.Applied()) }
            val load = checkNotNull(loads.reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied()))
            assertTrue(loads.reporter.record(load, listOf("light.room_$n")))
            test.runCurrent()
            assertEquals(4, callers.count { !it.isCompleted })
            assertEquals(listOf(1, 1, 1), listOf(approvals.size, door.connections, notificationRoutes))
        }

        fun cycle(index: Int) {
            val ending = Ending.entries[index % Ending.entries.size]
            day = index / 20L
            connect = {
                when (ending) {
                    Ending.REFUSED -> throw IOException("refused")
                    Ending.BAD_TOKEN -> throw HaAuthenticationException("refused token")
                    Ending.REPLACED_CONNECTING -> awaitCancellation()
                    Ending.NO_HELLO, Ending.SILENT_HELLO -> link { _, _ -> }
                    else -> accepting(silent = ending == Ending.SILENT || ending == Ending.MID_SYNC)
                }
            }
            owner.nudge()
            test.runCurrent()
            connect = { throw IOException("unreachable") }
            if (ending >= Ending.MID_SYNC) busy()
            when (ending) {
                Ending.REFUSED, Ending.BAD_TOKEN -> Unit
                Ending.REPLACED_CONNECTING -> owner.replaceDemand(DEMAND.copy(routeEpoch = ++epoch))
                Ending.REPLACED -> {
                    // Queued too late for this session to send.
                    callers += checkNotNull(owner.sendSupportReport("late"))
                    owner.replaceDemand(DEMAND.copy(routeEpoch = ++epoch))
                }
                // Home Assistant goes quiet: the panel's own deadlines must end the session.
                Ending.SILENT_HELLO, Ending.UNANSWERED -> test.advanceTimeBy(15_500)
                Ending.SILENT -> {
                    assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
                    test.advanceTimeBy(45_500)
                }
                Ending.NO_HELLO, Ending.MID_SYNC, Ending.DROPPED -> connections.last().inbound.close()
                Ending.SUPERSEDED -> connections.last().inbound.trySend(Ha.sessionClosed("superseded"))
                Ending.CLOSED -> connections.last().inbound.trySend(Ha.sessionClosed("reload"))
            }
            settle()
            assertEquals(PanelAssistantTransportPhase.WAITING, owner.status.phase)
        }

        fun settle() {
            test.runCurrent()
            connections.removeAll { it.closed }
            callers.removeAll { it.isCompleted }
        }

        fun gauges() = arrayOf(
            Churn.Gauge("open connections") { connections.size.toLong() },
            // At most the last restart notice and one late report, which the next session settles.
            Churn.Gauge("waiting callers", allowance = 1) { callers.size.toLong() },
            Churn.Gauge("pending approvals") { approvals.size.toLong() },
            Churn.Gauge("live jobs") { live(job) },
            Churn.Gauge("sidebar connections") { door.connections + door.registered() },
            Churn.Gauge("notification routes") { notificationRoutes.toLong() },
            Churn.Gauge("state reports held") { held(shadow.reporter, "entries", "outstanding", "events") },
            Churn.Gauge("panel requests held") { held(requests, "queue", "inflight") },
            Churn.Gauge("filter evidence held") { loads.reporter.snapshot().trackedIds + held(loads.reporter, "loads") },
            Churn.Gauge("support reports queued", allowance = 1) { held(owner, "supportReports") },
        )
    }

    @Test fun `sessions dropped in every way leave nothing behind`() = runTest(timeout = 60.minutes) {
        val panel = Panel(this)
        panel.owner.replaceDemand(DEMAND)
        panel.settle()
        Churn.assertFlat(1_200, *panel.gauges()) { panel.cycle(it) }
        panel.owner.close()
        panel.door.operations.stop()
    }

    /** What the session loop itself remembers shows only in the heap, which the long run checks. */
    @Test fun `one live session answers everything for months`() = runTest(timeout = 60.minutes) {
        val panel = Panel(this).apply { finishes = true }
        val answer = Ha.accepting(capabilities = CAPABILITIES, grantSupportReport = true)
        panel.connect = {
            panel.link { frame, connection ->
                val id = frame.getLong("id")
                when (frame.getString("type")) {
                    "panel_assistant/ha_read" ->
                        connection.inbound.trySend(JSONObject().put("id", id).put("type", "result").put("success", true).put("result", JSONObject()).toString())
                    "panel_assistant/filter_report" -> connection.inbound.trySend(filterAcknowledged(id).toString())
                    else -> answer(frame, connection)
                }
            }
        }
        panel.owner.replaceDemand(DEMAND)
        runCurrent()
        val live = panel.connections.single()
        Churn.assertFlat(1_000, *panel.gauges()) { index ->
            panel.day = index / 20L
            panel.shadow.sink("relay1", if (index % 2 == 0) "ON" else "OFF")
            live.inbound.trySend(Ha.command("command-$index", "relay1", index % 2 == 0))
            live.inbound.trySend(Ha.manage("own-$index", "anything"))
            live.inbound.trySend(notification("note-$index"))
            panel.callers += checkNotNull(panel.owner.sendSupportReport("report"))
            panel.callers += panel.owner.announceRestart("app", "update", 1_000)
            panel.callers += backgroundScope.async { panel.requests.read("time", JSONObject(), 5_000) }
            val load = checkNotNull(panel.loads.reporter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied()))
            assertTrue(panel.loads.reporter.record(load, listOf("light.room_${index % 20}")))
            // Long enough for a ping and its answer, and for the next filter report to be due.
            advanceTimeBy(31_000)
            panel.settle()
            assertEquals(emptyList<Any>(), panel.callers)
            val results = live.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/command_result" }
            assertEquals(setOf("command-$index", "own-$index", "note-$index"), results.map { it.getString("command_id") }.toSet())
            live.sent.clear()
        }
        assertEquals("the same session served every cycle", listOf(live), panel.connections)
        panel.owner.close()
        panel.door.operations.stop()
    }

    @Test fun `stopping the session owner at any point ends all it started`() = runTest(timeout = 60.minutes) {
        val job = SupervisorJob(backgroundScope.coroutineContext[Job])
        var panel = Panel(this, job)
        Churn.assertFlat(
            400,
            Churn.Gauge("live jobs") { live(job) },
            Churn.Gauge("open connections") { panel.connections.size.toLong() },
            Churn.Gauge("waiting callers") { panel.callers.size.toLong() },
            Churn.Gauge("pending approvals") { panel.approvals.size.toLong() },
            Churn.Gauge("sidebar connections") { panel.door.connections + panel.door.registered() },
        ) { index ->
            panel = Panel(this, job).apply {
                connect = {
                    when (index % 4) {
                        0 -> awaitCancellation()
                        1 -> link { _, _ -> }
                        else -> accepting()
                    }
                }
                owner.replaceDemand(DEMAND)
                runCurrent()
                if (index % 4 > 1) busy()
                if (index % 4 == 3) connections.last().inbound.close()
                owner.close()
                settle()
                door.operations.stop()
            }
        }
    }

    /** The ordinary life of a panel is one session that stays up for months. */
    @Test fun `one session that never drops forgets what it has finished with`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = PanelAssistantSession(5, "opaque-session", listOf("state", "commands", "management"), "1.0.0")
        var now = 0L
        var day = 0L
        var id = 1L
        val door = CountedDoor()
        val sink = ImmediateSink()
        val shadow = Shadow(listOf("relay1")).apply { reporter.open(reporter.offer().descriptors) }
        val commands = PanelAssistantCommandProcessor(sink, session, shadow.reporter.offer().descriptors, { now }, 60_000, log = {})
        val managing = PanelAssistantManagementRequests(
            scope,
            PanelAssistantManagement.of(
                { error("no snapshot") }, { _, _ -> null }, { door }, unusedBlobs,
                serve = { _, _ -> PanelAssistantManageReply("applied", null, "ok") },
            ),
            session, { now },
        )
        val requests = PanelAssistantSessionRequests(offer = { null }).apply { open(session.token, null) }
        val filter = PanelAssistantFilterReporter(utcDay = { day }).apply { open(session.token) }

        fun event(text: String) = PanelAssistantTransportProtocol.sessionEvent(JSONObject(text), 1L)
        /** The first frame the panel sends that [wanted] accepts. */
        fun sent(what: String, wanted: (JSONObject) -> Boolean): JSONObject {
            val until = System.nanoTime() + 20_000_000_000L
            while (true) {
                val frame = managing.next(++id)?.let(::JSONObject)
                if (frame != null && wanted(frame)) return frame
                check(System.nanoTime() < until) { "never sent: $what" }
                if (frame == null) Thread.yield()
            }
        }
        fun ask(commandId: String, op: String, connection: String? = null, args: JSONObject = JSONObject()) {
            val request = Ha.manage(commandId, op, args = args)
            managing.onRequest(event(if (connection == null) request else relayed(request, connection)) as PanelAssistantSessionEvent.Manage)
            assertEquals("applied", sent("the answer to $commandId") { it.optString("command_id") == commandId }.getString("outcome"))
        }
        try {
            Churn.assertFlat(
                1_500,
                Churn.Gauge("sidebar connections") { door.connections + door.registered() },
                Churn.Gauge("commands remembered") { held(commands, "commands", "outbox") },
                Churn.Gauge("requests remembered", allowance = 2) { held(managing, "answers", "outbox", "relays") },
                Churn.Gauge("panel requests held") { held(requests, "queue", "inflight") },
                Churn.Gauge("state reports held") { held(shadow.reporter, "entries", "outstanding", "events") },
                // A day's names are kept until the next day.
                Churn.Gauge("filter evidence held", allowance = 20) { filter.snapshot().trackedIds + held(filter, "loads") },
            ) { index ->
                now += 30_000
                day = index / 20L
                commands.onCommand(event(Ha.command("command-$index", "relay1", index % 2 == 0)) as PanelAssistantSessionEvent.Command)
                assertNotNull(commands.next(++id))
                sink.ran.clear()

                ask("own-$index", "anything")
                // Each sidebar page, and each log read, is a connection of its own; the first page stays open throughout.
                if (index == 0) ask("kept", "subscribe", "kept", JSONObject().put("family", "health"))
                val page = "page-$index"
                ask("read-$index", "health", page)
                ask("change-$index", "change", page)
                ask("follow-$index", "subscribe", page, JSONObject().put("family", "health"))
                ask("leave-$index", "unsubscribe", page, JSONObject().put("subscription", "follow-$index"))

                val read = scope.async(Dispatchers.Unconfined) { requests.read("time", JSONObject(), 60_000) }
                assertNotNull(requests.next(++id, session.token))
                if (index % 2 == 0) assertTrue(requests.result(id, JSONObject().put("type", "result").put("success", true)))
                else runBlocking { read.cancelAndJoin() }

                shadow.sink("relay1", if (index % 2 == 0) "ON" else "OFF")
                while (shadow.reporter.next(++id, session.token, now) != null) {
                    shadow.reporter.onResult(checkNotNull(PanelAssistantTransportProtocol.reportResult(JSONObject(Ha.reportAcknowledged(id)))), now)
                }

                val load = checkNotNull(filter.beginObservedLoad("lovelace", "main", PanelAssistantFilterReporter.Applied()))
                assertTrue(filter.record(load, listOf("light.room_$index")))
                assertNotNull(filter.next(++id, now))
                assertEquals(PanelAssistantFilterReporter.Result.ACKNOWLEDGED, filter.onResult(filterAcknowledged(id)))
            }
            // The page still open is still followed.
            door.health = "changed"
            sent("the open page's update") {
                it.optString("subscription") == "kept" && it.getJSONArray("observations").getJSONObject(0).opt("value") == "changed"
            }
        } finally {
            managing.close()
            door.operations.stop()
            scope.cancel()
        }
    }

    @Test fun `real sockets and their threads go with each connection`() {
        val serving = FakePanelAssistantServer().apply { start() }
        val refusing = FakePanelAssistantServer(rejectToken = true).apply { start() }
        val noUpgrade = FakePanelAssistantServer(stallUpgrade = true).apply { start() }
        val noAuth = FakePanelAssistantServer(stallAuth = true).apply { start() }
        val servers = listOf(serving, refusing, noUpgrade, noAuth)
        val closedPort = ServerSocket(0).use { it.localPort }
        val connector = KtorPanelAssistantTransportConnector { AddressFamilyPolicy.FORCE_IPV4 }
        val signIn = LoopbackHa()
        try {
            Churn.assertFlat(480, Churn.threads(allowance = 8), Churn.openFiles()) { index ->
                runBlocking(Dispatchers.IO) {
                    suspend fun refused(url: String) = assertTrue(runCatching { connector.connect(url, "token") }.isFailure)
                    suspend fun cancelledAt(server: FakePanelAssistantServer) {
                        val before = server.stalled.get()
                        val connecting = launch { connector.connect(server.baseUrl, "token") }
                        while (server.stalled.get() == before) delay(1)
                        connecting.cancelAndJoin()
                    }
                    when (index % 8) {
                        0 -> connector.connect(serving.baseUrl, "token").close()
                        1 -> connector.connect(serving.baseUrl, "token").run {
                            serving.restart(downForMs = 0)
                            assertTrue(runCatching { receive(20_000) }.isFailure)
                            close()
                        }
                        2 -> refused("http://127.0.0.1:$closedPort")
                        3 -> refused(refusing.baseUrl)
                        4 -> cancelledAt(noUpgrade)
                        5 -> cancelledAt(noAuth)
                        // Given up 0 to 2 ms in, so some requests have not reached the network yet.
                        6 -> repeat(10) { step ->
                            val connecting = launch { connector.connect(noAuth.baseUrl, "token") }
                            LockSupport.parkNanos(step * 200_000L + index % 5 * 40_000L)
                            connecting.cancelAndJoin()
                        }
                        else -> {
                            signIn.answer(listOf(200, 400, 503)[index % 3], """{"access_token":"a","expires_in":1800}""")
                            HaLink.refreshAccessToken(signIn.url, "refresh")
                        }
                    }
                }
                // What the stand-in servers remember is not the panel's.
                servers.forEach { it.restart(downForMs = 0); it.hellos.clear(); it.tokens.clear() }
            }
        } finally {
            servers.forEach { it.stop() }
            signIn.close()
        }
    }

    @Test fun `bodies cut off half way leave no file and no connection`() {
        val directory = scratchDirectory("session-blobs").toFile()
        val body = ByteArray(200_000) { it.toByte() }
        val reference = PanelAssistantBlobs.Reference(PanelAssistantBlobs.PATH + "blob-token-00000001", body.size.toLong(), sha256(body), "text/plain")
        var connections = 0
        var onRead: () -> Unit = {}
        var receipt = body
        val blobs = PanelAssistantBlobs({ HaApiSession(OWNER.url, "token", owner = OWNER) }) {
            connections++
            object : HttpURLConnection(URL("http://ha.example/")) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() { connections-- }
                override fun getResponseCode() = 200
                override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
                override fun getInputStream(): InputStream = object : ByteArrayInputStream(receipt) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int { onRead(); return super.read(b, off, len) }
                }
            }
        }
        val token = "upload-token-000001"
        fun acknowledged() = JSONObject().put("size", body.size).put("sha256", sha256(body)).toString().toByteArray()
        Churn.assertFlat(
            420,
            Churn.Gauge("files") { checkNotNull(directory.list()).size.toLong() },
            Churn.Gauge("connections") { connections.toLong() },
            Churn.openFiles(),
        ) { index ->
            onRead = {}
            receipt = body
            runBlocking {
                val relay = PanelAssistantRelayBlobs(blobs, token, directory)
                when (index % 7) {
                    0 -> checkNotNull(relay.take(reference.json())).close()
                    1 -> { onRead = { throw IOException("dropped") }; assertEquals(null, relay.take(reference.json())) }
                    2 -> { receipt = body.copyOf(1_000); assertEquals(null, relay.take(reference.json())) }
                    3 -> {
                        val taking = launch(Dispatchers.IO, CoroutineStart.LAZY) { relay.take(reference.json())?.close() }
                        // The panel restarts its command workers while the body is arriving.
                        onRead = { taking.cancel() }
                        taking.join()
                        assertTrue(taking.isCancelled)
                    }
                    4 -> { receipt = acknowledged(); assertNotNull(blobs.upload(token, body, "text/plain")) }
                    5 -> assertEquals(null, blobs.uploadStreaming(token, "text/plain", 1_000_000) { it.write(body); throw IOException("dropped") })
                    else -> assertEquals(null, blobs.upload(token, body, "text/plain"))
                }
                relay.release()
            }
        }
    }

    private companion object {
        /** Entries in the named private collections: nothing the panel shows tells how many it keeps. */
        fun held(owner: Any, vararg names: String): Long = names.sumOf { name ->
            when (val value = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)) {
                is Map<*, *> -> value.size.toLong()
                else -> (value as Collection<*>).size.toLong()
            }
        }

        val CAPABILITIES = listOf("state", "commands", "approval", "management", "ui_subscribe", "entity_filter", "notifications_v2")
        val unusedBlobs = PanelAssistantBlobs({ error("no blob moves here") })

        /** [event] as Panel Assistant relays it for one browser [connection]. */
        fun relayed(event: String, connection: String): String = JSONObject(event).apply {
            getJSONObject("event").put("origin", JSONObject().put("user", "owner").put("connection", connection))
        }.toString()

        fun notification(id: String): String = JSONObject().put("id", 1).put("type", "event").put(
            "event",
            JSONObject().put("kind", "notification").put("command_id", id).put("session", "opaque-session").put("deadline_ms", 10_000)
                .put("notification", JSONObject().put("id", id).put("message", "hello")),
        ).toString()

        fun live(job: Job): Long = job.children.sumOf { 1 + live(it) }

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun filterAcknowledged(id: Long): JSONObject = JSONObject().put("id", id).put("type", "result").put("success", true).put(
            "result",
            JSONObject().put("accepted", 1).put("audit", JSONObject().put("status", "incomplete").put("reason", "evidence_only")),
        )

        /** The clock reader is switched off here, so it never reaches the device. */
        val unusedTime = Proxy.newProxyInstance(HaTimePlatform::class.java.classLoader, arrayOf(HaTimePlatform::class.java)) { _, _, _ ->
            error("no clock access here")
        } as HaTimePlatform
    }
}
