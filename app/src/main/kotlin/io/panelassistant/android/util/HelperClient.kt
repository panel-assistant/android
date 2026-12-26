package io.panelassistant.android.util

import android.net.LocalSocket
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.platform.HelperGfxInfo
import io.panelassistant.android.platform.HelperCdpState
import io.panelassistant.android.platform.HelperGpioState
import io.panelassistant.android.platform.HelperRelayClass
import io.panelassistant.android.platform.HelperAdbState
import io.panelassistant.android.platform.HelperWifiStatus
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.platform.HelperEzspJoinReply
import io.panelassistant.android.platform.HelperEzspJoinState
import io.panelassistant.android.platform.HelperEzspState
import io.panelassistant.android.platform.HelperEzspStatus
import io.panelassistant.android.platform.HelperEzspStatusRead
import io.panelassistant.android.platform.HelperZigbeeCrashes
import io.panelassistant.android.platform.HelperZigbeeHealth
import io.panelassistant.android.platform.HelperZigbeeProcess
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import io.panelassistant.android.platform.HelperZigbeeSupervisionCommand
import io.panelassistant.android.platform.HelperZigbeeSupervisionState
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.json.JSONObject

const val SUPPORTED_HELPER_PROTOCOL_MAJOR = 1

data class HelperIdentity(
    val version: String,
    val protocolMajor: Int,
    val protocolMinor: Int,
)

enum class HelperIdentityIssue {
    MALFORMED_IDENTITY,
    UNSUPPORTED_PROTOCOL,
}

sealed interface HelperIdentityStatus {
    data class Compatible(val identity: HelperIdentity) : HelperIdentityStatus
    data object ReachableUnverified : HelperIdentityStatus
    data object Missing : HelperIdentityStatus
    data class Incompatible(
        val identity: HelperIdentity?,
        val issue: HelperIdentityIssue,
    ) : HelperIdentityStatus
}

private const val MAX_IDENTITY_REPLY_CHARS = 128
private val HELPER_SEMVER = Regex("""(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)""")
private val HELPER_PROTOCOL = Regex("""(0|[1-9]\d*)\.(0|[1-9]\d*)""")
private val IDENTITY_KEY = Regex("""[a-z][a-z0-9_]*""")

internal fun parseHelperIdentity(reply: String): HelperIdentity? {
    if (reply.isEmpty() || reply.length > MAX_IDENTITY_REPLY_CHARS) return null
    if (reply.any { it.code !in 0x20..0x7e }) return null
    val tokens = reply.split(' ')
    if (tokens.firstOrNull() != "HELPER" || tokens.any(String::isEmpty)) return null

    val fields = linkedMapOf<String, String>()
    for (token in tokens.drop(1)) {
        val separator = token.indexOf('=')
        if (separator <= 0 || separator == token.lastIndex) return null
        val key = token.substring(0, separator)
        val value = token.substring(separator + 1)
        if (!IDENTITY_KEY.matches(key) || fields.put(key, value) != null) return null
    }

    val version = fields["version"] ?: return null
    if (!HELPER_SEMVER.matches(version)) return null
    val protocol = HELPER_PROTOCOL.matchEntire(fields["proto"] ?: return null) ?: return null
    val major = protocol.groupValues[1].toIntOrNull() ?: return null
    val minor = protocol.groupValues[2].toIntOrNull() ?: return null
    return HelperIdentity(version, major, minor)
}

private fun classifyHelperIdentity(reply: String): HelperIdentityStatus {
    val identity = parseHelperIdentity(reply)
        ?: return HelperIdentityStatus.Incompatible(null, HelperIdentityIssue.MALFORMED_IDENTITY)
    return if (identity.protocolMajor == SUPPORTED_HELPER_PROTOCOL_MAJOR) {
        HelperIdentityStatus.Compatible(identity)
    } else {
        HelperIdentityStatus.Incompatible(identity, HelperIdentityIssue.UNSUPPORTED_PROTOCOL)
    }
}

private const val GOVREAD_PROTOCOL_MINOR = 5
// ZIGBEESTATE, ZIGBEEHEALTH and ZIGBEEROLE arrived together in protocol 1.8; no helper reported 1.6 or 1.7.
private const val ZIGBEE_PROTOCOL_MINOR = 8
private const val ZIGBEE_SUPERVISION_PROTOCOL_MINOR = 25
// Protocol 1.21 adds passive EZSPSTATUS + join_seq, EZSPJOIN seq, and fail-closed /proc holder guards.
// EZSPSTOP wire format ("OK\n") is unchanged since protocol 1.20 so a retained 1.20 helper can still be stopped.
private const val EZSP_PROTOCOL_MINOR = 21
private const val EZSP_STOP_PROTOCOL_MINOR = 20
private const val MAX_EZSP_REPLY_BYTES = 512L
private val EZSP_BASE_FIELDS = listOf(
    "state", "mode", "ezsp", "stack", "eui64", "joined", "role", "pan", "epan", "channel", "node",
)
private val EZSP_STATUS_FIELDS = EZSP_BASE_FIELDS + listOf("join", "join_seq", "rx", "tx", "errors")
private val EZSP_HEX4 = Regex("[0-9a-f]{4}")
private val EZSP_HEX16 = Regex("[0-9a-f]{16}")
private val EZSP_ADDR16 = Regex("0x[0-9a-f]{4}")
private val EZSP_ROLES = setOf("router", "coordinator", "end_device", "unknown")
private val HELPER_ERR_REPLY = "ERR\n".toByteArray(StandardCharsets.US_ASCII)
private const val MAX_GOVERNOR_PAYLOAD_BYTES = 4095
private const val MAX_GOVREAD_REPLY_BYTES = MAX_GOVERNOR_PAYLOAD_BYTES + 9L // prefix plus LF
private val GOVERNOR_TOKEN = Regex("[A-Za-z0-9_.-]{1,63}")

private fun parseGovernorReply(reply: ByteArray?, single: Boolean): List<String>? {
    if (reply == null || reply.size > MAX_GOVREAD_REPLY_BYTES || reply.isEmpty()) return null
    if (reply.last() != '\n'.code.toByte() || reply.dropLast(1).any { (it.toInt() and 0xff) !in 0x20..0x7e }) return null
    val line = String(reply, 0, reply.size - 1, StandardCharsets.US_ASCII)
    if (!line.startsWith("GOVREAD ")) return null
    val payload = line.removePrefix("GOVREAD ")
    if (payload.length > MAX_GOVERNOR_PAYLOAD_BYTES) return null
    val tokens = payload.split(' ')
    return tokens.takeIf { (!single || it.size == 1) && it.all(GOVERNOR_TOKEN::matches) }
}

private val ZIGBEE_STATE_FIELDS = listOf(
    "managed", "guard", "run", "binary", "broker", "package_marker", "running", "guard_running", "package",
)
private val ZIGBEE_HEALTH_FIELDS = ZIGBEE_STATE_FIELDS + listOf(
    "gateway_pid", "gateway_start", "gateway_jiffies", "guard_pid", "guard_start", "guard_jiffies",
    "total_jiffies", "recursive", "netinfo",
)
private val ZIGBEE_FILES = listOf("run_guard_process.sh", "guard_process.sh", "run.sh", "zgateway", "mosquitto", "package_version")
private val UNSIGNED_DECIMAL = Regex("0|[1-9][0-9]*")

private fun zigbeeFrame(bytes: ByteArray?, command: String, fields: List<String>, maxBytes: Int): Map<String, String>? {
    bytes ?: return null
    if (bytes.size > maxBytes || bytes.isEmpty() || bytes.last() != 10.toByte() ||
        bytes.any { (it.toInt() and 255) != 10 && (it.toInt() and 255) !in 32..126 }
    ) return null
    val lines = String(bytes, StandardCharsets.US_ASCII).removeSuffix("\n").split('\n')
    if (lines.size != fields.size + 2 || lines.first() != "$command 1" || lines.last() != "END") return null
    return fields.mapIndexed { index, key ->
        val line = lines[index + 1]
        if (!line.startsWith("$key=")) return null
        key to line.removePrefix("$key=")
    }.toMap()
}

