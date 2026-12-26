package io.panelassistant.android.hardware

import android.util.Log
import io.panelassistant.android.device.profile.ProfileLedSysfs
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.SUPPORTED_HELPER_PROTOCOL_MAJOR
import io.panelassistant.android.util.parseHelperIdentity

/**
 * LED adapter for panels whose LED the app can't drive directly — either a root-only sysfs node
 * (e.g. Tuya TPA10 or a profile-declared `/sys/class/leds/` node) or a `/dev/ledjni` ioctl the app
 * is SELinux-denied (e.g. ZHICAI SMT1019). A sandboxed app (`untrusted_app`) can't write the sysfs
 * node nor issue that ioctl nor exec `su`, so the root helper daemon
 * ([helper/hapaneld-helper](../../../../../../../helper/README.md)) does it; this controller talks
 * to it via [HelperClient].
 *
 * When [sysfs] is null, the daemon auto-detects its built-in backend (`LEDPROBE`) and takes
 * `RGB`/`OFF`. When [sysfs] is supplied by a validated profile, this controller probes each
 * `/sys/class/leds/<device>/<attribute>` node via `LEDCHECK` and drives channels via `LED`
 * (helper protocol 1.26+). Calls are blocking socket I/O — the bridge invokes them off the main
 * thread.
 */
class SocketLedController(
    private val daemon: Daemon = HelperClient,
    private val transfer: LedTransfer = LedTransfer.Identity,
    sysfs: ProfileLedSysfs? = null,
) : LedController {

    private val sysfsSpec: LedSysfsSpec? = sysfs?.let { LedSysfsSpec(it, transfer) }

    // Gate on a reachable LED node, not just "daemon up". An OLD daemon doesn't know LEDPROBE and
    // replies "ERR" → fall back to PING so already-deployed panels keep their LED (backward-compatible);
    // a new daemon that reports "none" (installed for control only, no LED) correctly yields no entity.
    override fun available(): Boolean = backend().ready

    @Volatile override var confirmedAbsent = false
        private set

    override fun backend(): LedBackend {
        sysfsSpec?.let { return probeProfileSysfs(it) }
        val observed = when (daemon.send("LEDPROBE")) {
            "ledjni" -> LedBackend.HELPER_LEDJNI
            "sysfs" -> LedBackend.HELPER_SYSFS
            "none" -> LedBackend.ABSENT
            "ERR" -> if (daemon.available()) LedBackend.HELPER_LEGACY else LedBackend.UNAVAILABLE
            else -> LedBackend.UNAVAILABLE
        }
        // Losing the helper cannot reverse a definitive topology observation.
        when (observed) {
            LedBackend.ABSENT -> confirmedAbsent = true
            LedBackend.HELPER_LEDJNI, LedBackend.HELPER_SYSFS -> confirmedAbsent = false
            else -> Unit
        }
        return if (confirmedAbsent) LedBackend.ABSENT else observed
    }

    override fun colorCapable(): Boolean = sysfsSpec?.colorCapable ?: true

    override fun brightnessCapable(): Boolean = sysfsSpec?.brightnessCapable ?: true

    override fun setRgb(r: Int, g: Int, b: Int): Boolean {
        sysfsSpec?.let { spec ->
            val ok = spec.writeRgb(r, g, b, ::writeSysfsNode)
            if (!ok) Log.w(TAG, "setRgb (profile sysfs) failed")
            return ok
        }
        val ok = daemon.send("RGB ${clamp(transfer.toHardware(r))} ${clamp(transfer.toHardware(g))} ${clamp(transfer.toHardware(b))}") == "OK"
        if (!ok) Log.w(TAG, "setRgb failed")
        return ok
    }

    override fun off(): Boolean {
        sysfsSpec?.let { spec ->
            val ok = spec.writeOff(::writeSysfsNode)
            if (!ok) Log.w(TAG, "off (profile sysfs) failed")
            return ok
        }
        val ok = daemon.send("OFF") == "OK"
        if (!ok) Log.w(TAG, "off failed")
        return ok
    }

    private fun probeProfileSysfs(spec: LedSysfsSpec): LedBackend {
        val paths = spec.allPaths ?: run {
            confirmedAbsent = true
            return LedBackend.ABSENT
        }
        for (path in paths) {
            when (daemon.send("LEDCHECK $path")) {
                "OK" -> continue
                null -> return if (confirmedAbsent) LedBackend.ABSENT else LedBackend.UNAVAILABLE
                else -> {
                    if (supportsLedClassVerbs()) {
                        confirmedAbsent = true
                        return LedBackend.ABSENT
                    }
                    return if (confirmedAbsent) LedBackend.ABSENT else LedBackend.UNAVAILABLE
                }
            }
        }
        confirmedAbsent = false
        return LedBackend.HELPER_SYSFS
    }

    private fun supportsLedClassVerbs(): Boolean {
        val identity = daemon.send("VERSION")?.let(::parseHelperIdentity) ?: return false
        return identity.protocolMajor == SUPPORTED_HELPER_PROTOCOL_MAJOR &&
            identity.protocolMinor >= LED_CLASS_PROTOCOL_MINOR
    }

    private fun writeSysfsNode(path: String, payload: String): Boolean {
        if (LedSysfsPath.parse(path) == null) return false
        return daemon.send("LED $path $payload") == "OK"
    }

    private fun clamp(v: Int) = v.coerceIn(0, 255)

    companion object {
        private const val TAG = "ha-paneld/led-socket"
        private const val LED_CLASS_PROTOCOL_MINOR = 26
    }
}
