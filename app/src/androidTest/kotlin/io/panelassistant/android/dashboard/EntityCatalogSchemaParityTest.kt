package io.panelassistant.android.dashboard

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Proves that a freshly created database and one from version 1.0.0 end up with the same realized schema.
 * [EntityCatalogStore.onCreate] is hand-maintained separately from [EntityCatalogSchema]'s steps, so the two can
 * silently diverge: a column added only to onCreate is missing on every upgraded panel, and a step added only to the
 * plan is missing on every fresh install. No other test reads the realized schema, and asserting on migration SQL
 * strings cannot catch this.
 *
 * The shared fixture is deliberately a *literal copy of what the v1.0.0 tag shipped* rather than a reference to
 * today's production constants. Deriving the baseline from current code would inherit any drift and make the
 * comparison vacuous.
 *
 * Comparison is semantic (columns, declared types, nullability, defaults, primary-key position,
 * indexes and foreign keys) rather than raw `sqlite_master` text, because `ALTER TABLE ADD COLUMN`
 * legitimately leaves different DDL text for an identical schema.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class EntityCatalogSchemaParityTest {
    private val context = HistoricalCatalogFixture.isolatedContext(
        ApplicationProvider.getApplicationContext<Context>(), "schema-parity",
    )

    @Before fun cleanBefore() = clean()
    @After fun cleanAfter() = clean()

    @Test fun freshCreateAndADatabaseFromVersion1HaveTheSameSchema() {
        val fresh = EntityCatalogStore(context).use { schemaFingerprint(it.writableDatabase) }
        clean()
        HistoricalCatalogFixture.create(context).close()
        val upgraded = EntityCatalogStore(context).use { store ->
            assertEquals(EntityCatalogSchema.CURRENT_VERSION, store.writableDatabase.version)
            schemaFingerprint(store.writableDatabase)
        }

        if (fresh != upgraded) {
            throw AssertionError(
                "onCreate and a database from 1.0.0 disagree.\n" +
                    "Every schema change must be applied to BOTH onCreate and an EntityCatalogSchema step.\n" +
                    firstDifference(fresh, upgraded),
            )
        }
    }

    private fun <T> rows(db: SQLiteDatabase, sql: String, row: (Cursor) -> T): List<T> =
        db.rawQuery(sql, emptyArray()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(row(cursor)) }
        }

    private fun schemaFingerprint(db: SQLiteDatabase): String {
        val out = StringBuilder()
        val tables = rows(db, "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name") {
            it.getString(0)
        }
        for (table in tables) {
            out.append("TABLE ").append(table).append('\n')
            // table_info: cid|name|type|notnull|dflt_value|pk. Ordinal position is deliberately excluded so a
            // column appended by ALTER TABLE compares equal to the same column declared inline in onCreate.
            rows(db, "PRAGMA table_info($table)") { cursor ->
                "  COL ${cursor.getString(1)} ${cursor.getString(2)} " +
                    "notnull=${cursor.getInt(3)} default=${cursor.getString(4) ?: "-"} pk=${cursor.getInt(5)}"
            }.sorted().forEach { out.append(it).append('\n') }
            // foreign_key_list: id|seq|table|from|to|on_update|on_delete|match
            rows(db, "PRAGMA foreign_key_list($table)") { cursor ->
                "  FK -> ${cursor.getString(2)}(${cursor.getString(4)}) from=${cursor.getString(3)} " +
                    "onDelete=${cursor.getString(6)}"
            }.sorted().forEach { out.append(it).append('\n') }
        }
        val indexes = rows(db, "SELECT name FROM sqlite_master WHERE type='index' AND name NOT LIKE 'sqlite_%' ORDER BY name") {
            it.getString(0)
        }
        for (index in indexes) {
            val columns = rows(db, "PRAGMA index_info($index)") { it.getString(2) ?: "<expr>" }
            out.append("INDEX ").append(index).append('(').append(columns.joinToString(",")).append(")\n")
        }
        return out.toString()
    }

    private fun firstDifference(fresh: String, upgraded: String): String {
        val a = fresh.lines()
        val b = upgraded.lines()
        (a - b.toSet()).firstOrNull()?.let { return "only after fresh onCreate: $it" }
        (b - a.toSet()).firstOrNull()?.let { return "only in a database from 1.0.0: $it" }
        return "fresh:\n$fresh\nupgraded:\n$upgraded"
    }

    private fun clean() = HistoricalCatalogFixture.clean(context)
}
