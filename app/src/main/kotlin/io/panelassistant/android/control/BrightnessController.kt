package io.panelassistant.android.control

import android.content.Context
import android.provider.Settings
import android.os.SystemClock
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.util.AccessDenialMemo
import io.panelassistant.android.util.Cached
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.SuccessStickyProbe
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal const val NEVER_SCREEN_TIMEOUT_MS = Int.MAX_VALUE
private const val DEFAULT_SCREEN_TIMEOUT_MS = 60_000
private const val SYS_BACKLIGHT = "/sys/class/backlight"

internal data class ScreenTimeoutApplyResult(
    val enabled: Boolean,
    val targetMs: Int,
    val observedMs: Int,
    val writeAccepted: Boolean,
    val standbyOk: Boolean = true,
) {
    val ambientEffective: Boolean get() = observedMs == targetMs
    val effective: Boolean get() = ambientEffective && standbyOk
}

/** Small deterministic boundary around Settings.System's boolean write result and mandatory readback. */
internal class ScreenTimeoutController(
    private val read: () -> Int,
    private val write: (Int) -> Boolean,
) {
    fun apply(
        enabled: Boolean,
        savedTimeoutMs: Int,
        displaced: DisplacedScreenTimeout? = null,
        captureBaseline: Boolean = true,
        onRejected: (() -> Unit)? = null,
        rememberTimeout: (Int) -> Boolean,
    ): ScreenTimeoutApplyResult {
        // While the screen-timeout screen-off has the panel asleep, the live value is its short timeout
        // and the real one is in the displaced record. Read and change the record, never the live value:
        // the short timeout must never be remembered as the firmware default, and the new choice takes
        // effect when the wake restores the record.
        val held = displaced?.displacedMs?.takeIf { it > 0 }
        val before = held ?: read()
        val target = if (enabled) NEVER_SCREEN_TIMEOUT_MS else savedTimeoutMs.takeIf { it > 0 } ?: DEFAULT_SCREEN_TIMEOUT_MS
        if (captureBaseline && enabled && before in 1 until NEVER_SCREEN_TIMEOUT_MS && !rememberTimeout(before)) {
            onRejected?.invoke()
            return ScreenTimeoutApplyResult(enabled, target, before, writeAccepted = false)
        }
        if (held != null) {
            displaced.displacedMs = target
            return ScreenTimeoutApplyResult(enabled, target, target, writeAccepted = true)
        }
        val accepted = tryWrite(target, onRejected)
        return ScreenTimeoutApplyResult(enabled, target, read(), accepted)
    }

    fun current(): Int = read()

    /**
     * Set the timeout to [ms]. While a screen-timeout sleep has the panel asleep, [held] is the value its
     * wake restores, so that is what changes; otherwise the live value, proved by reading it back.
     */
    fun set(ms: Int, held: DisplacedScreenTimeout?, onRejected: (() -> Unit)? = null): Boolean {
        if (held != null) {
            held.displacedMs = ms
            return true
        }
        return tryWrite(ms, onRejected) && read() == ms
    }

    private fun tryWrite(ms: Int, onRejected: (() -> Unit)?): Boolean {
        val accepted = try {
            write(ms)
        } catch (denied: SecurityException) {
            onRejected?.invoke()
            throw denied
        }
        if (!accepted) onRejected?.invoke()
        return accepted
    }
}

/** Android's screen-off timeout as Home Assistant's number shows it: whole seconds, from Android's 10 s floor. */
internal const val SCREEN_OFF_TIMEOUT_MIN_S = 10
internal const val SCREEN_OFF_TIMEOUT_MAX_S = NEVER_SCREEN_TIMEOUT_MS / 1_000

internal fun screenOffTimeoutSeconds(ms: Int): Int = (ms / 1_000).coerceIn(SCREEN_OFF_TIMEOUT_MIN_S, SCREEN_OFF_TIMEOUT_MAX_S)

internal fun preventIdleDimDiagnostic(enabled: Boolean, timeoutMs: Int): String {
    val state = if (enabled) "on" else "off"
    if (timeoutMs < 0) return "$state · timeout unknown"
    val timeout = if (timeoutMs == NEVER_SCREEN_TIMEOUT_MS) "never" else "${timeoutMs / 1_000}s"
    return when {
        enabled && timeoutMs == NEVER_SCREEN_TIMEOUT_MS -> "$state · timeout never"
        enabled -> "$state · timeout $timeout (not applied)"
        else -> "$state · timeout $timeout"
    }
}

