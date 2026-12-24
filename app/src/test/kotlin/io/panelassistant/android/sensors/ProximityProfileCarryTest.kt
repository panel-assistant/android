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
 * A calibration and touch learning saved for one sensor under another profile id are used by the profile the
 * panel runs now, in place, and never over something saved under it; SensorReporterProfileChangeTest drives the
 * same through the reporter on a real profile switch. Also: why a session the panel ended stopped.
 */
class ProximityProfileCarryTest {
    @Test fun theNewestCalibrationOfThisSensorIsUsedWhicheverProfileSavedIt() {
        for ((old, new, used) in listOf(Triple(2L, 1L, OLD), Triple(1L, 2L, NEW), Triple(1L, 1L, NEW))) {
            val models = Models(row(OLD, SOURCE, FIRST, at = old), row(NEW, SOURCE, OPPOSITE, at = new))
            val runtime = runtime(models)
            assertEquals("user", runtime.status().getString("calibrationSource"))
            assertEquals("$old/$new", if (used == OLD) "near_is_lower" else "near_is_higher", runtime.status().getString("polarity"))
            assertTrue(runtime.resetToProfile())
            assertEquals("$old/$new: the row in use is cleared last", key(used, SOURCE), models.cleared.last())
            assertEquals(0, models.inserts)
        }
    }

    /** A same-panel restore during setup brings an older row under the new profile's key; the save still wins. */
    @Test fun aSetupSavedAfterARestoreDuringItIsTheCalibrationAfterARestart() {
        val other = row(OLD, "android-hal|another-sensor", FIRST, at = 800L)
        val models = Models(row(OLD, SOURCE, OPPOSITE, at = 500L), other).apply { keep = 2 }
        val panel = Wizard(models)
        assertEquals("near_is_higher", panel.status().getString("polarity"))
        panel.toReview(clear = 100f, near = 50f)
        models.rows[key(NEW, SOURCE)] = row(NEW, SOURCE, OPPOSITE, at = 1_000L)
        assertFalse("no reload while setup runs", panel.runtime.reloadStored())
        assertTrue(panel.runtime.localAction("save"))
        assertEquals("near_is_lower", panel.status().getString("polarity"))
        assertEquals("the restored duplicate does not push the other sensor out", setOf(key(OLD, SOURCE), other.fingerprint), models.rows.keys)
        panel.runtime.close()
        assertEquals("near_is_lower", Wizard(models).status().getString("polarity"))
    }

    /** If the restored duplicate cannot be removed, the save fails whole: no other sensor's row is pushed out. */
    @Test fun aSaveThatCannotRemoveTheRestoredDuplicateStoresNothing() {
        val other = row(OLD, "android-hal|another-sensor", FIRST, at = 800L)
        val models = Models(row(OLD, SOURCE, OPPOSITE, at = 500L), other).apply { keep = 2 }
        val panel = Wizard(models)
        panel.toReview(clear = 100f, near = 50f)
        models.rows[key(NEW, SOURCE)] = row(NEW, SOURCE, OPPOSITE, at = 1_000L)
        models.failClearOf = key(NEW, SOURCE)
        panel.runtime.localAction("save")
        assertFalse("not reported saved", panel.status().optString("stage") == "saved")
        assertEquals(setOf(key(OLD, SOURCE), key(NEW, SOURCE), other.fingerprint), models.rows.keys)
        assertEquals("nothing written", row(OLD, SOURCE, OPPOSITE, at = 500L), models.rows[key(OLD, SOURCE)])
    }

    @Test fun anotherSensorsCalibrationIsNeverUsed() {
        val models = Models(row(OLD, "android-hal|another-sensor", FIRST))
        val runtime = runtime(models)
        assertEquals("profile", runtime.status().getString("calibrationSource"))
        assertEquals(0, models.inserts)
    }

    @Test fun theNewestOfSeveralOldProfilesIsUsedWhereItIsAndNothingIsCopied() {
        val models = Models(row(OLD, SOURCE, FIRST, at = 1L), row("third", SOURCE, SECOND, at = 2L))
        val runtime = runtime(models, former = listOf(OLD, "third", NEW))
        assertEquals("user", runtime.status().getString("calibrationSource"))
        assertEquals(setOf(key(OLD, SOURCE), key("third", SOURCE)), models.rows.keys)
        assertEquals(0, models.inserts)
        assertTrue(runtime.resetToProfile())
        assertEquals("the row in use is the newest, cleared last", key("third", SOURCE), models.cleared.last())
    }

