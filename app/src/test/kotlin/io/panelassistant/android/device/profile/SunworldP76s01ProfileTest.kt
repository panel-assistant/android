package io.panelassistant.android.device.profile

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import android.hardware.FakeSensorManager
import android.hardware.SensorManager
import android.os.SystemClock
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.control.PowerRepairCapability
import io.panelassistant.android.control.PowerSafetyObservation
import io.panelassistant.android.control.PowerSafetyPolicy
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.control.SleepOutcome
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.http.DiagReader
import io.panelassistant.android.http.PageHealth
import io.panelassistant.android.sensors.ExCtlHumanPresenceReader
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.sensors.SensorReporterProfileChangeTest
import io.panelassistant.android.sensors.StkRawProximityReader
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.ZigbeeReadFixture
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level verification for the bundled Sunworld P76S01 profile: startup resolution through
 * [RuntimeProfileRegistry], helper-backed bl_power screen-off and privilege posture through
 * [ScreenController], [DiagReader], and [PageHealth], Android SensorManager probing through
 * [SensorReporter], and runtime-only optional daughterboards through [RelayController].
 */
class SunworldP76s01ProfileTest {

    @Test fun resolvesP76s01ByBuildDisplayWithoutCatchingSmt1019OrGenericRk3576Boards() {
        val v002 = resolve(
            DeviceFacts(
                model = "rk3576s_u",
                device = "rk3576s_u",
                productVersion = "1.0.0",
                buildDisplay = "P76S01-A14-55P-MIPI-720x1280-20260722-V0.02",
            ),
        )
        assertEquals("sunworld-p76s01", v002.profile.id)

        // 8-inch YC-SM08P RK3576 Android 14 revision shares the P76S01-* prefix.
        val sm08p = resolve(
            DeviceFacts(
                model = "rk3576s_u",
                device = "rk3576s_u",
                productVersion = "1.0.0",
                buildDisplay = "P76S01-A14-SM08P-MIPI-800x1280-20260722-V0.02",
            ),
        )
        assertEquals("sunworld-p76s01", sm08p.profile.id)

        // OEM enclosures may override ro.product.model / ro.product.device; build_display still binds it
        // and outranks wf1589t's broad rk3576_u fallback.
        val oemModelOverride = resolve(
            DeviceFacts(
                model = "rk3576_u",
                device = "custom-enclosure",
                productVersion = "1.0.0",
                buildDisplay = "p76s01-a14-oem-v1.0",
            ),
        )
        assertEquals("sunworld-p76s01", oemModelOverride.profile.id)

        // Must never catch SMT1019, WF1589T, generic RK3576, generic RK3576S, or a mid-string substring.
        assertEquals(
            "smt1019",
            resolve(DeviceFacts("rk3576_u", "wf2489t", "", "ZX-SMT1019-R157-V2.0")).profile.id,
        )
        assertEquals(
            "wf1589t",
            resolve(DeviceFacts("rk3576_u", "wf1589t", "", "WF1589T-A14")).profile.id,
        )
        assertNotEquals(
            "sunworld-p76s01",
            resolve(DeviceFacts("rk3576_u", "rk3576_u", "", "rk3576_u-userdebug 14 UQ1A.240205.004.B1")).profile.id,
        )
        assertEquals(
            "generic",
            resolve(DeviceFacts("rk3576s_u", "rk3576s_u", "1.0.0", "rk3576s_u-userdebug 14 UQ1A.240205.004.B1")).profile.id,
        )
        assertEquals(
            "generic",
            resolve(DeviceFacts("rk3576s_u", "rk3576s_u", "1.0.0", "other-board-p76s01-v1")).profile.id,
        )
    }

