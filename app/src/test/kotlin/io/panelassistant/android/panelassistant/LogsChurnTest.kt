package io.panelassistant.android.panelassistant

import io.panelassistant.android.Churn
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.state.SyncLog
import io.panelassistant.android.util.HelperIdentities
import io.panelassistant.android.util.HelperLogcatOpenResult
import io.panelassistant.android.util.HelperLogcatStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Months of log capture and delivery: whatever happens to a cycle, the next one starts from the same level. */
@OptIn(ExperimentalCoroutinesApi::class)
class LogsChurnTest {
    /** Real child processes: read, killed, closed while starting, refused by the system, and one-shot dumps. */
    @Test fun subscribersAndDyingProcessesLeaveNothingRunning() {
        val pool = Executors.newCachedThreadPool()
        val owner = SupervisorJob()
        val processes = ConcurrentLinkedQueue<Process>()
        val refusals = AtomicInteger()
        val capture = LogCapture(
            CoroutineScope(owner), listOf("sh", "-c", "echo line; exec sleep 60"), { listOf("echo", "dumped") },
            processStarter = { command ->
                if (refusals.getAndUpdate { maxOf(0, it - 1) } > 0) throw IOException("refused")
                ProcessBuilder(command).redirectErrorStream(true).start().also(processes::add)
            },
            restartBaseMs = 1, restartMaxMs = 1, warningLogger = {}, captureContext = pool.asCoroutineDispatcher(),
        )
        val lines = Semaphore(0)
        fun awaitLine() = assertTrue("no line was captured", lines.tryAcquire(10, TimeUnit.SECONDS))
        try {
            Churn.assertFlat(
                300,
                Churn.Gauge("log processes") { settled { processes.removeAll { !it.isAlive }; processes.size.toLong() } },
                Churn.Gauge("capture jobs") { settled { jobs(owner) } },
                Churn.Gauge("listeners") { size(capture, "listeners") + size(capture, "rawListeners") },
                Churn.threads(8), Churn.openFiles(),
            ) { index ->
                if (index % 5 == 3) refusals.set(3)
                val lease = (capture.admitViewer() as LogCapture.ViewerAdmission.Accepted).lease
                if (index % 5 == 4) capture.initialBacklog().let { dumped ->
                    // A machine too busy to run the dump in time gives none.
                    assertTrue("$dumped", dumped.isEmpty() || dumped == listOf("dumped"))
                }
                lines.drainPermits()
                val subscription = capture.subscribe { lines.release() }
                val second = capture.subscribe(raw = true) { }
                if (index % 5 != 2) awaitLine()
                if (index % 5 == 1) {
                    processes.last().destroy()
                    awaitLine()
                }
                subscription.close(); second.close(); lease.close()
            }
        } finally { capture.close(); owner.cancel(); pool.shutdownNow() }
    }

    /** One subscriber for weeks, over a helper that dies, fails, refuses and is replaced. Every cycle is a day. */
    @Test fun weeksOfAnUnreliableHelperLeaveOneCapture() {
        val scheduler = TestCoroutineScheduler()
        val owner = SupervisorJob()
        val identities = HelperIdentities().apply { observed("helper") }
        var answer: HelperLogcatOpenResult = HelperLogcatOpenResult.Failed
        var opened = 0L
        var closed = 0L
        var day = 0
        val capture = LogCapture(
            CoroutineScope(owner), emptyList(), { emptyList() }, longLogcatRecords = true,
            wallMillis = { (START.toEpochDay() + day) * 86_400_000L },
            lineStream = LogCapture.helperLines({ answer.also { answer = HelperLogcatOpenResult.Failed } }, identities),
            warningLogger = {}, captureContext = StandardTestDispatcher(scheduler),
        )
        fun stream(count: Int, dies: Boolean) = HelperLogcatOpenResult.Open(object : HelperLogcatStream {
            val lines = (1..count).flatMap { listOf("[ ${1_790_000_000L + day * 86_400L}.123  123: 456 W/Example ]", "day $day line $it", "") }.iterator()
            init { opened++ }
            override fun readLine(): String? = if (lines.hasNext()) lines.next() else if (dies) throw IOException("helper died") else null
            override fun close() { closed++ }
        })
        var received = 0L
        val standing = capture.subscribeRecords { received++ }
        try {
            Churn.assertFlat(
                400,
                Churn.Gauge("listeners") { size(capture, "listeners") + size(capture, "rawListeners") },
                Churn.Gauge("capture jobs") { jobs(owner) },
                Churn.Gauge("open helper streams") { opened - closed },
                Churn.Gauge("recent lines") { (capture.snapshot().size + capture.snapshot(raw = true).size).toLong() },
                Churn.Gauge("repeated warnings") { size(capture, "noise", "counts") },
            ) { index ->
                day = index
                answer = when (index % 4) {
                    0 -> stream(count = 100, dies = false)
                    1 -> stream(count = 100, dies = true)
                    2 -> HelperLogcatOpenResult.Unsupported("helper $index").also { identities.observed("helper $index") }
                    else -> { identities.observed("replacement $index"); HelperLogcatOpenResult.Failed }
                }
                val viewer = capture.subscribe(raw = index % 2 == 0) { }
                scheduler.advanceTimeBy(600_000L)
                viewer.close()
            }
            assertTrue("the standing subscriber was not fed", received > 0 && opened > 0)
        } finally { standing.close(); capture.close(); owner.cancel() }
    }

