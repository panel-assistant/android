package io.panelassistant.android

import android.os.SystemClock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The dashboard holds the screen on only while its page says a card or a camera's dialog is showing a camera, and never without an end. */
class DashboardNotificationLiveTest {
    private val held = mutableListOf<Boolean>()
    private val told = mutableListOf<Boolean>()
    private val rig = DashboardRendererRig(DashboardRendererRig.SIGNED_IN)
    private val web = object : SystemDashboardSurface(android.content.ContextWrapper(null)) {
        override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
            Regex("__panelNotifications\\.screen\\((true|false)\\)").find(script)?.let { told += it.groupValues[1].toBoolean() }
        }
    }
    private val config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN + ("notifications_enabled" to true)).instance)
    private val host = java.lang.reflect.Proxy.newProxyInstance(
        DashboardFrontendBridge.Host::class.java.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
    ) { _, method, args ->
        when (method.name) {
            "rendererCurrent", "routeCurrent" -> true
            "onCameraWatched" -> { held += args[0] as Boolean; null }
            "screenAwake" -> rig.pacer.screenAwake
            "currentWeb" -> web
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
    @After fun realClock() { SystemClock.endSensorTest(); rig.close(); PanelNotificationRuntime.watched = {} }

    @Test fun `the sleep delay is renewed while the card plays and left alone after it`() {
        var renewed = 0
        PanelNotificationRuntime.watched = { renewed++ }
        ready()
        live(true)
        assertEquals("at once", 1, renewed)
        // The eleventh is due at 20 s; this clock also adds real pauses, so stop between two renewals.
        SystemClock.advanceSensorTest(21_000)
        assertEquals("inside the shortest delay, 5 s", 11, renewed)
        live(false)
        SystemClock.advanceSensorTest(20_000)
        assertEquals(11, renewed)
        live(true)
        SystemClock.advanceSensorTest(300_000)
        assertEquals("a page that never says its camera ended", 11 + 65, renewed)
    }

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

    @Test fun `a page is told whether the screen is lit, when it is ready and at each change`() {
        rig.use(bridge)
        rig.pacer.onScreenChanged(false)
        assertEquals("a page with no cards has nothing to hear", emptyList<Boolean>(), told)
        ready()
        assertEquals("a page loaded in the dark plays no camera", listOf(false), told)
        rig.pacer.onScreenChanged(true)
        rig.pacer.onScreenChanged(false)
        assertEquals(listOf(false, true, false), told)
    }

    @Test fun `a page that shows no notifications cannot hold the screen`() {
        live(true)
        assertEquals(emptyList<Boolean>(), held)
    }

    private val hear = DashboardFrontendBridge::class.java.declaredMethods.single { it.name == "handleExternalBus" }
        .apply { isAccessible = true }

    /** The more-info dialog as the frontend reports it: opened again, with no close, when it moves to another entity. */
    private fun dialog(entity: String?, was: String = "camera.door") {
        val (type, id) = if (entity != null) "opened" to entity else "closed" to was
        hear.invoke(bridge, ExternalBusProtocol.parse("""{"type":"more_info/$type","payload":{"entity_id":"$id"}}"""), 1L, bridge.session!!)
    }

    @Test fun `a camera's dialog holds the screen until it closes or moves to something else`() {
        dialog("camera.door")
        dialog(null)
        assertEquals(listOf(true, false), held)
        dialog("camera.door")
        dialog("light.hall")
        assertEquals(listOf(true, false, true, false), held)
    }

    @Test fun `any other dialog holds nothing`() {
        dialog("light.hall")
        assertEquals(emptyList<Boolean>(), held)
    }

    @Test fun `a camera's dialog left open lets go after the same limit as a card`() {
        var renewed = 0
        PanelNotificationRuntime.watched = { renewed++ }
        dialog("camera.door")
        SystemClock.advanceSensorTest(120_000)
        assertEquals(listOf(true), held)
        SystemClock.advanceSensorTest(180_000)
        assertEquals(listOf(true, false), held)
        assertEquals("the sleep delay is renewed only until then", 65, renewed)
    }

    @Test fun `a card's camera and a dialog's do not end each other`() {
        ready()
        live(true)
        dialog("camera.door")
        live(false)
        assertEquals("the dialog is still open", listOf(true), held)
        ready()
        assertEquals("cards starting over leave the dialog alone", listOf(true), held)
        dialog(null)
        assertEquals(listOf(true, false), held)
    }

    @Test fun `a page replaced under its open dialog holds nothing`() {
        dialog("camera.door")
        bridge.openDocumentForCreate(config, 1)
        assertEquals(listOf(true, false), held)
    }
}