    @Test fun helperBackedBlPowerPreservesHelperDiagnosticsAvoidsFalseSuRepairAndFallsThroughRuntimeRoutes() {
        val profile = resolveP76s01()
        // The panel has userdebug shell root (/system/xbin/su), not app-UID su: helper-backed posture
        // keeps helper diagnostics visible and avoids promising inaccessible app-su Repair steps.
        assertEquals(SuForm.NONE, profile.suForm)
        assertFalse(profile.appCanSu)
        assertTrue("helper diagnostics must remain active on P76S01", profile.usesDaemon)
        assertEquals(ScreenOff.DAEMON_BLPOWER, profile.screenOff)

        // DiagReader surfaces helper daemon status and reports helper/su/unprivileged screen-off routes.
        assertEquals("ok", DiagReader.helperDaemonCapability(profile, daemon = true).status)
        assertEquals("none", DiagReader.helperDaemonCapability(profile, daemon = false).status)
        assertEquals("ok", DiagReader.screenOnOffCapability(profile.screenOff, su = false, daemon = true).status)
        assertEquals("ok", DiagReader.screenOnOffCapability(profile.screenOff, su = true, daemon = false).status)
        assertEquals("degraded", DiagReader.screenOnOffCapability(profile.screenOff, su = false, daemon = false).status)

        // PageHealth must not advertise DEGRADED / actionable app-su Repair when directSuReady is false.
        val prefs = proxyPreferences()
        val files = scratchDirectory("sunworld-p76s01-health").toFile().also { it.deleteOnExit() }
        val ctx = FakeContext(files, prefs, FakeSensorManager(activates = false))
        val pageHealth = PageHealth(ctx, newConfig(prefs, ctx.contentResolver))
        val systemCaution = PowerSafetyPolicy.assess(
            PowerSafetyObservation(
                keepAwakeConfigured = true,
                wakeLockHeld = true,
                wifiLockRequired = false,
                wifiLockHeld = false,
                preventIdleDimConfigured = true,
                screenOffTimeoutMs = Int.MAX_VALUE,
                interactive = true,
                pluggedMask = 1,
                stayOnWhilePluggedIn = 0,
                deviceIdleMode = false,
                ignoringBatteryOptimizations = false,
                screenOffMechanism = profile.screenOff.yamlName,
            ),
        )
        val advisory = pageHealth.powerSafetyAdvisory(
            privilege = PrivilegedRouteObservation(directSuReady = false, helperRootReady = true),
            appCanSu = { profile.appCanSu },
            powerSafety = { systemCaution },
        )
        assertEquals(PowerRepairCapability.APP_ONLY, advisory.repairCapability)
        assertFalse("must not offer inaccessible app-su Repair steps", advisory.repairActionable)

        // When the helper daemon answers, ScreenController uses helper bl_power first.
        val helperBacklight = FakeBacklight().apply { level = 140 }
        val helperRoot = FakeRootShell(runResult = true)
        val helperDaemon = FakeDaemon(mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK", "BLPOWER" to "0"))
        val withHelper = ScreenController(
            helperBacklight,
            FakeScreenPower(),
            helperRoot,
            helperDaemon,
            FakeWakeTap(),
            profile.screenOff,
        )
        assertEquals(SleepOutcome.APPLIED, withHelper.sleep())
        assertTrue("helper must be asked before su", helperDaemon.sent.contains("SCREEN OFF"))
        assertTrue("su must not run when helper already blanked bl_power", helperRoot.ran.isEmpty())

        // On a helper-less rooted unit (e.g. owner-added Magisk), ScreenController still falls through to su bl_power=4.
        val suBacklight = FakeBacklight().apply { level = 140 }
        val suRoot = FakeRootShell(runResult = true)
        val withSu = ScreenController(
            suBacklight,
            FakeScreenPower(),
            suRoot,
            FakeDaemon(emptyMap()),
            FakeWakeTap(),
            profile.screenOff,
        )
        assertEquals(SleepOutcome.APPLIED, withSu.sleep())
        assertTrue(
            "su bl_power fallback must write bl_power=4",
            suRoot.ran.any { it.contains("bl_power") && it.contains("echo 4") },
        )

        // If neither helper nor su succeeds, ScreenController degrades cleanly to brightness-zero.
        val unprivBacklight = FakeBacklight().apply { level = 140 }
        val unprivRoot = FakeRootShell(runResult = false)
        val withoutPrivilege = ScreenController(
            unprivBacklight,
            FakeScreenPower(),
            unprivRoot,
            FakeDaemon(emptyMap()),
            FakeWakeTap(),
            profile.screenOff,
        )
        assertEquals(SleepOutcome.APPLIED, withoutPrivilege.sleep())
        assertEquals(0, unprivBacklight.level)
    }

    @Test fun sensorReporterProbesAht20AndEm3071xThroughSensorManagerAndHandlesStubAndAbsentHardware() {
        val profile = resolveP76s01()
        assertFalse("AHT20 must use SensorManager, not the CHT8305 helper route", profile.hasCht8305)
        assertNull("GPIO0_D3 motion input is an optional daughterboard and must never be declared fixed", profile.proximityGpio)
        assertEquals("Ambient light", profile.lightTech)
        assertNull("EM3071x is light-only in V0.02 DTS (no optical proximity)", profile.proximityTech)

        // Unit where Android SensorManager exposes AHT20 (temp/humidity) and EM3071x (light/proximity).
        val (presentReporter, presentSensors) = sensorReporter(
            profile = profile,
            activates = true,
            hasLight = true,
            hasProximity = true,
            hasTemperature = true,
            hasHumidity = true,
        )
        assertTrue("exposed AHT20 temperature must publish via SensorManager", presentReporter.hasTemperature())
        assertTrue("exposed AHT20 humidity must publish via SensorManager", presentReporter.hasHumidity())
        assertTrue("exposed EM3071x light must be probeable", presentReporter.hasLight())
        assertTrue("exposed EM3071x proximity must be probeable", presentReporter.hasProximity())
        assertNull("light channel stays undecided until activation/reading, never declared absent", presentReporter.lightChannel())
        presentReporter.start(onLux = {}, onProximity = { _, _, _ -> })
        assertEquals(1, presentSensors.lightRegistrations)
        assertEquals(1, presentSensors.proximityRegistrations)
        assertEquals(1, presentSensors.temperatureRegistrations)
        assertEquals(1, presentSensors.humidityRegistrations)
        presentReporter.stop().get()

        // Enclosure SKU where DTS stubs expose light + climate in SensorManager but refuse activation:
        // ambient light settles absent, while environmental sensors stay present with null values (waiting).
        val (stubReporter, stubSensors) = sensorReporter(
            profile = profile,
            activates = false,
            hasLight = true,
            hasProximity = false,
            hasTemperature = true,
            hasHumidity = true,
        )
        stubReporter.start(onLux = {}, onProximity = { _, _, _ -> })
        assertEquals(1, stubSensors.lightRegistrations)
        assertEquals(1, stubSensors.temperatureRegistrations)
        assertEquals(1, stubSensors.humidityRegistrations)
        assertEquals(false, stubReporter.lightChannel())
        assertTrue(stubReporter.hasTemperature())
        assertTrue(stubReporter.hasHumidity())
        val stubJson = stubReporter.valuesJson()
        assertTrue("refused AHT20 temperature stub remains present/waiting: $stubJson",
            stubJson.contains("\"temperature\":{\"present\":true,\"c\":null,\"age_s\":null,\"source\":\"android\"}"))
        assertTrue("refused AHT20 humidity stub remains present/waiting: $stubJson",
            stubJson.contains("\"humidity\":{\"present\":true,\"pct\":null,\"age_s\":null,\"source\":\"android\"}"))
        stubReporter.stop().get()

        // Enclosure SKU where SensorManager does not expose AHT20 or proximity at all.
        val (absentReporter, absentSensors) = sensorReporter(
            profile = profile,
            activates = false,
            hasLight = true,
            hasProximity = false,
            hasTemperature = false,
            hasHumidity = false,
        )
        assertFalse(absentReporter.hasTemperature())
        assertFalse(absentReporter.hasHumidity())
        assertFalse(absentReporter.hasProximity())
        absentReporter.start(onLux = {}, onProximity = { _, _, _ -> })
        assertEquals(1, absentSensors.lightRegistrations)
        assertEquals(0, absentSensors.proximityRegistrations)
        assertEquals(0, absentSensors.temperatureRegistrations)
        assertEquals(0, absentSensors.humidityRegistrations)
        assertEquals(false, absentReporter.lightChannel())
        absentReporter.stop().get()
    }

    @Test fun optionalDaughterboardsCameraAndLedAreNeverDeclaredFixedAndDisplayGeometryMatches55pOnly() {
        val profile = resolveP76s01()
        assertNull("camera must be skipped (undeclared so Android enumeration decides)", profile.cameraDeclared)
        assertNull("skipped camera must not declare a lens offset", profile.cameraLensOffsetPx)
        assertNull("unverified microphone stays runtime-probed", profile.microphoneDeclared)
        assertEquals(LedMechanism.NONE, profile.ledMechanism)
        assertFalse(profile.hasButtonBacklight)
        assertNull(profile.relayBase)
        assertTrue(profile.relayBaseFallbacks.isEmpty())
        assertNull(profile.relayCount)
        assertTrue(profile.relayGpioControl.isEmpty())
        assertTrue(profile.evdevButtons.isEmpty())

        // RelayController discovers no fixed relays for the profile.
        val wire = ZigbeeReadFixture().apply { missing = true }
        val root = FakeRootShell(available = false)
        val relays = RelayController(profile, root, wire.client)
        assertEquals(0, relays.count())
        assertTrue("probing no fixed relays must never invoke root", root.ran.isEmpty())
        assertTrue("probing no fixed relays must never touch the helper", wire.bytes.isEmpty())

        // Display geometry applies to the 5.5" 720x1280 SKU and stays null on other panel sizes.
        val panel55 = requireNotNull(profile.displayGeometry(720, 1280))
        assertEquals(240, panel55.factoryBaseDpi)
        val physical = requireNotNull(panel55.physical)
        assertEquals("55P", physical.variant)
        assertEquals(5.5, physical.diagonalInches, 1e-6)
        assertEquals(267.0, physical.ppi, 0.2)
        assertEquals(DisplayGeometryEvidence.SPECIFICATION, physical.evidence)
        assertNull("other P76S01 display resolutions must not inherit 5.5-inch geometry", profile.displayGeometry(1920, 1080))
    }

    @Test fun unrelatedProfileWithBothHalOrStkRawAndParseableExCtlHumanNeverSwitchesToExCtlHuman() {
        val dir = scratchDirectory("unrelated-ex-ctl-isolation").toFile()
        try {
            val exCtlNode = File(dir, "human").apply {
                writeBytes(byteArrayOf('0'.code.toByte(), '\n'.code.toByte(), 0))
            }
            val exCtlReader = ExCtlHumanPresenceReader(exCtlNode)
            assertTrue(exCtlReader.isPresent())

            // Unrelated profile (Shelly X2i) has hasExCtlHuman == false and its own HAL calibration.
            val x2i = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x2i").profile()
            assertFalse("unrelated profile must not opt into /sys/ex_ctl/human", x2i.hasExCtlHuman)

            val halSensors = FakeSensorManager(activates = true, hasProximity = true, hasLight = true)
            val halPrefs = proxyPreferences()
            val halCtx = FakeContext(dir, halPrefs, halSensors)
            val halReporter = SensorReporter(
                context = halCtx,
                config = newConfig(halPrefs, halCtx.contentResolver),
                profile = x2i,
                exCtlHumanReader = exCtlReader,
            )
            assertTrue(halReporter.hasProximity())
            halReporter.start(onLux = {}, onProximity = { _, _, _ -> })
            assertEquals("unrelated profile must register Android HAL proximity, not /sys/ex_ctl/human", 1, halSensors.proximityRegistrations)
            halReporter.stop().get()

            // Unrelated profile with BOTH a valid STK raw sysfs sensor AND a parseable /sys/ex_ctl/human.
            val i2cDir = File(dir, "i2c-devices").apply { mkdirs() }
            File(i2cDir, "2-0046").apply {
                mkdirs()
                File(this, "name").writeText("ps_stk3a5x\n")
                File(this, "driver").mkdirs()
            }
            val stkValue = File(dir, "psensor_value").apply { writeText("120\n") }
            val stkReader = StkRawProximityReader(valueFile = stkValue, devices = i2cDir)
            assertTrue(stkReader.isPresent())

            val stkSensors = FakeSensorManager(activates = true, hasProximity = true, hasLight = true)
            val stkPrefs = proxyPreferences()
            val stkCtx = FakeContext(dir, stkPrefs, stkSensors)
            val stkReporter = SensorReporter(
                context = stkCtx,
                config = newConfig(stkPrefs, stkCtx.contentResolver),
                profile = x2i,
                stkRawReader = stkReader,
                exCtlHumanReader = exCtlReader,
            )
            assertTrue(stkReporter.hasProximity())
            stkReporter.start(onLux = {}, onProximity = { _, _, _ -> })
            assertEquals("unrelated profile with STK raw must stay on STK/HAL, never preempted by /sys/ex_ctl/human", 1, stkSensors.proximityRegistrations)
            stkReporter.stop().get()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun p76s01WithPresentExCtlHumanUsesSourceOwnedCalibrationAndDeliversPresence() {
        val dir = scratchDirectory("p76s01-ex-ctl-live").toFile()
        SystemClock.beginSensorTest()
        try {
            val exCtlNode = File(dir, "human").apply {
                writeBytes(byteArrayOf('1'.code.toByte(), '\n'.code.toByte(), 0))
            }
            val exCtlReader = ExCtlHumanPresenceReader(exCtlNode)
            assertTrue(exCtlReader.isPresent())

            val pollTasks = mutableListOf<Runnable>()
            val immediateTasks = mutableListOf<Runnable>()
            val manualExecutor = object : ScheduledThreadPoolExecutor(1) {
                override fun scheduleWithFixedDelay(
                    command: Runnable,
                    initialDelay: Long,
                    delay: Long,
                    unit: TimeUnit,
                ): ScheduledFuture<*> {
                    pollTasks += command
                    return super.schedule({}, 1L, TimeUnit.HOURS)
                }

                override fun execute(command: Runnable) {
                    immediateTasks += command
                }
            }
            fun runPoll() {
                pollTasks.toList().forEach { it.run() }
                SystemClock.advanceSensorTest(1_000L)
            }
            fun runFreshReads() {
                val batch = immediateTasks.toList()
                immediateTasks.clear()
                batch.forEach { it.run() }
                SystemClock.advanceSensorTest(1_000L)
            }

            val profile = resolveP76s01()
            assertTrue("sunworld-p76s01 must opt into /sys/ex_ctl/human probing", profile.hasExCtlHuman)
            val sensors = FakeSensorManager(activates = true, hasProximity = false, hasLight = true)
            val prefs = proxyPreferences()
            val ctx = FakeContext(dir, prefs, sensors)
            val delivered = CopyOnWriteArrayList<Boolean?>()
            val models = SensorReporterProfileChangeTest.MemoryModels()
            val reporter = SensorReporter(
                context = ctx,
                config = newConfig(prefs, ctx.contentResolver),
                profile = profile,
                subscribeToTouches = { AutoCloseable {} },
                proximityModels = { models },
                profileIds = { BundledProfileFixtures.bundledById.keys },
                exCtlHumanReader = exCtlReader,
                exCtlHumanExecutorFactory = { manualExecutor },
            ).also { it.prepare() }
            assertTrue(reporter.hasProximity())
            reporter.start(onLux = {}, onProximity = { near, _, _ -> delivered.add(near) })
            SystemClock.advanceSensorTest(0L)
            try {
                assertEquals("ex_ctl/human does not register Android HAL proximity", 0, sensors.proximityRegistrations)

                // Initial steady clear ("1\n\0") delivery through SensorReporter.
                runPoll()
                assertEquals(false, delivered.lastOrNull())

                // Transition to active-low motion ("0\n\0") delivers near=true.
                exCtlNode.writeBytes(byteArrayOf('0'.code.toByte(), '\n'.code.toByte(), 0))
                runPoll()
                assertEquals(true, delivered.lastOrNull())

                // Return to steady clear ("1\n\0") delivers near=false once steady polls have shown it lasting.
                exCtlNode.writeBytes(byteArrayOf('1'.code.toByte(), '\n'.code.toByte(), 0))
                runPoll()
                assertEquals("clear must last before it is delivered", true, delivered.lastOrNull())
                repeat(5) { runPoll() }
                assertEquals(false, delivered.lastOrNull())

                // Start calibration while /sys/ex_ctl/human stays steady at "1\n\0":
                // start queues an immediate off-handler read so availability recovers without waiting for a change.
                assertTrue("calibration start must succeed", reporter.startProximityCalibration())
                SystemClock.advanceSensorTest(0L)
                val sessionId = JSONObject(reporter.proximityJson()).getString("sessionId")
                assertTrue(reporter.proximityCalibrationHeartbeat(sessionId))
                assertTrue(reporter.proximityCalibrationVisible())
                assertEquals("source_unavailable", JSONObject(reporter.proximityJson()).getString("health"))
                assertTrue("start must have queued an off-handler fresh read", immediateTasks.isNotEmpty())
                runFreshReads()
                assertEquals("fresh read on start must recover health on steady EX_CTL", "healthy", JSONObject(reporter.proximityJson()).getString("health"))

                // Begin, cancel, then Retry while still steady at "1\n\0":
                // retry also queues an immediate off-handler read and recovers health.
                assertTrue(reporter.proximityCalibrationHeartbeat(sessionId))
                assertTrue(reporter.proximityCalibrationVisible())
                assertTrue("begin must succeed once steady EX_CTL proved live", reporter.proximityCalibrationAction("begin"))
                assertTrue("cancel must end active setup before retry", reporter.proximityCalibrationAction("cancel"))
                assertTrue(reporter.proximityCalibrationHeartbeat(sessionId))
                assertTrue(reporter.proximityCalibrationVisible())
                assertTrue("retry must be accepted", reporter.proximityCalibrationAction("retry"))
                SystemClock.advanceSensorTest(0L)
                assertEquals("retry clears health before fresh read runs", "source_unavailable", JSONObject(reporter.proximityJson()).getString("health"))
                assertTrue("retry must have queued an off-handler fresh read", immediateTasks.isNotEmpty())
                runFreshReads()
                assertEquals("fresh read on retry must recover health on steady EX_CTL", "healthy", JSONObject(reporter.proximityJson()).getString("health"))

                // End calibration and return to operational near ("0\n\0") state.
                assertTrue(reporter.proximityCalibrationAction("cancel"))
                exCtlNode.writeBytes(byteArrayOf('0'.code.toByte(), '\n'.code.toByte(), 0))
                runPoll()
                assertEquals(true, delivered.lastOrNull())
                assertEquals("healthy", JSONObject(reporter.proximityJson()).getString("health"))

                // Fault injection after a near sample: no poll completions arrive (stalled sysfs read).
                // Handler watchdog must expire readiness within 2_000 ms independently of sensor I/O.
                SystemClock.advanceSensorTest(2_100L)
                assertEquals("blocked I/O after near sample must expire readiness within lease", "source_unavailable", JSONObject(reporter.proximityJson()).getString("health"))
                assertEquals("expired lease must clear delivered presence", null, delivered.lastOrNull())

                // Recovery after the stalled read: the very next timely, unchanged near ("0\n\0") poll
                // must NOT be dropped by deduplication — health and near=true must both recover immediately.
                runPoll()
                assertEquals("timely unchanged near sample after stall must recover health", "healthy", JSONObject(reporter.proximityJson()).getString("health"))
                assertEquals("timely unchanged near sample after stall must recover near=true", true, delivered.lastOrNull())
            } finally {
                reporter.stop().get()
            }

            // Construction must never synchronously read /sys/ex_ctl/human (even if content is corrupt);
            // the background poller reports unavailability once started.
            val corruptNode = File(dir, "corrupt_human").apply {
                writeBytes("corrupt\u0000".toByteArray(Charsets.US_ASCII))
            }
            val corruptPolls = mutableListOf<Runnable>()
            val corruptExec = object : ScheduledThreadPoolExecutor(1) {
                override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
                    corruptPolls += command
                    return super.schedule({}, 1L, TimeUnit.HOURS)
                }
            }
            val corruptReporter = SensorReporter(
                context = ctx,
                config = newConfig(prefs, ctx.contentResolver),
                profile = profile,
                subscribeToTouches = { AutoCloseable {} },
                proximityModels = { SensorReporterProfileChangeTest.MemoryModels() },
                profileIds = { BundledProfileFixtures.bundledById.keys },
                exCtlHumanReader = ExCtlHumanPresenceReader(corruptNode),
                exCtlHumanExecutorFactory = { corruptExec },
            ).also { it.prepare() }
            assertTrue("metadata-only isPresent succeeds without synchronous read", corruptReporter.hasProximity())
            corruptReporter.start(onLux = {}, onProximity = { _, _, _ -> })
            try {
                corruptPolls.toList().forEach { it.run() }
                SystemClock.advanceSensorTest(100L)
                assertEquals("source_unavailable", JSONObject(corruptReporter.proximityJson()).getString("health"))
            } finally {
                corruptReporter.stop().get()
            }
        } finally {
            SystemClock.endSensorTest()
            dir.deleteRecursively()
        }
    }

    private fun resolveP76s01(): DeviceProfile {
        val resolved = resolve(
            DeviceFacts(
                model = "rk3576s_u",
                device = "rk3576s_u",
                productVersion = "1.0.0",
                buildDisplay = "P76S01-A14-55P-MIPI-720x1280-20260722-V0.02",
            ),
        )
        assertEquals("sunworld-p76s01", resolved.profile.id)
        return resolved.profile
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val filesDir = scratchDirectory("sunworld-p76s01-profile").toFile()
        return try {
            RuntimeProfileRegistry(
                filesDir = filesDir,
                preferences = MemoryPreferences(),
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ).resolveForStartup()
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun sensorReporter(
        profile: DeviceProfile,
        activates: Boolean,
        hasLight: Boolean,
        hasProximity: Boolean,
        hasTemperature: Boolean,
        hasHumidity: Boolean,
    ): Pair<SensorReporter, FakeSensorManager> {
        val sensors = FakeSensorManager(
            activates = activates,
            hasProximity = hasProximity,
            hasTemperature = hasTemperature,
            hasHumidity = hasHumidity,
            hasLight = hasLight,
        )
        val prefs = proxyPreferences()
        val files = scratchDirectory("sunworld-p76s01-sensors").toFile().also { it.deleteOnExit() }
        val context = FakeContext(files, prefs, sensors)
        return SensorReporter(context, newConfig(prefs, context.contentResolver), profile) to sensors
    }

    private class FakeContext(
        private val files: File,
        private val prefs: SharedPreferences,
        private val sensors: SensorManager,
    ) : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {}
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? =
            if (name == Context.SENSOR_SERVICE) sensors else null
        override fun getContentResolver(): ContentResolver = resolver
        override fun getNoBackupFilesDir(): File = files
        override fun getFilesDir(): File = files
        override fun getDatabasePath(name: String): File = File(files, name)
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageName(): String = "io.panelassistant.android"
    }

    private class MemoryPreferences : ProfilePreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getString(key: String, default: String): String = values[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) ->
                if (value == null) this.values.remove(key) else this.values[key] = value
            }
            return true
        }
    }

