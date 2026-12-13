package io.panelassistant.android.control

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.panelassistant.android.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Platform seam for Meta Portal's two-stage display standby timeout settings in `Settings.Secure`.
 *
 * Portal OS separates ambient timeout (`Settings.System.screen_off_timeout`) from charging standby
 * sleep (`Settings.Secure.sleep_timeout_charging`, plus `sleep_timeout_discharging` and
 * `portal_battery_optimization_enabled` on battery-powered Portal Go, `terry`). Whenever
 * `screen_off_timeout` or power state changes, Portal OS overwrites `Settings.Secure.sleep_timeout`
 * from those keys.
 */
internal interface PortalSleepTimeoutStore {
    val isBatteryPortal: Boolean
    fun canWriteSecureSettings(): Boolean
    fun readSecureInt(key: String): Int?
    fun writeSecureInt(key: String, value: Int): Boolean
    fun readScreensaverComponents(): String?
}

internal class AndroidPortalSleepTimeoutStore(
    context: Context,
    device: String = Build.DEVICE,
) : PortalSleepTimeoutStore {
    private val app = context.applicationContext ?: context
    override val isBatteryPortal: Boolean = MetaPortalSupport.isBatteryPortalDevice(device)

    override fun canWriteSecureSettings(): Boolean = runCatching {
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    override fun readSecureInt(key: String): Int? = runCatching {
        Settings.Secure.getInt(app.contentResolver, key)
    }.getOrNull()

    override fun writeSecureInt(key: String, value: Int): Boolean = runCatching {
        Settings.Secure.putInt(app.contentResolver, key, value) &&
            Settings.Secure.getInt(app.contentResolver, key) == value
    }.getOrDefault(false)

    override fun readScreensaverComponents(): String? = runCatching {
        Settings.Secure.getString(app.contentResolver, PortalSleepTimeoutCustody.SCREENSAVER_COMPONENTS)
    }.getOrNull()
}

/** Which Panel Assistant mode currently owns Portal's two-stage standby timeout override. */
internal enum class PortalStandbyMode(val wire: String) {
    NONE("none"),
    PREVENT_IDLE_DIM("prevent_idle_dim"),
    EXPLICIT_TIMEOUT("explicit_timeout"),
    PENDING_RELEASE("pending_release");

    companion object {
        fun fromWire(value: String?): PortalStandbyMode =
            entries.firstOrNull { it.wire == value } ?: NONE
    }
}

/** Result of a Portal standby custody operation. */
internal enum class PortalStandbyOutcome {
    /** Secure standby keys and durable custody markers match the requested state. */
    APPLIED,
    /** `WRITE_SECURE_SETTINGS` is absent with no held custody to release; ambient timeout still works. */
    NO_PERMISSION,
    /** A baseline read, durable commit, Secure write, or baseline clear failed; caller must not claim success. */
    FAILED,
}

/** Durable prior values captured before Portal standby sleep custody overwrites them (`null` = not captured). */
internal interface PortalSleepTimeoutSavedState {
    val savedSleepTimeoutCharging: Int?
    val savedSleepTimeoutDischarging: Int?
    val savedBatteryOptimization: Int?
    val savedSleepTimeoutEffective: Int?
    val standbyMode: PortalStandbyMode
    val explicitAmbientTimeoutMs: Int

    val standbyApplied: Boolean get() = standbyMode != PortalStandbyMode.NONE
    val hasSavedBaselines: Boolean
        get() = savedSleepTimeoutCharging != null ||
            savedSleepTimeoutDischarging != null ||
            savedBatteryOptimization != null ||
            savedSleepTimeoutEffective != null

    /** True when prevent_idle_dim custody (or deferred/partial baselines from it) still needs release. */
    fun needsPreventIdleDimRelease(): Boolean =
        standbyMode == PortalStandbyMode.PREVENT_IDLE_DIM ||
            standbyMode == PortalStandbyMode.PENDING_RELEASE ||
            (standbyMode == PortalStandbyMode.NONE && hasSavedBaselines)

    /** Durably persist captured or cleared baselines (publishOnlyWhenDurable) before any Secure write. */
    fun commitBaselines(charging: Int?, discharging: Int?, batteryOpt: Int?, effective: Int?): Boolean

    /** Durably persist the active custody mode (and explicit ambient target when in EXPLICIT_TIMEOUT). */
    fun commitState(mode: PortalStandbyMode, explicitAmbientMs: Int = explicitAmbientTimeoutMs): Boolean
}

internal class ConfigPortalSleepTimeoutSavedState(private val config: Config) : PortalSleepTimeoutSavedState {
    override val savedSleepTimeoutCharging: Int? get() = config.savedPortalSleepTimeoutCharging
    override val savedSleepTimeoutDischarging: Int? get() = config.savedPortalSleepTimeoutDischarging
    override val savedBatteryOptimization: Int? get() = config.savedPortalBatteryOptimization
    override val savedSleepTimeoutEffective: Int? get() = config.savedPortalSleepTimeoutEffective
    override val standbyMode: PortalStandbyMode get() = PortalStandbyMode.fromWire(config.portalSleepTimeoutMode)
    override val explicitAmbientTimeoutMs: Int get() = config.portalExplicitAmbientTimeoutMs

    override fun commitBaselines(charging: Int?, discharging: Int?, batteryOpt: Int?, effective: Int?): Boolean =
        config.commitPortalSleepTimeoutBaselines(charging, discharging, batteryOpt, effective)

    override fun commitState(mode: PortalStandbyMode, explicitAmbientMs: Int): Boolean =
        config.commitPortalSleepTimeoutState(mode.wire, explicitAmbientMs)
}

/**
 * Coordinates Portal OS's two-stage standby timeout keys alongside `Settings.System.screen_off_timeout`
 * and handles Portal OS's one-time vendor-dream reset (5 min ambient / 15 min standby when
 * `screensaver_components` names Meta's `HomeDreamService`).
 *
 * Every secure write runs only after the caller's ambient `screen_off_timeout` write was accepted,
 * after all required original Secure values are read cleanly, and after newly captured baselines
 * are committed with durable visibility (`publishOnlyWhenDurable`). On OFF, baselines and custody
 * markers are cleared only after every Secure restore (including effective `sleep_timeout`) and
 * durable clear commit succeed.
 */
internal class PortalSleepTimeoutCustody(
    private val store: PortalSleepTimeoutStore,
) {
    private val loggedMissingPermission = AtomicBoolean(false)
    private val vendorDreamResetRecovered = AtomicBoolean(false)

    /**
     * Apply or release Portal standby timeout custody for `prevent_idle_dim` after
     * `Settings.System.screen_off_timeout` was accepted.
     *
     * Pass [captureBaseline] = `false` for vendor-dream reset recovery so Portal OS's forced 15 min
     * value is never saved over the owner's prior baseline.
     */
    /** Read-only snapshot of live `Settings.Secure.sleep_timeout` before an ambient write can trigger Portal OS recomputation. */
    fun readEffectiveTimeout(): Int? = store.readSecureInt(SLEEP_TIMEOUT)

    fun applyStandby(
        keepAwake: Boolean,
        saved: PortalSleepTimeoutSavedState,
        captureBaseline: Boolean = true,
        effectiveBaselineSource: () -> Int? = { store.readSecureInt(SLEEP_TIMEOUT) },
    ): PortalStandbyOutcome {
        if (!store.canWriteSecureSettings()) {
            logMissingPermissionOnce()
            return if (!keepAwake && (saved.standbyApplied || saved.hasSavedBaselines)) {
                PortalStandbyOutcome.FAILED
            } else {
                PortalStandbyOutcome.NO_PERMISSION
            }
        }
        return if (keepAwake) {
            writeNeverStandby(
                saved = saved,
                mode = PortalStandbyMode.PREVENT_IDLE_DIM,
                explicitAmbientMs = -1,
                captureBaseline = captureBaseline,
                effectiveBaselineSource = effectiveBaselineSource,
            )
        } else {
            restoreSavedStandby(saved)
        }
    }

    /**
     * Upgrade-safe one-shot startup path: an installation upgraded from a release that only raised
     * `screen_off_timeout` already has `preventIdleDimApplied = true`, so apply the missing Portal
     * standby timeout keys once without overwriting an owner-adjusted `screen_off_timeout`.
     */
    fun applyStandbyOnlyAtStart(saved: PortalSleepTimeoutSavedState): PortalStandbyOutcome {
        if (saved.standbyMode == PortalStandbyMode.PREVENT_IDLE_DIM) return PortalStandbyOutcome.APPLIED
        return applyStandby(keepAwake = true, saved = saved, captureBaseline = true)
    }

    /**
     * After an explicit `screen_off_timeout` write succeeds, disable Portal's separate standby
     * timeout (`sleep_timeout_charging = -1`, plus discharging settings on `terry`) so the chosen
     * `screen_off_timeout` governs display sleep cleanly, and record [explicitAmbientMs] for
     * vendor-dream reset recovery.
     */
    fun applyAlongsideExplicitTimeout(
        explicitAmbientMs: Int,
        saved: PortalSleepTimeoutSavedState,
        captureBaseline: Boolean = true,
        effectiveBaselineSource: () -> Int? = { store.readSecureInt(SLEEP_TIMEOUT) },
    ): PortalStandbyOutcome {
        if (!store.canWriteSecureSettings()) {
            logMissingPermissionOnce()
            return PortalStandbyOutcome.NO_PERMISSION
        }
        return writeNeverStandby(
            saved = saved,
            mode = PortalStandbyMode.EXPLICIT_TIMEOUT,
            explicitAmbientMs = explicitAmbientMs,
            captureBaseline = captureBaseline,
            effectiveBaselineSource = effectiveBaselineSource,
        )
    }

    /**
     * Defer standby release during a held screen-timeout sleep until [ScreenController] writes the
     * deferred ambient timeout on wake, so Portal OS's ambient-change recompute cannot overwrite
     * a distinct restored `sleep_timeout` (e.g. `-1` or `1_800_000`) with `sleep_timeout_charging`.
     */
    fun deferReleaseUntilWake(saved: PortalSleepTimeoutSavedState): PortalStandbyOutcome {
        if (!saved.standbyApplied && !saved.hasSavedBaselines) return PortalStandbyOutcome.APPLIED
        if (!store.canWriteSecureSettings()) {
            logMissingPermissionOnce()
            return PortalStandbyOutcome.FAILED
        }
        return if (saved.commitState(PortalStandbyMode.PENDING_RELEASE, -1)) {
            PortalStandbyOutcome.APPLIED
        } else {
            PortalStandbyOutcome.FAILED
        }
    }

    /**
     * After [ScreenController] restores a displaced ambient timeout on wake, complete any deferred
     * standby release or re-confirm Portal standby stays disabled if keep-awake / explicit timeout
     * owns it.
     */
    fun settleAfterDisplacedWake(
        keepAwakeRequested: Boolean,
        saved: PortalSleepTimeoutSavedState,
    ): PortalStandbyOutcome {
        if (saved.standbyMode == PortalStandbyMode.PENDING_RELEASE) {
            return applyStandby(keepAwake = false, saved = saved, captureBaseline = false)
        }
        val targetMode = when {
            keepAwakeRequested -> PortalStandbyMode.PREVENT_IDLE_DIM
            saved.standbyMode == PortalStandbyMode.EXPLICIT_TIMEOUT -> PortalStandbyMode.EXPLICIT_TIMEOUT
            else -> return PortalStandbyOutcome.APPLIED
        }
        if (!store.canWriteSecureSettings()) {
            logMissingPermissionOnce()
            return PortalStandbyOutcome.NO_PERMISSION
        }
        val explicitMs = if (targetMode == PortalStandbyMode.EXPLICIT_TIMEOUT) saved.explicitAmbientTimeoutMs else -1
        return writeNeverStandby(
            saved = saved,
            mode = targetMode,
            explicitAmbientMs = explicitMs,
            captureBaseline = !saved.standbyApplied,
        )
    }

    /**
     * Detect and claim at most one recovery from Portal OS's one-time vendor-dream reset: when
     * `screensaver_components` names Meta's `HomeDreamService`, Portal OS resets `screen_off_timeout`
     * to 5 min (`300000`) and `sleep_timeout_charging` to 15 min (`900000`) once. Capping recovery
     * to one attempt prevents fighting a genuine owner change or looping if writes are refused.
     */
    fun claimVendorDreamResetRecovery(screenOffTimeoutMs: Int): Boolean {
        if (vendorDreamResetRecovered.get()) return false
        val screensaver = store.readScreensaverComponents()
        val charging = store.readSecureInt(SLEEP_TIMEOUT_CHARGING)
        if (!isVendorDreamResetSignature(screensaver, screenOffTimeoutMs, charging)) return false
        return vendorDreamResetRecovered.compareAndSet(false, true)
    }

    private fun writeNeverStandby(
        saved: PortalSleepTimeoutSavedState,
        mode: PortalStandbyMode,
        explicitAmbientMs: Int,
        captureBaseline: Boolean,
        effectiveBaselineSource: () -> Int? = { store.readSecureInt(SLEEP_TIMEOUT) },
    ): PortalStandbyOutcome {
        if (captureBaseline) {
            var nextCharging = saved.savedSleepTimeoutCharging
            var nextDischarging = saved.savedSleepTimeoutDischarging
            var nextBatteryOpt = saved.savedBatteryOptimization
            var nextEffective = saved.savedSleepTimeoutEffective

            if (nextCharging == null) {
                val raw = store.readSecureInt(SLEEP_TIMEOUT_CHARGING)
                if (raw == null || raw < PORTAL_NEVER_SLEEP) {
                    Log.w(TAG, "cannot read Portal $SLEEP_TIMEOUT_CHARGING baseline ($raw) — refusing override")
                    return PortalStandbyOutcome.FAILED
                }
                nextCharging = raw
            }
            if (nextEffective == null) {
                val raw = effectiveBaselineSource()
                if (raw == null || raw < PORTAL_NEVER_SLEEP) {
                    Log.w(TAG, "cannot read Portal $SLEEP_TIMEOUT baseline ($raw) — refusing override")
                    return PortalStandbyOutcome.FAILED
                }
                nextEffective = raw
            }
            if (store.isBatteryPortal) {
                if (nextDischarging == null) {
                    val raw = store.readSecureInt(SLEEP_TIMEOUT_DISCHARGING)
                    if (raw == null || raw < PORTAL_NEVER_SLEEP) {
                        Log.w(TAG, "cannot read Portal $SLEEP_TIMEOUT_DISCHARGING baseline ($raw) — refusing override")
                        return PortalStandbyOutcome.FAILED
                    }
                    nextDischarging = raw
                }
                if (nextBatteryOpt == null) {
                    val raw = store.readSecureInt(PORTAL_BATTERY_OPTIMIZATION_ENABLED)
                    if (raw == null || raw < 0) {
                        Log.w(TAG, "cannot read Portal $PORTAL_BATTERY_OPTIMIZATION_ENABLED baseline ($raw) — refusing override")
                        return PortalStandbyOutcome.FAILED
                    }
                    nextBatteryOpt = raw
                }
            }
            val changed = nextCharging != saved.savedSleepTimeoutCharging ||
                nextDischarging != saved.savedSleepTimeoutDischarging ||
                nextBatteryOpt != saved.savedBatteryOptimization ||
                nextEffective != saved.savedSleepTimeoutEffective
            if (changed && !saved.commitBaselines(nextCharging, nextDischarging, nextBatteryOpt, nextEffective)) {
                Log.w(TAG, "could not durably commit Portal standby timeout baselines — refusing to override Secure keys")
                return PortalStandbyOutcome.FAILED
            }
        }

        val chargingOk = store.writeSecureInt(SLEEP_TIMEOUT_CHARGING, PORTAL_NEVER_SLEEP)
        val batteryOk = if (store.isBatteryPortal) {
            val dischargingOk = store.writeSecureInt(SLEEP_TIMEOUT_DISCHARGING, PORTAL_NEVER_SLEEP)
            val batteryOptOk = store.writeSecureInt(PORTAL_BATTERY_OPTIMIZATION_ENABLED, 0)
            dischargingOk && batteryOptOk
        } else {
            true
        }
        val sleepTimeoutOk = if (store.readSecureInt(SLEEP_TIMEOUT) == PORTAL_NEVER_SLEEP) {
            true
        } else {
            store.writeSecureInt(SLEEP_TIMEOUT, PORTAL_NEVER_SLEEP)
        }
        val writesOk = chargingOk && batteryOk && sleepTimeoutOk
        if (!writesOk) {
            Log.w(TAG, "Portal two-stage sleep timeout incomplete (charging=$chargingOk battery=$batteryOk sleep=$sleepTimeoutOk)")
            return PortalStandbyOutcome.FAILED
        }
        if (!saved.commitState(mode, explicitAmbientMs)) {
            Log.w(TAG, "could not durably commit Portal standby custody state ($mode)")
            return PortalStandbyOutcome.FAILED
        }
        Log.d(TAG, "Portal two-stage sleep timeout applied (mode=$mode, batteryPortal=${store.isBatteryPortal})")
        return PortalStandbyOutcome.APPLIED
    }

    private fun restoreSavedStandby(saved: PortalSleepTimeoutSavedState): PortalStandbyOutcome {
        val charging = saved.savedSleepTimeoutCharging
        val discharging = saved.savedSleepTimeoutDischarging
        val batteryOpt = saved.savedBatteryOptimization
        val effective = saved.savedSleepTimeoutEffective

        var ok = true
        if (charging != null && !store.writeSecureInt(SLEEP_TIMEOUT_CHARGING, charging)) ok = false
        if (store.isBatteryPortal) {
            if (discharging != null && !store.writeSecureInt(SLEEP_TIMEOUT_DISCHARGING, discharging)) ok = false
            if (batteryOpt != null && !store.writeSecureInt(PORTAL_BATTERY_OPTIMIZATION_ENABLED, batteryOpt)) ok = false
        }
        if (effective != null && !store.writeSecureInt(SLEEP_TIMEOUT, effective)) ok = false
        if (!ok) return PortalStandbyOutcome.FAILED

        // Keep the complete baseline intact across any partial restore failure; clear everything
        // atomically only once every Secure key has been restored cleanly.
        if (saved.hasSavedBaselines && !saved.commitBaselines(null, null, null, null)) {
            Log.w(TAG, "could not durably clear restored Portal standby timeout baselines")
            return PortalStandbyOutcome.FAILED
        }
        if (!saved.commitState(PortalStandbyMode.NONE, -1)) {
            Log.w(TAG, "could not durably clear Portal standby custody marker")
            return PortalStandbyOutcome.FAILED
        }
        return PortalStandbyOutcome.APPLIED
    }

    private fun logMissingPermissionOnce() {
        if (loggedMissingPermission.compareAndSet(false, true)) {
            Log.i(TAG, "WRITE_SECURE_SETTINGS not granted — skipping Portal sleep_timeout_charging custody")
        }
    }

    companion object {
        private const val TAG = "ha-paneld/brightness"

        const val SLEEP_TIMEOUT_CHARGING = "sleep_timeout_charging"
        const val SLEEP_TIMEOUT_DISCHARGING = "sleep_timeout_discharging"
        const val PORTAL_BATTERY_OPTIMIZATION_ENABLED = "portal_battery_optimization_enabled"
        const val SLEEP_TIMEOUT = "sleep_timeout"
        const val SCREENSAVER_COMPONENTS = "screensaver_components"
        const val PORTAL_NEVER_SLEEP = -1
        const val VENDOR_DREAM_RESET_AMBIENT_MS = 300_000
        const val VENDOR_DREAM_RESET_STANDBY_MS = 900_000
        private const val VENDOR_HOME_DREAM_SIMPLE_NAME = "HomeDreamService"

        /**
         * Match only Meta Portal's vendor home dream component in `Settings.Secure.screensaver_components`
         * (e.g. `com.facebook.alohaapps.launcher/.HomeDreamService`), never other vendor dreams such as
         * Superframe or arbitrary package substrings.
         */
        fun isVendorHomeDream(screensaverComponents: String?): Boolean {
            val raw = screensaverComponents?.trim().orEmpty()
            if (raw.isEmpty()) return false
            return raw.split(',').any { entry ->
                val slash = entry.indexOf('/')
                if (slash <= 0 || slash == entry.lastIndex) return@any false
                val pkg = entry.substring(0, slash).trim()
                val cls = entry.substring(slash + 1).trim()
                if (!pkg.startsWith("com.facebook.aloha") && !pkg.startsWith("com.facebook.portal")) {
                    return@any false
                }
                val simpleName = cls.substringAfterLast('.').substringAfterLast('$')
                simpleName == VENDOR_HOME_DREAM_SIMPLE_NAME
            }
        }

        fun isVendorDreamResetSignature(
            screensaverComponents: String?,
            screenOffTimeoutMs: Int,
            sleepTimeoutChargingMs: Int?,
        ): Boolean = isVendorHomeDream(screensaverComponents) &&
            screenOffTimeoutMs == VENDOR_DREAM_RESET_AMBIENT_MS &&
            sleepTimeoutChargingMs == VENDOR_DREAM_RESET_STANDBY_MS
    }
}
