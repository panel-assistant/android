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
 * On Shelly WallDisplayV2 (X2i/X1i/U1/D1/XL), Stargate 2.8.6+ removes its per-model device-admin
 * skip guard and unconditionally calls `DevicePolicyManager.addPersistentPreferredActivity(HOME)`
 * whenever `MainActivity` runs (Gen 1 WallDisplay compiles a no-op `DeviceAdminBridge` stub and
 * does not use `vendor-rpc`). Fails closed: a null, blank, or unparseable version is treated as
 * locked down so a version-read failure can never permit launching Stargate `MainActivity`.
 */
internal fun stargateHasHomeLockdown(versionName: String?): Boolean =
    stargateVersionTriple(versionName)?.let(::isLockedStargateVersion) ?: true

/**
 * Positive confirmation that installed Stargate firmware is 2.8.6+. Unlike [stargateHasHomeLockdown],
 * an unreadable version returns false so coexistence startup never opens the dashboard blindly.
 */
internal fun stargateConfirmedHomeLockdown(versionName: String?): Boolean =
    stargateVersionTriple(versionName)?.let(::isLockedStargateVersion) ?: false

private fun stargateVersionTriple(versionName: String?): Triple<Int, Int, Int>? {
    val raw = versionName?.trim()?.substringAfterLast('/') ?: return null
    val match = STARGATE_SEMVER.find(raw) ?: return null
    val major = match.groupValues[1].toIntOrNull() ?: return null
    val minor = match.groupValues[2].toIntOrNull() ?: return null
    val patch = match.groupValues[3].toIntOrNull() ?: return null
    return Triple(major, minor, patch)
}

private fun isLockedStargateVersion(version: Triple<Int, Int, Int>): Boolean =
    version.first > 2 || (version.first == 2 && (version.second > 8 || (version.second == 8 && version.third >= 6)))

