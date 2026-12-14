package io.panelassistant.android.sensors

import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A learned proximity source that loses its proof of freshness reports unavailable through the report gate into the
 * state owner. Home Assistant must stop showing the last presence and level at once, keep them cleared through an
 * audit, and take a recovered source's next reading.
 */
internal class ProximityLossReportTest : PanelRuntimeRig() {
    private data class Sample(val near: Boolean?, val level: Int?)

    private data class Row(
        val name: String,
        val samples: List<Sample>,
        val expectedAfterLast: List<Pair<String, Observation.Reportable>>,
    )

    @Test fun aLostProximitySourceStopsReportingItsLastReadingAtOnce() {
        val noReading = Observation.NoReading(NoReadingReason.WAITING)
        val rows = listOf(
            Row("loss after a reading", listOf(Sample(true, 70), Sample(null, null)),
                listOf("proximity" to noReading, "proximity_level" to noReading)),
            Row("recovery after a loss", listOf(Sample(true, 70), Sample(null, null), Sample(false, 20)),
                listOf("proximity" to Observation.Known("OFF"), "proximity_level" to Observation.Known("20"))),
            Row("control: a reading after a reading", listOf(Sample(true, 70), Sample(false, 20)),
                listOf("proximity" to Observation.Known("OFF"), "proximity_level" to Observation.Known("20"))),
        )
        val failures = rows.mapNotNull { row -> runRow(row)?.let { "${row.name}: $it" } }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun runRow(row: Row): String? {
        val rig = rig()
        try {
            val seen = mutableListOf<Pair<String, Observation.Reportable>>()
            rig.core.addStateSink { channel, observation ->
                if (channel == "proximity" || channel == "proximity_level") synchronized(seen) { seen += channel to observation }
            }
            // The calibration runtime's own gate and callback: SensorReporter hands its mask straight to the state owner.
            val gate = ProximityReportGate(densePresenceStabilityMs = 0)
            row.samples.forEachIndexed { index, sample ->
                synchronized(seen) { seen.clear() }
                val mask = gate.project(sample.near, sample.level, now = index * 60_000L, sparseReporting = true)
                rig.core.publishProximity(sample.near, sample.level, mask)
            }
            val immediate = synchronized(seen) { seen.toList() }
            if (immediate != row.expectedAfterLast) return "after the last sample reported $immediate"
            synchronized(seen) { seen.clear() }
            rig.core.reconcileAll()
            val audited = synchronized(seen) { seen.toList() }
            if (audited != row.expectedAfterLast) return "the audit reported $audited"
            return null
        } finally {
            rig.close()
        }
    }
}
