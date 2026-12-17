package io.panelassistant.android.control

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.provider.Settings
import android.util.Log

/** Platform seam for reading and writing `Settings.Global.adb_enabled` via `WRITE_SECURE_SETTINGS`. */
internal interface UsbAdbStore {
    fun canWriteSecureSettings(): Boolean
    fun readAdbEnabled(): Boolean?
    fun writeAdbEnabled(enabled: Boolean): Boolean
}

internal class AndroidUsbAdbStore(context: Context) : UsbAdbStore {
    private val app = context.applicationContext ?: context

    override fun canWriteSecureSettings(): Boolean = runCatching {
        app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    override fun readAdbEnabled(): Boolean? = when (
        runCatching { Settings.Global.getString(app.contentResolver, Settings.Global.ADB_ENABLED) }.getOrNull()
    ) {
        "1" -> true
        "0" -> false
        else -> null
    }

    override fun writeAdbEnabled(enabled: Boolean): Boolean {
        val target = if (enabled) 1 else 0
        return runCatching {
            Settings.Global.putInt(app.contentResolver, Settings.Global.ADB_ENABLED, target) &&
                Settings.Global.getInt(app.contentResolver, Settings.Global.ADB_ENABLED, -1) == target
        }.getOrDefault(false)
    }
}

/**
 * Restores `Settings.Global.adb_enabled = 1` on Meta Portal panels when the owner explicitly opts in.
 *
 * Portal OS vendor background services reset `adb_enabled` to 0 during configuration/account sync,
 * and `aloha`/`cipher` vendor init stops `adbd` early at boot. With `WRITE_SECURE_SETTINGS` granted,
 * an ordinary app can restore USB ADB at boot/service startup and via a `ContentObserver` on
 * `Settings.Global.getUriFor("adb_enabled")`.
 *
 * Scope bounds:
 * - Opt-in only (`optInEnabled` defaults to false); never enables USB ADB on its own and never
 *   disables ADB when turned off.
 * - USB ADB only: TCP/network ADB (`service.adb.tcp.port`) requires shell/root and cannot persist
 *   for an ordinary app.
 * - Runs reconciliation inside [inAdbTurn] (defaulting to [ManagedNetworkAdb.turn]) and under one
 *   monitor with pre- and post-write authority checks: an in-flight read or provider write cannot
 *   leave ADB enabled after a competing ADB-off policy (`adb_keep_off` / managed lease) activates,
 *   and opt-out stops and joins this restorer before committing `usb_adb_persist=false`.
 * - Only writes over an observed OFF (`"0"`) state; unreadable (`null`) values never trigger writes.
 * - Debounces observer changes and caps consecutive failed writes so a rejected write never spins.
 */
internal class PortalUsbAdbRestorer(
    private val store: UsbAdbStore,
    private val optInEnabled: () -> Boolean,
    private val blocked: () -> Boolean,
    private val schedule: (Long, () -> Unit) -> () -> Unit,
    private val onRestored: () -> Unit = {},
    private val delayMs: Long = DELAY_MS,
    private val competingPolicyBlocked: () -> Boolean = blocked,
    private val inAdbTurn: (() -> ControlApplyOutcome) -> ControlApplyOutcome = { block ->
        ManagedNetworkAdb.turn(refuseIfLate = true, waiting = ControlApplyOutcome.FAILED, press = block)
    },
) {
    private var pending: (() -> Unit)? = null
    private var generation = 0L
    @Volatile private var closed = false
    private var consecutiveFailures = 0

    /** Immediate startup / boot / explicit opt-in reconciliation. */
    fun reconcileNow(): ControlApplyOutcome = runReconcile(expectedGeneration = null, resetFailures = true)

    /** `Settings.Global.adb_enabled` changed; check again once quiet for [delayMs]. */
    @Synchronized
    fun onChange() {
        if (closed || !optInEnabled() || blocked()) return
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return
        pending?.invoke()
        val current = ++generation
        pending = schedule(delayMs) { runReconcile(expectedGeneration = current, resetFailures = false) }
    }

    /**
     * Mark closed immediately (visible without waiting for the lock so any in-flight read aborts
     * before writing), then join any active reconcile and cancel pending debounced work.
     */
    fun close() {
        closed = true
        synchronized(this) {
            generation++
            pending?.invoke()
            pending = null
        }
    }

    private fun runReconcile(expectedGeneration: Long?, resetFailures: Boolean): ControlApplyOutcome {
        var notifyRestored = false
        val outcome = inAdbTurn {
            synchronized(this) {
                if (closed) return@synchronized ControlApplyOutcome.FAILED
                if (expectedGeneration != null && expectedGeneration != generation) {
                    return@synchronized ControlApplyOutcome.APPLIED
                }
                if (resetFailures) consecutiveFailures = 0
                if (expectedGeneration != null && consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    return@synchronized ControlApplyOutcome.FAILED
                }
                if (blocked()) return@synchronized ControlApplyOutcome.FAILED
                if (!optInEnabled()) return@synchronized ControlApplyOutcome.APPLIED
                if (!store.canWriteSecureSettings()) {
                    if (expectedGeneration != null) {
                        consecutiveFailures = MAX_CONSECUTIVE_FAILURES
                        Log.w(TAG, "WRITE_SECURE_SETTINGS missing — stopping USB ADB restore attempts")
                    }
                    return@synchronized ControlApplyOutcome.UNAVAILABLE
                }
                when (runCatching(store::readAdbEnabled).getOrNull()) {
                    true -> {
                        consecutiveFailures = 0
                        return@synchronized ControlApplyOutcome.APPLIED
                    }
                    // Only restore an observed OFF ("0"); never write over an unreadable/redacted value.
                    null -> return@synchronized ControlApplyOutcome.FAILED
                    false -> Unit
                }
                // Re-verify authority immediately before writing so an opt-out, close, or ADB policy
                // change arriving while the read or permission check ran can never be overwritten.
                if (closed || !optInEnabled() || blocked()) return@synchronized ControlApplyOutcome.FAILED
                if (expectedGeneration != null && expectedGeneration != generation) {
                    return@synchronized ControlApplyOutcome.APPLIED
                }
                val restored = runCatching { store.writeAdbEnabled(true) }.getOrDefault(false)
                if (!restored) {
                    val failures = ++consecutiveFailures
                    Log.w(TAG, "could not restore USB ADB (attempt $failures/$MAX_CONSECUTIVE_FAILURES)")
                    return@synchronized ControlApplyOutcome.FAILED
                }
                // If a competing ADB-off policy (Keep ADB off / managed lease) activated while the
                // SettingsProvider write was in flight, undo our own enable immediately so the
                // competing policy stays in force. Plain owner opt-out never disables ADB.
                if (competingPolicyBlocked()) {
                    runCatching { store.writeAdbEnabled(false) }
                    Log.i(TAG, "competing ADB policy activated during restore; rolled back adb_enabled=0")
                    return@synchronized ControlApplyOutcome.FAILED
                }
                if (closed || !optInEnabled() || blocked()) {
                    return@synchronized ControlApplyOutcome.FAILED
                }
                consecutiveFailures = 0
                notifyRestored = true
                Log.i(
                    TAG,
                    if (expectedGeneration == null) "restored USB ADB (adb_enabled=1)"
                    else "USB ADB was reset to 0; restored adb_enabled=1",
                )
                ControlApplyOutcome.APPLIED
            }
        }
        if (notifyRestored) runCatching(onRestored)
        return outcome
    }

    companion object {
        const val DELAY_MS = 1_500L
        const val MAX_CONSECUTIVE_FAILURES = 3
        private const val TAG = "ha-paneld/usb-adb"

        fun observe(
            context: Context,
            optInEnabled: () -> Boolean,
            blocked: () -> Boolean,
            competingPolicyBlocked: () -> Boolean,
            schedule: (Long, () -> Unit) -> () -> Unit,
            onRestored: () -> Unit = {},
        ): Handle? = runCatching {
            val restorer = PortalUsbAdbRestorer(
                store = AndroidUsbAdbStore(context),
                optInEnabled = optInEnabled,
                blocked = blocked,
                competingPolicyBlocked = competingPolicyBlocked,
                schedule = schedule,
                onRestored = onRestored,
            )
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) = restorer.onChange()
            }
            context.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ADB_ENABLED),
                false,
                observer,
            )
            Handle(restorer) {
                restorer.close()
                runCatching { context.contentResolver.unregisterContentObserver(observer) }
            }
        }.onFailure { Log.w(TAG, "could not observe USB ADB setting", it) }.getOrNull()
    }

    internal class Handle(
        val restorer: PortalUsbAdbRestorer,
        private val closeAction: () -> Unit,
    ) : AutoCloseable {
        override fun close() = closeAction()
    }
}

/**
 * The service's one USB ADB persistence registration. Teardown marks stopping before closing this,
 * so an open racing teardown closes cleanly and toggling the opt-in off immediately unregisters it.
 */
internal class PortalUsbAdbRegistration(private val isStopping: () -> Boolean) {
    private var current: PortalUsbAdbRestorer.Handle? = null
    private var closed = false

    @Synchronized
    fun open(register: () -> PortalUsbAdbRestorer.Handle?): PortalUsbAdbRestorer.Handle? {
        if (closed || isStopping()) return null
        current?.let { return it }
        val handle = register() ?: return null
        current = handle
        if (isStopping()) {
            closeHandleLocked()
            return null
        }
        return handle
    }

    @Synchronized
    fun stop() {
        closeHandleLocked()
    }

    @Synchronized
    fun close() {
        closed = true
        closeHandleLocked()
    }

    private fun closeHandleLocked() {
        current?.close()
        current = null
    }
}
