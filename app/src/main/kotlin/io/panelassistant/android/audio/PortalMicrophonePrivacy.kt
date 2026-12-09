package io.panelassistant.android.audio

/**
 * The microphone mute as the panel reports it: the owner's own mute, Portal's last stable hardware privacy
 * observation and Android's aggregate microphone mute. Unknown or transitional events retain that
 * observation; only a typed OFF can clear it, and the owner's and Android's mutes still win. The owner's
 * mute is read first, so while it is on Android's is never read. Observations and the existing mute
 * publication run under one lock.
 */
internal class PortalMicrophonePrivacy(
    offered: () -> Boolean,
    androidMuted: () -> Boolean,
    ownerMuted: () -> Boolean = { false },
    publish: (muted: Boolean, initial: Boolean) -> Unit,
) : AutoCloseable {
    private var privacyOn = false
    private var closed = false
    val mute = MicrophoneMute(
        read = { offered() && (ownerMuted() || privacyOn || androidMuted()) },
        publish = publish,
    )

    /** Receipt-time state only: the watch schedules the Android read off the receiver thread. */
    @Synchronized
    fun observe(raw: Any?) {
        if (closed) return
        privacyOn = when (raw) {
            0.toByte() -> false
            1.toByte() -> true
            else -> return
        }
    }

    @Synchronized
    fun refresh() {
        if (!closed) mute.refresh()
    }

    @Synchronized
    override fun close() {
        closed = true
        mute.close()
    }
}
