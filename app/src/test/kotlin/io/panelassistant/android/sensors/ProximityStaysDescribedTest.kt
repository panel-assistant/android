package io.panelassistant.android.sensors

import android.content.SharedPreferences
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.http.PaneldServer
import io.panelassistant.android.http.withFullReadServer
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A panel that has learned proximity keeps both channels described while it has no usable calibration, now
 * or after a restart, because a withdrawn channel deletes its Home Assistant entity and ends the session.
 */
internal class ProximityStaysDescribedTest : PanelRuntimeRig() {
    private class Models : ProximityModelStore {
        override fun readProximityModel(fingerprint: String): EntityCatalogStore.ProximityModelRow? = null
        override fun writeProximityBatch(model: EntityCatalogStore.ProximityModelRow, rollups: List<EntityCatalogStore.ProximityRollupRow>,
            episodes: List<EntityCatalogStore.ProximityEpisodeRow>, now: Long) = Unit
        override fun clearProximityLearning(fingerprint: String) = Unit
        override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow) = false
        override fun close() = Unit
    }

    private class Touches : ProximityTouchStore {
        val values = mutableMapOf<String, String>()
        override fun read(key: String) = values[key]
        override fun write(key: String, json: String) { values[key] = json }
    }

    /** One process of a panel; two over the same [touches] are a restart. */
    private class Panel(
        touches: Touches,
        baseline: ProximityCalibrationEngine.Calibration? = null,
        source: String = "android-hal|test",
        profile: String = "generic",
        tier: ProximityAcquisitionTier = ProximityAcquisitionTier.ANDROID_BINARY,
        var mode: PresenceMode = PresenceMode.AUTOMATIC,
    ) {
        var now = 1_000L
        val runtime = ProximityCalibrationRuntime(
            sourceIdentity = source, profileId = profile, profileBaseline = baseline, store = Models(),
            elapsed = { 0L }, wall = { 0L }, presenceMode = { mode }, touchStore = touches, acquisitionTier = tier,
        )
        val described get() = runtime.learnedSignalState()

        fun learn() { now = teach(runtime, now) }

        /** Touches the sensor does not see, until they outvote the ones that taught it. */
        fun loseConfidence() {
            repeat(12) { hold(37f, 6_000); runtime.touch(now) }
            hold(37f, 6_000)
            assertFalse("the learner withdrew its calibration", runtime.isLearnedSignal())
            assertNull(runtime.touchLearning())
        }

        fun hold(level: Float, ms: Long) {
            val end = now + ms
            while (now < end) { runtime.observe(level, now, sparseReporting = false); now += 250 }
        }
    }

    @Test(timeout = 90_000) fun lostConfidenceReportsNoReadingAndEndsNoSession() {
        val panel = Panel(Touches())
        val rig = rig(
            learnedProximityEligibility = panel.runtime::isLearnedSignal,
            learnedProximityState = panel.runtime::learnedSignalState,
        )
        try {
            val native = PanelAssistantStateReporter(log = {})
            val seen = mutableMapOf<String, Observation>()
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            rig.core.addStateSink { channel, observation -> seen[channel] = observation }
            rig.start()
            fun offered(channel: String) = native.offer().let { offer ->
                offer.descriptors.any { it.channel == channel } to (channel in offer.unsupported)
            }
            for (channel in CHANNELS) assertEquals("never learned: $channel", false to true, offered(channel))

            native.open(native.offer().descriptors)
            panel.learn()
            assertEquals("+proximity +proximity_level", native.descriptorChange())
            for (channel in CHANNELS) assertEquals("learned: $channel", true to false, offered(channel))
            native.open(native.offer().descriptors)
            rig.core.notifyLearnedProximityChanged()
            rig.core.publishProximity(true, 80)
            assertEquals(Observation.Known("ON"), seen["proximity"])
            assertEquals(Observation.Known("80"), seen["proximity_level"])

            panel.loseConfidence()
            rig.core.notifyLearnedProximityChanged()

            assertNull("the session keeps its channels", native.descriptorChange())
            for (channel in CHANNELS) {
                assertEquals("confidence lost: $channel", true to false, offered(channel))
                assertEquals(channel, Observation.NoReading(NoReadingReason.WAITING), seen[channel])
            }
        } finally {
            rig.close()
        }
    }

    @Test fun lostConfidenceStaysDescribedAfterARestartAndAProfileChange() {
        val touches = Touches()
        Panel(touches).run { learn(); loseConfidence(); assertEquals(true, described) }
        val restarted = Panel(touches)
        assertFalse(restarted.runtime.isLearnedSignal())
        assertEquals(true, restarted.described)
        assertEquals("the same sensor under another profile", true, Panel(touches, profile = "other").described)
    }

    @Test fun savedScalarLearningIsDescribedBeforeTheFirstRangedReading() {
        val touches = Touches()
        Panel(touches).run {
            hold(100f, 2_500)
            // Touches the hand level alone shows: enough for the scalar learning, none for the touch model.
            // The process ends at the touch that completes it, before another reading.
            for (touch in 1..10) {
                now += 14_600; runtime.observe(500f, now, sparseReporting = false)
                now += 400; runtime.touch(now)
                if (runtime.isLearnedSignal()) break
            }
            assertNull(runtime.touchLearning())
            assertTrue(runtime.isLearnedSignal())
            runtime.close()
        }
        val restarted = Panel(touches)
        assertFalse("the source has not proved it is ranged", restarted.runtime.isLearnedSignal())
        assertFalse(restarted.runtime.isPresenceReady())
        assertEquals(true, restarted.described)
    }

    @Test fun aPanelThatNeverLearnedIsUnsupportedFromItsFirstHello() {
        val touches = Touches()
        Panel(touches).run {
            assertEquals(false, described)
            hold(37f, 20_000); runtime.touch(now); hold(37f, 20_000)
            assertEquals(false, described)
        }
        assertTrue("its touches were saved", touches.values.isNotEmpty())
        assertEquals(false, Panel(touches).described)
    }

    @Test fun aProfileCalibrationTheSensorDisprovesIsNotLearning() {
        val touches = Touches()
        val binary = ProximityCalibrationEngine.Calibration(mode = ProximityCalibrationEngine.Mode.BINARY, clearRaw = 0f, nearRaw = 1f)
        Panel(touches, baseline = binary).run {
            runtime.observe(0f, now, sparseReporting = false)
            hold(37f, 5_000)
            assertEquals(false, described)
        }
        assertEquals(false, Panel(touches).described)
    }

    @Test fun anOwnerResetWithdrawsTheChannelsNowAndAfterARestart() {
        val touches = Touches()
        Panel(touches, baseline = WAVE_ONLY).run {
            learn(); loseConfidence()
            assertEquals(true, described)
            assertTrue(runtime.resetToProfile())
            assertEquals(false, described)
        }
        assertEquals(false, Panel(touches, baseline = WAVE_ONLY).described)
    }

    @Test fun aFallbackRouteWithNothingLearnedStaysDescribedWithoutAReading() {
        val touches = Touches()
        Panel(touches, tier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR).run {
            learn(); loseConfidence()
            assertEquals(true, described)
            runtime.setAcquisitionTier(ProximityAcquisitionTier.ANDROID_BINARY, address = "android-hal")
            assertFalse(runtime.isLearnedSignal())
            assertNull(runtime.observe(1f, now, sparseReporting = false).near)
            assertEquals(true, described)
        }
        assertEquals(true, Panel(touches, tier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR).described)
        assertEquals("another sensor", false, Panel(touches, source = "android-hal|another").described)
    }

    /** One chip read by the kernel file, the I2C bus or Android; a start uses the first that answers. */
    @Test fun aStartOnAnotherRouteToTheSameSensorStaysDescribed() {
        val root = scratchDirectory("stk-routes").toFile()
        val file = File(root, "psensor_value").apply { writeText("37\n") }
        val devices = File(root, "devices")
        File(devices, "2-0046-1/driver").mkdirs()
        File(devices, "2-0046-1/name").writeText("ps_stk3a5x\n")
        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        fun start(prefs: SharedPreferences, i2c: Boolean) = proximityReporter(sensors, calibrated = false, prefs = prefs,
            proximityModels = { Models() },
            stkRawReader = StkRawProximityReader(file, devices), stkI2cNodePresent = { i2c })
        val prefs = memoryPreferences().apply { edit().putString("presence_mode", "automatic").apply() }
        val first = start(prefs, i2c = true)
        assertEquals("sysfs_st_psensor", JSONObject(first.proximityJson()).getString("acquisition_tier"))
        teach(runtimeOf(first), 1_000L)
        assertTrue(file.delete())
        for ((i2c, tier) in listOf(true to "i2c_stk_ro", false to "android_binary")) {
            val next = start(prefs, i2c)
            assertEquals(tier, JSONObject(next.proximityJson()).getString("acquisition_tier"))
            assertEquals(tier, true, next.learnedProximityState())
            assertEquals("never learned: $tier", false, start(memoryPreferences(), i2c).learnedProximityState())
        }
    }

    /** The bus address is known only after the first read; until then the start-up name stands for the same sensor. */
    @Test fun anI2cSensorStaysDescribedBeforeItsAddressIsRead() {
        val touches = Touches()
        val tier = ProximityAcquisitionTier.I2C_STK_RO
        Panel(touches, tier = tier).run {
            runtime.setAcquisitionTier(tier, address = "0x46")
            learn()
        }
        val restarted = Panel(touches, tier = tier)
        assertEquals(true, restarted.described)
        restarted.runtime.setAcquisitionTier(tier, address = "0x46")
        assertEquals(true, restarted.described)
    }

    /** Manual without a setup runs no learned calibration; the learning is kept, so the channels are too. */
    @Test fun choosingManualKeepsTheChannelsWithoutAReading() {
        val panel = Panel(Touches()).apply { learn() }
        panel.mode = PresenceMode.MANUAL
        assertNull(panel.runtime.observe(37f, panel.now + 250, sparseReporting = false).near)
        assertEquals(true, panel.described)
    }

    /** The timer can apply the mode before any reading does, and it tells the core only through the publication. */
    @Test(timeout = 90_000) fun aTickThatStopsTheCalibrationReportsNoReadingAtOnce() {
        val panel = Panel(Touches()).apply { learn() }
        val rig = rig(
            learnedProximityEligibility = panel.runtime::isLearnedSignal,
            learnedProximityState = panel.runtime::learnedSignalState,
        )
        try {
            val seen = mutableMapOf<String, Observation>()
            rig.core.addStateSink { channel, observation -> seen[channel] = observation }
            rig.start()
            rig.core.publishProximity(true, 80)
            assertEquals(Observation.Known("ON"), seen["proximity"])

            panel.mode = PresenceMode.MANUAL
            val decision = panel.runtime.tick(panel.now + 100)
            rig.core.publishProximity(decision.near, decision.normalizedLevel, decision.reportMask)

            for (channel in CHANNELS) assertEquals(channel, Observation.NoReading(NoReadingReason.WAITING), seen[channel])
        } finally {
            rig.close()
        }
    }

    /** While the entities exist, the owner can still stop sharing them. */
    @Test fun theSharingRowsStayWhileThereIsNoReading() {
        val touches = Touches()
        val lost = Panel(touches).apply { learn(); loseConfidence() }
        for ((panel, offered) in listOf(Panel(Touches()) to false, lost to true)) withFullReadServer { _, fixture ->
            val sensors = PaneldServer::class.java.getDeclaredField("sensors").run { isAccessible = true; get(fixture.server) }
            for ((name, value) in mapOf("proximityAcquisition" to ProximityAcquisition.ANDROID_HAL,
                "proximityRuntime" to panel.runtime, "proximityPrepared" to true)) {
                SensorReporter::class.java.getDeclaredField(name).apply { isAccessible = true }.set(sensors, value)
            }
            testApplication {
                application { fixture.mount(this) }
                val rows = JSONArray(client.get("/api/v1/config/schema").bodyAsText())
                    .let { all -> (0 until all.length()).map(all::getJSONObject) }.associateBy { it.getString("key") }
                for (channel in CHANNELS) assertEquals(channel, offered, rows.getValue(channel).getBoolean("available"))
            }
        }
    }

    private companion object {
        fun runtimeOf(reporter: SensorReporter) = SensorReporter::class.java.getDeclaredField("proximityRuntime")
            .run { isAccessible = true; get(reporter) as ProximityCalibrationRuntime }

        /** Replays a capture that teaches [runtime], and returns when it ends. */
        fun teach(runtime: ProximityCalibrationRuntime, start: Long): Long {
            var now = start
            for ((at, raw) in ProximityTouchReplay.load("office-taps.csv").events()) {
                now = start + at
                if (raw == null) runtime.touch(now) else runtime.observe(raw, now, sparseReporting = false)
            }
            assertTrue("the capture teaches the panel", runtime.isLearnedSignal())
            return now
        }

        val CHANNELS = listOf("proximity", "proximity_level")
        val WAVE_ONLY = ProximityCalibrationEngine.Calibration(
            version = 2, mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = 37f, nearRaw = 600f, presenceSupported = false,
            wave = ProximityCalibrationEngine.WaveCalibration(clearRaw = 37f, nearRaw = 600f),
        )
    }
}
