package io.panelassistant.android.assist.wakeword

import io.panelassistant.android.assist.MicroWakeWordEngineFactory
import io.panelassistant.android.assist.WakeWordActivation
import io.panelassistant.android.assist.WakeWordEngine
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.testsupport.TestSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Room noise that a wake-word model mistakes for its phrase must not wake the panel while nobody speaks, and a
 * phrase someone says must still wake it. The engine is built the way the service builds it, through
 * [MicroWakeWordEngineFactory], with scripted scores for the wake word and for the bundled speech model, whose
 * shipped manifest sets the speech check's window.
 */
class WakeWordSpeechGateTest {

    /** Scores whatever the test sets, one inference per frame. */
    private class ScriptedScorer : WakeWordScorer {
        var next = 0
        var resets = 0
        override fun score(samples: ShortArray, count: Int) = next
        override fun reset() {
            resets++
        }
        override fun close() {}
    }

    private val wakeConfig = MicroWakeWordModelConfig(
        id = "okay_nabu",
        wakeWord = "okay nabu",
        author = "test",
        website = null,
        modelFile = "okay_nabu.tflite",
        trainedLanguages = listOf("en"),
        version = 2,
        probabilityCutoff = 0.9f,
        featureStepSizeMs = 10,
        slidingWindowSize = 4,
        tensorArenaSize = 0,
    )

    // Source-text reason: the speech check's window comes from the manifest the panel loads, so the tests judge
    // against the shipped value rather than a copy of it.
    private val speechConfig = MicroWakeWordModelConfig.parse("vad", TestSources.asset("vad/vad.json").readText())

    private val logs = mutableListOf<String>()
    private val activations = mutableListOf<WakeWordActivation>()
    private val wake = ScriptedScorer()
    private val speech = ScriptedScorer()
    private var clockNs = 0L

    /** [holds] is the owner's `voice_require_speech` choice, read when the engine is built. */
    private fun engine(
        speechModel: (() -> LoadedWakeWordModel?)? = { LoadedWakeWordModel(speechConfig, speech) },
        holds: Set<String> = setOf("okay_nabu"),
        words: List<String> = listOf("okay_nabu"),
    ): WakeWordEngine {
        val factory = MicroWakeWordEngineFactory(
            load = { id -> LoadedWakeWordModel(wakeConfig.copy(id = id), wake) },
            log = { logs += it },
            speechModel = speechModel,
            speechHolds = { holds },
        )
        return requireNotNull(factory.create(words) { activations += it })
    }

