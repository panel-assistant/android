package io.panelassistant.android.platform

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.persistence.commitWithDurableVisibility

/** Where the vendor software record lives. One key, so a baseline and its transition commit together. */
interface VendorSoftwareStore {
    fun load(): String?

    /** Durable before it returns true; on false the stored record, in memory too, is unchanged. */
    fun save(encoded: String): Boolean
}

internal class AndroidVendorSoftwareStore(private val preferences: SharedPreferences) : VendorSoftwareStore {
    constructor(context: Context) : this(AppState.preferences(context, NAMESPACE))

    override fun load(): String? = preferences.getString(KEY, null)
    // Not the ordinary commit, which publishes the new value in memory before the disk write and so
    // would hide a failed write from the next observe.
    override fun save(encoded: String): Boolean =
        preferences.commitWithDurableVisibility { putString(KEY, encoded) }

    companion object {
        const val NAMESPACE = "vendor-software"
        private const val KEY = "record_v1"
    }
}

/**
 * Keeps the panel's vendor software baseline and notices when a vendor update lands.
 *
 * Invisible by design: a change is one log line, the existing self-checks' results, the diagnostics
 * download and the status Panel Assistant reads. Nothing is shown on the panel.
 *
 * [observe] runs at service start (a system update reboots) and when a package is installed or replaced
 * while the service runs (a vendor app can update without one). A transition is written before its checks
 * run; one whose checks did not complete (the process died in between) has them run at the next observe,
 * and is never logged twice.
 */
class VendorSoftwareMonitor(
    private val store: VendorSoftwareStore,
    private val read: () -> VendorIdentity?,
    private val checks: () -> Map<String, String>,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    private val vendorHomePackages: () -> Collection<String> = { emptyList() },
) {
    private val lock = Any()

    /**
     * Returns the durable state after this observation, or null when the identity could not be read or a
     * baseline or transition could not be saved. Nothing is logged, checked or published for a record
     * that did not reach disk, so the next observe finds the same difference and tries again.
     */
    fun observe(): VendorSoftwareState? = synchronized(lock) {
        val current = runCatching(read).getOrNull() ?: return@synchronized null
        val stored = VendorSoftwareLedger.decode(store.load())
        // Include the pre-write history so a transition can be logged safely even when it purges an older one.
        val metadata = PublicVendorMetadata.from(stored, vendorHomePackages() + listOfNotNull(current.app?.packageName))
        var state = when (val outcome = VendorSoftwareLedger.observe(stored, current, now())) {
            is VendorSoftwareLedger.Outcome.Recorded -> {
                if (!save(outcome.state)) return@synchronized null
                log("vendor baseline recorded: ${current.describe(metadata)}")
                outcome.state
            }
            is VendorSoftwareLedger.Outcome.Unchanged -> outcome.state
            is VendorSoftwareLedger.Outcome.Changed -> {
                if (!save(outcome.state)) return@synchronized null
                log("vendor software changed: ${outcome.transition.describe(metadata)}")
                outcome.state
            }
        }
        state.pendingChecks?.let {
            val results = runCatching(checks).getOrElse { e -> mapOf("checks" to "failed: ${e.javaClass.simpleName}") }
            val checked = VendorSoftwareLedger.withChecks(state, results)
            val line = metadata.checks(results).entries.joinToString(" ") { (k, v) -> "$k=$v" }
            // Unsaved results leave the transition pending, so the next observe runs the checks again.
            if (save(checked)) {
                state = checked
                log("vendor change checks: $line")
            } else {
                log("vendor change checks not saved, will run again: $line")
            }
        }
        current(state)
        state
    }

    private fun save(state: VendorSoftwareState): Boolean {
        val saved = runCatching { store.save(VendorSoftwareLedger.encode(state)) }.getOrDefault(false)
        if (!saved) log("vendor software record not saved; the next observe retries")
        return saved
    }

    companion object {
        private const val TAG = "VendorSoftware"

        @Volatile
        private var latest: VendorSoftwareState? = null

        /** The last observed state in this process, for status and diagnostics; null before the first. */
        fun latest(): VendorSoftwareState? = latest

        private fun current(state: VendorSoftwareState) {
            latest = state
        }

        /**
         * Reads the identity with ordinary app permissions: the fingerprint, then the vendor app chosen by
         * [chooseVendorApp] from the packages that declare a device-admin receiver, the active admins and
         * the profile's vendor launchers. `isDeviceOwnerApp` answers for the calling user without a
         * privilege. The device owner need not be an active admin: on the X2i Stargate owns the device
         * from `device_owner_2.xml` yet is not in the enabled admins (read 2026-11-18).
         */
        fun readIdentity(context: Context, vendorHomePackages: Collection<String>): VendorIdentity {
            val pm = context.packageManager
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            return readIdentity(
                pm, Build.FINGERPRINT, context.packageName, vendorHomePackages,
                activeAdminPackages = { dpm?.activeAdmins.orEmpty().map { it.packageName } },
                isDeviceOwner = { pkg -> dpm?.isDeviceOwnerApp(pkg) == true },
            )
        }

        internal fun readIdentity(
            pm: PackageManager,
            fingerprint: String,
            ownPackage: String,
            vendorHomePackages: Collection<String>,
            activeAdminPackages: () -> Collection<String>,
            isDeviceOwner: (String) -> Boolean,
        ): VendorIdentity {
            // Let failed queries abort observe. Only a missing launcher candidate is a normal negative.
            val adminPackages = activeAdminPackages() +
                pm.queryBroadcastReceivers(Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED), 0)
                    .mapNotNull { it.activityInfo?.packageName }
            val chosen = chooseVendorApp(
                ownPackage = ownPackage,
                adminPackages = adminPackages,
                vendorHomePackages = vendorHomePackages,
                isDeviceOwner = isDeviceOwner,
                installed = { pkg -> installed(pm, pkg) },
            )
            val app = chosen?.let { (pkg, role) ->
                val info = pm.getPackageInfo(pkg, 0)
                VendorApp(pkg, role, info.versionName, PackageInfoCompat.getLongVersionCode(info), info.lastUpdateTime)
            }
            return VendorIdentity(fingerprint, app)
        }

        /**
         * The device owner among every candidate (admin-capable packages first, then the profile's vendor
         * launchers), else the first installed vendor launcher, else none. The app itself never counts.
         */
        internal fun chooseVendorApp(
            ownPackage: String,
            adminPackages: Collection<String>,
            vendorHomePackages: Collection<String>,
            isDeviceOwner: (String) -> Boolean,
            installed: (String) -> Boolean,
        ): Pair<String, String>? {
            val candidates = (adminPackages + vendorHomePackages).distinct().filter { it != ownPackage }
            candidates.firstOrNull(isDeviceOwner)?.let { return it to VendorApp.ROLE_DEVICE_OWNER }
            return vendorHomePackages.asSequence().filter { it != ownPackage }.firstOrNull(installed)
                ?.let { it to VendorApp.ROLE_VENDOR_HOME }
        }

        private fun installed(pm: PackageManager, pkg: String): Boolean = try {
            pm.getPackageInfo(pkg, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}
