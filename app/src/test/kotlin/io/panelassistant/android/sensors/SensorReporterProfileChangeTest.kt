package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.Handler
import android.os.SystemClock
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A Sonoff NSPanel Pro Gen2 ran the first-generation `nspanel-pro` profile until 1.0.5 added its own
 * (`device equals px30_android11`). The update changes only the profile: the panel, its proximity and
 * light sensors and its app data are the same. Each case drives the service-owned reporter on one
 * panel's storage, first under the profile the old catalogue resolved, then under the one the new
 * catalogue resolves, and asks what the owner sees afterwards.
 */
class SensorReporterProfileChangeTest {
    private val reporters = mutableListOf<SensorReporter>()
    private val touchListeners = mutableListOf<() -> Unit>()

    @Before fun beginTimeline() = SystemClock.beginSensorTest()
    @After fun closeTimeline() {
        try { reporters.forEach { it.stop().get() } } finally { SystemClock.endSensorTest() }
    }

    @Test fun theUpdateMovesAGen2PanelFromTheFirstGenerationProfileToItsOwn() {
        assertEquals("nspanel-pro", before.id)
        assertEquals("nspanel-pro-gen2", after.id)
    }

    @Test fun freshGen2BinaryHalUsesInvertedProfilePolarity() {
        val panel = Panel()
        val running = panel.reporter(after)
        running.hold(0f, 1_000)
        assertTrue("binary HAL should be ready from Gen 2 profile baseline", running.reporter.proximityPresenceReady())
        assertFalse("0.0 must classify as clear on Gen 2 inverted binary HAL", running.reporter.proximityPresenceNear())
        running.hold(1f, 1_000)
        assertTrue("1.0 must classify as near on Gen 2 inverted binary HAL", running.reporter.proximityPresenceNear())
    }

    @Test fun freshGen2ScalarHalDropsBinaryBaselineAndAllowsCalibration() {
        val panel = Panel()
        val running = panel.reporter(after)
        running.deliver(CLEAR)
        val status = running.json()
        assertEquals("none", status.getString("calibrationSource"))
        assertFalse("scalar HAL must not be rejected by the binary profile default: $status", status.getString("stage") == "failed")
        running.setUp()
        assertEquals("user", running.json().getString("calibrationSource"))
        running.hold(CLEAR, 6_000)
        assertTrue(running.reporter.proximityPresenceReady())
        assertFalse(running.reporter.proximityPresenceNear())
        running.hold(NEAR, 6_000)
        assertTrue(running.reporter.proximityPresenceNear())
    }

    @Test fun freshGen2SetupStartedBeforeFirstScalarSamplePreservesIntroAndCompletes() {
        val panel = Panel()
        val running = panel.reporter(after)
        assertTrue("setup must start before first HAL sample", running.reporter.startProximityCalibration())
        val initialSession = running.json().getString("sessionId")
        assertTrue("sessionId must be assigned in intro", initialSession.isNotEmpty())
        assertEquals("intro", running.stage())

        // First scalar HAL callback must demote the binary profile baseline without cancelling intro.
        running.deliver(CLEAR)
        val afterScalar = running.json()
        assertEquals("intro", afterScalar.getString("stage"))
        assertEquals(initialSession, afterScalar.getString("sessionId"))
        assertEquals("none", afterScalar.getString("calibrationSource"))
        running.reporter.proximityCalibrationHeartbeat(initialSession)
        running.reporter.proximityCalibrationVisible()
        running.hold(CLEAR, 1_000)
        assertTrue("begin must succeed on the preserved session: ${running.json()}", running.reporter.proximityCalibrationAction("begin"))
    }

    @Test fun existingShellyBinaryHalRecoversAfterOneNegativeSample() =
        verifyBinaryRecovery(BundledProfileFixtures.profile("shelly-wall-display-d1"))

    @Test fun gen2BinaryHalRecoversAfterOneNegativeSample() = verifyBinaryRecovery(after)

