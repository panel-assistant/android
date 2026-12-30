package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.DiscoveryResult
import io.panelassistant.android.GuidedSetupPresence
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.setDashboardEntityLearningEnabled
import io.panelassistant.android.setHaConnection
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.accept
import io.ktor.http.ContentType
import io.ktor.http.Parameters
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.recordBuiltinSetupCompletion
import io.panelassistant.android.setHaRefreshedTokenIfOwned
import io.panelassistant.android.setHaSetupHandover
import io.panelassistant.android.setupEntityFilterAnswered
import io.panelassistant.android.setupEverCompleted
import io.panelassistant.android.setupHomeDashboardChosen
import io.panelassistant.android.setupIdentityConfirmed
import io.panelassistant.android.setupRenderAttestation
import io.panelassistant.android.testsupport.packagedCatalogues
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

private const val ASKED_AGAIN = "the Server step again"

class SetupRoutesHttpTest {
    @Test fun `setup reports a session estimate arriving during the scan and its actual completed total`() = withSetup { fixture ->
        val learning = PaneldServer::class.java.getDeclaredField("entityLearning").run {
            isAccessible = true
            get(fixture.server) as EntityLearningManager
        }
        // Keep the fixture runnable on the prior app so this endpoint test proves the missing behavior.
        fun field(name: String, value: Any) = EntityLearningManager::class.java.declaredFields
            .firstOrNull { it.name == name }?.run {
                isAccessible = true
                set(learning, value)
            }
        var expected: Int? = null
        field("expectedEntityTotal", { expected })
        val generation = java.util.concurrent.atomic.AtomicLong(0)
        field("effectGeneration", generation)
        field("scanCounting", true)
        field("scanCountedRows", 1_234)
        testApplication {
            application { fixture.mount(this) }
            suspend fun state() = JSONObject(client.get("/api/v1/setup").bodyAsText())
                .getJSONObject("entity_filter").getJSONObject("learning")
            assertEquals(-1, state().optInt("expected_total", -1))
            expected = 2_000
            assertEquals(2_000, state().optInt("expected_total", -1))
            field("scanCountedRows", 2_100)
            assertEquals("the measured count may exceed its approximate estimate", 2_100, state().getInt("scanned"))
            field("scanCounting", false)
            assertEquals(2_100, state().getInt("catalog"))
            assertEquals(-1, state().getInt("scanned"))
            field("scanCountedRows", 0)
            assertEquals("an empty completed response is an actual zero", 0, state().getInt("catalog"))
            generation.incrementAndGet()
            assertEquals("a completed count belongs to its original target", -1, state().getInt("catalog"))
        }
    }

