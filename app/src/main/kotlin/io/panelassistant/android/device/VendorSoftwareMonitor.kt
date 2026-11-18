package io.panelassistant.android.device

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import io.panelassistant.android.persistence.AppState

/** Where the vendor software record lives. One key, so a baseline and its transition commit together. */
interface VendorSoftwareStore {
    fun load(): String?

    /** Durable before it returns. */
    fun save(encoded: String)
}

internal class AndroidVendorSoftwareStore(context: Context) : VendorSoftwareStore {
    private val preferences = AppState.preferences(context, NAMESPACE)
    override fun load(): String? = preferences.getString(KEY, null)
    override fun save(encoded: String) {
        preferences.edit().putString(KEY, encoded).commit()
    }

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
) {
    private val lock = Any()

    /** Returns the state after this observation, or null when the identity could not be read. */
    fun observe(): VendorSoftwareState? = synchronized(lock) {
        val current = runCatching(read).getOrNull() ?: return@synchronized null
        val stored = VendorSoftwareLedger.decode(store.load())
        var state = when (val outcome = VendorSoftwareLedger.observe(stored, current, now())) {
            is VendorSoftwareLedger.Outcome.Recorded -> {
                store.save(VendorSoftwareLedger.encode(outcome.state))
                log("vendor baseline recorded: ${current.describe()}")
                outcome.state
            }
            is VendorSoftwareLedger.Outcome.Unchanged -> outcome.state
            is VendorSoftwareLedger.Outcome.Changed -> {
                store.save(VendorSoftwareLedger.encode(outcome.state))
                log("vendor software changed: ${outcome.transition.describe()}")
                outcome.state
            }
        }
        state.pendingChecks?.let {
            val results = runCatching(checks).getOrElse { e -> mapOf("checks" to "failed: ${e.javaClass.simpleName}") }
            state = VendorSoftwareLedger.withChecks(state, results)
            store.save(VendorSoftwareLedger.encode(state))
            log("vendor change checks: " + results.entries.joinToString(" ") { (k, v) -> "$k=$v" })
        }
        current(state)
        state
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
         * Reads the identity with ordinary app permissions: the fingerprint, the device owner among the
         * active admins (`isDeviceOwnerApp` answers for the calling user without a privilege), else the
         * first installed vendor launcher the profile names. The app itself is never the vendor app.
         */
        fun readIdentity(context: Context, vendorHomePackages: Collection<String>): VendorIdentity {
            val own = context.packageName
            val pm = context.packageManager
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            val owner = runCatching {
                dpm?.activeAdmins.orEmpty().map { it.packageName }.distinct()
                    .firstOrNull { it != own && dpm?.isDeviceOwnerApp(it) == true }
            }.getOrNull()
            val candidate = owner?.let { it to VendorApp.ROLE_DEVICE_OWNER }
                ?: vendorHomePackages.asSequence().filter { it != own }.firstOrNull { installed(pm, it) }
                    ?.let { it to VendorApp.ROLE_VENDOR_HOME }
            val app = candidate?.let { (pkg, role) ->
                runCatching {
                    val info = pm.getPackageInfo(pkg, 0)
                    VendorApp(pkg, role, info.versionName, PackageInfoCompat.getLongVersionCode(info), info.lastUpdateTime)
                }.getOrNull()
            }
            return VendorIdentity(Build.FINGERPRINT, app)
        }

        private fun installed(pm: PackageManager, pkg: String): Boolean =
            runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)
    }
}
