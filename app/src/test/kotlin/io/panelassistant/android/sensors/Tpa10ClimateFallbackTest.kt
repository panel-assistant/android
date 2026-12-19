package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import android.hardware.FakeSensorManager
import android.hardware.SensorManager
import android.os.SystemClock
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.ProfileMetadata
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.metrics.RoomClimate
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level contracts for TPA10 CHT8305 climate across rooted (`2.6.8-beta.33`, helper present)
 * and unrooted retail (`2.9.604`/`3.0.605`, helper absent) units, verifying SensorManager fallback,
 * `room_temp_offset_c` + user trim calibration, zero duplicate HA entities, and isolation of
 * non-fallback CHT8305 profiles.
 */
internal class Tpa10ClimateFallbackTest : PanelRuntimeRig() {

    @Test fun tpa10DeclaresRootFreeAndroidFallbackWhileOtherCht8305ProfilesStayHelperOnly() {
        val shipped = BundledProfileFixtures.bundledById.getValue("tpa10")
        val profile = shipped.profile()

        assertTrue(profile.hasCht8305)
        assertTrue(profile.hasCht8305AndroidFallback)
        assertTrue("sensor.android" in shipped.document.requires.drivers)
        assertTrue("sensor.cht8305-daemon" in shipped.document.requires.drivers)
        assertTrue(ProfileValidator.validate(shipped.document, BuildConfig.VERSION_NAME, bundled = true).isEmpty())

        // YAML round-trip and schema metadata stay aligned.
        val reparsed = ProfileYaml.parse(ProfileYaml.serialize(shipped.document))
        assertEquals(emptyList<Any>(), reparsed.issues)
        assertTrue(requireNotNull(reparsed.document).sensors.cht8305AndroidFallback)
        assertNotNull(ProfileMetadata.schema.fields.singleOrNull { it.path == "sensors.cht8305_android_fallback" })

        // Validator rejects fallback without cht8305 or without sensor.android driver.
        val withoutCht8305 = shipped.document.copy(
            sensors = shipped.document.sensors.copy(cht8305 = false, cht8305AndroidFallback = true),
        )
        assertTrue(
            ProfileValidator.validate(withoutCht8305, BuildConfig.VERSION_NAME, bundled = false)
                .any { it.path == "sensors.cht8305_android_fallback" },
        )
        val withoutAndroidDriver = shipped.document.copy(
            requires = shipped.document.requires.copy(drivers = shipped.document.requires.drivers - "sensor.android"),
            sensors = shipped.document.sensors.copy(proximityTechnology = null, lightTechnology = null, cht8305AndroidFallback = true),
        )
        assertTrue(
            ProfileValidator.validate(withoutAndroidDriver, BuildConfig.VERSION_NAME, bundled = false)
                .any { it.path == "requires.drivers" && it.message.contains("sensor.android") },
        )

        // Other CHT8305 profiles without verified SensorManager scaling must not opt into fallback.
        val otherCht8305 = BundledProfileFixtures.bundled
            .map { it.profile() }
            .filter { it.hasCht8305 && it.id != "tpa10" }
        assertTrue(otherCht8305.isNotEmpty())
        otherCht8305.forEach { other ->
            assertFalse("${other.id} must stay helper-only", other.hasCht8305AndroidFallback)
        }
    }

