package io.panelassistant.android.panelassistant

import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageSink
import io.panelassistant.android.ManageSubscription
import io.panelassistant.android.ManageTable
import io.panelassistant.android.assist.WakeClips
import io.panelassistant.android.assist.WakeWordActivation
import io.panelassistant.android.audio.MicrophoneCheck
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.MicrophoneStatus
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.bluetooth.PanelGattEvents
import io.panelassistant.android.bluetooth.PanelGattHub
import io.panelassistant.android.bluetooth.PanelGattLink
import io.panelassistant.android.bluetooth.PanelGattReply
import io.panelassistant.android.bluetooth.PanelGattStep
import io.panelassistant.android.http.MAX_RESTORE_BYTES
import io.panelassistant.android.http.PaneldServer
import io.panelassistant.android.http.ProfileRouteDependencies
import io.panelassistant.android.http.UiFrames
import io.panelassistant.android.http.profileRoutes
import io.panelassistant.android.http.serveOperations
import io.panelassistant.android.http.withFullReadServer
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.platform.HaTimePlatform
import io.panelassistant.android.platform.HaTimeWrite
import io.panelassistant.android.sensors.HaAmbientLuxSubscriber
import io.panelassistant.android.sensors.HaAmbientTransport
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaExactEntityConnection
import io.panelassistant.android.sensors.HaExactEntityStreamOwner
import io.panelassistant.android.sensors.HaExactEntityStreamTransport
import io.panelassistant.android.sensors.HaPresenceSourceManager
import io.panelassistant.android.sensors.lightPickerRows
import io.panelassistant.android.sensors.luxHistoryMinutes
import io.panelassistant.android.state.StateConverger
import io.panelassistant.android.testsupport.TestSources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.time.Instant

/**
 * This app's side of the one definition of the connection messages, `connection_messages_v5.json`. Panel Assistant holds
 * a byte-identical copy and tests its own side against it, so a message, field, limit or version that only one side
 * changes fails that side's build. Change the file in both repositories together, then [SHA256] here and there.
 */
class ConnectionMessagesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)

    @After fun tearDown() = scope.cancel()

    @Test fun `the pinned copy is the one both repositories hold`() {
        val digest = MessageDigest.getInstance("SHA-256").digest(BYTES).joinToString("") { "%02x".format(it) }
        assertEquals("connection_messages_v5.json changed: copy it to the other repository and update both pins", SHA256, digest)
    }

    @Test fun `the version, vocabulary and limits are the shared ones`() {
        val protocol = PanelAssistantTransportProtocol
        assertEquals(
            plain(CONTRACT.getJSONObject("protocol")),
            mapOf("min" to PanelAssistantTransportProtocol.PROTOCOL_MIN, "max" to PanelAssistantTransportProtocol.PROTOCOL_MAX),
        )
        assertEquals(strings("capabilities"), protocol.CAPABILITIES + PanelAssistantEntityFilterManagement.CAPABILITY)
        assertEquals(strings("features"), protocol.FEATURES)
        assertEquals(
            strings("outcomes"),
            listOf(
                protocol.OUTCOME_APPLIED, protocol.OUTCOME_SUPERSEDED, protocol.OUTCOME_PENDING_APPROVAL,
                protocol.OUTCOME_REFUSED, protocol.OUTCOME_FAILED,
            ),
        )
        // `refused_hardened` is the one code only an older app answers.
        val codes = PanelAssistantCommandProcessor::class.java.fields.filter { it.name.startsWith("CODE_") }.map { it.get(null) as String }
        assertEquals("outcome codes", strings("outcome_codes"), (codes + "refused_hardened").sorted())
        assertEquals(
            CONTRACT.getJSONObject("limits").let { limits -> limits.fields().associateWith(limits::getLong) },
            mapOf(
                "capabilities" to protocol.MAX_CAPABILITIES.toLong(),
                "session_token_characters" to protocol.MAX_SESSION_TOKEN_CHARS.toLong(),
                "default_deadline_ms" to protocol.DEFAULT_DEADLINE_MS,
                "deadline_ms" to protocol.MAX_DEADLINE_MS,
                "frame_to_panel_bytes" to KtorPanelAssistantTransportConnector.MAX_INBOUND_FRAME_BYTES,
                "attributes" to PanelAssistantValueTranslation.MAX_ATTRIBUTES.toLong(),
                "attribute_characters" to PanelAssistantValueTranslation.MAX_ATTRIBUTE_CHARS.toLong(),
                "bluetooth_adverts" to PanelBleWire.MAX_ADVERTS.toLong(),
                "bluetooth_advert_bytes" to PanelBleWire.MAX_RAW_BYTES.toLong(),
                "bluetooth_advert_age_ms" to PanelBleWire.MAX_AGE_MS,
                "bluetooth_connection_events" to PanelGattHub.MAX_EVENTS.toLong(),
                "bluetooth_connect_ms" to PanelGattHub.MAX_CONNECT_MS.toLong(),
                "bluetooth_operation_ms" to PanelGattHub.OPERATION_MS,
                "bluetooth_value_bytes" to PanelGattHub.MAX_VALUE.toLong(),
                "log_batch_records" to PanelAssistantLogs.BATCH_RECORDS.toLong(),
                "log_batch_bytes" to PanelAssistantLogs.BATCH_BYTES.toLong(),
                "log_message_bytes" to PanelAssistantLogs.MESSAGE_BYTES.toLong(),
                "log_tag_characters" to PanelAssistantLogs.TAG_CHARS.toLong(),
                "filter_report_bytes" to PanelAssistantFilterReporter.MAX_FRAME_BYTES.toLong(),
                "filter_report_ids" to PanelAssistantFilterReporter.MAX_IDS_PER_ARRAY.toLong(),
                "presence_history_ids" to HaPresenceSourceManager.MAX_HISTORY_SOURCES_PER_READ.toLong(),
                "light_ids" to PanelAssistantLightsResult.MAX_LIGHTS.toLong(),
                "voice_stream_frame_bytes" to PanelAssistantVoiceStream.MAX_FRAME_BYTES.toLong(),
                "upload_bytes" to PaneldServer.MAX_APK_UPLOAD_BYTES,
                "backup_bytes" to MAX_RESTORE_BYTES,
            ),
        )
    }

    /** Panel Assistant 1.0 refuses a hello with more than 16; the last one the app falls back to drops only `entity_filter`. */
    @Test fun `the fallback hello still fits Panel Assistant 1_0`() {
        val fallback = PanelAssistantTransportProtocol.CAPABILITIES
        assertTrue("drop the new capability from the fallback hello too: $fallback", fallback.size <= 16)
    }

    @Test fun `every message the panel sends is the shared one`() {
        val sent = LinkedHashMap<String, String>()
        fun add(name: String, message: String?) {
            assertNotNull("$name: the app sent nothing", message)
            sent[name] = message!!
        }
        hello(::add)
        state(::add)
        answers(::add)
        voice(::add)
        voiceStream(::add)
        requests(::add)
        bluetoothConnections(::add)
        logs(::add)
        wakeClip(::add)
        filter(::add)

        val expected = CONTRACT.getJSONObject("panel_sends")
        System.getenv("HAPANELD_PRINT_CONNECTION_MESSAGES")?.let { path ->
            java.io.File(path).writeText(JSONObject(sent.mapValues { (_, message) -> JSONObject(message) }).toString())
        }
        assertEquals("messages", expected.fields().toSortedSet(), sent.keys.toSortedSet())
        for ((name, message) in sent) {
            assertEquals("$name; the app sends $message", plain(expected.getJSONObject(name)), plain(JSONObject(message)))
        }
        // Every command this build can send is in the list its contract digest covers and has a sample, so a new one
        // cannot be added to the app alone.
        val commands = sourceCommands()
        assertEquals("COMMANDS", commands.toList(), PanelAssistantTransportProtocol.COMMANDS.sorted())
        assertEquals(commands, sent.values.map { JSONObject(it).getString("type") }.filter { it in commands || it.startsWith("panel_assistant/") }.toSortedSet())
    }

    @Test fun `every message Panel Assistant sends is understood, and the panel reads no field it does not send`() {
        val messages = CONTRACT.getJSONObject("home_assistant_sends")
        val unread = sortedSetOf<String>()
        val absent = sortedSetOf<String>()
        for (kind in messages.fields()) {
            val examples = messages.getJSONArray(kind).elements().map { it as JSONObject }
            val reads = sortedSetOf<String>()
            examples.forEach { body -> receive(kind, body, Recorded(body, "", reads)) }
            val sent = examples.flatMap { paths(it) }.toSet()
            // What an open object holds is data, such as one entry for each wake word.
            fun named(path: String) = "$kind: $path".takeIf { name -> OPEN.none { name.startsWith("$it.") } }
            absent += (reads - sent).mapNotNull(::named)
            unread += (sent - reads).mapNotNull(::named)
        }
        assertEquals("fields the app reads and this Panel Assistant does not send", strings("read_for_other_versions"), absent.toList())
        assertEquals("fields Panel Assistant sends and the app never reads", strings("not_read_by_the_panel"), unread.toList())
    }

    @Test fun `the panel serves every operation Panel Assistant asks for`() {
        val served = sortedSetOf<String>()
        withFullReadServer { _, fixture ->
            testApplication { application { fixture.mount(this) }; startApplication() }
            served += fixture.manageTable.names()
        }
        // The server above has no profile owner, so its profile operations are mounted here.
        val profiles = ManageTable()
        val admin = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ProfileAdmin::class.java)) { _, method, _ -> error(method.name) } as ProfileAdmin
        testApplication {
            application { routing { serveOperations(profiles); route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) } } }
            startApplication()
        }
        served += profiles.names()
        // The session answers the rest itself, before the table is asked.
        // Source-text reason: those operations are branches of the session, not entries in a table a test can list.
        val answering = transportSources() + listOf("ControlPlaneSession.kt", "UiFrames.kt")
            .map { TestSources.appDir("src/main/kotlin/io/panelassistant/android/http").resolve(it) }
        served += answering.flatMap { file -> Regex("\"([a-z_]+(?:\\.[a-z_]+)*)\"").findAll(file.readText()).map { it.groupValues[1] } }
        assertEquals(emptyList<String>(), strings("manage_operations") - served)
    }

    /** Hand one message to the code that receives it, and fail unless that code accepts it. */
    private fun receive(kind: String, raw: JSONObject, body: JSONObject) {
        val name = "$kind $raw"
        val event = JSONObject().put("id", 1).put("type", "event").put("event", body)
        val result = JSONObject().put("id", 1).put("type", "result").put("success", true).put("result", body)
        val reads = object : PanelAssistantHaReads {
            override suspend fun read(kind: String, args: JSONObject, timeoutMs: Long, waitForSession: Boolean) = body
        }
        val voice = PanelAssistantVoice(scope, { null }, { heard += it }, onColors = { heard += it }, onTimers = { heard.add(it) })
        when (kind) {
            "reply to hello" -> {
                val outcome = PanelAssistantTransportProtocol.helloOutcome(
                    result, 1, PanelAssistantTransportProtocol.CAPABILITIES + PanelAssistantEntityFilterManagement.CAPABILITY,
                )
                val session = (outcome as? PanelAssistantHelloOutcome.Accepted)?.session
                assertNotNull("$name: refused", session)
                fun <T> stated(field: String, value: T?) = assertEquals("$name: $field", raw.has(field), value != null && value != false)
                stated("connection", session!!.connection)
                stated("lifecycle", session.lifecycle)
                stated("update_policy", session.updatePolicy)
                stated("entry_id", session.entryId)
                stated("expected_entity_count", session.expectedEntityCount)
                stated("voice_stream_session", session.voiceStream)
                stated("logs", session.logs)
                stated("bluetooth", session.bluetooth)
                assertEquals("$name: bluetooth.gatt", raw.optJSONObject("bluetooth")?.has("gatt") == true, session.bluetoothConnections)
                stated("voice_run_pipeline", session.voiceRunPipeline)
                stated("broadcast_audio", session.broadcastAudio)
                stated("area_command", session.areaCommand)
                stated("rest_api_fallback_key", session.restApiFallbackKey)
                stated("ha_certificate_recovery", session.haCertificateRecovery)
                stated("managed_profiles", session.managedProfiles)
                stated("support_report", session.supportReport)
                stated("wake_clips", session.wakeClips)
                session.haFacts?.let { assertEquals("$name: ha", it.fields().toSet(), PanelAssistantHaFactsProtocol.sections(it).keys) }
                session.presence?.takeIf { it.has("digest") }?.let { assertNotNull("$name: presence", PanelAssistantPresenceResult.parse(it)) }
                session.lights?.takeIf { it.has("digest") }?.let { assertNotNull("$name: lights", PanelAssistantLightsResult.parse(it)) }
            }
            "command" -> {
                val command = PanelAssistantTransportProtocol.sessionEvent(event, 1) as PanelAssistantSessionEvent.Command
                assertTrue(name, command.channel != null && command.session != null && command.deadlineMs != null && command.origin?.valid != false)
            }
            "manage" -> {
                val manage = PanelAssistantTransportProtocol.sessionEvent(event, 1) as PanelAssistantSessionEvent.Manage
                assertTrue(name, manage.op.isNotEmpty() && manage.session != null && manage.deadlineMs != null && manage.origin?.valid != false)
                assertEquals(name, raw.has("args"), manage.args != null)
                assertEquals(name, raw.has("settings"), manage.settings != null)
                if (manage.op in PanelBleWire.GATT_OPERATIONS) {
                    val connections = PanelGattHub({ _, _ -> null }, { 1 }).open {}
                    assertNotNull("$name: arguments", runBlocking { connections.request(manage.op, manage.args!!) })
                }
            }
            "notification" -> {
                val arrival = PanelAssistantTransportProtocol.sessionEvent(event, 1) as PanelAssistantSessionEvent.Notification
                assertTrue(name, arrival.session != null && arrival.deadlineMs != null)
                assertNotNull(name, PanelNotification.parse(arrival.notification, arrival.commandId))
                if (raw.has("audio")) {
                    assertNotNull(name, PanelAssistantNotifications.parseAudio(arrival.audio, arrival.notification!!.has("message"), "https://ha.example".toHttpUrl()))
                }
            }
            "reply to report_state" -> {
                val answer = PanelAssistantTransportProtocol.reportResult(result) as PanelAssistantReportResult.Acknowledged
                assertEquals(name, raw.getJSONArray("rejected").length(), answer.rejected.size)
                assertFalse(name, PanelAssistantTransportProtocol.CODE_INVALID_FORMAT in answer.rejected.values)
            }
            "reply to send_support_report" -> assertNotNull(name, PanelAssistantTransportProtocol.supportReportReference(result))
            "reply to voice_run" -> {
                voice.open(NoConnection, SESSION, "https://ha.example")
                val turn = requireNotNull(voice.begin(null, continued = false))
                while (turn.runId == null) voice.next(1)
                assertTrue(name, voice.onFrame(result, 5))
            }
            "reply to broadcast_audio" -> {
                voice.open(NoConnection, SESSION, "https://ha.example", broadcastRoom = "entry")
                val turn = requireNotNull(voice.beginBroadcast())
                voice.sendBroadcast(turn)
                while (turn.runId == null) voice.next(1)
                assertTrue(name, voice.onFrame(result, 5))
            }
            "reply to report_log" -> logBatch(reliable = raw.has("stream")) { logs, sent ->
                if (raw.has("stream")) body.put("stream", sent.getString("stream"))
                assertTrue(name, logs.result(37, true, body))
                assertEquals("$name: sent again", null, logs.next(39, 60_000, SESSION))
            }
            "reply to report_wake_clip" -> {
                val clips = wakeClips()
                clips.next(38, 0, SESSION, PanelAssistantTransportProtocol.COMMAND_REPORT_WAKE_CLIP)
                assertTrue(name, clips.result(38, 0, true, body, null))
                assertEquals(name, raw.has("upload"), clips.takeUpload() != null)
            }
            "reply to filter_context" -> {
                val (_, owner) = filters()
                scope.launch { owner.begin("lovelace", "home", PanelAssistantFilterReporter.Applied()) }
                owner.next(1, 0)
                assertEquals(name, PanelAssistantFilterLoadOwner.Result.ANSWERED, owner.onResult(result, 0))
            }
            "reply to filter_report" -> {
                val (reporter, _) = filters()
                val load = observedLoad(reporter)
                reporter.next(1, 0)
                if (raw.has("consumption")) {
                    reporter.onResult(JSONObject(FILTER_REPORT_ANSWER))
                    val cohort = queueCohort(reporter, load, 2)
                    result.put("id", 2)
                    (body.get("consumption") as JSONObject).put("id", cohort.getJSONObject("consumption").getString("id"))
                }
                assertEquals(name, PanelAssistantFilterReporter.Result.ACKNOWLEDGED, reporter.onResult(result))
            }
            "reply to ha_read time" -> {
                val seen = mutableListOf<HaTimeSyncSnapshot>()
                val clock = object : HaTimePlatform {
                    override fun currentTimeMs() = raw.getLong("epoch_ms")
                    override fun timeZone() = raw.getString("time_zone")
                    override fun supportsTimeZone(zone: String) = true
                    override fun setTime(epochAtWrite: () -> Long?) = HaTimeWrite.SKIPPED
                    override fun setTimeZone(zone: String, admit: () -> Boolean) = HaTimeWrite.SKIPPED
                }
                val sync = PanelAssistantTimeSync(reads, clock, { true }, { 0L }, seen::add, {})
                scope.launch { sync.run({ true }) { it() } }.cancel()
                assertEquals(name, null, seen.last().failure)
                assertEquals(name, raw.getString("time_zone"), seen.last().haTimeZone)
            }
            "reply to ha_read light_sources" -> assertEquals(name, raw.getJSONArray("sources").length(), lightPickerRows(body).size)
            "reply to ha_read lux_history" ->
                assertEquals(name, raw.getJSONArray("minutes").length(), luxHistoryMinutes(body, raw.getString("entity_id")).size)
            "reply to ha_read lux_sources", "reply to ha_read presence_sources", "reply to ha_read presence_history" -> sensors(name, kind, raw, body, reads)
            "lifecycle" -> assertTrue(name, PanelAssistantTransportProtocol.sessionEvent(event, 1) is PanelAssistantSessionEvent.Lifecycle)
            "session_closed" -> assertTrue(
                name, (PanelAssistantTransportProtocol.sessionEvent(event, 1) as PanelAssistantSessionEvent.Closed).reason.isNotEmpty(),
            )
            PanelAssistantVoice.EVENT_VOICE_ANNOUNCE, PanelAssistantVoice.EVENT_VOICE_COLORS, PanelAssistantVoice.EVENT_VOICE_TIMERS -> {
                heard.clear()
                assertTrue(name, voice.onFrame(event, 1))
                assertEquals(name, 1, heard.size)
            }
            PanelAssistantVoice.EVENT_VOICE_SHARED_WAKE_WORDS -> {
                voice.open(NoConnection, SESSION, "https://ha.example")
                assertTrue(name, voice.onFrame(event, 1))
                assertEquals(name, raw.getJSONArray("wake_words").length(), voice.sharedWakeWords.size)
            }
            "voice_verification" -> {
                voice.open(NoConnection, SESSION, "https://ha.example")
                assertTrue(name, voice.onFrame(event, 1))
                assertEquals(name, (raw.getJSONObject("wake_words").length() == 0), voice.verification == null)
            }
            PanelAssistantVoiceStream.EVENT_SENDSPIN, PanelAssistantVoiceStream.EVENT_CLOSED,
            PanelAssistantVoiceStream.EVENT_STREAM_PROGRESS, PanelAssistantVoiceStream.EVENT_STREAM_END -> {
                val player = StreamPlayer()
                val stream = PanelAssistantVoiceStream(player)
                stream.open(SESSION, PanelAssistantVoiceStreamGrant("S".repeat(43), ByteArray(32), speakerReady = true))
                assertTrue(name, stream.onFrame(event, 1))
                if (kind == PanelAssistantVoiceStream.EVENT_SENDSPIN) assertEquals(name, 1, player.received)
                if (kind == PanelAssistantVoiceStream.EVENT_STREAM_END) assertNotNull(name, stream.ended(raw.getString("stream_id")))
            }
            else -> {
                voice.open(NoConnection, SESSION, "https://ha.example")
                val turn = requireNotNull(voice.begin(null, continued = false))
                while (turn.runId == null) voice.next(2)
                assertTrue("$name: no code receives this kind", voice.onFrame(JSONObject().put("id", 2).put("type", "event").put("event", body), 1))
                assertNotNull("$name: the turn ignores this kind", turn.events.tryReceive().getOrNull())
            }
        }
    }

    /** The sensor lists and history are read by the managers that keep them. */
    private fun sensors(name: String, kind: String, raw: JSONObject, body: JSONObject, reads: PanelAssistantHaReads) = runBlocking {
        val auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token") }
        val streams = HaExactEntityStreamOwner(scope, auth, NoSensors)
        when (kind) {
            "reply to ha_read lux_sources" -> {
                val lux = HaAmbientLuxSubscriber(scope, auth, NoSensors, streams, {}, reads = reads)
                assertEquals(name, listOf(true), lux.freshCandidates().items.map { it.available })
                lux.close()
            }
            else -> {
                val presence = HaPresenceSourceManager(streams, { true }, { PanelAssistantPresenceStated.Pending }, reads = reads)
                if (kind.endsWith("sources")) assertEquals(name, 1, presence.sourceCatalog().candidates.size)
                else {
                    val transitions = raw.getJSONObject("transitions")
                    val read = presence.parseTransitions(body, transitions.fields().toList(), raw.getLong("start"), raw.getLong("end"))
                    assertEquals(name, transitions.fields().associateWith { transitions.getJSONArray(it).length() }, read.mapValues { it.value.size })
                }
                presence.close()
            }
        }
        streams.close()
    }

    private val heard = mutableListOf<Any>()

    /** Notes each key read, by its path from the message, in it and everything inside it. */
    private class Recorded(source: JSONObject, private val path: String, private val reads: MutableSet<String>) : JSONObject() {
        private var filled = false
        init {
            source.fields().forEach { key -> put(key, wrap(source.get(key), "$path$key", reads)) }
            filled = true
        }
        override fun opt(key: String?): Any? = super.opt(key).also { if (filled) reads += "$path$key" }
        override fun has(key: String?): Boolean = super.has(key).also { if (filled) reads += "$path$key" }

        private companion object {
            fun wrap(value: Any, path: String, reads: MutableSet<String>): Any = when (value) {
                is JSONObject -> Recorded(value, "$path.", reads)
                is JSONArray -> JSONArray(value.elements().map { wrap(it, path, reads) })
                else -> value
            }
        }
    }

    private fun paths(value: Any?, path: String = ""): Set<String> = when (value) {
        is JSONObject -> value.fields().flatMap { key ->
            val here = if (path.isEmpty()) key else "$path.$key"
            paths(value.get(key), here) + here
        }.toSet()
        is JSONArray -> value.elements().flatMap { paths(it, path) }.toSet()
        else -> emptySet()
    }

    private fun hello(add: (String, String?) -> Unit) {
        val identity = PanelAssistantHelloIdentity("d".repeat(64), "1.1.0", 1_100)
        val reporter = PanelAssistantStateReporter(log = {})
        reporter.bindShape { PanelAssistantChannelShape(listOf("relay1"), listOf("humidity")) }
        val offer = reporter.offer()
        val logs = PanelAssistantLogs(emptyMap(), {
            JSONObject().put("enabled", true).put("system_enabled", false).put("host", "192.0.2.9").put("port", 514).put("protocol", "udp")
        }, spoolDirectory = temporary.newFolder("hello-logs")).hello().put("stream", STREAM)
        val inputs = JSONObject().put("version", 1).put("area", "Hall").put("sources", JSONArray(listOf("binary_sensor.hall"))).put("held", "a".repeat(32))
        add(
            "hello, everything offered",
            PanelAssistantTransportProtocol.hello(
                1, identity, PanelAssistantTransportProtocol.CAPABILITIES + PanelAssistantEntityFilterManagement.CAPABILITY,
                offer.descriptors, offer.unsupported, addresses = listOf("192.0.2.7"), voiceStreamClientId = "C".repeat(43), logs = logs,
                sharedSettings = JSONObject().put("id", "shared").put("revision", 3), bluetooth = PanelBleWire.offer("AA:BB:CC:DD:EE:01"),
                presence = inputs, notificationAudio = true, readdSetupProof = "3f2b8c1e-5d47-4a90-8b6c-0e1f2a3b4c5d",
                screenAccess = JSONObject().put("view", true).put("control", false), wakeClips = true,
                lights = JSONObject(inputs.toString()).put("sources", JSONArray(listOf("light.hall"))),
                restartTimes = JSONObject().put("restart", JSONArray(listOf(20_000, 60_000, 15_000))),
            ),
        )
        add("hello, nothing offered", PanelAssistantTransportProtocol.hello(1, identity.copy(did = null)))
    }

    private fun state(add: (String, String?) -> Unit) {
        val reporter = PanelAssistantStateReporter(log = {})
        val sink = reporter.bind { listOf("relay1", "storage_health", "illuminance", "gesture") }
        reporter.open(reporter.offer().descriptors, unknownGranted = true)
        sink("storage_health", StateConverger.Observation.Known("healthy", """{"quick_check":"ok"}"""))
        sink("illuminance", StateConverger.Observation.NoReading(StateConverger.NoReadingReason.WAITING))
        fun next(id: Long) = reporter.next(id, SESSION, 0).also { reporter.onResult(PanelAssistantReportResult.Acknowledged(id, emptyMap()), 0) }
        add("report_state, full_begin", next(2))
        add("report_state, full_end", next(3))
        sink("relay1", StateConverger.Observation.Unavailable)
        sink("storage_health", StateConverger.Observation.Known("healthy", """{"quick_check":"ok"}"""))
        add("report_state, delta with a refresh", next(4))
        add("report_event", PanelAssistantTransportProtocol.reportEvent(5, SESSION, "button", 1, "keycode_home"))
        add("report_event, gesture", PanelAssistantTransportProtocol.reportEvent(6, SESSION, "gesture", 2, "swipe_up_2", "dashboard"))
    }

    private fun answers(add: (String, String?) -> Unit) {
        val protocol = PanelAssistantTransportProtocol
        add("command_result, applied", protocol.commandResult(7, SESSION, "command", protocol.OUTCOME_APPLIED, null))
        add("command_result, refused", protocol.commandResult(8, SESSION, "command", protocol.OUTCOME_REFUSED, "approval_timeout"))
        add(
            "command_result, relayed and interim",
            protocol.commandResult(
                9, SESSION, "command", protocol.OUTCOME_PENDING_APPROVAL, null, JSONObject().put("approval_id", "approval"),
                JSONObject().put("status", 202).put("headers", JSONObject().put("x-panel", "1")).put("interim", true),
            ),
        )
        add("restart_notice", protocol.restartNotice(10, SESSION, "app", "settings", 30_000))
        add("notification_callback, action", protocol.notificationCallback(11, SESSION, PanelNotificationCallback("item", "tap", "OPEN")))
        add("notification_callback, cleared", protocol.notificationCallback(12, SESSION, PanelNotificationCallback("item", "tap", null)))
        val updates = mutableListOf<JSONObject>()
        val health = subscribed("health", updates::add)
        health.update(JSONObject().put("ok", true), true) {}
        health.update(null, false) {}
        add("ui_update", protocol.uiUpdate(13, SESSION, updates[0]))
        add("ui_update, unavailable", protocol.uiUpdate(14, SESSION, updates[1]))
        add("send_support_report", protocol.sendSupportReport(15, SESSION, "# Panel Assistant support report\n\n```text\nreport.kind: panel_app\n```"))
    }

    /** Where a panel owner of [family] puts its updates, once a relayed page follows it; each frame that makes goes to [sent]. */
    private fun subscribed(family: String, sent: (JSONObject) -> Unit): ManageSink {
        lateinit var sink: ManageSink
        val subscription = object : ManageSubscription {
            override val family = family
            override val live = true
            override fun close() = Unit
        }
        val door = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ManageDoor::class.java)) { _, method, args ->
            check(method.name == "subscribe") { method.name }
            sink = args.last() as ManageSink
            subscription
        } as ManageDoor
        UiFrames(door, CommandOrigin.user("user"), scope, sendObservation = { frame, _, _ -> sent(frame) }) { _, after -> after() }
            .handle(JSONObject("""{"kind":"manage","command_id":"command","op":"subscribe"}""").put("args", JSONObject().put("family", family)), null)
        return sink
    }

    private fun voice(add: (String, String?) -> Unit) {
        var configuration = PanelAssistantVoiceConfiguration(
            enabled = true,
            wakeWords = listOf(
                PanelAssistantWakeWord("okay_nabu", "Okay Nabu", listOf("en")),
                PanelAssistantWakeWord("own_word", "Own word", listOf("en", "de"), "b".repeat(64)),
            ),
            active = listOf("okay_nabu"), pipelines = mapOf("okay_nabu" to "pipeline"),
            microphone = MicrophoneStatus(MicrophonePresence.UNPROVEN, MicrophoneCheck.NO_AUDIO, "no signal"),
            central = true, missing = listOf("hey_jarvis"),
        )
        val voice = PanelAssistantVoice(scope, { configuration }, {})
        voice.open(NoConnection, SESSION, "https://ha.example", voiceRunPipeline = true, broadcastRoom = "entry")
        add("voice_configuration", voice.next(16))
        configuration = PanelAssistantVoiceConfiguration(false, emptyList(), emptyList(), emptyMap())
        voice.configurationChanged()
        add("voice_configuration, voice off", voice.next(17))
        voice.onFrame(JSONObject("""{"id":1,"type":"event","event":{"kind":"voice_verification","wake_words":{"okay_nabu":"Okay Nabu"}}}"""), 1)
        voice.begin("okay_nabu", continued = false, pipelineId = "pipeline", preRoll = ShortArray(16_000), requestedBy = voice.verification)
        add("voice_run", voice.next(18))
        voice.begin(null, continued = true)
        add("voice_run, continued", voice.next(19))
        voice.begin("okay_nabu", continued = false, claim = WakeClaim(level = 24.5f, score = 0.98f))
        add("voice_run, shared wake word", voice.next(47))
        voice.played("announcement", stopped = true)
        add("voice_played, announcement stopped", voice.next(20))
        voice.played(null)
        add("voice_played, reply", voice.next(21))
        voice.sendBroadcast(requireNotNull(voice.beginBroadcast()))
        add("broadcast_audio", voice.next(46))
    }

    private fun voiceStream(add: (String, String?) -> Unit) {
        val player = StreamPlayer()
        val stream = PanelAssistantVoiceStream(player)
        stream.open(SESSION, PanelAssistantVoiceStreamGrant("S".repeat(43), ByteArray(32), speakerReady = true))
        player.send(byteArrayOf(1, 2, 3), false)
        add("voice_stream_frame", stream.next(22))
        stream.accept(STREAM)
        val playing = scope.launch { stream.play(STREAM) }
        add("voice_stream_ready", stream.next(23))
        playing.cancel()
        add("voice_stream_stop", stream.next(24))
        player.closed()
        add("voice_stream_reset", stream.next(25))
        listOf("voice_stream_result" to {}, "voice_stream_result, silent" to { player.silent = true }, "voice_stream_result, failed" to { player.declined = true })
            .forEachIndexed { index, (name, speaker) ->
                speaker()
                stream.open(SESSION, PanelAssistantVoiceStreamGrant("S".repeat(43), ByteArray(32), playbackReceipt = true))
                val streamId = STREAM.replaceFirst('0', 'a' + index)
                stream.accept(streamId)
                scope.launch { stream.play(streamId) }
                stream.onFrame(JSONObject("""{"id":1,"type":"event","event":{"kind":"voice_stream_end","stream_id":"$streamId","outcome":"played"}}"""), 1)
                add(name, stream.next(43L + index)?.replace(streamId, STREAM))
            }
    }

    private fun requests(add: (String, String?) -> Unit) {
        var offer: JSONObject? = JSONObject().put("version", 1).put("area", JSONObject.NULL)
            .put("sources", JSONArray(listOf("binary_sensor.hall"))).put("held", JSONObject.NULL)
        var lights: JSONObject? = JSONObject(offer.toString()).put("sources", JSONArray(listOf("light.hall")))
        val requests = PanelAssistantSessionRequests({ offer }, { lights })
        requests.open(SESSION, null, null)
        add("presence", requests.next(26, SESSION))
        add("lights", requests.next(27, SESSION))
        offer = null
        lights = null
        requests.restate()
        add("presence, stopped", requests.next(28, SESSION))
        add("lights, stopped", requests.next(29, SESSION))
        val reads = mapOf(
            PanelAssistantHaReads.TIME to JSONObject(),
            PanelAssistantHaReads.PRESENCE_SOURCES to JSONObject(),
            PanelAssistantHaReads.LUX_SOURCES to JSONObject(),
            PanelAssistantHaReads.LIGHT_SOURCES to JSONObject(),
            PanelAssistantHaReads.LUX_HISTORY to JSONObject().put("entity_id", "sensor.hall_lux"),
            PanelAssistantHaReads.PRESENCE_HISTORY to JSONObject().put("entity_ids", JSONArray(listOf("binary_sensor.hall")))
                .put("start", 1_766_000_000_000L).put("end", 1_766_100_000_000L),
        )
        reads.entries.forEachIndexed { index, (kind, args) ->
            val reading = scope.launch { requests.read(kind, args, 60_000) }
            add("ha_read, $kind", requests.next(30L + index, SESSION))
            reading.cancel()
        }
        listOf("area" to "kitchen", "area, none" to null).forEachIndexed { index, (name, area) ->
            val moving = scope.launch { requests.moveArea(area, 60_000) }
            add(name, requests.next(48L + index, SESSION))
            moving.cancel()
        }

        val nanos = 5_000_000_000L
        var now = nanos
        val bluetooth = PanelAssistantBluetooth({ now })
        bluetooth.open(true)
        bluetooth.record("AA:BB:CC:DD:EE:01", -50, byteArrayOf(2, 1, 6), nanos)
        now += 2_000_000_000L
        add("report_ble", bluetooth.next(36, 0, SESSION)?.toString())
    }

    /** One device is connected, sends a value and leaves; each report is taken once the panel has it to send. */
    private fun bluetoothConnections(add: (String, String?) -> Unit) {
        var device: PanelGattEvents? = null
        val answering = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PanelGattLink::class.java)) { _, method, _ ->
            when (method.name) {
                "requestMtu" -> true.also { device!!.replied(PanelGattReply(PanelGattStep.MTU, 0, mtu = 247)) }
                "discover" -> true.also { device!!.replied(PanelGattReply(PanelGattStep.DISCOVER, 0)) }
                "services" -> JSONArray("""[{"uuid": "0000180f-0000-1000-8000-00805f9b34fb", "handle": 1, "characteristics": [
                    {"uuid": "00002a19-0000-1000-8000-00805f9b34fb", "handle": 2, "properties": 18, "descriptors": [
                    {"uuid": "00002902-0000-1000-8000-00805f9b34fb", "handle": 3},
                    {"uuid": "00002901-0000-1000-8000-00805f9b34fb", "handle": 4}]}]}]""")
                else -> null
            }
        } as PanelGattLink
        val hub = PanelGattHub({ _, events ->
            device = events
            events.replied(PanelGattReply(PanelGattStep.CONNECT, 0))
            answering
        }, { 2 })
        val session = PanelAssistantSession(5, SESSION, listOf("management"), "1", bluetoothConnections = true)
        val requests = PanelAssistantManagementRequests(
            scope, PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, bluetoothConnections = hub), session, { 0 },
        )
        requests.next(41)
        val args = JSONObject().put("conn", "0123456789abcdef").put("address", "AA:BB:CC:DD:EE:02").put("timeout_ms", 20_000)
        requests.onRequest(PanelAssistantSessionEvent.Manage("command", SESSION, PanelBleWire.CONNECT, null, 10_000, args))
        requests.next(41)
        add("command_result, Bluetooth connected", requests.next(42))
        device!!.notified(2, byteArrayOf(98))
        add("report_gatt", requests.next(43))
        device!!.lost(19)
        add("report_gatt, device gone", requests.next(44))
        requests.close()
    }

    private fun logs(add: (String, String?) -> Unit) {
        logBatch(reliable = false) { _, sent -> add("report_log", sent.toString()) }
        logBatch(reliable = true) { _, sent -> add("report_log, reliable", sent.put("stream", STREAM).toString()) }
    }

    private fun logBatch(reliable: Boolean, block: (PanelAssistantLogs, JSONObject) -> Unit) = runBlocking {
        val at = Instant.parse("2026-12-01T12:00:00Z").epochSecond
        val capture = LogCapture(scope, emptyList(), { emptyList() }, longLogcatRecords = true, lineStream = { emit ->
            listOf("[ $at.000000000  123: 456 W/Example ]", "a message", "").forEach(emit)
            awaitCancellation()
        })
        val logs = PanelAssistantLogs(
            mapOf("system" to capture), { null }, spoolDirectory = temporary.newFolder(), spoolSync = {}, writer = Runnable::run,
        )
        logs.open(mapOf("system" to 4), logs.hello().getString("stream").takeIf { reliable })
        val sent = withTimeout(5_000) {
            var frame = logs.next(37, 0, SESSION)
            while (frame == null) { logs.wake.receive(); frame = logs.next(37, 0, SESSION) }
            frame
        }
        block(logs, sent)
        logs.close()
        capture.close()
    }

    private fun wakeClip(add: (String, String?) -> Unit) {
        val clips = wakeClips()
        fun next(id: Long) = clips.next(id, 0, SESSION, PanelAssistantTransportProtocol.COMMAND_REPORT_WAKE_CLIP)
        add("report_wake_clip", next(38))
        clips.result(38, 0, true, JSONObject().put("clip", CLIP).put("upload", "/api/panel_assistant/blob/" + "t".repeat(43)), null)
        clips.uploaded(requireNotNull(clips.takeUpload()), true, 0)
        add("report_wake_clip, uploaded", next(39))
    }

    /** One detection, waiting to be sent. */
    private fun wakeClips(): WakeClips {
        val owner = HaConnectionRoutes.ownerKey(HaAuthOwner("https://ha.example", "refresh", "", ""))
        val clips = WakeClips(
            temporary.newFolder(), until = { Long.MAX_VALUE }, versionCode = 7, clock = { 1_766_000_000_000L }, sync = {},
            newId = { CLIP }, configuredOwner = { owner }, nanoTime = { 0L },
        )
        clips.consentChanged()
        clips.grant(true, owner)
        val tap = clips.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) = Unit })
        repeat(5) { tap.onFrame(PcmFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { n -> n.toShort() }, timestampNs = it * 10_000_000L)) }
        clips.finished(requireNotNull(tap.take(WakeWordActivation("okay_nabu", "Okay Nabu", 0L, 0.5f, 0.25f))), true)
        return clips
    }

    private fun filter(add: (String, String?) -> Unit) {
        val (reporter, owner) = filters()
        val begun = scope.launch { owner.begin("lovelace", "home", PanelAssistantFilterReporter.Applied()) }
        add("filter_context", owner.next(40, 0))
        begun.cancel()
        val load = observedLoad(reporter)
        add("filter_report", reporter.next(1, 0))
        reporter.onResult(JSONObject(FILTER_REPORT_ANSWER))
        // The cohort's id is random.
        val cohort = queueCohort(reporter, load, 42)
        cohort.getJSONObject("consumption").put("id", NONCE)
        add("filter_report, mounted cards", cohort.toString())
    }

    private fun filters(): Pair<PanelAssistantFilterReporter, PanelAssistantFilterLoadOwner> {
        val reporter = PanelAssistantFilterReporter()
        val owner = PanelAssistantFilterLoadOwner(reporter, { 0L }, { NONCE })
        reporter.open(SESSION)
        owner.open(SESSION)
        return reporter to owner
    }

    private fun observedLoad(reporter: PanelAssistantFilterReporter): PanelAssistantFilterReporter.Load {
        val source = PanelAssistantFilterLoadOwner.SourceIdentity(PanelAssistantFilterLoadOwner.SOURCE_VERSION, SOURCE_HASH)
        val load = requireNotNull(
            reporter.beginObservedLoad(
                "lovelace", "home", PanelAssistantFilterReporter.Applied(),
                PanelAssistantFilterReporter.QualifiedSource("context", source, NONCE, PanelAssistantFilterLoadOwner.MOUNTED_READ_POLICY),
            ),
        )
        reporter.recordCounts(load, mapOf("light.hall" to 1L), listOf("light.gone"), fromCallback = true)
        return load
    }

    private fun queueCohort(reporter: PanelAssistantFilterReporter, load: PanelAssistantFilterReporter.Load, id: Long): JSONObject {
        requireNotNull(reporter.queueCohort(load, PanelAssistantFilterLoadOwner.MountedCohort(PanelAssistantFilterLoadOwner.MOUNTED_CARD_SLOT, 1, CARD_LIBRARY, listOf("light.hall"))))
        return JSONObject(requireNotNull(reporter.next(id, 60_000)))
    }

    private class StreamPlayer : PanelAssistantVoiceStreamPeer {
        lateinit var send: (ByteArray, Boolean) -> Unit
        lateinit var closed: () -> Unit
        var received = 0
        var silent = false
        var declined = false
        override fun outputSilent(streamId: String) = silent
        override fun outputDeclined(streamId: String) = declined
        override fun clientId() = null
        override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) {
            this.closed = closed
            this.send = send
        }
        override fun receive(frame: ByteArray, text: Boolean) { received++ }
        override fun mute() = Unit
        override fun unmute() = Unit
        override fun close() = Unit
    }

    /**
     * Every `panel_assistant/` command named in the app's own transport sources.
     * Source-text reason: each sender names its own command, so no list at run time shows one that has no sample here.
     */
    private fun sourceCommands() = transportSources()
        .flatMap { file -> Regex("\"(panel_assistant/[a-z_]+)\"").findAll(file.readText()).map { it.groupValues[1] } }
        .toSortedSet()

    private fun transportSources() = TestSources.appDir("src/main/kotlin").walkTopDown()
        .filter { it.isFile && it.parentFile.endsWith("io/panelassistant/android/panelassistant") }
        .toList()

    private object NoSensors : HaAmbientTransport, HaExactEntityStreamTransport {
        override suspend fun state(baseUrl: String, accessToken: String, entityId: String): JSONObject? = null
        override suspend fun config(baseUrl: String, accessToken: String) = JSONObject()
        override suspend fun subscribe(baseUrl: String, accessToken: String, entityIds: Set<String>): HaExactEntityConnection =
            error("not connected")
    }

    private object NoConnection : PanelAssistantTransportConnection {
        override suspend fun send(text: String) = Unit
        override suspend fun sendBinary(bytes: ByteArray) = Unit
        override suspend fun receive(timeoutMs: Long): String? = null
        override suspend fun close() = Unit
    }

    private fun strings(name: String) = CONTRACT.getJSONArray(name).elements().map { it as String }

    private companion object {
        const val SHA256 = "7dc510969fe1acc293c472ab304af809d09d4bbf87de157a32b2df63d58c310c"
        const val SESSION = "session"
        val STREAM = "0123456789abcdef".repeat(2)
        val SOURCE_HASH = "c".repeat(64)
        /**
         * The card library the dashboard script vouches for; Panel Assistant accepts no other.
         * Source-text reason: the script runs in the page, and this constant is what it puts on the wire.
         */
        val CARD_LIBRARY = requireNotNull(Regex("const library = '([0-9a-f]{64})'").find(
            TestSources.appDir("src/main/assets").resolve("entity-observer-load.mjs").readText())).groupValues[1]
        val CLIP = "c".repeat(32)
        const val NONCE = "3f2b8c1e-5d47-4a90-8b6c-0e1f2a3b4c5d"
        const val FILTER_REPORT_ANSWER =
            """{"id":1,"type":"result","success":true,"result":{"accepted":2,"audit":{"status":"incomplete","reason":"evidence_only"}}}"""
        val BYTES: ByteArray = requireNotNull(ConnectionMessagesTest::class.java.getResourceAsStream("/panel-assistant-contract/connection_messages_v5.json"))
            .use { it.readBytes() }
        val CONTRACT = JSONObject(String(BYTES, Charsets.UTF_8))
        val OPEN = CONTRACT.getJSONArray("open_objects").elements().map { it as String }
    }
}

private fun JSONObject.fields(): Set<String> = keys().asSequence().toSortedSet()

private fun JSONArray.elements(): List<Any> = (0 until length()).map(::get)

/** JSON as values that compare by content. */
private fun plain(value: Any?): Any? = when (value) {
    is JSONObject -> value.fields().associateWith { plain(value.get(it)) }
    is JSONArray -> value.elements().map(::plain)
    else -> value
}