    private fun verifyBinaryRecovery(profile: DeviceProfile) {
        val running = Panel().reporter(profile)
        running.hold(0f, 1_000)
        assertTrue("binary HAL before the sample: ${running.json()}", running.reporter.proximityPresenceReady())
        assertEquals("profile", running.json().getString("calibrationSource"))
        assertFalse(running.reporter.proximityPresenceNear())
        running.sensors.emit(-1f)
        advance(5)
        running.hold(0f, 1_000)
        val recovered = running.json()
        assertEquals(recovered.toString(), "profile", recovered.getString("calibrationSource"))
        assertEquals("a rejected reading is not ranged evidence", "android_binary", recovered.getString("acquisition_tier"))
        assertTrue(recovered.toString(), running.reporter.proximityPresenceReady())
        assertTrue(recovered.toString(), recovered.getBoolean("profileDefaultAvailable"))
        assertFalse(running.reporter.proximityPresenceNear())
        running.hold(1f, 1_000)
        assertTrue("binary near after recovery: ${running.json()}", running.reporter.proximityPresenceNear())
    }

    @Test fun aNegativeSampleDuringIntroKeepsTheSessionAndTheBinaryDefault() {
        val running = Panel().reporter(after)
        running.hold(0f, 1_000)
        assertTrue(running.reporter.startProximityCalibration())
        val session = running.json().getString("sessionId")
        running.sensors.emit(-1f)
        advance(5)
        running.reporter.proximityCalibrationHeartbeat(session)
        running.reporter.proximityCalibrationVisible()
        running.hold(0f, 1_000)
        val intro = running.json()
        assertEquals(intro.toString(), "intro", intro.getString("stage"))
        assertEquals(session, intro.getString("sessionId"))
        assertEquals("profile", intro.getString("calibrationSource"))
        assertEquals("android_binary", intro.getString("acquisition_tier"))
        assertTrue("begin must succeed on the preserved session: $intro", running.reporter.proximityCalibrationAction("begin"))
    }

    @Test fun aSetupSavedUnderTheFirstGenerationProfileIsStillTheCalibrationAfterTheSwitch() {
        val panel = Panel()
        // The panel's other source, from before a firmware update: the table keeps two, and must keep this one.
        panel.models.rows[EARLIER_SOURCE.fingerprint] = EARLIER_SOURCE
        val first = panel.reporter(before)
        first.deliver(CLEAR)
        assertEquals("none", first.json().getString("calibrationSource"))
        first.setUp()
        assertEquals("user", first.json().getString("calibrationSource"))
        first.stop()

        val second = panel.reporter(after)
        second.deliver(CLEAR)
        val status = second.json()
        assertFalse(status.getBoolean("calibrationReadFailed"))
        assertEquals("ready", status.getString("phase"))
        assertEquals("user", status.getString("calibrationSource"))
        second.hold(CLEAR, 6_000)
        assertTrue(second.reporter.proximityPresenceReady())
        assertFalse(second.reporter.proximityPresenceNear())
        second.hold(NEAR, 6_000)
        assertTrue("the saved near level is still near", second.reporter.proximityPresenceNear())
        // Used where it is: one row for this sensor, nothing copied, and the earlier source still there.
        val sensorRow = panel.models.rows.keys.single { it != EARLIER_SOURCE.fingerprint }
        assertEquals(setOf(EARLIER_SOURCE.fingerprint, sensorRow), panel.models.rows.keys)
        // Setting up again after the switch updates that row; the table's pruning keeps the earlier source.
        second.setUp()
        assertEquals(setOf(EARLIER_SOURCE.fingerprint, sensorRow), panel.models.rows.keys)
        second.stop()
        val third = panel.reporter(after)
        third.deliver(CLEAR)
        assertEquals("user", third.json().getString("calibrationSource"))
        assertEquals(setOf(EARLIER_SOURCE.fingerprint, sensorRow), panel.models.rows.keys)
    }

    /**
     * 1.0.x read the NSPanel Pro through Android's proximity sensor. 1.1 can also read its chip over the I2C bus,
     * where the same person gives other readings, and goes back to Android's sensor when the helper cannot.
     */
    @Test fun aSavedSetupIsStillUsedWhenTheUpdateTriesTheI2cBusAndFallsBackToTheSameSensor() =
        verifySavedSetupSurvivesTheUpdate { "ERR" }

    @Test fun aSavedSetupIsStillUsedWhenTheUpdateFindsNoI2cBus() =
        verifySavedSetupSurvivesTheUpdate(i2cReply = null)

