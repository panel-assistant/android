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
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettings
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.panelassistant.android.panelassistant.RendererCentral
import io.panelassistant.android.panelassistant.SystemCentral
import io.panelassistant.android.pressNetworkAdbOn
import io.panelassistant.android.requestLiveSetting
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.InstallProgress
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every writer of the four central System settings, through its real entry point, against one invariant: a panel
 * shows its own value for a central key exactly when that key is in its own set; otherwise its stored value converges
 * to the All panels value. Live settings are applied as the service wires them: the panel's own live-setting lane
 * (stored, then run by its command dispatcher), and the settings page's Network ADB ON as Home Assistant's switch.
 */
internal class SystemCentralWritersTest : PanelRuntimeRig() {
    private val rigs = mutableListOf<Rig>()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet())
    private val posted = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
    private val poster = io.panelassistant.android.NativeLocale.mainThreadPoster
    private val retryFirst = PaneldServer.rendererRetryFirstMs
    private val retryMax = PaneldServer.rendererRetryMaxMs

    @After fun tearDown() {
        // The retry can publish its last value while still holding process-wide config admission, longer now that a
        // settings revision is synced. Wait for its finally block before the next test starts another panel.
        runBlocking { withTimeout(10_000) { scope.coroutineContext.job.cancelAndJoin() } }
        io.panelassistant.android.control.ManagedNetworkAdb.managed = false
        io.panelassistant.android.NativeLocale.mainThreadPoster = poster
        PaneldServer.rendererRetryFirstMs = retryFirst
        PaneldServer.rendererRetryMaxMs = retryMax
        rigs.forEach { it.close() }
    }

    /** Whether classic ADB listens on the network, as the fake root's commands leave it. */
    private val listening = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun started(): Rig = rig(
        deviceSecure = false,
        adbRoot = FakeRootShell(onRun = { command ->
            if ("tcp.port 5555" in command) listening.set(true)
            if ("tcp.port \"\"" in command) listening.set(false)
        }),
        adbListening = { listening.get() },
        adbSettlesInstantly = true,
        onExternalSettingApplied = authority::discard,
        configure = { config ->
            config.ensurePanelId { "system_panel" }
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "System panel")
        },
    ).also { it.start(); rigs += it }

    /** Dashboard starts the built-in renderer would make, as Android would be asked to. */
    private val launches = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun server(rig: Rig, networkAdb: Boolean = true): PaneldServer =
        routeServer(rig.config) { key, value ->
            requestLiveSetting(authority, rig.config, { rig.commands }, key, value, unlockKiosk = { true }, refreshAutoSleep = {})
        }.also { server ->
            fixtureSetField(server, "rendererReconcile", kotlinx.coroutines.sync.Mutex())
            fixtureSetField(server, "rendererRetryLock", Any())
            fixtureSetField(server, "scope", scope)
            fixtureSetField(server, "storedOutsideCommand", { channel: String -> rig.core.reconcile(channel) })
            fixtureSetField(server, "pressNetworkAdbOn", { origin: CommandOrigin -> pressNetworkAdbOn(rig.commands, origin) })
            fixtureSetField(server, "system", SystemController(object : SystemEnv {
                override val ownPackage = "io.github.maxlyth.hapaneld"
                override fun isInstalled(pkg: String) = true
                override fun launchComponent(pkg: String): String? = null
                override fun homeActivities(): List<ActivityRef> = emptyList()
                override fun defaultHome(): ActivityRef? = null
                override fun directStart(component: String): Boolean { launches += component; return true }
            }))
            observations(server).snapCache.set(snapshot(networkAdb))
            io.panelassistant.android.NativeLocale.mainThreadPoster = { posted += it }
        }

    private fun observations(server: PaneldServer) = PaneldServer::class.java.getDeclaredField("managementObservations")
        .apply { isAccessible = true }.get(server) as ManagementObservations

    /** No capability reading at all: the stopped fixture's probe then fails, as an unobservable panel does. */
    private fun forgetSnapshot(server: PaneldServer) {
        val cache = observations(server).snapCache
        cache.javaClass.getDeclaredField("value").apply { isAccessible = true }.set(cache, null)
        cache.invalidate()
    }

    private fun snapshot(networkAdb: Boolean) = ManagementSnapshot(
        emptyMap(), emptyMap(), Capabilities(networkAdb = networkAdb), emptyList(),
        io.panelassistant.android.control.PrivilegedRouteObservation(directSuReady = true, helperRootReady = false),
        null, null, 1.0f, false,
    )

    /** Defaults are the registry defaults: the first record of a fresh panel then marks nothing own. */
    private fun fleet(
        rig: Rig, revision: Long,
        language: String = "auto", notifications: Boolean = false, warning: Boolean = true, keepOff: Boolean = false,
    ) {
        val system = JSONObject().put(SystemCentral.UI_LANGUAGE, language).put(SystemCentral.NOTIFICATIONS, notifications)
            .put(SystemCentral.NETWORK_WARNING, warning).put(SystemCentral.ADB_KEEP_OFF, keepOff)
        val args = JSONObject().put("id", "fleet").put("revision", revision)
            .put("settings", JSONObject().put("system", system))
        val reply = PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(rig.config), false) { true }
        assertEquals("applied", reply.outcome)
    }

    private fun own(rig: Rig) = SystemCentral.own(rig.config.prefs)
    private fun value(rig: Rig, key: String) = rig.config.getRaw(requireNotNull(SettingsRegistry.spec(key)))

    @Test fun aNewPanelAppliesTheFirstHouseholdRecord() = runBlocking {
        val rig = started()
        assertTrue(rig.config.migrateLiveStore())
        assertTrue(SystemCentral.KEYS.none(rig.config.prefs::contains))
        val server = server(rig)
        assertTrue(rig.config.setAdbOpenedByHelper(true))
        listening.set(true)
        fleet(rig, 1, language = "de", notifications = true, warning = false, keepOff = true)
        assertEquals(SystemCentral.KEYS, server.reconcileRendererFleet())
        assertEquals("de", rig.config.uiLanguage)
        assertEquals("true", value(rig, SystemCentral.NOTIFICATIONS))
        assertFalse(rig.config.dashboardNetworkWarning)
        assertTrue(rig.config.adbKeepOff)
        awaitTrue("Keep ADB off closed network debugging") { !listening.get() }
        assertEquals(emptySet<String>(), own(rig))
    }

    @Test fun fleetValuesReachAFollowingPanelWithTheEffectsAConfigureChangeHas() = runBlocking {
        val rig = started()
        rig.config.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_package")), SystemController.BUILTIN_DASHBOARD)
        val server = server(rig)
        fleet(rig, 1)
        assertEquals(emptySet<String>(), own(rig))
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        posted.clear()
        launches.clear()

        fleet(rig, 2, language = "de", notifications = true, warning = false)
        assertEquals(
            listOf(SystemCentral.UI_LANGUAGE, SystemCentral.NOTIFICATIONS, SystemCentral.NETWORK_WARNING),
            server.reconcileRendererFleet(),
        )
        assertEquals("de", value(rig, SystemCentral.UI_LANGUAGE))
        assertEquals("true", value(rig, SystemCentral.NOTIFICATIONS))
        assertEquals("false", value(rig, SystemCentral.NETWORK_WARNING))
        assertEquals(emptySet<String>(), own(rig))
        // The interface language reaches the panel's own screens, as a Configure save does.
        assertEquals("the language change is handed to the main thread", 1, posted.size)
        // Panel notifications applies live (delivery reads it at each arrival), as a Configure change does.
        assertEquals("the dashboard stays as it is", emptyList<String>(), launches)
        // Repeatable: a second pass (the service start after an update) writes nothing.
        posted.clear()
        launches.clear()
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals(0, posted.size)
        assertEquals(emptyList<String>(), launches)
    }

    @Test fun noSystemSettingFromAllPanelsReloadsTheDashboard() = runBlocking {
        val rig = started()
        rig.config.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_package")), SystemController.BUILTIN_DASHBOARD)
        val server = server(rig)
        fleet(rig, 1)
        launches.clear()
        fleet(rig, 2, language = "de", warning = false)
        assertEquals(listOf(SystemCentral.UI_LANGUAGE, SystemCentral.NETWORK_WARNING), server.reconcileRendererFleet())
        assertEquals("the language and the network warning take effect without a reload", emptyList<String>(), launches)
        fleet(rig, 3, language = "de", warning = false, notifications = true)
        assertEquals(listOf(SystemCentral.NOTIFICATIONS), server.reconcileRendererFleet())
        assertEquals("Panel notifications takes effect without a reload", emptyList<String>(), launches)
    }

    /** An imported Keep ADB off is this panel's own, as any local write is, and a later reconcile leaves it alone. */
    @Test fun anImportedKeepAdbOffIsThisPanelsOwn() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1, keepOff = true)
        assertNull(server.applyManagedSettings(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)) { true })
        assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
        // A write invalidates the hardware snapshot; the stopped fixture cannot probe, so give it back.
        val hardware = snapshot(networkAdb = true)
        testApplication {
            application { routing { route("/api/v1") { with(server) { installConfigBundleRoutes() } } } }
            observations(server).snapCache.set(hardware)
            val imported = client.post("/api/v1/config/import") {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(ConfigBundle.fromValues(mapOf(SystemCentral.ADB_KEEP_OFF to "false")).serialize())
            }
            assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
            awaitTrue("the imported Keep ADB off Off is stored") { value(rig, SystemCentral.ADB_KEEP_OFF) == "false" }
            assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(rig))
            // A later reconcile leaves the imported value alone.
            observations(server).snapCache.set(hardware)
            assertEquals(emptyList<String>(), server.reconcileRendererFleet())
            assertEquals("false", value(rig, SystemCentral.ADB_KEEP_OFF))
        }
    }

    @Test fun allPanelsKeepAdbOffOnClosesAdbThroughItsLiveHandler() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        // The panel's own Network ADB is on.
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "network_adb", "ON"))
        assertTrue(rig.config.networkAdbEnabled)
        fleet(rig, 2, keepOff = true)
        assertEquals(listOf(SystemCentral.ADB_KEEP_OFF), server.reconcileRendererFleet())
        awaitTrue("Keep ADB off turned Network ADB off") { !rig.config.networkAdbEnabled }
        assertFalse("ADB is closed", listening.get())
        assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
        assertEquals(emptySet<String>(), own(rig))
    }

    /**
     * With nothing due the panel is not observed at all; with a value due and no capability reading to judge it by,
     * the value waits and the retry applies it once the panel can be observed.
     */
    @Test fun aDueValueWaitsForTheCapabilityReadingAndNothingDueNeedsNone() = runBlocking {
        PaneldServer.rendererRetryFirstMs = 20
        PaneldServer.rendererRetryMaxMs = 100
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        val retry = PaneldServer::class.java.getDeclaredField("rendererRetry").apply { isAccessible = true }
        forgetSnapshot(server)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertNull("nothing due schedules no retry", retry.get(server))
        fleet(rig, 2, language = "de")
        forgetSnapshot(server)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals("auto", value(rig, SystemCentral.UI_LANGUAGE))
        observations(server).snapCache.set(snapshot(networkAdb = true))
        awaitTrue("the retry applies the value once capabilities read") { value(rig, SystemCentral.UI_LANGUAGE) == "de" }
    }

    /**
     * All panels turns Keep ADB off Off while a lease holds ADB closed and cannot give it back yet: the panel waits,
     * still following All panels, rather than putting Keep ADB off back on as its own; once nothing holds ADB it
     * converges with no new apply.
     */
    @Test fun anAllPanelsOffThatCannotGiveTheLeaseBackWaitsAndNeverBecomesOwn() = runBlocking {
        PaneldServer.rendererRetryFirstMs = 20
        PaneldServer.rendererRetryMaxMs = 100
        val rig = started()
        val server = server(rig)
        fleet(rig, 1, keepOff = true)
        assertNull(server.applyManagedSettings(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)) { true })
        assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
        io.panelassistant.android.control.ManagedNetworkAdb.managed = true
        fleet(rig, 2, keepOff = false)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
        assertEquals(emptySet<String>(), own(rig))
        io.panelassistant.android.control.ManagedNetworkAdb.managed = false
        awaitTrue("All panels Off arrives once nothing holds ADB") { value(rig, SystemCentral.ADB_KEEP_OFF) == "false" }
        assertEquals(emptySet<String>(), own(rig))
    }

    @Test fun networkAdbOnWinsBeforeTheFleetOnReconciles() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        fleet(rig, 2, keepOff = true)
        assertEquals("false", value(rig, SystemCentral.ADB_KEEP_OFF))
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "network_adb", "ON"))
        assertTrue(rig.config.networkAdbEnabled)
        val ownAfterOn = own(rig)
        val reconciled = server.reconcileRendererFleet()
        assertEquals(
            Triple(setOf(SystemCentral.ADB_KEEP_OFF), emptyList<String>(), "false"),
            Triple(ownAfterOn, reconciled, value(rig, SystemCentral.ADB_KEEP_OFF)),
        )
        assertTrue(rig.config.networkAdbEnabled)
    }

    @Test fun fleetOffWaitsForConfigAdmissionBeforeGivingTheLeaseBack() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1, keepOff = true)
        assertNull(server.applyManagedSettings(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)) { true })
        observations(server).snapCache.set(snapshot(networkAdb = true))
        val priorOwner = ManagedNetworkAdb.owner
        var releases = 0
        val restore = requireNotNull(InstallProgress.start("Restore"))
        try {
            ManagedNetworkAdb.owner = object : ManagedNetworkAdb.Owner {
                override fun release(): Boolean {
                    releases++
                    ManagedNetworkAdb.managed = false
                    return true
                }

                override fun reconcile() = Unit
                override fun <T> turn(refuseIfLate: Boolean, waiting: T, press: () -> T): T = press()
            }
            ManagedNetworkAdb.managed = true
            fleet(rig, 2, keepOff = false)
            val reconciled = server.reconcileRendererFleet()
            assertEquals(
                Triple(emptyList<String>(), "true", 0),
                Triple(reconciled, value(rig, SystemCentral.ADB_KEEP_OFF), releases),
            )
        } finally {
            scope.cancel()
            ManagedNetworkAdb.owner = priorOwner
            ManagedNetworkAdb.managed = false
            InstallProgress.finish(restore, "test complete")
        }
    }

    @Test fun networkAdbOnMakesKeepAdbOffThisPanelsOwnAndAResetClosesAdbAgain() = runBlocking {
        val rig = started()
        val server = server(rig)
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "network_adb", "ON"))
        fleet(rig, 1, keepOff = true)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertTrue(rig.config.networkAdbEnabled)
        assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(rig))
        assertNull(server.applyManagedSettings(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)) { true })
        assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
        assertEquals(emptySet<String>(), own(rig))

        // Home Assistant's Network ADB switch: the exclusion stores Keep ADB off Off, this panel's own.
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "network_adb", "ON"))
        assertTrue(rig.config.networkAdbEnabled)
        assertEquals("false", value(rig, SystemCentral.ADB_KEEP_OFF))
        assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(rig))
        // Nothing own is overwritten by a later fleet change or reconcile: ADB stays open for the owner's tools.
        fleet(rig, 2, keepOff = true, language = "de")
        assertEquals(listOf(SystemCentral.UI_LANGUAGE), server.reconcileRendererFleet())
        assertTrue(rig.config.networkAdbEnabled)

        // Reset from Panel Assistant: Keep ADB off follows All panels On through its live handler.
        assertNull(server.applyManagedSettings(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)) { true })
        assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
        awaitTrue("Keep ADB off turned Network ADB off") { !rig.config.networkAdbEnabled }
        assertEquals(emptySet<String>(), own(rig))

        // The settings page's Network ADB ON does the same as Home Assistant's switch.
        testApplication {
            application { routing { route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities(networkAdb = true) } } } } }
            val on = client.submitForm("/api/v1/config", Parameters.build { append("network_adb", "true") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(on.bodyAsText(), HttpStatusCode.OK, on.status)
            assertTrue(rig.config.networkAdbEnabled)
            assertEquals("false", value(rig, SystemCentral.ADB_KEEP_OFF))
            assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(rig))
            // The Configure page reads the Reset it offers from the status block.
            val read = JSONObject(on.bodyAsText()).getJSONObject("system_central")
            assertEquals(true, read.getJSONObject("fleet").get(SystemCentral.ADB_KEEP_OFF))
            assertEquals(listOf(SystemCentral.ADB_KEEP_OFF), read.getJSONArray("own").let { a -> (0 until a.length()).map(a::getString) })

            // Reset from the Configure page.
            val reset = client.submitForm("/api/v1/config", Parameters.build { append(SystemCentral.CLEAR_OWN, SystemCentral.ADB_KEEP_OFF) }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(reset.bodyAsText(), HttpStatusCode.OK, reset.status)
            assertEquals(0, JSONObject(reset.bodyAsText()).getJSONObject("system_central").getJSONArray("own").length())
            awaitTrue("Keep ADB off turned Network ADB off") { !rig.config.networkAdbEnabled }
            assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
            val mixed = client.submitForm("/api/v1/config", Parameters.build {
                append(SystemCentral.CLEAR_OWN, SystemCentral.ADB_KEEP_OFF)
                append(SystemCentral.UI_LANGUAGE, "fr")
            }) { accept(ContentType.Application.Json) }
            assertEquals(HttpStatusCode.BadRequest, mixed.status)
            val ownerOnly = client.submitForm("/api/v1/config", Parameters.build { append(SystemCentral.CLEAR_OWN, "rest_api") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(HttpStatusCode.BadRequest, ownerOnly.status)
        }
    }

    @Test fun everyLocalWriterKeepsItsValueAndAResetFollowsAllPanelsAgain() = runBlocking {
        val rig = started()
        val server = server(rig)
        fleet(rig, 1)
        fleet(rig, 2, language = "de", notifications = true)
        server.reconcileRendererFleet()
        val hardware = requireNotNull(observations(server).snapCache.peek())

        testApplication {
            application {
                routing {
                    route("/api/v1") {
                        with(server) {
                            installDirectConfigPostRoute { Capabilities(networkAdb = true) }
                            installConfigBundleRoutes()
                        }
                    }
                }
            }
            // A Configure save.
            val saved = client.submitForm("/api/v1/config", Parameters.build { append(SystemCentral.UI_LANGUAGE, "fr") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
            assertEquals(setOf(SystemCentral.UI_LANGUAGE), own(rig))

            // A Configure save of the All panels value follows All panels again.
            val back = client.submitForm("/api/v1/config", Parameters.build { append(SystemCentral.UI_LANGUAGE, "de") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(back.bodyAsText(), HttpStatusCode.OK, back.status)
            assertEquals(emptySet<String>(), own(rig))

            // A Configure save of Keep ADB off: the switch's own live lane stores it, and it becomes own.
            observations(server).snapCache.set(hardware)
            val keepOff = client.submitForm("/api/v1/config", Parameters.build { append(SystemCentral.ADB_KEEP_OFF, "true") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(keepOff.bodyAsText(), HttpStatusCode.OK, keepOff.status)
            assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))
            assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(rig))

            // A bundle import keeps what it brings as this panel's own.
            observations(server).snapCache.set(hardware)
            val imported = client.post("/api/v1/config/import") {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(ConfigBundle.fromValues(mapOf(SystemCentral.NETWORK_WARNING to "false")).serialize())
            }
            assertEquals(imported.bodyAsText(), HttpStatusCode.OK, imported.status)
            assertEquals("false", value(rig, SystemCentral.NETWORK_WARNING))
            assertEquals(setOf(SystemCentral.ADB_KEEP_OFF, SystemCentral.NETWORK_WARNING), own(rig))

            // Restoring the revision before the import brings back the All panels value, which follows again.
            observations(server).snapCache.set(hardware)
            val revisions = JSONArray(client.get("/api/v1/config/revisions").bodyAsText())
            val restored = client.post("/api/v1/config/revisions/${revisions.getJSONObject(0).getLong("id")}/restore")
            assertEquals(restored.bodyAsText(), HttpStatusCode.OK, restored.status)
            assertEquals("true", value(rig, SystemCentral.NETWORK_WARNING))
            assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(rig))
        }

        // Nothing own is overwritten by a later fleet change or reconcile.
        fleet(rig, 3, language = "de", notifications = false)
        assertEquals(listOf(SystemCentral.NOTIFICATIONS), server.reconcileRendererFleet())
        assertEquals("true", value(rig, SystemCentral.ADB_KEEP_OFF))

        // Reset from Panel Assistant: the key follows All panels again at once; a repeat is a harmless success.
        assertNull(server.applyManagedSettings(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)) { true })
        assertEquals(emptySet<String>(), own(rig))
        assertEquals("false", value(rig, SystemCentral.ADB_KEEP_OFF))
        assertNull(server.applyManagedSettings(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)) { true })
    }

    @Test fun aPanelThatCannotControlAdbNeverTakesKeepAdbOff() = runBlocking {
        val rig = started()
        val server = server(rig, networkAdb = false)
        fleet(rig, 1)
        fleet(rig, 2, keepOff = true, language = "de")
        assertEquals(listOf(SystemCentral.UI_LANGUAGE), server.reconcileRendererFleet())
        assertEquals("false", value(rig, SystemCentral.ADB_KEEP_OFF))
        val values = JSONObject(ConfigValueProjection(
            rig.config, { emptyMap() }, { emptyMap() }, { emptyMap() }, { emptySet() }, { "{}" }, { "{}" }, { null },
            networkAdbManaged = { false },
        ).valuesJson(null))
        // The server is fixture-built, so the config reads its last observation: give it this one.
        assertTrue(values.has("system_central"))
        rig.config.observedCapabilities = { observations(server).snapCache.peek()?.caps }
        val block = JSONObject(ConfigValueProjection(
            rig.config, { emptyMap() }, { emptyMap() }, { emptyMap() }, { emptySet() }, { "{}" }, { "{}" }, { null },
            networkAdbManaged = { false },
        ).valuesJson(null)).getJSONObject("system_central")
        assertEquals(listOf(SystemCentral.ADB_KEEP_OFF), block.getJSONArray("unavailable").let { a -> (0 until a.length()).map(a::getString) })
        assertEquals(true, block.getJSONObject("fleet").get(SystemCentral.ADB_KEEP_OFF))
        // The renderer block is still there, unchanged in shape.
        assertTrue(values.getJSONObject("renderer_central").has("ambient"))
    }

    @Test fun anAppUpdateIsSentTheSystemSectionAndConvergesAtStart() = runBlocking {
        val rig = started()
        // The renderer build recorded revision 3 (renderer read, system not): offered as none, so it is sent again.
        val renderer = JSONObject().put(RendererCentral.THEME, "Follow Home Assistant").put(RendererCentral.IDLE_RETURN, 0)
            .put(RendererCentral.FULLSCREEN, true).put(RendererCentral.NATIVE_KIOSK, false)
        val store = PanelAssistantSharedSettingsStore.of(rig.config)
        assertEquals("applied", PanelAssistantSharedSettings.apply(JSONObject().put("id", "fleet").put("revision", 3)
            .put("settings", JSONObject().put("renderer", renderer)), store, false) { true }.outcome)
        assertTrue(rig.config.durableCommit { remove(SystemCentral.FLEET_PREF) })
        assertNull(store.applied())
        rig.config.setRaw(requireNotNull(SettingsRegistry.spec(SystemCentral.UI_LANGUAGE)), "fr")
        fleet(rig, 3, language = "de", keepOff = false)
        // The update changes no value the panel showed: its differing language is its own.
        assertEquals(setOf(SystemCentral.UI_LANGUAGE), own(rig))
        val server = server(rig)
        // The service start reconciles: nothing to write, every value stays.
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals("fr", value(rig, SystemCentral.UI_LANGUAGE))
        assertEquals(3L, store.applied()?.revision)
    }

    /** Waits up to [ms] for [done]; live handlers run on the command worker. */
    private fun awaitTrue(what: String, ms: Long = 5_000, done: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!done()) {
            assertTrue(what, System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }
}
