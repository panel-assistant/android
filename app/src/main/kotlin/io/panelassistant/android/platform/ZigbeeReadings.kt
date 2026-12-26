package io.panelassistant.android.platform

/** The helper reads only this captured gateway installation; callers never submit a path. */
const val HELPER_ZIGBEE_DIRECTORY = "/vendor/bin/siliconlabs_host"

/** Allowlisted serial modes accepted by `EZSPPROBE` and `EZSPSTART` in helper protocol 1.20+. */
enum class EzspSerialMode(val wireValue: String) {
    MODE_115200_XON("115200_XON"),
    MODE_115200_RTS("115200_RTS"),
    MODE_57600_XON("57600_XON"),
    AUTO("AUTO"),
    ;

    companion object {
        fun ofYaml(name: String): EzspSerialMode? = entries.firstOrNull { it.wireValue == name }
    }
}

/** Closed driver states reported by `EZSPPROBE`, `EZSPSTART`, and `EZSPSTATUS`. */
enum class HelperEzspState(val wireValue: String) {
    OK("ok"),
    STOPPED("stopped"),
    STARTING("starting"),
    RUNNING("running"),
    BUSY("busy"),
    UNAVAILABLE("unavailable"),
    RADIO_UNRESPONSIVE("radio_unresponsive"),
    UNSUPPORTED_NCP("unsupported_ncp"),
    ERROR("error"),
    ;

    companion object {
        fun ofWire(value: String): HelperEzspState? = entries.firstOrNull { it.wireValue == value }
    }
}

/** Closed join states reported by `EZSPSTATUS`. */
enum class HelperEzspJoinState(val wireValue: String) {
    IDLE("idle"),
    SEARCHING("searching"),
    JOINED("joined"),
    NO_NETWORK("no_network"),
    UNSUPPORTED_NCP("unsupported_ncp"),
    FAILED("failed"),
    ;

