package io.panelassistant.android.sensors

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified 5-tier scalar proximity acquisition tiers, in strict probe priority order.
 * Keeping Android SensorManager TYPE_PROXIMITY registered is mandatory on Tiers 1 and 2 so the
 * kernel driver owns chip initialisation, IR LED drive current, and hardware polling.
 */
internal enum class ProximityAcquisitionTier(val wire: String, val isScalar: Boolean, val fullScale: Float) {
    SYSFS_ST_PSENSOR("sysfs_st_psensor", isScalar = true, fullScale = 65_535f),
    I2C_STK_RO("i2c_stk_ro", isScalar = true, fullScale = 65_535f),
    TOF_VI530X("tof_vi530x", isScalar = true, fullScale = 2_000f),
    ANDROID_SCALAR("android_scalar", isScalar = true, fullScale = 0f),
    ANDROID_BINARY("android_binary", isScalar = false, fullScale = 1f);

    fun requiresKernelSensorManager(): Boolean = this == SYSFS_ST_PSENSOR || this == I2C_STK_RO
}

internal enum class ProximitySensorHealth(val wire: String) {
    HEALTHY("healthy"),
    DEGRADED("degraded"),
    SATURATED("saturated"),
    UNAVAILABLE("unavailable"),
}

internal enum class ScalarCalibrationSource(val wire: String) {
    MANUAL("manual"),
    PRE_TOUCH_AUTO("pre_touch_auto"),
    UNCALIBRATED_HEURISTIC("uncalibrated_heuristic"),
}

/**
 * Unified monotonic signal transform: higher strength ALWAYS means closer.
 * - IR reflection counts (STK3a5x / STK3x3x): s = raw
 * - Distance sensors (VI530x mm, scalar Android cm): s = max(0, maxRange - clamp(distance, 0, maxRange))
 */
internal fun normalizeProximityStrength(
    raw: Float,
    tier: ProximityAcquisitionTier,
    maxRange: Float = tier.fullScale,
    distanceDecreasesWhenCloser: Boolean = tier == ProximityAcquisitionTier.TOF_VI530X || tier == ProximityAcquisitionTier.ANDROID_SCALAR,
): Float {
    if (!raw.isFinite()) return Float.NaN
    return when (tier) {
        ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
        ProximityAcquisitionTier.I2C_STK_RO -> raw.coerceIn(0f, 65_535f)
        ProximityAcquisitionTier.TOF_VI530X -> {
            val range = if (maxRange > 0f && maxRange.isFinite()) maxRange else DEFAULT_TOF_MAX_RANGE_MM
            max(0f, range - raw.coerceIn(0f, range))
        }
        ProximityAcquisitionTier.ANDROID_SCALAR -> {
            if (distanceDecreasesWhenCloser && maxRange > 0f && maxRange.isFinite()) {
                max(0f, maxRange - raw.coerceIn(0f, maxRange))
            } else {
                raw
            }
        }
        ProximityAcquisitionTier.ANDROID_BINARY -> raw
    }
}

internal const val DEFAULT_TOF_MAX_RANGE_MM = 2_000f

internal fun defaultMinValidDelta(tier: ProximityAcquisitionTier, maxRange: Float): Float = when (tier) {
    ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
    ProximityAcquisitionTier.I2C_STK_RO -> ScalarProximityProcessor.DEFAULT_MIN_VALID_DELTA
    ProximityAcquisitionTier.TOF_VI530X -> 25f
    ProximityAcquisitionTier.ANDROID_SCALAR -> if (maxRange > 0f && maxRange.isFinite()) {
        (maxRange * 0.05f).coerceIn(0.1f, ScalarProximityProcessor.DEFAULT_MIN_VALID_DELTA)
    } else 0.25f
    ProximityAcquisitionTier.ANDROID_BINARY -> 0.5f
}

/**
 * Adaptive polling cadence for Tiers 1 and 2:
 * - 100 ms while display is on or an approach is active
 * - 250..500 ms (default 250 ms) when display is off/idle
 * - Never faster than 50 ms to avoid starving the kernel I2C poller.
 */
internal fun scalarProximityPollIntervalMs(displayOn: Boolean, approachActive: Boolean): Long {
    val target = if (displayOn || approachActive) 100L else 250L
    return target.coerceAtLeast(50L)
}

/**
 * Manages 5-tier acquisition probing, frozen-sysfs detection, SensorManager re-verification, and
 * clean tier demotion. Pure and clock-free so callers and tests drive it deterministically.
 */
