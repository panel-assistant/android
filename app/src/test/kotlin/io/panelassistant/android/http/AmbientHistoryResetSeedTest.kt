package io.panelassistant.android.http

import io.panelassistant.android.control.AMBIENT_MINUTE_MS
import io.panelassistant.android.control.AMBIENT_RETENTION_MINUTES
import io.panelassistant.android.control.AmbientHistoryKey
import io.panelassistant.android.control.AmbientHistoryMinute
import io.panelassistant.android.control.AmbientHistoryRuntime
import io.panelassistant.android.control.AutoBrightnessController
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.ManualBrightnessAuthority
import io.panelassistant.android.control.ManualBrightnessPreferenceRecord
import io.panelassistant.android.control.ManualBrightnessPreferenceStore
import io.panelassistant.android.dashboard.EntityCatalogSchema
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haUrl
import io.panelassistant.android.sensors.HaAmbientHistoryMinute
import io.panelassistant.android.sensors.HaAmbientHistorySeed
import io.panelassistant.android.stableOwner
import java.sql.DriverManager
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant: after a reset, history older than the reset is not loaded again for that Home Assistant source.
 * The panel's own sensor has no history to load and is left out.
 *
 * Drives the controller as the service does, over the real table; only the Android SQLite calls are replaced.
 */
class AmbientHistoryResetSeedTest {
    private val fixture = PaneldServerHttpFixture()
    private val db = DriverManager.getConnection("jdbc:sqlite::memory:").also { db ->
        db.createStatement().use { it.execute(EntityCatalogSchema.AMBIENT_HISTORY_TABLE_SQL) }
    }
    private val resetMinute = System.currentTimeMillis() / AMBIENT_MINUTE_MS
    @Volatile private var nowMs = resetMinute * AMBIENT_MINUTE_MS + 30_000L
    private val week = listOf(resetMinute - AMBIENT_RETENTION_MINUTES + 10, resetMinute - 1_440, resetMinute - 1)
    private val saved = fixture.context.getSharedPreferences("auto-brightness-runtime", 0)
    private lateinit var controller: AutoBrightnessController

    init {
        fixture.values["ha_url"] = "http://homeassistant.local:8123"
        fixture.config.setAutoBrightness(true)
        start(HALL)
    }

    @After fun close() {
        controller.close()
        db.close()
        fixture.close()
    }

    @Test fun aRefreshAfterResetLoadsOnlyNewerMinutesForThatSource() {
        seed(HALL, week)
        assertEquals("the first seed fills the week", week, stored())
        val fetchedBeforeReset = history(HALL, week + resetMinute)

        controller.resetHistory()
        assertEquals("reset clears the week", emptyList<Long>(), stored())

        assertTrue(controller.seedHaHistory(fetchedBeforeReset))
        assertEquals("a week fetched before the reset stays out, with the minute that was under way", emptyList<Long>(), stored())

        nowMs += 5 * AMBIENT_MINUTE_MS
        val refreshed = week + resetMinute + (resetMinute + 1) + (resetMinute + 4)
        seed(HALL, refreshed)
        assertEquals("only minutes after the reset load", listOf(resetMinute + 1, resetMinute + 4), stored())
    }

    @Test fun theResetOutlivesARestartASiteChangeAndAnotherSource() {
        seed(HALL, week)
        controller.resetHistory()

        controller.close()
        start(HALL)
        seed(HALL, week)
        assertEquals("a restart does not bring the week back", emptyList<Long>(), stored())

        controller.updateSite(51.5, -0.1, "Europe/London")
        seed(HALL, week)
        assertEquals("nor does a site stated later", emptyList<Long>(), stored())

        select(DESK)
        seed(DESK, week)
        assertEquals("a newly chosen source loads its full week", week, stored())
        controller.resetHistory()

        select(HALL)
        nowMs += 2 * AMBIENT_MINUTE_MS
        seed(HALL, week + (resetMinute + 1))
        assertEquals("the first source keeps its own reset", listOf(resetMinute + 1), stored())
    }

