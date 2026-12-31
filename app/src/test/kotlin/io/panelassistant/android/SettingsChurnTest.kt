package io.panelassistant.android

import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.SharedPreferences
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.http.HaOAuthFlow
import io.panelassistant.android.http.PanelSignInStartTokens
import io.panelassistant.android.http.PendingUploadStore
import io.panelassistant.android.http.RevisionStore
import io.panelassistant.android.http.StubBlobs
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.security.SensitiveOperation
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.ConfigUpgradeBackup
import io.panelassistant.android.util.LatestOperationPolicy
import io.panelassistant.android.util.LatestOperationTimeoutPolicy
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.ProfileRestartCoordinator
import io.panelassistant.android.util.ServiceRuntimeOwner
import io.panelassistant.android.util.awaitTrue
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.JmDNSImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Months of setting changes, and of what each one rebuilds, must leave the panel holding no more than before. */
internal class SettingsChurnTest : PanelRuntimeRig() {
    private val listeners = CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()
    @Volatile private var commits = true
    private val stored = ConcurrentHashMap<String, Any>(
        listOf("panel_id", "friendly_name", "manufacturer", "model").associateWith { "churn" },
    )
    private val prefs = proxy(stored, listeners) { commits }

    @Test fun settingChangesOnOneLongRunLeaveNothingWaiting() {
        val life = ServiceLife()
        try {
            life.start()
            Churn.assertFlat(
                2_000,
                Churn.Gauge("settings waiting") { life.authority.pendingSnapshot().size.toLong() },
                Churn.Gauge("settings in flight") { held(life.authority, "inFlight") },
                Churn.Gauge("changed keys waiting", 3) { held(life.lane, "pendingReconfigureKeys") },
                // Zero to three keys, by where the one-second retries happen to be.
                Churn.Gauge("retry counts", 3) { held(life.lane, "liveSettingRetryAttempts") },
                Churn.Gauge("retries scheduled", 3) { held(life.lane, "scheduledLiveSettingRetries") },
                Churn.Gauge("config listeners") { listeners.size.toLong() },
                Churn.Gauge("watchdogs", 1) { life.watchdogs.size.toLong() },
                Churn.threads(allowance = 8),
            ) { i ->
                // Every open page watches the settings until it closes.
                val page = life.config.observeRestApiOptOut {}
                when (i % 8) {
                    0 -> assertEquals(LiveSettingRequestOutcome.APPLIED, life.set("wake_on_wave", "${i % 16 == 0}"))
                    1 -> assertEquals(LiveSettingRequestOutcome.APPLIED, life.set("dashboard_idle_return_min", "${i % 60}"))
                    // This rig has no touch sound hardware, so the change fails, waits and is retried.
                    2 -> assertEquals(LiveSettingRequestOutcome.FAILED_PENDING, life.set("touch_sound", "true"))
                    3 -> submitNative(life.rig, "dashboard_idle_return", "${i % 50}")
                    4 -> try { commits = false; life.set("dashboard_idle_return_min", "7") } finally { commits = true }
                    5 -> repeat(3) { life.submit("dashboard_idle_return", "${it + 1}") }
                    6 -> submitNative(life.rig, "touch_sound", "ON")
                    else -> if (i % 40 == 7) life.changePort() else life.lane.reconfigure(setOf("ha_expose_temperature"))
                }
                page.close()
            }
        } finally { life.stop() }
    }

    @Test fun serviceStartsRebuildsAndStopsLeaveNothingRunning() {
        val watchdogs = AtomicInteger()
        Churn.assertFlat(
            100,
            Churn.Gauge("watchdogs") { watchdogs.get().toLong() },
            Churn.Gauge("config listeners") { listeners.size.toLong() },
            Churn.threads(allowance = 8),
            Churn.openFiles(),
        ) { i ->
            val life = ServiceLife()
            life.start(fails = i % 4 == 1)
            life.set("wake_on_wave", "${i % 2 == 0}")
            life.set("touch_sound", "true")
            when (i % 4) {
                // The first start failed; its rebuild fails half way, and the next one succeeds.
                1 -> {
                    life.commandsBuild = false
                    life.lane.reconfigure(setOf("http_port"))
                    assertTrue("the failed rebuild is reported", awaitCondition { life.restarts.get() > 0 })
                    assertTrue("a change with no runtime to take it waits", life.set("dashboard_idle_return_min", "9").pending)
                    life.commandsBuild = true
                    life.changePort()
                    assertTrue(awaitCondition { "dashboard_idle_return_min" !in life.authority.pendingSnapshot() })
                }
                2 -> life.changePort()
                3 -> life.lane.reconfigure(setOf("http_port"))
            }
            life.stop()
            watchdogs.addAndGet(life.watchdogs.size)
        }
    }

