package io.panelassistant.android.assist

import android.content.ContextWrapper
import android.os.Handler
import android.os.SystemClock
import android.view.MotionEvent
import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardActivity
import io.panelassistant.android.DashboardFrontendBridge
import io.panelassistant.android.DashboardRendererRig
import io.panelassistant.android.SystemDashboardSurface
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophoneForegroundClaims
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.camera.MuLaw
import io.panelassistant.android.camera.TalkBack
import io.panelassistant.android.fakePreferences
import java.io.EOFException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A conversation with a camera, from Talk on a doorbell's card or in Home Assistant's own camera dialog to what
 * reaches Home Assistant, the hidden sound page and the speaker. The two pages, the connection, the microphone
 * hardware and the wake-word model are the only things replaced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SoundLinkTest {
    @Before fun openDashboard() {
        SystemClock.beginSensorTest()
        VoiceAttention.haloChanged = {}
        VoiceAttention.microphoneOn = false
    }

    @After fun closeDashboard() {
        VoiceAttention.microphoneOn = false
        VoiceAttention.haloChanged = null
        VoiceAttention.stopRinging()
        VoiceAttention.colors = emptyMap()
        VoiceAttention.cue(null, chimeEnabled = false)
        VoiceAttention.phase(VoiceState.OFF)
        SystemClock.endSensorTest()
    }

    // ---- a call between panels -------------------------------------------------------------------------

    @Test fun `a call keeps its press, and opens the microphone only when somebody answers`() = runTest {
        val panel = Panel(this)
        panel.dial()
        assertEquals(listOf(CALL_READY), panel.heard)
        assertTrue("it rings with the wake word still listening", !panel.holdsMicrophone() && panel.wakeWordHears() && !VoiceAttention.microphoneOn)
        assertTrue("on a lit screen", panel.watched)
        panel.pass(29_000)
        panel.reached()
        assertTrue(panel.holdsMicrophone() && VoiceAttention.microphoneOn)
        panel.pageSays("offer") { put("sdp", "OFFER") }
        assertEquals("camera.hall_intercom", panel.sent.single()["entity_id"])
        panel.say(7)
        panel.connect()
        panel.say(8)
        panel.voice(1_000)
        assertEquals(listOf<Short>(8), panel.spoken.map { it[0] })
        assertEquals(1, panel.played.size)
        panel.hangUp()
        assertEquals(listOf(CALL_READY, CALL_CONNECTED, callEnded("hung_up")), panel.heard)
        panel.assertReleased("hung up")
        panel.reached()
        assertFalse("one press, one opening", panel.holdsMicrophone())
    }

    @Test fun `a press on Call that nobody answers is given up, whatever ends it`() = runTest {
        val ends = listOf<Pair<String, Panel.() -> Unit>>(
            "hung_up" to { hangUp() },
            "left" to { link.left() },
            "muted" to { link.close(SoundLink.End.MUTED) },
            "timeout" to { pass(SoundLink.RING_MS + 1) },
        )
        for ((why, end) in ends) {
            val panel = Panel(this)
            panel.dial()
            panel.end()
            panel.reached()
            assertEquals(listOf(CALL_READY, callEnded(why)), panel.heard)
            panel.assertReleased(why)
        }
    }

    @Test fun `a panel that could not talk rings nobody`() = runTest {
        val refusals = listOf<Pair<String, Panel.() -> Unit>>(
            "muted" to { muted = true; dial() },
            "unavailable" to { usable = false; dial() },
            "unavailable" to { carries = false; dial() },
            "no_touch" to { page("""{"type":"callStart"}""") },
        )
        for ((why, call) in refusals) {
            val panel = Panel(this)
            panel.call()
            assertEquals(listOf(callEnded(why)), panel.heard)
            panel.reached()
            panel.assertReleased(why)
        }
    }

    @Test fun `a microphone muted while it rang ends the call that is answered`() = runTest {
        val panel = Panel(this)
        panel.dial()
        panel.muted = true
        panel.reached()
        assertEquals(listOf(CALL_READY, callEnded("muted")), panel.heard)
        panel.assertReleased("muted")
    }

    private val person = VoiceAttention.Halo(0xFFFF8A00.toInt(), breathing = false)

    @Test fun `a ring survives the next chime but ends on page loss or leaving the dashboard`() = runTest {
        val panel = Panel(this)
        panel.page("""{"type":"callRing"}""")
        assertEquals(person, VoiceAttention.halo)
        SystemClock.advanceSensorTest(3_000)
        panel.page("""{"type":"callRing"}""")
        SystemClock.advanceSensorTest(2_000)
        assertEquals(person, VoiceAttention.halo)
        SystemClock.advanceSensorTest(2_000)
        assertNull(VoiceAttention.halo)
        panel.page("""{"type":"callRing"}""")
        assertEquals(person, VoiceAttention.halo)
        panel.reload()
        assertNull(VoiceAttention.halo)
        panel.page("""{"type":"callRing"}""")
        assertEquals(person, VoiceAttention.halo)
        VoiceOverlays.hide()
        assertNull(VoiceAttention.halo)
        SystemClock.advanceSensorTest(1_000)
        VoiceAttention.haloChanged = {}
        assertEquals("the same card is still ringing", person, VoiceAttention.halo)
        SystemClock.advanceSensorTest(3_000)
        assertNull("resume must not renew the deadline", VoiceAttention.halo)
        VoiceOverlays.hide()
        panel.page("""{"type":"callRing"}""")
        assertNull(VoiceAttention.halo)
        VoiceAttention.haloChanged = {}
        assertEquals("first chime before overlays attached", person, VoiceAttention.halo)
    }

    @Test fun `ringing wins over a wake word and the ongoing turn returns when the caller gives up`() = runTest {
        val panel = Panel(this)
        panel.page("""{"type":"callRing"}""")
        val blue = VoiceAttention.Halo(0xFF0066FF.toInt(), breathing = true)
        VoiceAttention.colors = mapOf("okay_nabu" to blue.color)
        VoiceAttention.cue("okay_nabu", chimeEnabled = false)
        VoiceAttention.phase(VoiceState.LISTENING)
        assertEquals(person, VoiceAttention.halo)
        panel.page("""{"type":"callRingEnd"}""")
        assertEquals(blue, VoiceAttention.halo)
        VoiceAttention.phase(VoiceState.IDLE)
        assertNull(VoiceAttention.halo)
    }

    @Test fun `a connected call has no halo of its own and a timer still uses the assistant colour`() = runTest {
        val panel = Panel(this)
        panel.page("""{"type":"callRing"}""")
        assertEquals(person, VoiceAttention.halo)
        panel.touch()
        panel.page("""{"type":"callRingEnd"}""")
        panel.page("""{"type":"callAnswer"}""")
        assertEquals(CONNECTED, panel.heard.last())
        assertNull(VoiceAttention.halo)
        val bell = CompletableDeferred<Unit>()
        panel.playback = { bell.await() }
        panel.coordinator.announce(VoiceAnnouncement("/timer_finished.flac", null, listenAfter = false, done = {}))
        panel.settle()
        assertEquals(VoiceAttention.Halo(VoiceAttention.color, breathing = true), VoiceAttention.halo)
        bell.complete(Unit)
        panel.settle()
        assertNull(VoiceAttention.halo)
        assertTrue(panel.holdsMicrophone())
        panel.page("""{"type":"talkStop"}""")
    }

    @Test fun `Answer lets the caller hear this room until it is over, and opens no link`() = runTest {
        val panel = Panel(this)
        panel.page("""{"type":"callAnswer"}""")
        assertEquals("nobody pressed it", listOf(ended("no_touch")), panel.heard)
        panel.touch()
        panel.page("""{"type":"callAnswer"}""")
        assertEquals(CONNECTED, panel.heard.last())
        panel.say(8)
        assertEquals(listOf<Short>(8), panel.toCaller)
        assertTrue(panel.watched && VoiceAttention.microphoneOn)
        assertEquals(0, panel.pages)
        panel.pass(SoundLink.LIMIT_MS * 2)
        assertTrue("a call is no doorbell: it lasts until somebody hangs up", panel.holdsMicrophone() && panel.watched)
        panel.page("""{"type":"talkStop"}""")
        assertEquals(ended("hung_up"), panel.heard.last())
        panel.assertReleased("hung up")
        panel.say(9)
        assertEquals(1, panel.toCaller.size)
    }

    @Test fun `a call cuts off a ringing timer at either panel, but no microphone check`() = runTest {
        for (atTheCaller in listOf(false, true)) {
            val panel = Panel(this)
            var stopped = false
            panel.playback = { CompletableDeferred<Unit>().await() }
            panel.coordinator.announce(VoiceAnnouncement("/bell.wav", null, listenAfter = false, done = { stopped = it }))
            panel.settle()
            if (atTheCaller) { panel.dial(); panel.reached() } else { panel.touch(); panel.page("""{"type":"callAnswer"}""") }
            panel.pass(200)
            assertTrue("at the caller $atTheCaller", stopped && panel.holdsMicrophone() && VoiceAttention.microphoneOn)
            panel.link.close(SoundLink.End.HUNG_UP)
            panel.settle()
            panel.assertReleased("hung up")
        }
        val checking = Panel(this)
        assertNull(checking.coordinator.diagnosticsAction(VoiceDiagnosticsControl.ACTION_LEVEL, "session"))
        checking.touch()
        checking.page("""{"type":"callAnswer"}""")
        checking.pass(2_000)
        assertEquals(ended("busy"), checking.heard.last())
        assertFalse(checking.holdsMicrophone())
    }

    @Test fun `a call that everybody forgot ends at either panel`() = runTest {
        val panel = Panel(this)
        panel.touch()
        panel.page("""{"type":"callAnswer"}""")
        panel.pass(SoundLink.CALL_LIMIT_MS + 1)
        assertEquals(ended("limit"), panel.heard.last())
        panel.assertReleased("answered here")
    }

    // ---- from a card -----------------------------------------------------------------------------------

    @Test fun `Talk carries both voices once the camera has answered, until Hang up`() = runTest {
        val panel = Panel(this)
        panel.press()
        assertTrue("the wake word makes way at once", panel.holdsMicrophone() && !panel.wakeWordHears() && VoiceAttention.microphoneOn)

        panel.pageSays("ready")
        assertEquals("""{"type":"open","hear":true}""", panel.told.single().toString())
        panel.pageSays("offer") { put("sdp", "OFFER") }
        assertEquals(listOf("camera/webrtc/offer", CAMERA, "OFFER"), panel.sent.single().let { listOf(it["type"], it["entity_id"], it["offer"]) })
        panel.pageSays("candidate") { put("candidate", JSONObject().put("candidate", "udp 0f8fad5b-d9cb-469f-a165-70867728950e.local 4000").put("sdpMid", "0")) }
        panel.event("session") { put("session_id", "s1") }
        assertEquals("Home Assistant would drop a candidate before its answer", 1, panel.sent.size)
        panel.event("answer") { put("answer", "ANSWER") }
        val candidate = panel.sent[1]
        assertEquals(listOf("camera/webrtc/candidate", CAMERA, "s1"), listOf(candidate["type"], candidate["entity_id"], candidate["session_id"]))
        assertEquals("the app knows the address the page hides", "udp 192.0.2.7 4000", candidate.getJSONObject("candidate")["candidate"])
        panel.event("candidate") { put("candidate", JSONObject().put("candidate", "theirs")) }
        assertEquals(listOf("open", "answer", "candidate"), panel.told.map { it["type"] })

        panel.say(7)
        panel.voice(1_000)
        assertTrue("nothing leaves, and nothing is played, before they are connected", panel.spoken.isEmpty() && panel.played.isEmpty())
        panel.pageSays("state") { put("state", "connected") }
        assertEquals(listOf(CONNECTED), panel.heard)
        panel.say(8)
        panel.voice(1_000)
        assertEquals(listOf<Short>(8), panel.spoken.map { it[0] })
        assertEquals(List(160) { MuLaw.encode(1_000) }, panel.played.single().toList())
        assertTrue(panel.watched)

        panel.page("""{"type":"talkStop"}""")
        assertEquals(listOf(CONNECTED, ended("hung_up")), panel.heard)
        panel.assertReleased("hung up")
        panel.say(9)
        panel.voice(1_000)
        assertEquals(listOf(1, 1), listOf(panel.spoken.size, panel.played.size))
    }

    @Test fun `only a person's touch a moment ago opens it, and each touch once`() = runTest {
        val panel = Panel(this)
        panel.talk()
        panel.touch()
        SystemClock.advanceSensorTest(SoundLink.TOUCH_MS + 1)
        panel.talk()
        panel.tapping = true
        panel.touch()
        panel.tapping = false
        panel.talk()
        assertEquals(List(3) { ended("no_touch") }, panel.heard)
        assertTrue(panel.mic.leases.none { it.purpose == MicPurpose.INTERCOM })
        panel.press()
        panel.connect()
        panel.page("""{"type":"talkStop"}""")
        panel.talk()
        assertEquals(listOf(CONNECTED, ended("hung_up"), ended("no_touch")), panel.heard.drop(3))
        panel.assertReleased("one touch, one opening")
    }

    @Test fun `a finger that rested before it lifted still counts`() = runTest {
        val panel = Panel(this)
        panel.link.touched(MotionEvent.ACTION_DOWN)
        SystemClock.advanceSensorTest(SoundLink.TOUCH_MS + 1)
        panel.link.touched(MotionEvent.ACTION_UP)
        panel.talk()
        assertTrue(panel.holdsMicrophone())
    }

    @Test fun `it is refused, and leaves nothing held, while the microphone may not be used`() = runTest {
        val refusals = listOf<Pair<String, Panel.() -> Unit>>(
            "muted" to { muted = true },
            "unavailable" to { usable = false },
            "unavailable" to { opens = false },
            "busy" to { coordinator.announce(VoiceAnnouncement("/bell.wav", null, listenAfter = false, done = {})); settle() },
        )
        for ((why, arrange) in refusals) {
            val panel = Panel(this)
            panel.playback = { CompletableDeferred<Unit>().await() }
            panel.arrange()
            panel.press()
            assertEquals(listOf(ended(why)), panel.heard)
            assertFalse(why, panel.holdsMicrophone() || panel.foregroundFor("conversation") || panel.watched || VoiceAttention.microphoneOn)
            assertEquals("no page is loaded for it", 0, panel.pages)
        }
        val old = Panel(this)
        old.carries = false
        old.press()
        assertEquals(listOf(ended("unavailable")), old.heard)
        old.page("""{"type":"talkQuery"}""")
        assertEquals("""{"type":"talkState","offered":false}""", old.heard.last())
        assertFalse(old.holdsMicrophone())
    }

    @Test fun `whatever ends it releases everything and is told once`() = runTest {
        val ends = mapOf<String, Pair<String, suspend Panel.() -> Unit>>(
            "the owner mutes" to ("muted" to { link.close(SoundLink.End.MUTED); settle() }),
            "the camera refuses" to ("refused" to { event("error") { put("code", "webrtc_offer_failed").put("message", "codecs not matched") } }),
            "Home Assistant refuses the message" to ("refused" to {
                socket.inbound.trySend("""{"id":1,"type":"result","success":false,"error":{"code":"unauthorized"}}"""); settle()
            }),
            "Home Assistant goes" to ("lost" to { socket.inbound.close(); settle() }),
            "the connection to it is cut" to ("lost" to { socket.inbound.close(EOFException()); settle() }),
            "the sound is cut off" to ("lost" to { pageSays("state") { put("state", "failed") } }),
            "the sound page dies" to ("lost" to { hidden.messages.close(); settle() }),
            "the sound page fails" to ("unavailable" to { pageSays("failed") { put("reason", "no sound") } }),
            "its time is up" to ("limit" to { pass(SoundLink.LIMIT_MS) }),
            "the network drops for longer than a moment" to ("lost" to { pageSays("state") { put("state", "disconnected") }; pass(SoundLink.DROPPED_MS) }),
        )
        for ((why, end) in ends) {
            val panel = Panel(this)
            panel.press()
            panel.connect()
            end.second(panel)
            assertEquals(why, listOf(CONNECTED, ended(end.first)), panel.heard)
            panel.assertReleased(why)
        }
    }

    @Test fun `leaving the dashboard ends it, and what was touched there opens nothing`() = runTest {
        // Android 14's Recents can leave the dashboard resumed and focused: only the first of these tells it.
        val leaves = mapOf<String, (DashboardActivity) -> Unit>(
            "another screen is on top" to { it.onTopResumedActivityChanged(false) },
            // The library's own share of it, last, wants a running Android.
            "paused" to { runCatching { DashboardActivity::class.java.getDeclaredMethod("onPause").apply { isAccessible = true }.invoke(it) } },
        )
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
            override fun postToMainThread(runnable: Runnable) = runnable.run()
            override fun isMainThread() = true
        })
        try {
            val dashboard = DashboardActivity()
            for ((why, leave) in leaves) {
                val panel = Panel(this)
                SoundLink.current = panel.link
                panel.press()
                panel.connect()
                dashboard.onTopResumedActivityChanged(true)
                assertTrue("coming to the front ends nothing", panel.holdsMicrophone())
                leave(dashboard)
                panel.settle()
                assertEquals(why, listOf(CONNECTED, ended("left")), panel.heard)
                panel.assertReleased(why)
                panel.touch()
                leave(dashboard)
                panel.talk()
                assertEquals("$why: a click that arrives late", ended("no_touch"), panel.heard.last())
                panel.assertReleased(why)
            }
        } finally {
            SoundLink.current = null
            ArchTaskExecutor.getInstance().setDelegate(null)
            Dispatchers.resetMain()
        }
    }

    @Test fun `a page that is replaced ends it`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.connect()
        panel.reload()
        panel.settle()
        panel.assertReleased("the page has gone")
        assertEquals("the new page did not ask", listOf(CONNECTED), panel.heard)
    }

    @Test fun `a drop that mends itself does not end it`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.connect()
        panel.pageSays("state") { put("state", "disconnected") }
        panel.pass(SoundLink.DROPPED_MS - 1)
        panel.pageSays("state") { put("state", "connected") }
        panel.pass(SoundLink.DROPPED_MS)
        assertEquals(listOf(CONNECTED), panel.heard)
        assertTrue(panel.holdsMicrophone())
    }

    @Test fun `its connection never goes quiet`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.pageSays("ready")
        panel.pageSays("offer") { put("sdp", "OFFER") }
        panel.event("session") { put("session_id", "s1") }
        panel.event("answer") { put("answer", "ANSWER") }
        panel.connect()
        repeat(20) {
            val said = panel.sent.size
            panel.pass(25_000)
            assertTrue("after ${it * 25} s", panel.sent.size > said)
        }
        panel.pageSays("candidate") { put("candidate", JSONObject().put("candidate", "late")) }
        assertEquals("camera/webrtc/candidate", panel.sent.last()["type"])
        assertEquals("Home Assistant takes only rising numbers", panel.sent.map { it.getInt("id") }.toSortedSet().toList(), panel.sent.map { it.getInt("id") })
        assertEquals(listOf(CONNECTED), panel.heard)
    }

    @Test fun `nobody answering ends it`() = runTest {
        val silent = Panel(this)
        silent.press()
        silent.pageSays("ready")
        silent.pass(SoundLink.CONNECT_MS)
        assertEquals(listOf(ended("timeout")), silent.heard)
        silent.assertReleased("no answer")

        val alone = Panel(this)
        alone.connects = { null }
        alone.press()
        assertEquals(listOf(ended("no_server")), alone.heard)
        alone.assertReleased("no Home Assistant")

        val stuck = Panel(this)
        stuck.connects = { CompletableDeferred<AssistSocket?>().await() }
        stuck.press()
        stuck.pass(SoundLink.CONNECT_MS)
        assertEquals(listOf(ended("timeout")), stuck.heard)
        stuck.assertReleased("Home Assistant does not answer")
    }

    @Test fun `the screen stays lit for as long as it lasts`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.connect()
        SystemClock.advanceSensorTest(5 * 60_000)
        assertTrue("past the two minutes a camera alone is given", panel.watched)
        panel.page("""{"type":"talkStop"}""")
        assertFalse(panel.watched)
    }

    @Test fun `the page is not left for the home dashboard while it lasts`() = runTest {
        val panel = Panel(this)
        panel.dial()
        SystemClock.advanceSensorTest(5 * 60_000)
        assertTrue("a call counts as use up to its last seconds", SystemClock.elapsedRealtime() - panel.usedAt <= 2_000)
        panel.hangUp()
        val hungUp = panel.usedAt
        SystemClock.advanceSensorTest(60_000)
        assertEquals("the delay runs from there", hungUp, panel.usedAt)
    }

    // ---- from Home Assistant's own camera dialog -----------------------------------------------------------

    @Test fun `the dialog is offered the panel's microphone only where the panel has one to send`() = runTest {
        val panel = Panel(this)
        fun webrtc() = panel.also { it.bus("""{"id":3,"type":"config/get"}""") }.answers.last().getJSONObject("result").optJSONObject("webrtc")
        assertEquals(true, webrtc()?.get("hasCameraMicrophoneStream"))
        panel.usable = false
        assertNull(webrtc())
        panel.usable = true
        panel.carries = false
        assertNull(webrtc())
    }

    @Test fun `the dialog's microphone only sends, answers once connected and stops by its name`() = runTest {
        val panel = Panel(this)
        panel.touch()
        panel.stream()
        panel.pageSays("ready")
        assertEquals("the dialog plays the camera itself", """{"type":"open","hear":false}""", panel.told.single().toString())
        assertTrue("not before it is connected", panel.answers.isEmpty())
        panel.connect()
        val answer = panel.answers.single()
        assertEquals(listOf(9, true), listOf(answer["id"], answer["success"]))
        val session = answer.getJSONObject("result").getString("session_id")
        panel.say(5)
        panel.voice(1_000)
        assertEquals(listOf(1, 0), listOf(panel.spoken.size, panel.played.size))

        panel.bus("""{"type":"webrtc/stream/stop","payload":{"session_id":"another"}}""")
        assertTrue("a late stop for an earlier one", panel.holdsMicrophone())
        panel.bus("""{"type":"webrtc/stream/stop","payload":{"session_id":"$session"}}""")
        panel.assertReleased("stopped")
        assertEquals("the page stopped it and needs no word of it", 1, panel.answers.size)
    }

    @Test fun `leaving the camera's dialog ends its microphone before it has connected too, and never a card's`() = runTest {
        // Home Assistant can name a conversation, to stop it, only once it has connected.
        for ((type, entity) in listOf("closed" to CAMERA, "opened" to "light.hall")) {
            val panel = Panel(this)
            fun dialog(type: String, entity: String) = panel.bus("""{"type":"more_info/$type","payload":{"entity_id":"$entity"}}""")
            dialog("opened", CAMERA)
            panel.touch()
            panel.stream()
            assertTrue(panel.holdsMicrophone())
            dialog(type, entity)
            panel.assertReleased("the dialog $type")
            assertEquals("interrupted", panel.answers.single().getJSONObject("error")["code"])
            panel.press()
            dialog(type, entity)
            assertTrue("a card's conversation is its own", panel.holdsMicrophone())
        }
    }

    @Test fun `the dialog is told when the panel ends it, and why it never began`() = runTest {
        val panel = Panel(this)
        panel.touch()
        panel.stream()
        panel.connect()
        panel.link.close(SoundLink.End.MUTED)
        panel.settle()
        val stopped = panel.answers.last()
        assertEquals(listOf("command", "webrtc/stream/stopped"), listOf(stopped["type"], stopped["command"]))
        assertEquals(panel.answers.first().getJSONObject("result")["session_id"], stopped.getJSONObject("payload")["session_id"])
        assertEquals("microphone_denied", stopped.getJSONObject("payload")["code"])

        fun refusal(ask: () -> Unit): Any? {
            ask()
            return panel.answers.last().also { assertEquals(false, it["success"]) }.getJSONObject("error")["code"]
        }
        assertEquals("no touch", "microphone_denied", refusal { panel.stream() })
        assertEquals("unsupported_stream_type", refusal { panel.touch(); panel.stream(type = "camera") })
        assertEquals("unknown", refusal { panel.stream(camera = "light.door") })
        assertEquals("signaling_failed", refusal { panel.stream(); panel.pageSays("ready"); panel.event("error") {} })
        assertFalse(panel.holdsMicrophone())
    }

    @Test fun `a new conversation takes the place of the one before, and the screen stays lit`() = runTest {
        val panel = Panel(this)
        panel.press()
        panel.connect()
        panel.touch()
        panel.stream()
        assertEquals(listOf(CONNECTED, ended("left")), panel.heard)
        panel.connect()
        assertTrue(panel.watched && panel.holdsMicrophone())
        assertEquals(1, panel.mic.activeLeases.count { it.purpose == MicPurpose.INTERCOM })
        assertEquals(true, panel.answers.single()["success"])
        panel.stream()
        assertEquals("a script without a touch", false, panel.answers.last()["success"])
        assertTrue("changes nothing for the one that runs", panel.watched && panel.holdsMicrophone())
    }

    // ---- the bench ---------------------------------------------------------------------------------------

    private class Hidden(val heard: (ShortArray) -> Unit) : SoundLink.Page {
        override val messages = Channel<JSONObject>(Channel.UNLIMITED)
        val told = mutableListOf<JSONObject>()
        val spoken = mutableListOf<ShortArray>()
        var closed = false
        override fun tell(message: JSONObject) { told += message }
        override fun sound(samples: ShortArray) { spoken += samples }
        override fun close() { closed = true }
    }

    private class Socket : AssistSocket {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<JSONObject>()
        var closed = false
        override suspend fun receiveText() = inbound.receiveCatching().let { got -> got.exceptionOrNull()?.let { throw it } ?: got.getOrNull() }
        override suspend fun sendText(text: String) { sent += JSONObject(text) }
        override suspend fun close() { closed = true }
    }

    /** One panel listening for its wake word, with the dashboard open. */
    private inner class Panel(private val scope: TestScope) {
        var muted = false
        var usable = true
        var opens = true
        var carries = true
        var tapping = false
        var playback: suspend () -> Unit = {}
        var connects: suspend () -> AssistSocket? = { Socket().also { socket = it } }
        var watched = false
        var usedAt = 0L
        var pages = 0
        lateinit var hidden: Hidden
        lateinit var socket: Socket
        /** What the card was told, and what the dialog was. */
        val heard = mutableListOf<String>()
        val answers = mutableListOf<JSONObject>()
        val played = mutableListOf<ByteArray>()
        /** What the panel's own camera entity sends of a call answered here. */
        val toCaller = mutableListOf<Short>()
        private var speaking = false
        val mic = FakeMicrophoneSource()
        private val claimed = mutableSetOf<String>()
        private val claims = MicrophoneForegroundClaims { true }
        val told get() = hidden.told
        val spoken get() = hidden.spoken
        val sent get() = socket.sent

        private fun claim(who: String, on: Boolean): Boolean {
            if (on) claimed += who else claimed -= who
            return claims.set(who, on)
        }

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
            runnerFactory = { error("a conversation opens no turn") },
            playback = { playback() },
            foregroundMicrophone = { claim("voice", it) },
            state = VoiceStateAuthority().also { state ->
                state.setChangeListener { VoiceAttention.phase(state.current()) }
            },
        )
        val link = SoundLink(
            scope = scope.backgroundScope,
            microphone = PressedMicrophone(
                muted = { muted },
                usable = { usable },
                source = { check(opens) { "the microphone does not open" }; mic },
                foreground = { claim("conversation", it) },
                pauseListening = coordinator::yieldToBroadcast,
                resumeListening = coordinator::resumeAfterPage,
            ),
            openPage = { heard -> pages++; Hidden(heard).also { hidden = it } },
            connect = { connects() },
            speaker = object : TalkBack {
                override fun play(voice: ByteArray) { played += voice; speaking = true }
                override fun stop() { speaking = false }
            },
            ownSound = object : PcmConsumer {
                override fun onFrame(frame: PcmFrame) { toCaller += frame.samples[0] }
            },
            address = { "192.0.2.7" },
            carries = { carries },
            appTapping = { tapping },
            silence = coordinator::stopAssist,
            dispatcher = StandardTestDispatcher(scope.testScheduler),
        )
        private val web = object : SystemDashboardSurface(ContextWrapper(null)) {
            override fun getUrl() = PAGE
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                if ("externalBus" in script) answers += JSONObject(script.substring(script.indexOf("{\"")))
            }
        }
        private val config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN).instance)
        private val bridge = DashboardFrontendBridge(
            DashboardRendererRig.allocate(Handler::class.java), CoroutineScope(Job()),
            Proxy.newProxyInstance(
                DashboardFrontendBridge.Host::class.java.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "rendererCurrent", "routeCurrent" -> true
                    "currentWeb" -> web
                    "soundLink" -> link
                    "onCameraWatched" -> { watched = args[0] as Boolean; null }
                    "onConversing" -> { usedAt = SystemClock.elapsedRealtime(); null }
                    "nativeAssist", "hasVoiceSettings", "getHasSplashscreen" -> false
                    else -> null
                }
            } as DashboardFrontendBridge.Host,
        )

        init {
            coordinator.start()
            // The JVM's WebView cannot register a listener, so the bridge is told it already has one for a reload.
            DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView").apply { isAccessible = true }.set(bridge, web)
            reload()
            settle()
        }

        fun reload() = bridge.beginDocument(web, config, 1)

        /** Let the link's own work, then the dashboard's main thread, do what they were given. */
        fun settle() = repeat(2) {
            scope.runCurrent()
            SystemClock.advanceSensorTest(0)
        }

        fun pass(ms: Long) {
            scope.advanceTimeBy(ms)
            settle()
        }

        fun page(message: String) {
            bridge.onPanelMessage(web, message, PAGE, true) { heard += it }
            settle()
        }

        fun bus(message: String) {
            bridge.onExternalMessage(web, """{"type":"externalBus","payload":$message}""", PAGE, true) {}
            settle()
        }

        fun touch() {
            link.touched(MotionEvent.ACTION_DOWN)
            link.touched(MotionEvent.ACTION_UP)
        }

        fun talk() = page("""{"type":"talkStart","payload":{"camera":"$CAMERA"}}""")
        fun press() { touch(); talk() }
        fun dial() { touch(); page("""{"type":"callStart"}""") }
        fun reached() = page("""{"type":"callTalk","payload":{"camera":"camera.hall_intercom"}}""")
        fun hangUp() = page("""{"type":"callStop"}""")
        fun stream(type: String = "microphone", camera: String = CAMERA) =
            bus("""{"id":9,"type":"webrtc/stream/start","payload":{"stream_type":"$type","entity_id":"$camera"}}""")

        fun pageSays(type: String, more: JSONObject.() -> Unit = {}) {
            hidden.messages.trySend(JSONObject().put("type", type).apply(more))
            settle()
        }

        fun event(type: String, more: JSONObject.() -> Unit) {
            socket.inbound.trySend(JSONObject().put("id", 1).put("type", "event").put("event", JSONObject().put("type", type).apply(more)).toString())
            settle()
        }

        fun connect() = pageSays("state") { put("state", "connected") }

        fun say(sample: Int) {
            mic.pushFrame(ShortArray(160) { sample.toShort() })
            settle()
        }

        fun voice(sample: Int) = hidden.heard(ShortArray(320) { sample.toShort() })

        fun holdsMicrophone() = mic.activeLeases.any { it.purpose == MicPurpose.INTERCOM }
        fun wakeWordHears() = mic.activeLeases.any { it.purpose == MicPurpose.WAKE_WORD }
        fun foregroundFor(who: String) = who in claimed

        fun assertReleased(why: String) {
            assertFalse(why, holdsMicrophone() || foregroundFor("conversation") || VoiceAttention.microphoneOn || watched || speaking)
            assertTrue("$why: the wake word listens again", wakeWordHears())
            if (::hidden.isInitialized) assertTrue("$why: the sound page is gone", hidden.closed)
            if (::socket.isInitialized) assertTrue("$why: so is its connection", socket.closed)
        }
    }

    private companion object {
        const val PAGE = "https://ha.example"
        const val CAMERA = "camera.door"
        const val CONNECTED = """{"type":"talkConnected"}"""
        fun ended(reason: String) = """{"type":"talkEnded","reason":"$reason"}"""
        const val CALL_READY = """{"type":"callStart","ok":true}"""
        const val CALL_CONNECTED = """{"type":"callConnected"}"""
        fun callEnded(reason: String) = """{"type":"callEnded","reason":"$reason"}"""
    }
}
