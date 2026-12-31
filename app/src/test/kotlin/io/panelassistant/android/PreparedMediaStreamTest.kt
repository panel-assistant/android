package io.panelassistant.android

import io.panelassistant.android.media.MediaStream
import io.panelassistant.android.media.PanelMediaCommand
import io.panelassistant.android.media.PanelMediaPlayer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Home Assistant's media through the panel's media player, down to the source each speaker player is given. */
@OptIn(ExperimentalCoroutinesApi::class)
class PreparedMediaStreamTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Speaker(val source: String, val onPrepared: () -> Unit, val onEnded: () -> Unit) : MediaStream {
        val sound: ByteArray? = File(source).takeIf(File::isFile)?.readBytes()
        val calls = mutableListOf<String>()
        override fun start() { calls += "start" }
        override fun pause() { calls += "pause" }
        override fun release() { calls += "release" }
        override val durationMs = 1_000
    }

    /** Ends the sound with two silent bytes, as the real preparation ends it with silence. */
    private class Tail(private val decodes: suspend () -> Unit) : AudioPlaybackPreparation {
        override suspend fun prepare(source: File, destination: File) {
            destination.writeBytes(source.readBytes())
            decodes()
            destination.appendBytes(byteArrayOf(0, 0))
        }
        override fun cancel() = Unit
    }

    private inner class Rig(
        scope: TestScope,
        download: () -> Unit = {},
        decode: suspend () -> Unit = {},
        private val refuseDirect: Boolean = false,
        private val refuseCopy: Boolean = false,
    ) {
        val speakers = mutableListOf<Speaker>()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val player = PanelMediaPlayer(
            streams = { url, onPrepared, onEnded ->
                PreparedMediaStream(
                    scope = scope.backgroundScope,
                    createRun = { clip ->
                        DownloadedAudioRun(
                            url,
                            { File.createTempFile(AudioPlayer.TEMP_PREFIX, AudioPlayer.TEMP_SUFFIX, temporary.root) },
                            object : AudioTransfer {
                                override fun download(url: String, destination: File) {
                                    download()
                                    destination.writeBytes(byteArrayOf(1, 2, 3))
                                }
                                override fun cancel() = Unit
                                override fun close() = Unit
                            },
                            clip, dispatcher, Tail(decode),
                        )
                    },
                    open = { source, prepared, ended ->
                        if (if (source == url) refuseDirect else refuseCopy) throw IllegalStateException("no player")
                        Speaker(source, prepared, ended).also { speakers += it }
                    },
                    url = url, onPrepared = onPrepared, onEnded = onEnded,
                    post = { block -> scope.backgroundScope.launch(dispatcher) { block() } }, io = dispatcher,
                )
            },
            post = { it() },
            announce = { _, _ -> true },
            cancelAnnouncement = {},
            muted = { false },
            setMuted = {},
        )

        fun state(): String = JSONObject(player.observation()).getString("state")
        fun play() = player.command(PanelMediaCommand.Play(URL, announce = false))
        fun files() = temporary.root.listFiles()!!.size
    }

    @Test fun aShortSoundPlaysFromACopyThatEndsInSilenceAndLeavesNoFile() = runTest {
        val rig = Rig(this)
        rig.play()
        assertEquals("buffering", rig.state())
        runCurrent()
        val speaker = rig.speakers.single()
        assertArrayEquals(byteArrayOf(1, 2, 3, 0, 0), speaker.sound)
        speaker.onPrepared()
        assertEquals("playing", rig.state())
        speaker.onEnded()
        runCurrent()
        assertEquals("idle", rig.state())
        assertEquals(listOf("start", "release"), speaker.calls)
        assertEquals(0, rig.files())
    }

    @Test fun aHeldSoundCarriesOnWhereItWasRatherThanBeingFetchedAgain() = runTest {
        val rig = Rig(this)
        rig.play()
        runCurrent()
        rig.speakers.single().onPrepared()
        rig.player.hold(PanelMediaPlayer.Hold.VOICE, true)
        rig.player.hold(PanelMediaPlayer.Hold.VOICE, false)
        runCurrent()
        assertEquals(listOf("start", "pause", "start"), rig.speakers.single().calls)
    }

    @Test fun aSourceThatCannotBeFetchedDecodedOrOpenedPlaysStraightFromItsUrl() = runTest {
        val refused = Rig(this, download = { throw IOException("audio length not declared") })
        val undecodable = Rig(this, decode = { throw IOException("media contains no audio track") })
        val unopenable = Rig(this, refuseCopy = true)
        for (rig in listOf(refused, undecodable, unopenable)) {
            rig.play()
            runCurrent()
            assertEquals(URL, rig.speakers.single().source)
            assertEquals(0, rig.files())
            rig.speakers.single().onPrepared()
            assertEquals("playing", rig.state())
            rig.speakers.single().onEnded()
            assertEquals("idle", rig.state())
        }
    }

    @Test fun aSoundNoPlayerWillOpenLeavesThePlayerIdle() = runTest {
        val rig = Rig(this, download = { throw IOException("refused") }, refuseDirect = true)
        rig.play()
        runCurrent()
        assertTrue(rig.speakers.isEmpty())
        assertEquals("idle", rig.state())
    }

    @Test fun stopWhileTheCopyIsMadeNeverReachesTheSpeakerAndLeavesNoFile() = runTest {
        val rig = Rig(this, decode = { awaitCancellation() })
        rig.play()
        runCurrent()
        assertEquals(2, rig.files())
        rig.player.command(PanelMediaCommand.Stop)
        assertEquals("idle", rig.state())
        runCurrent()
        assertTrue(rig.speakers.isEmpty())
        assertEquals(0, rig.files())
    }

    /** Stop closes the download, which then fails like a bad source; that must not start the sound directly. */
    @Test fun aDownloadThatFailsBecauseOfStopDoesNotPlayDirectly() = runTest {
        lateinit var rig: Rig
        rig = Rig(this, download = {
            rig.player.command(PanelMediaCommand.Stop)
            throw IOException("closed")
        })
        rig.play()
        runCurrent()
        assertTrue(rig.speakers.isEmpty())
        assertEquals("idle", rig.state())
        assertEquals(0, rig.files())
    }

    @Test fun stopWhilePlayingReleasesTheSpeakerAtOnceAndLeavesNoFile() = runTest {
        val rig = Rig(this)
        rig.play()
        runCurrent()
        rig.speakers.single().onPrepared()
        rig.player.command(PanelMediaCommand.Stop)
        assertEquals(listOf("start", "release"), rig.speakers.single().calls)
        runCurrent()
        assertEquals(0, rig.files())
    }

    /**
     * The service ends on the main thread: it cancels its scope and waits there for the jobs in it, so nothing
     * posted to that thread runs meanwhile. A stalled server or a sound still playing must not make it wait.
     */
    @Test fun theServiceEndsAtOnceWhileADownloadIsStalledOrASoundIsPlaying() {
        for (stalled in listOf(true, false)) {
            val main = ConcurrentLinkedQueue<() -> Unit>()
            val opened = mutableListOf<String>()
            val service = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val reading = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val stream = PreparedMediaStream(
                scope = service,
                createRun = { clip ->
                    DownloadedAudioRun(
                        URL,
                        { File.createTempFile(AudioPlayer.TEMP_PREFIX, AudioPlayer.TEMP_SUFFIX, temporary.root) },
                        object : AudioTransfer {
                            override fun download(url: String, destination: File) {
                                reading.countDown()
                                if (stalled) {
                                    closed.await(15, TimeUnit.SECONDS)
                                    throw IOException("closed")
                                }
                            }
                            override fun cancel() = closed.countDown()
                            override fun close() = cancel()
                        },
                        clip,
                    )
                },
                open = { source, prepared, ended -> Speaker(source, prepared, ended).also { opened += source } },
                url = URL, onPrepared = {}, onEnded = {}, post = { main += it },
            )
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            if (!stalled) while (main.isEmpty()) Thread.sleep(2)
            service.cancel()
            val drained = runBlocking { withTimeoutOrNull(2_000) { service.coroutineContext[Job]!!.join(); true } }
            assertEquals("stalled download: $stalled", true, drained)
            assertEquals(0, temporary.root.listFiles()!!.size)
            stream.release()
            main.forEach { it() }
            assertEquals("nothing opens once the sound is released", emptyList<String>(), opened)
        }
    }

    private companion object {
        const val URL = "http://ha.example:8123/media/local/bell.wav?authSig=secret"
    }
}
