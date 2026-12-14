package io.panelassistant.android.panelassistant

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.bindAcceptedHello
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.http.AcceptedConfigTransaction
import io.panelassistant.android.http.ApplyAcceptedResult
import io.panelassistant.android.http.ConfigValueProjection
import io.panelassistant.android.http.JdbcStatePersistence
import io.panelassistant.android.http.RevisionStore
import io.panelassistant.android.isHaTimeBindingCurrent
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.HaTimePlatform
import io.panelassistant.android.platform.HaTimeWrite
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class PanelAssistantTimeBindingTest : PanelAssistantTransportOwnerFixtures() {
    @Test fun `first authenticated hello can learn the route and correct both settings`() = runTest {
        val device = DeviceTime()
        open(device).use { connection ->
            assertTrue(HaConnectionRoutes.hasLearned(connection.config))
            val learned = HaConnectionRoutes.current(connection.config)
            assertEquals(connection.initialRoute.epoch + 1, learned.epoch)
            assertEquals(connection.initialRoute.owner, learned.owner)

            connection.replyWithTime()
            runCurrent()

            assertEquals(HA_EPOCH, device.clock)
            assertEquals(HA_ZONE, device.zone)
        }
    }

    @Test fun `durable same account token replacement revokes a clock write before transport reconfigures`() = runTest {
        checkCutover(replacementRefreshToken = ORIGINAL_REFRESH, beforeZoneWrite = false)
    }

    @Test fun `durable account replacement revokes a timezone write before transport reconfigures`() = runTest {
        checkCutover(replacementRefreshToken = "replacement-refresh", beforeZoneWrite = true)
    }

    @Test fun `certificate delivery revokes the selected HTTP route even when the owner and epoch are unchanged`() = runTest {
        val device = DeviceTime()
        open(device, selectedPeer = "http://peer.example:8123").use { connection ->
            val before = HaConnectionRoutes.current(connection.config)
            assertEquals("http://peer.example:8123", before.url)
            val pem = checkNotNull(javaClass.getResource("/ha-server-trust/selfA.pem")).readText()
            // Hold virtual time while the real IO commit queues the old socket's reply.
            val result = runBlocking {
                connection.transaction {}.applyAccepted(
                    mapOf(HaServerTrust.SETTING_KEY to pem),
                    importCertificateOrigin = CommandOrigin.panelAssistant(),
                    afterCommitBeforeRenderer = { _, _ -> connection.replyWithTime() },
                    admit = { true },
                )
            }
            assertTrue(result is ApplyAcceptedResult.Applied)
            assertEquals(before.copy(url = HA_URL), HaConnectionRoutes.current(connection.config))
            assertEquals(PanelAssistantTransportPhase.CONNECTED, connection.owner.status.phase)
            assertFalse(connection.socket.closeStarted)

            runCurrent()

            assertEquals(INITIAL_EPOCH, device.clock)
            assertEquals("UTC", device.zone)
        }
    }

    @Test fun `clock correction includes the time spent waiting for the binding lock`() = runTest {
        checkAdmissionWait(elapsedMs = 4_000, expectedClock = HA_EPOCH + 4_000, expectedZone = HA_ZONE)
    }

    @Test fun `a clock sample can expire while waiting for the binding lock`() = runTest {
        checkAdmissionWait(elapsedMs = 16_000, expectedClock = INITIAL_EPOCH, expectedZone = "UTC")
    }

    @Test fun `a timezone sample can expire while waiting for the binding lock`() = runTest {
        checkAdmissionWait(atZone = true, elapsedMs = 16_000, expectedClock = HA_EPOCH, expectedZone = "UTC")
    }

    @Test fun `session retirement during the binding lock wait prevents a clock write`() = runTest {
        checkAdmissionWait(disconnect = true, expectedClock = INITIAL_EPOCH, expectedZone = "UTC")
    }

    @Test fun `session retirement during the binding lock wait prevents a timezone write`() = runTest {
        checkAdmissionWait(atZone = true, disconnect = true, expectedClock = HA_EPOCH, expectedZone = "UTC")
    }

    @Test fun `starting service teardown during the binding lock wait prevents a clock write`() = runTest {
        checkAdmissionWait(stopService = true, expectedClock = INITIAL_EPOCH, expectedZone = "UTC")
    }

    private suspend fun TestScope.checkAdmissionWait(
        atZone: Boolean = false,
        elapsedMs: Long = 0,
        disconnect: Boolean = false,
        stopService: Boolean = false,
        expectedClock: Long,
        expectedZone: String,
    ) {
        AdmissionWait(atZone).use { wait ->
            open(wait.device, admissionWait = wait).use { connection ->
                val originalBinding = HaConnectionRoutes.current(connection.config)
                val holder = async(Dispatchers.IO) {
                    wait.atSetter.awaitOrFail("The reply must reach the device setter")
                    connection.config.synchronizedTransaction {
                        wait.lockHeld.countDown()
                        wait.releaseLock.awaitOrFail("The test must release the Config lock")
                    }
                }
                try {
                    connection.replyWithTime()
                    wait.atBindingCheck.awaitOrFail("The device setter must recheck the binding under the held lock")
                    wait.elapsed.set(elapsedMs)
                    if (stopService) wait.teardownBoundary.markStopping()
                    if (disconnect) {
                        assertTrue(connection.socket.inbound.trySend(Ha.sessionClosed("superseded")).isSuccess)
                        // Owner cancels the clock child before it cancels this socket reader.
                        wait.readerCancelled.awaitOrFail("The old session must retire while the Config lock is held")
                    }
                } finally {
                    wait.releaseLock.countDown()
                }
                holder.await()
                when {
                    disconnect -> wait.socketClosed.awaitOrFail("The cancelled session must finish its in-flight clock child")
                    stopService -> {
                        wait.clockAttemptFinished.awaitOrFail("The stopping service must settle the deferred clock write")
                        assertEquals(PanelAssistantTransportPhase.CONNECTED, connection.owner.status.phase)
                    }
                    else -> wait.sampleMeasured.awaitOrFail("The open session must finish measuring the reply")
                }
                assertEquals(originalBinding, HaConnectionRoutes.current(connection.config))
                assertEquals(expectedClock, wait.device.clock)
                assertEquals(expectedZone, wait.device.zone)
            }
        }
    }

    private suspend fun TestScope.checkCutover(replacementRefreshToken: String, beforeZoneWrite: Boolean) {
        val startCommit = CountDownLatch(1)
        val durable = CountDownLatch(1)
        val finishCommit = CountDownLatch(1)
        val afterReconfigure = CountDownLatch(1)
        val device = DeviceTime(beforeWrite = { zone ->
            if (zone == beforeZoneWrite) {
                startCommit.countDown()
                assertTrue("Config must commit before the device setter attempts admission", durable.await(10, TimeUnit.SECONDS))
            }
        })
        open(device).use { connection ->
            val before = HaConnectionRoutes.current(connection.config)
            val transaction = connection.transaction(afterReconfigure::countDown)
            val commit = async(Dispatchers.IO) {
                check(startCommit.await(10, TimeUnit.SECONDS)) { "Old session did not attempt the device setter" }
                transaction.applyAccepted(
                    mapOf("ha_token" to "replacement-access", "ha_refresh_token" to replacementRefreshToken),
                    afterCommitBeforeRenderer = { _, _ ->
                        durable.countDown()
                        check(finishCommit.await(10, TimeUnit.SECONDS)) { "Setter did not complete during the reconfigure gap" }
                    },
                    admit = { true },
                )
            }

            try {
                connection.replyWithTime()
                runCurrent()

                val after = HaConnectionRoutes.current(connection.config)
                assertEquals(before.epoch + 1, after.epoch)
                assertEquals(before.url, after.url)
                if (replacementRefreshToken == ORIGINAL_REFRESH) {
                    assertEquals(before.owner, after.owner)
                } else {
                    assertNotEquals(before.owner, after.owner)
                }
                assertEquals("replacement-access", connection.persistence.initialize()["ha_token"])
                assertEquals(1L, afterReconfigure.count)
                assertEquals(PanelAssistantTransportPhase.CONNECTED, connection.owner.status.phase)
                assertFalse(connection.socket.closeStarted)
                assertEquals(if (beforeZoneWrite) HA_EPOCH else INITIAL_EPOCH, device.clock)
                assertEquals("UTC", device.zone)
            } finally {
                startCommit.countDown()
                finishCommit.countDown()
            }

            assertTrue(commit.await() is ApplyAcceptedResult.Applied)
            assertEquals(0L, afterReconfigure.count)
        }
    }

    private fun TestScope.open(
        device: DeviceTime,
        selectedPeer: String? = null,
        admissionWait: AdmissionWait? = null,
    ): OpenConnection {
        val files = scratchDirectory("ha-time-binding").toFile()
        val writer = Executors.newSingleThreadExecutor()
        val persistence = JdbcStatePersistence(files.resolve("app.db"))
        val config = Config(SqliteStatePreferences(persistence, writer))
        assertTrue(config.durableCommit {
            putString("panel_id", "test-panel")
            putString("friendly_name", "Test panel")
            putString("manufacturer", "Test manufacturer")
            putString("model", "Test model")
            putString("dashboard_package", "external.dashboard")
            putString("ha_url", HA_URL)
            putString("ha_token", "original-access")
            putString("ha_refresh_token", ORIGINAL_REFRESH)
        })
        if (selectedPeer != null) {
            val record = JSONObject()
                .put("owner", HaConnectionRoutes.ownerKey(config))
                .put("selected", selectedPeer)
                .put("connection", routeAdvertisement(selectedPeer))
            assertTrue(config.durableCommit { putString(HaConnectionRoutes.RECORD_KEY, record.toString()) })
        }
        val initialRoute = HaConnectionRoutes.current(config)
        val acceptOtherRequests = Ha.accepting()
        val socket = FakeConnection { frame, connection ->
            if (frame.getString("type") == "panel_assistant/hello") {
                connection.reply(frame, JSONObject()
                    .put("protocol", 5)
                    .put("session", "opaque-session")
                    .put("capabilities", JSONArray())
                    .put("integration", JSONObject().put("version", "1.0.0"))
                    .put("connection", routeAdvertisement(initialRoute.url)))
            } else {
                acceptOtherRequests(frame, connection)
            }
        }
        val deviceSocket = admissionWait?.watch(socket) ?: socket
        val teardownBoundary = admissionWait?.teardownBoundary ?: ServiceTeardownBoundary()
        val requests = PanelAssistantSessionRequests(offer = { null })
        var learnedBinding: HaConnectionRoute? = null
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { HaApiSession(initialRoute.url, "original-access", owner = initialRoute.owner, route = initialRoute) },
            connector = object : PanelAssistantTransportConnector {
                override suspend fun connect(baseUrl: String, accessToken: String) = deviceSocket
            },
            workerDispatcher = admissionWait?.dispatcher ?: StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime },
            observeForHello = { true },
            requests = requests,
            timeSync = PanelAssistantTimeSync(
                reads = requests,
                platform = device,
                enabled = { config.haTimeSyncEnabled && !teardownBoundary.isStopping },
                monotonicMs = { admissionWait?.elapsed?.get() ?: testScheduler.currentTime },
                onStatus = admissionWait?.let { wait -> { sample ->
                    if (sample.checkedAtMonotonicMs != null) wait.sampleMeasured.countDown()
                } },
            ),
            timeSyncCurrent = {
                admissionWait?.bindingCheckStarted()
                config.synchronizedTransaction { config.isHaTimeBindingCurrent(learnedBinding) } && !teardownBoundary.isStopping
            },
            onConnection = { auth, hello, _ ->
                bindAcceptedHello(config, auth.route, hello, onBinding = { learnedBinding = it }) { emptyList() }
            },
            log = {},
        )
        owner.replaceDemand(PanelAssistantTransportDemand(initialRoute.owner, DEMAND.identity, routeEpoch = initialRoute.epoch))
        if (admissionWait == null) runCurrent()
        else admissionWait.readSent.awaitOrFail("The authenticated session must request a time sample")
        return OpenConnection(config, initialRoute, persistence, socket, owner, RevisionStore(files)) {
            writer.shutdownNow()
            files.deleteRecursively()
        }
    }

    private class OpenConnection(
        val config: Config,
        val initialRoute: HaConnectionRoute,
        val persistence: JdbcStatePersistence,
        val socket: FakeConnection,
        val owner: PanelAssistantTransportOwner,
        private val revisions: RevisionStore,
        private val dispose: () -> Unit,
    ) : Closeable {
        fun replyWithTime() {
            val request = socket.sent.map(::JSONObject).single { it.getString("type") == "panel_assistant/ha_read" }
            assertEquals("time", request.getString("kind"))
            socket.reply(request, JSONObject().put("epoch_ms", HA_EPOCH).put("time_zone", HA_ZONE))
        }

        fun transaction(onReconfigure: () -> Unit) = AcceptedConfigTransaction(
            config = config,
            revisions = revisions,
            rendererPreparation = RendererPreparationCoordinator(
                builtinPackage = "builtin",
                state = { RendererPreparationState("external.dashboard", "") },
                borrow = { error("No renderer should be requested") },
                persist = { error("No renderer should be persisted") },
            ),
            system = SystemController(object : SystemEnv {
                override val ownPackage = "io.panelassistant.android"
                override fun isInstalled(pkg: String) = false
                override fun launchComponent(pkg: String): String? = null
                override fun homeActivities() = emptyList<ActivityRef>()
                override fun defaultHome(): ActivityRef? = null
                override fun directStart(component: String) = false
            }),
            values = ConfigValueProjection(
                config = config,
                configLiveValues = { emptyMap() },
                renderedLiveValues = { emptyMap() },
                pendingLiveSettings = { emptyMap() },
                stalledLiveSettings = { emptySet() },
                proximityJson = { "{}" },
                powerSafetyJson = { "{}" },
                haAreaCatalogJson = { null },
            ),
            applySetting = { _, _ -> error("Credential import should commit ordinary settings only") },
            onEntityTargetChanged = {},
            setEntityLearningEnabled = { true },
            effectiveDashboardIsBuiltin = { false },
            requestTameReconcileAfterCommit = { true },
            snapInvalidate = {},
            onReconfigure = { onReconfigure() },
        )

        override fun close() {
            owner.close()
            dispose()
        }
    }

    private class AdmissionWait(atZone: Boolean) : Closeable {
        // A Config waiter and the socket reader must be able to run independently.
        val dispatcher = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
        val elapsed = AtomicLong()
        val teardownBoundary = ServiceTeardownBoundary()
        val readSent = CountDownLatch(1)
        val atSetter = CountDownLatch(1)
        val lockHeld = CountDownLatch(1)
        val atBindingCheck = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val readerCancelled = CountDownLatch(1)
        val socketClosed = CountDownLatch(1)
        val sampleMeasured = CountDownLatch(1)
        val clockAttemptFinished = CountDownLatch(1)
        private val awaitingSetterBindingCheck = AtomicBoolean()
        val device = DeviceTime(afterClockWrite = clockAttemptFinished::countDown) { zone ->
            if (zone == atZone) {
                atSetter.countDown()
                lockHeld.awaitOrFail("The Config lock must be held before deferred admission")
                awaitingSetterBindingCheck.set(true)
            }
        }

        fun bindingCheckStarted() {
            if (awaitingSetterBindingCheck.getAndSet(false)) atBindingCheck.countDown()
        }

        fun watch(socket: FakeConnection): PanelAssistantTransportConnection {
            socket.onSend = { frame ->
                if (frame.getString("type") == "panel_assistant/ha_read") readSent.countDown()
            }
            return object : PanelAssistantTransportConnection by socket {
                override suspend fun receive(timeoutMs: Long): String? = try {
                    socket.receive(timeoutMs)
                } catch (cancelled: CancellationException) {
                    readerCancelled.countDown()
                    throw cancelled
                }

                override suspend fun close() {
                    socket.close()
                    socketClosed.countDown()
                }
            }
        }

        override fun close() = dispatcher.close()
    }

    private class DeviceTime(
        private val afterClockWrite: () -> Unit = {},
        private val beforeWrite: (zone: Boolean) -> Unit = {},
    ) : HaTimePlatform {
        var clock = INITIAL_EPOCH
            private set
        var zone = "UTC"
            private set

        override fun currentTimeMs() = clock
        override fun timeZone() = zone
        override fun supportsTimeZone(zone: String) = zone == HA_ZONE

        override fun setTime(epochAtWrite: () -> Long?): HaTimeWrite {
            beforeWrite(false)
            val epoch = epochAtWrite()
            if (epoch != null) clock = epoch
            afterClockWrite()
            return if (epoch == null) HaTimeWrite.SKIPPED else HaTimeWrite.DIRECT
        }

        override fun setTimeZone(zone: String, admit: () -> Boolean): HaTimeWrite {
            beforeWrite(true)
            if (!admit()) return HaTimeWrite.SKIPPED
            this.zone = zone
            return HaTimeWrite.DIRECT
        }
    }

    private companion object {
        const val HA_URL = "https://ha.example"
        const val ORIGINAL_REFRESH = "original-refresh"
        const val HA_EPOCH = 1_800_000_000_000L
        const val INITIAL_EPOCH = HA_EPOCH - 600_000
        const val HA_ZONE = "Europe/London"

        fun CountDownLatch.awaitOrFail(message: String) {
            assertTrue(message, await(10, TimeUnit.SECONDS))
        }

        fun routeAdvertisement(url: String) = JSONObject()
            .put("instance_id", "a".repeat(32))
            .put("user_id", "b".repeat(32))
            .put("urls", JSONArray(listOf(url)))

        fun FakeConnection.reply(request: JSONObject, payload: JSONObject) {
            check(inbound.trySend(JSONObject().put("id", request.getLong("id")).put("type", "result")
                .put("success", true).put("result", payload).toString()).isSuccess)
        }
    }
}