    private companion object {
        fun newConfig(prefs: SharedPreferences, resolver: ContentResolver): Config {
            val constructor = Config::class.java.declaredConstructors.single {
                it.parameterTypes.contentEquals(
                    arrayOf(
                        SharedPreferences::class.java,
                        ContentResolver::class.java,
                        SharedPreferences::class.java,
                        SharedPreferences::class.java,
                        Resources::class.java,
                    ),
                )
            }
            constructor.isAccessible = true
            return constructor.newInstance(prefs, resolver, prefs, prefs, null) as Config
        }

        fun proxyPreferences(): SharedPreferences {
            val values = ConcurrentHashMap<String, Any>()
            return Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAll" -> values.toMap()
                    "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" ->
                        values[args!![0] as String] ?: args[1]
                    "contains" -> values.containsKey(args!![0] as String)
                    "edit" -> editor(values)
                    else -> null
                }
            } as SharedPreferences
        }

        fun editor(values: MutableMap<String, Any>): SharedPreferences.Editor =
            Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                        val value = args!![1]
                        if (value == null) values.remove(args[0] as String) else values[args[0] as String] = value
                        proxy
                    }
                    "remove" -> { values.remove(args[0] as String); proxy }
                    "clear" -> { values.clear(); proxy }
                    "commit" -> true
                    else -> null
                }
            } as SharedPreferences.Editor
    }
}
