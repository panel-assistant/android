package io.panelassistant.android.media

import android.media.AudioAttributes
import io.panelassistant.android.audio.SpeechGain
import io.panelassistant.android.audio.SpeechKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamedSpeechRunTest {
    @After fun reset() {
        SpeechGain.current = { 1f }
        SpeechGain.broadcast = { SpeechGain.DEFAULT_BROADCAST_GAIN }
        SpeechGain.streamKind = SpeechKind.SPEECH
    }

    /** The channel and gain the output would take for one run of each kind, read as the source plays. */
    private fun outputs(): List<Pair<Int, Float>> {
        val outputs = mutableListOf<Pair<Int, Float>>()
        val source = object : VoiceStreamPlayback {
            override suspend fun play(streamId: String): VoiceStreamEnd {
                outputs += SpeechGain.streamKind.let { it.usage to SpeechGain.forStream(it) }
                return VoiceStreamEnd("played", false)
            }
            override fun ended(streamId: String): VoiceStreamEnd? = null
        }
        runBlocking {
            StreamedSpeechRun(source, "live", SpeechKind.BROADCAST).execute()
            StreamedSpeechRun(source, "timer", SpeechKind.CHIME).execute()
            StreamedSpeechRun(source, "reply").execute()
        }
        return outputs
    }

    @Test fun aBroadcastPlaysOnTheAlarmChannelAtTheProfileGainAndOtherStreamsOnMedia() {
        SpeechGain.broadcast = { 0.4f }
        assertEquals(
            "adaptive volume off",
            listOf(AudioAttributes.USAGE_ALARM to 0.4f, AudioAttributes.USAGE_MEDIA to 1f, AudioAttributes.USAGE_MEDIA to 1f),
            outputs(),
        )
        SpeechGain.current = { 0.5f }
        assertEquals(
            "in a quiet room only the timer keeps its level",
            listOf(AudioAttributes.USAGE_ALARM to 0.2f, AudioAttributes.USAGE_MEDIA to 1f, AudioAttributes.USAGE_MEDIA to 0.5f),
            outputs(),
        )
        SpeechGain.current = { 0f }
        assertEquals(
            "replies set to silence in a quiet room: the broadcast is still heard",
            listOf(AudioAttributes.USAGE_ALARM to 0.2f, AudioAttributes.USAGE_MEDIA to 1f, AudioAttributes.USAGE_MEDIA to 0f),
            outputs(),
        )
    }
}
