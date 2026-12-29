package io.panelassistant.android.audio

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Room noise level from canonical microphone frames, as decibels above the panel's own quiet floor.
 *
 * Only a number leaves this class: frames are reduced to a mean square per one-second window and
 * discarded. When a window closes, [playedSince] is asked whether the panel played any sound from the
 * window's first sample on (a [PlaybackActivity], which also counts the echo tail after a stop); such a
 * window is discarded, so the panel's own replies, announcements and media never raise the reading.
 *
 * The floor is the quietest smoothed window seen, rising slowly ([floorRiseDbPerWindow], about 9 dB a
 * day) so a move to a noisier home does not pin the reading high forever, while fans that run all day still
 * read as noise: they measured about 12 dB above the same room's quiet (2026-12-27). Reporting relative to that
 * floor makes readings comparable between panel models whose microphones differ in absolute gain.
 *
 * The smoothed level and the floor live in a [NoiseBaseline] that may outlive the meter: a meter built on
 * the same baseline after a capture pause carries on from the room's measured floor instead of taking its
 * first window as the floor, which would read a loud room as quiet (maintainer, 2026-12-09: "Yes, keep the
 * hold and the baseline").
 *
 * Only the meter that owns the baseline writes it. A meter claims the baseline when it is built, and its
 * owner can [NoiseBaseline.release] it; the ownership check and the write happen under the baseline's lock,
 * so once a meter is released, a window it was still closing (a retired capture callback in flight) never
 * moves the floor or the smoothed level.
 *
 * Not thread-safe: call from one thread (the microphone delivery thread).
 */
class NoiseMeter(
    private val windowMs: Int = 1_000,
    private val smoothing: Double = 0.3,
    private val floorRiseDbPerWindow: Double = 0.0001,
    private val reportStepDb: Int = 3,
    private val playedSince: (Long) -> Boolean = { false },
    private val baseline: NoiseBaseline = NoiseBaseline(),
    private val onLevel: (Int) -> Unit,
) {
    private val windowSamples = MicrophoneSource.SAMPLE_RATE_HZ * windowMs / 1000

    init {
        synchronized(baseline) { baseline.owner = this }
    }
    private var sumSquares = 0.0
    private var samples = 0
    private var reported: Int? = null
    private var windowStartNs = 0L

    /** Last reported level in dB above the floor, or null before the first window. */
    val level: Int? get() = reported

    fun onFrame(frame: PcmFrame) {
        if (samples == 0) windowStartNs = frame.timestampNs
        for (s in frame.samples) {
            val v = s.toDouble()
            sumSquares += v * v
        }
        samples += frame.samples.size
        if (samples >= windowSamples) closeWindow()
    }

    /** A capture gap: the partial window spans it, so drop it. Smoothing and floor survive. */
    fun reset() = discardWindow()

    private fun discardWindow() {
        sumSquares = 0.0
        samples = 0
    }

    private fun closeWindow() {
        val meanSquare = sumSquares / samples
        val tainted = playedSince(windowStartNs)
        discardWindow()
        if (tainted) return
        val rel = synchronized(baseline) {
            if (baseline.owner !== this) return
            val floor = baseline.floor
            // Every sample zero is a muted microphone, or one that sends nothing between sounds: it reads as quiet
            // but teaches no floor, because one far below the room's own quiet would take days to rise again.
            val silent = meanSquare == 0.0
            val db = if (silent) floor else 10 * log10(meanSquare / (32768.0 * 32768.0)) // dBFS of the window
            if (db == null) {
                0 // silent since the start: nothing heard yet
            } else {
                val s = baseline.smoothed?.let { it + smoothing * (db - it) } ?: db
                baseline.smoothed = s
                val f = if (floor == null || s < floor) s else if (silent) floor else floor + floorRiseDbPerWindow
                baseline.floor = f
                max(0.0, s - f).roundToInt()
            }
        }
        val last = reported
        if (last == null || kotlin.math.abs(rel - last) >= reportStepDb) {
            reported = rel
            onLevel(rel)
        }
    }
}

/** The room's smoothed level and quiet floor in dBFS, kept across capture pauses by the meter's owner. */
class NoiseBaseline {
    internal var smoothed: Double? = null
    internal var floor: Double? = null
    internal var owner: NoiseMeter? = null

    /** [meter] may no longer write this baseline; a later meter claims it when built. */
    fun release(meter: NoiseMeter) = synchronized(this) {
        if (owner === meter) owner = null
    }
}
