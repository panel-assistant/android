package io.panelassistant.android.state

import io.panelassistant.android.PanelStatus
import io.panelassistant.android.PanelStatus.DashboardRecoveryState
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.WatchdogController
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class WatchdogReinstallationTest : PanelRuntimeRig() {
    @Test fun unavailablePackageDoesNotExhaustLaunches() {
        val pkg = "com.example.wallboard"
        val component = "$pkg/.Main"
        val probe = "APPSTATE $pkg"
        val launch = "START $component"
        fun reinstall(absentMinutes: Int): Pair<Int, DashboardRecoveryState> {
            val panel = rig()
            val env = FakeSystemEnv()
            val helper = FakeDaemon(mapOf(probe to "DEAD", launch to "OK"))
            val system = SystemController(env, FakeRootShell(runResult = false), helper, acquireHomeLock = { AutoCloseable {} })
            val time = TestScope()
            val watchdog = WatchdogController(system, panel.config, scope = time, clock = { time.testScheduler.currentTime })
            try {
                panel.config.setDashboardPackage(pkg)
                watchdog.apply(true)
                time.advanceTimeBy(absentMinutes * 60_000L)
                time.runCurrent()
                assertEquals(List(2 * absentMinutes) { probe }, helper.sent)
                assertTrue(env.directStarts.isEmpty())
                env.installed = setOf(pkg)
                env.launchers = mapOf(pkg to component)
                time.advanceTimeBy(60_000L)
                time.runCurrent()
                assertEquals(2 * absentMinutes + 2, helper.sent.count { it == probe })
                return helper.sent.count { it == launch } to PanelStatus.dashboardRecoveryState(pkg, env.ownPackage, 0L)
            } finally {
                watchdog.stop()
                panel.close()
            }
        }
        val healthy = 1 to DashboardRecoveryState.NONE
        assertEquals("one minute absent", healthy, reinstall(1))
        assertEquals("five minutes absent", healthy, reinstall(5))
    }
}
