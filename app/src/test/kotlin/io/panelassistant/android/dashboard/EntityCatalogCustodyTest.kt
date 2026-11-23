package io.panelassistant.android.dashboard

import android.database.Cursor
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Production SQL and Cursor consumer against SQLite, including committed snapshot custody. */
class EntityCatalogCustodyTest {
    @Test fun instanceIntentRetainsManualOrphansRawOwnersAndIgnoredPaths() = database { db ->
        seed(db)
        member(db, "sensor.static_orphan", static = true)
        member(db, "sensor.pin_orphan", path = "/other", pinned = 1)
        member(db, "light.excluded_orphan", excluded = 1)
        member(db, "sensor.both", pinned = 1, excluded = 1)
        member(db, "sensor.runtime")
        member(db, "sensor.foreign", instance = "foreign", pinned = 1)
        setting(db, "dashboard_entity_override_instance", "8:instance/captured")
        setting(db, "dashboard_entity_overrides", "+sensor.pin_orphan\n-light.excluded_orphan")
        setting(db, "dashboard_entity_filter_instance", "7:foreign/home")
        setting(db, "dashboard_entity_filter_ids", "sensor.stored_filter")
        ignored(db, "/home", "a".repeat(16), 123)
        ignored(db, "/other", "b".repeat(16), 124)
        ignored(db, "/other", "c".repeat(16), 125, "foreign")
        val result = read(db)
        assertTrue(result.toString(), result.getBoolean("available"))
        assertEquals(listOf("sensor.static_orphan"), strings(result.getJSONArray("static_ids")))
        val custody = result.getJSONObject("custody")
        assertEquals("ha_instance", custody.getString("intent_scope"))
        val manual = objects(custody.getJSONArray("manual"))
        assertEquals(listOf("light.excluded_orphan", "sensor.both", "sensor.pin_orphan"), manual.map { it.getString("entity_id") }.sorted())
        assertEquals("/other", manual.single { it.getString("entity_id") == "sensor.pin_orphan" }.getString("path"))
        val both = manual.single { it.getString("entity_id") == "sensor.both" }
        assertTrue(both.getBoolean("pinned"))
        assertTrue(both.getBoolean("excluded"))
        val decisions = objects(custody.getJSONArray("ignored"))
        assertEquals(listOf("/home", "/other"), decisions.map { it.getString("path") })
        assertEquals(listOf(123L, 124L), decisions.map { it.getLong("ignored_at") })
        val settings = custody.getJSONObject("raw_settings")
        assertEquals("8:instance/captured", settings.getJSONObject("dashboard_entity_override_instance").getString("value_text"))
        assertEquals("7:foreign/home", settings.getJSONObject("dashboard_entity_filter_instance").getString("value_text"))
        assertEquals("+sensor.pin_orphan\n-light.excluded_orphan", settings.getJSONObject("dashboard_entity_overrides").getString("value_text"))
        assertEquals("string", settings.getJSONObject("dashboard_entity_overrides").getString("value_type"))
        assertEquals(42L, settings.getJSONObject("dashboard_entity_overrides").getLong("updated_at"))
        val owners = custody.getJSONObject("encoded_owner_match")
        assertTrue(owners.getBoolean("override_instance"))
        assertFalse(owners.getBoolean("filter_target"))
        assertFalse(owners.getBoolean("applied_target"))
        setting(db, "dashboard_entity_override_instance", "7:foreign/captured")
        val stale = read(db).getJSONObject("custody")
        assertFalse(stale.getJSONObject("encoded_owner_match").getBoolean("override_instance"))
        assertEquals("+sensor.pin_orphan\n-light.excluded_orphan", stale.getJSONObject("raw_settings")
            .getJSONObject("dashboard_entity_overrides").getString("value_text"))
    }

    @Test fun missingAndEmptyRawSettingsStayDistinctAndUnselectedSecretsStayAbsent() = database { db ->
        seed(db)
        setting(db, "dashboard_entity_overrides", "")
        setting(db, "ha_token", "secret-token-canary")
        setting(db, "dashboard_entity_overrides", "foreign-namespace-canary", namespace = "unrelated")
        setting(db, "dashboard_entity_unselected", "unselected-key-canary")
        val result = read(db)
        val settings = result.getJSONObject("custody").getJSONObject("raw_settings")
        assertTrue(settings.has("dashboard_entity_filter_ids"))
        assertTrue(settings.isNull("dashboard_entity_filter_ids"))
        assertEquals("", settings.getJSONObject("dashboard_entity_overrides").getString("value_text"))
        assertEquals(12, settings.length())
        for (secret in listOf("ha_token", "secret-token-canary", "foreign-namespace-canary", "dashboard_entity_unselected", "unselected-key-canary")) {
            assertFalse(secret, result.toString().contains(secret))
        }
        val before = custodyHash(result)
        setting(db, "ha_token", "another-secret")
        assertEquals(before, custodyHash(read(db)))
        setting(db, "dashboard_entity_filter_ids", "")
        assertNotEquals(before, custodyHash(read(db)))
    }

