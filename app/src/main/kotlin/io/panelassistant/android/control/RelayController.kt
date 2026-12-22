package io.panelassistant.android.control

import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.RelayPolarity
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCostOutcome
import io.panelassistant.android.metrics.FeatureCosts
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HelperRelayClass
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.hardware.GpioControl
import io.panelassistant.android.hardware.GpioControlRelays
import io.panelassistant.android.hardware.NativeGpioControl
import io.panelassistant.android.util.MonotonicDeadline
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Bootloader power-on recovery mode for a qualified sysfs relay class (`/sys/class/st_relay/mode`
 * on Sonoff NSPanel Pro Gen 2, persisted in Rockchip `vendor_storage` ID 11 and applied in U-Boot
 * before Linux boots).
 */
enum class RelayPowerOnMode(val sysfsCode: Int, val wireValue: String) {
    OFF(0, "off"),
    ON(1, "on"),
    STAY(2, "stay");

    companion object {
        fun fromSysfsCode(token: String): RelayPowerOnMode? = when (token) {
            "0" -> OFF
            "1" -> ON
            "2" -> STAY
            else -> null
        }

        fun fromWire(value: String?): RelayPowerOnMode? =
            entries.firstOrNull { it.wireValue == value?.trim()?.lowercase() }
    }
}

/**
 * On-board relay + button-LED control for profile-declared sysfs paths. The **Smatek S9E**
 * has two mains relays (sysfs class `/sys/class/strelay` on firmware 1.1.0+, `/sys/class/st_relay`
 * on the initial 1.0.2 — both probed) and four button LEDs at `/sys/class/gpio/gpio147`–`gpio150`, all
 * driven by `echo 1`/`echo 0`. The sysfs locations come from the active [DeviceProfile]
 * ([DeviceProfile.relayBase] + [DeviceProfile.relayBaseFallbacks] / [DeviceProfile.buttonLedGpioBase]); a
 * profile with none makes this controller inert with no helper reads. Relay
 * class nodes are runtime-confirmed. Button LEDs are surfaced from the reviewed profile declaration,
 * then their GPIO is exported and verified only on an explicit [ledSet] write. A preparation proven
 * `ready` is cached for the process lifetime so rapid commands pay one privileged round trip, not two;
 * any failed preparation or failed value write invalidates the pin so the next command re-verifies
 * export and direction (Issue #93 — every command re-ran the full preparation on the serialized root
 * lane). Reads never consult or populate that cache; only the read-only startup [warmUp] may seed it with
 * pins the kernel already holds as writable outputs.
 *
 * Relay classes readable and writable by the app use ordinary file I/O, without a helper or root.
 * Discovery is read-only and requires contiguous binary relay nodes. Otherwise passive observations
 * use fixed helper reads and explicit writes go through [Su]. Lazy GPIO preparation always uses [Su].
 *
 * Legacy Shelly Wall Displays (the X2, `pegasus`) switch their one relay through
 * `/sys/devices/platform/leds/red_enable`. That base is direct-only ([DIRECT_ONLY_RELAY_NODES]): its
 * relay is offered only when the app UID actually opens the node for writing (kernfs can refuse the open
 * even when the mode allows it), and it never reaches the helper or root.
 *
 * ⚠️ UNTESTED on hardware — derived from the vendor paths reported in
 * seaky/nspanel_pro_tools_apk#98 + two stock firmware images; no S9E was available to validate. These
 * switch **mains loads**, so treat as experimental until confirmed on a real unit.
 */
