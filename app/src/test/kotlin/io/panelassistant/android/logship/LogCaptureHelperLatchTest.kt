package io.panelassistant.android.logship

import io.panelassistant.android.util.CompanionHelperProtocol
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.util.HelperBootstrapReply
import io.panelassistant.android.util.HelperCommandSession
import io.panelassistant.android.util.HelperCommandTransport
import io.panelassistant.android.util.HelperLogcatOpenResult
import io.panelassistant.android.util.HelperLogcatStream
import io.panelassistant.android.util.HelperReplacements
import io.panelassistant.android.util.IdentityAdmittingHelperClient
import io.panelassistant.android.util.MonotonicDeadline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The system source's helper producer, driven through the real capture restart loop with a fake helper. */
class LogCaptureHelperLatchTest {
    private class Helper {
        val opens = AtomicInteger()
        @Volatile var answer: () -> HelperLogcatOpenResult = { HelperLogcatOpenResult.Unsupported }
        fun open(): HelperLogcatOpenResult { opens.incrementAndGet(); return answer() }
    }

    private class Stream(lines: List<String>) : HelperLogcatStream {
        private val queue = LinkedBlockingQueue(lines)
        override fun readLine(): String? = queue.poll(50, TimeUnit.MILLISECONDS) ?: throw java.net.SocketTimeoutException()
        override fun close() = Unit
    }

