package io.panelassistant.android.sensors

import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Calibration
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Companion.CAPTURE_HOLD_MS
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Companion.COUNTDOWN_MS
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Mode
import io.panelassistant.android.sensors.ProximityCalibrationEngine.WaveCalibration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedWaveAfterSaveTest {
    @Test fun theWaveVerifiedThreeTimesInSetupStillWakesAfterSave() {
        val models = SensorReporterProfileChangeTest.MemoryModels()
        var now = 1_000L
        fun open() = ProximityCalibrationRuntime(
            sourceIdentity = StkRawProximityReader.SOURCE_IDENTITY,
            profileId = "nspanel-pro",
            profileBaseline = null,
            store = models,
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            driftMargin = proximityDriftMargin(ProximityAcquisition.STK_RAW),
            acquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
            waveIsScreenWake = { true },
        )
        val clear = 100f
        val standing = 800f
        val example = 2_800f
        val verified = 1_500f
        val setup = open()
        try {
            assertTrue(setup.start())
            val id = JSONObject(setup.json()).getString("sessionId")
            fun advance(ms: Long, raw: Float? = null) {
                now += ms
                setup.heartbeat(id)
                setup.visible()
                if (raw == null) setup.tick(now) else setup.observe(raw, now, false)
            }
            fun capture(raw: Float) {
                advance(COUNTDOWN_MS, raw)
                repeat((CAPTURE_HOLD_MS / 250).toInt()) { advance(250, raw) }
            }
            advance(0, clear)
            assertTrue(setup.localAction("begin"))
            capture(clear)
            capture(standing)
            capture(clear)
            capture(standing)
            advance(COUNTDOWN_MS, example)
            advance(400, standing)
            advance(COUNTDOWN_MS, standing)
            advance(200)
            repeat(3) {
                advance(800, verified)
                advance(400, standing)
                advance(150)
            }
            val status = JSONObject(setup.json())
            assertEquals("review", status.getString("stage"))
            assertEquals(3, status.getInt("acceptedGestures"))
            assertTrue(status.getBoolean("waveSupported"))
            assertTrue(setup.localAction("save"))
            assertEquals("saved", JSONObject(setup.json()).getString("stage"))
        } finally {
            setup.close()
        }

        val restarting = open()
        try {
            // The first sensor value on a dark panel can be a hand already present, before any clear.
            restarting.observe(example, now, false, live = false, calibrationLive = true)
            assertFalse("a startup reading cannot admit a wake", restarting.isWaveReady())
        } finally {
            restarting.close()
        }

        fun delivered(peak: Float): Boolean {
            val panel = open()
            try {
                fun observe(ms: Long, raw: Float): Boolean {
                    now += ms
                    return panel.observe(raw, now, false).deliberateGesture
                }
                assertFalse(observe(250, clear))
                assertFalse(observe(250, clear + 1))
                assertFalse(observe(250, standing))
                now += 800
                assertFalse(panel.tick(now).deliberateGesture)
                assertTrue(panel.isWaveReady())
                val entry = observe(100, peak)
                now += 250
                val held = panel.tick(now).deliberateGesture
                val release = observe(150, standing)
                return entry || held || release
            } finally {
                panel.close()
            }
        }
        assertTrue("original demonstration", delivered(example))
        assertTrue("the same smaller wave accepted by setup", delivered(verified))

        // A hand that comes to rest exactly where setup counts a wave as over leaves the panel ready for the next one.
        val row = models.rows.values.single()
        val wave = requireNotNull(requireNotNull(ProximityCalibrationRuntime.decode(row.snapshotJson)).wave)
        val rest = wave.clearRaw + wave.clearExit * (wave.nearRaw - wave.clearRaw)
        val panel = open()
        try {
            fun hold(ms: Long, raw: Float): Boolean {
                var woke = false
                repeat((ms / 100).toInt()) { now += 100; woke = panel.observe(raw, now, false).deliberateGesture || woke }
                return woke
            }
            assertFalse(hold(1_500, standing))
            assertTrue("first wave", hold(400, example))
            assertFalse(hold(3_000, rest))
            assertTrue("next wave after resting at $rest", hold(400, example))
        } finally {
            panel.close()
        }
    }

    @Test fun aSavedWaveEndsWhenTheHandLeavesAnEmptyRoomBeyondTheSensorsRange() {
        var now = 1_000L
        val models = SensorReporterProfileChangeTest.MemoryModels()
        val key = ProximityCalibrationRuntime.calibrationKey("generic", "tof-test")
        // The room reads 2.5 m, past the 2 m this sensor measures, so the wave's saved end is no distance at all.
        models.rows[key] = EntityCatalogStore.ProximityModelRow(
            key, ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(Calibration(
                mode = Mode.RANGED, clearRaw = 2_500f, nearRaw = 200f, presenceSupported = false,
                wave = WaveCalibration(clearRaw = 2_500f, nearRaw = 200f, clearExit = .20f),
            )), true, now,
        )
        val panel = ProximityCalibrationRuntime(
            "tof-test", "generic", null, models, elapsed = { now }, wall = { now },
            driftMargin = proximityDriftMargin(ProximityAcquisition.VI530X),
            acquisitionTier = ProximityAcquisitionTier.TOF_VI530X, waveIsScreenWake = { true },
        )
        fun hold(ms: Long, raw: Float): Boolean {
            var woke = false
            repeat((ms / 100).toInt()) { now += 100; woke = panel.observe(raw, now, false).deliberateGesture || woke }
            return woke
        }
        try {
            assertFalse(hold(1_500, 2_500f))
            assertTrue("first wave", hold(400, 200f))
            assertFalse(hold(3_000, 2_500f))
            assertTrue("second wave", hold(400, 200f))
        } finally {
            panel.close()
        }
    }
}
