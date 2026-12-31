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
import io.panelassistant.android.Config
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the panel says about the wave agrees with what a wave does, on a panel in Automatic that no one has set
 * up and that learns from being touched. The service-owned reporter polls the kernel's raw count, at the levels
 * recorded from one NSPanel 120 (see [ProximityDriftMarginTest]).
 */
class WaveReadinessTest {
    private var touched: () -> Unit = {}
    private var dark = false
    private var waves = 0
    private var reading = 0
    private val root = scratchDirectory("wave-readiness").toFile()
    private val valueFile = File(root, "psensor_value").apply { writeText("$EMPTY_ROOM\n") }
    private lateinit var reporter: SensorReporter

    @Before fun startThePanel() {
        SystemClock.beginSensorTest()
        val devices = File(root, "devices")
        File(devices, "2-0046-1/driver").mkdirs()
        File(devices, "2-0046-1/name").writeText("ps_stk3a5x\n")
        val prefs = memoryPreferences().apply { edit().putString("presence_mode", "automatic").apply() }
        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        val context = object : ContextWrapper(null) {
            private val resolver = object : ContentResolver(null) {}
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
            override fun getContentResolver(): ContentResolver = resolver
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
        }
        val config = Config::class.java.declaredConstructors.single {
            it.parameterTypes.contentEquals(arrayOf(
                SharedPreferences::class.java, ContentResolver::class.java,
                SharedPreferences::class.java, SharedPreferences::class.java, Resources::class.java,
            ))
        }.apply { isAccessible = true }.newInstance(prefs, context.contentResolver, prefs, prefs, null) as Config
        config.setWakeOnWave(true)
        assertTrue("the owner turned Wake on wave on", config.wakeOnWave)
        reporter = SensorReporter(
            context, config, fakeProfile(id = "nspanel-pro"),
            subscribeToTouches = { listener -> touched = listener; AutoCloseable {} },
            proximityModels = { SensorReporterProfileChangeTest.MemoryModels() },
            profileIds = { listOf("nspanel-pro") },
            stkRawReader = StkRawProximityReader(valueFile, devices),
            stkI2cNodePresent = { false },
            stkReadDispatcher = { delayMs, read -> Handler().postDelayed(read, delayMs) },
        )
        reporter.screenDark = { dark }
        reporter.prepare()
        reporter.start(onLux = {}, onProximity = { _, _, _ -> }, onGesture = {
            // As the service does: a wave acts only on a dark screen, and is told whether it did.
            if (dark) waves++
            reporter.completeProximityGesture(reporter.proximityGestureToken(), dark)
        })
        hold(EMPTY_ROOM, 30_000)
    }

    @After fun stopThePanel() {
        try { reporter.stop().get() } finally { SystemClock.endSensorTest() }
    }

    @Test fun afterThreeTouchesAWaveDoesWhatThePanelSaysItWill() = assertAWaveDoesWhatThePanelSays(touches = 3)

    /** Control: the same panel, readings and wave, once ten touches have been seen. */
    @Test fun afterTenTouchesAWaveDoesWhatThePanelSaysItWill() {
        assertAWaveDoesWhatThePanelSays(touches = 10)
        assertEquals("this wave is one the panel can see", 1, waves)
    }

    private fun assertAWaveDoesWhatThePanelSays(touches: Int) {
        repeat(touches) { visit() }
        dark = true
        hold(EMPTY_ROOM, 10_000)
        val card = JSONObject(reporter.proximityJson())
        assertEquals("the panel learned from its touches: $card", "touch", card.getString("calibrationSource"))
        // What Panel Assistant reads, and what the Configure card words as "Presence and wave are ready".
        val status = JSONObject(checkNotNull(reporter.proximityStatusJson()))
        val cardSaysReady = card.getString("phase") == "ready" &&
            card.getBoolean("presenceSupported") && card.getBoolean("waveSupported")

        hold(HAND, 750)
        hold(EMPTY_ROOM, 3_000)

        val said = "status $status, card wave ready $cardSaysReady, touches ${card.getInt("touch_sample_count")}"
        assertEquals("a wave at the dark screen woke it, as the status said: $said", status.getBoolean("wake_ready"), waves == 1)
        assertEquals("a wave at the dark screen woke it, as the card said: $said", cardSaysReady, waves == 1)
    }

    /** Someone walks up, touches the screen once, stays a few seconds and leaves. */
    private fun visit() {
        hold(STANDING, 8_000)
        hold(HAND, 500)
        touched()
        hold(HAND, 300)
        hold(STANDING, 8_000)
        hold(EMPTY_ROOM, 30_000)
    }

    /** The kernel's cached count, never exactly still, as on the recorded panel. */
    private fun hold(level: Int, ms: Long) = repeat((ms / 50).toInt()) {
        valueFile.writeText("${level + reading++ % 7 - 3}\n")
        SystemClock.advanceSensorTest(50)
    }

    private companion object {
        const val EMPTY_ROOM = 974
        const val STANDING = 3_413
        const val HAND = 49_235
    }
}
