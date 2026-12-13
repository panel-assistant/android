package io.panelassistant.android

import io.panelassistant.android.DashboardRendererRig.Companion.HA
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Idle return through the activity: its tick, the bus navigate it sends and the frontend's answer. Home is a
 * dashboard root whose first view the frontend shows at another path (PA-528846), so only the answer and
 * the route the page settled on can tell the panel it is home.
 */
class DashboardIdleReturnActivityTest {
    private val rig = DashboardRendererRig()

    @Before fun idle() {
        rig.show(RecordingWebView("$HA/dashboard-nspanel/0"))
        rig.admitted("dashboard-nspanel")
        rig.phase = RendererPhase.CONNECTED
        rig.config.edit { putInt("dashboard_idle_return_min", 2) }
        rig.set("idleUnresolvedNotice", DashboardIdleReturnPolicy.UnresolvedNotice())
        rig.set("idleReturnLatch", DashboardIdleReturnPolicy.ReturnLatch())
        rig.set("lastTouchAt", -10 * 60_000L)
    }

    @After fun release() = rig.close()

    private val sent get() = rig.get("dashboardNavigationEpoch") as Long

    private fun ticks(n: Int): Long {
        val before = sent
        repeat(n) { rig.call("onIdleCheck") }
        return sent - before
    }

    @Test fun anAnsweredReturnToADashboardRootIsSentOnce() {
        assertEquals(1L, ticks(1))
        rig.call("onBusNavigateCompleted", "dashboard-nspanel", true)
        assertEquals("no further navigates while the page stays on the first view", 0L, ticks(6))
    }

    @Test fun anUnansweredReturnIsSentAgain() {
        // The rig has no bus session, so this navigate goes nowhere and no answer arrives.
        assertEquals(3L, ticks(3))
        rig.call("onBusNavigateCompleted", "dashboard-nspanel", false)
        assertEquals(1L, ticks(1))
    }

    @Test fun aHomeAssistantNavigateToAnotherViewWithoutATouchIsReturnedFrom() {
        ticks(1)
        rig.call("onBusNavigateCompleted", "dashboard-nspanel", true)
        // Before the next tick reads where home settled, Home Assistant sends the panel to another view.
        rig.call("sendBusNavigate", "dashboard-nspanel/lights", false, false)
        rig.show(RecordingWebView("$HA/dashboard-nspanel/lights"))
        assertEquals("the idle return goes home again, not holding on the other view", 1L, ticks(1))
    }

    /** The bridge hands the frontend's answer to a bus navigate to its host, success or not. */
    @Test fun theBridgeReportsANavigateAnswerToItsHost() {
        val answers = mutableListOf<Pair<String, Boolean>>()
        val host = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
        ) { _, method, args ->
            when (method.name) {
                "rendererCurrent", "routeCurrent" -> true
                "onNavigateCompleted" -> { answers += (args[0] as String) to (args[1] as Boolean); Unit }
                else -> null
            }
        } as DashboardFrontendBridge.Host
        val bridge = DashboardFrontendBridge(
            rig.get("main") as android.os.Handler, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()), host,
        )
        val bus = DashboardFrontendBridge::class.java.getDeclaredField("externalBus").apply { isAccessible = true }
            .get(bridge) as ExternalBusController
        val session = bus.beginDocument(rendererGeneration = 1L, kioskEnabled = false)
        DashboardFrontendBridge::class.java.getDeclaredField("session").apply { isAccessible = true }.set(bridge, session)
        val deliver = DashboardFrontendBridge::class.java.getDeclaredMethod(
            "handleExternalBus", ExternalBusProtocol.Incoming::class.java, Long::class.javaPrimitiveType,
            ExternalBusController.Session::class.java,
        ).apply { isAccessible = true }

        bridge.navigate("dashboard-nspanel")
        deliver.invoke(bridge, ExternalBusProtocol.Incoming.Result(1, true, null), 1L, session)
        bridge.navigate("dashboard-nspanel")
        deliver.invoke(bridge, ExternalBusProtocol.Incoming.Result(2, false, null), 1L, session)

        assertEquals(listOf("dashboard-nspanel" to true, "dashboard-nspanel" to false), answers)
    }
}
