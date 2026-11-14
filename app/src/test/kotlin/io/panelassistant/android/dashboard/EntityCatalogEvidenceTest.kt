package io.panelassistant.android.dashboard

import android.database.Cursor
import io.panelassistant.android.testsupport.scratchDirectory
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** Executes the store's query and Cursor consumer; SQLite, ordering and snapshot rules are real. */
class EntityCatalogEvidenceTest {
    @Test fun exactStoredSourceAndCompleteOrderedStaticSetRetainOrphansAndIgnoreOtherScopes() = database { db ->
        val source = " {\"views\":[{\"title\":\"Café ☀\"}]}\n"
        seed(db, source)
        member(db, "sensor.z_orphan")
        member(db, "light.a")
        member(db, "sensor.runtime", static = false)
        member(db, "sensor.other_path", path = "other")
        member(db, "sensor.other_instance", instance = "other")
        val result = read(db)
        assertTrue(result.toString(), result.getBoolean("available"))
        assertEquals(source, result.getString("source_json"))
        assertEquals(sha256(source), result.getString("source_utf8_sha256"))
        val nativeHash = result.getJSONObject("native_config_hash").getString("value")
        assertEquals(DashboardConfigurationLint.revision(source), nativeHash)
        assertEquals(16, nativeHash.length)
        assertEquals(sha256(EntityLearningProtocol.canonical(JSONObject(source))).take(16), nativeHash)
        assertEquals(64, result.getString("source_utf8_sha256").length)
        assertFalse(result.getJSONObject("native_config_hash").getString("algorithm").contains("pa-lovelace"))
        assertEquals(listOf("light.a", "sensor.z_orphan"), ids(result))
        assertEquals(7, result.getInt("analyzer_policy_version"))
        assertEquals(9L, result.getLong("sync_generation"))
        assertEquals(123L, result.getLong("last_sync_at"))
        assertEquals("home", result.getString("path"))
        assertEquals("instance", result.getString("instance"))
    }

    @Test fun emptyStaticSetIsCompleteAndChangingOnlyMembershipChangesCohort() = database { db ->
        seed(db)
        val empty = read(db)
        assertTrue(empty.getBoolean("available"))
        assertEquals(emptyList<String>(), ids(empty))
        member(db, "sensor.orphan")
        val changed = read(db)
        assertEquals(empty.getString("source_utf8_sha256"), changed.getString("source_utf8_sha256"))
        assertNotEquals(cohort(empty), cohort(changed))
        assertEquals(cohort(changed), cohort(read(db)))
        assertEquals(64, cohort(changed).length)
        val fields = JSONObject(changed.toString()).apply { remove("cohort") }
        assertEquals("native-dashboard-evidence-v1", changed.getJSONObject("cohort").getString("algorithm"))
        assertEquals(sha256("native-dashboard-evidence-v1\n" + EntityLearningProtocol.canonical(fields)), cohort(changed))
        assertNotEquals(changed.getString("source_utf8_sha256"), cohort(changed))
    }

    @Test fun cohortBindsSourceAndNativeSyncMetadataEvenWhenStaticSetIsUnchanged() = database { db ->
        seed(db)
        member(db, "sensor.fixed")
        var previous = cohort(read(db))
        for (change in listOf(
            "config_json='{\"changed\":true}'",
            "config_hash='" + "b".repeat(16) + "'",
            "analyzer_policy_version=8", "sync_generation=10", "last_sync_at=124",
        )) {
            db.createStatement().use { it.executeUpdate("UPDATE dashboard SET $change") }
            val current = read(db)
            assertTrue(current.toString(), current.getBoolean("available"))
            assertEquals(listOf("sensor.fixed"), ids(current))
            assertNotEquals(change, previous, cohort(current))
            previous = cohort(current)
        }
    }

    @Test fun missingScopeAndInvalidStoredSourceOrStaticIdAreUnavailable() = database { db ->
        assertUnavailable(read(db))
        for (invalid in listOf("not-json", "[]", "{foo:bar}", "{\"a\":1,}", "{'a':1}", "{} trailing", "{\"n\":01}")) {
            seed(db, invalid)
            assertUnavailable(read(db))
        }
        seed(db)
        db.createStatement().use { it.executeUpdate("UPDATE dashboard SET config_hash='" + "g".repeat(16) + "'") }
        assertUnavailable(read(db))
        seed(db)
        member(db, "not an entity")
        assertUnavailable(read(db))
    }

