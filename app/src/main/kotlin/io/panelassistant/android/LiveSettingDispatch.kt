package io.panelassistant.android

import io.panelassistant.android.config.ChannelOption
import io.panelassistant.android.config.SettingSpec
import io.panelassistant.android.config.SettingType
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.control.ControlApplyOutcome
import io.panelassistant.android.control.NavbarModeApplyOutcome
import io.panelassistant.android.control.NavbarModeApplyStatus
import io.panelassistant.android.panelassistant.CommandValue
import java.util.concurrent.CompletableFuture
import kotlin.math.roundToInt

/** Independent, production-used map from registry live keys to their concrete dispatcher effect owner.
 * Keeping dispatch exhaustive over this enum means a newly declared live setting cannot acquire HTTP
 * and remote-command classification merely because both classifications derive from the same registry flag. */
internal enum class LiveSettingEffectOwner(val settingKey: String) {
    WAKE_ON_WAVE("wake_on_wave"),
    AUTO_SLEEP("auto_sleep"),
    PRESENCE_MODE(PresenceMode.KEY),
    PREVENT_IDLE_DIM("prevent_idle_dim"),
    WATCHDOG("watchdog_enabled"),
    KIOSK("kiosk_lock"),
    BOOT_CHIME("silence_boot_chime"),
    AUTO_BRIGHTNESS("auto_brightness"),
    TOUCH_SOUND("touch_sound"),
    VOICE("voice_enabled"),
    MICROPHONE_MUTE("microphone_mute"),
    NETWORK_ADB("network_adb"),
    ADB_KEEP_OFF("adb_keep_off"),
    USB_ADB_PERSIST("usb_adb_persist"),
    ZIGBEE("zigbee_router"),
    ZIGBEE_SUPERVISION(SettingsRegistry.ZIGBEE_SUPERVISION_KEY),
    BLUETOOTH_PROXY("bluetooth_proxy"),
    AUTO_BRIGHTNESS_MINIMUM("auto_brightness_minimum_percent"),
    AUTO_BRIGHTNESS_MAXIMUM("auto_brightness_maximum_percent"),
    AUTO_BRIGHTNESS_RESPONSE("auto_brightness_response_percent"),
    AUTO_BRIGHTNESS_HA_ENTITY("auto_brightness_ha_entity"),
    CPU_GOVERNOR("cpu_governor"),
    NAVBAR("navbar_mode"),
    HOME_DASHBOARD("home_dashboard"),
    HA_AREA_PUBLISH_ONLY("ha_area"),
    HA_TIME_SYNC(SettingsRegistry.HA_TIME_SYNC_KEY),
    FIRMWARE_LOG_RECORDER(SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY),
    DASHBOARD_THEME("dashboard_theme"),
    IDLE_RETURN("dashboard_idle_return_min"),
    DASHBOARD_FULLSCREEN("dashboard_fullscreen"),
    AUTO_SLEEP_TOUCH_DELAY("auto_sleep_touch_delay_seconds"),
    ROOM_LIGHTS_PRESENCE(ROOM_LIGHTS_PRESENCE_KEY),
    ROOM_NOISE_SENSOR("room_noise_sensor"),
    ADAPTIVE_VOLUME("adaptive_volume"),
    ADAPTIVE_VOLUME_QUIET("adaptive_volume_quiet_percent"),
    ;

    companion object {
        private val bySettingKey = entries.associateBy(LiveSettingEffectOwner::settingKey)
        internal val settingKeys: Set<String> = bySettingKey.keys

        fun requireFor(key: String): LiveSettingEffectOwner =
            bySettingKey[key] ?: error("live setting declared without a dispatcher: $key")
    }
}

/**
 * The complete remote command surface (Panel Assistant) for registry-backed live
 * settings, keyed by command channel.
 *
 * This is deliberately narrower than [LiveSettingEffectOwner]: HTTP can apply adaptive-brightness
 * tuning/source fields, while `ha_area` is followed by server-owned HA registry work and its dispatcher
 * owner is intentionally publish-only. The wildcard subscription must not turn those HTTP-only/no-op
 * owners into undocumented remote writers.
 */
