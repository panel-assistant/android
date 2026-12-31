package io.panelassistant.android.platform

import io.panelassistant.android.AppIdentity
import io.panelassistant.android.Config
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.completeHomeTakeover
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.homeTakeoverPending
import io.panelassistant.android.http.JdbcStatePersistence
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.persistence.StateMutation
import io.panelassistant.android.persistence.StateNamespacePersistence
import io.panelassistant.android.preservePreviousHome
import io.panelassistant.android.setupEverCompleted
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pending-HOME receiver acknowledges a takeover only after its durable Config write. The service's early
 * shutdown flush can be queued while that write is on the ordered writer; when the process then ends without its
 * final frozen flush, a fresh store must still hold the acknowledged takeover, not the pending bit it replaced.
 */
class PendingHomeShutdownFlushTest {
    private val dashboard = ActivityRef(AppIdentity.OWN, "io.panelassistant.android.DashboardActivity")
    private val vendor = ActivityRef("com.vendor.launcher", "com.vendor.launcher.Home")

    private class Row(val name: String, val earlyFlush: Boolean, val finalFlush: Boolean)

    /** The canonical store, with the HOME acknowledgement's write held on the writer once [hold] is set. */
    private class HeldDisk(val disk: JdbcStatePersistence) : StateNamespacePersistence by disk {
        val hold = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun persist(mutation: StateMutation): Boolean {
            if (hold.get() && "device_local_home_takeover_pending" in mutation.changes) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            return disk.persist(mutation)
        }
    }

    @Test fun anAcknowledgedHomeTakeoverSurvivesAnEarlyShutdownFlushAndAnUncleanExit() {
        val rows = listOf(
            Row("an early flush crosses the acknowledgement, then the process ends", earlyFlush = true, finalFlush = false),
            Row("control: a final flush follows", earlyFlush = true, finalFlush = true),
            Row("control: no shutdown flush", earlyFlush = false, finalFlush = false),
        )
        val failures = rows.mapNotNull { row -> runRow(row)?.let { "${row.name}: $it" } }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun runRow(row: Row): String? {
        val file = File(scratchDirectory("pending-home-flush").toFile(), "state.db")
        val disk = HeldDisk(JdbcStatePersistence(file))
        val writer = writer()
        try {
            val preferences = SqliteStatePreferences(disk, writer)
            val config = Config(preferences).apply {
                setupEverCompleted = true
                check(preservePreviousHome(vendor, listOf(vendor), armTakeover = true))
            }
            if (!preferences.flush(5_000) || !config.homeTakeoverPending) return "precondition: the takeover was not pending on disk"
            val state = FakeSystemEnv(ownPackage = AppIdentity.OWN, homes = listOf(vendor, dashboard), default = vendor)
            val root = FakeRootShell(onRun = { command ->
                state.default = state.homes.single { command == "cmd package set-home-activity ${it.component}" }
            })
            val system = SystemController(state, root, FakeDaemon(available = false), acquireHomeLock = { AutoCloseable {} })

            disk.hold.set(true)
            val result = AtomicReference<PendingHomeResult?>()
            val receiver = thread {
                result.set(pendingHomeOperation(config, state, dashboard.component, true, { true }, "1:2", { "1:2" }) {
                    system.setHomeActivity(it)
                })
            }
            if (!disk.started.await(5, TimeUnit.SECONDS)) return "the acknowledgement never reached the writer"
            val early = if (row.earlyFlush) {
                // The service's early, unfrozen flush: AppState.flush reaches each cached store's flush.
                val flushed = AtomicBoolean(false)
                val flush = thread { flushed.set(preferences.flush(5_000)) }
                if (!waitUntil { writer.queue.size == 1 }) return "the early flush was never queued behind the acknowledgement"
                flush to flushed
            } else null
            disk.release.countDown()
            receiver.join(5_000)
            early?.first?.join(5_000)
            if (result.get() != PendingHomeResult.CLAIMED) return "the receiver answered ${result.get()}"
            if (early != null && !early.second.get()) return "the early flush failed"
            if (row.finalFlush && !preferences.flush(5_000)) return "the final flush failed"
            writer.shutdown()
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) return "the writer never drained"

            // The process ends here. The next process opens the canonical store afresh.
            val fresh = Executors.newSingleThreadExecutor()
            try {
                val reopened = Config(SqliteStatePreferences(JdbcStatePersistence(file), fresh))
                if (reopened.homeTakeoverPending) return "after restart the acknowledged takeover is pending again"
            } finally { fresh.shutdownNow() }
            return null
        } finally {
            disk.release.countDown()
            writer.shutdownNow()
        }
    }

