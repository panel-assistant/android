package io.panelassistant.android.hardware

import android.util.Log
import io.panelassistant.android.device.profile.ProfileLedSysfs
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/**
 * Canonical validator for profile-declared LED sysfs paths.
 *
 * A profile may name ONLY a direct attribute file under the Linux LED class:
 * `/sys/class/leds/<device>/<attribute>`. Every other sysfs class, device tree path,
 * traversal segment, symlink-only kernel attribute, or known firmware-reboot hazard is refused.
 */
object LedSysfsPath {
    const val PREFIX = "/sys/class/leds/"

    private val DEVICE = Regex("^[a-zA-Z0-9][a-zA-Z0-9._:-]{0,63}$")
    private val ATTRIBUTE = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$")

    /**
     * Schema regex published in `docs/profiles/schema.json` so both the app and Panel Assistant
     * enforce the structural `/sys/class/leds/<device>/<attribute>` form.
     */
    const val SCHEMA_PATTERN =
        "^/sys/class/leds/[a-zA-Z0-9][a-zA-Z0-9._:-]{0,63}/[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$"

    /**
     * Kernel metadata/control nodes and firmware-backed reboot hazards under `/sys/class/leds/<device>/`.
     * Writing `avsux_select` or `custom_animation` reliably reboots the TPA10; `uevent`, `trigger`,
     * `device`, `subsystem`, `power`, etc. are non-channel kernel control attributes.
     */
    val FORBIDDEN_ATTRIBUTES: Set<String> = setOf(
        "uevent",
        "trigger",
        "max_brightness",
        "subsystem",
        "device",
        "power",
        "of_node",
        "driver",
        "modalias",
        "waiting_supplier",
        "avsux_select",
        "custom_animation",
    )

    data class Parsed(val device: String, val attribute: String) {
        val canonicalPath: String get() = "$PREFIX$device/$attribute"
    }

    enum class Refusal(val message: String) {
        NOT_LED_CLASS("LED path must be directly under /sys/class/leds/<device>/<attribute>."),
        TRAVERSAL("LED path must not contain '.', '..', backslashes, or redundant slashes."),
        INVALID_SEGMENT("LED device and attribute names must use bounded ASCII identifier characters."),
        FORBIDDEN_ATTRIBUTE("LED attribute is not a safe writable LED channel attribute."),
    }

    fun validate(path: String): Pair<Parsed?, Refusal?> {
        if (!path.startsWith(PREFIX)) return null to Refusal.NOT_LED_CLASS
        val rest = path.removePrefix(PREFIX)
        if (rest.isEmpty() || "//" in rest || rest.endsWith("/") || '\\' in rest) {
            return null to Refusal.TRAVERSAL
        }
        val parts = rest.split('/')
        if (parts.any { it == "." || it == ".." }) return null to Refusal.TRAVERSAL
        if (parts.size != 2) return null to Refusal.NOT_LED_CLASS
        val (device, attribute) = parts
        if (!DEVICE.matches(device) || !ATTRIBUTE.matches(attribute)) {
            return null to Refusal.INVALID_SEGMENT
        }
        if (attribute.lowercase() in FORBIDDEN_ATTRIBUTES) {
            return null to Refusal.FORBIDDEN_ATTRIBUTE
        }
        return Parsed(device, attribute) to null
    }

    fun parse(path: String): Parsed? = validate(path).first
}

/**
 * Validated channel layout and payload formatter shared by app-direct ([SysfsLedController]) and
 * helper-backed ([SocketLedController]) profile-described LEDs.
 *
 * Re-validates every path through [LedSysfsPath.parse] so an unvalidated [ProfileLedSysfs] can
 * never cause a write or probe outside `/sys/class/leds/<device>/<attribute>`.
 */
