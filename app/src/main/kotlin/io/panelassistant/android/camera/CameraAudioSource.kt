package io.panelassistant.android.camera

/** One sound track shared by every client that asked for it. */
interface CameraAudioSource {
    val format: RtpAudio get() = RtpAudio.AAC

    /** Capability and permission only; must not open the microphone. */
    fun available(): Boolean
    /**
     * A live STREAM lease, or null when capture/foreground/encoder admission fails. [retired] runs at most
     * once, on the capture thread, when the encode stops by itself (an encoder error or a revoked
     * admission) rather than through the returned lease; the lease then delivers nothing more.
     */
    fun start(output: (unit: ByteArray, ptsUs: Long) -> Unit, retired: () -> Unit): AutoCloseable?
}
