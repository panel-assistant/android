package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.SystemClock
import io.panelassistant.android.Config
import io.panelassistant.android.FakePreferences
import io.panelassistant.android.LEGACY_PANEL_PRESENCE_PENDING_PREF
import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.PanelCommandDispatcher
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.autoSleepGeneration
import io.panelassistant.android.config.ChannelOption
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.presenceMode
import io.panelassistant.android.requestLiveSetting
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A panel upgraded from a pre-1.0 "panel sensor" auto-sleep source settles its presence mode once its
 * sensor proves what it is, and that can be long after the upgrade. A mode the owner changes to in the
 * meantime is the owner's: the later sensor reading must not write the migration's preset over it, so the
 * mode Auto sleep follows stays the chosen one. A save that only repeats the mode on show is no choice, and
 * a choice that never committed leaves the migration to settle as before.
 *
 * Each panel is a schema-17 store run through the real upgrade, a real Config over a store whose commits
 * are all-or-nothing, the real SensorReporter over a ranged HAL, and the doors the owner uses: Home
 * Assistant's command, the panel's own settings door (Configure, import), and the on-panel setup.
 */
internal class LegacyPresenceOwnerChoiceTest : PanelRuntimeRig() {
    private val reporters = mutableListOf<SensorReporter>()

    @Before fun beginTimeline() = SystemClock.beginSensorTest()
    @After fun closeTimeline() {
        try { reporters.forEach { it.stop().get() } } finally { SystemClock.endSensorTest() }
    }

    private inner class Panel {
        val prefs: FakePreferences = fakePreferences(
            initial = mapOf("config_schema" to 17, "auto_sleep_source" to "panel", "auto_sleep" to true),
        )
        val config = Config(prefs.instance)
        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_CONTINUOUS)
        lateinit var reporter: SensorReporter
        lateinit var rig: Rig
        val authority = LiveSettingAuthority(PanelCommandDispatcher.APPLY_SETTING_KEYS, bootIdentity = { "boot" })

        fun start() {
            assertTrue("the schema step ran", config.migrateLiveStore())
            assertTrue("the upgrade left the panel-sensor migration pending", pending())
            val files = scratchDirectory("legacy-presence").toFile()
            val context = object : ContextWrapper(null) {
                private val resolver = object : ContentResolver(null) {}
                override fun getApplicationContext(): Context = this
                override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
                override fun getContentResolver(): ContentResolver = resolver
                override fun getFilesDir(): File = files
                override fun getNoBackupFilesDir(): File = files
                override fun getDatabasePath(name: String): File = File(files, name)
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs.instance
                override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
            }
            val models = SensorReporterProfileChangeTest.MemoryModels()
            reporter = SensorReporter(
                context, config, fakeProfile(id = "generic"),
                subscribeToTouches = { AutoCloseable {} },
                proximityModels = { models },
                profileIds = { BundledProfileFixtures.bundledById.keys },
            ).also { reporters += it; it.prepare() }
            reporter.start(onLux = {}, onProximity = { _, _, _ -> })
            advance(0)
            rig = rig(sharedConfig = config, hasProximity = true)
        }

        fun pending() = prefs.values.containsKey(LEGACY_PANEL_PRESENCE_PENDING_PREF)
        fun stored() = prefs.values[PresenceMode.KEY] as String?

        fun settingsDoor(value: String) =
            requestLiveSetting(authority, config, { rig.commands }, PresenceMode.KEY, value, { true }) {}

        /** The HAL's first non-binary reading proves a ranged sensor, which is what settles the legacy source. */
        fun classify() = deliver(37f)

        fun deliver(raw: Float) { sensors.emit(raw); advance(1); sensors.emit(raw) }

        /** The owner's on-panel setup through the reporter's own calibration calls, then Save. */
        fun setUp(beforeSave: () -> Unit = {}) {
            var session = ""
            fun json() = JSONObject(reporter.proximityJson())
            fun step(raw: Float) {
                if (session.isNotEmpty()) { reporter.proximityCalibrationHeartbeat(session); reporter.proximityCalibrationVisible() }
                repeat(50) { sensors.emit(raw); advance(5) }
            }
            fun holdUntil(raw: Float, next: String) {
                var waited = 0L
                while (json().getString("stage") != next) {
                    assertTrue("stuck in ${json().getString("stage")} waiting for $next", waited < 120_000)
                    step(raw); waited += 250
                }
            }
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
            beforeSave()
            assertTrue(json().toString(), reporter.proximityCalibrationAction("save"))
            advance(1)
        }

