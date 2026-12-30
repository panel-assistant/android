package io.panelassistant.android.platform

/** The helper reads only this captured gateway installation; callers never submit a path. */
const val HELPER_ZIGBEE_DIRECTORY = "/vendor/bin/siliconlabs_host"

/** The serial modes a profile may declare for the helper's native router. */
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
