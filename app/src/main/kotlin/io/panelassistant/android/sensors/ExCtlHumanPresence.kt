package io.panelassistant.android.sensors

import android.os.SystemClock
import io.panelassistant.android.device.profile.ProfileProximityCalibration
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Active-low digital human motion/presence reader for `/sys/ex_ctl/human` (Sunworld P76S01 family,
 * confirmed on 55P and YC-SM08P).
 *
 * Raw kernel reads emit `"0\n\u0000"` (motion detected) or `"1\n\u0000"` (clear) with a trailing
 * NUL byte (`0x00`) that ordinary whitespace trimming leaves behind. Both NUL bytes and ASCII
 * whitespace are stripped from the ends before matching `"0"` or `"1"`.
 */
internal class ExCtlHumanPresenceReader(
    private val valueFile: File = File(DEFAULT_PATH),
) {
    /** Metadata-only presence check so SensorReporter construction never blocks on sysfs I/O. */
    fun isPresent(): Boolean = try {
        valueFile.isFile && valueFile.canRead()
    } catch (_: Exception) {
        false
    }

    /** Returns `0f` when motion is detected (active-low `"0"`) and `1f` when clear (`"1"`). */
    fun read(): Float = valueFile.inputStream().use(::parse)

    companion object {
        const val DEFAULT_PATH = "/sys/ex_ctl/human"
        const val SOURCE_IDENTITY = "sysfs-ex-ctl-human-v1"
        private const val MAX_BYTES = 16

        /** Source-owned binary calibration for active-low `/sys/ex_ctl/human` (0 = near, 1 = clear). */
        val CALIBRATION = ProfileProximityCalibration(
            revision = 1,
            mode = "binary",
            clearRaw = 1f,
            nearRaw = 0f,
            verification = "Active-low /sys/ex_ctl/human digital presence (0 = motion detected, 1 = clear).",
            formatVersion = 2,
        )

        /**
         * Parses a raw `/sys/ex_ctl/human` payload into presence state (`true` = motion detected
         * for active-low `"0"`, `false` = clear for `"1"`), stripping leading/trailing NUL (`0x00`)
         * bytes and ASCII whitespace while rejecting embedded NULs or unexpected payloads.
         */
        fun parsePresent(input: InputStream): Boolean {
            val raw = readBounded(input, MAX_BYTES)
            val trimmed = raw.trim { it == '\u0000' || it == ' ' || it == '\t' || it == '\n' || it == '\r' }
            return when (trimmed) {
                "0" -> true
                "1" -> false
                else -> throw IllegalArgumentException("Malformed /sys/ex_ctl/human value")
            }
        }

        /** Maps active-low `"0"` (present/near) to `0f` and `"1"` (clear/far) to `1f`. */
        fun parse(input: InputStream): Float = if (parsePresent(input)) 0f else 1f

        private fun readBounded(input: InputStream, limit: Int): String {
            val bytes = ByteArray(limit + 1)
            var count = 0
            while (count < bytes.size) {
                val read = input.read(bytes, count, bytes.size - count)
                if (read < 0) break
                check(read > 0) { "Empty read" }
                count += read
            }
            require(count <= limit) { "Oversized sysfs value" }
            return String(bytes, 0, count, Charsets.US_ASCII)
        }
    }
}

/**
 * Handler-side liveness lease for `/sys/ex_ctl/human`. Expires readiness independently of sensor
 * I/O if a read stalls or faults, bounding availability to [leaseMs] rather than waiting on I/O.
 */
internal class ExCtlHumanPresenceLease(private val leaseMs: Long = DEFAULT_LEASE_MS) {
    private var lastFreshAt: Long? = null
    private var available = false
    private var closed = false

    @Synchronized
    fun markFresh(now: Long): Boolean {
        if (closed || now < 0L) return false
        lastFreshAt = now
        available = true
        return true
    }

    @Synchronized
    fun markUnavailable(): Boolean {
        if (closed) return false
        val wasAvailable = available
        lastFreshAt = null
        available = false
        return wasAvailable
    }

    @Synchronized
    fun expire(now: Long): Boolean {
        if (closed || !available) return false
        if (lastFreshAt?.let { now < it || now - it >= leaseMs } != false) {
            lastFreshAt = null
            available = false
            return true
        }
        return false
    }

    @Synchronized
    fun close() {
        closed = true
        lastFreshAt = null
        available = false
    }

    companion object {
        const val DEFAULT_LEASE_MS = 2_000L
    }
}

/** Includes filesystem time and handler delay; a late completion after a stall is never fresh. */
internal fun exCtlReadWithinDeadline(raw: Float?, startedAt: Long, deliveredAt: Long): Float? =
    raw.takeIf { startedAt >= 0L && deliveredAt >= startedAt && deliveredAt - startedAt <= 500L }

/** Polls `/sys/ex_ctl/human` off the sensor handler thread and delivers samples, heartbeats, and faults. */
internal class ExCtlHumanPresenceClient(
    private val reader: ExCtlHumanPresenceReader,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val onValue: (Float) -> Unit,
    private val onUnavailable: () -> Unit = {},
    private val onReadCompleted: (raw: Float, deliverValue: Boolean, startedAt: Long) -> Unit = { raw, deliver, _ ->
        if (deliver) onValue(raw)
    },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val executorFactory: () -> ScheduledExecutorService = {
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "ha-paneld-ex-ctl-human").apply { isDaemon = true }
        }
    },
) {
    @Volatile private var stopped = false
    private var executor: ScheduledExecutorService? = null
    private var lastDelivered: Float? = null

    @Synchronized
    fun start() {
        if (executor != null) return
        stopped = false
        val exec = executorFactory()
        executor = exec
        exec.scheduleWithFixedDelay({ pollOnce(forceDeliver = false) }, 0L, pollIntervalMs, TimeUnit.MILLISECONDS)
    }

    /** Triggers an immediate off-handler read that delivers even a steady value (for calibration start/retry). */
    fun requestFreshRead() {
        val exec = synchronized(this) { executor } ?: return
        if (stopped || exec.isShutdown) return
        runCatching { exec.execute { pollOnce(forceDeliver = true) } }
    }

    @Synchronized
    fun stop() {
        stopped = true
        executor?.shutdownNow()
        executor = null
        lastDelivered = null
    }

    private fun pollOnce(forceDeliver: Boolean) {
        if (stopped) return
        val startedAt = clock()
        val value = runCatching { reader.read() }.getOrNull()
        if (stopped) return
        if (value == null) {
            lastDelivered = null
            onUnavailable()
            return
        }
        val deliver = forceDeliver || lastDelivered != value
        if (deliver) lastDelivered = value
        onReadCompleted(value, deliver, startedAt)
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 500L
    }
}
