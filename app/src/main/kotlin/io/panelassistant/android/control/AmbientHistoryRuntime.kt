package io.panelassistant.android.control

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.ambientHistory
import io.panelassistant.android.dashboard.recordAmbientHistory
import io.panelassistant.android.dashboard.resetAmbientHistory
import io.panelassistant.android.dashboard.seedAmbientHistory
import io.panelassistant.android.persistence.AppState
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Single IO owner for the adaptive controller's bounded ambient evidence. */
internal class AmbientHistoryRuntime(
    context: Context,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    store: EntityCatalogStore? = null,
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ha-paneld-ambient-history").apply { isDaemon = true }
    },
    private val readRows: ((String, String, Long, Long) -> List<AmbientHistoryMinute>)? = null,
    private val deleteRows: ((String, String) -> Unit)? = null,
    private val seedRows: ((List<AmbientMinuteAggregate>, Long) -> Unit)? = null,
    private val resetMinutes: Lazy<SharedPreferences> = lazy { AppState.preferences(context, "auto-brightness-runtime") },
) : AutoCloseable {
    private val storeOwner = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        store ?: EntityCatalogStore(context.applicationContext)
    }
    private val store: EntityCatalogStore get() = storeOwner.value
    private val accumulator = AmbientHistoryAccumulator(maxEntries = 24)
    private val pendingLock = Any()
    private val pending = mutableListOf<AmbientMinuteAggregate>()
    private var flushFuture: ScheduledFuture<*>? = null
    private val generation = AtomicLong()
    @Volatile private var contextId = "unlocated"
    @Volatile private var sourceId = "local"
    /** The last read and the wall minute it was read at; [NOT_READ] before the partition's first read. */
    private class Snapshot(val rows: List<AmbientHistoryMinute>, val readAtMinute: Long)
    @Volatile private var cached = EMPTY
    private val clockRefresh = AtomicBoolean()
    @Volatile private var closed = false

    fun configure(nextContextId: String, nextSourceId: String) {
        val normalizedContext = nextContextId.take(128).ifBlank { "unlocated" }
        val normalizedSource = nextSourceId.take(255).ifBlank { "local" }
        if (normalizedContext == contextId && normalizedSource == sourceId) return
        synchronized(pendingLock) {
            pending += accumulator.drain()
            contextId = normalizedContext
            sourceId = normalizedSource
            cached = EMPTY
            generation.incrementAndGet()
        }
        flushAsync(reloadAfter = true)
    }

    fun record(epochMs: Long, lux: Double, durationMs: Long, baselineEligible: Boolean) {
        if (closed) return
        val completed = accumulator.add(
            contextId = contextId,
            sourceId = sourceId,
            epochMs = epochMs,
            lux = lux,
            durationMs = durationMs,
            baselineEligible = baselineEligible,
        )
        if (completed.isNotEmpty()) synchronized(pendingLock) {
            pending += completed
            while (pending.size > MAX_PENDING) pending.removeAt(0)
            scheduleFlushLocked()
        }
    }

    /**
     * The retained week up to the current minute. A clock that stepped back since the read hides the minutes
     * now ahead of it at once; any step outside normal aging (back, or forward past [CLOCK_STEP_MINUTES])
     * also reloads the partition, so rows an old boot date could not read return without waiting for a write.
     */
    fun history(): List<AmbientHistoryMinute> {
        // A refresh queued before Reset must not adopt the generation waiting for its SQL delete.
        val run = generation.get()
        val snapshot = cached
        val nowMinute = wallClockMs() / AMBIENT_MINUTE_MS
        val readAt = snapshot.readAtMinute
        if (readAt != NOT_READ && nowMinute !in readAt..readAt + CLOCK_STEP_MINUTES) refreshAfterClockStep(run)
        val rows = snapshot.rows
        return if (rows.isEmpty() || rows.last().key.minute <= nowMinute) rows else rows.filter { it.key.minute <= nowMinute }
    }

    private fun refreshAfterClockStep(run: Long) {
        if (closed || !clockRefresh.compareAndSet(false, true)) return
        runCatching {
            executor.execute {
                try { reloadCacheFromStore("ambient history refresh after a clock step failed", run) }
                finally { clockRefresh.set(false) }
            }
        }.onFailure { clockRefresh.set(false) }
    }
    fun currentContextId(): String = contextId
    fun currentSourceId(): String = sourceId

    fun reset() {
        val resetMinute = wallClockMs() / AMBIENT_MINUTE_MS
        val target = synchronized(pendingLock) {
            flushFuture?.cancel(false)
            flushFuture = null
            pending.clear()
            accumulator.drain()
            cached = EMPTY
            generation.incrementAndGet()
            contextId to sourceId
        }
        if (!closed) executor.execute {
            runCatching { rememberReset(target.second, resetMinute) }
                .onFailure { Log.w(TAG, "ambient history reset time was not saved", it) }
            runCatching {
                deleteRows?.invoke(target.first, target.second) ?: store.resetAmbientHistory(target.first, target.second)
            }
                .onFailure { Log.w(TAG, "ambient history reset failed", it) }
        }
    }

    /**
     * Home Assistant still holds the week a reset deletes, so [seed] skips it by this minute. Kept by source
     * alone, because the site can change after the reset, and only while a seed could still reach behind it.
     */
    private fun rememberReset(source: String, minute: Long) {
        if (!source.startsWith("ha:")) return
        val saved = resetMinutes.value
        val edit = saved.edit()
        saved.all.forEach { (key, value) ->
            if (key.startsWith(RESET_KEY) && (value as? Long ?: 0L) < minute - AMBIENT_RETENTION_MINUTES) edit.remove(key)
        }
        check(edit.putLong(RESET_KEY + source, minute).commit()) { "app state refused the write" }
    }

    /** Flush live evidence first, then fill only missing minutes from an external bootstrap. */
    fun seed(
        samples: List<AmbientMinuteAggregate>,
        expectedContextId: String,
        expectedSourceId: String,
        onComplete: () -> Unit = {},
    ) {
        if (closed || samples.isEmpty()) return
        val run = synchronized(pendingLock) {
            if (contextId != expectedContextId || sourceId != expectedSourceId ||
                samples.any { it.key.contextId != expectedContextId || it.key.sourceId != expectedSourceId }
            ) return
            pending += accumulator.drain()
            flushFuture?.cancel(false)
            flushFuture = null
            generation.get()
        }
        executor.execute {
            if (closed || run != generation.get() || contextId != expectedContextId || sourceId != expectedSourceId) return@execute
            if (!flush(reloadAfter = false)) return@execute
            runCatching {
                // The minute under way at the reset is skipped whole: Home Assistant's row for it mixes both sides.
                val resetMinute = resetMinutes.value.getLong(RESET_KEY + expectedSourceId, Long.MIN_VALUE)
                val admitted = samples.filter { it.key.minute > resetMinute }
                synchronized(pendingLock) {
                    if (closed || run != generation.get() || contextId != expectedContextId || sourceId != expectedSourceId) {
                        return@execute
                    }
                    // Source changes are rare and seed/prune is a bounded one-shot operation. Keep
                    // the identity lock through it so configure() cannot make another partition
                    // current while this transaction still applies active-first retention.
                    seedRows?.invoke(admitted, wallClockMs()) ?: store.seedAmbientHistory(admitted, wallClockMs())
                    val nowMinute = wallClockMs() / AMBIENT_MINUTE_MS
                    Snapshot(readWeek(expectedContextId, expectedSourceId, nowMinute), nowMinute)
                }
            }.onSuccess {
                if (run == generation.get() && contextId == expectedContextId && sourceId == expectedSourceId) {
                    cached = it
                    Log.i(TAG, "Home Assistant ambient history seed complete: ${samples.size} input minutes, ${it.rows.size} cached")
                    runCatching(onComplete)
                }
            }.onFailure { Log.w(TAG, "ambient history seed failed", it) }
        }
    }

    fun reload() {
        if (closed) return
        executor.execute { reloadCacheFromStore("ambient history load failed") }
    }

    /**
     * Refresh the in-memory cache from the store, discarding the result if the generation or the
     * context/source identity captured for this refresh has since moved on. Runs on the
     * caller's thread; callers own the executor dispatch and the retention/read semantics.
     */
    private fun reloadCacheFromStore(failMessage: String, run: Long = generation.get()) {
        if (run != generation.get()) return
        val contextSnapshot = contextId
        val sourceSnapshot = sourceId
        val nowMinute = wallClockMs() / AMBIENT_MINUTE_MS
        runCatching { readWeek(contextSnapshot, sourceSnapshot, nowMinute) }.onSuccess { rows ->
            synchronized(pendingLock) {
                if (run == generation.get() && contextSnapshot == contextId && sourceSnapshot == sourceId) {
                    cached = Snapshot(rows, nowMinute)
                }
            }
        }.onFailure { Log.w(TAG, failMessage, it) }
    }

    /** Stops at the current minute: rows a fast clock wrote stay hidden until the clock reaches them. */
    private fun readWeek(context: String, source: String, nowMinute: Long): List<AmbientHistoryMinute> {
        val since = nowMinute - AMBIENT_RETENTION_MINUTES
        return readRows?.invoke(context, source, since, nowMinute) ?: store.ambientHistory(context, source, since, nowMinute)
    }

    private fun flushAsync(reloadAfter: Boolean = false) {
        if (closed) return
        synchronized(pendingLock) {
            flushFuture?.cancel(false)
            flushFuture = null
        }
        executor.execute { flush(reloadAfter) }
    }

    private fun flushSafely() {
        synchronized(pendingLock) { flushFuture = null }
        runCatching { flush(reloadAfter = true) }
            .onFailure { Log.w(TAG, "ambient history flush failed", it) }
    }

    private fun scheduleFlushLocked() {
        if (closed || flushFuture?.isDone == false) return
        flushFuture = executor.schedule(::flushSafely, FLUSH_MS, TimeUnit.MILLISECONDS)
    }

    private fun flush(reloadAfter: Boolean): Boolean {
        val persisted = synchronized(pendingLock) {
            val batch = if (pending.isEmpty()) emptyList() else pending.toList().also { pending.clear() }
            if (batch.isEmpty()) return@synchronized true
            runCatching {
                // Keep configure() behind the small five-minute write/prune transaction. Otherwise
                // a source switch can overtake this snapshot and make active-first retention prune
                // the partition that has just become current.
                store.recordAmbientHistory(batch, wallClockMs(), contextId, sourceId)
                true
            }.getOrElse {
                Log.w(TAG, "ambient history write failed", it)
                pending.addAll(0, batch.takeLast(MAX_PENDING))
                while (pending.size > MAX_PENDING) pending.removeAt(0)
                scheduleFlushLocked()
                false
            }
        }
        if (reloadAfter) reloadCacheFromStore("ambient history refresh failed")
        return persisted
    }

    fun closeAndJoin(timeoutMs: Long = CLOSE_TIMEOUT_MS): Boolean {
        if (closed) return executor.isTerminated
        synchronized(pendingLock) {
            flushFuture?.cancel(false)
            flushFuture = null
            pending += accumulator.drain()
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        val flushed = runCatching {
            executor.submit { flush(reloadAfter = false) }
                .get(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            true
        }.onFailure { Log.w(TAG, "ambient history close flush failed", it) }.getOrDefault(false)
        closed = true
        executor.shutdownNow()
        val remainingNanos = (deadline - System.nanoTime()).coerceAtLeast(0L)
        val drained = runCatching { executor.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS) }
            .getOrDefault(false)
        val storeClosed = if (!storeOwner.isInitialized()) true else if (!drained) false else {
            runCatching { store.close(); true }
                .onFailure { Log.w(TAG, "ambient history store close failed", it) }
                .getOrDefault(false)
        }
        return flushed && drained && storeClosed
    }

    override fun close() { closeAndJoin() }

    companion object {
        private const val TAG = "ha-paneld/ambient-history"
        private const val FLUSH_MS = 5L * 60_000L
        private const val CLOSE_TIMEOUT_MS = 3_000L
        private const val MAX_PENDING = 24
        private const val RESET_KEY = "ambient_reset_minute:"
        private const val NOT_READ = Long.MIN_VALUE
        private val EMPTY = Snapshot(emptyList(), NOT_READ)
        /** Twice the flush interval: an active source re-reads at every flush, well inside it. */
        private const val CLOCK_STEP_MINUTES = 2L * FLUSH_MS / AMBIENT_MINUTE_MS
    }
}
