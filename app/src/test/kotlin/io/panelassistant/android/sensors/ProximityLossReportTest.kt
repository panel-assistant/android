package io.panelassistant.android.sensors

import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.SystemClock
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A proximity source that loses its proof of freshness reports unavailable from the service-owned reporter, through
 * the callback the service gives it, into the state owner. Home Assistant must stop showing the last presence and
 * level at once, keep them cleared through an audit, and take a recovered source's next reading.
 */
internal class ProximityLossReportTest : PanelRuntimeRig() {
    private class Row(val name: String, val drive: (ProximitySensorManager) -> Unit, val expected: Map<String, Observation.Reportable>)

    @Test fun aLostProximitySourceStopsReportingItsLastReadingAtOnce() {
        val noReading = Observation.NoReading(NoReadingReason.WAITING)
        val cleared = mapOf("proximity" to noReading, "proximity_level" to noReading)
        val clear = mapOf("proximity" to Observation.Known("OFF"), "proximity_level" to Observation.Known("0"))
        val rows = listOf(
            Row("the HAL falls silent after a hand", { hal -> hand(hal); advance(65_000) }, cleared),
            Row("an invalid reading after a hand", { hal -> hand(hal); hal.emit(Float.NaN) }, cleared),
            Row("the hand leaves after a silent loss", { hal ->
                hand(hal); advance(65_000)
                // Re-pair the timestamp gate after the virtual clock jump, then the fresh change.
                hal.emit(1f); advance(1); hal.emit(0f); advance(CLEAR_WAIT_MS)
            }, clear),
            Row("control: the hand leaves", { hal -> hand(hal); hal.emit(0f); advance(CLEAR_WAIT_MS) }, clear),
        )
        val failures = rows.mapNotNull { row -> runRow(row)?.let { "${row.name}: $it" } }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** Seen on a wall display: about six flips a second for hours, each one a history row in Home Assistant. */
    @Test fun aReadingThatKeepsFlippingIsOnePresence() {
        SystemClock.beginSensorTest()
        val rig = rig()
        val hal = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        val reporter = proximityReporter(hal)
        try {
            val reported = mutableListOf<Observation.Reportable>()
            rig.core.addStateSink { channel, observation -> if (channel == "proximity") reported += observation }
            reporter.start(onLux = {}, onProximity = { near, level, reportMask -> rig.core.publishProximity(near, level, reportMask) })
            advance(0)
            repeat(8) { hal.emit(0f); advance(1) }
            reported.clear()
            repeat(100) { hal.emit(1f); advance(150); hal.emit(0f); advance(150) }
            assertEquals(listOf(Observation.Known("ON")), reported)
            // The last reading was clear, 150 ms ago, and the source is silent from here, so only the hold can end it.
            advance(4_800)
            assertEquals("just before 5 s", listOf(Observation.Known("ON")), reported)
            advance(CLEAR_WAIT_MS - 4_800)
            assertEquals(listOf(Observation.Known("ON"), Observation.Known("OFF")), reported)
        } finally {
            runCatching { reporter.stop().get() }
            rig.close()
            SystemClock.endSensorTest()
        }
    }

    private fun runRow(row: Row): String? {
        SystemClock.beginSensorTest()
        val rig = rig()
        val hal = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        val reporter = proximityReporter(hal)
        try {
            val latest = linkedMapOf<String, Observation.Reportable>()
            rig.core.addStateSink { channel, observation ->
                if (channel == "proximity" || channel == "proximity_level") synchronized(latest) { latest[channel] = observation }
            }
            // The service's forwarding: the reporter's mask goes straight to the state owner.
            reporter.start(onLux = {}, onProximity = { near, level, reportMask -> rig.core.publishProximity(near, level, reportMask) })
            advance(0)
            row.drive(hal)
            val immediate = synchronized(latest) { latest.toMap() }
            if (immediate != row.expected) return "the reporter left Home Assistant at $immediate"
            synchronized(latest) { latest.clear() }
            rig.core.reconcileAll()
            val audited = synchronized(latest) { latest.toMap() }
            if (audited.any { (channel, observation) -> row.expected[channel] != observation }) return "the audit reported $audited"
            return null
        } finally {
            runCatching { reporter.stop().get() }
            rig.close()
            SystemClock.endSensorTest()
        }
    }

    private companion object {
        /** Past the time a clear reading must last, plus one tick of the reporter. */
        const val CLEAR_WAIT_MS = 5_200L

        fun advance(millis: Long) = SystemClock.advanceSensorTest(millis)

        /** Dense clear counts, then a hand: available and near, as the liveness fixture establishes it. */
        fun hand(hal: ProximitySensorManager) {
            repeat(8) { hal.emit(0f); advance(1) }
            advance(1)
            hal.emit(1f)
            advance(1)
        }
    }
}