    /** Every way a session can end, in one round that finishes with the queue delivered. */
    @Test fun sessionsThatEndEveryWayLeaveNoRecordBehind() = withPanel { panel ->
        val grant = mapOf("app" to 5, "system" to 5)
        Churn.assertFlat(200, *panel.gauges(diskAllowance = 256)) { index ->
            if (index % 50 == 0) panel.signIn(index)
            panel.connect(grant)
            panel.emit("app", 3); panel.emit("system", 1)
            assertEquals(4, panel.deliver())
            // The link drops with a batch unanswered, and records arrive while it is down.
            panel.emit("app", 2)
            assertNotNull(panel.next())
            panel.logs.disconnect()
            panel.emit("app", 5)
            panel.refuseWrites = index % 5 == 1
            panel.logs.save()
            panel.refuseWrites = false
            // Its answer is lost, then wrong, then an error.
            panel.connect(grant)
            val unanswered = checkNotNull(panel.next()).getLong("sequence")
            panel.now += 60_000L
            assertEquals("the same batch goes again", unanswered, panel.next()?.getLong("sequence"))
            panel.connect(grant)
            panel.next()
            panel.logs.result(panel.id, result = JSONObject().put("stream", "another").put("sequence", 1))
            panel.next()
            panel.logs.result(panel.id, delivered = false)
            // The grant narrows and widens with a batch in flight.
            panel.next()
            val lease = panel.logs.lease()
            assertTrue(panel.logs.regrant(lease, mapOf("app" to 6)))
            assertTrue(panel.logs.regrant(lease, grant))
            panel.acknowledge()
            // Few restarts, because each one starts new captures and would hide what the old ones still held.
            when (index % 1_000) {
                12 -> panel.restart(clean = true)
                23 -> panel.restart(clean = false) { it.appendText("{\"meta\":") }
                34 -> panel.restart(clean = false) { File(panel.directory, "compact").writeText("half a copy") }
            }
            // A Panel Assistant without reliable batches, with more records than its queue holds.
            if (index % 10 == 5) {
                panel.logs.open(grant)
                panel.emit("app", 80)
                assertNotNull(panel.next())
                panel.logs.result(panel.id, delivered = false)
                panel.logs.regrant(panel.logs.lease(), emptyMap())
            }
            panel.connect(grant)
            panel.emit("app", 1)
            assertTrue(panel.deliver() >= 1)
            panel.logs.disconnect()
            panel.logs.save()
        }
    }

    /** One session for months, with a batch always waiting for its answer across the regular saves. */
    @Test fun monthsConnectedAndDeliveringStayLevel() = withPanel { panel ->
        panel.signIn(0)
        panel.connect(mapOf("app" to 5))
        panel.emit("app", 3)
        assertNotNull(panel.next())
        // A record waiting across two saves is written, and the file is replaced when it reaches 4 MiB.
        Churn.assertFlat(800, *panel.gauges(diskAllowance = 4_300_000)) {
            panel.emit("app", 3, "x".repeat(6_000))
            repeat(2) { panel.logs.save() }
            panel.acknowledge()
            assertEquals(3, panel.next()!!.getJSONArray("records").length())
        }
    }

    /** Five-minute saves with nobody to deliver to, long after the queue is full, with restarts and power cuts. */
    @Test fun weeksOfflineStayWithinTheSpool() = withPanel { panel ->
        panel.signIn(0)
        panel.connect(mapOf("app" to 5))
        panel.logs.disconnect()
        // The file grows to its 4 MiB limit and is then replaced by the 2 MiB queue.
        Churn.assertFlat(400, *panel.gauges(diskAllowance = 2_500_000, recordAllowance = 8)) { index ->
            panel.emit("app", 8, "x".repeat(6_000))
            panel.logs.save()
            when (index % 80) {
                39 -> panel.restart(clean = true)
                79 -> panel.restart(clean = false) { it.appendText("{\"meta\":") }
            }
        }
        assertTrue("the file passed its limit", panel.directory.walk().filter(File::isFile).sumOf(File::length) <= 4_194_304L)
        panel.connect(mapOf("app" to 5))
        assertTrue("what was kept is still delivered", panel.deliver() > 300)
    }

    /** The changes shown in diagnostics. */
    @Test fun recentChangesKeepTheirNumber() {
        val changes = SyncLog()
        Churn.assertFlat(2_000, Churn.Gauge("recent changes") { changes.recent(0).size.toLong() }) { changes.record(0, "volume $it") }
    }