internal val externalLiveSettingOwners: Map<String, String> = linkedMapOf(
    "cpu_governor" to "cpu_governor",
    "network_adb" to "network_adb",
    "home_dashboard" to "home_dashboard",
    "navbar" to "navbar_mode",
    "presence" to PresenceMode.KEY,
    "wake_on_wave" to "wake_on_wave",
    "auto_sleep" to "auto_sleep",
    "touch_sound" to "touch_sound",
    "watchdog" to "watchdog_enabled",
    "kiosk_lock" to "kiosk_lock",
    "silence_boot_chime" to "silence_boot_chime",
    "prevent_idle_dim" to "prevent_idle_dim",
    "zigbee_router" to "zigbee_router",
    "bluetooth_proxy" to "bluetooth_proxy",
    "auto_brightness" to "auto_brightness",
    "auto_brightness_maximum_percent" to "auto_brightness_maximum_percent",
    "dashboard_theme" to "dashboard_theme",
    "dashboard_idle_return" to "dashboard_idle_return_min",
    "dashboard_fullscreen" to "dashboard_fullscreen",
    "auto_sleep_touch_delay" to "auto_sleep_touch_delay_seconds",
    "room_lights_presence" to ROOM_LIGHTS_PRESENCE_KEY,
    "room_noise_sensor" to "room_noise_sensor",
    "adaptive_volume" to "adaptive_volume",
    "adaptive_volume_quiet" to "adaptive_volume_quiet_percent",
    "microphone_mute" to "microphone_mute",
)

/**
 * The key a *failed* external command must still supersede, or null.
 *
 * A handler that persists intent before actuating leaves newer durable truth behind even when the
 * actuation then fails — and that failure throws straight past the supersession step that normally
 * retires the older queued HTTP value. Left alone, startup replay commits the stale HTTP value over the
 * newer external one, inverting last-write-wins on the durable setting.
 *
 * Both arguments are required to agree. [committedKey] alone would let a key committed by an earlier
 * dispatch retire a pending value the current command never touched, and [commandKey] alone would retire
 * one for a command that threw before committing anything — an unauthorized or refused command must
 * leave HTTP intent exactly where it was.
 */
internal fun supersededKeyAfterFailedDispatch(commandKey: String?, committedKey: String?): String? =
    commandKey?.takeIf { it == committedKey }

/** Resolve a remote command channel to the same registry key used by HTTP live application. */
internal fun externalLiveSettingKey(channel: String): String? = externalLiveSettingOwners[channel]

private val settingChannels: Map<String, String> = externalLiveSettingOwners.entries.associate { (channel, key) -> key to channel }

/**
 * The command-queue key a setting conflates under, whichever door it arrived through: its channel when Panel
 * Assistant can command it, else its own registry key, which no channel shares (protocol section 20.2,
 * "Conflation"). One key per setting makes queue order the order its values are stored in.
 */
internal fun settingConflationKey(key: String): String = settingChannels[key] ?: key

/**
 * The concrete live-setting owners. [PanelCommandDispatcher] implements these methods itself, so production has no
 * second key-to-method adapter that can be swapped independently of the behaviour tested by the router.
 */
