package io.panelassistant.android

import android.content.Context
import android.util.Log
import io.panelassistant.android.control.AndroidWifiDiagnostics
import io.panelassistant.android.control.AndroidWifiOutageStore
import io.panelassistant.android.control.WakeOutcome
import io.panelassistant.android.control.WifiDiagnosticDemand
import io.panelassistant.android.control.WifiOutageTracker
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.http.PaneldServer
import io.panelassistant.android.http.ServerDiagnosticsInputs
import io.panelassistant.android.logship.HelperRefusal
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.panelassistant.PanelAssistantLogs
import io.panelassistant.android.sensors.SensorLightPublisher
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.sensors.submitIlluminanceIfExposed
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.HelperIdentities
import io.panelassistant.android.util.ServiceRuntimeOwner
import kotlinx.coroutines.CoroutineScope

/**
 * What the panel measures about itself and its room: the sensors with their callbacks and publications,
 * the proximity wizard, Wi-Fi diagnostics and the outage record, the shared log captures with their
 * Panel Assistant stream, and the Identify overlay that shows the panel's name and address.
 *
 * The service calls each hook at the point in its own build, start and teardown sequence where this
 * code ran before it moved here. Every constructor lookup is read when used, never captured: the
 * service creates this owner before any of them exists.
 */
