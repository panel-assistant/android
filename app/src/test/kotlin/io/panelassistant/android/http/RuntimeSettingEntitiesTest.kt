package io.panelassistant.android.http

import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.LiveSettingApplyResult
import io.panelassistant.android.control.BrightnessSetting
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.Config
import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.autoSleep
import io.panelassistant.android.autoSleepTouchDelaySeconds
import io.panelassistant.android.presenceMode
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.testsupport.PanelRuntimeRig
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dashboard theme select and the idle-return number (ha-integration #17): a change from Panel Assistant
 * reaches the setting and comes back as the entity's state, and a change on the panel's own pages reaches
 * Panel Assistant at once, through the reporter a session sends `report_state` from.
 */
internal class RuntimeSettingEntitiesTest : PanelRuntimeRig() {
    private val rigs = mutableListOf<Rig>()

    @After fun tearDown() {
        rigs.forEach { it.close() }
    }

    private val timeout = java.util.concurrent.atomic.AtomicInteger(45_000)

    private fun started(
        hasSystemBars: Boolean = true,
        hasProximity: Boolean = true,
        hasMicrophone: Boolean = true,
        haAreaAssigned: () -> Boolean = { true },
        commitsSucceed: () -> Boolean = { true },
        configure: (Config) -> Unit = {},
    ): Rig = rig(
        deviceSecure = false,
        haAreaAssigned = haAreaAssigned,
        commitsSucceed = commitsSucceed,
        hasSystemBars = hasSystemBars,
        hasProximity = hasProximity,
        hasMicrophone = hasMicrophone,
        screenOffTimeout = io.panelassistant.android.control.ScreenTimeoutController(
            read = timeout::get,
            write = { timeout.set(it); true },
        ),
        configure = { config ->
            config.ensurePanelId { "entity_panel" }
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Entity panel")
            configure(config)
        },
    ).also { it.start(); rigs += it }

    /** A Panel Assistant session past its full sync; [state] reads what it has reported for a channel. */
    private class Session(rig: Rig) {
        private val reporter = PanelAssistantStateReporter(log = {})
        private val reported = mutableMapOf<String, JSONObject>()
        private var id = 1L

        init {
            rig.core.addStateSink(reporter.bindShape(rig.core::nativeChannelShape))
            assertTrue(runBlocking { rig.core.observeForNativeHello { true } })
            drainStatePump()
            reporter.open(reporter.offer().descriptors)
            repeat(2) { assertTrue("full sync step $it", send()) }
            assertTrue(reporter.fullSyncComplete())
        }

        private fun send(): Boolean {
            val message = reporter.next(id, "entity-session", 0L) ?: return false
            val observations = JSONObject(message).getJSONArray("observations")
            for (i in 0 until observations.length()) observations.getJSONObject(i).let { reported[it.getString("channel")] = it }
            reporter.onResult(PanelAssistantReportResult.Acknowledged(id++, emptyMap()), 0L)
            return true
        }

        /** The channel's latest reported observation once [expected] holds, sending each delta as it comes. */
        fun state(channel: String, expected: (JSONObject) -> Boolean = { true }): JSONObject {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline) {
                drainStatePump()
                while (send()) Unit
                reported[channel]?.takeIf(expected)?.let { return it }
                Thread.sleep(5)
            }
            error("$channel never reported as expected; last ${reported[channel]}")
        }

        fun value(channel: String, expected: Any): JSONObject = state(channel) { it.opt("value") == expected }
    }

    @Test fun panelAssistantChangesTheThemeAndIdleReturnAndSeesThemBack() {
        val rig = started()
        val session = Session(rig)
        assertEquals("follow", session.state("dashboard_theme").get("value"))
        assertEquals(0, session.state("dashboard_idle_return").get("value"))

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_theme", "dark"))
        assertEquals("Dark", rig.config.dashboardTheme)
        session.value("dashboard_theme", "dark")

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_idle_return", "15"))
        assertEquals(15, rig.config.dashboardIdleReturnMin)
        session.value("dashboard_idle_return", 15)
    }

    @Test fun zoomReloadsOnlyTheBuiltInDashboardAndOnlyWhenChanged() {
        val rig = started()
        val session = Session(rig)
        val key = "dashboard_zoom"
        val before = BuiltinDashboard.reloadRequests()
        try {
            for (percent in listOf(50, 100, 300, 300)) {
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, key, percent.toString()))
                assertEquals(percent, rig.config.dashboardZoom)
                session.value(key, percent)
            }
            assertEquals(before + 3, BuiltinDashboard.reloadRequests())
            for (invalid in listOf(49.0, 100.5, 301.0)) {
                assertEquals(PanelAssistantCommandResult.Refused("invalid_value"), submitNative(rig, key, CommandValue.Quantity(invalid)))
            }
            assertEquals(300, rig.config.dashboardZoom)
            rig.config.setDashboardPackage("com.example.dashboard")
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, key, "90"))
            assertEquals(before + 3, BuiltinDashboard.reloadRequests())
            Session(rig).value(key, 90)
        } finally {
            BuiltinDashboard.consumeSupersededReload()
        }
    }

    @Test fun ceilingPreservesAutomaticModeAndRefusesAnEmptyRange() {
        val key = "auto_brightness_maximum_percent"
        val rig = rig(lightChannel = { false }, configure = {
            it.setAutoBrightness(true)
            it.setAutoBrightnessMinimumPercent(30)
            it.setAutoBrightnessHaEntity("sensor.lux")
        }).also { rigs += it; it.start() }
        val session = Session(rig)
        for (invalid in listOf(29.0, 30.0, 70.5, 101.0)) {
            assertEquals(PanelAssistantCommandResult.Refused("invalid_value"), submitNative(rig, key, CommandValue.Quantity(invalid)))
            assertEquals(30, rig.config.autoBrightnessMinimumPercent)
            assertEquals(100, rig.config.autoBrightnessMaximumPercent)
        }
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, key, "31"))
        assertTrue(rig.config.autoBrightness)
        assertEquals(30, rig.config.autoBrightnessMinimumPercent)
        session.value(key, 31)
        Session(rig).value(key, 31)

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "auto_brightness", "OFF"))
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, key, "70"))
        assertEquals(false, rig.config.autoBrightness)
        session.value(key, 70)
        assertEquals(LiveSettingApplyResult.APPLIED, rig.commands.applySetting("auto_brightness_ha_entity", ""))
        assertTrue(key in rig.core.nativeChannelShape().unsupported)
        assertEquals(LiveSettingApplyResult.APPLIED, rig.commands.applySetting("auto_brightness_ha_entity", "sensor.lux"))
        Session(rig).value(key, 70)
    }

    /** The light never changes and the clock stands still here, so nothing but the command can move the backlight again. */
    @Test fun sensitivityReappliesTheBrightnessAtOnceWithoutRestartingTheLightSource() {
        val written = java.util.concurrent.LinkedBlockingQueue<Int>()
        val rig = rig(configure = { it.setAutoBrightness(true) }, brightnessSetting = object : BrightnessSetting {
            override fun read() = 128
            override fun write(value: Int): Boolean = written.add(value)
        }).also { rigs += it; it.start() }
        requireNotNull(rig.automatic).submitPanelLux(200.0)
        assertNotNull("the first light sample sets the backlight", written.poll(5, TimeUnit.SECONDS))

        assertEquals(LiveSettingApplyResult.APPLIED, rig.commands.applySetting("auto_brightness_response_percent", "90"))
        assertEquals(90, rig.config.autoBrightnessResponsePercent)
        assertNotNull("the new sensitivity is applied without waiting for the light to change", written.poll(5, TimeUnit.SECONDS))
        assertEquals("the light source keeps running", 0, rig.lightSourceRestarts.get())

        assertEquals(LiveSettingApplyResult.APPLIED, rig.commands.applySetting("auto_brightness", "false"))
        assertEquals("turning auto-brightness off does rebind it", 1, rig.lightSourceRestarts.get())
    }

    @Test fun thePanelAppsOwnUpdateIsOfferedAndTheCompanionsIsStatedRetired() {
        val shape = rig().also { rigs += it; it.start() }.core.nativeChannelShape()
        assertEquals(listOf("update_paneld"), shape.served.filter { it.startsWith("update_") })
        assertTrue("update_companion" in shape.unsupported)
    }

    @Test fun ceilingWithoutAnyLightSourceIsUnavailable() {
        val key = "auto_brightness_maximum_percent"
        var light: Boolean? = null
        val rig = rig(lightChannel = { light }).also { rigs += it; it.start() }
        assertTrue(key !in rig.core.nativeChannelShape().served)
        assertTrue(key !in rig.core.nativeChannelShape().unsupported)
        light = true
        rig.core.notifyLightAvailabilityChanged()
        Session(rig).value(key, 100)
        light = false
        rig.core.notifyLightAvailabilityChanged()
        assertTrue(key in rig.core.nativeChannelShape().unsupported)
        assertEquals(PanelAssistantCommandResult.Failed("hardware_unavailable"), submitNative(rig, key, "50"))
        assertEquals(100, rig.config.autoBrightnessMaximumPercent)
    }

    @Test fun fractionalIdleReturnCommandsAgreeWithConfigureCanonicalSaves() {
        val rig = started()
        val session = Session(rig)
        val spec = requireNotNull(SettingsRegistry.spec("dashboard_idle_return_min"))
        val authority = LiveSettingAuthority(setOf(spec.key))
        val server = routeServer(rig.config) { key, normalized ->
            authority.applyOrQueueOutcome(key, normalized, rig.config.getRaw(spec)) { appliedKey, value, before ->
                rig.commands.applySetting(appliedKey, value, before)
            }
        }
        val native = mutableListOf<String>()
        val configure = mutableListOf<String>()
        testApplication {
            application {
                routing { route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } } }
            }
            // The packaged Configure control sends these canonical strings after its change event.
            // The paired browser test exercises that normalization for the same three inputs.
            for ((input, rounded) in listOf("2.4" to "2", "2.5" to "3", "2.6" to "3")) {
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_idle_return", input))
                val stored = rig.config.getRaw(spec)
                assertEquals(stored.toInt(), rig.config.dashboardIdleReturnMin)
                session.value("dashboard_idle_return", stored.toInt())
                native += stored

                val response = client.submitForm("/api/v1/config", Parameters.build { append(spec.key, rounded) }) {
                    accept(ContentType.Application.Json)
                }
                assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
                assertEquals(rounded, rig.config.getRaw(spec))
                session.value("dashboard_idle_return", rounded.toInt())
                configure += rig.config.getRaw(spec)
            }
            // Raw HTTP stays strict: normalization belongs to the typed caller, not integer storage.
            val refused = client.submitForm("/api/v1/config", Parameters.build { append(spec.key, "2.5") }) {
                accept(ContentType.Application.Json)
            }
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertTrue(refused.bodyAsText().contains("expected an integer"))
            assertEquals("3", rig.config.getRaw(spec))
        }
        println("idle-return native stored/reported=$native Configure stored/reported=$configure")
        assertEquals(listOf("2", "3", "3"), configure)
        assertEquals(configure, native)
    }

    @Test fun aChangeOnTheSettingsPageReachesPanelAssistantWithoutWaitingForAPass() {
        val rig = started()
        val session = Session(rig)
        val authority = LiveSettingAuthority(setOf("dashboard_theme", "dashboard_idle_return_min"))
        val server = routeServer(rig.config) { key, normalized ->
            val previous = rig.config.getRaw(requireNotNull(SettingsRegistry.spec(key)))
            authority.applyOrQueueOutcome(key, normalized, previous) { appliedKey, value, before ->
                rig.commands.applySetting(appliedKey, value, before)
            }
        }

        fixtureSetField(server, "onReconfigure", rig.core::publishConfigurationChanges)
        testApplication {
            application {
                routing { route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities() } } } }
            }
            val response = client.submitForm(
                url = "/api/v1/config",
                formParameters = Parameters.build {
                    append("dashboard_theme", "Light")
                    append("dashboard_zoom", "120")
                    append("dashboard_idle_return_min", "20")
                },
            ) { accept(ContentType.Application.Json) }
            assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
        }

        assertEquals("Light", rig.config.dashboardTheme)
        session.value("dashboard_theme", "light")
        session.value("dashboard_idle_return", 20)
        session.value("dashboard_zoom", 120)
    }

    /** A restore stores the panel's own gestures without writing the wave switch, which shows them. */
    @Test fun ownGestureChoicesReachTheWaveSwitchWithoutWaitingForAPass() {
        val rig = started()
        val session = Session(rig)
        rig.config.setRaw(requireNotNull(SettingsRegistry.spec("gesture_overrides")), """{"wave":"event"}""")
        rig.core.publishConfigurationChanges(setOf("gesture_overrides"))
        session.value("wake_on_wave", true)
    }

    /** A scene that turns on a switch already on must leave the wave doing what the owner chose. */
    @Test fun turningOnAWaveSwitchThatIsAlreadyOnKeepsThePanelsWaveAction() {
        for (allPanels in listOf(null, "event")) {
            val rig = started()
            allPanels?.let {
                rig.config.prefs.edit().putString(
                    io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore.GESTURES_PREF, """{"wave":"$it"}""",
                ).commit()
            }
            rig.config.setRaw(requireNotNull(SettingsRegistry.spec("gesture_overrides")), """{"wave":"screensaver"}""")
            rig.core.publishConfigurationChanges(setOf("gesture_overrides"))
            val session = Session(rig)
            session.value("wake_on_wave", true)
            fun wave() = io.panelassistant.android.gesture.PanelGestureRuntime.waveAction(rig.config, proximityReady = true)

            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "wake_on_wave", "on"))
            assertEquals("All panels $allPanels", "screensaver", wave())
            session.value("wake_on_wave", true)

            // A real change still changes the wave.
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "wake_on_wave", "off"))
            session.value("wake_on_wave", false)
            assertEquals("none", wave())
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "wake_on_wave", "on"))
            session.value("wake_on_wave", true)
            assertEquals(allPanels ?: "wake", wave())
        }
    }

    /** The select shows the owner's choice; an Ambient flip changes only the scheme it resolves to. */
    @Test fun anAmbientFlipLeavesTheSelectOnAmbient() {
        val rig = started { it.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_theme")), "Ambient") }
        val session = Session(rig)
        session.value("dashboard_theme", "ambient")

        rig.config.setDashboardAmbientDark(true)
        rig.core.reconcileAll()
        assertEquals("ambient", session.state("dashboard_theme").get("value"))
    }

    /** Idle return acts only in the built-in renderer, so another dashboard app leaves the number unavailable. */
    @Test fun idleReturnIsUnavailableUnderAnotherDashboardApp() {
        val rig = started { it.setDashboardPackage("com.example.dashboard") }
        val session = Session(rig)
        assertEquals("unavailable", session.state("dashboard_idle_return").getString("state"))
    }

    @Test fun dashboardSettingsAndIdleGuardApplyWithLegacyPreference() {
        val rig = started { it.edit { putBoolean("device_local_hardened_security", true) } }
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_theme", "light"))
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_idle_return", "5"))
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "prevent_idle_dim", "OFF"))
    }

    /**
     * Prevent idle dim holds Android's screen-off timeout at "never", so the number is unavailable while it is on
     * and follows the timeout both ways once it is off.
     */
    @Test fun theScreenOffTimeoutFollowsAndroidBothWaysOnlyWhilePreventIdleDimIsOff() {
        val rig = started()
        val session = Session(rig)
        assertEquals("unavailable", session.state("screen_off_timeout").getString("state"))
        assertTrue(submitNative(rig, "screen_off_timeout", "300") is PanelAssistantCommandResult.Failed)

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "prevent_idle_dim", "OFF"))
        session.value("screen_off_timeout", timeout.get() / 1_000)

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen_off_timeout", "300"))
        assertEquals(300_000, timeout.get())
        session.value("screen_off_timeout", 300)

        // Changed in Android's own settings, which the service's observer turns into this reconcile.
        timeout.set(900_000)
        rig.core.reconcile("screen_off_timeout")
        session.value("screen_off_timeout", 900)
    }

    @Test fun screenOffTimeoutAppliesWithLegacyPreferenceOncePreventIdleDimIsOff() {
        val rig = started {
            it.setRaw(requireNotNull(SettingsRegistry.spec("prevent_idle_dim")), "false")
            it.edit { putBoolean("device_local_hardened_security", true) }
        }
        val broker = LocalApprovalBroker.instance
        val before = broker.pending().map { it.id }.toSet()
        try {
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen_off_timeout", "120"))
            assertEquals(120_000, timeout.get())
            assertEquals(emptyList<String>(), broker.pending().map { it.id }.filter { it !in before })
        } finally {
            broker.pending().filter { it.id !in before }.forEach { broker.deny(it.id) }
        }
    }

    /** Hide Android system bars and the touch inactivity delay (ha-integration #17, the reporter's remaining items). */
    @Test fun panelAssistantChangesFullscreenAndTouchDelayAndSeesThemBack() {
        val rig = started()
        val session = Session(rig)
        session.value("dashboard_fullscreen", true)
        session.value("auto_sleep_touch_delay", 30)

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_fullscreen", "OFF"))
        assertEquals(false, rig.config.dashboardFullscreen)
        session.value("dashboard_fullscreen", false)

        val refreshes = rig.autoSleepInputChanges.get()
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "auto_sleep_touch_delay", "120"))
        assertEquals(120, rig.config.autoSleepTouchDelaySeconds)
        session.value("auto_sleep_touch_delay", 120)
        // The running controller re-reads the delay, which replaces its deadline (AutoSleepControllerTest).
        assertEquals(refreshes + 1, rig.autoSleepInputChanges.get())
    }

    @Test fun fullscreenAndTouchDelayChangedOnTheSettingsPageReachPanelAssistant() {
        val rig = started()
        val session = Session(rig)
        val keys = setOf("dashboard_fullscreen", "auto_sleep_touch_delay_seconds")
        val authority = LiveSettingAuthority(keys)
        val server = routeServer(rig.config) { key, normalized ->
            val previous = rig.config.getRaw(requireNotNull(SettingsRegistry.spec(key)))
            authority.applyOrQueueOutcome(key, normalized, previous) { appliedKey, value, before ->
                rig.commands.applySetting(appliedKey, value, before)
            }
        }
        testApplication {
            application {
                routing { route("/api/v1") { with(server) { installDirectConfigPostRoute { Capabilities(hasAndroidStatusBar = true) } } } }
            }
            val response = client.submitForm(
                url = "/api/v1/config",
                formParameters = Parameters.build {
                    append("dashboard_fullscreen", "false")
                    append("auto_sleep_touch_delay_seconds", "45")
                },
            ) { accept(ContentType.Application.Json) }
            assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
        }
        session.value("dashboard_fullscreen", false)
        session.value("auto_sleep_touch_delay", 45)
        assertEquals(1, rig.autoSleepInputChanges.get())
    }

    /** Hiding the bars acts only in the built-in renderer, so another dashboard app leaves the switch unavailable. */
    @Test fun fullscreenIsUnavailableUnderAnotherDashboardApp() {
        val rig = started { it.setDashboardPackage("com.example.dashboard") }
        val session = Session(rig)
        assertEquals("unavailable", session.state("dashboard_fullscreen").getString("state"))
    }

    /** A panel with no Android bar to hide has nothing for the switch to do. */
    @Test fun fullscreenIsUnavailableWithoutSystemBars() {
        val rig = started(hasSystemBars = false)
        val session = Session(rig)
        assertEquals("unavailable", session.state("dashboard_fullscreen").getString("state"))
    }

    /** Neither asks for approval on the panel, with the retired Hardened preference still stored. */
    @Test fun fullscreenAndTouchDelayApplyWithoutApprovalUnderLegacyPreference() {
        val rig = started { it.edit { putBoolean("device_local_hardened_security", true) } }
        val broker = LocalApprovalBroker.instance
        val before = broker.pending().map { it.id }.toSet()
        try {
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "dashboard_fullscreen", "OFF"))
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "auto_sleep_touch_delay", "60"))
            assertEquals(emptyList<String>(), broker.pending().map { it.id }.filter { it !in before })
        } finally {
            broker.pending().filter { it.id !in before }.forEach { broker.deny(it.id) }
        }
    }

    /** The old auto-sleep source is the presence select (schema 18 migration); it already works both ways. */
    @Test fun presenceIsTheAutoSleepSourceSelectBothWays() {
        val rig = started()
        val session = Session(rig)
        val switchWrites = rig.autoSleepConfigChanges.get()
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "presence", "off"))
        assertEquals(io.panelassistant.android.PresenceMode.OFF, rig.config.presenceMode)
        session.value("presence", "off")
        // The controller re-reads presence without settling a pending Auto-sleep switch write.
        assertEquals(1, rig.autoSleepInputChanges.get())
        assertEquals(switchWrites, rig.autoSleepConfigChanges.get())
    }

    /** As on Configure, the sensor modes need a proximity sensor; Off and Home Assistant device do not. */
    @Test fun presenceRefusesSensorModesWithoutAProximitySensor() {
        val rig = started(hasProximity = false)
        val session = Session(rig)
        val before = rig.config.presenceMode
        for (mode in listOf("automatic", "manual", "hybrid")) {
            assertTrue(mode, submitNative(rig, "presence", mode) is PanelAssistantCommandResult.Failed)
            assertEquals(before, rig.config.presenceMode)
        }
        assertEquals(0, rig.autoSleepInputChanges.get())
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "presence", "off"))
        session.value("presence", "off")
    }

    /**
     * Configure refuses to start following Home Assistant presence on a panel with no Area
     * (`autoSleepRequiresHaAdmission`); Panel Assistant's Presence select and Auto-sleep switch make the same check.
     */
    @Test fun followingHomeAssistantPresenceNeedsAnAreaFromPanelAssistantToo() {
        val area = java.util.concurrent.atomic.AtomicBoolean(false)
        val rig = started(haAreaAssigned = area::get) {
            it.setRaw(requireNotNull(SettingsRegistry.spec("presence_mode")), "off")
            it.setRaw(requireNotNull(SettingsRegistry.spec("auto_sleep")), "true")
        }
        val session = Session(rig)
        assertTrue(submitNative(rig, "presence", "home_assistant") is PanelAssistantCommandResult.Failed)
        assertEquals(io.panelassistant.android.PresenceMode.OFF, rig.config.presenceMode)
        session.value("presence", "off")
        assertEquals(0, rig.autoSleepInputChanges.get())

        // Auto-sleep off, then on with Home Assistant presence chosen: the switch makes the same check.
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "auto_sleep", "OFF"))
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "presence", "home_assistant"))
        assertTrue(submitNative(rig, "auto_sleep", "ON") is PanelAssistantCommandResult.Failed)
        assertEquals(false, rig.config.autoSleep)

        area.set(true)
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "auto_sleep", "ON"))
        assertEquals(true, rig.config.autoSleep)
    }

    /** A presence choice that does not reach storage is not acknowledged and does not reach the controller. */
    @Test fun aPresenceSaveThatFailsIsNotApplied() {
        val commits = java.util.concurrent.atomic.AtomicBoolean(true)
        val rig = started(commitsSucceed = commits::get)
        Session(rig)
        commits.set(false)
        assertTrue(submitNative(rig, "presence", "off") is PanelAssistantCommandResult.Failed)
        assertEquals(0, rig.autoSleepInputChanges.get())
    }

    /** The owner's microphone mute from Home Assistant: stored durably and reported back, both ways. */
    @Test fun panelAssistantMutesAndUnmutesTheMicrophoneAndSeesItBack() {
        val rig = started()
        val session = Session(rig)
        val spec = requireNotNull(SettingsRegistry.spec("microphone_mute"))
        assertTrue("served where the panel has a microphone", "microphone_mute" in rig.core.nativeChannelShape().served)
        session.value("microphone_mute", false)

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "microphone_mute", "ON"))
        assertEquals(true, rig.config.microphoneMute)
        assertEquals("true", rig.config.getRaw(spec))
        session.value("microphone_mute", true)

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "microphone_mute", "OFF"))
        assertEquals(false, rig.config.microphoneMute)
        session.value("microphone_mute", false)
    }

    /** A mute that does not reach storage is not acknowledged to Home Assistant. */
    @Test fun aMuteThatCannotBeStoredIsNotApplied() {
        val commits = java.util.concurrent.atomic.AtomicBoolean(true)
        val rig = started(commitsSucceed = commits::get)
        Session(rig)
        commits.set(false)
        assertTrue(submitNative(rig, "microphone_mute", "ON") !is PanelAssistantCommandResult.Applied)
    }

    /** A panel without a microphone states the switch unsupported and refuses it either way, storing nothing. */
    @Test fun aPanelWithoutAMicrophoneStatesTheMuteUnsupportedAndRefusesIt() {
        val rig = started(hasMicrophone = false)
        val shape = rig.core.nativeChannelShape()
        assertTrue("microphone_mute" in shape.unsupported)
        assertTrue("microphone_mute" !in shape.served)
        for (payload in listOf("ON", "OFF")) {
            assertEquals(
                payload,
                PanelAssistantCommandResult.Failed(io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                submitNative(rig, "microphone_mute", payload),
            )
        }
        assertEquals(false, rig.config.microphoneMute)
        assertTrue("nothing stored", rig.config.getRaw(requireNotNull(SettingsRegistry.spec("microphone_mute"))) == "false")
    }

    /** A mute set on the panel's Configure page reaches Panel Assistant at once, both ways. */
    @Test fun aMuteSetOnTheSettingsPageReachesPanelAssistant() {
        val rig = started()
        val session = Session(rig)
        val spec = requireNotNull(SettingsRegistry.spec("microphone_mute"))
        val authority = LiveSettingAuthority(setOf(spec.key))
        val server = routeServer(rig.config) { key, normalized ->
            authority.applyOrQueueOutcome(key, normalized, rig.config.getRaw(spec)) { appliedKey, value, before ->
                rig.commands.applySetting(appliedKey, value, before)
            }
        }
        val microphone = Capabilities(microphone = io.panelassistant.android.audio.MicrophonePresence.PROVEN)
        testApplication {
            application {
                routing { route("/api/v1") { with(server) { installDirectConfigPostRoute { microphone } } } }
            }
            for (muted in listOf(true, false)) {
                val response = client.submitForm("/api/v1/config", Parameters.build { append(spec.key, muted.toString()) }) {
                    accept(ContentType.Application.Json)
                }
                assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
                assertEquals(muted, rig.config.microphoneMute)
                session.value("microphone_mute", muted)
            }
        }
    }

    /** A mute written outside a command (a bundle import, a restore) is reported once the service refreshes it. */
    @Test fun aMuteStoredOutsideACommandIsReportedOnRefresh() {
        val rig = started()
        val session = Session(rig)
        session.value("microphone_mute", false)
        rig.config.setRaw(requireNotNull(SettingsRegistry.spec("microphone_mute")), "true")
        assertTrue(io.panelassistant.android.configOwnerRefreshPlan(setOf("microphone_mute")).microphoneMute)
        rig.core.publishMicrophoneMuteState()
        session.value("microphone_mute", true)
    }
}