    @Test fun aSavedSetupIsStillUsedWhenTheUpdateCanReadTheChipOverTheI2cBus() =
        verifySavedSetupSurvivesTheUpdate(i2cReply = Chip()::answer)

    /** Setup moves an Automatic panel to Hybrid, which uses the setup and goes on learning. */
    @Test fun aSetupMadeOnAnAutomaticPanelIsStillUsedAfterTheUpdate() =
        verifySavedSetupSurvivesTheUpdate("automatic", Chip()::answer)

    private fun verifySavedSetupSurvivesTheUpdate(presenceMode: String = "manual", i2cReply: (() -> String?)?) {
        val profile = BundledProfileFixtures.profile("nspanel-pro")
        val panel = Panel(mapOf("presence_mode" to presenceMode))
        val first = panel.reporter(profile)
        first.deliver(CLEAR)
        first.setUp()
        assertEquals("user", first.json().getString("calibrationSource"))
        first.hold(NEAR, 6_000)
        assertEquals("before the update, someone at the panel is reported", true, panel.published)
        first.stop()
        panel.keepOnlyWhat10xWrites()
        panel.published = null

        val updated = panel.reporter(profile, i2cReply)
        repeat(10) { advance(100) }
        assertEquals("on Android's sensor", "android_binary", updated.json().getString("acquisition_tier"))
        updated.hold(CLEAR, 6_000)
        updated.hold(NEAR, 6_000)
        val status = updated.json()
        val seen = "published=${panel.published} rows=${panel.models.rows.size} $status"
        assertEquals("the same sensor is being read: $seen", NEAR.toDouble(), status.getDouble("raw"), 0.01)
        assertEquals("the saved setup is in use: $seen", "user", status.getString("calibrationSource"))
        assertEquals(seen, "ready", status.getString("phase"))
        assertEquals("after the update, someone at the panel is reported: $seen", true, panel.published)
    }

    /** A panel new to 1.1 reads the chip over the I2C bus, and goes on doing so with the setup made there. */
    @Test fun aSetupRunOverTheI2cBusReportsSomeoneAndIsKeptAtTheNextStart() {
        val panel = Panel(mapOf("presence_mode" to "manual"))
        val chip = Chip()
        val running = panel.reporter(BundledProfileFixtures.profile("nspanel-pro"), chip::answer).also { it.chip = chip }
        running.hold(CLEAR, 1_000)
        running.setUp()
        running.hold(CLEAR, 6_000)
        running.hold(NEAR, 6_000)
        assertEquals(running.json().toString(), "i2c_stk_ro", running.json().getString("acquisition_tier"))
        assertEquals(running.json().toString(), true, panel.published)
        running.stop()

        // One start without the helper, on Android's sensor, does not move the panel there for good.
        panel.reporter(BundledProfileFixtures.profile("nspanel-pro")) { "ERR" }.also { it.hold(CLEAR, 6_000) }.stop()
        panel.published = null
        val again = panel.reporter(BundledProfileFixtures.profile("nspanel-pro"), chip::answer).also { it.chip = chip }
        again.hold(CLEAR, 6_000)
        again.hold(NEAR, 6_000)
        assertEquals(again.json().toString(), "i2c_stk_ro", again.json().getString("acquisition_tier"))
        assertEquals(again.json().toString(), "user", again.json().getString("calibrationSource"))
        assertEquals(again.json().toString(), true, panel.published)
    }

    /** Touches that taught nothing yet are no reason to stay with the coarser reading. */
    @Test fun unfinishedTouchLearningDoesNotKeepAPanelOnAndroidsSensor() {
        val profile = BundledProfileFixtures.profile("nspanel-pro")
        val panel = Panel(mapOf("presence_mode" to "automatic"))
        val first = panel.reporter(profile)
        first.hold(CLEAR, 6_000)
        touchListeners.toList().forEach { it() }
        first.hold(CLEAR, 6_000)
        assertFalse(first.json().toString(), first.reporter.hasLearnedProximity())
        first.stop()
        panel.keepOnlyWhat10xWrites()
        assertTrue("the touch was saved", panel.prefs.all.keys.any(TOUCH_KEY::matches))

        val updated = panel.reporter(profile, Chip()::answer)
        updated.hold(CLEAR, 1_000)
        assertEquals(updated.json().toString(), "i2c_stk_ro", updated.json().getString("acquisition_tier"))
    }