internal interface LiveSettingHandlers {
    fun handleWakeOnWave(on: Boolean)
    fun handleAutoSleep(on: Boolean)
    fun handlePresenceMode(option: ChannelOption)
    fun handlePreventIdleDim(on: Boolean)
    fun handleWatchdog(on: Boolean)
    fun handleBluetoothProxy(on: Boolean)
    fun handleKiosk(on: Boolean)
    fun handleSilenceBootChime(on: Boolean)
    fun handleAutoBright(on: Boolean)
    fun handleTouchSound(on: Boolean)
    fun handleVoiceEnabled(on: Boolean)
    fun handleMicrophoneMute(on: Boolean)
    fun handleNetAdb(on: Boolean)
    fun handleAdbKeepOff(on: Boolean, previousValue: String? = null)
    fun handleUsbAdbPersist(on: Boolean)
    fun handleZigbee(on: Boolean)
    fun handleZigbeeSupervision(on: Boolean)
    fun handleAutoBrightnessMaximum(percent: Int)
    fun handleAutoBrightnessMinimum(percent: Int)
    fun handleAutoBrightnessSensitivity(percent: Int)
    fun handleAutoBrightnessHaEntity(entityId: String)
    fun handleCpuGov(option: ChannelOption)
    fun handleNavbar(option: ChannelOption)
    fun handleHomeDashboard(payload: String, previousValue: String? = null)
    fun handleHaAreaPublishOnly()
    /** The clock worker reads durable intent before each write, without a network rebuild. */
    fun handleHaTimeSync(on: Boolean) {}
    fun handleStopFirmwareLogRecorder(on: Boolean)
    fun handleDashboardTheme(option: ChannelOption)
    fun handleIdleReturn(minutes: Int)
    fun handleDashboardFullscreen(on: Boolean)
    fun handleAutoSleepTouchDelay(seconds: Int)
    fun handleRoomLightsPresence(on: Boolean)
    fun handleRoomNoiseSensor(on: Boolean)
    fun handleAdaptiveVolume(on: Boolean)
    fun handleAdaptiveVolumeQuiet(percent: Int)
}

/** [this] as the kind [T] the [target] takes; any other kind is refused as an invalid value. */
internal inline fun <reified T : CommandValue> CommandValue.expect(target: String): T =
    requireNotNull(this as? T) { "$target does not take ${this::class.simpleName}" }

/**
 * The typed value of a registry-normalized [normalized] string, as the HTTP config route, the :8888 form and
 * the live-setting journal carry it: a switch, an integer, the option whose label it names, or text. Throws
 * when the string does not fit [spec].
 */
internal fun liveSettingValue(spec: SettingSpec, normalized: String): CommandValue {
    val options = spec.ha?.facts?.options
    return when {
        spec.type == SettingType.BOOL -> CommandValue.Switch(
            requireNotNull(SettingValue.parseBool(normalized)) { "${spec.key} requires a normalized boolean" },
        )
        spec.type == SettingType.INT -> CommandValue.Quantity(normalized.toInt().toDouble())
        spec.type == SettingType.ENUM && options != null -> CommandValue.Option(
            // Most selects store the option's label; presence stores its code.
            requireNotNull(options.firstOrNull { it.label.equals(normalized, ignoreCase = true) || it.code == normalized }) {
                "${spec.key} has no option $normalized"
            },
        )
        else -> CommandValue.Text(normalized)
    }
}

