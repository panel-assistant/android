package io.panelassistant.android.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CriticalAlertVolumeChangeTest {
    @Test fun raisingMediaToAlarmLevelWhilePreparingStillSoundsOneCriticalAlert() = runTest {
        suspend fun soundsAfterChange(volume: Double): Int {
            var media = 0.3
            val policy = NotificationAudioPolicy({ true }, { media }, { 0.8 })
            val prepared = CompletableDeferred<Unit>()
            val preparing = mutableListOf<NotificationAudioRoute>()
            var starts = 0
            val speaker = object : AudioPlaybackRunFactory {
                override fun create(url: String): AudioPlaybackRun = error("unexpected media")
                override fun createNotification(
                    url: String?,
                    route: NotificationAudioRoute,
                    canStart: () -> Boolean,
                ) = object : AudioPlaybackRun {
                    override suspend fun execute() {
                        preparing += route
                        prepared.await()
                        if (canStart()) starts++
                    }

                    override fun cancel() = Unit
                }
            }
            val lane = AudioPlaybackCoordinator(
                speaker, StandardTestDispatcher(testScheduler),
                notificationRoute = policy::route,
                alarmPlaybackAllowed = policy::alarmPlaybackAllowed,
            )
            try {
                assertNotNull(lane.submitNotification(Any(), "http://ha/alert.mp3", critical = true) { true })
                runCurrent()
                assertEquals(listOf(NotificationAudioRoute.ALARM), preparing)
                media = volume
                prepared.complete(Unit)
                runCurrent()
                return starts
            } finally {
                prepared.complete(Unit)
                assertTrue(lane.close(1_000))
            }
        }

        assertEquals("still quieter", 1, soundsAfterChange(0.6))
        assertEquals("owner muted", 0, soundsAfterChange(0.0))
        assertEquals("both streams audible at 80%", 1, soundsAfterChange(0.8))
    }
}
