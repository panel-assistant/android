package io.panelassistant.android.media

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelMediaPlayerTest {
    /** A recording stand-in for one MediaPlayer; the test drives its prepare and end callbacks. */
    private class FakeStream(val url: String, val onPrepared: () -> Unit, val onEnded: () -> Unit) : MediaStream {
        val calls = mutableListOf<String>()
        override var durationMs = 120_000
        override fun start() { calls += "start" }
        override fun pause() { calls += "pause" }
        override fun release() { calls += "release" }
    }

    private class Harness(duration: Int = 120_000) {
        val streams = mutableListOf<FakeStream>()
        val announced = mutableListOf<String>()
        val streamed = mutableListOf<String?>()
        var cancelled = 0
        var ownerStops = 0
        var muted = false
        var changes = 0
        val player = PanelMediaPlayer(
            streams = { url, prepared, ended -> FakeStream(url, prepared, ended).also { it.durationMs = duration; streams += it } },
            post = { it() },
            announce = { url, stream -> announced += url; streamed += stream; true },
            cancelAnnouncement = { cancelled++ },
            ownerStopped = { assertEquals("told before the sound is cancelled", ownerStops, cancelled); ownerStops++ },
            muted = { muted },
            setMuted = { muted = it },
        ).also { it.setChangeListener { changes++ } }

        fun state(): String = JSONObject(player.observation()).getString("state")
        fun last() = streams.last()
    }

    private val url = "https://ha.example:8123/api/tts_proxy/abc.mp3?authSig=secret"

    @Test fun playStreamsTheUrlDirectlyAndReportsBufferingThenPlaying() {
        val h = Harness()
        val initial = JSONObject(h.player.observation())
        assertEquals("idle", initial.getString("state"))
        assertEquals(false, initial.get("muted"))
        assertTrue(h.player.command(PanelMediaCommand.Play(url, announce = false)))
        assertEquals(listOf(url), h.streams.map { it.url })
        assertEquals("buffering", h.state())
        h.last().onPrepared()
        assertEquals(listOf("start"), h.last().calls)
        assertEquals("playing", h.state())
        assertTrue("every change re-converges the channel", h.changes >= 2)
        assertTrue("media play never reaches the announcement lane", h.announced.isEmpty())
    }

    @Test fun aNewPlayReplacesTheCurrentStreamAndEndingReturnsToIdle() {
        val h = Harness()
        h.player.command(PanelMediaCommand.Play(url, announce = false))
        val first = h.last()
        first.onPrepared()
        h.player.command(PanelMediaCommand.Play("http://radio.example/live", announce = false))
        assertEquals("release", first.calls.last())
        // A late callback from the replaced stream must not touch the new one.
        first.onEnded()
        assertEquals("buffering", h.state())
        h.last().onPrepared()
        h.last().onEnded()
        assertEquals("idle", h.state())
        assertEquals("release", h.last().calls.last())
    }

    @Test fun announcePlaysOnTheLaneAndPausesMediaUntilItFinishes() {
        val h = Harness()
        h.player.command(PanelMediaCommand.Play(url, announce = false))
        h.last().onPrepared()
        assertTrue(h.player.command(PanelMediaCommand.Play("http://ha/tts.mp3", announce = true)))
        assertEquals(listOf("http://ha/tts.mp3"), h.announced)
        assertEquals("an announcement opens no media stream", 1, h.streams.size)

        h.player.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, true)
        assertEquals(listOf("start", "pause"), h.last().calls)
        assertEquals("the lane speaking reads as playing", "playing", h.state())
        h.player.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, false)
        assertEquals(listOf("start", "pause", "start"), h.last().calls)
        assertEquals("playing", h.state())
    }

    @Test fun aLiveStreamIsReopenedFromItsUrlWhenTheHoldEnds() {
        val h = Harness(duration = -1)
        h.player.command(PanelMediaCommand.Play("http://radio.example/live", announce = false))
        val live = h.last()
        live.onPrepared()
        h.player.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, true)
        h.player.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, false)
        assertEquals(2, h.streams.size)
        assertEquals("release", live.calls.last())
        assertEquals("http://radio.example/live", h.last().url)
        assertEquals("buffering", h.state())
        h.last().onPrepared()
        assertEquals("playing", h.state())
    }

    @Test fun aVoiceTurnHoldsMediaAndAUserPauseOutlivesTheHold() {
        val h = Harness()
        h.player.command(PanelMediaCommand.Play(url, announce = false))
        h.last().onPrepared()
        h.player.hold(PanelMediaPlayer.Hold.VOICE, true)
        assertEquals("paused", h.state())
        h.player.command(PanelMediaCommand.Pause)
        h.player.hold(PanelMediaPlayer.Hold.VOICE, false)
        assertEquals(listOf("start", "pause"), h.last().calls)
        assertEquals("paused", h.state())
        h.player.command(PanelMediaCommand.Resume)
        assertEquals("start", h.last().calls.last())
        assertEquals("playing", h.state())
    }

    @Test fun theGestureTogglesTheMediaAndWithNoneDoesNothing() {
        val h = Harness()
        h.player.playPause()
        assertEquals("idle", h.state())
        h.player.command(PanelMediaCommand.Play(url, announce = false))
        h.last().onPrepared()
        h.player.playPause()
        assertEquals("paused", h.state())
        h.player.playPause()
        assertEquals("playing", h.state())
        // Pressed while a voice turn holds the media: it stays paused once the turn is over.
        h.player.hold(PanelMediaPlayer.Hold.VOICE, true)
        h.player.playPause()
        h.player.hold(PanelMediaPlayer.Hold.VOICE, false)
        assertEquals("paused", h.state())
        h.player.playPause()
        assertEquals("playing", h.state())
    }

    @Test fun mediaPreparedDuringAHoldWaitsForItToEnd() {
        val h = Harness()
        h.player.command(PanelMediaCommand.Play(url, announce = false))
        h.player.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, true)
        h.last().onPrepared()
        assertTrue(h.last().calls.isEmpty())
        h.player.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, false)
        assertEquals(listOf("start"), h.last().calls)
    }

    @Test fun aTeardownEndsMediaAndTheAnnouncementAsNoOwnersStop() {
        val h = Harness()
        h.player.command(PanelMediaCommand.Play(url, announce = false))
        h.last().onPrepared()
        h.player.halt()
        assertEquals("release", h.last().calls.last())
        assertEquals(1, h.cancelled)
        assertEquals("a teardown is not the owner stopping a timer", 0, h.ownerStops)
    }

    @Test fun stopEndsMediaAndTheCurrentAnnouncement() {
        val h = Harness()
        h.player.command(PanelMediaCommand.Play(url, announce = false))
        h.last().onPrepared()
        h.player.command(PanelMediaCommand.Stop)
        assertEquals("release", h.last().calls.last())
        assertEquals(1, h.cancelled)
        assertEquals("the owner stopped it", 1, h.ownerStops)
        assertEquals("idle", h.state())
        h.player.command(PanelMediaCommand.Resume)
        assertEquals("a stopped player has nothing to resume", 1, h.streams.size)
    }

    @Test fun muteSetsTheStreamMuteAndReportsIt() {
        val h = Harness()
        val before = h.changes
        h.player.command(PanelMediaCommand.Mute(true))
        assertTrue(h.muted)
        assertTrue(JSONObject(h.player.observation()).getBoolean("muted"))
        assertTrue(h.changes > before)
        h.player.command(PanelMediaCommand.Mute(false))
        assertFalse(h.muted)
    }

    @Test fun aStreamedAnnouncementParsesOnlyWithAnnounceAndReachesTheLaneAsStreamed() {
        fun parse(json: String) = PanelMediaCommand.parse(JSONObject(json))
        val streamed = parse("""{"action":"play","url":"$url","announce":true,"stream":true,"stream_id":"s1"}""")
        assertEquals(PanelMediaCommand.Play(url, announce = true, stream = "s1"), streamed)
        assertEquals(
            "a stream without its id plays the URL",
            PanelMediaCommand.Play(url, announce = true, stream = null),
            parse("""{"action":"play","url":"$url","announce":true,"stream":true}"""),
        )
        assertEquals(PanelMediaCommand.Play(url, true), parse("""{"action":"play","url":"$url","announce":true,"stream":false,"stream_id":"s1"}"""))
        assertEquals("stream without announce is plain media", PanelMediaCommand.Play(url, false), parse("""{"action":"play","url":"$url","stream":true,"stream_id":"s1"}"""))
        assertNull(parse("""{"action":"play","url":"$url","announce":true,"stream":"yes"}"""))

        val h = Harness()
        assertTrue(h.player.command(streamed!!))
        assertTrue(h.player.command(PanelMediaCommand.Play(url, announce = true)))
        assertEquals("the streamed one reaches the lane with its stream id", listOf("s1", null), h.streamed)
        assertTrue("a streamed announcement opens no media stream", h.streams.isEmpty())
    }

    @Test fun aBroadcastSenderIsReadAndABadOneOnlyLosesTheName() {
        fun sender(value: String?): String? {
            val sent = if (value == null) "" else ""","sender":$value"""
            val play = PanelMediaCommand.parse(JSONObject("""{"action":"play","url":"$url","announce":true,"stream":true,"stream_id":"s1"$sent}"""))
            assertEquals("the sound still plays", "s1", (play as PanelMediaCommand.Play).stream)
            return play.sender
        }
        assertEquals("Alex", sender("\"Alex\""))
        assertEquals("x".repeat(64), sender("\"${"x".repeat(64)}\""))
        assertEquals("a character is not a UTF-16 unit", "\uD83C\uDFE0".repeat(64), sender("\"${"\uD83C\uDFE0".repeat(64)}\""))
        for (bad in listOf(null, "null", "7", "true", "{}", "\"\"", "\" \"", "\"${"x".repeat(65)}\"")) assertNull("$bad", sender(bad))
    }

    @Test fun commandsParseExactlyTheSection18Shapes() {
        fun parse(json: String) = PanelMediaCommand.parse(JSONObject(json))
        assertEquals(PanelMediaCommand.Play(url, true), parse("""{"action":"play","url":"$url","announce":true}"""))
        assertEquals(PanelMediaCommand.Play("http://h/a", false), parse("""{"action":"play","url":"http://h/a","announce":false}"""))
        assertEquals(PanelMediaCommand.Pause, parse("""{"action":"pause"}"""))
        assertEquals(PanelMediaCommand.Resume, parse("""{"action":"resume"}"""))
        assertEquals(PanelMediaCommand.Stop, parse("""{"action":"stop"}"""))
        assertEquals(PanelMediaCommand.Mute(true), parse("""{"action":"mute","muted":true}"""))
        listOf(
            """{"action":"play","url":"/api/tts_proxy/x.mp3","announce":false}""",
            """{"action":"play","url":"file:///sdcard/x.mp3","announce":false}""",
            """{"action":"play","url":"ftp://h/x.mp3","announce":false}""",
            """{"action":"play","url":"http:///nohost","announce":false}""",
            """{"action":"play","url":"http://h/a b","announce":false}""",
            """{"action":"play","url":"http://h/a","announce":"yes"}""",
            """{"action":"play"}""",
            """{"action":"mute"}""",
            """{"action":"mute","muted":"true"}""",
            """{"action":"volume_set","volume":0.5}""",
            """{}""",
        ).forEach { assertNull(it, parse(it)) }
        assertNull(PanelMediaCommand.parse("play"))
    }

    @Test fun playbackActivityIsSetBeforeMediaStreamStartAndUnwindsOnStartFailure() {
        val activity = io.panelassistant.android.audio.PlaybackActivity()
        val activeAtStart = mutableListOf<Boolean>()
        var failStart = false
        var preparedCallback: (() -> Unit)? = null
        lateinit var player: PanelMediaPlayer
        player = PanelMediaPlayer(
            streams = { _, onPrepared, _ ->
                preparedCallback = onPrepared
                object : MediaStream {
                    override val durationMs: Int = 10_000
                    override fun start() {
                        activeAtStart += activity.gatesWake
                        if (failStart) throw IllegalStateException("hal start failure")
                    }
                    override fun pause() {}
                    override fun release() {}
                }
            },
            post = { it() },
            announce = { _, _ -> true },
            cancelAnnouncement = {},
            ownerStopped = {},
            muted = { false },
            setMuted = {},
        )
        player.setChangeListener { activity.set("media", player.sounding) }

        // 1. Initial start via prepared(): PlaybackActivity must already be active when start() runs.
        assertTrue(player.command(PanelMediaCommand.Play(url, announce = false)))
        preparedCallback?.invoke()
        assertEquals("prepared() must set PlaybackActivity before stream.start()", listOf(true), activeAtStart)
        assertTrue(activity.gatesWake)

        // 2. Resume via proceed(): PlaybackActivity must already be active when start() runs again.
        assertTrue(player.command(PanelMediaCommand.Pause))
        assertFalse(activity.gatesWake)
        assertTrue(player.command(PanelMediaCommand.Resume))
        assertEquals("proceed() must set PlaybackActivity before stream.start()", listOf(true, true), activeAtStart)
        assertTrue(activity.gatesWake)

        // 3. Start failure unwinds phase and PlaybackActivity cleanly.
        assertTrue(player.command(PanelMediaCommand.Pause))
        assertFalse(activity.gatesWake)
        failStart = true
        val thrown = runCatching { player.command(PanelMediaCommand.Resume) }.exceptionOrNull()
        assertTrue("start failure propagates", thrown is IllegalStateException)
        assertFalse("start failure unwinds player.sounding", player.sounding)
        assertFalse("start failure unwinds PlaybackActivity.gatesWake", activity.gatesWake)
    }
}
