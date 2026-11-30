package io.panelassistant.android.platform

import android.content.Context
import android.database.ContentObserver
import android.provider.Settings
import android.util.Log

/**
 * Puts this app's accessibility service back when something removes it while the service runs.
 *
 * Startup already repairs a missing service, but a removal after startup stayed until the next start:
 * on a Sonoff NSPanel Pro 120 the owner saw the switch turn off when the vendor NSPanelPro app ran.
 * Each change to Android's enabled list schedules one check [DELAY_MS] later and makes any earlier
 * check stale, so the app's own short remove-and-add rebinds (startup repair, window-content rebind,
 * both 1.5 s) settle before it looks. Only the newest check may write, and it stops at each write
 * route once it is stale, closed or [isStopping]. It restores only this app's entry.
 *
 * Not covered: a force-stop of this app. Android drops the entry then, and no observer runs in a
 * stopped app; the startup repair restores it at the next start.
 */
internal class AccessibilityRestoreObserver(
    private val listed: () -> Boolean?,
    private val restore: (admitted: () -> Boolean) -> PanelPermissionRepair.Outcome,
    private val schedule: (Long, () -> Unit) -> () -> Unit,
    private val isStopping: () -> Boolean,
) {
    private var pending: (() -> Unit)? = null
    private var generation = 0L
    private var closed = false

    /** Android's list changed; check again once it has been quiet for [DELAY_MS]. */
    @Synchronized
    fun onChange() {
        if (closed || isStopping()) return
        pending?.invoke()
        val current = ++generation
        pending = schedule(DELAY_MS) { check(current) }
    }

    @Synchronized
    fun close() {
        closed = true
        generation++
        pending?.invoke()
        pending = null
    }

    @Synchronized
    private fun current(check: Long) = !closed && check == generation

    private fun admitted(check: Long) = current(check) && !isStopping()

    private fun check(check: Long) {
        if (!admitted(check) || runCatching(listed).getOrNull() != false) return
        when (val outcome = runCatching { restore { admitted(check) } }.getOrElse { PanelPermissionRepair.Outcome.UNREADABLE }) {
            PanelPermissionRepair.Outcome.CLAIMED -> Log.i(TAG, "accessibility service was removed; restored it")
            PanelPermissionRepair.Outcome.HELD -> Unit
            else -> Log.w(TAG, "accessibility service was removed and not restored (${outcome.name.lowercase()})")
        }
    }

    companion object {
        const val DELAY_MS = 5_000L
        private const val TAG = "ha-paneld/permissions"

        fun observe(
            context: Context,
            schedule: (Long, () -> Unit) -> () -> Unit,
            isStopping: () -> Boolean,
        ): AutoCloseable? = runCatching {
            val restorer = AccessibilityRestoreObserver(
                listed = {
                    PanelPermissionRepair.accessibilityHeld(
                        context.packageName,
                        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                        true,
                    )
                },
                restore = { admitted -> PanelPermissionRepair.restoreAccessibility(context, admitted) },
                schedule = schedule,
                isStopping = isStopping,
            )
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) = restorer.onChange()
            }
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer,
            )
            // A removal between the startup repair and this registration has no change still to come.
            restorer.onChange()
            AutoCloseable {
                restorer.close()
                runCatching { context.contentResolver.unregisterContentObserver(observer) }
            }
        }.onFailure { Log.w(TAG, "could not watch the accessibility service", it) }.getOrNull()
    }
}

/**
 * The service's one registration. Teardown marks the service stopping before it closes this, so a
 * close before [open] leaves nothing registered and one that races [open] closes what it registered.
 */
internal class AccessibilityRestoreRegistration(private val isStopping: () -> Boolean) {
    private var current: AutoCloseable? = null
    private var closed = false

    @Synchronized
    fun open(register: () -> AutoCloseable?) {
        if (closed || current != null || isStopping()) return
        current = register()
        if (isStopping()) close()
    }

    @Synchronized
    fun close() {
        closed = true
        current?.close()
        current = null
    }
}