    @Test fun touchLearningIsKeptWhenTheUpdateFallsBackFromTheI2cBus() = verifyTouchLearningSurvivesTheUpdate { "ERR" }

    @Test fun touchLearningIsKeptWhenTheUpdateReadsTheChipOverTheI2cBus() = verifyTouchLearningSurvivesTheUpdate(Chip()::answer)

    @Test fun touchLearningIsKeptWhenTheUpdateFindsNoI2cBus() = verifyTouchLearningSurvivesTheUpdate(null)

    private fun verifyTouchLearningSurvivesTheUpdate(i2cReply: (() -> String?)?) {
        val profile = BundledProfileFixtures.profile("nspanel-pro")
        val panel = Panel(mapOf("presence_mode" to "automatic"))
        val first = panel.reporter(profile)
        first.replayTouches()
        assertTrue("before the update, proximity is learned from touches", first.reporter.hasLearnedProximity())
        first.stop()
        panel.keepOnlyWhat10xWrites()

        val updated = panel.reporter(profile, i2cReply)
        updated.hold(CLEAR, 6_000)
        assertTrue("after the update, proximity is still learned: ${updated.json()}", updated.reporter.hasLearnedProximity())
    }

    /** The proximity chip as the root helper reads it; its count moves by one between reads, as a real one does. */
    private class Chip {
        var count = CLEAR
        var reads = 0
        fun answer(): String = "ADDR=0x47 READY=1 RAW=${count + reads++ % 2}"
        companion object { const val CLEAR = 120; const val NEAR = 2_000 }
    }

    @Test fun touchLearningMadeUnderTheFirstGenerationProfileCarriesOn() {
        val panel = Panel(mapOf("presence_mode" to "automatic"))
        val first = panel.reporter(before)
        first.replayTouches()
        assertTrue("calibrated from touches", first.reporter.hasLearnedProximity())
        first.stop()

        val second = panel.reporter(after)
        second.deliver(CLEAR)
        assertTrue("still calibrated from the same touches", second.reporter.hasLearnedProximity())
        val learning = second.json().getJSONObject("touchLearning")
        assertTrue(learning.getBoolean("ready"))
    }

    @Test fun theIlluminanceEntityStaysAfterTheSwitch() {
        val panel = Panel(light = true)
        val first = panel.reporter(before)
        first.sensors.emitLight(42f)
        assertEquals(true, first.reporter.lightChannel())
        first.stop()

        val second = panel.reporter(after)
        assertEquals(true, second.reporter.lightChannel())
    }

    @Test fun aGen2PanelNewToPanelAssistantOffersIlluminanceOnceItsSensorReports() {
        val reporter = Panel(light = true).reporter(after)
        // Not settled absent before the sensor has had its chance: the profile names a light sensor.
        assertEquals(null, reporter.reporter.lightChannel())
        reporter.sensors.emitLight(42f)
        assertEquals(true, reporter.reporter.lightChannel())
    }

    @Test fun voiceStaysOnAfterTheSwitchWhenTheOwnerNeverChangedIt() {
        val panel = Panel()
        panel.config.attachProfile(before)
        assertTrue(panel.config.voiceEnabled)
        panel.config.attachProfile(after)
        assertTrue(panel.config.voiceEnabled)
        assertFalse("still the profile default, not a stored choice", panel.prefs.contains("voice_enabled"))
    }

