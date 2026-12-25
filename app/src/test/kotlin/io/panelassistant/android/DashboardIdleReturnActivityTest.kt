package io.panelassistant.android

import android.os.SystemClock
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
        rig.untouchedFor(minutes = 10)
    }

    @After fun release() = rig.close()

    private val sent get() = rig.navigations

    private fun ticks(n: Int): Long {
        val before = sent
        repeat(n) { rig.idleCheck() }
        return sent - before
    }

    /** The clock itself: a check a minute, counted from the last touch and from a wake. */
    @Test fun thePanelReturnsOnceItHasBeenLeftAloneLongEnough() {
        SystemClock.beginSensorTest()
        try {
            val before = sent
            rig.homeChoice.startIdleReturn()
            SystemClock.advanceSensorTest(90_000)
            assertEquals("a minute and a half in", 0L, sent - before)
            rig.homeChoice.touched()
            SystemClock.advanceSensorTest(100_000)
            assertEquals("a touch starts it over", 0L, sent - before)
            rig.pacer.onScreenChanged(false)
            rig.pacer.onScreenChanged(true)
            SystemClock.advanceSensorTest(100_000)
            assertEquals("and so does a wake", 0L, sent - before)
            SystemClock.advanceSensorTest(100_000)
            assertEquals("left alone for the two minutes set", 1L, sent - before)
        } finally {
            SystemClock.endSensorTest()
        }
    }

    /** What the frontend does with the return: it lands on the root, answers, and opens the first view. */
    private fun frontendLands() {
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel")
        rig.homeChoice.navigateAnswered("dashboard-nspanel", true)
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel/0")
    }

    @Test fun anAnsweredReturnToADashboardRootIsSentOnce() {
        assertEquals(1L, ticks(1))
        frontendLands()
        assertEquals("no further navigates while the page stays on the first view", 0L, ticks(6))
    }

    @Test fun anUnansweredReturnIsSentAgain() {
        // The rig has no bus session, so this navigate goes nowhere and no answer arrives.
        assertEquals(3L, ticks(3))
        rig.homeChoice.navigateAnswered("dashboard-nspanel", false)
        assertEquals(1L, ticks(1))
    }

    @Test fun aHomeAssistantNavigateToAnotherViewWithoutATouchIsReturnedFrom() {
        ticks(1)
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel")
        rig.homeChoice.navigateAnswered("dashboard-nspanel", true)
        // Before the frontend opens the first view, Home Assistant sends the panel to another view of the
        // same dashboard: a direct child of home, which must not be taken for the first-view redirect.
        rig.homeChoice.navigate("dashboard-nspanel/lights", replace = false)
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel/lights")
        rig.show(RecordingWebView("$HA/dashboard-nspanel/lights"))
        assertEquals("the idle return goes home again, not holding on the other view", 1L, ticks(1))
    }

    @Test fun aMoveThePageReportsAfterTheReturnLandedIsReturnedFrom() {
        // A link, Back or a notification navigate moves the page with no touch and no bus navigate.
        ticks(1)
        frontendLands()
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel/lights")
        rig.show(RecordingWebView("$HA/dashboard-nspanel/lights"))
        assertEquals("the idle return goes home again", 1L, ticks(1))
    }

    @Test fun aPopupOpenedOnHomeAfterTheReturnIsReturnedFrom() {
        ticks(1)
        frontendLands()
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel/0#popup")
        rig.show(RecordingWebView("$HA/dashboard-nspanel/0#popup"))
        assertEquals("a popup the return did not open is cleared", 1L, ticks(1))
    }

    @Test fun aPopupReportedRightAfterTheRootLandingIsReturnedFrom() {
        ticks(1)
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel")
        rig.homeChoice.navigateAnswered("dashboard-nspanel", true)
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel/0#popup")
        rig.show(RecordingWebView("$HA/dashboard-nspanel/0#popup"))
        assertEquals("each due tick returns home from the popup", 3L, ticks(3))
    }

    @Test fun aNotificationLinkBeforeTheFirstViewOpensIsReturnedFrom() {
        ticks(1)
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel")
        rig.homeChoice.navigateAnswered("dashboard-nspanel", true)
        // A notification card's link to another view of home, before the frontend opens the first view.
        rig.homeChoice.linkFollowed("/dashboard-nspanel/lights")
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel/lights")
        rig.show(RecordingWebView("$HA/dashboard-nspanel/lights"))
        assertEquals("each due tick returns home from the linked view", 3L, ticks(3))
    }

    /** A notification card's link reaches the host as a chosen navigation before the bridge sends it. */
    @Test fun theBridgeReportsANotificationLinkToItsHost() {
        val events = mutableListOf<String>()
        val host = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
        ) { _, method, args ->
            when (method.name) {
                "rendererCurrent", "routeCurrent" -> true
                "onNavigateChosen" -> { events += "chosen ${args[0]}"; Unit }
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        } as DashboardFrontendBridge.Host
        val bridge = DashboardFrontendBridge(
            rig.get("main") as android.os.Handler, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()), host,
        )
        fun field(name: String) = DashboardFrontendBridge::class.java.getDeclaredField(name).apply { isAccessible = true }
        val bus = field("externalBus").get(bridge) as ExternalBusController
        val session = bus.beginDocument(rendererGeneration = 1L, kioskEnabled = false)
        field("session").set(bridge, session)
        val owner = rig.config.haAuthSnapshot().stableOwner()
        val unbind = PanelNotificationRuntime.bindCallbacks(owner) { true }
        val attachment = PanelNotificationRuntime.attach(owner) { _, _ -> null }
        try {
            field("notificationAttachment").set(bridge, attachment)
            rig.config.edit { putBoolean(io.panelassistant.android.config.SettingsRegistry.PANEL_NOTIFICATIONS_KEY, true) }
            DashboardFrontendBridge::class.java.declaredMethods.single { it.name == "handleHaPaneldV2" }
                .apply { isAccessible = true }
                .invoke(bridge, HaPaneldV2Protocol.Incoming.NotificationCallback(
                    io.panelassistant.android.panelassistant.PanelNotificationCallback("n1", "t", "URI"), "/dashboard-nspanel/lights",
                ), rig.config, 1L, session, null)
            assertEquals(listOf("chosen /dashboard-nspanel/lights"), events)
        } finally {
            PanelNotificationRuntime.detach(attachment)
            unbind()
        }
    }

    @Test fun aRemoteBackBeforeTheFirstViewOpensIsReturnedFrom() {
        ticks(1)
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel")
        rig.homeChoice.navigateAnswered("dashboard-nspanel", true)
        // Home Assistant's back command, before the frontend opens the first view, to a view of home.
        rig.web = HistoryWebView("$HA/dashboard-nspanel/lights", "$HA/dashboard-nspanel")
        rig.call("goBackInHistory")
        rig.homeChoice.pageHistory("$HA/dashboard-nspanel/lights")
        rig.show(RecordingWebView("$HA/dashboard-nspanel/lights"))
        assertEquals("each due tick returns home from where Back went", 3L, ticks(3))
    }

    /** A page whose history holds [urls], the last one current. */
    private class HistoryWebView(private vararg val urls: String) : SystemDashboardSurface(android.content.ContextWrapper(null)) {
        override fun getUrl(): String = urls.last()
        override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) = Unit
        override fun copyBackForwardList() = object : android.webkit.WebBackForwardList() {
            override fun getCurrentItem() = getItemAtIndex(currentIndex)
            override fun getCurrentIndex() = urls.size - 1
            override fun getItemAtIndex(index: Int) = object : android.webkit.WebHistoryItem() {
                override fun getUrl() = urls[index]
                override fun getOriginalUrl() = urls[index]
                override fun getTitle() = ""
                override fun getFavicon() = null
                override fun clone() = this
            }
            override fun getSize() = urls.size
            override fun clone() = this
        }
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
