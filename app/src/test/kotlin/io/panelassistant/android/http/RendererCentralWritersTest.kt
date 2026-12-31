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
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.state.StateConverger
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every writer of the four central renderer settings, through its real entry point, against one invariant: a
 * panel shows its own value for a central key exactly when that key is in its own set; otherwise its stored value
 * converges to the All panels value.
 */
internal class RendererCentralWritersTest : PanelRuntimeRig() {
    private val rigs = mutableListOf<Rig>()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val retryFirst = PaneldServer.rendererRetryFirstMs
    private val retryMax = PaneldServer.rendererRetryMaxMs

    @After fun tearDown() {
        // The retry can publish its last value while still holding process-wide config admission.
        // Wait for its finally block before the next test starts another panel.
        runBlocking { withTimeout(10_000) { scope.coroutineContext.job.cancelAndJoin() } }
        PaneldServer.rendererRetryFirstMs = retryFirst
        PaneldServer.rendererRetryMaxMs = retryMax
        rigs.forEach { it.close() }
    }

    private fun started(commitsSucceed: () -> Boolean = { true }): Rig = rig(
        deviceSecure = false,
        commitsSucceed = commitsSucceed,
        configure = { config ->
            config.ensurePanelId { "renderer_panel" }
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Renderer panel")
        },
    ).also { it.start(); rigs += it }

    /**
     * The production server routes, with live settings applied by the panel's own command dispatcher and state
     * reported again by the panel's own state core, as the service wires them. [beforeLive] runs as a live setting
     * enters the dispatcher; [republished] after a state channel is reported again.
     */
    private fun server(
        rig: Rig,
        beforeLive: (String, String) -> Unit = { _, _ -> },
        republished: (String) -> Unit = {},
    ): PaneldServer {
        val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet())
        return routeServer(rig.config) { key, normalized ->
            beforeLive(key, normalized)
            val previous = rig.config.getRaw(requireNotNull(SettingsRegistry.spec(key)))
            authority.applyOrQueueOutcome(key, normalized, previous) { appliedKey, value, before ->
                rig.commands.applySetting(appliedKey, value, before)
            }
        }.also {
            fixtureSetField(it, "rendererReconcile", kotlinx.coroutines.sync.Mutex())
            fixtureSetField(it, "rendererRetryLock", Any())
            fixtureSetField(it, "scope", scope)
            fixtureSetField(it, "storedOutsideCommand", { channel: String -> rig.core.reconcile(channel); republished(channel) })
        }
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

    @Test fun aNewPanelAppliesTheFirstHouseholdRecord() = runBlocking {
        val rig = started()
        assertTrue(rig.config.migrateLiveStore())
        assertTrue(RendererCentral.KEYS.none(rig.config.prefs::contains))
        val server = server(rig)
        fleet(rig, 1, theme = "Dark", idle = 5, kiosk = true)
        assertEquals(listOf(RendererCentral.THEME, RendererCentral.IDLE_RETURN, RendererCentral.NATIVE_KIOSK), server.reconcileRendererFleet())
        assertEquals("Dark", rig.config.dashboardTheme)
        assertEquals(5, rig.config.dashboardIdleReturnMin)
        assertTrue(rig.config.dashboardNativeKiosk)
        assertEquals(emptySet<String>(), own(rig))
    }

    @Test fun fleetValuesReachAFollowingPanelAtStartAndAgainOnlyWhenTheyChange() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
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