/** Route one typed setting value to exactly one typed effect handler. */
internal fun dispatchLiveSetting(
    key: String,
    value: CommandValue,
    previousValue: String? = null,
    handlers: LiveSettingHandlers,
) {
    fun on() = value.expect<CommandValue.Switch>(key).on
    fun integer(): Int {
        val number = value.expect<CommandValue.Quantity>(key).value
        val spec = requireNotNull(SettingsRegistry.spec(key))
        require(spec.type == SettingType.INT && number.isFinite()) { "$key requires a finite integer setting" }
        // Match Configure's whole-number rounding, then use the setting's ordinary validation.
        val validated = SettingValue.validate(spec, number.roundToInt().toString())
        require(validated is Validation.Ok) { (validated as Validation.Bad).reason }
        return validated.normalized.toInt()
    }
    fun text() = value.expect<CommandValue.Text>(key).text
    fun option() = value.expect<CommandValue.Option>(key).option
    when (LiveSettingEffectOwner.requireFor(key)) {
        LiveSettingEffectOwner.WAKE_ON_WAVE -> handlers.handleWakeOnWave(on())
        LiveSettingEffectOwner.AUTO_SLEEP -> handlers.handleAutoSleep(on())
        LiveSettingEffectOwner.PRESENCE_MODE -> handlers.handlePresenceMode(option())
        LiveSettingEffectOwner.PREVENT_IDLE_DIM -> handlers.handlePreventIdleDim(on())
        LiveSettingEffectOwner.WATCHDOG -> handlers.handleWatchdog(on())
        LiveSettingEffectOwner.KIOSK -> handlers.handleKiosk(on())
        LiveSettingEffectOwner.BOOT_CHIME -> handlers.handleSilenceBootChime(on())
        LiveSettingEffectOwner.AUTO_BRIGHTNESS -> handlers.handleAutoBright(on())
        LiveSettingEffectOwner.TOUCH_SOUND -> handlers.handleTouchSound(on())
        LiveSettingEffectOwner.VOICE -> handlers.handleVoiceEnabled(on())
        LiveSettingEffectOwner.MICROPHONE_MUTE -> handlers.handleMicrophoneMute(on())
        LiveSettingEffectOwner.NETWORK_ADB -> handlers.handleNetAdb(on())
        LiveSettingEffectOwner.ADB_KEEP_OFF -> handlers.handleAdbKeepOff(on(), previousValue)
        LiveSettingEffectOwner.USB_ADB_PERSIST -> handlers.handleUsbAdbPersist(on())
        LiveSettingEffectOwner.ZIGBEE -> handlers.handleZigbee(on())
        LiveSettingEffectOwner.ZIGBEE_SUPERVISION -> handlers.handleZigbeeSupervision(on())
        LiveSettingEffectOwner.BLUETOOTH_PROXY -> handlers.handleBluetoothProxy(on())
        LiveSettingEffectOwner.AUTO_BRIGHTNESS_MINIMUM -> handlers.handleAutoBrightnessMinimum(integer())
        LiveSettingEffectOwner.AUTO_BRIGHTNESS_MAXIMUM -> handlers.handleAutoBrightnessMaximum(integer())
        LiveSettingEffectOwner.AUTO_BRIGHTNESS_RESPONSE -> handlers.handleAutoBrightnessSensitivity(integer())
        LiveSettingEffectOwner.AUTO_BRIGHTNESS_HA_ENTITY -> handlers.handleAutoBrightnessHaEntity(text())
        LiveSettingEffectOwner.CPU_GOVERNOR -> handlers.handleCpuGov(option())
        LiveSettingEffectOwner.NAVBAR -> handlers.handleNavbar(option())
        LiveSettingEffectOwner.HOME_DASHBOARD -> handlers.handleHomeDashboard(text(), previousValue)
        LiveSettingEffectOwner.HA_AREA_PUBLISH_ONLY -> handlers.handleHaAreaPublishOnly()
        LiveSettingEffectOwner.HA_TIME_SYNC -> handlers.handleHaTimeSync(on())
        LiveSettingEffectOwner.FIRMWARE_LOG_RECORDER -> handlers.handleStopFirmwareLogRecorder(on())
        LiveSettingEffectOwner.DASHBOARD_THEME -> handlers.handleDashboardTheme(option())
        LiveSettingEffectOwner.IDLE_RETURN -> handlers.handleIdleReturn(integer())
        LiveSettingEffectOwner.DASHBOARD_FULLSCREEN -> handlers.handleDashboardFullscreen(on())
        LiveSettingEffectOwner.AUTO_SLEEP_TOUCH_DELAY -> handlers.handleAutoSleepTouchDelay(integer())
        LiveSettingEffectOwner.ROOM_LIGHTS_PRESENCE -> handlers.handleRoomLightsPresence(on())
        LiveSettingEffectOwner.ROOM_NOISE_SENSOR -> handlers.handleRoomNoiseSensor(on())
        LiveSettingEffectOwner.ADAPTIVE_VOLUME -> handlers.handleAdaptiveVolume(on())
        LiveSettingEffectOwner.ADAPTIVE_VOLUME_QUIET -> handlers.handleAdaptiveVolumeQuiet(integer())
    }
}