internal class ServiceDiagnostics(
    private val service: Context,
    private val scope: CoroutineScope,
    private val teardownBoundary: ServiceTeardownBoundary,
    private val config: () -> Config,
    private val profile: () -> DeviceProfile,
    private val runtime: () -> ServiceRuntimeOwner<PaneldService.NetworkRuntime>,
    private val server: () -> PaneldServer,
    private val displayPower: () -> ServiceDisplay,
    private val controls: () -> ServiceSystemControls,
    private val voiceAudio: () -> ServiceVoiceAudio,
) {
    private val core: PanelStateCore get() = runtime().current().core
    private var proximityWizard: ProximityWizardCoordinator? = null
    val lightPublisher = SensorLightPublisher(
        publish = { lux ->
            if (!teardownBoundary.isStopping) {
                runCatching { core.publishLight(lux) }
                    .onFailure { Log.w(TAG, "light publication failed", it) }
            }
        },
    )
    lateinit var sensors: SensorReporter
        private set
    lateinit var wifiDiagnostics: AndroidWifiDiagnostics
        private set
    lateinit var wifiOutageTracker: WifiOutageTracker
        private set
    lateinit var logCaptureApp: LogCapture
        private set
    lateinit var logCaptureSystem: LogCapture
        private set
    val sensorsReady: Boolean get() = ::sensors.isInitialized

    /** One identify episode for the service, so a runtime rebuild cannot orphan a showing overlay. */
    private val identifier = lazy {
        io.panelassistant.android.control.PanelIdentifier(
            context = service,
            screen = displayPower().screen,
            ledEffect = controls().ledEffect,
            restoreLed = { runCatching { runtime().current().core.reapplyStoredLed() } },
            storedLedFrame = { runCatching { runtime().current().core.storedLedFrame() }.getOrNull() },
            publishScreenOn = { runtime().current().core.publishScreenOn() },
            publishScreenOff = { runtime().current().core.publishScreenOff() },
            details = {
                val wifi = runCatching { wifiDiagnostics.snapshot(WifiDiagnosticDemand(ssid = true)).ssid }.getOrNull()
                listOfNotNull(
                    profile().displayName,
                    listOfNotNull(io.panelassistant.android.util.localIpv4(), wifi?.let { service.getString(R.string.identify_wifi, it) })
                        .joinToString(" · ").takeIf { it.isNotEmpty() },
                )
            },
        )
    }


    /** The sensor reporter, Wi-Fi diagnostics and outage tracker, and the log captures; none runs yet. */
    fun build(wifiStore: AndroidWifiOutageStore) {
        sensors = SensorReporter(service, config(), profile())
        sensors.screenDark = { displayPower().screen.currentOffGeneration() != null }
        wifiOutageTracker = WifiOutageTracker(store = wifiStore)
        wifiDiagnostics = AndroidWifiDiagnostics(service, HelperClient::wifiStatus)
        // Shared demand-driven logcat captures (one producer and redaction pass per source): app,
        // system and browser feed the sink and their live viewers. System uses the helper exclusively.
        // Idle-stopped — no logcat runs until something subscribes.
        logCaptureApp = LogCapture.app(scope) { profile().knownLogNoise }
        logCaptureSystem = LogCapture.system(
            scope,
            helperLines = LogCapture.helperLines(HelperClient::openLogcat, HelperIdentities.process, HelperRefusal.logcat),
            helperDump = HelperClient::logcatDump,
            knownNoise = { profile().knownLogNoise },
        )
    }

    /** The log families Panel Assistant streams from the shared captures. */
    fun panelAssistantLogs() = PanelAssistantLogs(
        config(), logCaptureApp, logCaptureSystem, java.io.File(service.noBackupFilesDir, "panel-log-spool"),
    )

    /** A sensor learned or lost after start-up changes the panel's capabilities and its described channels. */
    fun watchSensorAvailability() {
        sensors.setLearnedProximityListener {
            server().invalidateCapabilitySnapshot()
            runtime().observe()?.value?.core?.notifyLearnedProximityChanged()
        }
        sensors.setLightAvailabilityListener {
            server().invalidateCapabilitySnapshot()
            runtime().observe()?.value?.core?.notifyLightAvailabilityChanged()
        }
    }

    fun buildProximityWizard() {
        proximityWizard = ProximityWizardCoordinator(
            startSession = sensors::startProximityCalibration,
            active = sensors::proximityCalibrationActive,
            status = sensors::proximityJson,
            visible = sensors::proximityCalibrationVisible,
            localAction = sensors::proximityCalibrationAction,
            cancel = sensors::cancelProximitySession,
            heartbeat = sensors::proximityCalibrationHeartbeat,
            reset = sensors::resetProximityToProfile,
            acquireDisplay = displayPower().screen::acquireVisibleHold,
            releaseDisplay = displayPower().screen::releaseVisibleHold,
            launch = controls().system::launchProximityWizard,
            narrator = ProximityWizardNarrator(speak = { text, localeTag, onGeneration ->
                io.panelassistant.android.assist.AssistPipelineClient(config()).speakText(
                    text,
                    localeTag,
                    io.panelassistant.android.assist.AnnouncementLanePlayback(
                        voiceAudio().audio,
                        onGeneration = onGeneration,
                    ),
                )
            }, stopPlayback = { generation -> voiceAudio().audio.cancelGeneration(generation) }),
        )
    }

    fun startSensors() {
        sensors.start(
            onLux = { lux ->
                submitIlluminanceIfExposed(
                    exposed = config().haExposed("illuminance", true),
                    lux = lux,
                    submit = lightPublisher::submit,
                )
            },
            onLuxRaw = displayPower().autoBright::submitLux,
            onProximity = { near, level, reportMask ->
                core.publishProximity(near, level, reportMask)
                displayPower().autoSleep.noteProximityState(near.takeIf {
                    !sensors.proximityCalibrationActive() && sensors.proximityPresenceReady()
                })
            },
            onPresenceApproach = {
                val proximityGeneration = sensors.proximityGeneration()
                val observedAt = android.os.SystemClock.elapsedRealtime()
                displayPower().wakeOnWaveWorker.execute {
                    displayPower().screen.brightenForPresence {
                        !teardownBoundary.isStopping && sensors.proximityPresenceNear() &&
                            sensors.proximityGeneration() == proximityGeneration &&
                            android.os.SystemClock.elapsedRealtime() - observedAt in 0L..750L
                    }
                }
            },
            onGesture = gesture@{
                val token = sensors.proximityGestureToken()
                val waveAction = PanelGestureRuntime.waveAction(config(), sensors.proximityReady())
                if (waveAction == PanelGestures.NONE) {
                    sensors.completeProximityGesture(token, false)
                    return@gesture
                }
                val proximityGeneration = sensors.proximityGeneration()
                val generation = displayPower().screen.currentOffGeneration()
                if (generation == null) {
                    sensors.completeProximityGesture(token, false)
                    return@gesture
                }
                if (waveAction != PanelGestures.WAKE) {
                    // Another binding runs in place of the wake, still only while the screen is off. Accepted,
                    // so the detector's cooldown holds and one wave runs it once.
                    sensors.completeProximityGesture(token, true)
                    PanelGestureRuntime.dispatch(PanelGestures.WAVE, waveAction)
                    return@gesture
                }
                val settingGeneration = config().wakeOnWaveGeneration
                val submitted = displayPower().wakeOnWaveWorker.execute {
                    var accepted = false
                    try {
                        if (
                            teardownBoundary.isStopping || !PanelGestureRuntime.waveEnabled(config()) || !sensors.proximityReady() ||
                            sensors.proximityGeneration() != proximityGeneration ||
                            config().wakeOnWaveGeneration != settingGeneration
                        ) return@execute
                        accepted = displayPower().screen.wakeIfStillDark(generation) {
                            !teardownBoundary.isStopping && PanelGestureRuntime.waveEnabled(config()) && sensors.proximityReady() &&
                                sensors.proximityGeneration() == proximityGeneration &&
                                config().wakeOnWaveGeneration == settingGeneration
                        } == WakeOutcome.WOKEN
                        if (accepted && !teardownBoundary.isStopping) core.publishScreenOn()
                    } finally { sensors.completeProximityGesture(token, accepted) }
                }
                if (!submitted) sensors.completeProximityGesture(token, false)
            },
            onTemperature = { c -> core.publishTemperature(c) },
            onHumidity = { h -> core.publishHumidity(h) },
        )
    }

    /** A restore replaced the stored records under the running owners, which re-read them before writing again. */
    fun adoptRestoredRecords() {
        wifiOutageTracker.adoptRestoredRecord()
        sensors.reloadProximityCalibration()
    }

    /** Show the panel's identify overlay with this name; false when it could not be shown. */
    fun identify(name: String): Boolean = identifier.value.identify(name)

    fun closeAdmission() {
        proximityWizard?.close()
    }

    fun closeIdentifier() {
        if (identifier.isInitialized()) identifier.value.close()
    }

    fun closeLogCaptures(closeOwner: (String, () -> Unit) -> Unit) {
        closeOwner("app log capture") { logCaptureApp.close() }
        closeOwner("system log capture") { logCaptureSystem.close() }
    }

    /** What the state core reads from this owner. */
    fun stateInputs() = StateSensorInputs(
        hasProximity = sensors.hasProximity(),
        hasTemperature = sensors.hasTemperature(),
        hasHumidity = sensors.hasHumidity(),
        lightChannel = sensors::lightChannel,
        wifiDiagnostics = wifiDiagnostics::snapshot,
        wifiOutages = { wifiOutageTracker.counts() },
        learnedProximityEligibility = sensors::hasLearnedProximity,
        learnedProximityState = sensors::learnedProximityState,
        battery = io.panelassistant.android.sensors.AndroidBatteryTelemetry(service, batteryDeclared = profile().batteryDeclared),
        roomClimate = sensors::roomClimate,
    )

    /** What the HTTP surface reads from this owner. */
    fun serverInputs() = ServerDiagnosticsInputs(
        sensors,
        onProximityCalibration = { action, id -> proximityWizard?.remote(action, id) == true },
        // Sources of the session `logs` family. System is gated on the helper's LOGCAT capability per subscription.
        logApp = logCaptureApp, logSystem = logCaptureSystem,
    )

    private companion object {
        const val TAG = PaneldService.TAG
    }
}
