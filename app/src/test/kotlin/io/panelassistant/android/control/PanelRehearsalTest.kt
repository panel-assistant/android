package io.panelassistant.android.control

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.FakeSensorManager
import android.hardware.SensorManager
import android.os.SystemClock
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.hardware.GpioControl
import io.panelassistant.android.hardware.LedBackend
import io.panelassistant.android.hardware.LedController
import io.panelassistant.android.hardware.LedFactory
import io.panelassistant.android.hardware.LedNativeDriver
import io.panelassistant.android.hardware.NoOpLedController
import io.panelassistant.android.hardware.Rk3576LedController
import io.panelassistant.android.hardware.SocketLedController
import io.panelassistant.android.hardware.SysfsLedController
import io.panelassistant.android.http.DiagReader
import io.panelassistant.android.input.AccessibilityKeyRouter
import io.panelassistant.android.input.ButtonBus
import io.panelassistant.android.input.EvdevStreamSession
import io.panelassistant.android.input.LocalRelayBinding
import io.panelassistant.android.metrics.PanelMetrics
import io.panelassistant.android.metrics.RoomClimate
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.HelperGpioState
import io.panelassistant.android.platform.HelperRelayClass
import io.panelassistant.android.platform.NoVendorScreen
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.platform.VendorScreen
import io.panelassistant.android.sensors.ExCtlHumanPresenceReader
import io.panelassistant.android.sensors.GpioProximityStreamSession
import io.panelassistant.android.sensors.ProximityAcquisition
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.sensors.StkRawProximityReader
import io.panelassistant.android.sensors.Vi530xRangeSession
import io.panelassistant.android.sensors.proximityAcquisition
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared data-driven hardware rehearsal across panel profiles.
 *
 * Each panel is built from a JSON data file under `app/src/test/resources/panel-rehearsal/` whose
 * expected values come from firmware analysis or recorded owner/bench reports — never copied from
 * the device-profile YAML alone. Every case drives the real production controllers from command to
 * device write and from sensor event to reported Panel Assistant state.
 *
 * Note: a pretend panel proves our Android app code (resolution, actuation, decoding, reporting,
 * and degradation), not the physical hardware itself.
 */
internal class PanelRehearsalTest : PanelRuntimeRig() {

    @After
    fun resetSharedInputRouter() {
        AccessibilityKeyRouter.configure(fakeProfile())
        BuiltinDashboard.releaseKeepScreenOn(false)
        BuiltinDashboard.onScreenAwake(true)
    }

    // ---- Stage 2: Measured panels (prove the shared rehearsal on real-measured anchors) ----

    @Test fun measuredNspanelPro() = rehearseModel("nspanel-pro")

    @Test fun measuredTpa10() = rehearseModel("tpa10")

    @Test fun measuredShellyWallDisplayX2i() = rehearseModel("shelly-wall-display-x2i")

    // ---- Stage 3: Unowned panels (ordered most owners first) ----

    @Test fun unownedNspanelProGen2() = rehearseModel("nspanel-pro-gen2")

    @Test fun unownedSznanerQ10Pro() = rehearseModel("sznaner-q10-pro")

    @Test fun unownedZxSmt156() = rehearseModel("zx-smt156")

    @Test fun unownedShellyWallDisplayXl() = rehearseModel("shelly-wall-display-xl")

    @Test fun unownedShellyWallDisplayX1i() = rehearseModel("shelly-wall-display-x1i")

    @Test fun unownedSmt1019() = rehearseModel("smt1019")

    @Test fun unownedAmazonFireHd10Trona() = rehearseModel("amazon-fire-hd-10-trona")

    @Test fun unownedS9e() = rehearseModel("s9e")

    @Test fun unownedZxSmt97() = rehearseModel("zx-smt97")

    @Test fun unownedShellyWallDisplayX1() = rehearseModel("shelly-wall-display-x1")

    @Test fun unownedShellyWallDisplayX2() = rehearseModel("shelly-wall-display-x2")

    @Test fun unownedShellyWallDisplayU1() = rehearseModel("shelly-wall-display-u1")

    @Test fun unownedShellyWallDisplayD1() = rehearseModel("shelly-wall-display-d1")

    @Test fun unownedSunworldP76s01() = rehearseModel("sunworld-p76s01")

    @Test fun unownedSmatekT6eS6e() = rehearseModel("smatek-t6e-s6e")

    @Test fun unownedSznanerPx30() = rehearseModel("sznaner-px30")

    // ---- Known production fault surfaced by Stage 4 (kept like ScreenSequenceKnownFaultsTest) ----

    /**
     * Real fault surfaced by Stage 4 on all 7 `bl_power` profiles (`tpa10`, `smt1019`,
     * `sunworld-p76s01`, `nspanel-pro`, `s9e`, `smatek-t6e-s6e`, `sznaner-px30`), introduced by
     * commit `df18229750` in `ScreenController.kt`.
     *
     * When a `daemon-blpower` or `su-blpower` panel runs without the root helper and without `su`
     * (the stock out-of-the-box unrooted state of `tpa10`, `smt1019`, and `sunworld-p76s01`, or a
     * helperless `su-blpower` panel whose `bl_power` sysfs node is missing), `observedLit()` returns
     * `null` (no helper `BLPOWER` answer) and `completeWake()` rejects `unprovenBlPower`:
     * 1) Even on a freshly booted lit panel, Home Assistant brightness commands call `ensureOn(level)`,
     *    which treats `observedLit() == null` as not-lit, calls `wakeInternal()`, and fails with
     *    `ACTUATION_FAILED` before `setBrightness(level)` ever runs.
     * 2) `ScreenController.sleep()` degrades cleanly to `appliedOffRoute = BRIGHTNESS_ZERO`
     *    (`bl_power` never touched) and returns `Applied`, freezing `BuiltinDashboard` and arming
     *    `WakeTap`. On wake — via Home Assistant `screen ON` or tapping `WakeTap` — `wakeInternal()`
     *    raises brightness > 0 then `completeWake()` rejects `unprovenBlPower`, leaving the lit panel
     *    untouchable (`WakeTap` armed), dashboard-frozen, and reporting `Failed`.
     *
     * This test fails once the fault is fixed in `ScreenController.kt`: remove it and switch the
     * known-fault helpers below to assert normal `Applied` brightness and wake completion.
     */
    @Test fun knownFaultBlPowerDegradedWakeWedgesWithoutHelper() {
        val spec = loadSpec("tpa10")
        val profile = resolveProfile(spec.facts)
        SystemClock.beginSensorTest()
        val panel = PretendPanel(spec, profile, rootAllowed = false, helperAllowed = false)
        val reporter = panel.buildSensorReporter()
        val rig = panel.buildRig(reporter)
        try {
            rig.config.attachProfile(profile)
            rig.start()
            assertTrue(runBlocking { rig.core.observeForNativeHello { true } })

            // Fault part 1: even before any off, HA brightness through ScreenController.ensureOn fails.
            assertBlPowerHelperlessBrightnessKnownFault(spec.id, rig, panel, spec.expect.brightnessRequest)

            // Off degrades cleanly to brightness-zero (never touches bl_power).
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
            barrier(rig, "screen")
            assertEquals("brightness-zero", rig.screen.routeSelection().selected?.yamlName)
            assertEquals(0, panel.brightnessSetting.read())
            assertTrue(panel.wakeTap.armed)
            assertFalse(BuiltinDashboard.screenAwakeNow)

            // Fault part 2: both HA ON and a local WakeTap raise brightness > 0 yet fail to finish wake.
            assertBlPowerDegradedWakeKnownFault(spec.id, rig, panel)
            panel.wakeTap.fireTap()
            assertTrue(
                "Known fault BLPOWER_DEGRADED_WAKE_WEDGES_WITHOUT_HELPER did not reproduce on tap — remove this test and assert normal wake",
                rig.screen.isIntendedOff() && panel.wakeTap.armed && !BuiltinDashboard.screenAwakeNow,
            )
        } finally {
            runCatching { reporter.stop().get(5, TimeUnit.SECONDS) }
            rig.close()
            panel.close()
            SystemClock.endSensorTest()
        }
    }