        fun close() = rig.close()
    }

    private class Row(
        val name: String,
        /** The stored mode, and so the mode Auto sleep follows, once the sensor has been classified. */
        val expected: String,
        /** Whether the owner's step left the migration pending; false means it settled it in the same commit. */
        val pendingAfterChoice: Boolean,
        val choose: (Panel) -> Unit,
    )

    @Test fun aModeTheOwnerChangesToBeforeTheSensorIsClassifiedSurvivesTheLateMigration() {
        val rows = listOf(
            Row("Home Assistant selects Off", "off", pendingAfterChoice = false) {
                it.rig.commands.handlePresenceMode(ChannelOption("off", "Off"))
            },
            Row("Home Assistant selects Manual", "manual", pendingAfterChoice = false) {
                it.rig.commands.handlePresenceMode(ChannelOption("manual", "Manual"))
            },
            Row("the panel's settings door (Configure, import) saves Off", "off", pendingAfterChoice = false) {
                it.settingsDoor("off")
            },
            Row("control: nobody chooses", "automatic", pendingAfterChoice = true) { },
            Row("control: the settings door saves the mode on show", "automatic", pendingAfterChoice = true) {
                it.settingsDoor(it.config.presenceMode.wire)
            },
            Row("control: Home Assistant's Off never commits", "automatic", pendingAfterChoice = true) {
                it.prefs.commitsSucceed.set(false)
                runCatching { it.rig.commands.handlePresenceMode(ChannelOption("off", "Off")) }
                it.prefs.commitsSucceed.set(true)
            },
        )
        val failures = mutableListOf<String>()
        for (row in rows) {
            val panel = Panel()
            panel.start()
            try {
                row.choose(panel)
                val pendingAfterChoice = panel.pending()
                val storedAfterChoice = panel.stored()
                val generationAfterChoice = panel.config.autoSleepGeneration
                panel.classify()
                val seen = "stored ${panel.stored()}, Auto sleep follows ${panel.config.presenceMode.wire}, " +
                    "pending after choice $pendingAfterChoice, pending now ${panel.pending()}"
                // Over an owner's change the classification touches nothing: not the mode, not Auto sleep's generation.
                val untouched = row.pendingAfterChoice ||
                    (panel.stored() == storedAfterChoice && panel.config.autoSleepGeneration == generationAfterChoice)
                if (panel.stored() != row.expected || panel.config.presenceMode.wire != row.expected ||
                    pendingAfterChoice != row.pendingAfterChoice || panel.pending() || !untouched
                ) {
                    failures += "${row.name}: $seen; expected ${row.expected}"
                }
            } finally {
                panel.close()
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    /** Ordinarily the setup's own readings settle the migration before Save, and Save hands over to Hybrid. */
    @Test fun theOnPanelSetupSavesAfterItsReadingsHaveSettledTheMigration() {
        val panel = Panel()
        panel.start()
        try {
            panel.setUp()
            assertEquals("hybrid", panel.stored())
            assertEquals(false, panel.pending())
            repeat(5) { panel.deliver(CLEAR) }
            assertEquals("hybrid", panel.config.presenceMode.wire)
        } finally {
            panel.close()
        }
    }

    /**
     * The classification's commit can be refused while setup runs, leaving the migration pending at Save. Save is
     * the owner's choice, so it settles the migration in its own commit, and no later reading can undo Hybrid.
     */
    @Test fun aSetupSaveSettlesAMigrationWhoseClassificationCommitWasRefused() {
        val panel = Panel()
        panel.start()
        try {
            panel.prefs.commitsSucceed.set(false)
            panel.setUp(beforeSave = {
                assertTrue("the refused classification left the migration pending", panel.pending())
                panel.prefs.commitsSucceed.set(true)
            })
            assertEquals("hybrid", panel.stored())
            assertEquals("Save settled the migration in the same commit", false, panel.pending())
            repeat(5) { panel.deliver(CLEAR) }
            assertEquals("hybrid", panel.config.presenceMode.wire)
        } finally {
            panel.close()
        }
    }

    private companion object {
        const val CLEAR = 100f
        const val NEAR = 50f
        fun advance(millis: Long) = SystemClock.advanceSensorTest(millis)
    }
}
