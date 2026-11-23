package io.panelassistant.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationChimeTest {
    @Test fun chimeIsARepeatableShortPcmWavWithAudibleSamples() {
        val bytes = NotificationChime.wav()
        assertArrayEquals(bytes, NotificationChime.wav())
        val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun tag() = ByteArray(4).also { wav.get(it) }.decodeToString()

        assertEquals("RIFF", tag())
        assertEquals(bytes.size - 8, wav.int)
        assertEquals("WAVE", tag())
        assertEquals("fmt ", tag())
        assertEquals(16, wav.int)
        assertEquals(1, wav.short.toInt()) // PCM
        assertEquals(1, wav.short.toInt()) // Mono
        val rate = wav.int
        assertEquals(16_000, rate)
        assertEquals(rate * 2, wav.int)
        assertEquals(2, wav.short.toInt())
        assertEquals(16, wav.short.toInt())
        assertEquals("data", tag())
        assertEquals(wav.remaining() - 4, wav.int)
        assertEquals(225, wav.remaining() * 1000 / (rate * 2))
        assertEquals(0, wav.short.toInt())
        val samples = wav.asShortBuffer()
        assertTrue((0 until samples.limit()).any { samples.get(it) > 1_000 })
        assertEquals(0, samples.get(samples.limit() - 1).toInt())
    }
}
