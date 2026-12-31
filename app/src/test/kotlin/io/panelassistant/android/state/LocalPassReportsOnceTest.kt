package io.panelassistant.android.state

import io.panelassistant.android.PanelStateCore
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One local pass sends Home Assistant each channel's reading once: a second copy becomes a second history row, and a
 * missing one starves the history refresh Panel Assistant drives from these reports.
 */
internal class LocalPassReportsOnceTest : PanelRuntimeRig() {
    @Test(timeout = 90_000) fun aPassSendsEveryExposedChannelOnce() = eachPassSendsEveryChannelOnce(exposed = true)

    @Test(timeout = 90_000) fun aPassSendsEveryUnexposedChannelOnce() = eachPassSendsEveryChannelOnce(exposed = false)

    private fun eachPassSendsEveryChannelOnce(exposed: Boolean) {
        val rig = rig(hasCht8305 = true, cpuGovernor = "schedutil", configure = { config ->
            (PanelStateCore.DIAG_KEYS + PanelStateCore.ROOM_KEYS + SENSORS).forEach { config.setHaExposed(it, exposed) }
        })
        try {
            rig.audio.percent = 40
            rig.start()
            val session = PromptSession(rig)
            pass(rig)
            session.synchronise()

            session.clear()
            pass(rig)
            assertEveryChannelOnce("an unchanged pass", rig, session)

            session.clear()
            // A step small enough to count as settled at once, so this pass adopts it.
            rig.audio.percent = 44
            rig.metrics.governor = "performance"
            pass(rig)
            assertEveryChannelOnce("a pass that finds local changes", rig, session)
            assertEquals(44, session.sent.single { it.getString("channel") == "volume" }.getInt("value"))
        } finally { rig.close() }
    }

    /** A lived-in room moves a report step about once a second; Home Assistant gets one level a minute. */
    @Test fun roomNoiseReportsItsLatestLevelOncePerPassAndStopsAtOnce() {
        val rig = rig(configure = { config ->
            config.setRaw(requireNotNull(SettingsRegistry.spec("room_noise_sensor")), "true")
            config.setHaExposed("room_noise_level", true)
        })
        try {
            rig.start()
            // The first pass finds the panel's microphone; until then the reading is unavailable.
            pass(rig)
            val seen = mutableListOf<Observation.Reportable>()
            rig.core.addStateSink { channel, observation -> if (channel == "room_noise_level") seen += observation }
            rig.core.publishRoomNoise(0)
            assertEquals("the first level", listOf(Observation.Known("0")), seen)
            for (db in 1..59) rig.core.publishRoomNoise(db * 7 % 40)
            assertEquals("changes between passes", listOf(Observation.Known("0")), seen)
            pass(rig)
            assertEquals("the pass", listOf(Observation.Known("0"), Observation.Known("13")), seen)
            rig.core.publishRoomNoise(null)
            val waiting = Observation.NoReading(NoReadingReason.WAITING)
            assertEquals("the sensor stopping", listOf(Observation.Known("0"), Observation.Known("13"), waiting), seen)
        } finally { rig.close() }
    }

    private fun pass(rig: Rig) {
        rig.core.requestLocalObservation { true }
        drainStatePump()
    }

    private fun assertEveryChannelOnce(pass: String, rig: Rig, session: PromptSession) {
        val registered = rig.core.stateChannelKeys()
        assertCounts("$pass, observed", registered, session.observed)
        // A channel this panel has not proven it has, such as a battery, is observed but never sent.
        assertCounts("$pass, sent", registered.intersect(session.described), session.sent.map { it.getString("channel") })
    }

    private fun assertCounts(message: String, expected: Set<String>, actual: List<String>) = assertEquals(
        message,
        expected.associateWith { 1 }.toSortedMap(),
        actual.groupingBy { it }.eachCount().toSortedMap(),
    )

    /**
     * A session that sends and is answered as soon as each observation is recorded, as on a fast network, so nothing the
     * pass repeats is conflated away. [observed] holds every observation the pass made and [sent] every one put on the wire.
     */
    private class PromptSession(rig: Rig) {
        val observed = mutableListOf<String>()
        val sent = mutableListOf<JSONObject>()
        lateinit var described: Set<String>
            private set
        private val reporter = PanelAssistantStateReporter(log = {})
        private var id = 1L

        init {
            rig.core.addStateSink(reporter.bindShape(rig.core::nativeChannelShape))
            rig.core.addStateSink { channel, _ ->
                observed += channel
                send()
            }
        }

        fun synchronise() {
            val descriptors = reporter.offer().descriptors
            described = descriptors.map { it.channel }.toSet()
            reporter.open(descriptors, unknownGranted = true)
            while (send()) Unit
            assertTrue(reporter.fullSyncComplete())
        }

        fun clear() {
            observed.clear()
            sent.clear()
        }

        private fun send(): Boolean {
            val message = JSONObject(reporter.next(id, "session", 0L) ?: return false)
            val observations = message.getJSONArray("observations")
            for (i in 0 until observations.length()) sent += observations.getJSONObject(i)
            reporter.onResult(PanelAssistantReportResult.Acknowledged(id++, emptyMap()), 0L)
            return true
        }
    }

    private companion object {
        val SENSORS = listOf(
            "illuminance", "room_noise_level", "proximity", "proximity_level", "temperature", "humidity", "auto_sleep_activity",
        )
    }
}
