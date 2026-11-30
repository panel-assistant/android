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
 * Each change to Android's enabled list schedules one check [DELAY_MS] later, replacing any pending
 * one, so the app's own short remove-and-add rebinds (startup repair, window-content rebind, both
 * 1.5 s) settle before it looks. The check restores only this app's entry and never removes another.
 *
 * Not covered: a force-stop of this app. Android drops the entry then, and no observer runs in a
 * stopped app; the startup repair restores it at the next start.
 */
internal class AccessibilityRestoreObserver(
    private val listed: () -> Boolean?,
    private val restore: () -> PanelPermissionRepair.Outcome,
    private val schedule: (Long, () -> Unit) -> () -> Unit,
    private val isStopping: () -> Boolean,
) {
    private var pending: (() -> Unit)? = null
    private var closed = false

    /** Android's list changed; check again once it has been quiet for [DELAY_MS]. */
    @Synchronized
    fun onChange() {
        if (closed || isStopping()) return
        pending?.invoke()
        pending = schedule(DELAY_MS, ::check)
    }

    @Synchronized
    fun close() {
        closed = true
        pending?.invoke()
        pending = null
    }

    private fun check() {
        synchronized(this) {
            pending = null
            if (closed) return
        }
        if (isStopping() || runCatching(listed).getOrNull() != false) return
        when (val outcome = runCatching(restore).getOrElse { PanelPermissionRepair.Outcome.UNREADABLE }) {
            PanelPermissionRepair.Outcome.CLAIMED -> Log.i(TAG, "accessibility service was removed; restored it")
            PanelPermissionRepair.Outcome.HELD -> Unit
            else -> Log.w(TAG, "accessibility service was removed and could not be restored (${outcome.name.lowercase()})")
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
                restore = { PanelPermissionRepair.restoreAccessibility(context) },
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