    @Test fun changesBackupsAndRestoresKeepABoundedHistory() {
        val dir = scratchDirectory("settings-churn").toFile()
        val config = newConfig(prefs, object : ContentResolver(null) {})
        val revisions = RevisionStore(dir)
        val vault = File(dir, "vault")
        val rows = listOf(ConfigVault.StateRow("config", "ha_url", "string", "http://ha.example.test", 1))
        try {
            Churn.assertFlat(400, Churn.Gauge("files") { files(dir) }) { i ->
                config.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_idle_return_min")), "${i % 60}")
                when (i % 4) {
                    0 -> assertTrue(ConfigUpgradeBackup.snapshot(config, dir))
                    1 -> revisions.snapshot { error("the settings could not be read") }
                    2 -> revisions.list().last().let { (_, oldest) -> revisions.snapshot(oldest) }
                    else -> revisions.snapshot(
                        ConfigBundle.fromValues(
                            mapOf("wake_on_wave" to "true"), kind = ConfigBundle.KIND_REVISION, exportedAt = "$i", exportedBy = "churn",
                        ),
                    )
                }
                ConfigVault.write(vault, ConfigVault.Export(rows, mapOf("panel.yaml" to "id: $i")), atMillis = i.toLong())
            }
            assertEquals("the settings are still there to restore", rows, ConfigVault.newestValid(vault)?.rows)
        } finally { dir.deleteRecursively() }
    }

