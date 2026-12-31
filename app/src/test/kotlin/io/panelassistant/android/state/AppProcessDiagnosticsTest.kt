package io.panelassistant.android.state

import android.app.ApplicationExitInfo
import io.panelassistant.android.AppProcessDiagnostics
import io.panelassistant.android.state.StateConverger.NoReadingReason
import io.panelassistant.android.state.StateConverger.Observation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class AppProcessDiagnosticsTest : PanelRuntimeRig() {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyTheLastProcessCanExplainAnExit() {
        val file = folder.newFile()
        assertNull(AppProcessDiagnostics.rotate(file, 42, 1000))
        val previous = requireNotNull(AppProcessDiagnostics.rotate(file, 43, 2000))
        fun exit(code: Int, pid: Int = 42, at: Long = 1500) =
            AppProcessDiagnostics.reason(previous, 2000, pid, at, code)
        assertEquals("App update", exit(ApplicationExitInfo.REASON_PACKAGE_UPDATED))
        assertEquals("Crash", exit(ApplicationExitInfo.REASON_CRASH))
        assertEquals("Crash", exit(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertEquals("Not responding", exit(ApplicationExitInfo.REASON_ANR))
        assertEquals("Low memory", exit(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertNull(exit(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertNull(exit(ApplicationExitInfo.REASON_CRASH, pid = 41))
        assertNull(exit(ApplicationExitInfo.REASON_CRASH, at = 999))
        assertNull(exit(ApplicationExitInfo.REASON_CRASH, at = 2000))
        val next = requireNotNull(AppProcessDiagnostics.rotate(file, 44, 3000))
        assertNull(AppProcessDiagnostics.reason(next, 3000, 42, 1500, ApplicationExitInfo.REASON_CRASH))
    }

    @Test fun activityAndSessionRebuildsKeepTheProcessSnapshot() {
        var reads = 0
        val process = AppProcessDiagnostics(1000) { reads++; "Crash" }
        repeat(2) {
            val rig = rig(processDiagnostics = process)
            try {
                val states = mutableMapOf<String, Observation>()
                rig.core.addStateSink { key, state -> states[key] = state }
                assertTrue("diag_app_exit" in rig.core.nativeChannelShape().served)
                for (key in listOf("diag_app_start", "diag_app_exit")) {
                    rig.core.reconcile(key)
                    assertEquals(Observation.NoReading(NoReadingReason.NOT_SHARED), states[key])
                    assertEquals(it, reads)
                    rig.config.setHaExposed(key, true)
                }
                repeat(2) {
                    states.clear()
                    rig.core.reconcile("diag_app_start")
                    rig.core.reconcile("diag_app_exit")
                    assertEquals(Observation.Known("1970-01-01T00:00:01Z"), states["diag_app_start"])
                    assertEquals(Observation.Known("Crash"), states["diag_app_exit"])
                }
                assertEquals(1, reads)
            } finally { rig.close() }
        }
    }

    @Test fun newProcessAndDeviceBootReplaceStartAndClearUnprovenExit() {
        for (process in listOf(AppProcessDiagnostics(2000) { null }, AppProcessDiagnostics(3000))) {
            val rig = rig(processDiagnostics = process)
            try {
                val states = mutableMapOf<String, Observation>()
                rig.core.addStateSink { key, state -> states[key] = state }
                for (key in listOf("diag_app_start", "diag_app_exit")) {
                    rig.config.setHaExposed(key, true)
                    rig.core.reconcile(key)
                }
                val supported = "diag_app_exit" in rig.core.nativeChannelShape().served
                assertEquals(process.supportsExit, supported)
                val second = if (supported) 2 else 3
                assertEquals(Observation.Known("1970-01-01T00:00:0${second}Z"), states["diag_app_start"])
                assertEquals(Observation.NoReading(NoReadingReason.NOT_READABLE), states["diag_app_exit"])
            } finally { rig.close() }
        }
    }
}
