package io.panelassistant.android.camera

/**
 * G.711 mu-law at 8 kHz: the talk-back track, and the sound of a panel without a camera.
 *
 * Mu-law and never A-law: every browser offers both, but go2rtc repacks A-law on its way to a camera into
 * packets of 1,024 bytes, so each word would arrive 128 ms late.
 */
internal object MuLaw {
    const val RATE_HZ = 8_000
    private const val PAYLOAD_TYPE = 0
    const val SILENCE: Byte = -1

    /** The media description's opening lines, for either direction. */
    val SDP = listOf("m=audio 0 RTP/AVP $PAYLOAD_TYPE", "a=rtpmap:$PAYLOAD_TYPE PCMU/$RATE_HZ")

    fun encode(sample: Short): Byte {
        val sign = if (sample < 0) 0x80 else 0
        val magnitude = minOf(kotlin.math.abs(sample.toInt()), CLIP) + BIAS
        val exponent = 24 - Integer.numberOfLeadingZeros(magnitude)
        return (sign or (exponent shl 4) or ((magnitude shr (exponent + 3)) and 0x0F)).inv().toByte()
    }

    fun decode(code: Byte): Short {
        val bits = code.toInt().inv()
        val magnitude = ((((bits and 0x0F) shl 3) + BIAS) shl ((bits and 0x70) shr 4)) - BIAS
        return (if (bits and 0x80 != 0) -magnitude else magnitude).toShort()
    }

    /** One 20 ms unit as an RTP packet. */
    fun packet(unit: ByteArray, sequence: Int, timestamp: Long, ssrc: Int): ByteArray =
        java.nio.ByteBuffer.allocate(HEADER_BYTES + unit.size)
            .put(VERSION.toByte()).put(PAYLOAD_TYPE.toByte())
            .putShort(sequence.toShort()).putInt(timestamp.toInt()).putInt(ssrc).put(unit).array()

    /** The sound in an RTP packet, or null when it is not a packet of ours. */
    fun payload(packet: ByteArray): ByteArray? {
        if (packet.size < HEADER_BYTES || packet[0].toInt() and 0xC0 != VERSION || packet[1].toInt() and 0x7F != PAYLOAD_TYPE) return null
        val flags = packet[0].toInt()
        var start = HEADER_BYTES + (flags and 0x0F) * 4
        if (flags and 0x10 != 0) {
            if (start + 4 > packet.size) return null
            start += 4 + (((packet[start + 2].toInt() and 0xFF) shl 8) or (packet[start + 3].toInt() and 0xFF)) * 4
        }
        val end = packet.size - if (flags and 0x20 != 0) packet.last().toInt() and 0xFF else 0
        return if (start < end) packet.copyOfRange(start, end) else null
    }

    /** Whose sound a packet that has a [payload] carries. */
    fun source(packet: ByteArray): Int = java.nio.ByteBuffer.wrap(packet).getInt(8)

    private const val HEADER_BYTES = 12
    private const val VERSION = 0x80
    private const val BIAS = 0x84
    private const val CLIP = 32_635
}
