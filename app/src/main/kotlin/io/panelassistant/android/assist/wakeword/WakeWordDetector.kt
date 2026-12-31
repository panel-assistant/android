package io.panelassistant.android.assist.wakeword

import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame

/** One wake word heard: which model, its phrase, the window-mean probability (0..1), the cutoff it met and when. */
data class WakeWordHit(
    val modelId: String,
    val phrase: String,
    val probability: Float,
    /** Capture timestamp of the frame that completed the detection, `System.nanoTime()` base. */
    val timestampNs: Long,
    /** The cutoff the mean met, the sensitivity offset applied. */
    val cutoff: Float = 0f,
    /** The speech check's window mean (0..1) when it judged this hit; null when no check was running. */
    val speech: Float? = null,
    /** Milliseconds from the speech check last hearing someone to this hit; null when it has not since its reset. */
    val speechAgoMs: Long? = null,
    /** The speech check's highest window mean over the look-back before this hit; null when none was running. */
    val speechPeak: Float? = null,
    /** Whether a check that holds wakes would have held this one for want of speech. */
    val wouldHold: Boolean = false,
)

/** Hears every scored window mean once a model has warmed up, with the cutoff it is judged against. */
fun interface WakeWordScoreListener {
    fun onScore(modelId: String, mean: Float, cutoff: Float)
}

/** A model ready to score: its manifest plus a scorer bound to it. */
class LoadedWakeWordModel(val config: MicroWakeWordModelConfig, val scorer: WakeWordScorer) : AutoCloseable {
    override fun close() = scorer.close()
}

/**
 * Runs up to [maxActive] wake-word models over the shared microphone stream and reports hits.
 *
 * Detection policy (per model, mirroring the ESPHome `micro_wake_word` component):
 * - every inference's probability enters a ring of [MicroWakeWordModelConfig.slidingWindowSize];
 *   the model fires when the ring mean is at or above [MicroWakeWordModelConfig.probabilityCutoff]
 * - the first [warmupInferences] inferences after load or reset never fire, because the frontend's
 *   noise and gain estimates are still settling
 * - after a hit the ring is cleared and the model stays silent for [cooldownChunks] frames of capture
 *   time, so a lease paused for a turn comes back with the cooldown already spent
 * - with a [speech] check, each hit reports what it heard; only for a model in [holdWithoutSpeech] is a mean
 *   at the cutoff nobody was heard saying held, not fired: the ring is kept and no cooldown starts, so speech
 *   heard while the match lasts still fires it
 *
 * Frames are scored on the delivering thread; [onFrame] does the inference inline and returns.
 * Nothing here touches the main looper.
 */
