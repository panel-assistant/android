package io.panelassistant.android.http

import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.net.BindException

/** The HTTP engine uses the IPv6 wildcard by default, which also accepts IPv4 on Android. */
internal class PaneldListener(
    private val scope: CoroutineScope,
    private val port: () -> Int,
    private val loopbackOnly: () -> Boolean = { false },
    /** A bind that failed (thrown, or raised inside the engine). */
    private val onBindFailure: (Throwable) -> Unit = {},
    private val onBound: (Int) -> Unit = {},
    private val module: Application.() -> Unit,
) {
    private var stopEngine: (() -> Unit)? = null

    /** Bind the preferred port, then the next free one in 1024..32767. */
    @Synchronized
    fun start(closeIngress: () -> Unit) {
        val host = if (loopbackOnly()) "127.0.0.1" else "::"
        val preferred = port()
        // Bind the real engine directly: probing with a temporary socket leaves a reservation race.
        val candidates = sequence {
            yield(preferred)
            val first = if (preferred in 1024 until 32767) preferred + 1 else 1024
            for (offset in 0 until (32768 - 1024)) {
                val candidate = 1024 + (first - 1024 + offset) % (32768 - 1024)
                if (candidate != preferred) yield(candidate)
            }
        }
        try {
            var lastFailure: Exception? = null
            for (candidate in candidates) {
                // A failed CIO bind must not cancel the service scope or the next engine attempt.
                val engineJob = SupervisorJob(scope.coroutineContext[Job])
                val engineScope = CoroutineScope(scope.coroutineContext + engineJob +
                    CoroutineExceptionHandler { _, failure -> onBindFailure(failure) })
                try {
                    val server = engineScope.embeddedServer(CIO, port = candidate, host = host) { module() }
                    try {
                        server.start(wait = false)
                        // CIO may return from start before its socket bind has finished.
                        val actualPort = runBlocking { server.engine.resolvedConnectors() }.single().port
                        onBound(actualPort)
                        stopEngine = { try { server.stop(500, 1500) } finally { engineJob.cancel() } }
                        return
                    } catch (failure: Exception) {
                        runCatching { server.stop(0, 0) }
                        throw failure
                    }
                } catch (failure: Exception) {
                    engineJob.cancel()
                    // Failed coroutine jobs can wrap the socket exception in cancellation.
                    if (generateSequence<Throwable>(failure) { it.cause }.none { it is BindException }) throw failure
                    lastFailure = failure
                }
            }
            throw checkNotNull(lastFailure)
        } catch (failure: Exception) {
            runCatching(closeIngress)
            throw failure
        }
    }

    /** Whether an engine is bound now. */
    @Synchronized
    fun bound(): Boolean = stopEngine != null

    @Synchronized
    fun stop() {
        stopEngine?.invoke()
        stopEngine = null
    }
}

/**
 * Do not admit a new best-effort startup probe once HTTP teardown has begun. The volatile admission
 * read is the phase boundary: an already-admitted read-only phase may finish while teardown closes
 * HTTP, then the service scope's cancellation/join owns its bounded drain.
 */
internal fun runPrewarmPhases(
    isStopping: () -> Boolean,
    management: () -> Unit,
    companion: () -> Unit,
) {
    if (isStopping()) return
    management()
    if (isStopping()) return
    companion()
}

/** Close every HTTP-owned admission/resource and retain any ambiguous result while continuing the sweep. */
internal fun stopHttpOwners(
    closeOperationAdmission: () -> Unit,
    closeUploadIngress: () -> Unit,
    stopEngine: () -> Unit,
    stopRelay: () -> Boolean,
    drainTameMutations: () -> Boolean,
    drainRemoteControls: () -> Boolean,
    onIncomplete: (step: String, error: Throwable?) -> Unit,
): Boolean {
    var complete = true
    fun prove(step: String, action: () -> Boolean) {
        val result = runCatching(action)
        if (result.getOrDefault(false)) return
        complete = false
        runCatching { onIncomplete(step, result.exceptionOrNull()) }
    }

    prove("clear-storage admission") { closeOperationAdmission(); true }
    prove("pending uploads") { closeUploadIngress(); true }
    prove("HTTP engine stop request") { stopEngine(); true }
    prove("CDP relay", stopRelay)
    prove("vendor mutation", drainTameMutations)
    prove("remote control", drainRemoteControls)
    return complete
}