internal class LedSysfsSpec(
    private val config: ProfileLedSysfs,
    private val transfer: LedTransfer = LedTransfer.Identity,
) {
    val rgbPaths: Triple<String, String, String>? =
        if (config.node == null && config.red != null && config.green != null && config.blue != null &&
            setOf(config.red, config.green, config.blue).size == 3 &&
            LedSysfsPath.parse(config.red) != null &&
            LedSysfsPath.parse(config.green) != null &&
            LedSysfsPath.parse(config.blue) != null
        ) {
            Triple(config.red, config.green, config.blue)
        } else {
            null
        }

    val monoPath: String? =
        if (config.node != null && config.red == null && config.green == null && config.blue == null &&
            LedSysfsPath.parse(config.node) != null
        ) {
            config.node
        } else {
            null
        }

    private val onOffTokens: Pair<String, String>? =
        if (config.on != null && config.off != null && config.on != config.off && config.max == null &&
            ProfileLedSysfs.TOKEN_PATTERN.matches(config.on) &&
            ProfileLedSysfs.TOKEN_PATTERN.matches(config.off)
        ) {
            config.on to config.off
        } else {
            null
        }

    val formatValid: Boolean =
        (onOffTokens != null) || (config.on == null && config.off == null && config.effectiveMax in ProfileLedSysfs.MIN_MAX..ProfileLedSysfs.MAX_MAX)

    val allPaths: List<String>? = when {
        !formatValid -> null
        rgbPaths != null -> listOf(rgbPaths.first, rgbPaths.second, rgbPaths.third)
        monoPath != null -> listOf(monoPath)
        else -> null
    }

    val colorCapable: Boolean get() = rgbPaths != null
    val brightnessCapable: Boolean get() = onOffTokens == null

    fun channelPayload(value: Int): String {
        val clamped = value.coerceIn(0, 255)
        onOffTokens?.let { (on, off) ->
            return if (clamped > 0) on else off
        }
        return SysfsLedController.scaleNumeric(transfer.toHardware(clamped), config.effectiveMax).toString()
    }

    fun writeRgb(r: Int, g: Int, b: Int, write: (path: String, payload: String) -> Boolean): Boolean {
        if (!formatValid) return false
        rgbPaths?.let { (redPath, greenPath, bluePath) ->
            val okR = write(redPath, channelPayload(r))
            val okG = write(greenPath, channelPayload(g))
            val okB = write(bluePath, channelPayload(b))
            return okR && okG && okB
        }
        monoPath?.let { path ->
            val level = maxOf(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
            return write(path, channelPayload(level))
        }
        return false
    }

    fun writeOff(write: (path: String, payload: String) -> Boolean): Boolean {
        val paths = allPaths ?: return false
        val offPayload = onOffTokens?.second ?: "0"
        var allOk = true
        for (path in paths) {
            if (!write(path, offPayload)) allOk = false
        }
        return allOk
    }
}

/**
 * App-direct sysfs LED controller driven by a validated [ProfileLedSysfs] declaration.
 *
 * Supports:
 * - RGB per-channel nodes (`red`, `green`, `blue` under `/sys/class/leds/<device>/<attribute>`),
 *   with arbitrary channel-to-node mapping so swapped wiring stays in the profile;
 * - Monochrome single-node LEDs (`node`);
 * - Numeric brightness mode (`0..max`, default 255, with [transfer] curve);
 * - On/off mode (`on`/`off` tokens such as `"o"`/`"c"`, exposing no brightness).
 *
 * Every path is re-validated through [LedSysfsPath.parse] at runtime, resolved against [ledClassRoot],
 * checked for canonical containment, and opened without following leaf symlinks (`NOFOLLOW_LINKS`)
 * and without creating files.
 */
class SysfsLedController(
    config: ProfileLedSysfs,
    transfer: LedTransfer = LedTransfer.Identity,
    private val ledClassRoot: File = File("/sys/class/leds"),
    private val allowRealSysDevices: Boolean = ledClassRoot.path == "/sys/class/leds",
) : LedController {

    private val spec = LedSysfsSpec(config, transfer)

    override fun available(): Boolean {
        val paths = spec.allPaths ?: return false
        return paths.all { path ->
            val file = resolveSafeFile(path) ?: return@all false
            file.canWrite()
        }
    }

    override fun backend(): LedBackend = if (available()) LedBackend.SYSFS else LedBackend.UNAVAILABLE

    override fun colorCapable(): Boolean = spec.colorCapable

    override fun brightnessCapable(): Boolean = spec.brightnessCapable

    override fun setRgb(r: Int, g: Int, b: Int): Boolean = spec.writeRgb(r, g, b, ::writePayload)

    override fun off(): Boolean = spec.writeOff(::writePayload)

    internal fun channelPayload(value: Int): String = spec.channelPayload(value)

    internal fun resolveSafeFile(path: String): File? {
        val parsed = LedSysfsPath.parse(path) ?: return null
        val rootCanonical = runCatching { ledClassRoot.canonicalFile }.getOrNull() ?: return null
        if (!rootCanonical.isDirectory) return null
        val deviceDir = File(ledClassRoot, parsed.device)
        if (!deviceDir.isDirectory) return null
        val deviceCanonical = runCatching { deviceDir.canonicalFile }.getOrNull() ?: return null
        val contained = isContainedIn(deviceCanonical, rootCanonical) ||
            (allowRealSysDevices && isContainedIn(deviceCanonical, REAL_SYS_DEVICES))
        if (!contained) return null
        val target = File(deviceDir, parsed.attribute)
        if (!Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        return target
    }

    private fun writePayload(path: String, payload: String): Boolean {
        val file = resolveSafeFile(path) ?: return false
        return runCatching {
            Files.newOutputStream(
                file.toPath(),
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            ).use { out ->
                out.write("$payload\n".toByteArray(Charsets.US_ASCII))
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "sysfs LED write failed for $path", err)
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "ha-paneld/led-sysfs"
        private val REAL_SYS_DEVICES = File("/sys/devices")

        internal fun scaleNumeric(value: Int, max: Int): Int {
            val clamped = value.coerceIn(0, 255)
            if (clamped == 0) return 0
            if (max == 255) return clamped
            return ((clamped * max + 127) / 255).coerceIn(1, max)
        }

        private fun isContainedIn(child: File, parent: File): Boolean {
            val parentPrefix = parent.path.trimEnd(File.separatorChar) + File.separatorChar
            return child.path.startsWith(parentPrefix)
        }
    }
}
