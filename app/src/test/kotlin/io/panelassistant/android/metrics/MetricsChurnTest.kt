package io.panelassistant.android.metrics

import io.panelassistant.android.Churn
import io.panelassistant.android.control.WifiOutageRecord
import io.panelassistant.android.control.WifiOutageStore
import io.panelassistant.android.control.WifiOutageTracker
import io.panelassistant.android.control.encodeWifiOutageRecord
import io.panelassistant.android.control.parseWifiOutageRecord
import io.panelassistant.android.dashboard.BoundedSnapshotCache
import io.panelassistant.android.dashboard.DashboardTelemetry
import io.panelassistant.android.dashboard.EntityCatalogSchema
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityTelemetryAccumulator
import io.panelassistant.android.dashboard.EntityTelemetryPipeline
import io.panelassistant.android.dashboard.EntityTelemetryTarget
import io.panelassistant.android.dashboard.historyRetentionStatements
import io.panelassistant.android.dashboard.pruneAmbientHistory
import io.panelassistant.android.http.PerfReader
import io.panelassistant.android.sensors.HaNetworkPathMonitor
import io.panelassistant.android.sensors.HaPathFailureKind
import io.panelassistant.android.sensors.HaSocketState
import io.panelassistant.android.sensors.PathBurst
import io.panelassistant.android.sensors.PathEchoSource
import io.panelassistant.android.sensors.PathProbeMonitor
import io.panelassistant.android.storage.DisposableFileSweeper
import io.panelassistant.android.storage.StorageHealthAuthority
import io.panelassistant.android.storage.StorageHealthFailureHub
import io.panelassistant.android.storage.StorageHealthListenerDispatch
import io.panelassistant.android.storage.StorageHealthObservation
import io.panelassistant.android.storage.StorageHealthObservationQueue
import io.panelassistant.android.storage.StorageHealthPolicy
import io.panelassistant.android.storage.StorageHealthRecoveryLifecycle
import io.panelassistant.android.storage.StorageQuickCheck
import io.panelassistant.android.storage.appOwnedDisposableDirectoryRules
import io.panelassistant.android.storage.appOwnedDisposableFileRules
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.CompanionHelperProtocol
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Months of measurement, history and storage upkeep, on fake clocks; nothing kept may keep climbing. */
@OptIn(ExperimentalCoroutinesApi::class)
class MetricsChurnTest {
    private val minute = 60_000L
    private val day = 24 * 60 * minute
    private val start = 20_000L * day

    // ---- history tables: the store's own table and pruning SQL on real SQLite ----