    @Test fun onlyHomeAssistantResetsInsideTheRetainedWeekAreKept() {
        val before = saved.all.keys
        select("")
        controller.resetHistory()
        assertEquals("the panel's own sensor leaves nothing behind", before, saved.all.keys)

        select(HALL)
        controller.resetHistory()
        nowMs += AMBIENT_RETENTION_MINUTES * AMBIENT_MINUTE_MS
        select(DESK)
        controller.resetHistory()
        assertEquals("a reset a full week can still reach behind is kept", 2, (saved.all.keys - before).size)
        nowMs += AMBIENT_MINUTE_MS
        controller.resetHistory()
        assertEquals("an older one is dropped", 1, (saved.all.keys - before).size)
    }

    private fun select(entity: String) {
        fixture.config.setAutoBrightnessHaEntity(entity)
        controller.reapplyLatest()
    }

    private fun start(entity: String) {
        fixture.config.setAutoBrightnessHaEntity(entity)
        val inline = object : ScheduledThreadPoolExecutor(1) {
            override fun execute(command: Runnable) = command.run()
        }
        controller = AutoBrightnessController(
            fixture.context, BrightnessController(fixture.context), fixture.config,
            history = AmbientHistoryRuntime(
                fixture.context, { nowMs }, executor = inline,
                readRows = ::read,
                deleteRows = { context, source ->
                    db.prepareStatement("DELETE FROM ambient_lux_minute WHERE context_id=? AND source_id=?").use {
                        it.setString(1, context)
                        it.setString(2, source)
                        it.executeUpdate()
                    }
                },
                seedRows = { rows, _ ->
                    db.prepareStatement("INSERT OR IGNORE INTO ambient_lux_minute(context_id,source_id,minute) VALUES(?,?,?)").use {
                        for (row in rows) {
                            it.setString(1, row.key.contextId)
                            it.setString(2, row.key.sourceId)
                            it.setLong(3, row.key.minute)
                            it.executeUpdate()
                        }
                    }
                },
                resetMinutes = lazyOf(saved),
            ),
            wallClockMs = { nowMs },
            elapsedRealtimeMs = { 0L },
            preference = ManualBrightnessAuthority(NoPreference, { nowMs }, { 0L }, { 1 }),
            canWriteBrightness = { false },
        )
    }

    private fun read(context: String, source: String, from: Long, to: Long): List<AmbientHistoryMinute> =
        db.prepareStatement(
            "SELECT minute FROM ambient_lux_minute WHERE context_id=? AND source_id=? AND minute BETWEEN ? AND ? ORDER BY minute",
        ).use { query ->
            query.setString(1, context)
            query.setString(2, source)
            query.setLong(3, from)
            query.setLong(4, to)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(AmbientHistoryMinute(
                        AmbientHistoryKey(context, source, rows.getLong(1)), 42_000.0, 1_000L, 42.0, 42.0, 42.0, 1L, 0.0, 0L,
                    ))
                }
            }
        }

    /** Every stored minute, whatever its source or site. */
    private fun stored(): List<Long> = db.createStatement().use { statement ->
        statement.executeQuery("SELECT minute FROM ambient_lux_minute ORDER BY minute").use { rows ->
            buildList { while (rows.next()) add(rows.getLong(1)) }
        }
    }

    private fun history(entity: String, minutes: List<Long>) = HaAmbientHistorySeed(
        entity, fixture.config.haUrl, fixture.config.haAuthSnapshot().stableOwner(),
        minutes.map { HaAmbientHistoryMinute(it, 420_000.0, 10_000L, 42.0, 42.0, 42.0, 1L, 37_612.0, 10_000L) },
    )

    private fun seed(entity: String, minutes: List<Long>) =
        assertTrue("the $entity history was admitted", controller.seedHaHistory(history(entity, minutes)))

    private object NoPreference : ManualBrightnessPreferenceStore {
        override fun load(): ManualBrightnessPreferenceRecord? = null
        override fun save(record: ManualBrightnessPreferenceRecord) = error("No manual preference")
        override fun clear() = Unit
    }

    private companion object {
        const val HALL = "sensor.hall_illuminance"
        const val DESK = "sensor.desk_illuminance"
    }
}
