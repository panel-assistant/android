package io.panelassistant.android.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Build
import android.os.SystemClock
import io.panelassistant.android.adoptHybridAfterSetup
import io.panelassistant.android.presenceMode
import io.panelassistant.android.resolveLegacyPanelPresence
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.metrics.PanelMetrics
import io.panelassistant.android.metrics.RoomClimate
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal fun formatSensorValue(value: Float): String =
    if (value == value.toLong().toFloat()) value.toLong().toString()
    else String.format(Locale.ROOT, "%.1f", value)

internal data class ProximitySourcePolicy(
    val sparseLearning: Boolean,
    val onChangeHalLiveness: Boolean,
)

internal enum class ProximityAcquisition {
    VI530X,
    GPIO,
    EX_CTL_HUMAN,
    ANDROID_KEYS,
    ANDROID_HAL,
    STK_RAW,
    STK_I2C,
    ABSENT,
}

internal fun proximityAcquisition(
    hasVi530x: Boolean,
    proximityGpio: Int?,
    hasHal: Boolean,
    hasStkRaw: Boolean = false,
    hasKeyProximity: Boolean = false,
    proximityDeclared: Boolean? = null,
    hasExCtlHuman: Boolean = false,
    hasStkI2c: Boolean = false,
): ProximityAcquisition = when {
    proximityDeclared == false -> ProximityAcquisition.ABSENT
    hasKeyProximity -> ProximityAcquisition.ANDROID_KEYS
    hasHal && hasStkRaw -> ProximityAcquisition.STK_RAW
    hasExCtlHuman -> ProximityAcquisition.EX_CTL_HUMAN
    // A declared presence GPIO outranks the STK I2C probe, which needs only a HAL entry and /dev/i2c-2:
    // the S9E has an eventless HAL stub. A declared VI530x still outranks the GPIO, as it always has.
    proximityGpio != null && !hasVi530x -> ProximityAcquisition.GPIO
    hasHal && hasStkI2c -> ProximityAcquisition.STK_I2C
    hasVi530x -> ProximityAcquisition.VI530X
    hasHal -> ProximityAcquisition.ANDROID_HAL
    else -> ProximityAcquisition.ABSENT
}

internal fun proximityAcquisitionTier(acquisition: ProximityAcquisition): ProximityAcquisitionTier = when (acquisition) {
    ProximityAcquisition.STK_RAW -> ProximityAcquisitionTier.SYSFS_ST_PSENSOR
    ProximityAcquisition.STK_I2C -> ProximityAcquisitionTier.I2C_STK_RO
    ProximityAcquisition.VI530X -> ProximityAcquisitionTier.TOF_VI530X
    ProximityAcquisition.ANDROID_HAL,
    ProximityAcquisition.GPIO,
    ProximityAcquisition.EX_CTL_HUMAN,
    ProximityAcquisition.ANDROID_KEYS,
    ProximityAcquisition.ABSENT -> ProximityAcquisitionTier.ANDROID_BINARY
}

/** HAL delivery metadata selects liveness, never sparse learning: vendor HALs
 * commonly claim on-change while emitting densely. Reporting sparsity is classified from live cadence. */
internal fun proximitySourcePolicy(
    acquisition: ProximityAcquisition,
    halReportingMode: Int?,
): ProximitySourcePolicy = ProximitySourcePolicy(
    sparseLearning = acquisition == ProximityAcquisition.GPIO ||
        acquisition == ProximityAcquisition.EX_CTL_HUMAN ||
        acquisition == ProximityAcquisition.ANDROID_KEYS,
    onChangeHalLiveness = acquisition == ProximityAcquisition.ANDROID_HAL &&
        halReportingMode == Sensor.REPORTING_MODE_ON_CHANGE,
)

internal fun proximityReportingSparse(
    sparseLearning: Boolean,
    cadenceClassified: Boolean,
    continuousCadenceConfirmed: Boolean,
): Boolean = sparseLearning || cadenceClassified && !continuousCadenceConfirmed

/** A normal on-change wave is two callbacks. Four within the three-second window is the first
 * sustained cadence that can exceed the fleet's one-report-per-second numeric budget. */
internal fun proximityCadenceWindowIsContinuous(sampleCount: Int): Boolean = sampleCount >= 4

internal data class ProximityCadenceRecovery(
    val cadenceClassified: Boolean,
    val continuousCadenceConfirmed: Boolean,
    val sampleCount: Int,
)

/** A stale dense stream must leave the healthy cadence state before HAL re-registration can run. */
internal fun proximityCadenceAfterStale(): ProximityCadenceRecovery = ProximityCadenceRecovery(
    cadenceClassified = true,
    continuousCadenceConfirmed = false,
    sampleCount = 0,
)

/** A count at the 16-bit ceiling cannot rise further, so an on-change HAL falls silent there by
 * design: a covered NSPanel 86 went 1531 -> 65535 and then reported nothing until uncovered. The
 * declared `maximumRange` (9.0 on that HAL) does not describe its counts, so it cannot be used. */
internal fun proximityReadingAtFullScale(raw: Float): Boolean = raw >= 65535f

internal fun proximityNeedsHalLivenessProbe(
    acquisition: ProximityAcquisition,
    onChangeHalLiveness: Boolean,
    cadenceClassified: Boolean,
    continuousCadenceConfirmed: Boolean,
): Boolean = acquisition == ProximityAcquisition.ANDROID_HAL && !continuousCadenceConfirmed &&
    (onChangeHalLiveness || cadenceClassified)

/**
 * Reports standard Android environmental sensors and feeds every proximity source through one
 * hardware-neutral fixed calibration. Device-native proximity values never become HA state: HA sees only a
 * calibrated binary and, when trustworthy, a fleet-normalized 0 (far) to 100 (near) level.
 */
