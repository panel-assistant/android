package io.panelassistant.android

import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.AutoBrightnessController
import io.panelassistant.android.control.BootChimeController
import io.panelassistant.android.control.FirmwareLogRecorder
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.ControlApplyOutcome
import io.panelassistant.android.control.CpuController
import io.panelassistant.android.control.NavbarController
import io.panelassistant.android.control.NavigateController
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.TouchSoundController
import io.panelassistant.android.control.VolumeController
import io.panelassistant.android.control.WatchdogController
import io.panelassistant.android.control.ZigbeeController

/** What commands drive on the panel's screen owner. */
internal class CommandDisplayInputs(
    val brightness: BrightnessController,
    val screen: ScreenController,
    // Optional service-owned adaptive-brightness engine.
    val autoBright: AutoBrightnessController,
    val onAutoBrightnessConfigChanged: () -> Unit = {},
    val onAutoSleepConfigChanged: (Boolean) -> Unit = {},
    // Re-reads an auto-sleep input (presence mode, touch delay) into the running controller, leaving any
    // pending Auto-sleep switch write alone.
    val onAutoSleepInputsChanged: () -> Unit = {},
    // Whether this panel has a Home Assistant Area, the check Configure makes before auto-sleep starts
    // following Home Assistant presence. Blocks on Home Assistant; called only for that transition.
    val haAreaAssigned: () -> Boolean = { false },
)

/** What commands drive on the panel's system controls. */
internal class CommandControlInputs(
    val navigate: NavigateController,
    val volume: VolumeController,
    val system: SystemController,
    // Soft on-screen navbar overlay (select: Off / Always on / Swipe reveal).
    val navbar: NavbarController,
    // App watchdog (switch): self-heals a dead/abandoned dashboard. Toggling restarts its poll loop.
    val watchdog: WatchdogController,
    val touchSound: TouchSoundController,
    val bootChime: BootChimeController,
    val firmwareLogRecorder: FirmwareLogRecorder,
    val zigbee: ZigbeeController,
    val relay: RelayController,
    val cpu: CpuController,
    val adb: AdbController,
    // The service-owned kiosk controller. Every kiosk change and its start-up recovery runs on this
    // dispatcher's worker, whichever door it came through, so they apply in the order they were asked for.
    val kioskApply: (Boolean) -> Boolean,
    val kioskRecover: (legacyMayBeActive: Boolean) -> Boolean,
    /** Whether the unlocked window after a start is over, before which All panels may not lock this panel. */
    val kioskEscapeOver: () -> Boolean,
    val onZigbeeExplicitRetry: () -> Unit = {},
    val onZigbeeSupervisionChanged: () -> Unit = {},
    val applyUsbAdbPersist: (Boolean) -> io.panelassistant.android.control.ControlApplyOutcome = {
        io.panelassistant.android.control.ControlApplyOutcome.UNAVAILABLE
    },
)

/** What commands drive on the panel's voice and audio owner. */
internal class CommandAudioInputs(
    // The profile-authoritative microphone capability, captured per runtime generation: a profile switch
    // already forces a fresh one. Gates the voice_enabled live-setting handler, which refuses ON without it,
    // and the microphone_mute handler, which refuses both ways without it.
    val hasMicrophone: Boolean = false,
    // The panel's media player, or null when the profile declares no speaker.
    val media: io.panelassistant.android.media.PanelMediaPlayer? = null,
    // Re-reads the room noise and adaptive-volume settings into the running monitor.
    val onRoomNoiseConfigChanged: () -> Unit = {},
)
