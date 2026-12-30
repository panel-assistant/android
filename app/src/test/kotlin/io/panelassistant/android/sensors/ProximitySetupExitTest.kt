package io.panelassistant.android.sensors

import io.panelassistant.android.PresenceMode
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Calibration
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Mode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What changed on the panel while setup held it runs once setup ends without a save. */
class ProximitySetupExitTest {
    @Test fun aCalibrationRestoredDuringSetupRunsWhenSetupEndsAndTheReasonItEndedStays() {
        var now = 1_000L
        val models = SensorReporterProfileChangeTest.MemoryModels()
        val runtime = ProximityCalibrationRuntime(SOURCE, PROFILE, null, models, elapsed = { now }, wall = { now })
        runtime.observe(100f, now, true)
        assertTrue(runtime.start())
        val key = ProximityCalibrationRuntime.calibrationKey(PROFILE, SOURCE)
        models.rows[key] = EntityCatalogStore.ProximityModelRow(
            key, ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(Calibration(mode = Mode.RANGED, clearRaw = 100f, nearRaw = 50f)), true, now,
        )
        runtime.reloadStored()
        now += 100
        runtime.tick(now)
        assertTrue("setup is not interrupted", runtime.active())
        assertTrue(runtime.cancel(message = ProximityCalibrationRuntime.BROWSER_LOST_MESSAGE))
        now += 100
        runtime.tick(now)
        val status = JSONObject(runtime.json())
        assertEquals("user", status.getString("calibrationSource"))
        assertEquals("near_is_lower", status.getString("polarity"))
        assertEquals("browser_lost", status.getString("endCode"))
        runtime.close()
    }

    @Test fun aPresenceModeChosenDuringSetupRunsWhenSetupEnds() {
        var mode = PresenceMode.MANUAL
        val runtime = ProximityCalibrationRuntime(
            SOURCE, PROFILE, null, SensorReporterProfileChangeTest.MemoryModels(),
            elapsed = { 0L }, wall = { 0L }, presenceMode = { mode },
        )
        for ((at, raw) in ProximityTouchReplay.load("office-taps.csv").events()) {
            if (raw == null) runtime.touch(1_000 + at) else runtime.observe(raw, 1_000 + at, sparseReporting = false)
        }
        assertFalse("Manual runs nothing learned", runtime.isLearnedSignal())
        assertTrue(runtime.start())
        mode = PresenceMode.AUTOMATIC
        runtime.tick()
        assertTrue("setup is not interrupted", runtime.active())
        assertTrue(runtime.cancel())
        runtime.tick()
        assertEquals("Automatic runs what touches taught", "touch", JSONObject(runtime.json()).getString("calibrationSource"))
        runtime.close()
    }

    private companion object {
        const val SOURCE = "android-hal|setup-exit"
        const val PROFILE = "generic"
    }
}