    @Test fun `a configured builtin panel waiting for render proof needs no setup input`() = withSetup { fixture ->
        fixture.config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
        fixture.config.setHaConnection("http://ha.example", "fixture-token")
        fixture.config.setupIdentityConfirmed = true
        fixture.config.setupHomeDashboardChosen = true
        fixture.config.setupEntityFilterAnswered = true
        fixture.config.setupEverCompleted = true
        BuiltinDashboard.resetRendererPerf()
        try {
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/api/v1/setup")
                assertEquals(HttpStatusCode.OK, response.status)
                val state = JSONObject(response.bodyAsText())
                assertFalse(state.getBoolean("complete"))
                assertEquals("render_proof", state.getString("next"))
                assertFalse(state.getBoolean("needs_user"))
            }
        } finally {
            BuiltinDashboard.resetRendererPerf()
        }
    }

    /**
     * Invariant: the render-proof step counts a built-in frontend connection only for the Home Assistant connection
     * it was made on. After any committed change of address, account or client, it waits for a page of the new
     * connection to connect; a token refresh or an unrelated save keeps it. Excludes a renderer change, whose proof
     * is the built-in renderer's own (the step reads it only while the built-in renderer is chosen).
     *
     * Home Assistant A's page connects as DashboardActivity records it: with the route its page loaded, which the
     * activity has just checked is current under the configuration lock. Configure saves B through the direct
     * settings route, and the setup endpoint is read as the wizard polls it.
     */
    @Test fun `a Configure save of another Home Assistant waits for its own dashboard to connect`() =
        renderProofAcrossConnectionChange { config, configure, setup ->
            val pageA = HaConnectionRoutes.current(config).epoch
            BuiltinDashboard.recordConnected(1_000, pageA)
            assertEquals("control: A's connected page proves A", "satisfied", setup())
            configure(mapOf("ha_url" to "http://b.example", "ha_token" to "b-token"))
            assertEquals("B is not proved by A's page", "in_flight", setup())
            // A's page reports again after the save, before the renderer has replaced it.
            BuiltinDashboard.recordConnected(2_000, pageA)
            assertEquals("A's page still does not prove B", "in_flight", setup())
            BuiltinDashboard.recordConnected(3_000, HaConnectionRoutes.current(config).epoch)
            assertEquals("B's own page proves B", "satisfied", setup())
        }

    @Test fun `a Configure save of another account on the same Home Assistant waits for its dashboard to connect`() =
        renderProofAcrossConnectionChange { config, configure, setup ->
            BuiltinDashboard.recordConnected(1_000, HaConnectionRoutes.current(config).epoch)
            configure(mapOf("ha_token" to "other-account-token"))
            assertEquals("the other account is not proved by the first account's page", "in_flight", setup())
        }

    @Test fun `control a token refresh or an unrelated save keeps the render proof`() =
        renderProofAcrossConnectionChange { config, configure, setup ->
            BuiltinDashboard.recordConnected(1_000, HaConnectionRoutes.current(config).epoch)
            assertTrue(config.setHaRefreshedTokenIfOwned(config.haAuthSnapshot(), "refreshed-access", 4_000_000_000L))
            assertEquals("a token refresh keeps the proof", "satisfied", setup())
            configure(mapOf("friendly_name" to "Renamed panel"))
            assertEquals("an unrelated save keeps the proof", "satisfied", setup())
        }

    /** A configured built-in panel on Home Assistant A, with its saves and the render-proof step's status. */
    private fun renderProofAcrossConnectionChange(
        check: suspend (Config, suspend (Map<String, String>) -> Unit, suspend () -> String) -> Unit,
    ) = withFullReadServer { config, fixture ->
        wireSetup(fixture, config)
        config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
        config.setHaConnection("http://a.example", "a-token")
        config.setupIdentityConfirmed = true
        config.setupHomeDashboardChosen = true
        config.setupEntityFilterAnswered = true
        config.setupEverCompleted = true
        BuiltinDashboard.resetRendererPerf()
        try {
            testApplication {
                application { fixture.mount(this) }
                val configure: suspend (Map<String, String>) -> Unit = { values ->
                    val saved = client.submitForm("/api/v1/config", Parameters.build {
                        values.forEach { (key, value) -> append(key, value) }
                    }) { accept(ContentType.Application.Json) }
                    // Committed; only the renderer reload after it has no renderer here.
                    val applied = JSONObject(saved.bodyAsText()).getJSONArray("applied")
                    assertEquals("Configure commits the save", values.keys, (0 until applied.length()).map(applied::getString).filter { it in values }.toSet())
                }
                val setup: suspend () -> String = {
                    val steps = JSONObject(client.get("/api/v1/setup").bodyAsText()).getJSONArray("steps")
                    (0 until steps.length()).map(steps::getJSONObject)
                        .single { it.getString("stage") == "render_proof" }.getString("status")
                }
                check(config, configure, setup)
            }
        } finally {
            BuiltinDashboard.resetRendererPerf()
        }
    }

    @Test fun `a configured panel with a missing credential still needs setup input`() = withSetup { fixture ->
        fixture.config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
        fixture.config.setHaConnection("http://ha.example", "")
        fixture.config.setupIdentityConfirmed = true
        fixture.config.setupHomeDashboardChosen = true
        fixture.config.setupEntityFilterAnswered = true
        fixture.config.setupEverCompleted = true
        testApplication {
            application { fixture.mount(this) }
            val response = client.get("/api/v1/setup")
            assertEquals(HttpStatusCode.OK, response.status)
            val state = JSONObject(response.bodyAsText())
            assertFalse(state.getBoolean("complete"))
            assertEquals("ha_credentials", state.getString("next"))
            assertTrue(state.getBoolean("needs_user"))
        }
    }

    @Test fun `only the wizard heartbeat marks setup as actively walked`() = withSetup { fixture ->
        try {
            testApplication {
                application { fixture.mount(this) }
                GuidedSetupPresence.noteHeartbeat(Long.MIN_VALUE)
                assertEquals(HttpStatusCode.OK, client.get("/api/v1/setup").status)
                assertFalse(GuidedSetupPresence.activelyWalked(0L))
                val response = client.get("/api/v1/setup") {
                    header(SETUP_PRESENCE_HEADER, SETUP_PRESENCE_ACTIVE)
                }
                assertEquals(HttpStatusCode.OK, response.status)
                assertTrue(GuidedSetupPresence.activelyWalked(0L))
            }
        } finally {
            GuidedSetupPresence.noteHeartbeat(Long.MIN_VALUE)
        }
    }

    @Test fun `paired HTTP setup reads cannot mark guided presence while REST is off`() = withSetup { fixture ->
        val peer = "192.168.50.9"
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
        assertTrue(fixture.config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL),
            InetAddress.getByName(peer),
            fallbackKey = key,
        ))
        assertTrue(fixture.config.restApiAuthorization().off)
        try {
            testApplication {
                application { fixture.server.mount(this) { peer } }
                suspend fun heartbeat() = client.get("/api/v1/setup") {
                    header(SETUP_PRESENCE_HEADER, SETUP_PRESENCE_ACTIVE)
                }

                GuidedSetupPresence.noteHeartbeat(Long.MIN_VALUE)
                assertEquals(HttpStatusCode.OK, client.get("/api/v1/setup").status)
                assertFalse(GuidedSetupPresence.activelyWalked(0L))

                val denied = heartbeat()
                assertFalse("paired status read recorded a wizard heartbeat (${denied.status})", GuidedSetupPresence.activelyWalked(0L))
                assertEquals(HttpStatusCode.Forbidden, denied.status)
                assertEquals("rest_api_off", JSONObject(denied.bodyAsText()).getString("error"))

                val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
                assertTrue(fixture.config.commitRaw(restApi, "true"))
                assertEquals(HttpStatusCode.OK, heartbeat().status)
                assertTrue(GuidedSetupPresence.activelyWalked(0L))
            }
        } finally {
            GuidedSetupPresence.noteHeartbeat(Long.MIN_VALUE)
        }
    }

    @Test fun `over the socket a visible wizard's setup reads keep it actively walked`() = withSetup { fixture ->
        try {
            testApplication {
                application { fixture.mount(this) }
                val ws = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }
                ws.webSocket("/ui") {
                    suspend fun answer(id: String): JSONObject {
                        while (true) {
                            val frame = JSONObject((incoming.receive() as Frame.Text).readText())
                            if (frame.optString("command_id") == id) return frame
                        }
                    }
                    // A one-off read carries presence as an argument, where HTTP carries the header.
                    GuidedSetupPresence.noteHeartbeat(Long.MIN_VALUE)
                    send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "r1").put("op", "setup")
                        .put("args", JSONObject().put("presence", "active")).toString()))
                    assertEquals("applied", answer("r1").getString("outcome"))
                    assertTrue("a one-off read with presence", GuidedSetupPresence.activelyWalked(0L))

                    // The wizard's subscription renews it on every read of the family, not only the first.
                    send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "s1").put("op", "subscribe")
                        .put("args", JSONObject().put("family", "setup").put("presence", "active")).toString()))
                    assertEquals("applied", answer("s1").getString("outcome"))
                    // Its first read has landed once the first update arrives; then clear the heartbeat and
                    // wait for the family's next read (its floor is two seconds) to renew it.
                    withTimeout(5_000) { while (!JSONObject((incoming.receive() as Frame.Text).readText()).has("subscription")) Unit }
                    GuidedSetupPresence.noteHeartbeat(Long.MIN_VALUE)
                    val deadline = System.nanoTime() + 6_000_000_000L
                    while (!GuidedSetupPresence.activelyWalked(0L) && System.nanoTime() < deadline) Thread.sleep(100)
                    assertTrue("a later read of the subscription renewed it", GuidedSetupPresence.activelyWalked(0L))
                }
            }
        } finally {
            GuidedSetupPresence.noteHeartbeat(Long.MIN_VALUE)
        }
    }

    @Test fun `setup polling exposes stored choices without answering them`() = withSetup { fixture ->
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.get("/api/v1/setup")
                assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
                assertEquals("no-store", response.headers["Cache-Control"])
                val state = JSONObject(response.bodyAsText())
                assertEquals("contract-panel", state.getJSONObject("panel").getString("id"))
                assertEquals(false, state.getJSONObject("home_dashboard").getBoolean("answered"))
                assertEquals(false, state.getJSONObject("entity_filter").getBoolean("answered"))
                assertTrue(state.getJSONObject("entity_filter").getBoolean("counting"))
                assertTrue(state.getJSONObject("handover").getBoolean("supported"))
                assertTrue(state.getJSONObject("handover").getBoolean("alternates"))
                assertFalse(state.has("config_hash"))
            }
        }
        assertFalse(fixture.config.setupIdentityConfirmed)
        assertFalse(fixture.config.setupHomeDashboardChosen)
        assertFalse(fixture.config.setupEntityFilterAnswered)
    }

    @Test fun `identity acceptance persists without changing the panel name`() = withSetup { fixture ->
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.post("/api/v1/setup/identity")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("{\"ok\":true}", response.bodyAsText())
                assertTrue(fixture.config.setupIdentityConfirmed)
                assertEquals("contract-panel", fixture.config.panelId)
            }
        }
    }

    @Test fun `accepting the default dashboard records an answer without enabling the filter`() = withSetup { fixture ->
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.post("/api/v1/setup/home-dashboard")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("{\"ok\":true}", response.bodyAsText())
                assertTrue(fixture.config.setupHomeDashboardChosen)
                assertEquals("", fixture.config.homeDashboard)
                assertFalse(fixture.config.dashboardEntityLearningEnabled)
            }
        }
    }

    @Test fun `dashboard setup reasks after a failed answer write and persists a successful retry`() {
        val writer = Executors.newSingleThreadExecutor()
        try {
            withRouteConfig { config, persistence, _, _ ->
                withSetup(configOverride = config) { fixture ->
                    assertTrue(config.applyBatch {
                        config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
                        config.setupIdentityConfirmed = true
                        config.setHaConnection("http://ha.example", "fixture-token")
                        config.setHomeDashboard("/dashboard-wall")
                        config.setDashboardEntityLearningEnabled(true)
                    })
                    fun reopened() = Config(SqliteStatePreferences(persistence, writer))
                    testApplication {
                        application { fixture.mount(this) }
                        suspend fun setup() = JSONObject(client.get("/api/v1/setup").bodyAsText())
                        val before = setup()
                        assertEquals("home_dashboard", before.getString("next"))
                        assertEquals("/dashboard-wall", before.getJSONObject("home_dashboard").getString("value"))
                        assertFalse(before.getJSONObject("home_dashboard").getBoolean("answered"))

                        persistence.failWrites = true
                        val failure = client.post("/api/v1/setup/home-dashboard")
                        val afterFailure = setup()
                        val storedAfterFailure = reopened()
                        assertEquals(
                            listOf(HttpStatusCode.InternalServerError, "home_dashboard", false, false),
                            listOf(
                                failure.status,
                                afterFailure.getString("next"),
                                afterFailure.getJSONObject("home_dashboard").getBoolean("answered"),
                                storedAfterFailure.setupHomeDashboardChosen,
                            ),
                        )
                        assertEquals("/dashboard-wall", storedAfterFailure.homeDashboard)

                        persistence.failWrites = false
                        val retry = client.post("/api/v1/setup/home-dashboard")
                        assertEquals(HttpStatusCode.OK, retry.status)
                        assertEquals("{\"ok\":true}", retry.bodyAsText())
                        assertTrue(setup().getJSONObject("home_dashboard").getBoolean("answered"))
                        val storedAfterRetry = reopened()
                        assertTrue(storedAfterRetry.setupHomeDashboardChosen)
                        assertEquals("/dashboard-wall", storedAfterRetry.homeDashboard)
                    }
                }
            }
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun `declining filtering records the answer for a foreign renderer without launching it`() = withSetup { fixture ->
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.post("/api/v1/setup/entity-filter")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("{\"ok\":true}", response.bodyAsText())
                assertTrue(fixture.config.setupEntityFilterAnswered)
                assertFalse(fixture.config.dashboardEntityLearningEnabled)
            }
        }
    }

    @Test fun `attestation cannot complete first setup before its unanswered questions`() = withSetup { fixture ->
        fixture.config.setDashboardPackage("builtin")
        fixture.config.setupIdentityConfirmed = true
        fixture.config.setupHomeDashboardChosen = false
        fixture.config.setHaConnection("http://initial.example", "fixture-token")
        testApplication {
            application { fixture.mount(this) }
            assertEquals(HttpStatusCode.OK, client.post("/api/v1/setup/attest").status)
            assertFalse(fixture.config.setupEverCompleted)
        }
    }

    @Test fun `render attestation completes the journey only for its current endpoint`() = withSetup { fixture ->
        fixture.config.setHaConnection("http://initial.example", "fixture-token")
        testApplication {
            application { fixture.mount(this) }
            repeat(2) {
                val response = client.post("/api/v1/setup/attest")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("{\"ok\":true}", response.bodyAsText())
                assertTrue(fixture.config.setupEverCompleted)
                assertTrue(fixture.config.setupRenderAttestation.isNotBlank())
                assertTrue(JSONObject(client.get("/api/v1/setup").bodyAsText()).getBoolean("complete"))
            }
            fixture.config.setHaConnection("http://changed.example", "fixture-token")
            val state = JSONObject(client.get("/api/v1/setup").bodyAsText())
            assertFalse(state.getBoolean("complete"))
            assertTrue(state.getBoolean("repair"))
            val steps = state.getJSONArray("steps")
            val proof = (0 until steps.length()).map { steps.getJSONObject(it) }
                .single { it.getString("stage") == "render_proof" }
            assertEquals("blocked", proof.getString("status"))
        }
    }

    @Test fun `the finished journey says the panel is listening only while voice is on and not muted`() {
        fun voiceOn(microphone: Boolean = true, enabled: Boolean = true, muted: Boolean = false, attested: Boolean = true): Boolean {
            var on = false
            withSetup(microphoneOffered = microphone) { fixture ->
                val config = fixture.config
                config.setHaConnection("http://ha.example", "fixture-token")
                config.setRaw(requireNotNull(SettingsRegistry.spec("voice_enabled")), enabled.toString())
                config.setRaw(requireNotNull(SettingsRegistry.spec("microphone_mute")), muted.toString())
                testApplication {
                    application { fixture.mount(this) }
                    if (attested) client.post("/api/v1/setup/attest")
                    val state = JSONObject(client.get("/api/v1/setup").bodyAsText())
                    assertEquals(attested, state.getBoolean("complete"))
                    on = state.getBoolean("voice_on")
                }
            }
            return on
        }
        assertTrue(voiceOn())
        assertFalse(voiceOn(microphone = false))
        assertFalse(voiceOn(enabled = false))
        assertFalse(voiceOn(muted = true))
        assertFalse(voiceOn(attested = false))
    }

    @Test fun `a panel Panel Assistant handed over goes from identity straight to the render proof`() = withSetup { fixture ->
        fixture.config.setHaSetupHandover(true)
        fixture.config.setHaConnection("http://ha.example", "fixture-token")
        testApplication {
            application { fixture.mount(this) }
            client.post("/api/v1/setup/identity")
            val state = JSONObject(client.get("/api/v1/setup").bodyAsText())
            assertEquals("render_proof", state.getString("next"))
            client.post("/api/v1/setup/attest")
            assertTrue(JSONObject(client.get("/api/v1/setup").bodyAsText()).getBoolean("complete"))
        }
    }

    @Test fun `a builtin panel below the engine floor is told its engine, the floor and its model's update steps`() =
        withSetup(webView = PanelInfo.WebViewStatus("com.android.webview 83.0.4103.120", tooOld = true, engineMajor = 83)) { fixture ->
            fixture.config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
            fixture.config.setupIdentityConfirmed = true
            testApplication {
                application { fixture.mount(this) }
                val state = JSONObject(client.get("/api/v1/setup").bodyAsText())
                assertEquals("ha_url", state.getString("next"))
                val webView = state.getJSONObject("webview")
                assertEquals(83, webView.getInt("found"))
                assertEquals(PanelHealth.MIN_CHROMIUM, webView.getInt("needed"))
                assertEquals("Tuya TPA10", webView.getString("model"))
                assertFalse(webView.getBoolean("play"))
                assertEquals("https://panel-assistant.io/go/docs?page=hardware/tpa10#webview-update-this-first", webView.getString("steps"))
            }
        }

    @Test fun `a panel of unknown model below the engine floor is sent to the update guide, unnamed`() =
        withSetup(
            webView = PanelInfo.WebViewStatus("com.android.webview 107.0.5304.105", tooOld = true, engineMajor = 107),
            profileId = "generic",
        ) { fixture ->
            fixture.config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
            fixture.config.setupIdentityConfirmed = true
            testApplication {
                application { fixture.mount(this) }
                val webView = JSONObject(client.get("/api/v1/setup").bodyAsText()).getJSONObject("webview")
                assertEquals(107, webView.getInt("found"))
                assertEquals("", webView.getString("model"))
                assertEquals("https://panel-assistant.io/go/update-webview", webView.getString("steps"))
            }
        }

    @Test fun `a builtin panel with a current engine goes on to the Home Assistant address without engine facts`() =
        withSetup(webView = PanelInfo.WebViewStatus("com.android.webview 138.0.7204.63", tooOld = false, engineMajor = 138)) { fixture ->
            fixture.config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
            fixture.config.setupIdentityConfirmed = true
            testApplication {
                application { fixture.mount(this) }
                val state = JSONObject(client.get("/api/v1/setup").bodyAsText())
                assertEquals("ha_url", state.getString("next"))
                assertFalse(state.has("webview"))
            }
        }

    /**
     * Invariant: `/health` `setup_complete` alone says that first setup is finished, and only a dashboard shown (or
     * confirmed by a person) sets it. `/api/v1/setup` `complete` says only that the wizard has no question left. While
     * the first waits on a web viewer below the floor, the setup document names that viewer.
     */
    @Test fun `a viewer below the floor leaves nothing to ask while setup is not finished, and is named`() =
        withSetup(webView = PanelInfo.WebViewStatus("com.android.webview 107.0.5304.105", tooOld = true, engineMajor = 107)) { fixture ->
            initializeHealth(fixture)
            val config = fixture.config
            config.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
            config.setHaConnection("http://ha.example", "fixture-token")
            config.setupIdentityConfirmed = true
            config.setupHomeDashboardChosen = true
            config.setupEntityFilterAnswered = true
            BuiltinDashboard.resetRendererPerf()
            try {
                testApplication {
                    application { fixture.mount(this) }
                    val state = JSONObject(client.get("/api/v1/setup").bodyAsText())
                    val health = client.get("/health").bodyAsText()
                    assertTrue(state.getBoolean("complete"))
                    assertTrue(health, health.contains(" setup_complete=0 "))
                    val steps = state.getJSONArray("steps")
                    val proof = (0 until steps.length()).map(steps::getJSONObject).single { it.getString("stage") == "render_proof" }
                    assertEquals("unknown", proof.getString("status"))
                    assertEquals("webview_too_old", proof.getString("detail"))
                    // The dashboard connecting is what finishes setup, whatever the engine's version.
                    BuiltinDashboard.recordConnected(1_000, HaConnectionRoutes.current(config).epoch)
                    config.recordBuiltinSetupCompletion()
                    assertTrue(client.get("/health").bodyAsText().contains(" setup_complete=1 "))
                    // A restart drops the proof, not the fact that setup finished.
                    BuiltinDashboard.resetRendererPerf()
                    val restarted = JSONObject(client.get("/api/v1/setup").bodyAsText())
                    assertTrue(restarted.getBoolean("complete"))
                    assertFalse(restarted.getBoolean("repair"))
                    assertTrue(client.get("/health").bodyAsText().contains(" setup_complete=1 "))
                }
            } finally {
                BuiltinDashboard.resetRendererPerf()
            }
        }

    /**
     * The Server step asks for "The address you open Home Assistant at". The address bar of an open Home Assistant
     * always carries a dashboard path, so a pasted address must either be refused there or still lead to the sign-in.
     * Driven as the wizard does: save the address, read the journey, start the sign-in from the address the journey
     * shows, and open the page the panel sends the browser to.
     */
    @Test fun `an address pasted from an open dashboard is refused or still reaches the Home Assistant sign-in`() {
        val landed = signInFromTypedAddress(haBasePath = "", typedPath = "/lovelace/0")
        assertTrue(
            "setup accepted the pasted address and then opened $landed instead of the Home Assistant sign-in",
            landed.startsWith(ASKED_AGAIN) || landed == "/auth/authorize 200",
        )
    }

    @Test fun `a pasted dashboard link under a server prefix stays on the Server step`() {
        assertTrue(signInFromTypedAddress("/ha", "/ha/dashboard-kitchen/home").startsWith(ASKED_AGAIN))
    }

    @Test fun `a dashboard with a custom address stays on the Server step`() {
        assertTrue(signInFromTypedAddress("", "/wall-panel/home").startsWith(ASKED_AGAIN))
    }

    @Test fun `revisiting Server before signing in keeps the last server when a dashboard address is pasted`() {
        assertTrue(signInFromTypedAddress("", "/wall-panel/home", revisiting = true).startsWith(ASKED_AGAIN))
    }

    @Test fun `a server prefix can have the same name as a dashboard`() =
        assertEquals("/dashboard-house/auth/authorize 200", signInFromTypedAddress("/dashboard-house", "/dashboard-house"))

    @Test fun `a temporary proxy error does not rule out a server prefix`() =
        assertEquals("/ha/auth/authorize 200", signInFromTypedAddress("/ha", "/ha", providersUnavailable = true))

    @Test fun `control a plain address reaches the Home Assistant sign-in`() =
        assertEquals("/auth/authorize 200", signInFromTypedAddress(haBasePath = "", typedPath = ""))

    @Test fun `control Home Assistant served under a base path reaches its sign-in`() =
        assertEquals("/ha/auth/authorize 200", signInFromTypedAddress(haBasePath = "/ha", typedPath = "/ha"))

    /**
     * Types this Home Assistant's address with [typedPath] at the Server step and presses "Sign in from this browser".
     * Returns the path and status Home Assistant was asked for, or [ASKED_AGAIN] with the answer to the save while
     * the Server step still wants an address.
     */
    private fun signInFromTypedAddress(
        haBasePath: String,
        typedPath: String,
        providersUnavailable: Boolean = false,
        revisiting: Boolean = false,
    ): String {
        val opened = CopyOnWriteArrayList<String>()
        val homeAssistant = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                val (status, type, body) = when {
                    path == "$haBasePath/auth/providers" && providersUnavailable -> Triple(503, "text/html", "Unavailable")
                    path == "$haBasePath/auth/providers" ->
                        Triple(200, "application/json", """{"providers":[{"name":"Home Assistant Local","id":null,"type":"homeassistant"}]}""")
                    path == "$haBasePath/auth/authorize" -> Triple(200, "text/html", "<ha-authorize></ha-authorize>")
                    path.startsWith("$haBasePath/lovelace/") -> Triple(200, "text/html", "<home-assistant></home-assistant>")
                    else -> Triple(404, "text/plain", "404: Not Found")
                }
                if (path != "$haBasePath/auth/providers") opened += "$path $status"
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", type)
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        var landed = ""
        try {
            withFullReadServer { config, fixture ->
                wireSetup(fixture, config)
                // Let the post-commit renderer request complete without launching a real activity.
                fixtureSetField(fixture.server, "system", SystemController(FakeSystemEnv(), FakeRootShell(), FakeDaemon(), sdkInt = 27))
                fixtureSetField(fixture.server, "haOAuth", HaOAuthRuntime(
                    config,
                    { packagedCatalogues() },
                    { _, _, _ -> error("Unexpected OAuth exchange") },
                    AutoBrightnessHttpApi.UNAVAILABLE,
                    { _, _, _, _ -> error("Unexpected OAuth commit") },
                    { true },
                ))
                // A new panel has no stored choice of dashboard app, which means the built-in one.
                config.setDashboardPackage("")
                config.setupIdentityConfirmed = true
                testApplication {
                    application { fixture.mount(this) }
                    suspend fun serverStep(): JSONObject {
                        val steps = JSONObject(client.get("/api/v1/setup").bodyAsText()).getJSONArray("steps")
                        return (0 until steps.length()).map(steps::getJSONObject).single { it.getString("stage") == "ha_url" }
                    }
                    assertEquals("the wizard starts at the Server step", "blocked", serverStep().getString("status"))
                    val origin = "http://127.0.0.1:${homeAssistant.address.port}"
                    if (revisiting) {
                        assertTrue(config.setHaConnection(origin, null))
                        assertEquals(origin, serverStep().getString("detail"))
                    }
                    val saved = client.submitForm("/api/v1/config", Parameters.build {
                        append("ha_url", "$origin$typedPath")
                    }) { accept(ContentType.Application.Json) }
                    val server = serverStep()
                    if (saved.status == HttpStatusCode.BadRequest) {
                        if (revisiting) assertEquals(origin, server.getString("detail"))
                        else assertEquals("blocked", server.getString("status"))
                        landed = "$ASKED_AGAIN: ${saved.status} ${saved.bodyAsText()}"
                        return@testApplication
                    }
                    assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
                    assertEquals("satisfied", server.getString("status"))
                    opened.clear()
                    val start = client.submitForm("/api/v1/ha/oauth/start", Parameters.build {
                        append("ha_url", server.getString("detail"))
                        append("ui_locale", "en")
                        append("return_surface", "setup")
                        append("preserve_explicit_english", "0")
                    }) { header(HttpHeaders.Host, "127.0.0.1:8888") }
                    assertEquals(start.bodyAsText(), HttpStatusCode.OK, start.status)
                    val page = URL(JSONObject(start.bodyAsText()).getString("authorization_url")).openConnection() as HttpURLConnection
                    page.instanceFollowRedirects = false
                    page.responseCode
                    page.disconnect()
                    landed = opened.single()
                }
            }
        } finally {
            BuiltinDashboard.consumeSupersededReload()
            homeAssistant.stop(0)
        }
        return landed
    }

    private fun withSetup(
        webView: PanelInfo.WebViewStatus = PanelInfo.WebViewStatus("unknown", tooOld = false),
        profileId: String = "tpa10",
        configOverride: Config? = null,
        microphoneOffered: Boolean = false,
        block: (PaneldServerHttpFixture) -> Unit,
    ) {
        PaneldServerHttpFixture().use { fixture ->
            wireSetup(fixture, configOverride ?: fixture.config, webView, profileId, microphoneOffered)
            block(fixture)
        }
    }

    /** The setup collaborators these tests read through [PaneldServer]: renderer, learning, profile and setup state. */
    private fun wireSetup(
        fixture: PaneldServerHttpFixture,
        config: Config,
        webView: PanelInfo.WebViewStatus = PanelInfo.WebViewStatus("unknown", tooOld = false),
        profileId: String = "tpa10",
        microphoneOffered: Boolean = false,
    ) {
        run {
            config.setDashboardPackage("com.example.dashboard")
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Contract panel")
            val system = SystemController(object : SystemEnv {
                override val ownPackage = "io.github.maxlyth.hapaneld"
                override fun isInstalled(pkg: String) = pkg == "com.example.dashboard"
                override fun launchComponent(pkg: String): String? = error("Unexpected launch")
                override fun homeActivities(): List<ActivityRef> = emptyList()
                override fun defaultHome(): ActivityRef? = null
                override fun directStart(component: String) = error("Unexpected launch")
            })
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
                isAccessible = true
                get(null) as Unsafe
            }
            val learning = unsafe.allocateInstance(EntityLearningManager::class.java) as EntityLearningManager
            fixtureSetField(learning, "config", config)
            fixtureSetField(learning, "effectGeneration", java.util.concurrent.atomic.AtomicLong())
            val profile = Proxy.newProxyInstance(
                DeviceProfile::class.java.classLoader,
                arrayOf(DeviceProfile::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getSoc", "getRecommendedWebView" -> null
                    "getId" -> profileId
                    "getDisplayName" -> if (profileId == "generic") "Unknown panel" else "Tuya TPA10"
                    "getManufacturer" -> "Profile maker"
                    "getModel" -> "Profile model"
                    else -> error("Unexpected profile read: ${method.name}")
                }
            } as DeviceProfile
            fun field(name: String, value: Any) {
                PaneldServer::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .set(fixture.server, value)
            }
            field("system", system)
            field("entityLearning", learning)
            field("profile", profile)
            field("lastHaDiscovery", DiscoveryResult())
            val context = PaneldServer::class.java.getDeclaredField("appContext").run {
                isAccessible = true
                get(fixture.server) as android.content.Context
            }
            field("setupState", SetupState(
                config, system, learning, profile, context, { 0 },
                { DiscoveryResult() }, { webView },
                { system.resolveDashboard(config.dashboardPackage) == SystemController.BUILTIN_DASHBOARD },
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job().apply { cancel() }),
                io.panelassistant.android.util.RendererPreparationCoordinator(
                    builtinPackage = "builtin",
                    state = { error("Unexpected renderer preparation") },
                    borrow = { null },
                    persist = { error("Unexpected renderer persistence") },
                ),
                { microphoneOffered },
            ))
        }
    }
}
