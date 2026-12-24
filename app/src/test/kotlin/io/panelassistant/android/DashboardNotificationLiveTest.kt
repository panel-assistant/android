package io.panelassistant.android

import android.os.SystemClock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The dashboard holds the screen on only while its page says a card is playing a camera, and never without an end. */
class DashboardNotificationLiveTest {
    private val held = mutableListOf<Boolean>()
    private val config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN + ("notifications_enabled" to true)).instance)
    private val host = java.lang.reflect.Proxy.newProxyInstance(
        DashboardFrontendBridge.Host::class.java.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
    ) { _, method, args ->
        when (method.name) {
            "rendererCurrent", "routeCurrent" -> true
            "onNotificationLive" -> { held += args[0] as Boolean; null }
            else -> null
        }
    } as DashboardFrontendBridge.Host
    private val bridge = DashboardFrontendBridge(DashboardRendererRig.allocate(android.os.Handler::class.java),
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()), host)
    private val session = bridge.openDocumentForCreate(config, 1).let { bridge.session!! }
    private val receive = DashboardFrontendBridge::class.java.declaredMethods.single { it.name == "handleHaPaneldV2" }
        .apply { isAccessible = true }

    private fun page(type: String, payload: String) {
        receive.invoke(bridge, HaPaneldV2Protocol.parse("""{"type":"$type","payload":$payload}"""), config, 1L, session, null)
    }
    private fun ready() = page("notificationRendererReady", """{"ready":true,"version":2}""")
    private fun live(on: Boolean) = page("notificationLive", """{"live":$on}""")

    @Before fun clock() = SystemClock.beginSensorTest()
    @After fun realClock() = SystemClock.endSensorTest()

    @Test fun `the hold follows the card`() {
        ready()
        live(true); live(true)
        assertEquals(listOf(true), held)
        live(false)
        assertEquals(listOf(true, false), held)
        SystemClock.advanceSensorTest(300_000)
        assertEquals("nothing is released twice", listOf(true, false), held)
    }

    @Test fun `a page that never says its camera ended loses the hold`() {
        ready()
        live(true)
        SystemClock.advanceSensorTest(120_000)
        assertEquals("the card's own two minutes come first", listOf(true), held)
        SystemClock.advanceSensorTest(30_000)
        assertEquals(listOf(true, false), held)
    }

    @Test fun `a replaced document takes its hold with it`() {
        ready()
        live(true)
        bridge.openDocumentForCreate(config, 1)
        assertEquals(listOf(true, false), held)
    }

    @Test fun `a page that shows no notifications cannot hold the screen`() {
        live(true)
        assertEquals(emptyList<Boolean>(), held)
    }
}
