package io.panelassistant.android.audio

/**
 * Owns the room noise sensor's microphone lease and the adaptive gain for replies and announcements.
 *
 * The sensor is its own opt-in, off by default and independent of voice (maintainer, 2026-12-04: "Opt-in,
 * separate setting, off by default"). While it is on and the microphone is admitted (offered, permitted,
 * its mute read and off), it holds a [MicPurpose.NOISE] lease on the shared source; with voice on, that
 * lease shares the wake word's capture, so nothing extra is opened. Only the level leaves: [publish] gets dB
 * above the panel's floor, or null whenever the sensor is not listening.
 *
 * Every lease is one generation. A level is published only while its generation is current, checked under
 * [publishLock], and ending a generation publishes null under the same lock, so a frame callback still in
 * flight from a retired lease can never republish a number after a stop, a mute or a page yield.
 *
 * It steps aside for a dashboard page that records ([yieldToPage]) like the wake word does.
 *
 * A pause is not a new room. The [NoiseBaseline] (smoothed level and quiet floor) lives as long as the
 * monitor, so the meter after a page pause, a mute, a stop or a route rebuild carries on from the measured
 * floor; the first reading after it is the room's, not a fresh 0 dB, and a manual volume hold ends only on
 * a measured change of the room (maintainer, 2026-12-09: "Yes, keep the hold and the baseline"). A new input
 * with a quieter microphone lowers the floor at once; a louder one reads high until the floor rises, which at
 * worst plays replies at the panel volume the owner set.
 */
class RoomNoiseMonitor(
    private val enabled: () -> Boolean,
    private val admitted: () -> Boolean,
    private val source: () -> MicrophoneSource?,
    private val foreground: (Boolean) -> Boolean,
    private val publish: (Int?) -> Unit,
    private val playedSince: (Long) -> Boolean = { false },
    private val adaptiveEnabled: () -> Boolean = { false },
    private val quietPercent: () -> Int = { 100 },
    private val log: (String) -> Unit = {},
) {
    private var lease: MicLease? = null
    // Dashboard pages holding the microphone; overlapping grants each hold until their own end, as for voice.
    private var pageHolds = 0
    private val adaptive = AdaptiveVolume()
    private val baseline = NoiseBaseline()

    // Guards [current], [published], [adaptive] and every call to [publish].
    private val publishLock = Any()
    private var current: NoiseMeter? = null
    private var published: Int? = null

    /** Re-read the settings and admission; take or release the lease to match. Idempotent. */
    @Synchronized
    fun refresh() {
        val want = enabled() && admitted() && pageHolds == 0
        if (want && lease == null) start() else if (!want) stop()
    }

    /** Drop the lease so the shared source can be rebuilt on a new route; [refresh] takes it again. */
    @Synchronized
    fun release() = stop()

    @Synchronized
    fun yieldToPage() {
        pageHolds += 1
        stop()
    }

    /** One page has finished recording; listen again once none holds the microphone. Unpaired: harmless. */
    @Synchronized
    fun resumeAfterPage() {
        if (pageHolds == 0) return
        pageHolds -= 1
        if (pageHolds == 0) refresh()
    }

    /** Last published level in dB above the floor, or null while not listening. */
    val level: Int? get() = synchronized(publishLock) { published }

    /**
     * The owner (or Home Assistant) changed the panel volume. Without a reading there is no level to hold
     * against, so a change then (the app's own volume set at start, before the first window) holds nothing.
     */
    fun onManualVolumeChange() {
        // The hold lives under the publish lock, which the level callback already holds: never the monitor.
        val at = synchronized(publishLock) {
            val at = published ?: return
            adaptive.onManualChange(at)
            at
        }
        if (adaptiveEnabled()) log("adaptive volume: full volume after a volume change at $at dB")
    }

    /** Gain for the next reply or announcement: 1 unless adaptive volume is on and the sensor has a reading. */
    fun speechGain(): Float {
        if (!adaptiveEnabled()) return 1f
        val quiet = quietPercent()
        return synchronized(publishLock) { adaptive.gain(published, quiet) }
    }

    private fun start() {
        val mic = source() ?: return
        if (!foreground(true)) {
            log("room noise: microphone foreground refused")
            return
        }
        lateinit var m: NoiseMeter
        m = NoiseMeter(playedSince = playedSince, baseline = baseline, onLevel = { db ->
            synchronized(publishLock) {
                if (current !== m) return@synchronized
                // Only the number, and only on a change of a whole report step: no audio is logged.
                log("room noise: $db dB above floor")
                published = db
                adaptive.onLevel(db)
                publish(db)
            }
        })
        synchronized(publishLock) { current = m }
        lease = runCatching {
            mic.lease(MicPurpose.NOISE, consumer = object : PcmConsumer {
                override fun onFrame(frame: PcmFrame) = synchronized(m) { m.onFrame(frame) }
                override fun onDropped(count: Int) = synchronized(m) { m.reset() }
            })
        }.onFailure { log("room noise: lease failed: ${it.javaClass.simpleName}") }.getOrNull()
        if (lease == null) {
            endGeneration()
            foreground(false)
        } else {
            log("room noise: listening")
        }
    }

    /** End the generation (clearing the reading) whether or not a lease is held, then release it. */
    private fun stop() {
        endGeneration()
        val held = lease ?: return
        lease = null
        held.close()
        log("room noise: stopped")
        foreground(false)
    }

    private fun endGeneration() {
        // The retired meter stops writing the baseline first, so a window it is still closing cannot move
        // the floor the next meter carries on from. Never nested in [publishLock]: the meter holds the
        // baseline lock only while it computes, and publishes after letting it go.
        synchronized(publishLock) { current }?.let(baseline::release)
        retire()
    }

    private fun retire() = synchronized(publishLock) {
        current = null
        if (published != null) published = null
        publish(null)
    }
}
