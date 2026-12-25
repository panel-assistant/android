package io.panelassistant.android.sensors

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Learned ranged presence and independently validated deliberate gestures. Only Save persists. */
internal class ProximityCalibrationEngine(
    initial: Calibration? = null,
    private val requestedWavePattern: WavePattern = WavePattern.SINGLE,
    private val observedSourceMode: Mode? = null,
    private val driftMargin: Float = 0f,
    private val driftDeclaredRange: Float = 0f,
    private val commit: (Calibration) -> Boolean = { true },
) {
    enum class Mode { BINARY, RANGED }
    enum class WavePattern { SINGLE, DOUBLE }
    enum class CapabilityStatus { NOT_TESTED, VALIDATED, NOT_DETECTED, NOT_DISTINGUISHABLE, UNAVAILABLE }
    enum class Cue { PREPARE, APPROACH, HOLD, MOVE_AWAY, WAIT_CLEAR, WAVE }
    enum class Stage { INTRO, CLEAR, NEAR, RETURN_CLEAR, WAVE_BASELINE, WAVE_CAPTURE, WAVES, REVIEW, SAVED, CANCELLED, TIMED_OUT, FAILED }

    data class WaveCalibration(
        val pattern: WavePattern = WavePattern.SINGLE,
        val clearRaw: Float,
        val nearRaw: Float,
        val nearEnter: Float = .65f,
        val clearExit: Float = .30f,
        val debounceMs: Long = 150,
        val clearArmMs: Long = 700,
        val minimumNearMs: Long = 200,
        val maximumNearMs: Long = 4_000,
        val cooldownMs: Long = 1_000,
        val maxInterWaveGapMs: Long = 1_800,
    ) {
        init {
            require(maxInterWaveGapMs in 300..10_000)
            require(clearRaw.isFinite() && nearRaw.isFinite() && clearRaw != nearRaw && (nearRaw - clearRaw).isFinite())
            require(clearExit >= 0f && nearEnter <= 1f && clearExit < nearEnter)
            require(debounceMs >= 0 && clearArmMs >= debounceMs && minimumNearMs >= debounceMs)
            require(maximumNearMs >= minimumNearMs && cooldownMs >= 0)
        }
        fun model(sourceMode: Mode = Mode.RANGED) = Calibration(
            mode = sourceMode,
            clearRaw = clearRaw, nearRaw = nearRaw, nearEnter = nearEnter, clearExit = clearExit,
            debounceMs = debounceMs, clearArmMs = clearArmMs, minimumNearMs = minimumNearMs,
            maximumNearMs = maximumNearMs, cooldownMs = 0,
        )
    }

    data class Calibration(
        val version: Int = 2,
        val mode: Mode,
        val clearRaw: Float,
        val nearRaw: Float,
        val nearEnter: Float = .65f,
        val clearExit: Float = .30f,
        val debounceMs: Long = 150,
        val clearArmMs: Long = 700,
        val minimumNearMs: Long = 200,
        val maximumNearMs: Long = 4_000,
        val cooldownMs: Long = 1_000,
        val presenceSupported: Boolean = true,
        val wave: WaveCalibration? = null,
    ) {
        init {
            require(version in 1..2)
            require(clearRaw.isFinite() && nearRaw.isFinite() && clearRaw != nearRaw && (nearRaw - clearRaw).isFinite())
            require(clearExit >= 0f && nearEnter <= 1f && clearExit < nearEnter)
            require(debounceMs >= 0 && clearArmMs >= debounceMs && minimumNearMs >= debounceMs)
            require(maximumNearMs >= minimumNearMs && cooldownMs >= 0)
            require(mode != Mode.BINARY || isBinaryPair(clearRaw, nearRaw))
            require(mode != Mode.BINARY || wave == null || isBinaryPair(wave.clearRaw, wave.nearRaw))
            require(presenceSupported || wave != null)
            require(wave == null || (wave.nearRaw > wave.clearRaw) == (nearRaw > clearRaw))
        }
        fun level(raw: Float): Int = (((raw.toDouble() - clearRaw) / (nearRaw.toDouble() - clearRaw)) * 100.0)
            .coerceIn(0.0, 100.0).roundToInt()
        fun legacyWave() = WaveCalibration(
            clearRaw = clearRaw, nearRaw = nearRaw, nearEnter = nearEnter, clearExit = clearExit,
            debounceMs = debounceMs, clearArmMs = clearArmMs, minimumNearMs = minimumNearMs,
            maximumNearMs = maximumNearMs, cooldownMs = cooldownMs,
        )
        fun effectiveWave(): WaveCalibration? = wave ?: if (version == 1) legacyWave() else null
    }

    data class Result(
        val stage: Stage?, val message: String, val accepted: Int, val near: Boolean?, val level: Int?,
        val mode: Mode?, val available: Boolean, val wakeReady: Boolean, val active: Boolean,
        val gesture: Boolean, val generation: Long, val calibration: Calibration?, val needsTick: Boolean,
        val presenceApproach: Boolean = false,
        val presenceReady: Boolean = false,
        val presenceSupported: Boolean = false,
        val presenceStatus: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val waveSupported: Boolean = false,
        val waveStatus: CapabilityStatus = CapabilityStatus.NOT_TESTED,
        val cue: Cue = Cue.PREPARE,
        val cueRemainingMs: Long = 0,
        val cueDurationMs: Long = 0,
        val canSave: Boolean = false,
        val wavePattern: WavePattern? = null,
    )

    private var calibration = initial
    private var detector = initial?.takeIf { it.presenceSupported }?.let(::PresenceDetector)
    private var waveDetector = initial?.let(::createWaveDetector)
    private var pendingOperationalPulse: Long? = null
    private var operationalCooldownUntil = 0L
    private var candidate: Calibration? = null
    private var candidateWave: WaveCalibration? = null
    private var candidateWaveMode: Mode? = null
    private var candidateDetector: Detector? = null
    private var pendingCandidatePulse: Long? = null
    private var stage: Stage? = null
    private var message = ""
    private var accepted = 0
    private var generation = 0L
    private var lastTime: Long? = null
    private var lastRaw: Float? = null
    private var lastRawCapture = false
    private var available = false
    private var sessionStarted = 0L
    private var stageStarted = 0L
    private var captureStarted: Long? = null
    private var returnClearSince: Long? = null
    /** Median and spread of the completed hold whose presence could not be distinguished. */
    private var refusedPosition: Pair<Float, Float>? = null
    private var previousQuiet: ProximityPresenceBand.QuietBand? = null
    private var setupQuiet: ProximityPresenceBand.QuietBand? = null
    private var wavePeak: Float? = null
    private var waveStarted: Long? = null
    private var observedNonBinary = observedSourceMode == Mode.RANGED
    private var presenceStatus = CapabilityStatus.NOT_TESTED
    private var waveStatus = CapabilityStatus.NOT_TESTED
    private val clearSamples = Samples()
    private val nearSamples = Samples()
    private val returnSamples = Samples()
    private val waveBaselineSamples = Samples()
    // Before presence has been calibrated, a steady plateau is only a quiet candidate. The
    // operator's clear-room capture must agree before setup can use these longer observations.
    private val ambientSamples = Samples()
    private var ambientQuiet: ProximityPresenceBand.QuietBand? = null
    private var ambientPrevious: ProximityPresenceBand.QuietBand? = null
    private var ambientStarted: Long? = null
    private var ambientLastSample: Long? = null

    @Synchronized fun current(): Result = result()
    /** The source has proved it reports a range: a ranged calibration or a fresh non-binary reading. */
    @Synchronized fun observedRanged(): Boolean = observedNonBinary || calibration?.mode == Mode.RANGED
    @Synchronized fun needsTick(heldEvidence: Boolean = false): Boolean = active() || detector?.needsTick(heldEvidence) == true || waveDetector?.needsTick() == true || pendingOperationalPulse != null
    @Synchronized fun releaseGestureCooldown() { operationalCooldownUntil = 0L; waveDetector?.releaseCooldown() }

    @Synchronized fun start(now: Long): Result {
        if (!admit(now) || active()) return result()
        generation++
        val learnedQuiet = detector?.learnedQuiet() ?: ambientQuiet
        resetOperational()
        discardCandidate()
        clearAmbientWindow()
        ambientLastSample = null
        ambientPrevious = null
        previousQuiet = learnedQuiet
        accepted = 0
        sessionStarted = now
        available = false
        lastRaw = null
        lastRawCapture = false
        transition(Stage.INTRO, now, "Set up normal approach detection, then test deliberate hand waves.")
        return result()
    }

    @Synchronized fun action(action: String, now: Long): Result {
        if (!admit(now)) return result()
        expire(now)
        when (action.lowercase()) {
            "begin", "advance" -> if (stage == Stage.INTRO) transition(Stage.CLEAR, now, "Move away from the panel. The empty area will be measured after the countdown.")
            "retry" -> if (!active()) return start(now)
            "cancel" -> if (active()) finish(Stage.CANCELLED, now, "Setup cancelled. Your previous calibration is unchanged.")
            "save" -> if (stage == Stage.REVIEW) {
                val proposed = candidate
                if (proposed == null || !available) {
                    return result()
                } else if (runCatching { commit(proposed) }.getOrDefault(false)) {
                    calibration = proposed
                    detector = proposed.takeIf { it.presenceSupported }?.let { PresenceDetector(it, setupQuiet) }
                    waveDetector = createWaveDetector(proposed)
                    finish(Stage.SAVED, now, "Calibration saved. Presence and wave features use their verified capabilities when enabled.")
                } else finish(Stage.FAILED, now, SAVE_FAILED_MESSAGE)
            }
        }
        return result()
    }

    @Synchronized fun observe(raw: Float, now: Long, live: Boolean = true, calibrationLive: Boolean = live): Result {
        if (!admit(now)) return result()
        expire(now)
        if (!raw.isFinite()) return loseSource(now, UNUSABLE_READING_MESSAGE)
        if (!active() && calibration?.mode == Mode.BINARY && raw != 0f && raw != 1f) return loseSource(now, "The proximity sensor now reports in a different way, so its saved setup no longer fits. Start setup again.")
        available = if (stage == Stage.INTRO) calibrationLive else true
        lastRaw = raw
        lastRawCapture = calibrationLive
        if (active()) {
            if ((candidate?.mode == Mode.BINARY || candidateWaveMode == Mode.BINARY) && raw != 0f && raw != 1f) return loseSource(now, "The proximity sensor started reporting in a different way, so setup stopped. Your previous settings are unchanged. Start setup again.")
            if (calibrationLive && raw != 0f && raw != 1f) observedNonBinary = true
            detector?.observe(raw, now, false, false)
            waveDetector?.observe(raw, now, false)
            if (calibrationLive) advanceWizard(raw, now, true) else {
                candidateDetector?.observe(raw, now, false)
                pendingCandidatePulse = null
                waveStarted = null
                wavePeak = null
                captureStarted = null
                returnClearSince = null
                if (stage == Stage.CLEAR) clearSamples.clear()
                if (stage == Stage.NEAR) nearSamples.clear()
                if (stage == Stage.WAVE_BASELINE) waveBaselineSamples.clear()
            }
            return result()
        }
        if (!live) { generation++; pendingOperationalPulse = null }
        if (calibrationLive && raw != 0f && raw != 1f) observedNonBinary = true
        if (detector == null && calibrationLive &&
            (calibration?.mode == Mode.RANGED || observedSourceMode == Mode.RANGED || raw != 0f && raw != 1f)) {
            observeAmbientQuiet(raw, now)
        }
        detector?.observe(raw, now, live, calibrationLive)
        val pulse = waveDetector?.observe(raw, now, live) == true
        return result(operationalGesture(pulse, now), detector?.presenceApproach == true)
    }

    @Synchronized fun tick(now: Long, heldEvidence: Boolean = false): Result {
        if (!admit(now)) return result()
        expire(now)
        detector?.tick(now, heldEvidence && !active())
        val pulse = waveDetector?.tick(now) == true
        if (active() && available && lastRawCapture) lastRaw?.let { advanceWizard(it, now, false) }
        return if (active()) result() else result(operationalGesture(pulse, now), detector?.presenceApproach == true)
    }

    @Synchronized fun sourceUnavailable(now: Long): Result {
        if (!admit(now)) return result()
        expire(now)
        if (stage == Stage.INTRO) {
            available = false; lastRaw = null; lastRawCapture = false
            generation++; resetOperational(); discardCandidate()
            message = "Waiting for a fresh proximity reading. Move your hand toward the panel, then move clear."
            return result()
        }
        return loseSource(now, "The panel lost contact with the proximity sensor, so setup stopped. Your previous settings are unchanged. Start setup again; if it stops again, restart the panel.")
    }

    /**
     * Runs a calibration learned in use without a setup session: presence keeps the given quiet band, so the
     * change of anchors does not restart noise learning. Ignored while setup runs.
     */
    @Synchronized fun adopt(calibration: Calibration, quiet: ProximityPresenceBand.QuietBand?, now: Long): Result {
        if (!admit(now) || active()) return result()
        this.calibration = calibration
        detector = calibration.takeIf { it.presenceSupported }?.let { PresenceDetector(it, quiet ?: detector?.learnedQuiet()) }
        waveDetector = createWaveDetector(calibration)
        generation++; resetOperational()
        return result()
    }

    /** Replaces the operational calibration without cancelling an active setup wizard session. */
    @Synchronized fun replaceCalibrationKeepingWizard(calibration: Calibration?, now: Long): Result {
        if (!admit(now)) return result()
        this.calibration = calibration
        detector = calibration?.takeIf { it.presenceSupported }?.let(::PresenceDetector)
        waveDetector = calibration?.let(::createWaveDetector)
        generation++; resetOperational()
        return result()
    }

    @Synchronized fun reset(calibration: Calibration?, now: Long): Result {
        if (!admit(now)) return result()
        this.calibration = calibration
        detector = calibration?.takeIf { it.presenceSupported }?.let(::PresenceDetector)
        waveDetector = calibration?.let(::createWaveDetector)
        available = false; lastRaw = null; lastRawCapture = false
        generation++; resetOperational(); discardCandidate()
        stage = null; message = ""; accepted = 0
        return result()
    }

    private fun advanceWizard(raw: Float, now: Long, live: Boolean) {
        val stageAge = now - stageStarted
        when (stage) {
            Stage.CLEAR -> {
                if (stageAge < COUNTDOWN_MS) return
                if (capture(clearSamples, raw, now, live)) {
                    val measured = clearSamples.quietBand()
                    setupQuiet = previousQuiet?.takeIf { learned -> measured != null && ProximityPresenceBand.within(learned, measured) } ?: measured
                    transition(Stage.NEAR, now, "Approach normally and stand where you use the panel. Keep your hands down.")
                }
            }
            Stage.NEAR -> {
                if (stageAge >= APPROACH_TIMEOUT_MS) {
                    refuseApproach(now)
                    return
                }
                if (stageAge < COUNTDOWN_MS) return
                val clear = clearSamples.median() ?: return
                // A normal approach is a sustained distribution shift, even when individual values
                // overlap the empty-room noise. Do not restart the hold for each overlapping sample.
                if (capture(nearSamples, raw, now, live)) {
                    val near = nearSamples.median() ?: return
                    val sourceMode = mode(clear, near)
                    val distinguished = if (sourceMode == Mode.BINARY) separated(clearSamples, nearSamples, abs(near - clear))
                        else setupQuiet?.let { quiet ->
                            nearSamples.quietBand()?.let { ProximityPresenceBand.separated(quiet, it) }
                        } == true
                    if (!distinguished) {
                        refusedPosition = near to nearSamples.spread()
                        refuseApproach(now)
                        return
                    }
                    candidate = if (sourceMode == Mode.RANGED) Calibration(
                        mode = sourceMode, clearRaw = checkNotNull(setupQuiet).mean.toFloat(),
                        nearRaw = checkNotNull(nearSamples.quietBand()).mean.toFloat(),
                    ) else Calibration(mode = sourceMode, clearRaw = clear, nearRaw = near)
                    transition(Stage.RETURN_CLEAR, now, "Move away again. The panel will confirm that your presence clears.")
                }
            }
            Stage.RETURN_CLEAR -> {
                if (stageAge >= APPROACH_TIMEOUT_MS) {
                    presenceStatus = CapabilityStatus.NOT_DETECTED
                    candidate = null
                    transition(Stage.WAVE_BASELINE, now, "Your presence did not clear reliably. Hand-wave support will be tested separately.")
                    return
                }
                if (stageAge < COUNTDOWN_MS) return
                val model = candidate ?: return
                if (model.mode == Mode.BINARY) {
                    if (model.level(raw) <= model.clearExit * 100f) {
                        if (returnClearSince == null) returnClearSince = now
                    } else returnClearSince = null
                } else {
                    if (returnClearSince == null) returnClearSince = now
                    if (live) returnSamples.add(raw, now)
                }
                if (returnClearSince?.let { now - it >= CAPTURE_HOLD_MS } == true) {
                    val quiet = setupQuiet
                    val returned = returnSamples.quietBand()
                    val returnedClear = model.mode == Mode.BINARY || quiet != null && returned != null &&
                        ProximityPresenceBand.within(quiet, returned)
                    if (returnedClear) {
                        presenceStatus = CapabilityStatus.VALIDATED
                        transition(Stage.WAVE_BASELINE, now, if (requestedWavePattern == WavePattern.DOUBLE)
                            "Stay clear. Prepare to wave twice in succession without walking toward the panel."
                        else "Return to your normal position and stand still. Next, only your hand will move.")
                    } else { returnClearSince = null; returnSamples.clear() }
                }
            }
            Stage.WAVE_BASELINE -> {
                if (stageAge >= WAVE_PHASE_TIMEOUT_MS) { reviewWithoutWave(now); return }
                if (stageAge < COUNTDOWN_MS) return
                val presence = candidate?.takeIf { presenceStatus == CapabilityStatus.VALIDATED }
                val atBaseline = when {
                    // Without presence the hand starts from the clear floor, or from where the person was
                    // told to stay after a completed hold refused their approach: a still body, hands down,
                    // above the floor but not far enough to be presence. Never from a hold the approach
                    // window cut short, which no one checked for stillness.
                    presence == null -> atSamples(raw, clearSamples) ||
                        refusedPosition?.let { (median, spread) -> abs(raw - median) <= max(spread * 1.5f, separationFloor(raw, median)) } == true
                    requestedWavePattern == WavePattern.DOUBLE -> presence.level(raw) <= presence.clearExit * 100f
                    else -> presence.level(raw) >= presence.nearEnter * 100f
                }
                if (!atBaseline) { waveBaselineSamples.clear(); captureStarted = null; return }
                if (capture(waveBaselineSamples, raw, now, live)) transition(Stage.WAVE_CAPTURE, now,
                    if (requestedWavePattern == WavePattern.DOUBLE) "Wave your hand toward the sensor and withdraw it. Keep your body still."
                    else "Bring one hand toward the screen as if about to tap it. A touch afterwards is fine. Move your hand away to finish this measurement.")
            }
            Stage.WAVE_CAPTURE -> {
                if (stageAge >= WAVE_PHASE_TIMEOUT_MS) { reviewWithoutWave(now); return }
                if (stageAge < COUNTDOWN_MS || !live) return
                val baseline = waveBaselineSamples.median() ?: return
                val delta = raw - baseline
                if (!delta.isFinite()) { loseSource(now, UNUSABLE_READING_MESSAGE); return }
                val departure = max(separationFloor(raw, baseline), max(waveBaselineSamples.spread(), nearSamples.spread()) * 1.5f)
                val expected = candidate?.let { it.nearRaw - it.clearRaw }
                val beyond = abs(delta) > departure && (expected == null || (delta > 0f) == (expected > 0f))
                if (beyond) {
                    if (waveStarted == null) { waveStarted = now; wavePeak = raw }
                    if (abs(delta) > abs(checkNotNull(wavePeak) - baseline)) wavePeak = raw
                    if (now - checkNotNull(waveStarted) > MAXIMUM_NEAR_MS) { waveStarted = null; wavePeak = null }
                } else if (abs(delta) <= departure && waveStarted != null) {
                    val duration = now - checkNotNull(waveStarted)
                    val peak = checkNotNull(wavePeak)
                    waveStarted = null; wavePeak = null
                    if (duration !in MINIMUM_NEAR_MS..MAXIMUM_NEAR_MS) return
                    val measured = WaveCalibration(pattern = requestedWavePattern, clearRaw = baseline, nearRaw = peak)
                    val boundaries = if (mode(baseline, peak) == Mode.RANGED) {
                        // The example proves a hand movement, not how close every later wave must come.
                        // Set hysteresis above the standing position's noise; keep the measured anchors
                        // and the source's independent drift margin.
                        val exit = max(departure, separationFloor(peak, baseline)) / abs(peak - baseline)
                        val enter = exit * NEAR_ENTER_DRIFT_HEADROOM
                        if (enter > MAXIMUM_NEAR_ENTER) return
                        measured.copy(nearEnter = enter, clearExit = exit)
                    } else measured
                    val wave = driftMargined(boundaries, driftMargin, driftDeclaredRange) ?: return
                    candidateWave = wave
                    candidateWaveMode = mode(wave.clearRaw, wave.nearRaw)
                    candidateDetector = Detector(wave.model(checkNotNull(candidateWaveMode))).also { it.observe(raw, now, false) }
                    pendingCandidatePulse = null
                    transition(Stage.WAVES, now, if (wave.pattern == WavePattern.DOUBLE)
                        "Make three deliberate double waves. Pause between each pair."
                    else "Bring your hand toward the screen once for each check. A touch afterwards is fine. Move away between checks.")
                }
            }
            Stage.WAVES -> {
                if (stageAge >= WAVE_PHASE_TIMEOUT_MS) { reviewWithoutWave(now); return }
                if (stageAge < COUNTDOWN_MS) {
                    candidateDetector?.observe(raw, now, false)
                    return
                }
                val wave = candidateWave ?: return
                val pulse = if (live) candidateDetector?.observe(raw, now, true) == true else candidateDetector?.tick(now) == true
                if (pendingCandidatePulse?.let { now - it > wave.maxInterWaveGapMs } == true) pendingCandidatePulse = null
                val complete = if (wave.pattern == WavePattern.SINGLE) pulse else if (pulse) {
                    if (pendingCandidatePulse == null) { pendingCandidatePulse = now; false }
                    else { pendingCandidatePulse = null; true }
                } else false
                if (complete) {
                    accepted++
                    if (accepted >= REQUIRED_WAVES) {
                        val presence = candidate?.takeIf { presenceStatus == CapabilityStatus.VALIDATED }
                        candidate = presence?.copy(wave = wave) ?: Calibration(
                                mode = checkNotNull(candidateWaveMode), clearRaw = wave.clearRaw, nearRaw = wave.nearRaw,
                                presenceSupported = false, wave = wave,
                            )
                        waveStatus = CapabilityStatus.VALIDATED
                        transition(Stage.REVIEW, now, "Measurements complete. Review presence and wave support, then Save on the panel.")
                    }
                }
            }
            else -> Unit
        }
    }

    private fun capture(samples: Samples, raw: Float, now: Long, live: Boolean): Boolean {
        if (captureStarted == null) captureStarted = now
        if (live || samples.size == 0) samples.add(raw, now, includeQuiet = live)
        return now - checkNotNull(captureStarted) >= CAPTURE_HOLD_MS
    }
    private fun observeAmbientQuiet(raw: Float, now: Long) {
        if (ambientLastSample?.let { now - it < ProximityPresenceBand.SAMPLE_INTERVAL_MS } == true) return
        if (ambientLastSample?.let { now - it > ProximityPresenceBand.BLOCK_MS } == true) {
            clearAmbientWindow()
            ambientPrevious = null
        }
        ambientLastSample = now
        if (ambientStarted == null) ambientStarted = now
        ambientSamples.add(raw, now)
        if (now - checkNotNull(ambientStarted) < ProximityPresenceBand.BLOCK_MS * 4) return
        val observed = ambientSamples.quietBand()
        if (observed != null && observed.count >= 4) {
            val quiet = ambientQuiet
            val previous = ambientPrevious
            val steadyWindows = previous != null && ProximityPresenceBand.within(previous, observed) &&
                ProximityPresenceBand.within(observed, previous)
            if (quiet == null) {
                if (steadyWindows) ambientQuiet = observed
            } else if (ProximityPresenceBand.within(quiet, observed) || steadyWindows &&
                ProximityPresenceBand.meanWithinQuiet(quiet, observed) &&
                ProximityPresenceBand.meanWithinQuiet(quiet, checkNotNull(previous))) {
                val alpha = ((now - checkNotNull(ambientStarted)) / 120_000.0).coerceAtMost(.1)
                val delta = observed.mean - quiet.mean
                ambientQuiet = ProximityPresenceBand.QuietBand(
                    quiet.mean + alpha * delta,
                    quiet.variance + alpha * (observed.variance - quiet.variance) + alpha * (1 - alpha) * delta * delta,
                    max(quiet.count, observed.count),
                )
            }
            // A sustained shift freezes the candidate instead of replacing it with a person.
            ambientPrevious = observed
        }
        clearAmbientWindow()
    }
    private fun clearAmbientWindow() {
        ambientSamples.clear(); ambientStarted = null
    }
    private fun refuseApproach(now: Long) {
        presenceStatus = CapabilityStatus.NOT_DETECTED
        transition(Stage.WAVE_BASELINE, now, "Your normal approach was not detected. Stay at your normal position while hand-wave support is tested.")
    }
    private fun atSamples(raw: Float, samples: Samples): Boolean {
        val median = samples.median() ?: return false
        return abs(raw - median) <= max(samples.spread() * 1.5f, separationFloor(raw, median))
    }
    private fun separated(clear: Samples, near: Samples, span: Float): Boolean = span.isFinite() && span > separationFloor(clear.median()!!, near.median()!!) &&
        clear.spread() <= span * .5f && near.spread() <= span * .5f && clear.spread() + near.spread() <= span * .75f
    private fun mode(clear: Float, near: Float) = if (!observedNonBinary && isBinaryPair(clear, near)) Mode.BINARY else Mode.RANGED
    private fun reviewWithoutWave(now: Long) {
        candidateWave = null; candidateWaveMode = null; candidateDetector = null; pendingCandidatePulse = null
        waveStatus = CapabilityStatus.NOT_DISTINGUISHABLE
        candidate = candidate?.takeIf { presenceStatus == CapabilityStatus.VALIDATED }?.copy(wave = null)
        transition(Stage.REVIEW, now, if (candidate != null) "Presence was verified. A separate deliberate hand wave was not verified; only presence can be saved."
            else "Neither normal approach nor deliberate hand waves were verified. Your previous calibration is unchanged.")
    }
    private fun operationalGesture(pulse: Boolean, now: Long): Boolean {
        val wave = calibration?.effectiveWave() ?: return false
        if (pendingOperationalPulse?.let { now - it > wave.maxInterWaveGapMs } == true) pendingOperationalPulse = null
        if (!pulse || now < operationalCooldownUntil) return false
        val complete = if (wave.pattern == WavePattern.SINGLE) true else if (pendingOperationalPulse == null) {
            pendingOperationalPulse = now; false
        } else { pendingOperationalPulse = null; true }
        if (complete) operationalCooldownUntil = now + wave.cooldownMs
        return complete
    }
    private fun transition(next: Stage, now: Long, text: String) {
        stage = next; stageStarted = now; captureStarted = null; returnClearSince = null; message = text
    }
    private fun resetOperational() {
        detector?.reset(); waveDetector?.reset(); pendingOperationalPulse = null; operationalCooldownUntil = 0
    }
    private fun finish(next: Stage, now: Long, text: String) {
        generation++; resetOperational(); discardCandidate(); transition(next, now, text)
    }
    private fun discardCandidate() {
        candidate = null; candidateWave = null; candidateWaveMode = null; candidateDetector = null; pendingCandidatePulse = null
        clearSamples.clear(); nearSamples.clear(); returnSamples.clear(); waveBaselineSamples.clear()
        captureStarted = null; returnClearSince = null; waveStarted = null; wavePeak = null; refusedPosition = null
        previousQuiet = null; setupQuiet = null
        observedNonBinary = observedSourceMode == Mode.RANGED; presenceStatus = CapabilityStatus.NOT_TESTED; waveStatus = CapabilityStatus.NOT_TESTED
    }
    private fun expire(now: Long) {
        if (active() && now - sessionStarted >= SESSION_TIMEOUT_MS) finish(Stage.TIMED_OUT, now, TIMED_OUT_MESSAGE)
    }
    private fun loseSource(now: Long, text: String): Result {
        available = false; lastRaw = null; lastRawCapture = false
        clearAmbientWindow()
        ambientLastSample = null
        ambientPrevious = null
        if (active()) finish(Stage.FAILED, now, text) else { generation++; resetOperational(); message = text }
        return result()
    }
    private fun admit(now: Long): Boolean {
        if (now < 0 || lastTime?.let { now < it } == true) {
            loseSource(lastTime ?: 0L, "Sensor timing was invalid. Your previous calibration is unchanged."); return false
        }
        lastTime = now; return true
    }
    private fun active() = when (stage) {
        Stage.INTRO, Stage.CLEAR, Stage.NEAR, Stage.RETURN_CLEAR, Stage.WAVE_BASELINE, Stage.WAVE_CAPTURE, Stage.WAVES, Stage.REVIEW -> true
        else -> false
    }
    private fun result(gesture: Boolean = false, approach: Boolean = false): Result {
        val active = active()
        val model = if (active) candidate else calibration
        val presenceSupported = if (active) presenceStatus == CapabilityStatus.VALIDATED else model?.presenceSupported == true
        val wave = if (active) model?.wave?.takeIf { waveStatus == CapabilityStatus.VALIDATED } else model?.effectiveWave()
        val near = if (available && !active && presenceSupported) detector?.near else null
        val timing = cueTiming()
        return Result(stage, message, accepted, near,
            if (near != null) lastRaw?.let { detector?.level(it) } else null, model?.mode, available,
            available && !active && wave != null && waveDetector?.hasClearEvidence == true,
            active, gesture && !active, generation, calibration, needsTick(), approach && !active,
            available && presenceSupported && (active || near != null), presenceSupported,
            if (active) presenceStatus else if (presenceSupported) CapabilityStatus.VALIDATED else CapabilityStatus.NOT_DETECTED,
            wave != null, if (active) waveStatus else if (wave != null) CapabilityStatus.VALIDATED else CapabilityStatus.NOT_DISTINGUISHABLE,
            cue(), timing.first, timing.second, stage == Stage.REVIEW && candidate != null && available,
            wave?.pattern ?: candidateWave?.pattern ?: requestedWavePattern.takeIf { active },
        )
    }
    private fun cue(): Cue {
        val preparation = (lastTime ?: stageStarted) - stageStarted < COUNTDOWN_MS
        return when (stage) {
            Stage.CLEAR -> if (preparation) Cue.MOVE_AWAY else Cue.HOLD
            Stage.NEAR -> if (captureStarted == null) Cue.APPROACH else Cue.HOLD
            Stage.RETURN_CLEAR -> if (preparation) Cue.MOVE_AWAY else Cue.WAIT_CLEAR
            Stage.WAVE_BASELINE -> if (captureStarted != null) Cue.HOLD else if (requestedWavePattern == WavePattern.DOUBLE) Cue.MOVE_AWAY else Cue.APPROACH
            Stage.WAVE_CAPTURE -> when {
                preparation -> Cue.PREPARE
                waveStarted?.let { (lastTime ?: stageStarted) - it >= MINIMUM_NEAR_MS } == true -> Cue.MOVE_AWAY
                else -> Cue.WAVE
            }
            Stage.WAVES -> when {
                preparation -> Cue.PREPARE
                candidateDetector?.near == true -> Cue.MOVE_AWAY
                else -> Cue.WAVE
            }
            else -> Cue.PREPARE
        }
    }
    private fun cueTiming(): Pair<Long, Long> {
        if (!active() || stage == Stage.INTRO || stage == Stage.REVIEW) return 0L to 0L
        val now = lastTime ?: stageStarted
        if (now - stageStarted < COUNTDOWN_MS) return (COUNTDOWN_MS - (now - stageStarted)) to COUNTDOWN_MS
        if (captureStarted != null && stage in listOf(Stage.CLEAR, Stage.NEAR, Stage.WAVE_BASELINE)) {
            return (CAPTURE_HOLD_MS - (now - checkNotNull(captureStarted))).coerceAtLeast(0) to CAPTURE_HOLD_MS
        }
        if (returnClearSince != null) return (CAPTURE_HOLD_MS - (now - checkNotNull(returnClearSince))).coerceAtLeast(0) to CAPTURE_HOLD_MS
        return 0L to 0L
    }
    private fun createWaveDetector(value: Calibration): Detector? = value.effectiveWave()?.let {
        Detector(it.model(value.mode), triggerOnApproach = it.pattern == WavePattern.SINGLE)
    }

    /** Binary sources retain their edge contract; every ranged source shares the quiet-band policy. */
    private class PresenceDetector(
        private val calibration: Calibration,
        initialQuiet: ProximityPresenceBand.QuietBand? = null,
    ) {
        private val binary = if (calibration.mode == Mode.BINARY) Detector(calibration) else null
        private val ranged = if (calibration.mode == Mode.RANGED)
            ProximityPresenceBand(calibration.clearRaw, calibration.nearRaw, initialQuiet) else null
        val near get() = binary?.near ?: ranged?.snapshot()?.near
        val presenceApproach get() = binary?.presenceApproach ?: (ranged?.snapshot()?.approach == true)
        fun level(raw: Float) = ranged?.snapshot()?.level ?: calibration.level(raw)
        fun observe(raw: Float, now: Long, live: Boolean, fresh: Boolean) {
            binary?.observe(raw, now, live)
            ranged?.observe(raw, now, fresh, live)
        }
        fun tick(now: Long, heldEvidence: Boolean) {
            binary?.tick(now)
            ranged?.tick(now, heldEvidence)
        }
        fun reset() { binary?.reset(); ranged?.sourceUnavailable() }
        fun learnedQuiet() = ranged?.learnedQuiet()
        fun needsTick(heldEvidence: Boolean) = binary?.needsTick() ?: (heldEvidence && ranged?.needsTick() == true)
    }

    /** Hysteretic reporting; single hand approaches fire on entry, explicit double waves on release. */
    private class Detector(private val calibration: Calibration, private val triggerOnApproach: Boolean = false) {
        var presenceApproach = false
            private set
        private var pendingApproach = false
        var near: Boolean? = null
            private set
        var hasClearEvidence = false
            private set
        private var rawNear: Boolean? = null
        private var pendingSince = 0L
        private var clearSince: Long? = null
        private var nearSince: Long? = null
        private var eligible = false
        private var cooldownUntil = 0L
        private var pendingGesture = false

        fun reset() {
            near = null
            presenceApproach = false
            pendingApproach = false
            rawNear = null
            hasClearEvidence = false
            clearSince = null
            nearSince = null
            eligible = false
            cooldownUntil = 0L
            pendingGesture = false
        }

        fun observe(raw: Float, now: Long, live: Boolean): Boolean {
            presenceApproach = false
            // Decision boundaries can be a small fraction of a strong example. Rounding to the
            // reported integer percentage would erase smaller, clearly separated hand movements.
            val level = (raw.toDouble() - calibration.clearRaw) /
                (calibration.nearRaw.toDouble() - calibration.clearRaw)
            val next = when {
                level >= calibration.nearEnter -> true
                level <= calibration.clearExit -> false
                else -> rawNear
            }
            if (next == null) return false
            if (!live) {
                eligible = false
                nearSince = null
                pendingGesture = false
                pendingApproach = false
            }
            if (next != rawNear) {
                pendingSince = now
                pendingGesture = false
                if (next) {
                    pendingApproach = live && rawNear == false && clearSince?.let { now - it >= calibration.debounceMs } == true
                    eligible = live && clearSince?.let { now - it >= calibration.clearArmMs } == true && now >= cooldownUntil
                    nearSince = if (live) now else null
                    clearSince = null
                } else {
                    pendingApproach = false
                    val duration = nearSince?.let { now - it }
                    pendingGesture = !triggerOnApproach && live && eligible && duration != null &&
                        duration >= max(calibration.minimumNearMs, calibration.debounceMs) && duration <= calibration.maximumNearMs
                    eligible = false
                    nearSince = null
                    clearSince = now
                }
                rawNear = next
            }
            return tick(now)
        }

        fun releaseCooldown() { cooldownUntil = 0L }

        fun needsTick(): Boolean = pendingGesture || rawNear != near || nearSince != null

        fun tick(now: Long): Boolean {
            var gesture = false
            presenceApproach = false
            if (rawNear != null && now - pendingSince >= calibration.debounceMs) {
                if (rawNear == true && pendingApproach) {
                    presenceApproach = near == false
                    pendingApproach = false
                }
                near = rawNear
                if (triggerOnApproach && near == true && eligible &&
                    nearSince?.let { now - it in max(calibration.minimumNearMs, calibration.debounceMs)..calibration.maximumNearMs } == true) {
                    // The inward movement is the gesture. Holding or subsequently touching does not
                    // revoke it; only a fresh clear interval can arm another entry.
                    eligible = false
                    nearSince = null
                    cooldownUntil = now + calibration.cooldownMs
                    gesture = true
                }
                if (near == false) {
                    hasClearEvidence = true
                    if (pendingGesture) {
                        pendingGesture = false
                        cooldownUntil = now + calibration.cooldownMs
                        gesture = true
                    }
                }
            }
            if (nearSince?.let { now - it > calibration.maximumNearMs } == true) {
                nearSince = null
                eligible = false
            }
            return gesture
        }
    }

    private class Samples {
        private val values = FloatArray(32)
        var size = 0
            private set
        private var next = 0
        private var lastQuietSample: Long? = null
        private val quietValues = FloatArray(32)
        private var quietCount = 0
        fun add(raw: Float, now: Long, includeQuiet: Boolean = true) {
            values[next] = raw; next = (next + 1) % values.size; size = (size + 1).coerceAtMost(values.size)
            if (includeQuiet && lastQuietSample?.let { now - it >= ProximityPresenceBand.SAMPLE_INTERVAL_MS } != false && quietCount < quietValues.size) {
                quietValues[quietCount++] = raw
                lastQuietSample = now
            }
        }
        fun quietBand() = ProximityPresenceBand.QuietBand.from(quietValues, quietCount)
        fun clear() { size = 0; next = 0; lastQuietSample = null; quietCount = 0 }
        fun median(): Float? = if (size == 0) null else values.copyOf(size).apply { sort() }[size / 2]
        fun spread(): Float {
            if (size == 0) return 0f
            val sorted = values.copyOf(size).apply { sort() }
            return if (size < 10) sorted[size - 1] - sorted[0]
            else sorted[(size - 1) * 9 / 10] - sorted[(size - 1) / 10]
        }
    }
    companion object {
        const val SESSION_TIMEOUT_MS = 300_000L
        // Leave enough time to read or hear each instruction before observation begins.
        const val SAVE_FAILED_MESSAGE = "The panel could not save the new proximity settings. Your previous settings are unchanged. Start setup again; if saving fails again, open the Dashboard tab and select Send to the developer."
        const val TIMED_OUT_MESSAGE = "Setup stopped because it took longer than five minutes. Your previous settings are unchanged. Start setup again when you are ready."
        const val UNUSABLE_READING_MESSAGE = "The proximity sensor sent a reading the panel could not use, so setup stopped. Your previous settings are unchanged. Start setup again; if it stops again, restart the panel."
        const val COUNTDOWN_MS = 8_000L
        const val CAPTURE_HOLD_MS = 5_000L
        const val APPROACH_TIMEOUT_MS = 30_000L
        const val WAVE_PHASE_TIMEOUT_MS = 45_000L
        const val REQUIRED_WAVES = 3
        private const val MINIMUM_NEAR_MS = 200L
        private const val MAXIMUM_NEAR_MS = 4_000L
        private fun isBinaryPair(clear: Float, near: Float) = (clear == 0f && near == 1f) || (clear == 1f && near == 0f)
        private fun separationFloor(a: Float, b: Float) = max(Math.ulp(a), Math.ulp(b)) * 4f

        /** Enter near no closer to the clear observation than this multiple of the drift band. */
        const val NEAR_ENTER_DRIFT_HEADROOM = 1.5f

        /** A boundary above this fraction of the span is indistinguishable from the near observation. */
        const val MAXIMUM_NEAR_ENTER = .85f

        /**
         * Whether these readings are counts, the unit the band is measured in, rather than centimetres.
         *
         * The Android proximity contract is centimetres up to the sensor's declared maximum range, and a
         * conforming HAL reports something like 0 and 5. Five centimetres cannot hold a hundred-count band,
         * so imposing it there would refuse every calibration on hardware that worked. The panels the band
         * was measured on report counts far beyond their own declared range: a Sonoff NSPanel 86 declares
         * 9 and reads 3 to 485 from an empty room. A reading above the declared range cannot be
         * centimetres, so that is the test. Magnitude alone is not: those panels' readings sit below any
         * size threshold the band could set, which once exempted exactly the panels that stick at near.
         * A route that is counts by construction passes a declared range of 0.
         */
        private fun countedBeyondDeclaredRange(clear: Float, near: Float, declaredRange: Float): Boolean =
            max(abs(clear), abs(near)) > declaredRange

        /**
         * Hold both decision boundaries above the source's own multi-day clear-floor drift.
         *
         * The fractions alone place the boundary relative to whichever clear floor one five-second
         * capture happened to see, so a session that measured a weak near observation leaves the
         * boundary sitting inside a day's ordinary drift. `margin` is that drift band, in the
         * source's own raw units. Raising `clearExit` matters as much as raising `nearEnter`: a
         * floor that drifts past the exit boundary while someone is present leaves the panel near
         * after they leave, which is the state in which auto-sleep cannot sleep and a
         * single-approach wake cannot rearm.
         *
         * Returns null when the two observations are too close together to hold a margined
         * boundary. That is not a calibration to weaken; it is a separation that was not measured.
         * Fractions only ever rise, so a calibration with room to spare is returned unchanged.
         */
        fun driftMargined(value: Calibration, margin: Float, declaredRange: Float = 0f): Calibration? {
            if (margin <= 0f || value.mode == Mode.BINARY ||
                !countedBeyondDeclaredRange(value.clearRaw, value.nearRaw, declaredRange)
            ) return value
            val span = abs(value.nearRaw - value.clearRaw)
            if (!span.isFinite() || span <= 0f) return null
            val nearEnter = max(value.nearEnter, margin * NEAR_ENTER_DRIFT_HEADROOM / span)
            if (!(nearEnter <= MAXIMUM_NEAR_ENTER)) return null
            val wave = value.wave?.let { driftMargined(it, margin, declaredRange) ?: return null }
            // A boundary pair the model itself refuses is not a calibration to fall back on.
            return runCatching {
                value.copy(nearEnter = nearEnter, clearExit = max(value.clearExit, margin / span), wave = wave)
            }.getOrNull()
        }

        /** The same rule for a deliberate wave, whose baseline drifts exactly as the clear floor does. */
        fun driftMargined(value: WaveCalibration, margin: Float, declaredRange: Float = 0f): WaveCalibration? {
            if (margin <= 0f || isBinaryPair(value.clearRaw, value.nearRaw) ||
                !countedBeyondDeclaredRange(value.clearRaw, value.nearRaw, declaredRange)
            ) return value
            val span = abs(value.nearRaw - value.clearRaw)
            if (!span.isFinite() || span <= 0f) return null
            val waveNearEnter = max(value.nearEnter, margin * NEAR_ENTER_DRIFT_HEADROOM / span)
            if (!(waveNearEnter <= MAXIMUM_NEAR_ENTER)) return null
            return runCatching {
                value.copy(nearEnter = waveNearEnter, clearExit = max(value.clearExit, margin / span))
            }.getOrNull()
        }
    }
}