private fun zigbeeFlag(value: String?): Boolean? = when (value) { "0" -> false; "1" -> true; else -> null }
private fun zigbeeNumber(value: String): Long? = value.takeIf(UNSIGNED_DECIMAL::matches)?.toLongOrNull()

private fun zigbeeHex(value: String, maxBytes: Int, allowControls: Boolean = false): String? {
    if (value.length > maxBytes * 2 || value.length % 2 != 0 || value.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    val bytes = ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    val decoded = runCatching {
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull() ?: return null
    return decoded.takeIf { allowControls || it.none(Char::isISOControl) }
}

private fun parseZigbeeState(fields: Map<String, String>): HelperZigbeeState? {
    val flags = ZIGBEE_STATE_FIELDS.take(8).map { zigbeeFlag(fields[it]) ?: return null }
    val version = zigbeeHex(fields.getValue("package"), 120) ?: return null
    return HelperZigbeeState(ZIGBEE_FILES.filterIndexed { index, _ -> flags[index] }.toSet(), flags[6], flags[7], version.trim().ifEmpty { null })
}

private fun parseZigbeeHealth(bytes: ByteArray?): HelperZigbeeHealth? {
    val fields = zigbeeFrame(bytes, "ZIGBEEHEALTH", ZIGBEE_HEALTH_FIELDS, 9216) ?: return null
    val state = parseZigbeeState(fields) ?: return null
    fun process(prefix: String): HelperZigbeeProcess? {
        val pid = zigbeeNumber(fields.getValue("${prefix}_pid"))?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
        val start = zigbeeNumber(fields.getValue("${prefix}_start")) ?: return null
        val jiffies = zigbeeNumber(fields.getValue("${prefix}_jiffies")) ?: return null
        return HelperZigbeeProcess(pid.toInt(), start, jiffies)
    }
    fun absent(prefix: String) = listOf("pid", "start", "jiffies").all { fields["${prefix}_$it"] == "-" }
    val gateway = process("gateway")
    val guard = process("guard")
    if (gateway == null && !absent("gateway") || guard == null && !absent("guard") ||
        state.running != (gateway != null) || state.guardRunning != (guard != null) ||
        gateway != null && guard != null && gateway.pid == guard.pid
    ) return null
    val total = zigbeeNumber(fields.getValue("total_jiffies")) ?: return null
    val recursive = zigbeeFlag(fields["recursive"]) ?: return null
    val netinfo = fields.getValue("netinfo").let {
        if (it == "-") null else zigbeeHex(it, 4096, allowControls = true) ?: return null
    }
    return HelperZigbeeHealth(state, gateway, guard, total, recursive, netinfo)
}

internal fun parseEzspStatusReply(bytes: ByteArray?, verb: String, expectCounters: Boolean): HelperEzspStatus? {
    if (bytes == null || bytes.isEmpty() || bytes.size > MAX_EZSP_REPLY_BYTES || bytes.last() != 10.toByte() ||
        bytes.dropLast(1).any { (it.toInt() and 255) !in 32..126 }
    ) return null
    val line = String(bytes, 0, bytes.size - 1, StandardCharsets.US_ASCII)
    val prefix = "$verb "
    if (!line.startsWith(prefix)) return null
    val tokens = line.removePrefix(prefix).split(' ')
    val expectedKeys = if (expectCounters) EZSP_STATUS_FIELDS else EZSP_BASE_FIELDS
    if (tokens.size != expectedKeys.size) return null
    val fields = HashMap<String, String>(expectedKeys.size)
    for (i in expectedKeys.indices) {
        val key = expectedKeys[i]
        val tok = tokens[i]
        if (!tok.startsWith("$key=")) return null
        fields[key] = tok.removePrefix("$key=")
    }
    val state = HelperEzspState.ofWire(fields.getValue("state")) ?: return null
    val mode = fields.getValue("mode").let { if (it == "-") null else EzspSerialMode.ofYaml(it)?.wireValue ?: return null }
    val ezspVer = zigbeeNumber(fields.getValue("ezsp"))?.takeIf { it in 0..255 }?.toInt() ?: return null
    val stack = fields.getValue("stack").let { if (it == "-") null else it.takeIf(EZSP_HEX4::matches) ?: return null }
    val eui64 = fields.getValue("eui64").let { if (it == "-") null else it.takeIf(EZSP_HEX16::matches) ?: return null }
    val joined = when (fields.getValue("joined")) {
        "1" -> true
        "0" -> false
        "unknown" -> null
        else -> return null
    }
    val role = fields.getValue("role").let {
        when {
            it == "none" -> null
            it in EZSP_ROLES -> it
            else -> return null
        }
    }
    val pan = fields.getValue("pan").let { if (it == "-") null else it.takeIf(EZSP_ADDR16::matches) ?: return null }
    val epan = fields.getValue("epan").let { if (it == "-") null else it.takeIf(EZSP_HEX16::matches) ?: return null }
    val channel = zigbeeNumber(fields.getValue("channel"))?.takeIf { it in 0..26 }?.toInt() ?: return null
    val node = fields.getValue("node").let { if (it == "-") null else it.takeIf(EZSP_ADDR16::matches) ?: return null }
    if (!expectCounters) {
        return HelperEzspStatus(
            state = state, mode = mode, ezspVersion = ezspVer, stackVersion = stack, eui64 = eui64,
            joined = joined, role = role, panId = pan, extendedPanId = epan, channel = channel, nodeId = node,
        )
    }
    val joinState = HelperEzspJoinState.ofWire(fields.getValue("join")) ?: return null
    val joinSeq = zigbeeNumber(fields.getValue("join_seq")) ?: return null
    val rx = zigbeeNumber(fields.getValue("rx")) ?: return null
    val tx = zigbeeNumber(fields.getValue("tx")) ?: return null
    val errors = zigbeeNumber(fields.getValue("errors")) ?: return null
    return HelperEzspStatus(
        state = state, mode = mode, ezspVersion = ezspVer, stackVersion = stack, eui64 = eui64,
        joined = joined, role = role, panId = pan, extendedPanId = epan, channel = channel, nodeId = node,
        joinState = joinState, joinSeq = joinSeq, rxFrames = rx, txFrames = tx, errors = errors,
    )
}

private const val HELPER_BOOTSTRAP_TIMEOUT_MS = 1_000L

internal sealed interface HelperBootstrapReply {
    data class Line(val value: String) : HelperBootstrapReply
    data object Missing : HelperBootstrapReply
    data object Malformed : HelperBootstrapReply
}

internal enum class HelperReplacementBuild { NEW, OLD }

internal sealed interface HelperReplacementProbe {
    data class Settled(val build: HelperReplacementBuild) : HelperReplacementProbe
    data object Hold : HelperReplacementProbe
}

internal fun parseHelperBuildId(reply: String?): String? = reply
    ?.removePrefix("BUILDID ")
    ?.takeIf { reply == "BUILDID $it" && Regex("[0-9a-f]{64}").matches(it) }

internal fun classifyHelperReplacementProbe(
    ping: String?,
    buildReply: String?,
    capsReply: String?,
    statusReply: String?,
    stagedBuildId: String,
    incumbentBuildId: String,
): HelperReplacementProbe {
    if (ping != "OK" || !GuardDbMaintenanceProtocol.validSha256(stagedBuildId) ||
        !GuardDbMaintenanceProtocol.validSha256(incumbentBuildId) || stagedBuildId == incumbentBuildId
    ) return HelperReplacementProbe.Hold
    val build = parseHelperBuildId(buildReply) ?: return HelperReplacementProbe.Hold
    val capabilities = GuardDbMaintenanceProtocol.parseCapabilities(capsReply)
        ?.takeIf { it.supervised && it.autonomous && it.terminalRetire }
        ?: return HelperReplacementProbe.Hold
    val status = GuardDbMaintenanceProtocol.parseStatus(statusReply)
        ?.takeIf { it.phase == GuardDbMaintenanceProtocol.Phase.EMPTY } ?: return HelperReplacementProbe.Hold
    // Retain both parsed objects in this exact tuple; neither generic reachability nor BUILDID alone is
    // settlement authority while the helper-owned R1 fence may still exist.
    if (!capabilities.supervised || !capabilities.autonomous || !capabilities.terminalRetire ||
        status.generation != 0L
    ) {
        return HelperReplacementProbe.Hold
    }
    return when (build) {
        stagedBuildId -> HelperReplacementProbe.Settled(HelperReplacementBuild.NEW)
        incumbentBuildId -> HelperReplacementProbe.Settled(HelperReplacementBuild.OLD)
        else -> HelperReplacementProbe.Hold
    }
}

/**
 * Read one exact ASCII bootstrap line into fixed storage. Socket timeouts are reset to the remaining
 * absolute budget before every read, so a sender cannot extend the deadline by trickling bytes.
 */
internal fun readHelperBootstrapLine(
    input: InputStream,
    setReadTimeoutMs: (Int) -> Unit,
    deadline: MonotonicDeadline,
): HelperBootstrapReply {
    val bytes = ByteArray(MAX_IDENTITY_REPLY_CHARS + 1)
    var used = 0
    while (true) {
        // The remaining absolute budget is reset before every read, so a sender can't extend the deadline
        // by trickling bytes. remainingMs() == 0 is expiry (the former HelperBootstrapDeadline null).
        val timeoutMs = deadline.remainingMs()
        if (timeoutMs <= 0L) return if (used == 0) HelperBootstrapReply.Missing else HelperBootstrapReply.Malformed
        val next = try {
            setReadTimeoutMs(timeoutMs.toInt())
            input.read()
        } catch (_: Exception) {
            return if (used == 0) HelperBootstrapReply.Missing else HelperBootstrapReply.Malformed
        }
        if (next < 0) {
            return if (used == 0) HelperBootstrapReply.Missing else HelperBootstrapReply.Malformed
        }
        if (next == '\n'.code) {
            return HelperBootstrapReply.Line(String(bytes, 0, used, StandardCharsets.US_ASCII))
        }
        if (next !in 0x20..0x7e) return HelperBootstrapReply.Malformed
        bytes[used++] = next.toByte()
        if (used > MAX_IDENTITY_REPLY_CHARS) return HelperBootstrapReply.Malformed
    }
}

/** Install the remaining write timeout before either identity request can block. */
internal fun exchangeHelperBootstrap(
    command: String, input: InputStream, output: java.io.OutputStream,
    setTimeoutMs: (Int) -> Unit, deadline: MonotonicDeadline,
): HelperBootstrapReply = try {
    require(command == "VERSION" || command == "PING" || command == "COMPANIONCAPS" || command == "BUILDID")
    val remaining = deadline.remainingMs()
    if (remaining <= 0L) HelperBootstrapReply.Missing else {
        setTimeoutMs(remaining.toInt())
        output.write((command + "\n").toByteArray(StandardCharsets.US_ASCII))
        output.flush()
        readHelperBootstrapLine(input, setTimeoutMs, deadline)
    }
} catch (_: Exception) {
    HelperBootstrapReply.Missing
}

internal interface HelperCommandSession : AutoCloseable {
    fun bootstrap(command: String, deadline: MonotonicDeadline): HelperBootstrapReply
    fun send(cmd: String): String?
    fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult
    fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult
    fun sendBytes(cmd: String, maxBytes: Long): ByteArray?
    fun sendBytes(cmd: String, maxBytes: Long, deadline: MonotonicDeadline): ByteArray? =
        if (deadline.remainingMs() > 0L) sendBytes(cmd, maxBytes) else null
    fun adbRecoveryExchange(header: String, payload: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): ByteArray? = null
    fun readLogcatLine(): String?
    fun backupCompanion(
        packageName: String,
        cacheDir: File,
        timeoutMs: Long,
        hold: Boolean,
    ): CompanionHelperProtocol.BackupResult
    fun restoreCompanion(
        packageName: String,
        files: Map<String, File>,
        timeoutMs: Long,
        expected: CompanionHelperProtocol.LiveDigest?,
    ): CompanionHelperProtocol.RestoreResult
}

/** Raw long/epoch physical lines, without trailing newline; blank lines separate Android entries. */
internal interface HelperLogcatStream : AutoCloseable {
    /** Blocking read. Closing from another thread cancels the socket and the helper child. */
    fun readLine(): String?
}

internal sealed interface HelperLogcatOpenResult {
    data class Open(val stream: HelperLogcatStream) : HelperLogcatOpenResult
    /** [identity] is the refusing helper's `VERSION` reply on the same session, or null when it gave none. */
    data class Unsupported(val identity: String?) : HelperLogcatOpenResult
    data object Failed : HelperLogcatOpenResult
}

internal interface HelperCommandTransport {
    fun open(): HelperCommandSession?
    fun open(deadline: MonotonicDeadline): HelperCommandSession? =
        if (deadline.remainingMs() > 0L) open() else null
}

private data class HelperIdentityProbe(
    val status: HelperIdentityStatus,
    val rawFallbackAllowed: Boolean = false,
    val reply: String? = null,
)

/** Applies a bootstrap decision on the same connection that will receive the privileged operation. */
/** No admitted main helper answered before anything was sent: nothing is indeterminate. */
internal class HelperRecoveryUnavailable : IllegalStateException("main helper recovery unavailable")

internal class IdentityAdmittingHelperClient(
    private val transport: HelperCommandTransport,
    private val nowNs: () -> Long = System::nanoTime,
    private val bootstrapTimeoutMs: Long = HELPER_BOOTSTRAP_TIMEOUT_MS,
    private val expectedBuildId: String = BuildConfig.HELPER_BUILD_ID,
    private val identities: HelperIdentities = HelperIdentities.process,
) : Daemon {
    init {
        require(bootstrapTimeoutMs in 1..Int.MAX_VALUE.toLong())
    }

    fun identityStatus(): HelperIdentityStatus {
        val session = transport.open() ?: return HelperIdentityStatus.Missing
        return session.use { probeIdentity(it, newDeadline()).status }
    }

    fun replacementProbe(stagedBuildId: String, incumbentBuildId: String): HelperReplacementProbe =
        execute(HelperReplacementProbe.Hold) { session ->
            classifyHelperReplacementProbe(
                ping = session.send("PING"),
                buildReply = session.send("BUILDID"),
                capsReply = session.send("GUARDCAPS"),
                statusReply = session.send("GUARDSTATUS"),
                stagedBuildId = stagedBuildId,
                incumbentBuildId = incumbentBuildId,
            )
        }

    /** A failed connection is distinct from an authenticated helper that rejects this capability. */
    fun openLogcat(): HelperLogcatOpenResult {
        val (session, identity) = admit(false) ?: return HelperLogcatOpenResult.Failed
        val caps = session.send("LOGCATCAPS")
        if (caps != "LOGCATCAPS 1") {
            session.close()
            return if (caps == "ERR") HelperLogcatOpenResult.Unsupported(identity) else HelperLogcatOpenResult.Failed
        }
        if (session.send("LOGCAT") != "OK") {
            session.close()
            return HelperLogcatOpenResult.Failed
        }
        return HelperLogcatOpenResult.Open(object : HelperLogcatStream {
            override fun readLine(): String? = session.readLogcatLine()
            override fun close() = session.close()
        })
    }

    /**
     * Raw long-format backlog lines from `LOGCATDUMP` (blank lines separate entries). Only a
     * compatible helper at protocol 1.4 or later is asked; an older helper, a refusal or a failed
     * exchange yields no backlog. There is no root fallback.
     */
    fun logcatDump(lines: Int): List<String> {
        if (lines !in 1..LOGCAT_DUMP_MAX_LINES) return emptyList()
        val session = transport.open() ?: return emptyList()
        return session.use {
            val status = probeIdentity(it, newDeadline()).status
            if (status !is HelperIdentityStatus.Compatible ||
                status.identity.protocolMinor < LOGCAT_DUMP_PROTOCOL_MINOR
            ) return emptyList()
            val bytes = it.sendBytes("LOGCATDUMP $lines", LOGCAT_DUMP_MAX_REPLY_BYTES) ?: return emptyList()
            val reader = HelperLogcatLineReader(ByteArrayInputStream(bytes))
            if (runCatching { reader.readLine() }.getOrNull() != "OK") return emptyList()
            buildList {
                // A cap or deadline can cut the final line; the reader refuses that partial tail.
                while (true) add(runCatching { reader.readLine() }.getOrNull() ?: break)
            }
        }
    }

    override fun cpuGovernor(): String? = readGovernors("CURRENT", single = true)?.single()

    override fun cpuAvailableGovernors(): List<String>? = readGovernors("AVAILABLE", single = false)

    private fun readGovernors(selector: String, single: Boolean): List<String>? {
        val session = transport.open() ?: return null
        return session.use {
            // GOVREAD has no legacy/raw path: this identity belongs to the socket carrying the read.
            val version = version(it, newDeadline()) as? HelperBootstrapReply.Line ?: return null
            val identity = parseHelperIdentity(version.value) ?: return null
            if (identity.protocolMajor != SUPPORTED_HELPER_PROTOCOL_MAJOR || identity.protocolMinor < GOVREAD_PROTOCOL_MINOR) return null
            parseGovernorReply(it.sendBytes("GOVREAD $selector", MAX_GOVREAD_REPLY_BYTES), single)
        }
    }

    fun zigbeeState(): HelperZigbeeState? = (zigbeeStateRead() as? HelperZigbeeStateRead.Read)?.state

    override fun zigbeeStateRead(): HelperZigbeeStateRead = when (val read = readVersionedOutcome("ZIGBEESTATE", ZIGBEE_PROTOCOL_MINOR, 512)) {
        VersionedRead.NoHelper -> HelperZigbeeStateRead.Unavailable()
        is VersionedRead.TooOld -> HelperZigbeeStateRead.Unavailable(
            HelperZigbeeStateRead.Reason.HelperTooOld(read.identity.version),
        )
        is VersionedRead.Replied ->
            zigbeeFrame(read.bytes, "ZIGBEESTATE", ZIGBEE_STATE_FIELDS, 512)?.let(::parseZigbeeState)
                ?.let(HelperZigbeeStateRead::Read)
                ?: HelperZigbeeStateRead.Unavailable(
                    // Only an explicit ERR is a refusal; a cut or malformed reply proves nothing about the helper.
                    if (read.bytes.contentEquals(HELPER_ERR_REPLY)) {
                        HelperZigbeeStateRead.Reason.Refused(read.identity.version)
                    } else null,
                )
    }

    override fun zigbeeHealth(): HelperZigbeeHealth? = parseZigbeeHealth(readVersioned("ZIGBEEHEALTH", ZIGBEE_PROTOCOL_MINOR, 9216))

    override fun zigbeeCrashes(): HelperZigbeeCrashes? {
        val line = asciiLine(readVersioned("ZIGBEECRASHES", 23, 64, 2_000L), 64) ?: return null
        val fields = line.split(' ')
        if (fields.size != 4 || fields[0] != "ZIGBEECRASHES") return null
        val (aborts, entries, max) = fields.drop(1).map { value ->
            value.toIntOrNull()?.takeIf { it.toString() == value } ?: return null
        }
        // The helper scans the 100 two-digit text tombstone slots. Either source can be unavailable.
        if (aborts !in -1..100 || !(entries == -1 && max == -1 || entries >= 0 && max > 0)) return null
        return HelperZigbeeCrashes(aborts.takeUnless { it == -1 }, entries.takeUnless { it == -1 }, max.takeUnless { it == -1 })
    }

    override fun zigbeeRole(): String? {
        val bytes = readVersioned("ZIGBEEROLE", ZIGBEE_PROTOCOL_MINOR, 8204) ?: return null
        if (bytes.isEmpty() || bytes.size > 8204 || bytes.last() != 10.toByte() ||
            bytes.dropLast(1).any { (it.toInt() and 255) !in 32..126 }
        ) return null
        val line = String(bytes, 0, bytes.size - 1, StandardCharsets.US_ASCII)
        if (!line.startsWith("ZIGBEEROLE ")) return null
        val raw = zigbeeHex(line.removePrefix("ZIGBEEROLE "), 4096, allowControls = true) ?: return null
        return runCatching {
            (JSONObject(raw.trim()).opt("role") as? String)
                ?.takeIf { it.isNotEmpty() && it.length <= 64 && it.none(Char::isISOControl) }
        }.getOrNull()
    }

    override fun zigbeeSupervision(command: HelperZigbeeSupervisionCommand): HelperZigbeeSupervisionState? =
        when (val read = readVersionedOutcome("ZIGBEESUPERVISE ${command.name}", ZIGBEE_SUPERVISION_PROTOCOL_MINOR, 32, 1_500L)) {
            VersionedRead.NoHelper -> null
            is VersionedRead.TooOld -> HelperZigbeeSupervisionState.UNSUPPORTED
            is VersionedRead.Replied -> read.bytes?.let { bytes ->
                val reply = String(bytes, StandardCharsets.US_ASCII)
                when (reply) {
                    "ERR\n" -> HelperZigbeeSupervisionState.UNSUPPORTED
                    else -> HelperZigbeeSupervisionState.entries.firstOrNull { reply == "ZIGBEESUPERVISE ${it.name}\n" }
                }
            }
        }

    override fun ezspProbe(mode: EzspSerialMode): HelperEzspStatus? = parseEzspStatusReply(
        readVersioned("EZSPPROBE ${mode.wireValue}", EZSP_PROTOCOL_MINOR, MAX_EZSP_REPLY_BYTES, 6_000L),
        verb = "EZSPPROBE",
        expectCounters = false,
    )

    override fun ezspStart(mode: EzspSerialMode): HelperEzspStatus? = parseEzspStatusReply(
        readVersioned("EZSPSTART ${mode.wireValue}", EZSP_PROTOCOL_MINOR, MAX_EZSP_REPLY_BYTES, 8_000L),
        verb = "EZSPSTART",
        expectCounters = false,
    )

    override fun ezspJoin(): HelperEzspJoinReply? {
        val bytes = readVersioned("EZSPJOIN", EZSP_PROTOCOL_MINOR, 64L, 2_000L) ?: return null
        if (bytes.isEmpty() || bytes.size > 64 || bytes.last() != 10.toByte() ||
            bytes.dropLast(1).any { (it.toInt() and 255) !in 32..126 }
        ) return null
        val line = String(bytes, 0, bytes.size - 1, StandardCharsets.US_ASCII)
        val tokens = line.split(' ')
        if (tokens.size != 3 || tokens[0] != "EZSPJOIN" ||
            !tokens[1].startsWith("state=") || !tokens[2].startsWith("seq=")
        ) return null
        val state = tokens[1].removePrefix("state=")
        val seq = zigbeeNumber(tokens[2].removePrefix("seq=")) ?: return null
        return when {
            state == "searching" && seq > 0L -> HelperEzspJoinReply(state, seq)
            state == "stopped" && seq == 0L -> HelperEzspJoinReply(state, seq)
            else -> null
        }
    }

    override fun ezspStop(): Boolean {
        val bytes = readVersioned("EZSPSTOP", EZSP_STOP_PROTOCOL_MINOR, 32L, 3_000L) ?: return false
        return bytes.contentEquals("OK\n".toByteArray(StandardCharsets.US_ASCII))
    }

    override fun ezspStatusRead(): HelperEzspStatusRead = when (
        val read = readVersionedOutcome("EZSPSTATUS", EZSP_PROTOCOL_MINOR, MAX_EZSP_REPLY_BYTES, 2_000L)
    ) {
        VersionedRead.NoHelper -> HelperEzspStatusRead.Unavailable()
        is VersionedRead.TooOld -> HelperEzspStatusRead.Unavailable(
            HelperZigbeeStateRead.Reason.HelperTooOld(read.identity.version),
        )
        is VersionedRead.Replied ->
            parseEzspStatusReply(read.bytes, verb = "EZSPSTATUS", expectCounters = true)
                ?.let(HelperEzspStatusRead::Read)
                ?: HelperEzspStatusRead.Unavailable(
                    if (read.bytes.contentEquals(HELPER_ERR_REPLY)) {
                        HelperZigbeeStateRead.Reason.Refused(read.identity.version)
                    } else null,
                )
    }

    override fun wifiStatus(): HelperWifiStatus? {
        val bytes = readVersioned("WIFISTATUS", 9, 80) ?: return null
        if (bytes.isEmpty() || bytes.size > 80 || bytes.last() != 10.toByte() ||
            bytes.dropLast(1).any { (it.toInt() and 255) !in 32..126 }
        ) return null
        val line = String(bytes, 0, bytes.size - 1, StandardCharsets.US_ASCII)
        val match = Regex("SSID=([0-9a-f]+|-) RSSI=(0|-[1-9][0-9]{0,2}|-)").matchEntire(line) ?: return null
        val ssid = match.groupValues[1].let { if (it == "-") null else zigbeeHex(it, 32)?.takeIf(String::isNotEmpty) ?: return null }
        val rssi = match.groupValues[2].let { if (it == "-") null else it.toIntOrNull()?.takeIf { value -> value in -126..0 } ?: return null }
        return HelperWifiStatus(ssid, rssi)
    }

    override fun adbState(): HelperAdbState? {
        val bytes = readVersioned("ADBSTATE", 10, 17) ?: return null
        if (bytes.size != 17) return null
        val match = Regex("PROPS=([01?]) LISTEN=([01?])\\n").matchEntire(String(bytes, StandardCharsets.US_ASCII)) ?: return null
        fun state(value: String): Boolean? = when (value) { "1" -> true; "0" -> false; else -> null }
        return HelperAdbState(state(match.groupValues[1]), state(match.groupValues[2]))
    }

    override fun cdpState(): HelperCdpState? {
        val bytes = readVersioned("CDPSTATE", 13, 17, 5_000L) ?: return null
        return when (String(bytes, StandardCharsets.US_ASCII)) {
            "CDPSTATE PRESENT\n" -> HelperCdpState.PRESENT
            "CDPSTATE ABSENT\n" -> HelperCdpState.ABSENT
            "CDPSTATE UNKNOWN\n" -> HelperCdpState.UNKNOWN
            else -> null
        }
    }

    /** Admission belongs to the actual carrying socket; there is no legacy or reconnect fallback. */
    private fun openAdbRecoverySession(): HelperCommandSession? {
        val deadline = newDeadline()
        val session = transport.open(deadline) ?: return null
        try {
            val version = version(session, deadline) as? HelperBootstrapReply.Line
            val identity = version?.let { parseHelperIdentity(it.value) }
            if (deadline.remainingMs() > 0L && identity?.protocolMajor == SUPPORTED_HELPER_PROTOCOL_MAJOR && identity.protocolMinor >= 16) {
                val build = session.bootstrap("BUILDID", deadline) as? HelperBootstrapReply.Line
                if (deadline.remainingMs() > 0L && helperBuildIdentitySupported(build?.value, expectedBuildId)) return session
            }
        } catch (_: Exception) { /* An unadmitted socket never receives an operation. */ }
        session.close()
        return null
    }

    override fun supportsAdbRecovery(): Boolean = runCatching {
        openAdbRecoverySession()?.use { true } ?: false
    }.getOrDefault(false)

    override fun adbRecoveryExchange(header: String, payload: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): ByteArray? {
        val session = openAdbRecoverySession() ?: throw HelperRecoveryUnavailable()
        // Exceptions after submission remain indeterminate to the caller: never retry or reopen.
        return session.use { it.adbRecoveryExchange(header, payload, timeoutMs, submit) }
    }

    /**
     * Read-only recovery STATUS probe for an incumbent protocol 1.16+ helper with any valid 64-hex
     * BUILDID. Mutations remain gated by [openAdbRecoverySession] on [expectedBuildId].
     */
    override fun incumbentAdbLeaseManaged(): Boolean? = runCatching {
        val deadline = newDeadline()
        val session = transport.open(deadline) ?: return null
        session.use {
            val version = version(it, deadline) as? HelperBootstrapReply.Line ?: return null
            val identity = parseHelperIdentity(version.value) ?: return null
            if (deadline.remainingMs() == 0L || identity.protocolMajor != SUPPORTED_HELPER_PROTOCOL_MAJOR ||
                identity.protocolMinor < 16
            ) return null
            val build = it.bootstrap("BUILDID", deadline) as? HelperBootstrapReply.Line ?: return null
            val buildId = parseHelperBuildId(build.value) ?: return null
            if (deadline.remainingMs() == 0L) return null
            val reply = it.adbRecoveryExchange("STATUS", byteArrayOf(), 5_000) { submit -> submit(); true } ?: return null
            parseIncumbentAdbLeaseManaged(reply, buildId)
        }
    }.getOrNull()

    private fun parseIncumbentAdbLeaseManaged(reply: ByteArray, buildId: String): Boolean? {
        val line = asciiLine(reply, 160) ?: return null
        val fields = line.split(' ')
        if (fields.size != 6 || fields[0] != "READY" || fields[1] != "1" || fields[2] != buildId ||
            fields[3] !in listOf("0", "1") || fields[4] !in listOf("0", "1") || fields[5] !in listOf("0", "1")
        ) return null
        return fields[3] == "1" && fields[4] == "0"
    }

    override fun supportsAdbRecoveryEnsure(): Boolean = adbRecoveryEnsure(submit = false)

    override fun ensureAdbRecovery(): Boolean = adbRecoveryEnsure(submit = true)

    /** No generic/raw admission: the action must carry its own version and exact bundled identity. */
    private fun adbRecoveryEnsure(submit: Boolean): Boolean = runCatching {
        val deadline = MonotonicDeadline(if (submit) 30_000L else bootstrapTimeoutMs, nowNs)
        val session = transport.open(deadline) ?: return false
        session.use {
            // VERSION and BUILDID together share the shorter admission allowance.
            val admission = deadline.cappedTo(bootstrapTimeoutMs)
            if (admission.remainingMs() == 0L) return false
            val version = version(it, admission) as? HelperBootstrapReply.Line ?: return false
            val identity = parseHelperIdentity(version.value) ?: return false
            if (identity.protocolMajor != SUPPORTED_HELPER_PROTOCOL_MAJOR || identity.protocolMinor < 15) return false
            if (admission.remainingMs() == 0L) return false
            val build = it.bootstrap("BUILDID", admission) as? HelperBootstrapReply.Line ?: return false
            if (!helperBuildIdentitySupported(build.value, BuildConfig.HELPER_BUILD_ID) || admission.remainingMs() == 0L) return false
            if (!submit) true else {
                val reply = it.sendBytes("ADBRECOVERYENSURE", 32, deadline)
                deadline.remainingMs() > 0L && reply?.contentEquals("ADBRECOVERYENSURE READY\n".toByteArray(StandardCharsets.US_ASCII)) == true
            }
        }
    }.getOrDefault(false)

    override fun gfxInfo(): HelperGfxInfo? {
        val bytes = readVersioned("GFXINFO SELF", 14, 128, 5_000L) ?: return null
        if (bytes.size > 128) return null
        val decimal = "(0|[1-9][0-9]{0,19})"
        val match = Regex("GFXINFO SINCE=$decimal TOTAL=$decimal JANKY=$decimal\\n")
            .matchEntire(String(bytes, StandardCharsets.US_ASCII)) ?: return null
        val since = match.groupValues[1]
        // Keep the unsigned epoch as a token: only equality, never signed arithmetic, is needed.
        if (since.length == 20 && since > "18446744073709551615") return null
        val total = match.groupValues[2].toLongOrNull()?.takeIf { it <= 4_294_967_295L } ?: return null
        val janky = match.groupValues[3].toLongOrNull()?.takeIf { it <= total } ?: return null
        return HelperGfxInfo(since, total, janky)
    }

    override fun relayCount(relayClass: HelperRelayClass): Int? {
        val line = relayLine(readVersioned("RELAYREAD ${relayClass.name} COUNT", 11, 64, 5_000L)) ?: return null
        val match = Regex("RELAYREAD ${relayClass.name} COUNT=(0|[1-9][0-9]?|\\?)").matchEntire(line) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it in 0..16 }
    }

    override fun relayRead(relayClass: HelperRelayClass, relay: Int): Boolean? {
        if (relay !in 1..16) return null
        val line = relayLine(readVersioned("RELAYREAD ${relayClass.name} $relay", 11, 64, 5_000L)) ?: return null
        val match = Regex("RELAYREAD ${relayClass.name} RELAY=$relay VALUE=([01?])").matchEntire(line) ?: return null
        return relayFlag(match.groupValues[1])
    }

    override fun gpioRead(pin: Int, timeoutMs: Long): HelperGpioState? {
        if (pin !in 0..65535 || timeoutMs <= 0L) return null
        val line = relayLine(readVersioned("GPIOREAD $pin", 12, 64, timeoutMs.coerceAtMost(1_500L))) ?: return null
        val match = Regex("GPIOREAD $pin VALUE=([01?]) PREPARED=([01?])").matchEntire(line) ?: return null
        return HelperGpioState(relayFlag(match.groupValues[1]), relayFlag(match.groupValues[2]))
    }

    override fun emmcStat(): String? {
        val line = asciiLine(readVersioned("EMMCSTAT", 22, 384, 2_000L), 384) ?: return null
        return line.takeIf { it.startsWith("EMMCSTAT ") }
    }

    private fun relayLine(bytes: ByteArray?): String? = asciiLine(bytes, 64)

    private fun asciiLine(bytes: ByteArray?, maxBytes: Int): String? {
        if (bytes == null || bytes.isEmpty() || bytes.size > maxBytes || bytes.last() != 10.toByte() ||
            bytes.dropLast(1).any { (it.toInt() and 255) !in 32..126 }
        ) return null
        return String(bytes, 0, bytes.size - 1, StandardCharsets.US_ASCII)
    }

    private fun relayFlag(value: String): Boolean? = when (value) { "1" -> true; "0" -> false; else -> null }

    private fun readVersioned(command: String, minimumMinor: Int, maxBytes: Long, timeoutMs: Long? = null): ByteArray? =
        (readVersionedOutcome(command, minimumMinor, maxBytes, timeoutMs) as? VersionedRead.Replied)?.bytes

    private sealed interface VersionedRead {
        data object NoHelper : VersionedRead
        class TooOld(val identity: HelperIdentity) : VersionedRead
        class Replied(val identity: HelperIdentity, val bytes: ByteArray?) : VersionedRead
    }

    private fun readVersionedOutcome(command: String, minimumMinor: Int, maxBytes: Long, timeoutMs: Long? = null): VersionedRead {
        val deadline = timeoutMs?.let { MonotonicDeadline(it, nowNs) }
        val session = (if (deadline == null) transport.open() else transport.open(deadline)) ?: return VersionedRead.NoHelper
        return session.use {
            val bootstrapDeadline = deadline?.cappedTo(bootstrapTimeoutMs) ?: newDeadline()
            if (bootstrapDeadline.remainingMs() == 0L) return VersionedRead.NoHelper
            val version = version(it, bootstrapDeadline) as? HelperBootstrapReply.Line ?: return VersionedRead.NoHelper
            val identity = parseHelperIdentity(version.value) ?: return VersionedRead.NoHelper
            if (identity.protocolMajor != SUPPORTED_HELPER_PROTOCOL_MAJOR) return VersionedRead.NoHelper
            if (identity.protocolMinor < minimumMinor) return VersionedRead.TooOld(identity)
            VersionedRead.Replied(
                identity,
                if (deadline == null) it.sendBytes(command, maxBytes) else {
                    it.sendBytes(command, maxBytes, deadline)?.takeIf { deadline.remainingMs() > 0L }
                },
            )
        }
    }

    override fun available(): Boolean = execute(null) { it.send("PING") } == "OK"

    override fun send(cmd: String): String? = execute(null) { it.send(cmd) }

    override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult =
        execute(DaemonLongResult.NotSubmitted) { it.sendLong(cmd, timeoutMs) }

    override fun sendLong(cmd: String, timeoutMs: Long, beforeSubmit: () -> Boolean): DaemonLongResult =
        execute(DaemonLongResult.NotSubmitted) {
            if (beforeSubmit()) it.sendLong(cmd, timeoutMs) else DaemonLongResult.NotSubmitted
        }

    override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult =
        execute(DaemonStreamResult.NotSubmitted) { it.sendFile(cmd, source, timeoutMs) }

    override fun sendFile(cmd: String, source: File, timeoutMs: Long, beforeSubmit: () -> Boolean): DaemonStreamResult =
        execute(DaemonStreamResult.NotSubmitted) {
            if (beforeSubmit()) it.sendFile(cmd, source, timeoutMs) else DaemonStreamResult.NotSubmitted
        }

    override fun sendBytes(cmd: String): ByteArray? =
        execute(null) { it.sendBytes(cmd, Long.MAX_VALUE - 1L) }

    override fun sendBytesBounded(cmd: String, maxBytes: Long): ByteArray? =
        execute(null) { it.sendBytes(cmd, maxBytes) }

    fun backupCompanion(
        packageName: String,
        cacheDir: File,
        timeoutMs: Long,
        hold: Boolean = false,
    ): CompanionHelperProtocol.BackupResult = execute(
        CompanionHelperProtocol.BackupResult.NotSubmitted,
        requireCompanionCapability = true,
    ) { it.backupCompanion(packageName, cacheDir, timeoutMs, hold) }

    fun restoreCompanion(
        packageName: String,
        files: Map<String, File>,
        timeoutMs: Long,
        expected: CompanionHelperProtocol.LiveDigest? = null,
    ): CompanionHelperProtocol.RestoreResult = execute(
        CompanionHelperProtocol.RestoreResult.NOT_SUBMITTED,
        requireCompanionCapability = true,
    ) { it.restoreCompanion(packageName, files, timeoutMs, expected) }

    private fun newDeadline(): MonotonicDeadline =
        MonotonicDeadline(bootstrapTimeoutMs, nowNs)

    /** Every `VERSION` read goes through here, so [identities] sees a replaced helper on whichever session meets it. */
    private fun version(session: HelperCommandSession, deadline: MonotonicDeadline): HelperBootstrapReply =
        session.bootstrap("VERSION", deadline).also { if (it is HelperBootstrapReply.Line) identities.observed(it.value) }

    private fun probeIdentity(
        session: HelperCommandSession,
        deadline: MonotonicDeadline,
    ): HelperIdentityProbe = when (val version = version(session, deadline)) {
        HelperBootstrapReply.Missing -> HelperIdentityProbe(HelperIdentityStatus.Missing, rawFallbackAllowed = true)
        HelperBootstrapReply.Malformed -> HelperIdentityProbe(
            HelperIdentityStatus.Incompatible(null, HelperIdentityIssue.MALFORMED_IDENTITY),
        )
        is HelperBootstrapReply.Line -> {
            val status = if (version.value == "ERR") {
                if (session.bootstrap("PING", deadline) == HelperBootstrapReply.Line("OK")) {
                    HelperIdentityStatus.ReachableUnverified
                } else {
                    HelperIdentityStatus.Missing
                }
            } else {
                classifyHelperIdentity(version.value)
            }
            HelperIdentityProbe(status, reply = version.value)
        }
    }

    private fun openAdmittedSession(requireCompanionCapability: Boolean): HelperCommandSession? =
        admit(requireCompanionCapability)?.first

    /** An admitted session and the `VERSION` reply it carried; null reply after the raw fallback. */
    private fun admit(requireCompanionCapability: Boolean): Pair<HelperCommandSession, String?>? {
        var session = transport.open() ?: return null
        var deadline = newDeadline()
        val identity = probeIdentity(session, deadline)
        when (identity.status) {
            is HelperIdentityStatus.Incompatible -> {
                session.close()
                return null
            }
            HelperIdentityStatus.Missing -> {
                if (!identity.rawFallbackAllowed) {
                    session.close()
                    return null
                }
                // A VERSION-unaware helper may close or ignore the bootstrap connection. Preserve the
                // historical command attempt on one fresh connection. An explicit VERSION reply,
                // including ERR followed by any non-OK PING outcome, is never eligible for this fallback.
                session.close()
                session = transport.open() ?: return null
                deadline = newDeadline()
                return admitted(session, deadline, requireCompanionCapability, null)
            }
            is HelperIdentityStatus.Compatible,
            HelperIdentityStatus.ReachableUnverified -> Unit
        }
        return admitted(session, deadline, requireCompanionCapability, identity.reply)
    }

    private fun admitted(
        session: HelperCommandSession,
        deadline: MonotonicDeadline,
        requireCompanionCapability: Boolean,
        reply: String?,
    ): Pair<HelperCommandSession, String?>? {
        if (requireCompanionCapability &&
            session.bootstrap("COMPANIONCAPS", deadline) != HelperBootstrapReply.Line(COMPANION_CAPABILITY_VERSION)
        ) {
            session.close()
            return null
        }
        return session to reply
    }

    private inline fun <T> execute(
        blocked: T,
        requireCompanionCapability: Boolean = false,
        operation: (HelperCommandSession) -> T,
    ): T {
        val session = openAdmittedSession(requireCompanionCapability) ?: return blocked
        return session.use(operation)
    }
}

/**
 * Client for the root helper daemon (`helper/hapaneld-helper`) over an **abstract-namespace UNIX
 * socket** (`@hapaneld-helper`). The app (`untrusted_app`) cannot write the root-only sysfs nodes the
 * daemon owns (LED + backlight power), so it asks the daemon. The daemon authenticates us by uid
 * (`SO_PEERCRED`) and rejects any other app — which is why this is a UNIX socket, not the old
 * unauthenticated `127.0.0.1:8889` TCP. Used by the sysfs LED + screen controllers (and others).
 * Calls are blocking socket I/O with verb-appropriate bounds — invoke off the main thread.
 */
object HelperClient : Daemon by admittedHelperClient {

    /** Opens a closeable raw system log stream on the authenticated helper socket. */
    internal fun openLogcat(): HelperLogcatOpenResult = admittedHelperClient.openLogcat()

    /** Bounded system-log backlog for a viewer opening; empty from a helper older than protocol 1.4. */
    internal fun logcatDump(lines: Int): List<String> = admittedHelperClient.logcatDump(lines)

    /**
     * Read-only bootstrap probe for provisioning and diagnostics. Ordinary operations repeat this
     * probe on their own connection; a deployed pre-VERSION helper remains reachable but unverified.
     */
    fun identityStatus(): HelperIdentityStatus = admittedHelperClient.identityStatus()

    /** Exact Companion-data protocol admission; a generic PING is not sufficient for older helpers. */
    internal fun supportsCompanionData(): Boolean = companionCapabilitySupported(send("COMPANIONCAPS"))

    /** Exact source identity of the helper carried by this APK. */
    internal fun matchesBundledHelper(): Boolean = helperBuildIdentitySupported(send("BUILDID"), BuildConfig.HELPER_BUILD_ID)

    internal fun installedBuildId(): String? = parseHelperBuildId(send("BUILDID"))

    internal fun replacementProbe(stagedBuildId: String, incumbentBuildId: String): HelperReplacementProbe =
        admittedHelperClient.replacementProbe(stagedBuildId, incumbentBuildId)

    /** Non-blocking transaction state used to retain app-side launch suppression after a client timeout. */
    internal fun companionOperationStatus(): CompanionOperationStatus =
        parseCompanionOperationStatus(send("COMPANIONSTATUS"))

    /** Descriptor-confined raw Companion capture. The helper owns stop/open/relaunch as one operation;
     *  [hold] leaves a successfully captured Companion stopped for the caller's restore. */
    internal fun backupCompanion(
        packageName: String,
        cacheDir: File,
        hold: Boolean = false,
        timeoutMs: Long = COMPANION_OPERATION_TIMEOUT_MS,
    ): CompanionHelperProtocol.BackupResult =
        admittedHelperClient.backupCompanion(packageName, cacheDir, timeoutMs, hold)

    /** Atomic descriptor-confined Companion restore. No shell or pathname fallback is permitted. With
     *  [expected], the helper commits only while the live database and WAL are still those bytes. */
    internal fun restoreCompanion(
        packageName: String,
        files: Map<String, File>,
        expected: CompanionHelperProtocol.LiveDigest? = null,
        timeoutMs: Long = COMPANION_OPERATION_TIMEOUT_MS,
    ): CompanionHelperProtocol.RestoreResult =
        admittedHelperClient.restoreCompanion(packageName, files, timeoutMs, expected)

    private const val COMPANION_OPERATION_TIMEOUT_MS = 120_000L
}

private const val SOCK = "hapaneld-helper" // matches helper/src/main.c

private val admittedHelperClient = IdentityAdmittingHelperClient(
    LocalSocketHelperTransport(
        connect = { deadline -> openRootAbstractSocket(SOCK, deadline) },
        tag = "ha-paneld/helper",
    ),
)

/** Logs "daemon not reachable" on a reachability change only: the first failure, then again after a success. */
internal class HelperReachabilityLog(
    private val tag: String,
    private val sink: (String, String) -> Unit = { t, m -> Log.d(t, m) },
) {
    private var unreachable = false

    @Synchronized fun failed(message: String?) {
        if (unreachable) return
        unreachable = true
        sink(tag, "daemon not reachable ($message)")
    }

    @Synchronized fun succeeded() { unreachable = false }
}

internal class LocalSocketHelperTransport(
    private val connect: (MonotonicDeadline?) -> LocalSocket,
    private val tag: String,
    private val reachability: HelperReachabilityLog = HelperReachabilityLog(tag),
) : HelperCommandTransport {
    override fun open(): HelperCommandSession? = openSocket(null)
    override fun open(deadline: MonotonicDeadline): HelperCommandSession? = openSocket(deadline)

    private fun openSocket(deadline: MonotonicDeadline?): HelperCommandSession? = try {
        LocalSocketHelperSession(connect(deadline), tag, reachability).also { reachability.succeeded() }
    } catch (e: Exception) {
        reachability.failed(e.message)
        null
    }
}

private class LocalSocketHelperSession(
    private val socket: LocalSocket,
    private val tag: String,
    private val reachability: HelperReachabilityLog,
) : HelperCommandSession {
    private val input = socket.inputStream
    private val output = socket.outputStream
    // Only logcat streams read through the descriptor; a command session never touches it.
    private val logcatReader by lazy {
        HelperLogcatLineReader(BufferedInputStream(HelperLogcatSocketInputStream(socket.fileDescriptor), 4096))
    }

    override fun bootstrap(command: String, deadline: MonotonicDeadline): HelperBootstrapReply =
        exchangeHelperBootstrap(command, input, output, { socket.soTimeout = it }, deadline)

    override fun send(cmd: String): String? = try {
        socket.soTimeout = SHORT_TIMEOUT_MS
        HelperSocketProtocol.sendLine(cmd, input, output).also { reachability.succeeded() }
    } catch (e: Exception) {
        reachability.failed(e.message)
        null
    }

    override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult {
        var submissionBegan = false
        return try {
            socket.soTimeout = timeoutMs.asSocketTimeout()
            submissionBegan = true
            HelperSocketProtocol.sendLine(cmd, input, output)
                ?.let(DaemonLongResult::Reply)
                ?: DaemonLongResult.Indeterminate
        } catch (e: Exception) {
            Log.d(tag, "daemon long call ${if (submissionBegan) "indeterminate" else "not submitted"} (${e.message})")
            if (submissionBegan) DaemonLongResult.Indeterminate else DaemonLongResult.NotSubmitted
        }
    }

    override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult {
        val deadline = StreamDeadline(timeoutMs) { runCatching { socket.close() } }
        return try {
            var submissionBegan = false
            try {
                socket.soTimeout = timeoutMs.asSocketTimeout()
                submissionBegan = true
                HelperSocketProtocol.sendFile(
                    command = cmd,
                    openSource = source::inputStream,
                    expectedBytes = source.length(),
                    input = input,
                    output = output,
                    shutdownOutput = socket::shutdownOutput,
                )
            } catch (e: Exception) {
                Log.d(tag, "daemon stream ${if (submissionBegan) "indeterminate" else "not submitted"} (${e.message})")
                if (submissionBegan) DaemonStreamResult.Indeterminate else DaemonStreamResult.NotSubmitted
            }
        } finally {
            deadline.close()
        }
    }

    override fun sendBytes(cmd: String, maxBytes: Long): ByteArray? = try {
        socket.soTimeout = BYTE_TIMEOUT_MS
        HelperSocketProtocol.sendBytes(
            cmd,
            input,
            output,
            socket::shutdownOutput,
            maxBytes,
        )
    } catch (e: Exception) {
        Log.d(tag, "daemon bytes failed (${e.message})")
        null
    }

    override fun sendBytes(cmd: String, maxBytes: Long, deadline: MonotonicDeadline): ByteArray? = try {
        HelperSocketProtocol.sendBytes(cmd, input, output, socket::shutdownOutput, maxBytes) {
            val remaining = deadline.remainingMs()
            if (remaining == 0L) throw SocketTimeoutException("helper reply deadline expired")
            socket.soTimeout = remaining.asSocketTimeout()
        }
    } catch (e: Exception) {
        Log.d(tag, "daemon timed bytes failed (${e.message})")
        null
    }

    override fun adbRecoveryExchange(header: String, payload: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): ByteArray? =
        HelperSocketProtocol.adbRecoveryExchange(header, payload, input, timeoutMs, submit,
            write = { bytes -> writeRecoveryRequest(bytes) },
            beforeRead = { remaining -> socket.soTimeout = remaining.toInt() },
        )

    /** Poll each bounded chunk under one deadline, even when the root peer stops reading. */
    private fun writeRecoveryRequest(bytes: ByteArray) {
        val deadline = MonotonicDeadline(2_000)
        val chunk = (socket.sendBufferSize / 8).coerceIn(1, 1_024)
        var sent = 0
        while (sent < bytes.size) {
            val remaining = deadline.remainingMs()
            check(remaining > 0) { "local adb submission timed out" }
            val ready = android.system.StructPollfd().apply { fd = socket.fileDescriptor; events = OsConstants.POLLOUT.toShort() }
            try {
                if (Os.poll(arrayOf(ready), remaining.toInt()) <= 0) continue
            } catch (failure: ErrnoException) {
                if (failure.errno == OsConstants.EINTR) continue
                throw failure
            }
            val count = minOf(chunk, bytes.size - sent)
            output.write(bytes, sent, count)
            sent += count
        }
    }

    override fun readLogcatLine(): String? {
        socket.soTimeout = LOGCAT_READ_TIMEOUT_MS
        return logcatReader.readLine()
    }

    override fun backupCompanion(
        packageName: String,
        cacheDir: File,
        timeoutMs: Long,
        hold: Boolean,
    ): CompanionHelperProtocol.BackupResult {
        val deadline = StreamDeadline(timeoutMs) { runCatching { socket.close() } }
        return try {
            socket.soTimeout = timeoutMs.asSocketTimeout()
            CompanionHelperProtocol.backup(packageName, cacheDir, input, output, hold)
        } catch (e: Exception) {
            Log.w(tag, "Companion backup exchange failed", e)
            CompanionHelperProtocol.BackupResult.Indeterminate
        } finally {
            deadline.close()
        }
    }

    override fun restoreCompanion(
        packageName: String,
        files: Map<String, File>,
        timeoutMs: Long,
        expected: CompanionHelperProtocol.LiveDigest?,
    ): CompanionHelperProtocol.RestoreResult {
        val deadline = StreamDeadline(timeoutMs) { runCatching { socket.close() } }
        return try {
            socket.soTimeout = timeoutMs.asSocketTimeout()
            CompanionHelperProtocol.restore(
                packageName,
                files,
                input,
                output,
                socket::shutdownOutput,
                expected,
            )
        } catch (e: Exception) {
            Log.w(tag, "Companion restore exchange failed", e)
            CompanionHelperProtocol.RestoreResult.INDETERMINATE
        } finally {
            deadline.close()
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }

    private fun Long.asSocketTimeout(): Int = coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    private companion object {
        const val SHORT_TIMEOUT_MS = 500
        const val BYTE_TIMEOUT_MS = 5_000
    }
}

private const val COMPANION_CAPABILITY_VERSION = "COMPANIONCAPS 1 BACKUP RESTORE STATUS JOURNAL"
private const val MAX_LOGCAT_LINE_BYTES = 8192
private const val LOGCAT_READ_TIMEOUT_MS = 1_000
private const val LOGCAT_DUMP_PROTOCOL_MINOR = 4
private const val LOGCAT_DUMP_MAX_LINES = 1_000
private const val LOGCAT_DUMP_MAX_REPLY_BYTES = 3L + 256L * 1024L // "OK\n" + the helper's byte cap

/** Keeps a partial source line across read timeouts so cancellation cannot split an entry. */
internal class HelperLogcatLineReader(private val input: InputStream) {
    private val bytes = ByteArray(MAX_LOGCAT_LINE_BYTES)
    private var used = 0

    fun readLine(): String? {
        while (true) {
            val next = try {
                input.read()
            } catch (failure: ErrnoException) {
                // LocalSocket's JNI reader reports an idle SO_RCVTIMEO as a plain IOException
                // with strerror text. Use Os.read for this stream so the idle errno stays typed.
                // Keep `used` intact: a timeout can arrive in the middle of a UTF-8 source line.
                // Linux uses the same errno for EWOULDBLOCK; Android exposes EAGAIN publicly.
                if (failure.errno == OsConstants.EAGAIN) {
                    throw SocketTimeoutException("helper logcat idle read").apply { initCause(failure) }
                }
                throw IOException("helper logcat read failed", failure)
            }
            if (next < 0) {
                if (used != 0) throw IOException("partial helper logcat line")
                return null
            }
            if (next == '\n'.code) {
                val line = String(bytes, 0, used, StandardCharsets.UTF_8)
                used = 0
                return line
            }
            if (used == bytes.size) throw IOException("helper logcat line exceeds bound")
            bytes[used++] = next.toByte()
        }
    }
}

/** Log streams carry no ancillary file descriptors; read with typed errno instead of JNI strerror. */
private class HelperLogcatSocketInputStream(private val descriptor: FileDescriptor) : InputStream() {
    private val single = ByteArray(1)

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = Os.read(descriptor, bytes, offset, length)
        return if (count == 0) -1 else count
    }
}

internal fun companionCapabilitySupported(reply: String?): Boolean = reply == COMPANION_CAPABILITY_VERSION

internal fun helperBuildIdentitySupported(reply: String?, expectedBuildId: String): Boolean =
    expectedBuildId.matches(Regex("[0-9a-f]{64}")) && reply == "BUILDID $expectedBuildId"

internal fun parseCompanionOperationStatus(reply: String?): CompanionOperationStatus = when (reply) {
    "IDLE" -> CompanionOperationStatus.IDLE
    "BUSY" -> CompanionOperationStatus.BUSY
    "ERR" -> CompanionOperationStatus.UNSUPPORTED
    else -> CompanionOperationStatus.UNAVAILABLE
}

internal enum class CompanionOperationStatus {
    IDLE,
    BUSY,
    UNSUPPORTED,
    UNAVAILABLE,
}
