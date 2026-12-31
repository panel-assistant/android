package io.panelassistant.android.panelassistant

import io.panelassistant.android.security.ApprovalBroker
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.AudioPlayer
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionFailure
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.configOwnerRefreshPlan
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelAssistantTransportDemand
import io.panelassistant.android.serviceConfigurationListener
import io.panelassistant.android.http.PaneldServerHttpFixture
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.media.AudioPlaybackRunFactory
import io.panelassistant.android.media.NotificationAudioRoute
import io.panelassistant.android.media.PanelMediaCommand
import io.panelassistant.android.media.PanelMediaPlayer
import io.panelassistant.android.media.VoiceStreamEnd
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaAuthenticationException
import io.panelassistant.android.util.HaTransportEvidence
import io.panelassistant.android.util.HaTransportFault
import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleCoordinator
import io.panelassistant.android.sensors.HaLifecycleRuntime
import io.panelassistant.android.sensors.HaLifecycleNotice
import io.panelassistant.android.sensors.HaLifecyclePhase
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleState
import io.panelassistant.android.util.ServiceRestartBarrier
import io.panelassistant.android.util.ServiceRuntimeOwner
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
/** The fake connection, management and harness the transport owner tests share. */
abstract class PanelAssistantTransportOwnerFixtures {
    // ---- harness ---------------------------------------------------------------------------------

    /** Runs every command at once with [result]; approvals stay pending. */
    internal class FakeManagement : PanelAssistantManagement {
        val snapshots = mutableListOf<Unit>()
        val written = mutableListOf<Map<String, String>>()

        override suspend fun snapshot(): PanelAssistantManagementSnapshot {
            snapshots += Unit
            return PanelAssistantManagementSnapshot("ha-paneld 0.9.11 panel=alpha build=1 cfg=1a2b3c4d\n", """{"warnings":[],"capabilities":[]}""")
        }

        override suspend fun applySettings(settings: Map<String, String>, admit: () -> Boolean): String? {
            written += settings
            return null
        }

        var serve: suspend (String, JSONObject) -> PanelAssistantManageReply? = { _, _ -> null }

        override suspend fun request(op: String, args: JSONObject) = serve(op, args)
    }

    internal class ImmediateSink(private val result: PanelAssistantCommandResult = PanelAssistantCommandResult.Applied) :
        PanelAssistantCommandSink {
        val ran = mutableListOf<Pair<String, CommandValue>>()
        val withdrawn = mutableListOf<String>()

        override fun submit(command: PanelAssistantCommand, done: (PanelAssistantCommandResult) -> Unit) {
            ran += command.channel to command.value
            done(command.admit() ?: result)
        }

        override fun approvalState(approvalId: String) = ApprovalBroker.State.PENDING

        override fun withdrawApproval(approvalId: String) {
            withdrawn += approvalId
        }
    }

    internal class Shadow(initial: List<String>, onDescribed: (Set<String>) -> Unit = {}) {
        val keys = initial.toMutableList()
        val unsupported = mutableListOf<String>()
        val reporter = PanelAssistantStateReporter(log = {}, onDescribed = onDescribed)
        private val bound = reporter.bindShape { PanelAssistantChannelShape(keys.toList(), unsupported.toList()) }

        fun sink(channel: String, payload: String) = bound(channel, io.panelassistant.android.state.StateConverger.Observation.Known(payload))
        fun sink(channel: String, observation: io.panelassistant.android.state.StateConverger.Observation.Reportable) =
            bound(channel, observation)
    }

    internal class Harness(val owner: PanelAssistantTransportOwner, val connector: FakeConnector, val forces: List<Boolean>) {
        var credential: HaAuthOwner = OWNER
        var session: (() -> HaApiSession)? = null
        var routeCurrent = true
    }

