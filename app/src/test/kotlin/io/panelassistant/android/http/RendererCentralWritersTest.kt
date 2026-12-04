package io.panelassistant.android.http

import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettings
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.panelassistant.android.panelassistant.RendererCentral
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Every writer of the four central renderer settings, through its real entry point, against one invariant: a
 * panel shows its own value for a central key exactly when that key is in its own set; otherwise its stored value
 * converges to the All panels value.
 */
internal class RendererCentralWritersTest : PanelRuntimeRig() {
    private val rigs = mutableListOf<Rig>()

    @After fun tearDown() {
        rigs.forEach { it.close() }
    }

    private fun started(): Rig = rig(
        deviceSecure = false,
        configure = { config ->
            config.ensurePanelId { "renderer_panel" }
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Renderer panel")
        },
    ).also { it.start(); rigs += it }

    /** The production server routes, with live settings applied by the panel's own command dispatcher. */
    private fun server(rig: Rig): PaneldServer {
        val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet())
        return routeServer(rig.config) { key, normalized ->
            val previous = rig.config.getRaw(requireNotNull(SettingsRegistry.spec(key)))
            authority.applyOrQueueOutcome(key, normalized, previous) { appliedKey, value, before ->
                rig.commands.applySetting(appliedKey, value, before)
            }
        }.also { fixtureSetField(it, "rendererReconcile", kotlinx.coroutines.sync.Mutex()) }
    }

    /** Defaults are the registry defaults: the first record of a fresh panel then marks nothing own. */
    private fun fleet(rig: Rig, revision: Long, theme: String = "Follow Home Assistant", idle: Int = 0, kiosk: Boolean = false) {
        val renderer = JSONObject().put(RendererCentral.THEME, theme).put(RendererCentral.IDLE_RETURN, idle)
            .put(RendererCentral.FULLSCREEN, true).put(RendererCentral.NATIVE_KIOSK, kiosk)
        val args = JSONObject().put("id", "fleet").put("revision", revision)
            .put("settings", JSONObject().put("renderer", renderer))
        val reply = PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(rig.config), false) { true }
        assertEquals("applied", reply.outcome)
    }

    private fun own(rig: Rig) = RendererCentral.own(rig.config.prefs)
    private fun value(rig: Rig, key: String) = rig.config.getRaw(requireNotNull(SettingsRegistry.spec(key)))

    @Test fun fleetValuesReachAFollowingPanelAtStartAndAgainOnlyWhenTheyChange() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        // The first record: every value already differing (none here) is own; nothing differs to reconcile.
        assertEquals(emptySet<String>(), own(rig))
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        fleet(rig, 2, theme = "Light", idle = 5, kiosk = true)
        assertEquals(listOf(RendererCentral.THEME, RendererCentral.IDLE_RETURN, RendererCentral.NATIVE_KIOSK), server.reconcileRendererFleet())
        assertEquals("Light", value(rig, RendererCentral.THEME))
        assertEquals("5", value(rig, RendererCentral.IDLE_RETURN))
        assertEquals("true", value(rig, RendererCentral.NATIVE_KIOSK))
        assertEquals(emptySet<String>(), own(rig))
        // Repeatable: a second pass (the service start after an update) writes nothing.
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())

        fleet(rig, 3, theme = "Dark", idle = 5, kiosk = true)
        assertEquals(listOf(RendererCentral.THEME), server.reconcileRendererFleet())
        assertEquals("Dark", value(rig, RendererCentral.THEME))
        assertEquals(emptySet<String>(), own(rig))
    }

    @Test fun everyLocalWriterKeepsItsValueAndAResetFollowsAllPanelsAgain() = runBlocking {
        val rig = started()
        val server = server(rig)
        val hardware = requireNotNull((PaneldServer::class.java.getDeclaredField("managementObservations")
            .apply { isAccessible = true }.get(server) as ManagementObservations).snapCache.peek())
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light", idle = 5, kiosk = true)
        server.reconcileRendererFleet()

        // An entity command from Home Assistant.
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_theme", "dark"))
        assertEquals("Dark", value(rig, RendererCentral.THEME))
        assertEquals(setOf(RendererCentral.THEME), own(rig))

        testApplication {
            application {
                routing {
                    route("/api/v1") {
                        with(server) {
                            installDirectConfigPostRoute { Capabilities() }
                            installConfigBundleRoutes()
                        }
                    }
                }
            }
            // A Configure save.
            val saved = client.submitForm("/api/v1/config", Parameters.build { append(RendererCentral.IDLE_RETURN, "30") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
            assertEquals(setOf(RendererCentral.THEME, RendererCentral.IDLE_RETURN), own(rig))

            // A Configure save of the All panels value follows All panels again.
            val back = client.submitForm("/api/v1/config", Parameters.build { append(RendererCentral.IDLE_RETURN, "5") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(back.bodyAsText(), HttpStatusCode.OK, back.status)
            assertEquals(setOf(RendererCentral.THEME), own(rig))

            // A save invalidates the hardware snapshot; the stopped fixture cannot probe, so give it back.
            val observations = PaneldServer::class.java.getDeclaredField("managementObservations")
                .apply { isAccessible = true }.get(server) as ManagementObservations
            observations.snapCache.set(hardware)
            // A bundle import keeps what it brings as this panel's own.
            val imported = client.post("/api/v1/config/import") {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(ConfigBundle.fromValues(mapOf(RendererCentral.NATIVE_KIOSK to "false")).serialize())
            }
            assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
            assertEquals("false", value(rig, RendererCentral.NATIVE_KIOSK))
            assertEquals(setOf(RendererCentral.THEME, RendererCentral.NATIVE_KIOSK), own(rig))

            observations.snapCache.set(hardware)
            // Restoring the revision before the import brings back the All panels value, which follows again.
            val revisions = JSONArray(client.get("/api/v1/config/revisions").bodyAsText())
            val restored = client.post("/api/v1/config/revisions/${revisions.getJSONObject(0).getLong("id")}/restore")
            assertEquals(restored.bodyAsText(), HttpStatusCode.OK, restored.status)
            assertEquals("true", value(rig, RendererCentral.NATIVE_KIOSK))
            assertEquals(setOf(RendererCentral.THEME), own(rig))
        }

        // Nothing own is overwritten by a later fleet change or reconcile.
        fleet(rig, 3, theme = "Ambient", idle = 5, kiosk = true)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals("Dark", value(rig, RendererCentral.THEME))

        // Reset from Panel Assistant: the key follows All panels again at once; a repeat is a harmless success.
        assertNull(server.applyManagedSettings(mapOf(RendererCentral.CLEAR_OWN to RendererCentral.THEME)) { true })
        assertEquals(emptySet<String>(), own(rig))
        assertEquals("Ambient", value(rig, RendererCentral.THEME))
        assertNull(server.applyManagedSettings(mapOf(RendererCentral.CLEAR_OWN to RendererCentral.THEME)) { true })
        assertEquals("Ambient", value(rig, RendererCentral.THEME))
    }

    @Test fun aResetWhoseSessionEndedChangesNothing() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light", idle = 5, kiosk = true)
        server.reconcileRendererFleet()
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_theme", "dark"))
        assertEquals("expired", server.applyManagedSettings(mapOf(RendererCentral.CLEAR_OWN to RendererCentral.THEME)) { false })
        assertEquals(setOf(RendererCentral.THEME), own(rig))
        assertEquals("Dark", value(rig, RendererCentral.THEME))
    }

    @Test fun theConfigReadCarriesTheStatusBlock() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light", idle = 5, kiosk = true)
        server.reconcileRendererFleet()
        submitNative(rig, "dashboard_theme", "dark")
        val values = JSONObject(ConfigValueProjection(
            rig.config, { emptyMap() }, { emptyMap() }, { emptyMap() }, { emptySet() }, { "{}" }, { "{}" }, { null },
            networkAdbManaged = { false },
        ).valuesJson(null))
        val block = values.getJSONObject("renderer_central")
        assertEquals("Light", block.getJSONObject("fleet").getString(RendererCentral.THEME))
        assertEquals(listOf(RendererCentral.THEME), block.getJSONArray("own").let { a -> (0 until a.length()).map(a::getString) })
    }
}
