package io.panelassistant.android.dashboard

import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Test

class AmbientHistoryRetentionTest {
    @Test fun aWriteAfterTheClockStepsBackKeepsTheNewestReadings() {
        val now = 100_000L
        val oldest = ambientOldestMinute(now)
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { statement ->
                statement.execute(EntityCatalogSchema.AMBIENT_HISTORY_TABLE_SQL)
                for (minute in listOf(oldest - 1, oldest, now, now + 60)) {
                    statement.execute("INSERT INTO ambient_lux_minute(context_id,source_id,minute) VALUES('room','panel',$minute)")
                }
            }
            pruneAmbientHistory({ sql, args ->
                db.prepareStatement(sql).use { statement ->
                    args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
                    statement.executeUpdate()
                }
            }, now, "room", "panel")
            val kept = db.createStatement().use { statement ->
                statement.executeQuery("SELECT minute FROM ambient_lux_minute ORDER BY minute").use { rows ->
                    buildList { while (rows.next()) add(rows.getLong(1)) }
                }
            }
            assertEquals(listOf(oldest, now, now + 60), kept)
        }
    }
}