    @Test fun corruptSqliteTextBytesRefuseEvidenceInsteadOfHashingReplacementCharacters() = database { db ->
        seed(db)
        // Actual SQLite TEXT can contain invalid UTF8. A String read would silently substitute U+FFFD.
        db.createStatement().use { it.executeUpdate("UPDATE dashboard SET config_json=CAST(X'7b2278223a2280227d' AS TEXT)") }
        query(db).use { rows ->
            assertTrue(rows.next())
            assertEquals("7B2278223A2280227D", rows.getString("source_hex"))
        }
        assertUnavailable(read(db))
    }

    @Test fun sourceLimitCountsUtf8BytesAndSuppressesOversizeBeforeCursorConsumption() = database { db ->
        seed(db, "{\"x\":\"" + "é".repeat(65_536) + "\"}")
        query(db).use { rows ->
            assertTrue(rows.next())
            assertNull("SQLite must suppress source before a CursorWindow could materialize it", rows.getString("source_hex"))
            assertFalse(rows.next())
        }
        assertUnavailable(read(db))
        seed(db, "{\"x\":\"" + "x".repeat(128 * 1024 - 8) + "\"}")
        assertTrue("exactly 128KiB source", read(db).getBoolean("available"))
    }

    @Test fun staticCountAndRawByteLimitsRefuseCompleteSetInsteadOfTruncating() = database { db ->
        seed(db)
        db.autoCommit = false
        repeat(10_000) { member(db, "a.e" + it.toString(36)) }
        db.commit(); db.autoCommit = true
        assertEquals("exactly 10000 short IDs remain below the byte cap", 10_000, ids(read(db)).size)
        member(db, "a.last")
        assertUnavailable(read(db))
        db.createStatement().use { it.executeUpdate("DELETE FROM dashboard_entity") }
        db.autoCommit = false
        repeat(300) { member(db, "sensor." + "x".repeat(230) + it) }
        db.commit(); db.autoCommit = true
        query(db).use { rows ->
            assertTrue(rows.next())
            assertNull("oversized aggregate must not enter CursorWindow", rows.getString("ids_hex"))
        }
        assertUnavailable(read(db))
    }

    @Test fun runtimeOnlyMembershipStillCountsTowardBoundedScopeWork() = database { db ->
        seed(db)
        member(db, "a.static")
        db.autoCommit = false
        repeat(9_999) { member(db, "a.e" + it.toString(36), static = false) }
        db.commit(); db.autoCommit = true
        assertEquals(listOf("a.static"), ids(read(db)))
        member(db, "a.overflow", static = false)
        assertUnavailable(read(db))
    }

    @Test fun oversizedIndividualMembershipIdIsSuppressedAndRefusedEvenWhenRuntimeOnly() = database { db ->
        seed(db)
        member(db, "a." + "x".repeat(253))
        assertTrue("255 UTF8 bytes are valid", read(db).getBoolean("available"))
        member(db, "a." + "x".repeat(254), static = false)
        query(db).use { rows ->
            assertTrue(rows.next())
            assertNull("bad individual ID suppresses all variable output", rows.getString("ids_hex"))
            assertNull(rows.getString("source_hex"))
        }
        assertUnavailable(read(db))
    }

    @Test fun oversizedMetadataAndJsonEscapingExpansionAreUnavailable() = database { db ->
        seed(db)
        db.prepareStatement("UPDATE dashboard SET config_hash=?").use { it.setString(1, "h".repeat(4097)); it.executeUpdate() }
        assertUnavailable(read(db))
        // Stored JSON is in bounds but embedding its exact text doubles these backslashes.
        seed(db, "{\"x\":\"" + "\\\\".repeat(60_000) + "\"}")
        assertUnavailable(read(db))
    }

    @Test fun malformedHexProjectionCannotYieldPartialSuccessfulEvidence() = database { db ->
        seed(db)
        member(db, "sensor.valid")
        query(db).use { rows ->
            val cursor = cursor(rows, mapOf("ids_hex" to "GG"))
            assertUnavailable(JSONObject(EntityCatalogEvidence.consume(cursor, "instance", "home")))
        }
    }

