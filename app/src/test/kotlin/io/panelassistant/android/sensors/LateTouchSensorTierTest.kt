package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import io.panelassistant.android.Config
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

internal class LateTouchSensorTierTest : PanelRuntimeRig() {
    @Test fun touchAfterSteadyReadingsKeepsTheCalibratedSource() {
        val root = scratchDirectory("late-touch-stk").toFile()
        val valueFile = File(root, "st_psensor/psensor_value").apply {
            parentFile!!.mkdirs()
            writeText("100\n")
        }
        val devices = File(root, "devices")
        File(devices, "2-0046-1/driver").mkdirs()
        File(devices, "2-0046-1/name").writeText("ps_stk3a5x\n")
        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        val prefs = MemoryPreferences()
        prefs.edit().putString("presence_mode", "manual").commit()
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
        val models = SensorReporterProfileChangeTest.MemoryModels()
        val identity = "${StkRawProximityReader.SOURCE_IDENTITY}|build=${Build.FINGERPRINT}|display=${Build.DISPLAY}"
        val key = ProximityCalibrationRuntime.calibrationKey("nspanel-pro", identity)
        val model = ProximityCalibrationEngine.Calibration(
            version = 2, mode = ProximityCalibrationEngine.Mode.RANGED,
            clearRaw = 100f, nearRaw = 800f, presenceSupported = true,
            wave = ProximityCalibrationEngine.WaveCalibration(clearRaw = 800f, nearRaw = 2800f),
        )
        models.rows[key] = EntityCatalogStore.ProximityModelRow(
            key, ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(model), true, 1_000L,
        )
        var touch: (() -> Unit)? = null
        val reporter = SensorReporter(
            context = context,
            config = Config(prefs),
            profile = fakeProfile(id = "nspanel-pro"),
            subscribeToTouches = { listener -> touch = listener; AutoCloseable {} },
            proximityModels = { models },
            profileIds = { listOf("nspanel-pro") },
            stkRawReader = StkRawProximityReader(valueFile, devices),
            stkI2cReader = StkI2cProximityReader { "ADDR=0x46 READY=1 RAW=100\n" },
            stkI2cNodePresent = { true },
            stkReadDispatcher = { delayMs, block -> Handler().postDelayed(block, delayMs) },
        )
        fun poll(value: Int) {
            valueFile.writeText("$value\n")
            SystemClock.advanceSensorTest(100L)
        }
        fun source(): Pair<String, String> {
            val status = JSONObject(reporter.proximityJson())
            return status.getString("acquisition_tier") to status.getString("calibrationSource")
        }
        val calibrated = "sysfs_st_psensor" to "user"
        SystemClock.beginSensorTest()
        try {
            reporter.prepare()
            reporter.start(onLux = {}, onProximity = { _, _, _ -> })
            poll(100)
            poll(101)
            poll(102)
            requireNotNull(touch).invoke()
            poll(102)
            poll(103)
            assertEquals("one unchanged poll after an early touch", calibrated, source())

            repeat(25) { poll(103) }
            assertEquals("steady readings before the touch", calibrated, source())
            requireNotNull(touch).invoke()
            poll(103)
            poll(104)
            repeat(8) { poll(105 + it) }
            assertEquals("one unchanged poll after a late touch", calibrated, source())
        } finally {
            reporter.stop().get()
            SystemClock.endSensorTest()
            root.deleteRecursively()
        }
    }
}