class RelayController(
    profile: DeviceProfile,
    private val root: RootShell = Su,
    private val daemon: Daemon = HelperClient,
    private val nowNs: () -> Long = System::nanoTime,
    private val relayFile: (String) -> File = ::File,
    private val gpioControl: GpioControl = NativeGpioControl,
    private val buildDisplay: () -> String = { android.os.Build.DISPLAY.orEmpty() },
    private val buildDevice: () -> String = { android.os.Build.DEVICE.orEmpty() },
) {

    private val profileId: String = profile.id
    // Candidate relay-class bases, primary first. The S9E renamed st_relay -> strelay across firmware,
    // so the profile supplies both; resolution picks the first whose dir actually holds relayN nodes.
    private val candidateBases: List<String> = listOfNotNull(profile.relayBase) + profile.relayBaseFallbacks
    private val ledBase: Int? = profile.buttonLedGpioBase
    // Physical relays the profile declares. Discovery never offers a node above it.
    private val relayCap: Int? = profile.relayCount
    private val relayPolarity: RelayPolarity = profile.relayPolarity
    private val appCanSu: Boolean = profile.appCanSu
    // Profiles without su (`su_form: none`, `app_can_su: false`) have no privileged write route, so
    // sysfs relays on them are direct-only and never fall back to helper discovery or root writes.
    private val directOnlySysfs: Boolean = !profile.appCanSu && profile.suForm == SuForm.NONE
    // Relays on the vendor /dev/gpio_control ioctl (SMT97T / SMT1019 / ZX-SMT156), relay 1 first.
    // Exclusive with relay classes; driven only when both the selected profile and live board match.
    private val gpioRelays: List<Int> = profile.relayGpioControl.takeIf {
        GpioControlRelays.boardMatches(profile.id, it, buildDevice(), buildDisplay())
    }.orEmpty()
    // Low-voltage digital outputs on the same ioctl (the ZX-SMT156 IO-1/IO-2 terminals), output 1 first. Kept
    // apart from the relays under their own channel family; driven only when the profile and live board match.
    private val gpioOutputs: List<Int> = profile.outputGpioControl.takeIf {
        GpioControlRelays.outputBoardMatches(profile.id, it, buildDevice(), buildDisplay())
    }.orEmpty()

    @Volatile private var resolvedBase: String? = null
    @Volatile private var directReadRelays = false
    @Volatile private var directWriteRelays = false
    @Volatile private var resolvedRelayCount: Int? = if (candidateBases.isEmpty() && gpioRelays.isEmpty()) 0 else null
    @Volatile private var resolvedLedCount: Int = if (ledBase == null) 0 else BUTTON_LED_COUNT
    @Volatile private var resolvedOutputCount: Int? = if (gpioOutputs.isEmpty()) 0 else null

    // GPIOs whose output preparation was PROVEN (`ready`), guarded by the class monitor. ledSet and the
    // read-only warmUp populate it; a failed value write removes the pin because the kernel state it
    // proved (exported, direction out, writable value node) may no longer hold.
    private val preparedGpios = mutableSetOf<Int>()

    // Advanced under the monitor by every failed preparation or withdrawn proof, so a warm-up probe that
    // started before the failure cannot re-prove the pin after it.
    private var invalidations = 0L

    /** Resolve topology without holding the actuator monitor. Unknown observations remain retryable. */
    private fun resolveRelays() {
        if (resolvedRelayCount != null) return
        if (gpioRelays.isNotEmpty()) {
            // Fail closed: a relay is offered only once the node is usable and every relay output reads back
            // a state. Anything less leaves the topology unknown, so the next call retries.
            if (gpioControl.available() && gpioRelays.all { gpioControl.read(it) != null }) {
                synchronized(this) { if (resolvedRelayCount == null) resolvedRelayCount = minOf(gpioRelays.size, relayCap ?: gpioRelays.size) }
            }
            return
        }
        val cost = FeatureCosts.registry.span(FeatureCostOperation.RELAY_TOPOLOGY_DISCOVERY)
        try {
            var probeFailed = false
            for (candidate in candidateBases) {
                DIRECT_ONLY_RELAY_NODES[candidate]?.let { nodes ->
                    val count = directOnlyRelayCount(candidate, nodes)
                    if (count == null) {
                        probeFailed = true
                        continue
                    }
                    if (count > 0) {
                        cost.work(units = adopt(candidate, count, directRead = true, directWrite = true).toLong())
                        return
                    }
                    continue
                }
                // Keep direct I/O inside the same reviewed class allowlist as helper observations.
                val relayClass = HelperRelayClass.fromSysfsBase(candidate)
                if (relayClass == null) {
                    probeFailed = true
                    continue
                }
                val directRwCount = directRelayCount(candidate, requireWritable = true)
                if (directOnlySysfs) {
                    if (directRwCount == null) {
                        probeFailed = true
                        continue
                    }
                    if (directRwCount > 0) {
                        cost.work(units = adopt(candidate, directRwCount, directRead = true, directWrite = true).toLong())
                        return
                    }
                    continue
                }
                if (directRwCount != null && directRwCount > 0) {
                    cost.work(units = adopt(candidate, directRwCount, directRead = true, directWrite = true).toLong())
                    return
                }
                val helperCount = try {
                    daemon.relayCount(relayClass)
                } catch (_: Exception) {
                    null
                }
                if (helperCount != null) {
                    if (helperCount > 0) {
                        cost.work(units = adopt(candidate, helperCount, directRead = false, directWrite = false).toLong())
                        return
                    }
                    continue
                }
                // When the helper is absent on an app-su panel whose relay nodes are world-readable
                // (plain cat, su write), discover and read directly without invoking su passively.
                val directReadCount = if (appCanSu) directRelayCount(candidate, requireWritable = false) else null
                if (directReadCount != null && directReadCount > 0) {
                    cost.work(units = adopt(candidate, directReadCount, directRead = true, directWrite = false).toLong())
                    return
                }
                probeFailed = true
                continue
            }
            // An unknown candidate may recover. Absence is established only when all are known empty.
            if (probeFailed) cost.outcome(FeatureCostOutcome.FAILURE) else synchronized(this) {
                if (resolvedRelayCount == null) resolvedRelayCount = 0
            }
        } finally {
            cost.close()
        }
    }

    private fun adopt(base: String, count: Int, directRead: Boolean, directWrite: Boolean): Int {
        val offered = relayCap?.let { minOf(count, it) } ?: count
        synchronized(this) {
            if (resolvedRelayCount == null) {
                resolvedBase = base
                directReadRelays = directRead
                directWriteRelays = directWrite
                resolvedRelayCount = offered
            }
        }
        return offered
    }

    /** Leading named nodes the app opens for writing; their value format is not part of discovery. The
     *  probe is the write open itself, without creating, truncating or writing the node. Returns null on
     *  an access or I/O failure so discovery stays retryable, and 0 only when the leading node is confirmed absent. */
    private fun directOnlyRelayCount(base: String, nodes: List<String>): Int? = try {
        var count = 0
        for (name in nodes) {
            val node = relayFile("$base/$name")
            if (Files.notExists(node.toPath())) break
            if (!node.isFile || !node.canRead() || !node.canWrite()) return null
            openSysfsRelayOutput(node).use { }
            count++
        }
        count
    } catch (_: Exception) { null }

    /** Open an existing sysfs attribute as the app UID without creating or truncating it. */
    private fun openSysfsRelayOutput(node: File) =
        Files.newOutputStream(node.toPath(), StandardOpenOption.WRITE)

    private fun relayNode(base: String, n: Int): String =
        DIRECT_ONLY_RELAY_NODES[base]?.let { "$base/${it[n - 1]}" } ?: "$base/relay$n"

    /** Access checks run as the app UID using a non-creating, non-truncating write-open probe when
     *  writability is required (SELinux can deny open even when mode bits allow). Never writes a node. */
    private fun directRelayCount(base: String, requireWritable: Boolean): Int? = try {
        val names = relayFile(base).list()?.filter { RELAY_NODE_NAME.matches(it) } ?: return null
        val cap = relayCap
        // When the profile declares hardware.relay_count, ignore every node above the cap before
        // validating count and contiguity so excess or sparse nodes above the cap never hide 1..cap.
        val relevant = if (cap != null) {
            names.mapNotNull { it.removePrefix("relay").toIntOrNull()?.takeIf { n -> n <= cap } }.toSet()
        } else {
            if (names.size > 16) return null
            names.map { it.removePrefix("relay").toIntOrNull() ?: return null }.toSet()
        }
        if (relevant.isEmpty() || relevant.size > 16 || relevant != (1..relevant.size).toSet()) null
        else relevant.size.takeIf { count ->
            (1..count).all { n ->
                val node = relayFile("$base/relay$n")
                node.canRead() && readDirect(node) != null &&
                    (!requireWritable || (node.canWrite() && openSysfsRelayOutput(node).use { true }))
            }
        }
    } catch (_: Exception) { null }

    private fun readDirect(node: File): Boolean? = try {
        when (node.readText().trim()) { "0" -> false; "1" -> true; else -> null }
    } catch (_: Exception) { null }

    /** Number of confirmed relays (0 also when discovery is currently unavailable). */
    fun count(): Int {
        resolveRelays()
        return resolvedRelayCount ?: 0
    }

    fun available(): Boolean = count() > 0

    /** Set relay [n] (1-based) on/off. Returns true if the write ran. */
    fun set(n: Int, on: Boolean): Boolean {
        if (n !in 1..count()) return false
        return synchronized(this) { setResolved(n, on) }
    }

    private fun setResolved(n: Int, on: Boolean): Boolean {
        if (gpioRelays.isNotEmpty()) return gpioControl.write(gpioRelays[n - 1], relayPolarity.toWire(on))
        val base = resolvedBase ?: return false
        val started = FeatureCosts.registry.beginSynchronous(FeatureCostOperation.RELAY_HARDWARE_WRITE)
        var outcome = FeatureCostOutcome.FAILURE
        try {
            val value = relayPolarity.toSysfsValue(on)
            val ok = if (directWriteRelays) {
                try {
                    val node = relayFile(relayNode(base, n))
                    if (base in DIRECT_ONLY_RELAY_NODES) {
                        openSysfsRelayOutput(node).use { it.write(value.toByteArray()) }
                    } else node.writeText(value)
                    true
                } catch (_: Exception) { false }
            } else if (directOnlySysfs) false else root.writeSysfs(relayNode(base, n), value)
            if (ok) outcome = FeatureCostOutcome.SUCCESS
            return ok
        } finally {
            FeatureCosts.registry.finishSynchronous(
                FeatureCostOperation.RELAY_HARDWARE_WRITE,
                started,
                outcome = outcome,
                workUnits = 1,
            )
        }
    }

    /** Current state of relay [n], retaining the legacy false fallback for existing callers. */
    fun get(n: Int): Boolean = read(n) == true

    /** Physical state translated through [relayPolarity], preserving unreadable as null rather than inventing OFF. */
    fun read(n: Int): Boolean? {
        if (n !in 1..count()) return null
        if (gpioRelays.isNotEmpty()) return gpioControl.read(gpioRelays[n - 1])?.let(relayPolarity::toLogical)
        val base = resolvedBase ?: return null
        val relayClass = HelperRelayClass.fromSysfsBase(base)
        if (!directReadRelays && (directOnlySysfs || relayClass == null)) return null
        val cost = FeatureCosts.registry.beginSynchronous(FeatureCostOperation.RELAY_STATE_READ)
        var outcome = FeatureCostOutcome.SUCCESS
        return try {
            val raw = if (directReadRelays || relayClass == null) readDirect(relayFile(relayNode(base, n)))
            else daemon.relayRead(relayClass, n)
            raw?.let(relayPolarity::toLogical).also { if (it == null) outcome = FeatureCostOutcome.FAILURE }
        } catch (failure: Exception) {
            outcome = FeatureCostOutcome.FAILURE
            throw failure
        } finally {
            FeatureCosts.registry.finishSynchronous(
                FeatureCostOperation.RELAY_STATE_READ,
                cost,
                outcome = outcome,
                workUnits = 1,
            )
        }
    }

    /**
     * Channel count required for `<base>/mode` reads and writes. Requires a qualified profile/base
     * pair ([QUALIFIED_POWER_ON_MODE_INTERFACES]), a profile-declared fixed `relay_count`, and
     * complete discovery matching that exact topology so unqualified interfaces (including Smatek
     * S9E on `S9_Android_1.0.2`/`1.1.0`) and partial discovery never read or emit mode writes.
     */
    private fun powerOnModeChannelCount(): Int? {
        if (gpioRelays.isNotEmpty()) return null
        val (qualifiedBase, expectedChannels) = QUALIFIED_POWER_ON_MODE_INTERFACES[profileId] ?: return null
        val declared = relayCap ?: return null
        if (declared != expectedChannels) return null
        val discovered = count()
        if (discovered != declared) return null
        if (resolvedBase != qualifiedBase) return null
        return declared
    }

    /**
     * Read bootloader power-on modes for all confirmed relays from `<resolvedBase>/mode`
     * (`<m1>,<m2>` where `0`=off, `1`=on, `2`=stay). Returns null when the relay class does not
     * expose a readable, well-formed `mode` node matching the full relay topology, or when relays
     * use `/dev/gpio_control` or a direct-only node list. Never invokes `su` passively.
     */
    fun readPowerOnModes(): List<RelayPowerOnMode>? {
        val n = powerOnModeChannelCount() ?: return null
        val base = resolvedBase ?: return null
        if (base in DIRECT_ONLY_RELAY_NODES) return null
        val node = relayFile("$base/mode")
        val raw = try {
            if (!node.isFile || !node.canRead()) return null
            node.readText()
        } catch (_: Exception) {
            return null
        }
        return parsePowerOnModes(raw, n)
    }

    /** Read bootloader power-on mode for relay [n] (1-based), or null if unavailable. */
    fun readPowerOnMode(n: Int): RelayPowerOnMode? {
        if (n <= 0) return null
        return readPowerOnModes()?.getOrNull(n - 1)
    }

    /**
     * Persist bootloader power-on modes for all confirmed relays (`<m1>,<m2>`). Validates the full
     * relay topology and live `mode` vector first, failing closed on partial discovery or any
     * missing/malformed/mismatched `mode` node. Only called on explicit owner action; discovery
     * and normal relay switching never touch `mode`.
     */
    fun setPowerOnModes(modes: List<RelayPowerOnMode>): Boolean {
        val total = powerOnModeChannelCount() ?: return false
        if (modes.size != total) return false
        return synchronized(this) {
            val current = readPowerOnModes() ?: return false
            if (current.size != total) return false
            writePowerOnModesResolved(modes)
        }
    }

    /**
     * Update a single relay channel's bootloader power-on mode while preserving sibling channels.
     * Fails closed (returns false without writing) if full topology or current modes cannot be
     * read cleanly, so a sibling channel's configured mode is never clobbered.
     */
    fun setPowerOnMode(n: Int, mode: RelayPowerOnMode): Boolean {
        val total = powerOnModeChannelCount() ?: return false
        if (n !in 1..total) return false
        return synchronized(this) {
            val current = readPowerOnModes() ?: return false
            if (current.size != total) return false
            val updated = current.toMutableList().apply { this[n - 1] = mode }
            writePowerOnModesResolved(updated)
        }
    }

    private fun writePowerOnModesResolved(modes: List<RelayPowerOnMode>): Boolean {
        val base = resolvedBase ?: return false
        if (base in DIRECT_ONLY_RELAY_NODES) return false
        val path = "$base/mode"
        val node = relayFile(path)
        if (!node.isFile) return false
        val payload = formatPowerOnModes(modes)
        return if (directWriteRelays) {
            try {
                node.writeText(payload)
                true
            } catch (_: Exception) {
                false
            }
        } else if (directOnlySysfs) {
            false
        } else {
            root.writeSysfs(path, payload)
        }
    }

    // --- Digital outputs on /dev/gpio_control (ZX-SMT156 IO-1/IO-2) ---

    /**
     * Number of confirmed digital outputs (0 also while the node is unavailable). Fail closed as the relays do:
     * outputs are offered only once the node is usable and every output reads back a level; until then the
     * count stays unknown and the next call retries.
     */
    fun outputCount(): Int {
        resolvedOutputCount?.let { return it }
        if (gpioControl.available() && gpioOutputs.all { gpioControl.read(it) != null }) {
            synchronized(this) { if (resolvedOutputCount == null) resolvedOutputCount = gpioOutputs.size }
        }
        return resolvedOutputCount ?: 0
    }

    /** Drive digital output [n] (1-based) high or low. Returns true if the write ran. */
    fun outputSet(n: Int, on: Boolean): Boolean {
        if (n !in 1..outputCount()) return false
        return synchronized(this) { gpioControl.write(gpioOutputs[n - 1], on) }
    }

    /** The level digital output [n] drives, preserving unreadable as null rather than inventing OFF. */
    fun outputRead(n: Int): Boolean? {
        if (n !in 1..outputCount()) return null
        return gpioControl.read(gpioOutputs[n - 1])
    }

    // --- S9E button LEDs: gpio <buttonLedGpioBase..+3>, on/off via su ---

    /** Number of profile-declared button LEDs (0 or 4). Discovery is deliberately read-only: importing
     * a profile must not export GPIOs or change pin directions merely because capabilities are listed. */
    @Synchronized
    fun ledCount(): Int = resolvedLedCount

    /**
     * Startup warm-up (Issue #93): record pins the kernel already holds as writable outputs — typically
     * left so by the previous ha-paneld process — so the first command after an app restart skips
     * preparation. Read-only by the same rule as [ledCount]: it never exports, changes a direction or
     * writes a value, so after a reboot it proves nothing and [ledSet] prepares lazily as before.
     *
     * Helper I/O holds no controller monitor or root lane, so commands can re-verify independently.
     * All pins share a five-second budget; each connection, VERSION and complete reply consumes the
     * remaining time. Proofs are recorded only when no write/preparation failure was seen meanwhile.
     */
    fun warmUp() {
        val base = ledBase ?: return
        val (epoch, pins) = synchronized(this) { invalidations to (0 until resolvedLedCount).map { base + it } }
        val deadline = MonotonicDeadline(5_000L, nowNs)
        val ready = mutableSetOf<Int>()
        for (pin in pins) {
            val remaining = deadline.remainingMs()
            if (remaining == 0L) break
            val observed = try { daemon.gpioRead(pin, remaining.coerceAtMost(1_500L)) } catch (_: Exception) { null }
            if (deadline.remainingMs() > 0L && observed?.prepared == true) ready += pin
        }
        synchronized(this) { if (invalidations == epoch) preparedGpios += ready }
    }

    /** Set button LED [i] (0-based, F1..F4) on/off. */
    @Synchronized
    fun ledSet(i: Int, on: Boolean): Boolean {
        if (i !in 0 until ledCount()) return false
        val gpio = ledBase?.plus(i) ?: return false
        val started = FeatureCosts.registry.beginSynchronous(FeatureCostOperation.RELAY_HARDWARE_WRITE)
        var outcome = FeatureCostOutcome.FAILURE
        try {
            if (!ensureGpio(gpio)) return false
            val node = ledNode(i) ?: return false
            val ok = root.writeSysfs(node, if (on) "1" else "0")
            if (ok) {
                outcome = FeatureCostOutcome.SUCCESS
            } else {
                preparedGpios.remove(gpio)
                invalidations++
            }
            return ok
        } finally {
            FeatureCosts.registry.finishSynchronous(
                FeatureCostOperation.RELAY_HARDWARE_WRITE,
                started,
                outcome = outcome,
                workUnits = 1,
            )
        }
    }


    /** Physical button-LED state, preserving unreadable as null rather than inventing OFF. */
    fun ledRead(i: Int): Boolean? {
        if (i !in 0 until ledCount()) return null
        val pin = ledBase?.plus(i) ?: return null
        val cost = FeatureCosts.registry.beginSynchronous(FeatureCostOperation.RELAY_STATE_READ)
        var outcome = FeatureCostOutcome.SUCCESS
        return try {
            daemon.gpioRead(pin)?.value.also { if (it == null) outcome = FeatureCostOutcome.FAILURE }
        } catch (failure: Exception) {
            outcome = FeatureCostOutcome.FAILURE
            throw failure
        } finally {
            FeatureCosts.registry.finishSynchronous(
                FeatureCostOperation.RELAY_STATE_READ,
                cost,
                outcome = outcome,
                workUnits = 1,
            )
        }
    }

    private fun ledNode(i: Int): String? = ledBase?.let { "/sys/class/gpio/gpio${it + i}/value" }

    /** Export [gpio] if the kernel hasn't (the S9E exports only gpio113 at boot), set it to output, and
     * verify the resulting direction and writable value node in one privileged round trip. Any failure
     * remains retryable: an input pin or partially initialised export must never be published as an LED.
     * A proven preparation is cached; only [ledSet]'s failed value write invalidates it. */
    private fun ensureGpio(gpio: Int): Boolean {
        if (gpio in preparedGpios) return true
        val started = FeatureCosts.registry.beginSynchronous(FeatureCostOperation.RELAY_GPIO_PREPARE)
        var outcome = FeatureCostOutcome.FAILURE
        try {
            val ready = root.prepareOutputGpio(gpio)
            if (ready) {
                preparedGpios.add(gpio)
                outcome = FeatureCostOutcome.SUCCESS
            } else {
                invalidations++
            }
            return ready
        } finally {
            FeatureCosts.registry.finishSynchronous(
                FeatureCostOperation.RELAY_GPIO_PREPARE,
                started,
                outcome = outcome,
                workUnits = 1,
            )
        }
    }

    internal companion object {
        const val BUTTON_LED_COUNT = 4
        val RELAY_NODE_NAME = Regex("relay[1-9][0-9]*")

        // Reviewed relay nodes outside a relay class, relay 1 first, driven only by direct app-UID I/O.
        // green_enable and gpioN_enable on the same base are deliberately absent: on the X2 green_enable
        // switches the same single relay (#228).
        val DIRECT_ONLY_RELAY_NODES = mapOf("/sys/devices/platform/leds" to listOf("red_enable"))

        // Profiles whose `<base>/mode` bootloader power-on contract (`<m1>,<m2>` where 0=off, 1=on,
        // 2=stay, persisted in Rockchip vendor_storage ID 11) is qualified on named firmware, paired
        // with their qualified sysfs class and fixed channel count. Smatek S9E (S9_Android_1.0.2 and
        // 1.1.0) documents 2 physical relays and U-Boot ralaysave=%1d,%1d,%1d,%1d without qualifying
        // a sysfs mode node, so it stays excluded here.
        val QUALIFIED_POWER_ON_MODE_INTERFACES: Map<String, Pair<String, Int>> = mapOf(
            "nspanel-pro-gen2" to ("/sys/class/st_relay" to 2),
        )

        fun parsePowerOnModes(raw: String, expectedCount: Int): List<RelayPowerOnMode>? {
            if (expectedCount <= 0) return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split(',')
            if (parts.size != expectedCount) return null
            return parts.map { RelayPowerOnMode.fromSysfsCode(it) ?: return null }
        }

        fun formatPowerOnModes(modes: List<RelayPowerOnMode>): String =
            modes.joinToString(",") { it.sysfsCode.toString() }
    }
}
