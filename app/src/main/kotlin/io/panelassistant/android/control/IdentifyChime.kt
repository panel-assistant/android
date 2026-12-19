package io.panelassistant.android.control

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * The sound a repeat Identify press makes: a soft bell-like chime, in the spirit of the gentle notification sounds
 * phones make at home (maintainer, 2026-12-19: "nice gentle sounds that do not jar with a home"), synthesised here
 * so no recording ships. Each note has a soft attack, a long natural fade and a few quiet overtones, so it rings
 * rather than beeps.
 *
 * The second press plays two rising notes quietly. The third and later play three rising notes, louder and twice,
 * for a panel in another room. It plays on the alarm stream, which a muted media stream does not silence; that
 * stream's own level still bounds it.
 */
internal object IdentifyChime {
    const val RATE = 22_050

    /** A major third, then a major triad: the same notes, so the loud call is the soft one grown. */
    private val SOFT_NOTES = doubleArrayOf(C6, E6)
    private val LOUD_NOTES = doubleArrayOf(C6, E6, G6)
    private const val SOFT_GAIN = 0.22
    private const val LOUD_GAIN = 0.55
    private const val NOTE_STEP_S = 0.16
    private const val NOTE_RING_S = 0.9
    private const val ATTACK_S = 0.012
    private const val DECAY_S = 0.28
    private const val LOUD_REPEAT_GAP_S = 0.45

    /** 16-bit mono samples at [RATE]. Pure, so its shape is a unit test. */
    fun samples(loud: Boolean): ShortArray {
        val notes = if (loud) LOUD_NOTES else SOFT_NOTES
        val gain = if (loud) LOUD_GAIN else SOFT_GAIN
        val phrase = (notes.size - 1) * NOTE_STEP_S + NOTE_RING_S
        val repeats = if (loud) 2 else 1
        val total = phrase * repeats + LOUD_REPEAT_GAP_S * (repeats - 1)
        val out = DoubleArray((total * RATE).toInt())
        for (r in 0 until repeats) {
            val phraseStart = r * (phrase + LOUD_REPEAT_GAP_S)
            notes.forEachIndexed { i, hz ->
                val start = ((phraseStart + i * NOTE_STEP_S) * RATE).toInt()
                val length = (NOTE_RING_S * RATE).toInt()
                for (n in 0 until length) {
                    val t = n.toDouble() / RATE
                    val attack = (t / ATTACK_S).coerceAtMost(1.0)
                    // Fade to exactly zero at the end of the ring, so the note never clicks off.
                    val tail = 1.0 - n.toDouble() / length
                    val envelope = attack * exp(-t / DECAY_S) * tail
                    val tone = sin(2 * PI * hz * t) + 0.25 * sin(2 * PI * 2 * hz * t) + 0.08 * sin(2 * PI * 3 * hz * t)
                    if (start + n < out.size) out[start + n] += envelope * tone / 1.33
                }
            }
        }
        val peak = out.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-9)
        return ShortArray(out.size) { (out[it] / peak * gain * Short.MAX_VALUE).toInt().toShort() }
    }

    fun play(loud: Boolean, executor: ScheduledExecutorService) {
        val pcm = samples(loud)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
                .apply { write(pcm, 0, pcm.size); play() }
        }.getOrNull() ?: return
        val lengthMs = pcm.size * 1000L / RATE
        executor.schedule({ runCatching { track.stop() }; runCatching { track.release() } }, lengthMs + 200L, TimeUnit.MILLISECONDS)
    }

    private const val C6 = 1046.50
    private const val E6 = 1318.51
    private const val G6 = 1567.98
}
