package io.panelassistant.android

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

// The service's pure startup, teardown and recovery rules, kept apart from its Android lifecycle.

internal enum class ServiceStartupDisposition {
    RUNNING,
    PROFILE_ACTIVATION_ROLLBACK,
    DEGRADED,
}

internal data class StartupRecoveryDecision(val restart: Boolean, val nextAttempt: Int)

internal fun shouldForceFreshProcessAfterExternalRecovery(
    attempt: Int,
    maxAttempts: Int,
    kioskSafe: Boolean,
    navbarSafe: Boolean,
    screenSafe: Boolean,
    relaySafe: Boolean,
): Boolean = attempt >= maxAttempts && screenSafe && !(kioskSafe && navbarSafe && relaySafe)

/** Main-safe phase zero for both Android destruction and explicit process replacement. */
internal fun beginAudioTeardown(
    closeAdmission: () -> Unit,
    cancelCurrent: () -> Unit,
) {
    closeAdmission()
    cancelCurrent()
}

/** Continue the complete owner sweep while retaining any ambiguous cleanup result for the final gate. */
internal class ServiceOwnerCleanupTracker {
    private val complete = AtomicBoolean(true)

    fun run(block: () -> Unit): Throwable? = try {
        block()
        null
    } catch (error: Throwable) {
        complete.set(false)
        error
    }

    fun record(result: Boolean) {
        if (!result) complete.set(false)
    }

    fun isComplete(): Boolean = complete.get()
}

/** Reuse the onDestroy screen owner; a second mutator could wake a successor after barrier release. */
internal fun proveScreenSafeForBoundary(
    existingOwner: CompletableFuture<Boolean>,
): Boolean = existingOwner.getNow(false)

/** The unlocked [lengthMs] after a start, in which nothing but a choice made at the panel or in Home Assistant locks it. */
internal class KioskEscapeWindow(
    private val lengthMs: Long,
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    @Volatile private var openedAt: Long? = null

    fun open() { openedAt = now() }

    /** False until [open] too: a start that has not got that far has not given anybody the window yet. */
    fun over(): Boolean = openedAt?.let { now() - it >= lengthMs } ?: false
}

/** Retry pending durable kiosk cleanup after the boot escape window without blocking unrelated service
 * startup. The retry count is finite so permanently unavailable root never creates steady background
 * load; retained recovery markers make the next service start retry again. [recover] and [enable] answer
 * null when they did not run (the command worker was being replaced): that waits [retryDelayMs] and asks
 * again without using an attempt, until [shouldContinue] says stop or the thread is interrupted. */
internal fun recoverAndMaybeEnableKiosk(
    escapeDelayMs: Long,
    retryDelayMs: Long,
    maxAttempts: Int,
    shouldContinue: () -> Boolean,
    recover: () -> Boolean?,
    enabled: () -> Boolean,
    enable: () -> Boolean?,
    pause: (Long) -> Unit = Thread::sleep,
): Boolean {
    require(escapeDelayMs >= 0L)
    require(retryDelayMs >= 0L)
    require(maxAttempts > 0)
    fun ran(step: () -> Boolean?): Boolean? {
        while (shouldContinue()) {
            step()?.let { return it }
            pause(retryDelayMs)
        }
        return null
    }
    return try {
        pause(escapeDelayMs)
        repeat(maxAttempts) { attempt ->
            when (ran(recover)) {
                null -> return false
                true -> return shouldContinue() && (!enabled() || ran(enable) == true)
                false -> if (attempt + 1 < maxAttempts) pause(retryDelayMs)
            }
        }
        false
    } catch (_: InterruptedException) {
        false
    }
}

/** Bound process-level recovery for transient startup failures; clock rollback/reboot opens a new window. */
internal fun startupRecoveryDecision(
    previousAttempts: Int,
    previousAtMs: Long,
    nowMs: Long,
    maxAttempts: Int = 3,
    windowMs: Long = 10L * 60L * 1_000L,
): StartupRecoveryDecision {
    val sameWindow = previousAtMs in 1..nowMs && nowMs - previousAtMs <= windowMs
    val next = (if (sameWindow) previousAttempts.coerceAtLeast(0) else 0) + 1
    return StartupRecoveryDecision(next <= maxAttempts, next)
}

internal fun awaitServiceStartup(
    startup: Future<Boolean>,
    profileActivationGeneration: Long?,
): ServiceStartupDisposition {
    val healthy = runCatching { startup.get() }.getOrDefault(false)
    return when {
        healthy -> ServiceStartupDisposition.RUNNING
        profileActivationGeneration != null -> ServiceStartupDisposition.PROFILE_ACTIVATION_ROLLBACK
        else -> ServiceStartupDisposition.DEGRADED
    }
}
