package io.panelassistant.android.http

import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.control.PowerRepairCapability
import io.panelassistant.android.control.PowerSafetyAssessment
import io.panelassistant.android.control.PowerSafetyRepairResult
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.TameController
import io.panelassistant.android.control.VolumeController
import io.panelassistant.android.control.ZigbeeHealthSnapshot
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.util.InstallPresentation

/** What the HTTP surface reads from the panel's sensors and log captures. */
internal class ServerDiagnosticsInputs(
    val sensors: SensorReporter,
    val onProximityCalibration: (String, String) -> Boolean = { _, _ -> false },
    // Sources of the session `logs` family. App = own-process logcat (no root); system = full logcat
    // through the helper, gated on its LOGCAT capability at subscribe time. Null → the source is unavailable.
    val logApp: LogCapture? = null,
    val logSystem: LogCapture? = null,
    val systemLogAvailable: () -> Boolean = ::systemLogReadable,
)

/** What the HTTP surface drives on the panel's system controls. */
internal class ServerControlInputs(
    // For the on-screen Controls card (software navbar) on panels with no physical nav bar.
    val system: SystemController,
    val volume: VolumeController,
    // Vendor-taming: the controller that applies the action.
    val tame: TameController,
    // Bounded EFR32 health snapshot, or null when this panel has no radio gateway.
    val radioStatus: () -> ZigbeeHealthSnapshot? = { null },
)

/** What the HTTP surface drives on the panel's voice and audio owner. */
internal class ServerAudioInputs(
    // Service-owned latest-wins audio lane. False means teardown has closed admission.
    val playAudio: (String) -> Boolean,
    // Home Assistant Assist pipeline catalogue for the Configure voice_pipelines picker.
    val assistPipelines: io.panelassistant.android.assist.AssistPipelineDirectory,
    // One-shot voice-assistant test trigger for POST /api/v1/voice/test.
    val voiceTest: io.panelassistant.android.assist.VoiceTestTrigger,
    // The owner's voice diagnostics (level meter, wake-word test, last command) for the Voice card.
    val voiceDiagnostics: io.panelassistant.android.assist.VoiceDiagnosticsControl =
        io.panelassistant.android.assist.VoiceDiagnosticsControl.NONE,
    // The microphone and its capture check as the voice coordinator holds them; null reports the
    // capability alone, with no check run.
    val voiceMicrophone: () -> io.panelassistant.android.audio.MicrophoneStatus? = { null },
    // Wake clips (protocol section 29): their grant makes the setting available, their status rides on voice.microphone.
    val wakeClips: io.panelassistant.android.assist.WakeClips? = null,
    // The wake words this panel holds, bundled and imported, for the Configure wake-word picker; null
    // answers 503. [onWakeWordsChanged] rearms the listener and tells Home Assistant after an import.
    val wakeWords: io.panelassistant.android.assist.wakeword.WakeWordCatalog? = null,
    val onWakeWordsChanged: () -> Unit = {},
)

/** What the HTTP surface asks of the network lane: settings, the current runtime and its advertiser. */
internal class ServerNetworkInputs(
    // Called after this server has written new settings to [config]; the service rebuilds the network runtime.
    val onReconfigure: (Set<String>) -> Unit,
    // Applies a single behaviour setting through the command dispatcher (persist → drive hardware →
    // report HA state). Lets the config API set those keys identically to an HA command while preserving whether durable desired state is still waiting for actuation.
    val applySetting: (String, String) -> LiveSettingRequestOutcome,
    // The settings page's Network ADB ON, made as Home Assistant's switch makes it (pressNetworkAdbOn). Required,
    // so the service cannot lose it; only a test fixture that builds the server without its constructor has none,
    // and its ON is then the generic live-setting request.
    val pressNetworkAdbOn: ((io.panelassistant.android.CommandOrigin) -> LiveSettingRequestOutcome)?,
    val pendingLiveSettings: () -> Map<String, String> = { emptyMap() },
    // The subset of the above whose apply path independent boots have found absent. Still durable, still
    // replayed; reported separately only so the Configure page can stop promising it is about to apply.
    val stalledLiveSettings: () -> Set<String> = { emptySet() },
    // Reassert Repeater mode through the service-owned serialized Zigbee actuator. Admitted only when
    // the persisted router switch is explicitly ON; false means the runtime lane is unavailable.
    val onZigbeeJoinRetry: () -> Boolean = { false },
    // mDNS can fail independently of HTTP, leaving the panel absent from Panel Assistant's discovery.
    // Legacy text and typed metadata come from one observation so a liveness transition cannot pair
    // one warning with another warning's presentation envelope.
    val mdnsWarningProjection: () -> Pair<String?, InstallPresentation?> = { null to null },
    // Proposed value for a blank HA URL field. Discovery is blocking, so the route invokes this on IO;
    // values remain unsaved until the user accepts them with the normal Configure Save action.
    val configDiscoverySuggestions: () -> ConfigDiscoverySuggestions = { ConfigDiscoverySuggestions() },
    /** The current runtime generation's dispatcher, which the stub's pages and `/ui` door enter (section 20.7). */
    val door: () -> io.panelassistant.android.ManageDoor? = { null },
    /** Act on one channel's stored value and report it to Home Assistant, after a write made outside its command. */
    val storedOutsideCommand: (String) -> Unit = {},
)

/** What the HTTP surface drives on the panel's screen owner. */
internal class ServerDisplayInputs(
    // EFFECTIVE backlight (sysfs actual_brightness via BrightnessController, cached) — the sensors
    // endpoint + Live-state row report what the hardware is doing, not just the Android setting.
    val effectiveBrightness: () -> Int = { -1 },
    /** The panel's screen is dark, by the app's own off or by Android's. */
    val screenOff: () -> Boolean = { false },
    /** Android's own display sleeps, so a capture would give a blank picture; with only the backlight off it does not. */
    val displayAsleep: () -> Boolean = { false },
    // A Panel Assistant entry declared on its status poll that it owns the ha-paneld update entity.
    // One read-only Android power assessment shared by every user and diagnostic surface.
    val powerSafety: () -> PowerSafetyAssessment,
    // Uncached harmless direct-root capability probe. Explicit acknowledgement and repair paths only;
    // passive rendering derives capability from the bounded management snapshot instead.
    val freshPowerSafetyRepairCapability: () -> PowerRepairCapability = { PowerRepairCapability.DEGRADED },
    // Explicit repair only. Per-step readback decides whether the result is complete.
    val onRepairPowerSafety: () -> PowerSafetyRepairResult,
    val autoBrightnessHttpApi: AutoBrightnessHttpApi = AutoBrightnessHttpApi.UNAVAILABLE,
    val autoSleepHttpApi: AutoSleepHttpApi = AutoSleepHttpApi.UNAVAILABLE,
)
