package io.panelassistant.android.media

import io.panelassistant.android.audio.SpeechGain
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamedSpeechRunTest {
    @After fun reset() {
        SpeechGain.current = { 1f }
        SpeechGain.streamAdaptive = true
    }

    @Test fun theStreamOutputStartsAtTheGainItsRoleAllows() {
        SpeechGain.current = { 0.5f }
        val gains = mutableListOf<Float>()
        // The output reads its gain as it starts, which is when the source plays.
        val source = object : VoiceStreamPlayback {
            override suspend fun play(streamId: String): VoiceStreamEnd {
                gains += SpeechGain.forStream()
                return VoiceStreamEnd("played", false)
            }
            override fun ended(streamId: String): VoiceStreamEnd? = null
        }
        runBlocking {
            StreamedSpeechRun(source, "reply").execute()
            StreamedSpeechRun(source, "timer", adaptive = false).execute()
            StreamedSpeechRun(source, "announce", adaptive = true).execute()
        }
        assertEquals(listOf(0.5f, 1f, 0.5f), gains)
    }
}
