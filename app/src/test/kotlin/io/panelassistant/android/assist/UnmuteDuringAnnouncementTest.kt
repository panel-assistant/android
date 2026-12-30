package io.panelassistant.android.assist

import io.panelassistant.android.audio.MicrophoneCheck
import io.panelassistant.android.audio.MicrophoneSelfCheck
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.FakeMicrophoneSource
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.PcmFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UnmuteDuringAnnouncementTest {
    @Test fun unmutingDuringAnAnnouncementStillChecksAndArmsTheWakeWord() = runTest {
        fun exercise(during: Boolean): Pair<MicrophoneCheck, Boolean> {
            val mic = FakeMicrophoneSource()
            var muted = true
            var playing = false
            val finish = CompletableDeferred<Unit>()
            val voice = VoiceAssistantCoordinator(
                scope = this,
                settings = { VoiceSettings(true, listOf("okay_nabu"), emptyMap()) },
                microphone = { MicrophonePresence.UNPROVEN },
                source = { mic },
                muted = { muted },
                engineFactory = WakeWordEngineFactory { _, _ ->
                    object : WakeWordEngine {
                        override fun onFrame(frame: PcmFrame) = Unit
                        override fun close() = Unit
                    }
                },
                runnerFactory = { error("playback only") },
                playback = AssistPlayback {
                    playing = true
                    finish.await()
                },
                foregroundMicrophone = { true },
                state = VoiceStateAuthority(),
            )
            fun unmute() {
                muted = false
                voice.microphoneMuteChanged()
                runCurrent()
            }
            try {
                voice.start()
                assertTrue(voice.microphoneStatus().muted)
                assertTrue(mic.activeLeases.isEmpty())
                voice.announce(VoiceAnnouncement("message.mp3", null, listenAfter = false) {})
                runCurrent()
                assertTrue(playing && voice.running)
                if (during) unmute()
                finish.complete(Unit)
                runCurrent()
                assertFalse(voice.running)
                if (!during) unmute()
                assertFalse(voice.microphoneStatus().muted)

                repeat(MicrophoneSelfCheck.SETTLE_FRAMES + MicrophoneSelfCheck.MEASURE_FRAMES) { n ->
                    mic.pushFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { i ->
                        ((n * 7 + i * 13) % 400 - 200).toShort()
                    }, timestampNs = n * 10_000_000L)
                    advanceTimeBy(10L)
                }
                advanceTimeBy(60_000)
                runCurrent()
                val awake = voice.listening && mic.activeLeases.any { it.purpose == MicPurpose.WAKE_WORD }
                return voice.microphoneStatus().check to awake
            } finally {
                finish.complete(Unit)
                voice.stop()
                runCurrent()
            }
        }

        val ready = MicrophoneCheck.PASSED to true
        assertEquals("unmute after playback", ready, exercise(during = false))
        assertEquals("unmute during playback", ready, exercise(during = true))
    }
}
