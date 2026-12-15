package io.panelassistant.android.logship

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LogCaptureRecordsTest {
    @Test fun appRecordsRetainEventTimeAndShareTheViewersRedaction() {
        val input = listOf(
            "--------- beginning of main",
            "12-31 23:59:58.123  900  950 W Example: password=hunter2secret",
            "    at Example.first(Example.kt:12)",
            "01-01 00:00:01.456  900  951 F Example: recovered",
        )
        val (records, raw) = capture(input, false, "2027-01-01T00:00:02Z", "Europe/London")
        assertEquals(listOf(
            LogCaptureRecord("2026-12-31T23:59:58.123Z", 5, "Example", 900, "password=***"),
            LogCaptureRecord("2027-01-01T00:00:01.456Z", 7, "Example", 900, "recovered"),
        ), records)
        assertEquals(input.map(LogCapture::redact), raw)
    }

    @Test fun dashboardConsoleMessagesBecomeAppRecordsWithTheirOwnLevel() {
        val (records, logged) = consoleThroughCapture(
            Triple("ERROR", "fetch failed\n  at load", "https://ha.example/frontend.js" to 12),
            Triple("WARNING", "slow card", null to 0),
            Triple("LOG", "plain", "" to 3),
            Triple("DEBUG", "trace", null to 0),
            Triple("TIP", "hint", null to 0),
        )
        assertEquals(listOf(
            LogCaptureRecord("2026-11-26T22:00:00Z", 6, "webview/console", 900, "fetch failed ⏎   at load at https://ha.example/frontend.js line 12"),
            LogCaptureRecord("2026-11-26T22:00:00Z", 5, "webview/console", 900, "slow card"),
            LogCaptureRecord("2026-11-26T22:00:00Z", 4, "webview/console", 900, "plain"),
            LogCaptureRecord("2026-11-26T22:00:00Z", 3, "webview/console", 900, "trace"),
            LogCaptureRecord("2026-11-26T22:00:00Z", 4, "webview/console", 900, "hint"),
        ), records)
        assertEquals(records.map { it.message }, logged)
    }

    @Test fun dashboardConsoleRedactsBeforeLogcatAndKeepsTheLineNumberThroughCapture() {
        val secrets = listOf("abc.def.ghi", "abc123secret", "topsecret", "hunter2")
        val (records, logged) = consoleThroughCapture(
            Triple("ERROR", "Authorization:\nBearer abc.def.ghi", null to 0),
            Triple("ERROR", "token=\nabc123secret", null to 0),
            Triple("ERROR", "password=hunter2", "https://ha.example/x?access_token=topsecret" to 4),
        )
        for (text in logged + records.map { it.message }) {
            assertTrue("a secret survived: $text", secrets.none { it in text })
        }
        assertEquals("password=*** at https://ha.example/x?access_token=*** line 4", records.last().message)
    }

    @Test fun dashboardConsoleKeepsTheLocationWithinAndroidsLogPayload() {
        for (unit in listOf("a", "\u0000", "é", "€", "😀")) {
            val written = mutableListOf<String>()
            DashboardConsoleLog.log("ERROR", unit.repeat(5_000), "https://ha.example/app.js", 9) { _, _, text -> written.add(text) }
            val text = written.single()
            assertTrue("${unit.codePointAt(0)}: ${modifiedUtf8(text)} bytes", modifiedUtf8(text) <= DashboardConsoleLog.MAX_TEXT_BYTES)
            assertTrue("${unit.codePointAt(0)}: location lost", text.endsWith("… at https://ha.example/app.js line 9"))
            assertTrue("${unit.codePointAt(0)}: split pair", text.removeSuffix("… at https://ha.example/app.js line 9").let { body -> body.length % unit.length == 0 })
        }
        val written = mutableListOf<String>()
        DashboardConsoleLog.log("LOG", "short", "https://ha.example/" + "p".repeat(5_000), 1) { _, _, text -> written.add(text) }
        assertTrue(modifiedUtf8(written.single()) <= DashboardConsoleLog.MAX_TEXT_BYTES)
        assertTrue(written.single().startsWith("short at https://ha.example/ppp"))
        assertTrue(written.single().endsWith("… line 1"))
    }

    @Test fun dashboardConsoleRedactsOnlyALogLinesWorthOfAnyPagesOutput() {
        val seen = mutableListOf<Int>()
        val redact = { text: String -> seen.add(text.length); LogCapture.redact(text) }
        val written = mutableListOf<String>()
        DashboardConsoleLog.log(
            "ERROR", "password=" + "x".repeat(1_000_000), "https://ha.example/" + "p".repeat(1_000_000), 2, redact,
        ) { _, _, text -> written.add(text) }
        assertTrue("redaction saw $seen units", seen.size == 2 && seen.all { it <= DashboardConsoleLog.MAX_TEXT_BYTES + 1 })
        val text = written.single()
        assertTrue(modifiedUtf8(text) <= DashboardConsoleLog.MAX_TEXT_BYTES)
        assertTrue(text, text.startsWith("password=***") && text.endsWith("… line 2"))
        seen.clear()
        DashboardConsoleLog.log("LOG", "😀".repeat(600_000), null, 0, redact) { _, _, _ -> }
        assertTrue("redaction saw $seen units", seen.single() <= DashboardConsoleLog.MAX_TEXT_BYTES + 1)
    }

    /** JNI's modified UTF-8, the encoding `Log.println` hands liblog: `writeUTF` uses it, after a 2-byte length. */
    private fun modifiedUtf8(text: String): Int =
        java.io.ByteArrayOutputStream().also { java.io.DataOutputStream(it).writeUTF(text) }.size() - 2

    /** Logs each console message, turns each write into the threadtime line logcat prints, and captures them. */
    private fun consoleThroughCapture(
        vararg messages: Triple<String, String, Pair<String?, Int>>,
    ): Pair<List<LogCaptureRecord>, List<String>> {
        val logged = mutableListOf<String>()
        val lines = mutableListOf<String>()
        for ((level, message, location) in messages) {
            DashboardConsoleLog.log(level, message, location.first, location.second) { priority, tag, text ->
                logged.add(text)
                lines.add("11-26 22:00:00.000  900  901 ${"??VDIWEF"[priority]} $tag: $text")
            }
        }
        return capture(lines, false, "2026-11-26T22:00:01Z", "UTC").first to logged
    }

    @Test fun appThreadtimeUsesTheDeviceTimezoneAndNearestYear() {
        val (records, _) = capture(
            listOf("01-01 00:00:01.000  42  43 D Local: hello"), false,
            "2026-12-31T23:59:59Z", "GMT+02:00",
        )
        assertEquals(listOf(LogCaptureRecord("2026-12-31T22:00:01Z", 3, "Local", 42, "hello")), records)
    }

    @Test fun runningCaptureUsesTheCurrentDeviceTimezoneForEachEvent() {
        var zone = TimeZone.getTimeZone("UTC")
        val emitted = CountDownLatch(1)
        val records = CopyOnWriteArrayList<LogCaptureRecord>()
        val capture = LogCapture(
            CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            wallMillis = { Instant.parse("2026-10-28T12:00:00Z").toEpochMilli() },
            timeZone = { zone },
            lineStream = { emit ->
                emit("10-28 12:00:00.000  42  43 I Local: before")
                zone = TimeZone.getTimeZone("GMT+02:00")
                emit("10-28 14:00:00.000  42  43 I Local: after")
                emitted.countDown()
                awaitCancellation()
            },
        )
        val subscription = capture.subscribeRecords(records::add)
        try {
            assertTrue("capture did not emit", emitted.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("2026-10-28T12:00:00Z", "2026-10-28T12:00:00Z"), records.map { it.timestamp })
        } finally {
            subscription.close()
            capture.close()
        }
    }

    @Test fun systemRecordsRetainEpochTimeAndWholeRedactedException() {
        val (records, raw) = capture(listOf(
            "[ 1790592713.123  123: 456 E/AndroidRuntime ]",
            "failed password=hunter2secret\\n    at Example.first(Example.kt:12)",
            "",
        ), true, "2030-01-01T00:00:00Z", "GMT+12:00")
        assertEquals(listOf(LogCaptureRecord(
            "2026-09-28T10:51:53.123Z", 6, "AndroidRuntime", 123,
            "failed password=***\n    at Example.first(Example.kt:12)",
        )), records)
        assertEquals("[ 1790592713.123  123: 456 E/AndroidRuntime ]\n${records.single().message}", raw.single())
    }

    @Test fun quotedCredentialSpanningDecodedLinesIsMaskedForBothConsumers() {
        val header = "[ 1790592713.123  123: 456 E/AndroidRuntime ]"
        val (records, raw) = capture(listOf(
            header, "failed password=\"first\\nsecond\" retrying", "",
        ), true, "2030-01-01T00:00:00Z", "UTC")
        assertEquals("failed password=*** retrying", records.single().message)
        assertEquals("$header\nfailed password=*** retrying", raw.single())
    }

    @Test fun malformedRecordsAreIgnoredWithoutChangingViewerOutput() {
        val input = listOf(
            "plain line", "02-30 12:00:00.000  1  2 I BadDate: invalid",
            "10-28 12:00:00.000  999999999999  2 I BadPid: invalid",
            "10-28 12:00:00.000  1  2 X BadPriority: invalid",
        )
        val (records, raw) = capture(input, false, "2026-10-28T12:00:00Z", "UTC")
        assertTrue(records.isEmpty())
        assertEquals(input, raw)
    }

    private fun capture(
        input: List<String>, longRecords: Boolean, now: String, zone: String,
    ): Pair<List<LogCaptureRecord>, List<String>> {
        val ready = CountDownLatch(1)
        val emitted = CountDownLatch(1)
        val raw = CopyOnWriteArrayList<String>()
        val records = CopyOnWriteArrayList<LogCaptureRecord>()
        val capture = LogCapture(
            CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = { emit ->
                ready.await()
                input.forEach(emit)
                emitted.countDown()
                awaitCancellation()
            },
            longLogcatRecords = longRecords,
            wallMillis = { Instant.parse(now).toEpochMilli() },
            timeZone = { TimeZone.getTimeZone(zone) },
        )
        val viewer = capture.subscribe(raw::add)
        val structured = capture.subscribeRecords(records::add)
        try {
            ready.countDown()
            assertTrue("capture did not emit", emitted.await(3, TimeUnit.SECONDS))
            return records.toList() to raw.toList()
        } finally {
            structured.close()
            viewer.close()
            capture.close()
        }
    }
}
