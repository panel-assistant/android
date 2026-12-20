package io.panelassistant.android.logship

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class LogCaptureNoiseTest {
    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!check()) {
            assertTrue("capture did not deliver expected output", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    // Uses only the pre-existing caller API: the base delivers all three warnings and fails.
    @Test fun repeatedWarningsReachOrdinaryConsumersOnce() {
        val release = CompletableDeferred<Unit>()
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = { emit ->
                release.await()
                repeat(3) { emit("11-07 00:00:00.000 123 123 W Example: password=private-value failed") }
                emit("11-07 00:00:00.001 123 123 I Example: complete")
                awaitCancellation()
            })
        val got = CopyOnWriteArrayList<String>()
        val sub = cap.subscribe(got::add)
        try {
            release.complete(Unit)
            await { got.any { it.endsWith("complete") } }
            assertEquals(2, got.size)
            assertFalse(got.joinToString().contains("private-value"))
        } finally { sub.close(); cap.close() }
    }

    @Test fun profileNoiseAndRepeatedWarningsShareCaptureButKeepRedactedRawAccess() {
        val release = CompletableDeferred<Unit>()
        val emitted = CompletableDeferred<Unit>()
        val starts = AtomicInteger()
        val audit = "type=1400 audit(0.0:9): avc: denied { read } for comm=\"ps\" permissive=1"
        val lines = listOf(
            "11-07 00:00:00.000 123 123 I auditd: $audit",
            "11-07 00:00:00.001 123 123 I DefaultDispatch: $audit",
            "11-07 00:00:00.002 123 123 W Example: password=private-value failed",
            "11-07 00:00:00.003 123 123 W Example: password=private-value failed",
            "11-07 00:00:00.004 123 123 W Example: password=private-value failed",
            "11-07 00:00:00.005 123 123 E auditd: $audit",
            "11-07 00:00:00.006 123 123 I auditd: ${audit.replace("permissive=1", "permissive=0")}",
            "unparsed permissive=1 password=private-value",
        )
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = { emit ->
                starts.incrementAndGet(); release.await(); lines.forEach(emit)
                emitted.complete(Unit); awaitCancellation()
            }, knownNoise = { setOf("selinux-permissive") }, noiseSummaryIntervalMs = 100)
        val normal = CopyOnWriteArrayList<String>()
        val raw = CopyOnWriteArrayList<String>()
        val records = CopyOnWriteArrayList<LogCaptureRecord>()
        val subs = listOf(cap.subscribe(normal::add), cap.subscribe(true, raw::add), cap.subscribeRecords(records::add))
        try {
            release.complete(Unit)
            // A summary interval can end mid-burst. It then splits a count across two summaries, and a repeat
            // after it is a new first warning, so the test checks that every record is accounted for.
            fun collapsed(reason: String) = Regex("""${Regex.escape(reason)}: collapsed (\d+) records""")
                .let { r -> normal.sumOf { r.find(it)?.groupValues?.get(1)?.toInt() ?: 0 } }
            val warning = "repeated warning from Example"
            val immediate = { normal.count { it.contains("W Example:") } }
            val summaries = { normal.count { it.contains("collapsed") } }
            await {
                emitted.isCompleted && collapsed("selinux-permissive") == 2 && immediate() + collapsed(warning) == 3 &&
                    records.count { it.tag == "ha-paneld/log-noise" } == summaries()
            }
            assertEquals(1, starts.get())
            assertEquals(lines.map(LogCapture::redact), raw.toList())
            assertEquals(raw.toList(), cap.initialBacklog(raw = true))
            assertEquals(normal.toList(), cap.initialBacklog())
            assertTrue("the first warning is immediate", immediate() >= 1)
            assertTrue("repeats are collapsed", collapsed(warning) >= 1)
            assertTrue(normal.any { it.contains("E auditd:") })
            assertTrue(normal.any { it.contains("permissive=0") })
            assertTrue(normal.any { it.startsWith("unparsed") })
            assertFalse((raw + normal).joinToString().contains("private-value"))
        } finally { subs.forEach { it.close() }; cap.close() }
    }

    @Test fun unselectedProfileKeepsAuditsAndRestartWarningsUseFirstPlusCount() {
        val warnings = CopyOnWriteArrayList<String>()
        val attempts = AtomicInteger()
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = { emit ->
                if (attempts.incrementAndGet() == 1) {
                    emit("11-07 00:00:00.000 123 123 I auditd: type=1400 audit(0.0:9): avc: denied { read } permissive=1")
                }
                throw IOException("helper offline")
            }, restartBaseMs = 10, restartMaxMs = 10, noiseSummaryIntervalMs = 150,
            warningLogger = warnings::add)
        val got = CopyOnWriteArrayList<String>()
        val sub = cap.subscribe(got::add)
        try {
            await { warnings.any { it.contains("repeated") } }
            assertTrue(attempts.get() > warnings.size)
            assertEquals(1, warnings.count { !it.contains("repeated") })
            assertEquals(1, got.count { it.contains("permissive=1") })
        } finally { sub.close(); cap.close() }
    }

    /** Codec2's buffer-pool counters (captured from a panel, 2026-12-02) reach consumers as one summary a minute. */
    @Test fun codecBufferPoolCountersAreCollapsedWithoutAProfileRule() {
        val counters = (1..20).map {
            "12-02 18:40:00.${100 + it} 6371 6400 D BufferPoolAccessor2.0: bufferpool2 0xb400007ccf1f70c8 : " +
                "5(10485760 size) total buffers - 4(8388608 size) used buffers - ${11372 + it}/${11377 + it} (recycle/alloc) - 108/22747 (fetch/transfer)"
        }
        val other = "12-02 18:40:01.000 6371 6400 D BufferPoolAccessor2.0: evictor expired: 1, evicted: 0"
        // The stream waits until both consumers are attached, so neither misses a line.
        val release = CompletableDeferred<Unit>()
        val emitted = CompletableDeferred<Unit>()
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = { emit ->
                release.await(); counters.forEach(emit); emit(other)
                emitted.complete(Unit); awaitCancellation()
            },
            noiseSummaryIntervalMs = 50)
        val got = CopyOnWriteArrayList<String>()
        val raw = CopyOnWriteArrayList<String>()
        val sub = cap.subscribe(got::add)
        val rawSub = cap.subscribe(true, raw::add)
        release.complete(Unit)
        // A summary interval can end mid-burst, splitting the count across two summaries.
        val collapsed = Regex("""codec2-bufferpool: collapsed (\d+) records""")
        try {
            await { emitted.isCompleted && got.sumOf { collapsed.find(it)?.groupValues?.get(1)?.toInt() ?: 0 } == 20 }
            assertEquals("other buffer-pool lines pass", 1, got.count { it.endsWith("evictor expired: 1, evicted: 0") })
            assertEquals("no counter line reaches an ordinary consumer", 0, got.count { it.contains("total buffers") })
            assertEquals("raw viewers keep every line", 20, raw.count { it.contains("total buffers") })
        } finally { sub.close(); rawSub.close(); cap.close() }
    }

    /** A source that can never start (no LOGCAT helper on a rootless panel) is reported as its count doubles, not every interval. */
    @Test fun aSourceThatNeverStartsReportsItsRetriesAsTheyDouble() {
        val warnings = CopyOnWriteArrayList<String>()
        val attempts = AtomicInteger()
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = { attempts.incrementAndGet(); throw IOException("helper LOGCAT unavailable") },
            restartBaseMs = 5, restartMaxMs = 5, noiseSummaryIntervalMs = 2, warningLogger = warnings::add)
        val sub = cap.subscribe { }
        try {
            await { attempts.get() >= 64 }
        } finally { sub.close(); cap.close() }
        assertEquals("capture restart: helper LOGCAT unavailable", warnings.first())
        val counts = warnings.drop(1).map { Regex("repeated (\\d+) times").find(it)!!.groupValues[1].toLong() }
        assertTrue("retries are reported: $warnings", counts.isNotEmpty())
        // Every report but a final one at close at least doubles the last; 64 retries fit in 8 reports.
        counts.dropLast(1).zipWithNext().forEach { (a, b) -> assertTrue("$counts", b >= 2 * a) }
        assertTrue("$counts", counts.size <= 9)
        assertTrue("$counts", counts.last() >= attempts.get() - 2L)
    }

    /** After a pass that delivered output, the same failure is a new outage and is logged at once, not counted on. */
    @Test fun aFailureAfterRecoveryIsLoggedAtOnce() {
        val warnings = CopyOnWriteArrayList<String>()
        val attempts = AtomicInteger()
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = { emit ->
                if (attempts.incrementAndGet() == 4) emit("11-07 00:00:00.000 123 123 I Example: streaming")
                throw IOException("helper offline")
            }, restartBaseMs = 5, restartMaxMs = 5, noiseSummaryIntervalMs = 600_000, warningLogger = warnings::add)
        val sub = cap.subscribe { }
        try {
            await { attempts.get() >= 6 }
            await { warnings.count { it == "capture restart: helper offline" } == 2 }
            assertEquals("capture restart: helper offline (repeated 2 times)", warnings[1])
        } finally { sub.close(); cap.close() }
    }

    @Test fun helperBacklogUsesSameRuleAndRawDoesNotStartAnotherDump() {
        val dumps = AtomicInteger()
        val native = listOf("[ 1794011128.123 123: 123 I/auditd ]",
            "type=1400 audit(0.0:9): avc: denied { read } permissive=1", "")
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            helperDump = { dumps.incrementAndGet(); native }, longLogcatRecords = true,
            knownNoise = { setOf("selinux-permissive") })
        val viewer = cap.admitViewer() as LogCapture.ViewerAdmission.Accepted
        try {
            assertTrue(cap.dump().single().contains("selinux-permissive: collapsed 1 records"))
            val raw = cap.dump(raw = true).single()
            assertTrue(raw.endsWith("permissive=1"))
            assertFalse(raw.contains("collapsed"))
            assertEquals(1, dumps.get())
        } finally { viewer.lease.close(); cap.close() }
    }

    @Test fun helperBacklogCollapsesWarningsThatDifferOnlyInTheLeadingNumericAuditStamp() {
        val messages = listOf(
            "type=1400 audit(0.0:9): avc: denied { read } path=\"/tmp/audit(0.0:21)\"",
            "type=1400 audit(169.812:10): avc: denied { read } path=\"/tmp/audit(0.0:21)\"",
            "type=1400 audit(170.003:11): avc: denied { read } path=\"/tmp/audit(0.0:21)\"",
            "type=1400 audit(0.0:12): avc: denied { read } path=\"/tmp/audit(0.0:22)\"",
            "type=1400 audit(): avc: denied { read } path=\"/tmp/audit(0.0:21)\"",
            "type=1400 audit(invalid:13): avc: denied { read }",
            "type=1400 audit(invalid:14): avc: denied { read }",
            "retry failed for audit(0.0:15)",
            "retry failed for audit(0.0:16)",
        )
        val native = messages.mapIndexed { index, message ->
            val tag = if (message.startsWith("type=")) "auditd" else "Example"
            listOf("[ 1794011128.12$index 123: 123 W/$tag ]", message)
        }
        val raw = native.map { it.joinToString("\n") }
        val cap = LogCapture(CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            helperDump = { native.flatMap { it + "" } }, longLogcatRecords = true, wallMillis = { 0L })
        try {
            val bytes = raw.subList(1, 3).sumOf { it.toByteArray(Charsets.UTF_8).size }
            val summary = "[ 0.000000000  123: 0 W/ha-paneld/log-noise ]\n" +
                "repeated warning from auditd: collapsed 2 records ($bytes UTF-8 bytes); raw logs available on demand"
            assertEquals(listOf(raw.first()) + raw.drop(3) + summary, cap.dump())
            assertEquals(raw, cap.dump(raw = true))
        } finally { cap.close() }
    }
}
