package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.SystemClock
import io.panelassistant.android.Config
import io.panelassistant.android.LEGACY_PANEL_PRESENCE_PENDING_PREF
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.adoptHybridAfterSetup
import io.panelassistant.android.config.ChannelOption
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.presenceMode
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * A panel upgraded from a pre-1.0 "panel sensor" auto-sleep source settles its presence mode once its
 * sensor proves what it is, and that can be long after the upgrade. A mode the owner picks in the meantime
 * is the owner's: the later sensor reading must not write the migration's preset over it. A save that only
 * repeats the mode on show is no choice, so the migration still settles.
 */
internal class LegacyPresenceOwnerChoiceTest : PanelRuntimeRig() {
    private val reporters = mutableListOf<SensorReporter>()

    @Before fun beginTimeline() = SystemClock.beginSensorTest()
    @After fun closeTimeline() {
        try { reporters.forEach { it.stop().get() } } finally { SystemClock.endSensorTest() }
    }

    private class Row(
        val name: String,
        val expected: PresenceMode,
        val markerAfterChoice: Boolean,
        val choose: (Rig, Config) -> Unit,
    )

    @Test fun aModeTheOwnerPicksBeforeTheSensorIsClassifiedSurvivesTheLateMigration() {
        val spec = requireNotNull(SettingsRegistry.spec(PresenceMode.KEY))
        val rows = listOf(
            Row("Home Assistant selects Off", PresenceMode.OFF, markerAfterChoice = false) { rig, _ ->
                rig.commands.handlePresenceMode(ChannelOption("off", "Off"))
            },
            Row("Home Assistant selects Manual", PresenceMode.MANUAL, markerAfterChoice = false) { rig, _ ->
                rig.commands.handlePresenceMode(ChannelOption("manual", "Manual"))
            },
            Row("Configure saves Off", PresenceMode.OFF, markerAfterChoice = false) { _, config ->
                config.setRaw(spec, "off")
            },
            Row("setup is saved in Automatic", PresenceMode.HYBRID, markerAfterChoice = false) { _, config ->
                config.adoptHybridAfterSetup()
            },
            Row("control: nobody chooses", PresenceMode.AUTOMATIC, markerAfterChoice = true) { _, _ -> },
            Row("control: Configure saves the mode on show", PresenceMode.AUTOMATIC, markerAfterChoice = true) { _, config ->
                config.setRaw(spec, config.presenceMode.wire)
            },
        )
        val failures = mutableListOf<String>()
        for (row in rows) {
            val (prefs, sensors, config) = upgradedPanel()
            val rig = rig(sharedConfig = config, hasProximity = true)
            try {
                row.choose(rig, config)
                val markerAfterChoice = prefs.contains(LEGACY_PANEL_PRESENCE_PENDING_PREF)
                // The HAL's first non-binary reading proves a ranged sensor, which settles the legacy source.
                sensors.deliver(37f)
                val seen = "mode ${config.presenceMode.wire}, marker after choice $markerAfterChoice, " +
                    "marker now ${prefs.contains(LEGACY_PANEL_PRESENCE_PENDING_PREF)}"
                if (config.presenceMode != row.expected || markerAfterChoice != row.markerAfterChoice ||
                    prefs.contains(LEGACY_PANEL_PRESENCE_PENDING_PREF)
                ) {
                    failures += "${row.name}: $seen; expected ${row.expected.wire}"
                }
            } finally {
                rig.close()
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    /** A panel just upgraded: the schema step left the legacy marker, and its ranged HAL has reported nothing yet. */
    private fun upgradedPanel(): Triple<SharedPreferences, ProximitySensorManager, Config> {
        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_CONTINUOUS)
        val files = scratchDirectory("legacy-presence").toFile()
        val prefs = preferences()
        prefs.edit().putBoolean(LEGACY_PANEL_PRESENCE_PENDING_PREF, true).commit()
        val context = object : ContextWrapper(null) {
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
        val config = Config(prefs)
        val reporter = SensorReporter(context, config, fakeProfile(id = "generic"), subscribeToTouches = { AutoCloseable {} })
            .also { reporters += it; it.prepare() }
        reporter.start(onLux = {}, onProximity = { _, _, _ -> })
        SystemClock.advanceSensorTest(0)
        return Triple(prefs, sensors, config)
    }

    private fun ProximitySensorManager.deliver(raw: Float) { emit(raw); SystemClock.advanceSensorTest(1); emit(raw) }

    private fun preferences(): SharedPreferences {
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
