package io.panelassistant.android

import org.junit.Assert.assertThrows
import org.junit.Test

class ChurnTest {
    @Test
    fun aLevelThatFillsOnceIsFlat() {
        val pool = HashSet<Int>()
        Churn.assertFlat(200, Churn.Gauge("pool") { pool.size.toLong() }) { pool += it % 8 }
    }

    @Test
    fun oneKeptItemPerTenCyclesFails() {
        val kept = ArrayList<Int>()
        assertThrows(AssertionError::class.java) {
            Churn.assertFlat(200, Churn.Gauge("kept", allowance = 4) { kept.size.toLong() }) { if (it % 10 == 0) kept += it }
        }
    }
}