    /** Waits up to [ms] for [done]; the retry runs on its own scope. */
    private fun awaitTrue(what: String, ms: Long = 5_000, done: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!done()) {
            assertTrue(what, System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    @Test fun valuesRefusedWhileAnotherPanelOperationRunsArriveOnceItEndsWithNoNewApply() = runBlocking {
        PaneldServer.rendererRetryFirstMs = 20
        PaneldServer.rendererRetryMaxMs = 100
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        val install = requireNotNull(InstallProgress.start("renderer-central-test"))
        try {
            // The apply was acknowledged; an install holds configuration admission, so nothing can be written yet.
            fleet(rig, 2, theme = "Light", idle = 5, kiosk = true)
            assertEquals(emptyList<String>(), server.reconcileRendererFleet())
            assertEquals("Follow Home Assistant", value(rig, RendererCentral.THEME))
            assertEquals("false", value(rig, RendererCentral.NATIVE_KIOSK))
        } finally {
            InstallProgress.finish(install, "done")
        }
        awaitTrue("the All panels values arrive once the install ends, with no new apply or restart") {
            value(rig, RendererCentral.THEME) == "Light" && value(rig, RendererCentral.IDLE_RETURN) == "5" &&
                value(rig, RendererCentral.NATIVE_KIOSK) == "true"
        }
        assertEquals(emptySet<String>(), own(rig))
    }

    @Test fun aLocalChangeMadeWhileReconcileRunsIsNeverOverwritten() = runBlocking {
        val rig = started()
        val live = mutableListOf<String>()
        val server = server(rig, beforeLive = { key, _ ->
            live += key
            // Home Assistant sets the theme after the reconcile's check and before its live write of the All panels value.
            if (key == RendererCentral.THEME) assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_theme", "dark"))
        })
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light", idle = 5)
        server.reconcileRendererFleet()
        val changedMeanwhile = RendererCentral.THEME in live
        assertEquals("a theme set while the reconcile ran is kept", if (changedMeanwhile) "Dark" else "Light", value(rig, RendererCentral.THEME))
        assertEquals(if (changedMeanwhile) setOf(RendererCentral.THEME) else emptySet<String>(), own(rig))
        assertEquals("5", value(rig, RendererCentral.IDLE_RETURN))
        assertEquals(
            "central values never pass the unguarded live-setting lane",
            emptyList<String>(), live.filter { it in RendererCentral.KEYS },
        )
    }

    @Test fun aLiveValueThatStoppedBeingDueBeforeItsCommitIsNotWritten() = runBlocking {
        val rig = started()
        val server = server(rig, republished = { channel ->
            // Home Assistant sets the idle return after the theme is written and before the idle return's turn.
            if (channel == "dashboard_theme") submitNative(rig, "dashboard_idle_return", "30")
        })
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light", idle = 5)
        assertEquals(listOf(RendererCentral.THEME), server.reconcileRendererFleet())
        assertEquals("Light", value(rig, RendererCentral.THEME))
        assertEquals("30", value(rig, RendererCentral.IDLE_RETURN))
        assertEquals(setOf(RendererCentral.IDLE_RETURN), own(rig))
    }

    @Test fun aReconciledThemeIsReportedToHomeAssistant() = runBlocking {
        val rig = started()
        val reported = java.util.concurrent.CopyOnWriteArrayList<String>()
        rig.core.addStateSink { channel, observation ->
            if (channel == "dashboard_theme" && observation is StateConverger.Observation.Known) reported += observation.payload
        }
        val server = server(rig)
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light")
        drainStatePump()
        reported.clear()
        assertEquals(listOf(RendererCentral.THEME), server.reconcileRendererFleet())
        drainStatePump()
        assertTrue("the theme Home Assistant shows follows the reconciled value: $reported", "Light" in reported)
    }

    @Test fun aResetWhoseOwnSetCouldNotBeCommittedFailsAndChangesNothing() = runBlocking {
        val commits = java.util.concurrent.atomic.AtomicBoolean(true)
        val rig = started { commits.get() }
        val server = server(rig)
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light")
        server.reconcileRendererFleet()
        submitNative(rig, "dashboard_theme", "dark")
        commits.set(false)
        assertEquals("failed", server.applyManagedSettings(mapOf(RendererCentral.CLEAR_OWN to RendererCentral.THEME)) { true })
        commits.set(true)
        assertEquals(setOf(RendererCentral.THEME), own(rig))
        assertEquals("Dark", value(rig, RendererCentral.THEME))
        // Clearing a key that is not own stays a harmless success.
        assertNull(server.applyManagedSettings(mapOf(RendererCentral.CLEAR_OWN to RendererCentral.IDLE_RETURN)) { true })
    }

    @Test fun configureResetFollowsAllPanelsEvenWhenTheOwnValueEqualsIt() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        fleet(rig, 2, theme = "Light")
        server.reconcileRendererFleet()
        submitNative(rig, "dashboard_theme", "dark")
        // All panels moves to this panel's own value: the panel still holds it as its own.
        fleet(rig, 3, theme = "Dark")
        assertEquals(setOf(RendererCentral.THEME), own(rig))
        testApplication {
            application { routing { route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } } } }
            // An ordinary save of the same value changes nothing, so it cannot be the Reset.
            val same = client.submitForm("/api/v1/config", Parameters.build { append(RendererCentral.THEME, "Dark") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(same.bodyAsText(), HttpStatusCode.OK, same.status)
            assertEquals(setOf(RendererCentral.THEME), own(rig))
            val reset = client.submitForm("/api/v1/config", Parameters.build { append(RendererCentral.CLEAR_OWN, RendererCentral.THEME) }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(reset.bodyAsText(), HttpStatusCode.OK, reset.status)
            assertEquals(emptySet<String>(), own(rig))
            assertEquals(0, JSONObject(reset.bodyAsText()).getJSONObject("renderer_central").getJSONArray("own").length())
            val mixed = client.submitForm("/api/v1/config", Parameters.build {
                append(RendererCentral.CLEAR_OWN, RendererCentral.THEME)
                append(RendererCentral.IDLE_RETURN, "7")
            }) { accept(ContentType.Application.Json) }
            assertEquals(HttpStatusCode.BadRequest, mixed.status)
        }
        // Later All panels values reach it again.
        fleet(rig, 4, theme = "Ambient")
        assertEquals(listOf(RendererCentral.THEME), server.reconcileRendererFleet())
        assertEquals("Ambient", value(rig, RendererCentral.THEME))
    }
}
