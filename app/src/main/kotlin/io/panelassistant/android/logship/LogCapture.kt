package io.panelassistant.android.logship

import android.util.Log
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCostOutcome
import io.panelassistant.android.metrics.FeatureCostRegistry
import io.panelassistant.android.metrics.FeatureCosts
import io.panelassistant.android.util.BoundedLaunchGate
import io.panelassistant.android.util.HelperIdentities
import io.panelassistant.android.util.HelperLogcatOpenResult
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.runBoundedLaunch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.LocalDateTime
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.math.min

/** One redacted native log event, retaining the device's event time and Android priority. */
data class LogCaptureRecord(
    val timestamp: String,
    val priority: Int,
    val tag: String,
    val pid: Int,
    val message: String,
)

/**
 * Shared, demand-driven logcat capture. ONE subprocess and ONE redaction pass feed every consumer —
 * the remote [LogShipper] and any live viewers on the `:8888` Logs tab — plus a bounded ring of
 * recent lines so a viewer that attaches while capture is already running gets instant backlog.
 *
 * Runs only while it has subscribers (idle-stop): with log shipping off and no viewer connected
 * there is no logcat subprocess at all. Two sources exist as separate instances:
 *  - [app]: ha-paneld's own-process logcat (its `Log.*` output + the Ktor SLF4J lines) —
 *    own-uid, so readable with no `READ_LOGS` permission and no root.
 *  - [system]: full system logcat through the authenticated helper; unavailable without its LOGCAT capability.
 *  - [webView]: the dashboard WebView's JavaScript console, read over the CDP relay by an in-process
 *    [lineStream] instead of a subprocess (see [WebViewConsoleStream]).
 *
 * Every line is [redact]ed for tokens / passwords / URL secrets as it is captured, so both the
 * remote sink AND the local browser view only ever see scrubbed lines.
 */
