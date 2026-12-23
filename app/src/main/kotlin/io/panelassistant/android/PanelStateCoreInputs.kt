package io.panelassistant.android

import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.BootChimeController
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.CpuController
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.VolumeController
import io.panelassistant.android.control.WifiDiagnosticDemand
import io.panelassistant.android.control.WifiDiagnosticSnapshot
import io.panelassistant.android.control.WifiOutageCounts
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.ZigbeeHealthSnapshot
import io.panelassistant.android.hardware.LedController
import io.panelassistant.android.metrics.PanelMetrics
import io.panelassistant.android.metrics.RoomClimate
import io.panelassistant.android.sensors.AndroidBatteryTelemetry
import io.panelassistant.android.state.StateConverger.Observation

/** What the state core reads from the panel's screen owner. */
internal class StateDisplayInputs(
    val brightness: BrightnessController,
    val screen: ScreenController,
    // Service-owned auto-sleep policy projection.
    val autoSleepActivity: () -> AutoSleepActivitySnapshot = { AutoSleepActivitySnapshot() },
)

/** What the state core reads from the panel's system controls. */
internal class StateControlInputs(
    val led: LedController,
    // Service-owned + injected so a runtime rebuild (reconfigure) can never orphan a running effect loop.
    val ledEffect: LedEffectController,
    val volume: VolumeController,
    val system: SystemController,
    val bootChime: BootChimeController,
    val zigbee: ZigbeeController,
    val relay: RelayController,
    val cpu: CpuController,
    val adb: AdbController,
    val zigbeeHealth: () -> ZigbeeHealthSnapshot = { ZigbeeHealthSnapshot() },
    val usbDebugging: () -> Observation.Reportable = { Observation.Unavailable },
)

/** What the state core reads from the panel's voice and audio owner. */
internal class StateAudioInputs(
    // The panel's media player, or null when the profile declares no speaker: the native `media`
    // channel is then stated unsupported rather than described.
    val media: io.panelassistant.android.media.PanelMediaPlayer? = null,
    // Whether this runtime generation offers a microphone (profile or Android, proven or not), as the command
    // dispatcher's gate reads it; without one the microphone mute channel is stated unsupported.
    val microphoneOffered: Boolean = false,
)

/** What the state core reads from the panel's sensors and Wi-Fi diagnostics. */
internal class StateSensorInputs(
    val hasProximity: Boolean,
    val hasTemperature: Boolean,
    val hasHumidity: Boolean,
    // Live light-sensor answer: true described, false settled absent, null left out until it settles.
    val lightChannel: () -> Boolean? = { true },
    val wifiDiagnostics: (WifiDiagnosticDemand) -> WifiDiagnosticSnapshot = { WifiDiagnosticSnapshot() },
    val wifiOutages: () -> WifiOutageCounts? = { null },
    val learnedProximityEligibility: () -> Boolean = { false },
    // Learned proximity once it is settled; null while the calibration is still loading or has closed, so a
    // transient false is never stated to Home Assistant as a panel without the sensor.
    val learnedProximityState: () -> Boolean? = { null },
    val battery: AndroidBatteryTelemetry? = null,
    val roomClimate: () -> RoomClimate? = { PanelMetrics.shared.roomClimate() },
)
