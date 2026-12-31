package io.panelassistant.android.assist.wakeword

import android.content.Context
import io.panelassistant.android.audio.PcmFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Whether someone is speaking, judged by the bundled microWakeWord voice-activity model, so each wake can say
 * whether anyone was heard saying it, and a wake word the owner chose in `voice_require_speech` is held rather
 * than fired when nobody was.
 *
 * It follows the ESPHome `micro_wake_word` component's VAD check: the model scores the same microphone stream
 * as the wake words, every inference enters a ring of [MicroWakeWordModelConfig.slidingWindowSize], and speech
 * is heard while the ring's sum is above [HEARD_CUTOFF] times its size. It differs from ESPHome twice, both so
 * a phrase someone says is not taken for noise: that cutoff is lower than the model's manifest asks for, and a
 * wake word may fire on speech heard shortly before it ([heardWithin]), not only on the ring current when it
 * fires, because on a far-field panel the ring has often fallen again by the end of a short phrase.
 *
 * It fails open: the detector consults it only while it is [running], so a panel whose speech check cannot
 * run, or has not yet scored since its last reset, wakes as it did without one.
 *
 * Scored on the delivering thread, like the wake words; not thread-safe.
 */
class SpeechGate(private val model: LoadedWakeWordModel) : AutoCloseable {
    private val window = IntArray(model.config.slidingWindowSize)
    private var next = 0
    private var inferences = 0L
    private var lastHeardNs = Long.MIN_VALUE

    // The window sum after each recent inference and when it was made, for the peak over a span.
    private val recentNs = LongArray(RECENT_INFERENCES) { Long.MIN_VALUE }
    private val recentSum = IntArray(RECENT_INFERENCES)
    private var recentNext = 0

    // The ring's sum must exceed this, in the scorer's 0..255 units, as ESPHome compares it.
    private val threshold = HEARD_CUTOFF * WakeWordScorer.MAX_PROBABILITY * window.size

    /** Score one frame; call before the wake words judge the same frame. */
    fun onFrame(frame: PcmFrame) {
        val probability = model.scorer.score(frame.samples, frame.samples.size)
        if (probability < 0) return
        inferences++
        window[next] = probability
        next = (next + 1) % window.size
        val sum = window.sum()
        if (sum > threshold) lastHeardNs = frame.timestampNs
        recentNs[recentNext] = frame.timestampNs
        recentSum[recentNext] = sum
        recentNext = (recentNext + 1) % RECENT_INFERENCES
    }

    /** The highest window mean, 0..1, over the inferences made within [spanNs] before [nowNs]. */
    fun peakWithin(nowNs: Long, spanNs: Long): Float {
        var peak = 0
        for (i in recentNs.indices) {
            if (recentNs[i] != Long.MIN_VALUE && nowNs - recentNs[i] <= spanNs) peak = maxOf(peak, recentSum[i])
        }
        return peak.toFloat() / (window.size * WakeWordScorer.MAX_PROBABILITY)
    }

    /** The current window mean, 0..1, for the log lines. */
    val level: Float get() = window.sum().toFloat() / (window.size * WakeWordScorer.MAX_PROBABILITY)

    /** Whether the window said someone was speaking at any frame within [spanNs] before [nowNs]. */
    fun heardWithin(nowNs: Long, spanNs: Long): Boolean = lastHeardNs != Long.MIN_VALUE && nowNs - lastHeardNs <= spanNs

    /** Milliseconds from the window last saying someone was speaking to [nowNs]; null if not since the reset. */
    fun sinceHeardMs(nowNs: Long): Long? = if (lastHeardNs == Long.MIN_VALUE) null else (nowNs - lastHeardNs) / 1_000_000

    /** Whether the check is live: it has scored since its last reset and its engine has not stopped. */
    val running: Boolean get() = inferences > 0 && !model.scorer.let { it is NativeMicroWakeWord && it.failed }

    /** Forget the stream, as the wake words do after a gap. */
    fun reset() {
        model.scorer.reset()
        window.fill(0)
        next = 0
        inferences = 0
        lastHeardNs = Long.MIN_VALUE
        recentNs.fill(Long.MIN_VALUE)
        recentNext = 0
    }

    override fun close() = model.close()

    companion object {
        /**
         * The window mean above which someone counts as speaking. The manifest's 0.5 held a real wake word said
         * quietly near a panel, which read 0.25; noise mistaken for a wake word in a silent room can read below 0.1.
         */
        private const val HEARD_CUTOFF = 0.2f

        /**
         * The bundled wake words an owner may choose to hold. Measured on synthesised and recorded phrases, the
         * check misses about 1 in 1,000 of these; it misses more than 1 in 100 of Alexa, and an imported model has
         * not been measured, so neither is offered.
         */
        val HOLDABLE: Set<String> = setOf("hey_jarvis", "hey_mycroft", "okay_nabu")

        // Covers a second of inferences at the 10 ms frame rate, the finest stride a model can have.
        private const val RECENT_INFERENCES = 128
    }
}

/**
 * The bundled microWakeWord voice-activity model (`assets/vad/`, Apache-2.0, see its `NOTICE.txt`), loaded fresh
 * each time the wake-word listener is armed. It lives outside `assets/wakeword/` so it is never offered as a
 * wake word, and it keeps its upstream manifest's window; [SpeechGate] sets its own cutoff.
 */
internal object SpeechModel {
    private const val ASSET_DIR = "vad"
    private const val ID = "vad"

    /** The model, or null when this ABI has no engine or the asset cannot be read. */
    fun load(context: Context): LoadedWakeWordModel? = loadAssetModel(context, ASSET_DIR, ID)
}

/** A microWakeWord model shipped as `<dir>/<id>.json` plus its `.tflite`, or null when it cannot be loaded. */
internal fun loadAssetModel(
    context: Context,
    dir: String,
    id: String,
    adjust: (MicroWakeWordModelConfig) -> MicroWakeWordModelConfig = { it },
): LoadedWakeWordModel? = runCatching {
    val manifest = context.assets.open("$dir/$id.json").bufferedReader().use { it.readText() }
    val config = adjust(MicroWakeWordModelConfig.parse(id, manifest))
    val bytes = context.assets.open("$dir/${config.modelFile}").use { it.readBytes() }
    val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.rewind() }
    NativeMicroWakeWord.create(buffer, config)?.let { LoadedWakeWordModel(config, it) }
}.getOrNull()
