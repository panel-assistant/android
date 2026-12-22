package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.routing.route
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.Config
import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.configOwnerRefreshPlan
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haRouteEpoch
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.panelassistant.HaTimeSyncStatus
import io.panelassistant.android.panelassistant.PanelAssistantHaReads
import io.panelassistant.android.panelassistant.PanelAssistantReadException
import io.panelassistant.android.panelassistant.PanelAssistantTimeSync
import io.panelassistant.android.platform.HaTimePlatform
import io.panelassistant.android.platform.HaTimeWrite
import io.panelassistant.android.requestLiveSetting
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Live settings: the Configure page follows the panel through the `config` family and sends each field as it is
 *  committed, through the production routes and the stub socket door. */
internal class LiveSettingsRouteTest : PanelRuntimeRig() {
    @Test fun `a config subscription over the stub socket follows a setting changed through another door`() =
        withFullReadServer { config, fixture ->
            config.setHaConnection("http://ha.test", "private-test-token")
            testApplication {
                application { fixture.mount(this) }
                val read = client.get("/api/v1/config/values")
                assertEquals(HttpStatusCode.OK, read.status)
                assertEquals("no-store", read.headers[HttpHeaders.CacheControl])
                createClient { install(io.ktor.client.plugins.websocket.WebSockets) }.webSocket("/ui") {
                    send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "s1").put("op", "subscribe")
                        .put("args", JSONObject().put("family", "config")).toString()))
                    /** The next known value the subscription carries that satisfies [done]. */
                    suspend fun next(done: (JSONObject) -> Boolean): JSONObject = kotlinx.coroutines.withTimeout(10_000) {
                        var found: JSONObject? = null
                        while (found == null) {
                            val frame = JSONObject((incoming.receive() as Frame.Text).readText())
                            if (!frame.has("subscription")) {
                                if (frame.optString("command_id") == "s1") assertEquals("applied", frame.getString("outcome"))
                                continue
                            }
                            val observation = frame.getJSONArray("observations").getJSONObject(0)
                            assertEquals("known", observation.getString("state"))
                            val value = observation.get("value")
                            val body = value as? JSONObject ?: JSONObject(value.toString())
                            if (done(body)) found = body
                        }
                        found!!
                    }
                    val first = next { true }
                    assertEquals("Contract panel", first.getJSONObject("settings").getString("friendly_name"))
                    assertEquals("", first.getJSONObject("settings").getString("ha_token"), "a secret reads blank")
                    assertTrue(first.getJSONObject("ha_auth").getBoolean("configured"))
                    assertTrue(first.isNull("renderer_pending"), "no built-in renderer runs")