    @Test(timeout = 90_000) fun unrootedTpa10FallsBackToSensorManagerWithOffsetAndZeroDuplicateEntities() {
        SystemClock.beginSensorTest()
        val helperReading = AtomicReference<RoomClimate?>(null)
        val tpa10Document = BundledProfileFixtures.bundledById.getValue("tpa10").document
        val calibratedProfile = tpa10Document.copy(
            sensors = tpa10Document.sensors.copy(roomTempOffsetC = -1.5f),
        )
        val profile = io.panelassistant.android.device.profile.DataDeviceProfile(
            document = calibratedProfile,
            productVersion = "2.9.604",
            revision = "test-calibrated",
            trustedBundledContent = true,
        )
        val (reporter, sensors) = buildReporter(profile) { helperReading.get() }
        val legacyTempCalls = mutableListOf<Float>()
        val legacyHumidityCalls = mutableListOf<Float>()
        val rig = rig(
            hasTemperature = reporter.hasTemperature(),
            hasHumidity = reporter.hasHumidity(),
            hasCht8305 = profile.hasCht8305,
            roomClimate = reporter::roomClimate,
        )
        try {
            rig.config.attachProfile(profile)
            rig.config.setRaw(requireNotNull(SettingsRegistry.spec("room_temp_offset")), "-0.5")

            assertFalse("TPA10 must never advertise legacy temperature entity", reporter.hasTemperature())
            assertFalse("TPA10 must never advertise legacy humidity entity", reporter.hasHumidity())
            val shape = rig.core.nativeChannelShape()
            assertTrue("room_temp" in shape.served)
            assertTrue("room_humidity" in shape.served)
            assertTrue("temperature" in shape.unsupported)
            assertTrue("humidity" in shape.unsupported)
            assertFalse("temperature" in shape.served)
            assertFalse("humidity" in shape.served)

            reporter.start(
                onLux = {},
                onProximity = { _, _, _ -> },
                onTemperature = { legacyTempCalls += it },
                onHumidity = { legacyHumidityCalls += it },
            )
            assertEquals(1, sensors.temperatureRegistrations)
            assertEquals(1, sensors.humidityRegistrations)

            // Uninitialized CHT8305 kernel sentinel (0 C / 0 %RH) must not publish bogus climate.
            sensors.emitTemperature(0f)
            sensors.emitHumidity(0f)
            assertNull(reporter.roomClimate())
            val uninitJson = JSONObject("{${reporter.valuesJson(null)}}")
            assertTrue(uninitJson.getJSONObject("temperature").isNull("c"))
            assertTrue(uninitJson.getJSONObject("humidity").isNull("pct"))

            // Real 0.01-scaled SensorManager events populate room_temp (with baseline + trim offset)
            // and room_humidity through PanelStateCore, and /api/v1/sensors reports source=android.
            sensors.emitTemperature(24.15f)
            sensors.emitHumidity(47.80f)
            val fallback = requireNotNull(reporter.roomClimate())
            assertEquals(24.15, fallback.tempC, 0.01)
            assertEquals(47.80, fallback.humidityPct, 0.01)

            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            assertTrue(runBlocking { rig.core.observeForNativeHello { true } })
            native.open(native.offer().descriptors, true)
            val report = JSONObject(requireNotNull(native.next(1, "session", 0)))
            native.onResult(PanelAssistantReportResult.Acknowledged(1, emptyMap()), 0)

            val byChannel = observationsByChannel(report)
            // 24.15 + (-1.5 profile baseline) + (-0.5 user trim) = 22.15 -> "22.2"
            assertEquals("22.2", byChannel.getValue("room_temp").get("value").toString())
            assertEquals("48", byChannel.getValue("room_humidity").get("value").toString())
            assertFalse("duplicate temperature channel must not be reported", "temperature" in byChannel)
            assertFalse("duplicate humidity channel must not be reported", "humidity" in byChannel)

            val liveJson = JSONObject("{${reporter.valuesJson(null)}}")
            assertEquals("android", liveJson.getJSONObject("temperature").getString("source"))
            assertEquals(24.15, liveJson.getJSONObject("temperature").getDouble("c"), 0.01)
            assertEquals("registered", liveJson.getJSONObject("temperature").getString("activation"))
            assertEquals("android", liveJson.getJSONObject("humidity").getString("source"))
            assertEquals(47.80, liveJson.getJSONObject("humidity").getDouble("pct"), 0.01)

            assertTrue("legacy temperature callback must stay silent", legacyTempCalls.isEmpty())
            assertTrue("legacy humidity callback must stay silent", legacyHumidityCalls.isEmpty())

            // Stopping SensorReporter clears captured fallback readings so stale data cannot leak.
            reporter.stop().get()
            assertNull(reporter.roomClimate())
        } finally {
            reporter.stop().get()
            rig.close()
            SystemClock.endSensorTest()
        }
    }

    @Test(timeout = 90_000) fun rootedTpa10PrefersHelperAndTransitionsCleanlyWhenHelperDisappearsOrRecovers() {
        SystemClock.beginSensorTest()
        val helperReading = AtomicReference<RoomClimate?>(RoomClimate(23.84, 58.95))
        val profile = BundledProfileFixtures.profile("tpa10")
        val (reporter, sensors) = buildReporter(profile) { helperReading.get() }
        val legacyTempCalls = mutableListOf<Float>()
        val legacyHumidityCalls = mutableListOf<Float>()
        val rig = rig(
            hasTemperature = reporter.hasTemperature(),
            hasHumidity = reporter.hasHumidity(),
            hasCht8305 = profile.hasCht8305,
            roomClimate = reporter::roomClimate,
        )
        try {
            rig.config.attachProfile(profile)
            reporter.start(
                onLux = {},
                onProximity = { _, _, _ -> },
                onTemperature = { legacyTempCalls += it },
                onHumidity = { legacyHumidityCalls += it },
            )
            sensors.emitTemperature(29.50f)
            sensors.emitHumidity(41.20f)

            // Rooted 2.6.8: helper reading always wins over concurrent SensorManager events.
            val rooted = requireNotNull(reporter.roomClimate())
            assertEquals(23.84, rooted.tempC, 0.0001)
            assertEquals(58.95, rooted.humidityPct, 0.0001)
            val rootedJson = JSONObject("{${reporter.valuesJson(helperReading.get())}}")
            assertEquals("helper", rootedJson.getJSONObject("temperature").getString("source"))
            assertEquals(23.84, rootedJson.getJSONObject("temperature").getDouble("c"), 0.001)
            assertEquals("helper", rootedJson.getJSONObject("humidity").getString("source"))
            assertEquals(58.95, rootedJson.getJSONObject("humidity").getDouble("pct"), 0.001)

            // Helper disappears -> falls back to live Android SensorManager readings.
            helperReading.set(null)
            val fallenBack = requireNotNull(reporter.roomClimate())
            assertEquals(29.50, fallenBack.tempC, 0.01)
            assertEquals(41.20, fallenBack.humidityPct, 0.01)
            val fallbackJson = JSONObject("{${reporter.valuesJson(null)}}")
            assertEquals("android", fallbackJson.getJSONObject("temperature").getString("source"))
            assertEquals(29.50, fallbackJson.getJSONObject("temperature").getDouble("c"), 0.01)

            // Helper recovers -> helper resumes authority immediately without duplicate entities.
            helperReading.set(RoomClimate(22.10, 52.00))
            val recovered = requireNotNull(reporter.roomClimate())
            assertEquals(22.10, recovered.tempC, 0.0001)
            assertEquals(52.00, recovered.humidityPct, 0.0001)

            assertFalse(reporter.hasTemperature())
            assertFalse(reporter.hasHumidity())
            assertTrue(legacyTempCalls.isEmpty())
            assertTrue(legacyHumidityCalls.isEmpty())
        } finally {
            reporter.stop().get()
            rig.close()
            SystemClock.endSensorTest()
        }
    }

