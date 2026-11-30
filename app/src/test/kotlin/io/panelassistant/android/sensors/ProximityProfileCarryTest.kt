package io.panelassistant.android.sensors

import io.panelassistant.android.PresenceMode
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Calibration
import io.panelassistant.android.sensors.ProximityCalibrationEngine.Mode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A calibration and touch learning saved for one sensor under another profile id are carried to the profile
 * the panel runs now, once, and never over something saved under it; SensorReporterProfileChangeTest drives
 * the same through the reporter on a real profile switch. Also: why a session the panel ended stopped.
 */
class ProximityProfileCarryTest {
    @Test fun aCalibrationSavedUnderTheNewProfileIsNeverReplacedByTheOldOne() {
        val models = Models(row(OLD, SOURCE, FIRST, at = 2L), row(NEW, SOURCE, SECOND, at = 1L))
        val runtime = runtime(models)
        assertEquals("user", runtime.status().getString("calibrationSource"))
        assertEquals(SECOND.clearRaw, ProximityCalibrationRuntime.decode(models.rows.getValue(key(NEW, SOURCE)).snapshotJson)!!.clearRaw)
        assertEquals(0, models.inserts)
    }

    @Test fun anotherSensorsCalibrationIsNeverCarried() {
        val models = Models(row(OLD, "android-hal|another-sensor", FIRST))
        val runtime = runtime(models)
        assertEquals("profile", runtime.status().getString("calibrationSource"))
        assertEquals(0, models.inserts)
    }

    @Test fun theNewestOfSeveralOldProfilesIsCarried() {
        val models = Models(row(OLD, SOURCE, FIRST, at = 1L), row("third", SOURCE, SECOND, at = 2L))
        runtime(models, former = listOf(OLD, "third", NEW))
        assertEquals(SECOND, ProximityCalibrationRuntime.decode(models.rows.getValue(key(NEW, SOURCE)).snapshotJson))
    }

    @Test fun aBackupFromBeforeTheSwitchIsUsedOnReload() {
        val models = Models()
        val runtime = runtime(models)
        assertEquals("profile", runtime.status().getString("calibrationSource"))
        models.rows[key(OLD, SOURCE)] = row(OLD, SOURCE, FIRST)
        assertTrue(runtime.reloadStored())
        assertEquals("user", runtime.status().getString("calibrationSource"))
        assertFalse("the same row again changes nothing", runtime.reloadStored())
    }

    @Test fun restoringProfileDefaultsIsNotUndoneByCarryingTheOldCalibrationBack() {
        val models = Models(row(OLD, SOURCE, FIRST))
        val runtime = runtime(models)
        assertEquals("user", runtime.status().getString("calibrationSource"))
        assertTrue(runtime.resetToProfile())
        runtime.close()
        assertEquals(emptySet<String>(), models.rows.keys)
        assertEquals("profile", runtime(models).status().getString("calibrationSource"))
    }

