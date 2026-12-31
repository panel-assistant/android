package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import android.os.Handler
import android.os.SystemClock
import android.view.MotionEvent
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardFrontendBridge
import io.panelassistant.android.DashboardRendererRig
import io.panelassistant.android.SystemDashboardSurface
import io.panelassistant.android.assist.PanelBroadcast
import io.panelassistant.android.assist.PressedMicrophone
import io.panelassistant.android.assist.VoiceAnnouncement
import io.panelassistant.android.assist.VoiceAssistantCoordinator
import io.panelassistant.android.assist.VoiceAttention
import io.panelassistant.android.assist.VoiceSettings
import io.panelassistant.android.assist.VoiceStateAuthority
import io.panelassistant.android.assist.WakeWordEngine
import io.panelassistant.android.assist.WakeWordEngineFactory
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophoneForegroundClaims
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A broadcast spoken at this panel, from the card's message on the dashboard page to the sound on the panel's own
 * session. The page, the socket, the microphone hardware and the wake-word model are the only things replaced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PanelBroadcastTest {
    /** Every change of the "Microphone on" notice the dashboard was told of. */
    private val notice = mutableListOf<Boolean>()

    @Before fun openDashboard() {
        SystemClock.beginSensorTest()
        VoiceAttention.microphoneOn = false
        VoiceAttention.broadcastShown = { notice += VoiceAttention.microphoneOn }
    }

    @After fun closeDashboard() {
        VoiceAttention.broadcastShown = null
        VoiceAttention.microphoneOn = false
        SystemClock.endSensorTest()
    }

    // ---- can this panel send ----------------------------------------------------------------------

    @Test fun `the card is given this panel's entry id only while the panel can send`() = runTest {
        val able = Panel(this)
        able.page("broadcastQuery")
        assertEquals(listOf(state("entry-1")), able.heard)

        val unable = mapOf(
            "muted" to Panel(this).also { it.muted = true },
            "no usable microphone" to Panel(this).also { it.usable = false },
            "Panel Assistant takes no broadcast" to Panel(this, hello = { put("entry_id", "entry-1") }),
            "a value that is not true" to Panel(this, hello = { put("entry_id", "entry-1").put("broadcast_audio", 1) }),
            "no entry id" to Panel(this, hello = { put("broadcast_audio", true) }),
            "no session" to Panel(this).also { it.socket.inbound.close(); it.settle() },
            "no service" to Panel(this).also { it.served = false },
        )
        for ((why, panel) in unable) {
            panel.page("broadcastQuery")
            assertEquals(why, listOf(state(null)), panel.heard)
        }
    }

    // ---- a press that is not taken ------------------------------------------------------------------

    @Test fun `only a person's finger on the dashboard now opens the microphone`() = runTest {
        val panel = Panel(this)
        panel.page("broadcastTalk")
        panel.touch(MotionEvent.ACTION_DOWN)
        panel.touch(MotionEvent.ACTION_MOVE)
        panel.touch(MotionEvent.ACTION_UP)
        panel.page("broadcastTalk")
        panel.touch(MotionEvent.ACTION_DOWN)
        panel.touch(MotionEvent.ACTION_CANCEL)
        panel.page("broadcastTalk")
        assertEquals(List(3) { refused("touch") }, panel.heard)
        panel.assertUntouched()
    }

    @Test fun `a tap this app issues opens nothing, nor does a finger resting beside it`() = runTest {
        val panel = Panel(this)
        // The page hears the tap's touch and asks before the tap has finished; then again as its finger still seems down.
        for (issue in listOf<InteractiveController.() -> Unit>({ tapWithRoute(5f, 5f) }, { tapOnceWithRoute(5f, 5f) })) {
            panel.tapping { panel.touch(MotionEvent.ACTION_DOWN); panel.page("broadcastTalk") }.issue()
            panel.page("broadcastTalk")
            panel.touch(MotionEvent.ACTION_UP)
        }
        panel.touch(MotionEvent.ACTION_DOWN)
        panel.tapping { panel.page("broadcastTalk") }.tapWithRoute(5f, 5f)
        assertEquals(List(5) { refused("touch") }, panel.heard)
        panel.assertUntouched()
        panel.heard.clear()
        panel.page("broadcastTalk")
        panel.answer()
        assertEquals("the finger is a person's, and no tap is on its way now", listOf(ACCEPTED), panel.heard)
    }

    @Test fun `a press while a sound plays is refused as busy and leaves nothing held`() = runTest {
        val panel = Panel(this)
        val played = CompletableDeferred<Unit>()
        panel.playback = { played.await() }
        panel.coordinator.announce(VoiceAnnouncement("/doorbell.wav", null, listenAfter = false, done = {}))
        panel.settle()
        panel.press()
        assertEquals(listOf(refused("busy")), panel.heard)
        assertFalse(panel.holdsMicrophone())
        assertTrue(panel.requests().isEmpty())
        assertTrue(notice.isEmpty())
        played.complete(Unit)
        panel.settle()
        assertTrue("the wake word came back after the sound as it always does", panel.wakeWordHears())
        panel.coordinator.stop()
        assertFalse("no claim to the microphone is left", panel.foreground)
    }

    @Test fun `a press while a page records, or while a broadcast is open, is refused as busy`() = runTest {
        val panel = Panel(this)
        assertTrue(panel.coordinator.yieldToPage())
        panel.press()
        assertEquals(listOf(refused("busy")), panel.heard)
        assertFalse(panel.holdsMicrophone())
        panel.settle()
        assertFalse("the page still has the microphone to itself", panel.wakeWordHears())
        panel.coordinator.resumeAfterPage()
        panel.settle()
        assertTrue(panel.wakeWordHears())

        panel.heard.clear()
        panel.press()
        panel.answer()
        panel.page("broadcastTalk")
        assertEquals(listOf(ACCEPTED, refused("busy")), panel.heard)
        assertTrue("the first broadcast goes on", panel.holdsMicrophone())
        assertTrue("and keeps its claim to the microphone", panel.foreground)
        assertEquals(1, panel.requests().size)
    }

    @Test fun `a press that cannot be sent is refused with its reason and leaves nothing held`() = runTest {
        val refusals = listOf(
            "muted" to Panel(this).also { it.muted = true },
            "unavailable" to Panel(this).also { it.usable = false },
            "unavailable" to Panel(this, hello = { put("entry_id", "entry-1") }),
            "unavailable" to Panel(this).also { it.foregroundAllowed = false; it.coordinator.stop() },
            "unavailable" to Panel(this).also { it.served = false },
        )
        for ((reason, panel) in refusals) {
            panel.press()
            assertEquals(listOf(refused(reason)), panel.heard)
            panel.assertUntouched()
        }
    }

    // ---- a press that is taken ----------------------------------------------------------------------

    @Test fun `a press sends the panel's own microphone to Panel Assistant and says so once it is taken`() = runTest {
        val panel = Panel(this)
        panel.press()
        assertTrue(panel.holdsMicrophone())
        assertFalse("the wake word is paused", panel.wakeWordHears())
        assertEquals("the hardware never closed in between", 0, panel.mic.closeCount)
        assertEquals(listOf(true), notice)
        val request = panel.requests().single()
        assertEquals(setOf("id", "type", "session"), request.keys().asSequence().toSet())
        assertEquals("opaque-session", request.getString("session"))
        assertTrue("nothing is said before Panel Assistant answers", panel.heard.isEmpty())

        panel.say(1)
        assertTrue(panel.socket.binary.isEmpty())
        panel.answer(handler = 7)
        assertEquals(listOf(ACCEPTED), panel.heard)
        panel.say(-2)
        assertEquals(2, panel.socket.binary.size)
        assertArrayEquals("said before the answer, sent after it", pcm(7, 1), panel.socket.binary[0])
        assertArrayEquals(pcm(7, -2), panel.socket.binary[1])
        assertEquals(321, panel.socket.binary[0].size)
    }

    @Test fun `the panel's own touch sound is left out of a broadcast, and the first word is not`() = runTest {
        val panel = Panel(this)
        // Twice, so the second press is counted from its own finger and not from the first one's.
        for (landedMs in listOf(5_000L, 9_000L)) {
            panel.socket.binary.clear()
            panel.touch(MotionEvent.ACTION_DOWN, landedMs)
            panel.page("broadcastTalk")
            panel.answer()
            // Every 10 ms from the moment the microphone is taken, each frame saying how long after the finger it is.
            for (ms in 60..600 step 10) panel.say(ms / 10, landedMs + ms)
            val sent = panel.socket.binary.map { it[1] * 10 }
            // Measured on a panel: the touch sound has left the microphone 195 ms after the finger and is delivered up to
            // 120 ms later; the soonest first word starts at 400 ms. Panel Assistant cuts another 120 ms.
            assertTrue("sent from ${sent.first()} ms", sent.first() + 120 in 195 + 120..400)
            assertEquals("nothing after it is lost", (sent.first()..600 step 10).toList(), sent)
            panel.touch(MotionEvent.ACTION_UP, landedMs + 700)
        }
    }

    @Test fun `every way a broadcast ends releases everything once and ends the sound once`() = runTest {
        val ends = mapOf<String, Panel.() -> Unit>(
            "finger lifted" to { touch(MotionEvent.ACTION_UP) },
            "touch cancelled" to { touch(MotionEvent.ACTION_CANCEL) },
            "one of two fingers lifted" to { touch(MotionEvent.ACTION_POINTER_UP) },
            "dashboard paused or screen off" to { broadcast.fingerGone() },
            "muted" to { muted = true; broadcast.close(PanelBroadcast.Cause.MUTED) },
            "Panel Assistant ended the audio" to { event(JSONObject().put("kind", "end")) },
            "60 seconds" to { advanceTimeBy(60_001) },
        )
        for ((why, end) in ends) {
            val panel = Panel(this)
            panel.press()
            panel.answer()
            panel.heard.clear()
            notice.clear()
            panel.end()
            panel.settle()
            assertEquals(why, listOf(ENDED), panel.heard)
            panel.muted = false
            panel.page("broadcastTalk")
            assertEquals("$why: the same press opens nothing more", listOf(ENDED, refused("touch")), panel.heard)
            panel.assertReleased(why)
        }
    }

    @Test fun `the card letting go ends the broadcast without being told so`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.answer()
        panel.heard.clear()
        notice.clear()
        panel.page("broadcastStop")
        assertTrue(panel.heard.isEmpty())
        panel.assertReleased("let go")
    }

    @Test fun `a broadcast ends with the page that asked for it`() = runTest {
        val ends = mapOf<String, DashboardFrontendBridge.(Panel) -> Unit>(
            "replaced" to { openDocumentForCreate(it.config, 1) },
            "suspended" to { suspend(it.web) },
            "torn down" to { teardown() },
            "crashed" to { invalidateForCrash() },
            "not created" to { abandonCreate() },
        )
        for ((why, end) in ends) {
            val panel = Panel(this)
            panel.press()
            panel.answer()
            notice.clear()
            panel.bridge.end(panel)
            panel.settle()
            panel.assertReleased(why)
        }
    }

    @Test fun `a page reloading in place ends its broadcast`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.answer()
        notice.clear()
        panel.reload()
        panel.settle()
        panel.assertReleased("reloaded")
    }

    @Test fun `a minute is not cut short`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.answer()
        advanceTimeBy(59_000)
        panel.say(3)
        assertArrayEquals(pcm(1, 3), panel.socket.binary.single())
    }

    @Test fun `a lost session releases everything and tells the page`() = runTest {
        for (answered in listOf(true, false)) {
            val panel = Panel(this)
            panel.press()
            if (answered) panel.answer()
            panel.heard.clear()
            notice.clear()
            panel.socket.inbound.close()
            panel.settle()
            assertEquals(if (answered) listOf(ENDED) else listOf(refused("unavailable"), ENDED), panel.heard)
            assertFalse(panel.holdsMicrophone())
            assertTrue(panel.wakeWordHears())
            assertEquals(listOf(false), notice)
        }
    }

    @Test fun `a refusal by Panel Assistant is the press's answer`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.say(1)
        notice.clear()
        panel.socket.inbound.trySend(
            JSONObject().put("id", panel.requests().single().getLong("id")).put("type", "result").put("success", false)
                .put("error", JSONObject().put("code", "unknown_command").put("message", "x")).toString(),
        )
        panel.settle()
        assertEquals(listOf(refused("unavailable"), ENDED), panel.heard)
        assertFalse(panel.holdsMicrophone())
        assertTrue(panel.wakeWordHears())
        assertEquals(listOf(false), notice)
        assertTrue("refused audio is never sent", panel.socket.binary.isEmpty())
    }

    @Test fun `a finger lifted before Panel Assistant answers gets one answer, and none of that sound leaves the panel`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.say(1)
        panel.touch(MotionEvent.ACTION_UP)
        assertEquals(listOf(refused("touch"), ENDED), panel.heard)
        assertFalse(panel.holdsMicrophone())
        panel.answer(handler = 4)
        assertEquals("nothing says the press was taken after it was refused", 2, panel.heard.size)
        assertTrue("what was said before the answer stays on the panel", panel.socket.binary.isEmpty())
        val withdrawn = panel.socket.sent.map(::JSONObject).single { it.getString("type") == "unsubscribe_events" }
        assertEquals("Panel Assistant is told the request is withdrawn", panel.requests().single().getLong("id"), withdrawn.getLong("subscription"))
    }

    @Test fun `a finger lifted as the first sound goes up is answered as taken, and the sound is ended properly`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.say(1)
        // Panel Assistant's answer has arrived and the sound has started, but the page has not been told yet.
        panel.socket.onFirstSound = { panel.broadcast.touched(MotionEvent.ACTION_UP, 0) }
        panel.answer(handler = 4)
        assertEquals("one answer, matching the sound that went", listOf(ACCEPTED, ENDED), panel.heard)
        assertFalse(panel.holdsMicrophone())
        assertEquals(listOf(pcm(4, 1).toList(), listOf<Byte>(4)), panel.socket.binary.map { it.toList() })
        assertTrue("it is not withdrawn", panel.socket.sent.map(::JSONObject).none { it.getString("type") == "unsubscribe_events" })
    }

    // ---- who is heard -------------------------------------------------------------------------------

    @Test fun `only the live document's own main frame is heard`() = runTest {
        val panel = Panel(this)
        panel.touch(MotionEvent.ACTION_DOWN)
        fun ignored() {
            panel.settle()
            assertTrue(panel.heard.isEmpty())
            panel.assertUntouched()
        }
        for (type in listOf("broadcastQuery", "broadcastTalk")) {
            panel.page(type, mainFrame = false)
            panel.page(type, origin = "https://other.example")
            ignored()
        }
        panel.press()
        panel.answer()
        panel.heard.clear()
        panel.page("broadcastStop", mainFrame = false)
        assertTrue("a sub-frame cannot end it either", panel.holdsMicrophone())

        notice.clear()
        val left = Panel(this)
        left.touch(MotionEvent.ACTION_DOWN)
        left.bridge.teardown()
        left.page("broadcastTalk")
        assertTrue(left.heard.isEmpty())
        left.assertUntouched()
    }

    @Test fun `a page that has gone is never told what became of its broadcast`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.answer()
        panel.heard.clear()
        panel.bridge.openDocumentForCreate(panel.config, 1)
        panel.settle()
        assertTrue(panel.heard.isEmpty())
    }

    // ---- the rig ------------------------------------------------------------------------------------

    /** One connected panel listening for its wake word, with the dashboard open. */
    private inner class Panel(
        private val scope: TestScope,
        hello: JSONObject.() -> JSONObject = { put("entry_id", "entry-1").put("broadcast_audio", true) },
    ) {
        var muted = false
        var usable = true
        var served = true
        var foreground = false
        var foregroundAllowed = true
        var playback: suspend () -> Unit = {}
        /** What the page was told, in order. */
        val heard = mutableListOf<String>()
        val mic = FakeMicrophoneSource()
        val socket = Socket(hello)
        private val claims = MicrophoneForegroundClaims { active ->
            (!active || foregroundAllowed).also { if (it) foreground = active }
        }
        private val voice = PanelAssistantVoice(scope.backgroundScope, { VOICE }, {})
        val coordinator = VoiceAssistantCoordinator(
            scope = scope.backgroundScope,
            settings = { VoiceSettings(enabled = true, wakeWords = listOf("okay_nabu"), pipelines = emptyMap()) },
            microphone = { MicrophonePresence.PROVEN },
            source = { mic },
            engineFactory = WakeWordEngineFactory { _, _ ->
                object : WakeWordEngine {
                    override fun onFrame(frame: PcmFrame) = Unit
                    override fun close() = Unit
                }
            },
            runnerFactory = { error("a broadcast opens no turn") },
            playback = { playback() },
            foregroundMicrophone = { claims.set("voice", it) },
            state = VoiceStateAuthority(),
        )
        val broadcast = PanelBroadcast(
            scope = scope.backgroundScope,
            voice = voice,
            microphone = PressedMicrophone(
                muted = { muted },
                usable = { usable },
                source = { mic },
                foreground = { claims.set("broadcast", it) },
                pauseListening = coordinator::yieldToBroadcast,
                resumeListening = coordinator::resumeAfterPage,
            ),
        )
        val web = object : SystemDashboardSurface(ContextWrapper(null)) {
            override fun getUrl() = PAGE
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) = Unit
        }
        val config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN).instance)
        val bridge = DashboardFrontendBridge(
            DashboardRendererRig.allocate(Handler::class.java), CoroutineScope(Job()),
            Proxy.newProxyInstance(
                DashboardFrontendBridge.Host::class.java.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "rendererCurrent", "routeCurrent" -> true
                    "currentWeb" -> web
                    "broadcast" -> broadcast.takeIf { served }
                    else -> null
                }
            } as DashboardFrontendBridge.Host,
        )

        init {
            coordinator.start()
            // The JVM's WebView cannot register a listener, so the bridge is told it already has one for a reload.
            DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView").apply { isAccessible = true }.set(bridge, web)
            reload()
            PanelAssistantTransportOwner(
                scope = scope.backgroundScope,
                auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = PanelAssistantTransportOwnerFixtures.OWNER) },
                connector = object : PanelAssistantTransportConnector {
                    var next: Socket? = socket
                    override suspend fun connect(baseUrl: String, accessToken: String) =
                        next?.also { next = null } ?: throw java.io.IOException("unreachable")
                },
                workerDispatcher = StandardTestDispatcher(scope.testScheduler),
                monotonicMillis = { scope.testScheduler.currentTime },
                jitter = { it },
                observeForHello = { true },
                voice = voice,
            ).replaceDemand(PanelAssistantTransportOwnerFixtures.DEMAND)
            settle()
        }

        fun reload() {
            bridge.beginDocument(web, config, 1)
        }

        /** Let the session, then the dashboard's main thread, do what they were given. */
        fun settle() {
            repeat(2) {
                scope.runCurrent()
                SystemClock.advanceSensorTest(0)
            }
        }

        fun page(type: String, mainFrame: Boolean = true, origin: String = PAGE) {
            bridge.onPanelMessage(web, """{"type":"$type"}""", origin, mainFrame) { heard += it }
            settle()
        }

        fun touch(action: Int, atMs: Long = 0) {
            broadcast.touched(action, atMs)
            settle()
        }

        fun press() {
            touch(MotionEvent.ACTION_DOWN)
            page("broadcastTalk")
        }

        /** The app's own tap, with [meanwhile] what happens while it is on its way to the screen. */
        fun tapping(meanwhile: () -> Unit) = InteractiveController(
            canSu = true,
            root = object : RootShell {
                override fun available() = true
                override fun observedUsable() = true
                override fun run(cmd: String): Boolean { meanwhile(); return true }
                override fun runOutput(cmd: String): String? = null
                override fun runBytes(cmd: String): ByteArray? = null
            },
        )

        fun requests() = socket.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/broadcast_audio" }

        fun answer(handler: Int = 1) {
            socket.reply(requests().last(), JSONObject().put("handler_id", handler))
            settle()
        }

        fun event(event: JSONObject) {
            socket.inbound.trySend(
                JSONObject().put("id", requests().last().getLong("id")).put("type", "event").put("event", event).toString(),
            )
        }

        fun say(sample: Int, atMs: Long = 1_000) {
            mic.pushFrame(ShortArray(160) { sample.toShort() }, atMs * 1_000_000)
            settle()
        }

        fun holdsMicrophone() = mic.activeLeases.any { it.purpose == MicPurpose.INTERCOM }
        fun wakeWordHears() = mic.activeLeases.any { it.purpose == MicPurpose.WAKE_WORD }

        /** The press never reached the microphone, the session or the notice. */
        fun assertUntouched() {
            assertTrue(mic.leases.none { it.purpose == MicPurpose.INTERCOM })
            assertTrue(requests().isEmpty())
            assertTrue(notice.isEmpty())
        }

        /** After an accepted broadcast ended because of [why]. */
        fun assertReleased(why: String) {
            assertFalse(why, holdsMicrophone())
            assertTrue("$why: the wake word is back", wakeWordHears())
            assertEquals("$why: the notice went once", listOf(false), notice)
            broadcast.close(PanelBroadcast.Cause.OVER)
            touch(MotionEvent.ACTION_UP)
            say(9)
            assertEquals("$why: one end frame and nothing after it", listOf(listOf<Byte>(1)), socket.binary.map { it.toList() })
            // Another page's hold still pauses the wake word: this broadcast's own was given back once, not twice.
            assertTrue(coordinator.yieldToPage())
            assertFalse(why, wakeWordHears())
            assertFalse("$why: no claim to the microphone is left", foreground)
            coordinator.resumeAfterPage()
            settle()
            assertTrue(why, wakeWordHears())
        }
    }

    /** Home Assistant's side of one socket: accepts hello and the wake words, records the rest. */
    private class Socket(private val hello: JSONObject.() -> JSONObject) : PanelAssistantTransportConnection {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        val binary = mutableListOf<ByteArray>()

        fun reply(request: JSONObject, result: JSONObject) {
            inbound.trySend(
                JSONObject().put("id", request.getLong("id")).put("type", "result").put("success", true)
                    .put("result", result).toString(),
            )
        }

        override suspend fun send(text: String) {
            sent += text
            val frame = JSONObject(text)
            when (frame.getString("type")) {
                "panel_assistant/hello" -> reply(
                    frame,
                    JSONObject().put("protocol", 5).put("session", "opaque-session").put("capabilities", JSONArray(listOf("voice")))
                        .put("integration", JSONObject().put("version", "1.1.0")).hello(),
                )
                "panel_assistant/voice_configuration" -> reply(frame, JSONObject())
                "ping" -> inbound.trySend(JSONObject().put("id", frame.getLong("id")).put("type", "pong").toString())
            }
        }

        /** What happens as the first sound reaches the socket. */
        var onFirstSound: (() -> Unit)? = null

        override suspend fun sendBinary(bytes: ByteArray) {
            binary += bytes
            onFirstSound?.also { onFirstSound = null }?.invoke()
        }

        override suspend fun receive(timeoutMs: Long): String? = select {
            inbound.onReceive { it }
            onTimeout(timeoutMs) { null }
        }

        override suspend fun close() {
            inbound.close()
        }
    }

    private companion object {
        const val PAGE = "https://ha.example"
        const val ACCEPTED = """{"type":"broadcastTalk","ok":true}"""
        const val ENDED = """{"type":"broadcastEnded"}"""
        fun refused(reason: String) = """{"type":"broadcastTalk","ok":false,"reason":"$reason"}"""
        fun state(room: String?) = if (room == null) """{"type":"broadcastState","room":null,"calls":false}""" else """{"type":"broadcastState","room":"$room","calls":false}"""

        /** One frame as it goes out: the handler, then 10 ms of 16-bit little-endian samples. */
        fun pcm(handler: Int, sample: Int) = ByteArray(321) { index ->
            if (index == 0) handler.toByte() else if (index % 2 == 1) sample.toByte() else (sample shr 8).toByte()
        }

        val VOICE = PanelAssistantVoiceConfiguration(
            enabled = true,
            wakeWords = listOf(PanelAssistantWakeWord("okay_nabu", "Okay Nabu", listOf("en"))),
            active = listOf("okay_nabu"),
            pipelines = emptyMap(),
        )
    }
}