    internal fun TestScope.harness(
        vararg script: Any,
        repeating: (() -> FakeConnection)? = null,
        repeatingFailure: (() -> Exception)? = null,
        shadow: PanelAssistantStateReporter? = null,
        observeForHello: suspend () -> Boolean = { true },
        commands: PanelAssistantCommandSink? = null,
        management: PanelAssistantManagement? = null,
        onConnected: () -> Unit = {},
        onLifecycleNotice: (io.panelassistant.android.sensors.HaLifecycleNotice) -> Unit = {},
        onLifecycleSocketAuthenticated: () -> Unit = {},
        onLifecycleAuthenticated: () -> Unit = {},
        onLifecycleDisconnected: () -> Unit = {},
        onLifecycleRetired: () -> Unit = {},
        log: (String) -> Unit = {},
        voiceStream: PanelAssistantVoiceStream? = null,
        clock: (() -> Long)? = null,
        addresses: () -> List<String> = { emptyList() },
        screenAccess: (Boolean) -> JSONObject? = { null },
        onConnection: (HaApiSession, PanelAssistantSession) -> Boolean = { _, _ -> true },
        checkPreferred: suspend () -> (() -> Boolean)? = { null },
        onTransportFailure: (HaConnectionRoute) -> Unit = {},
        isManagedRoute: (HaConnectionRoute) -> Boolean = { false },
        logs: PanelAssistantLogs? = null,
        notifications: PanelNotificationSink? = null,
        notificationAudio: PanelNotificationAudioSink? = null,
        notificationConfig: Config? = null,
        retireNotificationAudio: (Any) -> Unit = {},
        filterReporter: PanelAssistantFilterReporter? = null,
        onEntryRemoved: (HaApiSession, String?) -> Unit = { _, _ -> },
        restartTimes: () -> JSONObject? = { null },
    ): Harness {
        val connector = FakeConnector(this, script.toMutableList(), repeating, repeatingFailure)
        val forces = mutableListOf<Boolean>()
        lateinit var harness: Harness
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = object : HaApiSessionProvider {
                override fun resolve(force: Boolean): HaApiSession {
                    forces += force
                    return harness.session?.invoke()
                        ?: HaApiSession("https://ha.example", "token", owner = harness.credential)
                }

                override fun isCurrent(route: HaConnectionRoute): Boolean = harness.routeCurrent
            },
            connector = connector,
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = clock ?: { testScheduler.currentTime },
            jitter = { bound -> bound },
            log = log,
            reporter = shadow,
            observeForHello = observeForHello,
            commands = commands,
            management = management,
            voiceStream = voiceStream,
            addresses = addresses,
            screenAccess = screenAccess,
            onConnection = { source, accepted, _ -> onConnection(source, accepted) },
            checkPreferred = checkPreferred,
            onTransportFailure = onTransportFailure,
            isManagedRoute = isManagedRoute,
            onEntryRemoved = onEntryRemoved,
            onConnected = onConnected,
            onLifecycleNotice = onLifecycleNotice,
            onLifecycleSocketAuthenticated = onLifecycleSocketAuthenticated,
            onLifecycleAuthenticated = onLifecycleAuthenticated,
            onLifecycleDisconnected = onLifecycleDisconnected,
            onLifecycleRetired = onLifecycleRetired,
            logs = logs,
            notifications = notifications,
            notificationAudio = notificationAudio,
            notificationConfig = notificationConfig,
            retireNotificationAudio = retireNotificationAudio,
            filterReporter = filterReporter,
            restartTimes = restartTimes,
        )
        harness = Harness(owner, connector, forces)
        return harness
    }

    internal class FakeConnector(
        private val scope: TestScope,
        private val script: MutableList<Any>,
        private val repeating: (() -> FakeConnection)?,
        private val repeatingFailure: (() -> Exception)?,
    ) : PanelAssistantTransportConnector {
        val connects = mutableListOf<Pair<String, String>>()
        val times = mutableListOf<Long>()

        override suspend fun connect(baseUrl: String, accessToken: String): PanelAssistantTransportConnection {
            connects += baseUrl to accessToken
            times += scope.testScheduler.currentTime
            val next: Any = script.removeFirstOrNull()
                ?: repeating?.invoke()
                ?: repeatingFailure?.invoke()
                ?: IOException("unreachable")
            if (next is Exception) throw next
            return next as FakeConnection
        }
    }

    /** Home Assistant's side of one socket: answers each frame the panel sends. */
    internal class FakeConnection(private val respond: (JSONObject, FakeConnection) -> Unit) :
        PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        var closed = false
        var closeStarted = false
        var peer: java.net.InetAddress? = null
        override val connectedPeer: java.net.InetAddress? get() = peer
        var holdClose: CompletableDeferred<Unit>? = null
        var onSend: (JSONObject) -> Unit = {}

        /** When set, a read cancelled mid-wait returns only once this completes, as a slow socket might. */
        var holdReadAfterCancel: CompletableDeferred<Unit>? = null

        override suspend fun send(text: String) {
            check(!closed) { "send on a closed connection" }
            sent += text
            val frame = JSONObject(text)
            respond(frame, this)
            onSend(frame)
        }

        override suspend fun receive(timeoutMs: Long): String? = try {
            select {
                inbound.onReceive { it }
                onTimeout(timeoutMs) { null }
            }
        } catch (cancelled: CancellationException) {
            holdReadAfterCancel?.let { withContext(NonCancellable) { it.await() } }
            throw cancelled
        }

        override suspend fun close() {
            closeStarted = true
            holdClose?.await()
            closed = true
            inbound.close()
        }
    }

    internal object Ha {
        const val HOLD = "hold"
        fun accepting(
            protocol: Int = 5,
            answerPings: Boolean = true,
            capabilities: List<String> = emptyList(),
            reportError: String? = null,
            commandResultError: String? = null,
            voiceStream: JSONObject? = null,
            lifecycle: JSONObject? = null,
            expectedEntityCount: Int? = null,
            updatePolicy: PanelAssistantUpdatePolicy? = null,
            /** Leave the `full_end` request unanswered; the test injects [reportAcknowledged] itself. */
            holdFullEnd: Boolean = false,
            logs: JSONObject? = null,
            integrationVersion: String = "0.3.0",
            haFacts: JSONObject? = null,
            restApiFallbackKey: String? = null,
            managedProfiles: JSONObject? = null,
            /** The reference a `send_support_report` answers; null answers `send_failed`, [HOLD] answers nothing. */
            supportReport: String? = "PA-482913",
            /** Grant `support_report` in the hello result. */
            grantSupportReport: Boolean = false,
            entryId: String? = null,
            certificateRecovery: Any? = null,
        ): (JSONObject, FakeConnection) -> Unit = { frame, connection ->
            when (frame.getString("type")) {
                "panel_assistant/hello" -> connection.inbound.trySend(
                    JSONObject()
                        .put("id", frame.getLong("id"))
                        .put("type", "result")
                        .put("success", true)
                        .put(
                            "result",
                            JSONObject()
                                .put("protocol", protocol)
                                .put("session", "opaque-session")
                                .put("capabilities", JSONArray(capabilities))
                                .put("integration", JSONObject().put("version", integrationVersion))
                                .putOpt("ha", haFacts)
                                .putOpt("rest_api_fallback_key", restApiFallbackKey)
                                .putOpt("managed_profiles", managedProfiles)
                                .putOpt("entry_id", entryId)
                                .putOpt("ha_certificate_recovery", certificateRecovery)
                                .put("channels", JSONObject().put("accepted", 0).put("unknown", JSONArray()))
                                .apply { if (voiceStream != null) put("voice_stream_session", voiceStream) }
                                .apply { if (logs != null) put("logs", JSONObject().put("sources", logs)) }
                                .apply { if (grantSupportReport) put("support_report", JSONObject().put("version", 1)) }
                                .apply { if (lifecycle != null) put("lifecycle", lifecycle) }
                                .apply { if (expectedEntityCount != null) put("expected_entity_count", expectedEntityCount) }
                                .apply {
                                    if (updatePolicy != null) put("update_policy", JSONObject()
                                        .put("protocolMin", updatePolicy.protocolMin)
                                        .put("protocolMax", updatePolicy.protocolMax)
                                        .put("prerelease", updatePolicy.prerelease))
                                },
                        )
                        .toString(),
                )
                "panel_assistant/report_state" -> if (!holdFullEnd || frame.getString("sync") != "full_end") connection.inbound.trySend(
                    if (reportError != null) {
                        JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", false)
                            .put("error", JSONObject().put("code", reportError).put("message", "x")).toString()
                    } else {
                        JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", true)
                            .put("result", JSONObject().put("rejected", JSONArray())).toString()
                    },
                )
                "panel_assistant/command_result" -> connection.inbound.trySend(
                    if (commandResultError != null) {
                        JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", false)
                            .put("error", JSONObject().put("code", commandResultError).put("message", "x")).toString()
                    } else {
                        JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", true)
                            .put("result", JSONObject()).toString()
                    },
                )
                "panel_assistant/send_support_report" -> if (supportReport != HOLD) connection.inbound.trySend(
                    if (supportReport == null) {
                        JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", false)
                            .put("error", JSONObject().put("code", "send_failed").put("message", "x")).toString()
                    } else {
                        JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", true)
                            .put("result", JSONObject().put("id", supportReport)).toString()
                    },
                )
                "panel_assistant/restart_notice" -> connection.inbound.trySend(
                    JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", true)
                        .put("result", JSONObject()).toString(),
                )
                "ping" -> if (answerPings) {
                    connection.inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "pong").toString())
                }
            }
        }

        fun refusing(code: String): (JSONObject, FakeConnection) -> Unit = { frame, connection ->
            connection.inbound.trySend(
                JSONObject()
                    .put("id", frame.getLong("id"))
                    .put("type", "result")
                    .put("success", false)
                    .put("error", JSONObject().put("code", code).put("message", "refused"))
                    .toString(),
            )
        }

        /** The acknowledgement of the `report_state` sent as message [id]. */
        fun reportAcknowledged(id: Long): String = JSONObject().put("id", id).put("type", "result").put("success", true)
            .put("result", JSONObject().put("rejected", JSONArray())).toString()

        fun command(commandId: String, channel: String, value: Any?): String = JSONObject()
            .put("id", 1)
            .put("type", "event")
            .put(
                "event",
                JSONObject().put("kind", "command").put("command_id", commandId).put("session", "opaque-session")
                    .put("channel", channel).put("value", value ?: JSONObject.NULL).put("deadline_ms", 10_000),
            )
            .toString()

        fun manage(
            commandId: String,
            op: String,
            session: String = "opaque-session",
            settings: JSONObject? = null,
            args: JSONObject? = null,
        ): String =
            JSONObject()
                .put("id", 1)
                .put("type", "event")
                .put(
                    "event",
                    JSONObject().put("kind", "manage").put("command_id", commandId).put("session", session)
                        .put("op", op).put("deadline_ms", 10_000)
                        .apply { if (settings != null) put("settings", settings) }
                        .apply { if (args != null) put("args", args) },
                )
                .toString()

        fun sessionClosed(reason: String): String = JSONObject()
            .put("id", 1)
            .put("type", "event")
            .put("event", JSONObject().put("kind", "session_closed").put("reason", reason))
            .toString()
    }

    internal companion object {
        /** A sent frame's command type, or its `sync` for a `report_state`. */
        fun kind(text: String): String = JSONObject(text).let { it.optString("sync").ifEmpty { it.getString("type") } }

        val OWNER = HaAuthOwner(
            url = "https://ha.example",
            refreshToken = "refresh",
            clientId = "",
            staticAccessToken = "",
        )
        val IDENTITY = PanelAssistantHelloIdentity(
            did = "0".repeat(64),
            appVersion = "0.9.8-rc1",
            appVersionCode = 790,
        )
        val DEMAND = PanelAssistantTransportDemand(OWNER, IDENTITY)
    }
}
