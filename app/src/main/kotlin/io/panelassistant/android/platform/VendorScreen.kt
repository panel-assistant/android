package io.panelassistant.android.platform

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal const val SHELLY_STARGATE_PACKAGE = "cloud.shelly.stargate"
internal const val SHELLY_STARGATE_RPC_PORT = 8021

private val STARGATE_SEMVER = Regex("""^(\d+)\.(\d+)\.(\d+)""")

/**
 * Shelly Stargate 2.8.6+ removes its per-model device-admin skip guard and unconditionally calls
 * `DevicePolicyManager.addPersistentPreferredActivity(HOME)` whenever `MainActivity` runs.
 * Fails closed: a null, blank, or unparseable version is treated as locked down so a version-read
 * failure can never permit launching Stargate `MainActivity`.
 */
internal fun stargateHasHomeLockdown(versionName: String?): Boolean {
    val raw = versionName?.trim()?.substringAfterLast('/') ?: return true
    val match = STARGATE_SEMVER.find(raw) ?: return true
    val major = match.groupValues[1].toIntOrNull() ?: return true
    val minor = match.groupValues[2].toIntOrNull() ?: return true
    val patch = match.groupValues[3].toIntOrNull() ?: return true
    return major > 2 || (major == 2 && (minor > 8 || (minor == 8 && patch >= 6)))
}

internal fun installedPackageVersionName(context: android.content.Context, packageName: String): String? =
    runCatching { context.packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()

/**
 * A vendor process that switches the backlight while Android stays awake, for the
 * [io.panelassistant.android.device.ScreenOff.VENDOR_RPC] route. Seamed so
 * [io.panelassistant.android.control.ScreenController] runs on the JVM.
 */
interface VendorScreen {
    /** Ask the vendor to switch the backlight. False when it did not answer or refused. */
    fun set(on: Boolean): Boolean

    /** The backlight node's level; null when the node cannot be read. */
    fun level(): Int?

    /** Whether the backlight node reads above zero; null when the node cannot be read. */
    fun lit(): Boolean? = level()?.let { it > 0 }

    /** Stop the vendor driving the backlight from its own light sensor, so the app's level is the only
     *  one. Idempotent; false when the vendor did not answer. */
    fun holdBrightness(): Boolean

    /**
     * [holdBrightness], then [whileHeld] (the app's own level going back on) before anything can hand the
     * brightness back to the vendor, so a completed hand-back is never overwritten. Without [whileHeld], and
     * false, when the hold was refused.
     */
    fun holdBrightness(whileHeld: () -> Unit): Boolean = holdBrightness().also { held -> if (held) whileHeld() }

    /** Whether the vendor drives the backlight from its own light sensor; null when it did not answer. */
    fun autoBrightness(): Boolean? = null
}

/** No vendor route: never answers and never reads, so the route falls back. */
object NoVendorScreen : VendorScreen {
    override fun set(on: Boolean) = false
    override fun level(): Int? = null
    override fun holdBrightness() = false
}

/**
 * Shelly's Stargate: its unauthenticated Gen2 RPC `Ui.Screen.Set` on loopback, at the port the profile
 * declares for its local service (`platform.launcher.vendor_service.port`). Stargate is a system app, so
 * it writes the backlight node the app cannot; it writes it behind Android's back, so `SCREEN_BRIGHTNESS`
 * is unchanged and only the node shows the result. Blocking; never call it on the main thread.
 */
interface VendorBrightnessCustody {
    fun read(): String?
    fun write(value: String): Boolean
    val freshInstall: Boolean
}

class LocalRpcVendorScreen(
    private val port: Int,
    private val custody: VendorBrightnessCustody,
) : VendorScreen {
    override fun set(on: Boolean): Boolean = call("Ui.Screen.Set?on=$on")

    // Serialize both instances (service and removal), including the RPC and durable fence.
    override fun holdBrightness(): Boolean = synchronized(CUSTODY_LOCK) {
        var state = custody.read()
        if (state == null) {
            state = if (custody.freshInstall) "pending" else "unknown"
            if (!custody.write(state)) return@synchronized false
        }
        if (state == "pending") {
            val original = autoBrightness() ?: return@synchronized false
            state = "active:$original"
            if (!custody.write(state)) return@synchronized false
        }
        if (state != "unknown" && state !in listOf("active:true", "active:false")) {
            return@synchronized false
        }
        setAutoBrightness(false)
    }

    // The app's write runs inside the same custody, so the removal route's restore lands after it, or the
    // hold sees the restored custody and refuses.
    override fun holdBrightness(whileHeld: () -> Unit): Boolean = synchronized(CUSTODY_LOCK) {
        super.holdBrightness(whileHeld)
    }

    /** Fence runtime writes before restoring. A missing historical baseline is never guessed. */
    fun restoreBrightness(): String = synchronized(CUSTODY_LOCK) {
        var state = custody.read()
        if (state == null || state == "pending") {
            // No takeover with this version occurred. Existing versions may have changed it already.
            state = if (state == "pending" || custody.freshInstall) "untouched" else "unknown"
        }
        if (state == "untouched" || state == "unknown" || state == "restoring:unknown" || state == "restored:untouched") {
            val result = if (state == "untouched" || state == "restored:untouched") "untouched" else "unknown"
            if (!custody.write(if (result == "untouched") "restored:untouched" else "restoring:unknown")) {
                return@synchronized "unrestored"
            }
            return@synchronized result
        }
        val original = when (state) {
            "active:true", "restoring:true", "restored:true" -> true
            "active:false", "restoring:false", "restored:false" -> false
            else -> return@synchronized "unrestored"
        }
        if (!custody.write("restoring:$original")) return@synchronized "unrestored"
        if (setAutoBrightness(original) && autoBrightness() == original && custody.write("restored:$original")) {
            "restored"
        } else "unrestored"
    }

    override fun autoBrightness(): Boolean? = runCatching {
        JSONObject(request("Ui.GetConfig") ?: return null)
            .getJSONObject("brightness").get("auto") as? Boolean
    }.getOrNull()

    private fun setAutoBrightness(auto: Boolean): Boolean =
        call("Ui.SetConfig?config=" + URLEncoder.encode("""{"brightness":{"auto":$auto}}""", "UTF-8"))

    private fun call(method: String): Boolean = request(method) != null

    private fun request(method: String): String? = runCatching {
        val connection = URL("http://127.0.0.1:$port/rpc/$method").openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        try {
            if (connection.responseCode != 200) null else {
                connection.inputStream.bufferedReader().use { it.readText() }
                    .takeUnless { JSONObject(it).has("code") }
            }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    override fun level(): Int? = runCatching {
        File(BACKLIGHT_CLASS).listFiles()?.sortedBy { it.name }?.firstNotNullOfOrNull { dir ->
            runCatching { File(dir, "actual_brightness").readText().trim().toInt() }.getOrNull()
        }
    }.getOrNull()

    internal companion object {
        val CUSTODY_LOCK = Any()
        const val BACKLIGHT_CLASS = "/sys/class/backlight"
        const val TIMEOUT_MS = 2_000
    }
}
