package io.panelassistant.android

import android.content.Context
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.AndroidVendorSoftwareStore
import io.panelassistant.android.platform.VendorSoftwareMonitor
import io.panelassistant.android.platform.observeDeviceAdminActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The service's vendor software baseline: read at start (a system update reboots) and when a package
 * changes while the service runs (a vendor app can update without a reboot). Kept out of PaneldService.
 */
internal class ServiceVendorSoftware(
    private val context: Context,
    scope: CoroutineScope,
    private val teardownBoundary: ServiceTeardownBoundary,
    createMonitor: () -> VendorSoftwareMonitor,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        teardownBoundary: ServiceTeardownBoundary,
        profile: () -> DeviceProfile,
        system: () -> SystemController,
        config: () -> Config,
    ) : this(context, scope, teardownBoundary, {
        VendorSoftwareMonitor(
            store = AndroidVendorSoftwareStore(context),
            read = { VendorSoftwareMonitor.readIdentity(context, profile().vendorHomePackages) },
            checks = { checks(context, profile, system, config) },
            vendorHomePackages = { profile().vendorHomePackages },
        )
    })

    private val monitor by lazy(createMonitor)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val worker = scope.launch(start = CoroutineStart.LAZY) {
        for (request in requests) {
            if (teardownBoundary.isStopping) break
            val state = runCatching { monitor.observe() }.getOrNull()
            val incomplete = state == null || state.pendingChecks != null
            if (incomplete) {
                // The package source or the state store may be temporarily unavailable. One delayed
                // observation also serves replacement broadcasts received before it begins.
                delay(RETRY_DELAY_MS)
                requests.tryReceive()
                if (teardownBoundary.isStopping) break
                runCatching { monitor.observe() }
            }
        }
    }

    /** Off the caller's thread; a package event for the app itself is never a vendor change. */
    fun observe(changedPackage: String? = null) {
        if (teardownBoundary.isStopping || changedPackage == context.packageName) return
        requests.trySend(Unit)
        worker.start()
    }

    internal companion object {
        private const val RETRY_DELAY_MS = 1_000L

        /**
         * The read-only self-checks after a change: the installer's HOME proof, active device admin,
         * and which profile the panel resolved.
         */
        internal fun checks(
            context: Context,
            profile: () -> DeviceProfile,
            system: () -> SystemController,
            config: () -> Config,
        ): Map<String, String> = buildMap {
            put("home", result {
                val settings = config()
                val proof = system().homeUiProof(
                    settings.dashboardPackage, KioskAdminUi.isVisible(),
                    requireOwnedHome = settings.requiresOwnedHomeProof(setupForegroundRequested = false),
                )
                if (proof.state == "ready") "ok" else "${proof.state}: ${proof.reason}"
            })
            put("admin", result {
                when (observeDeviceAdminActive(context)) {
                    true -> "ok"
                    false -> if (profile().screenOff.usesDeviceAdmin) "inactive" else "not_needed"
                    null -> "unknown"
                }
            })
            put("profile", result { profile().id })
        }

        private fun result(read: () -> String): String =
            runCatching(read).getOrElse { "failed: ${it.javaClass.simpleName}" }
    }
}