    private inner class Panel(stored: Map<String, String> = emptyMap(), light: Boolean = false) {
        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_CONTINUOUS, withLight = light)
        val files: File = scratchDirectory("profile-change").toFile()
        val prefs = preferences().also { prefs -> prefs.edit().apply { stored.forEach { (k, v) -> putString(k, v) } }.commit() }
        val models = MemoryModels()
        private val context = object : ContextWrapper(null) {
            private val resolver = object : ContentResolver(null) {}
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
            override fun getContentResolver(): ContentResolver = resolver
            override fun getFilesDir(): File = files
            override fun getNoBackupFilesDir(): File = files
            override fun getDatabasePath(name: String): File = File(files, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
        }
        val config: Config = Config::class.java.declaredConstructors.single {
            it.parameterTypes.contentEquals(arrayOf(
                SharedPreferences::class.java, ContentResolver::class.java,
                SharedPreferences::class.java, SharedPreferences::class.java, Resources::class.java,
            ))
        }.apply { isAccessible = true }.newInstance(prefs, context.contentResolver, prefs, prefs, null) as Config

        /** The last near answer the reporter sent on for Home Assistant; null is no reading. */
        var published: Boolean? = null

        /** 1.0.x saved the setup and one touch state for the sensor; the other proximity values came with 1.1. */
        fun keepOnlyWhat10xWrites() = prefs.edit().apply {
            prefs.all.forEach { (key, value) -> if (key.startsWith("scalar:") || TOUCH_KEY.matches(key) && value == "true") remove(key) }
        }.commit().let {}

        /** [i2cReply] is the root helper's answer to an I2C proximity read; null is a panel with no I2C bus in sight. */
        fun reporter(profile: DeviceProfile, i2cReply: (() -> String?)? = null): Running {
            config.attachProfile(profile)
            val reporter = SensorReporter(
                context, config, profile,
                subscribeToTouches = { listener -> touchListeners += listener; AutoCloseable { touchListeners.remove(listener) } },
                proximityModels = { models },
                profileIds = { BundledProfileFixtures.bundledById.keys },
                stkI2cNodePresent = { i2cReply != null },
                stkI2cReader = StkI2cProximityReader { i2cReply?.invoke() },
                stkReadDispatcher = { delayMs, read -> Handler().postDelayed(read, delayMs) },
            ).also { reporters += it; it.prepare() }
            reporter.start(onLux = {}, onProximity = { near, _, _ -> published = near })
            advance(0)
            return Running(reporter, sensors)
        }
    }

    private inner class Running(val reporter: SensorReporter, val sensors: ProximitySensorManager) {
        private var session = ""
        /** The chip behind the I2C route, moved together with Android's sensor. */
        var chip: Chip? = null
        fun json() = JSONObject(reporter.proximityJson())
        fun stage() = json().getString("stage")

        /** The freshness gate pairs the timestamp with both clocks and the timeline moves only one, so repeat each reading. */
        fun deliver(raw: Float) { sensors.emit(raw); advance(1); sensors.emit(raw) }

        fun stop() { reporter.stop().get(); reporters.remove(reporter) }

        /** A quarter second of a dense source, 5 ms apart: the gate refuses a sample whose clocks moved apart by more. */
        private fun step(raw: Float) {
            if (session.isNotEmpty()) { reporter.proximityCalibrationHeartbeat(session); reporter.proximityCalibrationVisible() }
            chip?.count = if (raw == NEAR) Chip.NEAR else Chip.CLEAR
            repeat(50) { sensors.emit(raw); advance(5) }
        }

        fun hold(raw: Float, ms: Long) = repeat((ms / 250).toInt()) { step(raw) }

        private fun holdUntil(raw: Float, next: String) {
            var waited = 0L
            while (stage() != next) {
                assertTrue("stuck in ${stage()} waiting for $next: ${json()}", waited < 120_000)
                step(raw); waited += 250
            }
        }

        /** The owner's on-panel setup, run through the reporter's own calibration calls, then Save. */
        fun setUp() {
            assertTrue(reporter.startProximityCalibration())
            session = json().getString("sessionId")
            repeat(4) { step(CLEAR) }
            assertTrue(json().toString(), reporter.proximityCalibrationAction("begin"))
            holdUntil(CLEAR, "near")
            holdUntil(NEAR, "return_clear")
            holdUntil(CLEAR, "wave_baseline")
            holdUntil(NEAR, "wave_capture")
            holdUntil(NEAR, "review")
            reporter.proximityCalibrationVisible()
            assertTrue(json().toString(), reporter.proximityCalibrationAction("save"))
            session = ""
            advance(1)
        }

        /** A real panel's touches and readings, the capture touch learning is proven on. */
        fun replayTouches() {
            val replay = ProximityTouchReplay.load("office-taps.csv")
            var clock = 0L
            for ((at, raw) in replay.events()) {
                advance((at - clock).coerceAtLeast(0)); clock = maxOf(clock, at) + 1
                if (raw == null) touchListeners.toList().forEach { it() } else deliver(raw)
            }
        }
    }

