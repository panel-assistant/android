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
class PanelAssistantTransportOwnerTest {

    @Test fun `live notification audio reaches the native owner through the granted hello`() = runTest {
        val capabilities = listOf("notifications_v2", "notification_rich_v1")
        val connection = FakeConnection(Ha.accepting(capabilities = capabilities))
        val audio = mutableListOf<Pair<String?, Boolean>>()
        val guards = mutableListOf<() -> Boolean>()
        val liveGuards = mutableListOf<() -> Boolean>()
        val visual = mutableListOf<String>()
        val audioOwners = mutableListOf<Any>()
        val retiredAudioOwners = mutableListOf<Any>()
        var muted = false
        val harness = harness(
            connection,
            notifications = PanelNotificationSink { notification, _, _ ->
                visual += notification.id
                "hardware_unavailable"
            },
            notificationAudio = PanelNotificationAudioSink { owner, url, critical, fresh, eligible ->
                assertTrue(fresh())
                assertTrue(eligible())
                if (muted) null else {
                    audio += url to critical
                    guards += { fresh() && eligible() }
                    liveGuards += eligible
                    audioOwners += owner
                    audio.size.toLong()
                }
            },
            retireNotificationAudio = { retiredAudioOwners.add(it) },
        )
        val path = "/api/tts_proxy/abcDEF0123456789_-abcd.mp3?authSig=aa.bb.cc"
        fun send(id: String, message: String?, metadata: JSONObject, token: String = "opaque-session") {
            val notification = JSONObject().put("id", id).put("prominence", "critical").putOpt("message", message)
            connection.inbound.trySend(streamEvent(JSONObject().put("kind", "notification").put("command_id", id)
                .put("session", token).put("deadline_ms", 1_000).put("notification", notification).put("audio", metadata)))
        }
        fun result(id: String) = connection.sent.map(::JSONObject).lastOrNull { it.opt("command_id") == id }
        try {
            harness.owner.replaceDemand(DEMAND.copy(notificationAudioEnabled = true))
            runCurrent()
            val hello = JSONObject(connection.sent.first())
            assertEquals(capabilities, hello.getJSONArray("capabilities").let { array ->
                (0 until array.length()).map(array::getString)
            })
            assertTrue(hello.getBoolean("notification_audio"))

            val chime = JSONObject().put("type", "chime")
            send("chime", "Laundry ready", chime)
            runCurrent()
            assertEquals("refused", result("chime")!!.getString("outcome"))
            assertEquals("hardware_unavailable", result("chime")!!.getString("code"))
            assertEquals(listOf<Pair<String?, Boolean>>(null to true), audio)
            assertEquals(listOf("chime"), visual)
            send("chime", "Laundry ready", chime)
            runCurrent()
            assertEquals(1, audio.size)
            assertEquals(1, visual.size)

            val speech = JSONObject().put("type", "speech").put("path", path)
            send("wrong-session", null, speech, "retired-session")
            runCurrent()
            assertNull(result("wrong-session"))
            val malformed = listOf(
                "https://ha.example$path", "//other.example$path", "/api/tts_proxy/../secret?authSig=aa.bb.cc",
                path.replace("authSig", "redirect"), path.substringBefore('?'), "$path&url=https://other.example", "$path#fragment",
            )
            malformed.forEachIndexed { index, invalid ->
                send("bad$index", null, JSONObject().put("type", "speech").put("path", invalid))
                runCurrent()
                assertEquals("invalid_value", result("bad$index")!!.getString("code"))
            }
            assertEquals(1, audio.size)
            assertTrue(guards.first()())

            send("speech", null, speech)
            runCurrent()
            assertEquals("applied", result("speech")!!.getString("outcome"))
            assertEquals("https://ha.example$path" to true, audio.last())
            assertEquals(listOf("chime"), visual)
            assertFalse("a deferred older receipt cannot take over", guards.first()())

            muted = true
            send("muted", null, speech)
            runCurrent()
            assertEquals("applied", result("muted")!!.getString("outcome"))
            assertEquals(listOf("chime"), visual)
            assertEquals(2, audio.size)
            assertFalse(guards.last()())
            muted = false
            send("fresh", null, speech)
            runCurrent()
            assertTrue(guards.last()())
            advanceTimeBy(1_000)
            assertFalse("the receipt deadline also fences deferred playback", guards.last()())
            assertTrue("the current session can continue speech after the deadline", liveGuards.last()())
            val shortPath = "/api/tts_proxy/generated.mp3?authSig=aa.bb.cc"
            send("last", null, JSONObject().put("type", "speech").put("path", shortPath))
            runCurrent()
            assertEquals("https://ha.example$shortPath" to true, audio.last())
            assertTrue(guards.last()())
            harness.owner.replaceDemand(null)
            assertFalse("route retirement revokes deferred playback immediately", guards.last()())
            assertFalse("route retirement also revokes active speech", liveGuards.last()())
            runCurrent()
            assertEquals(listOf(audioOwners.first()), audioOwners.distinct())
            assertEquals(listOf(audioOwners.first()), retiredAudioOwners)
        } finally {
            harness.owner.close()
            runCurrent()
        }
        assertEquals(listOf(audioOwners.first()), retiredAudioOwners)
    }

