package io.panelassistant.android.platform

import io.panelassistant.android.AppIdentity
import io.panelassistant.android.Config
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
        val writer = Executors.newSingleThreadExecutor()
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
                thread { flushed.set(preferences.flush(5_000)) }.also { flush ->
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (flush.state != Thread.State.TIMED_WAITING && flush.isAlive && System.nanoTime() < deadline) Thread.yield()
                } to flushed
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
}