/**
 * Screen brightness via the standard `Settings.System` API — no vendor lib. Requires the
 * `WRITE_SETTINGS` app-op (granted at provisioning via `appops set <pkg> WRITE_SETTINGS allow`,
 * or via the setup Activity on non-root installs).
 *
 * Actuator-first by design: brightness *policy* (from room lux / occupancy) is normally computed
 * HA-side and pushed here. The one opt-in exception is [AutoBrightnessController]
 * (`switch.<panel>_auto_brightness`, default off), which runs an on-device curve off the panel's light
 * sensor (or HA-fed lux) — see its docs for why that's worth a local loop.
 *
 * HA brightness is 0–255, and so is Android `SCREEN_BRIGHTNESS`. Without a profile curve they map 1:1.
 * With one, [scale] decides which actuator carries the curve and maps every read back to the HA scale.
 */
class BrightnessController internal constructor(
    private val context: Context,
    private val daemon: Daemon = HelperClient,
    private val scale: BacklightScale = BacklightScale.IDENTITY,
    private val setting: BrightnessSetting = SystemBrightnessSetting(context),
    // The SCREEN_OFF_TIMEOUT boundary prevent_idle_dim writes; a seam so a JVM test can refuse the write.
    private val screenTimeout: ScreenTimeoutController = systemScreenTimeout(context),
    // Android's lowest brightness setting; read only for a profile whose firmware drives the node.
    private val androidMinimumSource: () -> Int = ::androidBrightnessSettingMinimum,
    // Hardware minimum visible brightness level on the 0..255 scale; defaults to MIN_VISIBLE (10).
    minVisible: Int = MIN_VISIBLE,
    // Meta Portal two-stage standby timeout custody (`sleep_timeout_charging`, plus discharging keys on terry).
    private val portalSleepTimeout: PortalSleepTimeoutCustody? = null,
    private val portalSavedState: PortalSleepTimeoutSavedState? = null,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) : Backlight {
    constructor(context: Context) : this(context, HelperClient, BacklightScale.IDENTITY)

    internal val minVisibleLevel: Int = minVisible.coerceIn(1, 255)

    private val hardwareWriter = BrightnessHardwareWriter(daemon, scale.nodeCurve)
    private val androidMinimum by lazy {
        androidMinimumSource().also { Log.i(TAG, "Android's brightness setting minimum: $it") }
    }
    @Volatile private var loggedNoHardwareRoute = false
    private val successfulWrites = BacklightWriteTracker()
    private val rampWrites = BacklightWriteTracker()
    private val writeSequencer = BrightnessWriteSequencer(
        actuator = BrightnessWriteSequencer.Actuator(::applyBrightnessUnserialized),
        successfulWrites = successfulWrites,
        elapsedRealtimeMs = BrightnessWriteSequencer.ElapsedRealtimeSource(elapsedRealtimeMs),
    )
    private val writeAttribution = BrightnessWriteAttribution()
    /** Serializes ambient/Portal timeout custody transitions against observer vendor-dream recovery and wake settle. */
    private val timeoutCustodyLock = Any()

    fun canWrite(): Boolean = Settings.System.canWrite(context)

    /**
     * @param level 0–255. Switches the panel to manual brightness mode and applies [level], floored at
     * [MIN_VISIBLE] so a brightness command (HA, auto-brightness, navbar) can never leave the panel
     * blank + touch-dead. A deliberate screen-off is a separate operation via [ScreenController], which
     * uses [setBrightnessRaw] for its last-resort dim-to-0.
     */
    override fun setBrightness(level: Int) { trySetBrightness(level) }

    internal fun trySetBrightness(level: Int): Boolean =
        writeSequencer.write(level.coerceIn(minVisibleLevel, 255)).also { if (it) effective.invalidate() }

    /** Apply a raw level with NO minimum floor (0 allowed). For [ScreenController]'s screen-off fallback
     *  only — every other caller must use [setBrightness] to preserve the never-blank guarantee. */
    override fun setBrightnessRaw(level: Int) {
        if (writeSequencer.write(level.coerceIn(0, 255))) effective.invalidate()
    }

    /** Under the write lock, so a brightness the navbar or Home Assistant sets mid-step lands after it, and wins. */
    override fun reassertCommandedIf(stale: (commanded: Int) -> Boolean): Boolean =
        synchronized(writeSequencer) { super.reassertCommandedIf(stale) }

    private fun applyBrightnessUnserialized(level: Int): Boolean {
        val v = scale.settingFor(level)
        // Read before the write: once Android has the new value its ramp may already have moved the node,
        // and an unchanged setting starts no Android ramp.
        val settingBefore = setting.read()
        val nodeBefore = if (scale.firmwareDrivesNode) hardwareWriter.read() else null
        // Claim the value before Android has it: the observer can run on the main looper before this write
        // returns, and an unclaimed value there reads as an Android change and starts a manual preference.
        val claim = writeAttribution.begin(v)
        var settingWritten = false
        try {
            settingWritten = try {
                setting.write(v).also { written -> if (written) Log.d(TAG, "brightness setting -> $v (level $level)") }
            } catch (e: SecurityException) {
                Log.w(TAG, "WRITE_SETTINGS not granted — cannot set brightness", e)
                false
            }
        } finally {
            // Android stored nothing for a refused or thrown write, so only this claim goes.
            // Blanking to 0 supersedes earlier unconsumed non-zero claims so an outside write of that
            // same level during screen-off is not mistaken for our pre-off write.
            if (settingWritten) {
                if (v == 0) writeAttribution.clearAcceptedExcept(claim)
                writeAttribution.accept(claim, SystemClock.elapsedRealtime())
            } else {
                writeAttribution.cancel(claim)
            }
        }
        if (settingWritten) {
            // Only a write Android accepted may claim the setting; a failed one leaves the last owner.
            scale.recordOwned(level, v)
            if (settingBefore != v) rampWrites.record(elapsedRealtimeMs())
        }
        // Where the firmware drives the node from the setting, a change that moves Android's target on a lit
        // node is its to apply: a node write would jump ahead of Android's ramp and the ramp would pull it
        // back (android #231). Android targets the setting clamped to its own minimum, so a change within that
        // floor starts no ramp. A dark node, or a setting leaving 0, is a wake, which reads the node back at
        // once to confirm it, before any ramp has reached it, so that one still writes the node too.
        val leaveToFirmware = scale.firmwareDrivesNode && settingWritten && v > 0 &&
            settingBefore != null && settingBefore > 0 && (nodeBefore?.actual ?: 0) > 0 &&
            maxOf(settingBefore, androidMinimum) != maxOf(v, androidMinimum)
        if (leaveToFirmware) {
            effective.invalidate()
            return true
        }
        // Otherwise drive the real hardware node too: firmware idle-dims it directly, and Android moves it
        // only when the setting changes and never to 0. Only through the helper: these writes repeat on every
        // ramp step, so su is never used for them. Without a helper the Android setting is the actuator; say
        // so once.
        val hardwareRoute = if (scale.firmwareDrivesNode) hardwareWriter.write(v, nodeBefore) else hardwareWriter.write(v)
        when (hardwareRoute) {
            BrightnessWriteRoute.HELPER -> Log.d(TAG, "hardware brightness -> $v (helper)")
            BrightnessWriteRoute.NONE -> if (!loggedNoHardwareRoute) {
                loggedNoHardwareRoute = true
                Log.i(TAG, "hardware backlight node not driven: the root helper did not accept BLREAD/BLSET; " +
                    "the Android brightness setting is the actuator (su is not used for repeated writes)")
            }
        }
        effective.invalidate()   // a read right after a set must see the new level, not the cache
        return settingWritten || hardwareRoute != BrightnessWriteRoute.NONE
    }

    /** One atomic observation; never acquires the brightness, screen, or adaptive-policy monitor. */
    internal fun lastSuccessfulWriteElapsed(): Long = successfulWrites.snapshot()

    // Read path for the EFFECTIVE backlight. The sysfs node carries the generic `sysfs` SELinux label
    // on the supported panels, so actual_brightness is usually readable with NO root — which is what
    // makes effective reporting work on daemon-only panels (TPA10) whose firmware also moves the
    // backlight behind SCREEN_BRIGHTNESS's back. Verified by actually reading during discovery
    // (canRead() only checks DAC; SELinux denials surface as the read throwing).
    private val readNode = SuccessStickyProbe(probe = {
        runCatching {
            AccessDenialMemo.app.read(
                key = "dir:$SYS_BACKLIGHT",
                what = "Backlight class $SYS_BACKLIGHT",
                probeDenied = { AccessDenialMemo.listDenied(SYS_BACKLIGHT) },
            ) { File(SYS_BACKLIGHT).listFiles() }?.sortedBy { it.name }?.firstNotNullOfOrNull { d ->
                val max = runCatching { File(d, "max_brightness").readText().trim().toIntOrNull() }.getOrNull()
                val f = File(d, "actual_brightness")
                val probe = runCatching { f.readText().trim().toIntOrNull() }.getOrNull()
                if (max != null && max > 0 && probe != null) f to max else null
            }
        }.getOrNull()
    })

    // Effective reads are cheap as plain files but a helper round-trip on the fallback path, and callers
    // include per-tick reconciles and UI polls — cache briefly; writes invalidate so a fresh set reads back.
    // Shares SystemClock.elapsedRealtime() when available (real Android and virtual-clock tests) so TTL
    // expiry stays in lockstep with [successfulWrites], falling back to nanoTime on zero-clock JVM stubs.
    private val effective = Cached(
        EFFECTIVE_TTL_MS,
        nowMs = { elapsedRealtimeMs().takeIf { it > 0L } ?: (System.nanoTime() / 1_000_000L) },
    ) { readEffective() }

    /** Sysfs actual_brightness mapped back to the HA scale through [scale] (plain file read, else the
     *  helper), or -1 when unavailable. Never su: this read repeats per tick and per UI poll. */
    private fun readEffective(): Int {
        readNode.get()?.let { (f, max) ->
            runCatching { f.readText().trim().toIntOrNull() }.getOrNull()?.let {
                return scale.levelFromNode(it, max)
            }
        }
        // Daemon leg (TPA10-class panels: the app is SELinux-denied on the node and has no su).
        parseBacklightReading(daemon.send("BLREAD"))?.let {
            return scale.levelFromNode(it.actual, it.maximum)
        }
        return -1
    }

    /** The COMMANDED brightness — the Android setting, i.e. the 0–255 scale HA and the UI command in.
     *  Distinct from [getBrightness]: the framework maps the setting through a per-device brightness
     *  curve before driving the hardware node, so the effective (node) value is a DIFFERENT scale on
     *  curved panels (NSPanel Pro: setting 241 → node ~102). State publishes must use this scale. */
    override fun getCommanded(): Int = setting.read()?.let(::levelFromSetting) ?: -1

    /** The HA level a raw `SCREEN_BRIGHTNESS` value stands for (the profile's setting route curves it). */
    fun levelFromSetting(setting: Int): Int = scale.levelFromSetting(setting)

    /** Whether reads are already on the HA scale, so observers must not apply the framework ratio again. */
    val curved: Boolean get() = scale.curved

    /** Consume a recent successful write to SCREEN_BRIGHTNESS performed by this controller. [setting] is
     *  the raw setting value, which the attribution journal records. */
    fun consumeOwnedSettingChange(setting: Int, nowMs: Long = SystemClock.elapsedRealtime()): Boolean =
        writeAttribution.consume(setting.coerceIn(0, 255), nowMs)

    /** Reports the EFFECTIVE backlight (sysfs actual_brightness, scaled to 0–255) so HA reflects external /
     *  firmware dimming that bypasses SCREEN_BRIGHTNESS; falls back to the Android setting. Reads taken
     *  while a recent brightness write is still ramping bypass the cache so pre-ramp levels are never pinned. */
    override fun getBrightness(): Int {
        val eff = if (settleRemainingMs() > 0L) readEffective() else effective.get()
        if (eff >= 0) return eff
        return setting.read()?.let(::levelFromSetting) ?: -1
    }

    override fun invalidateCache() {
        effective.invalidate()
    }

    override fun settleRemainingMs(): Long {
        val last = rampWrites.snapshot()
        if (last == Long.MIN_VALUE) return 0L
        val now = elapsedRealtimeMs()
        if (now <= 0L) return 0L
        val elapsed = now - last
        return if (elapsed in 0L until RAMP_SETTLE_MS) RAMP_SETTLE_MS - elapsed else 0L
    }

    override fun readHardwareBrightness(): Int? = readEffective().takeIf { it >= 0 }

    /**
     * Prevent the vendor firmware's idle backlight dim. Some panel firmwares dim the hardware backlight at
     * the `SCREEN_OFF_TIMEOUT` mark even while the OS keeps the screen on (stay-on-while-plugged), so the
     * panel goes very dim after the timeout despite `SCREEN_BRIGHTNESS` at max. Raising the timeout defers
     * that indefinitely. No root needed — `WRITE_SETTINGS` only.
     *
     * On (default, for mains-powered panels): the prior timeout is saved once, then set to "never". Off:
     * the saved firmware default is restored (60 s if none was captured).
     *
     * This is the transition, for an owner or Home Assistant change and the power-safety repair. Startup
     * uses [applyPreventIdleDimAtStart], which writes only until the first application has succeeded.
     */
    internal fun applyPreventIdleDim(
        on: Boolean,
        config: Config,
        captureBaseline: Boolean = true,
    ): ScreenTimeoutApplyResult = synchronized(timeoutCustodyLock) {
        applyPreventIdleDimLocked(on, config, captureBaseline)
    }

    private fun applyPreventIdleDimLocked(
        on: Boolean,
        config: Config,
        captureBaseline: Boolean,
    ): ScreenTimeoutApplyResult = try {
        val displaced = ConfigDisplacedScreenTimeout(config)
        val heldBefore = displaced.displacedMs > 0
        val savedPortal = portalSavedState ?: ConfigPortalSleepTimeoutSavedState(config)
        // An ordinary screen sleep owns the displaced timeout, not the dim switch.
        val unownedOff = !on && portalSleepTimeout != null && !config.preventIdleDimApplied &&
            !savedPortal.standbyApplied &&
            !(config.portalAmbientPending && configuredScreenOffTimeoutMs(displaced) == NEVER_SCREEN_TIMEOUT_MS)
        val onRejected = discardNewCaptureOnRejection(savedPortal)
        val ambientResult = if (unownedOff) {
            val current = configuredScreenOffTimeoutMs(displaced)
            ScreenTimeoutApplyResult(false, current, current, writeAccepted = false, standbyOk = current > 0)
        } else if (portalSleepTimeout?.prepare(savedPortal) == false) {
            ScreenTimeoutApplyResult(on, NEVER_SCREEN_TIMEOUT_MS, screenOffTimeoutMs(), writeAccepted = false, standbyOk = false)
        } else {
            screenTimeout.apply(on, config.savedScreenOffTimeout, displaced, captureBaseline, onRejected) {
                if (portalSleepTimeout != null) config.commitPortalAmbientTimeout(it)
                else {
                    config.savedScreenOffTimeout = it
                    true
                }
            }
        }
        // After ordinary wake, a missing Secure grant can leave only standby to restore.
        // While still asleep, leave that restore to wake, after Portal OS recomputes standby.
        val standbyOutcome = when {
            !ambientResult.standbyOk -> PortalStandbyOutcome.FAILED
            portalSleepTimeout == null -> PortalStandbyOutcome.APPLIED
            unownedOff && !heldBefore && savedPortal.hasSavedBaselines -> portalSleepTimeout.applyStandby(false, savedPortal)
            unownedOff -> PortalStandbyOutcome.APPLIED
            !on && heldBefore && ambientResult.ambientEffective && ambientResult.writeAccepted ->
                portalSleepTimeout.deferReleaseUntilWake(savedPortal)
            ambientResult.ambientEffective && ambientResult.writeAccepted -> portalSleepTimeout.applyStandby(on, savedPortal)
            on && savedPortal.standbyMode == PortalStandbyMode.PREVENT_IDLE_DIM -> PortalStandbyOutcome.APPLIED
            !on && !savedPortal.standbyApplied && !savedPortal.hasSavedBaselines -> PortalStandbyOutcome.APPLIED
            else -> PortalStandbyOutcome.FAILED
        }
        val standbyOk = standbyOutcome != PortalStandbyOutcome.FAILED
        val result = ambientResult.copy(standbyOk = standbyOk)
        // Failed preparation never attempted the ambient change. Leave both ownership markers
        // untouched. A later Secure failure still needs the actual ambient outcome recorded.
        if (ambientResult.standbyOk) {
            config.preventIdleDimApplied = if (on) {
                ambientResult.ambientEffective && (portalSleepTimeout == null || ambientResult.writeAccepted ||
                    config.preventIdleDimApplied || config.portalAmbientPending)
            } else {
                portalSleepTimeout != null && !ambientResult.ambientEffective
            }
        }
        if (result.effective && result.writeAccepted) {
            Log.d(TAG, "prevent idle dim ${if (on) "ON" else "OFF"}: screen_off_timeout -> ${result.observedMs}")
        } else if (result.effective) {
            Log.d(
                TAG,
                "prevent idle dim ${if (on) "ON" else "OFF"}: timeout already effective " +
                    "despite rejected write (${result.observedMs})",
            )
        } else {
            Log.w(
                TAG,
                "prevent idle dim ${if (on) "ON" else "OFF"} ineffective: " +
                    "write=${result.writeAccepted} target=${result.targetMs} observed=${result.observedMs} standby=$standbyOutcome",
            )
        }
        result
    } catch (e: SecurityException) {
        Log.w(TAG, "WRITE_SETTINGS not granted — cannot set screen_off_timeout", e)
        ScreenTimeoutApplyResult(
            enabled = on,
            targetMs = if (on) NEVER_SCREEN_TIMEOUT_MS else config.savedScreenOffTimeout.takeIf { it > 0 }
                ?: DEFAULT_SCREEN_TIMEOUT_MS,
            observedMs = -1,
            writeAccepted = false,
        )
    }

    /**
     * Startup: apply "never" once, when the setting is on and the app has not yet applied it (the first run
     * with the default on, or an ON that was stored but never actuated). Android keeps SCREEN_OFF_TIMEOUT
     * across reboots, so once applied the start leaves it alone, and a timeout the owner later changes in
     * Android stays as they set it. Off writes nothing on non-Portal panels; on Meta Portal, finishes any
     * interrupted or previously failed OFF release and checks vendor-dream recovery in explicit-timeout mode.
     *
     * An interrupted screen-timeout sleep is not this method's business: [ScreenController] puts its
     * displaced timeout back when it is constructed, before this runs.
     */
    internal fun applyPreventIdleDimAtStart(config: Config): ScreenTimeoutApplyResult? = synchronized(timeoutCustodyLock) {
        val portal = portalSleepTimeout
        val savedPortal = portalSavedState ?: ConfigPortalSleepTimeoutSavedState(config)
        val displacedPending = ConfigDisplacedScreenTimeout(config).displacedMs > 0
        if (!config.preventIdleDim) {
            if (portal == null) return@synchronized null
            if (config.preventIdleDimApplied || config.portalAmbientPending) {
                return@synchronized applyPreventIdleDimLocked(false, config, captureBaseline = false)
            }
            if (savedPortal.needsPreventIdleDimRelease()) {
                if (displacedPending) {
                    if (savedPortal.standbyMode != PortalStandbyMode.PENDING_RELEASE) {
                        portal.deferReleaseUntilWake(savedPortal)
                    }
                    return@synchronized null
                }
                portal.applyStandby(keepAwake = false, saved = savedPortal)
                return@synchronized null
            }
            if (!displacedPending &&
                savedPortal.standbyMode == PortalStandbyMode.EXPLICIT_TIMEOUT &&
                portal.claimVendorDreamResetRecovery(savedPortal, screenOffTimeoutMs())
            ) {
                Log.i(TAG, "Portal vendor-dream timeout reset detected at start (explicit timeout mode) — recovering once")
                recoverExplicitTimeoutLocked(savedPortal)
            }
            return@synchronized null
        }
        if (!config.preventIdleDimApplied) return@synchronized applyPreventIdleDimLocked(true, config, captureBaseline = true)
        if (portal == null) return@synchronized null
        if (!displacedPending && portal.claimVendorDreamResetRecovery(savedPortal, screenOffTimeoutMs())) {
            Log.i(TAG, "Portal vendor-dream timeout reset detected at start — re-applying prevent_idle_dim once")
            return@synchronized applyPreventIdleDimLocked(true, config, captureBaseline = false)
        }
        portal.applyStandbyOnlyAtStart(savedPortal)
        null
    }

    /**
     * Runtime observer hook on Meta Portal: recovers once if Portal OS performs its one-time 5 min /
     * 15 min timeout reset while `screensaver_components` names Meta's `HomeDreamService`, in either
     * `prevent_idle_dim` or explicit-timeout standby mode. Serialized with [timeoutCustodyLock] and
     * reading live [isHeld] so recovery can never race an owner OFF or active screen-timeout sleep.
     */
    internal fun recoverPortalVendorDreamResetIfNeeded(
        config: Config,
        isHeld: () -> Boolean,
    ): Boolean = synchronized(timeoutCustodyLock) {
        val portal = portalSleepTimeout ?: return@synchronized false
        if (isHeld()) return@synchronized false
        val savedPortal = portalSavedState ?: ConfigPortalSleepTimeoutSavedState(config)
        if (savedPortal.standbyMode == PortalStandbyMode.PENDING_RELEASE) return@synchronized false
        val activePreventIdleDim = config.preventIdleDim
        val activeExplicitTimeout = !activePreventIdleDim && savedPortal.standbyMode == PortalStandbyMode.EXPLICIT_TIMEOUT
        if (!activePreventIdleDim && !activeExplicitTimeout) return@synchronized false
        if (!portal.claimVendorDreamResetRecovery(savedPortal, screenOffTimeoutMs())) return@synchronized false
        if (activePreventIdleDim) {
            Log.i(TAG, "Portal vendor-dream timeout reset detected — re-applying prevent_idle_dim once")
            applyPreventIdleDimLocked(true, config, captureBaseline = false)
        } else {
            Log.i(TAG, "Portal vendor-dream timeout reset detected (explicit timeout mode) — recovering once")
            recoverExplicitTimeoutLocked(savedPortal)
        }
        true
    }

    private fun recoverExplicitTimeoutLocked(savedPortal: PortalSleepTimeoutSavedState) {
        val portal = portalSleepTimeout ?: return
        val targetAmbient = savedPortal.explicitAmbientTimeoutMs
        val ambientOk = if (targetAmbient > 0) screenTimeout.set(targetAmbient, held = null) else true
        if (ambientOk) {
            portal.applyAlongsideExplicitTimeout(
                explicitAmbientMs = targetAmbient,
                saved = savedPortal,
            )
        }
    }

    private fun discardNewCaptureOnRejection(
        saved: PortalSleepTimeoutSavedState,
        displaced: DisplacedScreenTimeout? = null,
    ): (() -> Unit)? {
        val portal = portalSleepTimeout ?: return null
        if (saved.standbyApplied || saved.hasSavedBaselines || (displaced?.displacedMs ?: -1) > 0) return null
        val before = screenOffTimeoutMs()
        return {
            synchronized(timeoutCustodyLock) {
                if ((displaced == null || displaced.displacedMs == before) &&
                    portal.discardUnchangedCapture(saved, before, screenOffTimeoutMs())
                ) displaced?.displacedMs = -1
            }
        }
    }

    internal fun preparePortalStandbyForSleep(displaced: DisplacedScreenTimeout): (() -> Unit)? =
        synchronized(timeoutCustodyLock) {
            val portal = portalSleepTimeout ?: return@synchronized {}
            val saved = portalSavedState ?: return@synchronized null
            val onRejected = discardNewCaptureOnRejection(saved, displaced)
            if (portal.prepare(saved)) onRejected ?: {} else null
        }

    /**
     * Wake hook after [ScreenController] restores a displaced `screen_off_timeout`: confirm Portal
     * standby remains disabled when keep-awake or an explicit timeout hold owns it.
     */
    internal fun settlePortalStandbyAfterWake(config: Config): Boolean = synchronized(timeoutCustodyLock) {
        val portal = portalSleepTimeout ?: return@synchronized false
        val savedPortal = portalSavedState ?: ConfigPortalSleepTimeoutSavedState(config)
        portal.settleAfterDisplacedWake(config.preventIdleDim, savedPortal) != PortalStandbyOutcome.FAILED
    }

    fun screenOffTimeoutMs(): Int = runCatching { screenTimeout.current() }.getOrDefault(-1)

    /** The timeout the panel uses: while a screen-timeout sleep holds it ([held]), the one its wake restores. */
    fun configuredScreenOffTimeoutMs(held: DisplacedScreenTimeout?): Int =
        held?.displacedMs?.takeIf { it > 0 } ?: screenOffTimeoutMs()

    fun setScreenOffTimeout(ms: Int, held: DisplacedScreenTimeout?): Boolean = synchronized(timeoutCustodyLock) {
        runCatching {
            val portal = portalSleepTimeout
            val savedPortal = portalSavedState
            if (portal == null || savedPortal == null) return@runCatching screenTimeout.set(ms, held)
            val onRejected = discardNewCaptureOnRejection(savedPortal)
            portal.prepare(savedPortal) && screenTimeout.set(ms, held, onRejected) &&
                portal.applyAlongsideExplicitTimeout(ms, savedPortal) != PortalStandbyOutcome.FAILED
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "ha-paneld/brightness"
        internal const val MIN_VISIBLE = 10 // shared command floor: a dim command must never blank the panel
        private const val EFFECTIVE_TTL_MS = 5_000L // effective-backlight read cache (UI polls + reconcile ticks)
        internal const val RAMP_SETTLE_MS = 3_000L // Android brightness ramp window (~1.3 s measured, up to 2 s modeled)
    }
}

/** One ordering boundary around the complete framework + hardware brightness transaction. */
internal class BrightnessWriteSequencer(
    private val actuator: Actuator,
    private val successfulWrites: BacklightWriteTracker,
    private val elapsedRealtimeMs: ElapsedRealtimeSource,
) {
    @Synchronized fun write(level: Int): Boolean = actuator.apply(level).also { accepted ->
        if (accepted) successfulWrites.record(elapsedRealtimeMs.read())
    }

    /** Primitive seams keep repeated low-end-device writes allocation-free. */
    internal fun interface Actuator { fun apply(level: Int): Boolean }
    internal fun interface ElapsedRealtimeSource { fun read(): Long }
}

/** Successful-write recency belongs to the actuator; policy only takes atomic snapshots. */
internal class BacklightWriteTracker {
    private val lastWriteElapsed = AtomicLong(Long.MIN_VALUE)

    fun record(elapsedRealtimeMs: Long) = lastWriteElapsed.set(elapsedRealtimeMs)
    fun snapshot(): Long = lastWriteElapsed.get()
}

/** Android's `SCREEN_BRIGHTNESS` setting, as the one seam [BrightnessController] reads and writes it through. */
internal interface BrightnessSetting {
    /** Select manual mode and write [value]; true when Android accepted it. May throw [SecurityException]. */
    fun write(value: Int): Boolean

    /** The raw setting, or null when it has never been set. */
    fun read(): Int?
}

internal class SystemBrightnessSetting(private val context: Context) : BrightnessSetting {
    override fun write(value: Int): Boolean {
        Settings.System.putInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
        )
        return Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
    }

    override fun read(): Int? = try {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    } catch (e: Settings.SettingNotFoundException) {
        null
    }
}

