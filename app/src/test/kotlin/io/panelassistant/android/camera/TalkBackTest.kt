package io.panelassistant.android.camera

import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicState
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.camera.CameraRtspServerTest.Client
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Talking through a panel's own stream, and calling it with sound alone, over real sockets. */
class TalkBackTest {
    private val sets = ParameterSets(byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F, 0xDA.toByte(), 0x01, 0x40), byteArrayOf(0x68, 0xCE.toByte(), 0x06, 0xE2.toByte()))
    private val leases = AtomicInteger()
    @Volatile private var cameraOn = true

    private val camera = object : CameraStreamSource {
        override fun acquireStream(request: StreamRequest): StreamAdmission {
            if (!cameraOn) return StreamAdmission.Refused(CameraRefusal.DISABLED)
            leases.incrementAndGet()
            return StreamAdmission.Granted(AutoCloseable { leases.decrementAndGet() }, StreamParams(640, 480, 15, 1_000, "fake", sets), session = 1L)
        }

        override fun requestKeyFrame() = Unit
    }

    private class Heard : TalkBack {
        val voices = CopyOnWriteArrayList<List<Byte>>()
        val stops = AtomicInteger()
        override fun play(voice: ByteArray) { voices += voice.toList() }
        override fun stop() { stops.incrementAndGet() }
    }

    private val heard = Heard()
    private val now = java.util.concurrent.atomic.AtomicLong()
    private val servers = ArrayList<CameraRtspServer>()
    private val panelSound = PanelSound { System.nanoTime() / 1_000L }

    private fun cameraPanel(audio: CameraAudioSource? = null, talkBack: TalkBack? = heard): Int =
        listen(CameraRtspServer(port = 0, source = { camera }, clockUs = now::get, audio = audio, talkBack = talkBack)).also { servers.last().onParameterSets(sets, attempt = 1L) }

    /** A panel that can be called, with its camera switched on or off. */
    private fun calledPanel(
        sound: PanelSound = panelSound,
        cameraOn: Boolean = false,
        room: CameraAudioSource? = null,
        places: Int = 1,
    ): Int {
        this.cameraOn = cameraOn
        val server = CameraRtspServer(port = 0, source = { camera }, maxClients = places, clockUs = now::get, audio = room, sound = sound, talkBack = heard)
        servers += server
        server.setSoundServed(true)
        server.setListening(cameraOn)
        if (cameraOn) server.onParameterSets(sets, attempt = 1L)
        return requireNotNull(server.boundPort)
    }

    private fun listen(server: CameraRtspServer): Int {
        servers += server
        server.setListening(true)
        return requireNotNull(server.boundPort)
    }

    @After fun tearDown() = servers.forEach { it.stop() }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    /** As go2rtc does: every request names the back channel; [tracks] are set up on channels 2n and 2n+1. */
    private fun Client.open(port: Int, vararg tracks: Int, address: String = "live"): String {
        val url = "rtsp://127.0.0.1:$port/$address"
        assertEquals(200, request("DESCRIBE", url, ASKS_TO_TALK).status)
        var session: String? = null
        for (track in tracks) {
            val setup = request(
                "SETUP", "$url/trackID=$track", "Transport: RTP/AVP/TCP;unicast;interleaved=${track * 2}-${track * 2 + 1}",
                *listOfNotNull(session?.let { "Session: $it" }).toTypedArray(),
            )
            assertEquals("SETUP of track $track", 200, setup.status)
            session = setup.headers.getValue("Session").substringBefore(';')
        }
        assertEquals(200, request("PLAY", url, "Session: $session").status)
        return requireNotNull(session)
    }

    /** The one place at [address] is free a moment after whoever held it has gone. */
    private fun Client.awaitPlace(port: Int, address: String) =
        await("a place at $address") { request("DESCRIBE", "rtsp://127.0.0.1:$port/$address", ASKS_TO_TALK).status == 200 }

    private fun Client.awaitEnd() = await("the call to end") {
        runCatching { readFrame() }.exceptionOrNull().let { it != null && it !is java.net.SocketTimeoutException }
    }

    private fun Client.say(vararg voice: Byte) = sendInterleaved(4, MuLaw.packet(voice, 1, 0L, 7))

    @Test fun onlyAClientThatAsksIsOfferedTheTalkBackTrack() {
        val port = cameraPanel()
        val url = "rtsp://127.0.0.1:$port/live"
        Client(port).use { viewer ->
            val body = viewer.request("DESCRIBE", url).body
            assertEquals(1, body.lines().count { it.startsWith("m=") })
            assertFalse(body, body.contains("only"))
            assertEquals(404, viewer.request("SETUP", "$url/trackID=2", "Transport: RTP/AVP/TCP;interleaved=4-5").status)
        }
        Client(port).use { caller ->
            val body = caller.request("DESCRIBE", url, ASKS_TO_TALK).body
            assertTrue(body, body.contains("m=audio 0 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=sendonly\r\na=control:trackID=2\r\n"))
            assertEquals("every other track says it is the panel's to send", 1, body.lines().count { it == "a=recvonly" })
        }
        val silent = cameraPanel(talkBack = null)
        Client(silent).use {
            assertFalse("a panel without a speaker", it.request("DESCRIBE", "rtsp://127.0.0.1:$silent/live", ASKS_TO_TALK).body.contains("sendonly"))
        }
    }

    /** go2rtc 1.10 talks over a second connection that sets up nothing else; 1.9 opens every track on one. */
    @Test fun aVoiceIsPlayedWhetherItComesOnItsOwnConnectionOrBesideThePicture() {
        val port = cameraPanel()
        Client(port).use { viewer ->
            viewer.open(port, 0)
            Client(port).use { caller ->
                val session = caller.open(port, 2)
                caller.say(1, 2)
                caller.sendInterleaved(5, ByteArray(40)) // its RTCP is no voice
                caller.say(3)
                await("both words") { heard.voices.size == 2 }
                assertEquals(listOf(listOf<Byte>(1, 2), listOf<Byte>(3)), heard.voices.toList())

                servers.single().onAccessUnit(listOf(byteArrayOf(0x65, 1)), keyFrame = true, ptsUs = 1_000_000L, attempt = 1L)
                assertEquals("the viewer gets the picture", 0, viewer.readFrame().first)
                assertEquals(
                    "and nothing is sent to the caller before this answer",
                    200, caller.request("GET_PARAMETER", "rtsp://127.0.0.1:$port/live", "Session: $session").status,
                )
            }
            await("the caller's end stops the voice") { heard.stops.get() == 1 }
        }
        Client(port).use { both ->
            both.open(port, 0, 2)
            both.say(9)
            await("a voice beside a picture") { heard.voices.last() == listOf<Byte>(9) }
        }
    }

    /** The last to start speaking is heard; when it stops, somebody still speaking is. */
    @Test fun oneVoiceIsPlayedAtATime() {
        val port = cameraPanel()
        val first = Client(port).apply { open(port, 2); say(1) }
        await("the first caller") { heard.voices.size == 1 }
        Client(port).use { second ->
            second.open(port, 2)
            // go2rtc keeps a connection for a caller who has gone, so one that has said nothing changes nothing.
            first.say(2)
            await("the first caller still") { heard.voices.size == 2 }
            second.sendInterleaved(4, MuLaw.packet(byteArrayOf(3), 1, 0L, 8))
            await("the second caller") { heard.voices.size == 3 }
            first.say(4)
            assertEquals("the first caller's word has been read", 200, first.request("OPTIONS", "*").status)
            // Two callers of one go2rtc can share a connection.
            second.sendInterleaved(4, MuLaw.packet(byteArrayOf(5), 1, 0L, 9))
            second.sendInterleaved(4, MuLaw.packet(byteArrayOf(6), 2, 0L, 8))
            await("the third caller") { heard.voices.size == 4 }
            assertEquals("the second caller's word has been read", 200, second.request("OPTIONS", "*").status)
            assertEquals(0, heard.stops.get())
        }
        await("silence when the caller goes") { heard.stops.get() == 1 }
        first.say(7)
        await("the first caller, still speaking") { heard.voices.size == 5 }
        now.addAndGet(1_100_000L)
        first.say(8)
        await("and after a pause") { heard.voices.size == 6 }
        assertEquals(listOf<Byte>(1, 2, 3, 5, 7, 8), heard.voices.flatten())
        first.close()
    }

    /** The light follows the camera's lease, so whoever hears a room with a camera has it lit. */
    @Test fun hearingARoomWithACameraHoldsTheCameraOpenEvenWithoutThePicture() {
        val listening = AtomicInteger()
        val audio = object : CameraAudioSource {
            override fun available() = true
            override fun start(output: (ByteArray, Long) -> Unit, retired: () -> Unit): AutoCloseable {
                listening.incrementAndGet()
                return AutoCloseable { listening.decrementAndGet() }
            }
        }
        val port = cameraPanel(audio)
        Client(port).use { listener ->
            listener.open(port, 1)
            await("room sound") { listening.get() == 1 }
            assertEquals("the camera is held", 1, leases.get())
            servers.single().onStreamEnded(through = 1L)
            await("no sound once the camera has closed") { listening.get() == 0 }
        }
    }

    /**
     * Invariant: nobody who calls a panel hears its room until a conversation opened at that panel hands over its
     * microphone, nor after it ends; and no call opens its camera.
     */
    @Test fun aPanelWithItsCameraOffIsCalledAndSendsSilenceExceptDuringAConversationOpenedThere() {
        val microphone = FakeMicrophoneSource()
        val sound = PanelSound { System.nanoTime() / 1_000L }
        val port = calledPanel(sound)
        microphone.pushFrame(tone())
        Client(port).use { viewer ->
            assertEquals("the camera is still off", 503, viewer.request("DESCRIBE", "rtsp://127.0.0.1:$port/live").status)
        }
        Client(port).use { listener ->
            assertFalse(listener.request("DESCRIBE", "rtsp://127.0.0.1:$port/intercom", ASKS_TO_TALK).body.contains("m=video"))
            listener.open(port, 1, 2, address = "intercom")
            listener.say(5)
            await("talking to it needs no microphone") { heard.voices.size == 1 }
            assertEquals(MicState.Closed, microphone.state.value)
            val before = List(10) { listener.unit() }
            assertTrue("silence", before.all { unit -> unit.voice.all { it == MuLaw.SILENCE } })
            assertEquals("no gap in the sound", List(9) { 160L }, before.steps())

            val conversation = microphone.lease(MicPurpose.INTERCOM, consumer = sound)
            repeat(20) { microphone.pushFrame(tone()) }
            var peak = 0
            while (peak < 8_000) peak = maxOf(peak, listener.unit().peak)
            conversation.close()
            repeat(20) { microphone.pushFrame(tone()) }
            var quiet = 0
            repeat(50) { if (listener.unit().peak == 0) quiet++ else quiet = 0 }
            assertTrue("silent again ($quiet units)", quiet >= 40)
        }
        assertEquals("no camera was opened", 0, leases.get())
        assertNull("nor is its stream said to be served", servers.single().facts().port)
    }

    /** Invariant: a call's room is heard by the caller and by nobody else, before the caller joins, during the call and after. */
    @Test fun onlyTheCallerHearsTheRoomWhoeverElseIsConnected() {
        val microphone = FakeMicrophoneSource()
        val port = calledPanel(places = 3)
        /** The room speaks while each of [clients] takes its sound; how loud it was for each. */
        fun heardBy(vararg clients: Client, units: Int = 40): List<Int> {
            val loudest = IntArray(clients.size)
            repeat(units) {
                microphone.pushFrame(tone())
                clients.forEachIndexed { i, client -> loudest[i] = maxOf(loudest[i], client.unit().peak) }
            }
            return loudest.toList()
        }
        Client(port, from = "127.0.0.2").use { waiting ->
            waiting.open(port, 1, 2, address = "intercom")
            microphone.lease(MicPurpose.INTERCOM, consumer = panelSound).use {
                assertEquals("answered, and the caller not there yet", listOf(0), heardBy(waiting))
                val caller = Client(port)
                caller.open(port, 1, 2, address = "intercom")
                caller.say(5)
                await("the caller is heard") { heard.voices.size == 1 }
                val joined = heardBy(waiting, caller)
                assertEquals("the one who waited", 0, joined[0])
                assertTrue("the caller: $joined", joined[1] > 8_000)
                Client(port, from = "127.0.0.3").use { late ->
                    late.open(port, 1, 2, address = "intercom")
                    val three = heardBy(waiting, caller, late)
                    assertEquals("who waited, and who came late", listOf(0, 0), listOf(three[0], three[2]))
                    assertTrue("the caller still: $three", three[1] > 8_000)
                    caller.close()
                    await("the caller has gone") { heard.stops.get() == 1 }
                    heardBy(waiting, late, units = 5) // what was on its way
                    assertEquals("after the caller has left", listOf(0, 0), heardBy(waiting, late))
                }
            }
        }
    }

    /** go2rtc brings a voice over a connection of its own when it already has the sound open. */
    @Test fun aCallerWhoseVoiceComesOverASecondConnectionHearsTheRoomUntilItFallsQuiet() {
        val microphone = FakeMicrophoneSource()
        val port = calledPanel(places = 3)
        Client(port).use { ear ->
            ear.open(port, 1, address = "intercom")
            microphone.lease(MicPurpose.INTERCOM, consumer = panelSound).use {
                fun loudest() = (1..40).maxOf { microphone.pushFrame(tone()); ear.unit().peak }
                assertEquals("nobody talks to it yet", 0, loudest())
                Client(port).use { voice ->
                    voice.open(port, 2, address = "intercom")
                    voice.say(5)
                    await("the caller is heard") { heard.voices.size == 1 }
                    assertTrue("the room", loudest() > 8_000)
                    now.addAndGet(1_100_000L)
                    repeat(5) { ear.unit() }
                    assertEquals("one word does not keep the room open", 0, loudest())
                }
            }
        }
    }

    /** The two addresses share a port and a speaker, and nothing else. */
    @Test fun aCallGoesOnWhileTheCameraIsSwitchedOffAndOnAgain() {
        val port = calledPanel(cameraOn = true)
        val server = servers.single()
        val viewer = Client(port).apply { open(port, 0) }
        Client(port).use { caller ->
            caller.open(port, 1, 2, address = "intercom")
            assertEquals("only the viewer holds the camera, and takes no place from the call", 1, leases.get())
            val units = MutableList(5) { caller.unit() }

            cameraOn = false
            server.setListening(false)
            server.onEncoderStopped(attempt = 1L)
            server.onStreamEnded(through = 1L)
            assertTrue("the picture ends", viewer.ended())
            Client(port).use { assertEquals(503, it.request("DESCRIBE", "rtsp://127.0.0.1:$port/live").status) }
            units += List(5) { caller.unit() }

            cameraOn = true
            server.setListening(true)
            server.onParameterSets(sets, attempt = 2L)
            Client(port).use { it.open(port, 0) }
            units += List(5) { caller.unit() }
            assertEquals("no gap in the call", List(14) { 160L }, units.steps())
            caller.say(5)
            await("and it is still heard") { heard.voices.size == 1 }
        }
    }

    /** Invariant: the room sound that goes out beside the picture never reaches somebody who called. */
    @Test fun aCallerDoesNotHearTheRoomBecauseSomebodyWatchesTheCamera() {
        val room = object : CameraAudioSource {
            @Volatile var output: ((ByteArray, Long) -> Unit)? = null
            override val format = RtpAudio.PCMU
            override fun available() = true
            override fun start(output: (ByteArray, Long) -> Unit, retired: () -> Unit): AutoCloseable {
                this.output = output
                return AutoCloseable { this.output = null }
            }
        }
        val port = calledPanel(cameraOn = true, room = room)
        // Earlier calls and viewers, so that the two addresses have started their sound equally often at some point below.
        repeat(3) { Client(port).use { it.awaitPlace(port, "intercom"); it.open(port, 1, address = "intercom") } }
        Client(port).use { caller ->
            caller.awaitPlace(port, "intercom")
            caller.open(port, 1, 2, address = "intercom")
            repeat(12) { round ->
                Client(port).use { viewer ->
                    viewer.awaitPlace(port, "live")
                    viewer.open(port, 0, 1)
                    await("room sound") { room.output != null }
                    room.output?.invoke(ByteArray(160), round * 20_000L)
                    assertTrue("the viewer hears the room", viewer.unit().peak > 8_000)
                    repeat(4) { assertEquals("the caller does not", 0, caller.unit().peak) }
                }
                if (round % 2 == 0) Client(port).close()
                await("the room's sound to end") { room.output == null }
            }
        }
    }

    @Test fun oneVoiceIsPlayedAtATimeWhicheverAddressItComesThrough() {
        val port = calledPanel(cameraOn = true)
        Client(port).use { throughCamera ->
            throughCamera.open(port, 2)
            throughCamera.say(1)
            await("the first caller") { heard.voices.size == 1 }
            Client(port).use { called ->
                called.open(port, 2, address = "intercom")
                called.sendInterleaved(4, MuLaw.packet(byteArrayOf(2), 1, 0L, 8))
                await("the last to start") { heard.voices.size == 2 }
                throughCamera.say(3)
                assertEquals("the first caller's word has been read", 200, throughCamera.request("OPTIONS", "*").status)
                assertEquals(listOf<Byte>(1, 2), heard.voices.flatten())
            }
        }
    }

    /** A camera's port is open without Panel Assistant; a call is not. */
    @Test fun aPanelIsNotCalledBeforePanelAssistantHasAcceptedIt() {
        val port = cameraPanel()
        Client(port).use { early ->
            assertEquals(404, early.request("DESCRIBE", "rtsp://127.0.0.1:$port/intercom", ASKS_TO_TALK).status)
            servers.single().setSoundServed(true)
            assertEquals(200, early.request("DESCRIBE", "rtsp://127.0.0.1:$port/intercom", ASKS_TO_TALK).status)
        }
    }

    @Test fun aPanelThatIsNoLongerAcceptedEndsItsCallsAndClosesThePort() {
        val port = calledPanel()
        Client(port).use { caller ->
            caller.open(port, 1, 2, address = "intercom")
            servers.single().setSoundServed(false)
            caller.awaitEnd()
        }
        // The system keeps a closed port open until the thread that waited on it has woken.
        await("the port to refuse") {
            runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) } }.exceptionOrNull() is ConnectException
        }
        servers.single().setSoundServed(true)
        val again = requireNotNull(servers.single().boundPort)
        Client(again).use { it.open(again, 1, 2, address = "intercom") }
    }

    @Test fun theCameraKeepsItsViewersWhenThePanelIsNoLongerAccepted() {
        val port = calledPanel(cameraOn = true)
        Client(port).use { viewer ->
            viewer.open(port, 0)
            Client(port).use { caller ->
                caller.open(port, 1, 2, address = "intercom")
                servers.single().setSoundServed(false)
                caller.awaitEnd()
            }
            assertEquals(200, viewer.request("OPTIONS", "*").status)
            Client(port).use { assertEquals(404, it.request("DESCRIBE", "rtsp://127.0.0.1:$port/intercom", ASKS_TO_TALK).status) }
        }
    }

    @Test fun aConnectionThatNumbersEveryPacketAnewIsHeardAsAFewVoices() {
        val callers = Callers(now::get)
        assertEquals(16, (1..5_000).count { callers.plays(it, this) })
        now.addAndGet(1_000_001L)
        assertTrue("a caller is heard once those are quiet", callers.plays(9_999, this))
    }

    private fun List<SoundUnit>.steps() = zipWithNext { a, b -> (b.timestamp - a.timestamp) and 0xFFFF_FFFFL }

    private class SoundUnit(val timestamp: Long, val voice: ByteArray) {
        val peak get() = voice.maxOf { abs(MuLaw.decode(it).toInt()) }
    }

    private fun Client.unit(): SoundUnit {
        while (true) {
            val (channel, packet) = readFrame()
            if (channel != 2) continue
            return SoundUnit(java.nio.ByteBuffer.wrap(packet).getInt(4).toLong() and 0xFFFF_FFFFL, requireNotNull(MuLaw.payload(packet)))
        }
    }

    private var phase = 0
    private fun tone() = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) {
        (12_000 * sin(2 * PI * 1_000 * phase++ / MicrophoneSource.SAMPLE_RATE_HZ)).toInt().toShort()
    }

    /** Values from ITU-T G.711 table 2a; every code survives a round trip except the second zero. */
    @Test fun muLawMatchesTheStandard() {
        assertEquals(listOf(-32_124, 32_124, 0, 0, -8, 8), listOf(0x00, 0x80, 0xFF, 0x7F, 0x7E, 0xFE).map { MuLaw.decode(it.toByte()).toInt() })
        for (code in 0..255) if (code != 0x7F) assertEquals(code.toByte(), MuLaw.encode(MuLaw.decode(code.toByte())))
        assertEquals("full scale does not wrap", listOf<Byte>(0x00, 0x80.toByte()), listOf(Short.MIN_VALUE, Short.MAX_VALUE).map(MuLaw::encode))
    }

    @Test fun onlyTheVoiceOfAMuLawPacketIsPlayed() {
        val plain = MuLaw.packet(byteArrayOf(1, 2), 1, 0L, 7)
        assertEquals(listOf<Byte>(1, 2), MuLaw.payload(plain)?.toList())
        // One contributing source, a one-word extension and two bytes of padding.
        val dressed = byteArrayOf(0xB1.toByte(), 0x80.toByte()) + plain.copyOfRange(2, 12) + ByteArray(4) +
            byteArrayOf(0, 0, 0, 1) + ByteArray(4) + byteArrayOf(1, 2) + byteArrayOf(0, 2)
        assertEquals(listOf<Byte>(1, 2), MuLaw.payload(dressed)?.toList())
        assertNull("another codec", MuLaw.payload(plain.copyOf().also { it[1] = 8 }))
        assertNull("cut short", MuLaw.payload(plain.copyOf(11)))
        assertNull("padding longer than the packet", MuLaw.payload(plain.copyOf().also { it[0] = 0xA0.toByte(); it[13] = 99 }))
        assertNull("an extension past the end", MuLaw.payload(plain.copyOf().also { it[0] = 0x90.toByte() }))
    }

    private companion object {
        const val ASKS_TO_TALK = "Require: www.onvif.org/ver20/backchannel"
    }
}