    @Test fun touchLearningIsCarriedOnceAndNeverOverAStateLearnedUnderTheNewProfile() {
        val touches = Touches(mapOf(ProximityCalibrationRuntime.touchKey(OLD, SOURCE) to LEARNED))
        runtime(Models(), touches = touches)
        assertEquals(LEARNED, touches.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)])
        assertEquals(1, touches.writes)
        runtime(Models(), touches = touches)
        assertEquals("a second start finds it under its own key", 1, touches.writes)

        val own = Touches(mapOf(ProximityCalibrationRuntime.touchKey(OLD, SOURCE) to LEARNED,
            ProximityCalibrationRuntime.touchKey(NEW, SOURCE) to OWN))
        runtime(Models(), touches = own)
        assertEquals(OWN, own.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)])
        assertEquals(0, own.writes)

        val other = Touches(mapOf(ProximityCalibrationRuntime.touchKey(OLD, "android-hal|another-sensor") to LEARNED))
        runtime(Models(), touches = other)
        assertNull(other.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)])
    }

    @Test fun aSessionThePanelEndedSaysWhyAndAnOwnersCancelDoesNot() {
        var now = 1_000L
        val noReading = runtime(Models(), elapsed = { now })
        assertTrue(noReading.start())
        val id = noReading.status().getString("sessionId")
        repeat((ProximityCalibrationRuntime.NO_READING_TIMEOUT_MS / 1_000).toInt()) {
            now += 1_000
            noReading.heartbeat(id); noReading.visible(); noReading.tick(now, true)
        }
        assertEquals("cancelled", noReading.status().getString("stage"))
        assertEquals(ProximityCalibrationRuntime.NO_READING_MESSAGE, noReading.status().getString("endReason"))

        val pressed = runtime(Models(), elapsed = { now })
        assertTrue(pressed.start())
        assertTrue(pressed.cancel(pressed.status().getString("sessionId")))
        assertEquals("cancelled", pressed.status().getString("stage"))
        assertEquals("", pressed.status().getString("endReason"))

        val lost = runtime(Models(), elapsed = { now })
        assertTrue(lost.start())
        lost.visible()
        lost.observe(100f, now, true, live = false, calibrationLive = true)
        lost.observe(Float.NaN, now + 1, true)
        val status = lost.status()
        assertEquals("failed", status.getString("stage"))
        assertTrue(status.toString(), status.getString("endReason").isNotBlank())
        assertEquals(status.getString("message"), status.getString("endReason"))

        val idle = runtime(Models(), elapsed = { now }).status()
        assertEquals("", idle.getString("endReason"))
    }

    private fun runtime(
        models: Models,
        former: List<String> = listOf(OLD, NEW, "unrelated"),
        touches: ProximityTouchStore = ProximityTouchStore.NONE,
        elapsed: () -> Long = { 1_000L },
    ) = ProximityCalibrationRuntime(
        SOURCE, NEW, BASELINE, models, elapsed = elapsed, wall = { 1_800_000_000_000L },
        presenceMode = { PresenceMode.MANUAL }, touchStore = touches, formerProfileIds = former,
    )

    private fun ProximityCalibrationRuntime.status() = JSONObject(json())

    private class Models(vararg seeded: EntityCatalogStore.ProximityModelRow) : ProximityModelStore {
        val rows = linkedMapOf<String, EntityCatalogStore.ProximityModelRow>().apply { seeded.forEach { put(it.fingerprint, it) } }
        var inserts = 0
        override fun readProximityModel(fingerprint: String) = rows[fingerprint]
        override fun writeProximityBatch(model: EntityCatalogStore.ProximityModelRow, rollups: List<EntityCatalogStore.ProximityRollupRow>,
            episodes: List<EntityCatalogStore.ProximityEpisodeRow>, now: Long) { rows[model.fingerprint] = model }
        override fun clearProximityLearning(fingerprint: String) { rows.remove(fingerprint) }
        override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow): Boolean =
            if (model.fingerprint in rows) false else { rows[model.fingerprint] = model; inserts++; true }
        override fun close() = Unit
    }

    private class Touches(seeded: Map<String, String>) : ProximityTouchStore {
        val values = seeded.toMutableMap()
        var writes = 0
        override fun read(key: String) = values[key]
        override fun write(key: String, json: String) { values[key] = json; writes++ }
    }

    private companion object {
        const val SOURCE = "android-hal|Sensortek|stk3a"
        const val OLD = "nspanel-pro"
        const val NEW = "nspanel-pro-gen2"
        val BASELINE = Calibration(mode = Mode.RANGED, clearRaw = 100f, nearRaw = 50f)
        val FIRST = Calibration(mode = Mode.RANGED, clearRaw = 120f, nearRaw = 60f)
        val SECOND = Calibration(mode = Mode.RANGED, clearRaw = 140f, nearRaw = 70f)
        // A learner's saved state as ProximityTouchLearner.toJson writes it; its content is not read here.
        const val LEARNED = "{\"learned\":1}"
        const val OWN = "{\"learned\":2}"

        fun key(profile: String, source: String) = ProximityCalibrationRuntime.calibrationKey(profile, source)
        fun row(profile: String, source: String, value: Calibration, at: Long = 1L) = EntityCatalogStore.ProximityModelRow(
            key(profile, source), ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(value), true, at,
        )
    }
}
