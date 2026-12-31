package io.panelassistant.android

import android.content.ContextWrapper
import android.content.SharedPreferences
import io.panelassistant.android.MdnsResponderTestSupport.RUN
import io.panelassistant.android.MdnsResponderTestSupport.hasAddress
import io.panelassistant.android.MdnsResponderTestSupport.readOnlyPreferences
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.RetirableMutationGate
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * A default-network address change that arrives while the panel's own-adbd resolve outlives the rebind's drain budget
 * still ends advertising on the new address, through the default-network callback's path into the advertiser and with no further network
 * event. A newer address or a lost network while the resolve is held wins instead.
 */
class MdnsRebindDrainResponderTest {
    @get:Rule val quick = QuickMdnsResponders()

    private enum class Then {
        NOTHING, NEWER_ADDRESS, NETWORK_LOST, DUPLICATE_DURING_BACKOFF, NEVER_DRAINS,
        OLD_FAILURE_BEFORE_REBIND, LOCK_RELEASE_FAILS_THEN_DUPLICATE, OLD_FAILURE_THEN_REBIND_KEEPS_LOCK,
    }

    /** [expected] is the address it must end advertising on; null when it must end without the new one. */
    private data class Row(val name: String, val resolveOutlivesDrain: Boolean, val then: Then, val expected: String?)

