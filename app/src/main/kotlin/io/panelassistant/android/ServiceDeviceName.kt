package io.panelassistant.android

import android.content.Context
import android.util.Log
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.AndroidDeviceName

/**
 * The panel's accepted name where the platform shows it: Android's device name and, on a Meta Portal, the
 * name Meta's own editor holds. [config] and [profile] are read when used; [profile] answers null until the
 * service has resolved one.
 */
internal class ServiceDeviceName(
    service: Context,
    private val teardownBoundary: ServiceTeardownBoundary,
    private val config: () -> Config,
    private val profile: () -> DeviceProfile?,
) {
    internal var androidDeviceName = AndroidDeviceName.of(service)
    internal var accessibility: AccessibilityActions = io.panelassistant.android.input.PanelAccessibilityService
    private val portalGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile var portalStatus = "Not requested"
        private set
    // The name Meta's editor last verified in this process. Panel Assistant offers the same name on every
    // new session; once Meta has verified it, opening the editor again would only cover the dashboard.
    // Guarded by portalLock with the generation: Meta answers on its own thread, and a late answer
    // must not mark its name verified after a newer attempt has started.
    private var portalVerified: String? = null
    private val portalLock = Any()

    /** An accepted rename: write Android's device name, and start or cancel Meta's own rename. */
    fun follow() {
        val outcome = androidDeviceName.follow(config().chosenFriendlyName)
        if (outcome != AndroidDeviceName.Outcome.NOT_CHOSEN && outcome != AndroidDeviceName.Outcome.UNCHANGED) {
            Log.i(TAG, "android device name: ${outcome.name.lowercase()}")
        }
        // Only an explicitly accepted name starts Meta's normal flow, including an offer already
        // stored by an older app. Startup/default labels never reach this refresh branch.
        val profile = profile()
        if (!teardownBoundary.isStopping && profile != null &&
            io.panelassistant.android.input.PortalStartupOverlayDismissal.supportsProfile(profile.id)) {
            val name = config().chosenFriendlyName?.takeIf { it.isNotBlank() }
            if (name == null) {
                synchronized(portalLock) { portalGeneration.incrementAndGet() }
                accessibility.cancelPortalRename()
                portalStatus = "No chosen name"
            } else {
                val generation = synchronized(portalLock) {
                    if (name == portalVerified) return@synchronized null
                    // A new attempt may leave Meta's name anywhere until it reports back.
                    portalVerified = null
                    portalStatus = "Pending native verification"
                    portalGeneration.incrementAndGet()
                }
                if (generation != null && !accessibility.renamePortal(name) { success, reason ->
                        synchronized(portalLock) {
                            if (generation == portalGeneration.get()) {
                                portalStatus = if (success) "Verified: $reason" else "Failed: $reason"
                                if (success) portalVerified = name
                            }
                        }
                        if (success) Log.i(TAG, "Meta Portal name: $reason")
                        else Log.w(TAG, "Meta Portal name not verified: $reason")
                    }) {
                    portalStatus = "Failed: accessibility unavailable"
                    Log.w(TAG, "Meta Portal name not verified: accessibility unavailable")
                }
            }
        }
    }

    fun cancel() = accessibility.cancelPortalRename()

    private companion object {
        const val TAG = PaneldService.TAG
    }
}
