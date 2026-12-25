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

/** Feed untagged HA envelopes into the same callbacks as WebView, including across a reused renderer. */
class DashboardLoadingHandoffTest {
    private val generation = 7L
    private val origin = "https://ha.example"
    private var routeCurrent = true
    private var recoveries = 0
    private var covered = true
    private val loaded = mutableListOf<Pair<Long, ExternalBusController.Session>>()
    private val scripts = mutableListOf<String>()
    private val page = object : SystemDashboardSurface(ContextWrapper(null)) {
        override fun getUrl() = "$origin/lovelace"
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
            "nativeAssist", "hasVoiceSettings" -> false
            "onFrontendRecovery" -> recoveries++
            "onFrontendLoaded" -> loaded.add((args[0] as Long) to (args[1] as ExternalBusController.Session))
            else -> null
        }
    } as DashboardFrontendBridge.Host
    private val bridge = DashboardFrontendBridge(
        DashboardRendererRig.allocate(Handler::class.java), CoroutineScope(Job()), host,
    )
    private val config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN).instance)

    init {
        // The JVM WebView cannot register AndroidX listeners. Model their existing attachment on reload.
        DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView")
            .apply { isAccessible = true }.set(bridge, page)
    }

    private fun open() = bridge.beginDocument(page, config, generation)

    private val ready = """{"type":"externalBus","payload":{"type":"frontend/loaded"}}"""

    private fun echo(session: ExternalBusController.Session, type: String = "launchLoaded") =
        """{"type":"$type","epoch":"${session.documentEpoch}"}"""

    // Each frame executes its own commit script and receives only replies to its own messages.
    private fun frameReply(commit: String): (String) -> Unit = { message ->
        val raw = launchPage("""
            $commit
            externalAppV2.dispatchEvent(Object.assign(new Event('message'), {data: '$message'}));
            assert.equal(messages.length, 1);
            console.log(JSON.stringify(messages[0]));
        """)
        bridge.onPanelMessage(page, raw, origin, true)
    }

    @Test fun sameOriginReloadCannotClaimAnOutgoingPagesQueuedLoadedEvent() {
        Node.assumeAvailable()
        val old = open()
        bridge.commitDocument(generation)
        val outgoing = frameReply(scripts.single())
        scripts.clear()
        val queued = { bridge.onExternalMessage(page, ready, origin, true, outgoing) }

        val current = open()
        bridge.commitDocument(generation)
        val incoming = frameReply(scripts.single())
        scripts.clear()
        queued()
        assertTrue(scripts.isEmpty()) // No reply via evaluateJavascript into the new page.
        bridge.onPanelMessage(page, echo(old, "launchRecovery"), origin, true)
        assertTrue(loaded.isEmpty())
        assertEquals(0, recoveries)

        bridge.onExternalMessage(page, ready, origin, true, incoming)
        assertEquals(listOf(generation to current), loaded)
    }

    @Test fun earlyLoadedNeedsCommitAndOneConfirmationFromTheCurrentPage() {
        val current = open()
        val replies = mutableListOf<String>()
        bridge.onExternalMessage(page, ready, origin, true) { replies += it }
        assertEquals(listOf(DashboardLaunchHandoff.LOADED), replies)
        bridge.onPanelMessage(page, echo(current), origin, true)
        bridge.commitDocument(generation)
        assertTrue(loaded.isEmpty())

        repeat(2) { bridge.onPanelMessage(page, echo(current), origin, true) }
        assertEquals(listOf(generation to current), loaded)
    }

    @Test fun bothListenersRejectForeignFramesAndInvalidatedRoutes() {
        val current = open()
        bridge.commitDocument(generation)
        fun reject(source: String, mainFrame: Boolean) {
            bridge.onExternalMessage(page, ready, source, mainFrame) { error("Unexpected reply") }
            bridge.onPanelMessage(page, echo(current), source, mainFrame)
            bridge.onPanelMessage(page, echo(current, "launchRecovery"), source, mainFrame)
            assertTrue(loaded.isEmpty())
            assertEquals(0, recoveries)
        }
        reject("https://other.example", true)
        reject(origin, false)
        routeCurrent = false
        reject(origin, true)
        routeCurrent = true
        bridge.onPanelMessage(page, echo(current, "launchRecovery"), origin, true)
        assertEquals(1, recoveries)
        assertTrue(loaded.isEmpty())
        bridge.teardown()
        bridge.onPanelMessage(page, echo(current), origin, true)
        assertTrue(loaded.isEmpty())
    }

    @Test fun thePageOnlyReceivesTheSplashCapabilityWhileCovered() {
        Node.assumeAvailable()
        open()
        val request = """{"type":"externalBus","payload":{"type":"config/get","id":42}}"""

        fun advertised(): Boolean {
            bridge.onExternalMessage(page, request, origin, true) { error("Unexpected reply") }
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