    /** The real sender and captures over a real directory, with the transport loop's calls made by hand. */
    private class Panel(val directory: File) {
        private val scheduler = TestCoroutineScheduler()
        private val job = SupervisorJob()
        private var captures = captures()
        var refuseWrites = false
        var logs = logs()
            private set
        var now = 0L
        var id = 0L
            private set
        private var count = 0
        private var frame: JSONObject? = null
        private var signedIn = owner(0)

        private fun captures() = listOf("app", "system").associateWith {
            LogCapture(
                CoroutineScope(job), emptyList(), { emptyList() }, lineStream = { awaitCancellation() },
                wallMillis = { START.toEpochDay() * 86_400_000L }, warningLogger = {}, captureContext = StandardTestDispatcher(scheduler),
            )
        }

        private fun logs() = PanelAssistantLogs(
            captures, { null }, 50, directory, { if (refuseWrites) throw IOException("storage full") }, Executor { it.run() },
        )

        /** Process end, with a last save or without; [damage] is what the file suffered meanwhile. */
        fun restart(clean: Boolean, damage: (File) -> Unit = {}) {
            if (clean) logs.close()
            captures.values.forEach { it.close() }
            scheduler.runCurrent()
            damage(File(directory, "journal"))
            captures = captures()
            logs = logs()
            logs.authority(signedIn)
        }

        fun signIn(index: Int) {
            signedIn = owner(index)
            logs.authority(signedIn)
        }

        fun connect(grant: Map<String, Int>) {
            now += 2_000
            logs.open(grant, logs.hello().getString("stream"))
        }

        /** Log lines dated a day apart, so the days roll over as they come. */
        fun emit(source: String, lines: Int, text: String = "") {
            val capture = captures.getValue(source)
            repeat(lines) {
                val date = MONTH_DAY.format(START.plusDays((count++ % 365).toLong()))
                capture.activeRun()?.let { run -> capture.emit(run, "$date 10:00:00.000  900  901 W Example: $count $text") }
            }
            scheduler.runCurrent()
        }

        fun next(): JSONObject? {
            now += 2_000
            frame = logs.next(++id, now, "session")
            return frame
        }

        fun acknowledge() {
            val sent = checkNotNull(frame)
            logs.result(id, result = JSONObject().put("stream", sent.getString("stream")).put("sequence", sent.getLong("sequence")))
        }

        /** Sends and acknowledges until nothing is left; the number of records delivered. */
        fun deliver(): Int = generateSequence { next()?.also { acknowledge() } }.sumOf { it.getJSONArray("records").length() }

        fun gauges(diskAllowance: Long, recordAllowance: Long = 0) = arrayOf(
            Churn.Gauge("listeners") { captures.values.sumOf { size(it, "listeners") } },
            Churn.Gauge("capture jobs") { scheduler.runCurrent(); jobs(job) },
            Churn.Gauge("staged records") { size(logs, "staged") },
            Churn.Gauge("queued records") { size(logs, "queue") },
            Churn.Gauge("spooled records", recordAllowance) { size(logs, "spool", "entries") },
            Churn.Gauge("saved ids", recordAllowance) { size(logs, "spool", "savedIds") },
            Churn.Gauge("saved state characters", 32) { size(logs, "spool", "metadata") },
            Churn.Gauge("spool files") { directory.list()!!.size.toLong() },
            Churn.Gauge("spool bytes", diskAllowance) { directory.listFiles()!!.sumOf(File::length) },
            Churn.openFiles(),
        )

        fun close() { logs.close(); captures.values.forEach { it.close() }; job.cancel() }
    }

    private fun withPanel(body: (Panel) -> Unit) {
        val directory = Files.createTempDirectory("logs-churn").toFile()
        val panel = Panel(directory)
        try { body(panel) } finally { panel.close(); directory.deleteRecursively() }
    }

    private companion object {
        val START: LocalDate = LocalDate.of(2026, 12, 24)
        val MONTH_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")

        fun owner(index: Int) = HaAuthOwner("https://ha.example", "refresh $index", "client", "")

        fun jobs(job: Job): Long = job.children.sumOf { 1 + jobs(it) }

        /** Processes and jobs end on their own threads; the lowest of a few reads counts. */
        fun settled(read: () -> Long): Long {
            var level = read()
            repeat(100) { if (level > 0) { Thread.sleep(5); level = minOf(level, read()) } }
            return level
        }

        /** The size of a private collection (or the length of a JSON object) that no production call reports. */
        fun size(owner: Any, vararg path: String): Long {
            var value: Any = owner
            for (name in path) {
                val field = value.javaClass.declaredFields.first { it.name == name || it.name == "$name\$delegate" }
                field.isAccessible = true
                value = field.get(value)!!.let { if (it is Lazy<*>) it.value!! else it }
            }
            return when (value) {
                is Collection<*> -> value.size
                is Map<*, *> -> value.size
                else -> (value as JSONObject).toString().length
            }.toLong()
        }
    }
}
