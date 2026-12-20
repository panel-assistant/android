package io.panelassistant.android.panelassistant

import android.os.SystemClock
import android.util.Log
import io.panelassistant.android.platform.HaTimePlatform
import io.panelassistant.android.platform.HaTimeWrite
import io.panelassistant.android.platform.isSafeHaTimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

internal data class HaTimeSyncSnapshot(
    val state: String = "waiting",
    val offsetMs: Long? = null,
    val timeZone: String? = null,
    val haTimeZone: String? = null,
    val warning: Boolean = false,
    val failure: String? = null,
    val checkedAtMonotonicMs: Long? = null,
    val timeWrite: String? = null,
    val timeZoneWrite: String? = null,
) {
    fun statusJson(monotonicMs: () -> Long = SystemClock::elapsedRealtime): JSONObject =
        JSONObject().put("state", state).put("offset_ms", offsetMs ?: JSONObject.NULL)
            .put("time_zone", timeZone ?: JSONObject.NULL).put("ha_time_zone", haTimeZone ?: JSONObject.NULL)
            .put("warning", warning).put("failure", failure ?: JSONObject.NULL)
            .put("time_write", timeWrite ?: JSONObject.NULL).put("time_zone_write", timeZoneWrite ?: JSONObject.NULL)
            .put("age_ms", checkedAtMonotonicMs?.let { (monotonicMs() - it).coerceAtLeast(0) } ?: JSONObject.NULL)
}

internal object HaTimeSyncStatus {
    private data class Observation(val preferenceRevision: Long, val status: HaTimeSyncSnapshot)

    private val latest = AtomicReference(Observation(0L, HaTimeSyncSnapshot()))

    fun snapshot(): HaTimeSyncSnapshot = latest.get().status

    fun preferenceRevision(): Long = latest.get().preferenceRevision

    fun preferenceChanged(enabled: Boolean) {
        latest.updateAndGet { previous ->
            Observation(previous.preferenceRevision + 1, HaTimeSyncSnapshot(if (enabled) "waiting" else "disabled"))
        }
    }

    internal fun publish(preferenceRevision: Long, status: HaTimeSyncSnapshot): Boolean {
        val previous = latest.get()
        return previous.preferenceRevision == preferenceRevision && latest.compareAndSet(previous, previous.copy(status = status))
    }
}

