package io.panelassistant.android.control

import io.panelassistant.android.control.VolumeController.Companion.indexFor
import io.panelassistant.android.control.VolumeController.Companion.percentOf
import org.junit.Assert.assertEquals
import org.junit.Test

/** Home Assistant sets the panel volume as a percent and reads it back as one; a step must survive both. */
class VolumeControllerStepTest {
    @Test fun everyStepReadsBackAsTheSameStep() {
        for (max in listOf(7, 15, 25, 100)) {
            for (step in 0..max) {
                assertEquals("step $step of $max", step, indexFor(percentOf(step, max), max))
            }
        }
    }

    @Test fun aLevelSetAgainAfterADuckLandsWhereItWas() {
        // The room duck stores the level it read (0.33) and sets it back as 33%.
        assertEquals(5, indexFor(33, 15))
        assertEquals(33, percentOf(5, 15))
    }

    @Test fun theEndsStayTheEnds() {
        assertEquals(0, indexFor(0, 15))
        assertEquals(15, indexFor(100, 15))
        assertEquals(15, indexFor(140, 15))
        assertEquals(0, indexFor(-5, 15))
        assertEquals(100, percentOf(15, 15))
        assertEquals(0, percentOf(3, 0))
    }
}
