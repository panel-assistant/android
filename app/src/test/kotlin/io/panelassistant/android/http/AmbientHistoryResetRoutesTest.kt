package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.route
import io.ktor.server.testing.testApplication
import io.panelassistant.android.control.AMBIENT_MINUTE_MS
import io.panelassistant.android.control.AmbientHistoryKey
import io.panelassistant.android.control.AmbientHistoryMinute
import io.panelassistant.android.control.AmbientHistoryRuntime
import io.panelassistant.android.control.AutoBrightnessController
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.ManualBrightnessAuthority
import io.panelassistant.android.control.ManualBrightnessPreferenceRecord
import io.panelassistant.android.control.ManualBrightnessPreferenceStore
import io.panelassistant.android.dashboard.EntityCatalogSchema
import java.sql.DriverManager
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientHistoryResetRoutesTest {
    @Test fun aChartReadQueuedBeforeResetCannotBringBackDeletedReadings() {
        PaneldServerHttpFixture().use { fixture ->
            DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
                db.createStatement().use { it.execute(EntityCatalogSchema.AMBIENT_HISTORY_TABLE_SQL) }
                val minute = System.currentTimeMillis() / AMBIENT_MINUTE_MS - 45
                val clock = AtomicLong(minute * AMBIENT_MINUTE_MS)
                val fifo = ConcurrentLinkedQueue<Runnable>()
                val executor = object : ScheduledThreadPoolExecutor(1) {
                    override fun execute(command: Runnable) { fifo.add(command) }
                }
                fun drain() {
                    while (true) (fifo.poll() ?: return).run()
                }
                fun stored() = db.createStatement().use { statement ->
                    statement.executeQuery("SELECT COUNT(*) FROM ambient_lux_minute").use { it.next(); it.getInt(1) }
                }
                val history = AmbientHistoryRuntime(
                    fixture.context, clock::get, executor = executor,
                    readRows = { context, source, start, end ->
                        db.prepareStatement(
                            "SELECT minute FROM ambient_lux_minute WHERE context_id=? AND source_id=? AND minute BETWEEN ? AND ? ORDER BY minute",
                        ).use { query ->
                            query.setString(1, context)
                            query.setString(2, source)
                            query.setLong(3, start)
                            query.setLong(4, end)
                            query.executeQuery().use { rows ->
                                buildList {
                                    while (rows.next()) add(AmbientHistoryMinute(
                                        AmbientHistoryKey(context, source, rows.getLong(1)),
                                        42_000.0, 1_000L, 42.0, 42.0, 42.0, 1L, 0.0, 0L,
                                    ))
                                }
                            }
                        }
                    },
                    deleteRows = { context, source ->
                        db.prepareStatement("DELETE FROM ambient_lux_minute WHERE context_id=? AND source_id=?").use {
                            it.setString(1, context)
                            it.setString(2, source)
                            it.executeUpdate()
                        }
                    },
                )
                fixture.config.setAutoBrightness(false)
                val preferences = object : ManualBrightnessPreferenceStore {
                    override fun load(): ManualBrightnessPreferenceRecord? = null
                    override fun save(record: ManualBrightnessPreferenceRecord) = error("No manual preference")
                    override fun clear() = Unit
                }
                AutoBrightnessController(
                    fixture.context, BrightnessController(fixture.context), fixture.config,
                    history = history, wallClockMs = clock::get,
                    preference = ManualBrightnessAuthority(preferences, clock::get, { 0L }, { 1 }),
                ).use { controller ->
                    val api = ServiceAutoBrightnessHttpApi(
                        { fixture.config }, { controller }, { error("No sensor access") }, { error("No HA access") }, {},
                    )
                    testApplication {
                        application {
                            paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                                route("/api/v1") { autoBrightnessRoutes(api, { true }, { _, _ -> null }) }
                            }
                        }
                        suspend fun chart(): Int {
                            val response = client.get("/api/v1/auto-brightness/history?hours=24")
                            assertEquals(HttpStatusCode.OK, response.status)
                            return JSONObject(response.bodyAsText()).getJSONArray("points").length()
                        }
                        // The first chart request selects the controller's actual sensor partition.
                        assertEquals(0, chart())
                        db.prepareStatement("INSERT INTO ambient_lux_minute(context_id,source_id,minute) VALUES(?,?,?)").use {
                            it.setString(1, history.currentContextId())
                            it.setString(2, history.currentSourceId())
                            for (time in listOf(minute, minute + 15)) {
                                it.setLong(3, time)
                                it.executeUpdate()
                            }
                        }
                        drain()
                        assertEquals(1, chart())
                        clock.addAndGet(15 * AMBIENT_MINUTE_MS)
                        assertEquals(1, chart())
                        drain()
                        assertEquals("a clock step refreshes the chart without a new sample", 2, chart())

                        clock.addAndGet(15 * AMBIENT_MINUTE_MS)
                        assertEquals(2, chart())
                        assertTrue("chart refresh is queued", fifo.isNotEmpty())
                        assertEquals(HttpStatusCode.OK, client.post("/api/v1/auto-brightness/reset").status)
                        assertEquals("reset clears the chart immediately", 0, chart())
                        assertEquals("deletion is still queued", 2, stored())
                        drain()
                        assertEquals("reset removed the stored minutes", 0, stored())
                        assertEquals("the chart must stay empty after the queue drains", 0, chart())
                        assertTrue("the cache must stay empty too", history.history().isEmpty())
                    }
                }
            }
        }
    }
}
