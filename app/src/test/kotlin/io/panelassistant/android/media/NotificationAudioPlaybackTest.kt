package io.panelassistant.android.media

import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.assist.AnnouncementLanePlayback
import io.panelassistant.android.assist.AssistPipelineClient
import io.panelassistant.android.assist.AssistPlaybackException
import io.panelassistant.android.panelassistant.PanelAssistantNotifications
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.panelassistant.PanelNotificationAudioSink
import io.panelassistant.android.panelassistant.PanelNotificationSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationAudioPlaybackTest {
    private class Speaker : AudioPlaybackRunFactory {
        val played = mutableListOf<Pair<String?, NotificationAudioRoute>>()
        val stopped = mutableListOf<String?>()
        val cancelled = mutableListOf<String?>()
        var beforeFactoryReturns: () -> Unit = {}
        var prepared = CompletableDeferred(Unit)
        var finish: CompletableDeferred<Unit>? = null
        var cleanup: CompletableDeferred<Unit>? = null

        override fun create(url: String): AudioPlaybackRun =
            createNotification(url, NotificationAudioRoute.MEDIA) { true }

        override fun createNotification(
            url: String?,
            route: NotificationAudioRoute,
            canStart: () -> Boolean,
        ): AudioPlaybackRun = object : AudioPlaybackRun {
            override suspend fun execute() {
                prepared.await()
                if (!canStart()) return
                played += url to route
                try {
                    finish?.await() ?: awaitCancellation()
                } finally {
                    stopped += url
                    cleanup?.let { withContext(NonCancellable) { it.await() } }
                }
            }

            override fun cancel() { cancelled += url }
        }.also { beforeFactoryReturns() }
    }

    private class Playback(scope: TestScope) {
        var uninterrupted = true
        var mediaLevel = 0.3
        var alarmLevel = 0.8
        val speaker = Speaker()
        val owner = Any()
        val background = mutableListOf<String>()
        private lateinit var mediaPrepared: () -> Unit
        private val media = PanelMediaPlayer(
            streams = { _, prepared, _ ->
                mediaPrepared = prepared
                object : MediaStream {
                    override val durationMs = 60_000
                    override fun start() { background += "start" }
                    override fun pause() { background += "pause" }
                    override fun release() { background += "release" }
                }
            },
            post = { it() },
            announce = { _, _ -> error("this fixture only uses the media stream directly") },
            cancelAnnouncement = ::stopAnnouncements,
            muted = { mediaLevel == 0.0 },
            setMuted = {},
        )
        private val policy = NotificationAudioPolicy({ uninterrupted }, { mediaLevel }, { alarmLevel })
        val lane = AudioPlaybackCoordinator(
            speaker, StandardTestDispatcher(scope.testScheduler),
            onBusyChanged = { media.hold(PanelMediaPlayer.Hold.ANNOUNCEMENT, it) },
            notificationRoute = policy::route,
            alarmPlaybackAllowed = policy::alarmPlaybackAllowed,
        )

        private fun stopAnnouncements(): Unit = lane.stopAnnouncements()

        fun stopMedia() = media.command(PanelMediaCommand.Stop)

        fun startBackground() {
            media.command(PanelMediaCommand.Play("http://ha/music", announce = false))
            mediaPrepared()
        }
    }

    @Test fun nativeMediaStopClearsThePlayingAnnouncementAndItsPendingAlert() = runTest {
        val playback = Playback(this)
        playback.startBackground()
        val lane = playback.lane
        lane.submit("announcement")
        runCurrent()
        val cleanup = CompletableDeferred<Unit>()
        try {
            playback.speaker.cleanup = cleanup
            assertNotNull(lane.submitNotification(playback.owner, "before Stop", critical = true) { true })
            assertTrue(playback.stopMedia())
            runCurrent()
            assertEquals(listOf("announcement"), playback.speaker.stopped)
            assertEquals(listOf("start", "pause", "release"), playback.background)
            cleanup.complete(Unit)
            runCurrent()
            assertEquals(listOf("announcement"), playback.speaker.played.map { it.first })

            assertNotNull(lane.submitNotification(playback.owner, "after Stop", critical = false) { true })
            runCurrent()
            assertEquals(listOf("announcement", "after Stop"), playback.speaker.played.map { it.first })
        } finally {
            cleanup.complete(Unit)
            assertTrue(lane.close(1_000))
        }
    }

    @Test fun nativeMediaStopClearsAnOrdinaryQueuedAnnouncementAndTheAlertItWasReplacing() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        try {
            assertNotNull(lane.submitNotification(playback.owner, "alert", critical = false) { true })
            runCurrent()
            lane.submit("queued announcement")
            assertTrue(playback.stopMedia())
            runCurrent()

            assertEquals(listOf("alert"), playback.speaker.played.map { it.first })
            assertEquals(listOf("alert"), playback.speaker.stopped)
        } finally {
            assertTrue(lane.close(1_000))
        }
    }

    @Test fun nativeMediaStopCancelsASelectedRunBeforeItCanPublish() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        try {
            playback.speaker.beforeFactoryReturns = { assertTrue(playback.stopMedia()) }
            assertNotNull(lane.submitNotification(playback.owner, "selected", critical = false) { true })
            runCurrent()

            assertEquals(listOf("selected"), playback.speaker.cancelled)
            assertTrue(playback.speaker.played.isEmpty())
            assertEquals(AudioPlaybackCoordinator.State.IDLE, lane.snapshot().state)
        } finally {
            assertTrue(lane.close(1_000))
        }
    }

    @Test fun nativeMediaStopKeepsTheLaneIdleIfASelectedFactoryFailsAfterStop() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        try {
            playback.speaker.beforeFactoryReturns = {
                assertTrue(playback.stopMedia())
                throw IllegalStateException("factory failed after Stop")
            }
            assertNotNull(lane.submitNotification(playback.owner, "selected", critical = false) { true })
            runCurrent()

            assertTrue(playback.speaker.played.isEmpty())
            assertEquals(AudioPlaybackCoordinator.State.IDLE, lane.snapshot().state)
        } finally {
            assertTrue(lane.close(1_000))
        }
    }

    @Test fun chimeAndSpeechShareTheAnnouncementLaneAndItsBackgroundMediaHold() = runTest {
        val playback = Playback(this)
        playback.startBackground()
        val lane = playback.lane
        lane.submit("announcement")
        runCurrent()
        val chime = requireNotNull(lane.submitNotification(playback.owner, null, critical = false) { true })
        runCurrent()
        val speech = requireNotNull(lane.submitNotification(playback.owner, "speech", critical = true) { true })
        runCurrent()

        assertEquals(
            listOf("announcement" to NotificationAudioRoute.MEDIA, null to NotificationAudioRoute.MEDIA, "speech" to NotificationAudioRoute.ALARM),
            playback.speaker.played,
        )
        assertEquals(listOf("announcement", null), playback.speaker.stopped)
        assertEquals(listOf("start", "pause"), playback.background)
        assertFalse(lane.cancelGeneration(chime))
        assertTrue(lane.cancelGeneration(speech))
        runCurrent()
        assertEquals(listOf("announcement", null, "speech"), playback.speaker.stopped)
        assertEquals(listOf("start", "pause", "start"), playback.background)
        assertTrue(lane.close(1_000))
    }

    @Test fun backgroundMediaStaysHeldIfAnAnnouncementFinishesBeforeTheQueuedNotificationTakesOver() = runTest {
        val playback = Playback(this)
        playback.startBackground()
        val lane = playback.lane
        val finishAnnouncement = CompletableDeferred<Unit>()
        playback.speaker.finish = finishAnnouncement
        lane.submit("announcement")
        runCurrent()
        playback.speaker.finish = null
        finishAnnouncement.complete(Unit)
        val chime = requireNotNull(lane.submitNotification(playback.owner, null, critical = false) { true })
        runCurrent()

        assertEquals(listOf("announcement"), playback.speaker.stopped)
        assertEquals(listOf("announcement" to NotificationAudioRoute.MEDIA, null to NotificationAudioRoute.MEDIA), playback.speaker.played)
        assertEquals(listOf("start", "pause"), playback.background)
        assertTrue(lane.cancelGeneration(chime))
        runCurrent()
        assertEquals(listOf("start", "pause", "start"), playback.background)
        assertTrue(lane.close(1_000))
    }

    @Test fun retiringASessionStopsItsPlayingAndQueuedAlertsWhileLeavingAnnouncementsAlone() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        lane.submitNotification(playback.owner, "playing", critical = false) { true }
        runCurrent()
        lane.submitNotification(playback.owner, "queued", critical = false) { true }
        lane.cancelNotifications(playback.owner)
        runCurrent()

        assertEquals(listOf("playing" to NotificationAudioRoute.MEDIA), playback.speaker.played)
        assertEquals(listOf("playing"), playback.speaker.stopped)
        lane.submit("announcement")
        runCurrent()
        lane.cancelNotifications(playback.owner)
        runCurrent()
        assertEquals("announcement" to NotificationAudioRoute.MEDIA, playback.speaker.played.last())
        assertEquals(listOf("playing"), playback.speaker.stopped)
        assertTrue(lane.close(1_000))
    }

    @Test fun retiringAnOldSessionLeavesTheNewSessionsQueuedAlertAlone() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        lane.submitNotification(playback.owner, "old", critical = false) { true }
        runCurrent()
        lane.submitNotification(Any(), "new", critical = false) { true }
        lane.cancelNotifications(playback.owner)
        runCurrent()

        assertEquals(listOf("old", "new"), playback.speaker.played.map { it.first })
        assertEquals(listOf("old"), playback.speaker.stopped)
        assertTrue(lane.close(1_000))
    }

    @Test fun suppressedAlertAfterInterruptingAssistSettlesTheReplyAndReleasesMedia() = runTest {
        val playback = Playback(this)
        playback.startBackground()
        val assist = AnnouncementLanePlayback(playback.lane, pollMs = 1L)
        val reply = async {
            try {
                assist.play("Assist reply")
                null
            } catch (error: AssistPlaybackException) {
                error.code
            }
        }
        runCurrent()
        assertEquals(listOf("Assist reply" to NotificationAudioRoute.MEDIA), playback.speaker.played)
        assertEquals(listOf("start", "pause"), playback.background)

        val cleanup = CompletableDeferred<Unit>()
        playback.speaker.cleanup = cleanup
        assertNotNull(playback.lane.submitNotification(playback.owner, "new alert", critical = false) { true })
        runCurrent()
        assertEquals("replacement has already interrupted Assist", listOf("Assist reply"), playback.speaker.stopped)
        assertFalse("playback still owns its cleanup", reply.isCompleted)
        playback.uninterrupted = false
        cleanup.complete(Unit)
        runCurrent()
        advanceTimeBy(2L)
        val result = try {
            assertTrue("the interrupted Assist reply must finish watching", reply.isCompleted)
            assertEquals(listOf("start", "pause", "start"), playback.background)
            reply.await()
        } finally {
            reply.cancel()
            assertTrue(playback.lane.close(1_000))
        }

        assertEquals(AssistPipelineClient.CODE_PLAYBACK_FAILED, result)
        assertEquals(listOf("Assist reply" to NotificationAudioRoute.MEDIA), playback.speaker.played)
    }

    @Test fun aNotificationSuppressedDuringPriorCleanupLeavesTheQueuedAnnouncementIntact() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        lane.submit("playing")
        runCurrent()
        val cleanup = CompletableDeferred<Unit>()
        playback.speaker.cleanup = cleanup
        val queued = requireNotNull(lane.submitForGeneration("queued"))
        runCurrent()
        lane.submitNotification(playback.owner, "alert", critical = true) { true }
        assertEquals(queued, lane.snapshot().generation)
        playback.mediaLevel = 0.0
        cleanup.complete(Unit)
        runCurrent()

        assertEquals(listOf("playing", "queued"), playback.speaker.played.map { it.first })
        assertEquals(listOf("playing"), playback.speaker.stopped)
        assertTrue(lane.close(1_000))
    }

    @Test fun anActiveAlarmStopsOnNewMuteOrDndAndLeavesALaterAnnouncementPlaying() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        lane.submitNotification(playback.owner, "mute", critical = true) { true }
        runCurrent()
        assertEquals("mute" to NotificationAudioRoute.ALARM, playback.speaker.played.last())
        playback.mediaLevel = 0.0
        advanceTimeBy(251)
        assertEquals(listOf("mute"), playback.speaker.stopped)

        playback.mediaLevel = 0.3
        lane.submitNotification(playback.owner, "dnd", critical = true) { true }
        runCurrent()
        playback.uninterrupted = false
        advanceTimeBy(251)
        assertEquals(listOf("mute", "dnd"), playback.speaker.stopped)

        lane.submit("ordinary")
        runCurrent()
        advanceTimeBy(1_000)
        assertEquals("ordinary" to NotificationAudioRoute.MEDIA, playback.speaker.played.last())
        assertEquals(listOf("mute", "dnd"), playback.speaker.stopped)
        assertTrue(lane.close(1_000))
    }

    @Test fun aMediaAlertStopsWhenDndStartsAndReleasesTheBackgroundMediaHold() = runTest {
        val playback = Playback(this)
        playback.startBackground()
        val lane = playback.lane
        try {
            assertNotNull(lane.submitNotification(playback.owner, "media alert", critical = false) { true })
            runCurrent()
            assertEquals(listOf("media alert" to NotificationAudioRoute.MEDIA), playback.speaker.played)
            assertEquals(listOf("start", "pause"), playback.background)

            playback.uninterrupted = false
            advanceTimeBy(251L)

            assertEquals(listOf("media alert"), playback.speaker.stopped)
            assertEquals(listOf("start", "pause", "start"), playback.background)
        } finally {
            assertTrue(lane.close(1_000))
        }
    }

    @Test fun disallowedNotificationCannotTakeOverAnAnnouncementOrStartWhenPolicyChangesWhileQueued() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        val playing = requireNotNull(lane.submitForGeneration("announcement"))
        runCurrent()

        playback.mediaLevel = 0.0
        assertNull(lane.submitNotification(playback.owner, "muted", critical = true) { true })
        playback.mediaLevel = 0.3
        playback.uninterrupted = false
        assertNull(lane.submitNotification(playback.owner, "DND", critical = true) { true })
        playback.uninterrupted = true
        assertNull(lane.submitNotification(playback.owner, null, critical = false) { false })

        val queued = requireNotNull(lane.submitNotification(playback.owner, "cancel while queued", critical = false) { true })
        assertTrue(lane.cancelGeneration(queued))
        runCurrent()
        assertNotNull(lane.submitNotification(playback.owner, "becomes muted", critical = true) { true })
        assertEquals("the Assist reply still owns its playback", playing, lane.snapshot().generation)
        playback.mediaLevel = 0.0
        runCurrent()
        assertEquals(listOf("announcement" to NotificationAudioRoute.MEDIA), playback.speaker.played)
        assertEquals(emptyList<String>(), playback.speaker.stopped)
        assertTrue(lane.cancelGeneration(playing))
        assertTrue(lane.close(1_000))
    }

    @Test fun criticalFallsBackToMediaWhenAlarmIsMutedOrNoLouder() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        playback.alarmLevel = 0.0
        assertNotNull(lane.submitNotification(playback.owner, "alarm muted", critical = true) { true })
        runCurrent()
        playback.alarmLevel = playback.mediaLevel
        assertNotNull(lane.submitNotification(playback.owner, "alarm equal", critical = true) { true })
        runCurrent()

        assertEquals(
            listOf("alarm muted" to NotificationAudioRoute.MEDIA, "alarm equal" to NotificationAudioRoute.MEDIA),
            playback.speaker.played,
        )
        assertTrue(lane.close(1_000))
    }

    @Test fun preparedSpeechRechecksAdmissionAndPlatformPolicyAtSpeakerStart() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        var current = true
        playback.speaker.prepared = CompletableDeferred()
        assertNotNull(lane.submitNotification(playback.owner, "outdated", critical = true) { current })
        runCurrent()
        current = false
        playback.speaker.prepared.complete(Unit)
        runCurrent()
        assertTrue(playback.speaker.played.isEmpty())

        playback.speaker.prepared = CompletableDeferred()
        assertNotNull(lane.submitNotification(playback.owner, "became quiet", critical = true) { true })
        runCurrent()
        playback.uninterrupted = false
        playback.speaker.prepared.complete(Unit)
        runCurrent()
        assertTrue(playback.speaker.played.isEmpty())
        assertTrue(lane.close(1_000))
    }

    @Test fun speechMustStartBeforeArrivalExpiresAndCanFinishAfterward() = runTest {
        val playback = Playback(this)
        val lane = playback.lane
        val speaker = playback.speaker
        val baseUrl = "http://ha.local:8123"
        val session = PanelAssistantSession(5, "session", listOf("notifications_v2"), "preview", notificationAudio = true)
        val deadline = 100L
        var now = 0L
        val receiver = PanelAssistantNotifications(
            backgroundScope, PanelNotificationSink { _, _, _ -> error("speech is audio only") },
            session, HaAuthOwner(baseUrl, "refresh", "client", ""),
            audioBaseUrl = baseUrl,
            audioSink = PanelNotificationAudioSink(lane::submitNotification),
            retireAudio = lane::cancelNotifications,
            monotonicMillis = { now },
        )
        fun submit(id: String) {
            receiver.onNotification(
                PanelAssistantSessionEvent.Notification(
                    id, session.token, deadline, JSONObject().put("id", id),
                    audio = JSONObject().put("type", "speech").put("path", "/api/tts_proxy/$id.mp3?authSig=a.b.c"),
                ),
            )
        }

        try {
            submit("queued")
            now += deadline
            runCurrent()
            assertTrue("expired in the lane queue", speaker.played.isEmpty())

            speaker.prepared = CompletableDeferred()
            submit("preparing")
            runCurrent()
            now += deadline
            speaker.prepared.complete(Unit)
            runCurrent()
            assertTrue("expired before the prepared speaker could start", speaker.played.isEmpty())

            val finish = CompletableDeferred<Unit>()
            speaker.finish = finish
            submit("long")
            runCurrent()
            val url = "$baseUrl/api/tts_proxy/long.mp3?authSig=a.b.c"
            assertEquals(listOf(url to NotificationAudioRoute.MEDIA), speaker.played)

            now += deadline
            advanceTimeBy(251L)
            assertTrue("speech that started on time should still be playing", speaker.stopped.isEmpty())
            finish.complete(Unit)
            runCurrent()
            assertEquals(listOf(url), speaker.stopped)
        } finally {
            receiver.close()
            assertTrue(lane.close(1_000))
        }
    }
}