                    // Another origin changes the setting; the subscription carries the new value without a reload.
                    val saved = client.submitForm("/api/v1/config", Parameters.build { append("friendly_name", "Renamed panel") }) {
                        accept(ContentType.Application.Json)
                    }
                    assertEquals(HttpStatusCode.OK, saved.status)
                    val changed = next { it.getJSONObject("settings").getString("friendly_name") != "Contract panel" }
                    assertEquals("Renamed panel", changed.getJSONObject("settings").getString("friendly_name"))
                }
            }
        }

    @Test fun `time sync defaults on and Configure opt-out survives a durable reload without reconnect`() =
        withRouteConfig { config, persistence, _, _ ->
            withTimePreferenceServer(config) { save ->
                assertTrue(config.haTimeSyncEnabled)
                save(false)
                val reopenedWriter = java.util.concurrent.Executors.newSingleThreadExecutor()
                try {
                    val reopened = io.panelassistant.android.Config(
                        io.panelassistant.android.persistence.SqliteStatePreferences(persistence, reopenedWriter),
                    )
                    assertEquals(false, reopened.haTimeSyncEnabled)
                } finally {
                    reopenedWriter.shutdownNow()
                }
            }
        }

    @Test fun `Configure off and on during the poll delay discards the previous warning even if the next read fails`() =
        withTimeWorker { save, worker ->
            worker.answerTime()
            assertTrue(HaTimeSyncStatus.snapshot().warning)
            save(false)
            save(true)
            assertFalse(HaTimeSyncStatus.snapshot().warning, "re-enabling must not revive the old warning")

            worker.nextPoll()
            worker.refuseTime()
            val failure = HaTimeSyncStatus.snapshot()
            assertEquals("invalid_format", failure.failure)
            assertFalse(failure.warning, "the worker must discard the retained measurement too")
            assertNull(failure.checkedAtMonotonicMs)
            worker.nextPoll()
            worker.answerTime()
            assertTrue(HaTimeSyncStatus.snapshot().warning, "a new measured mismatch can warn again")
        }

    @Test fun `Configure off and on discards a time result requested under the old preference`() =
        withTimeWorker { save, worker ->
            worker.answerTime()
            assertTrue(HaTimeSyncStatus.snapshot().warning)
            worker.nextPoll()
            assertEquals(2, worker.requests, "the old request must be in flight before toggling")
            save(false)
            save(true)
            worker.answerTime()
            assertEquals(1, worker.clockWrites, "a retired poll must not set the clock after the toggle")
            assertEquals(1, worker.zoneWrites, "a retired poll must not set the timezone after the toggle")
            assertFalse(HaTimeSyncStatus.snapshot().warning, "a retired poll must not publish after the toggle")

            worker.nextPoll()
            worker.answerTime()
            assertEquals(2, worker.clockWrites)
            assertEquals(2, worker.zoneWrites)
            assertTrue(HaTimeSyncStatus.snapshot().warning)
        }

    @Test fun `time sync uses the ordinary per-panel Configure boolean row`() =
        withFullReadServer { _, fixture ->
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/api/v1/config/schema?lang=en")
                assertEquals(HttpStatusCode.OK, response.status)
                val entries = org.json.JSONArray(response.bodyAsText())
                val row = (0 until entries.length()).map(entries::getJSONObject)
                    .single { it.getString("key") == "ha_time_sync" }
                assertEquals("Use Home Assistant time and timezone", row.getString("label"))
                assertEquals("BOOL", row.getString("type"))
                assertEquals("System", row.getString("group"))
                assertEquals("true", row.getString("default"))
                assertTrue(row.getString("help").contains("existing connection every five minutes"))
            }
        }

    // Configure sends each field as it is committed, so a token can reach the panel before its first address.
    @Test fun `a token sent before the first address stays with it and never follows the panel to another`() =
        withRouteConfig { config, _, server, _ ->
            testApplication {
                application {
                    paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                        route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } }
                    }
                }
                suspend fun send(key: String, value: String) {
                    val response = client.submitForm("/api/v1/config", Parameters.build { append(key, value) }) {
                        accept(ContentType.Application.Json)
                    }
                    // This rig's renderer effect fails for credential changes; what matters is what was stored.
                    val applied = JSONObject(response.bodyAsText()).getJSONArray("applied")
                    assertTrue((0 until applied.length()).any { applied.getString(it) == key }, "$key was not applied")
                }
                assertEquals("", config.haUrl)
                send("ha_token", "first-token")
                send("ha_url", "http://ha.first.test:8123")
                assertEquals("http://ha.first.test:8123", config.haUrl)
                assertEquals("first-token", config.haToken, "the token sent first belongs to the first address")
                send("ha_url", "http://ha.other.test:8123")
                assertEquals("", config.haToken, "a token never follows the panel to another Home Assistant")
            }
        }

    private fun withTimePreferenceServer(config: Config, block: suspend (suspend (Boolean) -> Unit) -> Unit) {
        assertTrue(config.setHaConnection("http://ha.test:8123", "test-token"))
        val connection = config.haAuthSnapshot()
        val epoch = config.haRouteEpoch()
        val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet())
        val runtime = rig(sharedConfig = config, onExternalSettingApplied = authority::discard)
        try {
            var outcome: LiveSettingRequestOutcome? = null
            var refresh = emptySet<String>()
            val server = routeServer(config) { key, value ->
                requestLiveSetting(
                    authority,
                    config,
                    { runtime.commands },
                    key,
                    value,
                    unlockKiosk = { error("Unexpected kiosk unlock") },
                    refreshAutoSleep = { error("Unexpected auto-sleep refresh") },
                ).also { outcome = it }
            }
            fixtureSetField(server, "onReconfigure", { keys: Set<String> -> refresh = keys })
            testApplication {
                application {
                    paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                        route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } }
                    }
                }
                block { enabled ->
                    outcome = null
                    refresh = emptySet()
                    val key = SettingsRegistry.HA_TIME_SYNC_KEY
                    val response = client.submitForm("/api/v1/config", Parameters.build { append(key, enabled.toString()) }) {
                        accept(ContentType.Application.Json)
                    }
                    val receipt = JSONObject(response.bodyAsText())
                    val deferred = outcome == LiveSettingRequestOutcome.DEFERRED
                    if (!deferred) assertEquals(LiveSettingRequestOutcome.APPLIED, outcome)
                    assertEquals(if (deferred) HttpStatusCode.Accepted else HttpStatusCode.OK, response.status)
                    assertEquals(if (deferred) "saved-apply-pending" else "saved", receipt.getString("status"))
                    val keys = receipt.getJSONArray(if (deferred) "pending" else "applied")
                    assertEquals(1, keys.length())
                    assertEquals(key, keys.getString(0))
                    assertEquals(0, receipt.getJSONArray(if (deferred) "applied" else "pending").length())
                    assertEquals(0, receipt.getJSONArray("rejected").length())
                    assertEquals(if (deferred) setOf(key) else emptySet(), refresh)
                    assertFalse(configOwnerRefreshPlan(refresh).panelAssistantTransport)

                    // A pending receipt requests a refresh. Let the ordered worker finish before
                    // the next toggle can supersede this one or the poll can read its result.
                    if (deferred) barrier(runtime, key)
                    assertTrue(authority.pendingSnapshot().isEmpty())
                    assertEquals(enabled, config.haTimeSyncEnabled)
                    assertEquals(if (enabled) "waiting" else "disabled", HaTimeSyncStatus.snapshot().state)
                    assertFalse(HaTimeSyncStatus.snapshot().warning)
                    assertEquals(connection, config.haAuthSnapshot())
                    assertEquals(epoch, config.haRouteEpoch())
                }
            }
        } finally {
            runtime.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withTimeWorker(block: suspend (suspend (Boolean) -> Unit, TimeWorker) -> Unit) =
        withRouteConfig { config, _, _, _ ->
            withTimePreferenceServer(config) { save ->
                val worker = TimeWorker()
                val runtime = PanelAssistantTimeSync(worker, worker, { config.haTimeSyncEnabled }, worker::elapsed, log = {})
                runtime.retire()
                val job = worker.scope.backgroundScope.launch { runtime.run({ true }) { it() } }
                worker.scope.runCurrent()
                try {
                    block(save, worker)
                } finally {
                    job.cancel()
                    worker.scope.runCurrent()
                    runtime.retire()
                }
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private class TimeWorker : PanelAssistantHaReads, HaTimePlatform {
        val scope = TestScope()
        private val replies = Channel<Result<JSONObject>>(Channel.UNLIMITED)
        var requests = 0
            private set
        var clockWrites = 0
            private set
        var zoneWrites = 0
            private set

        fun elapsed() = scope.testScheduler.currentTime

        fun nextPoll() {
            scope.advanceTimeBy(300_000)
            scope.runCurrent()
        }

        fun answerTime() = reply(Result.success(JSONObject().put("epoch_ms", EPOCH + elapsed()).put("time_zone", HA_ZONE)))

        fun refuseTime() = reply(Result.failure(PanelAssistantReadException("invalid_format")))

        private fun reply(result: Result<JSONObject>) {
            assertTrue(replies.trySend(result).isSuccess)
            scope.runCurrent()
        }

        override suspend fun read(kind: String, args: JSONObject, timeoutMs: Long, waitForSession: Boolean): JSONObject {
            assertEquals("time", kind)
            requests++
            return replies.receive().getOrThrow()
        }

        override fun currentTimeMs(): Long = EPOCH + elapsed() - 600_000
        override fun timeZone(): String = "UTC"
        override fun supportsTimeZone(zone: String): Boolean = zone == HA_ZONE

        override fun setTimeZone(zone: String, admit: () -> Boolean): HaTimeWrite {
            assertEquals(HA_ZONE, zone)
            if (!admit()) return HaTimeWrite.SKIPPED
            zoneWrites++
            return HaTimeWrite.UNAVAILABLE
        }

        override fun setTime(epochAtWrite: () -> Long?): HaTimeWrite {
            if (epochAtWrite() == null) return HaTimeWrite.SKIPPED
            clockWrites++
            return HaTimeWrite.UNAVAILABLE
        }

        private companion object {
            const val EPOCH = 1_800_000_000_000L
            const val HA_ZONE = "Europe/London"
        }
    }
}