    /** [frames] 10 ms frames of room sound, the wake word scored [wakeScore] and speech [speechScore]. */
    private fun WakeWordEngine.hear(frames: Int, wakeScore: Int, speechScore: Int) {
        wake.next = wakeScore
        speech.next = speechScore
        repeat(frames) {
            clockNs += 10_000_000L
            onFrame(PcmFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 3_277 }, timestampNs = clockNs))
        }
    }

    /** Past the detector's warm-up, in a quiet room. */
    private fun WakeWordEngine.warm() = hear(frames = 200, wakeScore = 0, speechScore = 0)

    private fun events() = logs.filter { it.contains(" fired at ") || it.contains(" held at ") }

    /** Exactly one fired or held line was logged, and it starts with [prefix]. */
    private fun assertOneEvent(prefix: String) {
        val lines = events()
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines[0], lines[0].startsWith(prefix))
    }

    @Test
    fun `a match while nobody speaks is held, not fired, and logged once when it is over`() {
        val engine = engine()
        engine.warm()
        // Two seconds of noise the model takes for its phrase.
        engine.hear(frames = 200, wakeScore = 255, speechScore = 0)
        engine.hear(frames = 5, wakeScore = 0, speechScore = 0)

        assertEquals(emptyList<WakeWordActivation>(), activations)
        assertEquals(
            listOf(
                "wake word okay_nabu held at 1.00 (cutoff 0.90), nobody speaking, " +
                    "level rms -20.0 dBFS peak -20.0 dBFS clipped 0, speech 0.00 not heard, peak 0.00",
            ),
            events(),
        )
        assertEquals("wake word speech check armed for okay_nabu", logs.first())
    }

    @Test
    fun `only the wake words the owner chose are held`() {
        // Both words match the same noise; the owner chose one of them, and one the panel does not listen for.
        val engine = engine(holds = setOf("hey_jarvis", "hey_mycroft"), words = listOf("okay_nabu", "hey_jarvis"))
        engine.warm()
        engine.hear(frames = 4, wakeScore = 255, speechScore = 0)
        engine.hear(frames = 5, wakeScore = 0, speechScore = 0)

        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
        assertEquals("wake word speech check armed for hey_jarvis", logs.first())
        assertEquals(listOf("wake word okay_nabu fired", "wake word hey_jarvis held"), events().map { it.substringBefore(" at ") })
    }

    @Test
    fun `a wake word said while someone speaks fires and logs what the speech check heard`() {
        val engine = engine()
        engine.warm()
        engine.hear(frames = 5, wakeScore = 0, speechScore = 255)
        engine.hear(frames = 4, wakeScore = 255, speechScore = 255)

        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
        assertEquals(
            listOf("wake word okay_nabu fired at 1.00 (cutoff 0.90), level rms -20.0 dBFS peak -20.0 dBFS clipped 0, speech 1.00 heard 0 ms before, peak 1.00"),
            events(),
        )
    }

    @Test
    fun `speech heard while a held match lasts fires it, once, with no held line`() {
        val engine = engine()
        engine.warm()
        engine.hear(frames = 10, wakeScore = 255, speechScore = 0)
        assertEquals(emptyList<WakeWordActivation>(), activations)
        // Three of five inferences at full scale take the window mean to 0.6, above the cutoff.
        engine.hear(frames = 3, wakeScore = 255, speechScore = 255)
        engine.hear(frames = 10, wakeScore = 0, speechScore = 0)

        assertEquals(1, activations.size)
        assertOneEvent("wake word okay_nabu fired at 1.00")
    }

    /**
     * Speech, then [quietFrames] of quiet, then noise the wake word matches on its fourth frame. The speech
     * window of five last says speech on its third quiet inference, so the match comes `quietFrames + 1`
     * frames after it.
     */
    private fun WakeWordEngine.speechThenNoise(quietFrames: Int) {
        warm()
        hear(frames = 5, wakeScore = 0, speechScore = 255)
        hear(frames = quietFrames, wakeScore = 0, speechScore = 0)
        hear(frames = 4, wakeScore = 255, speechScore = 0)
        hear(frames = 5, wakeScore = 0, speechScore = 0)
    }

    private val lookbackFrames = (WakeWordDetector.SPEECH_LOOKBACK_NS / 10_000_000L).toInt()

    @Test
    fun `a wake word whose speech ended within the look-back fires`() {
        engine().speechThenNoise(quietFrames = lookbackFrames - 1)

        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
        assertOneEvent("wake word okay_nabu fired at 1.00")
        assertTrue(events()[0], events()[0].endsWith("speech 0.00 heard ${lookbackFrames * 10} ms before, peak 0.40"))
    }

    @Test
    fun `speech that ended before the look-back no longer lets noise wake the panel`() {
        engine().speechThenNoise(quietFrames = lookbackFrames)

        assertEquals(emptyList<WakeWordActivation>(), activations)
        assertOneEvent("wake word okay_nabu held at 1.00")
        assertTrue(events()[0], events()[0].endsWith("speech 0.00 heard ${lookbackFrames * 10 + 10} ms before, peak 0.20"))
    }

    @Test
    fun `quiet speech reading over a fifth of full scale wakes the panel and a reading of a fifth does not`() {
        val engine = engine()
        engine.warm()
        // Five inferences at 51 of 255 average exactly a fifth of full scale.
        engine.hear(frames = 20, wakeScore = 255, speechScore = 51)
        engine.hear(frames = 5, wakeScore = 0, speechScore = 0)
        assertEquals(emptyList<WakeWordActivation>(), activations)
        assertOneEvent("wake word okay_nabu held at 1.00")
        assertTrue(events()[0], events()[0].endsWith("speech 0.20 not heard, peak 0.20"))

        engine.hear(frames = 5, wakeScore = 0, speechScore = 52)
        engine.hear(frames = 4, wakeScore = 255, speechScore = 52)
        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
    }

    @Test
    fun `each held line gives the highest reading of its own match`() {
        val engine = engine()
        engine.warm()
        // A faint sound, too faint to be speech, that is gone more than a second before the match is over.
        engine.hear(frames = 10, wakeScore = 255, speechScore = 46)
        engine.hear(frames = 150, wakeScore = 255, speechScore = 0)
        engine.hear(frames = 5, wakeScore = 0, speechScore = 0)
        // Then a match in silence.
        engine.hear(frames = 10, wakeScore = 255, speechScore = 0)
        engine.hear(frames = 5, wakeScore = 0, speechScore = 0)

        assertEquals(emptyList<WakeWordActivation>(), activations)
        assertEquals(listOf("peak 0.18", "peak 0.00"), events().map { it.substringAfterLast(", ") })
    }

    @Test
    fun `a speech check that cannot load leaves the wake word firing as before`() {
        val engine = engine(speechModel = { null })
        engine.warm()
        engine.hear(frames = 4, wakeScore = 255, speechScore = 0)

        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
        assertEquals("wake word speech check unavailable; wakes fire without it", logs.first())
        assertEquals(
            listOf("wake word okay_nabu fired at 1.00 (cutoff 0.90), level rms -20.0 dBFS peak -20.0 dBFS clipped 0"),
            events(),
        )
    }

    @Test
    fun `a speech check that has not scored yet does not hold a wake`() {
        val engine = engine()
        // The speech engine has made no inference since it was armed: it cannot hold the wake word.
        engine.hear(frames = 200, wakeScore = 0, speechScore = WakeWordScorer.NO_INFERENCE)
        engine.hear(frames = 4, wakeScore = 255, speechScore = WakeWordScorer.NO_INFERENCE)

        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
    }

    @Test
    fun `a gap in the stream restarts the speech check with the wake words`() {
        val engine = engine()
        engine.warm()
        engine.hear(frames = 5, wakeScore = 0, speechScore = 255)
        engine.onDropped(3)
        assertEquals(1, speech.resets)

        // The wake word warms up again while the speech engine refills its stride; then noise matches, and the
        // first speech inference after the gap is silence. Speech from before the gap must not let it through.
        engine.hear(frames = 103, wakeScore = 0, speechScore = WakeWordScorer.NO_INFERENCE)
        engine.hear(frames = 3, wakeScore = 255, speechScore = WakeWordScorer.NO_INFERENCE)
        engine.hear(frames = 1, wakeScore = 255, speechScore = 0)
        engine.hear(frames = 5, wakeScore = 0, speechScore = 0)
        assertEquals(emptyList<WakeWordActivation>(), activations)
        assertOneEvent("wake word okay_nabu held at 1.00")
    }

    @Test
    fun `a held match cut off by a gap in the stream is not logged later`() {
        val engine = engine()
        engine.warm()
        engine.hear(frames = 10, wakeScore = 255, speechScore = 0)
        engine.onDropped(3)
        engine.hear(frames = 200, wakeScore = 0, speechScore = 0)

        assertEquals(emptyList<String>(), events())
    }

    @Test
    fun `speech heard before an Assist turn does not let noise after it wake the panel`() {
        val engine = engine()
        engine.warm()
        engine.hear(frames = 5, wakeScore = 0, speechScore = 255)
        engine.onResumed()
        assertEquals(1, speech.resets)

        // Back from the turn, noise matches at once; the first speech inference after the resume is silence.
        engine.hear(frames = 3, wakeScore = 255, speechScore = WakeWordScorer.NO_INFERENCE)
        engine.hear(frames = 1, wakeScore = 255, speechScore = 0)
        engine.hear(frames = 5, wakeScore = 0, speechScore = 0)
        assertEquals(emptyList<WakeWordActivation>(), activations)
        assertOneEvent("wake word okay_nabu held at 1.00")
    }

    @Test
    fun `a measuring speech check fires on noise nobody speaks and says it would have held it`() {
        val engine = engine(holds = emptySet())
        engine.warm()
        engine.hear(frames = 4, wakeScore = 255, speechScore = 0)

        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
        assertEquals("wake word speech check measuring; wakes fire without it", logs.first())
        assertEquals(
            listOf(
                "wake word okay_nabu fired at 1.00 (cutoff 0.90), level rms -20.0 dBFS peak -20.0 dBFS clipped 0, " +
                    "speech 0.00 not heard, peak 0.00, would hold",
            ),
            events(),
        )
    }

    @Test
    fun `a measuring speech check reports the speech it heard before a wake`() {
        val engine = engine(holds = emptySet())
        engine.warm()
        engine.hear(frames = 5, wakeScore = 0, speechScore = 255)
        engine.hear(frames = 20, wakeScore = 0, speechScore = 0)
        engine.hear(frames = 4, wakeScore = 255, speechScore = 0)

        assertEquals(listOf("okay_nabu"), activations.map { it.modelId })
        // The window last said speech on its third quiet inference, 21 frames before the match.
        assertOneEvent("wake word okay_nabu fired at 1.00")
        assertTrue(events()[0], events()[0].endsWith("speech 0.00 heard 210 ms before, peak 1.00"))
    }

    @Test
    fun `without a speech check the engine logs nothing new and fires on the wake word alone`() {
        val engine = engine(speechModel = null)
        engine.warm()
        engine.hear(frames = 4, wakeScore = 255, speechScore = 0)

        assertEquals(1, activations.size)
        assertEquals(
            listOf("wake word okay_nabu fired at 1.00 (cutoff 0.90), level rms -20.0 dBFS peak -20.0 dBFS clipped 0"),
            logs,
        )
    }
}
