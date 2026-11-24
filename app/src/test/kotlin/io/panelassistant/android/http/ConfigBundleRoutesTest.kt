package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.LoopbackHa
import io.panelassistant.android.haRouteEpoch
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.setHaClientId
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.haToken
import io.panelassistant.android.haUrl
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.setHaTokenExpiry
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.Config
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.util.BorrowedRendererSettings
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import io.panelassistant.android.util.InstallProgress
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class ConfigBundleRoutesTest {
    @Test fun `managed config import requires owner authority for connection changes`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            assertTrue(config.setHaConnection("http://a.test:8123", "a-access"))
            activateManagedRestPolicy(config)
            var peer = "192.0.2.10"
            val bundle = ConfigBundle.fromValues(mapOf("ha_url" to "http://b.test:8123", "friendly_name" to "New panel name"))
            testApplication {
                application { mountConfigBundleRoutes(fixture, peer = { peer }) }
                val denied = client.post("/api/v1/config/import") { setBody(bundle.serialize()) }
                assertEquals(denied.bodyAsText(), HttpStatusCode.Forbidden, denied.status)
                assertEquals("http://a.test:8123", config.haAuthSnapshot().url)
                assertEquals("Contract panel", config.friendlyName)

                val ordinary = client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(mapOf(
                        "ha_url" to "http://a.test:8123", "friendly_name" to "New panel name",
                    )).serialize())
                }
                assertEquals(ordinary.bodyAsText(), HttpStatusCode.OK, ordinary.status)
                assertEquals("New panel name", config.friendlyName)
                assertTrue(config.restApiOptionalGranted)

                peer = "127.0.0.1"
                val local = client.post("/api/v1/config/import") { setBody(bundle.serialize()) }
                assertEquals(local.bodyAsText(), HttpStatusCode.OK, local.status)
                assertEquals("http://b.test:8123", config.haAuthSnapshot().url)
            }
        }
    }

    @Test fun `import rechecks owner authority if REST policy activates before commit`() {
        PaneldServerHttpFixture().use { fixture ->
            assertTrue(fixture.config.setHaConnection("http://a.test:8123", "a-access"))
            testApplication {
                application {
                    mountConfigBundleRoutes(fixture, peer = { "192.0.2.10" }) {
                        activateManagedRestPolicy(fixture.config)
                    }
                }
                val denied = client.post("/api/v1/config/import") {
                    setBody(ConfigBundle.fromValues(mapOf("ha_url" to "http://b.test:8123")).serialize())
                }
                assertEquals(denied.bodyAsText(), HttpStatusCode.Forbidden, denied.status)
                assertEquals("http://a.test:8123", fixture.config.haAuthSnapshot().url)
                assertTrue(fixture.config.restApiOptionalGranted)
            }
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

    @Test fun `LAN import cannot replace a certificate rotated during approval`() {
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

    @Test fun `settings revision restore retains a certificate rotated during approval from either peer`() {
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

    @Test fun `an import that moves the panel clears a certificate delivered during approval unless the import carries its own`() {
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

    /** The production route owner over the fixture's real Config, with sensitive admission granted. */
    private fun Application.mountConfigBundleRoutes(
        fixture: PaneldServerHttpFixture,
        peer: () -> String = { "127.0.0.1" },
        config: Config = fixture.config,
        onSensitiveAdmission: suspend () -> Unit = {},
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
        val transaction = AcceptedConfigTransaction(
            config = config,
            revisions = revisions,
            rendererPreparation = RendererPreparationCoordinator(
                builtinPackage = "builtin",
                state = { RendererPreparationState("builtin", "") },
                borrow = { BorrowedRendererSettings("http://ha.test", "", "", 0, "", null) },
                persist = { error("No built-in renderer") },
            ),
            system = SystemController(object : SystemEnv {
                override val ownPackage = "io.github.maxlyth.hapaneld"
                override fun isInstalled(pkg: String) = false
                override fun launchComponent(pkg: String): String? = error("No launch")
                override fun homeActivities(): List<ActivityRef> = error("No HOME")
                override fun defaultHome(): ActivityRef? = error("No HOME")
                override fun directStart(component: String) = error("No launch")
            }),
            values = values,
            applySetting = { _, _ -> LiveSettingRequestOutcome.APPLIED },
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
                        authorizeSensitive = { _, _, _, _ -> onSensitiveAdmission(); true },
                        rejectHardenedNetworkAdb = { _, _ -> false },
                        planEntityBackup = { error("No entity state") },
                        capabilities = { Capabilities(networkAdb = true) },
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