    companion object {
        fun ofWire(value: String): HelperEzspJoinState? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Parsed reply from `EZSPPROBE`, `EZSPSTART`, or `EZSPSTATUS`. [eui64] and [extendedPanId] are kept
 * strictly internal and never projected into public `/api/v1/radio` attributes.
 */
data class HelperEzspStatus(
    val state: HelperEzspState,
    val mode: String? = null,
    val ezspVersion: Int = 0,
    val stackVersion: String? = null,
    val eui64: String? = null,
    val joined: Boolean? = null,
    val role: String? = null,
    val panId: String? = null,
    val extendedPanId: String? = null,
    val channel: Int = 0,
    val nodeId: String? = null,
    val joinState: HelperEzspJoinState? = null,
    val joinSeq: Long = 0L,
    val rxFrames: Long = 0L,
    val txFrames: Long = 0L,
    val errors: Long = 0L,
) {
    val running: Boolean get() = state == HelperEzspState.RUNNING

    /**
     * Single passive capability decision shared by [io.panelassistant.android.control.ZigbeeController]
     * and [io.panelassistant.android.control.ZigbeeHealthMonitor]: only `UNAVAILABLE` (missing or
     * non-character `/dev/ttyS5`) removes capability; transient faults (`RADIO_UNRESPONSIVE`, `ERROR`,
     * `BUSY`) keep capability alive so boot/connect and manual recovery remain reachable.
     */
    val isHardwarePresent: Boolean get() = state != HelperEzspState.UNAVAILABLE

    /** Standardized role label matching the existing HA/UI surface ("Repeater" / "Coordinator"). */
    val displayRole: String?
        get() = when (role) {
            "router" -> "Repeater"
            "coordinator" -> "Coordinator"
            "end_device" -> "EndDevice"
            else -> null
        }

    /** PAN/channel display label for [io.panelassistant.android.control.ZigbeeJoinAttempt.network]. */
    val networkLabel: String?
        get() {
            val pan = panId?.removePrefix("0x")?.removePrefix("0X")?.takeIf(String::isNotBlank) ?: return null
            if (channel !in 11..26) return null
            return "$pan/$channel"
        }

    /** Parsed 16-bit PAN ID, or null when unjoined/unknown. */
    val panIdLong: Long?
        get() = panId?.removePrefix("0x")?.removePrefix("0X")?.toLongOrNull(16)

    /** Parsed 16-bit short node ID, or null when unjoined/unknown. */
    val nodeIdLong: Long?
        get() = nodeId?.removePrefix("0x")?.removePrefix("0X")?.toLongOrNull(16)
}

/** Typed reply from `EZSPJOIN` (helper protocol 1.20+), carrying monotonic request ownership [seq]. */
data class HelperEzspJoinReply(val state: String, val seq: Long) {
    val searching: Boolean get() = state == "searching" && seq > 0L
}

/**
 * One `EZSPSTATUS` read with why it failed when the helper could say: [HelperZigbeeStateRead.Reason.HelperTooOld]
 * when its protocol predates 1.20, [HelperZigbeeStateRead.Reason.Refused] when it answered ERR.
 */
sealed interface HelperEzspStatusRead {
    data class Read(val status: HelperEzspStatus) : HelperEzspStatusRead
    data class Unavailable(val reason: HelperZigbeeStateRead.Reason? = null) : HelperEzspStatusRead
}

/** Always dispatches to [Daemon.ezspStatusRead], even across Kotlin interface delegation (`by`). */
fun Daemon.ezspStatus(): HelperEzspStatus? = (ezspStatusRead() as? HelperEzspStatusRead.Read)?.status

/**
 * Bounded socket timeout for `ZIGBEECONTAIN`: the helper script sleeps 1 s after `SIGTERM` and up
 * to 1 s after `SIGKILL` before re-scanning `/proc`, exceeding `Daemon.send()`'s 500 ms timeout.
 */
internal const val ZIGBEE_CONTAIN_TIMEOUT_MS = 10_000L

/** Invoke `ZIGBEECONTAIN` via [Daemon.sendLong] so real containment sleeps do not trip the 500 ms short timeout. */
fun Daemon.zigbeeContain(): String? {
    val daemon = this
    return when (val result = daemon.sendLong("ZIGBEECONTAIN", ZIGBEE_CONTAIN_TIMEOUT_MS)) {
        is DaemonLongResult.Reply -> result.value
        DaemonLongResult.NotSubmitted,
        DaemonLongResult.Indeterminate -> null
    }
}

data class HelperZigbeeState(
    val files: Set<String>,
    val running: Boolean,
    val guardRunning: Boolean,
    val packageVersion: String?,
) {
    val present: Boolean get() = files.isNotEmpty() || running || guardRunning
}

enum class HelperZigbeeSupervisionCommand { STATUS, RENEW, RELEASE, OFF }

enum class HelperZigbeeSupervisionState {
    UNSUPPORTED, READY, ACTIVE, IDLE, ERROR;

    val eligible: Boolean get() = this == READY || this == ACTIVE
}

/**
 * One ZIGBEESTATE read, with why it failed when the helper could say: [Reason.HelperTooOld] when its protocol
 * predates the verb, [Reason.Refused] when it answered ERR. A null reason is no helper reply.
 */
sealed interface HelperZigbeeStateRead {
    data class Read(val state: HelperZigbeeState) : HelperZigbeeStateRead
    data class Unavailable(val reason: Reason? = null) : HelperZigbeeStateRead

    sealed interface Reason {
        val helperVersion: String
        data class HelperTooOld(override val helperVersion: String) : Reason
        data class Refused(override val helperVersion: String) : Reason
    }
}

data class HelperZigbeeProcess(val pid: Int, val startJiffies: Long, val jiffies: Long)

data class HelperZigbeeHealth(
    val state: HelperZigbeeState,
    val gateway: HelperZigbeeProcess?,
    val guard: HelperZigbeeProcess?,
    val totalJiffies: Long,
    val recursiveWatchdogAssignment: Boolean,
    /** Bounded diagnostic input; callers retain only the parsed health fields. */
    val netInfo: String?,
)

/** Retained vendor SIGABRT records and Android's independent DropBox entry limit. */
data class HelperZigbeeCrashes(val aborts10m: Int?, val entries: Int?, val maxEntries: Int?)