private fun systemScreenTimeout(context: Context) = ScreenTimeoutController(
    read = {
        Settings.System.getInt(
            context.contentResolver,
            Settings.System.SCREEN_OFF_TIMEOUT,
            -1,
        )
    },
    write = { value ->
        Settings.System.putInt(
            context.contentResolver,
            Settings.System.SCREEN_OFF_TIMEOUT,
            value,
        )
    },
)

/**
 * Android's lowest brightness setting on the 0..255 scale, from the framework's own configuration: the float
 * form where the platform sets it (mapped as Android maps it, 1 + 254 f), else the integer one. Android never
 * drives the node below it. 255 when neither can be read, which makes every write also go to the node.
 */
internal fun androidBrightnessSettingMinimum(): Int = runCatching {
    val res = android.content.res.Resources.getSystem()
    val fromFloat = if (android.os.Build.VERSION.SDK_INT >= 29) {
        res.getIdentifier("config_screenBrightnessSettingMinimumFloat", "dimen", "android")
            .takeIf { it != 0 }?.let { res.getFloat(it) }?.takeIf { it in 0f..1f }
            ?.let { Math.round(1f + 254f * it) }
    } else {
        null
    }
    fromFloat ?: res.getIdentifier("config_screenBrightnessSettingMinimum", "integer", "android")
        .takeIf { it != 0 }?.let(res::getInteger)
}.getOrNull()?.takeIf { it in 1..255 } ?: 255
