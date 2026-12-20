package io.panelassistant.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** A short, softly fading two-tone chime, encoded as mono 16-bit little-endian PCM. */
internal object NotificationChime {
    private const val SAMPLE_RATE = 16_000
    private const val SAMPLE_BYTES = 2
    private const val DURATION_MS = 225
    private const val FRAME_COUNT = SAMPLE_RATE * DURATION_MS / 1000

    fun wav(): ByteArray {
        val dataBytes = FRAME_COUNT * SAMPLE_BYTES
        val wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".encodeToByteArray()).putInt(36 + dataBytes).put("WAVE".encodeToByteArray())
        wav.put("fmt ".encodeToByteArray()).putInt(16)
        wav.putShort(1).putShort(1) // Linear PCM, one channel
        wav.putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * SAMPLE_BYTES)
        wav.putShort(SAMPLE_BYTES.toShort()).putShort(16) // Frame size and bits per sample
        wav.put("data".encodeToByteArray()).putInt(dataBytes)

        repeat(FRAME_COUNT) { frame ->
            val time = frame.toDouble() / SAMPLE_RATE
            val attack = (time / 0.015).coerceAtMost(1.0)
            val release = 1.0 - frame.toDouble() / FRAME_COUNT
            val tone = 0.78 * sin(2.0 * PI * 660 * time) + 0.22 * sin(2.0 * PI * 990 * time)
            val sample = (18_000 * attack * release * release * tone).roundToInt().toShort()
            wav.putShort(sample)
        }
        return wav.array()
    }
}