internal fun installedPackageVersionName(context: android.content.Context, packageName: String): String? =
    runCatching { context.packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()

/**
 * Outcome of a vendor screen-switch call: [ACCEPTED] on HTTP 200 without an RPC error body,
 * [REFUSED] on an explicit refusal (HTTP non-200 such as 401 auth required, or a JSON error body
 * with `code`), and [NO_ANSWER] when no reply arrived (timeout, connection error, or unreadable body).
 */
enum class VendorSetOutcome { ACCEPTED, REFUSED, NO_ANSWER }

/**
 * A vendor process that switches the backlight while Android stays awake, for the
 * [io.panelassistant.android.device.ScreenOff.VENDOR_RPC] route. Seamed so
 * [io.panelassistant.android.control.ScreenController] runs on the JVM.
 */
interface VendorScreen {
    /** Ask the vendor to switch the backlight. False when it did not answer or refused. */
    fun set(on: Boolean): Boolean

    /** Ask the vendor to switch the backlight, separating explicit refusal from a lost answer. */
    fun setOutcome(on: Boolean): VendorSetOutcome =
        if (set(on)) VendorSetOutcome.ACCEPTED else VendorSetOutcome.NO_ANSWER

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

    /** Whether the vendor auto-dims the screen after inactivity; null when unsupported or unanswered. */
    fun autoDim(): Boolean? = null

    /** Whether any vendor automatic brightness or auto-dim control is active; null when unanswered. */
    fun vendorDimmerActive(): Boolean? = autoBrightness()?.let { it || autoDim() == true } ?: autoDim()

    /**
     * Ask the vendor to write the backlight unconditionally (1..255), e.g. via `Ui.SetConfig` when
     * `Ui.Screen.Set(on=true)` was a no-op because the launcher's screen-off overlay flag was false.
     * False when unavailable or refused.
     */
    fun relight(level: Int): Boolean = false

    /**
     * Whether the vendor RPC endpoint is currently reachable, so a failed `set(true)` means its
     * screen-off overlay may still be active and an Android-only wake must not run behind it.
     */
    fun reachable(): Boolean = false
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
    fun readAutoDim(): String? = null
    fun writeAutoDim(value: String): Boolean = true
}

class LocalRpcVendorScreen(
    private val port: Int,
    private val custody: VendorBrightnessCustody,
) : VendorScreen {
    override fun set(on: Boolean): Boolean = setOutcome(on) == VendorSetOutcome.ACCEPTED

    override fun setOutcome(on: Boolean): VendorSetOutcome = requestOutcome("Ui.Screen.Set?on=$on").outcome

    // Serialize both instances (service and removal), including the RPC and durable fence.
    override fun holdBrightness(): Boolean = synchronized(CUSTODY_LOCK) {
        var state = custody.read()
        if (state == null) {
            state = if (custody.freshInstall) "pending" else "unknown"
            if (!custody.write(state)) return@synchronized false
        }
        val autoDimStateBefore = custody.readAutoDim()
        if (isFenced(state) || isFenced(autoDimStateBefore)) {
            return@synchronized false
        }
        val uiConfig = if (state == "pending" || autoDimStateBefore == null || autoDimStateBefore == "pending") {
            readUiConfig() ?: return@synchronized false
        } else null
        if (state == "pending") {
            val original = parseAutoBrightness(uiConfig!!) ?: return@synchronized false
            state = "active:$original"
            if (!custody.write(state)) return@synchronized false
        }
        if (state != "unknown" && state !in listOf("active:true", "active:false")) {
            return@synchronized false
        }
        var manageAutoDim = autoDimStateBefore in listOf("active:true", "active:false")
        if (!manageAutoDim && (autoDimStateBefore == null || autoDimStateBefore == "pending") && uiConfig?.optJSONObject("brightness")?.has("auto_dim") == true) {
            val origAutoDim = parseAutoDim(uiConfig) ?: return@synchronized false
            if (!custody.writeAutoDim("active:$origAutoDim")) return@synchronized false
            manageAutoDim = true
        }
        setVendorDimmersOff(includeAutoDim = manageAutoDim)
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
        val brightnessResult = when (state) {
            "untouched", "unknown", "restoring:unknown", "restored:untouched" -> {
                val result = if (state == "untouched" || state == "restored:untouched") "untouched" else "unknown"
                if (!custody.write(if (result == "untouched") "restored:untouched" else "restoring:unknown")) {
                    return@synchronized "unrestored"
                }
                result
            }
            "active:true", "restoring:true", "restored:true",
            "active:false", "restoring:false", "restored:false" -> {
                val original = state.endsWith(":true")
                if (!custody.write("restoring:$original")) return@synchronized "unrestored"
                if (setAutoBrightness(original) && autoBrightness() == original && custody.write("restored:$original")) {
                    "restored"
                } else return@synchronized "unrestored"
            }
            else -> return@synchronized "unrestored"
        }
        val autoDimState = custody.readAutoDim()
        val autoDimResult = when (autoDimState) {
            null, "pending", "untouched", "restored:untouched" -> {
                if (!custody.writeAutoDim("restored:untouched")) return@synchronized "unrestored"
                "untouched"
            }
            "active:true", "restoring:true", "restored:true",
            "active:false", "restoring:false", "restored:false" -> {
                val original = autoDimState.endsWith(":true")
                if (!custody.writeAutoDim("restoring:$original")) return@synchronized "unrestored"
                if (setAutoDim(original) && autoDim() == original && custody.writeAutoDim("restored:$original")) {
                    "restored"
                } else return@synchronized "unrestored"
            }
            else -> return@synchronized "unrestored"
        }
        if (autoDimResult == "restored" && brightnessResult == "untouched") "restored" else brightnessResult
    }

    override fun autoBrightness(): Boolean? = readUiConfig()?.let(::parseAutoBrightness)

    override fun autoDim(): Boolean? = readUiConfig()?.let(::parseAutoDim)

    /** Single `Ui.GetConfig` read for periodic verification of both auto-brightness and auto-dim. */
    override fun vendorDimmerActive(): Boolean? {
        val config = readUiConfig() ?: return null
        val auto = parseAutoBrightness(config)
        val dim = parseAutoDim(config)
        if (auto == null && dim == null) return null
        return auto == true || dim == true
    }

    /**
     * Unconditional `Ui.SetConfig` backlight write for when `Ui.Screen.Set(on=true)` was a no-op.
     * Deliberately writes only `brightness.level` — never `auto` or `auto_dim` — and never acquires
     * [CUSTODY_LOCK], so it can neither deadlock with [holdBrightness] nor overwrite a preference
     * restored concurrently by [restoreBrightness].
     */
    override fun relight(level: Int): Boolean {
        val percent = ((level.coerceIn(1, 255) * 100 + 127) / 255).coerceIn(1, 100)
        return call("Ui.SetConfig?config=" + URLEncoder.encode("""{"brightness":{"level":$percent}}""", "UTF-8"))
    }

    override fun reachable(): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), REACHABLE_TIMEOUT_MS) }
        true
    }.getOrDefault(false)

    private fun isFenced(state: String?): Boolean =
        state != null && (state.startsWith("restoring:") || state.startsWith("restored:"))

    private fun readUiConfig(): JSONObject? = runCatching {
        JSONObject(request("Ui.GetConfig") ?: return null)
    }.getOrNull()

    private fun parseAutoBrightness(config: JSONObject): Boolean? = runCatching {
        config.getJSONObject("brightness").get("auto") as? Boolean
    }.getOrNull()

    private fun parseAutoDim(config: JSONObject): Boolean? = runCatching {
        config.optJSONObject("brightness")?.optJSONObject("auto_dim")?.let { if (it.has("enable")) it.get("enable") as? Boolean else null }
    }.getOrNull()

    private fun setAutoBrightness(auto: Boolean): Boolean =
        call("Ui.SetConfig?config=" + URLEncoder.encode("""{"brightness":{"auto":$auto}}""", "UTF-8"))

    private fun setAutoDim(enable: Boolean): Boolean =
        call("Ui.SetConfig?config=" + URLEncoder.encode("""{"brightness":{"auto_dim":{"enable":$enable}}}""", "UTF-8"))

    private fun setVendorDimmersOff(includeAutoDim: Boolean): Boolean {
        val payload = if (includeAutoDim) """{"brightness":{"auto":false,"auto_dim":{"enable":false}}}"""
        else """{"brightness":{"auto":false}}"""
        return call("Ui.SetConfig?config=" + URLEncoder.encode(payload, "UTF-8"))
    }

    private data class RpcReply(val outcome: VendorSetOutcome, val body: String?)

    private fun call(method: String): Boolean = request(method) != null

    private fun request(method: String): String? = requestOutcome(method).body

    private fun requestOutcome(method: String): RpcReply = runCatching {
        val connection = URL("http://127.0.0.1:$port/rpc/$method").openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        try {
            if (connection.responseCode != 200) {
                RpcReply(VendorSetOutcome.REFUSED, null)
            } else {
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                if (JSONObject(body).has("code")) RpcReply(VendorSetOutcome.REFUSED, null)
                else RpcReply(VendorSetOutcome.ACCEPTED, body)
            }
        } finally {
            connection.disconnect()
        }
    }.getOrElse { RpcReply(VendorSetOutcome.NO_ANSWER, null) }

    override fun level(): Int? = runCatching {
        File(BACKLIGHT_CLASS).listFiles()?.sortedBy { it.name }?.firstNotNullOfOrNull { dir ->
            runCatching { File(dir, "actual_brightness").readText().trim().toInt() }.getOrNull()
        }
    }.getOrNull()

    internal companion object {
        val CUSTODY_LOCK = Any()
        const val BACKLIGHT_CLASS = "/sys/class/backlight"
        const val TIMEOUT_MS = 2_000
        const val REACHABLE_TIMEOUT_MS = 500
    }
}
