package io.panelassistant.android.state

import io.panelassistant.android.PanelStatus
import io.panelassistant.android.PanelStatus.DashboardRecoveryState
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.WatchdogController
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant: a foreign dashboard that is dead at every observation is relaunched at most
 * [io.panelassistant.android.control.CrashLoopTracker.MAX_RELAUNCHES] times before the watchdog backs
 * off and the panel's health reports the external renderer as crash-looping — on the watchdog's real
 * cadence, however long each poll's probe and each relaunch take or however late the loop resumes: the budget
 * counts relaunches since the dashboard was last foreground and has no time term. A dashboard that comes back to the
 * foreground after each relaunch keeps its full retry budget and raises no warning.
 *
 * Drives the production WatchdogController poll loop, its recovery policy and SystemController's
 * APPSTATE and launch routes on virtual time; each fake probe and START advances the monotonic clock by
 * the case's duration, as the real helper calls do.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class WatchdogCrashLoopCadenceTest : PanelRuntimeRig() {
    @After fun clearStatus() = PanelStatus.clearExternalRecovery()

    private class Helper(private val state: (probe: Int) -> String) : Daemon {
        var probes = 0
        val starts = mutableListOf<String>()
        override fun available() = true
        override fun send(cmd: String): String? = when {
            cmd.startsWith("APPSTATE ") -> state(probes++)
            cmd.startsWith("START ") -> { starts += cmd; "OK" }
            else -> null
        }
        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult =
            send(cmd)?.let(DaemonLongResult::Reply) ?: DaemonLongResult.NotSubmitted
        override fun sendBytes(cmd: String): ByteArray? = null
    }

    private data class Case(
        val name: String,
        val probeMs: Long,
        val state: (probe: Int) -> String,
        val maxLaunches: Int?,
        val minLaunches: Int,
        val warned: Boolean,
        /** How long each START takes before the helper answers. */
        val startMs: Long = 0,
        /** How late the loop resumes after each poll, as a busy dispatcher or a paused process makes it. */
        val lateMs: Long = 0,
    )

    @Test fun aDashboardDeadAtEveryPollStopsBeingRelaunchedAndIsReported() {
        // Short enough that even the slowest case's clock (about 2.3 times virtual time) stays inside one 30 min back-off.
        val horizonMs = 12 * 60_000L
        val cases = listOf(
            Case("always dead, instant probe", 0, { "DEAD" }, maxLaunches = 4, minLaunches = 4, warned = true),
            Case("always dead, 5 s probe", 5_000, { "DEAD" }, maxLaunches = 4, minLaunches = 4, warned = true),
            Case("always dead, probe at its 30 s timeout", 30_000, { "DEAD" }, maxLaunches = 4, minLaunches = 4, warned = true),
            Case("always dead, 29 s DEAD replies and a 10 s START", 29_000, { "DEAD" }, startMs = 10_000, maxLaunches = 4, minLaunches = 4, warned = true),
            Case("always dead, probe and START both at their timeouts", 30_000, { "DEAD" }, startMs = 30_000, maxLaunches = 4, minLaunches = 4, warned = true),
            Case("always dead, 29.9 s probes, a 25 s START and 3 s late resumes", 29_900, { "DEAD" }, startMs = 25_000, lateMs = 3_000, maxLaunches = 4, minLaunches = 4, warned = true),
            // Control: dead twice, relaunched, then seen in the foreground; every crash is a fresh one.
            Case("recovers after each relaunch", 0, { if (it % 3 == 2) "FG" else "DEAD" }, maxLaunches = null, minLaunches = 6, warned = false),
        )
        for (case in cases) {
            val rig = rig()
            try {
                rig.config.setDashboardPackage(WALLBOARD)
                val helper = Helper(case.state)
                val system = SystemController(
                    FakeSystemEnv(installed = setOf(WALLBOARD), launchers = mapOf(WALLBOARD to COMPONENT)),
                    FakeRootShell(runResult = false), helper, acquireHomeLock = { AutoCloseable {} },
                )
                val virtual = TestScope()
                val watchdog = WatchdogController(
                    system, rig.config, scope = virtual,
                    clock = { virtual.testScheduler.currentTime + helper.probes * (case.probeMs + case.lateMs) + helper.starts.size * case.startMs },
                )
                watchdog.apply(true)
                virtual.advanceTimeBy(horizonMs)
                virtual.runCurrent()
                val launches = helper.starts.size
                val state = PanelStatus.dashboardRecoveryState(WALLBOARD, "io.panelassistant.android", 0L)
                watchdog.stop()

                case.maxLaunches?.let { assertTrue("${case.name}: $launches relaunches in 12 min", launches <= it) }
                assertTrue("${case.name}: $launches relaunches in 12 min", launches >= case.minLaunches)
                assertEquals(
                    case.name,
                    if (case.warned) DashboardRecoveryState.EXTERNAL_RENDERER else DashboardRecoveryState.NONE,
                    state,
                )
            } finally {
                rig.close()
            }
        }
    }

    private companion object {
        const val WALLBOARD = "com.example.wallboard"
        const val COMPONENT = "com.example.wallboard/.Main"
    }
}
