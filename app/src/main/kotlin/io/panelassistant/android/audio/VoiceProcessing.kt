package io.panelassistant.android.audio

import android.util.Log

/** One conversation's echo canceller. Used from the capture thread only. */
internal interface EchoCanceller : AutoCloseable {
    /** Cleans 10 ms of microphone sound in place; [speaker] is what the panel played, null for silence. */
    fun process(samples: ShortArray, speaker: ShortArray?)

    /** What it found and removed since the last call, for the log. */
    fun report(): String

    override fun close()
}

/**
 * Takes the other end's voice, which the panel's own speaker plays, back out of the microphone, and turns down
 * steady noise such as a fan, so that nobody hears themselves in a hands-free conversation.
 *
 * It runs only while [caller] has a track open. The canceller is built with the first frame of a conversation and
 * freed when the conversation ends, so an idle panel pays nothing for it.
 */
internal class ConversationStage(
    private val caller: EchoReference,
    private val nanoTime: () -> Long = System::nanoTime,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    private val open: () -> EchoCanceller? = WebRtcEchoCanceller::open,
) : CaptureStage {
    private var canceller: EchoCanceller? = null
    private var talking = false
    private var frames = 0
    private var heard = 0
    private var nextReportNs = 0L

    override fun process(samples: ShortArray, timestampNs: Long): ShortArray? {
        if (!caller.playing) {
            close()
            return null
        }
        if (!talking) {
            talking = true
            canceller = open()
            nextReportNs = nanoTime() + REPORT_INTERVAL_NS
        }
        val running = canceller ?: return null
        val speaker = caller.frameAt(timestampNs)
        val cleaned = samples.copyOf()
        running.process(cleaned, speaker)
        frames++
        if (speaker != null) heard++
        if (nanoTime() >= nextReportNs) report(running)
        return cleaned
    }

    private fun report(running: EchoCanceller) {
        log("conversation: the caller's sound was known for $heard of $frames frames; ${running.report()}")
        frames = 0
        heard = 0
        nextReportNs = nanoTime() + REPORT_INTERVAL_NS
    }

    override fun close() {
        talking = false
        val running = canceller ?: return
        canceller = null
        try {
            if (frames > 0) report(running)
        } finally {
            running.close()
        }
    }

    private companion object {
        const val TAG = "ha-paneld/conversation"
        const val REPORT_INTERVAL_NS = 10_000_000_000L
    }
}

/** WebRTC's audio processing (echo canceller, noise suppression, high-pass filter), set up in `VoiceProcessing_jni.cpp`. */
internal class WebRtcEchoCanceller private constructor(private var handle: Long) : EchoCanceller {
    override fun process(samples: ShortArray, speaker: ShortArray?) {
        val result = NativeVoiceProcessing.nativeProcess(handle, samples, speaker)
        check(result == 0) { "echo canceller failed ($result)" }
    }

    override fun report(): String {
        val stats = NativeVoiceProcessing.nativeStats(handle)
        return "delay ${stats[0].toInt()} ms, ${"%.1f".format(java.util.Locale.ROOT, stats[2])} dB quieter while it played"
    }

    override fun close() {
        NativeVoiceProcessing.nativeDestroy(handle)
        handle = 0L
    }

    companion object {
        /** Null when the library cannot be loaded or refuses to start; the conversation then goes on uncleaned. */
        fun open(): EchoCanceller? {
            if (!NativeVoiceProcessing.available) return null
            val handle = NativeVoiceProcessing.nativeCreate()
            return if (handle == 0L) null else WebRtcEchoCanceller(handle)
        }
    }
}

/**
 * JNI binding to `libhapaneld_apm.so` (`app/src/main/cpp/voiceprocessing/`). The methods are registered
 * from `JNI_OnLoad` against this class, so its name and package are part of the binary contract.
 */
internal object NativeVoiceProcessing {
    /** True once the library loaded; attempted on first use, never at class init. */
    val available: Boolean by lazy {
        try {
            System.loadLibrary("hapaneld_apm")
            true
        } catch (e: Throwable) {
            Log.w("ha-paneld/conversation", "libhapaneld_apm not loadable; conversations go on uncleaned", e)
            false
        }
    }

    @JvmStatic external fun nativeCreate(): Long

    /** Processes one 10 ms frame in place; [reference] null means the speaker was silent. 0 on success. */
    @JvmStatic external fun nativeProcess(handle: Long, capture: ShortArray, reference: ShortArray?): Int

    /**
     * `[canceller delay ms, canceller ERLE dB, microphone level removed while the speaker played dB]`, -1 where
     * unknown; the last value covers the frames since the previous call.
     */
    @JvmStatic external fun nativeStats(handle: Long): FloatArray

    @JvmStatic external fun nativeDestroy(handle: Long)
}