    @Test fun `a chime that expires before speaker start does not hide renderer refusal`() = runTest {
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("notifications_v2", "notification_rich_v1")))
        val speakerPrepared = CompletableDeferred<Unit>()
        var preparations = 0
        var chimesPlayed = 0
        val factory = object : AudioPlaybackRunFactory {
            override fun create(url: String): AudioPlaybackRun = error("unexpected announcement")

            override fun createNotification(url: String?, route: NotificationAudioRoute, canStart: () -> Boolean) =
                object : AudioPlaybackRun {
                    override suspend fun execute() {
                        assertNull(url)
                        preparations++
                        speakerPrepared.await()
                        if (canStart()) chimesPlayed++
                    }

                    override fun cancel() = Unit
                }
        }
        val lane = AudioPlaybackCoordinator(
            factory, StandardTestDispatcher(testScheduler), notificationRoute = { NotificationAudioRoute.MEDIA },
        )
        val harness = harness(
            connection,
            notifications = PanelNotificationSink { notification, _, _ ->
                if (notification.id == "unavailable") "hardware_unavailable" else null
            },
            notificationAudio = PanelNotificationAudioSink(lane::submitNotification),
            retireNotificationAudio = lane::cancelNotifications,
        )
        fun sendChime(id: String) {
            val notification = JSONObject().put("id", id).put("message", "Laundry ready")
            val event = JSONObject().put("kind", "notification").put("command_id", id)
                .put("session", "opaque-session").put("deadline_ms", 1_000).put("notification", notification)
                .put("audio", JSONObject().put("type", "chime"))
            connection.inbound.trySend(streamEvent(event))
            runCurrent()
        }
        fun receipt(id: String) = connection.sent.map(::JSONObject).single { it.opt("command_id") == id }
        try {
            harness.owner.replaceDemand(DEMAND.copy(notificationAudioEnabled = true))
            runCurrent()
            sendChime("unavailable")
            val refused = receipt("unavailable")
            assertEquals("the chime entered the announcement lane", 1, preparations)
            advanceTimeBy(1_000)
            speakerPrepared.complete(Unit)
            runCurrent()
            assertEquals("the expired chime never started", 0, chimesPlayed)

            sendChime("available")
            assertEquals("applied", receipt("available").getString("outcome"))
            assertEquals("the prepared speaker can play a fresh chime", 1, chimesPlayed)
            assertEquals("refused", refused.getString("outcome"))
            assertEquals("hardware_unavailable", refused.getString("code"))
        } finally {
            harness.owner.close()
            lane.close(1_000)
        }
    }

    @Test fun `hello retries without audio before dropping independent optional offers`() = runTest {
        val capabilities = listOf("notifications_v2", "notification_rich_v1")
        val accept = Ha.accepting(capabilities = capabilities)
        val connection = FakeConnection { frame, socket ->
            if (frame.getString("type") == "panel_assistant/hello" && frame.getLong("id") <= 2) {
                socket.inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "result")
                    .put("success", false).put("error", JSONObject().put("code", "invalid_format")).toString())
            } else {
                accept(frame, socket)
            }
        }
        val harness = harness(
            connection,
            logs = PanelAssistantLogs(emptyMap(), { JSONObject().put("host", "collector.lan") }),
            notifications = PanelNotificationSink { _, _, _ -> null },
            notificationAudio = PanelNotificationAudioSink { _, _, _, _, _ -> 1L },
            filterReporter = PanelAssistantFilterReporter(),
        )
        try {
            harness.owner.replaceDemand(DEMAND.copy(notificationAudioEnabled = true))
            runCurrent()
            val hellos = connection.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/hello" }
            assertEquals(listOf(1L, 2L, 3L), hellos.map { it.getLong("id") })
            val (original, audioFallback, legacyFallback) = hellos
            assertTrue(original.getBoolean("notification_audio"))
            assertEquals(1, original.getJSONObject("logs").getInt("reliable"))
            val originalCapabilities = original.getJSONArray("capabilities")
            val offered = (0 until originalCapabilities.length()).map(originalCapabilities::getString)
            assertTrue("entity_filter" in offered)
            val expected = JSONObject(original.toString()).put("id", 2)
            expected.remove("notification_audio")
            // Compared as maps: org.json orders keys by hash, so equal objects can serialise differently.
            fun fields(hello: JSONObject) = hello.keys().asSequence().sorted().map { it to hello.get(it).toString() }.toList()
            assertEquals(fields(expected), fields(audioFallback))
            assertFalse(legacyFallback.has("notification_audio"))
            assertFalse(legacyFallback.getJSONObject("logs").has("reliable"))
            assertFalse(legacyFallback.getJSONObject("logs").has("stream"))
            assertEquals(JSONArray(offered - "entity_filter").toString(), legacyFallback.getJSONArray("capabilities").toString())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            assertFalse(harness.owner.status.session!!.notificationAudio)
        } finally {
            harness.owner.close()
        }
    }

    @Test fun `panel notification settings grant and withdraw the audio hello on a new socket`() = runTest {
        val prefs = fakePreferences(mapOf("ha_url" to OWNER.url, "ha_refresh_token" to OWNER.refreshToken))
        val config = Config(prefs.instance)
        val capabilities = listOf("notifications_v2", "notification_rich_v1")
        val sockets = List(3) { FakeConnection(Ha.accepting(capabilities = capabilities)) }
        val harness = harness(
            *sockets.toTypedArray(),
            notifications = PanelNotificationSink { _, _, _ -> null },
            notificationAudio = PanelNotificationAudioSink { _, _, _, _, _ -> 1L },
            notificationAudioAllowed = { config.notificationsEnabled },
        )
        fun refreshDemand() = harness.owner.replaceDemand(config.panelAssistantTransportDemand(IDENTITY))
        val listener = serviceConfigurationListener(reconfigure = { keys ->
            if (configOwnerRefreshPlan(keys).panelAssistantTransport) refreshDemand()
        }) { error("unexpected voice restart") }
        fun savePanelNotifications(enabled: Boolean) {
            assertTrue(prefs.instance.edit().putBoolean("notifications_enabled", enabled).commit())
            listener.onSharedPreferenceChanged(prefs.instance, "notifications_enabled")
            runCurrent()
        }
        fun hello(index: Int) = sockets[index].sent.map(::JSONObject).single {
            it.opt("type") == "panel_assistant/hello"
        }
        try {
            refreshDemand()
            runCurrent()
            assertFalse("the default-disabled panel must not offer audio", hello(0).has("notification_audio"))
            assertFalse(harness.owner.status.session!!.notificationAudio)
            savePanelNotifications(true)
            assertTrue(sockets[0].closed)
            assertTrue(hello(1).getBoolean("notification_audio"))
            assertTrue(harness.owner.status.session!!.notificationAudio)
            savePanelNotifications(false)
            assertTrue(sockets[1].closed)
            assertFalse(hello(2).has("notification_audio"))
            assertFalse(harness.owner.status.session!!.notificationAudio)
            assertEquals(
                List(3) { JSONArray(capabilities).toString() },
                sockets.indices.map { hello(it).getJSONArray("capabilities").toString() },
            )
            savePanelNotifications(false)
            assertEquals("an equal effective setting keeps the socket", 3, harness.connector.connects.size)
            assertFalse(sockets[2].closed)
        } finally {
            harness.owner.close()
            runCurrent()
        }
    }

    @Test fun `a pending audio-enabled demand cannot send an offer after the setting turns off`() = runTest {
        val prefs = fakePreferences(mapOf(
            "ha_url" to OWNER.url, "ha_refresh_token" to OWNER.refreshToken, "notifications_enabled" to true,
        ))
        val config = Config(prefs.instance)
        val socket = FakeConnection(Ha.accepting(capabilities = listOf("notifications_v2", "notification_rich_v1")))
        val harness = harness(
            socket,
            notifications = PanelNotificationSink { _, _, _ -> null },
            notificationAudio = PanelNotificationAudioSink { _, _, _, _, _ -> 1L },
            notificationAudioAllowed = { config.notificationsEnabled },
        )
        try {
            harness.owner.replaceDemand(config.panelAssistantTransportDemand(IDENTITY))
            assertTrue(prefs.instance.edit().putBoolean("notifications_enabled", false).commit())
            runCurrent()
            assertFalse(JSONObject(socket.sent.first()).has("notification_audio"))
            assertFalse(harness.owner.status.session!!.notificationAudio)
        } finally {
            harness.owner.close()
            runCurrent()
        }
    }

    @Test fun `hello reports the current listener port on each connection`() =
        io.panelassistant.android.http.PaneldListenerPortTest.withDefaultPortLock { runTest {
        val first = FakeConnection(Ha.accepting())
        val second = FakeConnection(Ha.accepting())
        val harness = harness(first, second)
        val holder = java.net.ServerSocket().apply { bind(java.net.InetSocketAddress("127.0.0.1", 8888)) }
        val httpScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        var actualPort = 8888
        val listener = io.panelassistant.android.http.PaneldListener(httpScope, { 8888 }, { true }, onBound = { actualPort = it }) {}
        try {
            listener.start {}
            assertTrue(actualPort in 1024..32767 && actualPort != 8888)
            harness.owner.replaceDemand(DEMAND.copy(identity = IDENTITY.copy(httpPort = actualPort)))
            runCurrent()
            assertEquals(actualPort, first.sent.map(::JSONObject).single {
                it.getString("type") == "panel_assistant/hello"
            }.optInt("http_port", -1))
            harness.owner.replaceDemand(DEMAND.copy(identity = IDENTITY.copy(httpPort = 14727)))
            runCurrent()
            assertEquals(14727, second.sent.map(::JSONObject).single {
                it.getString("type") == "panel_assistant/hello"
            }.optInt("http_port", -1))
        } finally {
            harness.owner.close()
            listener.stop()
            httpScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            holder.close()
        }
    } }

    @Test fun `entity estimate follows the accepted current account and disappears immediately on replacement`() = runTest {
        val connection = FakeConnection(Ha.accepting(expectedEntityCount = 2_500))
        val harness = harness(connection)
        try {
            assertNull(harness.owner.expectedEntityCount(OWNER))
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(2_500, harness.owner.expectedEntityCount(OWNER))
            assertNull(harness.owner.expectedEntityCount(OWNER.copy(refreshToken = "other-account")))
            harness.owner.replaceDemand(DEMAND.copy(credential = OWNER.copy(refreshToken = "other-account")))
            assertNull(harness.owner.expectedEntityCount(OWNER))
        } finally { harness.owner.close() }
    }

    @Test fun `on-panel settings explain missing Home Assistant facts from Panel Assistant 1_0`() {
        val versionAndFacts = listOf(
            "1.0.3" to null,
            "1.0.4" to null,
            "1.1.0-rc1" to null,
            "1.1.0" to JSONObject().put("area", JSONObject.NULL),
        )
        val connections = versionAndFacts.map { (version, facts) ->
            FakeConnection(Ha.accepting(integrationVersion = version, haFacts = facts))
        }
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableConfigurePage()
            testApplication {
                application { fixture.mount(this) }
                suspend fun showsUpdate(): Boolean {
                    val page = client.get("/configure?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                    assertEquals(HttpStatusCode.OK, page.status)
                    return page.bodyAsText().contains(
                        """<b class="notice-title">Update Panel Assistant in Home Assistant</b> """ +
                            """<span class="notice-detail">Update the integration to 1.1 or later to use spoken announcements, """ +
                            """your panel’s area, presence-based Auto sleep, and light sensor history.</span>"""
                    )
                }
                runTest {
                    val harness = harness(*connections.toTypedArray())
                    fixture.usePanelAssistantTransport(harness.owner)
                    try {
                        val observed = mutableListOf(showsUpdate())
                        for (index in connections.indices) {
                            harness.owner.replaceDemand(DEMAND.copy(routeEpoch = index.toLong()))
                            runCurrent()
                            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
                            observed += showsUpdate()
                        }
                        harness.owner.replaceDemand(null)
                        observed += showsUpdate()
                        assertEquals(listOf(false, true, true, false, false, false), observed)
                    } finally {
                        harness.owner.close()
                    }
                }
            }
        }
    }

    @Test fun `legacy embedded Profile page offers central guidance without local controls`() {
        // The hello's managed_profiles grant decides, whatever the integration's version name says.
        val grants = listOf(
            Triple("1.0.4", null, false),
            Triple("1.1.0-preview1", JSONObject().put("version", 1), true),
            Triple("1.1.0-rc1", null, false),
            Triple("1.1.0", JSONObject().put("version", 2), false),
            Triple("1.0.4", JSONObject().put("version", 1), true),
        )
        val versions = grants.map { (version, _, central) -> version to central }
        val connections = grants.map { (version, grant, _) ->
            FakeConnection(
                Ha.accepting(capabilities = listOf("management"), integrationVersion = version, managedProfiles = grant),
            )
        }
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            val management = PanelAssistantManagement.of({ error("no snapshot") }, { _, _ -> null }, door = { fixture.door })
            fun guidance(html: String): String? = Regex("""<p id="profile-management">(.*?)</p>""")
                .find(html)?.groupValues?.get(1)
            val update = "Update the Panel Assistant integration in Home Assistant to manage profiles."
            val central = "Manage profiles in Panel Assistant: choose All panels, then Profiles."
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                runTest {
                    val harness = harness(*connections.toTypedArray(), management = management)
                    fixture.usePanelAssistantTransport(harness.owner)
                    try {
                        for ((index, connection) in connections.withIndex()) {
                            val (version, usesCentralProfiles) = versions[index]
                            val text = if (usesCentralProfiles) central else update
                            harness.owner.replaceDemand(DEMAND.copy(routeEpoch = index.toLong()))
                            runCurrent()
                            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)

                            val requestId = "profile-page"
                            val reply = CompletableDeferred<JSONObject>()
                            connection.onSend = { frame ->
                                if (frame.optString("command_id") == requestId) reply.complete(frame)
                            }
                            val args = JSONObject().put("embed", "v=1;theme=dark;hide=api").put("lang", "en")
                            val request = JSONObject(Ha.manage(requestId, "page.profiles", args = args))
                            request.getJSONObject("event").put(
                                "origin", JSONObject().put("user", "0123456789abcdef0123456789abcdef").put("connection", "profile-sidebar"),
                            )
                            connection.inbound.send(request.toString())
                            val response = withContext(Dispatchers.Default) { withTimeout(10_000) { reply.await() } }
                            assertEquals(response.toString(), "applied", response.getString("outcome"))
                            val embedded = response.getString("result")
                            assertTrue(Regex("<body[^>]*data-ui-relay").containsMatchIn(embedded))
                            assertEquals(version, text, guidance(embedded))
                            assertFalse(embedded.contains("class=\"nav\""))
                            assertFalse(embedded.contains("assets/profiles.js"))
                            for (control in listOf("profile-auto", "profile-rollback", "profile-export", "profile-modal")) {
                                assertFalse(embedded.contains("id=\"$control\""))
                            }
                        }
                    } finally { harness.owner.close() }
                }
            }
        }
    }

    @Test fun `native notices replay hello then live phases and fence retired generation teardown`() = runTest {
        fun notice(phase: String) = JSONObject().put("phase", phase).put("reason", "restart")
            .put("elapsed_ms", 0).put("expected_ms", JSONObject.NULL)
        val first = FakeConnection(Ha.accepting(lifecycle = notice("starting")))
        val second = FakeConnection(Ha.accepting(lifecycle = notice("ready")))
        val observations = mutableListOf<String>()
        val harness = harness(first, second,
            onLifecycleNotice = { observations += it.phase.name },
            onLifecycleDisconnected = { observations += "disconnected" },
            onLifecycleRetired = { observations += "retired" })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(listOf("retired", "STARTING"), observations)
            first.inbound.send(JSONObject().put("type", "event").put("id", 1)
                .put("event", notice("shutting_down").put("kind", "lifecycle")).toString())
            runCurrent()
            assertEquals("SHUTTING_DOWN", observations.last())
            harness.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            assertEquals(listOf("retired", "STARTING", "SHUTTING_DOWN", "READY"), observations)
            second.inbound.close(IOException("lost"))
            runCurrent()
            assertEquals("disconnected", observations.last())
            harness.owner.close()
            runCurrent()
            assertEquals("retired", observations.last())
        } finally { harness.owner.close() }
    }

    @Test fun `PA session alone drives shutdown startup and readiness on the lifecycle runtime`() = runTest {
        fun notice(phase: String) = JSONObject().put("phase", phase).put("reason", "restart")
            .put("elapsed_ms", 2_000).put("expected_ms", 60_000)
        val first = FakeConnection(Ha.accepting(lifecycle = notice("shutting_down")))
        val second = FakeConnection(Ha.accepting(lifecycle = notice("starting")))
        val coordinator = HaLifecycleCoordinator(nowMs = { testScheduler.currentTime })
        HaLifecycleRuntime.install(coordinator)
        val harness = harness(first, second,
            onLifecycleNotice = coordinator::onNativeNotice,
            onLifecycleAuthenticated = coordinator::onNativeAuthenticated,
            onLifecycleDisconnected = coordinator::onNativeDisconnected,
            onLifecycleRetired = coordinator::onNativeRetired)
        try {
            harness.owner.replaceDemand(DEMAND)
            HaLifecycleRuntime.setNativeWatching(coordinator, true)
            runCurrent()
            assertEquals(HaLifecycleState.SHUTTING_DOWN, HaLifecycleRuntime.snapshot()?.state)
            assertEquals(60_000L, HaLifecycleRuntime.snapshot()?.expectedMs)
            first.inbound.close(IOException("Core stopped"))
            runCurrent()
            assertEquals(HaLifecycleState.SHUTTING_DOWN, HaLifecycleRuntime.snapshot()?.state)
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(HaLifecycleState.STARTING, HaLifecycleRuntime.snapshot()?.state)
            coordinator.onNativeAuthenticated()
            assertEquals("authentication cannot clear reported startup", HaLifecycleState.STARTING,
                HaLifecycleRuntime.snapshot()?.state)
            second.inbound.send(JSONObject().put("type", "event").put("id", 1)
                .put("event", notice("ready").put("kind", "lifecycle")).toString())
            runCurrent()
            assertEquals(HaLifecycleState.BACK_ONLINE, HaLifecycleRuntime.snapshot()?.state)
            advanceTimeBy(8_000L)
            runCurrent()
            assertEquals(HaLifecycleState.NORMAL, HaLifecycleRuntime.snapshot()?.state)
        } finally {
            harness.owner.close()
            HaLifecycleRuntime.uninstall(coordinator)
        }
    }

    @Test fun `restart notice survives a re-chosen route and is retired by another Home Assistant`() = runTest {
        val shuttingDown = JSONObject().put("phase", "shutting_down").put("reason", "restart")
            .put("elapsed_ms", 0).put("expected_ms", 60_000)
        val coordinator = HaLifecycleCoordinator(nowMs = { testScheduler.currentTime })
        val harness = harness(
            FakeConnection(Ha.accepting(lifecycle = shuttingDown)),
            FakeConnection(Ha.accepting()),
            FakeConnection(Ha.accepting()),
            onLifecycleNotice = coordinator::onNativeNotice,
            onLifecycleAuthenticated = coordinator::onNativeAuthenticated,
            onLifecycleDisconnected = coordinator::onNativeDisconnected,
            onLifecycleRetired = coordinator::onNativeRetired)
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(HaLifecycleState.SHUTTING_DOWN, coordinator.snapshot().state)
            harness.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            assertEquals(HaLifecycleState.SHUTTING_DOWN, coordinator.snapshot().state)
            harness.owner.replaceDemand(DEMAND.copy(credential = OWNER.copy(url = "https://other-ha.example"), routeEpoch = 2))
            runCurrent()
            assertEquals(HaLifecycleState.NORMAL, coordinator.snapshot().state)
        } finally { harness.owner.close() }
    }

    @Test fun `legacy hello authentication clears connection loss without synthetic ready notice`() = runTest {
        val observations = mutableListOf<String>()
        val connection = FakeConnection(Ha.accepting())
        val harness = harness(IOException("offline"), connection,
            onLifecycleAuthenticated = { observations += "authenticated" },
            onLifecycleNotice = { observations += "notice" },
            onLifecycleDisconnected = { observations += "disconnected" })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(listOf("disconnected"), observations)
            advanceTimeBy(1000)
            runCurrent()
            assertEquals(listOf("disconnected", "authenticated"), observations)
        } finally { harness.owner.close() }
    }

    @Test fun `native cold connection failure reports loss without inventing lifecycle evidence`() = runTest {
        var lost = 0
        val notices = mutableListOf<io.panelassistant.android.sensors.HaLifecycleNotice>()
        val harness = harness(IOException("offline"), onLifecycleNotice = { notices += it },
            onLifecycleDisconnected = { lost++ })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(1, lost)
            assertTrue(notices.isEmpty())
        } finally { harness.owner.close() }
    }

    @Test fun `enrollment refusals prove authentication without claiming Home Assistant is offline`() = runTest {
        for (code in listOf("unknown_panel", "panel_user_mismatch")) {
            val tracker = HaLifecycle()
            tracker.onDisconnected(testScheduler.currentTime)
            val harness = harness(repeating = { FakeConnection(Ha.refusing(code)) },
                onLifecycleAuthenticated = { tracker.onAuthenticatedRunning(testScheduler.currentTime) },
                onLifecycleDisconnected = { tracker.onDisconnected(testScheduler.currentTime) })
            try {
                harness.owner.replaceDemand(DEMAND)
                runCurrent()
                advanceTimeBy(15_000L)
                runCurrent()
                assertEquals(code, harness.owner.status.refusal)
                assertEquals(HaLifecycleState.NORMAL, tracker.snapshot(testScheduler.currentTime).state)
            } finally { harness.owner.close(); runCurrent() }
        }
    }

    @Test fun `enrollment refusal cannot retire a native reported startup`() = runTest {
        val tracker = HaLifecycle()
        tracker.onNativeNotice(HaLifecycleNotice(HaLifecyclePhase.STARTING, HaLifecycleReason.RESTART, 0L, null), 0L)
        val harness = harness(FakeConnection(Ha.refusing("unknown_panel")),
            onLifecycleAuthenticated = { tracker.onAuthenticatedRunning(testScheduler.currentTime) },
            onLifecycleDisconnected = { tracker.onDisconnected(testScheduler.currentTime) })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(HaLifecycleState.STARTING, tracker.snapshot(testScheduler.currentTime).state)
        } finally { harness.owner.close() }
    }


    @Test fun `route epoch change reopens native connection without replacing credential`() = runTest {
        val first = FakeConnection(Ha.accepting())
        val second = FakeConnection(Ha.accepting())
        val harness = harness(first, second)
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            harness.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            assertTrue(first.closed)
            assertFalse(second.closed)
            assertEquals(listOf("https://ha.example" to "token", "https://ha.example" to "token"), harness.connector.connects)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        } finally { harness.owner.close() }
    }

    @Test fun replacingDemandImmediatelyRevokesPolicyWhileOldSocketTeardownBlocksItsSuccessor() = runTest {
        val oldPolicy = PanelAssistantUpdatePolicy(5, 5, false)
        val newPolicy = oldPolicy.copy(prerelease = true)
        val release = CompletableDeferred<Unit>()
        val first = FakeConnection(Ha.accepting(updatePolicy = oldPolicy)).apply { holdReadAfterCancel = release }
        val second = FakeConnection(Ha.accepting(updatePolicy = newPolicy))
        val harness = harness(first, second)
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(oldPolicy, harness.owner.status.liveUpdatePolicy())

            harness.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            assertNull("replacement revokes the retired hello before coroutine scheduling", harness.owner.status.liveUpdatePolicy())
            assertNull(harness.owner.status.session)
            runCurrent()
            assertFalse(first.closed)
            assertEquals(1, harness.connector.connects.size)
            assertNull("retired socket teardown is not live update authority", harness.owner.status.liveUpdatePolicy())

            release.complete(Unit)
            runCurrent()
            assertTrue(first.closed)
            assertEquals(2, harness.connector.connects.size)
            assertEquals(newPolicy, harness.owner.status.liveUpdatePolicy())
        } finally {
            release.complete(Unit)
            harness.owner.close()
            runCurrent()
        }
    }

    @Test fun socketFailureRevokesUpdatePolicyBeforeBlockedSocketCleanupAndRetry() = runTest {
        val policy = PanelAssistantUpdatePolicy(5, 5, true)
        val release = CompletableDeferred<Unit>()
        val first = FakeConnection(Ha.accepting(updatePolicy = policy)).apply { holdClose = release }
        val second = FakeConnection(Ha.accepting(updatePolicy = policy))
        val harness = harness(first, second)
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(policy, harness.owner.status.liveUpdatePolicy())

            first.inbound.close(IOException("socket lost"))
            runCurrent()
            assertTrue(first.closeStarted)
            assertFalse(first.closed)
            assertEquals(1, harness.connector.connects.size)
            assertNull("known socket failure revokes policy before cleanup returns", harness.owner.status.liveUpdatePolicy())
            assertNull(harness.owner.status.session)

            release.complete(Unit)
            runCurrent()
            assertTrue(first.closed)
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(2, harness.connector.connects.size)
            assertEquals(policy, harness.owner.status.liveUpdatePolicy())
        } finally {
            release.complete(Unit)
            harness.owner.close()
            runCurrent()
        }
    }

    @Test fun `hello losing connection ownership cannot publish connected`() = runTest {
        val connection = FakeConnection(Ha.accepting())
        var connected = 0
        val harness = harness(connection, onConnection = { _, _ -> false }, onConnected = { connected++ })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertTrue(connection.closed)
            assertEquals(0, connected)
            assertFalse(harness.owner.status.phase == PanelAssistantTransportPhase.CONNECTED)
        } finally { harness.owner.close() }
    }

    @Test fun `the accepted session carries the address its socket connected to into the binding`() = runTest {
        val connection = FakeConnection(Ha.accepting()).apply { peer = java.net.InetAddress.getByName("192.0.2.5") }
        val bound = mutableListOf<java.net.InetAddress?>()
        val harness = harness(connection, onConnection = { _, accepted -> bound += accepted.connectedPeer; true })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(listOf<java.net.InetAddress?>(java.net.InetAddress.getByName("192.0.2.5")), bound)
        } finally { harness.owner.close() }
    }

    @Test fun `preferred route only retires a working session after check succeeds at ping cadence`() = runTest {
        val connection = FakeConnection(Ha.accepting())
        var preferredReady = false
        var checks = 0
        val harness = harness(connection, checkPreferred = { checks++; preferredReady })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(0, checks)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, checks)
            assertFalse(connection.closed)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            assertEquals(1, connection.sent.map(::JSONObject).count { it.optString("type") == "ping" })
            preferredReady = true
            advanceTimeBy(30_000)
            runCurrent()
            assertEquals(2, checks)
            assertTrue(connection.closed)
            assertEquals(1, connection.sent.map(::JSONObject).count { it.optString("type") == "ping" })
        } finally { harness.owner.close() }
    }

    @Test fun `native activation waits for predecessor teardown and successful core startup`() = runTest {
        val harness = harness(FakeConnection(Ha.accepting()), FakeConnection(Ha.accepting()))
        val barrier = ServiceRestartBarrier()
        val predecessor = barrier.enter()
        val successor = barrier.enter()
        val waiting = CountDownLatch(1)
        val coreStarts = AtomicInteger()
        val runtime = ServiceRuntimeOwner(Unit, "native-startup-fence-test")
        try {
            val started = runtime.start(
                block = {
                    waiting.countDown()
                    successor.awaitPredecessor()
                    coreStarts.incrementAndGet()
                },
                complete = { harness.owner.replaceDemand(DEMAND) },
            )
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            runCurrent()
            assertEquals(0, coreStarts.get())
            assertEquals(emptyList<Pair<String, String>>(), harness.connector.connects)

            predecessor.completeTeardown()
            assertTrue(started.get(2, TimeUnit.SECONDS))
            runCurrent()
            assertEquals(1, coreStarts.get())
            assertEquals(listOf("https://ha.example" to "token"), harness.connector.connects)

            assertTrue(runtime.runIfRunning { harness.owner.replaceDemand(null) })
            runCurrent()
            assertEquals(PanelAssistantTransportPhase.STOPPED, harness.owner.status.phase)
            assertFalse(runtime.start(
                block = { coreStarts.incrementAndGet() },
                complete = { harness.owner.replaceDemand(DEMAND) },
            ).get(2, TimeUnit.SECONDS))
            runCurrent()
            assertEquals(1, coreStarts.get())
            assertEquals(1, harness.connector.connects.size)
            assertTrue(runtime.runIfRunning { harness.owner.replaceDemand(DEMAND) })
            runCurrent()
            assertEquals(2, harness.connector.connects.size)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        } finally {
            predecessor.completeTeardown()
            runtime.shutdown(2_000L) { harness.owner.close() }
            successor.completeTeardown()
        }
    }

    @Test fun `stopping a successor behind its predecessor prevents native activation and refresh`() = runTest {
        val harness = harness(FakeConnection(Ha.accepting()))
        val barrier = ServiceRestartBarrier()
        val predecessor = barrier.enter()
        val successor = barrier.enter()
        val waiting = CountDownLatch(1)
        val coreStarts = AtomicInteger()
        val runtime = ServiceRuntimeOwner(Unit, "native-stopped-startup-test")
        try {
            val started = runtime.start(
                block = {
                    waiting.countDown()
                    successor.awaitPredecessor()
                    coreStarts.incrementAndGet()
                },
                complete = { harness.owner.replaceDemand(DEMAND) },
            )
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            runtime.closeAdmission()
            predecessor.completeTeardown()
            assertTrue(started.get(2, TimeUnit.SECONDS))
            assertEquals(1, coreStarts.get())
            assertFalse(runtime.runIfRunning { harness.owner.replaceDemand(DEMAND) })
            runCurrent()
            assertEquals(emptyList<Pair<String, String>>(), harness.connector.connects)
        } finally {
            predecessor.completeTeardown()
            runtime.shutdown(2_000L) { harness.owner.close() }
            successor.completeTeardown()
        }
    }

    @Test fun `failed core startup cannot activate or refresh native transport`() = runTest {
        val harness = harness(FakeConnection(Ha.accepting()))
        val coreStarts = AtomicInteger()
        val runtime = ServiceRuntimeOwner(Unit, "native-failed-startup-test")
        try {
            assertFalse(runtime.start(
                block = {
                    coreStarts.incrementAndGet()
                    error("core listener failed")
                },
                complete = { harness.owner.replaceDemand(DEMAND) },
            ).get(2, TimeUnit.SECONDS))
            assertEquals(1, coreStarts.get())
            assertFalse(runtime.runIfRunning { harness.owner.replaceDemand(DEMAND) })
            runCurrent()
            assertEquals(emptyList<Pair<String, String>>(), harness.connector.connects)
        } finally {
            runtime.shutdown(2_000L) { harness.owner.close() }
        }
    }

    @Test fun `an accepted hello carries the panel identity and learns the integration version`() = runTest {
        val connection = FakeConnection(Ha.accepting())
        val harness = harness(connection)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val status = harness.owner.status
        assertEquals(PanelAssistantTransportPhase.CONNECTED, status.phase)
        assertEquals("0.3.0", status.session?.integrationVersion)
        assertEquals(listOf("https://ha.example" to "token"), harness.connector.connects)

        val hello = JSONObject(connection.sent.single())
        assertEquals("panel_assistant/hello", hello.getString("type"))
        assertEquals(1, hello.getInt("id"))
        assertEquals(IDENTITY.did, hello.getString("did"))
        assertEquals("0.9.8-rc1", hello.getJSONObject("app").getString("version"))
        assertEquals(790, hello.getJSONObject("app").getInt("version_code"))
        assertEquals(emptyList<String>(), hello.getJSONArray("capabilities").let { (0 until it.length()).map(it::getString) })
        assertEquals(0, hello.getJSONArray("channels").length())
        harness.owner.close()
    }

    @Test fun `reconnect reports current interface addresses without replacing demand`() = runTest {
        val first = FakeConnection(Ha.accepting())
        val second = FakeConnection(Ha.accepting())
        var current = listOf("192.0.2.10", "2001:db8::10", "198.51.100.10")
        val harness = harness(first, second, addresses = { current })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(current, JSONObject(first.sent.single()).getJSONArray("addresses").let {
                (0 until it.length()).map(it::getString)
            })
            current = listOf("192.0.2.11", "2001:db8::11")
            first.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            assertEquals(current, JSONObject(second.sent.single()).getJSONArray("addresses").let {
                (0 until it.length()).map(it::getString)
            })
        } finally {
            harness.owner.close()
        }
    }

    @Test fun `interface collection failure does not prevent hello acceptance`() = runTest {
        val connection = FakeConnection(Ha.accepting())
        val harness = harness(connection, addresses = { throw IOException("interfaces unavailable") })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            assertFalse(JSONObject(connection.sent.single()).has("addresses"))
        } finally {
            harness.owner.close()
        }
    }

    @Test fun `a granted session hands the report to Panel Assistant and answers its reference`() = runTest {
        val connection = FakeConnection(Ha.accepting(grantSupportReport = true))
        val harness = harness(connection)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        val hello = connection.sent.map(::JSONObject).first { it.optString("type") == "panel_assistant/hello" }
        assertEquals(1, hello.getJSONObject("support_report").getInt("version"))
        val answer = requireNotNull(harness.owner.sendSupportReport("# Panel Assistant support report\n\nbody"))
        runCurrent()
        assertEquals("PA-482913", answer.await())
        val sent = connection.sent.map(::JSONObject).single { it.optString("type") == "panel_assistant/send_support_report" }
        assertEquals("opaque-session", sent.getString("session"))
        assertEquals("# Panel Assistant support report\n\nbody", sent.getString("report"))
        harness.owner.close()
    }

    @Test fun `a session that did not grant reports leaves the panel to upload it itself`() = runTest {
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val harness = harness(connection)
        assertNull(harness.owner.sendSupportReport("report"))
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertNull(harness.owner.sendSupportReport("report"))
        runCurrent()
        assertTrue(connection.sent.none { JSONObject(it).optString("type") == "panel_assistant/send_support_report" })
        harness.owner.close()
    }

    @Test fun `a report Panel Assistant could not send, or a session that ends first, answers no reference`() = runTest {
        val refused = FakeConnection(Ha.accepting(grantSupportReport = true, supportReport = null))
        val first = harness(refused)
        first.owner.replaceDemand(DEMAND)
        runCurrent()
        val failed = requireNotNull(first.owner.sendSupportReport("report"))
        runCurrent()
        assertNull(failed.await())
        first.owner.close()

        val held = FakeConnection(Ha.accepting(grantSupportReport = true, supportReport = Ha.HOLD))
        val second = harness(held)
        second.owner.replaceDemand(DEMAND)
        runCurrent()
        val pending = requireNotNull(second.owner.sendSupportReport("report"))
        runCurrent()
        assertTrue(held.sent.any { JSONObject(it).optString("type") == "panel_assistant/send_support_report" })
        assertFalse(pending.isCompleted)
        second.owner.replaceDemand(null)
        runCurrent()
        assertNull(pending.await())
        second.owner.close()
    }

    @Test fun `a report the session that granted it never sent fails rather than reaching a replacement session`() = runTest {
        val first = FakeConnection(Ha.accepting(grantSupportReport = true))
        val second = FakeConnection(Ha.accepting(grantSupportReport = true))
        val harness = harness(first, second)
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            val answer = requireNotNull(harness.owner.sendSupportReport("report"))
            harness.owner.replaceDemand(DEMAND.copy(routeEpoch = 1))
            runCurrent()
            assertTrue(first.closed)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            assertNull(answer.await())
            assertTrue((first.sent + second.sent).none { JSONObject(it).optString("type") == "panel_assistant/send_support_report" })
        } finally { harness.owner.close() }
    }

    @Test fun `a report the caller stopped waiting for is never sent`() = runTest {
        val connection = FakeConnection(Ha.accepting(grantSupportReport = true))
        val harness = harness(connection)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        requireNotNull(harness.owner.sendSupportReport("report")).complete(null)
        runCurrent()
        assertTrue(connection.sent.none { JSONObject(it).optString("type") == "panel_assistant/send_support_report" })
        harness.owner.close()
    }

    @Test fun `a deliberate restart reaches the peer and health expires if the panel stays down`() = runTest {
        val connection = FakeConnection(Ha.accepting())
        var now = 0L
        val harness = harness(connection, clock = { now })
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        val delivered = harness.owner.announceRestart("app", "settings", 30_000L)
        now = 1_000L // Delivery delay must not buy another second of Restarting.
        runCurrent()
        assertTrue(delivered.await())
        val notice = connection.sent.map(::JSONObject).single { it.optString("type") == "panel_assistant/restart_notice" }
        assertEquals("opaque-session", notice.getString("session"))
        assertEquals("app", notice.getString("scope"))
        assertEquals("settings", notice.getString("reason"))
        assertEquals(29_000L, notice.getLong("expected_back_ms"))
        assertEquals(" pa_restarting=app,settings,29000", harness.owner.restartHealthToken())
        now = 30_001L
        assertEquals("", harness.owner.restartHealthToken())
        harness.owner.close()
    }

    @Test fun `without a live session the HTTP health fact still carries the bounded notice`() = runTest {
        val harness = harness()
        assertFalse(harness.owner.announceRestart("app", "recovery", 30_000L).await())
        assertEquals(" pa_restarting=app,recovery,30000", harness.owner.restartHealthToken())
        assertEquals(emptyList<Pair<String, String>>(), harness.connector.connects)
        advanceTimeBy(30_001L)
        assertEquals("", harness.owner.restartHealthToken())
        harness.owner.close()
    }

    @Test fun `a closed session reconnects on the first backoff step because acceptance reset the counter`() = runTest {
        val first = FakeConnection(Ha.accepting())
        val harness = harness(IOException("down"), IOException("down"), IOException("down"), first, FakeConnection(Ha.accepting()))
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(1_000L + 2_000L + 4_000L + 1L)
        runCurrent()
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)

        val closedAt = testScheduler.currentTime
        first.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        runCurrent()
        assertEquals(PanelAssistantTransportPhase.WAITING, harness.owner.status.phase)
        assertEquals(1, harness.owner.status.attempt)
        assertTrue(first.closed)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(closedAt + 1_000L, harness.connector.times.last())
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun `transport failures back off exponentially to the cap and never park`() = runTest {
        val harness = harness()
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(40L * 60_000L)
        runCurrent()

        val gaps = harness.connector.times.zipWithNext { a, b -> b - a }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), gaps.take(8))
        assertTrue("still retrying after ${gaps.size} gaps", gaps.size > 40)
        assertTrue(gaps.all { it <= 60_000L })
        assertFalse(harness.owner.status.slowRetry)
        harness.owner.close()
    }

    @Test fun `unknown_command stays on backoff inside the warm-up window and then slows`() = runTest {
        val harness = harness(repeating = { FakeConnection(Ha.refusing("unknown_command")) })
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(9L * 60_000L)
        runCurrent()
        assertFalse(harness.owner.status.slowRetry)

        advanceTimeBy(30L * 60_000L)
        runCurrent()
        val status = harness.owner.status
        assertTrue(status.slowRetry)
        assertEquals("unknown_command", status.refusal)
        val gaps = harness.connector.times.zipWithNext { a, b -> b - a }
        assertEquals(15L * 60_000L, gaps.last())
        harness.owner.close()
    }

    @Test fun `losing a session reopens the warm-up window so an entry reload does not slow the panel`() = runTest {
        val accepted = FakeConnection(Ha.accepting())
        val harness = harness(accepted, repeating = { FakeConnection(Ha.refusing("unknown_command")) })
        harness.owner.replaceDemand(DEMAND)
        // Well outside the window opened when demand started.
        advanceTimeBy(20L * 60_000L)
        runCurrent()
        accepted.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        runCurrent()

        advanceTimeBy(5L * 60_000L)
        runCurrent()
        assertEquals("unknown_command", harness.owner.status.refusal)
        assertFalse(harness.owner.status.slowRetry)
        harness.owner.close()
    }

    @Test fun `a Core restart that just drops the socket also reopens the warm-up window`() = runTest {
        val accepted = FakeConnection(Ha.accepting())
        val harness = harness(accepted, repeating = { FakeConnection(Ha.refusing("unknown_command")) })
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(20L * 60_000L)
        runCurrent()
        // No session_closed event: Core closes the socket and the next receive fails.
        accepted.inbound.close()
        runCurrent()

        advanceTimeBy(5L * 60_000L)
        runCurrent()
        assertEquals("unknown_command", harness.owner.status.refusal)
        assertFalse(harness.owner.status.slowRetry)
        harness.owner.close()
    }

    @Test fun `a superseded session waits on the slow schedule instead of taking the session back`() = runTest {
        val first = FakeConnection(Ha.accepting())
        val harness = harness(first, FakeConnection(Ha.accepting()))
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        first.inbound.trySend(Ha.sessionClosed("superseded"))
        runCurrent()

        assertTrue(harness.owner.status.slowRetry)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_SESSION_SUPERSEDED, harness.owner.status.refusal)
        advanceTimeBy(10L * 60_000L)
        runCurrent()
        assertEquals(1, harness.connector.times.size)
        harness.owner.close()
    }

    @Test fun `a CancellationException from a closing socket is a lost socket, not the end of the owner`() = runTest {
        val closing = FakeConnection { _, _ -> throw java.util.concurrent.CancellationException("socket closed") }
        val harness = harness(closing, FakeConnection(Ha.accepting()))
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertEquals(PanelAssistantTransportPhase.WAITING, harness.owner.status.phase)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_TRANSPORT, harness.owner.status.refusal)

        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, harness.connector.times.size)
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun `a rejected credential waits slowly and a credential that moved retries on backoff`() = runTest {
        val rejected = harness()
        rejected.session = { HaApiSession("https://ha.example", null, rejected = true) }
        rejected.owner.replaceDemand(DEMAND)
        runCurrent()
        assertTrue(rejected.owner.status.slowRetry)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_CREDENTIAL_REJECTED, rejected.owner.status.refusal)
        assertEquals(0, rejected.connector.times.size)
        rejected.owner.close()

        val moved = harness()
        moved.session = { HaApiSession("https://ha.example", "token", owner = OWNER.copy(refreshToken = "newer")) }
        moved.owner.replaceDemand(DEMAND)
        runCurrent()
        assertFalse(moved.owner.status.slowRetry)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_CREDENTIAL_UNAVAILABLE, moved.owner.status.refusal)
        assertEquals(0, moved.connector.times.size)
        moved.owner.close()
    }

    @Test fun `a held credential without a route to Home Assistant reports a network refusal on the fast schedule`() = runTest {
        val unreachable = harness()
        unreachable.session = {
            HaApiSession(
                "https://ha.example", null,
                transientDetail = "Home Assistant connection unavailable",
                transientEvidence = HaTransportEvidence.UNKNOWN,
            )
        }
        unreachable.owner.replaceDemand(DEMAND)
        runCurrent()
        assertFalse(unreachable.owner.status.slowRetry)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_ROUTE_UNAVAILABLE, unreachable.owner.status.refusal)
        assertEquals(0, unreachable.connector.times.size)
        unreachable.owner.close()

        val missing = harness()
        missing.session = { HaApiSession("https://ha.example", null) }
        missing.owner.replaceDemand(DEMAND)
        runCurrent()
        assertFalse(missing.owner.status.slowRetry)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_CREDENTIAL_UNAVAILABLE, missing.owner.status.refusal)
        missing.owner.close()
    }

    @Test fun `a panel connects within seconds after prolonged identity or account confirmation`() = runTest {
        for (code in listOf("unknown_panel", "panel_user_mismatch")) {
            var confirmed = false
            val startedAt = testScheduler.currentTime
            val harness = harness(repeating = {
                FakeConnection(if (confirmed) Ha.accepting() else Ha.refusing(code))
            })
            harness.owner.replaceDemand(DEMAND)
            advanceTimeBy(20L * 60_000L)
            runCurrent()
            assertEquals(code, harness.owner.status.refusal)
            assertFalse(code, harness.owner.status.slowRetry)
            assertEquals((0L..240L).map { startedAt + it * 5_000L }, harness.connector.times)
            confirmed = true
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(startedAt + 20L * 60_000L + 5_000L, harness.connector.times.last())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            harness.owner.close()
        }
    }

    @Test fun `a rejected token gets one forced refresh and then the slow schedule`() = runTest {
        val route = HaConnectionRoute(OWNER, OWNER.url, 0L)
        val failed = mutableListOf<HaConnectionRoute>()
        val harness = harness(
            repeatingFailure = { HaAuthenticationException("rejected") },
            onTransportFailure = { failed += it },
        )
        harness.session = { HaApiSession(route.url, "token", owner = OWNER, route = route) }
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(listOf(false, true), harness.forces)
        assertTrue(harness.owner.status.slowRetry)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_AUTH_INVALID, harness.owner.status.refusal)
        advanceTimeBy(15L * 60_000L)
        runCurrent()
        assertEquals(listOf(false, true, false), harness.forces)
        assertTrue(failed.isEmpty())
        harness.owner.close()
    }

    @Test fun `a repeated managed socket authentication rejection tries a peer with the fresh token`() = runTest {
        val configured = HaConnectionRoute(OWNER, OWNER.url, 0L)
        val alternate = HaConnectionRoute(OWNER, "https://local.example", 1L)
        var route = configured
        var token = "stale"
        val harness = harness(
            HaAuthenticationException("rejected"),
            HaAuthenticationException("rejected"),
            FakeConnection(Ha.accepting()),
            onTransportFailure = { failed -> if (failed == configured) route = alternate },
            isManagedRoute = { true },
        )
        try {
            harness.session = {
                if (harness.forces.last()) token = "fresh"
                HaApiSession(route.url, token, owner = OWNER, route = route)
            }
            harness.owner.replaceDemand(DEMAND)
            advanceTimeBy(15_000L)
            runCurrent()

            assertEquals(listOf(false, true, false), harness.forces)
            assertEquals(listOf(configured.url to "stale", configured.url to "fresh", alternate.url to "fresh"),
                harness.connector.connects)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        } finally {
            harness.owner.close()
        }
    }

    @Test fun `an interrupted forced refresh recovers through a new route with a fresh token`() = runTest {
        val configured = "https://ha.example"
        val alternate = "https://local.example"
        val harness = harness(HaAuthenticationException("rejected"), FakeConnection(Ha.accepting()))
        try {
            harness.session = {
                when (harness.forces.size) {
                    1 -> HaApiSession(configured, "stale", owner = OWNER)
                    2 -> HaApiSession(configured, null, transientEvidence = HaTransportEvidence.UNKNOWN)
                    else -> {
                        val token = if (harness.forces.last()) "fresh" else "stale"
                        HaApiSession(alternate, token, owner = OWNER)
                    }
                }
            }
            harness.owner.replaceDemand(DEMAND)
            advanceTimeBy(15_000L)
            runCurrent()

            assertEquals(listOf(configured to "stale", alternate to "fresh"), harness.connector.connects)
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        } finally {
            harness.owner.close()
        }
    }

    @Test fun `a ping with no inbound frame ends the session and reconnects`() = runTest {
        val silent = FakeConnection(Ha.accepting(answerPings = false))
        val harness = harness(silent, FakeConnection(Ha.accepting()))
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(30_000L + 14_999L)
        runCurrent()
        assertFalse(silent.closed)
        assertEquals("ping", JSONObject(silent.sent.last()).getString("type"))

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(silent.closed)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, harness.connector.times.size)
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun `answered pings keep one session open with strictly increasing message ids`() = runTest {
        val connection = FakeConnection(Ha.accepting())
        val harness = harness(connection)
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(10L * 60_000L)
        runCurrent()

        assertEquals(1, harness.connector.times.size)
        assertFalse(connection.closed)
        val ids = connection.sent.map { JSONObject(it).getLong("id") }
        assertEquals((1L..ids.size.toLong()).toList(), ids)
        assertTrue(ids.size >= 20)
        harness.owner.close()
    }

    @Test fun `an equal demand leaves a live session alone and a new credential replaces it`() = runTest {
        val first = FakeConnection(Ha.accepting())
        val harness = harness(first, FakeConnection(Ha.accepting()))
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        harness.owner.replaceDemand(DEMAND.copy())
        runCurrent()
        assertEquals(1, harness.connector.times.size)
        assertFalse(first.closed)

        harness.credential = OWNER.copy(refreshToken = "other-refresh")
        harness.owner.replaceDemand(DEMAND.copy(credential = harness.credential))
        runCurrent()
        assertTrue(first.closed)
        assertEquals(2, harness.connector.times.size)
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun `removing demand closes the socket and stops`() = runTest {
        val connection = FakeConnection(Ha.accepting())
        val harness = harness(connection)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        harness.owner.replaceDemand(null)
        runCurrent()
        assertTrue(connection.closed)
        assertEquals(PanelAssistantTransportPhase.STOPPED, harness.owner.status.phase)
        advanceTimeBy(60L * 60_000L)
        runCurrent()
        assertEquals(1, harness.connector.times.size)
        harness.owner.close()
    }

    @Test fun `demand needs an address, a credential and a panel identity`() {
        assertEquals(DEMAND, panelAssistantTransportDemand(OWNER, accessTokenPresent = false, IDENTITY))
        assertNull(panelAssistantTransportDemand(OWNER.copy(url = ""), accessTokenPresent = true, IDENTITY))
        assertNull(panelAssistantTransportDemand(OWNER.copy(refreshToken = ""), accessTokenPresent = false, IDENTITY))
        assertEquals(
            OWNER.copy(refreshToken = ""),
            panelAssistantTransportDemand(OWNER.copy(refreshToken = ""), accessTokenPresent = true, IDENTITY)?.credential,
        )
        assertNull(panelAssistantTransportDemand(OWNER, accessTokenPresent = true, IDENTITY.copy(did = null)))
    }

    @Test fun aShadowSessionReportsAFullSyncThenDeltasWithIdsIncreasingAcrossPings() = runTest {
        val shadow = Shadow(listOf("relay1", "screen"))
        shadow.sink("relay1", "ON")
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val harness = harness(connection, shadow = shadow.reporter)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val hello = JSONObject(connection.sent.first())
        assertEquals(listOf("state", "media", "unknown_state"), hello.getJSONArray("capabilities").let { (0 until it.length()).map(it::getString) })
        assertEquals(listOf("relay1", "screen"), hello.getJSONArray("channels").let { (0 until it.length()).map { i -> it.getJSONObject(i).getString("channel") } })
        assertEquals(listOf("panel_assistant/hello", "full_begin", "full_end"), connection.sent.map(::kind))
        assertEquals("opaque-session", JSONObject(connection.sent[1]).getString("session"))

        advanceTimeBy(45_000L)
        runCurrent()
        shadow.sink("screen", """{"state":"OFF"}""")
        runCurrent()
        advanceTimeBy(40_000L)
        runCurrent()
        shadow.sink("relay1", "OFF")
        runCurrent()

        assertEquals(listOf("panel_assistant/hello", "full_begin", "full_end", "ping", "delta", "ping", "delta"), connection.sent.map(::kind))
        val ids = connection.sent.map { JSONObject(it).getLong("id") }
        assertEquals((1L..ids.size.toLong()).toList(), ids)
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun aSensorWithNoReadingIsSentUnknownOnlyToASessionGrantingIt() = runTest {
        val waiting = io.panelassistant.android.state.StateConverger.Observation.NoReading(
            io.panelassistant.android.state.StateConverger.NoReadingReason.WAITING,
        )
        for ((granted, expected) in listOf(
            listOf("state", "unknown_state") to JSONObject().put("channel", "illuminance").put("state", "unknown").put("reason", "waiting"),
            listOf("state") to JSONObject().put("channel", "illuminance").put("state", "unavailable"),
        )) {
            val shadow = Shadow(listOf("illuminance"))
            shadow.sink("illuminance", waiting)
            val connection = FakeConnection(Ha.accepting(capabilities = granted))
            val harness = harness(connection, shadow = shadow.reporter)
            harness.owner.replaceDemand(DEMAND)
            runCurrent()

            val reported = (1 until connection.sent.size).map { JSONObject(connection.sent[it]) }
                .flatMap { frame -> frame.optJSONArray("observations")?.let { (0 until it.length()).map(it::getJSONObject) }.orEmpty() }
                .single { it.getString("channel") == "illuminance" }
            assertEquals(granted.toString(), expected.toString(), reported.toString())
            harness.owner.close()
        }
    }

    @Test fun acceptedHelloSamplesStateBeforeFullEnd() = runTest {
        val shadow = Shadow(listOf("relay1", "screen"))
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val harness = harness(connection, shadow = shadow.reporter, observeForHello = {
            shadow.sink("relay1", "ON")
            shadow.sink("screen", """{"state":"ON"}""")
            true
        })
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val states = connection.sent.filter { kind(it) == "full_begin" }
            .flatMap { frame ->
                val observations = JSONObject(frame).getJSONArray("observations")
                (0 until observations.length()).map { observations.getJSONObject(it).getString("channel") }
            }
        assertEquals(setOf("relay1", "screen"), states.toSet())
        assertTrue("full sync completed after the sample", connection.sent.any { kind(it) == "full_end" })
        harness.owner.close()
    }

    @Test fun retiredStateOwnerCannotCompleteFullSync() = runTest {
        val shadow = Shadow(listOf("screen"))
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val harness = harness(connection, shadow = shadow.reporter, observeForHello = { false })
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        assertEquals(listOf("panel_assistant/hello"), connection.sent.map(::kind))
        harness.owner.close()
    }

    @Test fun aLocalHelloObservationFailureDoesNotBanTheRouteItsSocketReached() = runTest {
        val route = io.panelassistant.android.HaConnectionRoute(OWNER, OWNER.url, 0L)
        val shadow = Shadow(listOf("screen"))
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val failed = mutableListOf<io.panelassistant.android.HaConnectionRoute>()
        var observed = 0
        val harness = harness(connection, shadow = shadow.reporter, observeForHello = { observed++; false },
            onTransportFailure = { failed += it })
        harness.session = { HaApiSession(OWNER.url, "token", owner = OWNER, route = route) }
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        assertEquals(1, observed)
        assertEquals(listOf("panel_assistant/hello"), connection.sent.map(::kind))
        assertTrue(connection.closed)
        assertEquals("a local runtime replacement is not a transport failure", emptyList<Any>(), failed)
        harness.owner.close()
    }

    @Test fun aSessionThatDropsAfterItsHelloKeepsItsRouteButAConnectThatFailsDoesNot() = runTest {
        val route = io.panelassistant.android.HaConnectionRoute(OWNER, OWNER.url, 0L)
        val silent = FakeConnection(Ha.accepting(answerPings = false))
        val failed = mutableListOf<io.panelassistant.android.HaConnectionRoute>()
        val harness = harness(silent, IOException("refused"), FakeConnection(Ha.accepting()),
            onTransportFailure = { failed += it })
        harness.session = { HaApiSession(OWNER.url, "token", owner = OWNER, route = route) }
        harness.owner.replaceDemand(DEMAND)
        advanceTimeBy(30_000L + 15_000L)
        runCurrent()

        assertTrue(silent.closed)
        assertEquals("a route that carried an accepted session is not failed by its end", emptyList<Any>(), failed)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, harness.connector.times.size)
        assertEquals("a connect that fails still lets the routes try a peer", listOf(route), failed)
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun theHelloStatesTheChannelsTheBridgeCannotFillAndAChannelThatBecomesUnsupportedHelloesAgain() = runTest {
        val shadow = Shadow(listOf("relay1", "temperature"))
        shadow.unsupported += "humidity"
        val first = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val second = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val harness = harness(first, second, shadow = shadow.reporter)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        val hello = JSONObject(first.sent.first())
        assertEquals(listOf("relay1", "temperature"), hello.getJSONArray("channels").let { (0 until it.length()).map { i -> it.getJSONObject(i).getString("channel") } })
        assertEquals(listOf("humidity"), hello.optJSONArray("unsupported")?.let { (0 until it.length()).map(it::getString) })

        shadow.keys -= "temperature"
        shadow.unsupported += "temperature"
        shadow.sink("relay1", "ON")
        runCurrent()
        assertTrue(first.closed)
        advanceTimeBy(1_000L)
        runCurrent()
        val again = JSONObject(second.sent.first())
        assertEquals(listOf("relay1"), again.getJSONArray("channels").let { (0 until it.length()).map { i -> it.getJSONObject(i).getString("channel") } })
        assertEquals(listOf("humidity", "temperature"), again.optJSONArray("unsupported")?.let { (0 until it.length()).map(it::getString) })
        harness.owner.close()
    }

    @Test fun theFirstHelloDescribesMediaOrStatesItUnsupported() = runTest {
        fun channels(message: String) = JSONObject(message).getJSONArray("channels")
            .let { (0 until it.length()).map { i -> it.getJSONObject(i).getString("channel") } }
        fun unsupported(message: String) = JSONObject(message).optJSONArray("unsupported")
            ?.let { (0 until it.length()).map(it::getString) }.orEmpty()

        val speaker = Shadow(listOf("relay1", "media"))
        val described = FakeConnection(Ha.accepting(capabilities = listOf("state", "media")))
        val speakerHarness = harness(described, shadow = speaker.reporter)
        speakerHarness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertEquals(listOf("media", "relay1"), channels(described.sent.first()))
        speaker.sink("relay1", "ON")
        advanceTimeBy(31_000L)
        runCurrent()
        assertFalse("a hello that already describes media is stable", described.closed)
        speakerHarness.owner.close()

        // A speakerless panel states it unsupported, which removes an entity an earlier session created.
        val speakerless = Shadow(listOf("relay1"))
        speakerless.unsupported += "media"
        val stated = FakeConnection(Ha.accepting(capabilities = listOf("state", "media")))
        val harness = harness(stated, shadow = speakerless.reporter)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertEquals(listOf("media"), unsupported(stated.sent.first()))
        speakerless.sink("relay1", "ON")
        advanceTimeBy(31_000L)
        runCurrent()
        assertFalse("a hello that already states it is stable", stated.closed)
        harness.owner.close()
    }

    @Test fun anUngrantedStateCapabilityReportsNothing() = runTest {
        val shadow = Shadow(listOf("relay1"))
        shadow.sink("relay1", "ON")
        val connection = FakeConnection(Ha.accepting(capabilities = emptyList()))
        val harness = harness(connection, shadow = shadow.reporter)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        shadow.sink("relay1", "OFF")
        advanceTimeBy(31_000L)
        runCurrent()
        assertEquals(listOf("panel_assistant/hello", "ping"), connection.sent.map(::kind))
        harness.owner.close()
    }

    @Test fun aNewChannelDuringAShadowSessionEndsItAndHelloesAgainPromptly() = runTest {
        val shadow = Shadow(listOf("relay1"))
        val first = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val second = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val harness = harness(first, second, shadow = shadow.reporter)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        shadow.keys += "relay2"
        shadow.sink("relay2", "ON")
        runCurrent()
        assertTrue(first.closed)
        assertEquals(listOf("panel_assistant/hello", "full_begin", "full_end"), first.sent.map(::kind))

        advanceTimeBy(1_000L)
        runCurrent()
        val hello = JSONObject(second.sent.first())
        assertEquals(2, hello.getJSONArray("channels").length())
        assertEquals(listOf("relay2"), JSONObject(second.sent[1]).getJSONArray("observations").let { (0 until it.length()).map { i -> it.getJSONObject(i).getString("channel") } })
        harness.owner.close()
    }

    @Test fun sessionUnknownOnAReportEndsTheSession() = runTest {
        val shadow = Shadow(listOf("relay1"))
        shadow.sink("relay1", "ON")
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state"), reportError = "session_unknown"))
        val harness = harness(connection, FakeConnection(Ha.accepting()), shadow = shadow.reporter)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertTrue(connection.closed)
        assertEquals(PanelAssistantTransportOwner.REFUSAL_SESSION_CLOSED, harness.owner.status.refusal)
        harness.owner.close()
    }

    @Test fun aReplacedSessionFinishingLateCannotStopTheNewSessionsReporting() = runTest {
        val shadow = Shadow(listOf("relay1"))
        shadow.sink("relay1", "ON")
        val release = CompletableDeferred<Unit>()
        val logs = PanelAssistantLogs(emptyMap(), { null })
        val sources = JSONObject().put("app", 5)
        val first = FakeConnection(Ha.accepting(capabilities = listOf("state", "logs"), logs = sources)).apply { holdReadAfterCancel = release }
        val second = FakeConnection(Ha.accepting(capabilities = listOf("state", "logs"), logs = sources))
        val harness = harness(first, second, shadow = shadow.reporter, logs = logs)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertEquals(listOf("panel_assistant/hello", "full_begin", "full_end"), first.sent.map(::kind))

        // The retired session's socket read outlives its cancellation, so its teardown ends only when released.
        harness.owner.replaceDemand(DEMAND.copy(identity = IDENTITY.copy(appVersionCode = 791)))
        runCurrent()
        assertFalse(first.closed)
        release.complete(Unit)
        runCurrent()
        shadow.sink("relay1", "OFF")
        runCurrent()

        assertTrue(first.closed)
        assertEquals(listOf("panel_assistant/hello", "full_begin", "full_end", "delta"), second.sent.map(::kind))
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun aNativeSessionReportsStateAndAnswersEachCommandOnTheSameSocket() = runTest {
        val shadow = Shadow(listOf("relay1"))
        shadow.sink("relay1", "OFF")
        val sink = ImmediateSink()
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state", "commands", "approval")))
        val harness = harness(connection, shadow = shadow.reporter, commands = sink)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val hello = JSONObject(connection.sent.first())
        assertEquals(listOf("state", "commands", "approval", "media", "unknown_state"), hello.getJSONArray("capabilities").let { (0 until it.length()).map(it::getString) })
        assertEquals(listOf("panel_assistant/hello", "full_begin", "full_end"), connection.sent.map(::kind))

        connection.inbound.trySend(Ha.command("c1", "relay1", true))
        runCurrent()

        assertEquals(listOf("relay1" to CommandValue.Switch(true)), sink.ran)
        val answer = JSONObject(connection.sent.last())
        assertEquals(listOf("panel_assistant/command_result", "opaque-session", "c1", "applied"), listOf("type", "session", "command_id", "outcome").map(answer::getString))
        val ids = connection.sent.map { JSONObject(it).getLong("id") }
        assertEquals((1L..ids.size.toLong()).toList(), ids)
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun aSessionThatGrantsManagementAnswersHealthAndStatusWithoutCommands() = runTest {
        val management = FakeManagement()
        // Management is not entity control: a session granting no commands still answers it.
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("management")))
        val harness = harness(connection, management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        val offered = JSONObject(connection.sent.first()).getJSONArray("capabilities")
        assertTrue((0 until offered.length()).map(offered::getString).contains("management"))

        connection.inbound.trySend(Ha.manage("m1", "snapshot"))
        runCurrent()
        val answer = JSONObject(connection.sent.last())
        assertEquals(listOf("panel_assistant/command_result", "opaque-session", "m1", "applied"), listOf("type", "session", "command_id", "outcome").map(answer::getString))
        assertEquals("ha-paneld 0.9.11 panel=alpha build=1 cfg=1a2b3c4d\n", answer.getJSONObject("result").getString("health"))
        assertEquals("""{"warnings":[],"capabilities":[]}""", answer.getJSONObject("result").getString("status"))
        assertEquals(1, management.snapshots.size)

        // A repeat is answered again from the record, result included, and not read again.
        val before = connection.sent.size
        connection.inbound.trySend(Ha.manage("m1", "snapshot"))
        runCurrent()
        assertEquals(before + 1, connection.sent.size)
        assertEquals(answer.getJSONObject("result").toString(), JSONObject(connection.sent.last()).getJSONObject("result").toString())
        assertEquals(1, management.snapshots.size)
        harness.owner.close()
    }

    @Test fun theHelloOffersLocalAdbWhenRootAnEndpointOrTheExpectedOrdinaryHelperCanStartRecovery() = runTest {
        fun offeredWith(rootKnownUnusable: Boolean, endpointAnswers: Boolean, wire: io.panelassistant.android.util.MainRecoveryWireFixture = io.panelassistant.android.util.MainRecoveryWireFixture().apply { missing = true }): List<String> {
            val endpoint = object : LocalAdbEndpoint {
                override fun state() = if (endpointAnswers) LocalAdbState(false, false) else null
                override fun arm(nonce: String) = true
                override fun beat(nonce: String) = true
                override fun recover(nonce: String, submit: (() -> Unit) -> Boolean): Boolean? = true
                override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? = null
            }
            val runtime = LocalAdbRuntime(
                backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() },
                rootKnownUnusable = { rootKnownUnusable }, daemon = wire.client, keepOff = { true })
            val management = object : PanelAssistantManagement by FakeManagement() {
                override val localAdb: PanelAssistantLocalAdb = runtime
            }
            val connection = FakeConnection(Ha.accepting(capabilities = listOf("management")))
            val harness = harness(connection, management = management)
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            val offered = JSONObject(connection.sent.first()).getJSONArray("capabilities")
            harness.owner.close()
            return (0 until offered.length()).map(offered::getString)
        }

        assertFalse("a panel without su and without an endpoint", "local_adb" in offeredWith(rootKnownUnusable = true, endpointAnswers = false))
        assertTrue("management stays offered", "management" in offeredWith(rootKnownUnusable = true, endpointAnswers = false))
        assertTrue("a rooted panel", "local_adb" in offeredWith(rootKnownUnusable = false, endpointAnswers = false))
        assertTrue("an endpoint already answering", "local_adb" in offeredWith(rootKnownUnusable = true, endpointAnswers = true))
        val helper = io.panelassistant.android.util.MainRecoveryWireFixture()
        assertTrue("the expected ordinary helper without a su route", "local_adb" in offeredWith(true, false, helper))
        assertEquals(listOf(1 to "VERSION", 1 to "BUILDID"), helper.commands)
        helper.build = "BUILDID ${"0".repeat(64)}"
        assertFalse("a replaced helper must be admitted afresh", "local_adb" in offeredWith(true, false, helper))
        assertTrue(helper.commands.none { it.second == "ADBRECOVERYENSURE" || it.second == "PING" })
        val bypassed = io.panelassistant.android.util.MainRecoveryWireFixture()
        assertTrue("root offer stays cheap", "local_adb" in offeredWith(false, false, bypassed))
        assertTrue("existing endpoint stays cheap", "local_adb" in offeredWith(true, true, bypassed))
        assertTrue(bypassed.commands.isEmpty())
        // Typed commands ride the local ADB route, so they are offered exactly when it is.
        listOf(true to false, false to false, true to true).forEach { (noRoot, answers) ->
            val offered = offeredWith(noRoot, answers)
            assertEquals(offered.toString(), "local_adb" in offered, "local_adb_commands_v1" in offered)
        }
        assertTrue("local_adb_commands_v1" in offeredWith(rootKnownUnusable = false, endpointAnswers = false))
    }

    @Test fun aCertificateRefusalReopensTheLeaseAtFiveMinutesAndAnAcceptedSessionClosesIt() = runTest {
        for (routeProofFails in listOf(true, false)) {
            val lease = RecoveryLeaseEndpoint()
            var healthy = true
            val (management, connection) = certificateRecoveryRig(lease, healthy = { healthy })
            var blocked = false
            val harness = harness(connection, management = management, repeating = {
                if (blocked) throw SSLHandshakeException("trust refused").apply {
                    initCause(CertificateException("certificate rejected"))
                }
                certificateRecoveryHello()
            })
            harness.session = {
                if (blocked && routeProofFails) {
                    failedCertificateRecoverySession(OWNER)
                } else {
                    HaApiSession(OWNER.url, "token", owner = OWNER, route = HaConnectionRoute(OWNER, OWNER.url, 0))
                }
            }
            try {
                harness.owner.replaceDemand(DEMAND)
                runCurrent()
                assertTrue(lease.state().managed)
                blocked = true
                connection.inbound.close()
                runCurrent()

                advanceTimeBy(LocalAdbRuntime.CERTIFICATE_RECOVERY_AFTER_MS - 1)
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.WAITING, harness.owner.facts().phase)
                assertEquals("certificate_untrusted", harness.owner.facts().refusal)
                assertTrue("lease is still closed before the deadline", lease.state().managed)
                advanceTimeBy(1)
                runCurrent()
                assertTrue("certificate refusal opens the native recovery hold", lease.state().recoveryHold)
                assertFalse("certificate delivery leaves the owner controls available", ManagedNetworkAdb.panelAssistantHold)
                advanceTimeBy(60_000)
                runCurrent()
                assertTrue("background renewal leaves the recovery hold open", lease.state().recoveryHold)

                blocked = false
                healthy = !routeProofFails
                harness.owner.nudge()
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
                assertEquals(null, harness.owner.facts().refusal)
                if (!healthy) {
                    assertTrue("the hold stays open while the lease route is unhealthy", lease.state().recoveryHold)
                    healthy = true
                    advanceTimeBy(30_000)
                    runCurrent()
                }
                assertEquals(LocalAdbState(true, false), lease.state())
            } finally {
                harness.owner.close()
                runCurrent()
                clearRecoveryLeaseStatus()
            }
        }
    }

    @Test fun certificateRefusalKeepsRenewingTheOrdinaryLeaseWithoutARecoveryGrant() = runTest {
        for ((grant, key) in listOf(null to certificateFallbackKey, "true" to certificateFallbackKey, true to null)) {
            val lease = RecoveryLeaseEndpoint()
            val (management, _) = certificateRecoveryRig(lease)
            val connection = certificateRecoveryHello(grant, key)
            val harness = harness(connection, management = management)
            try {
                harness.owner.replaceDemand(DEMAND)
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
                assertTrue(lease.state().managed)

                harness.session = { failedCertificateRecoverySession(OWNER) }
                connection.inbound.close()
                runCurrent()
                advanceTimeBy(LocalAdbRuntime.CERTIFICATE_RECOVERY_AFTER_MS - 1)
                val beatsBeforeDeadline = lease.beats
                advanceTimeBy(60_001)
                runCurrent()

                assertEquals("certificate_untrusted", harness.owner.facts().refusal)
                assertEquals(LocalAdbState(true, false), lease.state())
                assertTrue("the ordinary lease continues renewing", lease.beats > beatsBeforeDeadline)
            } finally {
                harness.owner.close()
                runCurrent()
                clearRecoveryLeaseStatus()
            }
        }
    }

    @Test fun onlyACurrentCertificateRefusalUnderKeepAdbOffMayReopenTheLease() = runTest {
        val controls = listOf(
            "ordinary failure", "sibling failure", "Keep ADB off turned off at submit", "retired at submit",
            "route retired at submit", "new owner", "new server",
        )
        for (control in controls) {
            val lease = RecoveryLeaseEndpoint()
            var keepOff = true
            val (management, connection) = certificateRecoveryRig(lease) { keepOff }
            val harness = harness(connection, management = management)
            try {
                harness.owner.replaceDemand(DEMAND)
                runCurrent()
                assertTrue(lease.state().managed)
                val replacement = when (control) {
                    "new owner" -> OWNER.copy(refreshToken = "different")
                    "new server" -> OWNER.copy(url = "https://other-ha.example")
                    else -> null
                }
                harness.session = {
                    val fault = if (control == "ordinary failure") HaTransportFault.DNS else HaTransportFault.TLS_TRUST
                    val owner = replacement ?: OWNER
                    val failedUrl = if (control == "sibling failure") "https://sibling.example" else owner.url
                    failedCertificateRecoverySession(owner, failedUrl, fault)
                }
                connection.inbound.close()
                runCurrent()
                advanceTimeBy(LocalAdbRuntime.CERTIFICATE_RECOVERY_AFTER_MS - 1)
                if (control == "Keep ADB off turned off at submit") lease.beforeRecoverySubmit = { keepOff = false }
                if (control == "retired at submit") lease.beforeRecoverySubmit = { harness.owner.replaceDemand(null) }
                if (control == "route retired at submit") lease.beforeRecoverySubmit = { harness.routeCurrent = false }
                if (replacement != null) harness.owner.replaceDemand(DEMAND.copy(credential = replacement))

                advanceTimeBy(60_001)
                runCurrent()
                assertEquals(control, LocalAdbState(true, false), lease.state())
            } finally {
                harness.owner.close()
                runCurrent()
                clearRecoveryLeaseStatus()
            }
        }
    }

    private fun failedCertificateRecoverySession(
        owner: HaAuthOwner,
        failedUrl: String = owner.url,
        fault: HaTransportFault = HaTransportFault.TLS_TRUST,
    ): HaApiSession {
        val evidence = HaTransportEvidence(fault)
        val failure = HaConnectionFailure(HaConnectionRoute(owner, owner.url, 0), failedUrl, evidence)
        return HaApiSession(owner.url, null, transientEvidence = evidence, connectionFailure = failure)
    }

    private fun TestScope.certificateRecoveryRig(
        lease: RecoveryLeaseEndpoint,
        healthy: suspend () -> Boolean = { true },
        keepOff: () -> Boolean = { true },
    ): Pair<PanelAssistantManagement, FakeConnection> {
        val runtime = LocalAdbRuntime(
            backgroundScope, lease, { JSONObject() }, { false },
            StandardTestDispatcher(testScheduler), { it() }, monotonicMs = { testScheduler.currentTime },
            keepOff = keepOff, healthy = healthy,
        )
        val management = object : PanelAssistantManagement by FakeManagement() {
            override val localAdb: PanelAssistantLocalAdb = runtime
        }
        return management to certificateRecoveryHello()
    }

    private val certificateFallbackKey by lazy {
        java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
    }

    private fun certificateRecoveryHello(grant: Any? = true, key: String? = certificateFallbackKey) =
        FakeConnection(Ha.accepting(
            capabilities = listOf("management", "local_adb", "rest_api_optional"),
            restApiFallbackKey = key,
            entryId = "pa-entry",
            certificateRecovery = grant,
        ))

    private class RecoveryLeaseEndpoint : LocalAdbEndpoint {
        private var status = LocalAdbState(false, false)
        var beats = 0
            private set
        var beforeRecoverySubmit: () -> Unit = {}
        override fun state() = status
        override fun arm(nonce: String): Boolean {
            status = LocalAdbState(true, false)
            return true
        }
        override fun beat(nonce: String): Boolean {
            beats++
            return status.managed
        }
        override fun recover(nonce: String, submit: (() -> Unit) -> Boolean): Boolean {
            beforeRecoverySubmit()
            return submit { status = LocalAdbState(false, true) }
        }
        override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? =
            error("certificate recovery does not execute a shell command")
    }

    private fun clearRecoveryLeaseStatus() {
        ManagedNetworkAdb.managed = false
        ManagedNetworkAdb.recoveryHold = false
        ManagedNetworkAdb.panelAssistantHold = false
    }

    @Test fun aRelayedCommandRunsAsItsUserThroughTheSidebarDoorAndNeverThroughPanelAssistantsOwnCommands() = runTest {
        val sink = ImmediateSink()
        val submitted = mutableListOf<Pair<String, String>>()
        val door = object : io.panelassistant.android.ManageDoor by io.panelassistant.android.http.tableDoor(io.panelassistant.android.ManageTable()) {
            override fun submit(command: PanelAssistantCommand, origin: io.panelassistant.android.CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) {
                submitted += command.channel to origin.approvalKey
                done(PanelAssistantCommandResult.Applied)
            }
        }
        val management = PanelAssistantManagement.of({ error("no snapshot") }, { _, _ -> null }, door = { door })
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("commands", "management")))
        val harness = harness(connection, commands = sink, management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        connection.inbound.trySend(JSONObject(Ha.command("c1", "relay1", true)).apply {
            getJSONObject("event").put("origin", JSONObject().put("user", "u1").put("connection", "browser-1"))
        }.toString())
        runCurrent()

        assertEquals(listOf("relay1" to "user:u1"), submitted)
        assertEquals(emptyList<Pair<String, String>>(), sink.ran)
        val answer = JSONObject(connection.sent.last())
        assertEquals(listOf("panel_assistant/command_result", "opaque-session", "c1", "applied"), listOf("type", "session", "command_id", "outcome").map(answer::getString))
        harness.owner.close()
    }

    @Test fun managementWritesSettingsAndRefusesReplaysAndUnknownRequests() = runTest {
        val management = FakeManagement()
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("management")))
        val harness = harness(connection, management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        connection.inbound.trySend(Ha.manage("w1", "settings", settings = JSONObject().put("voice_wake_words", "[\"hey_jarvis\"]")))
        runCurrent()
        assertEquals(listOf(mapOf("voice_wake_words" to "[\"hey_jarvis\"]")), management.written)
        assertEquals("applied", JSONObject(connection.sent.last()).getString("outcome"))

        val sent = connection.sent.size
        connection.inbound.trySend(Ha.manage("w2", "settings", session = "previous-session", settings = JSONObject().put("voice_wake_words", "[]")))
        runCurrent()
        assertEquals(1, management.written.size)

        connection.inbound.trySend(Ha.manage("u1", "reboot"))
        runCurrent()
        val refused = JSONObject(connection.sent.last())
        assertEquals(listOf("u1", "refused", "unknown_command"), listOf("command_id", "outcome", "code").map(refused::getString))
        // The replay was never answered: the only new answer is the refusal (plus its result frame).
        assertEquals(sent + 1, connection.sent.size)
        harness.owner.close()
    }

    @Test fun privilegedShellWithoutNegotiatedCapabilityNeverReachesManagement() = runTest {
        val management = FakeManagement()
        val seen = mutableListOf<String>()
        management.serve = { op, _ ->
            seen += op
            PanelAssistantManageReply("applied", null, JSONObject())
        }
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("management")))
        val harness = harness(connection, management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        connection.inbound.trySend(Ha.manage("privileged", "adb.shell", args = JSONObject().put("command", "id").put("timeout_ms", 1000)))
        runCurrent()
        val answer = JSONObject(connection.sent.last())
        assertEquals("refused", answer.getString("outcome"))
        assertTrue("unnegotiated shell must never execute", seen.isEmpty())
        harness.owner.close()
    }

    @Test fun aNamedRequestCarriesItsArgumentsAndAnswersItsResult() = runTest {
        val management = FakeManagement()
        val release = CompletableDeferred<Unit>()
        val seen = mutableListOf<Pair<String, String>>()
        management.serve = { op, args ->
            seen += op to args.toString()
            release.await()
            PanelAssistantManageReply("applied", null, JSONObject().put("status", "started"))
        }
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("management")))
        val harness = harness(connection, management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        connection.inbound.trySend(Ha.manage("c1", "install.apk.commit", args = JSONObject().put("token", "t-1")))
        runCurrent()
        assertEquals(listOf("install.apk.commit" to """{"token":"t-1"}"""), seen)
        assertTrue(connection.sent.none { JSONObject(it).optString("command_id") == "c1" })

        release.complete(Unit)
        runCurrent()
        val final = JSONObject(connection.sent.last())
        assertEquals(listOf("c1", "applied"), listOf("command_id", "outcome").map(final::getString))
        assertEquals("started", final.getJSONObject("result").getString("status"))

        // A name this build does not serve is refused, as any unknown request is.
        management.serve = { _, _ -> null }
        connection.inbound.trySend(Ha.manage("c2", "install.component", args = JSONObject()))
        runCurrent()
        val refused = JSONObject(connection.sent.last())
        assertEquals(listOf("c2", "refused", "unknown_command"), listOf("command_id", "outcome", "code").map(refused::getString))
        harness.owner.close()
    }

    @Test fun aSnapshotStillBuildingNeverHoldsTheReconnectAfterTheSessionEnds() = runTest {
        val building = CompletableDeferred<Unit>()
        var snapshotCalls = 0
        val management = object : PanelAssistantManagement by FakeManagement() {
            // Blocking work, as the status build is: cancellation cannot interrupt it.
            override suspend fun snapshot(): PanelAssistantManagementSnapshot {
                snapshotCalls++
                withContext(NonCancellable) { building.await() }
                return PanelAssistantManagementSnapshot("", "")
            }
        }
        val first = FakeConnection(Ha.accepting(capabilities = listOf("management")))
        val harness = harness(first, FakeConnection(Ha.accepting(capabilities = listOf("management"))), management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        first.inbound.trySend(Ha.manage("m1", "snapshot"))
        runCurrent()
        assertEquals("snapshot work must start before its session ends", 1, snapshotCalls)
        first.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(2, harness.connector.connects.size)
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        building.complete(Unit)
        harness.owner.close()
    }

    @Test fun aSettingsWriteStillQueuedWhenItsSessionEndsIsNotAdmitted() = runTest {
        val queued = CompletableDeferred<Unit>()
        val admitted = mutableListOf<Boolean>()
        val management = object : PanelAssistantManagement by FakeManagement() {
            // The store's commit, waiting behind another commit's lock, which cancellation cannot interrupt.
            override suspend fun applySettings(settings: Map<String, String>, admit: () -> Boolean): String? {
                withContext(NonCancellable) { queued.await() }
                admitted += admit()
                return null
            }
        }
        val first = FakeConnection(Ha.accepting(capabilities = listOf("management")))
        val harness = harness(first, FakeConnection(Ha.accepting(capabilities = listOf("management"))), management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        first.inbound.trySend(Ha.manage("w1", "settings", settings = JSONObject().put("voice_wake_words", "[]")))
        runCurrent()
        first.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        advanceTimeBy(5_000)
        runCurrent()
        queued.complete(Unit)
        runCurrent()

        assertEquals(listOf(false), admitted)
        harness.owner.close()
    }

    @Test fun aManagedProfileStillQueuedWhenItsSessionEndsIsNotAdmitted() = runTest {
        val queued = CompletableDeferred<Unit>()
        val admitted = mutableListOf<Boolean>()
        val management = object : PanelAssistantManagement by FakeManagement() {
            override suspend fun managedProfileRequest(op: String, args: JSONObject, admit: () -> Boolean): PanelAssistantManageReply? {
                withContext(NonCancellable) { queued.await() }
                admitted += admit()
                return PanelAssistantManageReply("refused", "expired", null)
            }
        }
        val first = FakeConnection(Ha.accepting(capabilities = listOf("management")))
        val harness = harness(first, FakeConnection(Ha.accepting(capabilities = listOf("management"))), management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        first.inbound.trySend(Ha.manage("profile1", "profiles.managed_apply", args = JSONObject()))
        runCurrent()
        first.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        advanceTimeBy(5_000)
        runCurrent()
        queued.complete(Unit)
        runCurrent()
        assertEquals(listOf(false), admitted)
        harness.owner.close()
    }

    @Test fun aSessionThatDoesNotGrantManagementNeverRunsIt() = runTest {
        val management = FakeManagement()
        val connection = FakeConnection(Ha.accepting(capabilities = emptyList()))
        val harness = harness(connection, management = management)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        connection.inbound.trySend(Ha.manage("m1", "snapshot"))
        runCurrent()
        assertTrue(management.snapshots.isEmpty())
        assertEquals(listOf("panel_assistant/hello"), connection.sent.map(::kind))
        harness.owner.close()
    }

    @Test fun aSessionThatGrantsNoCommandsRunsNone() = runTest {
        val shadow = Shadow(listOf("relay1"))
        val sink = ImmediateSink()
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state")))
        val harness = harness(connection, shadow = shadow.reporter, commands = sink)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        connection.inbound.trySend(Ha.command("c1", "relay1", true))
        runCurrent()

        assertTrue(sink.ran.isEmpty())
        assertFalse(connection.sent.map(::kind).contains("panel_assistant/command_result"))
        assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
        harness.owner.close()
    }

    @Test fun sessionUnknownAnsweringACommandResultEndsTheSession() = runTest {
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state", "commands"), commandResultError = "session_unknown"))
        val harness = harness(connection, shadow = Shadow(listOf("relay1")).reporter, commands = ImmediateSink())
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        connection.inbound.trySend(Ha.command("c1", "relay1", true))
        runCurrent()

        assertTrue(connection.closed)
        assertEquals("session_closed", harness.owner.status.refusal)
        harness.owner.close()
    }

    @Test fun sessionUnknownAnsweringACommandResultEndsASessionWithoutStateReporting() = runTest {
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("commands"), commandResultError = "session_unknown"))
        val sink = ImmediateSink()
        val harness = harness(connection, shadow = Shadow(listOf("relay1")).reporter, commands = sink)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        connection.inbound.trySend(Ha.command("c1", "relay1", true))
        runCurrent()

        assertEquals(1, sink.ran.size)
        assertTrue(connection.sent.none { JSONObject(it).getString("type") == "panel_assistant/report_state" })
        assertTrue(connection.closed)
        assertEquals("session_closed", harness.owner.status.refusal)
        harness.owner.close()
    }

    @Test fun aHeldApprovalIsWithdrawnWhenTheSessionEnds() = runTest {
        val sink = ImmediateSink(result = PanelAssistantCommandResult.ApprovalPending("approval-1"))
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("state", "commands", "approval")))
        val harness = harness(connection, shadow = Shadow(listOf("camera_enabled")).reporter, commands = sink)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        connection.inbound.trySend(Ha.command("c1", "camera_enabled", true))
        runCurrent()
        assertEquals("pending_approval", JSONObject(connection.sent.last()).getString("outcome"))

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, sink.ran.size)
        connection.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        runCurrent()

        assertEquals(listOf("approval-1"), sink.withdrawn)
        harness.owner.close()
    }

    @Test fun everyHelloOffersExactlyWhatIsWired() = runTest {
        for ((shadow, commands, expected) in listOf(
            Triple(null, null, emptyList()),
            Triple(Shadow(listOf("relay1")).reporter, null, listOf("state", "media", "unknown_state")),
            Triple(null, ImmediateSink(), listOf("commands", "approval")),
        )) {
            val connection = FakeConnection(Ha.accepting())
            val harness = harness(connection, shadow = shadow, commands = commands)
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            val offered = JSONObject(connection.sent.first()).getJSONArray("capabilities")
            assertEquals(expected, (0 until offered.length()).map(offered::getString))
            harness.owner.close()
        }
    }

    @Test fun theSidebarCapabilitiesAreOfferedExactlyWhenManagementIsWired() = runTest {
        for ((management, expected) in listOf(
            null to emptyList(),
            FakeManagement() to listOf("management", "ui_subscribe", "ui_bundle", "rest_api_optional"),
        )) {
            val connection = FakeConnection(Ha.accepting())
            val harness = harness(connection, management = management)
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            val offered = JSONObject(connection.sent.first()).getJSONArray("capabilities")
            assertEquals(expected, (0 until offered.length()).map(offered::getString))
            harness.owner.close()
        }
    }

    @Test fun aStrictOlderPanelAssistantCanConnectAfterRefusingTheRestFallbackOffer() = runTest {
        val rest = PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL
        val legacy = Ha.accepting(capabilities = listOf(rest))
        val connection = FakeConnection { frame, socket ->
            if (frame.has("rest_api_fallback")) Ha.refusing("invalid_format")(frame, socket)
            else legacy(frame, socket)
        }
        val harness = harness(connection, management = FakeManagement())
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val hellos = connection.sent.map(::JSONObject).filter { it.optString("type") == "panel_assistant/hello" }
        assertEquals(listOf(1L, 2L), hellos.map { it.getLong("id") })
        assertEquals(1, hellos.first().getInt("rest_api_fallback"))
        assertFalse(hellos.last().has("rest_api_fallback"))
        assertEquals(listOf(rest), harness.owner.status.session?.capabilities)
        assertNull(harness.owner.status.session?.restApiFallbackKey)
        harness.owner.close()
    }

    @Test fun eachWireHelloStatesScreenAccessAsProbedForThatHello() = runTest {
        val rest = PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL
        val legacy = Ha.accepting(capabilities = listOf(rest))
        val connection = FakeConnection { frame, socket ->
            if (frame.has("rest_api_fallback")) Ha.refusing("invalid_format")(frame, socket)
            else legacy(frame, socket)
        }
        // The first probe sees control; by the retry the accessibility service has gone, then the probe throws.
        val probes = ArrayDeque<() -> JSONObject?>(listOf(
            { JSONObject().put("view", true).put("control", true) },
            { error("probe failed") },
        ))
        val harness = harness(connection, management = FakeManagement(), screenAccess = { probes.removeFirst()() })
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val hellos = connection.sent.map(::JSONObject).filter { it.optString("type") == "panel_assistant/hello" }
        assertEquals(2, hellos.size)
        assertTrue(hellos.first().getJSONObject("screen_access").getBoolean("control"))
        assertFalse("the accepted retry states what its own probe found: nothing", hellos.last().has("screen_access"))
        harness.owner.close()
    }

    @Test fun helloRetainsTheExtensionAcceptedByAStrictMixedVersionPeer() = runTest {
        val both = true to true
        val audioOnly = false to true
        val restOnly = true to false
        val neither = false to false
        val restKey = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
        fun offers(frame: JSONObject) = frame.has("rest_api_fallback") to frame.has("notification_audio")

        for ((supported, expectedOffers) in listOf(
            both to listOf(both),
            audioOnly to listOf(both, audioOnly),
            restOnly to listOf(both, audioOnly, restOnly),
            neither to listOf(both, audioOnly, restOnly, neither),
        )) {
            val (supportsRest, supportsAudio) = supported
            val grantedKey = restKey.takeIf { supportsRest }
            val accept = Ha.accepting(
                capabilities = listOf("rest_api_optional", "notifications_v2", "notification_rich_v1"),
                restApiFallbackKey = grantedKey,
            )
            val refuse = Ha.refusing("invalid_format")
            val connection = FakeConnection { frame, socket ->
                val (offersRest, offersAudio) = offers(frame)
                if ((offersRest && !supportsRest) || (offersAudio && !supportsAudio)) refuse(frame, socket)
                else accept(frame, socket)
            }
            val harness = harness(
                connection,
                management = FakeManagement(),
                notifications = PanelNotificationSink { _, _, _ -> null },
                notificationAudio = PanelNotificationAudioSink { _, _, _, _, _ -> 1L },
            )
            try {
                harness.owner.replaceDemand(DEMAND.copy(notificationAudioEnabled = true))
                runCurrent()
                val hellos = connection.sent.map(::JSONObject).filter { it.optString("type") == "panel_assistant/hello" }
                assertEquals(expectedOffers, hellos.map(::offers))
                assertEquals((1L..expectedOffers.size.toLong()).toList(), hellos.map { it.getLong("id") })
                assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
                val session = checkNotNull(harness.owner.status.session)
                assertEquals(grantedKey, session.restApiFallbackKey)
                assertEquals(supportsAudio, session.notificationAudio)
            } finally {
                harness.owner.close()
                runCurrent()
            }
        }
    }

    /** The panel's Sendspin player: what the session hands it, and a way to send as the library would. */
    private class FakePlayer(private val id: String? = "C".repeat(43)) : PanelAssistantVoiceStreamPeer {
        val events = mutableListOf<String>()
        val received = mutableListOf<Pair<Boolean, String>>()
        val receivedStreamIds = mutableListOf<String?>()
        val retired = mutableListOf<String>()
        var send: ((ByteArray, Boolean) -> Unit)? = null
        var closed: (() -> Unit)? = null
        override fun clientId(): String? = id
        override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (frame: ByteArray, text: Boolean) -> Unit) {
            events += "open ${grant.serverId}"
            this.send = send
            this.closed = closed
        }
        override fun receive(frame: ByteArray, text: Boolean) {
            received += text to String(frame, Charsets.UTF_8)
        }
        override fun receive(frame: ByteArray, text: Boolean, streamId: String?) {
            receive(frame, text)
            receivedStreamIds += streamId
        }
        override fun retire(streamId: String) {
            retired += streamId
        }
        override fun mute() = Unit
        override fun unmute() = Unit
        override fun close() {
            events += "close"
        }
    }

    private val streamServer = "S".repeat(43)
    private val streamGrant = JSONObject().put("server_id", streamServer)
        .put("psk", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }))

    private fun streamEvent(event: JSONObject) = JSONObject().put("id", 1).put("type", "event").put("event", event).toString()

    private fun sendspin(frame: String, text: Boolean, streamId: String?) = streamEvent(
        JSONObject().put("kind", "sendspin").put("frame", java.util.Base64.getEncoder().encodeToString(frame.toByteArray()))
            .put("text", text).put("stream_id", streamId ?: JSONObject.NULL),
    )

    private fun streamEnd(streamId: String, outcome: String, listenAfter: Boolean) = streamEvent(
        JSONObject().put("kind", "voice_stream_end").put("stream_id", streamId).put("outcome", outcome).put("listen_after", listenAfter),
    )

    @Test fun voiceStreamSessionIsOfferedWithAClientIdOnEverySessionScheme() = runTest {
        for ((case, expected) in listOf(
            Pair("http://ha.local:8123", FakePlayer()) to true,
            Pair("https://ha.example", FakePlayer()) to true,
            Pair("http://ha.local:8123", FakePlayer(id = null)) to false,
            Pair("http://ha.local:8123", null) to false,
        )) {
            val (base, player) = case
            val connection = FakeConnection(Ha.accepting())
            val harness = harness(connection, voiceStream = player?.let { PanelAssistantVoiceStream(it) })
            harness.session = { HaApiSession(base, "token", owner = harness.credential) }
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            val hello = JSONObject(connection.sent.first())
            val offered = hello.getJSONArray("capabilities").let { (0 until it.length()).map(it::getString) }
            assertEquals("$base offers voice_stream_session", expected, "voice_stream_session" in offered)
            assertFalse("the separate endpoint is never offered", "voice_stream" in offered)
            assertEquals("$base sends the client id", expected, hello.optJSONObject("voice_stream_session")?.getString("client_id") == "C".repeat(43))
            harness.owner.close()
        }
    }

    @Test fun slowInitialObservationDoesNotConsumeThePlayersHandshakeWindow() = runTest {
        val observed = CompletableDeferred<Unit>()
        val player = FakePlayer()
        var openedAt = -1L
        var firstFrameDelay = -1L
        val peer = object : PanelAssistantVoiceStreamPeer by player {
            override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) {
                openedAt = testScheduler.currentTime
                player.open(grant, closed, send)
            }
            override fun receive(frame: ByteArray, text: Boolean, streamId: String?) {
                firstFrameDelay = testScheduler.currentTime - openedAt
                player.receive(frame, text, streamId)
            }
        }
        val shadow = Shadow(listOf("screen"))
        val connection = FakeConnection(Ha.accepting(
            capabilities = listOf("state", "voice_stream_session"), voiceStream = streamGrant,
        ))
        val harness = harness(connection, shadow = shadow.reporter, voiceStream = PanelAssistantVoiceStream(peer),
            observeForHello = { observed.await(); true })
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            advanceTimeBy(40_000)
            observed.complete(Unit)
            runCurrent()
            connection.inbound.trySend(sendspin("handshake", false, null))
            runCurrent()
            assertEquals(listOf(false to "handshake"), player.received)
            assertTrue("the native nursery allows 30 s to establish: $firstFrameDelay ms", firstFrameDelay in 0L until 30_000L)
        } finally {
            harness.owner.close()
            runCurrent()
        }
    }

    @Test fun aGrantedSessionConnectsThePlayerAndAnUngrantedOneDoesNot() = runTest {
        val player = FakePlayer()
        val first = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(first, voiceStream = PanelAssistantVoiceStream(player))
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertEquals(listOf("open $streamServer"), player.events)
        first.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        runCurrent()
        assertEquals("close", player.events.last())
        harness.owner.close()
        runCurrent()

        val refused = FakePlayer()
        val ungranted = harness(FakeConnection(Ha.accepting(voiceStream = streamGrant)), voiceStream = PanelAssistantVoiceStream(refused))
        ungranted.owner.replaceDemand(DEMAND)
        runCurrent()
        assertTrue("an ungranted session never connects the player", refused.events.none { it.startsWith("open") })
        ungranted.owner.close()
    }

    @Test fun aClosedVoiceLinkRecoversImmediatelyWithoutReplacingItsSession() = runTest {
        val player = FakePlayer()
        val stream = PanelAssistantVoiceStream(player)
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(connection, voiceStream = stream)
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            val oldSender = player.send!!
            val oldClose = player.closed!!
            val held = async { stream.play("interrupted") }
            runCurrent()
            oldSender("queued-old-ciphertext".toByteArray(), false)
            connection.inbound.trySend(streamEvent(JSONObject().put("kind", "sendspin_closed")))
            runCurrent()
            val resets = connection.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/voice_stream_reset" }
            assertEquals("known close requests an immediate reset", 1, resets.size)
            val resetRequest = resets.single()
            assertEquals("old server frames must not reach a replacement before its reset result", 1, player.events.count { it.startsWith("open") })
            connection.inbound.trySend(sendspin("old-server-frame", false, null))
            connection.inbound.trySend(streamEvent(JSONObject().put("kind", "sendspin_closed")))
            runCurrent()
            assertTrue(player.received.isEmpty())
            connection.inbound.trySend(JSONObject().put("id", resetRequest.getLong("id")).put("type", "result").put("success", true).put("result", JSONObject()).toString())
            runCurrent()
            assertEquals("a known close starts recovery without advancing the retry clock", 2, player.events.count { it.startsWith("open") })
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            assertEquals(1, connection.sent.map(::JSONObject).count { it.getString("type") == "panel_assistant/hello" })
            assertEquals("failed", held.await().outcome)
            oldSender("late-old-ciphertext".toByteArray(), false)
            oldClose()
            player.send!!("new-handshake".toByteArray(), false)
            runCurrent()
            val commands = connection.sent.map(::JSONObject)
            assertEquals("old native close cannot reset the replacement", 1, commands.count { it.getString("type") == "panel_assistant/voice_stream_reset" })
            val reset = commands.indexOfFirst { it.getString("type") == "panel_assistant/voice_stream_reset" }
            assertTrue("reset is ordered before the replacement handshake", reset >= 0)
            val following = commands.drop(reset + 1).filter { it.getString("type") == "panel_assistant/voice_stream_frame" }
            assertEquals(listOf("new-handshake"), following.map { String(java.util.Base64.getDecoder().decode(it.getString("frame"))) })
            connection.inbound.trySend(sendspin("new-server-frame", false, null))
            runCurrent()
            assertEquals(false to "new-server-frame", player.received.last())
        } finally {
            harness.owner.close()
            runCurrent()
        }
    }

    @Test fun aLocalVoiceCloseCannotRetryAnUnsupportedResetOrDisturbItsCarrier() = runTest {
        val player = FakePlayer()
        val stream = PanelAssistantVoiceStream(player)
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(connection, voiceStream = stream)
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            val oldClose = player.closed!!
            oldClose()
            runCurrent()
            val reset = connection.sent.map(::JSONObject).single { it.getString("type") == "panel_assistant/voice_stream_reset" }
            connection.inbound.trySend(JSONObject().put("id", reset.getLong("id")).put("type", "result").put("success", false)
                .put("error", JSONObject().put("code", "unknown_command")).toString())
            runCurrent()
            oldClose()
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(1, connection.sent.map(::JSONObject).count { it.getString("type") == "panel_assistant/voice_stream_reset" })
            assertEquals(1, player.events.count { it.startsWith("open") })
            assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
            assertTrue("normal carrier pings continue", connection.sent.map(::JSONObject).any { it.getString("type") == "ping" })
        } finally {
            harness.owner.close()
            runCurrent()
        }
    }

    @Test fun theSessionCarriesThePlayersFramesBothWaysInOrder() = runTest {
        val player = FakePlayer()
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(connection, voiceStream = PanelAssistantVoiceStream(player))
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val inbound = (1..20).map { n -> (n % 3 != 0) to "server-$n" }
        inbound.forEachIndexed { n, (text, frame) -> connection.inbound.trySend(sendspin(frame, text, if (n < 10) null else "s1")) }
        runCurrent()
        assertEquals("every frame reaches the player once, in session order", inbound, player.received)

        val send = player.send!!
        send("hello".toByteArray(), true)
        send(byteArrayOf(0, 1, 2, -1), false)
        runCurrent()
        val frames = connection.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/voice_stream_frame" }
        assertEquals(listOf("aGVsbG8=", "AAEC/w=="), frames.map { it.getString("frame") })
        assertEquals(listOf(true, false), frames.map { it.getBoolean("text") })
        assertTrue("each carries the session", frames.all { it.getString("session") == "opaque-session" })
        assertEquals("each is its own request", frames.size, frames.map { it.getLong("id") }.toSet().size)
        harness.owner.close()
    }

    @Test fun aStreamedRunHoldsUntilItsEndAndALocalStopRetiresOnlyItsStream() = runTest {
        val player = FakePlayer()
        val stream = PanelAssistantVoiceStream(player)
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(connection, voiceStream = stream)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        val first = async { stream.play("s1") }
        runCurrent()
        connection.inbound.trySend(streamEnd("other", "played", listenAfter = true))
        runCurrent()
        assertFalse("another stream's end releases nothing", first.isCompleted)
        connection.inbound.trySend(streamEnd("s1", "played", listenAfter = true))
        runCurrent()
        assertEquals(io.panelassistant.android.media.VoiceStreamEnd("played", listenAfter = true), first.await())
        assertEquals(true, stream.ended("s1")?.listenAfter)

        val second = async { stream.play("s2") }
        runCurrent()
        second.cancel()
        runCurrent()
        val stop = connection.sent.map(::JSONObject).single { it.getString("type") == "panel_assistant/voice_stream_stop" }
        assertEquals("s2", stop.getString("stream_id"))
        assertEquals("opaque-session", stop.getString("session"))
        assertEquals(listOf("s2"), player.retired)

        connection.inbound.trySend(sendspin("late", text = false, streamId = "s2"))
        connection.inbound.trySend(sendspin("next", text = true, streamId = "s3"))
        runCurrent()
        assertEquals(listOf("s2", "s3"), player.receivedStreamIds)
        assertEquals(listOf("s2"), player.retired)
        harness.owner.close()
    }

    @Test fun mediaAnnouncementReleasesItsHoldWhenNativeEndsWithoutAWireReceipt() = runTest {
        verifyMissingStreamEnd(withNativeEnd = true)
    }

    @Test fun mediaAnnouncementReleasesItsHoldWhenBothStreamTerminalsAreMissing() = runTest {
        verifyMissingStreamEnd(withNativeEnd = false, speakerReady = true)
    }

    @Test fun mediaAnnouncementReleasesItsHoldWhenTheProducerNeverSendsAudio() = runTest {
        verifyMissingStreamEnd(withNativeEnd = false, sendAudio = false)
    }

    private suspend fun TestScope.verifyMissingStreamEnd(
        withNativeEnd: Boolean,
        sendAudio: Boolean = true,
        speakerReady: Boolean = false,
    ) {
        val fake = FakePlayer()
        val release = CompletableDeferred<Unit>()
        var nativeEnd = false
        val player = object : PanelAssistantVoiceStreamPeer by fake {
            override fun nativeEnded(streamId: String) = streamId == "missing-end" && nativeEnd
            override fun captureDrain(streamId: String): suspend () -> Unit = {
                if (streamId == "missing-end" && sendAudio) release.await()
            }
        }
        val stream = PanelAssistantVoiceStream(player)
        val grant = JSONObject(streamGrant.toString()).apply { if (speakerReady) put("speaker_ready", true) }
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = grant))
        val harness = harness(connection, voiceStream = stream)
        val cache = Files.createTempDirectory("voice-missing-end").toFile()
        lateinit var media: PanelMediaPlayer
        val lane = AudioPlaybackCoordinator(
            AudioPlayer.factory(cache, stream),
            StandardTestDispatcher(testScheduler),
            onBusyChanged = { media.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, it) },
        )
        media = PanelMediaPlayer(
            streams = { _, _, _ -> error("streamed announcements use the shared lane") },
            post = { it() },
            announce = { _, id -> id != null && stream.accept(id) && lane.submitStreamForGeneration(id) != null },
            cancelAnnouncement = lane::stopAnnouncements,
            muted = { false },
            setMuted = {},
        )
        fun observedMediaState() = JSONObject(media.observation()).getString("state")
        fun stopCommands() = connection.sent.map(::JSONObject)
            .filter { it.optString("type") == PanelAssistantVoiceStream.COMMAND_STOP }
            .map { it.getString("stream_id") }
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertTrue(media.command(PanelMediaCommand.Play("https://ha.example/speech", announce = true, stream = "missing-end")))
            runCurrent()

            assertEquals("the accepted stream holds media", "playing", observedMediaState())
            if (sendAudio) {
                repeat(6) { frame ->
                    connection.inbound.trySend(sendspin("audio-$frame", text = false, streamId = "missing-end"))
                    if (speakerReady) {
                        connection.inbound.trySend(streamEvent(JSONObject().put("kind", "voice_stream_progress").put("stream_id", "missing-end")))
                    }
                    advanceTimeBy(2_000L)
                    runCurrent()
                    assertEquals("ongoing audio keeps the hold", "playing", observedMediaState())
                    assertTrue("ongoing audio does not expire", stopCommands().isEmpty())
                }
                assertEquals(List(6) { "missing-end" }, fake.receivedStreamIds)
            }

            if (withNativeEnd) {
                nativeEnd = true
                // Give the missing wire receipt time to expire before the inactivity deadline.
                advanceTimeBy(5_000L)
            } else {
                repeat(6) {
                    connection.inbound.trySend(sendspin("control", text = !speakerReady, streamId = "missing-end"))
                    connection.inbound.trySend(sendspin("different stream", text = false, streamId = "unrelated"))
                    if (speakerReady) {
                        connection.inbound.trySend(streamEvent(JSONObject().put("kind", "voice_stream_progress").put("stream_id", "unrelated")))
                    }
                    advanceTimeBy(2_000L)
                }
            }
            runCurrent()
            assertFalse("the transport is still connected", connection.closed)
            assertEquals("only the stalled stream is stopped", listOf("missing-end"), stopCommands())
            assertTrue("the timed-out stream is retired locally", "missing-end" in fake.retired)
            val stateAfterTimeout = if (sendAudio) "playing" else "idle"
            assertEquals("media stays held while the speaker drains", stateAfterTimeout, observedMediaState())

            // A receipt from the timed-out stream cannot turn its failure into success or a follow-up.
            connection.inbound.trySend(streamEnd("missing-end", "played", listenAfter = true))
            runCurrent()
            assertEquals(stateAfterTimeout, observedMediaState())
            release.complete(Unit)
            runCurrent()
            assertEquals("idle", observedMediaState())
            assertEquals(AudioPlaybackCoordinator.State.FAILED, lane.snapshot().state)
            assertEquals(VoiceStreamEnd("failed", listenAfter = false), stream.ended("missing-end"))
        } finally {
            release.complete(Unit)
            lane.close(1_000L)
            harness.owner.close()
            cache.deleteRecursively()
        }
    }

    @Test fun aQualifiedAlertRetiresDisplacedQueuedSendspinSpeechButLeavesItsSuccessorAlone() = runTest {
        val player = FakePlayer()
        val stream = PanelAssistantVoiceStream(player)
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(connection, voiceStream = stream)
        val cache = Files.createTempDirectory("voice-notification").toFile()
        val production = AudioPlayer.factory(cache, stream)
        val started = CompletableDeferred<Unit>()
        val factory = object : AudioPlaybackRunFactory by production {
            override fun createNotification(url: String?, route: NotificationAudioRoute, canStart: () -> Boolean) =
                object : AudioPlaybackRun {
                    override suspend fun execute() {
                        assertTrue(canStart())
                        assertEquals("the server-owned speech retires before the alert starts", listOf("displaced"), player.retired)
                        started.complete(Unit)
                        awaitCancellation()
                    }

                    override fun cancel() = Unit
                }
        }
        val lane = AudioPlaybackCoordinator(factory, StandardTestDispatcher(testScheduler),
            notificationRoute = { NotificationAudioRoute.MEDIA })
        fun stopCommands() = connection.sent.map(::JSONObject).filter { it.optString("type") == "panel_assistant/voice_stream_stop" }
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            connection.inbound.trySend(sendspin("already sending", false, "displaced"))
            runCurrent()

            assertTrue(lane.submitStreamForGeneration("displaced") != null)
            assertTrue(lane.submitNotification(Any(), null, critical = false) { true } != null)
            runCurrent()

            val stop = stopCommands().single()
            assertEquals("displaced", stop.getString("stream_id"))
            assertEquals("opaque-session", stop.getString("session"))
            assertTrue(started.isCompleted)
            connection.inbound.trySend(sendspin("still arriving", false, "displaced"))
            runCurrent()
            assertEquals(listOf("displaced"), player.retired)
            assertEquals("displaced", player.receivedStreamIds.last())
            assertEquals(false to "still arriving", player.received.last())

            // Replacing an intake for the same stream ID must not send a server-side stop.
            assertTrue(lane.submitStreamForGeneration("replacement") != null)
            assertTrue(lane.submitStreamForGeneration("replacement") != null)
            connection.inbound.trySend(sendspin("replacement", false, "replacement"))
            runCurrent()
            assertEquals("replacement", player.receivedStreamIds.last())
            assertEquals(listOf("displaced"), player.retired)
            assertEquals(listOf("displaced"), stopCommands().map { it.getString("stream_id") })
            assertEquals(AudioPlaybackCoordinator.State.ACTIVE, lane.snapshot().state)
            connection.inbound.trySend(streamEnd("replacement", "played", listenAfter = false))
            runCurrent()
            assertEquals(AudioPlaybackCoordinator.State.IDLE, lane.snapshot().state)
        } finally {
            lane.close(1_000L)
            harness.owner.close()
            cache.deleteRecursively()
        }
    }

    @Test fun replacingQueuedSpeechAfterItsWireEndStillRetiresItsLocalSpeaker() = runTest {
        val player = FakePlayer()
        val stream = PanelAssistantVoiceStream(player)
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(connection, voiceStream = stream)
        val cache = Files.createTempDirectory("voice-notification").toFile()
        val lane = AudioPlaybackCoordinator(AudioPlayer.factory(cache, stream), StandardTestDispatcher(testScheduler))
        try {
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            // The server can finish before the local native queue has rendered the speech.
            connection.inbound.trySend(sendspin("queued speech", false, "displaced"))
            connection.inbound.trySend(streamEnd("displaced", "played", listenAfter = true))
            runCurrent()
            val end = io.panelassistant.android.media.VoiceStreamEnd("played", listenAfter = true)
            assertEquals(end, lane.streamEnded("displaced"))

            assertTrue(lane.submitStreamForGeneration("displaced") != null)
            assertTrue(lane.submitStreamForGeneration("successor") != null)
            connection.inbound.trySend(sendspin("next speech", false, "successor"))
            runCurrent()

            assertEquals(listOf("displaced"), player.retired)
            assertEquals(listOf("displaced", "successor"), player.receivedStreamIds)
            assertEquals(end, lane.streamEnded("displaced"))
            assertFalse(connection.sent.map(::JSONObject).any { it.optString("type") == "panel_assistant/voice_stream_stop" })
            assertEquals(AudioPlaybackCoordinator.State.ACTIVE, lane.snapshot().state)
            connection.inbound.trySend(streamEnd("successor", "played", listenAfter = false))
            runCurrent()
        } finally {
            lane.close(1_000L)
            harness.owner.close()
            cache.deleteRecursively()
        }
    }

    @Test fun aHeldStreamIsReleasedWhenItsSessionEnds() = runTest {
        val player = FakePlayer()
        val stream = PanelAssistantVoiceStream(player)
        val connection = FakeConnection(Ha.accepting(capabilities = listOf("voice_stream_session"), voiceStream = streamGrant))
        val harness = harness(connection, voiceStream = stream)
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        val held = async { stream.play("s1") }
        runCurrent()
        connection.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        runCurrent()
        assertEquals(io.panelassistant.android.media.VoiceStreamEnd("failed", listenAfter = false), held.await())
        harness.owner.close()
    }

    @Test fun onlyAnEntryRemovedRefusalReportsThePanelRemoved() = runTest {
        for ((code, expected) in listOf("entry_removed" to 1, "unknown_panel" to 0, "panel_user_mismatch" to 0, "protocol_unsupported" to 0)) {
            var removed = 0
            val harness = harness(repeating = { FakeConnection(Ha.refusing(code)) }, onEntryRemoved = { _, _ -> removed++ })
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(code, expected, removed)
            harness.owner.close()
        }
    }

    @Test fun anEntryRemovedRefusalRetriesSlowlyUntilThePanelIsAddedAgain() = runTest {
        val harness = harness(repeating = { FakeConnection(Ha.refusing("entry_removed")) })
        harness.owner.replaceDemand(DEMAND)
        runCurrent()

        assertTrue(harness.owner.status.slowRetry)
        assertEquals("entry_removed", harness.owner.status.refusal)
        assertEquals(
            PanelAssistantTransportFacts(PanelAssistantTransportPhase.WAITING, "entry_removed"),
            harness.owner.facts(),
        )

        advanceTimeBy(10L * 60_000L)
        runCurrent()
        assertEquals(1, harness.connector.times.size)
        advanceTimeBy(5L * 60_000L)
        runCurrent()
        assertEquals(2, harness.connector.times.size)
        harness.owner.close()
    }

    @Test fun aNetworkNudgeFromBeforeARefusalLeavesTheSlowWaitAloneAndALaterOneEndsIt() = runTest {
        lateinit var harness: Harness
        harness = harness(repeating = {
            FakeConnection { frame, connection ->
                // The network callback can also fire while the first hello is in flight.
                if (harness.connector.times.size == 1) harness.owner.nudge()
                Ha.refusing("protocol_unsupported")(frame, connection)
            }
        })
        // The service registers its network callback at startup, and Android reports the current network at once.
        harness.owner.nudge()
        harness.owner.replaceDemand(DEMAND)
        runCurrent()
        assertEquals(1, harness.connector.times.size)
        assertTrue(harness.owner.status.slowRetry)

        advanceTimeBy(10L * 60_000L)
        runCurrent()
        assertEquals(1, harness.connector.times.size)
        harness.owner.nudge()
        runCurrent()
        assertEquals(2, harness.connector.times.size)
        harness.owner.close()
    }

    @Test fun `only an enrollment refusal counts as Panel Assistant answering`() = runTest {
        for ((code, expected) in listOf("unknown_panel" to 1, "panel_user_mismatch" to 1, "unknown_command" to 0, "protocol_unsupported" to 0)) {
            var answered = 0
            val harness = harness(FakeConnection(Ha.refusing(code)), onConnected = { answered++ })
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(code, expected, answered)
            harness.owner.close()
        }
    }

    @Test fun everyRefusalIsReportedByItsCode() = runTest {
        for (code in listOf("unknown_panel", "unknown_command", "panel_user_mismatch", "protocol_unsupported", "invalid_format")) {
            val harness = harness(FakeConnection(Ha.refusing(code)))
            harness.owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(code, harness.owner.status.refusal)
            harness.owner.close()
        }
    }

    // ---- harness ---------------------------------------------------------------------------------

    /** Runs every command at once with [result]; approvals stay pending. */
    private class FakeManagement : PanelAssistantManagement {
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

    private class ImmediateSink(private val result: PanelAssistantCommandResult = PanelAssistantCommandResult.Applied) :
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

    private class Shadow(initial: List<String>) {
        val keys = initial.toMutableList()
        val unsupported = mutableListOf<String>()
        val reporter = PanelAssistantStateReporter(log = {})
        private val bound = reporter.bindShape { PanelAssistantChannelShape(keys.toList(), unsupported.toList()) }

        fun sink(channel: String, payload: String) = bound(channel, io.panelassistant.android.state.StateConverger.Observation.Known(payload))
        fun sink(channel: String, observation: io.panelassistant.android.state.StateConverger.Observation.Reportable) =
            bound(channel, observation)
    }

    private class Harness(val owner: PanelAssistantTransportOwner, val connector: FakeConnector, val forces: List<Boolean>) {
        var credential: HaAuthOwner = OWNER
        var session: (() -> HaApiSession)? = null
        var routeCurrent = true
    }

    private fun TestScope.harness(
        vararg script: Any,
        repeating: (() -> FakeConnection)? = null,
        repeatingFailure: (() -> Exception)? = null,
        shadow: PanelAssistantStateReporter? = null,
        observeForHello: suspend () -> Boolean = { true },
        commands: PanelAssistantCommandSink? = null,
        management: PanelAssistantManagement? = null,
        onConnected: () -> Unit = {},
        onLifecycleNotice: (io.panelassistant.android.sensors.HaLifecycleNotice) -> Unit = {},
        onLifecycleAuthenticated: () -> Unit = {},
        onLifecycleDisconnected: () -> Unit = {},
        onLifecycleRetired: () -> Unit = {},
        log: (String) -> Unit = {},
        voiceStream: PanelAssistantVoiceStream? = null,
        clock: (() -> Long)? = null,
        addresses: () -> List<String> = { emptyList() },
        screenAccess: () -> JSONObject? = { null },
        onConnection: (HaApiSession, PanelAssistantSession) -> Boolean = { _, _ -> true },
        checkPreferred: suspend () -> Boolean = { false },
        onTransportFailure: (HaConnectionRoute) -> Unit = {},
        isManagedRoute: (HaConnectionRoute) -> Boolean = { false },
        logs: PanelAssistantLogs? = null,
        notifications: PanelNotificationSink? = null,
        notificationAudio: PanelNotificationAudioSink? = null,
        notificationAudioAllowed: () -> Boolean = { true },
        retireNotificationAudio: (Any) -> Unit = {},
        filterReporter: PanelAssistantFilterReporter? = null,
        onEntryRemoved: (HaApiSession, String?) -> Unit = { _, _ -> },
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
            onConnection = onConnection,
            checkPreferred = checkPreferred,
            onTransportFailure = onTransportFailure,
            isManagedRoute = isManagedRoute,
            onEntryRemoved = onEntryRemoved,
            onConnected = onConnected,
            onLifecycleNotice = onLifecycleNotice,
            onLifecycleAuthenticated = onLifecycleAuthenticated,
            onLifecycleDisconnected = onLifecycleDisconnected,
            onLifecycleRetired = onLifecycleRetired,
            logs = logs,
            notifications = notifications,
            notificationAudio = notificationAudio,
            notificationAudioAllowed = notificationAudioAllowed,
            retireNotificationAudio = retireNotificationAudio,
            filterReporter = filterReporter,
        )
        harness = Harness(owner, connector, forces)
        return harness
    }

    private class FakeConnector(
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
    private class FakeConnection(private val respond: (JSONObject, FakeConnection) -> Unit) :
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

    private object Ha {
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

    private companion object {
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
