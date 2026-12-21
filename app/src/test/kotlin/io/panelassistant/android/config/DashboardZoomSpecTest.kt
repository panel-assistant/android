package io.panelassistant.android.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Pins the dashboard-zoom setting's contract: a visible, tunable INT % on the Dashboard card that
 *  defaults to 100 (HA Companion parity) and can be enabled on the device page. */
class DashboardZoomSpecTest {
    private val spec = SettingsRegistry.spec("dashboard_zoom")

    // The browser enforces `step` as a validity grid from `min`; a 10 % grid refused 96 (2026-10-02).
    @Test fun anyWholePercentageIsOnTheGrid() =
        assertEquals("any whole percentage between 90 and 100 must be offered", 1.0, spec!!.step)

    @Test fun zoomIsAnOptionalPercentage() {
        val zoom = requireNotNull(spec)
        val entity = requireNotNull(zoom.ha)
        assertFalse(zoom.haExposedByDefault)
        assertEquals("dashboard_zoom", entity.channel)
        assertEquals("number", entity.component)
        assertEquals("%", entity.facts.unit)
        assertEquals(50, entity.facts.min)
        assertEquals(300, entity.facts.max)
        assertEquals(1, entity.facts.step)
    }
}
