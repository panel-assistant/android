package io.panelassistant.android.control

import java.util.Collections
import java.util.IdentityHashMap

/**
 * Process-local foreground state across every screen-showing Activity in this app.
 *
 * Unlike [BuiltinDashboard.foreground] — which stays strictly about `DashboardActivity` so the kiosk
 * return loop, dashboard watchdog, pacer, and PixelCopy snapshot never mistake settings or a wizard for
 * the dashboard — this tracks whether ANY of the app's own screen activities is currently in front.
 * [NavbarController] uses this to withdraw the bottom overlay strip while any own screen is in front
 * (each screen detects the reveal swipe inside its own view hierarchy) and to re-arm the strip whenever
 * another app, Android dialog, or file picker comes to the front.
 *
 * Pure Kotlin (no Android imports) so it stays JVM-unit-testable.
 */
object OwnScreenForeground {
    private var dashboardInFront = false
    private val otherActivities = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

    @Volatile
    private var listener: ((Boolean) -> Unit)? = null

    /** True while `DashboardActivity` or any other own screen activity is in front. */
    @Volatile
    var inFront: Boolean = false
        private set

    fun setListener(l: ((Boolean) -> Unit)?) {
        listener = l
    }

    internal fun setDashboardInFront(value: Boolean) {
        val changedTo = synchronized(this) {
            dashboardInFront = value
            recomputeLocked()
        }
        if (changedTo != null) listener?.invoke(changedTo)
    }

    fun setActivityInFront(activity: Any, value: Boolean) {
        val changedTo = synchronized(this) {
            if (value) otherActivities.add(activity) else otherActivities.remove(activity)
            recomputeLocked()
        }
        if (changedTo != null) listener?.invoke(changedTo)
    }

    private fun recomputeLocked(): Boolean? {
        val next = dashboardInFront || otherActivities.isNotEmpty()
        if (next == inFront) return null
        inFront = next
        return next
    }

    /** Clear all state; for JVM test isolation only. */
    internal fun reset() {
        synchronized(this) {
            dashboardInFront = false
            otherActivities.clear()
            inFront = false
            listener = null
        }
    }
}