    private fun assertBlPowerHelperlessBrightnessKnownFault(
        modelId: String,
        rig: Rig,
        panel: PretendPanel,
        brightness: Int,
    ) {
        val before = panel.brightnessSetting.read()
        val res = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = brightness))
        barrier(rig, "screen")
        val hint = "Known fault BLPOWER_DEGRADED_WAKE_WEDGES_WITHOUT_HELPER (brightness on lit helperless panel) " +
            "no longer reproduces on $modelId — remove this known-fault check and assert Applied."
        assertEquals(hint, PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED), res)
        assertEquals(hint, before, panel.brightnessSetting.read())
    }

    private fun assertBlPowerDegradedWakeKnownFault(modelId: String, rig: Rig, panel: PretendPanel) {
        val wakeResult = submitNative(rig, "screen", CommandValue.Light(on = true))
        barrier(rig, "screen")
        val hint = "Known fault BLPOWER_DEGRADED_WAKE_WEDGES_WITHOUT_HELPER no longer reproduces on $modelId — " +
            "remove this known-fault check and assert Applied + wakeTap disarmed + dashboard awake."
        assertEquals(hint, PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED), wakeResult)
        assertTrue("$hint (brightness should still have been raised before completeWake rejected it)", (panel.brightnessSetting.read() ?: 0) > 0)
        assertTrue(hint, rig.screen.isIntendedOff())
        assertTrue(hint, panel.wakeTap.armed)
        assertFalse(hint, BuiltinDashboard.screenAwakeNow)
    }

    // ---- Core shared rehearsal ----

    protected fun rehearseModel(modelId: String) {
        val spec = loadSpec(modelId)
        assertTrue(
            "${spec.id}: evidence must be measured, spec, or owner (was '${spec.evidence}')",
            spec.evidence in setOf("measured", "spec", "owner"),
        )
        assertTrue("${spec.id}: source provenance must be non-blank", spec.source.isNotBlank())

        val profile = resolveProfile(spec.facts)
        assertEquals("${spec.id}: resolved bundled profile", spec.id, profile.id)

        rehearseHappyPath(spec, profile)
        rehearseScreenSequence(spec, profile)
        rehearseRefusedWrite(spec, profile)
        rehearseMissingDeviceFile(spec, profile)
        rehearseNoRoot(spec, profile)
    }

    private fun rehearseHappyPath(spec: RehearsalSpec, profile: DeviceProfile) {
        SystemClock.beginSensorTest()
        val panel = PretendPanel(spec, profile)
        val reporter = panel.buildSensorReporter()
        val rig = panel.buildRig(reporter)
        val native = PanelAssistantStateReporter(log = {}).also { rep ->
            rig.core.addStateSink(rep.bindShape(rig.core::nativeChannelShape))
        }
        val seq = AtomicLong(1L)
        val relayInputBinding = if (profile.relayInputs.isNotEmpty()) {
            LocalRelayBinding.attach(
                inputs = profile.relayInputs,
                relay = panel.relayController,
                onChanged = { idx -> rig.core.reconcile("relay$idx") },
            )
        } else null
        try {
            rig.config.attachProfile(profile)
            rig.start()
            reporter.start(
                onLux = { lux ->
                    rig.core.rememberLight(lux)
                    rig.core.publishLight()
                },
                onProximity = rig.core::publishProximity,
                onTemperature = rig.core::publishTemperature,
                onHumidity = rig.core::publishHumidity,
            )
            SystemClock.advanceSensorTest(0)
            assertTrue("${spec.id}: native hello observed", runBlocking { rig.core.observeForNativeHello { true } })
            val descriptors = native.offer().descriptors
            val initialSync = syncAll(native, seq)

            verifyBrightness(spec, rig, panel)
            verifyScreenOffAndWake(spec, rig, panel, native, seq)
            verifyRelaysAndOutputs(spec, rig, panel, descriptors, initialSync, native, seq)
            verifyLights(spec, rig, panel, descriptors, native, seq)
            verifyButtonsAndInputs(spec, profile, rig, panel)
            verifySensorsToState(spec, profile, rig, panel, reporter, native, seq)
        } finally {
            runCatching { relayInputBinding?.close() }
            runCatching { reporter.stop().get(5, TimeUnit.SECONDS) }
            rig.close()
            panel.close()
            SystemClock.endSensorTest()
        }
    }

    /** Stage 4a: Refused writes fail explicitly, leave hardware untouched, and keep the panel usable. */
    private fun rehearseRefusedWrite(spec: RehearsalSpec, profile: DeviceProfile) {
        SystemClock.beginSensorTest()
        val panel = PretendPanel(spec, profile)
        val reporter = panel.buildSensorReporter()
        val rig = panel.buildRig(reporter)
        val native = PanelAssistantStateReporter(log = {}).also { rep ->
            rig.core.addStateSink(rep.bindShape(rig.core::nativeChannelShape))
        }
        val seq = AtomicLong(1L)
        try {
            rig.config.attachProfile(profile)
            rig.start()
            reporter.start(
                onLux = { lux ->
                    rig.core.rememberLight(lux)
                    rig.core.publishLight()
                },
                onProximity = rig.core::publishProximity,
                onTemperature = rig.core::publishTemperature,
                onHumidity = rig.core::publishHumidity,
            )
            SystemClock.advanceSensorTest(0)
            assertTrue("${spec.id} [refused-write]: hello observed", runBlocking { rig.core.observeForNativeHello { true } })
            // Discover all hardware while healthy, then settle ramp window before refusing writes.
            assertEquals(spec.expect.relays.count, panel.relayController.count())
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "screen", CommandValue.Light(on = true, brightness = spec.expect.brightnessRequest)),
            )
            barrier(rig, "screen")
            SystemClock.advanceSensorTest(5_000)
            val settingBefore = panel.brightnessSetting.read()
            val relayBeforeFile = spec.expect.relays.writePaths.firstOrNull()?.let { panel.backingFile(it).readText() }
            val relayBeforeGpio = spec.expect.relays.gpioIndices.firstOrNull()?.let { panel.gpioControl.state[it] }
            val outputBeforeGpio = spec.expect.outputs.gpioIndices.firstOrNull()?.let { panel.gpioControl.state[it] }
            val btnLedBeforeFile = spec.expect.buttonLeds.gpioBase?.let {
                panel.backingFile("/sys/class/gpio/gpio$it/value").takeIf(File::exists)?.readText()
            }

            // Now refuse every hardware write path.
            panel.updateRefuseWrites(true)

            val brightFail = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 199))
            assertTrue("${spec.id} [refused-write]: brightness refused ($brightFail)", brightFail is PanelAssistantCommandResult.Failed)
            assertEquals("${spec.id} [refused-write]: brightness setting unchanged", settingBefore, panel.brightnessSetting.read())

            val offFail = submitNative(rig, "screen", CommandValue.Light(on = false))
            assertEquals(
                "${spec.id} [refused-write]: screen off explicitly refused as hardware_unavailable",
                PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                offFail,
            )
            assertEquals("${spec.id} [refused-write]: bl_power never left blanked", 0, panel.blPower)

            if (spec.expect.relays.count > 0) {
                val target = !spec.expect.relays.initialStates[0]
                val rFail = submitNative(rig, "relay1", CommandValue.Switch(target))
                assertEquals(
                    "${spec.id} [refused-write]: relay1 reports hardware_unavailable",
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    rFail,
                )
                if (relayBeforeFile != null) {
                    assertEquals("${spec.id} [refused-write]: relay1 file unchanged", relayBeforeFile, panel.backingFile(spec.expect.relays.writePaths[0]).readText())
                }
                if (relayBeforeGpio != null) {
                    assertEquals("${spec.id} [refused-write]: relay1 gpio_control unchanged", relayBeforeGpio, panel.gpioControl.state[spec.expect.relays.gpioIndices[0]])
                }
            }
            if (spec.expect.outputs.count > 0) {
                val oFail = submitNative(rig, "output1", CommandValue.Switch(!(outputBeforeGpio ?: false)))
                assertEquals(
                    "${spec.id} [refused-write]: output1 reports hardware_unavailable",
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    oFail,
                )
                assertEquals("${spec.id} [refused-write]: output1 gpio_control unchanged", outputBeforeGpio, panel.gpioControl.state[spec.expect.outputs.gpioIndices[0]])
            }
            if (spec.expect.led.kind != "none") {
                val lFail = submitNative(rig, "led", CommandValue.Light(on = true, brightness = 255, rgb = Triple(200, 100, 50)))
                assertEquals(
                    "${spec.id} [refused-write]: led reports hardware_unavailable",
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    lFail,
                )
            }
            if (spec.expect.buttonLeds.count > 0) {
                val bFail = submitNative(rig, "button_led1", CommandValue.Switch(true))
                assertEquals(
                    "${spec.id} [refused-write]: button_led1 reports hardware_unavailable",
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    bFail,
                )
                if (btnLedBeforeFile != null) {
                    assertEquals("${spec.id} [refused-write]: button_led1 file unchanged", btnLedBeforeFile, panel.backingFile("/sys/class/gpio/gpio${spec.expect.buttonLeds.gpioBase}/value").readText())
                }
            }
            if (spec.expect.buttonBacklight) {
                val bbFail = submitNative(rig, "buttons", CommandValue.Light(on = true, brightness = 200))
                assertEquals(
                    "${spec.id} [refused-write]: buttons backlight reports hardware_unavailable",
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    bbFail,
                )
            }

            // Panel stays usable: sensor reads still report while writes are refused, and writes succeed once recovered.
            if (spec.expect.lightLuxReported != null) {
                panel.sensors.emitLight(spec.sensors.lightLux!!)
                SystemClock.advanceSensorTest(50)
                drainStatePump()
                assertEquals(spec.expect.lightLuxReported, latestObservation(native, seq, "illuminance").getInt("value"))
            }
            panel.updateRefuseWrites(false)
            assertEquals(
                "${spec.id} [refused-write]: panel recovers brightness control",
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "screen", CommandValue.Light(on = true, brightness = spec.expect.brightnessMin)),
            )
            barrier(rig, "screen")
            assertEquals(spec.expect.brightnessMinSettingWritten, panel.brightnessSetting.read())
        } finally {
            runCatching { reporter.stop().get(5, TimeUnit.SECONDS) }
            rig.close()
            panel.close()
            SystemClock.endSensorTest()
        }
    }

    /** Stage 4b: Missing device files fail closed without creating nodes, report absence, and keep the panel usable. */
    private fun rehearseMissingDeviceFile(spec: RehearsalSpec, profile: DeviceProfile) {
        SystemClock.beginSensorTest()
        val panel = PretendPanel(spec, profile, missingFiles = true)
        val reporter = panel.buildSensorReporter()
        val rig = panel.buildRig(reporter)
        try {
            rig.config.attachProfile(profile)
            rig.start()
            reporter.start(
                onLux = { lux ->
                    rig.core.rememberLight(lux)
                    rig.core.publishLight()
                },
                onProximity = rig.core::publishProximity,
                onTemperature = rig.core::publishTemperature,
                onHumidity = rig.core::publishHumidity,
            )
            SystemClock.advanceSensorTest(0)
            assertTrue("${spec.id} [missing-file]: hello observed", runBlocking { rig.core.observeForNativeHello { true } })
            val native = PanelAssistantStateReporter(log = {}).also { rep ->
                rig.core.addStateSink(rep.bindShape(rig.core::nativeChannelShape))
            }
            val descriptors = native.offer().descriptors

            // Relays never fabricate missing sysfs nodes and report absent.
            assertEquals("${spec.id} [missing-file]: 0 relays discovered", 0, panel.relayController.count())
            assertTrue("${spec.id} [missing-file]: relay1 not offered", descriptors.none { it.channel == "relay1" })
            if (spec.expect.relays.count > 0) {
                val rFail = submitNative(rig, "relay1", CommandValue.Switch(true))
                assertTrue("${spec.id} [missing-file]: relay1 fails ($rFail)", rFail is PanelAssistantCommandResult.Failed)
                for (path in spec.expect.relays.writePaths) {
                    assertFalse("${spec.id} [missing-file]: never creates $path", panel.backingFile(path).exists())
                }
            }
            if (spec.expect.outputs.count > 0) {
                assertEquals("${spec.id} [missing-file]: 0 outputs discovered", 0, panel.relayController.outputCount())
                assertTrue("${spec.id} [missing-file]: output1 not offered", descriptors.none { it.channel == "output1" })
                assertTrue(submitNative(rig, "output1", CommandValue.Switch(true)) is PanelAssistantCommandResult.Failed)
            }
            if (spec.expect.led.kind != "none") {
                assertFalse("${spec.id} [missing-file]: LED unavailable", panel.ledController.available())
                assertTrue(
                    "${spec.id} [missing-file]: LED backend absent/unavailable",
                    panel.ledController.backend() in setOf(LedBackend.ABSENT, LedBackend.UNAVAILABLE),
                )
                assertTrue(
                    submitNative(rig, "led", CommandValue.Light(on = true, brightness = 255, rgb = Triple(255, 0, 0))) is PanelAssistantCommandResult.Failed,
                )
            }
            if (spec.expect.buttonLeds.count > 0) {
                assertTrue(submitNative(rig, "button_led1", CommandValue.Switch(true)) is PanelAssistantCommandResult.Failed)
                assertFalse(panel.backingFile("/sys/class/gpio/gpio${spec.expect.buttonLeds.gpioBase}/value").exists())
            }

            // Missing sensor nodes / refused HAL activation settle cleanly without crashing or inventing readings.
            when (spec.expect.proximity.kind) {
                "ex_ctl_human" -> {
                    assertFalse("${spec.id} [missing-file]: ex_ctl/human absent", panel.exCtlReader.isPresent())
                    assertFalse("${spec.id} [missing-file]: proximity absent without ex_ctl", reporter.hasProximity())
                }
                "stk_raw" -> assertFalse("${spec.id} [missing-file]: stk_raw absent", panel.stkRawReader.isPresent())
            }
            if (spec.sensors.hasLight) {
                assertEquals("${spec.id} [missing-file]: refused ALS settles absent", false, reporter.lightChannel())
            }
            when (spec.expect.climate.kind) {
                "cht8305_helper", "cht8305_helper_with_android_fallback" ->
                    assertNull("${spec.id} [missing-file]: CHT8305 absent", reporter.roomClimate())
                "android_sensor" ->
                    assertTrue("${spec.id} [missing-file]: Android climate reports null c", reporter.valuesJson().contains("\"c\":null"))
            }

            // Panel stays usable: brightness, screen-off (degraded if bl_power missing), and wake still succeed.
            val helperlessBlPower = profile.screenOff in setOf(ScreenOff.SU_BLPOWER, ScreenOff.DAEMON_BLPOWER) && !panel.helperAllowed
            if (helperlessBlPower) {
                assertBlPowerHelperlessBrightnessKnownFault("${spec.id} [missing-file]", rig, panel, spec.expect.brightnessRequest)
                assertTrue("${spec.id} [missing-file]: BrightnessController itself stays writable", panel.brightnessController.trySetBrightness(spec.expect.brightnessRequest))
                assertEquals(spec.expect.brightnessSettingWritten, panel.brightnessSetting.read())
            } else {
                assertEquals(
                    PanelAssistantCommandResult.Applied,
                    submitNative(rig, "screen", CommandValue.Light(on = true, brightness = spec.expect.brightnessRequest)),
                )
                barrier(rig, "screen")
                assertEquals(spec.expect.brightnessSettingWritten, panel.brightnessSetting.read())
            }
            SystemClock.advanceSensorTest(5_000)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
            barrier(rig, "screen")
            if (helperlessBlPower) {
                assertBlPowerDegradedWakeKnownFault("${spec.id} [missing-file]", rig, panel)
            } else {
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true)))
                barrier(rig, "screen")
            }
        } finally {
            runCatching { reporter.stop().get(5, TimeUnit.SECONDS) }
            rig.close()
            panel.close()
            SystemClock.endSensorTest()
        }
    }

    /** Stage 4c: Without root or helper, diagnostics and controllers say so honestly while the panel stays usable. */
    private fun rehearseNoRoot(spec: RehearsalSpec, profile: DeviceProfile) {
        val diagCap = DiagReader.screenOnOffCapability(
            route = profile.screenOff,
            su = false,
            daemon = false,
            canWriteSettings = spec.privileges.settingsWritable,
            deviceAdminActive = spec.privileges.deviceAdmin,
            stayOnDefeatsTimeout = !spec.privileges.secureSettingsWritable,
            accessibilityLockReady = spec.privileges.accessibility,
        )
        assertEquals("${spec.id} [no-root]: DiagReader screen_power status", spec.expect.screenOffNoRootDiagStatus, diagCap.status)

        SystemClock.beginSensorTest()
        val panel = PretendPanel(spec, profile, rootAllowed = false, helperAllowed = false)
        val reporter = panel.buildSensorReporter()
        val rig = panel.buildRig(reporter)
        val native = PanelAssistantStateReporter(log = {}).also { rep ->
            rig.core.addStateSink(rep.bindShape(rig.core::nativeChannelShape))
        }
        val seq = AtomicLong(1L)
        try {
            rig.config.attachProfile(profile)
            rig.start()
            reporter.start(
                onLux = { lux ->
                    rig.core.rememberLight(lux)
                    rig.core.publishLight()
                },
                onProximity = rig.core::publishProximity,
                onTemperature = rig.core::publishTemperature,
                onHumidity = rig.core::publishHumidity,
            )
            SystemClock.advanceSensorTest(0)
            assertTrue("${spec.id} [no-root]: hello observed", runBlocking { rig.core.observeForNativeHello { true } })

            // Panel stays usable rootless: brightness control works before screen-off (except known bl_power fault).
            val isBlPower = profile.screenOff in setOf(ScreenOff.SU_BLPOWER, ScreenOff.DAEMON_BLPOWER)
            if (isBlPower) {
                assertBlPowerHelperlessBrightnessKnownFault("${spec.id} [no-root]", rig, panel, spec.expect.brightnessRequest)
                assertTrue("${spec.id} [no-root]: BrightnessController itself works rootless", panel.brightnessController.trySetBrightness(spec.expect.brightnessRequest))
                assertEquals(spec.expect.brightnessSettingWritten, panel.brightnessSetting.read())
            } else {
                assertEquals(
                    PanelAssistantCommandResult.Applied,
                    submitNative(rig, "screen", CommandValue.Light(on = true, brightness = spec.expect.brightnessRequest)),
                )
                barrier(rig, "screen")
                assertEquals(spec.expect.brightnessSettingWritten, panel.brightnessSetting.read())
            }
            SystemClock.advanceSensorTest(5_000)

            // Screen-off degrades cleanly to the expected rootless route.
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
            barrier(rig, "screen")
            assertEquals(
                "${spec.id} [no-root]: selected screen-off route",
                spec.expect.screenOffNoRootRoute,
                rig.screen.routeSelection().selected?.yamlName,
            )
            assertEquals("${spec.id} [no-root]: bl_power untouched without root/helper", 0, panel.blPower)
            if (isBlPower) {
                // Known production fault: degraded brightness-zero off on bl_power routes wedges wake without helper.
                assertBlPowerDegradedWakeKnownFault("${spec.id} [no-root]", rig, panel)
            } else {
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true)))
                barrier(rig, "screen")
                rig.core.reconcile("screen")
                assertEquals(true, latestObservation(native, seq, "screen").getJSONObject("value").getBoolean("on"))
            }

            // Relays: privileged-write relays refuse writes (or fail closed when root-only); rootless relays keep working.
            if (spec.expect.relays.count > 0) {
                if (spec.expect.relays.noRootWorks) {
                    assertEquals("${spec.id} [no-root]: rootless relays remain available", spec.expect.relays.count, panel.relayController.count())
                    val target = !spec.expect.relays.initialStates[0]
                    assertEquals(
                        PanelAssistantCommandResult.Applied,
                        submitNative(rig, "relay1", CommandValue.Switch(target)),
                    )
                    barrier(rig, "relay1")
                    assertEquals(target, panel.relayController.read(1))
                } else {
                    val allRootOnly = spec.files.filter { it.path in spec.expect.relays.writePaths }.all { it.access == "root_only" }
                    if (allRootOnly) {
                        assertEquals("${spec.id} [no-root]: root_only relays fail closed to 0", 0, panel.relayController.count())
                    } else {
                        // World-readable app_ro relays (e.g. nspanel-pro-gen2) remain readable, never writable without su.
                        assertEquals("${spec.id} [no-root]: app_ro relays stay readable", spec.expect.relays.count, panel.relayController.count())
                    }
                    val beforeText = panel.backingFile(spec.expect.relays.writePaths[0]).readText()
                    val rFail = submitNative(rig, "relay1", CommandValue.Switch(!spec.expect.relays.initialStates[0]))
                    assertTrue("${spec.id} [no-root]: privileged relay write refused ($rFail)", rFail is PanelAssistantCommandResult.Failed)
                    assertEquals("${spec.id} [no-root]: relay file untouched", beforeText, panel.backingFile(spec.expect.relays.writePaths[0]).readText())
                }
            }

            // LEDs: helper LEDs report UNAVAILABLE; direct /dev/ledjni stays usable rootless.
            when (spec.expect.led.kind) {
                "socket_daemon" -> {
                    assertFalse("${spec.id} [no-root]: helper LED unavailable", panel.ledController.available())
                    assertEquals(LedBackend.UNAVAILABLE, panel.ledController.backend())
                    assertTrue(
                        submitNative(rig, "led", CommandValue.Light(on = true, brightness = 255, rgb = Triple(255, 128, 0))) is PanelAssistantCommandResult.Failed,
                    )
                }
                "rk3576_ioctl" -> {
                    assertTrue("${spec.id} [no-root]: direct ledjni remains available", panel.ledController.available())
                    assertEquals(
                        PanelAssistantCommandResult.Applied,
                        submitNative(rig, "led", CommandValue.Light(on = true, brightness = 255, rgb = Triple(255, 128, 0))),
                    )
                    barrier(rig, "led")
                }
            }
            if (spec.expect.buttonLeds.count > 0) {
                assertTrue(submitNative(rig, "button_led1", CommandValue.Switch(true)) is PanelAssistantCommandResult.Failed)
            }
            if (spec.expect.buttonBacklight) {
                assertTrue(submitNative(rig, "buttons", CommandValue.Light(on = true, brightness = 128)) is PanelAssistantCommandResult.Failed)
            }

            // Climate: helper-only CHT8305 reports null; TPA10 falls back to Android SensorManager; Android sensors keep working.
            when (spec.expect.climate.kind) {
                "cht8305_helper" -> assertNull("${spec.id} [no-root]: helper CHT8305 absent without helper", reporter.roomClimate())
                "cht8305_helper_with_android_fallback" -> {
                    val cs = spec.sensors.climate!!
                    panel.sensors.emitTemperature(cs.androidTempC!!.toFloat())
                    panel.sensors.emitHumidity(cs.androidHumidityPct!!.toFloat())
                    rig.core.reconcile("room_temp")
                    rig.core.reconcile("room_humidity")
                    assertEquals(spec.expect.climate.fallbackTempReported, latestObservation(native, seq, "room_temp").get("value").toString())
                }
                "android_sensor" -> {
                    val cs = spec.sensors.climate!!
                    panel.sensors.emitTemperature(cs.androidTempC!!.toFloat())
                    SystemClock.advanceSensorTest(50)
                    drainStatePump()
                    assertEquals(spec.expect.climate.androidTempReported, latestObservation(native, seq, "temperature").get("value").toString())
                }
            }

            // Panel stays usable: ambient light reporting still works rootless.
            if (spec.expect.lightLuxReported != null) {
                panel.sensors.emitLight(spec.sensors.lightLux!!)
                SystemClock.advanceSensorTest(50)
                drainStatePump()
                assertEquals(spec.expect.lightLuxReported, latestObservation(native, seq, "illuminance").getInt("value"))
            }
        } finally {
            runCatching { reporter.stop().get(5, TimeUnit.SECONDS) }
            rig.close()
            panel.close()
            SystemClock.endSensorTest()
        }
    }

    /** Reuse [SimulatedPanel] + [ScreenSequenceRun] + [OwnerView] for each model's screen-off traits. */
    private fun rehearseScreenSequence(spec: RehearsalSpec, profile: DeviceProfile) {
        val traits = PanelTraits(
            route = profile.screenOff,
            hasRoot = spec.privileges.root,
            minimumLevel = spec.expect.brightnessMin,
            backlightFollowsSetting = spec.expect.firmwareDrivesNode || profile.screenOff == ScreenOff.BRIGHTNESS_ZERO,
        )
        val steps = listOf(
            Step.Off,
            Step.Happens(Happening.Touch),
            Step.OnAt(spec.expect.brightnessRequest),
        )
        val failure = ScreenSequenceRun(SequenceCase(traits, steps), OwnerView()).run()
        assertNull("${spec.id}: SimulatedPanel screen sequence failed: $failure", failure)
    }

    private fun verifyBrightness(spec: RehearsalSpec, rig: Rig, panel: PretendPanel) {
        val exp = spec.expect
        // 1) Request below floor (or at floor when min == 1) must clamp to spec's minimum visible level.
        panel.settingWrites.clear()
        panel.daemonSent.clear()
        assertEquals(
            "${spec.id}: min brightness command applied",
            PanelAssistantCommandResult.Applied,
            submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 1)),
        )
        barrier(rig, "screen")
        assertEquals(
            "${spec.id}: brightness below floor clamps to spec minimum setting",
            exp.brightnessMinSettingWritten,
            panel.brightnessSetting.read(),
        )
        assertEquals(
            "${spec.id}: commanded brightness reflects spec minimum",
            exp.brightnessMin,
            panel.brightnessController.getCommanded(),
        )

        // 2) Normal mid-range brightness request applies profile curve / route accurately.
        panel.settingWrites.clear()
        panel.daemonSent.clear()
        assertEquals(
            "${spec.id}: brightness request ${exp.brightnessRequest} applied",
            PanelAssistantCommandResult.Applied,
            submitNative(rig, "screen", CommandValue.Light(on = true, brightness = exp.brightnessRequest)),
        )
        barrier(rig, "screen")
        assertEquals(
            "${spec.id}: Android setting written for brightness ${exp.brightnessRequest}",
            exp.brightnessSettingWritten,
            panel.brightnessSetting.read(),
        )
        assertEquals(
            "${spec.id}: commanded brightness reads back requested level",
            exp.brightnessRequest,
            panel.brightnessController.getCommanded(),
        )
        if (exp.firmwareDrivesNode) {
            assertTrue(
                "${spec.id}: firmware-driven node skips redundant helper BLSET on lit change",
                panel.daemonSent.none { it.startsWith("BLSET ") },
            )
        }
    }

    private fun verifyScreenOffAndWake(
        spec: RehearsalSpec,
        rig: Rig,
        panel: PretendPanel,
        native: PanelAssistantStateReporter,
        seq: AtomicLong,
    ) {
        val exp = spec.expect
        assertEquals(
            "${spec.id}: profile screen_off route matches spec",
            exp.screenOffRoute,
            rig.screen.routeSelection().declared.yamlName,
        )
        panel.daemonSent.clear()
        panel.rootLog.clear()
        panel.vendorScreen.calls.clear()

        assertEquals(
            "${spec.id}: screen off applied",
            PanelAssistantCommandResult.Applied,
            submitNative(rig, "screen", CommandValue.Light(on = false)),
        )
        barrier(rig, "screen")

        when (exp.screenOffMechanism) {
            "helper_blpower" -> {
                assertTrue("${spec.id}: helper received SCREEN OFF", "SCREEN OFF" in panel.daemonSent)
                assertEquals("${spec.id}: bl_power off = 4", 4, panel.blPower)
                assertTrue("${spec.id}: WakeTap armed on bl_power off", panel.wakeTap.armed)
                assertTrue("${spec.id}: su skipped when helper answered", panel.rootLog.isEmpty())
            }
            "su_blpower" -> {
                assertTrue(
                    "${spec.id}: su wrote bl_power=4",
                    panel.rootLog.any { "bl_power" in it && "echo 4" in it },
                )
                assertEquals("${spec.id}: bl_power off = 4", 4, panel.blPower)
                assertTrue("${spec.id}: WakeTap armed on su bl_power off", panel.wakeTap.armed)
            }
            "vendor_rpc" -> {
                assertTrue("${spec.id}: vendor RPC set(false) called", false in panel.vendorScreen.calls)
                assertEquals("${spec.id}: vendor backlight blanked to 0", 0, panel.vendorScreen.node)
                assertTrue("${spec.id}: WakeTap armed on vendor-rpc off", panel.wakeTap.armed)
            }
            "screen_timeout" -> {
                assertFalse("${spec.id}: Android went noninteractive via screen timeout", panel.basePower.interactive)
                assertFalse("${spec.id}: WakeTap not armed while noninteractive", panel.wakeTap.armed)
            }
            "brightness_zero" -> {
                assertEquals("${spec.id}: brightness-zero writes setting 0", 0, panel.brightnessSetting.read())
                assertTrue("${spec.id}: WakeTap armed on brightness-zero off", panel.wakeTap.armed)
                assertTrue("${spec.id}: brightness-zero never calls su", panel.rootLog.isEmpty())
            }
            else -> error("unknown screenOffMechanism: ${exp.screenOffMechanism}")
        }

        // Wake back up through real command dispatcher and confirm lit state reported.
        assertEquals(
            "${spec.id}: screen on applied",
            PanelAssistantCommandResult.Applied,
            submitNative(rig, "screen", CommandValue.Light(on = true)),
        )
        barrier(rig, "screen")
        when (exp.screenOffMechanism) {
            "helper_blpower" -> {
                assertTrue("${spec.id}: helper received SCREEN ON", "SCREEN ON" in panel.daemonSent)
                assertEquals("${spec.id}: bl_power restored to 0", 0, panel.blPower)
            }
            "su_blpower" -> assertEquals("${spec.id}: bl_power restored to 0", 0, panel.blPower)
            "vendor_rpc" -> assertTrue("${spec.id}: vendor node relit", panel.vendorScreen.node > 0)
            "screen_timeout" -> {
                assertTrue("${spec.id}: Android interactive after wake pulse", panel.basePower.interactive)
                assertEquals("${spec.id}: displaced screen timeout restored", 600_000, panel.basePower.timeoutMs)
                assertEquals("${spec.id}: displaced stay_on mask restored", 7, panel.basePower.stayOnMask)
            }
            "brightness_zero" -> assertTrue("${spec.id}: setting restored > 0", (panel.brightnessSetting.read() ?: 0) > 0)
        }
        assertFalse("${spec.id}: WakeTap disarmed after wake", panel.wakeTap.armed)
        rig.core.reconcile("screen")
        val screenObs = latestObservation(native, seq, "screen")
        assertEquals("${spec.id}: screen reported known", "known", screenObs.getString("state"))
        assertEquals("${spec.id}: screen reported ON", true, screenObs.getJSONObject("value").getBoolean("on"))
    }

    private fun verifyRelaysAndOutputs(
        spec: RehearsalSpec,
        rig: Rig,
        panel: PretendPanel,
        descriptors: List<io.panelassistant.android.panelassistant.PanelAssistantChannelDescriptor>,
        initialSync: Map<String, JSONObject>,
        native: PanelAssistantStateReporter,
        seq: AtomicLong,
    ) {
        val rel = spec.expect.relays
        assertEquals("${spec.id}: relay count", rel.count, panel.relayController.count())
        if (rel.count == 0) {
            assertTrue("${spec.id}: no relay1 channel offered", descriptors.none { it.channel == "relay1" })
        } else {
            for (n in 1..rel.count) {
                assertTrue("${spec.id}: relay$n channel offered", descriptors.any { it.channel == "relay$n" })
                val initExpected = rel.initialStates[n - 1]
                assertEquals("${spec.id}: relay$n initial logical state", initExpected, panel.relayController.read(n))
                assertEquals(
                    "${spec.id}: relay$n initial HA report",
                    initExpected,
                    initialSync.getValue("relay$n").getBoolean("value"),
                )

                // Drive ON then OFF through PanelCommandDispatcher and verify physical wire value + HA readback.
                for (target in listOf(true, false)) {
                    assertEquals(
                        "${spec.id}: relay$n -> $target applied",
                        PanelAssistantCommandResult.Applied,
                        submitNative(rig, "relay$n", CommandValue.Switch(target)),
                    )
                    barrier(rig, "relay$n")
                    when (rel.kind) {
                        "sysfs" -> {
                            val wireExpected = if (target) rel.onWire else rel.offWire
                            val actualFile = panel.backingFile(rel.writePaths[n - 1])
                            assertEquals(
                                "${spec.id}: relay$n physical sysfs wire for $target",
                                wireExpected,
                                actualFile.readText().trim(),
                            )
                        }
                        "gpio_control" -> {
                            val pin = rel.gpioIndices[n - 1]
                            val wireExpected = if (target) (rel.onWire == "1") else (rel.offWire == "1")
                            assertEquals(
                                "${spec.id}: relay$n gpio_control[$pin] wire for $target",
                                wireExpected,
                                panel.gpioControl.state[pin],
                            )
                        }
                        else -> error("unknown relay kind: ${rel.kind}")
                    }
                    assertEquals("${spec.id}: relay$n readback for $target", target, panel.relayController.read(n))
                    rig.core.reconcile("relay$n")
                    val obs = latestObservation(native, seq, "relay$n")
                    assertEquals("${spec.id}: relay$n HA state for $target", target, obs.getBoolean("value"))
                }
            }
            // Out-of-range channel above count must never be offered.
            assertTrue(
                "${spec.id}: relay${rel.count + 1} above cap not offered",
                descriptors.none { it.channel == "relay${rel.count + 1}" },
            )
        }

        // Digital outputs (e.g. ZX-SMT156 IO-1/IO-2 on /dev/gpio_control).
        val out = spec.expect.outputs
        assertEquals("${spec.id}: output count", out.count, panel.relayController.outputCount())
        for (n in 1..out.count) {
            assertTrue("${spec.id}: output$n channel offered", descriptors.any { it.channel == "output$n" })
            val pin = out.gpioIndices[n - 1]
            assertEquals(
                "${spec.id}: output$n -> true applied",
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "output$n", CommandValue.Switch(true)),
            )
            barrier(rig, "output$n")
            assertEquals("${spec.id}: output$n gpio_control[$pin] HIGH", true, panel.gpioControl.state[pin])
            rig.core.reconcile("output$n")
            assertEquals(true, latestObservation(native, seq, "output$n").getBoolean("value"))

            assertEquals(
                "${spec.id}: output$n -> false applied",
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "output$n", CommandValue.Switch(false)),
            )
            barrier(rig, "output$n")
            assertEquals("${spec.id}: output$n gpio_control[$pin] LOW", false, panel.gpioControl.state[pin])
        }
    }

    private fun verifyLights(
        spec: RehearsalSpec,
        rig: Rig,
        panel: PretendPanel,
        descriptors: List<io.panelassistant.android.panelassistant.PanelAssistantChannelDescriptor>,
        native: PanelAssistantStateReporter,
        seq: AtomicLong,
    ) {
        val led = spec.expect.led
        when (led.kind) {
            "none" -> {
                assertFalse("${spec.id}: no LED available", panel.ledController.available())
                assertEquals("${spec.id}: LED backend ABSENT", LedBackend.ABSENT, panel.ledController.backend())
            }
            "rk3576_ioctl" -> {
                assertTrue("${spec.id}: direct ledjni available", panel.ledController.available())
                assertEquals(LedBackend.LEDJNI, panel.ledController.backend())
                assertEquals(
                    PanelAssistantCommandResult.Applied,
                    submitNative(rig, "led", CommandValue.Light(on = true, brightness = 255, rgb = Triple(255, 128, 0))),
                )
                barrier(rig, "led")
                assertEquals(
                    "${spec.id}: 4-bit scaled ledjni write",
                    Triple(led.expectedRgb!![0], led.expectedRgb[1], led.expectedRgb[2]),
                    panel.ledJni.lastRgb,
                )
                rig.core.reconcile("led")
                assertEquals(true, latestObservation(native, seq, "led").getJSONObject("value").getBoolean("on"))

                assertEquals(
                    PanelAssistantCommandResult.Applied,
                    submitNative(rig, "led", CommandValue.Light(on = false)),
                )
                barrier(rig, "led")
                assertTrue("${spec.id}: ledjni off called", panel.ledJni.offCalls > 0)
            }
            "socket_daemon" -> {
                assertTrue("${spec.id}: socket LED available", panel.ledController.available())
                assertEquals(LedBackend.valueOf(led.backend!!), panel.ledController.backend())
                panel.daemonSent.clear()
                assertEquals(
                    PanelAssistantCommandResult.Applied,
                    submitNative(rig, "led", CommandValue.Light(on = true, brightness = 255, rgb = Triple(255, 128, 0))),
                )
                barrier(rig, "led")
                assertTrue("${spec.id}: helper received ${led.rgbWritten}", led.rgbWritten in panel.daemonSent)
                rig.core.reconcile("led")
                assertEquals(true, latestObservation(native, seq, "led").getJSONObject("value").getBoolean("on"))

                assertEquals(
                    PanelAssistantCommandResult.Applied,
                    submitNative(rig, "led", CommandValue.Light(on = false)),
                )
                barrier(rig, "led")
                assertTrue("${spec.id}: helper received OFF", "OFF" in panel.daemonSent)
            }
            else -> error("unknown led kind: ${led.kind}")
        }

        // GPIO button LEDs (e.g. S9E gpio147..150).
        val btnLeds = spec.expect.buttonLeds
        assertEquals("${spec.id}: button LED count", btnLeds.count, panel.relayController.ledCount())
        if (btnLeds.count > 0) {
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "button_led1", CommandValue.Switch(true)),
            )
            barrier(rig, "button_led1")
            val gpioPin = btnLeds.gpioBase!!
            assertTrue("${spec.id}: gpio$gpioPin prepared", gpioPin in panel.preparedGpios)
            assertEquals("1", panel.backingFile("/sys/class/gpio/gpio$gpioPin/value").readText().trim())
            rig.core.reconcile("button_led1")
            assertEquals(true, latestObservation(native, seq, "button_led1").getJSONObject("value").getBoolean("on"))
        }

        // Helper button backlight (e.g. TPA10 BTN).
        if (spec.expect.buttonBacklight) {
            panel.daemonSent.clear()
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "buttons", CommandValue.Light(on = true, brightness = 128)),
            )
            barrier(rig, "buttons")
            assertTrue("${spec.id}: helper received BTN 128", "BTN 128" in panel.daemonSent)
            rig.core.reconcile("buttons")
            val obs = latestObservation(native, seq, "buttons")
            assertEquals(true, obs.getJSONObject("value").getBoolean("on"))
            assertEquals(128, obs.getJSONObject("value").getInt("brightness"))
        }
    }

    private fun verifyButtonsAndInputs(
        spec: RehearsalSpec,
        profile: DeviceProfile,
        rig: Rig,
        panel: PretendPanel,
    ) {
        // 1) Helper-streamed evdev buttons (e.g. TPA10 SW switches, S9E grabbed F1..F4 with release).
        if (spec.inputs.evdev.isNotEmpty()) {
            val helperButtons = profile.evdevButtons.filter { it.deviceName == null }
            assertEquals("${spec.id}: evdev button count", spec.inputs.evdev.size, helperButtons.size)
            val lines = buildString {
                append("OK\n") // INPUTV3
                append("OK\n") // WATCHRESET
                repeat(helperButtons.size) { append("OK\n") } // WATCH
                append("OK\n") // SUBSCRIBE
                for (ev in spec.inputs.evdev) {
                    val prefix = if (ev.sw) "SW" else "KEY"
                    append("$prefix ${ev.code} 1\n")
                    append("$prefix ${ev.code} 0\n")
                }
            }
            val out = ByteArrayOutputStream()
            val emitted = mutableListOf<String>()
            EvdevStreamSession.run(
                buttons = helperButtons,
                input = ByteArrayInputStream(lines.toByteArray(Charsets.US_ASCII)),
                output = out,
                emit = emitted::add,
            )
            val sent = out.toString(Charsets.US_ASCII.name())
            for (ev in spec.inputs.evdev) {
                val grabInt = if (ev.grab) 1 else 0
                assertTrue(
                    "${spec.id}: WATCH ${ev.node} $grabInt sent",
                    "WATCH ${ev.node} $grabInt" in sent,
                )
                assertTrue("${spec.id}: emitted ${ev.eventType}", ev.eventType in emitted)
                if (ev.release) {
                    assertTrue(
                        "${spec.id}: emitted ${ev.eventType}_RELEASED",
                        "${ev.eventType}_RELEASED" in emitted,
                    )
                }
            }
        }

        // 2) Named Android keys via AccessibilityKeyRouter -> ButtonBus.
        if (spec.inputs.androidKeys.isNotEmpty()) {
            AccessibilityKeyRouter.configure(profile)
            val captured = CopyOnWriteArrayList<String>()
            val sub = ButtonBus.subscribe { captured += it }
            try {
                for (key in spec.inputs.androidKeys) {
                    AccessibilityKeyRouter.dispatch(key.deviceName, key.scanCode, down = true, repeatCount = 0, eventType = key.eventType)
                    AccessibilityKeyRouter.dispatch(key.deviceName, key.scanCode, down = false, repeatCount = 0, eventType = key.eventType)
                    assertTrue("${spec.id}: ButtonBus received ${key.eventType}", key.eventType in captured)
                }
            } finally {
                sub.close()
            }
        }

        // 3) Wired SW switch input -> LocalRelayBinding -> RelayController -> physical sysfs toggle.
        spec.inputs.relayInput?.let { ri ->
            val before = checkNotNull(panel.relayController.read(ri.relay)) { "${spec.id}: relay${ri.relay} readable before SW pulse" }
            val toggled = AccessibilityKeyRouter.dispatch(ri.deviceName, ri.scanCode, down = true, repeatCount = 0, eventType = "KEYCODE_F11")
            assertTrue("${spec.id}: relay input consumed by AccessibilityKeyRouter", toggled)
            assertTrue(
                "${spec.id}: relay${ri.relay} toggled locally by wired SW switch",
                awaitCondition { panel.relayController.read(ri.relay) == !before },
            )
            // Restore original state cleanly.
            assertTrue(panel.relayController.set(ri.relay, before))
        }
    }

    private fun verifySensorsToState(
        spec: RehearsalSpec,
        profile: DeviceProfile,
        rig: Rig,
        panel: PretendPanel,
        reporter: SensorReporter,
        native: PanelAssistantStateReporter,
        seq: AtomicLong,
    ) {
        // 1) Ambient light -> illuminance channel.
        val expectedLux = spec.expect.lightLuxReported
        if (expectedLux != null) {
            panel.sensors.emitLight(spec.sensors.lightLux!!)
            SystemClock.advanceSensorTest(50)
            drainStatePump()
            val luxObs = latestObservation(native, seq, "illuminance")
            assertEquals("${spec.id}: illuminance known", "known", luxObs.getString("state"))
            assertEquals("${spec.id}: illuminance reported", expectedLux, luxObs.getInt("value"))
        } else {
            assertFalse("${spec.id}: no light sensor advertised", reporter.hasLight())
        }

        // 2) Proximity & direction.
        val prox = spec.expect.proximity
        assertEquals("${spec.id}: proximity presence", prox.present, reporter.hasProximity())
        when (prox.kind) {
            "absent" -> {
                assertEquals("${spec.id}: absent proximity must never register HAL", 0, panel.sensors.proximityRegistrations)
            }
            "hal_binary" -> {
                val ps = spec.sensors.proximity!!
                assertEquals("${spec.id}: proximity polarity", prox.polarity, JSONObject(reporter.proximityJson()).getString("polarity"))
                panel.sensors.emitProximity(ps.clearRaw!!.toFloat())
                SystemClock.advanceSensorTest(500)
                assertFalse("${spec.id}: clearRaw ${ps.clearRaw} -> near=false", JSONObject(reporter.proximityJson()).getBoolean("near"))
                panel.sensors.emitProximity(ps.clearRaw.toFloat())
                SystemClock.advanceSensorTest(1)
                panel.sensors.emitProximity(ps.nearRaw!!.toFloat())
                SystemClock.advanceSensorTest(500)
                assertTrue("${spec.id}: nearRaw ${ps.nearRaw} -> near=true", JSONObject(reporter.proximityJson()).getBoolean("near"))
                drainStatePump()
                assertEquals(true, latestObservation(native, seq, "proximity").getBoolean("value"))
            }
            "stk_raw" -> {
                val ps = spec.sensors.proximity!!
                assertEquals(1, panel.sensors.proximityRegistrations)
                val initial = JSONObject(reporter.proximityJson())
                assertEquals("${spec.id}: SensorReporter selected Tier 1 STK sysfs", "sysfs_st_psensor", initial.getString("acquisition_tier"))
                assertTrue("${spec.id}: no raw reading before first STK poll", initial.isNull("raw"))

                // Run the real queued StkScalarPoller task through SensorReporter on initial clear count.
                panel.runStkPoll()
                val seeded = JSONObject(reporter.proximityJson())
                assertEquals("${spec.id}: STK poller delivered clear count to SensorReporter", ps.clearRaw!!, seeded.getDouble("raw"), 0.01)

                // Change sysfs count to near value and pump SensorReporter's poller again; freshness flips healthy.
                panel.backingFile("/sys/class/st_psensor/psensor_value").writeText("${ps.nearRaw!!.toInt()}\n")
                panel.runStkPoll()
                val nearJson = JSONObject(reporter.proximityJson())
                assertEquals("${spec.id}: STK poller delivered near count to SensorReporter", ps.nearRaw, nearJson.getDouble("raw"), 0.01)
                assertEquals("${spec.id}: fresh STK transition reports healthy", "healthy", nearJson.getString("health"))
                assertTrue("${spec.id}: STK IR higher count means closer", ps.nearRaw > ps.clearRaw)

                // Return to clear count and confirm SensorReporter observes the return sample too.
                panel.backingFile("/sys/class/st_psensor/psensor_value").writeText("${ps.clearRaw.toInt()}\n")
                panel.runStkPoll()
                val returned = JSONObject(reporter.proximityJson())
                assertEquals("${spec.id}: STK poller delivered return clear count", ps.clearRaw, returned.getDouble("raw"), 0.01)
                assertEquals("${spec.id}: STK remains healthy on return sample", "healthy", returned.getString("health"))
            }
            "hal_scalar" -> {
                val ps = spec.sensors.proximity!!
                assertEquals("${spec.id}: HAL proximity registered", 1, panel.sensors.proximityRegistrations)
                assertTrue("${spec.id}: no raw reading before HAL emits", JSONObject(reporter.proximityJson()).isNull("raw"))

                panel.sensors.emitProximity(ps.clearRaw!!.toFloat())
                SystemClock.advanceSensorTest(200)
                val clearJson = JSONObject(reporter.proximityJson())
                assertTrue("${spec.id}: proximityJson present", clearJson.getBoolean("present"))
                assertEquals("${spec.id}: HAL scalar clear sample reached SensorReporter", ps.clearRaw, clearJson.getDouble("raw"), 0.01)
                assertEquals("${spec.id}: HAL scalar clear sample healthy", "healthy", clearJson.getString("health"))

                panel.sensors.emitProximity(ps.nearRaw!!.toFloat())
                SystemClock.advanceSensorTest(200)
                val nearJson = JSONObject(reporter.proximityJson())
                assertEquals("${spec.id}: HAL scalar near sample reached SensorReporter", ps.nearRaw, nearJson.getDouble("raw"), 0.01)
                assertEquals("${spec.id}: HAL scalar near sample healthy", "healthy", nearJson.getString("health"))
            }
            "android_keys" -> {
                val ps = spec.sensors.proximity!!
                assertEquals("${spec.id}: key-pulse proximity skips HAL registration", 0, panel.sensors.proximityRegistrations)
                AccessibilityKeyRouter.dispatch(ps.deviceName, ps.farCode!!, down = true, repeatCount = 0, eventType = "KEYCODE_F6")
                SystemClock.advanceSensorTest(500)
                assertFalse("${spec.id}: far key -> near=false", JSONObject(reporter.proximityJson()).getBoolean("near"))
                AccessibilityKeyRouter.dispatch(ps.deviceName, ps.farCode, down = true, repeatCount = 0, eventType = "KEYCODE_F6")
                SystemClock.advanceSensorTest(1)
                AccessibilityKeyRouter.dispatch(ps.deviceName, ps.nearCode!!, down = true, repeatCount = 0, eventType = "KEYCODE_F5")
                SystemClock.advanceSensorTest(500)
                assertTrue("${spec.id}: near key -> near=true", JSONObject(reporter.proximityJson()).getBoolean("near"))
                drainStatePump()
                assertEquals(true, latestObservation(native, seq, "proximity").getBoolean("value"))
            }
            "ex_ctl_human" -> {
                val ps = spec.sensors.proximity!!
                val node = panel.backingFile("/sys/ex_ctl/human")
                node.writeBytes(ps.clearText!!.toByteArray(Charsets.US_ASCII))
                panel.runExCtlPoll()
                assertFalse("${spec.id}: active-low clear -> near=false", JSONObject(reporter.proximityJson()).getBoolean("near"))

                node.writeBytes(ps.nearText!!.toByteArray(Charsets.US_ASCII))
                panel.runExCtlPoll()
                assertTrue("${spec.id}: active-low near -> near=true", JSONObject(reporter.proximityJson()).getBoolean("near"))
                drainStatePump()
                assertEquals(true, latestObservation(native, seq, "proximity").getBoolean("value"))
            }
            "vi530x" -> {
                val ps = spec.sensors.proximity!!
                assertTrue("${spec.id}: resolved profile declares vi530x", profile.hasVi530x)
                assertEquals("${spec.id}: VI530x proximity skips HAL registration", 0, panel.sensors.proximityRegistrations)
                assertEquals(
                    ProximityAcquisition.VI530X,
                    proximityAcquisition(
                        hasVi530x = profile.hasVi530x,
                        proximityGpio = profile.proximityGpio,
                        hasHal = false,
                        hasStkRaw = false,
                        hasKeyProximity = false,
                        proximityDeclared = profile.proximityDeclared,
                    ),
                )
                val samples = mutableListOf<Float>()
                for (reply in listOf(ps.clearReply!!, ps.nearReply!!)) {
                    val out = ByteArrayOutputStream()
                    assertTrue(
                        Vi530xRangeSession.poll(
                            ByteArrayInputStream("$reply\n".toByteArray(Charsets.US_ASCII)),
                            out,
                            onValue = samples::add,
                        ),
                    )
                    assertEquals("VI530X\n", out.toString(Charsets.US_ASCII.name()))
                }
                assertEquals(2, samples.size)
                assertTrue("${spec.id}: ToF mm lower means closer (${samples[1]} < ${samples[0]})", samples[1] < samples[0])
            }
            "gpio" -> {
                val ps = spec.sensors.proximity!!
                assertEquals("${spec.id}: resolved profile proximity_gpio matches spec", ps.gpioPin, profile.proximityGpio)
                val pin = requireNotNull(profile.proximityGpio) { "${spec.id}: missing resolved proximity_gpio" }
                assertEquals("${spec.id}: GPIO proximity skips HAL registration", 0, panel.sensors.proximityRegistrations)
                assertEquals(
                    ProximityAcquisition.GPIO,
                    proximityAcquisition(
                        hasVi530x = profile.hasVi530x,
                        proximityGpio = profile.proximityGpio,
                        hasHal = false,
                        hasStkRaw = false,
                        hasKeyProximity = false,
                        proximityDeclared = profile.proximityDeclared,
                    ),
                )
                val wire = "OK\nOK\nOK\nOK\nGPIO $pin 0\nGPIO $pin 1\n"
                val out = ByteArrayOutputStream()
                val values = mutableListOf<Float>()
                GpioProximityStreamSession.run(
                    gpio = pin,
                    input = ByteArrayInputStream(wire.toByteArray(Charsets.US_ASCII)),
                    output = out,
                    onSubscribed = {},
                    onValue = values::add,
                )
                assertTrue("GPIOWATCH $pin" in out.toString(Charsets.US_ASCII.name()))
                assertEquals(listOf(0f, 1f), values)
            }
            else -> error("unknown proximity kind: ${prox.kind}")
        }

        // 3) Climate (temperature & humidity).
        val clim = spec.expect.climate
        when (clim.kind) {
            "none" -> {
                assertNull("${spec.id}: no roomClimate", reporter.roomClimate())
                assertFalse("${spec.id}: no Android temperature", reporter.hasTemperature())
                assertFalse("${spec.id}: no Android humidity", reporter.hasHumidity())
            }
            "cht8305_helper", "cht8305_helper_with_android_fallback" -> {
                val reading = requireNotNull(reporter.roomClimate()) { "${spec.id}: helper CHT8305 reading expected" }
                rig.core.reconcile("room_temp")
                rig.core.reconcile("room_humidity")
                assertEquals("${spec.id}: room_temp reported", clim.helperTempReported, latestObservation(native, seq, "room_temp").get("value").toString())
                assertEquals("${spec.id}: room_humidity reported", clim.helperHumidityReported, latestObservation(native, seq, "room_humidity").get("value").toString())
                assertTrue(reading.tempC > -40.0)

                // Verify helper-absent behavior for CHT8305: fallback on TPA10 vs strict helper-only elsewhere.
                panel.helperClimateReply = null
                if (clim.kind == "cht8305_helper_with_android_fallback") {
                    val cs = spec.sensors.climate!!
                    panel.sensors.emitTemperature(cs.androidTempC!!.toFloat())
                    panel.sensors.emitHumidity(cs.androidHumidityPct!!.toFloat())
                    rig.core.reconcile("room_temp")
                    rig.core.reconcile("room_humidity")
                    assertEquals("${spec.id}: Android fallback temp", clim.fallbackTempReported, latestObservation(native, seq, "room_temp").get("value").toString())
                    assertEquals("${spec.id}: Android fallback humidity", clim.fallbackHumidityReported, latestObservation(native, seq, "room_humidity").get("value").toString())
                } else {
                    if (spec.sensors.hasTemperature) panel.sensors.emitTemperature(99.0f)
                    if (spec.sensors.hasHumidity) panel.sensors.emitHumidity(88.0f)
                    assertNull("${spec.id}: helper-only CHT8305 must never leak SensorManager values", reporter.roomClimate())
                }
            }
            "android_sensor" -> {
                val cs = spec.sensors.climate!!
                assertTrue("${spec.id}: Android temperature published", reporter.hasTemperature())
                assertTrue("${spec.id}: Android humidity published", reporter.hasHumidity())
                panel.sensors.emitTemperature(cs.androidTempC!!.toFloat())
                panel.sensors.emitHumidity(cs.androidHumidityPct!!.toFloat())
                SystemClock.advanceSensorTest(50)
                drainStatePump()
                assertEquals("${spec.id}: Android temp reported", clim.androidTempReported, latestObservation(native, seq, "temperature").get("value").toString())
                assertEquals("${spec.id}: Android humidity reported", clim.androidHumidityReported, latestObservation(native, seq, "humidity").get("value").toString())
            }
            else -> error("unknown climate kind: ${clim.kind}")
        }
    }

    // ---- Pretend panel builder (reusing existing fakes) ----

    private inner class PretendPanel(
        val spec: RehearsalSpec,
        val profile: DeviceProfile,
        val rootAllowed: Boolean = spec.privileges.root,
        val helperAllowed: Boolean = spec.privileges.helper,
        @Volatile var refuseWrites: Boolean = false,
        val missingFiles: Boolean = false,
    ) {
        val rootDir: File = scratchDirectory("rehearsal-${spec.id}").toFile()
        private val fileAccess = ConcurrentHashMap<String, String>()
        val preparedGpios = CopyOnWriteArrayList<Int>()
        val daemonSent = CopyOnWriteArrayList<String>()
        val settingWrites = CopyOnWriteArrayList<Int>()

        @Volatile var blPower = 0
        @Volatile var backlightNode = 160
        @Volatile var helperClimateReply: String? = spec.sensors.climate?.let { c ->
            if (helperAllowed && !missingFiles && c.helperTempCenti != null && c.helperHumidityCenti != null) {
                "T=${c.helperTempCenti} H=${c.helperHumidityCenti}"
            } else null
        }

        private val pendingExCtlTasks = CopyOnWriteArrayList<Runnable>()
        private val pendingStkTasks = CopyOnWriteArrayList<() -> Unit>()

        init {
            if (!missingFiles) {
                for (entry in spec.files) {
                    val file = backingFile(entry.path)
                    fileAccess[entry.path] = entry.access
                    if (entry.dir) {
                        file.mkdirs()
                    } else {
                        file.parentFile?.mkdirs()
                        file.writeBytes(entry.initial.toByteArray(Charsets.US_ASCII))
                    }
                }
            }
        }

        fun updateRefuseWrites(refuse: Boolean) {
            refuseWrites = refuse
            baseRoot.runResult = rootAllowed && !refuse && !missingFiles
            gpioControl.refuseWrite = refuse
            ledJni.refuseWrite = refuse
            vendorScreen.answers = spec.privileges.vendorScreen && !refuse
            basePower.canWrite = spec.privileges.settingsWritable && !refuse
            basePower.canWriteSecure = spec.privileges.secureSettingsWritable && !refuse
        }

        fun backingFile(virtualPath: String): File = File(rootDir, virtualPath.removePrefix("/"))

        fun appScopedFile(virtualPath: String): File {
            val access = fileAccess[virtualPath] ?: "app_rw"
            if (refuseWrites && access == "app_rw") {
                return object : File(rootDir.path) {
                    override fun canRead(): Boolean = false
                    override fun canWrite(): Boolean = false
                    override fun toPath(): Path = rootDir.toPath()
                }
            }
            val target = backingFile(virtualPath)
            val canAppRead = access == "app_rw" || access == "app_ro"
            val canAppWrite = access == "app_rw" && !refuseWrites
            val denyOpen = access == "open_denied"
            return object : File(target.path) {
                override fun canRead(): Boolean = canAppRead && super.canRead()
                override fun canWrite(): Boolean = canAppWrite && super.canWrite()
                override fun toPath(): Path = if (denyOpen) rootDir.toPath() else super.toPath()
            }
        }

        val gpioControl = FakeGpioControl(
            isAvailable = !missingFiles && (spec.gpioControl?.available == true),
            initial = spec.gpioControl?.initial.orEmpty(),
            refuseWrite = refuseWrites,
        )

        val ledJni = FakeLedNativeDriver(
            isAvailable = !missingFiles && (spec.ledJni?.available == true),
            refuseWrite = refuseWrites,
        )

        val rootLog = CopyOnWriteArrayList<String>()
        private val baseRoot = FakeRootShell(
            available = rootAllowed,
            runResult = rootAllowed && !refuseWrites && !missingFiles,
            onRun = { cmd ->
                rootLog += cmd
                if (rootAllowed && !refuseWrites) {
                    when {
                        "bl_power" in cmd && "echo 4" in cmd -> blPower = 4
                        "bl_power" in cmd && "echo 0" in cmd -> blPower = 0
                    }
                }
            },
        )
        val root: RootShell = object : RootShell by baseRoot {
            override fun prepareOutputGpio(gpio: Int): Boolean {
                if (!rootAllowed || refuseWrites || missingFiles) return false
                preparedGpios += gpio
                val f = backingFile("/sys/class/gpio/gpio$gpio/value")
                f.parentFile?.mkdirs()
                if (!f.exists()) f.writeText("0\n")
                return true
            }

            override fun writeSysfs(path: String, value: String): Boolean {
                rootLog += "writeSysfs:$path=$value"
                if (!rootAllowed || refuseWrites || missingFiles) return false
                val f = backingFile(path)
                if (!f.exists()) return false
                f.writeText(value)
                return true
            }

            override fun readSysfs(path: String): String? {
                if (!rootAllowed || missingFiles) return null
                val f = backingFile(path)
                return if (f.isFile) f.readText().trim() else null
            }
        }

        val daemon: Daemon = object : Daemon {
            override fun available(): Boolean = helperAllowed
            override fun send(cmd: String): String? {
                daemonSent += cmd
                if (!helperAllowed) return null
                return when {
                    cmd == "BLPOWER" -> blPower.toString()
                    cmd == "BLREAD" -> "$backlightNode 255"
                    cmd.startsWith("BLSET ") -> if (refuseWrites) "ERR" else {
                        backlightNode = cmd.removePrefix("BLSET ").trim().toInt()
                        "OK"
                    }
                    cmd == "SCREEN OFF" -> if (refuseWrites || missingFiles) "ERR" else { blPower = 4; "OK" }
                    cmd == "SCREEN ON" -> if (refuseWrites || missingFiles) "ERR" else { blPower = 0; "OK" }
                    cmd == "LEDPROBE" -> if (missingFiles) "none" else (spec.privileges.helperLedBackend ?: "none")
                    cmd.startsWith("RGB ") -> if (refuseWrites || missingFiles) "ERR" else "OK"
                    cmd == "OFF" -> if (refuseWrites || missingFiles) "ERR" else "OK"
                    cmd.startsWith("BTN ") -> if (refuseWrites || !spec.privileges.helperButtonBacklight) "ERR" else "OK"
                    else -> "ERR"
                }
            }

            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult =
                send(cmd)?.let(DaemonLongResult::Reply) ?: DaemonLongResult.NotSubmitted

            override fun sendBytes(cmd: String): ByteArray? = null

            override fun relayCount(relayClass: HelperRelayClass): Int? {
                if (!helperAllowed) return null
                if (missingFiles) return 0
                val dir = backingFile(relayClass.sysfsBase)
                if (!dir.isDirectory) return 0
                return dir.list()?.count { RelayController.RELAY_NODE_NAME.matches(it) } ?: 0
            }

            override fun relayRead(relayClass: HelperRelayClass, relay: Int): Boolean? {
                if (!helperAllowed || missingFiles) return null
                val f = backingFile("${relayClass.sysfsBase}/relay$relay")
                if (!f.isFile) return null
                return when (f.readText().trim()) {
                    "1" -> true
                    "0" -> false
                    else -> null
                }
            }

            override fun gpioRead(pin: Int, timeoutMs: Long): HelperGpioState {
                if (!helperAllowed || missingFiles) return HelperGpioState(null, null)
                val f = backingFile("/sys/class/gpio/gpio$pin/value")
                if (!f.isFile) return HelperGpioState(null, false)
                val v = when (f.readText().trim()) {
                    "1" -> true
                    "0" -> false
                    else -> null
                }
                return HelperGpioState(v, pin in preparedGpios)
            }
        }

        val vendorScreen: FakeVendorScreen = FakeVendorScreen(
            node = 160,
            answers = spec.privileges.vendorScreen && !refuseWrites,
            blanks = true,
            readable = !missingFiles,
            onLevel = 160,
        )

        val basePower = FakeScreenPower(interactive = true, deviceSecure = false).apply {
            canWrite = spec.privileges.settingsWritable && !refuseWrites
            canWriteSecure = spec.privileges.secureSettingsWritable && !refuseWrites
            timeoutMs = 600_000
            stayOnMask = 7
            adminActive = spec.privileges.deviceAdmin
        }
        val screenPower: io.panelassistant.android.platform.ScreenPower = object : io.panelassistant.android.platform.ScreenPower by basePower {
            override fun pulseWake() {
                basePower.pulseWake()
                basePower.interactive = true
            }
        }

        val wakeTap = FakeWakeTap(canArm = spec.privileges.wakeTapAllowed)

        val brightnessSetting: BrightnessSetting = object : BrightnessSetting {
            private var current: Int? = 160
            override fun read(): Int? = current
            override fun write(value: Int): Boolean {
                if (!spec.privileges.settingsWritable || refuseWrites) return false
                settingWrites += value
                current = value
                if (spec.expect.firmwareDrivesNode || profile.screenOff == ScreenOff.BRIGHTNESS_ZERO) {
                    backlightNode = value
                }
                if (spec.privileges.vendorScreen) {
                    vendorScreen.node = value
                }
                return true
            }
        }

        private val ownedLevelStore = object : BacklightScale.OwnedLevelStore {
            private var owned: BacklightScale.OwnedLevel? = null
            override fun load() = owned
            override fun save(owned: BacklightScale.OwnedLevel) { this.owned = owned }
        }

        private val fakePrefs = MemoryPreferences()
        val sensors = FakeSensorManager(
            activates = !missingFiles,
            hasProximity = spec.sensors.hasProximity,
            hasTemperature = spec.sensors.hasTemperature,
            hasHumidity = spec.sensors.hasHumidity,
            hasLight = spec.sensors.hasLight,
        )

        private val sensorContext: Context = object : ContextWrapper(null) {
            private val resolver = object : ContentResolver(null) {}
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.SENSOR_SERVICE) sensors else null
            override fun getContentResolver(): ContentResolver = resolver
            override fun getFilesDir(): File = rootDir
            override fun getNoBackupFilesDir(): File = rootDir
            override fun getDatabasePath(name: String): File = File(rootDir, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = fakePrefs
            override fun getPackageName(): String = "io.panelassistant.android"
        }

        val brightnessController = BrightnessController(
            context = sensorContext,
            daemon = daemon,
            scale = BacklightScale.forProfile(profile, ownedLevelStore),
            setting = brightnessSetting,
            androidMinimumSource = { 1 },
            minVisible = profile.minBrightness ?: BrightnessController.MIN_VISIBLE,
        )

        val relayController = RelayController(
            profile = profile,
            root = root,
            daemon = daemon,
            relayFile = ::appScopedFile,
            gpioControl = gpioControl,
            buildDisplay = { spec.facts.buildDisplay },
            buildDevice = { spec.facts.device },
        )

        val ledController: LedController = when (profile.ledMechanism) {
            LedMechanism.NONE -> NoOpLedController()
            LedMechanism.SYSFS -> profile.ledSysfs?.let { SysfsLedController(it, profile.ledTransfer, backingFile("/sys/class/leds")) }
                ?: NoOpLedController()
            LedMechanism.SYSFS_DAEMON -> SocketLedController(daemon = daemon, transfer = profile.ledTransfer, sysfs = profile.ledSysfs)
            LedMechanism.RK3576_IOCTL_DAEMON -> SocketLedController(daemon = daemon, transfer = profile.ledTransfer)
            LedMechanism.RK3576_IOCTL, LedMechanism.AUTODETECT -> {
                val direct = Rk3576LedController(profile.ledTransfer, ledJni)
                if (direct.available()) direct else SocketLedController(daemon = daemon, transfer = LedFactory.fallbackTransfer(profile.ledTransfer))
            }
        }

        val stkRawReader = StkRawProximityReader(
            valueFile = appScopedFile("/sys/class/st_psensor/psensor_value"),
            devices = backingFile("/sys/bus/i2c/devices"),
        )

        val exCtlReader = ExCtlHumanPresenceReader(
            valueFile = appScopedFile("/sys/ex_ctl/human"),
        )

        private val climateMetrics = PanelMetrics(
            source = object : io.panelassistant.android.metrics.MetricSource by FakeMetricSource() {
                override fun roomClimateDaemon(): String? = helperClimateReply
            },
            freshMs = 0L,
        )

        fun runExCtlPoll() {
            pendingExCtlTasks.forEach { it.run() }
            SystemClock.advanceSensorTest(1_000L)
        }

        fun runStkPoll() {
            val tasks = pendingStkTasks.toList()
            assertTrue("${spec.id}: expected queued STK poll task from SensorReporter", tasks.isNotEmpty())
            pendingStkTasks.clear()
            tasks.forEach { it() }
            SystemClock.advanceSensorTest(50L)
        }

        fun buildSensorReporter(): SensorReporter {
            val cfg = newConfig(fakePrefs, sensorContext.contentResolver)
            cfg.attachProfile(profile)
            return SensorReporter(
                context = sensorContext,
                config = cfg,
                profile = profile,
                stkRawReader = stkRawReader,
                exCtlHumanReader = exCtlReader,
                exCtlHumanExecutorFactory = {
                    object : ScheduledThreadPoolExecutor(1) {
                        override fun scheduleWithFixedDelay(
                            command: Runnable,
                            initialDelay: Long,
                            delay: Long,
                            unit: TimeUnit,
                        ): ScheduledFuture<*> {
                            pendingExCtlTasks += command
                            return super.schedule({}, 365, TimeUnit.DAYS)
                        }
                    }
                },
                stkI2cNodePresent = { false },
                stkReadDispatcher = { _, task -> pendingStkTasks += task },
                readHelperRoomClimate = { climateMetrics.roomClimate() },
            ).also { it.prepare() }
        }

        fun buildRig(reporter: SensorReporter): Rig = rig(
            hasTemperature = reporter.hasTemperature(),
            hasHumidity = reporter.hasHumidity(),
            hasCht8305 = profile.hasCht8305,
            roomClimate = reporter::roomClimate,
            hasProximity = reporter.hasProximity(),
            lightChannel = { reporter.lightChannel() },
            learnedProximityEligibility = reporter::hasLearnedProximity,
            learnedProximityState = reporter::learnedProximityState,
            buttonKeys = profile.buttonKeys(),
            led = ledController,
            brightnessController = brightnessController,
            relayController = relayController,
            screenOff = profile.screenOff,
            screenBacklight = brightnessController,
            screenPower = screenPower,
            screenWakeTap = wakeTap,
            screenRoot = root,
            screenDaemon = daemon,
            screenVendor = if (profile.screenOff == ScreenOff.VENDOR_RPC) vendorScreen else NoVendorScreen,
            helperSend = daemon::send,
        )

        fun close() {
            rootDir.deleteRecursively()
        }
    }

    private class FakeGpioControl(
        var isAvailable: Boolean,
        initial: Map<Int, Boolean>,
        var refuseWrite: Boolean = false,
    ) : GpioControl {
        val state = ConcurrentHashMap<Int, Boolean>().apply { putAll(initial) }
        val writes = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        override fun available(): Boolean = isAvailable
        override fun read(gpio: Int): Boolean? = if (isAvailable) state[gpio] else null
        override fun write(gpio: Int, on: Boolean): Boolean {
            if (!isAvailable || refuseWrite) return false
            writes += gpio to on
            state[gpio] = on
            return true
        }
    }

    private class FakeLedNativeDriver(
        var isAvailable: Boolean,
        var refuseWrite: Boolean = false,
    ) : LedNativeDriver {
        var lastRgb: Triple<Int, Int, Int>? = null
        var offCalls = 0
        override fun available(): Boolean = isAvailable
        override fun setRgb(r: Int, g: Int, b: Int): Int {
            if (!isAvailable || refuseWrite) return -1
            lastRgb = Triple(r, g, b)
            return 0
        }
        override fun off(): Int {
            if (!isAvailable || refuseWrite) return -1
            offCalls++
            return 0
        }
    }

    // ---- Native state helpers ----

    private fun syncAll(native: PanelAssistantStateReporter, seq: AtomicLong): Map<String, JSONObject> {
        native.open(native.offer().descriptors, true)
        val out = linkedMapOf<String, JSONObject>()
        while (true) {
            val id = seq.getAndIncrement()
            val frame = native.next(id, "rehearsal-session", 0L) ?: break
            val parsed = JSONObject(frame)
            val obs = parsed.getJSONArray("observations")
            for (i in 0 until obs.length()) {
                val item = obs.getJSONObject(i)
                out[item.getString("channel")] = item
            }
            native.onResult(PanelAssistantReportResult.Acknowledged(id, emptyMap()), 0L)
        }
        return out
    }

    private fun latestObservation(
        native: PanelAssistantStateReporter,
        seq: AtomicLong,
        channel: String,
    ): JSONObject {
        var found: JSONObject? = null
        while (true) {
            val id = seq.getAndIncrement()
            val frame = native.next(id, "rehearsal-session", 0L) ?: break
            val obs = JSONObject(frame).getJSONArray("observations")
            for (i in 0 until obs.length()) {
                val item = obs.getJSONObject(i)
                if (item.getString("channel") == channel) found = item
            }
            native.onResult(PanelAssistantReportResult.Acknowledged(id, emptyMap()), 0L)
        }
        if (found != null) return found
        // Force a fresh sync when the value matched the previous published value.
        return syncAll(native, seq).getValue(channel)
    }

    private fun resolveProfile(facts: DeviceFacts): DeviceProfile {
        val dir = scratchDirectory("rehearsal-resolve").toFile()
        val prefs = object : ProfilePreferences {
            private val values = mutableMapOf<String, Any?>()
            override fun getString(key: String, default: String) = values[key] as? String ?: default
            override fun getLong(key: String, default: Long) = values[key] as? Long ?: default
            override fun put(vararg values: Pair<String, Any?>): Boolean {
                values.forEach { (k, v) -> if (v == null) this.values.remove(k) else this.values[k] = v }
                return true
            }
        }
        return try {
            RuntimeProfileRegistry(
                filesDir = dir,
                preferences = prefs,
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ).resolveForStartup().profile
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- Data file model & loader ----

    private data class RehearsalSpec(
        val id: String,
        val evidence: String,
        val source: String,
        val facts: DeviceFacts,
        val privileges: PrivilegesSpec,
        val files: List<FileSpec>,
        val gpioControl: GpioControlSpec?,
        val ledJni: LedJniSpec?,
        val sensors: SensorsSpec,
        val inputs: InputsSpec,
        val expect: ExpectSpec,
    )

    private data class PrivilegesSpec(
        val root: Boolean,
        val helper: Boolean,
        val vendorScreen: Boolean,
        val settingsWritable: Boolean,
        val secureSettingsWritable: Boolean,
        val wakeTapAllowed: Boolean,
        val deviceAdmin: Boolean,
        val accessibility: Boolean,
        val helperLedBackend: String?,
        val helperButtonBacklight: Boolean,
    )

    private data class FileSpec(val path: String, val initial: String, val dir: Boolean, val access: String)
    private data class GpioControlSpec(val available: Boolean, val initial: Map<Int, Boolean>)
    private data class LedJniSpec(val available: Boolean)

    private data class SensorsSpec(
        val hasLight: Boolean,
        val hasProximity: Boolean,
        val hasTemperature: Boolean,
        val hasHumidity: Boolean,
        val lightLux: Float?,
        val proximity: ProximityInputSpec?,
        val climate: ClimateInputSpec?,
    )

    private data class ProximityInputSpec(
        val kind: String,
        val clearRaw: Double?,
        val nearRaw: Double?,
        val deviceName: String?,
        val nearCode: Int?,
        val farCode: Int?,
        val clearText: String?,
        val nearText: String?,
        val clearReply: String?,
        val nearReply: String?,
        val gpioPin: Int?,
    )

    private data class ClimateInputSpec(
        val kind: String,
        val helperTempCenti: Int?,
        val helperHumidityCenti: Int?,
        val androidTempC: Double?,
        val androidHumidityPct: Double?,
    )

    private data class EvdevInputSpec(
        val node: String,
        val code: Int,
        val grab: Boolean,
        val sw: Boolean,
        val release: Boolean,
        val eventType: String,
    )

    private data class AndroidKeyInputSpec(val deviceName: String, val scanCode: Int, val eventType: String)
    private data class RelayInputSpec(val deviceName: String, val scanCode: Int, val relay: Int)
    private data class InputsSpec(
        val evdev: List<EvdevInputSpec>,
        val androidKeys: List<AndroidKeyInputSpec>,
        val relayInput: RelayInputSpec?,
    )

    private data class RelayExpect(
        val count: Int,
        val kind: String,
        val writePaths: List<String>,
        val gpioIndices: List<Int>,
        val initialStates: List<Boolean>,
        val onWire: String,
        val offWire: String,
        val noRootWorks: Boolean,
    )

    private data class OutputExpect(val count: Int, val gpioIndices: List<Int>)
    private data class LedExpect(val kind: String, val backend: String?, val rgbWritten: String?, val expectedRgb: List<Int>?)
    private data class ButtonLedExpect(val count: Int, val gpioBase: Int?)
    private data class ProximityExpect(val present: Boolean, val kind: String, val polarity: String?)
    private data class ClimateExpect(
        val kind: String,
        val helperTempReported: String?,
        val helperHumidityReported: String?,
        val fallbackTempReported: String?,
        val fallbackHumidityReported: String?,
        val androidTempReported: String?,
        val androidHumidityReported: String?,
    )

    private data class ExpectSpec(
        val screenOffRoute: String,
        val screenOffMechanism: String,
        val screenOffNoRootRoute: String,
        val screenOffNoRootDiagStatus: String,
        val brightnessMin: Int,
        val brightnessRequest: Int,
        val brightnessSettingWritten: Int,
        val brightnessMinSettingWritten: Int,
        val firmwareDrivesNode: Boolean,
        val relays: RelayExpect,
        val outputs: OutputExpect,
        val led: LedExpect,
        val buttonLeds: ButtonLedExpect,
        val buttonBacklight: Boolean,
        val lightLuxReported: Int?,
        val proximity: ProximityExpect,
        val climate: ClimateExpect,
    )

    private fun loadSpec(modelId: String): RehearsalSpec {
        val resource = "/panel-rehearsal/$modelId.json"
        val text = checkNotNull(javaClass.getResourceAsStream(resource)) { "missing rehearsal data file $resource" }
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(text)
        val f = root.getJSONObject("facts")
        val p = root.getJSONObject("privileges")
        val s = root.getJSONObject("sensors")
        val inp = root.optJSONObject("inputs") ?: JSONObject()
        val e = root.getJSONObject("expect")
        val r = e.getJSONObject("relays")
        val out = e.optJSONObject("outputs") ?: JSONObject()
        val led = e.getJSONObject("led")
        val bl = e.optJSONObject("buttonLeds") ?: JSONObject()
        val ep = e.getJSONObject("proximity")
        val ec = e.getJSONObject("climate")

        return RehearsalSpec(
            id = root.getString("id"),
            evidence = root.getString("evidence"),
            source = root.getString("source"),
            facts = DeviceFacts(
                model = f.getString("model"),
                device = f.getString("device"),
                productVersion = f.optString("productVersion", ""),
                buildDisplay = f.optString("buildDisplay", ""),
                px30EvbVariant = f.optString("px30EvbVariant", ""),
                hardware = f.optString("hardware", ""),
                board = f.optString("board", ""),
                product = f.optString("product", ""),
            ),
            privileges = PrivilegesSpec(
                root = p.getBoolean("root"),
                helper = p.getBoolean("helper"),
                vendorScreen = p.optBoolean("vendorScreen", false),
                settingsWritable = p.optBoolean("settingsWritable", true),
                secureSettingsWritable = p.optBoolean("secureSettingsWritable", true),
                wakeTapAllowed = p.optBoolean("wakeTapAllowed", true),
                deviceAdmin = p.optBoolean("deviceAdmin", false),
                accessibility = p.optBoolean("accessibility", false),
                helperLedBackend = p.optStringOrNull("helperLedBackend"),
                helperButtonBacklight = p.optBoolean("helperButtonBacklight", false),
            ),
            files = root.optJSONArray("files").mapObjects { fo ->
                FileSpec(
                    path = fo.getString("path"),
                    initial = fo.optString("initial", ""),
                    dir = fo.optBoolean("dir", false),
                    access = fo.optString("access", "app_rw"),
                )
            },
            gpioControl = root.optJSONObject("gpioControl")?.let { gc ->
                val initObj = gc.optJSONObject("initial") ?: JSONObject()
                val initMap = initObj.keys().asSequence().associate { k -> k.toInt() to initObj.getBoolean(k) }
                GpioControlSpec(gc.getBoolean("available"), initMap)
            },
            ledJni = root.optJSONObject("ledJni")?.let { LedJniSpec(it.getBoolean("available")) },
            sensors = SensorsSpec(
                hasLight = s.optBoolean("hasLight", false),
                hasProximity = s.optBoolean("hasProximity", false),
                hasTemperature = s.optBoolean("hasTemperature", false),
                hasHumidity = s.optBoolean("hasHumidity", false),
                lightLux = if (s.has("lightLux") && !s.isNull("lightLux")) s.getDouble("lightLux").toFloat() else null,
                proximity = s.optJSONObject("proximity")?.let { pr ->
                    ProximityInputSpec(
                        kind = pr.getString("kind"),
                        clearRaw = pr.optDoubleOrNull("clearRaw"),
                        nearRaw = pr.optDoubleOrNull("nearRaw"),
                        deviceName = pr.optStringOrNull("deviceName"),
                        nearCode = pr.optIntOrNull("nearCode"),
                        farCode = pr.optIntOrNull("farCode"),
                        clearText = pr.optStringOrNull("clearText"),
                        nearText = pr.optStringOrNull("nearText"),
                        clearReply = pr.optStringOrNull("clearReply"),
                        nearReply = pr.optStringOrNull("nearReply"),
                        gpioPin = pr.optIntOrNull("gpioPin"),
                    )
                },
                climate = s.optJSONObject("climate")?.let { cl ->
                    ClimateInputSpec(
                        kind = cl.getString("kind"),
                        helperTempCenti = cl.optIntOrNull("helperTempCenti"),
                        helperHumidityCenti = cl.optIntOrNull("helperHumidityCenti"),
                        androidTempC = cl.optDoubleOrNull("androidTempC"),
                        androidHumidityPct = cl.optDoubleOrNull("androidHumidityPct"),
                    )
                },
            ),
            inputs = InputsSpec(
                evdev = inp.optJSONArray("evdev").mapObjects { ev ->
                    EvdevInputSpec(
                        node = ev.getString("node"),
                        code = ev.getInt("code"),
                        grab = ev.getBoolean("grab"),
                        sw = ev.optBoolean("sw", false),
                        release = ev.optBoolean("release", false),
                        eventType = ev.getString("eventType"),
                    )
                },
                androidKeys = inp.optJSONArray("androidKeys").mapObjects { ak ->
                    AndroidKeyInputSpec(
                        deviceName = ak.getString("deviceName"),
                        scanCode = ak.getInt("scanCode"),
                        eventType = ak.getString("eventType"),
                    )
                },
                relayInput = inp.optJSONObject("relayInput")?.let { ri ->
                    RelayInputSpec(ri.getString("deviceName"), ri.getInt("scanCode"), ri.getInt("relay"))
                },
            ),
            expect = ExpectSpec(
                screenOffRoute = e.getString("screenOffRoute"),
                screenOffMechanism = e.getString("screenOffMechanism"),
                screenOffNoRootRoute = e.getString("screenOffNoRootRoute"),
                screenOffNoRootDiagStatus = e.getString("screenOffNoRootDiagStatus"),
                brightnessMin = e.getInt("brightnessMin"),
                brightnessRequest = e.getInt("brightnessRequest"),
                brightnessSettingWritten = e.getInt("brightnessSettingWritten"),
                brightnessMinSettingWritten = e.getInt("brightnessMinSettingWritten"),
                firmwareDrivesNode = e.optBoolean("firmwareDrivesNode", false),
                relays = RelayExpect(
                    count = r.getInt("count"),
                    kind = r.getString("kind"),
                    writePaths = r.optJSONArray("writePaths").toStringList(),
                    gpioIndices = r.optJSONArray("gpioIndices").toIntList(),
                    initialStates = r.optJSONArray("initialStates").toBooleanList(),
                    onWire = r.optString("onWire", "1"),
                    offWire = r.optString("offWire", "0"),
                    noRootWorks = r.optBoolean("noRootWorks", true),
                ),
                outputs = OutputExpect(
                    count = out.optInt("count", 0),
                    gpioIndices = out.optJSONArray("gpioIndices").toIntList(),
                ),
                led = LedExpect(
                    kind = led.getString("kind"),
                    backend = led.optStringOrNull("backend"),
                    rgbWritten = led.optStringOrNull("rgbWritten"),
                    expectedRgb = led.optJSONArray("expectedRgb")?.toIntList(),
                ),
                buttonLeds = ButtonLedExpect(
                    count = bl.optInt("count", 0),
                    gpioBase = bl.optIntOrNull("gpioBase"),
                ),
                buttonBacklight = e.optBoolean("buttonBacklight", false),
                lightLuxReported = e.optIntOrNull("lightLuxReported"),
                proximity = ProximityExpect(
                    present = ep.getBoolean("present"),
                    kind = ep.getString("kind"),
                    polarity = ep.optStringOrNull("polarity"),
                ),
                climate = ClimateExpect(
                    kind = ec.getString("kind"),
                    helperTempReported = ec.optStringOrNull("helperTempReported"),
                    helperHumidityReported = ec.optStringOrNull("helperHumidityReported"),
                    fallbackTempReported = ec.optStringOrNull("fallbackTempReported"),
                    fallbackHumidityReported = ec.optStringOrNull("fallbackHumidityReported"),
                    androidTempReported = ec.optStringOrNull("androidTempReported"),
                    androidHumidityReported = ec.optStringOrNull("androidHumidityReported"),
                ),
            ),
        )
    }

    private fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T): List<T> {
        if (this == null) return emptyList()
        return (0 until length()).map { transform(getJSONObject(it)) }
    }

    private fun JSONArray?.toStringList(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { getString(it) }

    private fun JSONArray?.toIntList(): List<Int> =
        if (this == null) emptyList() else (0 until length()).map { getInt(it) }

    private fun JSONArray?.toBooleanList(): List<Boolean> =
        if (this == null) emptyList() else (0 until length()).map { getBoolean(it) }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) getString(key) else null

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (has(key) && !isNull(key)) getInt(key) else null

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (has(key) && !isNull(key)) getDouble(key) else null
}