    private fun capture(helper: Helper, replacements: MutableStateFlow<Long>, warnings: MutableList<String>) =
        LogCapture(
            CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = LogCapture.helperLines(helper::open, replacements), longLogcatRecords = true,
            restartBaseMs = 5, restartMaxMs = 5, noiseSummaryIntervalMs = 2, warningLogger = { warnings += it },
        )

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!check()) {
            assertTrue("capture did not reach the expected state", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    @Test fun aHelperThatRefusesLogcatIsAskedOnceUntilItIsReplaced() {
        val helper = Helper()
        val replacements = MutableStateFlow(0L)
        val warnings = CopyOnWriteArrayList<String>()
        val cap = capture(helper, replacements, warnings)
        val lines = CopyOnWriteArrayList<String>()
        var sub = cap.subscribe(lines::add)
        try {
            await { helper.opens.get() == 1 }
            // At a 5 ms backoff the old loop asked about 100 more times in this window.
            Thread.sleep(500)
            assertEquals("a refusing helper is not asked again", 1, helper.opens.get())
            assertEquals(listOf("capture restart: helper LOGCAT unsupported; system capture waits for a helper replacement"), warnings)

            // A capture stopped and started again by its subscribers is still the same refusing helper.
            sub.close()
            sub = cap.subscribe(lines::add)
            Thread.sleep(200)
            assertEquals(1, helper.opens.get())

            helper.answer = { HelperLogcatOpenResult.Open(Stream(listOf("[ 1794011128.123 123: 123 W/Example ]", "after replacement", ""))) }
            replacements.value = 1
            await { lines.any { it.endsWith("after replacement") } }
            assertEquals("the replaced helper is asked once", 2, helper.opens.get())
        } finally { sub.close(); cap.close() }
    }

    /** A helper that refuses `LOGCAT` and that this process sees answering as a newer helper is asked again. */
    @Test fun aHelperSeenWithAnotherIdentityIsAskedAgain() = seenAgain("HELPER version=1.2.0 proto=1.2")

    /** The same for a helper old enough to answer `VERSION` with `ERR`, as an older helper does. */
    @Test fun aHelperThatPredatesVersionIsAskedAgainOnceReplaced() = seenAgain("ERR")

    /** Replaced by another refusing helper, seen both by the installer and by its new identity: asked once more. */
    @Test fun aReplacementThatAlsoRefusesIsAskedOnce() {
        val helper = FakeHelper()
        val replacements = HelperReplacements()
        val client = IdentityAdmittingHelperClient(helper, replacements = replacements)
        val cap = LogCapture(
            CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = LogCapture.helperLines(client::openLogcat, replacements.generation), longLogcatRecords = true,
            restartBaseMs = 5, restartMaxMs = 5, noiseSummaryIntervalMs = 2, warningLogger = { },
        )
        val sub = cap.subscribe { }
        try {
            await { helper.capabilityAsks.get() == 1 }
            helper.version = "HELPER version=1.3.0 proto=1.3"
            replacements.replaced()
            await { helper.capabilityAsks.get() == 2 }
            Thread.sleep(300)
            assertEquals("the refusing replacement is asked once", 2, helper.capabilityAsks.get())
        } finally { sub.close(); cap.close() }
    }

    /** A VERSION timeout against the same helper is not a replacement. */
    @Test fun aTimeoutIsNotAReplacement() {
        val helper = FakeHelper()
        val replacements = HelperReplacements()
        val client = IdentityAdmittingHelperClient(helper, replacements = replacements)
        val cap = LogCapture(
            CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = LogCapture.helperLines(client::openLogcat, replacements.generation), longLogcatRecords = true,
            restartBaseMs = 5, restartMaxMs = 5, noiseSummaryIntervalMs = 2, warningLogger = { },
        )
        val sub = cap.subscribe { }
        try {
            await { helper.capabilityAsks.get() == 1 }
            helper.silentOnce = true
            client.available()
            assertTrue(client.available())
            Thread.sleep(300)
            assertEquals(1, helper.capabilityAsks.get())
            assertEquals(0L, replacements.generation.value)
        } finally { sub.close(); cap.close() }
    }

    private fun seenAgain(initial: String) {
        val helper = FakeHelper().apply { version = initial }
        val replacements = HelperReplacements()
        val client = IdentityAdmittingHelperClient(helper, replacements = replacements)
        val warnings = CopyOnWriteArrayList<String>()
        val cap = LogCapture(
            CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() },
            lineStream = LogCapture.helperLines(client::openLogcat, replacements.generation), longLogcatRecords = true,
            restartBaseMs = 5, restartMaxMs = 5, noiseSummaryIntervalMs = 2, warningLogger = { warnings += it },
        )
        val lines = CopyOnWriteArrayList<String>()
        val sub = cap.subscribe(lines::add)
        try {
            await { helper.capabilityAsks.get() == 1 }
            Thread.sleep(300)
            assertEquals(1, helper.capabilityAsks.get())
            // Another feature's ordinary command finds the replaced helper.
            helper.version = "HELPER version=1.9.0 proto=1.9"
            assertTrue(client.available())
            await { lines.any { it.endsWith("from the new helper") } }
            assertEquals(2, helper.capabilityAsks.get())
        } finally { sub.close(); cap.close() }
    }

    @Test fun anUnreachableHelperKeepsBeingRetried() {
        val helper = Helper().apply { answer = { HelperLogcatOpenResult.Failed } }
        val warnings = CopyOnWriteArrayList<String>()
        val cap = capture(helper, MutableStateFlow(0L), warnings)
        val sub = cap.subscribe { }
        try {
            await { helper.opens.get() >= 10 }
            assertEquals("capture restart: helper LOGCAT unavailable", warnings.first())
        } finally { sub.close(); cap.close() }
    }

    private class FakeHelper : HelperCommandTransport {
        @Volatile var version = "HELPER version=1.2.0 proto=1.2"
        /** The next session does not answer VERSION, as a timeout would. */
        @Volatile var silentOnce = false
        val capabilityAsks = AtomicInteger()
        override fun open(): HelperCommandSession {
            val identity = version
            val silent = silentOnce.also { silentOnce = false }
            val logcat = LinkedBlockingQueue(listOf("[ 1794011128.123 123: 123 W/Example ]", "from the new helper", ""))
            return object : HelperCommandSession {
                override fun bootstrap(command: String, deadline: MonotonicDeadline): HelperBootstrapReply = when {
                    command == "VERSION" && silent -> HelperBootstrapReply.Missing
                    command == "VERSION" -> HelperBootstrapReply.Line(identity)
                    else -> HelperBootstrapReply.Line("OK")
                }
                override fun send(cmd: String): String? = when (cmd) {
                    "PING" -> "OK"
                    "LOGCATCAPS" -> { capabilityAsks.incrementAndGet(); if (identity.endsWith("1.9")) "LOGCATCAPS 1" else "ERR" }
                    "LOGCAT" -> "OK"
                    else -> null
                }
                override fun readLogcatLine(): String? = logcat.poll(50, TimeUnit.MILLISECONDS) ?: throw java.net.SocketTimeoutException()
                override fun sendLong(cmd: String, timeoutMs: Long) = DaemonLongResult.NotSubmitted
                override fun sendFile(cmd: String, source: java.io.File, timeoutMs: Long) = DaemonStreamResult.NotSubmitted
                override fun sendBytes(cmd: String, maxBytes: Long): ByteArray? = null
                override fun backupCompanion(packageName: String, cacheDir: java.io.File, timeoutMs: Long, hold: Boolean): CompanionHelperProtocol.BackupResult = error("unexpected backup")
                override fun restoreCompanion(packageName: String, files: Map<String, java.io.File>, timeoutMs: Long, expected: CompanionHelperProtocol.LiveDigest?): CompanionHelperProtocol.RestoreResult = error("unexpected restore")
                override fun close() = Unit
            }
        }
    }
}
