package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.LoopbackHa
import io.panelassistant.android.haRouteEpoch
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.commitHttpLiveSetting
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.LOCAL_ENTITY_FILTER_WRITE_KEYS
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboardEntityOverrides
import io.panelassistant.android.servedEntityFilterState
import io.panelassistant.android.setDashboardEntityOverrides
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.dashboardEntityTargetKey
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.setHaClientId
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.setHaTokenExpiry
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.util.BorrowedRendererSettings
import io.panelassistant.android.util.ConfigUpgradeBackup
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import io.panelassistant.android.util.InstallProgress
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class ConfigBundleRoutesTest {
    @Test fun `central only refuses conflicting legacy imports and revisions before writing other settings`() {
        assumeTrue(BuildConfig.ENTITY_FILTER_CENTRAL_ONLY)
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val legacy = ConfigBundle.fromValues(mapOf(
                "dashboard_entity_learning" to "false", "friendly_name" to "Legacy panel",
            ))
            val revision = RevisionStore(fixture.directory).snapshot(legacy)
            assertTrue(config.dashboardEntityLearningEnabled)
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val before = client.get("/api/v1/config/revisions").bodyAsText()
                val imported = client.post("/api/v1/config/import") { setBody(legacy.serialize()) }
                val restored = client.post("/api/v1/config/revisions/$revision/restore")
                for (refused in listOf(imported, restored)) {
                    val body = JSONObject(refused.bodyAsText())
                    assertEquals(body.toString(), HttpStatusCode.Conflict, refused.status)
                    assertEquals(0, body.getJSONArray("applied").length())
                    assertTrue(body.getJSONArray("errors").getString(0).contains("dashboard_entity_learning"))
                }
                assertEquals("Contract panel", config.friendlyName)
                assertTrue(config.dashboardEntityLearningEnabled)
                assertEquals(before, client.get("/api/v1/config/revisions").bodyAsText())

                val compatible = client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(legacy.values + ("dashboard_entity_learning" to "true")).serialize())
                }
                assertEquals(compatible.bodyAsText(), HttpStatusCode.OK, compatible.status)
                assertEquals("Legacy panel", config.friendlyName)
                assertTrue(config.dashboardEntityLearningEnabled)
            }
        }
    }

    @Test fun `settings rollback keeps server selection scoped to the current HA account`() {
        assumeTrue(BuildConfig.ENTITY_FILTER_CENTRAL_ONLY)
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val url = "http://ha.example:8123"
            assertTrue(config.setHaConnection(url, "first-account"))
            config.setHomeDashboard("/lovelace")
            val instance = requireNotNull(config.prepareDashboardEntityInstance(url, "/lovelace", "test-ha"))
            fun serve(ids: List<String>) {
                assertEquals(ServedEntityFilterStatus.APPLIED, config.commitServedEntityFilter(
                    instance, ids, EntityFilterProtocol.hash(ids), expectedFirstTarget = config.dashboardEntityTargetKey,
                ).status)
                assertEquals(ids, config.dashboardEntityFilterIds)
            }

            serve(listOf("sensor.first_account"))
            testApplication {
                application { mountConfigBundleRoutes(fixture, readEntityBackup = ::planEntityBackup) }
                val imported = client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Changed panel")).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
                val revision = JSONArray(client.get("/api/v1/config/revisions").bodyAsText()).getJSONObject(0).getLong("id")
                val restore = "/api/v1/config/revisions/$revision/restore"

                assertTrue(config.setHaConnection(url, "second-account"))
                val beforeSelection = client.post(restore)
                assertEquals(beforeSelection.bodyAsText(), HttpStatusCode.OK, beforeSelection.status)
                assertEquals("Contract panel", config.friendlyName)
                assertEquals("second-account", config.haToken)
                assertFalse(config.dashboardEntityServerManaged)
                assertTrue(config.dashboardEntityFilterIds.isEmpty())

                val current = listOf("sensor.second_account")
                serve(current)
                val afterSelection = client.post(restore)
                assertEquals(afterSelection.bodyAsText(), HttpStatusCode.OK, afterSelection.status)
                assertTrue(config.dashboardEntityServerManaged)
                assertEquals(current, config.dashboardEntityFilterIds)
            }
        }
    }

    @Test fun `an opt-out refuses a Visit import still waiting for the configuration lane`() {
        withFullReadServer { config, fixture ->
            activateManagedRestPolicy(config)
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            assertTrue(config.commitRaw(restApi, "true"))
            val before = config.friendlyName
            val renderer = PaneldServer::class.java.getDeclaredField("rendererPreparation").apply {
                isAccessible = true
            }.get(fixture.server) as RendererPreparationCoordinator
            val observations = PaneldServer::class.java.getDeclaredField("managementObservations").apply {
                isAccessible = true
            }.get(fixture.server) as ManagementObservations
            val observedHardware = requireNotNull(observations.snapCache.peek())
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = CompletableFuture.runAsync {
                renderer.transaction {
                    locked.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                }
            }
            var peer = "192.168.50.20"
            try {
                assertTrue(locked.await(10, TimeUnit.SECONDS))
                testApplication {
                    application { fixture.server.mount(this) { peer } }
                    val browser = createClient { install(WebSockets) }
                    fun importCommand(id: String, name: String): Frame.Text {
                        val body = ConfigBundle.fromValues(mapOf("friendly_name" to name)).serialize()
                        return Frame.Text(JSONObject().put("kind", "manage").put("op", "config.import")
                            .put("command_id", id).put("args", JSONObject().put("body", body)).toString())
                    }
                    browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                        send(importCommand("revoked", "Revoked Visit import"))
                        try {
                            // The named route has reserved its mutation ticket and is waiting for the held renderer lock.
                            withTimeout(10_000) {
                                while (InstallProgress.whileIdle { true } != null) delay(5)
                            }
                            assertTrue(config.commitRaw(restApi, "false"))
                        } finally {
                            release.countDown()
                        }
                        val refused = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                        assertEquals("revoked", refused.getString("command_id"))
                        assertEquals(refused.toString(), 403, refused.optInt("status"))
                        assertEquals("rest_api_off", refused.getJSONObject("result").getString("error"))
                        assertEquals(before, config.friendlyName)

                        assertTrue(config.commitRaw(restApi, "true"))
                        send(importCommand("fresh", "Fresh opted-in import"))
                        val applied = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                        assertEquals(applied.toString(), "applied", applied.getString("outcome"))
                        assertEquals("Fresh opted-in import", config.friendlyName)
                    }
                    assertTrue(config.commitRaw(restApi, "false"))
                    // The successful import invalidated this fixture's snapshot. There is no panel to probe.
                    observations.snapCache.set(observedHardware)
                    peer = "127.0.0.1"
                    browser.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                        send(importCommand("local", "Local import with REST off"))
                        val applied = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                        assertEquals(applied.toString(), "applied", applied.getString("outcome"))
                        assertEquals("Local import with REST off", config.friendlyName)
                    }
                }
            } finally {
                release.countDown()
                holder.get(20, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun `an opt-out refuses an HTTP import still waiting for the configuration lane`() =
        checkHttpConfigGrant("Fresh HTTP import") {
            {
                client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Fresh HTTP import")).serialize())
                }
            }
        }

    @Test fun `an opt-out refuses an HTTP revision rollback still waiting for the configuration lane`() =
        checkHttpConfigGrant("Saved revision") { revisions ->
            val revision = revisions.snapshot(ConfigBundle.fromValues(mapOf("friendly_name" to "Saved revision")))
            val restore: suspend ApplicationTestBuilder.() -> HttpResponse = {
                client.post("/api/v1/config/revisions/$revision/restore")
            }
            restore
        }

    private fun checkHttpConfigGrant(
        expectedName: String,
        prepare: (RevisionStore) -> suspend ApplicationTestBuilder.() -> HttpResponse,
    ) = withFullReadServer { config, fixture ->
        activateManagedRestPolicy(config)
        val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
        assertTrue(config.commitRaw(restApi, "true"))
        val before = config.friendlyName
        // The full-read mount shares the production server's own revision store, not one under the fixture directory.
        val revisions = PaneldServer::class.java.getDeclaredField("revisions").apply {
            isAccessible = true
        }.get(fixture.server) as RevisionStore
        val write = prepare(revisions)
        val originalRevisions = revisions.list()
        val renderer = PaneldServer::class.java.getDeclaredField("rendererPreparation").apply {
            isAccessible = true
        }.get(fixture.server) as RendererPreparationCoordinator
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = CompletableFuture.runAsync {
            renderer.transaction {
                locked.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(locked.await(10, TimeUnit.SECONDS))
            testApplication {
                application { fixture.server.mount(this) { "192.168.50.20" } }
                coroutineScope {
                    val pending = async { write() }
                    try {
                        // The handler reserved its mutation ticket and is waiting for the renderer lock.
                        withTimeout(10_000) {
                            while (InstallProgress.whileIdle { true } != null) delay(5)
                        }
                        assertTrue(config.commitRaw(restApi, "false"))
                    } finally {
                        release.countDown()
                    }
                    val refused = pending.await()
                    assertEquals(refused.bodyAsText(), HttpStatusCode.Forbidden, refused.status)
                    assertEquals(RestApiGate.OFF_BODY, refused.bodyAsText())
                    assertEquals(before, config.friendlyName)
                    assertEquals(originalRevisions, revisions.list())
                }
                assertTrue(config.commitRaw(restApi, "true"))
                val fresh = write()
                assertEquals(fresh.bodyAsText(), HttpStatusCode.OK, fresh.status)
                assertEquals(expectedName, config.friendlyName)
                assertTrue(revisions.list().size > originalRevisions.size)
            }
        } finally {
            release.countDown()
            holder.get(20, TimeUnit.SECONDS)
        }
    }

    @Test fun `restoring a revision preserves the managed connection for local and remote callers`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("http://a.test:8123", "a-access"))
            val revision = RevisionStore(fixture.directory).snapshot(ConfigBundle.fromValues(
                mapOf("ha_url" to "http://b.test:8123", "friendly_name" to "Recovered panel"), kind = ConfigBundle.KIND_REVISION,
            ))
            activateManagedRestPolicy(config)
            var peer = "192.0.2.10"
            testApplication {
                application { mountConfigBundleRoutes(fixture, peer = { peer }) }
                val path = "/api/v1/config/revisions/$revision/restore"
                val initial = config.haAuthSnapshot()
                for (address in listOf("192.0.2.10", "127.0.0.1")) {
                    peer = address
                    val restored = client.post(path)
                    assertEquals(restored.bodyAsText(), HttpStatusCode.OK, restored.status)
                    assertEquals("Recovered panel", config.friendlyName)
                    assertEquals(initial, config.haAuthSnapshot())
                }
            }
        }
    }

    @Test fun malformedStoredIntegersExportAndStrictlyReimportWithoutWriting() {
        for (stored in listOf(-50, 50, 23)) PaneldServerHttpFixture().use { fixture ->
            fixture.values["panel_id"] = "contract_panel"
            fixture.values["camera_fps"] = stored
            fixture.values["friendly_name"] = "Contract panel"
            val before = fixture.values.toMap()
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val exported = client.get("/api/v1/config/export")
                assertEquals(HttpStatusCode.OK, exported.status)
                val text = exported.bodyAsText()
                val bundle = requireNotNull(ConfigBundle.parse(text))
                assertEquals(fixture.config.cameraFps.toString(), bundle.values["camera_fps"])
                val preview = client.post("/api/v1/config/import?strict=1&dry_run=1") {
                    setBody(text)
                }
                assertEquals(preview.bodyAsText(), HttpStatusCode.OK, preview.status)
                assertEquals(preview.bodyAsText(), 0, JSONObject(preview.bodyAsText()).getJSONArray("changes").length())
                assertEquals(before, fixture.values)
                // Incoming invalid values are still rejected; only effective reads clamp legacy state.
                val invalid = client.post("/api/v1/config/import?strict=1&dry_run=1") {
                    setBody(ConfigBundle.fromValues(mapOf("camera_fps" to "50")).serialize())
                }
                assertEquals(invalid.bodyAsText(), HttpStatusCode.UnprocessableEntity, invalid.status)
                assertEquals(before, fixture.values)
            }
        }
    }

    @Test fun `a panel holding the retired direct log sink exports and imports without writing it`() {
        val legacy = mapOf<String, Any?>(
            "log_ship_enabled" to true, "log_ship_system_enabled" to false, "log_ship_host" to "collector.lan",
            "log_ship_port" to 1514, "log_ship_protocol" to "syslog-udp",
        )
        for (query in listOf("", "?strict=1", "?mode=fleet")) PaneldServerHttpFixture().use { fixture ->
            fixture.values.putAll(legacy)
            assertTrue(fixture.config.migrateLiveStore())
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val exported = client.get("/api/v1/config/export")
                assertEquals(HttpStatusCode.OK, exported.status)
                val bundle = requireNotNull(ConfigBundle.parse(exported.bodyAsText()))
                assertTrue(bundle.values.keys.toString(), bundle.values.keys.none { it.startsWith("log_ship_") })
                val imported = client.post("/api/v1/config/import$query") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(mapOf(
                        "dark_mode" to "false", "log_ship_enabled" to "false", "log_ship_host" to "other.lan",
                        "log_ship_port" to "514", "log_ship_protocol" to "http",
                    )).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
            }
            assertFalse(fixture.config.darkMode)
            assertEquals("the stored sink is only ever read, never rewritten", legacy, fixture.values.filterKeys { it in legacy })
        }
    }

    @Test fun `fleet import previews portable settings and skips device local and secret ones`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val response = client.post("/api/v1/config/import?mode=fleet&dry_run=1") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(mapOf(
                        "touch_sound" to "false",
                        "panel_id" to "fleet_source",
                        "ha_token" to "source-panel-token",
                    )).serialize())
                }
                val text = response.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, response.status)
                val body = JSONObject(text)
                val skipped = body.optJSONArray("skipped") ?: JSONArray()
                val skippedKeys = (0 until skipped.length()).map { skipped.getString(it) }
                val changes = body.optJSONArray("changes") ?: JSONArray()
                val changedKeys = (0 until changes.length()).map { changes.getJSONObject(it).optString("key") }
                assertTrue(text, "panel_id" in skippedKeys && "ha_token" in skippedKeys)
                assertFalse(text, "panel_id" in changedKeys || "ha_token" in changedKeys)
                assertTrue(text, "touch_sound" in changedKeys)
            }
        }
    }

    @Test fun `revision restore refused by another operation is not reported as restored`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val imported = client.post("/api/v1/config/import") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Imported panel")).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
                assertEquals("Imported panel", fixture.config.friendlyName)
                val revisions = JSONArray(client.get("/api/v1/config/revisions").bodyAsText())
                assertEquals(1, revisions.length())
                val held = requireNotNull(InstallProgress.start("existing owner"))
                try {
                    val restored = client.post("/api/v1/config/revisions/${revisions.getJSONObject(0).getLong("id")}/restore")
                    val text = restored.bodyAsText()
                    assertEquals(text, HttpStatusCode.Conflict, restored.status)
                    assertEquals("database-compatibility-refused", JSONObject(text).optString("status"))
                    assertEquals("Imported panel", fixture.config.friendlyName)
                } finally {
                    InstallProgress.finish(held, "released")
                }
            }
        }
    }

    @Test fun `replaying a revision from before sign-in restores settings and keeps the current credentials`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val url = "http://ha.test:8123"
            assertTrue(config.setHaConnection(url, ""))
            // The name mountConfigBundleRoutes gives the panel before the import.
            val originalName = "Contract panel"
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val imported = client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(mapOf(
                        "friendly_name" to "Imported panel",
                        "ha_url" to url,
                        "ha_token" to "access",
                        "ha_refresh_token" to "refresh",
                        "ha_token_expiry" to "2345678901",
                        "ha_client_id" to "oauth-client",
                    )).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
                assertEquals(HaAuthSnapshot(url, "access", "refresh", 2_345_678_901L, "oauth-client"), config.haAuthSnapshot())
                assertEquals("Imported panel", config.friendlyName)
                val revisions = JSONArray(client.get("/api/v1/config/revisions").bodyAsText())
                val revision = revisions.getJSONObject(0).getLong("id")
                val restored = client.post("/api/v1/config/revisions/$revision/restore")
                val text = restored.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, restored.status)
                assertEquals(originalName, config.friendlyName)
                assertEquals(HaAuthSnapshot(url, "access", "refresh", 2_345_678_901L, "oauth-client"), config.haAuthSnapshot())
                val applied = JSONObject(text).getJSONArray("applied")
                val keys = (0 until applied.length()).map { applied.getString(it) }
                assertTrue(text, "friendly_name" in keys)
                val connection = setOf("ha_url", "ha_token", "ha_refresh_token", "ha_token_expiry", "ha_client_id")
                assertTrue(text, keys.none { it in connection })
            }
        }
    }

    @Test fun `tokenless import omits orphaned provenance from preview and apply`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
            config.setHaRefreshToken("refresh")
            config.setHaTokenExpiry(2_345_678_901L)
            config.setHaClientId("panel-client")
            val before = config.haAuthSnapshot()
            val bundle = ConfigBundle.fromValues(mapOf("ha_client_id" to "source-client", "ha_token_expiry" to "1"))
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val preview = client.post("/api/v1/config/import?dry_run=1") { setBody(bundle.serialize()) }
                val dryRun = JSONObject(preview.bodyAsText())
                val noOp = client.post("/api/v1/config/import") { setBody(bundle.serialize()) }
                val applied = client.post("/api/v1/config/import") {
                    setBody(bundle.copy(values = bundle.values + ("friendly_name" to "Imported panel")).serialize())
                }
                assertEquals(dryRun.toString(), HttpStatusCode.OK, preview.status)
                assertEquals(noOp.bodyAsText(), HttpStatusCode.OK, noOp.status)
                assertEquals(applied.bodyAsText(), HttpStatusCode.OK, applied.status)
                assertEquals(0, dryRun.getJSONArray("changes").length())
                assertEquals(setOf("ha_client_id", "ha_token_expiry"), dryRun.getJSONArray("skipped").let {
                    (0 until it.length()).map(it::getString).toSet()
                })
                assertEquals("no-op", JSONObject(noOp.bodyAsText()).getString("status"))
                val appliedKeys = JSONObject(applied.bodyAsText()).getJSONArray("applied")
                assertEquals(listOf("friendly_name"), (0 until appliedKeys.length()).map(appliedKeys::getString))
                assertEquals("Imported panel", config.friendlyName)
                assertEquals(before, config.haAuthSnapshot())
            }
        }
    }

    @Test fun `orphaned OAuth metadata cannot make an invalid bundle importable`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
            config.setHaClientId("panel-client")
            val before = config.haAuthSnapshot()
            val bundle = ConfigBundle.fromValues(mapOf(
                "ha_url" to "invalid-url",
                "ha_client_id" to "source-client",
            )).serialize()
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val preview = client.post("/api/v1/config/import?dry_run=1") { setBody(bundle) }
                val applied = client.post("/api/v1/config/import") { setBody(bundle) }
                assertEquals(before, config.haAuthSnapshot())
                for (response in listOf(preview, applied)) {
                    val text = response.bodyAsText()
                    assertEquals(text, HttpStatusCode.UnprocessableEntity, response.status)
                    val body = JSONObject(text)
                    assertEquals("rejected", body.getString("status"))
                    assertEquals("ha_client_id", body.getJSONArray("skipped").getString(0))
                    assertTrue(text, body.getJSONArray("errors").getString(0).contains("ha_url"))
                }
            }
        }
    }

    @Test fun `unsupported settings cannot make an invalid bundle importable`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
            val before = config.haAuthSnapshot()
            val kiosk = mapOf("kiosk_lock" to "true")
            val invalid = kiosk + ("ha_url" to "invalid-url")
            testApplication {
                application { mountConfigBundleRoutes(fixture, available = Capabilities()) }
                val responses = listOf("?dry_run=1", "").map { query ->
                    client.post("/api/v1/config/import$query") {
                        setBody(ConfigBundle.fromValues(invalid).serialize())
                    }
                }
                assertEquals(
                    responses.map { it.bodyAsText() }.joinToString(),
                    List(2) { HttpStatusCode.UnprocessableEntity },
                    responses.map { it.status },
                )
                for (response in responses) {
                    val text = response.bodyAsText()
                    val body = JSONObject(text)
                    assertEquals("rejected", body.getString("status"))
                    assertEquals("kiosk_lock", body.getJSONArray("skipped").getString(0))
                    assertTrue(text, body.getJSONArray("warnings").getString(0).contains("this panel does not have it"))
                    assertTrue(text, body.getJSONArray("errors").getString(0).contains("ha_url"))
                }
                assertFalse(config.kioskLock)
                assertEquals(before, config.haAuthSnapshot())
                val noOp = client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(kiosk).serialize())
                }
                assertEquals(noOp.bodyAsText(), HttpStatusCode.OK, noOp.status)
                assertEquals("no-op", JSONObject(noOp.bodyAsText()).getString("status"))
                val partial = client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(invalid + ("friendly_name" to "Imported panel")).serialize())
                }
                assertEquals(partial.bodyAsText(), HttpStatusCode.OK, partial.status)
                assertEquals("partial", JSONObject(partial.bodyAsText()).getString("status"))
                assertEquals("Imported panel", config.friendlyName)
                assertEquals(before, config.haAuthSnapshot())
            }
        }
    }

    @Test fun `same-origin import preserves explicit sign-out clears`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val url = "http://ha.test:8123"
            assertTrue(config.setHaConnection(url, "access"))
            config.setHaRefreshToken("refresh")
            config.setHaTokenExpiry(2_345_678_901L)
            config.setHaClientId("panel-client")
            val before = config.haAuthSnapshot()
            val clears = mapOf("ha_token" to "", "ha_refresh_token" to "", "ha_client_id" to "", "ha_token_expiry" to "0")
            val bundle = ConfigBundle.fromValues(clears + ("ha_url" to url)).serialize()
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val preview = client.post("/api/v1/config/import?dry_run=1") { setBody(bundle) }
                val dryRun = JSONObject(preview.bodyAsText())
                assertEquals(dryRun.toString(), HttpStatusCode.OK, preview.status)
                val changes = dryRun.getJSONArray("changes")
                assertEquals(clears.keys, (0 until changes.length()).map { changes.getJSONObject(it).getString("key") }.toSet())
                assertEquals(0, dryRun.getJSONArray("skipped").length())
                assertEquals(before, config.haAuthSnapshot())

                val applied = client.post("/api/v1/config/import") { setBody(bundle) }
                val result = JSONObject(applied.bodyAsText())
                assertEquals(result.toString(), HttpStatusCode.OK, applied.status)
                assertEquals("applied", result.getString("status"))
                assertEquals(HaAuthSnapshot(url, "", "", 0L, ""), config.haAuthSnapshot())
            }
        }
    }

    @Test fun `an import that moves the panel to another Home Assistant drops the previous sign-in`() {
        importOntoSignedInPanel("", mapOf("ha_url" to "http://b.test:8123")) { config ->
            assertEquals(HaAuthSnapshot("http://b.test:8123", "", "", 0L, ""), config.haAuthSnapshot())
        }
    }

    @Test fun `a fleet import that moves the panel to another Home Assistant drops the previous sign-in`() {
        importOntoSignedInPanel("?mode=fleet", mapOf("ha_url" to "http://b.test:8123")) { config ->
            assertEquals(HaAuthSnapshot("http://b.test:8123", "", "", 0L, ""), config.haAuthSnapshot())
        }
    }

    @Test fun `an import that moves the panel keeps the sign-in it carries for the new address`() {
        importOntoSignedInPanel("", mapOf(
            "ha_url" to "http://b.test:8123",
            "ha_token" to "b-access",
            "ha_refresh_token" to "b-refresh",
            "ha_token_expiry" to "2345678901",
            "ha_client_id" to "b-client",
        )) { config ->
            assertEquals(
                HaAuthSnapshot("http://b.test:8123", "b-access", "b-refresh", 2_345_678_901L, "b-client"),
                config.haAuthSnapshot(),
            )
        }
    }

    // The old app's default export leaves the tokens out as secrets but names its client id, blank when it never
    // signed in; Home Assistant then refuses the panel's own refresh token.
    @Test fun `an import without sign-in tokens keeps the panel signed in to the same Home Assistant`() {
        LoopbackHa().use { ha ->
            HaCredentialManager.forgetRefusal()
            ha.requiredClientId = "panel-client"
            ha.answer(200, """{"access_token":"fresh","expires_in":1800,"token_type":"Bearer"}""")
            PaneldServerHttpFixture().use { fixture ->
                val config = fixture.config
                assertTrue(config.setHaConnection(ha.url, "stale-access"))
                config.setHaRefreshToken("panel-refresh")
                config.setHaTokenExpiry(1L)
                config.setHaClientId("panel-client")
                val before = config.haAuthSnapshot()
                val epoch = config.haRouteEpoch()
                testApplication {
                    application { mountConfigBundleRoutes(fixture) }
                    val response = client.post("/api/v1/config/import") {
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(ConfigBundle.fromValues(mapOf(
                            "ha_url" to ha.url, "friendly_name" to "Imported", "ha_client_id" to "",
                        )).serialize())
                    }
                    assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
                }
                assertEquals(before, config.haAuthSnapshot())
                assertEquals(epoch, config.haRouteEpoch())
                val refreshed = HaCredentialManager.resolve(config, force = true)
                HaCredentialManager.forgetRefusal()
                assertFalse("Home Assistant refused the refresh", refreshed.rejected)
                assertEquals("fresh", refreshed.session?.accessToken)
            }
        }
    }

    @Test fun `an import with another spelling of the address keeps the learned route and sign-in`() {
        for ((imported, moves) in listOf("http://A.Test:8123" to false, "http://a.test:8123/" to false, "http://b.test:8123" to true)) {
            PaneldServerHttpFixture().use { fixture ->
                val config = fixture.config
                assertTrue(config.setHaConnection("http://a.test:8123", "a-access"))
                config.setHaRefreshToken("a-refresh")
                config.setHaTokenExpiry(9_999_999_999L)
                config.setHaClientId("a-client")
                assertTrue(io.panelassistant.android.HaConnectionRoutes.learn(
                config, io.panelassistant.android.HaConnectionRoutes.current(config),
                io.panelassistant.android.HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()),
            ))
                val before = config.haAuthSnapshot()
                val epoch = config.haRouteEpoch()
                testApplication {
                    application { mountConfigBundleRoutes(fixture) }
                    val response = client.post("/api/v1/config/import") {
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(ConfigBundle.fromValues(mapOf("ha_url" to imported)).serialize())
                    }
                    assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
                }
                if (moves) {
                    assertEquals(HaAuthSnapshot("http://b.test:8123", "", "", 0L, ""), config.haAuthSnapshot())
                    assertFalse(io.panelassistant.android.HaConnectionRoutes.hasLearned(config))
                } else {
                    assertEquals(imported, before, config.haAuthSnapshot())
                    assertTrue(imported, io.panelassistant.android.HaConnectionRoutes.hasLearned(config))
                    assertEquals(imported, epoch, config.haRouteEpoch())
                }
            }
        }
    }

    private fun importOntoSignedInPanel(
        query: String,
        values: Map<String, String>,
        check: (io.panelassistant.android.Config) -> Unit,
    ) {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("http://a.test:8123", "a-access"))
            config.setHaRefreshToken("a-refresh")
            config.setHaTokenExpiry(9_999_999_999L)
            config.setHaClientId("a-client")
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val response = client.post("/api/v1/config/import$query") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(values).serialize())
                }
                assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
            }
            check(config)
        }
    }

    @Test fun `an unsigned import skips a changed certificate for either peer`() {
        val key = HaServerTrust.SETTING_KEY
        for (peer in listOf("192.168.50.20", "127.0.0.1")) PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("https://ha.example:8123", "access-token"))
            testApplication {
                application { mountConfigBundleRoutes(fixture, peer = { peer }) }
                val imported = client.post("/api/v1/config/import") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(mapOf(key to storedCertificate("selfB"), "dark_mode" to "false")).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
                val body = JSONObject(imported.bodyAsText())
                assertEquals(peer, "partial", body.getString("status"))
                val skipped = body.getJSONArray("skipped").let { array -> (0 until array.length()).map(array::getString) }
                assertTrue(peer, key in skipped)
            }
            assertFalse("the rest of the import is still written", config.darkMode)
            assertEquals(peer, "", config.stringPref(key))
            assertEquals("access-token", config.haToken)
        }
    }

    @Test fun `a LAN import of only a refused certificate, or a strict one carrying it, writes nothing`() {
        val key = io.panelassistant.android.security.HaServerTrust.SETTING_KEY
        val selfB = javaClass.getResource("/ha-server-trust/selfB.pem")!!.readText()
        for (query in listOf("", "?strict=1")) PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("https://ha.example:8123", "access-token"))
            val values = if (query.isEmpty()) mapOf(key to selfB) else mapOf(key to selfB, "dark_mode" to "false")
            testApplication {
                application { mountConfigBundleRoutes(fixture, peer = { "192.168.50.20" }) }
                val imported = client.post("/api/v1/config/import$query") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(values).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.UnprocessableEntity, imported.status)
                assertEquals("rejected", JSONObject(imported.bodyAsText()).getString("status"))
            }
            assertEquals(query, "", config.stringPref(key))
            assertTrue("strict import wrote nothing", config.darkMode)
        }
    }

    @Test fun `a strict peer import cannot change a certificate by restating the same origin`() {
        val key = HaServerTrust.SETTING_KEY
        val currentUrl = "https://ha.example"
        val currentCertificate = storedCertificate("selfA")
        for (peer in listOf("192.168.50.20", "127.0.0.1")) PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection(currentUrl, "access-token"))
            config.setRaw(requireNotNull(SettingsRegistry.spec(key)), currentCertificate)
            testApplication {
                application { mountConfigBundleRoutes(fixture, peer = { peer }) }
                val bundle = ConfigBundle.fromValues(mapOf(
                    "ha_url" to "https://HA.EXAMPLE.:443/another-path",
                    key to storedCertificate("selfB"),
                ))
                val imported = client.post("/api/v1/config/import?strict=1") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(bundle.serialize())
                }
                val body = imported.bodyAsText()
                assertEquals(body, HttpStatusCode.UnprocessableEntity, imported.status)
                val result = JSONObject(body)
                assertEquals("rejected", result.getString("status"))
                assertEquals(key, result.getJSONArray("skipped").getString(0))
            }
            assertEquals(currentUrl, config.haUrl)
            assertEquals(currentCertificate, config.stringPref(key))
            assertEquals("access-token", config.haToken)
        }
    }

    @Test fun `LAN import cannot replace a certificate rotated during the import`() {
        val key = HaServerTrust.SETTING_KEY
        withFullReadServer { config, fixture ->
            assertTrue(config.setHaConnection("https://ha.example:8123", "access-token"))
            config.setHaRefreshToken("refresh-token")
            config.setRaw(requireNotNull(SettingsRegistry.spec(key)), storedCertificate("selfA"))
            val signIn = config.haAuthSnapshot()
            testApplication {
                application {
                    mountConfigBundleRoutes(
                        fixture,
                        config = config,
                        peer = { "192.168.50.20" },
                        onSensitiveAdmission = {
                            assertEquals(null, fixture.server.applyManagedSettings(mapOf(key to storedCertificate("selfB"))) { true })
                            assertEquals(storedCertificate("selfB"), config.stringPref(key))
                        },
                    )
                }
                val imported = client.post("/api/v1/config/import") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(mapOf(key to storedCertificate("selfA"), "friendly_name" to "Imported")).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.Conflict, imported.status)
                val body = JSONObject(imported.bodyAsText())
                assertEquals("rejected", body.getString("status"))
                assertEquals(key, body.getJSONArray("skipped").getString(0))
                assertEquals(0, body.getJSONArray("applied").length())
            }
            assertEquals("Contract panel", config.friendlyName)
            assertEquals(storedCertificate("selfB"), config.stringPref(key))
            assertEquals(signIn, config.haAuthSnapshot())
        }
    }

    @Test fun `settings revision restore retains a certificate rotated during the import from either peer`() {
        val key = HaServerTrust.SETTING_KEY
        for (peer in listOf("192.168.50.20", "127.0.0.1")) withFullReadServer { config, fixture ->
            assertTrue(config.setHaConnection("https://ha.example:8123", "access-token"))
            var restoring = false
            testApplication {
                application {
                    mountConfigBundleRoutes(
                        fixture,
                        config = config,
                        peer = { peer },
                        onSensitiveAdmission = {
                            if (restoring) {
                                assertEquals(null, fixture.server.applyManagedSettings(mapOf(key to storedCertificate("selfB"))) { true })
                            }
                        },
                    )
                }
                assertEquals(null, fixture.server.applyManagedSettings(mapOf(key to storedCertificate("selfA"))) { true })
                val imported = client.post("/api/v1/config/import") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Imported")).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
                assertEquals(storedCertificate("selfA"), config.stringPref(key))
                val revision = JSONArray(client.get("/api/v1/config/revisions").bodyAsText()).getJSONObject(0).getLong("id")

                restoring = true
                val restored = client.post("/api/v1/config/revisions/$revision/restore")
                assertEquals(restored.bodyAsText(), HttpStatusCode.OK, restored.status)
                val body = JSONObject(restored.bodyAsText())
                val applied = body.getJSONArray("applied")
                val skipped = body.getJSONArray("skipped")
                assertTrue((0 until applied.length()).any { applied.getString(it) == "friendly_name" })
                assertFalse((0 until skipped.length()).any { skipped.getString(it) == key })
                assertEquals("Contract panel", config.friendlyName)
                assertEquals(storedCertificate("selfB"), config.stringPref(key))
                assertEquals("access-token", config.haToken)
            }
        }
    }

    @Test fun `an import that moves the panel clears a certificate delivered during the import unless the import carries its own`() {
        val key = HaServerTrust.SETTING_KEY
        val otherUrl = "https://other.example:8123"
        for (newCertificate in listOf(null, storedCertificate("selfA"))) withFullReadServer { config, fixture ->
            assertTrue(config.setHaConnection("https://ha.example:8123", "access-token"))
            config.setHaRefreshToken("refresh-token")
            testApplication {
                application {
                    mountConfigBundleRoutes(
                        fixture,
                        config = config,
                        peer = { "192.168.50.20" },
                        onSensitiveAdmission = {
                            assertEquals(null, fixture.server.applyManagedSettings(mapOf(key to storedCertificate("selfB"))) { true })
                        },
                    )
                }
                val incoming = mutableMapOf("ha_url" to otherUrl)
                newCertificate?.let { incoming[key] = it }
                val imported = client.post("/api/v1/config/import") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(ConfigBundle.fromValues(incoming).serialize())
                }
                assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
            }
            assertEquals(newCertificate.orEmpty(), config.stringPref(key))
            assertEquals(otherUrl, config.haUrl)
            assertEquals("", config.haToken)
            assertEquals("", config.haAuthSnapshot().refreshToken)
        }
    }

    private fun storedCertificate(name: String): String = HaServerTrust.toPem(
        HaServerTrust.parsePem(javaClass.getResource("/ha-server-trust/$name.pem")!!.readText()),
    )

    @Test fun `a panel taking the served entity filter imports its own export and skips the local filter settings`() {
        for (query in listOf("", "?mode=fleet")) PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val ids = prepareEntityFilterPanel(config)
            assertEquals(ServedEntityFilterStatus.APPLIED,
                config.commitServedEntityFilter(ENTITY_INSTANCE, ids, EntityFilterProtocol.hash(ids)).status)
            assertTrue(config.dashboardEntityServerManaged)
            val servedBefore = config.servedEntityFilterState()
            val entityBefore = fixture.values.filterKeys { it in LOCAL_ENTITY_FILTER_WRITE_KEYS }
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val export = JSONObject(client.get("/api/v1/config/export").bodyAsText())
                val exported = export.getJSONObject("values")
                for (key in HIDDEN_ENTITY_KEYS) assertTrue("$key missing from the export", exported.has(key))
                exported.put("friendly_name", "Imported panel")
                exported.put("touch_sound", (exported.optString("touch_sound") != "true").toString())
                val imported = client.post("/api/v1/config/import$query") { setBody(export.toString()) }
                val text = imported.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, imported.status)
                val body = JSONObject(text)
                assertTrue(text, body.getString("status") in setOf("applied", "partial"))
                val skipped = body.getJSONArray("skipped").let { a -> (0 until a.length()).map(a::getString) }
                for (key in HIDDEN_ENTITY_KEYS) assertTrue("$key not skipped: $text", key in skipped)
                val applied = body.getJSONArray("applied").let { a -> (0 until a.length()).map(a::getString) }
                assertTrue("a portable setting was not applied: $text", "touch_sound" in applied)
            }
            // The friendly name is the panel's own identity, so only a restore carries it.
            if (query.isEmpty()) assertEquals("Imported panel", config.friendlyName)
            assertTrue(config.dashboardEntityServerManaged)
            assertEquals(servedBefore, config.servedEntityFilterState())
            assertEquals(entityBefore, fixture.values.filterKeys { it in LOCAL_ENTITY_FILTER_WRITE_KEYS })
        }
    }

    @Test fun `a restore that moves a served panel to another Home Assistant applies its local filter settings`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val ids = prepareEntityFilterPanel(config)
            assertEquals(ServedEntityFilterStatus.APPLIED,
                config.commitServedEntityFilter(ENTITY_INSTANCE, ids, EntityFilterProtocol.hash(ids)).status)
            assertTrue(config.dashboardEntityServerManaged)
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val export = JSONObject(client.get("/api/v1/config/export").bodyAsText())
                export.getJSONObject("values")
                    .put("ha_url", "http://b.test:8123")
                    .put("dashboard_entity_auto_runtime", "false")
                    .put("dashboard_entity_overrides", "+sensor.other")
                for (query in listOf("?dry_run=1", "")) {
                    val imported = client.post("/api/v1/config/import$query") { setBody(export.toString()) }
                    val text = imported.bodyAsText()
                    assertEquals(text, HttpStatusCode.OK, imported.status)
                    val skipped = JSONObject(text).getJSONArray("skipped").let { a -> (0 until a.length()).map(a::getString) }
                    for (key in HIDDEN_ENTITY_KEYS) assertFalse("$key skipped by $query: $text", key in skipped)
                }
            }
            assertEquals("http://b.test:8123", config.haUrl)
            assertFalse(config.dashboardEntityServerManaged)
            fun raw(key: String) = config.getRaw(requireNotNull(SettingsRegistry.spec(key)))
            assertEquals("false", raw("dashboard_entity_auto_runtime"))
            assertEquals("+sensor.other", raw("dashboard_entity_overrides"))
        }
    }

    @Test fun `a panel not taking the served entity filter still imports its local filter settings`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            prepareEntityFilterPanel(config)
            assertFalse(config.dashboardEntityServerManaged)
            testApplication {
                application { mountConfigBundleRoutes(fixture) }
                val export = client.get("/api/v1/config/export").bodyAsText()
                assertTrue(config.setDashboardEntityOverrides(mapOf("sensor.other" to "pinned")))
                val imported = client.post("/api/v1/config/import") { setBody(export) }
                val text = imported.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, imported.status)
                val skipped = JSONObject(text).getJSONArray("skipped").let { a -> (0 until a.length()).map(a::getString) }
                for (key in HIDDEN_ENTITY_KEYS) assertFalse("$key skipped: $text", key in skipped)
            }
            assertEquals(mapOf("sensor.orphan" to "pinned"), config.dashboardEntityOverrides)
        }
    }

    /** A panel learning its own entity filter, with an owner override, as served-filter enrolment finds it. */
    private fun prepareEntityFilterPanel(config: Config): List<String> {
        // A central-only build has no local filter to learn.
        assumeFalse(BuildConfig.ENTITY_FILTER_CENTRAL_ONLY)
        val ids = listOf("light.office", "sensor.office")
        assertTrue(config.setHaConnection(ENTITY_ORIGIN, "token"))
        config.setHomeDashboard("/office-panel")
        config.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_entity_learning")), "true")
        assertEquals(ENTITY_INSTANCE, config.prepareDashboardEntityInstance(ENTITY_ORIGIN, "/office-panel", ENTITY_INSTANCE))
        assertTrue(config.commitDashboardEntitySubscription(true, ids, applied = true))
        assertTrue(config.setDashboardEntityOverrides(mapOf("sensor.orphan" to "pinned")))
        return ids
    }

    private companion object {
        const val ENTITY_ORIGIN = "http://ha.test"
        const val ENTITY_INSTANCE = "ha-instance"
        val HIDDEN_ENTITY_KEYS = listOf(
            "dashboard_entity_overrides", "dashboard_entity_learning_applied",
            "dashboard_entity_auto_static", "dashboard_entity_auto_runtime",
        )
    }

    /** Mounts the routes on a panel with a proximity sensor, storing a live wave switch as its command does. */
    private fun withWavePanel(allPanels: String?, block: suspend ApplicationTestBuilder.(WavePanel) -> Unit) {
        PaneldServerHttpFixture().use { fixture ->
            val panel = WavePanel(fixture)
            panel.allPanels(allPanels)
            testApplication {
                application {
                    mountConfigBundleRoutes(
                        fixture, readEntityBackup = ::planEntityBackup,
                        available = Capabilities(networkAdb = true, hasProximity = true),
                    ) { key, value ->
                        if (key == "wake_on_wave") {
                            check(commitHttpLiveSetting(fixture.config, requireNotNull(SettingsRegistry.spec(key)), value) {})
                            fixture.config.setWakeOnWave(value.toBoolean())
                        }
                        LiveSettingRequestOutcome.APPLIED
                    }
                }
                block(panel)
            }
        }
    }

    private class WavePanel(private val fixture: PaneldServerHttpFixture) {
        private val spec = requireNotNull(SettingsRegistry.spec(PanelGestures.OVERRIDES_KEY))

        fun allPanels(wave: String?) {
            fixture.values[PanelAssistantSharedSettingsStore.GESTURES_PREF] = wave?.let { """{"wave":"$it"}""" }
        }

        /** This panel's own gesture choices, as stored. */
        var own: String
            get() = fixture.config.gestureOverrides
            set(value) = fixture.config.setRaw(spec, value)

        val wave get() = PanelGestureRuntime.waveAction(fixture.config, proximityReady = true)
        val switch get() = fixture.config.wakeOnWave.toString()
    }

    private suspend fun ApplicationTestBuilder.applied(path: String, bundle: ConfigBundle? = null): JSONObject {
        val response = client.post(path) { bundle?.let { setBody(it.serialize()) } }
        assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
        return JSONObject(response.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.exported() =
        requireNotNull(ConfigBundle.parse(client.get("/api/v1/config/export").bodyAsText()))

    @Test fun `a rollback and an import give the panel its own wave action again`() {
        for (allPanels in listOf(null, "wake")) {
            for (own in listOf("event", "dashboard:hall", "wake", "none", "ignore")) withWavePanel(allPanels) { panel ->
                val saved = """{"wave":"$own"}"""
                val case = "All panels $allPanels, own $own"
                val action = own.takeUnless { it == "ignore" } ?: "none"
                panel.own = saved
                val export = exported()
                applied("/api/v1/config/import", ConfigBundle.fromValues(mapOf("friendly_name" to "Renamed panel")))
                val revision = JSONArray(client.get("/api/v1/config/revisions").bodyAsText()).getJSONObject(0).getLong("id")
                val other = """{"wave":"${if (own == "event") "launcher" else "event"}"}"""

                panel.own = other
                val restored = applied("/api/v1/config/revisions/$revision/restore")
                assertEquals("$case, rolled back", saved, panel.own)
                assertEquals("$case, rolled back", action, panel.wave)
                assertTrue("$case: $restored", "\"wake_on_wave\"" in restored.getJSONArray("applied").toString())

                panel.own = other
                applied("/api/v1/config/import", export)
                assertEquals("$case, imported", saved, panel.own)
                assertEquals("$case, imported", action, panel.wave)
            }
        }
    }

    @Test fun `a panel that followed All panels follows it again after a rollback, whatever All panels says now`() =
        withWavePanel("wake") { panel ->
            panel.own = "{}"
            applied("/api/v1/config/import", ConfigBundle.fromValues(mapOf("friendly_name" to "Renamed panel")))
            val revision = JSONArray(client.get("/api/v1/config/revisions").bodyAsText()).getJSONObject(0).getLong("id")
            panel.own = """{"wave":"event"}"""
            panel.allPanels(null)
            applied("/api/v1/config/revisions/$revision/restore")
            assertEquals("{}", panel.own)
            assertEquals("none", panel.wave)
        }

    /** The panel's gesture choices decide the switch, so a changed All panels default outweighs the exported one. */
    @Test fun `an import preview shows the wave switch the import leaves`() {
        suspend fun ApplicationTestBuilder.previewed(bundle: ConfigBundle) =
            applied("/api/v1/config/import?dry_run=1", bundle).getJSONArray("changes").let { changes ->
                (0 until changes.length()).map(changes::getJSONObject).firstOrNull { it.getString("key") == "wake_on_wave" }
                    ?.let { it.getString("from") to it.getString("to") }
            }
        for (exportedUnder in listOf(null, "wake")) for (importedUnder in listOf(null, "wake")) {
            for (saved in listOf("{}", """{"wave":"event"}""", """{"wave":"none"}""")) for (current in listOf("{}", """{"wave":"wake"}""", """{"wave":"none"}""")) {
                withWavePanel(exportedUnder) { panel ->
                    val case = "All panels $exportedUnder then $importedUnder, saved $saved, now $current"
                    panel.own = saved
                    val export = exported()
                    panel.allPanels(importedUnder)
                    panel.own = current
                    val before = panel.switch
                    val preview = previewed(export)
                    applied("/api/v1/config/import", export)
                    assertEquals(case, saved, panel.own)
                    assertEquals(case, (before to panel.switch).takeIf { before != panel.switch }, preview)
                }
            }
        }
        // A bundle with only the switch moves it as written.
        withWavePanel(null) { panel ->
            val on = ConfigBundle.fromValues(mapOf("wake_on_wave" to "true"))
            assertEquals("false" to "true", previewed(on))
            applied("/api/v1/config/import", on)
            assertEquals("true", panel.switch)
        }
    }

    /** A fleet-mode import carries the switch but not the source's gesture choices. */
    @Test fun `a fleet import that agrees with the wave switch leaves the panel's own wave alone`() {
        val on = ConfigBundle.fromValues(mapOf("wake_on_wave" to "true", "gesture_overrides" to """{"wave":"wake"}"""))
        val off = ConfigBundle.fromValues(mapOf("wake_on_wave" to "false"))
        for (allPanels in listOf(null, "wake")) withWavePanel(allPanels) { panel ->
            panel.own = """{"wave":"screensaver"}"""
            applied("/api/v1/config/import?mode=fleet", on)
            assertEquals("""{"wave":"screensaver"}""", panel.own)
            assertEquals("screensaver", panel.wave)
            // One that disagrees still moves the switch, both ways.
            applied("/api/v1/config/import?mode=fleet", off)
            assertEquals("none", panel.wave)
            applied("/api/v1/config/import?mode=fleet", on)
            assertEquals("wake", panel.wave)
        }
    }

    // The settings copy the installer takes before an update, put back through the revision restore route.
    @Test fun restoreOrdinaryUpgradeSnapshot() = restoreSnapshot(false)
    @Test fun restoreUpgradeSnapshotWithServedFilter() = restoreSnapshot(true)

    private fun restoreSnapshot(served: Boolean) {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val url = "http://ha.example:8123"
            assertTrue(config.setHaConnection(url, "test-account"))
            config.setHomeDashboard("/lovelace")
            if (!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
                config.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_entity_learning")), "true")
            }
            if (served) {
                val instance = requireNotNull(config.prepareDashboardEntityInstance(url, "/lovelace", "test-ha"))
                val ids = listOf("sensor.temperature")
                assertEquals(ServedEntityFilterStatus.APPLIED, config.commitServedEntityFilter(
                    instance, ids, EntityFilterProtocol.hash(ids), expectedFirstTarget = config.dashboardEntityTargetKey,
                ).status)
                assertEquals(ids, config.dashboardEntityFilterIds)
            }
            testApplication {
                application { mountConfigBundleRoutes(fixture, readEntityBackup = ::planEntityBackup) }
                client.get("/api/v1/config/revisions")
                assertEquals("Contract panel", config.friendlyName)
                assertTrue(ConfigUpgradeBackup.snapshot(config, fixture.directory))
                val revision = JSONArray(client.get("/api/v1/config/revisions").bodyAsText()).getJSONObject(0).getLong("id")
                config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "New name")
                assertEquals("New name", config.friendlyName)
                val restored = client.post("/api/v1/config/revisions/$revision/restore")
                assertEquals(restored.bodyAsText(), HttpStatusCode.OK, restored.status)
                assertEquals("Contract panel", config.friendlyName)
                if (served) assertEquals(listOf("sensor.temperature"), config.dashboardEntityFilterIds)
            }
        }
    }

    /**
     * The production route owner over the fixture's real Config. [onSensitiveAdmission] runs where the route
     * reads capabilities, after its certificate precheck and before the commit, so a test can land a delivery there.
     */
    private fun Application.mountConfigBundleRoutes(
        fixture: PaneldServerHttpFixture,
        peer: () -> String = { "127.0.0.1" },
        onRenderer: (RendererPreparationCoordinator) -> Unit = {},
        config: Config = fixture.config,
        readEntityBackup: (JSONObject) -> DashboardEntityBackupState = { error("No entity state") },
        onSensitiveAdmission: suspend () -> Unit = {},
        available: Capabilities = Capabilities(networkAdb = true),
        applySetting: (String, String) -> LiveSettingRequestOutcome = { _, _ -> LiveSettingRequestOutcome.APPLIED },
    ) {
        intercept(ApplicationCallPipeline.Setup) { context.mutableOriginConnectionPoint.remoteAddress = peer() }
        // This fixture has no device model to name the panel from.
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Contract panel")
        val revisions = RevisionStore(fixture.directory)
        val values = ConfigValueProjection(
            config = config,
            configLiveValues = { emptyMap() },
            renderedLiveValues = { error("No page render") },
            pendingLiveSettings = { emptyMap() },
            stalledLiveSettings = { emptySet() },
            proximityJson = { error("No page render") },
            powerSafetyJson = { error("No page render") },
            haAreaCatalogJson = { error("No page render") },
        )
        val renderer = RendererPreparationCoordinator(
            builtinPackage = "builtin",
            state = { RendererPreparationState("builtin", "") },
            borrow = { BorrowedRendererSettings("http://ha.test", "", "", 0, "", null) },
            persist = { error("No built-in renderer") },
        )
        onRenderer(renderer)
        val transaction = AcceptedConfigTransaction(
            config = config,
            revisions = revisions,
            rendererPreparation = renderer,
            system = SystemController(object : SystemEnv {
                override val ownPackage = "io.github.maxlyth.hapaneld"
                override fun isInstalled(pkg: String) = false
                override fun launchComponent(pkg: String): String? = error("No launch")
                override fun homeActivities(): List<ActivityRef> = error("No HOME")
                override fun defaultHome(): ActivityRef? = error("No HOME")
                override fun directStart(component: String) = error("No launch")
            }),
            values = values,
            applySetting = applySetting,
            onEntityTargetChanged = {},
            setEntityLearningEnabled = { true },
            effectiveDashboardIsBuiltin = { false },
            requestTameReconcileAfterCommit = { true },
            snapInvalidate = {},
            onReconfigure = {},
        )
        routing {
            route("/api/v1") {
                configBundleRoutes {
                    ConfigBundleRoutes(
                        config = config,
                        revisions = revisions,
                        values = values,
                        transaction = transaction,
                        planEntityBackup = readEntityBackup,
                        capabilities = {
                            kotlinx.coroutines.runBlocking { onSensitiveAdmission() }
                            available
                        },
                    )
                }
            }
        }
    }
}

internal fun activateManagedRestPolicy(config: Config) {
    val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
    assertTrue(config.recordRestApiSession(
        listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), emptyList(), fallbackKey = key,
    ))
    assertTrue(config.restApiAuthorization().off)
}
