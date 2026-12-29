package io.panelassistant.android.sensors

import android.os.Handler
import android.os.SystemClock
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** This ABI exposes a cached ADC count, not a timestamped hardware transaction. */
internal class StkRawProximityReader(
    private val valueFile: File = File("/sys/class/st_psensor/psensor_value"),
    private val devices: File = File("/sys/bus/i2c/devices"),
) {
    // Probed once at startup; the caller pins the result, so a later read failure never reinterprets a
    // scalar calibration as the Android binary source. The cache file alone proves nothing: an
    // stk3x3x panel can expose it stale beside an unbound stk3a5x node. A probe that cannot see the
    // bound driver (SecurityException, unreadable name, unlistable bus) selects the HAL, because read()
    // runs the same probe and could never produce a reading.
    fun isPresent(): Boolean = try { boundDriver() && valueFile.isFile } catch (_: Exception) { false }

    fun read(): Int {
        check(boundDriver()) { "Raw proximity driver contract unavailable" }
        return valueFile.inputStream().use(::parse)
    }

    private fun boundDriver(): Boolean = devices.listFiles()?.any { device ->
        File(device, "name").let { name ->
            name.isFile && name.inputStream().use { readBounded(it, 32) }.trim() == "ps_stk3a5x"
        } && File(device, "driver").isDirectory
    } == true

    companion object {
        const val SOURCE_IDENTITY = "sysfs-stk3a5x-raw16-v1"
        fun parse(input: InputStream): Int {
            val text = readBounded(input, 8)
            require(text.matches(Regex("[0-9]{1,5}\\n?"))) { "Malformed raw proximity value" }
            return text.trimEnd('\n').toInt().also { require(it in 0..65535) }
        }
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

/** Value changes renew a short lease; repeated cached values never manufacture freshness. */
internal class StkRawProximityGate(private val leaseMs: Long = 2_000L) {
    data class Observation(val raw: Int?, val fresh: Boolean, val wakeEligible: Boolean, val becameUnavailable: Boolean)
    private var seed: Int? = null
    private var changedAt: Long? = null
    private var lastAt: Long? = null
    private var available = false
    private var closed = false

    @Synchronized
    fun observe(raw: Int?, now: Long): Observation? {
        if (closed) return null
        val wasAvailable = available
        val expired = changedAt?.let { now - it >= leaseMs } ?: true
        val invalid = raw == null || raw !in 0..65535 || now < 0 || lastAt?.let { now < it } == true
        lastAt = now
        if (invalid) {
            seed = null
            changedAt = null
            available = false
            return Observation(null, false, false, wasAvailable)
        }
        val changed = seed != null && seed != raw
        seed = raw
        if (changed) changedAt = now
        available = changedAt != null && (changed || !expired)
        return Observation(raw, available, available && wasAvailable && !expired, wasAvailable && expired)
    }

    @Synchronized
    fun expire(now: Long): Boolean {
        if (closed || !available) return false
        if (changedAt?.let { now < it || now - it >= leaseMs } != false) {
            available = false
            return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        seed = null
        changedAt = null
        lastAt = null
        available = false
    }

    @Synchronized
    fun close() { closed = true }
}

/** Includes filesystem time and handler delay; a late completion is never a fresh sample. */
internal fun stkRawReadWithinDeadline(raw: Int?, startedAt: Long, deliveredAt: Long): Int? =
    raw.takeIf { startedAt >= 0L && deliveredAt >= startedAt && deliveredAt - startedAt <= 500L }

/**
 * Pure wire framing for the root helper's bounded read-only `STKI2C` verb (protocol 1.21).
 * Replies are either `ADDR=0x46 READY=1 RAW=<uint16>`, `ADDR=0x46 READY=0` (PSDR clear — retain
 * previous sample and wait for next poll), or `ERR` (bus/sensor absent or I/O error).
 */
internal object StkI2cSession {
    sealed class Reading {
        data class Ready(val address: Int, val raw: Int) : Reading()
        data class NotReady(val address: Int) : Reading()
        data object Error : Reading()
    }

    private val readyPattern = Regex("ADDR=0x(46|47) READY=1 RAW=([0-9]{1,5})")
    private val notReadyPattern = Regex("ADDR=0x(46|47) READY=0")

    fun parse(line: String?): Reading {
        val trimmed = line?.trim().orEmpty()
        readyPattern.matchEntire(trimmed)?.let { m ->
            val addr = m.groupValues[1].toInt(16)
            val raw = m.groupValues[2].toIntOrNull() ?: return Reading.Error
            if (raw !in 0..65_535) return Reading.Error
            return Reading.Ready(addr, raw)
        }
        notReadyPattern.matchEntire(trimmed)?.let { m ->
            return Reading.NotReady(m.groupValues[1].toInt(16))
        }
        return Reading.Error
    }
}

/**
 * Tier 2 read-only I2C acquisition client backed by the root helper's `STKI2C` verb.
 * Keeps `NotReady` (FLG_PSDR clear) distinct from `Ready` and `Error` so cached counts never
 * renew freshness leases or masquerade as live bus samples.
 */
internal class StkI2cProximityReader(
    private val sendCommand: (String) -> String? = { cmd ->
        io.panelassistant.android.util.HelperClient.send(cmd)
    },
) {
    @Volatile var lastAddress: Int? = null
        private set

    fun readStatus(): StkI2cSession.Reading {
        val reply = runCatching { sendCommand("STKI2C") }.getOrNull()
        val parsed = StkI2cSession.parse(reply)
        when (parsed) {
            is StkI2cSession.Reading.Ready -> lastAddress = parsed.address
            is StkI2cSession.Reading.NotReady -> lastAddress = parsed.address
            StkI2cSession.Reading.Error -> Unit
        }
        return parsed
    }

    companion object {
        const val SOURCE_IDENTITY = "helper-stk-i2c-ro-v1"
    }
}

/**
 * Owns the single-thread scheduled polling loop, watchdog lease expiry, and tier-demotion
 * supervision for Tiers 1 (sysfs_st_psensor) and 2 (i2c_stk_ro), keeping SensorReporter flat.
 */
internal class StkScalarPoller(
    availableTiers: Set<ProximityAcquisitionTier>,
    private val readSysfs: () -> Int?,
    private val readI2cStatus: () -> StkI2cSession.Reading,
    private val verifySensorManager: () -> Boolean,
    private val pollIntervalMs: () -> Long,
    private val isOpen: () -> Boolean,
    private val onDemote: (ProximityAcquisitionTier, ProximitySensorHealth) -> Unit,
    private val onUnavailable: () -> Unit,
    private val onSample: (value: Int, now: Long, fresh: Boolean, wakeEligible: Boolean, address: String?) -> Unit,
    private val readDispatcher: ((Long, () -> Unit) -> Unit)? = null,
) {
    private val gate = StkRawProximityGate()
    private val supervisor = ProximityTierSupervisor(availableTiers, verifySensorManager)
    @Volatile var activeTier: ProximityAcquisitionTier = supervisor.activeTier()
        private set
    private var executor: ScheduledExecutorService? = null
    private var watchdog: Runnable? = null
    private var handler: Handler? = null

    fun initialHealth(): ProximitySensorHealth = supervisor.health()

    fun onDeliberateInteraction(now: Long) {
        supervisor.onDeliberateInteraction(now)
    }

    fun expire(now: Long): Boolean = gate.expire(now)

    fun start(targetHandler: Handler) {
        handler = targetHandler
        if (readDispatcher == null) {
            executor = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "ha-paneld-stk-raw").apply { isDaemon = true }
            }
        }
        val wd = object : Runnable {
            override fun run() {
                if (!isOpen()) return
                if (activeTier.requiresKernelSensorManager()) {
                    if (gate.expire(SystemClock.elapsedRealtime())) onUnavailable()
                    targetHandler.postDelayed(this, 100L)
                }
            }
        }
        watchdog = wd
        targetHandler.postDelayed(wd, 100L)
        scheduleRead()
    }

    private fun scheduleRead() {
        val targetHandler = handler ?: return
        val exec = executor
        if (!isOpen() || (readDispatcher == null && (exec == null || exec.isShutdown))) return
        val tier = activeTier
        if (!tier.requiresKernelSensorManager()) return
        val task: () -> Unit = {
            val readStartedAt = SystemClock.elapsedRealtime()
            val sysfsRaw: Int? = if (tier == ProximityAcquisitionTier.SYSFS_ST_PSENSOR) {
                runCatching(readSysfs).getOrNull()
            } else null
            val i2cStatus: StkI2cSession.Reading? = if (tier == ProximityAcquisitionTier.I2C_STK_RO) {
                runCatching(readI2cStatus).getOrElse { StkI2cSession.Reading.Error }
            } else null
            targetHandler.post {
                if (!isOpen()) return@post
                val now = SystemClock.elapsedRealtime()
                if (i2cStatus is StkI2cSession.Reading.NotReady) {
                    // Chip is alive on the bus but PSDR is clear: do not renew freshness lease.
                    val outcome = supervisor.onNotReady(now)
                    if (outcome.demoted) {
                        gate.reset()
                        activeTier = outcome.tier
                        onDemote(outcome.tier, outcome.health)
                        onUnavailable()
                        if (outcome.tier.requiresKernelSensorManager()) scheduleRead()
                        return@post
                    }
                    if (gate.expire(now)) onUnavailable()
                    scheduleRead()
                    return@post
                }
                val readyI2c = i2cStatus as? StkI2cSession.Reading.Ready
                val raw = when (tier) {
                    ProximityAcquisitionTier.SYSFS_ST_PSENSOR -> sysfsRaw
                    ProximityAcquisitionTier.I2C_STK_RO -> readyI2c?.raw
                    else -> null
                }
                val resolvedAddr = readyI2c?.let { "0x${it.address.toString(16)}" }
                val admitted = stkRawReadWithinDeadline(raw, readStartedAt, now)
                val poll = supervisor.onPoll(admitted?.toFloat(), now)
                if (poll.demoted) {
                    gate.reset()
                    activeTier = poll.tier
                    onDemote(poll.tier, poll.health)
                    onUnavailable()
                    if (poll.tier.requiresKernelSensorManager()) scheduleRead()
                    return@post
                }
                val sample = gate.observe(admitted, now) ?: return@post
                if (sample.becameUnavailable || sample.raw == null) onUnavailable()
                sample.raw?.let { value -> onSample(value, now, sample.fresh, sample.wakeEligible, resolvedAddr) }
                scheduleRead()
            }
        }
        runCatching {
            if (readDispatcher != null) readDispatcher.invoke(pollIntervalMs(), task)
            else exec!!.schedule(task, pollIntervalMs(), TimeUnit.MILLISECONDS)
        }
    }

    fun stop() {
        watchdog?.let { handler?.removeCallbacks(it) }
        watchdog = null
        handler = null
        gate.close()
        executor?.shutdownNow()
        executor = null
    }
}
