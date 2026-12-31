package io.panelassistant.android

import android.util.Log
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ChannelOption
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.ControlApplyOutcome
import io.panelassistant.android.control.DeviceCredentialRebootRefusalException
import io.panelassistant.android.control.KioskRefused
import io.panelassistant.android.control.LedCommandPolicy
import io.panelassistant.android.control.openForNetworkAdbOn
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCostOutcome
import io.panelassistant.android.metrics.FeatureCosts
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.HaTimeSyncStatus
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.security.SensitiveOperation
import io.panelassistant.android.state.StateConverger
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.LatestDispatcher
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.RetirableMutationGate
import io.panelassistant.android.util.submit
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/**
 * The panel's one ordered command authority for a network runtime generation, keyed by channel id.
 * Panel Assistant commands and managed and local settings writes all enter here,
 * run their handlers on one worker in admission order, and report through the [PanelStateCore].
 */
internal class PanelCommandDispatcher(
    private val config: Config,
    private val core: PanelStateCore,
    display: CommandDisplayInputs,
    controls: CommandControlInputs,
    private val hasProximity: Boolean,
    private val hasButtonBacklight: Boolean,
    /** The profile's key-backlight curve; the reported state stays the Home Assistant level. */
    private val buttonBacklightTransfer: io.panelassistant.android.hardware.TransferCurve =
        io.panelassistant.android.hardware.TransferCurve.Identity,
    audio: CommandAudioInputs,
    // Live profile/probe capability; null while enumeration is unsettled.
    private val hasCamera: () -> Boolean? = { false },
    // A camera switch commanded remotely performs the same actuation the HTTP reconfigure path performs,
    // so both routes converge on one owner rather than two.
    private val onCameraEnabledChanged: () -> Unit = {},
    // Home-dashboard commands change the automatic entity-learning ownership target. Notify only after
    // the normalized path is durably visible so the manager can hide/rebuild the correct subscription.
    private val onDashboardTargetChanged: () -> Unit = {},
    // Android's Back through the panel's live input route (InteractiveController.back); false when none acted.
    private val goBack: () -> Boolean = { false },
    private val restartApp: () -> Boolean,
    // Android's Recents through the same routes; false when none acted.
    private val goRecents: () -> Boolean = { false },
    /** Show the panel's identify overlay with this name; false when it could not be shown. */
    private val identify: (String) -> Boolean = { false },
    // A successfully executed remote setting is newer truth than any HTTP generation which timed out
    // ahead of it, even though their dispatcher conflation keys intentionally differ.
    private val onExternalSettingApplied: (String) -> Boolean = { true },
    // The root helper's command line, for the button backlight.
    private val helperSend: (String) -> String? = HelperClient::send,
    // The Bluetooth proxy follows its persisted switch; told after each committed change.
    private val onBluetoothProxyChanged: (offerPermissions: Boolean) -> Unit = {},
    // The named operations the HTTP routes register (protocol section 20.3), served by [manage].
    manageTable: ManageTable = ManageTable(),
    manageFamilies: Map<String, ManageFamily> = ManageFamilies.DEFAULT,
    // Where a command's outcome lines go; a test passes its own to read them.
    private val commandLog: CommandLog = CommandLog.Android,
) : LiveSettingHandlers, ManageDoor {
    private val brightness = display.brightness
    private val screen = display.screen
    private val autoBright = display.autoBright
    private val onAutoBrightnessConfigChanged = display.onAutoBrightnessConfigChanged
    private val onAutoSleepConfigChanged = display.onAutoSleepConfigChanged
    private val onAutoSleepInputsChanged = display.onAutoSleepInputsChanged
    private val haAreaAssigned = display.haAreaAssigned
    private val navigate = controls.navigate
    private val volume = controls.volume
    private val system = controls.system
    private val navbar = controls.navbar
    private val watchdog = controls.watchdog
    private val touchSound = controls.touchSound
    private val bootChime = controls.bootChime
    private val firmwareLogRecorder = controls.firmwareLogRecorder
    private val zigbee = controls.zigbee
    private val relay = controls.relay
    private val cpu = controls.cpu
    private val adb = controls.adb
    private val kioskApply = controls.kioskApply
    private val kioskEscapeOver = controls.kioskEscapeOver
    private val kioskRecover = controls.kioskRecover
    private val onZigbeeExplicitRetry = controls.onZigbeeExplicitRetry
    private val onZigbeeSupervisionChanged = controls.onZigbeeSupervisionChanged
    private val applyUsbAdbPersist = controls.applyUsbAdbPersist
    private val hasMicrophone = audio.hasMicrophone
    private val media = audio.media
    private val onRoomNoiseConfigChanged = audio.onRoomNoiseConfigChanged

    enum class Kind { LATEST, ACTION }

    private val lifecycle = RetirableMutationGate()
    private val operations = ManageOperations(manageTable, manageFamilies)

    /**
     * The one entry every door calls for a named read or command (protocol section 20.2): see
     * [ManageOperations.manage]. Channel commands keep [submit].
     */
    override fun manage(
        commandId: String,
        op: String,
        args: org.json.JSONObject,
        origin: CommandOrigin,
        blobs: ManageBlobs?,
        done: (ManageReply) -> Unit,
    ) = operations.manage(commandId, op, args, origin, blobs, done)

    /** Follow a subscription family (protocol section 20.4); see [ManageOperations.subscribe]. */
    override fun subscribe(family: String, origin: CommandOrigin, args: org.json.JSONObject, sink: ManageSink): ManageSubscription? =
        operations.subscribe(family, origin, args, sink)

    /** End every subscription [origin] holds, as its door does when the connection closes. */
    override fun onStopped(action: () -> Unit): AutoCloseable = operations.onStopped(action)

    override fun closeOrigin(origin: CommandOrigin) = operations.closeOrigin(origin)
    private val queue = CommandQueue(
        onQueueWait = { waitNanos ->
            FeatureCosts.registry.recordSynchronousElapsed(FeatureCostOperation.COMMAND_QUEUE_WAIT, waitNanos)
        },
    )
    // Relay/button-LED read-backs leave the command worker and coalesce latest-generation-wins, so a
    // burst costs one privileged read, and a late read-back can never report behind a newer command:
    // the generation predicate travels into the converger and is re-evaluated under its admission
    // lock, so an observation overtaken mid-flight is withdrawn instead of reported.
    // The scheduler is the RAW convergence pump, deliberately not a lifecycle-wrapped one: the wrapper
    // DROPS tasks after retirement, which would strand the gate's open feature-cost span. Every task
    // runs; cancellation lives inside reconcile, whose own gate no-ops after close().
    private val relayReadbackGate = CommandReadbackGate(
        schedule = { task -> StateConverger.dispatch(task) },
        readback = { key, stillCurrent -> core.reconcile(key, admit = stillCurrent) },
    )
    private val zigbeeActuation = ZigbeeActuationCoordinators.forController(zigbee)
    private val zigbeeLease = zigbeeActuation.activate()
    /** Orders every write of the router setting with the admission derived from it (switch, join, boot). */
    private val zigbeeIntentLock = Any()
    private val zigbeeWorker = LatestDispatcher.singleSlot<ZigbeeWant>(
        "zigbee-state", ::reconcileZigbeeDesired, coalesce = ZigbeeWant::then,
    )

    /** The router's desired state, and whether this run carries the owner's explicit Request join. */
    private data class ZigbeeWant(val on: Boolean, val join: Boolean = false) {
        // A join stays with the pending run through a later boot or switch ON; an OFF cancels it.
        fun then(next: ZigbeeWant) = ZigbeeWant(next.on, next.on && (next.join || join))
    }

    init {
        // A Zigbee gateway first seen live by a local pass gets the boot reconcile a connect once gave it.
        core.onCapabilitiesObserved = { observation ->
            if (!observation.previousLive.zigbee && observation.live.zigbee) reconcileZigbeeBoot()
        }
    }

    /**
     * The registry key whose newer external intent became durable during the dispatch running on this
     * thread, set by a handler that persists before it actuates.
     *
     * Thread-scoped rather than a plain field because HTTP live settings reach the same handlers through
     * the same queue: a shared field could be set by one path and read by another. [consume] clears it
     * on entry and exit, so a value can only ever describe the dispatch that is running.
     */
    private val externalIntentCommitted = ThreadLocal<String?>()

    /** The origin of the dispatch running on this thread; its approval key is the approval principal. */
    private val currentOrigin = ThreadLocal<CommandOrigin?>()
    /** The Keep ADB off epoch when the running native command was admitted. */
    private val admittedKeepOffEpoch = ThreadLocal<Long?>()

    /** Whether [channel] takes commands here, and how they queue: state conflates by channel, actions never. */
    fun kind(channel: String): Kind? = when {
        channel in STATE_CHANNELS -> Kind.LATEST
        channel in ACTION_CHANNELS -> Kind.ACTION
        indexedChannel(channel, "relay") -> Kind.LATEST
        indexedChannel(channel, "button_led") -> Kind.LATEST
        indexedChannel(channel, "output") -> Kind.LATEST
        else -> null
    }

    private fun indexedChannel(channel: String, prefix: String): Boolean =
        channel.startsWith(prefix) && channel.substring(prefix.length).toIntOrNull() in 1..MAX_DYNAMIC_COMMAND_INDEX

    /**
     * Run one channel command from [origin]. Stateful commands conflate by channel; reload and reboot use the
     * action queue. [done] receives exactly one result. The camera's on-panel approval binds to
     * [origin]'s approval key.
     */
    override fun submit(
        command: PanelAssistantCommand,
        origin: CommandOrigin,
        done: (PanelAssistantCommandResult) -> Unit,
    ) {
        val answered = java.util.concurrent.atomic.AtomicBoolean(false)
        val finish = { result: PanelAssistantCommandResult -> if (answered.compareAndSet(false, true)) done(result) }
        if (!lifecycle.isOpen()) {
            finish(PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED))
            return
        }
        if (command.channel == PanelStateCore.MEDIA_CHANNEL) return submitMediaCommand(command, finish)
        when (kind(command.channel)) {
            null -> return finish(PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_UNKNOWN_CHANNEL))
            Kind.ACTION, Kind.LATEST -> Unit
        }
        val keepOffEpoch = Config.adbKeepOffOnEpoch.get()
        val run = {
            val refusal = command.admit()
            if (refusal != null) {
                finish(refusal)
            } else if (command.channel == "reboot" && !system.canReboot() ||
                command.channel == "reload" && !system.canReloadDashboard(config.dashboardPackage)
            ) {
                finish(PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE))
            } else {
                admittedKeepOffEpoch.set(keepOffEpoch)
                try {
                    finish(panelAssistantCommandResult(consume(command.channel, command.value, origin.withRequestId(command.requestId ?: origin.requestId))))
                } finally {
                    admittedKeepOffEpoch.remove()
                }
            }
        }
        val onSkipped = { execution: CommandQueue.Execution ->
            finish(if (execution == CommandQueue.Execution.SUPERSEDED) {
                PanelAssistantCommandResult.Superseded
            } else {
                PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED)
            })
        }
        val admission = if (command.channel in ACTION_CHANNELS) {
            queue.submitAction(onSkipped, run)
        } else {
            queue.submitLatest(key = command.channel, onSkipped = onSkipped, command = run)
        }
        recordCommandAdmission(admission)
    }

    /**
     * The native-only `media` channel. Media commands run in order on the action queue rather than
     * conflating by channel: a mute must not replace a play still waiting to run.
     */
    private fun submitMediaCommand(command: PanelAssistantCommand, finish: (PanelAssistantCommandResult) -> Unit) {
        val player = media
            ?: return finish(PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_UNKNOWN_CHANNEL))
        val parsed = (command.value as? CommandValue.Media)?.command
            ?: return finish(PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE))
        val admission = queue.submitAction(
            onSkipped = { finish(PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED)) },
        ) {
            finish(
                command.admit() ?: if (player.command(parsed)) PanelAssistantCommandResult.Applied
                else PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED),
            )
        }
        recordCommandAdmission(admission)
    }

    private fun recordCommandAdmission(admission: CommandQueue.Admission) {
        when (admission) {
            CommandQueue.Admission.ACCEPTED -> Unit
            CommandQueue.Admission.COALESCED ->
                FeatureCosts.registry.recordCoalesced(FeatureCostOperation.COMMAND_DISPATCH)
            CommandQueue.Admission.REJECTED,
            CommandQueue.Admission.CLOSED ->
                FeatureCosts.registry.recordDropped(FeatureCostOperation.COMMAND_DISPATCH)
        }
        FeatureCosts.registry.setBacklog(
            FeatureCostOperation.COMMAND_DISPATCH,
            queue.pendingCount(),
        )
    }

    /** Returns the failure the command handler raised, already logged, or null when it applied. */
    private fun consume(channel: String, value: CommandValue, origin: CommandOrigin): Exception? {
        FeatureCosts.registry.setBacklog(
            FeatureCostOperation.COMMAND_DISPATCH,
            queue.pendingCount(),
        )
        val cost = FeatureCosts.registry.span(FeatureCostOperation.COMMAND_DISPATCH)
            .work(units = 1)
        externalIntentCommitted.remove()
        currentOrigin.set(origin)
        try {
            dispatch(channel, value)
            externalLiveSettingKey(channel)?.let { key ->
                check(onExternalSettingApplied(key)) { "failed to supersede pending HTTP setting $key" }
            }
            return null
        } catch (e: Exception) {
            cost.outcome(FeatureCostOutcome.FAILURE)
            if (e is SensitiveApprovalPendingException) {
                // A command held for the panel's own approval card is waiting, not failing: one info line,
                // without the stack. The requester is answered pending now and the final answer follows.
                commandLog.info("command ${origin.requestId.orEmpty()} from ${origin.approvalKey} waits for approval ${e.approvalId} on the panel ($channel)")
            } else {
                commandLog.warn("command ${origin.requestId.orEmpty()} from ${origin.approvalKey} failed on $channel", e)
            }
            // The handler may have made newer intent durable before failing to actuate it. Retire the
            // older queued HTTP value anyway — leaving it lets startup replay commit the stale value
            // over the newer one. Best-effort and logged: this is already the failure path, and a
            // second throw here would only replace one diagnosis with another.
            supersededKeyAfterFailedDispatch(externalLiveSettingKey(channel), externalIntentCommitted.get())
                ?.let { key ->
                    if (!onExternalSettingApplied(key)) {
                        Log.w(TAG, "failed to supersede pending HTTP setting $key after a failed command")
                    }
                }
            return e
        } finally {
            currentOrigin.remove()
            externalIntentCommitted.remove()
            cost.close()
        }
    }

    private fun dispatch(channel: String, value: CommandValue) {
        // Relay + button-LED channels are dynamic (relay1/…, button_led1/…) — match before the fixed set.
        if (channel.startsWith("relay")) {
            handleRelay(channel, value.expect<CommandValue.Switch>(channel).on); return
        }
        if (channel.startsWith("button_led")) {
            handleButtonLed(channel, value.expect<CommandValue.Switch>(channel).on); return
        }
        if (indexedChannel(channel, "output")) {
            handleOutput(channel, value.expect<CommandValue.Switch>(channel).on); return
        }
        if (channel == "dashboard_zoom" || channel == "auto_brightness_maximum_percent") {
            val number = value.expect<CommandValue.Quantity>(channel).value
            require(number == number.toInt().toDouble()) { "$channel requires a whole percentage" }
            if (channel == "dashboard_zoom") return handleDashboardZoom(number.toInt())
            if (core.automaticLightSource() != true) throw LiveSettingUnavailableException(channel)
        }
        // Every registry-declared live setting, whether it arrived remotely or over HTTP, reaches the same
        // exhaustive owner mapping. Action commands and non-live camera control remain below.
        externalLiveSettingKey(channel)?.let { key ->
            dispatchLiveSetting(key = key, value = value, handlers = this)
            return
        }
        when (channel) {
            "screen" -> handleScreen(value.expect(channel))
            "led" -> handleLed(value.expect(channel))
            "navigate" -> handleNavigate(value.expect<CommandValue.Text>(channel).text)
            "volume" -> handleVolume(value.expect<CommandValue.Quantity>(channel).value.toInt())
            "reload" -> {
                system.endDream()
                if (!system.reloadDashboard(config.dashboardPackage)) throw LiveSettingUnavailableException("reload")
            }
            "restart_app" -> {
                if (currentOrigin.get()?.isPanelAssistant != true || !core.canRestartApp(fresh = true) || !restartApp()) {
                    throw LiveSettingUnavailableException(channel)
                }
            }
            // Applied once the overlay is showing; the episode then ends on its own countdown or a touch.
            "identify" -> if (!identify(config.friendlyName)) throw LiveSettingUnavailableException(channel)
            // Kiosk lock keeps the panel on its dashboard, so neither leaves it while the lock is on.
            "android_settings" -> if (config.kioskLock || !system.launchAndroidSettings()) throw LiveSettingUnavailableException(channel)
            "launcher" -> if (config.kioskLock || !system.launchLauncher(config.launcherPackage)) throw LiveSettingUnavailableException(channel)
            "recents" -> if (config.kioskLock || !goRecents()) throw LiveSettingUnavailableException(channel)
            // Both keep the panel on its dashboard, so kiosk lock allows them.
            "dashboard" -> { system.endDream(); system.launchHome(config.dashboardPackage) }
            // The dashboard swallows Android's Back, so in front it goes to its own previous page or says it has none.
            "back" -> {
                if (screen.ensureOn() == io.panelassistant.android.control.WakeOutcome.ACTUATION_FAILED) {
                    throw LiveSettingUnavailableException("screen")
                }
                if (!((if (BuiltinDashboard.foreground) BuiltinDashboard.back() else null) ?: goBack())) {
                    throw LiveSettingUnavailableException(channel)
                }
            }
            "reboot" -> {
                system.requireRebootAllowed()
                if (!system.reboot()) throw LiveSettingUnavailableException("reboot")
            }
            "buttons" -> if (hasButtonBacklight) handleButtons(value.expect(channel))
            "camera_enabled" -> handleCameraEnabled(value.expect<CommandValue.Switch>(channel).on)
            "screen_off_timeout" -> handleScreenOffTimeout(value.expect<CommandValue.Quantity>(channel).value.toInt())
            else -> Log.d(TAG, "unhandled command channel $channel")
        }
    }

    private fun handleScreen(light: CommandValue.Light) {
        val command = io.panelassistant.android.control.ScreenCommandPolicy.parse(light, brightness.minVisibleLevel)
        if (!command.on) {
            val outcome = screen.sleep()
            core.publishScreenOff()
            if (outcome != io.panelassistant.android.control.SleepOutcome.APPLIED) throw ScreenSleepRefusalException()
            return
        }
        // Capture explicit intent before wake completion can reapply automatic control.
        command.brightness?.let {
            autoBright.noteExternalBrightness(it, io.panelassistant.android.control.BrightnessPreferenceOrigin.HOME_ASSISTANT)
        }
        // A bare ON on a lit panel changes nothing: ensureOn skips the wake path, whose brightness
        // fallback would otherwise restore a stale saved level on the brightness-zero route.
        val delivered = io.panelassistant.android.control.ScreenCommandPolicy.executeOn(
            command,
            ensureOn = { screen.ensureOn(command.brightness) },
            setBrightness = { level -> screen.applyExplicitBrightness(level, brightness::trySetBrightness) },
            commandedLevel = brightness::getCommanded,
            // An explicit level is the owner's and always kept; a bare ON's reading yields to an off that overtook it.
            noteLevel = if (command.brightness != null) screen::noteLevel else screen::noteObservedLevel,
            publish = core::publishScreenBrightness,
        )
        check(delivered) { "screen actuation failed; requested brightness not published" }
    }

    private fun handleLed(light: CommandValue.Light) {
        val desired = LedCommandPolicy.command(
            light,
            LedCommandPolicy.stored(
                config.lastLed,
                config.lastLedEffect,
                colorCapable = core.ledColorCapable,
                brightnessCapable = core.ledBrightnessCapable,
            ),
            colorCapable = core.ledColorCapable,
            brightnessCapable = core.ledBrightnessCapable,
        )
        // Persist user intent even when hardware is temporarily unreachable so reconnect can retry it,
        // but clear observation authority before exposing the new desired state.
        val accepted = core.actuateLed {
            config.lastLed = desired.storedColor()
            config.lastLedEffect = desired.storedEffect()
            desired
        }
        if (!accepted) throw LiveSettingUnavailableException("led")
    }

    override fun handleWakeOnWave(on: Boolean) {
        if (!hasProximity) {
            Log.w(TAG, "ignoring wake_on_wave command without a proximity source")
            throw LiveSettingUnavailableException("wake_on_wave")
        }
        // The switch only shows whether the wave does something: a command it already matches keeps the wave's action.
        if (on != config.wakeOnWave) config.setWakeOnWave(on)
        core.reconcile("wake_on_wave")
    }

    override fun handleAutoSleep(on: Boolean) {
        requireHaPresenceAdmission(on, config.presenceMode.wire)
        applyAutoSleepSetting(on, config::setAutoSleep, onAutoSleepConfigChanged)
        core.reconcile("auto_sleep")
    }

    override fun handlePresenceMode(option: ChannelOption) {
        val spec = requireNotNull(SettingsRegistry.spec(PresenceMode.KEY))
        // The registry's own option gate, as Configure applies it: the sensor modes need a proximity sensor.
        if (spec.optionRequires[option.code]?.invoke(Capabilities(hasProximity = hasProximity)) == false) {
            core.reconcile("presence")
            throw LiveSettingUnavailableException("presence")
        }
        requireHaPresenceAdmission(config.autoSleep, option.code)
        check(config.commitRaw(spec, option.code)) { "presence mode could not be persisted" }
        onAutoSleepInputsChanged()
        core.reconcile("auto_sleep")
        core.reconcile("presence")
    }

    /** Configure's admission, for the same transition from Home Assistant: auto-sleep may start following
     *  Home Assistant presence only on a panel with an Area (`autoSleepRequiresHaAdmission`). */
    private fun requireHaPresenceAdmission(enabled: Boolean, source: String) {
        if (io.panelassistant.android.http.autoSleepRequiresHaAdmission(config.autoSleep, config.presenceMode.wire, enabled, source) &&
            !haAreaAssigned()
        ) {
            core.reconcile("auto_sleep")
            core.reconcile("presence")
            throw LiveSettingUnavailableException(if (source != config.presenceMode.wire) "presence" else "auto_sleep")
        }
    }

    override fun handlePreventIdleDim(on: Boolean) {
        check(config.commitRaw(config.specOf("prevent_idle_dim"), on.toString())) {
            "prevent_idle_dim intent could not be persisted"
        }
        // Durable from here: a failed actuation below must still retire an older queued HTTP value (as touch_sound).
        externalIntentCommitted.set("prevent_idle_dim")
        val timeout = brightness.applyPreventIdleDim(on, config)
        core.reconcile("prevent_idle_dim")
        core.reconcile("screen_off_timeout")
        if (!timeout.effective) {
            // observedMs < 0: WRITE_SETTINGS denied or the setting is unreadable, so there is no path.
            if (timeout.observedMs < 0) throw LiveSettingUnavailableException("prevent_idle_dim")
            error("screen timeout is ${timeout.observedMs}, not ${timeout.targetMs}")
        }
    }

    override fun handleTouchSound(on: Boolean) {
        // Persist the intent before actuating it, like every other live setting. The state channel now
        // reports the persisted value, so a change that only reached the controller would publish the old
        // value straight back and flip the switch in Home Assistant. The HTTP path has already committed
        // the same value through applyLiveSettingObserved, which makes this idempotent rather than
        // redundant: a command from Home Assistant reaches this handler without it.
        // The All panels value is stored after it took effect instead, so one that failed stays due (applyCentral).
        val central = config.isWritingCentral
        if (!central) {
            check(config.commitTouchSound(on)) { "touch sound intent could not be persisted" }
            // Durable from here, so a failed actuation below must not leave an older queued HTTP value alive
            // to be replayed over this one. The actuation throws past consumeCommand's ordinary supersession.
            externalIntentCommitted.set("touch_sound")
        }
        requireControlApplied("touch_sound", touchSound.apply(on)) { "touch sound transition failed" }
        if (central) check(config.commitTouchSound(on)) { "touch sound could not be persisted" }
        core.reconcile("touch_sound")
    }

    override fun handleBluetoothProxy(on: Boolean) {
        check(config.commitBluetoothProxy(on)) { "bluetooth proxy intent could not be persisted" }
        // Restores and queued settings use the same handler without a live command origin.
        onBluetoothProxyChanged(on && currentOrigin.get()?.isPanelAssistant == true)
        core.reconcile("bluetooth_proxy")
    }

    override fun handleWatchdog(on: Boolean) {
        check(config.commitWatchdogEnabled(on)) { "watchdog intent could not be persisted" }
        watchdog.apply(on)
        core.reconcile("watchdog")
    }

    // The voice assistant is a Home Assistant satellite through Panel Assistant, never a separate entity:
    // this handler is only the live-setting path the panel's own Configure page uses, and an ON on a
    // runtime generation without a microphone is refused.
    //
    // A refusal or a failed durable commit THROWS rather than returning silently. dispatchSetting runs
    // inside the HTTP live-setting path's command-dispatcher lane, whose exception handling is what
    // converts a thrown failure into LiveSettingApplyResult.FAILED — a silent return here previously let
    // both cases report execution SUCCEEDED, so a refused or unpersisted ON came back to the caller as
    // APPLIED. The decision itself is the pure, directly-testable applyAcknowledgedVoiceEnabled (mirrors
    // applyAcknowledgedKioskSetting), which always reconciles before reporting failure.
    override fun handleVoiceEnabled(on: Boolean) {
        if (on && !hasMicrophone) Log.w(TAG, "ignoring voice_enabled ON command without a microphone")
        val accepted = applyAcknowledgedVoiceEnabled(
            on = on,
            hasMicrophone = hasMicrophone,
            commit = config::commitVoiceEnabled,
            reconcile = {},
        )
        check(accepted) {
            if (on && !hasMicrophone) "this panel has no microphone capability"
            else "voice_enabled setting commit failed"
        }
    }

    /** The owner's microphone mute, from Home Assistant or the Configure page. A panel without a microphone has
     *  nothing to mute, so it refuses either way and stores nothing. */
    override fun handleMicrophoneMute(on: Boolean) {
        if (!hasMicrophone) {
            Log.w(TAG, "ignoring microphone_mute command without a microphone")
            throw LiveSettingUnavailableException("microphone_mute")
        }
        check(config.commitRaw(requireNotNull(SettingsRegistry.spec("microphone_mute")), on.toString())) {
            "microphone mute could not be persisted"
        }
        core.reconcile("microphone_mute")
    }

    override fun handleKiosk(on: Boolean) {
        // An ON stores itself only if no OFF was stored ahead of its command while it locked; else it rolls back.
        val offs = config.kioskOffsStoredAhead()
        val persist = { value: Boolean ->
            if (value) config.commitKioskOnUnlessOffStoredSince(offs) else config.commitKioskLock(false)
        }
        check(applyAcknowledgedKioskSetting(on, kioskApply, persist) { core.reconcile("kiosk_lock") }) {
            "kiosk setting was not durably acknowledged"
        }
    }

    /** The camera master switch as a command, from Home Assistant or a `/ui` frame. Enabling arms the camera and
     *  nothing more: Android still withholds the camera until somebody grants the permission at the panel, and a
     *  command waits for a local approval first. A settings write admitted under the owner's REST opt-in can set
     *  `camera_enabled` without that approval; on a private network that is the opt-in's trust. Disabling ends a
     *  live session immediately. */
    private fun handleCameraEnabled(on: Boolean) {
        requireCameraEnableAdmission(on, hasCamera() == true) {
            requireCameraApproval()
        }
        check(config.commitCameraEnabled(on)) { "camera switch could not be persisted" }
        // The same actuation the HTTP reconfigure path performs, so both routes converge on one owner.
        onCameraEnabledChanged()
        core.reconcile("camera_enabled")
    }

    override fun handleSilenceBootChime(on: Boolean) {
        val outcome = bootChime.apply(on, storeOnceApplied = config.isWritingCentral)
        // ON is persisted before the hardware write, so once durable it is newer truth than any queued HTTP
        // value, even when the write fails (as touch_sound).
        if (bootChime.isEnabled() == on) externalIntentCommitted.set("silence_boot_chime")
        requireControlApplied("silence_boot_chime", outcome) { "boot chime transition failed" }
        core.reconcile("silence_boot_chime")
    }

    override fun handleAutoBright(on: Boolean) {
        config.setAutoBrightness(on)
        autoBright.reapplyLatest()
        onAutoBrightnessConfigChanged()
        core.reconcile("auto_brightness")
    }

    override fun handleAutoBrightnessSensitivity(percent: Int) {
        config.setAutoBrightnessResponsePercent(percent)
        autoBright.reapplyLatest()
    }

    override fun handleAutoBrightnessMaximum(percent: Int) {
        val key = "auto_brightness_maximum_percent"
        val changed = config.synchronizedTransaction {
            // Configure and restore commit both bounds together before dispatching their live effects.
            if (config.autoBrightnessMaximumPercent == percent) return@synchronizedTransaction false
            val error = SettingsRegistry.automaticBrightnessBoundsError(
                mapOf(key to percent.toString()), config.autoBrightnessMinimumPercent, config.autoBrightnessMaximumPercent,
            )
            require(error == null) { error.orEmpty() }
            check(config.commitRaw(requireNotNull(SettingsRegistry.spec(key)), percent.toString()))
            true
        }
        if (currentOrigin.get() != null) {
            if (!changed) return
            externalIntentCommitted.set(key)
        }
        core.reconcile(key)
        autoBright.reapplyLatest()
    }

    override fun handleAutoBrightnessMinimum(percent: Int) {
        config.setAutoBrightnessMinimumPercent(percent)
        autoBright.reapplyLatest()
    }

    override fun handleAutoBrightnessHaEntity(entityId: String) {
        config.setAutoBrightnessHaEntity(entityId.trim().trim('"'))
        onAutoBrightnessConfigChanged()
        core.reconcile("auto_brightness_maximum_percent")
        autoBright.reapplyLatest()
    }

    // Button backlight (e.g. TPA10): a brightness-only light, driven via the root daemon's BTN command
    // (same daemon that owns the sysfs LED). Daemon calls are short blocking I/O — fine on this thread.
    private fun handleButtons(light: CommandValue.Light) {
        val level = if (!light.on) 0 else light.brightness ?: 255
        val applied = helperSend(buttonBacklightCommand(level, buttonBacklightTransfer)) == "OK"
        if (applied) config.lastButtonBacklight = level
        core.reconcile("buttons")
        if (!applied) throw LiveSettingUnavailableException("buttons")
    }

    // Zigbee router toggle (Sonoff NSPanel Pro). ON starts the guard supervisor (→ mosquitto +
    // zgateway, ensures Repeater role); OFF stops the guard + zstack, freeing the radio.
    //
    // The vendor lifecycle is slow — OFF blocks ~8s in the stop script, and ON's gateway spawns on the
    // guard's ~30s timer (tens of seconds before it answers) — so it must NOT run on the command worker
    // thread. We publish the commanded state optimistically, then reconcile to the real running state
    // on a background thread (polling for the slow ON) so HA ends up correct without stalling the command worker.
    override fun handleZigbee(on: Boolean) {
        if (on) onZigbeeExplicitRetry()
        synchronized(zigbeeIntentLock) {
            config.setZigbeeRouterEnabled(on) // persist desired state so it survives a reboot (boot-restore)
            // A saved OFF ends any open join look now: a later ON can coalesce it away before it is actuated.
            if (!on) zigbee.endJoinLook()
            admitZigbee(ZigbeeWant(on))
        }
    }

    override fun handleZigbeeSupervision(on: Boolean) {
        check(config.commitRaw(config.specOf(SettingsRegistry.ZIGBEE_SUPERVISION_KEY), on.toString())) {
            "zigbee_supervision intent could not be persisted"
        }
        onZigbeeSupervisionChanged()
    }

    /** User-initiated join retry from the local HTML UI. The persisted switch must already be ON;
     *  this reasserts Repeater mode through the same serialized actuator without spawning another guard. */
    fun requestZigbeeJoin(): Boolean {
        if (!lifecycle.isOpen() || !zigbeeRouterOn()) {
            Log.i(TAG, "zigbee join refused: ${if (lifecycle.isOpen()) "router switch off" else "app stopping"}")
            return false
        }
        onZigbeeExplicitRetry()
        // An OFF persisted since the check above was admitted after it: the join must not replace it.
        val admission = synchronized(zigbeeIntentLock) {
            if (zigbeeRouterOn()) admitZigbee(ZigbeeWant(on = true, join = true)) else null
        }
        Log.i(TAG, "zigbee join request ${admission?.name?.lowercase() ?: "refused: router switch turned off"}")
        return admission != null && admission != LatestDispatcher.Admission.CLOSED
    }

    private fun zigbeeRouterOn() = config.zigbeeRouterConfigured && config.zigbeeRouterEnabled

    // Boot/connect RECONCILE for the Zigbee router. Vendor firmware boot-starts the NSPanel Pro gateway
    // independently of us (and on 120P/3.7.1 the vendor guard CPU-spins), so we drive it to the user's
    // explicit choice on every connect: start it if they left it ON and nothing has; STOP it if they
    // turned it OFF (otherwise the vendor-started gateway returns each reboot). Gated on the switch having
    // been CONFIGURED — we never disable a stock vendor gateway by our default. Slow lifecycle off-thread.
    fun reconcileZigbeeBoot() {
        if (!core.capabilityShape.current().live.zigbee || !config.zigbeeRouterConfigured) return
        var state = zigbee.state() ?: return // An unreadable gateway is never proof of OFF.
        val status = zigbee.supervisionBootStatus(state)
        // If native SHUT_DOWN finished between ZIGBEESTATE and STATUS, guard_process.sh may now be gone.
        if (state.running && state.guardRunning &&
            (status == io.panelassistant.android.platform.HelperZigbeeSupervisionState.UNSUPPORTED ||
                status == io.panelassistant.android.platform.HelperZigbeeSupervisionState.IDLE)
        ) {
            state = zigbee.state() ?: return
        }
        // Read the intent after the slow reads, beside its writers, so a stale snapshot never queues.
        synchronized(zigbeeIntentLock) {
            val want = config.zigbeeRouterEnabled
            if (!zigbee.bootNeedsReconcile(want, state, status)) return
            admitZigbee(ZigbeeWant(want))
        }
    }

    private fun admitZigbee(want: ZigbeeWant): LatestDispatcher.Admission {
        val admission = zigbeeWorker.submit(want)
        when (admission) {
            LatestDispatcher.Admission.COALESCED ->
                FeatureCosts.registry.recordCoalesced(FeatureCostOperation.ZIGBEE_RECONCILE)
            LatestDispatcher.Admission.REJECTED, // unreachable for a single slot
            LatestDispatcher.Admission.CLOSED ->
                FeatureCosts.registry.recordDropped(FeatureCostOperation.ZIGBEE_RECONCILE)
            LatestDispatcher.Admission.ACCEPTED -> Unit
        }
        FeatureCosts.registry.setBacklog(FeatureCostOperation.ZIGBEE_RECONCILE, zigbeeWorker.pendingCount())
        return admission
    }

    private fun reconcileZigbeeDesired(want: ZigbeeWant) {
        val desired = want.on
        FeatureCosts.registry.setBacklog(FeatureCostOperation.ZIGBEE_RECONCILE, 0)
        val cost = FeatureCosts.registry.span(FeatureCostOperation.ZIGBEE_RECONCILE).work(units = 1)
        try {
            val execution = zigbeeActuation.executeIfCurrent(zigbeeLease) {
                // Containment persists OFF without queueing it, so a join that waited past it never searches.
                // A join's search, and its look at the gateway's answer, stop on an OFF, a stop or a newer runtime.
                val reconciled = zigbee.reconcile(
                    desired,
                    requestJoin = want.join && config.zigbeeRouterEnabled,
                    joinStillWanted = {
                        lifecycle.isOpen() && zigbeeActuation.isCurrent(zigbeeLease) && config.zigbeeRouterEnabled
                    },
                    current = {
                        lifecycle.isOpen() && zigbeeActuation.isCurrent(zigbeeLease) && config.zigbeeRouterEnabled == desired
                    },
                )
                if (desired && reconciled) for (i in 0 until 18) {
                    // A newer runtime generation or command is already authoritative. Stop waiting and
                    // release the shared actuator so its latest desired state can run after this one.
                    if (!lifecycle.isOpen() || !zigbeeActuation.isCurrent(zigbeeLease) ||
                        config.zigbeeRouterEnabled != desired || zigbee.running() != false
                    ) break
                    Thread.sleep(5_000)
                }
                reconciled to zigbee.running()
            }
            if (!execution.executed || !execution.currentAfter) {
                cost.outcome(FeatureCostOutcome.CANCELLED)
                return
            }
            val (reconciled, running) = requireNotNull(execution.value)
            if (!reconciled) cost.outcome(FeatureCostOutcome.FAILURE)
            if (lifecycle.isOpen()) {
                core.reconcile("zigbee_router")
                if (desired && reconciled) onZigbeeSupervisionChanged()
            }
            Log.i(TAG, "zigbee reconcile -> ${if (desired) "on" else "off"}; running=$running join=${want.join}")
        } catch (e: InterruptedException) {
            cost.outcome(FeatureCostOutcome.CANCELLED)
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            cost.outcome(FeatureCostOutcome.FAILURE)
            Log.w(TAG, "zigbee reconcile failed", e)
        } finally {
            cost.close()
        }
    }

    // On-board relay (Smatek S9E). Channel relay<N>.
    // The write runs here on the ordered command worker; the physical read-back goes through the
    // generation-guarded gate so bursts coalesce and a late read-back never publishes a superseded state.
    private fun handleRelay(channel: String, on: Boolean) {
        val n = channel.removePrefix("relay").toIntOrNull() ?: return
        if (!relayReadbackGate.command("relay$n") { relay.set(n, on) }) {
            throw LiveSettingUnavailableException(channel)
        }
    }

    // S9E button LED. Channel button_led<N> (N 1-based).
    private fun handleButtonLed(channel: String, on: Boolean) {
        val n = channel.removePrefix("button_led").toIntOrNull() ?: return
        if (!relayReadbackGate.command("button_led$n") { relay.ledSet(n - 1, on) }) {
            throw LiveSettingUnavailableException(channel)
        }
    }

    // Digital output on /dev/gpio_control (ZX-SMT156 IO-1/IO-2). Channel output<N> (N 1-based), read back
    // through the same generation-guarded gate as the relays.
    private fun handleOutput(channel: String, on: Boolean) {
        val n = channel.removePrefix("output").toIntOrNull() ?: return
        if (!relayReadbackGate.command("output$n") { relay.outputSet(n, on) }) {
            throw LiveSettingUnavailableException(channel)
        }
    }

    // CPU scaling governor (select). Quick su write; publishes the read-back governor.
    override fun handleCpuGov(option: ChannelOption) {
        check(cpu.setTier(option.label)) { "CPU governor transition failed" }
        core.reconcile("cpu_governor")
    }

    // Persistent network adb (switch). Restarts adbd to apply; that only affects adb, not the Panel Assistant session.
    override fun handleNetAdb(on: Boolean) {
        val live = currentOrigin.get() != null
        // Any Network ADB request is an owner ADB choice: the one migration never runs after one.
        Config.adbOwnerChoiceEpoch.incrementAndGet()
        // Only a live press ends a lease: Home Assistant's own command here (it carries its origin), the settings
        // page's ON as the same live command (pressNetworkAdbOn). A replayed, restored or imported
        // ON reaches this handler with no origin and never asks the helper to reopen ADB; while a lease holds it
        // stays refused (AdbController.set), so it can never undo a choice the owner made after it. Native
        // commands are never journalled.
        // An ON never outranks a Keep ADB off the owner chose after it: an unattended ON (replay, restore,
        // import) waits while Keep ADB off is on, published lease or not (a replay at startup runs before any
        // session), and a live ON loses to a Keep ADB off stored after the ON was admitted.
        val admitted = admittedKeepOffEpoch.get()
        fun keepOffOutranks() = on && config.adbKeepOff &&
            (!live || admitted == null || admitted != Config.adbKeepOffOnEpoch.get())
        // The effect runs in the owner's turn on the lease's queue, on state read from the helper just before it:
        // never while a helper request it would race is in flight. An ON that cannot have its turn is refused unrun;
        // an OFF is answered and runs straight after the request.
        val ran = io.panelassistant.android.control.ManagedNetworkAdb.turn(refuseIfLate = on, waiting = !on) {
            if (keepOffOutranks()) {
                requireControlApplied("network_adb", ControlApplyOutcome.FAILED) { "Keep ADB off outranks this Network ADB ON" }
            }
            if (on && live && !openForNetworkAdbOn(config)) {
                requireControlApplied("network_adb", ControlApplyOutcome.FAILED) { "network adb lease release failed" }
            }
            requireControlApplied("network_adb", adb.set(on, recordOwnerOff = !on)) { "network adb transition failed" }
            // An ON that took effect retires a Keep ADB off still queued from before it, as Keep ADB off retires a
            // queued ON: a replay of the older choice must never undo this one.
            if (on) onExternalSettingApplied("adb_keep_off")
            core.reconcile("network_adb")
            true
        }
        if (!ran) requireControlApplied("network_adb", ControlApplyOutcome.FAILED) { "Network ADB is busy; press it again" }
    }

    // Keep ADB off, the owner's opt-in. The generic live-setting path has already stored the value, and the
    // stored value decides. This handler never asks the helper to reopen ADB: it is also reached by journal
    // replay, restore and import, and a give-back run there could undo a choice the owner made since. The
    // settings page gives the lease back at its door (liveOwnerDoor) before an OFF gets here.
    // ON: retires a queued Network ADB ON, arms the lease now, and ends a Network ADB intent this app kept (only
    // the saved intent while the lease holds; without a session to arm it the controller closes ADB, best effort).
    // OFF that turned Keep ADB off off and reaches here with the lease still holding (no door gave it back): the
    // setting goes back on, as the panel still is; never a failure, which would be journalled and replayed. An OFF
    // that changed nothing (a restore or import carrying the value the panel has) leaves it off, whatever lease
    // holds: a lease Keep ADB off did not choose is not the owner's choice.
    override fun handleAdbKeepOff(on: Boolean, previousValue: String?) {
        Config.adbOwnerChoiceEpoch.incrementAndGet()
        val managed = io.panelassistant.android.control.ManagedNetworkAdb
        // This handler never opens ADB (an OFF only puts Keep ADB off back on while the lease still holds), so
        // while the helper answers an earlier request it is answered at once and runs straight after it.
        managed.turn(refuseIfLate = false, waiting = Unit) {
            if (config.adbKeepOff) {
                onExternalSettingApplied("network_adb")
                managed.owner?.reconcile()
                // ADB this app keeps open: the owner's Network ADB intent, or a port its helper reopened. An armed
                // lease has already closed it; without one the controller closes it.
                if (config.networkAdbEnabled || config.adbOpenedByHelper) {
                    if (managed.managed) config.setNetworkAdbEnabled(false) else runCatching { adb.set(false) }
                }
            } else if (previousValue == "true" && managed.managed) {
                config.setAdbKeepOff(true)
            }
            core.reconcile("network_adb")
        }
    }

    override fun handleUsbAdbPersist(on: Boolean) {
        requireControlApplied("usb_adb_persist", applyUsbAdbPersist(on)) {
            "USB ADB persistence transition failed"
        }
        core.reconcile("diag_usb_debugging")
    }

    /** A one-shot panel approval binds to the origin that requested camera activation. */
    private fun requireCameraApproval() {
        val operation = SensitiveOperation.CAMERA_ENABLE
        val origin = checkNotNull(currentOrigin.get()) { "camera enable dispatched without an origin" }
        // A socket frame's approval is scoped to its own replay (CommandOrigin.approvalScope).
        val payload = origin.approvalScope?.let { "camera_enabled\u0000enable\u0000$it" } ?: "camera_enabled\u0000enable"
        val (decision, approvalId) = LocalApprovalBroker.instance.request(
            operation, origin.approvalKey, payload, "Serve this panel's camera to Home Assistant",
        )
        if (decision != ApprovalBroker.Decision.APPROVED) {
            throw SensitiveApprovalPendingException(
                approvalId,
                "approval required on the panel before enabling the panel camera",
            )
        }
    }

    // Soft navbar mode (select). Persist and publish only after the asynchronous platform actuation
    // acknowledges both privileged display state and the main-thread overlay mutation.
    override fun handleNavbar(option: ChannelOption) {
        val mode = option.label
        val previous = config.navbarMode
        // "Native" is a valid option everywhere, so without this guard a command aimed at the wrong panel
        // would take away its drawn bar and leave no navigation at all. Keep the panel where it is and let
        // the reconcile republish the canonical value, which snaps the Home Assistant select back.
        if (!navbarModePermitted(mode, config.hasNativeNavbar)) {
            Log.w(TAG, "navbar: refusing $mode — this panel has no native navigation bar")
            core.reconcile("navbar")
            throw LiveSettingUnavailableException("navbar_mode")
        }
        applyAcknowledgedNavbarMode(
            payload = mode,
            previousMode = previous,
            actuate = navbar::applyAsync,
            rollback = navbar::rollbackAsync,
            persist = { applied ->
                config.commitRaw(requireNotNull(SettingsRegistry.spec("navbar_mode")), applied)
            },
            reconcile = { core.reconcile("navbar") },
        )
    }

    override fun handleHomeDashboard(payload: String, previousValue: String?) {
        // One authority decides what a home dashboard may be: the setting's own validator, which the
        // config API and both pickers already use. This function serves two callers with different
        // histories — a Home Assistant command arrives unvalidated, live apply arrives already canonical — and the
        // former URL-to-local-path conversion was wrong for both. It let a command retain a route the API
        // would have refused, and it rewrote an accepted route whose query or fragment merely CONTAINED
        // "://" into a different dashboard. Neither caller wants a second, weaker opinion here.
        val spec = SettingsRegistry.spec("home_dashboard")
        val target = when (val validated = spec?.let { SettingValue.validate(it, payload) }) {
            is Validation.Ok -> validated.normalized
            else -> {
                // Refuse rather than coerce, then republish so the entity cannot go on showing a value
                // the panel did not accept. The refusal answers `refused`/`invalid_value`, so Home Assistant
                // raises an error and restores its field instead of keeping the typed text. The route itself
                // is not logged; it names the owner's rooms.
                Log.w(TAG, "home_dashboard command refused: not a well-formed dashboard route")
                core.reconcile("home_dashboard")
                throw IllegalArgumentException("home_dashboard: not a well-formed dashboard route")
            }
        }
        val changed = target != (previousValue ?: config.homeDashboard)
        config.setHomeDashboard(target)
        if (changed) onDashboardTargetChanged()
        core.reconcile("home_dashboard")
    }

    // Android's own screen-off timeout, the screensaver delay on a TV. Prevent idle dim holds it at "never",
    // so a value is taken only while that is off: turning it off stays the approval-gated step.
    private fun handleScreenOffTimeout(seconds: Int) {
        if (config.preventIdleDim || !screen.updateScreenOffTimeout { held -> brightness.setScreenOffTimeout(seconds * 1_000, held) }) {
            core.reconcile("screen_off_timeout")
            throw LiveSettingUnavailableException("screen_off_timeout")
        }
        core.reconcile("screen_off_timeout")
    }

    override fun handleHaTimeSync(on: Boolean) {
        config.synchronizedTransaction {
            val changed = config.haTimeSyncEnabled != on
            check(config.commitRaw(requireNotNull(SettingsRegistry.spec(SettingsRegistry.HA_TIME_SYNC_KEY)), on.toString())) {
                "Home Assistant time preference could not be persisted"
            }
            if (changed) HaTimeSyncStatus.preferenceChanged(on)
        }
    }

    override fun handleStopFirmwareLogRecorder(on: Boolean) {
        val key = SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY
        check(config.commitRaw(config.specOf(key), on.toString())) { "$key could not be persisted" }
        requireControlApplied(key, firmwareLogRecorder.apply(stop = on)) { "firmware log recorder could not be switched" }
    }

    private fun handleDashboardZoom(percent: Int) {
        val spec = requireNotNull(SettingsRegistry.spec("dashboard_zoom"))
        val validated = SettingValue.validate(spec, percent.toString())
        require(validated is Validation.Ok) { (validated as Validation.Bad).reason }
        val changed = config.synchronizedTransaction {
            if (config.dashboardZoom == percent) return@synchronizedTransaction false
            check(config.commitRaw(spec, validated.normalized))
            true
        }
        core.reconcile(spec.key)
        if (changed && system.isBuiltinDashboardTarget(config.dashboardPackage)) {
            check(system.reloadDashboard(SystemController.BUILTIN_DASHBOARD, reason = "applying your settings"))
        }
    }

    // Both take effect from the stored value alone: the renderer rebuilds for a new theme from its own
    // preference listener, and the idle check reads the minutes on every tick.
    override fun handleDashboardTheme(option: ChannelOption) {
        check(config.commitRaw(requireNotNull(SettingsRegistry.spec("dashboard_theme")), option.label)) {
            "dashboard theme could not be persisted"
        }
        core.reconcile("dashboard_theme")
    }

    override fun handleIdleReturn(minutes: Int) {
        check(config.commitRaw(requireNotNull(SettingsRegistry.spec("dashboard_idle_return_min")), minutes.toString())) {
            "idle return could not be persisted"
        }
        core.reconcile("dashboard_idle_return")
    }

    // The dashboard's preference listener re-applies the system bars from the stored value.
    override fun handleDashboardFullscreen(on: Boolean) {
        check(config.commitRaw(requireNotNull(SettingsRegistry.spec("dashboard_fullscreen")), on.toString())) {
            "dashboard fullscreen could not be persisted"
        }
        core.reconcile("dashboard_fullscreen")
    }

    override fun handleRoomNoiseSensor(on: Boolean) = commitRoomNoise("room_noise_sensor", "room_noise_sensor", on.toString())

    override fun handleAdaptiveVolume(on: Boolean) = commitRoomNoise("adaptive_volume", "adaptive_volume", on.toString())

    override fun handleAdaptiveVolumeQuiet(percent: Int) =
        commitRoomNoise("adaptive_volume_quiet_percent", "adaptive_volume_quiet", percent.toString())

    private fun commitRoomNoise(key: String, channel: String, value: String) {
        check(config.commitRaw(requireNotNull(SettingsRegistry.spec(key)), value)) { "$key could not be persisted" }
        onRoomNoiseConfigChanged()
        core.reconcile(channel)
        if (key == "room_noise_sensor") core.reconcile("room_noise_level")
    }

    override fun handleAutoSleepTouchDelay(seconds: Int) {
        check(config.commitRaw(requireNotNull(SettingsRegistry.spec("auto_sleep_touch_delay_seconds")), seconds.toString())) {
            "touch inactivity delay could not be persisted"
        }
        // The running deadline was armed from the old delay; the controller re-arms it from the new one.
        onAutoSleepInputsChanged()
        core.reconcile("auto_sleep_touch_delay")
    }

    override fun handleRoomLightsPresence(on: Boolean) {
        check(config.commitRaw(requireNotNull(SettingsRegistry.spec(ROOM_LIGHTS_PRESENCE_KEY)), on.toString())) {
            "room lights presence could not be persisted"
        }
        // The lights offer, its stream demand and the policy's light sources follow the switch.
        onAutoSleepInputsChanged()
        core.reconcile("room_lights_presence")
    }

    private fun handleNavigate(target: String) {
        // Local navigation only: strip any scheme + host so an external URL can't be pushed (the HA
        // Companion opens a disorienting in-app WebView for those). We keep just the path.
        val path = toLocalPath(target)
        // Nothing to open: answering Applied would claim a navigation that never happened.
        require(path.isNotEmpty()) { "navigate target is empty" }
        system.endDream()
        if (config.dashboardPackage.isBlank() || config.dashboardPackage == SystemController.BUILTIN_DASHBOARD) {
            // Built-in renderer: set the target path and (re)launch DashboardActivity, which loads it —
            // the deep link targets the Companion and would no-op on a builtin-only panel. A repeated path
            // navigates again, because the page may have moved since by touch.
            BuiltinDashboard.navPath = path
            system.launchHome(config.dashboardPackage)
            config.lastNavigate = path
            core.reconcile("navigate")
            return
        }
        // A repeated path sends its deep link again, as the built-in branch does: the owner may have moved
        // by touch since. Reloading instead force-stops Companion, which reopens its home, not the target.
        // The selected Companion takes the link whatever its home route: an Auto home must not send it to
        // the other Companion build when both are installed.
        val companion = system.resolveDashboard(config.dashboardPackage)
            .takeIf { it in RendererResolver.LEGACY_COMPANION_PACKAGE_SET }
        val delivered = if (companion != null) navigate.navigate("homeassistant://navigate$path", companion)
        else navigate.navigate("homeassistant://navigate$path")
        check(delivered) { "navigate to $path reached no dashboard" }
        config.lastNavigate = path
        core.reconcile("navigate")
    }

    /** Reduce any posted value to a leading-slash local path: drop `scheme://` and the `host:port`
     *  authority, keep the path (+ query/fragment). `http://ha.local:8123/lovelace/0` → `/lovelace/0`;
     *  `lovelace/0` → `/lovelace/0`; `/lovelace/0` unchanged. */
    private fun toLocalPath(raw: String): String {
        var s = raw.trim().trim('"')
        if (s.isEmpty()) return ""
        val scheme = s.indexOf("://")
        if (scheme >= 0) {
            s = s.substring(scheme + 3)            // strip scheme://
            val slash = s.indexOf('/')             // drop the host[:port] authority
            s = if (slash >= 0) s.substring(slash) else "/"
        }
        if (!s.startsWith("/")) s = "/$s"
        return s
    }

    private fun handleVolume(pct: Int) {
        volume.setPercent(pct)
        core.noteVolumeCommanded()
    }

    /**
     * Apply a setting from a NON-command source (the HTTP `/api/v1/config` API) through the SAME
     * side-effect + state-publish path a Home Assistant command takes, so a value set over HTTP behaves
     * identically to one set from Home Assistant (persist → drive hardware → publish state).
     * [value] is the registry-normalized string ("true"/"false", a number, or an enum label).
     * Reports whether the setting applied, was not admitted because this dispatcher is draining, or failed
     * after admission. Only the admission failure is safe for the service to acknowledge as deferred.
     */
    internal fun applySetting(key: String, value: String, previousValue: String? = null): LiveSettingApplyResult {
        return applySettingObserved(key, value, previousValue).initial
    }

    internal fun applySettingObserved(
        key: String,
        value: String,
        previousValue: String? = null,
    ): LiveSettingApplication {
        if (key !in APPLY_SETTING_KEYS) return LiveSettingApplication.immediate(LiveSettingApplyResult.FAILED)
        if (!lifecycle.isOpen()) return LiveSettingApplication.immediate(LiveSettingApplyResult.DEFERRED)
        var started = false
        var refusal: LiveSettingRequestOutcome? = null
        // Written on the dispatcher thread by the handler below, read by this caller and by the late
        // completion observer, so it must be published across both.
        val unavailable = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = queue.runLatestResult(
            key = settingConflationKey(key),
            onAdmission = ::recordCommandAdmission,
        ) {
            started = true
            val cost = FeatureCosts.registry.span(FeatureCostOperation.COMMAND_DISPATCH)
                .work(units = 1, bytes = value.toByteArray().size.toLong())
            try {
                // This path is used only by the HTTP/service live-setting authority. Its owning HTTP
                // request was already approved against the real peer before it became durable or queued.
                dispatchLiveSetting(
                    key = key,
                    value = liveSettingValue(requireNotNull(SettingsRegistry.spec(key)), value),
                    previousValue = previousValue,
                    handlers = this,
                )
            } catch (e: LiveSettingUnavailableException) {
                unavailable.set(true)
                cost.outcome(FeatureCostOutcome.FAILURE)
                throw e
            } catch (e: Exception) {
                if (e is KioskRefused) refusal = e.outcome
                cost.outcome(FeatureCostOutcome.FAILURE)
                throw e
            } finally {
                cost.close()
            }
        }
        if (!result.executed && !started &&
            (result.admission == CommandQueue.Admission.REJECTED ||
                result.admission == CommandQueue.Admission.CLOSED)
        ) {
            FeatureCosts.registry.span(FeatureCostOperation.COMMAND_DISPATCH)
                .outcome(FeatureCostOutcome.REJECTED)
                .work(bytes = value.toByteArray().size.toLong())
                .close()
        }
        FeatureCosts.registry.setBacklog(
            FeatureCostOperation.COMMAND_DISPATCH,
            queue.pendingCount(),
        )
        if (result.execution == CommandQueue.Execution.FAILED && refusal != null) {
            return LiveSettingApplication(LiveSettingApplyResult.FAILED, refusal)
        }
        return liveSettingApplication(result, unavailable::get)
    }

    /**
     * Runs the setting's own handler on the command worker, so it orders with every command and stores only what took
     * effect. It conflates only with other converges, never displacing a queued choice made here or in Home Assistant.
     * A lock waits, as a failure the caller tries again, until the unlocked window after a start is over: whoever is
     * at the panel then keeps the time to recover it that the panel's own lock leaves.
     */
    override fun applyCentral(key: String, value: String, due: () -> Boolean): PanelAssistantCommandResult {
        val failed = PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED)
        if (!lifecycle.isOpen()) return failed
        val outcome = java.util.concurrent.CompletableFuture<PanelAssistantCommandResult>()
        val result = queue.runLatestResult(key = "$key:converge", onAdmission = ::recordCommandAdmission) {
            if (!due()) {
                outcome.complete(PanelAssistantCommandResult.Superseded)
                return@runLatestResult
            }
            // A choice made here is stored, and so this panel's own, before it waits for a replay: one still waiting
            // while the All panels value is due is older, and replaying it would make it this panel's own again.
            check(onExternalSettingApplied(key)) { "failed to supersede pending HTTP setting $key" }
            check(key != "kiosk_lock" || value != "true" || kioskEscapeOver()) { "the unlocked window after a start is not over" }
            config.writingCentral {
                dispatchLiveSetting(key, liveSettingValue(config.specOf(key), value), previousValue = null, handlers = this)
            }
            outcome.complete(PanelAssistantCommandResult.Applied)
        }
        if (!result.observeLateCompletion { outcome.complete(failed) }) outcome.complete(failed)
        return outcome.get()
    }

    /** Publish the already-durable auto-sleep value without running its mutating command handler.
     * The generation check happens inside the dispatcher lane, after any concurrent direct
     * command, so stale queued OFF work can never overwrite a newer ON. It is a reconcile, not a write,
     * so it conflates only with other converges and can never displace a queued auto_sleep value. */
    internal fun convergeAutoSleep(expectedGeneration: Long, expectedValue: Boolean): LiveSettingApplyResult {
        if (!lifecycle.isOpen()) return LiveSettingApplyResult.DEFERRED
        val result = queue.runLatestResult(
            key = "auto_sleep:converge",
            onAdmission = ::recordCommandAdmission,
        ) {
            if (config.autoSleepGeneration == expectedGeneration && config.autoSleep == expectedValue) {
                core.reconcile("auto_sleep")
            }
        }
        FeatureCosts.registry.setBacklog(
            FeatureCostOperation.COMMAND_DISPATCH,
            queue.pendingCount(),
        )
        return liveSettingApplyResult(result)
    }

    /**
     * Kiosk platform recovery after start-up, on the command worker so it orders with every kiosk change:
     * [enable] false clears what a prior process left on the platform;
     * true re-locks if the setting is still ON when it runs, so a queued OFF ahead of it wins. Waits for the
     * worker. Null when this dispatcher did not run it (draining or stopped): the caller asks the current one.
     */
    internal fun recoverKiosk(enable: Boolean): Boolean? {
        if (!lifecycle.isOpen()) return null
        val outcome = java.util.concurrent.CompletableFuture<Boolean?>()
        // A recovery that ended without completing its own outcome failed, or did not run.
        val notRun = { execution: CommandQueue.Execution -> if (execution == CommandQueue.Execution.FAILED) false else null }
        val result = queue.runLatestResult(key = "kiosk_lock:recover", onAdmission = ::recordCommandAdmission) {
            outcome.complete(if (enable) config.kioskLock && kioskApply(true) else kioskRecover())
        }
        if (!result.observeLateCompletion { terminal -> outcome.complete(notRun(terminal)) }) {
            outcome.complete(notRun(result.execution))
        }
        return outcome.get()
    }

    /** Close admission, cancel queued commands, then drain the running handler and Zigbee worker. */
    fun stop(deadline: MonotonicDeadline): Boolean {
        lifecycle.closeAdmission()
        operations.stop()
        zigbeeActuation.retire(zigbeeLease)
        val cancelledCommands = queue.close()
        val queuedZigbee = zigbeeWorker.pendingCount()
        zigbeeWorker.closeAndJoin(0L)
        if (cancelledCommands > 0) {
            FeatureCosts.registry.recordDropped(
                FeatureCostOperation.COMMAND_DISPATCH,
                cancelledCommands.toLong(),
            )
        }
        if (queuedZigbee > 0) {
            FeatureCosts.registry.recordDropped(FeatureCostOperation.ZIGBEE_RECONCILE, queuedZigbee.toLong())
        }
        FeatureCosts.registry.setBacklog(FeatureCostOperation.COMMAND_DISPATCH, 0)
        FeatureCosts.registry.setBacklog(FeatureCostOperation.ZIGBEE_RECONCILE, 0)
        val lifecycleDrained = lifecycle.awaitDrained(deadline)
        val commandsDrained = queue.awaitDrained(deadline)
        val zigbeeDrained = zigbeeWorker.closeAndJoin(deadline.remainingMs())
        val drained = lifecycleDrained && commandsDrained && zigbeeDrained
        if (!drained) {
            Log.w(TAG, "command dispatcher did not drain (lifecycle=$lifecycleDrained commands=$commandsDrained zigbee=$zigbeeDrained)")
        }
        return drained
    }

    companion object {
        private const val TAG = "ha-paneld/commands"
        private const val MAX_DYNAMIC_COMMAND_INDEX = 64
        /** Channels whose commands conflate: the newest value for a channel is the one that runs. Every
         *  registry live-setting channel is one, from its one definition, so a new one cannot be described
         *  to Panel Assistant and still be refused here as unknown (as `presence` was). */
        private val STATE_CHANNELS = setOf(
            "cpu_governor", "network_adb", "screen", "led", "navigate", "volume", "home_dashboard",
            "buttons", "navbar", "wake_on_wave", "auto_sleep", "touch_sound", "watchdog", "kiosk_lock",
            "silence_boot_chime", "prevent_idle_dim", "zigbee_router", "auto_brightness",
            "camera_enabled", "dashboard_theme", "dashboard_idle_return", "screen_off_timeout", "dashboard_zoom",
            "bluetooth_proxy",
        ) + externalLiveSettingOwners.keys
        /** Channels whose commands never conflate. */
        private val ACTION_CHANNELS = setOf("restart_app", "reload", "identify", "reboot", "android_settings", "launcher", "dashboard", "back", "recents")

        /** Keys accepted by [applySetting], declared once by [SettingsRegistry]. */
        internal val APPLY_SETTING_KEYS = SettingsRegistry.liveApplyKeys().toSet()
    }
}