/**
 * A live-setting handler failed because this panel has no path to the hardware at all.
 *
 * The classification is thrown rather than returned because the command dispatcher between the handler
 * and the live-setting journal reports one boolean per command. Throwing carries the distinction across
 * that boundary without giving every command a typed result it has no use for; on the plain
 * command path, where nothing is journalled, it is an ordinary failure.
 */
internal class LiveSettingUnavailableException(val key: String) :
    IllegalStateException("$key has no apply path on this hardware")

/** Fail a handler while preserving whether the attempt found no path at all. */
internal fun requireControlApplied(
    key: String,
    outcome: io.panelassistant.android.control.ControlApplyOutcome,
    message: () -> String,
) {
    when (outcome) {
        io.panelassistant.android.control.ControlApplyOutcome.APPLIED -> Unit
        io.panelassistant.android.control.ControlApplyOutcome.UNAVAILABLE ->
            throw LiveSettingUnavailableException(key)
        io.panelassistant.android.control.ControlApplyOutcome.FAILED -> error(message())
    }
}

internal fun liveSettingApplyResult(
    result: CommandQueue.RunResult,
    unavailable: () -> Boolean = { false },
): LiveSettingApplyResult = when {
    result.admission == CommandQueue.Admission.CLOSED ||
        result.admission == CommandQueue.Admission.REJECTED ->
        LiveSettingApplyResult.DEFERRED
    result.execution == CommandQueue.Execution.PENDING ->
        LiveSettingApplyResult.DEFERRED
    result.execution == CommandQueue.Execution.SUCCEEDED ->
        LiveSettingApplyResult.APPLIED
    // A newer value for the same setting, from any origin, was admitted under the same conflation key and
    // ran in this one's place: nothing of this value remains to apply or replay.
    result.execution == CommandQueue.Execution.SUPERSEDED ->
        LiveSettingApplyResult.APPLIED
    // Only a handler that ran and failed can report unavailability. Superseded and never-admitted work
    // observed no hardware at all, so it stays an ordinary retryable failure whatever the flag says.
    result.execution == CommandQueue.Execution.FAILED && unavailable() ->
        LiveSettingApplyResult.UNAVAILABLE
    else -> LiveSettingApplyResult.FAILED
}

internal fun liveSettingApplication(
    result: CommandQueue.RunResult,
    unavailable: () -> Boolean = { false },
): LiveSettingApplication {
    val initial = liveSettingApplyResult(result, unavailable)
    if (result.execution != CommandQueue.Execution.PENDING) {
        return LiveSettingApplication.immediate(initial)
    }
    return LiveSettingApplication(initial) { observer ->
        result.observeLateCompletion { terminal ->
            observer(
                liveSettingApplyResult(
                    CommandQueue.RunResult(result.admission, terminal),
                    unavailable,
                ),
            )
        }
    }
}

internal fun applyAutoSleepSetting(
    desired: Boolean,
    write: (Boolean) -> AutoSleepWriteResult,
    onCommitted: (Boolean) -> Unit,
) {
    when (write(desired)) {
        AutoSleepWriteResult.UNCHANGED -> Unit
        AutoSleepWriteResult.COMMITTED -> onCommitted(desired)
        AutoSleepWriteResult.FAILED -> error("auto_sleep setting commit failed")
    }
}

/** Kiosk ON is durable only after privileged actuation accepts it; OFF remains fail-safe and retryable. */
internal fun applyAcknowledgedKioskSetting(
    on: Boolean,
    actuate: (Boolean) -> Boolean,
    persist: (Boolean) -> Boolean,
    reconcile: () -> Unit,
): Boolean {
    if (on) {
        if (!runCatching { actuate(true) }.getOrDefault(false)) return false
        if (!runCatching { persist(true) }.getOrDefault(false)) {
            // Actuation owns a durable recovery marker. Roll back local enforcement and retry
            // uncertain platform cleanup without ever acknowledging an ON that config did not commit.
            // SharedPreferences may update its in-memory map even when commit() reports disk failure,
            // so explicitly restore OFF before cleanup as well as returning a failed acknowledgement.
            runCatching { persist(false) }
            runCatching { actuate(false) }
            return false
        }
    } else {
        // OFF is fail-safe: persistence failure must never prevent local/persistent cleanup.
        val persisted = runCatching { persist(false) }.getOrDefault(false)
        runCatching { actuate(false) }
        // Report whatever is stored now: an OFF stored ahead of this command may have landed even if this write did not.
        runCatching(reconcile)
        return persisted
    }
    runCatching(reconcile)
    return true
}