    /** The calibration table as SQLite keeps it, for a JVM without SQLite: rows by key, insert-if-absent never
     *  replaces, and a write keeps the two newest rows as `writeProximityBatch` does. */
    class MemoryModels : ProximityModelStore {
        val rows = linkedMapOf<String, EntityCatalogStore.ProximityModelRow>()
        override fun readProximityModel(fingerprint: String) = rows[fingerprint]
        override fun writeProximityBatch(model: EntityCatalogStore.ProximityModelRow, rollups: List<EntityCatalogStore.ProximityRollupRow>,
            episodes: List<EntityCatalogStore.ProximityEpisodeRow>, now: Long) {
            rows[model.fingerprint] = model
            val kept = rows.values.sortedByDescending { it.updatedAt }.take(2).map { it.fingerprint }.toSet()
            rows.keys.retainAll(kept)
        }
        override fun clearProximityLearning(fingerprint: String) { rows.remove(fingerprint) }
        override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow): Boolean =
            if (model.fingerprint in rows) false else { rows[model.fingerprint] = model; true }
        override fun close() = Unit
    }

    private companion object {
        const val CLEAR = 100f
        const val NEAR = 50f
        /** How the proximity store names a sensor. */
        val TOUCH_KEY = Regex("[0-9a-f]{64}")
        val EARLIER_SOURCE = EntityCatalogStore.ProximityModelRow(
            ProximityCalibrationRuntime.calibrationKey("nspanel-pro", "android-hal|before-a-firmware-update"),
            ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(ProximityCalibrationEngine.Calibration(mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = 90f, nearRaw = 40f)),
            true, 1L,
        )

        val GEN2 = DeviceFacts("unknown", "PX30_Android11", "")
        val before: DeviceProfile by lazy {
            resolve { catalogue ->
                // Before Gen2 had its own profile, the Gen1 PX30 device fallback matched it.
                val gen1Name = "nspanel-pro.yaml"
                val gen1 = catalogue.getValue(gen1Name)
                val currentMatch = Regex("(?ms)^match:\n.*?(?=^platform:)").find(gen1)!!
                val historicalMatch = """
                    match:
                      priority: 500
                      fallback: false
                      any:
                        - priority: 910
                          all:
                            - field: device
                              op: contains
                              values: [px30, rk3326]
                """.trimIndent() + "\n"
                catalogue - "nspanel-pro-gen2.yaml" +
                    (gen1Name to gen1.replaceRange(currentMatch.range, historicalMatch))
            }
        }
        val after: DeviceProfile by lazy { resolve { it } }

        fun resolve(catalogue: (Map<String, String>) -> Map<String, String>): DeviceProfile = RuntimeProfileRegistry(
            filesDir = scratchDirectory("profile-change-registry").toFile(),
            preferences = MemoryProfilePreferences(),
            bundledLoader = { catalogue(BundledProfileFixtures.rawByName()) },
            facts = GEN2,
            coreVersion = BuildConfig.VERSION_NAME,
            clock = { 1_000L },
        ).resolveForStartup().profile

        fun advance(millis: Long) = SystemClock.advanceSensorTest(millis)

        fun preferences(): SharedPreferences {
            val values = mutableMapOf<String, Any>()
            val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                when (method.name) {
                    "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                        val key = args!![0] as String
                        args[1]?.let { values[key] = it } ?: values.remove(key)
                        proxy
                    }
                    "remove" -> { values.remove(args!![0] as String); proxy }
                    "clear" -> { values.clear(); proxy }
                    "commit" -> true
                    else -> null
                }
            } as SharedPreferences.Editor
            return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "getAll" -> values.toMap()
                    "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" -> values[args!![0]] ?: args[1]
                    "contains" -> values.containsKey(args!![0])
                    "edit" -> editor
                    else -> null
                }
            } as SharedPreferences
        }
    }

    private class MemoryProfilePreferences : ProfilePreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getString(key: String, default: String): String = values[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) -> if (value == null) this.values.remove(key) else this.values[key] = value }
            return true
        }
    }
}
