package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.SystemClock
import io.panelassistant.android.MdnsAdvertiser
import io.panelassistant.android.PaneldService
import io.panelassistant.android.ServiceDiagnostics
import io.panelassistant.android.ServiceDisplay
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.requestLocalObservation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.ServiceRuntimeOwner
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A light sensor that only speaks when the light changes says nothing more once a room is dark, so its last reading
 * must still reach Home Assistant. Driven from Android's sensor callback, through the service's own sensor wiring and
 * the state core, to the report the panel sends Home Assistant.
 */
internal class LightReportAfterDarkTest : PanelRuntimeRig() {
    @Test fun aLampThatFadesOffInASecondLeavesHomeAssistantDark() = panel {
        lampFadesOff(lastStepMs = 1_000L)
        advance(13_000L)
        assertHomeAssistantShows("150")
        advance(2_000L)
        assertHomeAssistantShows("2")
    }

    @Test fun theLastReadingWinsWithoutPushingTheWaitBack() = panel {
        lampFadesOff(lastStepMs = 1_000L)
        advance(10_000L)
        light(8f)
        advance(5_000L)
        assertHomeAssistantShows("8")
    }

    @Test fun aBriefDipThatReturnsToTheReportedLevelIsCancelled() = panel {
        lampFadesOff(lastStepMs = 1_000L)
        light(150f)
        night()
        assertHomeAssistantShows("150")
    }

    /** Control: the same readings, with the last one far enough behind the one before it. */
    @Test fun aLampThatFadesOffSlowlyLeavesHomeAssistantDark() = panel {
        lampFadesOff(lastStepMs = 20_000L)
        night()
        assertHomeAssistantShows("2")
    }

    @Test fun sharingTheSensorAgainInADarkRoomReportsTheDark() = panel {
        lampOn()
        share(false)
        assertHomeAssistantShows("not_shared")
        light(2f)
        assertHomeAssistantShows("not_shared")
        share(true)
        night()
        assertHomeAssistantShows("2")
    }

    @Test fun resumingSharingPicksUpSmallChangesBelowTheReportThreshold() = panel {
        lampOn()
        share(false)
        light(315f)
        share(true)
        assertHomeAssistantShows("315")
        // A drop of more than 20% from the shared value, but less than 20% from the original.
        light(245f)
        advance(16_000L)
        assertHomeAssistantShows("245")
    }

    @Test fun resumingSharingTakesTheLatestReadingEvenDuringTheReportWait() = panel {
        light(300f)
        assertHomeAssistantShows("300")
        share(false)
        light(2f)
        share(true)
        assertHomeAssistantShows("2")
        light(300f)
        advance(16_000L)
        assertHomeAssistantShows("300")
    }

    /** Control: the same steps, with the lamp off before sharing stops. */
    @Test fun sharingTheSensorAgainAfterAnUnchangedRoomReportsTheDark() = panel {
        lampOn()
        light(2f)
        assertHomeAssistantShows("2")
        share(false)
        assertHomeAssistantShows("not_shared")
        share(true)
        night()
        assertHomeAssistantShows("2")
    }

    private fun Panel.lampOn() {
        light(300f)
        assertHomeAssistantShows("300")
        advance(5 * 60_000L)
    }

    private fun Panel.lampFadesOff(lastStepMs: Long) {
        lampOn()
        light(150f)
        assertHomeAssistantShows("150")
        advance(lastStepMs)
        light(2f)
    }

    private fun panel(play: Panel.() -> Unit) {
        SystemClock.beginSensorTest()
        try {
            val panel = Panel()
            try { panel.play() } finally { panel.close() }
        } finally { SystemClock.endSensorTest() }
    }

