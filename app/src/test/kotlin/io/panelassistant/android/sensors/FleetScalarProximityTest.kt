package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import io.panelassistant.android.Config
import io.panelassistant.android.PresenceMode
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetScalarProximityTest {

    @Test
    fun stkI2cSessionDecodesReadyNotReadyAndRejectsMalformedOrDisallowedAddresses() {
        assertEquals(StkI2cSession.Reading.Ready(0x46, 258), StkI2cSession.parse("ADDR=0x46 READY=1 RAW=258\n"))
        assertEquals(StkI2cSession.Reading.Ready(0x47, 65535), StkI2cSession.parse("ADDR=0x47 READY=1 RAW=65535"))
        assertEquals(StkI2cSession.Reading.NotReady(0x46), StkI2cSession.parse("ADDR=0x46 READY=0\n"))
        assertEquals(StkI2cSession.Reading.Error, StkI2cSession.parse("ADDR=0x39 READY=1 RAW=100"))
        assertEquals(StkI2cSession.Reading.Error, StkI2cSession.parse("ADDR=0x46 READY=1 RAW=65536"))
        assertEquals(StkI2cSession.Reading.Error, StkI2cSession.parse("ERR\n"))
        assertEquals(StkI2cSession.Reading.Error, StkI2cSession.parse(null))

        val replies = ArrayDeque(listOf("ADDR=0x46 READY=1 RAW=420\n", "ADDR=0x46 READY=0\n", "ERR\n"))
        val reader = StkI2cProximityReader { replies.removeFirstOrNull() }
        assertEquals(StkI2cSession.Reading.Ready(0x46, 420), reader.readStatus())
        assertEquals(0x46, reader.lastAddress)
        // READY=0 stays distinct from Ready and Error so cached counts never renew freshness leases.
        assertEquals(StkI2cSession.Reading.NotReady(0x46), reader.readStatus())
        // Transport error returns Error so tier supervisor can demote.
        assertEquals(StkI2cSession.Reading.Error, reader.readStatus())
    }

    @Test
    fun tierFallbackFollowsStrictPriorityAndDemotesOnConsecutiveErrorsOrFrozenSysfs() {
        // Strict acquisition selection priority: Tier 1 (STK_RAW) -> Tier 2 (STK_I2C) -> HAL
        assertEquals(
            ProximityAcquisition.STK_RAW,
            proximityAcquisition(hasVi530x = false, proximityGpio = null, hasHal = true, hasStkRaw = true, hasStkI2c = true),
        )
        assertEquals(
            ProximityAcquisition.STK_I2C,
            proximityAcquisition(hasVi530x = false, proximityGpio = null, hasHal = true, hasStkRaw = false, hasStkI2c = true),
        )
        assertEquals(
            ProximityAcquisition.ANDROID_HAL,
            proximityAcquisition(hasVi530x = false, proximityGpio = null, hasHal = true, hasStkRaw = false, hasStkI2c = false),
        )

        // Adaptive polling cadence: 100 ms active, 250 ms idle, never < 50 ms
        assertEquals(100L, scalarProximityPollIntervalMs(displayOn = true, approachActive = false))
        assertEquals(100L, scalarProximityPollIntervalMs(displayOn = false, approachActive = true))
        assertEquals(250L, scalarProximityPollIntervalMs(displayOn = false, approachActive = false))

        // 3 consecutive read failures on Tier 1 -> SensorManager re-verify + demotion to Tier 2 -> Tier 3 -> Tier 4 -> Tier 5
        var reVerifyCount = 0
        val supervisor = ProximityTierSupervisor(
            availableTiers = setOf(
                ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
                ProximityAcquisitionTier.I2C_STK_RO,
                ProximityAcquisitionTier.TOF_VI530X,
                ProximityAcquisitionTier.ANDROID_SCALAR,
                ProximityAcquisitionTier.ANDROID_BINARY,
            ),
            verifySensorManagerRegistered = { reVerifyCount++; true },
        )
        assertEquals(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, supervisor.activeTier())
        assertFalse(supervisor.onPoll(null, 100L).demoted)
        assertFalse(supervisor.onPoll(null, 200L).demoted)
        val demote1 = supervisor.onPoll(null, 300L)
        assertTrue(demote1.demoted)
        assertTrue(demote1.reVerifiedSensorManager)
        assertEquals(ProximityAcquisitionTier.I2C_STK_RO, demote1.tier)
        assertEquals(ProximitySensorHealth.DEGRADED, demote1.health)
        assertEquals(1, reVerifyCount)

        // Frozen sysfs across deliberate wake/touch triggers SensorManager re-verify and clean demotion
        var frozenReVerify = 0
        val frozenSup = ProximityTierSupervisor(
            availableTiers = setOf(
                ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
                ProximityAcquisitionTier.I2C_STK_RO,
            ),
            verifySensorManagerRegistered = { frozenReVerify++; true },
            frozenLeaseMs = 2_000L,
        )
        assertEquals(100f, frozenSup.onPoll(100f, 0L).admittedSample)
        // Readings stopped for longer than the lease before the touch: only the time since the touch counts.
        frozenSup.onDeliberateInteraction(3_000L)
        assertFalse(frozenSup.onPoll(100f, 3_100L).demoted)
        frozenSup.onDeliberateInteraction(4_900L)
        val frozenDemote = frozenSup.onPoll(100f, 5_000L)
        assertTrue(frozenDemote.demoted)
        assertEquals(ProximityAcquisitionTier.I2C_STK_RO, frozenDemote.tier)
        assertEquals(ProximitySensorHealth.DEGRADED, frozenDemote.health)
        assertEquals(1, frozenReVerify)

        // Failed SensorManager re-registration MUST skip kernel-dependent I2C_STK_RO!
        val failedRegSup = ProximityTierSupervisor(
            availableTiers = setOf(
                ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
                ProximityAcquisitionTier.I2C_STK_RO,
                ProximityAcquisitionTier.TOF_VI530X,
                ProximityAcquisitionTier.ANDROID_BINARY,
            ),
            verifySensorManagerRegistered = { false },
        )
        failedRegSup.onPoll(null, 100L)
        failedRegSup.onPoll(null, 200L)
        val skippedI2c = failedRegSup.onPoll(null, 300L)
        assertTrue(skippedI2c.demoted)
        assertFalse(skippedI2c.reVerifiedSensorManager)
        assertEquals(ProximityAcquisitionTier.TOF_VI530X, skippedI2c.tier)

        // AOSP 8.1 SystemSensorManager returns false on duplicate registerListener without unregister first:
        // unregister-then-reregister succeeds and enters I2C_STK_RO.
        var listenerRegistered = true
        val aosp81Reverify = {
            listenerRegistered = false // unregisterListener
            listenerRegistered = true  // registerListener on freshly unregistered pair succeeds
            listenerRegistered
        }
        val aospSup = ProximityTierSupervisor(
            availableTiers = setOf(
                ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
                ProximityAcquisitionTier.I2C_STK_RO,
                ProximityAcquisitionTier.ANDROID_BINARY,
            ),
            verifySensorManagerRegistered = aosp81Reverify,
            frozenLeaseMs = 2_000L,
        )
        aospSup.onPoll(null, 100L)
        aospSup.onPoll(null, 200L)
        val enteredI2c = aospSup.onPoll(null, 300L)
        assertTrue(enteredI2c.demoted)
        assertTrue(enteredI2c.reVerifiedSensorManager)
        assertEquals(ProximityAcquisitionTier.I2C_STK_RO, enteredI2c.tier)

        // Previously live I2C stream that stalls in READY=0 demotes boundedly after frozenLeaseMs.
        assertEquals(250f, aospSup.onPoll(250f, 400L).admittedSample)
        assertFalse(aospSup.onNotReady(1_500L).demoted)
        val stalledDemote = aospSup.onNotReady(2_500L)
        assertTrue(stalledDemote.demoted)
        assertEquals(ProximityAcquisitionTier.ANDROID_BINARY, stalledDemote.tier)

        // StkRawProximityGate.reset() on demotion ensures the first I2C reading is never wakeEligible.
        val gate = StkRawProximityGate()
        gate.observe(100, 0L)
        gate.observe(101, 100L)
        assertTrue(gate.observe(102, 200L)!!.wakeEligible)
        gate.reset()
        val firstAfterDemote = gate.observe(250, 300L)!!
        assertFalse(firstAfterDemote.fresh)
        assertFalse(firstAfterDemote.wakeEligible)
    }

    @Test
    fun monotonicStrengthNormalizationMakesHigherAlwaysCloserAcrossAllScalarTiers() {
        // IR counts: higher count = closer = higher strength
        val irFar = normalizeProximityStrength(50f, ProximityAcquisitionTier.SYSFS_ST_PSENSOR)
        val irNear = normalizeProximityStrength(600f, ProximityAcquisitionTier.I2C_STK_RO)
        assertTrue(irNear > irFar)

        // VI530x ToF millimetres: lower mm = closer = higher strength, clamped at 2000 mm
        val tofNoTarget = normalizeProximityStrength(3500f, ProximityAcquisitionTier.TOF_VI530X)
        val tofFar = normalizeProximityStrength(1500f, ProximityAcquisitionTier.TOF_VI530X)
        val tofNear = normalizeProximityStrength(200f, ProximityAcquisitionTier.TOF_VI530X)
        assertEquals(0f, tofNoTarget, 0.01f)
        assertEquals(500f, tofFar, 0.01f)
        assertEquals(1800f, tofNear, 0.01f)
        assertTrue(tofNear > tofFar && tofFar > tofNoTarget)

        // Android scalar cm: lower cm = closer = higher strength
        val halFar = normalizeProximityStrength(8f, ProximityAcquisitionTier.ANDROID_SCALAR, maxRange = 10f)
        val halNear = normalizeProximityStrength(1f, ProximityAcquisitionTier.ANDROID_SCALAR, maxRange = 10f)
        assertEquals(2f, halFar, 0.01f)
        assertEquals(9f, halNear, 0.01f)
        assertTrue(halNear > halFar)
    }

    @Test
    fun preTouchSelfCalibrationConvergesAtTenCleanTouchesAndRejectsOutliers() {
        val proc = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")

        // Establish empty-room baseline around 100 with low noise (~2)
        var t = 1_000L
        repeat(20) { i ->
            proc.observe(100f + (i % 3), t)
            t += 100L
        }
        val baseline = proc.effectiveBaseline()!!
        assertEquals(100f, baseline, 2f)
        assertEquals(ScalarCalibrationSource.UNCALIBRATED_HEURISTIC, proc.calibrationSource())

        // Outlier touch (tiny delta <= 15) must be rejected and not count toward N
        t += 15_000L
        proc.observe(105f, t - 400L)
        proc.onTouchDown(t)
        assertEquals(0, proc.tick(t).touchSampleCount)

        // 9 valid touches: still below N >= 10 threshold
        repeat(9) { idx ->
            t += 15_000L
            proc.observe(100f, t - 1_500L)
            proc.observe(500f, t - 400L) // peak_delta ~ 400 in [t-1000, t-100]
            proc.observe(100f, t - 50L)
            proc.onTouchDown(t)
            assertEquals(idx + 1, proc.tick(t).touchSampleCount)
            assertEquals(ScalarCalibrationSource.UNCALIBRATED_HEURISTIC, proc.calibrationSource())
        }

        // 10th valid touch activates Tier B pre-touch auto calibration
        t += 15_000L
        proc.observe(100f, t - 1_500L)
        proc.observe(500f, t - 400L)
        proc.onTouchDown(t)
        val diag = proc.tick(t)
        assertEquals(10, diag.touchSampleCount)
        assertEquals(ScalarCalibrationSource.PRE_TOUCH_AUTO, diag.calibrationSource)
        assertEquals(400f, diag.touchPeakMedian!!, 5f)
        assertEquals(0.45f * diag.touchPeakMedian, proc.effectiveWaveTriggerDelta()!!, 1f)
        assertEquals(0.70f * diag.touchPeakMedian, proc.effectiveNearTriggerDelta()!!, 1f)
        assertTrue(diag.needsPersist)

        // Persistence round-trip preserves learned state for matching tier/address, rejects mismatched tier
        val saved = proc.toJson()
        val restored = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")
        assertTrue(restored.restore(saved))
        assertEquals(ScalarCalibrationSource.PRE_TOUCH_AUTO, restored.calibrationSource())
        assertEquals(10, restored.tick(0L).touchSampleCount)

        val wrongTier = ScalarProximityProcessor(ProximityAcquisitionTier.I2C_STK_RO, "0x46")
        assertFalse(wrongTier.restore(saved))
    }

    /** The baseline is the 15th percentile and the noise figure the spread of the quieter half, so one spike moves neither far. */
    @Test
    fun theLearnedBaselineAndNoiseComeFromTheQuietReadingsInAnyOrder() {
        val proc = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")
        var now = 1_000L
        val last = listOf(114f, 110f, 150f, 112f, 111f, 113f).map { reading -> proc.observe(reading, now).also { now += 100L } }.last()
        assertEquals(110.75f, last.baseline!!, 1e-4f)
        assertEquals(1.4826f * 0.75f, last.noiseSigma!!, 1e-4f)
    }

    @Test
    fun manualCalibrationTakesStrictTierAPrecedenceOverPreTouchAuto() {
        val proc = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")
        var t = 1_000L
        repeat(15) { proc.observe(100f, t); t += 100L }
        repeat(10) {
            t += 15_000L
            proc.observe(500f, t - 400L)
            proc.onTouchDown(t)
        }
        assertEquals(ScalarCalibrationSource.PRE_TOUCH_AUTO, proc.calibrationSource())
        assertEquals(280f, proc.effectiveNearTriggerDelta()!!, 5f)

        // Apply Tier A manual calibration: overrides baseline, near, and wave thresholds
        proc.setManualCalibration(
            ScalarProximityProcessor.ManualCalibration(baseline = 120f, nearTriggerDelta = 150f, waveTriggerDelta = 90f),
        )
        assertEquals(ScalarCalibrationSource.MANUAL, proc.calibrationSource())
        assertEquals(120f, proc.effectiveBaseline()!!, 0.01f)
        assertEquals(150f, proc.effectiveNearTriggerDelta()!!, 0.01f)
        assertEquals(90f, proc.effectiveWaveTriggerDelta()!!, 0.01f)

        // Clearing manual calibration returns to Tier B automatic calibration
        proc.setManualCalibration(null)
        assertEquals(ScalarCalibrationSource.PRE_TOUCH_AUTO, proc.calibrationSource())
        assertEquals(280f, proc.effectiveNearTriggerDelta()!!, 5f)
    }

    @Test
    fun waveVsInboundTouchDiscriminationSuppressesWaveWhenTouchLandsWithin400Ms() {
        val proc = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")
        proc.setManualCalibration(
            ScalarProximityProcessor.ManualCalibration(baseline = 100f, nearTriggerDelta = 300f, waveTriggerDelta = 150f),
        )

        // 1. Inbound touch: excursion 1000..1300 ms (300 ms), ACTION_DOWN at 1550 ms (250 ms after end <= 400 ms)
        // Must NEVER emit wave.
        proc.observe(100f, 900L)
        proc.observe(300f, 1_000L) // delta 200 >= 150 -> t_start = 1000
        proc.observe(300f, 1_200L)
        proc.observe(100f, 1_300L) // delta 0 < 112.5 -> t_end = 1300, pending emitAt = 1700
        assertFalse(proc.tick(1_500L).wave)
        proc.onTouchDown(1_550L) // within 400 ms of t_end -> suppresses pending wave!
        assertFalse(proc.tick(1_700L).wave)
        assertFalse(proc.tick(2_000L).wave)

        // 2. Clean non-touch wave: excursion 5000..5350 ms (350 ms), NO touch -> emits wave at 5750 ms
        proc.observe(100f, 4_900L)
        proc.observe(300f, 5_000L)
        proc.observe(300f, 5_200L)
        proc.observe(100f, 5_350L) // pending emitAt = 5750
        assertFalse(proc.tick(5_700L).wave)
        assertTrue(proc.tick(5_750L).wave)

        // 3. Cooldown (< 1000 ms after previous emit at 5750 ms): excursion 6000..6200 -> emitAt 6600 (< 6750) suppressed
        proc.observe(300f, 6_000L)
        proc.observe(100f, 6_200L)
        assertFalse(proc.tick(6_600L).wave)
        assertFalse(proc.tick(7_000L).wave)
    }

    @Test
    fun rollingAmbientBaselineTracksGradualRiseButFreezesDuringSustainedPresenceAndPostTouch() {
        val proc = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")
        proc.setManualCalibration(null)

        // Seed baseline at 100 across hour 0
        var t = 0L
        repeat(20) { proc.observe(100f, t); t += 10_000L }
        val initialBaseline = proc.effectiveBaseline()!!
        assertEquals(100f, initialBaseline, 1f)

        // Train 10 clean touches so nearTriggerDelta is active (~280)
        repeat(10) {
            t += 20_000L
            proc.observe(500f, t - 400L)
            proc.onTouchDown(t)
        }
        assertEquals(ScalarCalibrationSource.PRE_TOUCH_AUTO, proc.calibrationSource())

        // Wait past 10 s post-touch freeze, then simulate sustained presence (raw = 600) for 3 hours
        t += 15_000L
        val baselineBeforePresence = proc.effectiveBaseline()!!
        repeat(60) {
            val d = proc.observe(600f, t)
            assertTrue("Expected near=true during sustained presence", d.near)
            t += 180_000L // 3 minutes per step -> 3 hours total
        }
        val baselineAfterPresence = proc.effectiveBaseline()!!
        assertEquals(
            "Sustained presence must never drag baseline upward",
            baselineBeforePresence,
            baselineAfterPresence,
            0.01f,
        )

        // Leave empty and gradually drift ambient from 100 -> 148 over 30 hours (beyond 24 h bucket window)
        repeat(30) { hour ->
            val ambient = 100f + minOf(hour + 1, 24) * 2f // 102..148, well below nearTriggerDelta (~280)
            repeat(6) {
                t += 600_000L // 10 minutes per sample -> 1 hour per outer step
                val d = proc.observe(ambient, t)
                assertFalse(d.near)
            }
        }
        val baselineAfterDrift = proc.effectiveBaseline()!!
        assertTrue(
            "Gradual ambient rise must be tracked when empty (before=$baselineAfterPresence, after=$baselineAfterDrift)",
            baselineAfterDrift > baselineAfterPresence + 10f,
        )
    }

    @Test
    fun sunlightSaturationFlagsSaturatedAndSuspendsPreTouchCalibrationUntilRecovery() {
        val proc = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")
        var t = 1_000L
        repeat(10) { proc.observe(100f, t); t += 100L }
        assertEquals(ProximitySensorHealth.HEALTHY, proc.sensorHealth())

        // Continuous readings >= 65500 trigger saturation guard
        repeat(4) {
            t += 200L
            proc.observe(65_530f, t)
        }
        assertEquals(ProximitySensorHealth.SATURATED, proc.sensorHealth())

        // Touch during saturation must be ignored (not counted toward pre-touch calibration)
        proc.onTouchDown(t + 100L)
        assertEquals(0, proc.tick(t + 100L).touchSampleCount)

        // Recovery below 65500 clears saturation after consecutive normal readings
        repeat(ScalarProximityProcessor.SATURATION_RECOVERY_SAMPLES) {
            t += 200L
            proc.observe(120f, t)
        }
        assertEquals(ProximitySensorHealth.HEALTHY, proc.sensorHealth())

        // Baseline-triggered saturation (> 85% full scale) also freezes during saturation and recovers cleanly
        val highBaseProc = ScalarProximityProcessor(ProximityAcquisitionTier.SYSFS_ST_PSENSOR, "0x46")
        var tb = 1_000L
        repeat(5) { highBaseProc.observe(60_000f, tb); tb += 100L }
        assertEquals(ProximitySensorHealth.SATURATED, highBaseProc.sensorHealth())
        // While still high, baseline stays frozen and touches are ignored
        highBaseProc.onTouchDown(tb + 50L)
        assertEquals(0, highBaseProc.tick(tb + 50L).touchSampleCount)
        // Normal readings recover saturation and re-anchor rollingBaseline
        repeat(ScalarProximityProcessor.SATURATION_RECOVERY_SAMPLES) {
            tb += 200L
            highBaseProc.observe(150f, tb)
        }
        assertEquals(ProximitySensorHealth.HEALTHY, highBaseProc.sensorHealth())
        assertEquals(150f, highBaseProc.effectiveBaseline()!!, 5f)
    }

    @Test
    fun proximityCalibrationRuntimeExposesScalarDiagnosticsAndEnforcesManualPrecedence() {
        var now = 1_000L
        val modelStore = object : ProximityModelStore {
            var row: EntityCatalogStore.ProximityModelRow? = null
            override fun readProximityModel(fingerprint: String) = row?.takeIf { it.fingerprint == fingerprint }
            override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow): Boolean {
                if (row != null) return false
                row = model
                return true
            }
            override fun replaceProximityModel(
                model: EntityCatalogStore.ProximityModelRow,
                replacing: List<String>,
                now: Long,
            ) {
                row = model
            }
            override fun writeProximityBatch(
                model: EntityCatalogStore.ProximityModelRow,
                rollups: List<EntityCatalogStore.ProximityRollupRow>,
                episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                now: Long,
            ) {
                row = model
            }
            override fun clearProximityLearning(fingerprint: String) {
                if (row?.fingerprint == fingerprint) row = null
            }
            override fun close() = Unit
        }
        val touchStore = object : ProximityTouchStore {
            val map = mutableMapOf<String, String>()
            override fun read(key: String) = map[key]
            override fun write(key: String, json: String) { map[key] = json }
        }

        val runtime = ProximityCalibrationRuntime(
            sourceIdentity = StkRawProximityReader.SOURCE_IDENTITY,
            profileId = "nspanel-pro",
            profileBaseline = null,
            store = modelStore,
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            presenceMode = { PresenceMode.AUTOMATIC },
            touchStore = touchStore,
            acquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
            sensorAddress = "0x46",
            waveIsScreenWake = { false },
        )

        // Feed empty baseline + 10 touches through the real runtime caller
        repeat(10) {
            runtime.observe(100f, now, sparseReporting = false)
            now += 100L
        }
        repeat(10) {
            now += 14_600L
            runtime.observe(500f, now, sparseReporting = false)
            now += 400L
            runtime.touch(now, woke = false)
        }

        val diagJson = JSONObject(runtime.json(raw = 100f, ageSeconds = 0L))
        assertEquals("sysfs_st_psensor", diagJson.getString("acquisition_tier"))
        assertEquals("pre_touch_auto", diagJson.getString("calibration_source"))
        assertEquals(10, diagJson.getInt("touch_sample_count"))
        assertEquals("healthy", diagJson.getString("sensor_health"))
        assertFalse(diagJson.isNull("baseline"))
        assertFalse(diagJson.isNull("touch_peak_median"))
        assertFalse(diagJson.isNull("noise_sigma"))
        assertFalse(diagJson.isNull("proximity_strength"))

        // Production Decision path & PaneldService readiness/near/approach/wave authority
        assertTrue(runtime.isPresenceReady())
        assertTrue(runtime.isWaveReady())
        assertTrue(runtime.isLearnedSignal())
        now += 15_000L
        val nearDecision = runtime.observe(500f, now, sparseReporting = false)
        assertEquals(true, nearDecision.near)
        assertTrue(nearDecision.presenceApproach)
        assertTrue(runtime.isPresenceNear())
        assertTrue((nearDecision.normalizedLevel ?: 0) >= 70)
        now += 200L
        val clearDecision = runtime.observe(100f, now, sparseReporting = false)
        assertEquals(false, clearDecision.near)
        assertFalse(clearDecision.presenceApproach)
        assertFalse(runtime.isPresenceNear())
        assertEquals(0, clearDecision.normalizedLevel)

        // Production Decision path: inbound touch within 400 ms suppresses deliberateGesture
        now += 2_000L
        runtime.observe(350f, now, sparseReporting = false)
        now += 250L
        runtime.observe(100f, now, sparseReporting = false)
        assertTrue(runtime.needsTick())
        now += 200L
        runtime.touch(now, woke = false) // within 400 ms -> suppresses wave!
        now += 300L
        assertFalse(runtime.tick(now).deliberateGesture)

        // Production Decision path: clean non-touch wave emits deliberateGesture after 400 ms guard
        now += 2_000L
        runtime.observe(350f, now, sparseReporting = false)
        now += 250L
        runtime.observe(100f, now, sparseReporting = false)
        assertTrue(runtime.needsTick())
        now += 400L
        assertTrue(runtime.tick(now).deliberateGesture)

        // Tier demotion switches BOTH source state and storage identity cleanly without clobbering
        // the original sysfs calibration, and recovers from sourceUnavailable to DEGRADED on valid data.
        runtime.setAcquisitionTier(ProximityAcquisitionTier.I2C_STK_RO, ProximitySensorHealth.DEGRADED, "0x47")
        runtime.sourceUnavailable(now + 100L)
        assertEquals("unavailable", JSONObject(runtime.json(raw = Float.NaN)).getString("sensor_health"))
        now += 200L
        runtime.observe(150f, now, sparseReporting = false)
        val demotedJson = JSONObject(runtime.json(raw = 150f, ageSeconds = 0L))
        assertEquals("i2c_stk_ro", demotedJson.getString("acquisition_tier"))
        assertEquals("degraded", demotedJson.getString("sensor_health"))
        assertEquals(0, demotedJson.getInt("touch_sample_count"))

        // Demoting to ANDROID_BINARY does not mislabel binary HAL as scalar; non-binary 5 cm HAL upgrades
        // with halMaximumRange, admits 10 clean touches at cm scale (minValidDelta = 0.25 cm, not 15),
        // and drives production near, approach, and 400 ms touch-guarded wave decisions.
        val halRuntime = ProximityCalibrationRuntime(
            sourceIdentity = "android-hal-test",
            profileId = "generic",
            profileBaseline = null,
            store = modelStore,
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            presenceMode = { PresenceMode.AUTOMATIC },
            touchStore = touchStore,
            acquisitionTier = ProximityAcquisitionTier.ANDROID_BINARY,
            sensorAddress = "android-hal",
            halMaximumRange = 5f,
            waveIsScreenWake = { false },
        )
        now += 100L
        halRuntime.observe(5f, now, sparseReporting = false) // binary far (== maxRange)
        assertEquals("android_binary", JSONObject(halRuntime.json(5f, 0L)).getString("acquisition_tier"))
        now += 100L
        halRuntime.observe(4.8f, now, sparseReporting = false) // genuinely scalar cm (strength 0.2)
        assertEquals("android_scalar", JSONObject(halRuntime.json(4.8f, 0L)).getString("acquisition_tier"))
        repeat(10) {
            now += 100L
            halRuntime.observe(4.8f, now, sparseReporting = false)
        }
        repeat(10) {
            now += 14_600L
            halRuntime.observe(1.0f, now, sparseReporting = false) // hand at 1 cm -> strength 4.0, delta 3.8
            now += 400L
            halRuntime.touch(now, woke = false)
        }
        assertEquals("pre_touch_auto", JSONObject(halRuntime.json(4.8f, 0L)).getString("calibration_source"))
        assertTrue(halRuntime.isPresenceReady())
        assertTrue(halRuntime.isWaveReady())
        now += 15_000L
        val halNear = halRuntime.observe(1.0f, now, sparseReporting = false)
        assertEquals(true, halNear.near)
        assertTrue(halNear.presenceApproach)
        now += 250L
        halRuntime.observe(4.8f, now, sparseReporting = false)
        now += 400L
        assertTrue(halRuntime.tick(now).deliberateGesture)
        halRuntime.close()

        // Tier A manual wizard calibration also routes scalar wake through the 400 ms pending touch guard
        val manualModel = ProximityCalibrationEngine.Calibration(
            version = 2,
            mode = ProximityCalibrationEngine.Mode.RANGED,
            clearRaw = 100f,
            nearRaw = 400f,
            presenceSupported = true,
            wave = ProximityCalibrationEngine.WaveCalibration(clearRaw = 100f, nearRaw = 300f),
        )
        val manualRow = EntityCatalogStore.ProximityModelRow(
            ProximityCalibrationRuntime.calibrationKey("nspanel-pro", StkRawProximityReader.SOURCE_IDENTITY),
            ProximityCalibrationRuntime.STORAGE_VERSION,
            "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(manualModel),
            true,
            now,
        )
        val manualStore = object : ProximityModelStore {
            override fun readProximityModel(fingerprint: String) = manualRow.takeIf { it.fingerprint == fingerprint }
            override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow) = false
            override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) = Unit
            override fun writeProximityBatch(
                model: EntityCatalogStore.ProximityModelRow,
                rollups: List<EntityCatalogStore.ProximityRollupRow>,
                episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                now: Long,
            ) = Unit
            override fun clearProximityLearning(fingerprint: String) = Unit
            override fun close() = Unit
        }
        val manualRuntime = ProximityCalibrationRuntime(
            sourceIdentity = StkRawProximityReader.SOURCE_IDENTITY,
            profileId = "nspanel-pro",
            profileBaseline = null,
            store = manualStore,
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            presenceMode = { PresenceMode.MANUAL },
            touchStore = ProximityTouchStore.NONE,
            acquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
            sensorAddress = "0x46",
            waveIsScreenWake = { false },
        )
        now += 1_000L
        manualRuntime.observe(100f, now, sparseReporting = false)
        now += 1_000L
        manualRuntime.tick(now)
        assertTrue(manualRuntime.isWaveReady())
        // Inbound touch arriving 200 ms after release must suppress even a Tier A manual wave
        assertFalse(manualRuntime.observe(350f, now, sparseReporting = false).deliberateGesture)
        now += 250L
        assertFalse(manualRuntime.observe(100f, now, sparseReporting = false).deliberateGesture)
        now += 200L
        manualRuntime.touch(now, woke = false)
        now += 300L
        assertFalse(manualRuntime.tick(now).deliberateGesture)
        // Clean Tier A manual wave with no touch emits after 400 ms guard
        now += 2_000L
        assertFalse(manualRuntime.observe(350f, now, sparseReporting = false).deliberateGesture)
        now += 250L
        assertFalse(manualRuntime.observe(100f, now, sparseReporting = false).deliberateGesture)
        now += 400L
        assertTrue(manualRuntime.tick(now).deliberateGesture)

        // Demoting a calibrated sysfs_st_psensor source to uncalibrated i2c_stk_ro MUST reset
        // operational engine/wizard/learner/keys so fresh uncalibrated I2C readings never fire the
        // prior sysfs wave detector before touch.
        now += 2_000L
        manualRuntime.setAcquisitionTier(ProximityAcquisitionTier.I2C_STK_RO, ProximitySensorHealth.DEGRADED, "0x46")
        assertFalse(manualRuntime.isWaveReady())
        assertFalse(manualRuntime.isPresenceReady())
        assertFalse(manualRuntime.observe(100f, now, sparseReporting = false).deliberateGesture)
        now += 200L
        assertFalse(manualRuntime.observe(400f, now, sparseReporting = false).deliberateGesture)
        now += 210L
        assertFalse(manualRuntime.observe(400f, now, sparseReporting = false).deliberateGesture)
        now += 10L
        assertFalse(manualRuntime.observe(100f, now, sparseReporting = false).deliberateGesture)
        now += 200L
        manualRuntime.touch(now, woke = false)
        now += 400L
        assertFalse(manualRuntime.tick(now).deliberateGesture)
        val i2cAfterManualDemote = JSONObject(manualRuntime.json(100f, 0L))
        assertEquals("i2c_stk_ro", i2cAfterManualDemote.getString("acquisition_tier"))
        assertEquals("uncalibrated_heuristic", i2cAfterManualDemote.getString("calibration_source"))
        assertEquals(1, i2cAfterManualDemote.getInt("touch_sample_count"))
        manualRuntime.close()

        runtime.close()
        val sysfsKey = touchStore.map.keys.firstOrNull { it.startsWith("scalar:sysfs_st_psensor:") }
        assertNotNull(sysfsKey)
        // Original sysfs_st_psensor persisted calibration was preserved and NOT overwritten by i2c_stk_ro demotion.
        assertEquals(10, JSONObject(touchStore.map[sysfsKey]!!).getInt("sample_count"))
        assertNull(touchStore.map.keys.firstOrNull { it.startsWith("scalar:i2c_stk_ro:") })
    }

    @Test
    fun sensorReporterSysfsToI2cDemotionIsolatesPriorSavedWaveModel() {
        val root = scratchDirectory("reporter-sysfs-i2c-isolation").toFile()
        val valueFile = File(root, "st_psensor/psensor_value").apply { parentFile!!.mkdirs(); writeText("100\n") }
        val devicesDir = File(root, "devices")
        File(devicesDir, "2-0046-1/driver").mkdirs()
        File(devicesDir, "2-0046-1/name").writeText("ps_stk3a5x\n")

        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        val prefs = mapPreferences(mapOf("presence_mode" to "automatic"))
        val context = object : ContextWrapper(null) {
            private val resolver = object : ContentResolver(null) {}
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
            override fun getContentResolver(): ContentResolver = resolver
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
        }
        val configCtor = Config::class.java.declaredConstructors.single {
            it.parameterTypes.contentEquals(arrayOf(
                SharedPreferences::class.java, ContentResolver::class.java,
                SharedPreferences::class.java, SharedPreferences::class.java, Resources::class.java,
            ))
        }.apply { isAccessible = true }
        val config = configCtor.newInstance(prefs, context.contentResolver, prefs, prefs, null) as Config

        // Pre-populate a saved sysfs_st_psensor manual wave model under the exact fingerprint SensorReporter reads.
        val sysfsIdentity = "${StkRawProximityReader.SOURCE_IDENTITY}|build=${Build.FINGERPRINT}|display=${Build.DISPLAY}"
        val sysfsFingerprint = ProximityCalibrationRuntime.calibrationKey("nspanel-pro", sysfsIdentity)
        val savedSysfsModel = ProximityCalibrationEngine.Calibration(
            version = 2,
            mode = ProximityCalibrationEngine.Mode.RANGED,
            clearRaw = 100f,
            nearRaw = 400f,
            presenceSupported = true,
            wave = ProximityCalibrationEngine.WaveCalibration(clearRaw = 100f, nearRaw = 300f),
        )
        val storedModels = mutableMapOf(
            sysfsFingerprint to EntityCatalogStore.ProximityModelRow(
                sysfsFingerprint,
                ProximityCalibrationRuntime.STORAGE_VERSION,
                "explicit-calibration-v2",
                ProximityCalibrationRuntime.encode(savedSysfsModel),
                true,
                1_000L,
            ),
        )
        val modelStore = object : ProximityModelStore {
            override fun readProximityModel(fingerprint: String) = storedModels[fingerprint]
            override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow): Boolean {
                if (storedModels.containsKey(model.fingerprint)) return false
                storedModels[model.fingerprint] = model
                return true
            }
            override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) {
                replacing.forEach { storedModels.remove(it) }
                storedModels[model.fingerprint] = model
            }
            override fun writeProximityBatch(
                model: EntityCatalogStore.ProximityModelRow,
                rollups: List<EntityCatalogStore.ProximityRollupRow>,
                episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                now: Long,
            ) {
                storedModels[model.fingerprint] = model
            }
            override fun clearProximityLearning(fingerprint: String) {
                storedModels.remove(fingerprint)
            }
            override fun close() = Unit
        }

        // I2C stream delivers an excursion (100 -> 400 -> 100) that would fire the saved sysfs wave model if leaked.
        val i2cFrames = ArrayDeque(listOf(
            "ADDR=0x46 READY=1 RAW=100\n",
            "ADDR=0x46 READY=1 RAW=101\n",
            "ADDR=0x46 READY=1 RAW=400\n",
            "ADDR=0x46 READY=1 RAW=401\n",
            "ADDR=0x46 READY=1 RAW=100\n",
            "ADDR=0x46 READY=1 RAW=99\n",
        ))
        val i2cReads = AtomicInteger(0)
        val gestures = AtomicInteger(0)

        val reporter = SensorReporter(
            context = context,
            config = config,
            profile = fakeProfile(id = "nspanel-pro"),
            subscribeToTouches = { AutoCloseable {} },
            proximityModels = { modelStore },
            profileIds = { listOf("nspanel-pro") },
            stkRawReader = StkRawProximityReader(valueFile, devicesDir),
            stkI2cReader = StkI2cProximityReader {
                i2cReads.incrementAndGet()
                i2cFrames.removeFirstOrNull() ?: "ADDR=0x46 READY=1 RAW=100\n"
            },
            stkI2cNodePresent = { true },
            stkReadDispatcher = { delayMs, block -> Handler().postDelayed(block, delayMs) },
        )
        SystemClock.beginSensorTest()
        try {
            reporter.prepare()
            // Remove sysfs value file after startup selection so 3 reads fail and SensorReporter demotes to I2C.
            assertTrue(valueFile.delete())
            reporter.start(
                onLux = {},
                onProximity = { _, _, _ -> },
                onGesture = { gestures.incrementAndGet() },
            )
            // Drive 3 sysfs failures + 6 I2C frames + 500 ms settle deterministically on the sensor timeline.
            repeat(20) { SystemClock.advanceSensorTest(100L) }
            assertTrue("Expected I2C fallback frames after sysfs failure (got ${i2cReads.get()})", i2cReads.get() >= 6)

            val status = JSONObject(reporter.proximityJson())
            assertEquals("i2c_stk_ro", status.getString("acquisition_tier"))
            assertEquals("degraded", status.getString("sensor_health"))
            assertEquals("uncalibrated_heuristic", status.getString("calibration_source"))
            assertEquals(0, status.getInt("touch_sample_count"))
            assertFalse(reporter.proximityReady())
            assertEquals("Uncalibrated I2C must never fire the prior sysfs wave model", 0, gestures.get())
            assertNotNull("Prior sysfs saved model must remain intact", storedModels[sysfsFingerprint])
        } finally {
            reporter.stop().get()
            SystemClock.endSensorTest()
            root.deleteRecursively()
        }
    }

    @Test
    fun restoredLegacySysfsCalibrationNeverEmitsImmediateEngineGestureBeforeReleaseOrTouch() {
        var now = 1_000L
        val legacyV1 = ProximityCalibrationEngine.Calibration(
            version = 1,
            mode = ProximityCalibrationEngine.Mode.RANGED,
            clearRaw = 100f,
            nearRaw = 600f,
            presenceSupported = true,
            wave = null,
        )
        val key = ProximityCalibrationRuntime.calibrationKey("nspanel-pro", StkRawProximityReader.SOURCE_IDENTITY)
        val row = EntityCatalogStore.ProximityModelRow(
            key,
            ProximityCalibrationRuntime.LEGACY_STORAGE_VERSION,
            "explicit-calibration-v1",
            ProximityCalibrationRuntime.encode(legacyV1),
            true,
            1_000L,
        )
        val store = object : ProximityModelStore {
            override fun readProximityModel(fingerprint: String) = row.takeIf { it.fingerprint == fingerprint }
            override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow) = false
            override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) = Unit
            override fun writeProximityBatch(
                model: EntityCatalogStore.ProximityModelRow,
                rollups: List<EntityCatalogStore.ProximityRollupRow>,
                episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                now: Long,
            ) = Unit
            override fun clearProximityLearning(fingerprint: String) = Unit
            override fun close() = Unit
        }

        // 1. Restored legacy v1 sysfs calibration: excursion 2000..2260 ms followed by ACTION_DOWN at 2460 ms
        // must NEVER emit at 2250 ms (before release) or after 2460 ms (suppressed by touch within 400 ms).
        val legacyRuntime = ProximityCalibrationRuntime(
            sourceIdentity = StkRawProximityReader.SOURCE_IDENTITY,
            profileId = "nspanel-pro",
            profileBaseline = null,
            store = store,
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            presenceMode = { PresenceMode.AUTOMATIC },
            touchStore = ProximityTouchStore.NONE,
            acquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
            sensorAddress = "0x46",
            waveIsScreenWake = { false },
        )
        legacyRuntime.observe(100f, now, sparseReporting = false)
        now = 2_000L
        legacyRuntime.tick(now)
        assertTrue(legacyRuntime.isWaveReady())
        assertFalse(legacyRuntime.observe(550f, now, sparseReporting = false).deliberateGesture)
        now = 2_250L
        assertFalse("Must not emit legacy engine gesture before release at 2250 ms",
            legacyRuntime.observe(550f, now, sparseReporting = false).deliberateGesture)
        now = 2_260L
        assertFalse("Must not emit immediately on release at 2260 ms",
            legacyRuntime.observe(100f, now, sparseReporting = false).deliberateGesture)
        now = 2_460L
        legacyRuntime.touch(now, woke = false)
        now = 2_660L
        assertFalse("Must stay suppressed after ACTION_DOWN within 400 ms",
            legacyRuntime.tick(now).deliberateGesture)

        // Control: same restored legacy v1 sysfs model with NO touch emits 400 ms after release.
        now = 5_000L
        assertFalse(legacyRuntime.observe(550f, now, sparseReporting = false).deliberateGesture)
        now = 5_260L
        assertFalse(legacyRuntime.observe(100f, now, sparseReporting = false).deliberateGesture)
        now = 5_660L
        assertTrue("Clean non-touch wave emits 400 ms after release",
            legacyRuntime.tick(now).deliberateGesture)
        legacyRuntime.close()

        // 2. Uncalibrated sysfs with only a profileBaseline (wizard == null, N < 10) must NEVER leak
        // immediate engine gestures before release/touch either.
        now = 1_000L
        val profileOnlyRuntime = ProximityCalibrationRuntime(
            sourceIdentity = StkRawProximityReader.SOURCE_IDENTITY,
            profileId = "nspanel-pro",
            profileBaseline = legacyV1,
            store = object : ProximityModelStore {
                override fun readProximityModel(fingerprint: String) = null
                override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow) = false
                override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) = Unit
                override fun writeProximityBatch(
                    model: EntityCatalogStore.ProximityModelRow,
                    rollups: List<EntityCatalogStore.ProximityRollupRow>,
                    episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                    now: Long,
                ) = Unit
                override fun clearProximityLearning(fingerprint: String) = Unit
                override fun close() = Unit
            },
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            presenceMode = { PresenceMode.AUTOMATIC },
            touchStore = ProximityTouchStore.NONE,
            acquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
            sensorAddress = "0x46",
            waveIsScreenWake = { false },
        )
        profileOnlyRuntime.observe(100f, now, sparseReporting = false)
        now = 2_000L
        assertFalse(profileOnlyRuntime.observe(550f, now, sparseReporting = false).deliberateGesture)
        now = 2_250L
        assertFalse(profileOnlyRuntime.observe(550f, now, sparseReporting = false).deliberateGesture)
        now = 2_260L
        assertFalse(profileOnlyRuntime.observe(100f, now, sparseReporting = false).deliberateGesture)
        now = 2_460L
        profileOnlyRuntime.touch(now, woke = false)
        now = 2_660L
        assertFalse(profileOnlyRuntime.tick(now).deliberateGesture)
        profileOnlyRuntime.close()
    }

    @Test
    fun androidHalScalarAndSysfsWakeImmediatelyForScreenWakeAndGuardNonWakeWaveActions() {
        var now = 1_000L
        val halSource = "android-hal-scalar-source"
        val halModel = ProximityCalibrationEngine.Calibration(
            version = 2,
            mode = ProximityCalibrationEngine.Mode.RANGED,
            clearRaw = 5.0f,
            nearRaw = 1.0f,
            presenceSupported = true,
            wave = ProximityCalibrationEngine.WaveCalibration(clearRaw = 5.0f, nearRaw = 2.0f),
        )
        val halRow = EntityCatalogStore.ProximityModelRow(
            ProximityCalibrationRuntime.calibrationKey("generic", halSource),
            ProximityCalibrationRuntime.STORAGE_VERSION,
            "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(halModel),
            true,
            1_000L,
        )
        val halStore = object : ProximityModelStore {
            override fun readProximityModel(fingerprint: String) = halRow.takeIf { it.fingerprint == fingerprint }
            override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow) = false
            override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) = Unit
            override fun writeProximityBatch(
                model: EntityCatalogStore.ProximityModelRow,
                rollups: List<EntityCatalogStore.ProximityRollupRow>,
                episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                now: Long,
            ) = Unit
            override fun clearProximityLearning(fingerprint: String) = Unit
            override fun close() = Unit
        }

        // 1. Android HAL scalar with a non-wake wave action: MUST enforce the 400 ms post-release touch guard
        //    even when a saved HAL model is present (never fire at 2250 ms before release or on tap).
        var isScreenWake = false
        fun openHal() = ProximityCalibrationRuntime(
            sourceIdentity = halSource,
            profileId = "generic",
            profileBaseline = null,
            store = halStore,
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            presenceMode = { PresenceMode.MANUAL },
            touchStore = ProximityTouchStore.NONE,
            acquisitionTier = ProximityAcquisitionTier.ANDROID_BINARY,
            sensorAddress = "android-hal",
            halMaximumRange = 5.0f,
            waveIsScreenWake = { isScreenWake },
        )
        // On a dark panel the first reading can be a hand already in front of the saved sensor.
        val startup = openHal()
        try {
            assertFalse(startup.observe(1.5f, now, false, live = false, calibrationLive = true).deliberateGesture)
            now = 1_260L
            assertFalse(startup.observe(4.8f, now, false).deliberateGesture)
            now = 1_660L
            val withdrawn = startup.tick(now)
            assertTrue("ready for the next wave after clear", startup.isWaveReady())
            assertFalse("withdrawal alone must not open a page", withdrawn.deliberateGesture)
            now = 4_000L
            assertFalse(startup.observe(1.5f, now, false).deliberateGesture)
            now = 4_260L
            assertFalse(startup.observe(4.8f, now, false).deliberateGesture)
            now = 4_660L
            assertTrue("a fresh wave still opens the page", startup.tick(now).deliberateGesture)
        } finally {
            startup.close()
        }
        now = 1_000L
        val halRuntime = openHal()
        halRuntime.observe(4.8f, now, sparseReporting = false) // upgrades to ANDROID_SCALAR
        assertEquals("android_scalar", JSONObject(halRuntime.json(4.8f, 0L)).getString("acquisition_tier"))
        now = 2_000L
        halRuntime.tick(now)
        assertTrue(halRuntime.isWaveReady())
        assertFalse(halRuntime.observe(1.5f, now, sparseReporting = false).deliberateGesture)
        now = 2_250L
        assertFalse("Non-wake Android HAL scalar wave must not fire before release",
            halRuntime.observe(1.5f, now, sparseReporting = false).deliberateGesture)
        now = 2_260L
        assertFalse(halRuntime.observe(4.8f, now, sparseReporting = false).deliberateGesture)
        now = 2_460L
        halRuntime.touch(now, woke = false)
        now = 2_660L
        assertFalse("Non-wake Android HAL scalar wave must be suppressed by touch within 400 ms",
            halRuntime.tick(now).deliberateGesture)

        // Control: clean non-touch wave on Android HAL scalar emits 400 ms after release.
        now = 5_000L
        assertFalse(halRuntime.observe(1.5f, now, sparseReporting = false).deliberateGesture)
        now = 5_260L
        assertFalse(halRuntime.observe(4.8f, now, sparseReporting = false).deliberateGesture)
        now = 5_660L
        assertTrue("Clean non-wake Android HAL scalar wave emits 400 ms after release",
            halRuntime.tick(now).deliberateGesture)

        // 2. Screen wake mode (wave action == WAKE): wakes IMMEDIATELY on inbound hand approach
        //    so the user sees the button they are reaching to press.
        isScreenWake = true
        now = 8_000L
        assertTrue("Screen-wake Android HAL scalar must wake immediately on inbound hand approach",
            halRuntime.observe(1.5f, now, sparseReporting = false).deliberateGesture)
        halRuntime.close()

        // Same immediate screen-wake check on SYSFS_ST_PSENSOR.
        now = 1_000L
        val sysfsModel = ProximityCalibrationEngine.Calibration(
            version = 2,
            mode = ProximityCalibrationEngine.Mode.RANGED,
            clearRaw = 100f,
            nearRaw = 400f,
            presenceSupported = true,
            wave = ProximityCalibrationEngine.WaveCalibration(clearRaw = 100f, nearRaw = 300f),
        )
        val sysfsRow = EntityCatalogStore.ProximityModelRow(
            ProximityCalibrationRuntime.calibrationKey("nspanel-pro", StkRawProximityReader.SOURCE_IDENTITY),
            ProximityCalibrationRuntime.STORAGE_VERSION,
            "explicit-calibration-v2",
            ProximityCalibrationRuntime.encode(sysfsModel),
            true,
            1_000L,
        )
        val sysfsStore = object : ProximityModelStore {
            override fun readProximityModel(fingerprint: String) = sysfsRow.takeIf { it.fingerprint == fingerprint }
            override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow) = false
            override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) = Unit
            override fun writeProximityBatch(
                model: EntityCatalogStore.ProximityModelRow,
                rollups: List<EntityCatalogStore.ProximityRollupRow>,
                episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                now: Long,
            ) = Unit
            override fun clearProximityLearning(fingerprint: String) = Unit
            override fun close() = Unit
        }
        val sysfsWakeRuntime = ProximityCalibrationRuntime(
            sourceIdentity = StkRawProximityReader.SOURCE_IDENTITY,
            profileId = "nspanel-pro",
            profileBaseline = null,
            store = sysfsStore,
            elapsed = { now },
            wall = { now },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            presenceMode = { PresenceMode.MANUAL },
            touchStore = ProximityTouchStore.NONE,
            acquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
            sensorAddress = "0x46",
            waveIsScreenWake = { true },
        )
        sysfsWakeRuntime.observe(100f, now, sparseReporting = false)
        now = 2_000L
        assertTrue("Screen-wake sysfs scalar must wake immediately on inbound hand approach",
            sysfsWakeRuntime.observe(350f, now, sparseReporting = false).deliberateGesture)
        sysfsWakeRuntime.close()
    }

    @Test
    fun sensorReporterRecoversHalListenerAfterFailedReRegistrationOnDemotion() {
        val root = scratchDirectory("reporter-hal-fallback-recovery").toFile()
        val valueFile = File(root, "st_psensor/psensor_value").apply { parentFile!!.mkdirs(); writeText("100\n") }
        val devicesDir = File(root, "devices")
        File(devicesDir, "2-0046-1/driver").mkdirs()
        File(devicesDir, "2-0046-1/name").writeText("ps_stk3a5x\n")

        val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
        val prefs = mapPreferences(mapOf("presence_mode" to "automatic"))
        val context = object : ContextWrapper(null) {
            private val resolver = object : ContentResolver(null) {}
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
            override fun getContentResolver(): ContentResolver = resolver
            override fun getFilesDir(): File = root
            override fun getNoBackupFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
        }
        val configCtor = Config::class.java.declaredConstructors.single {
            it.parameterTypes.contentEquals(arrayOf(
                SharedPreferences::class.java, ContentResolver::class.java,
                SharedPreferences::class.java, SharedPreferences::class.java, Resources::class.java,
            ))
        }.apply { isAccessible = true }
        val config = configCtor.newInstance(prefs, context.contentResolver, prefs, prefs, null) as Config

        val reporter = SensorReporter(
            context = context,
            config = config,
            profile = fakeProfile(id = "nspanel-pro"),
            subscribeToTouches = { AutoCloseable {} },
            proximityModels = {
                object : ProximityModelStore {
                    override fun readProximityModel(fingerprint: String) = null
                    override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow) = false
                    override fun replaceProximityModel(model: EntityCatalogStore.ProximityModelRow, replacing: List<String>, now: Long) = Unit
                    override fun writeProximityBatch(
                        model: EntityCatalogStore.ProximityModelRow,
                        rollups: List<EntityCatalogStore.ProximityRollupRow>,
                        episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
                        now: Long,
                    ) = Unit
                    override fun clearProximityLearning(fingerprint: String) = Unit
                    override fun close() = Unit
                }
            },
            profileIds = { listOf("nspanel-pro") },
            stkRawReader = StkRawProximityReader(valueFile, devicesDir),
            stkI2cReader = StkI2cProximityReader { null },
            stkI2cNodePresent = { true },
            stkReadDispatcher = { delayMs, block -> Handler().postDelayed(block, delayMs) },
        )
        SystemClock.beginSensorTest()
        try {
            reporter.prepare()
            reporter.start(
                onLux = {},
                onProximity = { _, _, _ -> },
                onGesture = {},
            )
            val initialRegs = sensors.successfulRegistrations
            // Simulate sysfs failure AND transient SensorManager re-registration failure on demotion:
            // supervisor must skip I2C_STK_RO, demote to ANDROID_BINARY, and SensorReporter must retry
            // HAL registration rather than staying permanently silent once the poller stops.
            assertTrue(valueFile.delete())
            sensors.acceptsRegistration = false
            repeat(5) { SystemClock.advanceSensorTest(100L) }
            assertEquals("android_binary", JSONObject(reporter.proximityJson()).getString("acquisition_tier"))
            assertEquals("unavailable", JSONObject(reporter.proximityJson()).getString("sensor_health"))

            // SensorManager recovers: bounded retry re-registers the HAL listener and delivers samples.
            sensors.acceptsRegistration = true
            SystemClock.advanceSensorTest(5_100L)
            assertTrue("Expected HAL listener re-registration on retry", sensors.successfulRegistrations > initialRegs)
            sensors.emit(5f)
            sensors.emit(0f)
            val recovered = JSONObject(reporter.proximityJson())
            assertEquals("degraded", recovered.getString("sensor_health"))
            assertEquals(0.0, recovered.getDouble("raw"), 0.01)
        } finally {
            reporter.stop().get()
            SystemClock.endSensorTest()
            root.deleteRecursively()
        }
    }

    private fun mapPreferences(initial: Map<String, String>): SharedPreferences {
        val values = initial.toMutableMap<String, Any>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                    val key = args!![0] as String
                    args[1]?.let { values[key] = it } ?: values.remove(key)
                    proxy
                }
                "remove" -> { values.remove(args!![0] as String); proxy }
                "clear" -> { values.clear(); proxy }
                "commit" -> true
                else -> null
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAll" -> values.toMap()
                "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" -> values[args!![0]] ?: args[1]
                "contains" -> values.containsKey(args!![0])
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
    }

    @Test
    fun declaredRadarGpioKeepsPresenceBesideAnEventlessHalAndAnI2cBus() {
        // Smatek S9E: the optical proximity nodes are disabled in DTS, a registered but
        // eventless TYPE_PROXIMITY stub remains, and presence comes from the gpio18 radar. The generic control
        // proves the same rig does reach the STK I2C tier when no presence GPIO is declared.
        fun gpioThreads() = Thread.getAllStackTraces().keys.count { it.name == "proximity-gpio" && it.isAlive }
        var gpioStarted = 0
        fun i2cActivity(profile: io.panelassistant.android.device.DeviceProfile?): Pair<Int, Int> {
            val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
            val i2cReads = AtomicInteger(0)
            SystemClock.beginSensorTest()
            val reporter = proximityReporter(
                sensors,
                profile,
                calibrated = false,
                stkI2cNodePresent = { true },
                stkI2cReader = StkI2cProximityReader {
                    i2cReads.incrementAndGet()
                    "ADDR=0x46 READY=1 RAW=100\n"
                },
                stkReadDispatcher = { delayMs, block -> Handler().postDelayed(block, delayMs) },
            )
            try {
                val threadsBefore = gpioThreads()
                reporter.start(onLux = {}, onProximity = { _, _, _ -> })
                gpioStarted = gpioThreads() - threadsBefore
                repeat(20) { SystemClock.advanceSensorTest(100L) }
                return i2cReads.get() to sensors.successfulRegistrations
            } finally {
                reporter.stop().get()
                SystemClock.endSensorTest()
            }
        }

        val s9e = io.panelassistant.android.device.profile.BundledProfileFixtures.bundledById.getValue("s9e").profile()
        assertEquals(18, s9e.proximityGpio)
        assertEquals("S9E must never poll STK I2C or register the HAL stub", 0 to 0, i2cActivity(s9e))
        assertEquals("S9E must start the gpio18 radar client", 1, gpioStarted)

        val (controlReads, controlRegistrations) = i2cActivity(null)
        assertTrue("Generic control must reach STK I2C (got $controlReads reads)", controlReads > 0)
        assertEquals(1, controlRegistrations)
        assertEquals(0, gpioStarted)
    }
}