class WakeWordDetector(
    models: List<LoadedWakeWordModel>,
    private val listener: (WakeWordHit) -> Unit,
    maxActive: Int = DEFAULT_MAX_ACTIVE,
    private val cooldownChunks: Int = DEFAULT_COOLDOWN_CHUNKS,
    private val warmupInferences: Int = DEFAULT_WARMUP_INFERENCES,
    /**
     * Hears the highest window mean of each approach that came within reach of a model's cutoff without
     * firing, once the approach is over, so a wake word that is heard but never quite fires can be diagnosed.
     */
    private val nearMiss: (modelId: String, mean: Float) -> Unit = { _, _ -> },
    /** Added to every model's cutoff: negative wakes more readily, positive asks for a clearer match. */
    private val cutoffOffset: Float = 0f,
    /** Judges whether anyone was speaking when a model matched; owned and closed here. */
    private val speech: SpeechGate? = null,
    /**
     * Hears each approach that met the cutoff but was held for want of speech, once it is over: its highest
     * mean and the highest speech readings while it was held. It takes the place of a near miss.
     */
    private val held: (WakeWordHit) -> Unit = {},
    /** The model ids whose match is held when nobody was heard saying it; for the rest [speech] only reports. */
    private val holdWithoutSpeech: Set<String> = emptySet(),
) : PcmConsumer, AutoCloseable {

    /** True once every loaded model has stopped: the listener is armed but can no longer hear. */
    val exhausted: Boolean get() = slots.isNotEmpty() && slots.all { it.model.scorer.let { s -> s is NativeMicroWakeWord && s.failed } }

    private class Slot(val model: LoadedWakeWordModel) {
        val window = IntArray(model.config.slidingWindowSize)
        var next = 0
        var inferences = 0L
        // Capture time up to which firing stays suppressed after a hit; MIN_VALUE when no cooldown runs.
        var cooldownUntilNs = Long.MIN_VALUE
        var approachPeak = 0f
        // The approach being held for want of speech: its highest mean, the cutoff and speech readings with it.
        var heldPeak = 0f
        var heldCutoff = 0f
        var heldSpeech = 0f
        var heldSpeechPeak = 0f
        var heldSpeechAgoMs: Long? = null

        fun clearWindow() {
            window.fill(0)
            next = 0
        }

        /** Forget the approach in progress, so neither a held nor a near-miss line is logged for it. */
        fun forgetApproach() {
            approachPeak = 0f
            heldPeak = 0f
            heldSpeech = 0f
            heldSpeechPeak = 0f
        }

        fun rearm() {
            clearWindow()
            forgetApproach()
            inferences = 0
        }
    }

    private val slots: List<Slot>

    init {
        require(maxActive >= 1) { "maxActive must be at least 1" }
        require(models.size <= maxActive) { "${models.size} models exceed maxActive=$maxActive" }
        require(cooldownChunks >= 0) { "cooldownChunks must not be negative" }
        require(warmupInferences >= 0) { "warmupInferences must not be negative" }
        slots = models.map(::Slot)
    }

    /**
     * The owner's wake-word test reads the live scores here rather than running a second scorer, which a
     * PX30 could not afford. Set from another thread; null when nothing is listening to the scores.
     */
    @Volatile
    var scoreListener: WakeWordScoreListener? = null

    override fun onFrame(frame: PcmFrame) {
        speech?.onFrame(frame)
        for (slot in slots) {
            // Scoring continues through the cooldown so the window is live again when it ends; only firing
            // is suppressed, for cooldownChunks frames of capture time measured from the hit. Capture time,
            // not delivered frames: a lease paused for a turn comes back with the cooldown spent, and an
            // irregular frame cadence can neither shorten nor stretch it.
            val coolingDown = slot.cooldownUntilNs != Long.MIN_VALUE && frame.timestampNs <= slot.cooldownUntilNs
            val probability = slot.model.scorer.score(frame.samples, frame.samples.size)
            if (probability < 0) continue
            slot.inferences++
            slot.window[slot.next] = probability
            slot.next = (slot.next + 1) % slot.window.size
            if (slot.inferences <= warmupInferences) continue
            if (coolingDown) continue
            val mean = slot.window.sum().toFloat() / (slot.window.size * WakeWordScorer.MAX_PROBABILITY)
            val cutoff = (slot.model.config.probabilityCutoff + cutoffOffset).coerceIn(MIN_CUTOFF, MAX_CUTOFF)
            scoreListener?.onScore(slot.model.config.id, mean, cutoff)
            if (mean >= NEAR_MISS_FLOOR && mean < cutoff) {
                slot.approachPeak = maxOf(slot.approachPeak, mean)
            } else if (mean < NEAR_MISS_FLOOR && slot.heldPeak > 0f) {
                held(
                    WakeWordHit(
                        slot.model.config.id, slot.model.config.wakeWord, slot.heldPeak, frame.timestampNs, slot.heldCutoff,
                        slot.heldSpeech, slot.heldSpeechAgoMs, slot.heldSpeechPeak,
                    ),
                )
                slot.forgetApproach()
            } else if (mean < NEAR_MISS_FLOOR && slot.approachPeak > 0f) {
                nearMiss(slot.model.config.id, slot.approachPeak)
                slot.approachPeak = 0f
            }
            if (mean >= cutoff) {
                val gate = speech?.takeIf { it.running }
                val unheard = gate != null && !gate.heardWithin(frame.timestampNs, SPEECH_LOOKBACK_NS)
                if (gate != null && unheard && slot.model.config.id in holdWithoutSpeech) {
                    if (slot.heldPeak == 0f) slot.heldSpeechAgoMs = gate.sinceHeardMs(frame.timestampNs)
                    slot.heldPeak = maxOf(slot.heldPeak, mean)
                    slot.heldCutoff = cutoff
                    slot.heldSpeech = maxOf(slot.heldSpeech, gate.level)
                    slot.heldSpeechPeak = maxOf(slot.heldSpeechPeak, gate.peakWithin(frame.timestampNs, SPEECH_LOOKBACK_NS))
                    continue
                }
                slot.forgetApproach()
                slot.clearWindow()
                slot.cooldownUntilNs = if (cooldownChunks == 0) Long.MIN_VALUE else frame.timestampNs + cooldownChunks * FRAME_NS
                listener(
                    WakeWordHit(
                        slot.model.config.id, slot.model.config.wakeWord, mean, frame.timestampNs, cutoff,
                        gate?.level, gate?.sinceHeardMs(frame.timestampNs), gate?.peakWithin(frame.timestampNs, SPEECH_LOOKBACK_NS),
                        unheard,
                    ),
                )
            }
        }
    }

    /**
     * The lease was paused for a turn. Each scorer's streaming state still holds what it heard before the
     * pause, often the phrase that started the turn, and would fire again on it within five inferences of
     * the first frame after the turn: the loop owners saw after a reply or a "could not be understood".
     * Reset each scorer and clear its window. No warm-up follows: measured on all four bundled models, a
     * reset scorer's window mean stays below 0.03 on silence and noise, while a warm-up would miss a phrase
     * said as the reply ends. The cooldown keeps running in capture time from the hit. The speech check
     * restarts too, so speech heard before the turn cannot let noise after it through, and an approach held
     * before the turn is forgotten rather than logged.
     */
    override fun onResumed() {
        speech?.reset()
        for (slot in slots) {
            slot.model.scorer.reset()
            slot.clearWindow()
            slot.forgetApproach()
        }
    }

    /** A gap in the stream invalidates every model's streaming context; start each afresh. */
    override fun onDropped(count: Int) {
        speech?.reset()
        for (slot in slots) {
            slot.model.scorer.reset()
            slot.rearm()
        }
    }

    override fun close() {
        slots.forEach { it.model.close() }
        speech?.close()
    }

    companion object {
        const val DEFAULT_MAX_ACTIVE = 2

        /** 2 s of 10 ms frames. */
        const val DEFAULT_COOLDOWN_CHUNKS = 200

        /** One delivered frame's span of capture time. */
        private const val FRAME_NS = 10_000_000L

        /**
         * How long before a wake word fires the speech check may last have heard someone for the wake to stand:
         * a short phrase said across a room can leave the speech window below its cutoff by the time the wake
         * word's own window crosses its cutoff.
         */
        const val SPEECH_LOOKBACK_NS = 1_000_000_000L

        /** Matches ESPHome's MIN_SLICES_BEFORE_DETECTION. */
        const val DEFAULT_WARMUP_INFERENCES = 100

        /** A window mean at or above this, short of the cutoff, is worth a diagnostic line. */
        const val NEAR_MISS_FLOOR = 0.5f
        private const val MIN_CUTOFF = 0.5f
        private const val MAX_CUTOFF = 0.99f

        /** The `voice_sensitivity` setting as an offset to each model's own cutoff. */
        fun cutoffOffset(sensitivity: String?): Float = when (sensitivity?.trim()?.lowercase()) {
            "low" -> 0.02f
            "high" -> -0.12f
            else -> 0f
        }
    }
}