/**
 * voice_enabled ON is durable only once [commit] (the durable [io.panelassistant.android.Config.
 * commitVoiceEnabled], never the fire-and-forget async write) accepts it AND the live runtime generation
 * has a microphone; [reconcile] runs on every path — success, capability refusal, or commit failure —
 * so the voice_enabled channel is never left echoing a value nothing actually took effect for, whether
 * that is a stale reported ON from before a profile switch removed the capability, or an in-memory
 * SharedPreferences value that changed even though its commit() reported failure (the same hazard
 * [applyAcknowledgedKioskSetting] guards against). A `false` return means the caller must report the
 * request as failed/refused rather than applied — see handleVoiceEnabled.
 */
internal fun applyAcknowledgedVoiceEnabled(
    on: Boolean,
    hasMicrophone: Boolean,
    commit: (Boolean) -> Boolean,
    reconcile: () -> Unit,
): Boolean {
    if (on && !hasMicrophone) {
        runCatching(reconcile)
        return false
    }
    if (!runCatching { commit(on) }.getOrDefault(false)) {
        runCatching(reconcile)
        return false
    }
    runCatching(reconcile)
    return true
}

/** Camera OFF is always immediate. Camera ON is admitted only on a camera-capable profile and only
 * after the local approval broker accepts the exact request. The caller performs no state mutation
 * until this function returns, so a missing capability or pending/refused approval cannot pre-arm a
 * hidden camera setting. */
internal fun requireCameraEnableAdmission(
    on: Boolean,
    hasCamera: Boolean,
    authorize: () -> Unit,
) {
    if (!on) return
    check(hasCamera) { "this panel has no camera capability" }
    authorize()
}

internal fun applyAcknowledgedNavbarMode(
    payload: String,
    previousMode: String,
    actuate: (String) -> CompletableFuture<NavbarModeApplyOutcome>,
    rollback: (expectedMode: String, previousMode: String) -> CompletableFuture<NavbarModeApplyOutcome>,
    persist: (String) -> Boolean,
    reconcile: () -> Unit,
    timeoutMs: Long = NAVBAR_ACK_TIMEOUT_MS,
) {
    fun await(
        future: CompletableFuture<NavbarModeApplyOutcome>,
        label: String,
    ): NavbarModeApplyOutcome = try {
        future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (failure: Exception) {
        throw IllegalStateException("navbar $label acknowledgement failed", failure)
    }

    val outcome = try {
        await(actuate(payload), "actuation")
    } catch (failure: IllegalStateException) {
        // Conditional rollback supersedes this request only if it is still the controller's latest
        // desired mode. A newer HTTP or Home Assistant request remains authoritative and returns SUPERSEDED here.
        runCatching { await(rollback(payload, previousMode), "timeout rollback") }
        throw failure
    }
    check(outcome.status == NavbarModeApplyStatus.APPLIED) {
        "navbar transition ${outcome.status.name.lowercase()}"
    }
    val persisted = runCatching { persist(outcome.mode) }.getOrDefault(false)
    if (!persisted) {
        val restored = await(rollback(outcome.mode, previousMode), "persistence rollback")
        check(restored.status == NavbarModeApplyStatus.APPLIED ||
            restored.status == NavbarModeApplyStatus.SUPERSEDED
        ) { "navbar persistence failed and rollback ${restored.status.name.lowercase()}" }
        error("navbar persistence failed")
    }
    reconcile()
}

private const val NAVBAR_ACK_TIMEOUT_MS = 20_000L