    @Test fun aResetThatFailsPartWayLeavesTheCalibrationInUseStored() {
        // The calibration in use is under OLD; clearing another key fails before it is reached.
        val models = Models(row(OLD, SOURCE, FIRST)).apply { failClearOf = key("unrelated", SOURCE) }
        val runtime = runtime(models)
        assertFalse(runtime.resetToProfile())
        assertEquals("user", runtime.status().getString("calibrationSource"))
        models.failClearOf = null
        assertEquals("a restart reads the same calibration", "user", runtime(models).status().getString("calibrationSource"))
        assertTrue(key(OLD, SOURCE) in models.rows)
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

    @Test fun restoringProfileDefaultsIsNotUndoneByReadingTheOldCalibrationAgain() {
        val models = Models(row(OLD, SOURCE, FIRST))
        val runtime = runtime(models)
        assertEquals("user", runtime.status().getString("calibrationSource"))
        assertTrue(runtime.resetToProfile())
        runtime.close()
        assertEquals(emptySet<String>(), models.rows.keys)
        assertEquals("profile", runtime(models).status().getString("calibrationSource"))
    }

    @Test fun touchLearningUnderTheOldProfileIsUsedInPlaceAndKeepsLearningThere() {
        val touches = learnedUnder(OLD)
        val learned = touches.values.getValue(ProximityCalibrationRuntime.touchKey(OLD, SOURCE))
        val writes = touches.writes
        val switched = runtime(Models(), touches = touches, mode = PresenceMode.AUTOMATIC)
        assertTrue(switched.isLearnedSignal())
        assertEquals("nothing copied", writes, touches.writes)
        assertNull(touches.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)])
        switched.replay(offset = 400_000)
        assertTrue("learning went on saving", touches.writes > writes)
        assertNull("to the key it was read from", touches.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)])
        assertFalse(learned == touches.values.getValue(ProximityCalibrationRuntime.touchKey(OLD, SOURCE)))
    }

    @Test fun anUnreadableStateIsSkippedAndOneLearnedUnderTheNewProfileWins() {
        val touches = learnedUnder(OLD)
        touches.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)] = "not a saved state"
        assertTrue("an unreadable own state does not hide the old one",
            runtime(Models(), touches = touches, mode = PresenceMode.AUTOMATIC).isLearnedSignal())
        touches.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)] = """{"version":99,"records":[]}"""
        assertTrue("nor does one in a format this app does not read",
            runtime(Models(), touches = touches, mode = PresenceMode.AUTOMATIC).isLearnedSignal())
        touches.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)] = """{"version":${ProximityTouchLearner.STATE_VERSION},"records":{}}"""
        assertTrue("nor does one in this format whose records the learner cannot take",
            runtime(Models(), touches = touches, mode = PresenceMode.AUTOMATIC).isLearnedSignal())

        touches.values[ProximityCalibrationRuntime.touchKey(NEW, SOURCE)] = """{"version":${ProximityTouchLearner.STATE_VERSION},"records":[]}"""
        assertFalse("a state saved under the new profile is the one used",
            runtime(Models(), touches = touches, mode = PresenceMode.AUTOMATIC).isLearnedSignal())

        val other = learnedUnder(OLD, source = "android-hal|another-sensor")
        assertFalse(runtime(Models(), touches = other, mode = PresenceMode.AUTOMATIC).isLearnedSignal())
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
        assertEquals("no_reading", noReading.status().getString("endCode"))

        val pressed = runtime(Models(), elapsed = { now })
        assertTrue(pressed.start())
        assertTrue(pressed.cancel(pressed.status().getString("sessionId")))
        assertEquals("cancelled", pressed.status().getString("stage"))
        assertEquals("", pressed.status().getString("endReason"))
        assertEquals("", pressed.status().getString("endCode"))

        val lost = runtime(Models(), elapsed = { now })
        assertTrue(lost.start())
        lost.visible()
        lost.observe(100f, now, true, live = false, calibrationLive = true)
        lost.observe(Float.NaN, now + 1, true)
        val status = lost.status()
        assertEquals("failed", status.getString("stage"))
        assertEquals("Invalid sensor reading. Your previous calibration is unchanged.", status.getString("endReason"))
        assertEquals("failed", status.getString("endCode"))
        // A source loss after the session ended changes the panel's own message, not why the session ended.
        lost.sourceUnavailable(now + 2)
        assertEquals(status.getString("endReason"), lost.status().getString("endReason"))

        val idle = runtime(Models(), elapsed = { now }).status()
        assertEquals("", idle.getString("endReason"))
    }

    @Test fun aSessionPastItsDeadlineEndsAsTimedOutWithItsReasonWhateverEndsIt() {
        var now = 1_000L
        val runtime = runtime(Models(), elapsed = { now })
        assertTrue(runtime.start())
        val id = runtime.status().getString("sessionId")
        // Kept alive with no reading and no tick, so the deadline is first seen by a source-loss callback.
        repeat((ProximityCalibrationRuntime.SESSION_TIMEOUT_MS / 1_000).toInt()) { now += 1_000; runtime.heartbeat(id); runtime.visible() }
        runtime.sourceUnavailable(now)
        val status = runtime.status()
        assertEquals("timed_out", status.getString("stage"))
        assertEquals(ProximityCalibrationEngine.TIMED_OUT_MESSAGE, status.getString("endReason"))
        assertEquals("timed_out", status.getString("endCode"))
    }

    private fun runtime(
        models: Models,
        former: List<String> = listOf(OLD, NEW, "unrelated"),
        touches: ProximityTouchStore = ProximityTouchStore.NONE,
        elapsed: () -> Long = { 1_000L },
        mode: PresenceMode = PresenceMode.MANUAL,
        profile: String = NEW,
        source: String = SOURCE,
    ) = ProximityCalibrationRuntime(
        // Touch learning is read with no profile calibration, so a learned signal can only come from touches.
        source, profile, BASELINE.takeIf { mode == PresenceMode.MANUAL }, models, elapsed = elapsed, wall = { 1_800_000_000_000L },
        presenceMode = { mode }, touchStore = touches, formerProfileIds = former,
    )

    /** Real touches and readings, learned under [profile] the way the reporter feeds them. */
    private fun learnedUnder(profile: String, source: String = SOURCE): Touches = Touches().also { touches ->
        val runtime = runtime(Models(), touches = touches, mode = PresenceMode.AUTOMATIC, profile = profile, source = source)
        runtime.replay(offset = 1_000)
        assertTrue(runtime.isLearnedSignal())
        assertTrue(ProximityCalibrationRuntime.touchKey(profile, source) in touches.values)
    }

    private fun ProximityCalibrationRuntime.replay(offset: Long) {
        for ((at, raw) in ProximityTouchReplay.load("office-taps.csv").events()) {
            if (raw == null) touch(offset + at) else observe(raw, offset + at, sparseReporting = false)
        }
    }

    private fun ProximityCalibrationRuntime.status() = JSONObject(json())

    /** The on-panel setup driven as the panel's Activity and browser drive it (ProximityCalibrationRuntimeTest's fixture). */
    private inner class Wizard(models: Models) {
        var now = 1_000L
        private var session = ""
        val runtime = ProximityCalibrationRuntime(SOURCE, NEW, BASELINE, models, elapsed = { now }, wall = { 1_800_000_000_000L + now },
            formerProfileIds = listOf(OLD, NEW))
        fun status() = runtime.status()
        private fun stage() = status().getString("stage")
        private fun advance(delta: Long, raw: Float? = null) {
            now += delta
            if (session.isNotEmpty()) { runtime.heartbeat(session); runtime.visible() }
            if (raw == null) runtime.tick(now, true) else runtime.observe(raw, now, true)
        }
        private fun capture(raw: Float) {
            advance(ProximityCalibrationEngine.COUNTDOWN_MS, raw)
            repeat((ProximityCalibrationEngine.CAPTURE_HOLD_MS / 250).toInt()) { advance(250, raw) }
        }
        fun toReview(clear: Float, near: Float) {
            assertTrue(runtime.start())
            session = status().getString("sessionId")
            assertTrue(runtime.visible())
            runtime.observe(clear, now, true, live = false, calibrationLive = true)
            assertTrue(runtime.localAction("begin"))
            capture(clear); assertEquals("near", stage())
            capture(near); assertEquals("return_clear", stage())
            capture(clear); assertEquals("wave_baseline", stage())
            capture(near); assertEquals("wave_capture", stage())
            advance(ProximityCalibrationEngine.WAVE_PHASE_TIMEOUT_MS)
            assertEquals("review", stage())
            advance(1)
        }
    }

    /** The calibration table for a JVM without SQLite: rows by key, insert-if-absent never replaces. */
    private class Models(vararg seeded: EntityCatalogStore.ProximityModelRow) : ProximityModelStore {
        val rows = linkedMapOf<String, EntityCatalogStore.ProximityModelRow>().apply { seeded.forEach { put(it.fingerprint, it) } }
        val cleared = mutableListOf<String>()
        var inserts = 0
        var failClearOf: String? = null
        /** When set, a write keeps only this many newest rows, as the SQLite table does. */
        var keep: Int? = null
        override fun readProximityModel(fingerprint: String) = rows[fingerprint]
        override fun writeProximityBatch(model: EntityCatalogStore.ProximityModelRow, rollups: List<EntityCatalogStore.ProximityRollupRow>,
            episodes: List<EntityCatalogStore.ProximityEpisodeRow>, now: Long) {
            rows[model.fingerprint] = model
            keep?.let { n -> rows.values.sortedByDescending { it.updatedAt }.drop(n).forEach { rows.remove(it.fingerprint) } }
        }
        override fun clearProximityLearning(fingerprint: String) {
            check(fingerprint != failClearOf) { "database locked" }
            rows.remove(fingerprint); cleared += fingerprint
        }
        override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow): Boolean =
            if (model.fingerprint in rows) false else { rows[model.fingerprint] = model; inserts++; true }
        /** One transaction, as SQLite runs it: a failed removal stores nothing. */
        override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) {
            check(failClearOf !in replacing) { "database locked" }
            replacing.forEach { rows.remove(it) }
            writeProximityBatch(model, emptyList(), emptyList(), now)
        }
        override fun close() = Unit
    }

    private class Touches : ProximityTouchStore {
        val values = mutableMapOf<String, String>()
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
        val OPPOSITE = Calibration(mode = Mode.RANGED, clearRaw = 60f, nearRaw = 120f)

        fun key(profile: String, source: String) = ProximityCalibrationRuntime.calibrationKey(profile, source)
        fun row(profile: String, source: String, value: Calibration, at: Long = 1L) = EntityCatalogStore.ProximityModelRow(
            key(profile, source), ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(value), true, at,
        )
    }
}