    @Test fun anAddressChangeDuringAnUndrainedResolveStillReachesTheNewAddress() {
        val rows = listOf(
            Row("resolve outlives the drain", resolveOutlivesDrain = true, Then.NOTHING, NEW),
            Row("control: resolve drains in time", resolveOutlivesDrain = false, Then.NOTHING, NEW),
            Row("a newer address arrives while held", resolveOutlivesDrain = true, Then.NEWER_ADDRESS, NEWER),
            Row("the network is lost while held", resolveOutlivesDrain = true, Then.NETWORK_LOST, null),
            // Android delivers one address through both onAvailable and onLinkPropertiesChanged.
            Row("the same address again while the retry waits", resolveOutlivesDrain = true, Then.DUPLICATE_DURING_BACKOFF, NEW),
            Row("the resolve never ends", resolveOutlivesDrain = true, Then.NEVER_DRAINS, null),
            // JmDNS's socket-failure delegate on the old responder, after the rebind queues.
            Row("the old responder fails just before the rebind", resolveOutlivesDrain = true, Then.OLD_FAILURE_BEFORE_REBIND, NEW),
            Row("the lock release fails, then the same address again", resolveOutlivesDrain = false, Then.LOCK_RELEASE_FAILS_THEN_DUPLICATE, NEW),
            // The old responder's retry is reserved; the rebind then closes that responder but cannot release the lock.
            Row("the old responder fails, then the rebind keeps the lock", resolveOutlivesDrain = false, Then.OLD_FAILURE_THEN_REBIND_KEEPS_LOCK, NEW),
        )
        // One adbd host and one querier for every row: each JmDNS costs seconds to open and close.
        val adbd = JmDNS.create(InetAddress.getByName(OLD), "rebind-drain-adbd")
        val query = JmDNS.create(InetAddress.getByName(OLD), "rebind-drain-query")
        try {
            // A single collision-renamed adbd service cannot teach a serial. Each independent panel
            // still has its own resolver, drain budget and on-wire service name.
            adbd.registerService(ServiceInfo.create(ADB_TYPE, "adb-REBIND$RUN (2)", 5555, ""))
            val workers = Dispatchers.IO.limitedParallelism(3)
            val failures = runBlocking {
                rows.mapIndexed { index, row ->
                    async(workers) { runRow(index, row, query)?.let { "${row.name}: $it" } }
                }.awaitAll().filterNotNull()
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally {
            runCatching { adbd.close() }
            runCatching { query.close() }
        }
    }

    private fun runRow(index: Int, row: Row, query: JmDNS): String? {
        val panel = "rebind-drain-$RUN-$index"
        val resolving = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Multicast-lock releases that fail before one succeeds.
        val failingReleases = AtomicInteger(0)
        val delegates = ConcurrentHashMap<String, Pair<JmDNS, JmDNS.Delegate>>()
        val advertiser = MdnsAdvertiser(
            context = ContextWrapper(null),
            config = config(panel),
            runtimePanelId = panel,
            runtimeFriendlyName = "Rebind Drain Test Panel",
            runtimeHttpPort = 8888,
            acquireMulticastLock = { { check(failingReleases.getAndUpdate { maxOf(0, it - 1) } == 0) { "release failed" } } },
            discoveryId = { null },
            recoveryBackoffMs = longArrayOf(0L, BACKOFF_MS, BACKOFF_MS),
            createDns = { address, name ->
                object : MdnsSendRetryDns(address, name) {
                    override fun setDelegate(delegate: JmDNS.Delegate?): JmDNS.Delegate? {
                        if (delegate != null) delegates[address.hostAddress] = this to delegate
                        return super.setDelegate(delegate)
                    }

                    // JmDNS's resolve wait ignores interrupts; hold this one as the real one holds a slow answer.
                    override fun getServiceInfo(type: String, name: String, timeout: Long): ServiceInfo? {
                        if (!type.startsWith(ADB)) return super.getServiceInfo(type, name, timeout)
                        resolving.countDown()
                        if (!row.resolveOutlivesDrain) return null
                        val deadline = MonotonicDeadline(30_000)
                        while (release.count > 0 && deadline.remainingMs() > 0) {
                            try { release.await(deadline.remainingMs(), TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                        }
                        return null
                    }
                }
            },
        )
        // The default-network callback's last hop: PaneldService's revalidation dispatcher passes the chosen
        // addresses straight to start, or null when the network is lost. Its address choice skips loopback.
        val topologyCallback = { address: String? -> advertiser.start(address, null) }
        try {
            topologyCallback(OLD)
            if (!advertiser.health().let { it.advertising && it.boundIp == OLD }) return "the first advertisement never started"
            // A query on the link makes the adbd answer, as another device's browse does on a panel's LAN.
            val heard = MonotonicDeadline(10_000).let { deadline ->
                while (resolving.count > 0 && deadline.remainingMs() > 0) query.list(ADB_TYPE, 500)
                resolving.count == 0L
            }
            if (!heard) return "the own-adbd resolve never started"

            val oldFailureFirst = row.then == Then.OLD_FAILURE_BEFORE_REBIND || row.then == Then.OLD_FAILURE_THEN_REBIND_KEEPS_LOCK
            if (row.then == Then.OLD_FAILURE_THEN_REBIND_KEEPS_LOCK) failingReleases.set(1)
            when {
                oldFailureFirst -> {
                    val gate = MdnsAdvertiser::class.java.getDeclaredField("ownerGate").apply { isAccessible = true }
                        .get(advertiser) as RetirableMutationGate
                    val mutation = RetirableMutationGate::class.java.getDeclaredField("mutation").apply { isAccessible = true }
                        .get(gate) as ReentrantLock
                    val liveness = MdnsAdvertiser::class.java.getDeclaredField("liveness").apply { isAccessible = true }
                        .get(advertiser) as MdnsLivenessPolicy
                    val rebind = thread(start = false, name = "mdns-test-rebind") { topologyCallback(NEW) }
                    mutation.lock()
                    try {
                        rebind.start()
                        // Queuing proves topology publication and cancellation finished. The fair gate
                        // also puts this rebind ahead of recovery when ownership is released.
                        if (!waitFor(5_000) { mutation.hasQueuedThread(rebind) }) return "the rebind never queued on the owner gate"
                        val (oldDns, delegate) = delegates[OLD] ?: return "no failure delegate on the old responder"
                        if (liveness.hasPendingRecovery()) return "recovery was already pending before the old delegate"
                        delegate.cannotRecoverFromIOError(oldDns, emptyList())
                        if (!liveness.hasPendingRecovery()) return "the old delegate did not leave recovery pending"
                    } finally {
                        mutation.unlock()
                        rebind.join(10_000)
                    }
                    if (rebind.isAlive) return "the rebind did not finish after the owner gate was released"
                }
                row.then == Then.LOCK_RELEASE_FAILS_THEN_DUPLICATE -> failingReleases.set(3)
            }
            if (!oldFailureFirst) topologyCallback(NEW)
            when (row.then) {
                Then.NOTHING -> Unit
                Then.NEWER_ADDRESS -> topologyCallback(NEWER)
                Then.NETWORK_LOST -> topologyCallback(null)
                Then.OLD_FAILURE_BEFORE_REBIND, Then.OLD_FAILURE_THEN_REBIND_KEEPS_LOCK -> Unit
                Then.LOCK_RELEASE_FAILS_THEN_DUPLICATE -> {
                    if (!waitFor(10_000) { advertiser.health().liveness.recoveryAttempts >= 2 }) return "the first retry never failed"
                    topologyCallback(NEW)
                }
                Then.DUPLICATE_DURING_BACKOFF -> {
                    // The immediate retry has failed too and the next one is scheduled.
                    if (!waitFor(10_000) { advertiser.health().liveness.recoveryAttempts >= 2 }) return "the first retry never failed"
                    topologyCallback(NEW)
                }
                Then.NEVER_DRAINS -> {
                    val exhausted = waitFor(25_000) { advertiser.health().liveness.state == MdnsLivenessState.EXHAUSTED }
                    val health = advertiser.health()
                    if (!exhausted) return "retries never ran out: ${health.liveness}"
                    if (health.liveness.reasonCode != MdnsReasonCode.TEARDOWN_FAILED) return "exhausted for ${health.liveness.reasonCode}"
                    val warning = mdnsHealthWarning(health)
                    if (warning?.contains("3 automatic restarts did not help") != true) return "the health warning was: $warning"
                    if (mdnsHealthPresentation(health)?.code != "status-mdns-unresponsive") return "the typed status was ${mdnsHealthPresentation(health)}"
                    return null
                }
            }
            // The resolve ends on its own budget after the topology callback has returned; no event follows.
            release.countDown()

            if (row.expected == null) {
                // Pass the running recovery on its single worker. Cancellation removes delayed
                // retries from this queue, so even one scheduled far into the future is a failure.
                val scheduler = MdnsAdvertiser::class.java.getDeclaredField("recoveryScheduler")
                    .apply { isAccessible = true }.get(advertiser) as LatestScheduledTask
                val worker = LatestScheduledTask::class.java.getDeclaredField("executor")
                    .apply { isAccessible = true }.get(scheduler) as ScheduledThreadPoolExecutor
                worker.submit {}.get(10, TimeUnit.SECONDS)
                if (worker.queue.isNotEmpty()) return "recovery still queued after network loss"
                val health = advertiser.health()
                // The undrained old socket may stay open until the next network event (there is no network to hear it
                // on); what must not happen is the retry for the superseded address bringing the advertisement back.
                return if (health.advertising || health.boundIp == NEW) "advertising on ${health.boundIp} after the network was lost" else null
            }
            val bound = waitFor(8_000) { advertiser.health().let { it.advertising && it.boundIp == row.expected } }
            if (!bound) return "still bound to ${advertiser.health().boundIp}, advertising=${advertiser.health().advertising}"
            if (!hasAddress(row.expected, panel, row.expected)) return "bound to ${row.expected} but not heard there"
            return null
        } finally {
            release.countDown()
            check(advertiser.retire(MonotonicDeadline(10_000)).get(12, TimeUnit.SECONDS)) { "failed to retire $panel" }
        }
    }

    private fun config(panel: String): Config {
        val defaults = readOnlyPreferences()
        return Config(Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            if (method.name == "getString" && args?.get(0) == "panel_id") panel else method.invoke(defaults, *args.orEmpty())
        } as SharedPreferences).also {
            Config::class.java.getDeclaredField("contentResolver").apply { isAccessible = true }
                .set(it, object : android.content.ContentResolver(null) {})
        }
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = MonotonicDeadline(timeoutMs)
        while (deadline.remainingMs() > 0) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private companion object {
        const val ADB = "_adb._tcp"
        const val ADB_TYPE = "_adb._tcp.local."
        val OLD = "127.${1 + RUN % 250}.${RUN / 250 % 250}.21"
        val NEW = "127.${1 + RUN % 250}.${RUN / 250 % 250}.22"
        val NEWER = "127.${1 + RUN % 250}.${RUN / 250 % 250}.23"
        const val BACKOFF_MS = 1_500L
    }
}