    @Test fun custodyFingerprintChangesForEachDurableCustodyFactWhileLegacyCohortStaysStable() = database { db ->
        seed(db)
        member(db, "sensor.pin", pinned = 1)
        ignored(db, "/home", "a".repeat(16), 1)
        setting(db, "dashboard_entity_overrides", "+sensor.pin")
        val original = read(db)
        assertEquals("native-dashboard-custody-v1", original.getJSONObject("custody_cohort").getString("algorithm"))
        assertEquals(64, custodyHash(original).length)
        val bound = JSONObject().put("cohort", original.getJSONObject("cohort")).put("custody", original.getJSONObject("custody"))
        val canonicalBytes = ("native-dashboard-custody-v1\n" + EntityLearningProtocol.canonical(bound)).toByteArray(Charsets.UTF_8)
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(canonicalBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(expectedHash, custodyHash(original))
        var previous = custodyHash(original)
        for (sql in listOf(
            "UPDATE dashboard_entity SET excluded=1 WHERE entity_id='sensor.pin'",
            "UPDATE dashboard_ignored_issue SET ignored_at=2",
            "UPDATE dashboard_ignored_issue SET fingerprint='bbbbbbbbbbbbbbbb'",
            "UPDATE app_state SET updated_at=43 WHERE state_key='dashboard_entity_overrides'",
            "UPDATE app_state SET value_text='-sensor.pin' WHERE state_key='dashboard_entity_overrides'",
        )) {
            execute(db, sql)
            val result = read(db)
            assertTrue(result.toString(), result.getBoolean("available"))
            assertEquals(original.getJSONObject("cohort").toString(), result.getJSONObject("cohort").toString())
            assertNotEquals(sql, previous, custodyHash(result))
            previous = custodyHash(result)
        }
        assertEquals(previous, custodyHash(read(db)))
    }

    @Test fun oneStatementKeepsSourceStaticManualIgnoredAndSettingsTogetherAcrossCommit() {
        val directory = scratchDirectory("catalog-custody-snapshot").toFile()
        try {
            val url = "jdbc:sqlite:${File(directory, "catalog.db")}"
            DriverManager.getConnection(url).use { reader ->
                schema(reader)
                execute(reader, "PRAGMA journal_mode=WAL")
                cohort(reader, "a")
                query(reader).use { rows ->
                    assertTrue(rows.next())
                    DriverManager.getConnection(url).use { writer ->
                        writer.autoCommit = false
                        cohort(writer, "b")
                        writer.commit()
                    }
                    assertCohort(JSONObject(EntityCatalogEvidence.consume(cursor(rows, true), "instance", "/home", true)), "a")
                    assertFalse("the complete projection occupies one result row", rows.next())
                }
                assertCohort(read(reader), "b")
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun invalidSqliteTypesFlagsAndUtf8CannotYieldPartialSuccessfulCustody() = database { db ->
        for (corruption in listOf(
            "UPDATE app_state SET value_text=CAST(X'80' AS TEXT)",
            "UPDATE app_state SET value_text=X'80'",
            "UPDATE app_state SET value_text=NULL",
            "UPDATE app_state SET value_type='integer'",
            "UPDATE app_state SET updated_at='invalid'",
            "UPDATE dashboard_entity SET pinned=2",
            "UPDATE dashboard_entity SET entity_id=CAST(X'80' AS TEXT)",
            "UPDATE dashboard_ignored_issue SET fingerprint=CAST(X'80' AS TEXT)",
            "UPDATE dashboard_ignored_issue SET ignored_at='invalid'",
        )) {
            clearCustody(db)
            seed(db)
            setting(db, "dashboard_entity_overrides", "+sensor.pin")
            member(db, "sensor.pin", pinned = 1)
            ignored(db, "/home", "a".repeat(16), 1)
            execute(db, corruption)
            assertUnavailable(read(db), corruption)
        }
    }

    @Test fun selectedStateByteCapSuppressesSqlPayloadBeforeConsumption() = database { db ->
        seed(db)
        val maximumValueBytes = 64 * 1024 - "dashboard_entity_overrides".length - "string".length
        setting(db, "dashboard_entity_overrides", "x".repeat(maximumValueBytes))
        assertSqlBounds(db, true)
        assertTrue(read(db).getBoolean("available"))
        setting(db, "dashboard_entity_overrides", "x".repeat(maximumValueBytes + 1))
        assertSqlBounds(db, false)
        assertUnavailable(read(db))
    }

    @Test fun ignoredCountAndManualCountCapsRefuseWholeInventory() = database { db ->
        seed(db)
        repeat(128) { ignored(db, "/home", it.toString(16).padStart(16, '0'), 1) }
        assertSqlBounds(db, true)
        assertEquals(128, read(db).getJSONObject("custody").getJSONArray("ignored").length())
        ignored(db, "/home", "f".repeat(16), 1)
        assertSqlBounds(db, false)
        assertUnavailable(read(db))
        execute(db, "DELETE FROM dashboard_ignored_issue")
        db.autoCommit = false
        repeat(10_000) { member(db, "a." + it.toString(36), path = "/", pinned = 1) }
        db.commit(); db.autoCommit = true
        assertSqlBounds(db, true)
        assertUnavailable(read(db)) // Complete expanded JSON exceeds the response ceiling.
        member(db, "a.last", path = "/", pinned = 1)
        assertSqlBounds(db, false)
        assertUnavailable(read(db))
    }

    @Test fun completeManualAndIgnoredByteCapsIncludeRetainedPaths() = database { db ->
        seed(db)
        val retainedPath = "/" + "p".repeat(4079)
        repeat(16) { member(db, "sensor." + it.toString().padStart(9, '0'), path = retainedPath, pinned = 1) }
        assertSqlBounds(db, true)
        assertEquals(16, read(db).getJSONObject("custody").getJSONArray("manual").length())
        execute(db, "UPDATE dashboard_entity SET path=path || 'x' WHERE entity_id='sensor.000000000'")
        assertSqlBounds(db, false)
        assertUnavailable(read(db))
        execute(db, "DELETE FROM dashboard_entity")
        repeat(16) { ignored(db, retainedPath, it.toString(16).padStart(16, '0'), 1) }
        assertSqlBounds(db, true)
        assertEquals(16, read(db).getJSONObject("custody").getJSONArray("ignored").length())
        execute(db, "UPDATE dashboard_ignored_issue SET path=path || 'x' WHERE fingerprint='0000000000000000'")
        assertSqlBounds(db, false)
        assertUnavailable(read(db))
    }

    private fun cohort(db: Connection, marker: String) {
        clearCustody(db)
        seed(db, "{\"cohort\":\"$marker\"}")
        member(db, "sensor.static_$marker", static = true)
        member(db, "sensor.manual_$marker", pinned = 1)
        ignored(db, "/home", marker.repeat(16), if (marker == "a") 1 else 2)
        setting(db, "dashboard_entity_overrides", "+sensor.manual_$marker")
    }

    private fun assertCohort(result: JSONObject, marker: String) {
        assertTrue(result.toString(), result.getBoolean("available"))
        assertEquals("{\"cohort\":\"$marker\"}", result.getString("source_json"))
        assertEquals(listOf("sensor.static_$marker"), strings(result.getJSONArray("static_ids")))
        val custody = result.getJSONObject("custody")
        assertEquals("sensor.manual_$marker", custody.getJSONArray("manual").getJSONObject(0).getString("entity_id"))
        assertEquals(marker.repeat(16), custody.getJSONArray("ignored").getJSONObject(0).getString("fingerprint"))
        assertEquals("+sensor.manual_$marker", custody.getJSONObject("raw_settings").getJSONObject("dashboard_entity_overrides").getString("value_text"))
    }

    private fun schema(db: Connection) {
        for (sql in listOf(EntityCatalogSchema.DASHBOARD_TABLE_SQL, EntityCatalogSchema.DASHBOARD_ENTITY_TABLE_SQL,
            EntityCatalogSchema.DASHBOARD_IGNORED_ISSUE_TABLE_SQL, EntityCatalogSchema.APP_STATE_TABLE_SQL)) execute(db, sql)
    }

    private fun database(block: (Connection) -> Unit) = DriverManager.getConnection("jdbc:sqlite::memory:").use { schema(it); block(it) }
    private fun execute(db: Connection, sql: String) = db.createStatement().use { it.execute(sql) }
    private fun seed(db: Connection, source: String = "{}") = db.prepareStatement("INSERT OR REPLACE INTO dashboard(instance,path,config_json,config_hash,analyzer_policy_version,sync_generation,last_sync_at) VALUES('instance','/home',?,?,7,9,123)").use {
        it.setString(1, source); it.setString(2, DashboardConfigurationLint.revision(source)); it.executeUpdate()
    }

    private fun member(db: Connection, id: String, path: String = "/home", instance: String = "instance", pinned: Int = 0, excluded: Int = 0, static: Boolean = false) =
        db.prepareStatement("INSERT INTO dashboard_entity(instance,path,entity_id,pinned,excluded,referenced_by_config,referenced_at_runtime) VALUES(?,?,?,?,?,?,1)").use {
            it.setString(1, instance); it.setString(2, path); it.setString(3, id); it.setInt(4, pinned); it.setInt(5, excluded); it.setInt(6, if (static) 1 else 0); it.executeUpdate()
        }

    private fun setting(db: Connection, key: String, value: String, namespace: String = "config") =
        db.prepareStatement("INSERT OR REPLACE INTO app_state(namespace,state_key,value_type,value_text,updated_at,revision) VALUES(?,?,'string',?,42,1)").use {
            it.setString(1, namespace); it.setString(2, key); it.setString(3, value); it.executeUpdate()
        }

    private fun ignored(db: Connection, path: String, fingerprint: String, at: Long, instance: String = "instance") =
        db.prepareStatement("INSERT INTO dashboard_ignored_issue(instance,path,fingerprint,ignored_at) VALUES(?,?,?,?)").use {
            it.setString(1, instance); it.setString(2, path); it.setString(3, fingerprint); it.setLong(4, at); it.executeUpdate()
        }

    private fun clearCustody(db: Connection) {
        for (table in listOf("dashboard_entity", "dashboard_ignored_issue", "app_state")) execute(db, "DELETE FROM $table")
    }

    private fun query(db: Connection): ResultSet = db.prepareStatement(EntityCatalogEvidence.sql(true)).run {
        EntityCatalogEvidence.selectionArgs("instance", "/home", true).forEachIndexed { index, value -> setString(index + 1, value) }
        executeQuery()
    }
    private fun read(db: Connection): JSONObject = query(db).use { JSONObject(EntityCatalogEvidence.consume(cursor(it), "instance", "/home", true)) }
    private fun custodyHash(value: JSONObject) = value.getJSONObject("custody_cohort").getString("sha256")
    private fun strings(array: JSONArray) = (0 until array.length()).map(array::getString)
    private fun objects(array: JSONArray) = (0 until array.length()).map(array::getJSONObject)

    private fun assertUnavailable(result: JSONObject, message: String = result.toString()) {
        assertFalse(message, result.getBoolean("available"))
        assertTrue(message, result.getString("reason").isNotBlank())
        for (field in listOf("custody", "custody_cohort", "source_json", "static_ids")) assertFalse(message, result.has(field))
    }

    private fun assertSqlBounds(db: Connection, within: Boolean) = query(db).use { rows ->
        assertTrue(rows.next())
        assertEquals(if (within) 1 else 0, rows.getInt("custody_within_bounds"))
        if (!within) {
            for (column in listOf("custody_state_rows", "custody_manual_rows", "custody_ignored_rows")) assertNull(column, rows.getString(column))
        }
        assertFalse(rows.next())
    }

    /** Values come exclusively from the production query; this adapts the Android Cursor boundary. */
    private fun cursor(rows: ResultSet, alreadyOnRow: Boolean = false): Cursor {
        val names = (1..rows.metaData.columnCount).map { rows.metaData.getColumnLabel(it) }
        var initial = alreadyOnRow
        return Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            fun column() = (args!![0] as Int) + 1
            when (method.name) {
                "moveToFirst", "moveToNext" -> if (initial) { initial = false; true } else rows.next()
                "getColumnIndex", "getColumnIndexOrThrow" -> names.indexOf(args!![0] as String).also { require(it >= 0) }
                "getString" -> rows.getString(column())
                "getLong" -> rows.getLong(column())
                "getInt" -> rows.getInt(column())
                "isNull" -> rows.getObject(column()) == null
                "close" -> { rows.close(); null }
                else -> error("Unexpected Cursor operation ${method.name}")
            }
        } as Cursor
    }
}