class LogCapture(
    private val scope: CoroutineScope,
    /** Streaming subprocess argv (long-lived `logcat` follow). */
    private val streamCmd: List<String>,
    /** One-shot dump argv for [dump] — backlog prefill when the stream isn't already running. */
    private val dumpCmd: (Int) -> List<String>,
    private val maxViewers: Int = MAX_VIEWERS,
    private val dumpTimeoutMs: Long = DUMP_TIMEOUT_MS,
    private val dumpMaxBytes: Int = DUMP_MAX_BYTES,
    private val processStarter: (List<String>) -> Process = { command ->
        ProcessBuilder(command).redirectErrorStream(true).start()
    },
    private val featureCosts: FeatureCostRegistry = FeatureCosts.registry,
    /**
     * In-process producer used instead of [streamCmd] when set. It runs while the capture has
     * subscribers and hands each raw line to its callback; the line is then redacted and fanned out
     * exactly like a logcat line. There is no dump for such a source: backlog is the ring alone.
     */
    private val lineStream: (suspend (emit: (String) -> Unit) -> Unit)? = null,
    /** `-v long -v printable` escapes message newlines; only the blank footer separates entries. */
    private val longLogcatRecords: Boolean = false,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val timeZone: () -> TimeZone = TimeZone::getDefault,
    private val restartBaseMs: Long = BACKOFF_MS,
    private val restartMaxMs: Long = BACKOFF_MAX_MS,
    /** Raw long-format backlog lines from the helper; when set it is the only dump source. */
    private val helperDump: ((Int) -> List<String>)? = null,
    private val knownNoise: () -> Set<String> = { emptySet() },
    private val noiseSummaryIntervalMs: Long = 60_000L,
    private val warningLogger: (String) -> Unit = { Log.w(TAG, it); Unit },
    /** Where the capture loop runs; defaults to IO for blocking log sources. */
    private val captureContext: CoroutineContext = Dispatchers.IO,
) {
    init {
        require(maxViewers > 0) { "maxViewers must be positive" }
        require(dumpTimeoutMs > 0) { "dumpTimeoutMs must be positive" }
        require(dumpMaxBytes > 0) { "dumpMaxBytes must be positive" }
        require(noiseSummaryIntervalMs > 0) { "noiseSummaryIntervalMs must be positive" }
    }

    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val rawListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val ring = ArrayDeque<String>(RING_CAP)
    private val rawRing = ArrayDeque<String>(RING_CAP)
    private val noise = LogNoise(::renderRecord)
    private var restartWarning: String? = null
    private var restartRepeats = 0L
    private var restartReported = 0L
    private var dumpFlight: DumpFlight? = null
    private var dumpProcess: Process? = null
    private val dumpLaunchGate = BoundedLaunchGate()
    private var activeViewers = 0

    // Each start() gets its own Run so a stop→start race can never orphan the new subprocess.
    internal class Run {
        @Volatile var job: Job? = null
        @Volatile var proc: Process? = null
        private var cancelled = false

        fun attach(candidate: Process): Boolean = synchronized(this) {
            if (cancelled) {
                candidate.destroy()
                false
            } else {
                proc = candidate
                true
            }
        }

        fun detach(candidate: Process) = synchronized(this) {
            if (proc === candidate) proc = null
        }

        fun cancel() = synchronized(this) {
            cancelled = true
            job?.cancel()
            runCatching { proc?.destroy() }   // unblocks the reader parked in readLine()
            proc = null
        }
    }
    private var run: Run? = null
    private val emitted = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var closed = false

    /** Admission is separate from [subscribe]: remote shipping is not a browser viewer and must not
     * consume the small interactive-stream budget. */
    sealed class ViewerAdmission {
        class Accepted internal constructor(val lease: AutoCloseable) : ViewerAdmission()
        data object CapacityExceeded : ViewerAdmission()
        data object Unavailable : ViewerAdmission()
    }

    private class DumpFlight {
        private val done = CountDownLatch(1)
        private val completed = AtomicBoolean(false)
        @Volatile private var value: List<String> = emptyList()

        fun complete(result: List<String>) {
            if (completed.compareAndSet(false, true)) {
                value = result
                done.countDown()
            }
        }

        fun await(timeoutMs: Long): List<String> =
            if (done.await(timeoutMs, TimeUnit.MILLISECONDS)) value else emptyList()

        fun isDone(): Boolean = done.count == 0L
    }

    internal fun activeRun(): Run? = synchronized(this) { run }

    /** Reserve one live-viewer slot. The returned lease is idempotent so every route exit path can
     * release it defensively. */
    fun admitViewer(): ViewerAdmission = synchronized(this) {
        if (closed) return ViewerAdmission.Unavailable
        if (activeViewers >= maxViewers) return ViewerAdmission.CapacityExceeded
        activeViewers++
        val released = AtomicBoolean(false)
        ViewerAdmission.Accepted(AutoCloseable {
            if (released.compareAndSet(false, true)) {
                synchronized(this) {
                    check(activeViewers > 0) { "viewer admission underflow" }
                    activeViewers--
                    if (activeViewers == 0 && dumpFlight?.isDone() == true) dumpFlight = null
                }
            }
        })
    }

    /** Register [listener] for every future (redacted) line; starts the capture if it's the first
     *  consumer. Close the returned handle to detach — the last detach stops the subprocess. */
    fun subscribe(listener: (String) -> Unit): AutoCloseable = subscribe(false, listener)

    /** Raw means uncollapsed, still redacted; it shares the producer and viewer budget. */
    fun subscribe(raw: Boolean, listener: (String) -> Unit): AutoCloseable {
        val selected = if (raw) rawListeners else listeners
        synchronized(this) {
            if (closed) return AutoCloseable {}
            selected.add(listener)
            if (run == null) start()
        }
        return AutoCloseable {
            synchronized(this) {
                selected.remove(listener)
                if (listeners.isEmpty() && rawListeners.isEmpty()) stop()
            }
        }
    }

    /** Structured events from the same capture and redaction pass as the raw viewer and shipper.
     * Banners, malformed headers and standalone continuation lines have no native event metadata. */
    fun subscribeRecords(listener: (LogCaptureRecord) -> Unit): AutoCloseable = subscribe { line ->
        parseRecord(line)?.let(listener)
    }

    private fun parseRecord(line: String): LogCaptureRecord? = runCatching {
        if (longLogcatRecords) {
            val headerEnd = line.indexOf('\n')
            if (headerEnd < 0) return null
            val match = LONG_HEADER.matchEntire(line.substring(0, headerEnd)) ?: return null
            val (seconds, fraction, pid, priority, tag) = match.destructured
            LogCaptureRecord(
                Instant.ofEpochSecond(seconds.toLong(), fraction.padEnd(9, '0').toLong()).toString(),
                priorityValue(priority), tag.trim(), pid.toInt(), line.substring(headerEnd + 1),
            )
        } else {
            val match = THREADTIME.matchEntire(line) ?: return null
            val (month, day, hour, minute, second, fraction, pid, priority, tag, message) = match.destructured
            val now = Instant.ofEpochMilli(wallMillis())
            val zone = timeZone().toZoneId()
            val year = now.atZone(zone).year
            // Threadtime omits the year. Capture can straddle midnight on New Year's Eve, so choose
            // the valid adjacent-year date nearest capture time in the device's timezone.
            val timestamp = (year - 1..year + 1).mapNotNull { candidate ->
                runCatching {
                    LocalDateTime.of(candidate, month.toInt(), day.toInt(), hour.toInt(),
                        minute.toInt(), second.toInt(), fraction.padEnd(9, '0').toInt())
                        .atZone(zone).toInstant()
                }.getOrNull()
            }.minByOrNull { kotlin.math.abs(it.toEpochMilli() - now.toEpochMilli()) } ?: return null
            LogCaptureRecord(timestamp.toString(), priorityValue(priority), tag.trim(), pid.toInt(), message)
        }
    }.getOrNull()

    /** The buffered recent lines (already redacted) — instant backlog while capture is running. */
    fun snapshot(raw: Boolean = false): List<String> = synchronized(ring) { (if (raw) rawRing else ring).toList() }

    /** Backlog for a new viewer. Concurrent viewers that all observe an empty ring share one bounded
     * process rather than launching a dump apiece. */
    fun initialBacklog(lines: Int = DUMP_LINES, raw: Boolean = false): List<String> =
        snapshot(raw).ifEmpty { if (!raw && snapshot(true).isNotEmpty()) emptyList() else dump(lines, raw) }

    /** One-shot dump of the last [lines] log lines (redacted). A single flight is shared by all
     * callers, output is capped before decoding, and a wedged command is forcibly terminated. */
    fun dump(lines: Int = DUMP_LINES, raw: Boolean = false): List<String> {
        if (lines <= 0 || (helperDump == null && lineStream != null)) return emptyList()
        val (flight, owner) = synchronized(this) {
            if (closed) return emptyList()
            val current = dumpFlight
            if (current != null) current to false
            else DumpFlight().also { dumpFlight = it } to true
        }
        if (!owner) return projectDump(flight.await(dumpTimeoutMs + DUMP_CLEANUP_GRACE_MS), raw)

        val cost = featureCosts.beginSynchronous(FeatureCostOperation.LOG_CAPTURE_BATCH)
        var outcome = FeatureCostOutcome.SUCCESS
        var result: List<String> = emptyList()
        try {
            result = runDump(lines)
        } catch (_: Exception) {
            outcome = FeatureCostOutcome.FAILURE
        } finally {
            featureCosts.finishSynchronous(
                FeatureCostOperation.LOG_CAPTURE_BATCH,
                cost,
                outcome = outcome,
                workUnits = result.size.toLong(),
                workBytes = if (featureCosts.recordingEnabled) {
                    boundedUtf8Bytes(result, CAPTURE_WORK_BYTES_MAX)
                } else {
                    0L
                },
            )
        }
        flight.complete(result)
        synchronized(this) {
            // Retain the completed flight while this cohort still has admitted viewers and the live
            // ring is empty. A viewer scheduled just after process exit still receives the same dump
            // instead of launching a second command in the response-before-subscribe gap.
            if (dumpFlight === flight && (activeViewers == 0 || synchronized(ring) { ring.isNotEmpty() })) {
                dumpFlight = null
            }
        }
        return projectDump(result, raw)
    }

    private fun projectDump(lines: List<String>, raw: Boolean): List<String> {
        if (raw) return lines
        val aggregate = LogNoise(::renderRecord)
        val rules = knownNoise()
        return lines.flatMap { aggregate.accept(it, parseRecord(it), rules) } + aggregate.flush()
    }

    private fun runDump(lines: Int): List<String> {
        helperDump?.let { source -> return LongLogcatRecords.collect(source(lines), ::redact).takeLast(lines) }
        val deadline = MonotonicDeadline(dumpTimeoutMs)
        // Bound process creation itself. A starter that ignores interruption retains its lease;
        // a process returned after abandonment is destroyed before the collector can read it.
        val p = runBoundedLaunch(
            deadline = deadline,
            threadName = "ha-paneld-log-dump-launch",
            gate = dumpLaunchGate,
            launch = { processStarter(dumpCmd(lines)) },
            destroy = { it.destroyForcibly() },
            consume = { it },
        ) ?: return emptyList()
        val admitted = synchronized(this) {
            if (closed) false else {
                dumpProcess = p
                true
            }
        }
        if (!admitted) {
            runCatching { p.destroyForcibly() }
            return emptyList()
        }

        val output = ByteArrayOutputStream(min(dumpMaxBytes, 8 * 1024))
        val readerDone = CountDownLatch(1)
        val reader = thread(name = "ha-paneld-log-dump", isDaemon = true) {
            try {
                p.inputStream.use { input ->
                    val buffer = ByteArray(4 * 1024)
                    var remaining = dumpMaxBytes
                    while (remaining > 0) {
                        val read = input.read(buffer, 0, min(buffer.size, remaining))
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                    // Stop a producer as soon as the output budget is exhausted; otherwise it can
                    // block forever on a full pipe while the caller waits for process exit.
                    if (remaining == 0) runCatching { p.destroyForcibly() }
                }
            } catch (_: IOException) {
                // Closing and interrupting a blocked pipe is the normal bounded-cleanup path. In
                // particular, Android's logcat wrapper may surface that interruption as an
                // InterruptedIOException; never let a teardown race crash the application process.
            } finally {
                readerDone.countDown()
            }
        }

        try {
            val remainingMs = deadline.remainingMs()
            if (remainingMs <= 0L || !p.waitFor(remainingMs, TimeUnit.MILLISECONDS)) {
                runCatching { p.destroy() }
                if (!p.waitFor(DUMP_DESTROY_GRACE_MS, TimeUnit.MILLISECONDS)) {
                    runCatching { p.destroyForcibly() }
                }
            }
            if (!readerDone.await(DUMP_READER_GRACE_MS, TimeUnit.MILLISECONDS)) {
                runCatching { p.inputStream.close() }
                reader.interrupt()
                readerDone.await(DUMP_READER_GRACE_MS, TimeUnit.MILLISECONDS)
            }
            val text = output.toByteArray().toString(Charsets.UTF_8)
            if (longLogcatRecords) {
                val records = ArrayList<String>()
                val reader = LongLogcatRecords { records += redact(it) }
                // A byte cap or timeout can end after any byte. Ignore the last unterminated
                // physical line and require the long-format blank footer before emitting a record.
                text.substringBeforeLast('\n', "").lineSequence().forEach(reader::accept)
                return records.takeLast(lines)
            }
            return text.lineSequence().map(::redact).toList()
                .dropLastWhile(String::isEmpty).takeLast(lines)
        } finally {
            synchronized(this) {
                if (dumpProcess === p) dumpProcess = null
            }
            runCatching { p.destroyForcibly() }
        }
    }

    /** Permanently close this service-owned capture and destroy a blocked streaming subprocess. */
    fun close() = synchronized(this) {
        if (closed) return@synchronized
        closed = true
        listeners.clear()
        rawListeners.clear()
        dumpFlight?.complete(emptyList())
        runCatching { dumpProcess?.destroyForcibly() }
        dumpProcess = null
        stop()
    }

    private fun start() {
        val r = Run()
        run = r
        val producer = lineStream
        r.job = scope.launch(captureContext) {
            val summaries = launch {
                while (isActive) {
                    delay(noiseSummaryIntervalMs)
                    flushNoise(r)
                }
            }
            try {
                var failures = 0
                while (isActive) {
                    val emittedBefore = emitted.get()
                    var failure: String? = null
                    try {
                        val records = if (longLogcatRecords) LongLogcatRecords { emit(r, redact(it)) } else null
                        if (producer != null) {
                            producer { line ->
                                if (records != null) records.accept(line) else emit(r, redact(line))
                            }
                        } else {
                            val p = processStarter(streamCmd)
                            if (!r.attach(p)) break
                            try {
                                p.inputStream.bufferedReader().use { reader ->
                                    while (isActive) {
                                        val line = reader.readLine() ?: break
                                        if (records != null) records.accept(line)
                                        else if (featureCosts.recordingEnabled) captureAvailableBatch(r, reader, line)
                                        else emit(r, redact(line))
                                    }
                                }
                            } finally {
                                r.detach(p)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failure = "capture restart: ${e.message}"
                    }
                    // Output ends the previous outage, even when the source fails again on this pass.
                    if (emitted.get() != emittedBefore) {
                        failures = 0
                        restartRecovered(r)
                    }
                    failure?.let { warnRestart(r, it) }
                    val wait = min(restartBaseMs shl min(failures, 20), restartMaxMs)
                    failures++
                    if (isActive) delay(wait)
                }
            } finally {
                summaries.cancel()
            }
        }
    }

    private fun stop() {
        run?.cancel()
        run = null
        noise.flush()
        flushRestartWarning(final = true)
        restartWarning = null
        synchronized(ring) { ring.clear(); rawRing.clear() }
    }

    /**
     * Redact and fan out one bounded batch. The first blocking read happens before this method, then
     * only already-buffered lines are drained so the measurement never counts idle logcat wait time.
     */
    private fun captureAvailableBatch(source: Run, reader: java.io.BufferedReader, firstLine: String) {
        val cost = featureCosts.beginSynchronous(FeatureCostOperation.LOG_CAPTURE_BATCH)
        var outcome = FeatureCostOutcome.SUCCESS
        var workUnits = 0L
        var workBytes = 0L
        try {
            var line = firstLine
            while (true) {
                val redacted = redact(line)
                emit(source, redacted)
                workUnits++
                if (featureCosts.recordingEnabled) {
                    workBytes = boundedAdd(
                        workBytes,
                        boundedUtf8Bytes(redacted, CAPTURE_WORK_BYTES_MAX - workBytes),
                        CAPTURE_WORK_BYTES_MAX,
                    )
                }
                if (workUnits >= CAPTURE_BATCH_MAX || !reader.ready()) break
                line = reader.readLine() ?: break
            }
        } catch (failure: Exception) {
            outcome = FeatureCostOutcome.FAILURE
            throw failure
        } finally {
            featureCosts.finishSynchronous(
                FeatureCostOperation.LOG_CAPTURE_BATCH,
                cost,
                outcome = outcome,
                workUnits = workUnits,
                workBytes = workBytes,
            )
        }
    }

    internal fun emit(source: Run, line: String) {
        val (targets, rawTargets, lines) = synchronized(this) {
            // A process can produce one final buffered line after destroy(). Never let that line cross a
            // stop→start boundary into the replacement generation's ring or listeners.
            if (closed || run !== source) return
            emitted.incrementAndGet()
            val filtered = noise.accept(line, parseRecord(line), knownNoise())
            synchronized(ring) {
                addToRing(rawRing, line)
                filtered.forEach { addToRing(ring, it) }
            }
            if (dumpFlight?.isDone() == true) dumpFlight = null
            Triple(listeners.toList(), rawListeners.toList(), filtered)
        }
        for (listener in rawTargets) runCatching { listener(line) }
        for (output in lines) for (listener in targets) runCatching { listener(output) }
    }

    private fun addToRing(target: ArrayDeque<String>, line: String) {
        if (target.size >= RING_CAP) target.removeFirst()
        target.addLast(line)
    }

    private fun flushNoise(source: Run) {
        val (targets, lines) = synchronized(this) {
            if (closed || run !== source) return
            val lines = noise.flush()
            synchronized(ring) { lines.forEach { addToRing(ring, it) } }
            flushRestartWarning()
            listeners.toList() to lines
        }
        for (line in lines) for (listener in targets) runCatching { listener(line) }
    }

    private fun warnRestart(source: Run, message: String) = synchronized(this) {
        if (closed || run !== source) return@synchronized
        if (restartWarning == message) restartRepeats++ else {
            flushRestartWarning(final = true)
            restartWarning = message
            warningLogger(message)
        }
    }

    private fun restartRecovered(source: Run) = synchronized(this) {
        if (closed || run !== source || restartWarning == null) return@synchronized
        flushRestartWarning(final = true)
        restartWarning = null
    }

    /** Report at most when the count doubles, with the final total before moving to a new outage. */
    private fun flushRestartWarning(final: Boolean = false) {
        if (restartRepeats > restartReported && (final || restartRepeats >= 2 * restartReported)) {
            warningLogger("$restartWarning (repeated $restartRepeats times)")
            restartReported = restartRepeats
        }
        if (final) {
            restartRepeats = 0
            restartReported = 0
        }
    }

    private fun renderRecord(record: LogCaptureRecord): String {
        val instant = Instant.ofEpochMilli(wallMillis())
        val letter = "VDIWEF".getOrElse(record.priority - 2) { 'I' }
        return if (longLogcatRecords) {
            "[ ${instant.epochSecond}.${instant.nano.toString().padStart(9, '0')}  ${record.pid}: 0 $letter/${record.tag} ]\n${record.message}"
        } else {
            val stamp = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)
                .withZone(timeZone().toZoneId()).format(instant)
            "$stamp  ${record.pid}  0 $letter ${record.tag}: ${record.message}"
        }
    }

    companion object {
        private val THREADTIME = Regex("""^(\d{2})-(\d{2})\s+(\d{2}):(\d{2}):(\d{2})\.(\d{1,9})\s+(\d+)\s+\d+\s+([VDIWEF])\s+([^:]+): ?(.*)$""", RegexOption.DOT_MATCHES_ALL)
        private val LONG_HEADER = Regex("""^\[\s*(\d+)\.(\d{1,9})\s+(\d+):\s*\d+\s+([VDIWEF])/([^\]]+)\s*]$""")
        private fun priorityValue(letter: String): Int = "VDIWEF".indexOf(letter) + 2

        private const val TAG = "ha-paneld/logcap"
        private const val RING_CAP = 400
        private const val DUMP_LINES = 300
        private const val BACKOFF_MS = 2_000L
        private const val BACKOFF_MAX_MS = 60_000L
        private const val MAX_VIEWERS = 4
        private const val DUMP_TIMEOUT_MS = 3_000L
        private const val DUMP_MAX_BYTES = 256 * 1024
        private const val DUMP_DESTROY_GRACE_MS = 100L
        private const val DUMP_READER_GRACE_MS = 250L
        private const val DUMP_CLEANUP_GRACE_MS = 1_000L
        private const val CAPTURE_BATCH_MAX = 64L
        private const val CAPTURE_WORK_BYTES_MAX = 4L * 1024 * 1024

        /** Own-process logcat — no `READ_LOGS` / root. `-T 1` starts at "now" so a restart doesn't
         *  replay the whole ring buffer into the shipper. */
        fun app(scope: CoroutineScope, knownNoise: () -> Set<String> = { emptySet() }) = LogCapture(
            scope,
            listOf("logcat", "-v", "threadtime", "-T", "1", "*:V"),
            { n -> listOf("logcat", "-v", "threadtime", "-d", "-t", "$n", "*:V") },
            knownNoise = knownNoise,
        )

        /** Full system logcat through the authenticated helper's `LOGCAT` stream only. Missing or
         *  unsupported helpers leave this source unavailable; retries back off without starting su.
         *  `printable` escapes message newlines so only the `long` footer has a blank physical line;
         *  embedded blank lines in exceptions cannot be mistaken for record boundaries. */
        fun system(
            scope: CoroutineScope,
            helperLines: suspend (emit: (String) -> Unit) -> Unit,
            helperDump: ((Int) -> List<String>)? = null,
            processStarter: (List<String>) -> Process = { command ->
                ProcessBuilder(command).redirectErrorStream(true).start()
            },
            knownNoise: () -> Set<String> = { emptySet() },
        ) = LogCapture(
            scope,
            streamCmd = emptyList(),
            dumpCmd = { emptyList() },
            processStarter = processStarter,
            lineStream = helperLines,
            longLogcatRecords = true,
            helperDump = helperDump,
            knownNoise = knownNoise,
        )

        /** Dashboard WebView console over the CDP relay. [enabled] keeps it idle unless log shipping is
         *  configured; it never starts the relay itself. */
        fun webView(scope: CoroutineScope, enabled: () -> Boolean) = LogCapture(
            scope,
            streamCmd = emptyList(),
            dumpCmd = { emptyList() },
            lineStream = WebViewConsoleStream(enabled)::run,
        )

        /**
         * The system source's producer over the helper's `LOGCAT` stream. A connection failure is retried
         * with the capture's backoff. A helper that refuses `LOGCAT` keeps refusing, so after the one warning
         * this producer opens nothing until a session of this process reads another `VERSION` reply; the app
         * source keeps shipping meanwhile. A refusal is kept only when it names its helper and no other helper
         * answered any session while it was asked; otherwise it is retried with the backoff.
         */
        internal fun helperLines(
            open: () -> HelperLogcatOpenResult,
            identities: HelperIdentities,
            refusal: HelperRefusal = HelperRefusal(),
        ): suspend (emit: (String) -> Unit) -> Unit = producer@{ emit ->
            refusal.refused.get()?.let { (helper, mark) ->
                identities.seen.first { identities.since(mark).replies?.any { it != helper } ?: true }
            }
            val opened = refusal.asking.withLock {
                val held = refusal.refused.get()
                if (held != null && identities.since(held.mark).replies?.all { it == held.helper } == true) null
                else {
                    val asked = identities.seen.value
                    open().also { result ->
                        when (result) {
                            is HelperLogcatOpenResult.Unsupported -> {
                                // The mark comes from the same read, so a reply landing after it ends the refusal.
                                val during = identities.since(asked)
                                refusal.refused.set(
                                    if (result.identity != null && during.replies?.all { it == result.identity } == true) {
                                        HelperRefusal.Refused(result.identity, during.mark)
                                    } else null,
                                )
                            }
                            is HelperLogcatOpenResult.Open -> refusal.refused.set(null)
                            HelperLogcatOpenResult.Failed -> Unit
                        }
                    }
                }
            } ?: return@producer
            when (opened) {
                is HelperLogcatOpenResult.Open -> opened.stream.use { stream ->
                    while (currentCoroutineContext().isActive) {
                        val line = try {
                            stream.readLine()
                        } catch (_: SocketTimeoutException) {
                            continue // bounded idle read lets cancellation close the helper socket
                        } ?: break
                        emit(line)
                    }
                }
                is HelperLogcatOpenResult.Unsupported ->
                    error("helper LOGCAT unsupported; system capture waits for another helper")
                HelperLogcatOpenResult.Failed -> error("helper LOGCAT unavailable")
            }
        }

        // Conservative redaction — strip the obvious secret shapes before a line reaches ANY consumer
        // (remote sink or browser view).
        private val REDACTIONS: List<Pair<Regex, String>> = listOf(
            Regex("""(?i)(authorization:\s*bearer\s+)\S+""") to "$1***",
            // Mask a quoted value through its unescaped closing quote or the end of a truncated record.
            // Possessive repeats keep long messages from using one stack frame per character.
            Regex("""(?i)\b(password|passwd|pwd|secret|api[_-]?key|access[_-]?token|token)(["']?(?:\s*[=:]\s*|\s+))("(?:[^"\\]|\\[\s\S]?)*+(?:"|$)|'(?:[^'\\]|\\[\s\S]?)*+(?:'|$))""")
                to "$1$2***",
            // Value bounded by [^\s&]+ (not \S+) so it stops at the next URL query param / whitespace,
            // redacting only the secret rather than eating the rest of the line.
            Regex("""(?i)\b(password|passwd|pwd|secret|api[_-]?key|access[_-]?token|token)(["'=:\s]+)[^\s&]+""")
                to "$1$2***",
            // Home Assistant long-lived tokens / JWTs.
            Regex("""\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{6,}""") to "***jwt***",
            // Secrets carried in URL query strings.
            Regex("""(?i)([?&](?:token|auth|access_token|api_key|key|password)=)[^&\s"]+""") to "$1***",
            // Credentials embedded in a URL's authority (`scheme://user:pass@host`).
            Regex("""(?i)\b([a-z][a-z0-9+.\-]*://)[^/\s:@]+:[^/\s@]+@""") to "$1***@",
        )

        /** Apply [REDACTIONS] in sequence. Public for unit testing. */
        fun redact(line: String): String {
            var s = line
            for ((re, repl) in REDACTIONS) s = re.replace(s, repl)
            return s
        }
    }
}

/**
 * Which helper refused a capability, kept for the process: a service restarted in the same process builds a new
 * producer, and must not ask the same helper again. [asking] lets one pass ask at a time, since a capture stopped
 * and started at once can overlap the earlier pass's blocking open.
 */
internal class HelperRefusal {
    /** The refusing helper's `VERSION` reply and the [HelperIdentities.seen] mark when its refusal was kept. */
    data class Refused(val helper: String, val mark: Long)
    val refused = AtomicReference<Refused?>(null)
    val asking = Mutex()

    companion object {
        val logcat = HelperRefusal()
    }
}

/** `logcat -v long -v printable` separates complete native entries with an empty line. */
private class LongLogcatRecords(private val emit: (String) -> Unit) {
    companion object {
        fun collect(lines: List<String>, transform: (String) -> String): List<String> {
            val records = ArrayList<String>()
            LongLogcatRecords { records += transform(it) }.also { reader -> lines.forEach(reader::accept) }
            return records
        }
    }

    private val entry = StringBuilder()

    fun accept(line: String) {
        if (line.startsWith("--------- beginning of ")) return // logcat buffer banner, not an entry
        if (line.isEmpty()) {
            finish()
        } else {
            if (entry.isNotEmpty()) entry.append('\n')
            entry.append(line)
        }
    }

    fun finish() {
        if (entry.isNotEmpty()) {
            emit(decodePrintableLogcatRecord(entry.toString()))
            entry.setLength(0)
        }
    }
}

/** Decode AOSP printable's C escapes in the message, before whitespace-sensitive redaction. */
private fun decodePrintableLogcatRecord(record: String): String {
    val start = record.indexOf('\n') + 1
    if (start == 0) return record
    val decoded = StringBuilder(record.length).append(record, 0, start)
    var index = start
    while (index < record.length) {
        // Some Android logcat builds print embedded newlines as hex, not C-style \n.
        if (record.regionMatches(index, "\\x0A", 0, 4, ignoreCase = true)) {
            decoded.append('\n')
            index += 4
            continue
        }
        val escaped = if (record[index] == '\\') record.getOrNull(index + 1) else null
        val value = when (escaped) {
            '\\' -> '\\'
            'a' -> '\u0007'
            'b' -> '\b'
            't' -> '\t'
            'n' -> '\n'
            'v' -> '\u000B'
            'f' -> '\u000C'
            'r' -> '\r'
            else -> null // Retain other escapes as their lossless printable text.
        }
        if (value != null) {
            decoded.append(value)
            index += 2
        } else {
            decoded.append(record[index++])
        }
    }
    return decoded.toString()
}

/** Exact UTF-8 length without allocating an encoded copy; stops once [limit] bytes are reached. */
internal fun boundedUtf8Bytes(value: String, limit: Long): Long {
    if (limit <= 0L) return 0L
    var bytes = 0L
    var index = 0
    while (index < value.length && bytes < limit) {
        val ch = value[index]
        val width = when {
            ch.code < 0x80 -> 1
            ch.code < 0x800 -> 2
            ch.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate() -> {
                index++
                4
            }
            ch.isSurrogate() -> 1
            else -> 3
        }
        bytes = boundedAdd(bytes, width.toLong(), limit)
        index++
    }
    return bytes
}

internal fun boundedUtf8Bytes(values: Iterable<String>, limit: Long): Long {
    var bytes = 0L
    for (value in values) {
        bytes = boundedAdd(bytes, boundedUtf8Bytes(value, limit - bytes), limit)
        if (bytes >= limit) break
    }
    return bytes
}

internal fun boundedAdd(current: Long, delta: Long, limit: Long): Long =
    if (current >= limit || delta >= limit - current) limit else current + delta