    @Test fun nonFallbackCht8305ProfileNeverLeaksAndroidSensorManagerValuesWhenHelperAbsent() {
        SystemClock.beginSensorTest()
        val profile = BundledProfileFixtures.profile("s9e")
        assertTrue(profile.hasCht8305)
        assertFalse(profile.hasCht8305AndroidFallback)
        val (reporter, sensors) = buildReporter(profile) { null }
        try {
            reporter.start(onLux = {}, onProximity = { _, _, _ -> })
            sensors.emitTemperature(99.0f)
            sensors.emitHumidity(88.0f)

            assertNull("non-fallback CHT8305 profile must not use Android values", reporter.roomClimate())
            val json = JSONObject("{${reporter.valuesJson(null)}}")
            assertEquals("helper", json.getJSONObject("temperature").getString("source"))
            assertTrue(json.getJSONObject("temperature").isNull("c"))
            assertEquals("helper", json.getJSONObject("humidity").getString("source"))
            assertTrue(json.getJSONObject("humidity").isNull("pct"))
        } finally {
            reporter.stop().get()
            SystemClock.endSensorTest()
        }
    }

    private fun observationsByChannel(report: JSONObject): Map<String, JSONObject> {
        val array = report.getJSONArray("observations")
        return (0 until array.length()).map(array::getJSONObject).associateBy { it.getString("channel") }
    }

    private fun buildReporter(
        profile: DeviceProfile,
        readHelper: () -> RoomClimate?,
    ): Pair<SensorReporter, FakeSensorManager> {
        val sensors = FakeSensorManager(
            activates = true,
            hasProximity = true,
            hasTemperature = true,
            hasHumidity = true,
            hasLight = true,
        )
        val prefs = proxyPreferences()
        val files = scratchDirectory("tpa10-climate-fallback").toFile().also { it.deleteOnExit() }
        val context = FakeContext(files, prefs, sensors)
        val reporter = SensorReporter(
            context = context,
            config = newConfig(prefs, context.contentResolver),
            profile = profile,
            readHelperRoomClimate = readHelper,
        )
        return reporter to sensors
    }

    private class FakeContext(
        private val files: File,
        private val prefs: SharedPreferences,
        private val sensors: SensorManager,
    ) : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {}
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? =
            if (name == Context.SENSOR_SERVICE) sensors else null
        override fun getContentResolver(): ContentResolver = resolver
        override fun getNoBackupFilesDir(): File = files
        override fun getFilesDir(): File = files
        override fun getDatabasePath(name: String): File = File(files, name)
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageName(): String = "io.panelassistant.android"
    }

    private companion object {
        fun newConfig(prefs: SharedPreferences, resolver: ContentResolver): Config {
            val constructor = Config::class.java.declaredConstructors.single {
                it.parameterTypes.contentEquals(
                    arrayOf(
                        SharedPreferences::class.java,
                        ContentResolver::class.java,
                        SharedPreferences::class.java,
                        SharedPreferences::class.java,
                        Resources::class.java,
                    ),
                )
            }
            constructor.isAccessible = true
            return constructor.newInstance(prefs, resolver, prefs, prefs, null) as Config
        }

        fun proxyPreferences(): SharedPreferences {
            val values = ConcurrentHashMap<String, Any>()
            return Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAll" -> values.toMap()
                    "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" ->
                        values[args!![0] as String] ?: args[1]
                    "contains" -> values.containsKey(args!![0] as String)
                    "edit" -> editor(values)
                    else -> null
                }
            } as SharedPreferences
        }

        fun editor(values: MutableMap<String, Any>): SharedPreferences.Editor =
            Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                        val value = args!![1]
                        if (value == null) values.remove(args[0] as String) else values[args[0] as String] = value
                        proxy
                    }
                    "remove" -> { values.remove(args[0] as String); proxy }
                    "clear" -> { values.clear(); proxy }
                    "commit" -> true
                    else -> null
                }
            } as SharedPreferences.Editor
    }
}