/** Serializes Zigbee actuation across replaceable runtime generations. Invalidation is non-blocking;
 * a newer lease waits behind any old uninterruptible call and therefore always owns the final state. */
internal class ZigbeeActuationCoordinator {
    class Lease internal constructor()
    data class Execution<T>(val executed: Boolean, val currentAfter: Boolean, val value: T?)

    private val current = AtomicReference<Lease?>()
    private val actuationLock = Any()

    fun activate(): Lease = Lease().also { replacement -> current.getAndSet(replacement) }

    fun retire(lease: Lease) {
        current.compareAndSet(lease, null)
    }

    fun isCurrent(lease: Lease): Boolean = current.get() === lease

    fun <T> executeIfCurrent(lease: Lease, action: () -> T): Execution<T> = synchronized(actuationLock) {
        if (!isCurrent(lease)) return@synchronized Execution(false, false, null)
        val value = action()
        Execution(true, isCurrent(lease), value)
    }
}

private object ZigbeeActuationCoordinators {
    private val controllers = WeakHashMap<ZigbeeController, ZigbeeActuationCoordinator>()

    @Synchronized
    fun forController(controller: ZigbeeController): ZigbeeActuationCoordinator =
        controllers.getOrPut(controller) { ZigbeeActuationCoordinator() }
}

/** A sensitive remote command is waiting for [approvalId] to be approved on the panel's own screen. */
internal class SensitiveApprovalPendingException(val approvalId: String, message: String) : IllegalStateException(message)

internal class ScreenSleepRefusalException : IllegalStateException("screen off was refused")

/** How a command handler's outcome reads on the native transport. */
internal fun panelAssistantCommandResult(failure: Exception?): PanelAssistantCommandResult = when (failure) {
    null -> PanelAssistantCommandResult.Applied
    is SensitiveApprovalPendingException -> PanelAssistantCommandResult.ApprovalPending(failure.approvalId)
    is DeviceCredentialRebootRefusalException ->
        PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
    is ScreenSleepRefusalException ->
        PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE)
    is LiveSettingUnavailableException ->
        PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE)
    is IllegalArgumentException -> PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
    else -> PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED)
}