internal class ProximityTierSupervisor(
    availableTiers: Set<ProximityAcquisitionTier>,
    private val verifySensorManagerRegistered: () -> Boolean = { true },
    private val startupVerifyMs: Long = 500L,
    private val maxConsecutiveReadErrors: Int = 3,
    private val frozenLeaseMs: Long = 2_000L,
) {
    data class PollOutcome(
        val tier: ProximityAcquisitionTier,
        val health: ProximitySensorHealth,
        val demoted: Boolean,
        val reVerifiedSensorManager: Boolean,
        val admittedSample: Float?,
    )

    private val orderedTiers = ProximityAcquisitionTier.entries.filter { it in availableTiers }
    private var tierIndex = 0
    private var tierStartedAt: Long? = null
    private var lastValue: Float? = null
    private var lastChangedAt: Long? = null
    private var lastReadyAt: Long? = null
    private var consecutiveErrors = 0
    private var verifiedLive = false
    private var valueAtInteraction: Float? = null
    private var demotionCount = 0
    private var health = if (orderedTiers.isEmpty()) ProximitySensorHealth.UNAVAILABLE else ProximitySensorHealth.HEALTHY

    fun activeTier(): ProximityAcquisitionTier =
        orderedTiers.getOrElse(tierIndex) { ProximityAcquisitionTier.ANDROID_BINARY }

    fun health(): ProximitySensorHealth = health

    fun demotions(): Int = demotionCount

    /** Record a deliberate wake or screen touch; a sysfs tier that stays frozen across it is suspect. */
    fun onDeliberateInteraction() {
        valueAtInteraction = lastValue
    }

    /**
     * Record a READY=0 (PSDR clear) observation on Tier 2 I2C: the chip responded on the bus so it
     * is not an I/O error, but no fresh sample arrived, so freshness lease is NOT renewed. Demotes
     * boundedly if startup verification expires OR if a previously live stream stalls past [frozenLeaseMs].
     */
    fun onNotReady(now: Long): PollOutcome {
        val current = activeTier()
        if (tierStartedAt == null) tierStartedAt = now
        val startupExpired = !verifiedLive && (now - (tierStartedAt ?: now) >= startupVerifyMs)
        val liveStalled = verifiedLive && lastReadyAt?.let { now - it >= frozenLeaseMs } == true
        if (startupExpired || liveStalled) return handleUnhealthy(now)
        return PollOutcome(current, health, demoted = false, reVerifiedSensorManager = false, admittedSample = null)
    }

    /**
     * Record one poll result for the current tier. Returns null [admittedSample] on error/demotion.
     * For Tier 1 (`SYSFS_ST_PSENSOR`), 3 consecutive read failures, startup timeout (>500 ms without
     * valid reading), or a frozen value across a deliberate wake/touch triggers SensorManager
     * re-verification and, if still unhealthy, clean demotion to the next eligible tier.
     */
    fun onPoll(raw: Float?, now: Long): PollOutcome {
        val current = activeTier()
        if (tierStartedAt == null) tierStartedAt = now

        if (raw == null || !raw.isFinite()) {
            consecutiveErrors++
            val startupExpired = !verifiedLive && (now - (tierStartedAt ?: now) >= startupVerifyMs)
            if (consecutiveErrors >= maxConsecutiveReadErrors || startupExpired) {
                return handleUnhealthy(now)
            }
            health = ProximitySensorHealth.DEGRADED
            return PollOutcome(current, health, demoted = false, reVerifiedSensorManager = false, admittedSample = null)
        }

        consecutiveErrors = 0
        lastReadyAt = now
        val changed = lastValue != null && lastValue != raw
        if (lastValue == null) {
            lastValue = raw
            lastChangedAt = now
            verifiedLive = true
        } else if (changed) {
            lastValue = raw
            lastChangedAt = now
            verifiedLive = true
            valueAtInteraction = null
        } else if (current == ProximityAcquisitionTier.SYSFS_ST_PSENSOR) {
            val interactionFrozen = valueAtInteraction != null && valueAtInteraction == raw
            val leaseExpired = lastChangedAt?.let { now - it >= frozenLeaseMs } == true
            if (interactionFrozen && leaseExpired) {
                return handleUnhealthy(now)
            }
        }

        health = if (demotionCount > 0) ProximitySensorHealth.DEGRADED else ProximitySensorHealth.HEALTHY
        return PollOutcome(current, health, demoted = false, reVerifiedSensorManager = false, admittedSample = raw)
    }

    private fun handleUnhealthy(now: Long): PollOutcome {
        val reVerified = verifySensorManagerRegistered()
        var nextIdx = tierIndex + 1
        // Never enter a kernel-SensorManager-dependent tier (I2C_STK_RO / SYSFS_ST_PSENSOR)
        // when SensorManager re-registration failed.
        while (nextIdx < orderedTiers.size && !reVerified && orderedTiers[nextIdx].requiresKernelSensorManager()) {
            nextIdx++
        }
        if (nextIdx < orderedTiers.size) {
            tierIndex = nextIdx
            demotionCount++
            tierStartedAt = now
            lastValue = null
            lastChangedAt = null
            lastReadyAt = null
            consecutiveErrors = 0
            verifiedLive = false
            valueAtInteraction = null
            health = ProximitySensorHealth.DEGRADED
            return PollOutcome(activeTier(), health, demoted = true, reVerifiedSensorManager = reVerified, admittedSample = null)
        }
        health = ProximitySensorHealth.UNAVAILABLE
        return PollOutcome(activeTier(), health, demoted = false, reVerifiedSensorManager = reVerified, admittedSample = null)
    }
}