    private class History : AutoCloseable {
        private val db: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        private val prepared = HashMap<String, PreparedStatement>()
        init {
            db.createStatement().use { statement ->
                listOf(
                    EntityCatalogSchema.ENTITY_TABLE_SQL,
                    EntityCatalogSchema.DASHBOARD_ENTITY_TABLE_SQL,
                    EntityCatalogSchema.DASHBOARD_ENTITY_TRAFFIC_TABLE_SQL,
                    EntityCatalogSchema.DASHBOARD_METRIC_TABLE_SQL,
                    EntityCatalogSchema.AMBIENT_HISTORY_TABLE_SQL,
                    EntityCatalogSchema.PROXIMITY_MODEL_TABLE_SQL,
                    EntityCatalogSchema.PROXIMITY_SAMPLE_TABLE_SQL,
                ).forEach(statement::execute)
            }
            db.autoCommit = false
        }
        fun exec(sql: String, vararg args: Any): Int = prepared.getOrPut(sql) { db.prepareStatement(sql) }.run {
            args.forEachIndexed { index, value -> setObject(index + 1, value) }
            executeUpdate()
        }
        fun commit() = db.commit()
        fun number(sql: String): Long = db.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getLong(1) } }
        fun rows(table: String, allowance: Long) = Churn.Gauge("rows in $table", allowance) { number("SELECT count(*) FROM $table") }
        override fun close() = db.close()

        /** The store's daily pass: each statement repeats until it removes less than a full chunk. */
        fun enforceRetention(now: Long, chunk: Int = 50) = historyRetentionStatements(now, chunk).forEach { statement ->
            while (exec(statement.sql, statement.cutoff) >= chunk) Unit
        }
    }

    private fun hours(dayStart: Long) = (0..21 step 3).map { dayStart + it * 60 * minute }

    private fun History.traffic(dayStart: Long, instance: String) = hours(dayStart).forEach { at ->
        repeat(4) { entity ->
            exec("INSERT OR IGNORE INTO dashboard_entity_traffic_minute(instance,path,entity_id,minute) VALUES(?,'/home',?,?)",
                instance, "sensor.s$entity", at / minute)
        }
    }

    /** One day's rows in every history table, then the daily pass. */
    private fun History.liveOneDay(dayStart: Long, instance: String) {
        traffic(dayStart, instance)
        for (at in hours(dayStart)) {
            exec("INSERT OR IGNORE INTO dashboard_metric_minute(instance,path,minute,payload) VALUES(?,'/home',?,x'00')", instance, at / minute)
            exec("INSERT OR IGNORE INTO ambient_lux_minute(context_id,source_id,minute) VALUES('room','panel',?)", at / minute)
            exec("INSERT OR IGNORE INTO proximity_sample(fingerprint,bucket,sample_count,raw_min,raw_max,raw_sum,raw_sum_squares) VALUES('model',?,1,0,0,0,0)",
                at / (5 * minute))
        }
        val evening = dayStart + 22 * 60 * minute
        pruneAmbientHistory({ sql, args -> exec(sql, *args) }, evening / minute, "room", "panel")
        enforceRetention(evening)
        commit()
    }

    @Test fun dailyHistoryStaysLevelOverYears() = History().use { history ->
        Churn.assertFlat(
            1_000,
            history.rows("dashboard_entity_traffic_minute", 32),
            history.rows("dashboard_metric_minute", 8),
            history.rows("ambient_lux_minute", 8),
            history.rows("proximity_sample", 8),
            history.rows("entity", 2),
            history.rows("dashboard_entity", 2),
            Churn.Gauge("database pages in use", 4) {
                history.number("PRAGMA page_count") - history.number("PRAGMA freelist_count")
            },
        ) { index ->
            // The clock is a day slow every tenth week; the Home Assistant address changes every month.
            val at = start + (if (index % 70 == 69) index - 1 else index) * day
            val instance = "address-${index / 30}"
            // One entity is catalogued and later removed; another comes and goes between two scans, so it
            // only ever gets the dashboard row its state updates create.
            history.exec("INSERT INTO entity(instance,entity_id,first_seen_at,last_seen_at,tombstone_at) VALUES(?,?,?,?,?)",
                instance, "sensor.catalogued_$index", at, at, at)
            for (name in listOf("catalogued", "brief")) {
                history.exec("INSERT INTO dashboard_entity(instance,path,entity_id,update_count,last_update_at) VALUES(?,'/home',?,1,?)",
                    instance, "sensor.${name}_$index", at)
            }
            history.liveOneDay(at, instance)
        }
    }

    /** Rows dated ahead stay until the clock is next that far ahead, so at most one such day is kept. */
    @Test fun trafficWrittenUnderAClockYearsAheadDoesNotPileUp() = History().use { history ->
        Churn.assertFlat(1_000, history.rows("dashboard_entity_traffic_minute", 32)) { index ->
            val wrongClock = index % 50 == 49
            val today = start + index * day + if (wrongClock) 3_650 * day else 0L
            history.traffic(today, "ha")
            history.enforceRetention(today + 22 * 60 * minute)
            history.commit()
        }
    }

    // ---- network ----

    @Test fun wifiOutageRecordStaysLevel() {
        var wall = start
        var elapsed = 0L
        class Store : WifiOutageStore {
            var saved: String? = null
            override fun load() = parseWifiOutageRecord(saved)
            override fun save(record: WifiOutageRecord) { saved = encodeWifiOutageRecord(record) }
        }
        val store = Store()
        fun newTracker() = WifiOutageTracker(store, { wall }, { elapsed })
        var tracker = newTracker()
        // Loading a record trims it, so one app that never restarts shows whether writing trims it too.
        val steadyStore = Store()
        val steady = WifiOutageTracker(steadyStore, { wall }, { elapsed })
        Churn.assertFlat(
            2_500,
            Churn.Gauge("outages kept") { store.load()?.episodeStartsWallMs?.size?.toLong() ?: 0L },
            Churn.Gauge("record characters", 16) { store.saved?.length?.toLong() ?: 0L },
            Churn.Gauge("record characters without a restart", 16) { steadyStore.saved?.length?.toLong() ?: 0L },
        ) { index ->
            wall += 3 * 60 * minute; elapsed += 3 * 60 * minute
            if (index % 200 == 100) wall += 3_650 * day
            if (index % 200 == 101) wall -= 3_650 * day
            val network = index.toLong()
            val both = listOf(tracker, steady)
            both.forEach { it.onDefaultAvailable(network); it.onTransportChanged(network, true) }
            both.forEach { it.onDefaultLost(); it.onDefaultLost() }
            elapsed += 4_000; wall += 4_000
            both.forEach {
                it.onDefaultAvailable(-network - 1)
                when (index % 5) {
                    0 -> it.onDefaultLost()                         // gone again before its type was known
                    1 -> it.onTransportChanged(-network - 1, false) // came back on Ethernet
                    else -> it.onTransportChanged(-network - 1, true)
                }
            }
            if (index % 50 == 49) tracker = newTracker()             // app restart
            if (index % 50 == 25) tracker.adoptRestoredRecord()
            tracker.counts()
        }
        assertEquals("a full record", 200, store.load()?.episodeStartsWallMs?.size)
    }

    @Test fun networkPathSamplesStayLevelAcrossAddresses() {
        var now = 0L
        val monitor = HaNetworkPathMonitor(nowMs = { now })
        var answers = 5
        val source = object : PathEchoSource {
            override fun burst(target: InetAddress, echoes: Int, perEchoTimeoutMs: Long, nowMs: () -> Long): PathBurst {
                if (answers < 0) throw IOException("network is unreachable")
                return PathBurst(nowMs(), echoes, answers, List(answers) { 3L })
            }
        }
        val probe = PathProbeMonitor(source, onVerdict = monitor::onPathProbeVerdict)
        Churn.assertFlat(
            1_000,
            Churn.Gauge("path samples") { monitor.snapshot().run { probes + serverFailures + authFailures }.toLong() },
            Churn.Gauge("echo bursts") { probe.snapshot(now)?.bursts?.toLong() ?: 0L },
        ) { index ->
            now += 11 * minute // past the slowest burst interval
            probe.onRouteConnected(InetAddress.getByAddress(byteArrayOf(10, (index shr 16).toByte(), (index shr 8).toByte(), index.toByte())))
            for (state in listOf(HaSocketState.CONNECTING, HaSocketState.LIVE)) { monitor.onSocketState(state); probe.onSocketState(state) }
            repeat(100) { now += 1_000; monitor.onRoundTrip(5) }
            monitor.onProbeTimeout()
            monitor.onConnectionFailure(HaPathFailureKind.entries[index % HaPathFailureKind.entries.size])
            answers = when (index % 7) { 3 -> 0; 5 -> -1; else -> 5 }
            val claim = checkNotNull(probe.claimBurst(now)) { "the previous burst was never released" }
            if (index % 11 == 7) probe.onRouteConnected(InetAddress.getLoopbackAddress()) // address changed mid-burst
            probe.runBurst(claim) { now }
        }
        assertEquals("a full window of bursts", 6, probe.snapshot(now)?.bursts)
    }

    // ---- performance page ----

    /** Drives the real sampler one turn at a time on the calling thread. */
    private class PerfPage : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        private var turn = Channel<Unit>()
        private var now = 1L
        var dump: PerfDump? = null
        fun jobs() = scope.coroutineContext[Job]!!.children.count().toLong()
        fun start() {
            val own = Channel<Unit>().also { turn = it }
            PerfReader.startForTest(scope, { dump }, { now }, pause = { own.receive() })
        }
        fun ticks(count: Int) = repeat(count) {
            now += 2_000
            PerfReader.touchForTest(now)
            check(turn.trySend(Unit).isSuccess) { "the sampler is not waiting" }
        }
        fun kept(field: String) = PerfReader::class.java.getDeclaredField(field).apply { isAccessible = true }
            .get(PerfReader).let { (it as? Map<*, *>)?.size ?: (it as Collection<*>).size }.toLong()
        override fun close() { PerfReader.stop(); scope.cancel() }
    }

    private fun perfDump(index: Int) = PerfDump(
        stat = listOf(longArrayOf(index * 1_000L + 1)), loadavg = emptyList(), tempMilli = 0, gpuRaw = null,
        // Every app has a new process id each time; the renderer changes process every tenth sample.
        proc = List(8) { ProcessMetric(1_000 + index * 8 + it, index * 10L, "app$it", 100) },
        rend = mapOf(index / 10 to index * 100L),
    )

    @Test fun performancePageHistoryStaysLevelAsProcessesChange() {
        PerfReader.stop()
        PerfPage().use { page ->
            page.start()
            Churn.assertFlat(
                800,
                Churn.Gauge("memory samples") { JSONObject(PerfReader.json()).getJSONObject("hist").getJSONArray("ram").length().toLong() },
                Churn.Gauge("renderer samples") { page.kept("stutterHist") },
                Churn.Gauge("process ids") { page.kept("prevProc") + page.kept("prevComm") },
                Churn.Gauge("renderer ids") { page.kept("prevRenderJiffies") },
                Churn.Gauge("sampler jobs") { page.jobs() },
            ) { index ->
                page.dump = perfDump(index)
                page.ticks(5)
            }
            assertEquals("a full memory history", 120, JSONObject(PerfReader.json()).getJSONObject("hist").getJSONArray("ram").length())
            assertEquals("a full renderer history", 120L, page.kept("stutterHist"))
        }
    }

    @Test fun restartingThePerformanceSamplerLeavesNothingBehind() {
        PerfReader.stop()
        PerfPage().use { page ->
            Churn.assertFlat(400, Churn.Gauge("sampler jobs") { page.jobs() }, Churn.threads()) { index ->
                page.dump = perfDump(index).takeIf { index % 3 != 0 } // the helper is away
                page.start()
                if (index % 4 != 0) page.ticks(index % 7)
                page.start() // a second start while one is running is ignored
                PerfReader.stop()
            }
        }
    }

    // ---- dashboard measurements ----

    @Test fun dashboardMeasurementsStayLevel() {
        val tasks = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
        var mode = 0
        fun newPipeline(): EntityTelemetryPipeline<EntityTelemetryAccumulator> {
            lateinit var own: EntityTelemetryPipeline<EntityTelemetryAccumulator>
            own = EntityTelemetryPipeline(scope, EntityTelemetryAccumulator(64), { it.size() > 0 }, {
                if (mode == 2) awaitCancellation()
                while (own.accumulator.drain() != null) if (mode == 1) throw IOException("disk i/o error")
            }, tasks)
            return own
        }
        var pipeline = newPipeline()
        val cache = BoundedSnapshotCache<String, IntArray>(10_000, 4)
        DashboardTelemetry.reset(installed = true)
        try {
            Churn.assertFlat(
                1_000,
                Churn.Gauge("entities waiting") { pipeline.accumulator.size().toLong() },
                Churn.Gauge("writer jobs") { scope.coroutineContext[Job]!!.children.count().toLong() },
                Churn.Gauge("ranked dashboards") { cache.sizeForTest().toLong() },
                Churn.Gauge("dashboard samples") {
                    JSONObject(DashboardTelemetry.json(true, true, 1, 0)).getInt("sampleCount").toLong()
                },
            ) { index ->
                val closing = index % 20 == 19
                mode = if (closing) 2 else index % 3 % 2 // write, fail, write; then close with a write under way
                val target = EntityTelemetryTarget(index / 5L, "address-${index / 30}", "/home")
                fun report(count: Int) = pipeline.admit({ pending ->
                    pending.admit(target, List(count) { "sensor.${index}_$it" }.associateWith { 1L }, setOf("sensor.gone_$index"), emptyMap())
                }, {})
                report(5)
                pipeline.accumulator.rekey(target, target.copy(instance = "home-assistant"))
                report(100) // more than it may hold
                tasks.scheduler.runCurrent()
                if (closing) {
                    report(5)
                    pipeline.close { it.discard() }
                    report(5)
                    tasks.scheduler.runCurrent()
                    pipeline = newPipeline()
                }
                val clock = start + index * 1_000L + if (index % 100 == 50) 3_650 * day else 0L
                cache.get("/dashboard-$index", clock) { IntArray(100) }
                DashboardTelemetry.record(EntityFilterProtocol.TrafficBatch(5_000, 1, 1, 1, 1, 0), index + 1L)
            }
        } finally {
            DashboardTelemetry.reset()
            scope.cancel()
        }
    }

    // ---- storage ----

    private fun healthyStorage(at: Long) = StorageHealthObservation(
        checkedAtMillis = at, usableBytes = 8L shl 30, totalBytes = 16L shl 30, mainDatabaseBytes = 1, walBytes = 0,
        sidecarBytes = 0, pageSizeBytes = 4_096, pageCount = 1, freelistCount = 0, schemaVersion = 1, quickCheck = StorageQuickCheck.OK,
    )

    @Test fun storageHealthKeepsNoListenerOrWorkerOfAStoppedService() {
        val authority = StorageHealthAuthority(StorageHealthPolicy())
        val hub = StorageHealthFailureHub(authority)
        val tasks = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + tasks)
        var deliveries = 0L
        // Counted before the closed check, so a listener that was closed but never let go still shows.
        val dispatch = StorageHealthListenerDispatch { deliveries++; it.run() }
        var openReads = 0L
        Churn.assertFlat(
            500,
            Churn.Gauge("listeners told of one change") {
                deliveries = 0
                authority.refresh(healthyStorage(System.nanoTime()))
                hub.recordDatabaseFailure("catalog-sync", IOException("disk i/o error"))
                deliveries
            },
            Churn.Gauge("service jobs") { scope.coroutineContext[Job]!!.children.count().toLong() },
            Churn.Gauge("reads left open") { openReads },
        ) { index ->
            val listener = dispatch.subscribe(authority) { if (index % 3 == 0) error("listener failed") }
            val reads = StorageHealthObservationQueue({ openReads++; Job() }, { it.cancel() })
            val recovery = StorageHealthRecoveryLifecycle(scope, longArrayOf(10, 20), { told -> hub.subscribe { deliveries++; told() } }) {
                reads.run { read ->
                    try {
                        if (index % 4 == 1) read.join() // the service stops while this read is under way
                        if (index % 4 == 2) throw IOException("disk i/o error")
                        authority.refresh(healthyStorage(index.toLong()))
                    } finally { openReads-- }
                } != null
            }
            hub.recordDatabaseFailure("catalog-sync", IOException("disk i/o error"))
            tasks.scheduler.advanceTimeBy(if (index % 4 == 3) 5 else 50)
            scope.launch { reads.run { openReads-- } }
            recovery.close()
            reads.close()
            listener.close()
            tasks.scheduler.runCurrent()
        }
        scope.cancel()
    }

    @Test fun filesLeftByStoppedProcessesAreSweptEveryDay() {
        val root = scratchDirectory("metrics-churn").toFile()
        val cache = File(root, "cache").apply { mkdirs() }
        val files = File(root, "files").apply { mkdirs() }
        val screenshots = File(files, "panel-screenshots").apply { mkdirs() }
        val rules = appOwnedDisposableFileRules(cache, files) { true }
        val directoryRules = appOwnedDisposableDirectoryRules(cache)
        Churn.assertFlat(
            300,
            Churn.Gauge("files and directories", 2) { root.walkTopDown().count().toLong() },
            Churn.openFiles(),
        ) { index ->
            val written = start + (if (index % 70 == 69) index - 1 else index) * day
            val image = index.toString(16).padStart(64, '0')
            val capture = File(cache, "${CompanionHelperProtocol.CAPTURE_DIRECTORY_PREFIX}$index-0")
            val left = listOf(
                File(cache, "hapaneld-dl-$index.apk"), File(cache, "panel-backup-$index.zip"),
                File(cache, "companion-prepare-$index.db-wal"), File(screenshots, "$image.png"),
                File(capture, CompanionHelperProtocol.capturePaths.first()),
            )
            left.forEach { it.parentFile!!.mkdirs(); it.writeText("left behind") }
            File(screenshots, "current").writeText(image)
            capture.walkBottomUp().forEach { it.setLastModified(written) }
            left.forEach { it.setLastModified(written) }
            capture.setLastModified(written)
            val sweeper = DisposableFileSweeper(processStartMillis = written + day / 2, nowMillis = { written + day })
            rules.forEach { sweeper.sweep(it) }
            directoryRules.forEach { sweeper.sweep(it) }
        }
        root.deleteRecursively()
    }
}
