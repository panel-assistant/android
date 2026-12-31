package io.panelassistant.android.media

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Lifts a quiet person's broadcast towards the level of a spoken reply, in place: the same samples, no delay.
 *
 * A broadcast opens with Panel Assistant's chime, which passes unchanged up to the silence after it. From the
 * first word on, the gain is what brings the level of the speech so far to [TARGET], up to [MAX_GAIN]. It starts
 * high, because a first word left quiet is a word lost, and falls as soon as the speaker proves louder. Between
 * words the gain returns to 1, so room noise is not raised, and the level is kept for the next word.
 *
 * The lift never takes a sample past [CEILING], and a sample already past it is left as it was.
 */
internal class BroadcastLift(private val rate: Int) {
    private var chimeHeard = false
    private var speaking = false
    private var silentFrames = 0

    /** Mean square of the speech so far. */
    private var level = TARGET / (MAX_GAIN * MAX_GAIN)
    private var gain = 1.0
    private var fast = 0.0
    private var slow = 0.0
    private var previous = 0.0

    /** The quietest [slow] of this second and of the one before: the room. */
    private var quietest = 1.0
    private var quietestBefore = ASSUMED_ROOM
    private var secondFrames = 0
    private var holdFrames = 0

    /** [length] bytes of 16-bit little-endian mono PCM. */
    fun apply(pcm: ByteArray, length: Int) {
        val frames = length / 2
        val block = rate / 200 // 5 ms
        var from = 0
        while (from < frames) {
            val to = if (frames - from < 2 * block) frames else from + block
            applyBlock(pcm, from, to)
            from = to
        }
    }

    private fun applyBlock(pcm: ByteArray, from: Int, to: Int) {
        val frames = to - from
        var peak = 0
        var sum = 0.0
        for (i in from until to) {
            val value = sample(pcm, i)
            peak = max(peak, abs(value))
            sum += value.toDouble() * value
        }
        if (!speaking) {
            if (peak > SILENCE) {
                chimeHeard = true
                silentFrames = 0
            } else if (chimeHeard) {
                silentFrames += frames
                speaking = silentFrames >= rate * CHIME_GAP_S
            }
            return
        }

        val power = sum / frames / FULL_SCALE_POWER
        val seconds = frames.toDouble() / rate
        fun step(time: Double) = 1 - exp(-seconds / time)
        fast += (power - fast) * step(0.02)
        slow += (power - slow) * step(0.03)
        secondFrames += frames
        if (secondFrames > rate * SETTLE_S) quietest = min(quietest, slow)
        val room = min(quietest, quietestBefore)
        if (secondFrames >= rate) {
            quietestBefore = quietest
            quietest = 1.0
            secondFrames = (rate * SETTLE_S).toInt()
        }

        val voice = fast > max(room * OVER_ROOM, level * UNDER_SPEECH)
        if (voice) {
            holdFrames = (rate * HOLD_S).toInt()
            // The quieter of two blocks, so a single click does not count as loud speech.
            val heard = min(power, previous)
            level += (heard - level) * step(if (heard > level) 0.1 else 0.25)
        } else {
            holdFrames -= frames
        }
        previous = power

        val wanted = if (holdFrames > 0) sqrt(TARGET / level).coerceIn(1.0, MAX_GAIN) else 1.0
        var next = gain + (wanted - gain) * step(if (wanted > gain) 0.004 else if (voice) 0.01 else 0.06)
        if (peak > 0) next = min(next, CEILING / peak).coerceAtLeast(1.0)
        for (i in from until to) {
            val value = sample(pcm, i)
            val limit = max(CEILING, abs(value).toDouble())
            val lifted = (value * (gain + (next - gain) * (i - from) / frames)).coerceIn(-limit, limit).toInt()
            pcm[2 * i] = lifted.toByte()
            pcm[2 * i + 1] = (lifted shr 8).toByte()
        }
        gain = next
    }

    private fun sample(pcm: ByteArray, frame: Int): Int = (pcm[2 * frame].toInt() and 0xFF) or (pcm[2 * frame + 1].toInt() shl 8)

    private companion object {
        fun power(db: Double) = 10.0.pow(db / 10)

        const val FULL_SCALE_POWER = 32_768.0 * 32_768.0

        /** Speech lifted to this leaves at about the level of a spoken reply, its loudest second under -13 dBFS. */
        val TARGET = power(-14.5)
        val MAX_GAIN = 10.0.pow(12.0 / 20)
        val CEILING = 32_768 * 10.0.pow(-1.5 / 20)

        /** The chime ends in 50 ms of silence, which resampling leaves within a few steps of zero. */
        const val SILENCE = 8
        const val CHIME_GAP_S = 0.03

        /** Until a pause has shown the room, it is taken to be at -45 dBFS. */
        val ASSUMED_ROOM = power(-45.0)
        const val OVER_ROOM = 6.0
        val UNDER_SPEECH = power(-16.0)
        const val SETTLE_S = 0.12

        /** Carries the gain through the quiet consonants inside a word. */
        const val HOLD_S = 0.12
    }
}
