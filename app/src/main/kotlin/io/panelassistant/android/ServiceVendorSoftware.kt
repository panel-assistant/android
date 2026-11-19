package io.panelassistant.android

import android.content.Context
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.AndroidScreenPower
import io.panelassistant.android.platform.AndroidVendorSoftwareStore
import io.panelassistant.android.platform.VendorSoftwareMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The service's vendor software baseline: read at start (a system update reboots) and when a package
 * changes while the service runs (a vendor app can update without a reboot). Kept out of PaneldService.
 */
internal class ServiceVendorSoftware(
    private val context: Context,
    private val scope: CoroutineScope,
    private val teardownBoundary: ServiceTeardownBoundary,
    private val profile: () -> DeviceProfile,
    private val system: () -> SystemController,
    private val config: () -> Config,
) {
    private val monitor by lazy {
        VendorSoftwareMonitor(
            store = AndroidVendorSoftwareStore(context),
            read = { VendorSoftwareMonitor.readIdentity(context, profile().vendorHomePackages) },
            checks = ::checks,
        )
    }

    /** Off the caller's thread; a package event for the app itself is never a vendor change. */
    fun observe(changedPackage: String? = null) {
        if (teardownBoundary.isStopping || changedPackage == context.packageName) return
        scope.launch(Dispatchers.IO) { runCatching { monitor.observe() } }
    }

    /**
     * The existing self-checks a vendor change is followed by, as read-only observations: whether the
     * panel still answers HOME (the same proof the installer reads), whether its device admin is still
     * active, and which profile it resolved.
     */
    private fun checks(): Map<String, String> = buildMap {
        put("home", result {
            val config = config()
            val proof = system().homeUiProof(
                config.dashboardPackage, KioskAdminUi.isVisible(),
                requireOwnedHome = config.requiresOwnedHomeProof(setupForegroundRequested = false),
            )
            if (proof.state == "ready") "ok" else "${proof.state}: ${proof.reason}"
        })
        put("admin", result { if (AndroidScreenPower(context).isDeviceAdminActive()) "ok" else "inactive" })
        put("profile", result { profile().id })
    }

    private fun result(read: () -> String): String =
        runCatching(read).getOrElse { "failed: ${it.javaClass.simpleName}" }
}
