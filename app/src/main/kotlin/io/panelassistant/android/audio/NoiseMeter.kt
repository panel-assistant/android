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
 * The floor is the quietest smoothed window seen, rising slowly ([floorRiseDbPerWindow]) so a move
 * to a noisier home or a new fan does not pin the reading high forever. Reporting relative to that
 * floor makes readings comparable between panel models whose microphones differ in absolute gain.
 *
 * The smoothed level and the floor live in a [NoiseBaseline] that may outlive the meter: a meter built on
 * the same baseline after a capture pause carries on from the room's measured floor instead of taking its
 * first window as the floor, which would read a loud room as quiet (maintainer, 2026-12-09: "Yes, keep the
 * hold and the baseline").
 *
 * Not thread-safe: call from one thread (the microphone delivery thread). The baseline is updated under
 * its own lock, so a retired meter's last window and its successor's first never interleave.
 */
class NoiseMeter(
    private val windowMs: Int = 1_000,
    private val smoothing: Double = 0.3,
    private val floorRiseDbPerWindow: Double = 0.01,
    private val reportStepDb: Int = 3,
    private val playedSince: (Long) -> Boolean = { false },
    private val baseline: NoiseBaseline = NoiseBaseline(),
    private val onLevel: (Int) -> Unit,
) {
    private val windowSamples = MicrophoneSource.SAMPLE_RATE_HZ * windowMs / 1000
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
        // dBFS of the window; 1e-10 keeps digital silence finite (-100 dBFS).
        val db = 10 * log10(max(meanSquare / (32768.0 * 32768.0), 1e-10))
        val rel = synchronized(baseline) {
            val s = baseline.smoothed?.let { it + smoothing * (db - it) } ?: db
            baseline.smoothed = s
            val f = baseline.floor?.let { if (s < it) s else it + floorRiseDbPerWindow } ?: s
            baseline.floor = f
            max(0.0, s - f).roundToInt()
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
}
