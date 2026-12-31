package io.panelassistant.android.sensors

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.device.profile.ProfileProximityCalibration
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.json.JSONObject

/** Learned ranged presence, explicit local setup, and one atomic durable calibration save. */
internal class ProximityCalibrationRuntime(
    sourceIdentity: String,
    profileId: String,
    profileBaseline: ProximityCalibrationEngine.Calibration?,
    private val store: ProximityModelStore,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val wall: () -> Long = System::currentTimeMillis,
    requestedWavePattern: ProximityCalibrationEngine.WavePattern = ProximityCalibrationEngine.WavePattern.SINGLE,
    private val observedSourceMode: ProximityCalibrationEngine.Mode? = null,
    profileRevision: String? = null,
    private val driftMargin: Float = 0f,
    /** The source's declared maximum range; readings beyond it are counts, the band's unit. 0 = always counts. */
    private val driftDeclaredRange: Float = 0f,
    /** Keep a stored calibration inside the band as saved, rather than decline it (`proximityKeepsStoredInsideDriftBand`). */
    private val keepStoredInsideDriftBand: Boolean = false,
    /** Where presence comes from; decides whether touch-learned or wizard anchors run. */
    private val presenceMode: () -> PresenceMode = { PresenceMode.MANUAL },
    /** Durable touch-learning state, kept apart from the calibration table so it can never evict a saved model. */
    private val touchStore: ProximityTouchStore = ProximityTouchStore.NONE,
    /** Runs after setup saves a calibration; Automatic hands over to Hybrid so the capture is used. */
    private val onExplicitSave: () -> Unit = {},
    /** Profile ids this panel may have run under before; a calibration of this same source saved under one is carried over. */
    formerProfileIds: Collection<String> = emptyList(),
    /** Active 5-tier acquisition tier for scalar normalization and diagnostics. */
    private var acquisitionTier: ProximityAcquisitionTier = if (observedSourceMode == ProximityCalibrationEngine.Mode.RANGED)
        ProximityAcquisitionTier.SYSFS_ST_PSENSOR else ProximityAcquisitionTier.ANDROID_BINARY,
    private var sensorAddress: String = sourceIdentity,
    private val halMaximumRange: Float = 0f,
    /** True when the wave gesture wakes a dark screen (immediate prelight on inbound hand approach);
     *  false when wave is bound to a non-wake action (strict 400 ms post-release touch guard). */
    private val waveIsScreenWake: () -> Boolean = { true },
    /** Profile baseline retained for Android HAL fallback when an STK scalar tier demotes to HAL. */
    halProfileBaseline: ProximityCalibrationEngine.Calibration? = null,
    /** The physical sensor, the same whichever route reads it on this start. */
    sensorIdentity: String = sourceIdentity,
) : AutoCloseable {
    data class Decision(val reportMask: Int, val near: Boolean?, val normalizedLevel: Int?, val deliberateGesture: Boolean, val presenceApproach: Boolean = false)

    private val profileIdForKey = profileId
    private val initialSourceIdentity = sourceIdentity
    private var fingerprint = calibrationKey(profileId, sourceIdentity)
    // The key before that change, which also hashed the revision. Read once, when the new key misses.
    private var legacyFingerprint = profileRevision?.let { fingerprint("$profileId|$it|$sourceIdentity") }
    // A panel whose profile changed under it (an NSPanel Pro Gen2 moved from nspanel-pro to its own profile in
    // 1.0.5) keeps the same sensor, so a calibration and touch learning saved for this source under another
    // profile id still describe its readings. They are read only when this profile's own key misses, and used
    // where they are: never copied, so one sensor keeps one row and the table's two rows still hold two sensors.
    private val formerIds = formerProfileIds.filter { it != profileId }.distinct()
    private var formerFingerprints = formerIds.map { calibrationKey(it, sourceIdentity) }
    private var formerTouchKeys = formerIds.map { touchKey(it, sourceIdentity) }
    /** The row the running calibration was read from, and the one setup saves to. */
    private var modelKey = fingerprint
    private val reportGate = ProximityReportGate()
    private var userOverride = false
    private var readFailed = false

    /** A wave-only calibration whose boundaries cannot hold the source's existing wave drift margin. */
    private var driftUnsafe = false

    /** Profile and stored calibrations use the same presence and wave admission policy. */
    private var baseline = profileBaseline?.let { profile ->
        admitStored(profile).also {
            if (it == null) Log.w(TAG, "profile proximity calibration cannot hold this source's drift band; not used")
        }
    }
    private val admittedHalProfileBaseline = (halProfileBaseline ?: profileBaseline)?.let(::admitStored)
    /** The calibration saved by the on-panel setup, after admission; null when there is none. */
    private var wizard: ProximityCalibrationEngine.Calibration? = null
    private var touchKey = touchKey(profileId, sourceIdentity)
    /** The key the touch-learned state was read from, and the one learning saves to. */
    private var touchStateKey = touchKey
    private val initialAcquisitionTier = acquisitionTier
    /** Whether this panel's sensor has ever been learned from use. Saved for the sensor, not its route, so lost
     *  confidence, a restart or a fallback to another route keeps it. */
    private val everLearnedKey = digest("ever-learned-v1|$sensorIdentity")
    private var everLearned = runCatching { touchStore.read(everLearnedKey) == "true" }.getOrDefault(false)
    private var scalarHealth: ProximitySensorHealth = ProximitySensorHealth.HEALTHY
    private var appliedMode = presenceMode()
    private var learner = newLearner(readCalibration(), appliedMode).also(::restoreTouchState)
    private var scalarProcessor = newScalarProcessor(acquisitionTier, sensorAddress, scalarHealth, syncWizard = true)
    @Volatile private var lastScalarDiag = scalarProcessor.tick(0L)
    private var lastScalarNear = false
    private var adopted: ProximityCalibrationEngine.Calibration? = null
    /** A restore wrote a calibration while setup held the panel; [applyMode] takes it up unless setup saves one. */
    private var reloadPending = false
    private val engine = ProximityCalibrationEngine(effective(appliedMode).also { adopted = it }, commit = { candidate ->
        val now = wall()
        // This is the only calibration write. Other rows of this sensor (one a restore brought back while
        // setup ran) are removed in the same transaction as the write and the table's two-newest pruning,
        // so a duplicate of this sensor cannot push another sensor's row out; if that fails, nothing is saved.
        runCatching {
            store.replaceProximityModel(
                EntityCatalogStore.ProximityModelRow(
                    modelKey, STORAGE_VERSION, "explicit-calibration-v2", encode(candidate), true, now,
                ),
                (listOfNotNull(fingerprint, legacyFingerprint) + formerFingerprints - modelKey).distinct(), now,
            )
        }.isSuccess.also {
            if (it) {
                userOverride = true; readFailed = false; driftUnsafe = false; reloadPending = false
                wizard = candidate; adopted = candidate
                syncManualToScalar(scalarProcessor, candidate)
                runCatching(onExplicitSave).onFailure { Log.w(TAG, "presence mode could not follow setup", it) }
                if (appliedMode == PresenceMode.HYBRID) learner = reseed(learner, candidate, appliedMode)
            }
        }
    }, requestedWavePattern = requestedWavePattern, observedSourceMode = observedSourceMode,
        driftMargin = driftMargin, driftDeclaredRange = driftDeclaredRange)
    @Volatile private var view = engine.current()
        set(value) {
            // Why a session ended is fixed when it ends: a later source loss rewrites the engine's message.
            if (field.active && !value.active) endReason = when (value.stage) {
                ProximityCalibrationEngine.Stage.CANCELLED -> failureMessage
                ProximityCalibrationEngine.Stage.TIMED_OUT -> failureMessage.ifEmpty { ProximityCalibrationEngine.TIMED_OUT_MESSAGE }
                ProximityCalibrationEngine.Stage.FAILED -> failureMessage.ifEmpty { value.message }
                else -> ""
            } else if (value.active) endReason = ""
            field = value
        }
    /** Why the last session ended when the panel ended it; empty for a Cancel the owner pressed. */
    @Volatile private var endReason = ""
    @Volatile private var sessionId = ""
    @Volatile private var browserAt = 0L
    @Volatile private var visibleAt = 0L
    @Volatile private var startedAt = 0L
    @Volatile private var closed = false
    @Volatile private var failureMessage = ""
    @Volatile private var sourceProven = false
    @Volatile private var saving = false
    @Volatile private var gestureToken = 0L
    private var completedGestureToken = 0L
    private var processedAt = 0L

    constructor(
        context: Context,
        sourceIdentity: String,
        profileId: String,
        profileRevision: String,
        profile: ProfileProximityCalibration?,
        observedSourceMode: ProximityCalibrationEngine.Mode? = null,
        driftMargin: Float = 0f,
        driftDeclaredRange: Float = 0f,
        keepStoredInsideDriftBand: Boolean = false,
        presenceMode: () -> PresenceMode = { PresenceMode.MANUAL },
        onExplicitSave: () -> Unit = {},
        store: ProximityModelStore = SqliteProximityModelStore(EntityCatalogStore(context.applicationContext)),
        formerProfileIds: Collection<String> = emptyList(),
        acquisitionTier: ProximityAcquisitionTier = if (observedSourceMode == ProximityCalibrationEngine.Mode.RANGED)
            ProximityAcquisitionTier.SYSFS_ST_PSENSOR else ProximityAcquisitionTier.ANDROID_BINARY,
        sensorAddress: String = sourceIdentity,
        halMaximumRange: Float = 0f,
        waveIsScreenWake: () -> Boolean = { true },
        halProfile: ProfileProximityCalibration? = null,
        sensorIdentity: String = sourceIdentity,
    ) : this(
        sourceIdentity, profileId, profile?.let(::fromProfile),
        store,
        requestedWavePattern = profileWavePattern(profile),
        observedSourceMode = observedSourceMode,
        profileRevision = profileRevision,
        driftMargin = driftMargin,
        driftDeclaredRange = driftDeclaredRange,
        keepStoredInsideDriftBand = keepStoredInsideDriftBand,
        presenceMode = presenceMode,
        touchStore = ProximityTouchStore.preferences(context.applicationContext),
        onExplicitSave = onExplicitSave,
        formerProfileIds = formerProfileIds,
        acquisitionTier = acquisitionTier,
        sensorAddress = sensorAddress,
        halMaximumRange = halMaximumRange,
        waveIsScreenWake = waveIsScreenWake,
        halProfileBaseline = halProfile?.let(::fromProfile),
        sensorIdentity = sensorIdentity,
    )

    @Synchronized
    fun observe(raw: Float, receivedAt: Long, sparseReporting: Boolean, live: Boolean = true, calibrationLive: Boolean = live): Decision {
        val now = processingTime(receivedAt)
        if (closed) return Decision(ProximityReportGate.NONE, null, null, false)
        expireOwner(now)
        if (!raw.isFinite()) sourceProven = false
        else if (calibrationLive) sourceProven = true
        if (calibrationLive && raw.isFinite()) {
            // Only a reading that is itself ranged (not an invalid -1, not a binary endpoint, never an
            // earlier STK tier) upgrades ANDROID_BINARY to ANDROID_SCALAR and drops a profile binary
            // baseline, BEFORE engine.observe so a scalar HAL stream (Sonoff Gen 2 ranged
            // TYPE_PROXIMITY) is never rejected as a binary fault.
            val rangedHalSample = raw > 0f && raw != 1f && (halMaximumRange <= 0f || raw != halMaximumRange)
            if (acquisitionTier == ProximityAcquisitionTier.ANDROID_BINARY && rangedHalSample) {
                switchScalarProcessor(ProximityAcquisitionTier.ANDROID_SCALAR, sensorAddress, scalarHealth, now)
            }
            if (rangedHalSample && wizard == null && baseline?.mode == ProximityCalibrationEngine.Mode.BINARY) {
                baseline = null
                val nextEffective = effective(appliedMode)
                adopted = nextEffective
                view = engine.replaceCalibrationKeepingWizard(nextEffective, now)
                reportGate.reset()
            }
        }
        view = engine.observe(raw, now, live, calibrationLive)
        if (calibrationLive && raw.isFinite() && acquisitionTier.isScalar) {
            scalarProcessor.setSuspended(view.active)
            // A first clear during the touch guard cannot qualify an earlier hand withdrawal.
            val diag = scalarProcessor.observe(raw, now, releaseArmed = wizard == null || view.wakeReady)
            lastScalarDiag = diag
            if (diag.needsPersist) persistScalarState(now)
        }
        if (calibrationLive && raw.isFinite() && !view.active && engine.observedRanged() && learner.observe(raw, now)) learned(now)
        applyMode(now)
        return decision(now, sparseReporting)
    }

    @Synchronized
    fun tick(receivedAt: Long = elapsed(), sparseReporting: Boolean = false, heldEvidence: Boolean = false): Decision {
        val now = processingTime(receivedAt)
        if (closed) return Decision(ProximityReportGate.NONE, null, null, false)
        expireOwner(now)
        view = engine.tick(now, heldEvidence && sourceProven)
        if (acquisitionTier.isScalar) lastScalarDiag = scalarProcessor.tick(now)
        applyMode(now)
        return decision(now, sparseReporting)
    }

    @Synchronized
    fun sourceUnavailable(receivedAt: Long = elapsed()): Decision {
        val now = processingTime(receivedAt)
        sourceProven = false
        lastScalarDiag = scalarProcessor.tick(now)
        if (!closed) view = engine.sourceUnavailable(now)
        return decision(now, false)
    }

    private fun isScalarPreTouchAuthoritative(): Boolean =
        acquisitionTier.isScalar && !closed && !saving && !view.active &&
            wizard == null && appliedMode != PresenceMode.MANUAL &&
            lastScalarDiag.calibrationSource == ScalarCalibrationSource.PRE_TOUCH_AUTO

    fun needsTick(heldEvidence: Boolean = false): Boolean =
        !closed && (view.active || engine.needsTick(heldEvidence) || reportGate.holdingClear || (acquisitionTier.isScalar && scalarProcessor.hasPendingWave()))
    fun isReady(): Boolean = isPresenceReady()
    fun isPresenceReady(): Boolean = !closed && sourceProven && !saving && !view.active && (view.presenceReady || isScalarPreTouchAuthoritative())
    fun isPresenceNear(): Boolean = isPresenceReady() && (if (isScalarPreTouchAuthoritative()) lastScalarDiag.near else view.near == true)
    /** Presence as last reported, null while not known: a clear reading still waiting out its hold is presence. */
    @Synchronized
    fun reportedPresence(): Boolean? = if (isPresenceReady()) reportGate.holdingClear || isPresenceNear() else null
    private enum class WaveSource { NONE, ENGINE, APPROACH, RELEASE }

    /** A touch model can recognise presence before the scalar detector has learned a wave threshold. */
    private fun waveSource(): WaveSource {
        if (closed || !sourceProven || saving || view.active ||
            lastScalarDiag.sensorHealth == ProximitySensorHealth.SATURATED) return WaveSource.NONE
        if (!acquisitionTier.isScalar) return WaveSource.ENGINE
        val wake = waveIsScreenWake()
        val calibrated = isScalarPreTouchAuthoritative() || (wizard != null && view.waveSupported)
        // Count-based wake uses the engine's noise check. Other actions wait for the post-release touch guard.
        if (calibrated && scalarProcessor.effectiveWaveTriggerDelta() != null &&
            !(wake && scalarProcessor.manualReadsCounts())) {
            return if (wake) WaveSource.APPROACH else WaveSource.RELEASE
        }
        return if (wake && acquisitionTier == ProximityAcquisitionTier.ANDROID_SCALAR) WaveSource.ENGINE
            else WaveSource.NONE
    }

    // Saved calibrations still need clear evidence before a first near reading can wake a dark panel.
    fun isWaveReady(): Boolean = waveSource() != WaveSource.NONE &&
        (view.wakeReady || isScalarPreTouchAuthoritative())

    fun observedRanged(): Boolean = !closed && engine.observedRanged()
    /** The saved setup model's signal mode, or null when setup has saved nothing. */
    fun wizardMode(): ProximityCalibrationEngine.Mode? = wizard?.mode
    fun isLearnedSignal(): Boolean = !closed && (view.calibration?.presenceSupported == true || isScalarPreTouchAuthoritative())

    /**
     * Whether Home Assistant is told this panel has proximity: true while a learned signal runs and, once
     * learned from use, until an owner reset or another sensor. Null when not known: once
     * closed, and after the stored calibration could not be read, when a false would say nothing.
     */
    @Synchronized
    fun learnedSignalState(): Boolean? = if (closed || readFailed) null else isLearnedSignal() || everLearned
    fun generation(): Long = view.generation
    fun gestureToken(): Long = gestureToken

    @Synchronized
    fun completeGesture(token: Long, accepted: Boolean) {
        if (token != gestureToken || token <= completedGestureToken) return
        completedGestureToken = token
        if (!accepted) engine.releaseGestureCooldown()
        else {
            // The sensor woke the screen: the touches that follow would label its own trigger.
            val now = processingTime(elapsed())
            learner.exclude(now, now + ProximityTouchLearner.WAVE_WAKE_EXCLUSION_MS)
            scalarProcessor.excludeTouchesUntil(now + ProximityTouchLearner.WAVE_WAKE_EXCLUSION_MS)
        }
    }

    /**
     * A screen touch: the person is at the panel. [woke] marks a tap that woke a dark screen. Ignored while
     * setup runs, because touches then answer its prompts.
     */
    @Synchronized
    fun touch(receivedAt: Long = elapsed(), woke: Boolean = false) {
        if (closed) return
        val now = processingTime(receivedAt)
        learner.suspend(view.active)
        scalarProcessor.setSuspended(view.active)
        if (!view.active && acquisitionTier.isScalar) {
            scalarProcessor.onTouchDown(now)
            val diag = scalarProcessor.tick(now)
            lastScalarDiag = diag
            if (diag.needsPersist) persistScalarState(now)
        }
        if (!view.active && engine.observedRanged()) learner.touch(now, woke)
        // With the model this touch saved, not at the next reading: a restart may come first.
        rememberLearned()
    }

    /** Update active acquisition tier and health after a tier probe or demotion. */
    @Synchronized
    fun setAcquisitionTier(tier: ProximityAcquisitionTier, health: ProximitySensorHealth = ProximitySensorHealth.HEALTHY, address: String = sensorAddress) {
        val now = processingTime(elapsed())
        if (tier != acquisitionTier || address != sensorAddress) {
            switchScalarProcessor(tier, address, health, now)
        } else {
            scalarHealth = health
            scalarProcessor.setBaseHealth(health)
            lastScalarDiag = scalarProcessor.tick(now)
        }
    }

    /** Latest scalar processor diagnostics snapshot. */
    fun scalarDiagnostics(): ScalarProximityProcessor.Diagnostics = lastScalarDiag

    /** Touch learning's progress for status: null until a ranged source has been seen. */
    fun touchLearning(): ProximityTouchLearner.Model? = learner.model()

    private fun learned(now: Long) {
        runCatching { touchStore.write(touchStateKey, learner.toJson().toString()) }
            .onFailure { Log.w(TAG, "touch-learned proximity state could not be saved", it) }
        adopt(now)
    }

    /** Setup keeps the panel: a mode or calibration changed meanwhile waits for the first reading or tick after it. */
    private fun applyMode(now: Long) {
        if (view.active || saving) return
        if (reloadPending) reload(now)
        val mode = presenceMode()
        if (mode == appliedMode) return
        appliedMode = mode
        learner = reseed(learner, wizard, mode)
        adopt(now)
    }

    /** Moves the engine to the mode's calibration when it differs materially from the running one. */
    private fun adopt(now: Long) {
        if (view.active || saving) return
        val next = effective(appliedMode)
        if (next == null) {
            // The selected mode has nothing to run (Manual with no setup or profile calibration): stop the
            // calibration another mode adopted rather than keep it under a mode that never chose it.
            if (adopted == null && view.calibration == null) return
            adopted = null
            // Not reset: a setup that has just ended still has to say why.
            view = engine.replaceCalibrationKeepingWizard(null, now)
            reportGate.reset()
            return
        }
        val current = adopted
        if (current != null && !materiallyDifferent(current, next)) return
        adopted = next
        val quiet = learner.model()?.clear?.takeIf { next.clearRaw == it.mean.toFloat() }
        view = engine.adopt(next, quiet, now)
        reportGate.reset()
    }

    private fun effective(mode: PresenceMode): ProximityCalibrationEngine.Calibration? = when (mode) {
        PresenceMode.MANUAL -> wizard ?: baseline
        PresenceMode.HYBRID -> learnedCalibration(wizard) ?: wizard ?: baseline
        // Until touches qualify, and always on a near/far source, a saved setup is better than nothing.
        PresenceMode.AUTOMATIC -> learnedCalibration(null) ?: wizard ?: baseline
        // Presence comes from elsewhere; the panel's own sensor keeps its best calibration for the entity and waves.
        PresenceMode.HOME_ASSISTANT, PresenceMode.OFF -> wizard ?: learnedCalibration(null) ?: baseline
    }

    /**
     * The touch-learned anchors as a calibration. Hybrid keeps the wizard's timings and its captured wave,
     * which measured real waves; otherwise the wave comes from the hand level at touches, with hysteresis
     * set low because a deliberate wave is weaker than a tap.
     */
    private fun learnedCalibration(template: ProximityCalibrationEngine.Calibration?): ProximityCalibrationEngine.Calibration? {
        val model = learner.model() ?: return null
        val ranged = template?.takeIf { it.mode == ProximityCalibrationEngine.Mode.RANGED }
        val clear = model.clear.mean.toFloat()
        val wave = ranged?.effectiveWave() ?: model.waveRaw?.let {
            ProximityCalibrationEngine.WaveCalibration(
                clearRaw = clear, nearRaw = it,
                nearEnter = ProximityTouchLearner.WAVE_NEAR_ENTER, clearExit = ProximityTouchLearner.WAVE_CLEAR_EXIT,
            )
        }
        val value = runCatching {
            (ranged ?: ProximityCalibrationEngine.Calibration(mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = clear, nearRaw = model.presentRaw))
                .copy(version = 2, clearRaw = clear, nearRaw = model.presentRaw, presenceSupported = true, wave = wave)
        }.recoverCatching {
            // A wizard wave whose direction disagrees with the learned presence cannot share one calibration.
            ProximityCalibrationEngine.Calibration(mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = clear, nearRaw = model.presentRaw)
        }.getOrNull() ?: return null
        return admitStored(value)
    }

    private fun materiallyDifferent(a: ProximityCalibrationEngine.Calibration, b: ProximityCalibrationEngine.Calibration): Boolean {
        if (a.mode != b.mode || a.presenceSupported != b.presenceSupported || (a.wave == null) != (b.wave == null)) return true
        if ((a.nearRaw > a.clearRaw) != (b.nearRaw > b.clearRaw)) return true
        val span = kotlin.math.abs(a.nearRaw - a.clearRaw).coerceAtLeast(Float.MIN_VALUE)
        fun moved(x: Float, y: Float) = kotlin.math.abs(x - y) > span * ADOPT_FRACTION
        val waveMoved = a.wave != null && b.wave != null &&
            (moved(a.wave.nearRaw, b.wave.nearRaw) || a.wave.nearEnter != b.wave.nearEnter)
        return moved(a.clearRaw, b.clearRaw) || moved(a.nearRaw, b.nearRaw) || waveMoved
    }

    private fun newLearner(wizardValue: ProximityCalibrationEngine.Calibration?, mode: PresenceMode) = ProximityTouchLearner(
        wizardValue?.takeIf { mode == PresenceMode.HYBRID && it.mode == ProximityCalibrationEngine.Mode.RANGED && it.presenceSupported }
            ?.let { ProximityTouchLearner.Seed(it.clearRaw, it.nearRaw, null) },
    )

    /** A different seed keeps every touch already learned. */
    private fun reseed(current: ProximityTouchLearner, wizardValue: ProximityCalibrationEngine.Calibration?, mode: PresenceMode) =
        newLearner(wizardValue, mode).also { it.restore(current.toJson(), elapsed()) }
    fun active(): Boolean = !closed && view.active

    /** HTML creates only the introduction. Only a visible local Activity can begin collecting. */
    @Synchronized
    fun start(): Boolean {
        if (closed || view.active || saving) return false
        val now = processingTime(elapsed())
        sessionId = UUID.randomUUID().toString()
        browserAt = now
        visibleAt = 0L
        startedAt = now
        failureMessage = ""
        sourceProven = false
        view = engine.start(now)
        return view.active
    }

    fun visible(): Boolean {
        if (closed || sessionId.isEmpty()) return false
        visibleAt = elapsed()
        return true
    }

    @Synchronized
    fun heartbeat(id: String): Boolean {
        if (closed || id.isEmpty() || id != sessionId) return false
        browserAt = elapsed()
        return true
    }

    /** Invoked on the service's background action lane, never on the Activity main thread. */
    @Synchronized
    fun localAction(action: String): Boolean {
        if (closed || sessionId.isEmpty() || saving) return false
        val now = processingTime(elapsed())
        expireOwner(now)
        if (action !in setOf("begin", "retry", "save", "cancel")) return false
        if (action != "cancel" && (visibleAt <= 0L || now - visibleAt > LOCAL_VISIBILITY_MS)) return false
        if (action == "begin" && (!sourceProven || !view.available)) return false
        if (action == "retry" && !view.active) {
            sourceProven = false
            startedAt = now
            browserAt = now
            failureMessage = ""
        }
        val before = view
        saving = action == "save" && before.stage == ProximityCalibrationEngine.Stage.REVIEW
        try {
            view = engine.action(action, now)
        } finally { saving = false }
        return before != view
    }

    @Synchronized
    fun cancel(id: String? = null, message: String = ""): Boolean {
        if (closed || (id != null && id != sessionId)) return false
        val wasActive = view.active
        if (wasActive) {
            failureMessage = message
            view = engine.action("cancel", processingTime(elapsed()))
        }
        return wasActive
    }

    @Synchronized
    fun resetToProfile(): Boolean {
        if (closed || view.active || saving || baseline == null) return false
        // The old keys too: a calibration under one would otherwise be read again at the next start. The row in
        // use goes last, so a failure part way leaves it stored and a restart reads the same calibration.
        if (runCatching {
                (listOfNotNull(fingerprint, legacyFingerprint) + formerFingerprints - modelKey).forEach(store::clearProximityLearning)
                store.clearProximityLearning(modelKey)
            }.isFailure) return false
        modelKey = fingerprint
        if (everLearned) saveEverLearned(false)
        userOverride = false
        readFailed = false
        driftUnsafe = false
        sessionId = ""
        failureMessage = ""
        wizard = null
        syncManualToScalar(scalarProcessor, null)
        adopted = baseline
        view = engine.reset(baseline, processingTime(elapsed()))
        reportGate.reset()
        return true
    }

    /**
     * Takes up a calibration a restore has just written to the store. Only a stored calibration that differs
     * from the one running is adopted: a read that fails or finds nothing leaves the panel exactly as it was.
     * A setup in progress is not interrupted: the calibration is taken up when it ends without a save. A
     * restored calibration passes the same drift check as one read at
     * start, so reloading now leaves the panel where a restart would: one inside the band is declined, or on
     * a route that keeps such calibrations, kept as saved.
     */
    @Synchronized
    fun reloadStored(): Boolean {
        if (closed) return false
        if (view.active || saving) {
            reloadPending = true
            return false
        }
        return reload(processingTime(elapsed()))
    }

    private fun reload(now: Long): Boolean {
        reloadPending = false
        val restored = runCatching { storedOrCarried() }.getOrNull()?.second ?: return false
        val margined = admitStored(restored)
        if (margined == null) {
            if (driftUnsafe && !userOverride) return false
            driftUnsafe = true
            userOverride = false
            readFailed = false
            view = engine.replaceCalibrationKeepingWizard(baseline, now)
            reportGate.reset()
            return true
        }
        if (margined == view.calibration) return false
        userOverride = true
        readFailed = false
        driftUnsafe = false
        wizard = margined
        syncManualToScalar(scalarProcessor, margined)
        adopted = margined
        view = engine.replaceCalibrationKeepingWizard(margined, now)
        reportGate.reset()
        return true
    }

    fun summary(): String = when {
        closed || !sourceProven || !view.available -> "Proximity source unavailable"
        view.active -> "Follow proximity setup on the panel"
        view.calibration == null && readFailed -> STORAGE_UNREADABLE_MESSAGE
        view.calibration == null -> "Proximity is not set up on this panel. Setup is optional."
        else -> "Calibrated proximity · ${view.mode?.name?.lowercase(Locale.ROOT)}"
    }

    private fun phase(state: ProximityCalibrationEngine.Result): String = when {
        state.active -> "calibrating"
        !sourceProven || !state.available -> "source_unavailable"
        // Unreadable storage is not a missing calibration: asking the owner to set it up again would be
        // wrong, and would replace one that may still be there.
        state.calibration == null && readFailed -> "source_unavailable"
        // Automatic and Hybrid calibrate themselves in use; setup is optional, so nothing is required yet.
        state.calibration == null && appliedMode.learnsFromTouches && engine.observedRanged() -> "learning"
        state.calibration == null -> "calibration_required"
        else -> "ready"
    }

    /** The `proximity` component of `GET /api/v1/status`, which Panel Assistant reads to raise its
     *  calibration Repair: the setup phase and whether a wave can wake the panel now. */
    fun statusJson(): String = JSONObject()
        .put("state", phase(view))
        .put("wake_ready", isWaveReady())
        .toString()

    /** Status never waits for a save transaction; the native instruction surface must stay responsive. */
    fun json(raw: Float = Float.NaN, ageSeconds: Long? = null): String {
        val state = view
        val phase = phase(state)
        val mode = (state.mode ?: observedSourceMode)?.name?.lowercase(Locale.ROOT) ?: "unknown"
        val message = failureMessage.ifEmpty {
            if (state.stage == null) summary() else state.message.ifEmpty { summary() }
        }
        return JSONObject().apply {
            put("present", true)
            put("phase", phase)
            put("learning", phase)
            put("stage", if (saving) "saving" else state.stage?.name?.lowercase(Locale.ROOT) ?: "")
            put("sessionId", sessionId)
            put("sessionActive", state.active)
            put("session", JSONObject().put("active", state.active).put("kind", "calibration").put("message", message))
            put("message", message)
            // Why the last session ended, when the panel ended it: the Configure card shows it in place of
            // "Setup cancelled". Empty for a Cancel the owner pressed, which needs no reason.
            put("endReason", if (state.active || state.stage == null) "" else endReason)
            // The same reason as a word the card translates.
            put("endCode", if (state.active || state.stage == null) "" else when (endReason) {
                "" -> ""
                ProximityCalibrationEngine.TIMED_OUT_MESSAGE -> "timed_out"
                ProximityCalibrationEngine.SAVE_FAILED_MESSAGE -> "save_failed"
                BROWSER_LOST_MESSAGE -> "browser_lost"
                NOT_SHOWN_MESSAGE, SCREEN_CLOSED_MESSAGE -> "not_shown"
                NO_READING_MESSAGE -> "no_reading"
                else -> "failed"
            })
            put("mode", mode)
            put("signalMode", mode)
            put("rangedEligible", (state.mode ?: observedSourceMode) == ProximityCalibrationEngine.Mode.RANGED)
            put("source", if (observedSourceMode == ProximityCalibrationEngine.Mode.RANGED) "driver_raw16" else "standard")
            put("health", if (sourceProven && state.available) "healthy" else "source_unavailable")
            put("polarity", state.calibration?.let { if (it.nearRaw > it.clearRaw) "near_is_higher" else "near_is_lower" } ?: "unknown")
            put("acceptedGestures", state.accepted)
            put("requiredGestures", 3)
            put("remainingSeconds", ((SESSION_TIMEOUT_MS - (elapsed() - startedAt)).coerceAtLeast(0L) / 1000L))
            put("ready", isReady())
            put("wakeReady", isWaveReady())
            put("presenceReady", isPresenceReady())
            put("presenceSupported", state.presenceSupported)
            put("presenceStatus", state.presenceStatus.name.lowercase(Locale.ROOT))
            // During setup this field describes the candidate. A saved detector can still be awaiting clear.
            put("waveSupported", if (phase == "ready") {
                waveSource() != WaveSource.NONE && (state.waveSupported || isScalarPreTouchAuthoritative())
            } else state.waveSupported)
            put("waveStatus", state.waveStatus.name.lowercase(Locale.ROOT))
            put("wavePattern", state.wavePattern?.name?.lowercase(Locale.ROOT) ?: JSONObject.NULL)
            put("cue", state.cue.name.lowercase(Locale.ROOT))
            put("cueRemainingMs", state.cueRemainingMs)
            put("cueDurationMs", state.cueDurationMs)
            put("canSave", !closed && !saving && state.canSave)
            put("canCalibrate", !closed && !state.active && !saving)
            put("canTeach", !closed && !state.active && !saving)
            put("canTest", false)
            put("near", state.near ?: JSONObject.NULL)
            put("level", state.level ?: JSONObject.NULL)
            put("raw", if (raw.isFinite()) raw else JSONObject.NULL)
            put("age_s", ageSeconds ?: JSONObject.NULL)
            put("calibrationSource", when {
                touchModelRuns() -> "touch"
                userOverride -> "user"
                baseline != null -> "profile"
                else -> "none"
            })
            put("profileDefaultAvailable", baseline != null)
            put("calibrationReadFailed", readFailed)
            put("calibrationDriftUnsafe", driftUnsafe)
            put("presenceMode", appliedMode.wire)
            put("touchLearning", learner.model().let { model ->
                JSONObject().put("ready", model != null)
                    .put("seenTouches", model?.seenTouches ?: 0)
                    .put("unseenTouches", model?.unseenTouches ?: 0)
            })
            val scalar = lastScalarDiag
            put("acquisition_tier", scalar.acquisitionTier.wire)
            put("calibration_source", scalar.calibrationSource.wire)
            put("baseline", scalar.baseline?.toDouble() ?: JSONObject.NULL)
            put("touch_peak_median", scalar.touchPeakMedian?.toDouble() ?: JSONObject.NULL)
            put("touch_sample_count", scalar.touchSampleCount)
            put("noise_sigma", scalar.noiseSigma?.toDouble() ?: JSONObject.NULL)
            put("sensor_health", when {
                scalar.sensorHealth == ProximitySensorHealth.SATURATED -> ProximitySensorHealth.SATURATED.wire
                !sourceProven -> ProximitySensorHealth.UNAVAILABLE.wire
                else -> scalar.sensorHealth.wire
            })
            put("proximity_strength", scalar.strengthPct ?: JSONObject.NULL)
        }.toString()
    }

    /** Callers capture receipt time before taking this monitor. A queued callback must not make a
     * later local action look like a clock rollback; sensor-event freshness is checked separately. */
    private fun processingTime(receivedAt: Long): Long = maxOf(receivedAt, elapsed(), processedAt).also { processedAt = it }

    private fun expireOwner(now: Long) {
        if (!view.active) return
        val reason = when {
            now < startedAt || now - startedAt >= SESSION_TIMEOUT_MS -> ProximityCalibrationEngine.TIMED_OUT_MESSAGE
            now < browserAt || now - browserAt > BROWSER_LEASE_MS -> BROWSER_LOST_MESSAGE
            visibleAt == 0L && now - startedAt > LAUNCH_TIMEOUT_MS -> NOT_SHOWN_MESSAGE
            visibleAt > 0L && now - visibleAt > LOCAL_VISIBILITY_MS -> SCREEN_CLOSED_MESSAGE
            view.stage == ProximityCalibrationEngine.Stage.INTRO && !(sourceProven && view.available) &&
                now - startedAt >= NO_READING_TIMEOUT_MS -> NO_READING_MESSAGE
            else -> null
        }
        if (reason != null) {
            failureMessage = reason
            view = engine.action("cancel", now)
        }
    }

    /** The running calibration came from touches, not from setup or the profile. */
    private fun touchModelRuns(): Boolean =
        adopted != null && adopted == view.calibration && adopted != wizard && adopted != baseline

    private fun decision(now: Long, sparseReporting: Boolean): Decision {
        rememberLearned()
        val state = view
        val scalar = lastScalarDiag
        val scalarPreTouchAuthoritative = isScalarPreTouchAuthoritative() && sourceProven
        val near = when {
            scalarPreTouchAuthoritative -> scalar.near
            else -> state.near.takeIf { sourceProven && state.available && state.presenceSupported && !state.active }
        }
        val level = when {
            scalarPreTouchAuthoritative -> scalar.strengthPct?.let { if (!scalar.near) 0 else it }
            else -> state.level.takeIf { near != null }?.let { if (near == false) 0 else it }
        }
        val gesture = when (waveSource()) {
            WaveSource.NONE -> false
            WaveSource.ENGINE -> state.gesture
            WaveSource.APPROACH -> scalar.approachWave
            WaveSource.RELEASE -> scalar.wave
        }
        if (gesture) gestureToken++
        val scalarApproach = scalarPreTouchAuthoritative && scalar.near && !lastScalarNear
        lastScalarNear = scalarPreTouchAuthoritative && scalar.near
        val approach = if (scalarPreTouchAuthoritative) scalarApproach
            else (state.presenceApproach && sourceProven && !saving && !state.active)
        return Decision(reportGate.project(near, level, now, sparseReporting), near, level, gesture, approach)
    }

    /** The newest calibration of this source under this profile id or another (this key on a tie), used in place:
     *  setup saves back to that row, so a restore that brings an older row under another key cannot displace a
     *  later save. With none, the one under this profile's revision-hashed key, carried to this key once so a later
     *  revision cannot hide it again (failing that write costs nothing: it is read the same way next start).
     *  Sets [modelKey]. */
    private fun storedOrCarried(): Pair<EntityCatalogStore.ProximityModelRow, ProximityCalibrationEngine.Calibration>? {
        (listOf(fingerprint) + formerFingerprints).mapNotNull(::stored).maxByOrNull { it.first.updatedAt }?.let { found ->
            if (found.first.fingerprint != fingerprint) Log.i(TAG, "proximity calibration saved for this sensor under another profile is used")
            modelKey = found.first.fingerprint
            return found
        }
        return legacyFingerprint?.let(::stored)?.also { (row, _) ->
            runCatching { store.insertProximityModelIfAbsent(row.copy(fingerprint = fingerprint)) }
            modelKey = fingerprint
        }
    }

    /** This key's touch-learned state; else, for this source under another profile id, the one the calibration
     *  came from, then any other: the first that reads as a saved state. Used in place, like the calibration. */
    private fun restoreTouchState(learner: ProximityTouchLearner) {
        val calibrationSource = formerTouchKeys.getOrNull(formerFingerprints.indexOf(modelKey))
        for (key in listOfNotNull(touchKey, calibrationSource).plus(formerTouchKeys).distinct()) {
            val saved = runCatching { touchStore.read(key)?.let(::JSONObject) }
                .onFailure { Log.w(TAG, "touch-learned proximity state could not be read", it) }.getOrNull()
                ?: continue
            // A state the learner does not take (another format, no records list) does not hide the next one.
            if (!learner.restore(saved, elapsed())) continue
            touchStateKey = key
            if (key != touchKey) Log.i(TAG, "touch-learned proximity state saved for this sensor under another profile is used")
            return
        }
    }

    private fun readCalibration(): ProximityCalibrationEngine.Calibration? {
        val value = runCatching { storedOrCarried() }.getOrElse { failure ->
            Log.w(TAG, "saved proximity calibration could not be read", failure)
            readFailed = true
            return baseline
        }?.second ?: return baseline
        // Admission is in memory only. Quiet statistics never alter the saved calibration row.
        val margined = admitStored(value)
        if (margined == null) {
            driftUnsafe = true
            return baseline
        }
        userOverride = true
        wizard = margined
        return margined
    }

    /** Presence keeps measured anchors for polarity and learns its own local band on every ranged route.
     * Wave admission retains the previous drift margin and the route's existing retained-wave policy. */
    private fun admitStored(value: ProximityCalibrationEngine.Calibration): ProximityCalibrationEngine.Calibration? {
        val previous = ProximityCalibrationEngine.driftMargined(value, driftMargin, driftDeclaredRange)
        if (previous != null) return previous
        if (keepStoredInsideDriftBand) return value
        if (value.mode != ProximityCalibrationEngine.Mode.RANGED || !value.presenceSupported) return null
        // The previous admission refused this whole calibration, including any explicit or legacy
        // wave. Accepting its presence anchors must not enable a previously unavailable wave wake.
        return value.copy(version = 2, wave = null)
    }

    private fun stored(key: String): Pair<EntityCatalogStore.ProximityModelRow, ProximityCalibrationEngine.Calibration>? {
        val row = store.readProximityModel(key) ?: return null
        if (row.algorithmVersion !in setOf(LEGACY_STORAGE_VERSION, STORAGE_VERSION) || row.fingerprint != key || !row.ready) return null
        val value = decode(row.snapshotJson) ?: return null
        if (row.algorithmVersion == LEGACY_STORAGE_VERSION && value.version != 1) return null
        return row to value
    }

    @Synchronized
    override fun close() {
        if (closed) return
        val now = processingTime(elapsed())
        if (acquisitionTier.isScalar && lastScalarDiag.touchSampleCount >= ScalarProximityProcessor.MIN_PRE_TOUCH_SAMPLES) {
            persistScalarState(now)
        }
        view = engine.action("cancel", now)
        closed = true
        store.close()
    }

    private fun maxRangeFor(tier: ProximityAcquisitionTier): Float = when (tier) {
        ProximityAcquisitionTier.TOF_VI530X -> DEFAULT_TOF_MAX_RANGE_MM
        ProximityAcquisitionTier.ANDROID_SCALAR -> halMaximumRange
        else -> tier.fullScale
    }

    private fun scalarStoreKey(tier: ProximityAcquisitionTier = acquisitionTier, address: String = sensorAddress): String =
        "scalar:${tier.wire}:$address:$touchStateKey"

    private fun newScalarProcessor(
        tier: ProximityAcquisitionTier,
        address: String,
        health: ProximitySensorHealth,
        syncWizard: Boolean,
    ): ScalarProximityProcessor = ScalarProximityProcessor(tier, address, maxRange = maxRangeFor(tier)).also { proc ->
        proc.setBaseHealth(health)
        restoreScalarState(proc, tier, address)
        if (syncWizard) syncManualToScalar(proc, wizard)
    }

    private fun switchScalarProcessor(
        newTier: ProximityAcquisitionTier,
        newAddress: String,
        health: ProximitySensorHealth,
        now: Long,
    ) {
        if (acquisitionTier.isScalar && lastScalarDiag.touchSampleCount >= ScalarProximityProcessor.MIN_PRE_TOUCH_SAMPLES && lastScalarDiag.needsPersist) {
            persistScalarState(now)
        }
        val samePhysicalHalUpgrade = acquisitionTier == ProximityAcquisitionTier.ANDROID_BINARY &&
            newTier == ProximityAcquisitionTier.ANDROID_SCALAR &&
            newAddress == sensorAddress
        acquisitionTier = newTier
        sensorAddress = newAddress
        scalarHealth = health
        lastScalarNear = false
        if (!samePhysicalHalUpgrade) {
            // Demotion or I2C address change switches operational calibration, learner, engine, and
            // storage identity together so a prior source's saved model can never fire on or be
            // overwritten by the new source.
            val nextSourceIdentity = if (newTier == initialAcquisitionTier && newAddress == initialSourceIdentity) {
                initialSourceIdentity
            } else {
                "${newTier.wire}:$newAddress"
            }
            fingerprint = calibrationKey(profileIdForKey, nextSourceIdentity)
            legacyFingerprint = null
            formerFingerprints = emptyList()
            formerTouchKeys = emptyList()
            modelKey = fingerprint
            touchKey = touchKey(profileIdForKey, nextSourceIdentity)
            touchStateKey = touchKey
            baseline = when (newTier) {
                ProximityAcquisitionTier.ANDROID_BINARY -> admittedHalProfileBaseline
                ProximityAcquisitionTier.ANDROID_SCALAR -> admittedHalProfileBaseline?.takeIf { it.mode == ProximityCalibrationEngine.Mode.RANGED }
                else -> null
            }
            userOverride = false
            readFailed = false
            driftUnsafe = false
            wizard = null
            val nextStored = readCalibration()
            learner = newLearner(nextStored, appliedMode).also(::restoreTouchState)
            val nextEffective = effective(appliedMode)
            adopted = nextEffective
            view = engine.reset(nextEffective, now)
            reportGate.reset()
        } else if (wizard == null && baseline?.mode == ProximityCalibrationEngine.Mode.BINARY) {
            baseline = null
            val nextEffective = effective(appliedMode)
            adopted = nextEffective
            view = engine.replaceCalibrationKeepingWizard(nextEffective, now)
            reportGate.reset()
        }
        scalarProcessor = newScalarProcessor(newTier, newAddress, health, syncWizard = wizard != null)
        lastScalarDiag = scalarProcessor.tick(now)
    }

    private fun restoreScalarState(proc: ScalarProximityProcessor, tier: ProximityAcquisitionTier, address: String) {
        runCatching { touchStore.read(scalarStoreKey(tier, address))?.let(::JSONObject) }
            .getOrNull()
            ?.let { proc.restore(it) }
    }

    private fun rememberLearned() {
        if (!everLearned && isLearnedSignal() && (touchModelRuns() || isScalarPreTouchAuthoritative())) saveEverLearned(true)
    }

    private fun saveEverLearned(value: Boolean) {
        everLearned = value
        runCatching { touchStore.write(everLearnedKey, value.toString()) }
            .onFailure { Log.w(TAG, "whether proximity was learned could not be saved", it) }
    }

    private fun persistScalarState(now: Long) {
        runCatching {
            touchStore.write(scalarStoreKey(), scalarProcessor.toJson().toString())
            scalarProcessor.markPersisted(now)
        }.onFailure { Log.w(TAG, "scalar proximity state could not be saved", it) }
    }

    private fun syncManualToScalar(proc: ScalarProximityProcessor, calibration: ProximityCalibrationEngine.Calibration?) {
        if (calibration == null || calibration.mode != ProximityCalibrationEngine.Mode.RANGED) {
            proc.setManualCalibration(null)
            return
        }
        // An Android sensor whose readings rise toward the panel counts instead of reporting centimetres. A
        // declared range would clamp every anchor to one strength, so counts are used as they are.
        val declared = maxRangeFor(proc.tier)
        val counts = proc.tier == ProximityAcquisitionTier.ANDROID_SCALAR && declared > 0f &&
            calibration.nearRaw > calibration.clearRaw
        val range = if (counts) 0f else declared
        val clearS = normalizeProximityStrength(calibration.clearRaw, proc.tier, range)
        val nearS = normalizeProximityStrength(calibration.nearRaw, proc.tier, range)
        val nearDelta = nearS - clearS
        if (!clearS.isFinite() || !nearDelta.isFinite() || nearDelta <= 0f) {
            proc.setManualCalibration(null)
            return
        }
        // The wave's boundaries exactly as setup verified them. The wave starts where the person stands and the
        // processor measures from the empty room, so both are converted from raw and taken from there.
        val wave = calibration.wave
        fun boundary(of: ProximityCalibrationEngine.WaveCalibration, fraction: Float): Float =
            normalizeProximityStrength(of.clearRaw + fraction * (of.nearRaw - of.clearRaw), proc.tier, range) - clearS
        proc.setManualCalibration(ScalarProximityProcessor.ManualCalibration(
            clearS, nearDelta,
            waveTriggerDelta = wave?.let { boundary(it, it.nearEnter) }?.takeIf { it.isFinite() && it > 0f },
            waveReleaseDelta = wave?.let { boundary(it, it.clearExit) },
            counts = counts,
        ))
    }

    fun closeAsync(): CompletableFuture<Unit> = runCatching { close(); CompletableFuture.completedFuture(Unit) }
        .getOrElse { CompletableFuture<Unit>().also { future -> future.completeExceptionally(it) } }

    companion object {
        const val STORAGE_VERSION = 1002
        /** A learned anchor moves this fraction of the presence span before the running calibration follows. */
        private const val ADOPT_FRACTION = .1f
        const val LEGACY_STORAGE_VERSION = 1001
        const val SESSION_TIMEOUT_MS = 300_000L
        const val NOT_SHOWN_MESSAGE = "The setup screen did not open on the panel. Your previous settings are unchanged. Start setup again; if it still does not open, restart the panel."
        const val BROWSER_LEASE_MS = 30_000L
        const val LOCAL_VISIBILITY_MS = 5_000L
        const val LAUNCH_TIMEOUT_MS = 15_000L
        /** The intro waits this long for a live reading before saying why it cannot start. */
        const val NO_READING_TIMEOUT_MS = 30_000L
        const val NO_READING_MESSAGE = "The proximity sensor sent no reading in 30 seconds. Check that nothing covers it, " +
            "such as tape, film or a case over the edge of the screen, then start setup again. " +
            "If it still shows no reading, restart the panel. Your previous calibration is unchanged."

        const val BROWSER_LOST_MESSAGE = "Setup stopped because the page that started it closed or lost its connection to the panel. Your previous settings are unchanged. Start setup again and keep that page open until it finishes."
        const val SCREEN_CLOSED_MESSAGE = "The setup screen on the panel closed or stopped responding before setup finished. Your previous settings are unchanged. Start setup again and keep that screen open until it finishes."

        private const val TAG = "ha-paneld/proximity"
        const val STORAGE_UNREADABLE_MESSAGE = "The saved proximity calibration could not be read. It has not been changed."

        fun fingerprint(identity: String): String = digest("explicit-proximity-v1|$identity")

        /** The key for touch-learned state, kept in its own store beside the calibration table. */
        fun touchKey(profileId: String, sourceIdentity: String): String = digest("touch-learned-v1|$profileId|$sourceIdentity")

        /** The store key for a calibration: [profileId] and [sourceIdentity], never the profile's revision. */
        fun calibrationKey(profileId: String, sourceIdentity: String): String =
            digest("explicit-proximity-v2|$profileId|$sourceIdentity")

        private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }

        fun profileWavePattern(profile: ProfileProximityCalibration?): ProximityCalibrationEngine.WavePattern =
            profile?.wave?.pattern?.let { ProximityCalibrationEngine.WavePattern.valueOf(it.uppercase(Locale.ROOT)) }
                ?: ProximityCalibrationEngine.WavePattern.SINGLE

        fun fromProfile(value: ProfileProximityCalibration) = ProximityCalibrationEngine.Calibration(
            version = value.formatVersion,
            mode = ProximityCalibrationEngine.Mode.valueOf(value.mode.uppercase(Locale.ROOT)),
            clearRaw = value.clearRaw, nearRaw = value.nearRaw,
            nearEnter = value.nearEnter, clearExit = value.clearExit,
            debounceMs = value.debounceMs.toLong(), clearArmMs = value.clearArmMs.toLong(),
            minimumNearMs = value.minimumNearMs.toLong(), maximumNearMs = value.maximumNearMs.toLong(),
            cooldownMs = value.cooldownMs.toLong(),
            presenceSupported = value.presenceSupported,
            wave = value.wave?.let {
                ProximityCalibrationEngine.WaveCalibration(
                    pattern = ProximityCalibrationEngine.WavePattern.valueOf(it.pattern.uppercase(Locale.ROOT)),
                    clearRaw = it.clearRaw, nearRaw = it.nearRaw, nearEnter = it.nearEnter, clearExit = it.clearExit,
                    debounceMs = it.debounceMs.toLong(), clearArmMs = it.clearArmMs.toLong(),
                    minimumNearMs = it.minimumNearMs.toLong(), maximumNearMs = it.maximumNearMs.toLong(),
                    cooldownMs = it.cooldownMs.toLong(), maxInterWaveGapMs = it.maxInterWaveGapMs.toLong(),
                )
            },
        )

        fun encode(value: ProximityCalibrationEngine.Calibration): String = JSONObject().apply {
            put("version", value.version); put("mode", value.mode.name)
            put("clearRaw", value.clearRaw); put("nearRaw", value.nearRaw)
            put("nearEnter", value.nearEnter); put("clearExit", value.clearExit)
            put("debounceMs", value.debounceMs); put("clearArmMs", value.clearArmMs)
            put("minimumNearMs", value.minimumNearMs); put("maximumNearMs", value.maximumNearMs)
            put("cooldownMs", value.cooldownMs)
            if (value.version == 2) {
                put("presenceSupported", value.presenceSupported)
                put("wave", value.wave?.let { wave -> JSONObject().apply {
                    put("pattern", wave.pattern.name)
                    put("clearRaw", wave.clearRaw); put("nearRaw", wave.nearRaw)
                    put("nearEnter", wave.nearEnter); put("clearExit", wave.clearExit)
                    put("debounceMs", wave.debounceMs); put("clearArmMs", wave.clearArmMs)
                    put("minimumNearMs", wave.minimumNearMs); put("maximumNearMs", wave.maximumNearMs)
                    put("cooldownMs", wave.cooldownMs); put("maxInterWaveGapMs", wave.maxInterWaveGapMs)
                } } ?: JSONObject.NULL)
            }
        }.toString()

        fun decode(raw: String): ProximityCalibrationEngine.Calibration? = runCatching {
            require(raw.length <= 4096)
            val value = JSONObject(raw)
            val version = integer(value, "version").toInt()
            require(version in 1..2)
            val mode = ProximityCalibrationEngine.Mode.valueOf(value.getString("mode"))
            val wave = if (version == 2 && !value.isNull("wave")) {
                val nested = value.getJSONObject("wave")
                ProximityCalibrationEngine.WaveCalibration(
                    pattern = ProximityCalibrationEngine.WavePattern.valueOf(nested.getString("pattern")),
                    clearRaw = number(nested, "clearRaw"), nearRaw = number(nested, "nearRaw"),
                    nearEnter = number(nested, "nearEnter"), clearExit = number(nested, "clearExit"),
                    debounceMs = integer(nested, "debounceMs"), clearArmMs = integer(nested, "clearArmMs"),
                    minimumNearMs = integer(nested, "minimumNearMs"), maximumNearMs = integer(nested, "maximumNearMs"),
                    cooldownMs = integer(nested, "cooldownMs"), maxInterWaveGapMs = integer(nested, "maxInterWaveGapMs"),
                ).also {
                    require(mode != ProximityCalibrationEngine.Mode.BINARY || setOf(it.clearRaw, it.nearRaw) == setOf(0f, 1f))
                    boundedTiming(it.debounceMs, it.clearArmMs, it.minimumNearMs, it.maximumNearMs, it.cooldownMs)
                }
            } else null
            if (version == 1) require(!value.has("wave") && !value.has("presenceSupported"))
            ProximityCalibrationEngine.Calibration(
                version = version, mode = mode,
                clearRaw = number(value, "clearRaw"), nearRaw = number(value, "nearRaw"),
                nearEnter = number(value, "nearEnter"), clearExit = number(value, "clearExit"),
                debounceMs = integer(value, "debounceMs"), clearArmMs = integer(value, "clearArmMs"),
                minimumNearMs = integer(value, "minimumNearMs"), maximumNearMs = integer(value, "maximumNearMs"),
                cooldownMs = integer(value, "cooldownMs"),
                presenceSupported = if (version == 1) true else value.get("presenceSupported").let { require(it is Boolean); it },
                wave = wave,
            ).also { boundedTiming(it.debounceMs, it.clearArmMs, it.minimumNearMs, it.maximumNearMs, it.cooldownMs) }
        }.getOrNull()

        private fun number(value: JSONObject, key: String): Float {
            val raw = value.get(key)
            require(raw is Number && raw.toDouble().isFinite())
            return raw.toFloat().also { require(it.isFinite()) }
        }

        private fun integer(value: JSONObject, key: String): Long {
            val raw = value.get(key)
            require(raw is Number && raw.toDouble().isFinite() && raw.toDouble() % 1.0 == 0.0)
            return raw.toLong().also { require(it in 0..60_000) }
        }

        private fun boundedTiming(debounce: Long, clearArm: Long, minimumNear: Long, maximumNear: Long, cooldown: Long) {
            require(debounce in 0..5_000 && clearArm in 0..30_000 && minimumNear in 0..10_000)
            require(maximumNear in 0..30_000 && cooldown in 0..60_000)
        }
    }
}