    /** The service's sensor owner over a scripted Android light sensor, and Home Assistant's side of the session. */
    private inner class Panel {
        private val rig: Rig = this@LightReportAfterDarkTest.rig(configure = { it.setAutoBrightness(true) })
        private val hal = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE, withLight = true)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val boundary = ServiceTeardownBoundary()
        private val runtime = ServiceRuntimeOwner(
            initial = PaneldService.NetworkRuntime(
                rig.core, rig.commands,
                MdnsAdvertiser(ContextWrapper(null), rig.config, runtimePanelId = "light", runtimeFriendlyName = "Light"),
            ),
            threadName = "light-report-runtime",
        )
        private val reporter =
            SensorReporter(SensorContext(rig.tmp, hal), rig.config, fakeProfile(id = "generic", proximityDeclared = false))
        private val display = ServiceDisplay(
            service = ContextWrapper(null), scope = scope, teardownBoundary = boundary, config = { rig.config },
            profile = { unused() }, runtime = { runtime }, runtimeInstalled = { true }, liveSettingAuthority = { unused() },
            haLinks = { unused() }, sensors = { reporter }, sensorsReady = { true }, controls = { unused() },
        )
        private val diagnostics = ServiceDiagnostics(
            service = ContextWrapper(null), scope = scope, teardownBoundary = boundary, config = { rig.config },
            profile = { unused() }, runtime = { runtime }, server = { unused() }, displayPower = { display },
            controls = { unused() }, voiceAudio = { unused() },
        )
        private val native = PanelAssistantStateReporter(log = {})
        private var messages = 0L
        private var shown = "nothing"

        init {
            // Built by the service from Android parts this JVM has not got.
            field(display, "autoBright", requireNotNull(rig.automatic))
            field(diagnostics, "sensors", reporter)
            assertTrue(runtime.start { it.core.start() }.get(10, TimeUnit.SECONDS))
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            assertTrue(runBlocking { rig.core.observeForNativeHello { true } })
            native.open(native.offer().descriptors, unknownGranted = true)
            diagnostics.startSensors()
            advance(1_000L)
        }

        fun light(lux: Float) {
            hal.emitLight(lux)
            val live = JSONObject("{${reporter.valuesJson(null)}}").getJSONObject("light").getDouble("lux")
            assertEquals("the panel itself reads the sensor", lux.toDouble(), live, 0.01)
        }

        fun advance(millis: Long) = SystemClock.advanceSensorTest(millis)

        /** What saving the sensor's share choice on the settings page does. */
        fun share(on: Boolean) {
            rig.config.setHaExposed("illuminance", on)
            rig.core.publishConfigurationChanges(setOf("ha_expose_illuminance"))
            drainStatePump()
        }

        /** Two minute passes with the light steady and the sensor silent. */
        fun night() = repeat(2) {
            advance(60_000L)
            requestLocalObservation(runtime) { it.core }
            drainStatePump()
            receive()
        }

        fun assertHomeAssistantShows(expected: String) {
            awaitCondition { receive(); shown == expected }
            assertEquals("illuminance in Home Assistant", expected, shown)
        }

        /** Home Assistant takes and acknowledges everything the panel has to send. */
        private fun receive() {
            while (true) {
                val message = JSONObject(native.next(++messages, "session", 0L) ?: return)
                native.onResult(PanelAssistantReportResult.Acknowledged(messages, emptyMap()), 0L)
                val observations = message.optJSONArray("observations") ?: continue
                (0 until observations.length()).map(observations::getJSONObject)
                    .firstOrNull { it.getString("channel") == "illuminance" }
                    ?.let { shown = if (it.has("value")) it.get("value").toString() else it.optString("reason", "unavailable") }
            }
        }

        fun close() {
            boundary.markStopping()
            diagnostics.lightPublisher.close()
            runCatching { reporter.stop().get() }
            runtime.shutdown(5_000L) {}
            rig.close()
            scope.cancel()
        }

        private fun unused(): Nothing = error("this service part is not under test")

        private fun field(owner: Any, name: String, value: Any) =
            owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(owner, value)
    }

    private class SensorContext(private val files: File, private val sensors: ProximitySensorManager) : ContextWrapper(null) {
        private val prefs: SharedPreferences = memoryPreferences()
        private val resolver = object : ContentResolver(null) {}
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
        override fun getContentResolver(): ContentResolver = resolver
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = files
        override fun getDatabasePath(name: String): File = File(files, name)
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageName(): String = "io.panelassistant.android"
    }
}
