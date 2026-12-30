package io.panelassistant.android.logship

import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.util.CompanionHelperProtocol
import io.panelassistant.android.util.HelperBootstrapReply
import io.panelassistant.android.util.HelperCommandSession
import io.panelassistant.android.util.HelperCommandTransport
import io.panelassistant.android.util.HelperIdentities
import io.panelassistant.android.util.HelperLogcatOpenResult
import io.panelassistant.android.util.HelperLogcatStream
import io.panelassistant.android.util.IdentityAdmittingHelperClient
import io.panelassistant.android.util.MonotonicDeadline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The system source's helper producer, driven through the real capture restart loop with a fake helper. */
class LogCaptureHelperLatchTest {
    private val refusal = "capture restart: helper LOGCAT unsupported; system capture waits for another helper"
    private val newLine = listOf("[ 1794011128.123 123: 123 W/Example ]", "from the new helper", "")

    private fun capture(lines: suspend (emit: (String) -> Unit) -> Unit, warnings: MutableList<String>) = LogCapture(
        CoroutineScope(Dispatchers.IO), emptyList(), { emptyList() }, lineStream = lines, longLogcatRecords = true,
        restartBaseMs = 5, restartMaxMs = 5, noiseSummaryIntervalMs = 2, warningLogger = { warnings += it },
    )

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!check()) {
            assertTrue("capture did not reach the expected state", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    @Test fun aHelperThatRefusesLogcatIsAskedOnceUntilAnotherAnswers() {
        val opens = AtomicInteger()
        val identities = HelperIdentities().apply { observed("A") }
        val answer = java.util.concurrent.atomic.AtomicReference<() -> HelperLogcatOpenResult> { HelperLogcatOpenResult.Unsupported("A") }
        val warnings = CopyOnWriteArrayList<String>()
        val cap = capture(LogCapture.helperLines({ opens.incrementAndGet(); answer.get()() }, identities), warnings)
        val lines = CopyOnWriteArrayList<String>()
        var sub = cap.subscribe(lines::add)
        try {
            await { opens.get() == 1 }
            // At a 5 ms backoff the old loop asked about 100 more times in this window.
            Thread.sleep(500)
            assertEquals("a refusing helper is not asked again", 1, opens.get())
            assertEquals(listOf(refusal), warnings)
            // A capture stopped and started again by its subscribers is still the same refusing helper.
            sub.close()
            sub = cap.subscribe(lines::add)
            Thread.sleep(200)
            assertEquals(1, opens.get())
            answer.set { HelperLogcatOpenResult.Open(Stream(newLine)) }
            identities.observed("B")
            await { lines.any { it.endsWith("from the new helper") } }
            assertEquals("the new helper is asked once", 2, opens.get())
        } finally { sub.close(); cap.close() }
    }

    /** Another session may meet the replacement while the old helper's refusal is on its way back. */
    @Test fun aReplacementSeenDuringTheRefusingOpenIsAsked() {
        val opens = AtomicInteger()
        val identities = HelperIdentities().apply { observed("A") }
        val open = {
            if (opens.incrementAndGet() == 1) {
                identities.observed("B")
                HelperLogcatOpenResult.Unsupported("A")
            } else HelperLogcatOpenResult.Unsupported("B")
        }
        val cap = capture(LogCapture.helperLines(open, identities), CopyOnWriteArrayList())
        val sub = cap.subscribe { }
        try {
            await { opens.get() == 2 }
            Thread.sleep(300)
            assertEquals("each helper is asked once", 2, opens.get())
        } finally { sub.close(); cap.close() }
    }

    /** A service restarted in the same process builds a new producer; the refusal is the process's, so it is not asked again. */
    @Test fun aSameProcessServiceRestartDoesNotAskAgain() {
        val opens = AtomicInteger()
        val identities = HelperIdentities().apply { observed("A") }
        val refusal = HelperRefusal()
        val open = { opens.incrementAndGet(); HelperLogcatOpenResult.Unsupported("A") }
        val first = capture(LogCapture.helperLines(open, identities, refusal), CopyOnWriteArrayList())
        val firstSub = first.subscribe { }
        await { opens.get() == 1 }
        firstSub.close(); first.close()
        val second = capture(LogCapture.helperLines(open, identities, refusal), CopyOnWriteArrayList())
        val secondSub = second.subscribe { }
        try {
            Thread.sleep(300)
            assertEquals(1, opens.get())
        } finally { secondSub.close(); second.close() }
    }

    /** A socket to the old helper answering after the replacement did, then refusing, does not hide the replacement. */
    @Test fun aStaleReplyFromTheOldHelperDoesNotHideItsReplacement() {
        val opens = AtomicInteger()
        val identities = HelperIdentities().apply { observed("A") }
        val open = {
            if (opens.incrementAndGet() == 1) {
                identities.observed("B")
                identities.observed("A")
                HelperLogcatOpenResult.Unsupported("A")
            } else HelperLogcatOpenResult.Unsupported("B")
        }
        val cap = capture(LogCapture.helperLines(open, identities), CopyOnWriteArrayList())
        val sub = cap.subscribe { }
        try {
            await { opens.get() == 2 }
            Thread.sleep(300)
            assertEquals("the replacement is asked, once", 2, opens.get())
        } finally { sub.close(); cap.close() }
    }

    /** A replacement read just after the refusal's own check is outside the kept refusal, so it is asked. */
    @Test fun aReplacementReadRightAfterTheRefusalIsAsked() {
        val opens = AtomicInteger()
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var identities: HelperIdentities
        identities = HelperIdentities(afterRead = { if (armed.compareAndSet(true, false)) identities.observed("B") })
        identities.observed("A")
        val open = {
            if (opens.incrementAndGet() == 1) armed.set(true)
            HelperLogcatOpenResult.Unsupported(if (opens.get() == 1) "A" else "B")
        }
        val cap = capture(LogCapture.helperLines(open, identities), CopyOnWriteArrayList())
        val sub = cap.subscribe { }
        try {
            await { opens.get() == 2 }
        } finally { sub.close(); cap.close() }
    }

    /** A replacement read just before a stale reply from the old helper still wakes a latched capture. */
    @Test fun aReplacementFollowedByAStaleReplyStillWakesCapture() {
        val opens = AtomicInteger()
        val identities = HelperIdentities().apply { observed("A") }
        val cap = capture(LogCapture.helperLines({ opens.incrementAndGet(); HelperLogcatOpenResult.Unsupported("A") }, identities), CopyOnWriteArrayList())
        val sub = cap.subscribe { }
        try {
            await { opens.get() == 1 }
            Thread.sleep(100)
            identities.observed("B")
            identities.observed("A")
            await { opens.get() == 2 }
        } finally { sub.close(); cap.close() }
    }

    /** Other features reading the same helper's VERSION over and over leave the refusal in place. */
    @Test fun repeatedReadsOfTheSameHelperKeepTheRefusal() {
        val opens = AtomicInteger()
        val identities = HelperIdentities().apply { observed("A") }
        val cap = capture(LogCapture.helperLines({ opens.incrementAndGet(); HelperLogcatOpenResult.Unsupported("A") }, identities), CopyOnWriteArrayList())
        val sub = cap.subscribe { }
        try {
            await { opens.get() == 1 }
            repeat(100) { identities.observed("A") }
            Thread.sleep(300)
            assertEquals(1, opens.get())
        } finally { sub.close(); cap.close() }
    }

    /** A stop and start while the earlier pass is still inside its blocking open asks the helper once. */
    @Test fun anOverlappingRestartDoesNotAskTwice() {
        val opens = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val open = {
            opens.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            HelperLogcatOpenResult.Unsupported("A")
        }
        val cap = capture(LogCapture.helperLines(open, HelperIdentities().apply { observed("A") }), CopyOnWriteArrayList())
        var sub = cap.subscribe { }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            sub.close()
            sub = cap.subscribe { }
            Thread.sleep(100)
            release.countDown()
            Thread.sleep(300)
            assertEquals(1, opens.get())
        } finally { release.countDown(); sub.close(); cap.close() }
    }

    @Test fun anUnreachableHelperKeepsBeingRetried() {
        val opens = AtomicInteger()
        val warnings = CopyOnWriteArrayList<String>()
        val cap = capture(LogCapture.helperLines({ opens.incrementAndGet(); HelperLogcatOpenResult.Failed }, HelperIdentities().apply { observed("A") }), warnings)
        val sub = cap.subscribe { }
        try {
            await { opens.get() >= 10 }
            assertEquals("capture restart: helper LOGCAT unavailable", warnings.first())
        } finally { sub.close(); cap.close() }
    }

    /** Through the real helper client: another feature's command meets the newer helper. */
    @Test fun aHelperSeenWithAnotherIdentityIsAskedAgain() = seenAgain("HELPER version=1.2.0 proto=1.2")

    /** A helper answering `VERSION` with `ERR` is refused before `LOGCATCAPS` and opens once replaced. */
    @Test fun aHelperThatAnswersVersionWithErrIsRefusedUntilReplaced() = withClient("ERR") { helper, client, lines ->
        Thread.sleep(200)
        assertEquals(0, helper.capabilityAsks.get())
        helper.version = "HELPER version=1.9.0 proto=1.9"
        assertTrue(client.available())
        await { lines.any { it.endsWith("from the new helper") } }
        assertEquals(1, helper.capabilityAsks.get())
    }

    private fun seenAgain(initial: String) = withClient(initial) { helper, client, lines ->
        await { helper.capabilityAsks.get() == 1 }
        Thread.sleep(300)
        assertEquals(1, helper.capabilityAsks.get())
        helper.version = "HELPER version=1.9.0 proto=1.9"
        assertTrue(client.available())
        await { lines.any { it.endsWith("from the new helper") } }
        assertEquals(2, helper.capabilityAsks.get())
    }

    /** A versioned read outside session admission (here the CPU governor) also meets the replacement. */
    @Test fun aReplacementSeenByAVersionedReadIsAsked() = withClient("HELPER version=1.2.0 proto=1.2") { helper, client, lines ->
        await { helper.capabilityAsks.get() == 1 }
        helper.version = "HELPER version=1.9.0 proto=1.9"
        client.cpuGovernor()
        await { lines.any { it.endsWith("from the new helper") } }
        assertEquals(2, helper.capabilityAsks.get())
    }

    /** Replaced by another refusing helper: asked once more, then not again. */
    @Test fun aReplacementThatAlsoRefusesIsAskedOnce() = withClient("HELPER version=1.2.0 proto=1.2") { helper, client, _ ->
        await { helper.capabilityAsks.get() == 1 }
        helper.version = "HELPER version=1.3.0 proto=1.3"
        assertTrue(client.available())
        await { helper.capabilityAsks.get() == 2 }
        Thread.sleep(300)
        assertEquals(2, helper.capabilityAsks.get())
    }

    /** A VERSION timeout against the same helper changes nothing. */
    @Test fun aTimeoutIsNotAReplacement() = withClient("HELPER version=1.2.0 proto=1.2") { helper, client, _ ->
        await { helper.capabilityAsks.get() == 1 }
        helper.silent = 1
        client.available()
        assertTrue(client.available())
        Thread.sleep(300)
        assertEquals(1, helper.capabilityAsks.get())
    }

    /** A VERSION timeout fails closed before `LOGCATCAPS` and latches once VERSION answers. */
    @Test fun aVersionTimeoutFailsClosedAndLatchesOnceVersionAnswers() = withClient("HELPER version=1.2.0 proto=1.2", silent = 1) { helper, _, _ ->
        await { helper.capabilityAsks.get() == 1 }
        Thread.sleep(300)
        assertEquals("asked once VERSION answers, then latched", 1, helper.capabilityAsks.get())
    }

    /** A refusal without an identity is retried until a session names the refusing helper. */
    @Test fun aRefusalWithoutIdentityIsRetriedUntilTheHelperIsKnown() {
        val opens = AtomicInteger()
        val identities = HelperIdentities()
        val open = {
            if (opens.incrementAndGet() == 1) HelperLogcatOpenResult.Unsupported(null)
            else {
                identities.observed("A")
                HelperLogcatOpenResult.Unsupported("A")
            }
        }
        val cap = capture(LogCapture.helperLines(open, identities), CopyOnWriteArrayList())
        val sub = cap.subscribe { }
        try {
            await { opens.get() == 2 }
            Thread.sleep(300)
            assertEquals("asked again once its identity is known, then latched", 2, opens.get())
        } finally { sub.close(); cap.close() }
    }

    private fun withClient(initial: String, silent: Int = 0, body: (FakeHelper, IdentityAdmittingHelperClient, List<String>) -> Unit) {
        val helper = FakeHelper().apply { version = initial; this.silent = silent }
        val identities = HelperIdentities()
        val client = IdentityAdmittingHelperClient(helper, identities = identities)
        val cap = capture(LogCapture.helperLines(client::openLogcat, identities), CopyOnWriteArrayList())
        val lines = CopyOnWriteArrayList<String>()
        val sub = cap.subscribe(lines::add)
        try { body(helper, client, lines) } finally { sub.close(); cap.close() }
    }

    private class Stream(lines: List<String>) : HelperLogcatStream {
        private val queue = LinkedBlockingQueue(lines)
        override fun readLine(): String? = queue.poll(50, TimeUnit.MILLISECONDS) ?: throw java.net.SocketTimeoutException()
        override fun close() = Unit
    }

    private class FakeHelper : HelperCommandTransport {
        @Volatile var version = "HELPER version=1.2.0 proto=1.2"
        /** How many of the next sessions leave VERSION unanswered, as a timeout would. */
        @Volatile var silent = 0
        val capabilityAsks = AtomicInteger()
        override fun open(): HelperCommandSession {
            val identity = version
            val quiet = synchronized(this) { (silent > 0).also { if (it) silent-- } }
            val logcat = LinkedBlockingQueue(listOf("[ 1794011128.123 123: 123 W/Example ]", "from the new helper", ""))
            return object : HelperCommandSession {
                override fun bootstrap(command: String, deadline: MonotonicDeadline): HelperBootstrapReply = when {
                    command == "VERSION" && quiet -> HelperBootstrapReply.Missing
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
