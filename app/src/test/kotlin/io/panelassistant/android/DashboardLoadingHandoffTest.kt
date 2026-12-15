package io.panelassistant.android

import android.content.ContextWrapper
import android.os.Handler
import android.webkit.ValueCallback
import android.webkit.WebView
import io.panelassistant.android.testsupport.Node
import io.panelassistant.android.testsupport.PageScript
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drive the bus messages that reach the bridge after main-frame and origin checks. */
class DashboardLoadingHandoffTest {
    private val generation = 7L
    private var routeCurrent = true
    private var covered = true
    private val loaded = mutableListOf<Pair<Long, ExternalBusController.Session>>()
    private val scripts = mutableListOf<String>()
    private val page = object : WebView(ContextWrapper(null)) {
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            scripts += script
        }
    }
    private val host = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
    ) { _, method, args ->
        when (method.name) {
            "rendererCurrent" -> args[0] == generation
            "routeCurrent" -> routeCurrent
            "currentWeb" -> page
            "getHasSplashscreen" -> covered
            "onFrontendLoaded" -> loaded.add((args[0] as Long) to (args[1] as ExternalBusController.Session))
            else -> null
        }
    } as DashboardFrontendBridge.Host
    private val bridge = DashboardFrontendBridge(
        DashboardRendererRig.allocate(Handler::class.java), CoroutineScope(Job()), host,
    )
    private val config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN).instance)

    private fun open(): ExternalBusController.Session {
        bridge.openDocumentForCreate(config, generation)
        return requireNotNull(bridge.session)
    }

    private fun deliver(session: ExternalBusController.Session, json: String, renderer: Long = generation) {
        DashboardFrontendBridge::class.java.getDeclaredMethod(
            "handleExternalBus", ExternalBusProtocol.Incoming::class.java, Long::class.javaPrimitiveType,
            ExternalBusController.Session::class.java,
        ).apply { isAccessible = true }.invoke(bridge, ExternalBusProtocol.parse(json), renderer, session)
    }

    @Test fun onlyTheCurrentDocumentsLoadedEventHandsOffTheScreen() {
        val old = open()
        val current = open()
        val ready = """{"type":"frontend/loaded"}"""
        deliver(current, """{"type":"connection-status","event":"connected"}""")
        deliver(old, ready)
        deliver(current, ready, generation - 1)
        routeCurrent = false
        deliver(current, ready)
        assertTrue(loaded.isEmpty())

        routeCurrent = true
        deliver(current, ready)
        assertEquals(listOf(generation to current), loaded)
        bridge.teardown()
        deliver(current, ready)
        assertEquals(listOf(generation to current), loaded)
    }

    @Test fun thePageOnlyReceivesTheSplashCapabilityWhileCovered() {
        Node.assumeAvailable()
        val old = open()
        val current = open()
        val request = """{"type":"config/get","id":42}"""
        deliver(old, request)
        assertTrue(scripts.isEmpty())

        fun advertised(): Boolean {
            deliver(current, request)
            val reply = PageScript.run(scripts.single(), "externalBus").calls.single().args.getJSONObject(0)
            scripts.clear()
            assertEquals(42, reply.getInt("id"))
            return reply.getJSONObject("result").optBoolean("hasSplashscreen")
        }
        assertTrue(advertised())
        covered = false
        assertFalse(advertised())
    }
}