class SensorReporter internal constructor(
    context: Context,
    private val config: Config,
    private val profile: DeviceProfile,
    /** Screen touches label proximity samples: the person is at the panel. Returns null when unavailable. */
    private val subscribeToTouches: ((() -> Unit) -> AutoCloseable?) = { callback ->
        io.panelassistant.android.control.PanelTouchObserver.shared(context).subscribeWithActivityFallback(callback)
    },
    /** Where proximity calibrations are kept. */
    private val proximityModels: (Context) -> ProximityModelStore = { SqliteProximityModelStore(EntityCatalogStore(it)) },
    /** Every profile id a calibration of this same source may have been saved under. */
    private val profileIds: () -> Collection<String> = { RuntimeProfileRegistry.bundledProfileIds(context) },
    private val stkRawReader: StkRawProximityReader = StkRawProximityReader(),
    private val exCtlHumanReader: ExCtlHumanPresenceReader = ExCtlHumanPresenceReader(),
    private val exCtlHumanExecutorFactory: (() -> ScheduledExecutorService)? = null,
    private val stkI2cReader: StkI2cProximityReader = StkI2cProximityReader(),
    private val stkI2cNodePresent: () -> Boolean = { java.io.File("/dev/i2c-2").exists() },
    private val stkReadDispatcher: ((Long, () -> Unit) -> Unit)? = null,
    private val readHelperRoomClimate: (() -> RoomClimate?)? = null,
) {
    /** True while the screen is intended off, so a touch is the tap that wakes it. Set by the service. */
    @Volatile var screenDark: () -> Boolean = { false }
    private var touchSubscription: AutoCloseable? = null
    private val appContext = context.applicationContext
    private val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val lightSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_LIGHT)
    private val lightAvailability = LightAvailabilityTracker(
        present = lightSensor != null,
        reported = config.lightSensorReported,
        // The generic fallback knows nothing about the hardware; a specific profile naming no light
        // technology declares that the panel has none (the WF1589T).
        declaredAbsent = profile.id != "generic" && profile.lightTech == null,
        onFirstReading = { config.lightSensorReported = true },
        acquireTimeoutMs = ON_CHANGE_ACQUIRE_TIMEOUT_MS,
        schedule = { delayMs, expire ->
            val handler = sensorHandler
            val task = Runnable(expire)
            if (handler == null) ActivationRetryCancellation {} else {
                handler.postDelayed(task, delayMs)
                ActivationRetryCancellation { handler.removeCallbacks(task) }
            }
        },
        onChange = { notifyLightAvailability() },
    )
    private val proximitySensor: Sensor? = if (profile.proximityDeclared == false) null else sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val hasCht8305: Boolean = profile.hasCht8305
    private val cht8305AndroidFallback: Boolean = hasCht8305 && profile.hasCht8305AndroidFallback
    private val tempSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE)
    private val humiditySensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_RELATIVE_HUMIDITY)
    private val colourSensor: Sensor? = if (profile.id == "meta-portal-10-gen2") {
        sm.getSensorList(PORTAL_COLOUR_SENSOR_TYPE).firstOrNull {
            supportsPortalColourTemperature(profile.id, it.type, it.name, it.vendor, it.stringType)
        }
    } else null
    private val colourTemperature = PortalColourTemperature(colourSensor != null)
    private val tempUse = environmentalSensorUse(hasCht8305, tempSensor != null, cht8305AndroidFallback)
    private val humidityUse = environmentalSensorUse(hasCht8305, humiditySensor != null, cht8305AndroidFallback)
    private val androidClimateFallbackEligible: Boolean =
        cht8305AndroidFallback &&
            tempUse == EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK &&
            humidityUse == EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK
    private val roomClimateMetrics: PanelMetrics? = if (hasCht8305 && readHelperRoomClimate == null) PanelMetrics() else null
    private val proximityGpio: Int? = profile.proximityGpio
    private var stkScalarPoller: StkScalarPoller? = null
    @Volatile private var activeScalarTier: ProximityAcquisitionTier = ProximityAcquisitionTier.ANDROID_BINARY
    @Volatile private var activeScalarHealth: ProximitySensorHealth = ProximitySensorHealth.HEALTHY
    @Volatile private var resolvedI2cAddress: String? = null
    private var vi530xUnavailableCount = 0
    // Never probe sysfs or I2C on proximity-absent profiles; never run blocking helper I/O on startup.
    private val stkRawPresent = profile.proximityDeclared != false && proximitySensor != null && stkRawReader.isPresent()
    private val stkI2cEligible = profile.proximityDeclared != false && proximitySensor != null && !stkRawPresent && runCatching(stkI2cNodePresent).getOrDefault(false)
    /** The route that is read. [prepare] settles it, because a panel may hold a setup made for Android's sensor. */
    @Volatile private var proximityAcquisition = if (profile.proximityDeclared == false) ProximityAcquisition.ABSENT else proximityAcquisition(
        hasVi530x = profile.hasVi530x,
        proximityGpio = proximityGpio,
        hasHal = proximitySensor != null,
        hasStkRaw = stkRawPresent,
        hasKeyProximity = profile.proximityKeys != null,
        proximityDeclared = profile.proximityDeclared,
        hasExCtlHuman = profile.hasExCtlHuman && exCtlHumanReader.isPresent(),
        hasStkI2c = stkI2cEligible,
    )
    @Volatile private var proximityPolicy = proximitySourcePolicy(
        proximityAcquisition,
        proximitySensor?.reportingMode,
    )
    @Volatile private var proximityRuntime: ProximityCalibrationRuntime? = null
    @Volatile private var learnedProximityListener: (() -> Unit)? = null
    private var lightAvailabilityListener: (() -> Unit)? = null
    @Volatile private var lastLearnedEligibility = false
    private var proximityPrepared = false

    @Volatile private var liveLux = Float.NaN
    @Volatile private var liveLuxAt = 0L
    @Volatile private var liveTemp = Float.NaN
    @Volatile private var liveTempAt = 0L
    @Volatile private var liveHumid = Float.NaN
    @Volatile private var liveHumidAt = 0L
    @Volatile private var liveProximityAt = 0L
    @Volatile private var lastRaw = Float.NaN
    @Volatile private var activeRun: SensorRunCallbacks? = null
    private var listener: SensorEventListener? = null
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var tempActivation: ActivationRegistrationLifecycle? = null
    private var humidityActivation: ActivationRegistrationLifecycle? = null
    private var roomClimateRefresh: AsyncRoomClimateSnapshot? = null
    private var roomClimateExecutor: ScheduledExecutorService? = null
    private var gpioClient: GpioProximityClient? = null
    private var exCtlHumanClient: ExCtlHumanPresenceClient? = null
    private var exCtlHumanLease: ExCtlHumanPresenceLease? = null
    private var exCtlHumanWatchdog: Runnable? = null
    private var keyProximitySubscription: AutoCloseable? = null
    private var vi530xClient: Vi530xProximityClient? = null
    private var proximitySampleCount = 0
    private var cadenceClassified = false
    private var continuousCadenceConfirmed = false
    private var cadenceCheckScheduled = false
    private var staleCheckScheduled = false
    private var onChangeProbeScheduled = false
    private var onChangeProbeAwaiting = false
    private var onChangeProbeRetainsReading = false
    private var previousFreshProximityRaw = Float.NaN
    private var proximityReadingStable = false
    private var calibrationTickScheduled = false
    private var proximityReceived = false
    private val proximityTimestampGate = ProximityTimestampGate()

    private val calibrationTick = object : Runnable {
        override fun run() {
            calibrationTickScheduled = false
            val run = activeRun ?: return
            if (!run.isOpen()) return
            val now = SystemClock.elapsedRealtime()
            if (stkScalarPoller?.expire(now) == true) deliverUnavailable(run)
            proximityRuntime?.tick(now, reportingSparse(), heldEvidence = canRetainStableHalReading())?.let { deliverProximity(it, run) }
            // The first tick after setup may take up a calibration or mode changed during it.
            updateLearnedEligibility()
            scheduleCalibrationTick()
        }
    }

    private fun scheduleCalibrationTick() {
        if (calibrationTickScheduled || proximityRuntime?.needsTick(heldEvidence = canRetainStableHalReading()) != true) return
        val handler = sensorHandler ?: return
        calibrationTickScheduled = true
        handler.postDelayed(calibrationTick, 100L)
    }

    private val cadenceCheck = Runnable {
        cadenceCheckScheduled = false
        val run = activeRun ?: return@Runnable
        if (!run.isOpen() || proximityPolicy.sparseLearning) return@Runnable
        cadenceClassified = true
        continuousCadenceConfirmed = proximityCadenceWindowIsContinuous(proximitySampleCount)
        proximitySampleCount = 0
        if (continuousCadenceConfirmed) {
            cancelOnChangeProbe()
            scheduleStaleCheck(PROXIMITY_STALE_MS + 1L)
        } else {
            scheduleOnChangeProbe(ON_CHANGE_PROBE_INTERVAL_MS)
            // A second true on-change edge was capped while this window was unresolved. Re-admitting
            // sparse reporting must flush that held numeric state even if the HAL now remains silent.
            proximityRuntime?.tick(
                SystemClock.elapsedRealtime(),
                sparseReporting = true,
                heldEvidence = canRetainStableHalReading(),
            )?.let { deliverProximity(it, run) }
        }
    }

    private val staleCheck = Runnable {
        staleCheckScheduled = false
        val run = activeRun ?: return@Runnable
        if (!run.isOpen() || !continuousCadenceConfirmed || liveProximityAt <= 0L) return@Runnable
        val now = SystemClock.elapsedRealtime()
        val remaining = PROXIMITY_STALE_MS - (now - liveProximityAt)
        if (remaining >= 0L) {
            scheduleStaleCheck(remaining + 1L)
            return@Runnable
        }
        if (!canRetainStableHalReading()) deliverUnavailable(run)
        val recovery = proximityCadenceAfterStale()
        cadenceClassified = recovery.cadenceClassified
        continuousCadenceConfirmed = recovery.continuousCadenceConfirmed
        proximitySampleCount = recovery.sampleCount
        // Dense delivery can end at a stable on-change value. Probe without discarding that clear
        // evidence; a final changed value or continuous source still fails closed on a stall.
        scheduleOnChangeProbe(1L)
    }

    private val onChangeProbeTimeout = Runnable {
        if (!onChangeProbeAwaiting) return@Runnable
        onChangeProbeAwaiting = false
        val run = activeRun ?: return@Runnable
        if (!run.isOpen()) return@Runnable
        if (!onChangeProbeRetainsReading || !canRetainStableHalReading()) deliverUnavailable(run)
        onChangeProbeRetainsReading = false
        scheduleOnChangeProbe(ON_CHANGE_PROBE_INTERVAL_MS)
    }

    private val onChangeProbe = Runnable {
        onChangeProbeScheduled = false
        val run = activeRun ?: return@Runnable
        val sensor = proximitySensor ?: return@Runnable
        val activeListener = listener ?: return@Runnable
        val handler = sensorHandler ?: return@Runnable
        if (!run.isOpen() || !needsHalLivenessProbe()) return@Runnable
        // Some on-change HALs omit the current-value event while their value is unchanged. A
        // successful registration may retain an observed stable plateau, but never proves an
        // unobserved physical change. Registration refusal still takes the source offline.
        sm.unregisterListener(activeListener, sensor)
        onChangeProbeRetainsReading = canRetainStableHalReading()
        onChangeProbeAwaiting = true
        val registered = sm.registerListener(activeListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
        if (!registered) {
            onChangeProbeAwaiting = false
            onChangeProbeRetainsReading = false
            deliverUnavailable(run)
            scheduleOnChangeProbe(ON_CHANGE_PROBE_INTERVAL_MS)
        } else {
            handler.postDelayed(onChangeProbeTimeout, ON_CHANGE_ACQUIRE_TIMEOUT_MS)
        }
    }

    init {
        if (!hasProximity()) {
            // Retirement is unconditional: a panel that lost/replaced its source must not carry old
            // threshold heuristics into a later install.
            config.consumeLegacyProximityLearningSeed()
            proximityPrepared = true
        }
    }

    /** Construct fixed calibration after any predecessor service has closed its sensor store. */
    @Synchronized
    fun prepare() {
        if (proximityPrepared) return
        proximityPrepared = true
        val kept = if (proximityAcquisition == ProximityAcquisition.STK_I2C) savedForAndroidsSensor() else null
        if (kept != null) {
            proximityAcquisition = ProximityAcquisition.ANDROID_HAL
            proximityPolicy = proximitySourcePolicy(proximityAcquisition, proximitySensor?.reportingMode)
        }
        activeScalarTier = proximityAcquisitionTier(proximityAcquisition)
        proximityRuntime = kept ?: calibrationRuntime(proximityAcquisition)
        updateLearnedEligibility()
        resolveLegacyPresence()
    }

    /**
     * 1.0.x read the chip on the I2C bus through Android's sensor. A setup or touch learning made there fits only
     * those readings, so a panel that has one goes on reading that sensor. Null when nothing was saved for it.
     */
    private fun savedForAndroidsSensor(): ProximityCalibrationRuntime? {
        val android = calibrationRuntime(ProximityAcquisition.ANDROID_HAL)
        if (android.wizardMode() != null || android.touchLearning() != null) return android
        android.close()
        return null
    }

    private fun calibrationRuntime(route: ProximityAcquisition): ProximityCalibrationRuntime {
        val isStkScalar = route == ProximityAcquisition.STK_RAW || route == ProximityAcquisition.STK_I2C
        return ProximityCalibrationRuntime(
            appContext, proximitySourceIdentity(route), profileId = profile.id, profileRevision = profile.revision,
            when {
                isStkScalar -> null
                route == ProximityAcquisition.EX_CTL_HUMAN -> ExCtlHumanPresenceReader.CALIBRATION
                else -> profile.proximityCalibration
            },
            observedSourceMode = if (isStkScalar) ProximityCalibrationEngine.Mode.RANGED else null,
            driftMargin = proximityDriftMargin(route),
            driftDeclaredRange = proximityDriftDeclaredRange(route, proximitySensor?.maximumRange),
            keepStoredInsideDriftBand = proximityKeepsStoredInsideDriftBand(route),
            presenceMode = { config.presenceMode },
            onExplicitSave = { config.adoptHybridAfterSetup() },
            store = proximityModels(appContext),
            // Without the list, nothing saved under another profile is carried; the panel still starts.
            formerProfileIds = runCatching(profileIds).getOrElse {
                Log.w(TAG, "bundled profile ids could not be listed; proximity saved under another profile is not carried", it)
                emptyList()
            },
            acquisitionTier = proximityAcquisitionTier(route),
            sensorAddress = stkI2cReader.lastAddress?.let { "0x${it.toString(16)}" } ?: proximitySourceIdentity(route),
            halMaximumRange = proximitySensor?.maximumRange ?: 0f,
            waveIsScreenWake = {
                io.panelassistant.android.gesture.PanelGestureRuntime.waveAction(config, true) ==
                    io.panelassistant.android.gesture.PanelGestures.WAKE
            },
            halProfile = profile.proximityCalibration,
            // The kernel file, the I2C bus and Android all read the one chip Android lists; a start uses the first that answers.
            sensorIdentity = when (route) {
                ProximityAcquisition.STK_RAW, ProximityAcquisition.STK_I2C -> proximitySourceIdentity(ProximityAcquisition.ANDROID_HAL)
                else -> proximitySourceIdentity(route)
            },
        )
    }

    fun hasLight() = lightSensor != null

    /** Whether the illuminance channel is described (true), settled absent (false) or not yet known
     *  (null): the single answer every advertising path reads. See [LightAvailabilityTracker.channel]. */
    fun lightChannel(): Boolean? = lightAvailability.channel()

    /** Notify the service only when the advertised light answer changes. Carries no truth: every
     *  consumer re-reads this reporter before acting, exactly as learned proximity does. */
    fun setLightAvailabilityListener(listener: (() -> Unit)?) {
        synchronized(this) { lightAvailabilityListener = listener }
        listener?.invoke()
    }
    fun hasProximity() = proximityAcquisition != ProximityAcquisition.ABSENT
    fun hasLearnedProximity() = proximityRuntime?.isLearnedSignal() == true

    private var legacyPresenceResolved = false
    private var legacyPresenceSamples = 0

    /**
     * Settles a pre-1.0 "panel sensor" auto-sleep source once the answer is known: a saved setup model says
     * its own signal mode; a ranged route is ranged; GPIO and key routes are binary; an Android HAL proves
     * ranged with one non-binary reading, or binary after enough fresh readings without one.
     */
    private fun resolveLegacyPresence() {
        val runtime = proximityRuntime ?: return
        val ranged: Boolean = runtime.wizardMode()?.let { it == ProximityCalibrationEngine.Mode.RANGED } ?: when {
            proximityAcquisition == ProximityAcquisition.ABSENT -> return
            hasRangedProximity() -> true
            proximityAcquisition != ProximityAcquisition.ANDROID_HAL -> false
            legacyPresenceSamples >= LEGACY_PRESENCE_BINARY_SAMPLES -> false
            else -> return
        }
        legacyPresenceResolved = true
        runCatching { config.resolveLegacyPanelPresence(runtime.wizardMode() != null, ranged) }
            .onFailure { Log.w(TAG, "legacy presence mode could not be settled", it) }
    }
    /** Ranged routes always report a range; an Android HAL proves it only by non-binary readings. */
    // Equality, not a `when` over the enum: like [hasProximity], this must answer on a reporter whose
    // fields a test double never initialised.
    fun hasRangedProximity(): Boolean =
        proximityAcquisition == ProximityAcquisition.VI530X ||
            proximityAcquisition == ProximityAcquisition.STK_RAW ||
            proximityAcquisition == ProximityAcquisition.STK_I2C ||
            proximityAcquisition == ProximityAcquisition.ANDROID_HAL && proximityRuntime?.observedRanged() == true

    /**
     * Whether proximity is described to Home Assistant; it outlasts [hasLearnedProximity] when a learned
     * calibration loses confidence. Null before [prepare] has loaded the calibration, when the stored
     * calibration could not be read, and after the runtime has closed, when a false would only mean "not known".
     */
    @Synchronized
    fun learnedProximityState(): Boolean? {
        if (!proximityPrepared) return null
        if (!hasProximity()) return false
        val runtime = proximityRuntime ?: return null
        return runtime.learnedSignalState()
    }
    fun hasTemperature() = environmentalSensorPublishes(tempUse)
    fun hasHumidity() = environmentalSensorPublishes(humidityUse)

    fun lightDesc(): String? = lightSensor?.let { "Float · 0–${fmtV(it.maximumRange)} lx" }

    fun proximityDesc(): String? = proximityRuntime?.summary()

    fun proximitySummary(): String = proximityRuntime?.summary() ?: "No proximity source"

    fun proximityReady(): Boolean = proximityRuntime?.isWaveReady() == true

    /** The status endpoint's `proximity` component; null when the panel has no proximity source. */
    fun proximityStatusJson(): String? = proximityRuntime?.statusJson()

    /** After a restore wrote a calibration to the store: use it now rather than at the next start. */
    fun reloadProximityCalibration() {
        if (proximityRuntime?.reloadStored() != true) return
        updateLearnedEligibility()
        activeRun?.proximity(null, null)
    }

    fun proximityPresenceReady(): Boolean = proximityRuntime?.isPresenceReady() == true

    fun proximityPresenceNear(): Boolean = proximityRuntime?.isPresenceNear() == true

    fun reportedPresence(): Boolean? = proximityRuntime?.reportedPresence()

    /** Notify the service only when [hasLearnedProximity] changes. Notifications carry no truth: every
     *  active consumer re-reads this service-owned reporter before acting. A reset made after confidence
     *  was already lost sends none; the session sees the withdrawn channels on its next pass. */
    fun setLearnedProximityListener(listener: (() -> Unit)?) {
        val current = hasLearnedProximity()
        synchronized(this) {
            learnedProximityListener = listener
            lastLearnedEligibility = current
        }
        listener?.invoke()
    }

    /** Live readings for the panel UI. Raw proximity is diagnostic-only and never leaves this API. */
    fun roomClimateSnapshot(): RoomClimate? = roomClimateRefresh?.current()

    /** Room climate for HA publication (`room_temp` / `room_humidity`): helper-first, falling back to
     *  live Android SensorManager readings only on profiles that declare verified SensorManager scaling. */
    fun roomClimate(): RoomClimate? {
        if (!hasCht8305) return null
        val helper = if (readHelperRoomClimate != null) readHelperRoomClimate.invoke() else PanelMetrics.shared.roomClimate()
        return resolveRoomClimate(
            helper = helper,
            androidFallbackAllowed = androidClimateFallbackEligible && activeRun != null,
            androidTempC = liveTemp,
            androidHumidityPct = liveHumid,
        )?.reading
    }

    fun valuesJson(roomClimate: RoomClimate? = roomClimateSnapshot()): String {
        val now = SystemClock.elapsedRealtime()
        fun age(at: Long): Long? = if (at <= 0L) null else ((now - at).coerceAtLeast(0L) / 1000L)
        val light = if (!hasLight()) "\"present\":false" else
            "\"present\":true,\"lux\":${if (liveLux.isNaN()) "null" else fmtV(liveLux)},\"age_s\":${age(liveLuxAt) ?: "null"}"
        val proximity = proximityRuntime?.json(lastRaw, age(liveProximityAt)) ?: "{\"present\":false}"
        val resolvedClimate = resolveRoomClimate(
            helper = roomClimate,
            androidFallbackAllowed = androidClimateFallbackEligible && activeRun != null,
            androidTempC = liveTemp,
            androidHumidityPct = liveHumid,
        )
        val androidFallback = resolvedClimate?.takeIf { it.source == RoomClimateSource.ANDROID }?.reading
        val temp = environmentalEndpointJson(
            tempUse, liveTemp, age(liveTempAt), roomClimate?.tempC, tempActivation?.state, androidFallback?.tempC,
        ).replace("\"value\":", "\"c\":")
        val humidity = environmentalEndpointJson(
            humidityUse, liveHumid, age(liveHumidAt), roomClimate?.humidityPct, humidityActivation?.state, androidFallback?.humidityPct,
        ).replace("\"value\":", "\"pct\":")
        return "\"light\":{$light},\"proximity\":$proximity,\"temperature\":{$temp},\"humidity\":{$humidity},\"colour_temperature\":{${colourTemperature.json(now)}}"
    }

    fun proximityJson(): String = proximityRuntime?.json(
        lastRaw,
        if (liveProximityAt <= 0L) null else
            ((SystemClock.elapsedRealtime() - liveProximityAt).coerceAtLeast(0L) / 1000L),
    ) ?: "{\"present\":false,\"learning\":\"unavailable\",\"phase\":\"unavailable\"}"

    fun proximityGestureToken(): Long = proximityRuntime?.gestureToken() ?: -1L

    fun completeProximityGesture(token: Long, accepted: Boolean) { proximityRuntime?.completeGesture(token, accepted) }

    fun proximityGeneration(): Long = proximityRuntime?.generation() ?: -1L

    fun proximityCalibrationActive(): Boolean = proximityRuntime?.active() == true

    fun startProximityCalibration(): Boolean {
        if (!hasProximity() || proximityRuntime?.start() != true) return false
        probeCalibrationSource()
        return true
    }

    private fun probeCalibrationSource() {
        sensorHandler?.post {
            // A fresh current-value probe verifies an on-change source before the local user begins.
            // Its first callback may establish clear state, but must never actuate wake.
            if (proximityAcquisition == ProximityAcquisition.ANDROID_HAL) {
                val current = listener
                val sensor = proximitySensor
                if (current != null && sensor != null) {
                    cancelOnChangeProbe()
                    onChangeProbeAwaiting = true
                    sm.unregisterListener(current, sensor)
                    if (!sm.registerListener(current, sensor, SensorManager.SENSOR_DELAY_NORMAL, sensorHandler)) {
                        activeRun?.let(::deliverUnavailable)
                    } else sensorHandler?.postDelayed(onChangeProbeTimeout, ON_CHANGE_ACQUIRE_TIMEOUT_MS)
                }
            } else if (proximityAcquisition == ProximityAcquisition.EX_CTL_HUMAN) {
                exCtlHumanClient?.requestFreshRead()
            }
            scheduleCalibrationTick()
        }
    }

    fun proximityCalibrationHeartbeat(id: String): Boolean = proximityRuntime?.heartbeat(id) == true

    fun proximityCalibrationVisible(): Boolean = proximityRuntime?.visible() == true

    fun proximityCalibrationAction(action: String): Boolean {
        val accepted = proximityRuntime?.localAction(action) == true
        if (accepted && action == "retry") probeCalibrationSource()
        sensorHandler?.post { scheduleCalibrationTick(); updateLearnedEligibility() }
        return accepted
    }

    fun cancelProximitySession(id: String? = null, message: String = ""): Boolean =
        proximityRuntime?.cancel(id, message) == true

    fun resetProximityToProfile(): Boolean {
        if (proximityRuntime?.resetToProfile() != true) return false
        updateLearnedEligibility()
        activeRun?.proximity(null, null)
        return true
    }

    @Synchronized
    fun start(
        onLux: (Int) -> Unit,
        onProximity: (Boolean?, Int?, Int) -> Unit,
        onGesture: () -> Unit = {},
        onTemperature: (Float) -> Unit = {},
        onHumidity: (Float) -> Unit = {},
        onLuxRaw: (Float) -> Unit = {},
        onPresenceApproach: () -> Unit = {},
    ) {
        if (!hasLight() && !hasProximity() && tempSensor == null && humiditySensor == null && !hasCht8305 && colourSensor == null) return
        if (activeRun != null) return
        val run = SensorRunCallbacks(onLux, onLuxRaw, onProximity, onGesture, onTemperature, onHumidity, onPresenceApproach)
        activeRun = run
        if (hasProximity() && touchSubscription == null) {
            touchSubscription = runCatching {
                subscribeToTouches {
                    val now = SystemClock.elapsedRealtime()
                    stkScalarPoller?.onDeliberateInteraction(now)
                    proximityRuntime?.touch(now, woke = screenDark())
                }
            }.getOrNull()
        }
        proximitySampleCount = 0
        proximityReceived = false
        liveTemp = Float.NaN
        liveTempAt = 0L
        liveHumid = Float.NaN
        liveHumidAt = 0L
        proximityTimestampGate.reset()
        cadenceClassified = proximityPolicy.sparseLearning
        continuousCadenceConfirmed = false
        cadenceCheckScheduled = false
        staleCheckScheduled = false
        onChangeProbeScheduled = false
        onChangeProbeAwaiting = false
        onChangeProbeRetainsReading = false
        previousFreshProximityRaw = Float.NaN
        proximityReadingStable = false

        listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

            override fun onSensorChanged(event: SensorEvent) {
                if (!run.isOpen() || activeRun !== run) return
                if (event.sensor == colourSensor) {
                    synchronized(this@SensorReporter) {
                        if (run.isOpen() && activeRun === run) {
                            colourTemperature.observe(event.values, SystemClock.elapsedRealtime())
                        }
                    }
                    return
                }
                if (event.values.isEmpty()) return
                when (event.sensor.type) {
                    Sensor.TYPE_LIGHT -> {
                        val lux = event.values[0]
                        val now = SystemClock.elapsedRealtime()
                        liveLux = lux
                        liveLuxAt = now
                        lightAvailability.reading()
                        run.light(lux, now)
                    }
                    Sensor.TYPE_PROXIMITY -> if (activeScalarTier == ProximityAcquisitionTier.ANDROID_SCALAR ||
                        activeScalarTier == ProximityAcquisitionTier.ANDROID_BINARY) {
                        handleProximity(event.values[0], run, event.timestamp)
                    }
                    Sensor.TYPE_AMBIENT_TEMPERATURE -> {
                        if (!environmentalSensorCapturesLive(tempUse)) return
                        val value = event.values[0]
                        val now = SystemClock.elapsedRealtime()
                        liveTemp = value
                        liveTempAt = now
                        if (environmentalSensorPublishes(tempUse)) run.temperature(value, now)
                    }
                    Sensor.TYPE_RELATIVE_HUMIDITY -> {
                        if (!environmentalSensorCapturesLive(humidityUse)) return
                        val value = event.values[0]
                        val now = SystemClock.elapsedRealtime()
                        liveHumid = value
                        liveHumidAt = now
                        if (environmentalSensorPublishes(humidityUse)) run.humidity(value, now)
                    }
                }
            }
        }

        val thread = HandlerThread("ha-paneld-sensors").also { it.start() }
        sensorThread = thread
        val handler = Handler(thread.looper)
        sensorHandler = handler
        if (hasCht8305) {
            val executor = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "ha-paneld-room-climate").apply { isDaemon = true }
            }
            roomClimateExecutor = executor
            roomClimateRefresh = AsyncRoomClimateSnapshot(
                read = { if (readHelperRoomClimate != null) readHelperRoomClimate.invoke() else roomClimateMetrics?.roomClimate() },
                elapsedRealtime = SystemClock::elapsedRealtime,
                schedule = { delayMs, refresh ->
                    val future = executor.schedule(refresh, delayMs, TimeUnit.MILLISECONDS)
                    RoomClimateRefreshCancellation { future.cancel(true) }
                },
            ).also { it.start() }
        }
        colourSensor?.let {
            if (!sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL, handler)) {
                Log.w(TAG, "colour temperature sensor registration refused: ${it.name} (${it.vendor})")
            }
        }
        lightSensor?.let {
            // An em3071x declared by the device tree but absent from the bus refuses activation here
            // (HAL: "Error activating sensor"). Treat that exactly as a failed proximity registration.
            val registered = sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL, handler)
            if (!registered) Log.w(TAG, "light sensor registration refused: ${it.name} (${it.vendor})")
            lightAvailability.registered(registered)
        }
        if (hasProximity() && !initializeProximitySource(run, { activeRun === run }) {
                if (proximityAcquisition == ProximityAcquisition.ANDROID_KEYS) {
                    keyProximitySubscription = io.panelassistant.android.input.AccessibilityKeyRouter.subscribeProximity(
                        checkNotNull(profile.proximityKeys),
                        onUnavailable = {
                            handler.post { if (run.isOpen() && activeRun === run) deliverUnavailable(run) }
                        },
                    ) { raw ->
                        handler.post { if (run.isOpen() && activeRun === run) handleProximity(raw, run) }
                    }
                } else if (proximityAcquisition == ProximityAcquisition.VI530X) {
                    startVi530x(run, handler)
                } else if (proximityAcquisition == ProximityAcquisition.STK_RAW || proximityAcquisition == ProximityAcquisition.STK_I2C) {
                    // Registration keeps the kernel driver powered and polling; its binary values are
                    // ignored while Tier 1 (sysfs) or Tier 2 (read-only I2C) is active, and become the
                    // live fallback only if the supervisor cleanly demotes to Android HAL.
                    val registered = proximitySensor?.let {
                        sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL, handler)
                    } == true
                    if (registered) startStkScalar(run, handler) else deliverUnavailable(run)
                } else if (proximityAcquisition == ProximityAcquisition.ANDROID_HAL) {
                    registerAndroidHalProximity(run, handler)
                } else if (proximityAcquisition == ProximityAcquisition.GPIO) {
                    val client = GpioProximityClient(
                        gpio = checkNotNull(proximityGpio),
                        onValue = { raw -> if (run.isOpen() && activeRun === run) handleProximity(raw, run) },
                        onUnavailable = {
                            if (run.isOpen() && activeRun === run) {
                                deliverUnavailable(run)
                            }
                        },
                    )
                    gpioClient = client
                    client.start()
                } else if (proximityAcquisition == ProximityAcquisition.EX_CTL_HUMAN) {
                    startExCtlHuman(run, handler)
                }
            }
        ) return
        tempActivation = registerEnvironmentalSensor(tempSensor, tempUse, "temperature", run, handler)
        humidityActivation = registerEnvironmentalSensor(humiditySensor, humidityUse, "humidity", run, handler)
        Log.i(
            TAG,
            "sensors started (light=${lightAvailability.label()} proximity=${hasProximity()} " +
                "temp=$tempUse humidity=$humidityUse)",
        )
    }

    private fun startExCtlHuman(run: SensorRunCallbacks, handler: Handler) {
        val lease = ExCtlHumanPresenceLease()
        exCtlHumanLease = lease
        // A blocked sysfs read must not retain readiness. This handler watchdog is independent of
        // both read completion and whether the calibration runtime currently needs gesture ticks.
        val watchdog = object : Runnable {
            override fun run() {
                if (!run.isOpen() || activeRun !== run) return
                if (lease.expire(SystemClock.elapsedRealtime())) deliverUnavailable(run)
                handler.postDelayed(this, 100L)
            }
        }
        exCtlHumanWatchdog = watchdog
        handler.postDelayed(watchdog, 100L)
        val onSample: (Float, Long) -> Unit = { raw, startedAt ->
            handler.post {
                if (!run.isOpen() || activeRun !== run) return@post
                val now = SystemClock.elapsedRealtime()
                val admitted = exCtlReadWithinDeadline(raw, startedAt, now)
                if (admitted == null) {
                    lease.markUnavailable()
                    deliverUnavailable(run)
                } else {
                    lease.markFresh(now)
                    handleProximity(admitted, run)
                }
            }
        }
        val onUnavailable: () -> Unit = {
            handler.post {
                if (!run.isOpen() || activeRun !== run) return@post
                lease.markUnavailable()
                deliverUnavailable(run)
            }
        }
        val client = if (exCtlHumanExecutorFactory != null) {
            ExCtlHumanPresenceClient(
                reader = exCtlHumanReader,
                onSample = onSample,
                onUnavailable = onUnavailable,
                executorFactory = exCtlHumanExecutorFactory,
            )
        } else {
            ExCtlHumanPresenceClient(
                reader = exCtlHumanReader,
                onSample = onSample,
                onUnavailable = onUnavailable,
            )
        }
        exCtlHumanClient = client
        client.start()
    }

    private fun registerAndroidHalProximity(run: SensorRunCallbacks, handler: Handler) {
        val activeListener = listener ?: return
        val sensor = proximitySensor ?: return
        if (proximityPolicy.onChangeHalLiveness) onChangeProbeAwaiting = true
        sm.unregisterListener(activeListener, sensor)
        val registered = sm.registerListener(activeListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
        if (proximityPolicy.onChangeHalLiveness) {
            if (registered) {
                handler.post {
                    if (onChangeProbeAwaiting && activeRun === run) {
                        handler.postDelayed(onChangeProbeTimeout, ON_CHANGE_ACQUIRE_TIMEOUT_MS)
                    }
                }
            } else {
                onChangeProbeAwaiting = false
                scheduleOnChangeProbe(ON_CHANGE_PROBE_INTERVAL_MS)
            }
        } else if (!registered) {
            // Demoted HAL fallback after a failed re-registration must recover its listener rather
            // than staying permanently silent once the poller stops.
            deliverUnavailable(run)
            handler.postDelayed({
                if (run.isOpen() && activeRun === run &&
                    (activeScalarTier == ProximityAcquisitionTier.ANDROID_BINARY ||
                        activeScalarTier == ProximityAcquisitionTier.ANDROID_SCALAR)) {
                    registerAndroidHalProximity(run, handler)
                }
            }, ON_CHANGE_ACQUIRE_TIMEOUT_MS)
        }
    }

    private fun startVi530x(run: SensorRunCallbacks, handler: Handler) {
        vi530xUnavailableCount = 0
        // VI530x owns readings now; release any HAL listener left from a prior STK tier so HAL
        // centimetres/binary values cannot mix with ToF millimetres.
        listener?.let { l -> proximitySensor?.let { s -> sm.unregisterListener(l, s) } }
        val client = Vi530xProximityClient(
            onValue = { raw ->
                handler.post {
                    if (run.isOpen() && activeRun === run) {
                        vi530xUnavailableCount = 0
                        handleProximity(raw, run)
                    }
                }
            },
            onUnavailable = {
                handler.post {
                    if (!run.isOpen() || activeRun !== run) return@post
                    vi530xUnavailableCount++
                    deliverUnavailable(run)
                    if (vi530xUnavailableCount >= 3 && proximitySensor != null && activeScalarTier == ProximityAcquisitionTier.TOF_VI530X) {
                        vi530xClient?.stop()
                        vi530xClient = null
                        activeScalarTier = ProximityAcquisitionTier.ANDROID_BINARY
                        proximityRuntime?.setAcquisitionTier(ProximityAcquisitionTier.ANDROID_BINARY, ProximitySensorHealth.DEGRADED, "android-hal")
                        registerAndroidHalProximity(run, handler)
                    }
                }
            },
        )
        vi530xClient = client
        client.start()
    }

    private fun startStkScalar(run: SensorRunCallbacks, handler: Handler) {
        val available = buildSet {
            if (proximityAcquisition == ProximityAcquisition.STK_RAW) add(ProximityAcquisitionTier.SYSFS_ST_PSENSOR)
            if (proximityAcquisition == ProximityAcquisition.STK_I2C || runCatching(stkI2cNodePresent).getOrDefault(false)) {
                add(ProximityAcquisitionTier.I2C_STK_RO)
            }
            if (profile.hasVi530x) add(ProximityAcquisitionTier.TOF_VI530X)
            if (proximitySensor != null) add(ProximityAcquisitionTier.ANDROID_BINARY)
        }
        val poller = StkScalarPoller(
            availableTiers = available,
            readSysfs = { stkRawReader.read() },
            readI2cStatus = { stkI2cReader.readStatus() },
            verifySensorManager = {
                val activeListener = listener
                val sensor = proximitySensor
                if (activeListener == null || sensor == null) false
                else {
                    // AOSP Android 8.1 SystemSensorManager returns false when registerListener is
                    // called for an already-registered listener/sensor pair; unregister first so
                    // genuine re-registration succeeds and genuine failure still returns false.
                    sm.unregisterListener(activeListener, sensor)
                    sm.registerListener(activeListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
                }
            },
            pollIntervalMs = {
                scalarProximityPollIntervalMs(
                    displayOn = !screenDark(),
                    approachActive = proximityRuntime?.isPresenceNear() == true,
                )
            },
            isOpen = { run.isOpen() && activeRun === run },
            onDemote = { tier, health ->
                activeScalarTier = tier
                activeScalarHealth = health
                resolvedI2cAddress = null
                val nextAddress = when (tier) {
                    ProximityAcquisitionTier.I2C_STK_RO -> "i2c-2-pending"
                    ProximityAcquisitionTier.TOF_VI530X -> "vi530x"
                    ProximityAcquisitionTier.ANDROID_SCALAR, ProximityAcquisitionTier.ANDROID_BINARY -> "android-hal"
                    ProximityAcquisitionTier.SYSFS_ST_PSENSOR -> proximitySourceIdentity()
                }
                proximityRuntime?.setAcquisitionTier(tier, health, nextAddress)
                if (tier == ProximityAcquisitionTier.TOF_VI530X) startVi530x(run, handler)
                else if (tier == ProximityAcquisitionTier.ANDROID_BINARY || tier == ProximityAcquisitionTier.ANDROID_SCALAR) {
                    registerAndroidHalProximity(run, handler)
                }
            },
            onUnavailable = { deliverUnavailable(run) },
            onSample = { value, now, fresh, wakeEligible, address ->
                if (address != null && activeScalarTier == ProximityAcquisitionTier.I2C_STK_RO && resolvedI2cAddress != address) {
                    resolvedI2cAddress = address
                    proximityRuntime?.setAcquisitionTier(ProximityAcquisitionTier.I2C_STK_RO, activeScalarHealth, address)
                }
                lastRaw = value.toFloat()
                if (fresh && lastStkRaw != value) liveProximityAt = now
                lastStkRaw = value
                if (!fresh) {
                    deliverUnavailable(run)
                } else proximityRuntime?.observe(
                    value.toFloat(), now, sparseReporting = false,
                    live = wakeEligible, calibrationLive = fresh,
                )?.let { deliverProximity(it, run) }
                updateLearnedEligibility()
                scheduleCalibrationTick()
            },
            readDispatcher = stkReadDispatcher,
        )
        stkScalarPoller = poller
        activeScalarTier = poller.activeTier
        activeScalarHealth = poller.initialHealth()
        resolvedI2cAddress = null
        proximityRuntime?.setAcquisitionTier(activeScalarTier, activeScalarHealth)
        lastStkRaw = null
        poller.start(handler)
    }

    private var lastStkRaw: Int? = null

    private fun registerEnvironmentalSensor(
        sensor: Sensor?,
        use: EnvironmentalSensorUse,
        label: String,
        run: SensorRunCallbacks,
        handler: Handler,
    ): ActivationRegistrationLifecycle? {
        sensor ?: return null
        if (environmentalSensorPublishes(use)) {
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
            return null
        }
        if (use != EnvironmentalSensorUse.ACTIVATE_ONLY && use != EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK) return null
        return ActivationRegistrationLifecycle(
            register = {
                val activeListener = listener
                run.isOpen() && activeRun === run && activeListener != null &&
                    sm.registerListener(activeListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
            },
            schedule = { delayMs, retry ->
                val task = Runnable(retry)
                handler.postDelayed(task, delayMs)
                ActivationRetryCancellation { handler.removeCallbacks(task) }
            },
            onState = { state -> Log.i(TAG, "$label activation registration=${state.name.lowercase(Locale.ROOT)}") },
        ).also { it.start() }
    }

    private fun handleProximity(raw: Float, run: SensorRunCallbacks, timestampNs: Long? = null) {
        if (!run.isOpen() || activeRun !== run) return
        val now = SystemClock.elapsedRealtime()
        val fresh = timestampNs == null || proximityTimestampGate.accept(timestampNs, now, System.currentTimeMillis())
        // A fresh change from a retained plateau is still a real approach during a liveness probe.
        // An unchanged registration seed, initial acquisition and calibration probes cannot wake.
        val wakeEligible = fresh && proximityReceived &&
            (!onChangeProbeAwaiting || onChangeProbeRetainsReading && raw != previousFreshProximityRaw)
        proximityReceived = true
        // Preserve the admitted final edge, then immediately reopen empirical classification. A HAL
        // that resumes dense delivery after a quiet startup therefore gets at most that one sparse
        // report before returning to the numeric rate budget.
        val sparseForObservation = reportingSparse()
        lastRaw = raw
        if (raw.isFinite() && fresh) {
            // A last changed callback alone cannot establish that dense delivery ended at rest,
            // except at full scale: a cover clips the noise that keeps an on-change HAL reporting.
            proximityReadingStable = raw == previousFreshProximityRaw || proximityReadingAtFullScale(raw)
            previousFreshProximityRaw = raw
            liveProximityAt = now
            if (!proximityPolicy.sparseLearning && !continuousCadenceConfirmed) {
                if (cadenceClassified) {
                    cadenceClassified = false
                    proximitySampleCount = 1
                } else {
                    proximitySampleCount++
                }
                if (!cadenceCheckScheduled) {
                    cadenceCheckScheduled = true
                    sensorHandler?.postDelayed(cadenceCheck, CADENCE_CLASSIFY_MS)
                }
            } else if (continuousCadenceConfirmed && !staleCheckScheduled) {
                // A valid sample after a previously detected stall starts a fresh watchdog epoch.
                scheduleStaleCheck(PROXIMITY_STALE_MS + 1L)
            }
            if (onChangeProbeAwaiting) {
                sensorHandler?.removeCallbacks(onChangeProbeTimeout)
                onChangeProbeAwaiting = false
            }
            if (needsHalLivenessProbe()) {
                scheduleOnChangeProbe(ON_CHANGE_PROBE_INTERVAL_MS)
            }
        } else {
            previousFreshProximityRaw = Float.NaN
            proximityReadingStable = false
        }
        val decision = proximityRuntime?.observe(raw, now, sparseReporting = sparseForObservation, live = wakeEligible, calibrationLive = fresh) ?: return
        if (!legacyPresenceResolved && fresh) { legacyPresenceSamples++; resolveLegacyPresence() }
        updateLearnedEligibility()
        deliverProximity(decision, run)
        scheduleCalibrationTick()
    }

    private fun deliverProximity(decision: ProximityCalibrationRuntime.Decision, run: SensorRunCallbacks) {
        if (decision.reportMask != ProximityReportGate.NONE) {
            run.proximity(decision.near, decision.normalizedLevel, decision.reportMask)
        }
        if (decision.presenceApproach) run.presenceApproach()
        if (decision.deliberateGesture) run.gesture()
    }

    private fun scheduleStaleCheck(delayMs: Long) {
        if (staleCheckScheduled) return
        val handler = sensorHandler ?: return
        staleCheckScheduled = true
        handler.postDelayed(staleCheck, delayMs.coerceAtLeast(1L))
    }

    private fun scheduleOnChangeProbe(delayMs: Long) {
        if (onChangeProbeScheduled || onChangeProbeAwaiting) return
        val handler = sensorHandler ?: return
        onChangeProbeScheduled = true
        handler.postDelayed(onChangeProbe, delayMs.coerceAtLeast(1L))
    }

    private fun cancelOnChangeProbe() {
        sensorHandler?.removeCallbacks(onChangeProbe)
        sensorHandler?.removeCallbacks(onChangeProbeTimeout)
        onChangeProbeScheduled = false
        onChangeProbeAwaiting = false
        onChangeProbeRetainsReading = false
    }

    private fun canRetainStableHalReading(): Boolean =
        proximityPolicy.onChangeHalLiveness && proximityReadingStable && proximityRuntime?.active() != true

    private fun needsHalLivenessProbe(): Boolean = proximityNeedsHalLivenessProbe(
        acquisition = proximityAcquisition,
        onChangeHalLiveness = proximityPolicy.onChangeHalLiveness,
        cadenceClassified = cadenceClassified,
        continuousCadenceConfirmed = continuousCadenceConfirmed,
    )

    private fun reportingSparse(): Boolean = proximityReportingSparse(
        sparseLearning = proximityPolicy.sparseLearning,
        cadenceClassified = cadenceClassified,
        continuousCadenceConfirmed = continuousCadenceConfirmed,
    )

    private fun deliverUnavailable(run: SensorRunCallbacks) {
        previousFreshProximityRaw = Float.NaN
        proximityReadingStable = false
        proximityRuntime?.sourceUnavailable()?.takeIf {
            it.reportMask != ProximityReportGate.NONE
        }?.let {
            run.proximity(null, null, it.reportMask)
        }
    }

    private fun notifyLightAvailability() {
        synchronized(this) { lightAvailabilityListener }?.invoke()
    }

    private fun updateLearnedEligibility() {
        val current = hasLearnedProximity()
        val listener = synchronized(this) {
            if (current == lastLearnedEligibility) return
            lastLearnedEligibility = current
            learnedProximityListener
        }
        listener?.invoke()
    }

    private fun proximitySourceIdentity(route: ProximityAcquisition = proximityAcquisition): String {
        val acquisition = when (route) {
            ProximityAcquisition.STK_RAW -> StkRawProximityReader.SOURCE_IDENTITY
            ProximityAcquisition.STK_I2C -> StkI2cProximityReader.SOURCE_IDENTITY
            ProximityAcquisition.VI530X -> "helper-vi530x"
            ProximityAcquisition.GPIO -> "helper-gpio:${checkNotNull(proximityGpio)}"
            ProximityAcquisition.EX_CTL_HUMAN -> ExCtlHumanPresenceReader.SOURCE_IDENTITY
            ProximityAcquisition.ANDROID_KEYS -> "android-keys:${checkNotNull(profile.proximityKeys)}"
            ProximityAcquisition.ANDROID_HAL -> proximitySensor?.let { sensor ->
                listOf(
                    "android-hal",
                    sensor.vendor,
                    sensor.name,
                    sensor.stringType,
                    sensor.version.toString(),
                    sensor.type.toString(),
                    sensor.resolution.toString(),
                    sensor.maximumRange.toString(),
                ).joinToString("|")
            } ?: "absent"
            ProximityAcquisition.ABSENT -> "absent"
        }
        // Firmware is part of the epoch, not a behavior rule. A vendor can invert or quantize the same
        // named HAL sensor in an OTA; selecting a new empty model is safer than validating old anchors
        // against an on-change stream whose new far value may look exactly like the old near value.
        return "$acquisition|build=${Build.FINGERPRINT}|display=${Build.DISPLAY}"
    }

    private fun fmtV(value: Float) = formatSensorValue(value)

    @Synchronized
    fun stop(): CompletableFuture<Unit> {
        activeRun?.close()
        activeRun = null
        touchSubscription?.let { runCatching { it.close() } }
        touchSubscription = null
        colourTemperature.clear()
        stkScalarPoller?.stop()
        stkScalarPoller = null
        roomClimateRefresh?.stop()
        roomClimateRefresh = null
        roomClimateExecutor?.shutdownNow()
        roomClimateExecutor = null
        liveTemp = Float.NaN
        liveTempAt = 0L
        liveHumid = Float.NaN
        liveHumidAt = 0L
        lightAvailability.stop()
        tempActivation?.stop()
        tempActivation = null
        humidityActivation?.stop()
        humidityActivation = null
        gpioClient?.stop()
        gpioClient = null
        exCtlHumanWatchdog?.let { sensorHandler?.removeCallbacks(it) }
        exCtlHumanWatchdog = null
        exCtlHumanLease?.close()
        exCtlHumanLease = null
        exCtlHumanClient?.stop()
        exCtlHumanClient = null
        keyProximitySubscription?.close()
        keyProximitySubscription = null
        vi530xClient?.stop()
        vi530xClient = null
        listener?.let { sm.unregisterListener(it) }
        listener = null
        sensorHandler?.removeCallbacks(calibrationTick)
        calibrationTickScheduled = false
        sensorHandler?.removeCallbacks(cadenceCheck)
        sensorHandler?.removeCallbacks(staleCheck)
        sensorHandler?.removeCallbacks(onChangeProbe)
        sensorHandler?.removeCallbacks(onChangeProbeTimeout)
        sensorHandler = null
        sensorThread?.quitSafely()
        sensorThread = null
        return proximityRuntime?.closeAsync() ?: CompletableFuture.completedFuture(Unit)
    }

    private companion object {
        const val TAG = "ha-paneld/sensors"
        const val CADENCE_CLASSIFY_MS = 3_000L
        const val PROXIMITY_STALE_MS = 60_000L
        /** Fresh readings without a non-binary value before an Android HAL counts as binary for the migration. */
        const val LEGACY_PRESENCE_BINARY_SAMPLES = 40
        const val ON_CHANGE_PROBE_INTERVAL_MS = 15L * 60_000L
        const val ON_CHANGE_ACQUIRE_TIMEOUT_MS = 5_000L
    }
}

/** Some HALs mix a monotonic registration seed with wall-clock live edges in the same stream.
 * Accept only samples contemporary with one unambiguous clock, then order both on elapsed time.
 * Rejected observations never advance either timestamp highwater. Acquisition still decides whether
 * an otherwise fresh registration/probe sample is allowed to actuate a wake.
 */
internal class ProximityTimestampGate {
    private var elapsedTimestampNs = 0L
    private var wallTimestampNs = 0L
    private var normalizedSampleMs: Long? = null
    private var lastReceivedElapsed: Long? = null
    private var lastClockOffset: Long? = null
    private var wallUncertainUntil = 0L

    fun reset() {
        elapsedTimestampNs = 0L
        wallTimestampNs = 0L
        normalizedSampleMs = null
        lastReceivedElapsed = null
        lastClockOffset = null
        wallUncertainUntil = 0L
    }

    fun accept(timestampNs: Long, receivedElapsedMs: Long, receivedWallMs: Long): Boolean {
        if (timestampNs <= 0L || receivedElapsedMs < 0L || receivedWallMs < 0L) return false
        if (lastReceivedElapsed?.let { receivedElapsedMs < it } == true) return false
        lastReceivedElapsed = receivedElapsedMs
        val offset = receivedWallMs - receivedElapsedMs
        val previousOffset = lastClockOffset
        lastClockOffset = offset
        if (previousOffset != null && kotlin.math.abs(offset.toDouble() - previousOffset.toDouble()) > CLOCK_PAIR_TOLERANCE_MS) {
            wallUncertainUntil = receivedElapsedMs + FRESHNESS_MS
            // Invalidate any in-flight wave at the first sign of a wall-clock discontinuity.
            return false
        }
        val sampleMs = timestampNs / 1_000_000L
        val elapsedContemporary = contemporary(sampleMs, receivedElapsedMs)
        val wallContemporary = contemporary(sampleMs, receivedWallMs)
        // A timestamp fitting both clocks is ambiguous; fitting neither is stale or malformed.
        if (elapsedContemporary == wallContemporary) return false
        val normalized: Long
        if (elapsedContemporary) {
            if (timestampNs <= elapsedTimestampNs) return false
            normalized = sampleMs
        } else {
            if (receivedElapsedMs < wallUncertainUntil || timestampNs <= wallTimestampNs) return false
            normalized = receivedElapsedMs - (receivedWallMs - sampleMs)
            if (normalized < 0L) return false
        }
        if (normalizedSampleMs?.let { normalized <= it } == true) return false
        if (elapsedContemporary) elapsedTimestampNs = timestampNs else wallTimestampNs = timestampNs
        normalizedSampleMs = normalized
        return true
    }

    private fun contemporary(sampleMs: Long, receivedMs: Long): Boolean =
        sampleMs <= receivedMs && receivedMs - sampleMs <= FRESHNESS_MS

    companion object {
        private const val FRESHNESS_MS = 750L
        // The clocks are read consecutively; tolerate their millisecond quantization, not clock steps.
        private const val CLOCK_PAIR_TOLERANCE_MS = 5.0
    }
}
