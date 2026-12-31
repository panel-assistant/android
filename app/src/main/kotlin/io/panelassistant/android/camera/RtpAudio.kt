package io.panelassistant.android.camera

/** What the stream's sound track carries: how the SDP describes it and which RTP clock it runs on. */
enum class RtpAudio(val clockRate: Int, internal val sdp: List<String>) {
    /** Beside a picture: AAC-LC, the codec Core's HLS stream consumes. */
    AAC(
        16_000,
        listOf(
            "m=audio 0 RTP/AVP 97",
            "a=rtpmap:97 MPEG4-GENERIC/16000/1",
            "a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;config=1408;SizeLength=13;IndexLength=3;IndexDeltaLength=3",
        ),
    ),

    /** Without a picture: G.711 mu-law, which a browser takes as it is, so nothing re-encodes a conversation. */
    PCMU(8_000, MuLaw.SDP),
    ;

    fun rtpTimestamp(ptsUs: Long): Long =
        ((ptsUs / 1_000_000L) * clockRate + (ptsUs % 1_000_000L) * clockRate / 1_000_000L) and 0xFFFF_FFFFL

    internal fun packetizer(ssrc: Int, firstSequence: Int): RtpAudioPacketizer = when (this) {
        AAC -> RtpAacPacketizer(ssrc, firstSequence)
        PCMU -> RtpMuLawPacketizer(ssrc, firstSequence)
    }
}

/** One client's sound track as RTP packets. */
internal interface RtpAudioPacketizer {
    val ssrc: Int

    fun packetize(unit: ByteArray, timestamp: Long): List<ByteArray>
}

/** RFC 3551 mu-law: one packet carries one unit, which is 20 ms and so always fits. */
internal class RtpMuLawPacketizer(override val ssrc: Int, firstSequence: Int) : RtpAudioPacketizer {
    private var nextSequence = firstSequence and 0xFFFF

    override fun packetize(unit: ByteArray, timestamp: Long): List<ByteArray> {
        val packet = MuLaw.packet(unit, nextSequence, timestamp, ssrc)
        nextSequence = (nextSequence + 1) and 0xFFFF
        return listOf(packet)
    }
}