/**
 * Pure, clock-free unified scalar proximity processor scoped to ONE immutable `(tier, sensorAddress)`
 * identity (demotion constructs a fresh processor with its own storage key so state never crosses
 * sensor identities):
 * - Fixed-capacity 2.0 s sample ring buffer
 * - Rolling ambient baseline (hourly P15 buckets across 24 h, slow-blended over 7 d) + MAD noise_sigma,
 *   frozen whenever near, within 10 s of a touch, or saturated
 * - Sunlight / IR saturation guard (baseline > 85% full scale or continuous s >= 65500) with clean
 *   recovery once normal counts return
 * - Tier A manual calibration (highest precedence, overrides automatic until cleared)
 * - Tier B pre-touch self-calibration from [t_touch - 1000 ms, t_touch - 100 ms] (N >= 10 clean touches)
 * - Wave vs. inbound-touch discrimination (150..1500 ms excursion, suppressed if ACTION_DOWN lands
 *   in [t_start - 200 ms, t_end + 400 ms], 1000 ms cooldown)
 */
internal class ScalarProximityProcessor(
    val tier: ProximityAcquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
    val sensorAddress: String = "default",
    private val maxRange: Float = tier.fullScale,
    private val minValidDelta: Float = defaultMinValidDelta(tier, maxRange),
) {
    data class Sample(val monotonicMs: Long, val rawValue: Float, val strength: Float)

    data class ManualCalibration(
        val baseline: Float,
        val nearTriggerDelta: Float,
        val waveTriggerDelta: Float? = null,
        /** Where setup saw a wave end; one below the usual share of the trigger might never be reached. */
        val waveReleaseDelta: Float? = null,
        /** The anchors are raw counts, so readings are compared as raw counts too. */
        val counts: Boolean = false,
    ) {
        init {
            require(baseline.isFinite() && nearTriggerDelta.isFinite() && nearTriggerDelta > 0f)
            require(waveTriggerDelta == null || (waveTriggerDelta.isFinite() && waveTriggerDelta > 0f))
        }
    }

    data class Diagnostics(
        val acquisitionTier: ProximityAcquisitionTier,
        val calibrationSource: ScalarCalibrationSource,
        val baseline: Float?,
        val touchPeakMedian: Float?,
        val touchSampleCount: Int,
        val noiseSigma: Float?,
        val sensorHealth: ProximitySensorHealth,
        val strengthPct: Int?,
        val near: Boolean,
        val wave: Boolean,
        val approachWave: Boolean,
        val needsPersist: Boolean,
    )

    private data class HourBucket(val hourIndex: Long, val p15: Float, val madSigma: Float)

    private data class PendingWave(val tStart: Long, val tEnd: Long, val emitAt: Long)

    // 2.0 s fixed-capacity sample ring buffer
    private val ring = ArrayDeque<Sample>(RING_CAPACITY)

    // Rolling ambient baseline state
    private var currentHourIndex: Long = -1L
    private val currentBucketSamples = ArrayList<Float>(128)
    private val hourlyBuckets = ArrayDeque<HourBucket>(24)
    private var slowBlendedBaseline: Float? = null
    private var rollingBaseline: Float? = null
    private var noiseSigma: Float = 0f

    // Tier A manual override
    private var manualCalibration: ManualCalibration? = null

    // Tier B pre-touch rolling window (last 50 valid touches)
    private val touchPeaks = ArrayDeque<Float>(MAX_TOUCH_PEAKS)
    private var touchPeakMedian: Float? = null
    private var lastTouchMs: Long = Long.MIN_VALUE
    private var excludedTouchUntilMs: Long = Long.MIN_VALUE
    private var calibrationSuspended: Boolean = false

    // Persistence debounce state
    private var lastPersistMs: Long = Long.MIN_VALUE
    private var lastPersistedMedian: Float? = null
    private var persistDirty: Boolean = false

    // Presence / wave state
    private var nearState: Boolean = false
    private var waveExcursionStartMs: Long? = null
    private var waveExcursionContaminated: Boolean = false
    private var pendingWave: PendingWave? = null
    private var lastWaveEmitMs: Long = Long.MIN_VALUE
    private var lastApproachWaveEmitMs: Long = Long.MIN_VALUE

    // Saturation guard state
    private var continuousHighCount: Int = 0
    private var continuousHighSinceMs: Long? = null
    private var saturated: Boolean = false
    private val saturationRecoverySamples = ArrayList<Float>(SATURATION_RECOVERY_SAMPLES)
    private var baseHealth: ProximitySensorHealth = ProximitySensorHealth.HEALTHY
    private var lastStrength: Float? = null

    fun setBaseHealth(health: ProximitySensorHealth) {
        baseHealth = health
    }

    fun setManualCalibration(manual: ManualCalibration?) {
        manualCalibration = manual
    }

    fun setSuspended(suspended: Boolean) {
        calibrationSuspended = suspended
    }

    fun excludeTouchesUntil(untilMs: Long) {
        excludedTouchUntilMs = maxOf(excludedTouchUntilMs, untilMs)
    }

    fun hasPendingWave(): Boolean = pendingWave != null

    fun isTouchGuarded(now: Long): Boolean =
        lastTouchMs != Long.MIN_VALUE && now >= lastTouchMs && (now - lastTouchMs) <= WAVE_POST_TOUCH_GUARD_MS

    fun effectiveBaseline(): Float? = manualCalibration?.baseline ?: rollingBaseline

    fun effectiveNearTriggerDelta(): Float? {
        manualCalibration?.let { return it.nearTriggerDelta }
        val median = touchPeakMedian
        if (touchPeaks.size >= MIN_PRE_TOUCH_SAMPLES && median != null) {
            return max(minValidDelta, 0.70f * median)
        }
        return null
    }

    fun manualReadsCounts(): Boolean = manualCalibration?.counts == true

    fun effectiveWaveTriggerDelta(): Float? {
        manualCalibration?.let { return it.waveTriggerDelta ?: (it.nearTriggerDelta * 0.65f) }
        val median = touchPeakMedian
        if (touchPeaks.size >= MIN_PRE_TOUCH_SAMPLES && median != null) {
            return max(minValidDelta, 0.45f * median)
        }
        return null
    }

    fun calibrationSource(): ScalarCalibrationSource = when {
        manualCalibration != null -> ScalarCalibrationSource.MANUAL
        touchPeaks.size >= MIN_PRE_TOUCH_SAMPLES && touchPeakMedian != null -> ScalarCalibrationSource.PRE_TOUCH_AUTO
        else -> ScalarCalibrationSource.UNCALIBRATED_HEURISTIC
    }

    fun sensorHealth(): ProximitySensorHealth = when {
        saturated -> ProximitySensorHealth.SATURATED
        else -> baseHealth
    }

    /**
     * Ingest one fresh scalar sample at [now] ms.
     */
    fun observe(raw: Float, now: Long): Diagnostics {
        if (!raw.isFinite() || now < 0L) return snapshot(now, wave = false, approachWave = false)
        val strength = normalizeProximityStrength(raw, tier, maxRange)
        // Learning below always keeps the source's own range.
        val signal = if (manualReadsCounts()) normalizeProximityStrength(raw, tier, 0f) else strength
        lastStrength = signal

        // Push into fixed-capacity 2.0 s ring buffer
        if (ring.size >= RING_CAPACITY) ring.removeFirst()
        ring.addLast(Sample(now, raw, strength))
        while (ring.isNotEmpty() && now - ring.first().monotonicMs > RING_WINDOW_MS) {
            ring.removeFirst()
        }

        // Evaluate sunlight / IR saturation guard (with recovery when normal counts return)
        updateSaturation(strength, now)

        // Update rolling ambient baseline unless frozen
        val touchFreezeActive = lastTouchMs != Long.MIN_VALUE && now >= lastTouchMs && (now - lastTouchMs) <= POST_TOUCH_FREEZE_MS
        if (!saturated && !nearState && !touchFreezeActive) {
            updateBaseline(strength, now)
        }

        val baseline = effectiveBaseline()
        var waveEmitted = false
        var approachWaveEmitted = false
        if (baseline != null && !saturated) {
            val delta = signal - baseline

            // Near (hysteretic, release = 0.75 * trigger)
            val nearTrig = effectiveNearTriggerDelta()
            if (nearTrig != null) {
                nearState = if (!nearState) delta >= nearTrig else delta >= nearTrig * HYSTERESIS_RELEASE_RATIO
            } else {
                nearState = false
            }

            // Wave excursion tracking
            val waveTrig = effectiveWaveTriggerDelta()
            if (waveTrig != null) {
                approachWaveEmitted = updateWaveExcursion(delta, waveTrig, now)
            } else {
                waveExcursionStartMs = null
                waveExcursionContaminated = false
            }
            waveEmitted = checkPendingWave(now)
        } else {
            waveExcursionStartMs = null
            waveExcursionContaminated = false
            pendingWave = null
        }

        return snapshot(now, waveEmitted, approachWaveEmitted)
    }

    /** Advance time without a new sample so a pending wave can emit once the 400 ms touch guard expires. */
    fun tick(now: Long): Diagnostics {
        val waveEmitted = if (!saturated) checkPendingWave(now) else false
        return snapshot(now, waveEmitted, approachWave = false)
    }

    /**
     * Touchscreen ACTION_DOWN at [tTouch] ms.
     * 1. Freezes ambient baseline updates for 10 s.
     * 2. Suppresses any active or pending wave whose end is within 400 ms.
     * 3. Feeds the pre-touch ring-buffer window [tTouch - 1000 ms, tTouch - 100 ms] into Tier B.
     */
    fun onTouchDown(tTouch: Long) {
        if (tTouch < 0L) return
        lastTouchMs = tTouch

        // Suppress active excursion; pending waves are checked against lastTouchMs in checkPendingWave()
        // over [t_start - 200 ms, t_end + 400 ms].
        if (waveExcursionStartMs != null) {
            waveExcursionContaminated = true
        }

        // Tier B pre-touch self-calibration
        if (calibrationSuspended || saturated || tTouch < excludedTouchUntilMs) return
        if (!tier.isScalar) return
        val baseline = rollingBaseline ?: return

        val winStart = tTouch - PRE_TOUCH_WINDOW_START_MS
        val winEnd = tTouch - PRE_TOUCH_WINDOW_END_MS
        var maxDelta = Float.NEGATIVE_INFINITY
        var found = false
        for (sample in ring) {
            if (sample.monotonicMs in winStart..winEnd) {
                if (isIrTier() && sample.strength >= SATURATION_CONTINUOUS_COUNT) return
                val d = sample.strength - baseline
                if (d > maxDelta) maxDelta = d
                found = true
            }
        }
        if (!found) return

        val outlierFloor = max(minValidDelta, 3f * noiseSigma)
        if (maxDelta <= outlierFloor) return

        val previousMedian = touchPeakMedian
        if (touchPeaks.size >= MAX_TOUCH_PEAKS) touchPeaks.removeFirst()
        touchPeaks.addLast(maxDelta)
        val newMedian = computeMedian(touchPeaks)
        touchPeakMedian = newMedian

        val medianShifted = lastPersistedMedian?.let { prev ->
            abs(newMedian - prev) / max(1f, prev) > PERSIST_MEDIAN_SHIFT_RATIO
        } ?: (touchPeaks.size == MIN_PRE_TOUCH_SAMPLES)
        val intervalElapsed = lastPersistMs == Long.MIN_VALUE || (tTouch - lastPersistMs) >= PERSIST_DEBOUNCE_MS
        if (touchPeaks.size >= MIN_PRE_TOUCH_SAMPLES && (medianShifted || (previousMedian != null && intervalElapsed))) {
            persistDirty = true
        }
    }

    fun markPersisted(now: Long) {
        lastPersistMs = now
        lastPersistedMedian = touchPeakMedian
        persistDirty = false
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("version", STATE_VERSION)
        put("tier", tier.wire)
        put("address", sensorAddress)
        rollingBaseline?.let { put("baseline", it.toDouble()) }
        touchPeakMedian?.let { put("touch_peak_median", it.toDouble()) }
        put("sample_count", touchPeaks.size)
        put("calibration_source", calibrationSource().wire)
        put("noise_sigma", noiseSigma.toDouble())
        put("touch_peaks", JSONArray().apply { touchPeaks.forEach { put(it.toDouble()) } })
    }

    fun restore(json: JSONObject): Boolean {
        if (json.optInt("version") != STATE_VERSION) return false
        if (json.optString("tier") != tier.wire || json.optString("address") != sensorAddress) return false
        if (json.has("baseline")) {
            val b = json.optDouble("baseline").toFloat()
            if (b.isFinite()) {
                rollingBaseline = b
                slowBlendedBaseline = b
            }
        }
        val sigma = json.optDouble("noise_sigma", 0.0).toFloat()
        if (sigma.isFinite() && sigma >= 0f) noiseSigma = sigma

        touchPeaks.clear()
        val arr = json.optJSONArray("touch_peaks")
        if (arr != null) {
            val limit = minOf(arr.length(), MAX_TOUCH_PEAKS)
            for (i in 0 until limit) {
                val v = arr.optDouble(i).toFloat()
                if (v.isFinite() && v > 0f) touchPeaks.addLast(v)
            }
        }
        touchPeakMedian = if (touchPeaks.isNotEmpty()) computeMedian(touchPeaks) else null
        lastPersistedMedian = touchPeakMedian
        persistDirty = false
        return true
    }

    private fun isIrTier(): Boolean =
        tier == ProximityAcquisitionTier.SYSFS_ST_PSENSOR || tier == ProximityAcquisitionTier.I2C_STK_RO

    private fun updateSaturation(strength: Float, now: Long) {
        if (!isIrTier()) {
            saturated = false
            continuousHighCount = 0
            continuousHighSinceMs = null
            saturationRecoverySamples.clear()
            return
        }
        val baselineLimit = SATURATION_BASELINE_RATIO * tier.fullScale
        if (strength >= SATURATION_CONTINUOUS_COUNT) {
            continuousHighCount++
            if (continuousHighSinceMs == null) continuousHighSinceMs = now
        } else {
            continuousHighCount = 0
            continuousHighSinceMs = null
        }

        if (saturated) {
            // Preserve the baseline freeze while readings remain saturated; recover cleanly once
            // consecutive normal readings below both thresholds confirm sunlight has cleared.
            if (strength < SATURATION_CONTINUOUS_COUNT && strength <= baselineLimit) {
                saturationRecoverySamples.add(strength)
                if (saturationRecoverySamples.size >= SATURATION_RECOVERY_SAMPLES) {
                    val recovered = computeQuantile(saturationRecoverySamples, 0.15f)
                    if ((rollingBaseline ?: 0f) > baselineLimit) {
                        currentBucketSamples.clear()
                        currentBucketSamples.addAll(saturationRecoverySamples)
                        hourlyBuckets.clear()
                        rollingBaseline = recovered
                        slowBlendedBaseline = recovered
                        noiseSigma = computeMadSigma(saturationRecoverySamples, recovered)
                    }
                    saturationRecoverySamples.clear()
                    saturated = false
                }
            } else {
                saturationRecoverySamples.clear()
            }
            return
        }

        val continuousHigh = continuousHighCount >= SATURATION_CONTINUOUS_SAMPLES ||
            (continuousHighSinceMs?.let { now - it >= SATURATION_CONTINUOUS_MS } == true)
        val baselineHigh = (rollingBaseline ?: 0f) > baselineLimit
        if (continuousHigh || baselineHigh) {
            saturated = true
            saturationRecoverySamples.clear()
        }
    }

    private fun updateBaseline(strength: Float, now: Long) {
        val hourIdx = now / HOUR_MS
        if (currentHourIndex == -1L) {
            currentHourIndex = hourIdx
        } else if (hourIdx != currentHourIndex) {
            flushCurrentBucket()
            currentHourIndex = hourIdx
        }

        if (currentBucketSamples.size >= MAX_BUCKET_SAMPLES) {
            val compacted = ArrayList<Float>(MAX_BUCKET_SAMPLES / 2 + 1)
            for (i in currentBucketSamples.indices step 2) compacted.add(currentBucketSamples[i])
            currentBucketSamples.clear()
            currentBucketSamples.addAll(compacted)
        }
        currentBucketSamples.add(strength)

        // Runs for every reading, day and night: one primitive sort serves both figures.
        val sorted = sortedCopy(currentBucketSamples)
        val currentP15 = quantile(sorted, 0.15f)
        val currentSigma = madSigma(sorted, currentP15)

        if (hourlyBuckets.isEmpty()) {
            rollingBaseline = currentP15
            noiseSigma = currentSigma
        } else {
            val allP15 = ArrayList<Float>(hourlyBuckets.size + 1)
            val allSigma = ArrayList<Float>(hourlyBuckets.size + 1)
            hourlyBuckets.forEach {
                allP15.add(it.p15)
                allSigma.add(it.madSigma)
            }
            allP15.add(currentP15)
            allSigma.add(currentSigma)
            val dailyP15 = computeQuantile(allP15, 0.15f)
            val blended = slowBlendedBaseline?.let { prev ->
                prev * (1f - SEVEN_DAY_BLEND_ALPHA) + dailyP15 * SEVEN_DAY_BLEND_ALPHA
            } ?: dailyP15
            rollingBaseline = blended
            noiseSigma = computeMedian(allSigma)
        }
    }

    private fun flushCurrentBucket() {
        if (currentBucketSamples.isEmpty()) return
        val p15 = computeQuantile(currentBucketSamples, 0.15f)
        val sigma = computeMadSigma(currentBucketSamples, p15)
        if (hourlyBuckets.size >= 24) hourlyBuckets.removeFirst()
        hourlyBuckets.addLast(HourBucket(currentHourIndex, p15, sigma))
        val dailyP15 = computeQuantile(hourlyBuckets.map { it.p15 }, 0.15f)
        slowBlendedBaseline = slowBlendedBaseline?.let { prev ->
            prev * (1f - SEVEN_DAY_BLEND_ALPHA) + dailyP15 * SEVEN_DAY_BLEND_ALPHA
        } ?: dailyP15
        currentBucketSamples.clear()
    }

    /** Returns true when a fresh inbound hand excursion just crossed [waveTrig] (immediate screen prelight). */
    private fun updateWaveExcursion(delta: Float, waveTrig: Float, now: Long): Boolean {
        val start = waveExcursionStartMs
        if (start == null) {
            if (delta >= waveTrig) {
                waveExcursionStartMs = now
                waveExcursionContaminated = lastTouchMs != Long.MIN_VALUE &&
                    lastTouchMs >= now - WAVE_PRE_TOUCH_GUARD_MS && lastTouchMs <= now
                val cooldownOk = lastApproachWaveEmitMs == Long.MIN_VALUE || (now - lastApproachWaveEmitMs) >= WAVE_COOLDOWN_MS
                if (!waveExcursionContaminated && cooldownOk) {
                    lastApproachWaveEmitMs = now
                    return true
                }
            }
        } else {
            // Setup counts a wave as over at its saved end, not only past it.
            val atSavedEnd = manualCalibration?.waveReleaseDelta?.let { delta <= it } == true
            if (atSavedEnd || delta < waveTrig * HYSTERESIS_RELEASE_RATIO) {
                val duration = now - start
                val contaminated = waveExcursionContaminated ||
                    (lastTouchMs != Long.MIN_VALUE && lastTouchMs >= start - WAVE_PRE_TOUCH_GUARD_MS && lastTouchMs <= now)
                waveExcursionStartMs = null
                waveExcursionContaminated = false
                if (!contaminated && duration in WAVE_MIN_DURATION_MS..WAVE_MAX_DURATION_MS) {
                    pendingWave = PendingWave(tStart = start, tEnd = now, emitAt = now + WAVE_POST_TOUCH_GUARD_MS)
                }
            }
        }
        return false
    }

    private fun checkPendingWave(now: Long): Boolean {
        val pending = pendingWave ?: return false
        if (lastTouchMs != Long.MIN_VALUE &&
            lastTouchMs >= pending.tStart - WAVE_PRE_TOUCH_GUARD_MS &&
            lastTouchMs <= pending.tEnd + WAVE_POST_TOUCH_GUARD_MS) {
            pendingWave = null
            return false
        }
        if (now < pending.emitAt) return false
        pendingWave = null
        if (lastWaveEmitMs != Long.MIN_VALUE && (now - lastWaveEmitMs) < WAVE_COOLDOWN_MS) return false
        lastWaveEmitMs = now
        return true
    }

    private fun snapshot(now: Long, wave: Boolean, approachWave: Boolean): Diagnostics {
        val baseline = effectiveBaseline()
        val refPeak = manualCalibration?.nearTriggerDelta
            ?: touchPeakMedian
            ?: effectiveNearTriggerDelta()
            ?: 1f
        val strengthPct = if (baseline != null && lastStrength != null) {
            (((lastStrength!! - baseline) / max(1f, refPeak)).coerceIn(0f, 1f) * 100f).roundToInt()
        } else null
        return Diagnostics(
            acquisitionTier = tier,
            calibrationSource = calibrationSource(),
            baseline = baseline,
            touchPeakMedian = touchPeakMedian,
            touchSampleCount = touchPeaks.size,
            noiseSigma = if (rollingBaseline != null) noiseSigma else null,
            sensorHealth = sensorHealth(),
            strengthPct = strengthPct,
            near = nearState,
            wave = wave,
            approachWave = approachWave,
            needsPersist = persistDirty && (lastPersistMs == Long.MIN_VALUE || (now - lastPersistMs) >= PERSIST_DEBOUNCE_MS ||
                (lastPersistedMedian == null && touchPeaks.size >= MIN_PRE_TOUCH_SAMPLES) ||
                (lastPersistedMedian != null && touchPeakMedian != null &&
                    abs(touchPeakMedian!! - lastPersistedMedian!!) / max(1f, lastPersistedMedian!!) > PERSIST_MEDIAN_SHIFT_RATIO)),
        )
    }

    companion object {
        const val STATE_VERSION = 1
        const val RING_WINDOW_MS = 2_000L
        const val RING_CAPACITY = 64
        const val PRE_TOUCH_WINDOW_START_MS = 1_000L
        const val PRE_TOUCH_WINDOW_END_MS = 100L
        const val MIN_PRE_TOUCH_SAMPLES = 10
        const val MAX_TOUCH_PEAKS = 50
        const val POST_TOUCH_FREEZE_MS = 10_000L
        const val WAVE_MIN_DURATION_MS = 150L
        const val WAVE_MAX_DURATION_MS = 1_500L
        const val WAVE_PRE_TOUCH_GUARD_MS = 200L
        const val WAVE_POST_TOUCH_GUARD_MS = 400L
        const val WAVE_COOLDOWN_MS = 1_000L
        const val HYSTERESIS_RELEASE_RATIO = 0.75f
        const val DEFAULT_MIN_VALID_DELTA = 15f
        const val SATURATION_BASELINE_RATIO = 0.85f
        const val SATURATION_CONTINUOUS_COUNT = 65_500f
        const val SATURATION_CONTINUOUS_SAMPLES = 3
        const val SATURATION_CONTINUOUS_MS = 500L
        const val SATURATION_RECOVERY_SAMPLES = 5
        const val PERSIST_DEBOUNCE_MS = 15 * 60_000L
        const val PERSIST_MEDIAN_SHIFT_RATIO = 0.10f
        private const val HOUR_MS = 3_600_000L
        private const val MAX_BUCKET_SAMPLES = 512
        private const val SEVEN_DAY_BLEND_ALPHA = 1f / 7f

        private fun sortedCopy(values: Collection<Float>): FloatArray = values.toFloatArray().apply { sort() }

        private fun quantile(sorted: FloatArray, q: Float): Float {
            if (sorted.isEmpty()) return 0f
            val idx = ((sorted.size - 1) * q).coerceIn(0f, (sorted.size - 1).toFloat())
            val lo = idx.toInt()
            val hi = minOf(lo + 1, sorted.size - 1)
            val frac = idx - lo
            return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
        }

        private fun madSigma(sorted: FloatArray, baseline: Float): Float {
            if (sorted.size < 2) return 0f
            val deviations = FloatArray(maxOf(2, (sorted.size + 1) / 2)) { abs(sorted[it] - baseline) }
            deviations.sort()
            return 1.4826f * quantile(deviations, 0.5f)
        }

        internal fun computeQuantile(values: Collection<Float>, q: Float): Float = quantile(sortedCopy(values), q)

        internal fun computeMedian(values: Collection<Float>): Float = computeQuantile(values, 0.5f)

        /** Robust MAD-based empty-room noise spread around [baseline] over the lower quiet half. */
        internal fun computeMadSigma(values: Collection<Float>, baseline: Float): Float = madSigma(sortedCopy(values), baseline)
    }
}
