package io.panelassistant.android.sensors

import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Calibration
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Mode
import io.panelassistant.android.sensors.ProximityCalibrationEngine.WaveCalibration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CountsHalActionTest {
    @Test fun cleanCountWaveEmitsTheAssignedNonWakeGesture() {
        val distance = Calibration(mode = Mode.RANGED, clearRaw = 8f, nearRaw = 6f,
            wave = WaveCalibration(clearRaw = 6f, nearRaw = 3f))
        assertTrue("distance control", emits(distance, wake = false))
        assertTrue("same count calibration with Wake selected", emits(COUNTS, wake = true))
        assertTrue("count wave after the non-wake touch guard", emits(COUNTS, wake = false))
    }

    @Test fun oneNoisyCountNeverWakesTheScreen() {
        var now = 1_000L
        val panel = open(COUNTS, wake = true) { now }
        try {
            panel.observe(35f, now, true)
            now += 1_000
            panel.tick(now)
            now += 500
            assertFalse(panel.observe(500f, now, true).deliberateGesture)
            now += 100
            assertFalse(panel.observe(35f, now, true).deliberateGesture)
            now += 1_000
            assertFalse(panel.tick(now).deliberateGesture)
        } finally {
            panel.close()
        }
    }

    private fun open(model: Calibration, wake: Boolean, clock: () -> Long): ProximityCalibrationRuntime {
        val models = SensorReporterProfileChangeTest.MemoryModels()
        val source = "android-hal-test"
        val key = ProximityCalibrationRuntime.calibrationKey("generic", source)
        models.rows[key] = EntityCatalogStore.ProximityModelRow(
            key, ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(model), true, 1_000L,
        )
        val hal = ProximityAcquisition.ANDROID_HAL
        return ProximityCalibrationRuntime(
            source, "generic", null, models,
            elapsed = clock, wall = clock,
            acquisitionTier = ProximityAcquisitionTier.ANDROID_BINARY,
            halMaximumRange = 9f,
            driftMargin = proximityDriftMargin(hal),
            driftDeclaredRange = proximityDriftDeclaredRange(hal, 9f),
            keepStoredInsideDriftBand = proximityKeepsStoredInsideDriftBand(hal),
            waveIsScreenWake = { wake },
        )
    }

    private fun emits(model: Calibration, wake: Boolean): Boolean {
        var now = 1_000L
        val panel = open(model, wake) { now }
        try {
            val wave = requireNotNull(model.wave)
            assertFalse(panel.observe(model.clearRaw, now, true).deliberateGesture)
            val status = JSONObject(panel.json())
            assertEquals("android_scalar", status.getString("acquisition_tier"))
            assertEquals("user", status.getString("calibrationSource"))
            assertTrue(status.getBoolean("waveSupported"))
            now += 1_000
            assertFalse(panel.tick(now).deliberateGesture)
            assertTrue(panel.isWaveReady())
            now += 500
            val entry = panel.observe(wave.nearRaw, now, true).deliberateGesture
            now += 250
            val held = panel.tick(now).deliberateGesture
            now += 50
            val release = panel.observe(model.clearRaw, now, true).deliberateGesture
            if (!wake) assertFalse("before touch guard", entry || held || release)
            now += 400
            val afterGuard = panel.tick(now).deliberateGesture
            return entry || held || release || afterGuard
        } finally {
            panel.close()
        }
    }

    private companion object {
        val COUNTS = Calibration(mode = Mode.RANGED, clearRaw = 35f, nearRaw = 60f,
            wave = WaveCalibration(clearRaw = 60f, nearRaw = 485f))
    }
}
