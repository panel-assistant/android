package io.panelassistant.android.dashboard

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * A catalogue read through Home Assistant's WebSocket `get_states` cannot prove an entity is gone: Home Assistant
 * leaves out any entity it cannot serialise. Run as [EntityCatalogStore.commitSync] runs it (its aging, upsert and
 * retirement statements, the aging chosen by [EntityCatalogStore.catalogAgingBefore])
 * against real SQLite and the store's real tables, then selected with the production subscription query.
 */
class EntityCatalogIncompleteSnapshotTest {
    private val db: Connection = DriverManager.getConnection("jdbc:sqlite::memory:").also { db ->
        db.createStatement().use {
            it.execute(EntityCatalogSchema.ENTITY_TABLE_SQL)
            it.execute(EntityCatalogSchema.DASHBOARD_ENTITY_TABLE_SQL)
        }
    }
    private val instance = "ha-a"
    private val path = "/lovelace"

    @After fun close() = db.close()

    private fun exec(sql: String, vararg args: Any?) = db.prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }

    private fun query(sql: String, vararg args: Any?): List<String> = db.prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
    }

    /** The entity part of a commit, in commitSync's order. */
    private fun commit(now: Long, ids: List<String>, complete: Boolean) {
        EntityCatalogStore.catalogAgingBefore(complete).forEach { exec(it, instance) }
        for (id in ids) exec(EntityCatalogStore.UPSERT_ENTITY_SQL, instance, id, "on", "{}", instance, id, now, now)
        exec(EntityCatalogStore.RETIRE_MISSING_SQL, now, instance)
    }

    private fun subscribed(): List<String> =
        query(EntityCatalogStore.activeIdsSql(includeStatic = true, includeRuntime = false), instance, path)

    private fun current(): Set<String> = query(EntityCatalogStore.CURRENT_ENTITY_IDS_SQL, instance).toSet()

    private fun seed() {
        commit(1_000, listOf("light.kitchen", "sensor.odd", "switch.pinned"), complete = true)
        exec("INSERT INTO dashboard_entity(instance,path,entity_id,referenced_by_config) VALUES(?,?,?,1),(?,?,?,1)",
            instance, path, "light.kitchen", instance, path, "sensor.odd")
        exec("INSERT INTO dashboard_entity(instance,path,entity_id,pinned) VALUES(?,?,?,1)", instance, path, "switch.pinned")
    }

    @Test fun `three incomplete scans keep the known entities they leave out`() {
        seed()
        for (n in 2..4) commit(n * 1_000L, listOf("light.kitchen"), complete = false)

        assertEquals(listOf("light.kitchen", "sensor.odd", "switch.pinned"), subscribed())
        assertEquals(setOf("light.kitchen", "sensor.odd", "switch.pinned"), current())
    }

    @Test fun `three complete scans still retire entities that are gone, pinned or not`() {
        seed()
        for (n in 2..4) commit(n * 1_000L, listOf("light.kitchen"), complete = true)

        assertEquals(listOf("light.kitchen"), subscribed())
        assertEquals(setOf("light.kitchen"), current())
    }

    @Test fun `an incomplete scan still counts the catalogued entities it leaves out as present`() {
        seed()
        val fallback = HaCatalogStates(listOf(EntityCatalogStore.StateRow("light.kitchen", "on")), 0, HaStatesHttpFailure(500, ""))
        assertEquals(setOf("light.kitchen", "sensor.odd", "switch.pinned"), catalogIdsForScan(fallback) { current() })
        val rest = HaCatalogStates(listOf(EntityCatalogStore.StateRow("light.kitchen", "on")), 0)
        assertEquals(setOf("light.kitchen"), catalogIdsForScan(rest) { error("a complete read needs no catalogue") })
    }

    @Test fun `an incomplete scan between complete ones neither ages nor resets an absent entity`() {
        seed()
        commit(2_000, listOf("light.kitchen", "sensor.odd"), complete = true)
        commit(3_000, listOf("light.kitchen"), complete = false)
        commit(4_000, listOf("light.kitchen", "sensor.odd"), complete = true)

        assertEquals("two complete misses: not yet retired", listOf("light.kitchen", "sensor.odd", "switch.pinned"), subscribed())
        commit(5_000, listOf("light.kitchen", "sensor.odd"), complete = true)
        assertEquals(listOf("light.kitchen", "sensor.odd"), subscribed())
    }
}