    /**
     * The early flush is unfrozen, so ordinary writes keep arriving behind it. Whatever the process has written when it
     * ends must be the namespace after some prefix of the queued writes, never a later write's values without the
     * writes before them.
     */
    @Test fun anEarlyFlushWritesOnlyTheStateTheWritesQueuedBeforeItDefine() {
        val file = File(scratchDirectory("ordered-flush").toFile(), "state.db")
        val disk = JdbcStatePersistence(file)
        val writer = writer()
        val gate = CountDownLatch(1)
        val lastStarted = CountDownLatch(1)
        val endProcess = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val store = object : StateNamespacePersistence by disk {
            override fun persist(mutation: StateMutation): Boolean {
                // The process ends while the last queued write is on the writer.
                if (armed.get() && "y" in mutation.changes) { lastStarted.countDown(); endProcess.await(5, TimeUnit.SECONDS); return false }
                return disk.persist(mutation)
            }
        }
        try {
            val preferences = SqliteStatePreferences(store, writer)
            check(preferences.edit().putInt("x", 0).putInt("y", 0).commit())
            armed.set(true)
            val held = CountDownLatch(1)
            writer.submit { held.countDown(); gate.await(5, TimeUnit.SECONDS) }
            // Until the writer has taken the gate, the gate itself is the one task in the queue.
            assertTrue("the writer is held", held.await(5, TimeUnit.SECONDS))
            val flush = thread { preferences.flush(5_000) }
            assertTrue("the flush was queued", waitUntil { writer.queue.size == 1 })
            preferences.edit().putInt("x", 1).apply()
            preferences.edit().putInt("x", 2).putInt("y", 2).apply()
            gate.countDown()
            assertTrue("the last write reached the writer", lastStarted.await(5, TimeUnit.SECONDS))
            flush.join(5_000)

            val onDisk = JdbcStatePersistence(file).initialize()
            assertTrue("after the flush and the first write the store held $onDisk", onDisk == mapOf("x" to 1, "y" to 0))
        } finally {
            endProcess.countDown()
            gate.countDown()
            writer.shutdownNow()
        }
    }

    /**
     * Service shutdown interrupts command workers that may be waiting on a durable Config write. The write still finishes
     * on the writer, so the caller's answer and memory must follow it: after the frozen flush, a fresh store, memory and
     * the answer agree, and the worker's interrupt is kept for it to stop on.
     */
    @Test fun anInterruptedDurableWriteAnswersWithTheResultTheFlushMakesDurable() {
        val file = File(scratchDirectory("interrupted-durable").toFile(), "state.db")
        val disk = HeldDisk(JdbcStatePersistence(file))
        val interruptedWait = CountDownLatch(1)
        val writer = object : ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) {
            override fun <T> newTaskFor(callable: Callable<T>) = object : FutureTask<T>(callable) {
                override fun get(): T = try {
                    super.get()
                } catch (interrupted: InterruptedException) {
                    interruptedWait.countDown()
                    throw interrupted
                }
            }
        }
        try {
            val preferences = SqliteStatePreferences(disk, writer)
            val config = Config(preferences).apply {
                setupEverCompleted = true
                check(preservePreviousHome(vendor, listOf(vendor), armTakeover = true))
            }
            disk.hold.set(true)
            val answer = AtomicReference<Boolean?>()
            val keptInterrupt = AtomicBoolean(false)
            val worker = thread {
                answer.set(config.completeHomeTakeover())
                keptInterrupt.set(Thread.currentThread().isInterrupted)
            }
            assertTrue("the write reached the writer", disk.started.await(5, TimeUnit.SECONDS))
            worker.interrupt()
            assertTrue("the caller's future wait received the interrupt", interruptedWait.await(5, TimeUnit.SECONDS))
            disk.release.countDown()
            worker.join(5_000)
            assertTrue("the caller finished after the write was released", !worker.isAlive)
            assertTrue("the final frozen flush", preferences.flush(5_000))
            writer.shutdown()
            assertTrue(writer.awaitTermination(5, TimeUnit.SECONDS))

            val fresh = Executors.newSingleThreadExecutor()
            val reopened = try {
                Config(SqliteStatePreferences(JdbcStatePersistence(file), fresh)).homeTakeoverPending
            } finally { fresh.shutdownNow() }
            val state = "answer=${answer.get()} memory pending=${config.homeTakeoverPending} disk pending=$reopened"
            assertTrue("memory and disk disagree: $state", config.homeTakeoverPending == reopened)
            assertTrue("the takeover was not acknowledged and persisted: $state", answer.get() == true && !reopened)
            assertTrue("the worker's interrupt was lost: $state", keptInterrupt.get())
        } finally {
            disk.release.countDown()
            writer.shutdownNow()
        }
    }

    private fun writer() = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue())

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(1)
        }
        return true
    }
}
