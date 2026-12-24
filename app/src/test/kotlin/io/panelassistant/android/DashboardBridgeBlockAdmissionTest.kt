package io.panelassistant.android

import android.os.Handler
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.DashboardRendererRig.Companion.allocate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import io.panelassistant.android.testsupport.TestSources
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A bridge-phase block (the secure listener cannot attach, or the frontend handshake was missed)
 * replaces the admission verdict with BLOCKED, so the compatibility pass that admitted the URL must stop
 * standing: a relaunch reuses a standing admission instead of re-admitting, and status then keeps naming
 * the block over a dashboard that rendered. The activity's `showDashboardBlocked` is the one route that
 * withdraws it, so every bridge-phase block must go through it; `host.block` is that route from outside the
 * activity.
 *
 * Source-text reason for the routing check: the route is unreachable on the JVM: every way in passes it
 * `getString(...)`, which the mockable android.jar answers with null, and Kotlin's call-site non-null
 * check throws before the block route is entered, on the base and on the fix alike. The route itself
 * runs, so what the withdrawal changes is checked by behaviour.
 */
class DashboardBridgeBlockAdmissionTest {
    @Test fun everyBridgePhaseBlockWithdrawsTheStandingAdmission() {
        // BRIDGE_UNAVAILABLE is an admission verdict: nothing stands to withdraw when it is drawn.
        val bridgePhase = setOf(AdmissionOutcome.BRIDGE_ATTACH_FAILED.name, AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED.name)
        val drawing = Regex("""\b(show\w*Block\w*|host\.block)\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*?\bAdmissionOutcome\.(\w+)""")
        val drawnBy = TestSources.productionCode().values
            .flatMap { code -> drawing.findAll(code).map { it.groupValues[2] to it.groupValues[1] }.toList() }
            .filter { (outcome, _) -> outcome in bridgePhase }.toSet()
        assertEquals(
            "the routes that draw each bridge-phase block",
            bridgePhase.map { it to "host.block" }.toSet() + (AdmissionOutcome.BRIDGE_ATTACH_FAILED.name to "showDashboardBlocked"),
            drawnBy,
        )
        val hosts = Regex("""override fun block\([^)]*\)\s*([^(]*)\(""").findAll(TestSources.productionCode().values.joinToString("\n"))
        assertEquals("where every host.block goes", setOf("= showDashboardBlocked"), hosts.map { it.groupValues[1] }.toSet())
    }

    /**
     * A dashboard build that arrives after the block (a home dashboard answer still in flight, or the launch
     * accelerator) must wait for a fresh admission. Building on the old one put a dashboard on screen while
     * status still named the block.
     */
    @Test fun aDashboardBuildAfterABridgeBlockWaitsForAFreshAdmission() = DashboardRendererRig().use { rig ->
        RendererAdmissionRuntime.reset()
        try {
            rig.show(RecordingWebView("$HA/lovelace"))
            rig.admitted("lovelace")
            rig.phase = RendererPhase.CONNECTED
            rig.set("statusScreens", statusScreensFor(rig))
            val generation = rig.generation

            // The screen records the block for status, then cannot draw it: the mockable jar has no strings.
            runCatching { rig.call("showDashboardBlocked", "title", "detail", AdmissionOutcome.BRIDGE_ATTACH_FAILED) }
            rig.call("buildCompatibleAndLoad", rig.config, "lovelace")

            assertEquals("status names the block", RendererAdmissionState.BLOCKED, RendererAdmissionRuntime.current()?.record?.state)
            assertEquals("no dashboard was built over the block", generation, rig.generation)
        } finally {
            RendererAdmissionRuntime.reset()
        }
    }

    /** The rig's status screens have no host; the block screen needs one to record its verdict. */
    private fun statusScreensFor(rig: DashboardRendererRig) = DashboardStatusScreens(
        allocate(AppCompatActivity::class.java),
        allocate(Handler::class.java),
        CoroutineScope(Dispatchers.Unconfined),
        rig.get("admissionRetryPolicy") as AdmissionRetryPolicy,
        rig.page,
        object : DashboardStatusScreens.Host {
            override fun teardownWeb() = Unit
            override fun detachLifecycleBar() = Unit
            override fun activeNetworkPresent() = true
            override fun retryAdmission(resetBackoff: Boolean) = Unit
            override fun onAdmissionRetryDue() = Unit
            override fun redrawCoverPage() = Unit
        },
    )
}