    @Test fun oneResultRowKeepsSourceAndMembershipTogetherAcrossWriterCommit() {
        val directory = scratchDirectory("catalog-evidence-snapshot").toFile()
        try {
            val url = "jdbc:sqlite:${File(directory, "catalog.db")}"
            DriverManager.getConnection(url).use { reader ->
                schema(reader)
                reader.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
                seed(reader, "{\"cohort\":\"A\"}")
                member(reader, "sensor.a")
                query(reader).use { rows ->
                    assertTrue(rows.next()) // Pin the single SQLite statement snapshot before the commit.
                    DriverManager.getConnection(url).use { writer ->
                        writer.autoCommit = false
                        seed(writer, "{\"cohort\":\"B\"}")
                        writer.createStatement().use { it.executeUpdate("DELETE FROM dashboard_entity") }
                        member(writer, "sensor.b")
                        writer.commit()
                    }
                    val captured = JSONObject(EntityCatalogEvidence.consume(cursor(rows, alreadyOnRow = true), "instance", "home"))
                    assertEquals("{\"cohort\":\"A\"}", captured.getString("source_json"))
                    assertEquals(listOf("sensor.a"), ids(captured))
                }
                val after = read(reader)
                assertEquals("{\"cohort\":\"B\"}", after.getString("source_json"))
                assertEquals(listOf("sensor.b"), ids(after))
            }
        } finally { directory.deleteRecursively() }
    }

    private fun schema(db: Connection) = db.createStatement().use {
        it.execute(EntityCatalogSchema.DASHBOARD_TABLE_SQL)
        it.execute(EntityCatalogSchema.DASHBOARD_ENTITY_TABLE_SQL)
    }
    private fun database(block: (Connection) -> Unit) = DriverManager.getConnection("jdbc:sqlite::memory:").use { schema(it); block(it) }
    private fun seed(db: Connection, source: String = "{}") {
        db.prepareStatement("INSERT OR REPLACE INTO dashboard(instance,path,config_json,config_hash,analyzer_policy_version,sync_generation,last_sync_at) VALUES('instance','home',?,?,7,9,123)").use {
            it.setString(1, source)
            it.setString(2, runCatching { DashboardConfigurationLint.revision(source) }.getOrElse { DashboardConfigurationLint.revision("{}") })
            it.executeUpdate()
        }
    }
    private fun member(db: Connection, id: String, static: Boolean = true, instance: String = "instance", path: String = "home") {
        db.prepareStatement("INSERT OR REPLACE INTO dashboard_entity(instance,path,entity_id,referenced_by_config,referenced_at_runtime) VALUES(?,?,?,?,1)").use {
            it.setString(1, instance); it.setString(2, path); it.setString(3, id); it.setInt(4, if (static) 1 else 0); it.executeUpdate()
        }
    }
    private fun query(db: Connection): ResultSet = db.prepareStatement(EntityCatalogEvidence.SQL).run {
        closeOnCompletion()
        EntityCatalogEvidence.selectionArgs("instance", "home").forEachIndexed { index, value -> setString(index + 1, value) }
        executeQuery()
    }
    private fun read(db: Connection): JSONObject = query(db).use { JSONObject(EntityCatalogEvidence.consume(cursor(it), "instance", "home")) }
    private fun ids(json: JSONObject): List<String> = json.getJSONArray("static_ids").let { array -> (0 until array.length()).map(array::getString) }
    private fun cohort(json: JSONObject): String = json.getJSONObject("cohort").getString("sha256")
    private fun assertUnavailable(json: JSONObject) {
        assertFalse(json.toString(), json.getBoolean("available"))
        assertTrue(json.toString(), json.getString("reason").isNotBlank())
        assertFalse(json.has("source_json"))
        assertFalse(json.has("static_ids"))
    }
    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    /** Minimal platform adapter only; every column value comes from the production query's ResultSet. */
    private fun cursor(rows: ResultSet, overrides: Map<String, String> = emptyMap(), alreadyOnRow: Boolean = false): Cursor {
        val names = (1..rows.metaData.columnCount).map { rows.metaData.getColumnLabel(it) }
        var initial = alreadyOnRow
        fun column(args: Array<out Any?>?) = (args!![0] as Int) + 1
        return Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            when (method.name) {
                "moveToFirst", "moveToNext" -> if (initial) { initial = false; true } else rows.next()
                "getColumnIndex", "getColumnIndexOrThrow" -> names.indexOf(args!![0] as String).also { if (it < 0 && method.name.endsWith("OrThrow")) error("Unknown column ${args[0]}") }
                "getString" -> overrides[names[column(args) - 1]] ?: rows.getString(column(args))
                "getLong" -> rows.getLong(column(args))
                "getInt" -> rows.getInt(column(args))
                "isNull" -> rows.getObject(column(args)) == null
                "close" -> { rows.close(); null }
                "isClosed" -> rows.isClosed
                else -> error("Unexpected Cursor operation ${method.name}")
            }
        } as Cursor
    }
}
