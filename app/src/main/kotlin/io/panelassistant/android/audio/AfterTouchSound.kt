package io.panelassistant.android.audio

/**
 * A [PcmConsumer] that hears nothing until the panel's own touch sound is over.
 *
 * The sound plays as a finger lands, before the app can know which button is under it, so a button that opens
 * the microphone would send it as a click. [landedMs] is that touch's `MotionEvent.getEventTime`, which counts
 * on the clock [PcmFrame.timestampNs] does.
 */
class AfterTouchSound(private val downstream: PcmConsumer, landedMs: Long) : PcmConsumer {
    private val fromNs = (landedMs + OVER_MS) * 1_000_000

    override fun onFrame(frame: PcmFrame) {
        if (frame.timestampNs >= fromNs) downstream.onFrame(frame)
    }

    override fun onDropped(count: Int) = downstream.onDropped(count)

    override fun onReset() = downstream.onReset()

    override fun onResumed() = downstream.onResumed()

    private companion object {
        /**
         * On an NSPanel 86 the sound is over 195 ms after the finger, and its frames arrive up to about 120 ms
         * late. Panel Assistant cuts another 120 ms from every broadcast. The soonest first word began at 400 ms.
         */
        const val OVER_MS = 220L
    }
}