    @Test fun uploadsHoweverTheyEndLeaveNoFile() {
        val dir = scratchDirectory("settings-churn").toFile()
        var now = 0L
        val blobs = StubBlobs(dir, nowMs = { now })
        try {
            Churn.assertFlat(
                1_000,
                Churn.Gauge("files", 4) { files(dir) },
                Churn.Gauge("transfers", 4) { held(blobs, "slots") },
            ) { i ->
                now += if (i % 50 == 0) DAY_MS else 60_000L
                val token = requireNotNull(blobs.mintUpload("application/octet-stream")).getString("url").substringAfterLast('/')
                fun fill() = requireNotNull(blobs.fill(token, 10, ByteArrayInputStream(byteArrayOf(1, 2))))
                runBlocking {
                    when (i % 7) {
                        0 -> requireNotNull(blobs.take(fill())).close()
                        1 -> assertEquals(null, blobs.take(fill().put("sha256", "wrong")))
                        2 -> { fill(); assertEquals("an upload is not a download", null, blobs.download(token)) }
                        3 -> { fill(); now += DAY_MS; assertEquals(null, blobs.download(token)) }
                        4 -> runCatching { blobs.fill(token, 1, ByteArrayInputStream(byteArrayOf(1, 2))) }
                        5 -> blobs.put(byteArrayOf(1), "text/plain")
                        else -> fill()
                    }
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun abandonedSignInsApprovalsAndUploadsExpire() {
        var now = 0L
        val dir = scratchDirectory("settings-churn").toFile()
        val flow = HaOAuthFlow(nowMillis = { now })
        val starts = PanelSignInStartTokens(nowMillis = { now })
        val approvals = ApprovalBroker(monotonicMs = { now })
        val uploads = PendingUploadStore(monotonicMs = { now }).apply { open() }
        val authority = HaOAuthAttemptAuthority(HaAuthOwner("", "", "", ""), 1L)
        try {
            Churn.assertFlat(
                2_000,
                Churn.Gauge("sign-ins") { held(flow, "pending") },
                Churn.Gauge("ended sign-ins") { held(flow, "retired") },
                Churn.Gauge("start tokens", 8) { held(starts, "issued") },
                Churn.Gauge("approvals", 12) { held(approvals, "records") },
                Churn.Gauge("uploaded apps", 1) { files(dir) },
            ) { i ->
                now += if (i % 100 == 0) DAY_MS else 20_000L
                val panel = "http://192.0.2.${i % 200}:8888"
                val state = flow.start("http://ha.example.test", panel, authority).authorizationUrl.substringAfterLast("state=")
                if (i % 3 == 0) flow.claim(state, if (i % 2 == 0) panel else "http://elsewhere.example.test")
                val token = starts.issue()
                if (i % 4 == 0) assertTrue(starts.consume(token))
                val approval = approvals.request(SensitiveOperation.CAMERA_ENABLE, "peer:$i", "$i", "summary").second
                when (i % 5) { 0 -> approvals.deny(approval); 1 -> approvals.approve(approval) }
                val lease = (uploads.begin() as PendingUploadStore.BeginResult.Granted).lease
                val app = File(dir, "$i.apk").apply { writeText("app") }
                val staged = requireNotNull(uploads.stage(lease, app))
                when (i % 4) {
                    0 -> requireNotNull(uploads.claim(staged.token)).file.delete()
                    1 -> uploads.discard(staged.token)
                    2 -> uploads.abort(lease)
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun addressChangesLeaveNoResponderOpen() {
        val config = newConfig(prefs, object : ContentResolver(null) {})
        val open = AtomicInteger()
        val locks = AtomicInteger()
        var created = 0
        fun newAdvertiser() = MdnsAdvertiser(
            ContextWrapper(null), config, runtimePanelId = "churn",
            acquireMulticastLock = { locks.incrementAndGet(); { locks.decrementAndGet() } },
            discoveryId = { null },
            createDns = { _, _ ->
                created++
                if (created % 7 == 0) throw IOException("no socket")
                open.incrementAndGet()
                allocate(QuietResponder::class.java).also { it.open = open; it.fails = created % 11 == 0 }
            },
        )
        var advertiser = newAdvertiser()
        fun retire() = MonotonicDeadline(5_000).let { assertTrue(advertiser.retire(it).awaitTrue(it)) }
        Churn.assertFlat(
            500,
            Churn.Gauge("responders", 2) { open.get().toLong() },
            Churn.Gauge("multicast locks", 1) { locks.get().toLong() },
            Churn.threads(),
        ) { i ->
            val address = "192.0.2.${i % 200 + 1}"
            when (i % 6) {
                0, 1 -> advertiser.start(address, "2001:db8::${i % 9 + 1}")
                2 -> advertiser.start(address)
                3 -> { advertiser.start(address, "2001:db8::1"); advertiser.start(address, "2001:db8::2") }
                4 -> advertiser.start(null)
                else -> advertiser.stop()
            }
            if (i % 25 == 24) { retire(); advertiser = newAdvertiser() }
        }
        retire()
        assertEquals("every responder is closed", 0, open.get())
        assertEquals("every multicast lock is released", 0, locks.get())
    }

    /** One run of the service: its real network lane and runtime owner around the rig's core and dispatcher. */
    private inner class ServiceLife {
        val config = newConfig(prefs, object : ContentResolver(null) {})
        private val rigs = CopyOnWriteArrayList<Rig>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val boundary = ServiceTeardownBoundary()
        val watchdogs = CopyOnWriteArrayList<Runnable>()
        val restarts = AtomicInteger()
        @Volatile var commandsBuild = true
        val rig: Rig get() = rigs.last()
        val authority: LiveSettingAuthority = LiveSettingAuthority(
            PanelCommandDispatcher.APPLY_SETTING_KEYS,
            onLatePending = ::retryLater,
            bootIdentity = { "boot" },
        )
        private val restart = ProfileRestartCoordinator(
            schedule = { _, _ -> restarts.incrementAndGet(); false }, restartProcess = {},
        )
        val lane: ServiceNetworkLane = ServiceNetworkLane(
            service = ContextWrapper(null), scope = scope, teardownBoundary = boundary,
            config = { config }, runtime = { owner },
            buildCore = { buildRig().core },
            buildCommands = { if (commandsBuild) rig.commands else error("the dispatcher could not be built") },
            recoveryRestart = { restart },
            mainHandler = { unused() }, server = { unused() }, haLinks = { unused() }, displayPower = { unused() },
            controls = { unused() }, deviceName = ServiceDeviceName(ContextWrapper(null), boundary, { config }, { null }),
            diagnostics = { unused() }, camera = { unused() }, refreshBluetoothScan = { unused() },
        )
        private lateinit var owner: ServiceRuntimeOwner<PaneldService.NetworkRuntime>

        init {
            lane.liveSettingAuthority = authority
            lane.captureConfiguration()
            buildRig()
            // Built here, not by the lane, because its watchdog needs an Android main thread.
            owner = ServiceRuntimeOwner(
                initial = PaneldService.NetworkRuntime(rig.core, rig.commands, MdnsAdvertiser(ContextWrapper(null), config)),
                threadName = "settings-churn-runtime",
                latestOperation = LatestOperationPolicy(
                    timeout = LatestOperationTimeoutPolicy(
                        budgetMs = 30_000L, schedule = { task, _ -> watchdogs.add(task) },
                        cancel = { watchdogs.remove(it) }, onTimeout = {},
                    ),
                    operation = { lane.performNetworkReconfigure(this) },
                ),
            )
            ServiceNetworkLane::class.java.getDeclaredField("mdnsRuntimeReconciler").apply { isAccessible = true }
                .set(lane, MdnsRuntimeReconciler(owner) { _, _ -> })
        }

        private fun buildRig(): Rig =
            rig(sharedConfig = config, onExternalSettingApplied = { authority.discard(it) }).also { rigs += it }

        private fun retryLater(key: String) = lane.scheduleLiveSettingRetries(setOf(key))

        private fun unused(): Nothing = error("this service part is not under test")

        fun start(fails: Boolean = false) {
            val started = owner.start { if (fails) error("the runtime could not start") else it.core.start() }
            assertEquals(!fails, runCatching { started.get(10, TimeUnit.SECONDS) }.getOrDefault(false))
        }

        fun set(key: String, value: String): LiveSettingRequestOutcome = lane.requestLiveSetting(key, value)

        fun submit(channel: String, payload: String) = rig.commands.submit(
            PanelAssistantCommand(channel, nativeValue(channel, payload), admit = { null }), CommandOrigin.panelAssistant(),
        ) {}

        /** A new port replaces what the panel advertises, or all of a runtime that failed. */
        fun changePort() {
            config.httpPort = if (config.httpPort == 9001) 9002 else 9001
            lane.reconfigure(setOf("http_port"))
            assertTrue("the runtime comes back", awaitCondition {
                owner.isRunning() && owner.pendingLatestCount() == 0 &&
                    lane.appliedNetworkConfiguration.runtime.httpPort == config.httpPort
            })
        }

        /** The service's own teardown order. */
        fun stop() {
            boundary.markStopping()
            lane.closeNetworkCallback(MonotonicDeadline(5_000))
            lane.closeAdmission()
            var stopped = false
            assertTrue(owner.shutdown(10_000) { runtime ->
                val deadline = MonotonicDeadline(5_000)
                stopped = runtime.commands.stop(deadline) and runtime.core.stop(deadline) and
                    runtime.mdns.retire(deadline).awaitTrue(deadline)
            })
            assertTrue("the runtime stops", stopped)
            scope.cancel()
            // A rebuild that failed half way asks for a process restart, which ends what it had built.
            rigs.filter { it !== rigs.first() && it !== rigs.last() }.forEach { it.close() }
            rigs.forEach { it.tmp.deleteRecursively() }
        }
    }

    /** A responder that opens no socket. Allocated without its constructor, which would start one. */
    private class QuietResponder : JmDNSImpl(null, null) {
        lateinit var open: AtomicInteger
        var fails = false
        override fun setDelegate(delegate: JmDNS.Delegate?): JmDNS.Delegate? = null
        override fun registerService(info: ServiceInfo?) { if (fails) throw IOException("the name could not be registered") }
        override fun unregisterAllServices() = Unit
        override fun addServiceListener(type: String?, listener: ServiceListener?) = Unit
        override fun removeServiceListener(type: String?, listener: ServiceListener?) = Unit
        override fun isCanceling() = false
        override fun isCanceled() = false
        override fun isClosing() = false
        override fun isClosed() = false
        override fun close() { open.decrementAndGet() }
    }

    private fun files(dir: File): Long = dir.walk().count { it != dir }.toLong()

    /** How many entries a private collection of a production owner holds; no other view of it exists. */
    private fun held(owner: Any, name: String): Long =
        when (val found = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)) {
            is Map<*, *> -> found.size.toLong()
            is Collection<*> -> found.size.toLong()
            else -> error("$name is not a collection")
        }

    private companion object {
        const val DAY_MS = 24 * 60 * 60_000L
    }
}