/** One polling child of the accepted Panel Assistant session, using its existing HA read queue. */
internal class PanelAssistantTimeSync(
    private val reads: PanelAssistantHaReads,
    private val platform: HaTimePlatform,
    private val enabled: () -> Boolean,
    private val monotonicMs: () -> Long = SystemClock::elapsedRealtime,
    private val onStatus: ((HaTimeSyncSnapshot) -> Unit)? = null,
    private val log: (String) -> Unit = { Log.w("ha-paneld/ha-time", it) },
) {
    private var lastClockAttempt: Long? = null
    private var lastZoneAttempt: Long? = null
    private var lastLoggedState: String? = null
    private var lastMeasured: HaTimeSyncSnapshot? = null
    private var observationRevision = HaTimeSyncStatus.preferenceRevision()

    fun retire() {
        report(HaTimeSyncStatus.preferenceRevision(), HaTimeSyncSnapshot())
    }

    suspend fun run(sessionCurrent: () -> Boolean, publishCurrent: (() -> Unit) -> Unit) {
        val context = currentCoroutineContext()
        while (sessionCurrent()) {
            context.ensureActive()
            val revision = HaTimeSyncStatus.preferenceRevision()
            fun emit(status: HaTimeSyncSnapshot, message: String?) = publishCurrent {
                if (context.isActive) report(revision, status, message)
            }
            // Preference and binding reads may wait for Config. Check cancellation after both waits.
            fun admit() = enabled() && sessionCurrent() && context.isActive && HaTimeSyncStatus.preferenceRevision() == revision
            val active = enabled()
            if (active) {
                try {
                    synchronize(::admit, ::emit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (refused: PanelAssistantReadException) {
                    context.ensureActive()
                    if (admit()) emit(
                        HaTimeSyncSnapshot("unavailable", failure = refused.code), "HA time read unavailable (${refused.code})",
                    )
                } catch (_: Exception) {
                    context.ensureActive()
                    if (admit()) emit(
                        HaTimeSyncSnapshot("unavailable", failure = "platform_error"), "HA time sync could not measure or apply the sample",
                    )
                }
            } else {
                emit(HaTimeSyncSnapshot("disabled"), null)
            }
            delay(if (active) POLL_INTERVAL_MS else DISABLED_CHECK_MS)
        }
    }

    private suspend fun synchronize(
        admit: () -> Boolean,
        emit: (HaTimeSyncSnapshot, String?) -> Unit,
    ) {
        val context = currentCoroutineContext()
        if (!admit()) return

        val sent = monotonicMs()
        val payload = reads.read(PanelAssistantHaReads.TIME, JSONObject(), SAMPLE_TIMEOUT_MS, waitForSession = false)
        val received = monotonicMs()
        context.ensureActive()
        if (!admit()) return
        val roundTrip = received - sent
        if (roundTrip !in 0..SAMPLE_TIMEOUT_MS) {
            emit(HaTimeSyncSnapshot("slow_sample", failure = "slow_sample"), "HA time sample exceeded ${SAMPLE_TIMEOUT_MS} ms")
            return
        }
        // An integer in the accepted range is a Long when decoded from the wire.
        val epochMs = payload.opt("epoch_ms") as? Long
        val zone = (payload.opt("time_zone") as? String)?.takeIf(::isSafeHaTimeZone)
        if (epochMs == null || epochMs !in MIN_EPOCH_MS until MAX_EPOCH_MS || zone == null) {
            emit(HaTimeSyncSnapshot("invalid_sample", failure = "invalid_sample"), "HA time sample contained an invalid timestamp or timezone")
            return
        }
        fun admissibleSample() = admit() && monotonicMs() - received in 0..MAX_APPLICATION_AGE_MS
        fun expectedTime(now: Long = monotonicMs()) = epochMs + roundTrip / 2 + (now - received)
        fun offset() = platform.currentTimeMs() - expectedTime()
        fun canRetry(previous: Long?) = previous == null || monotonicMs() - previous >= POLL_INTERVAL_MS

        val timeWrite = when {
            abs(offset()) < ACCEPTABLE_SKEW_MS -> null
            !admit() -> return
            !canRetry(lastClockAttempt) -> HaTimeWrite.DEFERRED
            else -> {
                lastClockAttempt = monotonicMs()
                attemptWrite {
                    platform.setTime {
                        if (!admit()) null else {
                            // Admission may wait for Config: timestamp and age must include that wait.
                            val now = monotonicMs()
                            if (now - received in 0..MAX_APPLICATION_AGE_MS) expectedTime(now) else null
                        }
                    }
                }
            }
        }
        val beforeZone = platform.timeZone()
        val zoneWrite = when {
            beforeZone == zone -> null
            !admit() -> return
            !platform.supportsTimeZone(zone) -> HaTimeWrite.UNAVAILABLE
            !canRetry(lastZoneAttempt) -> HaTimeWrite.DEFERRED
            else -> {
                lastZoneAttempt = monotonicMs()
                attemptWrite { platform.setTimeZone(zone, ::admissibleSample) }
            }
        }
        context.ensureActive()
        if (!admit()) return
        val observedZone = if (zoneWrite == null || zoneWrite == HaTimeWrite.UNAVAILABLE) beforeZone else platform.timeZone()
        val residualMs = offset()
        val mismatch = observedZone != zone
        val settled = abs(residualMs) < ACCEPTABLE_SKEW_MS && !mismatch
        val state = if (settled) "in_sync" else "correction_failed"
        emit(
            HaTimeSyncSnapshot(
                state, residualMs, observedZone, zone, abs(residualMs) >= WARNING_SKEW_MS || mismatch,
                failure = if (settled) null else "correction_failed", checkedAtMonotonicMs = received,
                timeWrite = timeWrite?.label(), timeZoneWrite = zoneWrite?.label(),
            ),
            if (settled) null else "HA time correction incomplete: offset_ms=$residualMs, " +
                "time=${timeWrite.label()}, timezone=${zoneWrite.label()}, timezone_matches=${!mismatch}",
        )
    }

    private fun report(revision: Long, status: HaTimeSyncSnapshot, message: String? = null) {
        if (HaTimeSyncStatus.preferenceRevision() != revision) return
        if (observationRevision != revision) {
            lastMeasured = null
            lastLoggedState = null
            observationRevision = revision
        }
        when {
            status.state == "waiting" || status.state == "disabled" -> lastMeasured = null
            status.checkedAtMonotonicMs != null -> lastMeasured = status
        }
        val measured = lastMeasured
        // A read failure carries no evidence that a previously measured mismatch recovered.
        val observation = if (status.checkedAtMonotonicMs == null && measured != null) status.copy(
            offsetMs = measured.offsetMs,
            timeZone = measured.timeZone,
            haTimeZone = measured.haTimeZone,
            warning = measured.warning,
            checkedAtMonotonicMs = measured.checkedAtMonotonicMs,
        ) else status
        if (onStatus != null) onStatus.invoke(observation)
        else if (!HaTimeSyncStatus.publish(revision, observation)) return
        if (message != null && lastLoggedState != status.state) log(message)
        lastLoggedState = status.state
    }

    private fun HaTimeWrite?.label(): String = this?.name?.lowercase() ?: "unchanged"

    private inline fun attemptWrite(write: () -> HaTimeWrite): HaTimeWrite = try {
        write()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HaTimeWrite.FAILED
    }

    private companion object {
        const val SAMPLE_TIMEOUT_MS = 5_000L
        const val MAX_APPLICATION_AGE_MS = 15_000L
        const val POLL_INTERVAL_MS = 5 * 60_000L
        const val DISABLED_CHECK_MS = 5_000L
        const val ACCEPTABLE_SKEW_MS = 5_000L
        const val WARNING_SKEW_MS = 5 * 60_000L
        const val MIN_EPOCH_MS = 1_577_836_800_000L // 2020-01-01 UTC
        const val MAX_EPOCH_MS = 4_102_444_800_000L // 2100-01-01 UTC
    }
}
