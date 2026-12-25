package io.panelassistant.android.http

import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.RevisionRing
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.persistence.StateQuiescence
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.ConfigUpgradeBackup
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.testing.testApplication
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConfigRevisionPublicationTest {
    @Test fun `settings saves and app upgrades evict from the same revision history`() =
        withFullReadServer { config, fixture ->
            val store = RevisionStore(fixture.directory)
            fixtureSetField(fixture.server, "revisions", store)
            val seedIds = List(RevisionRing.MAX) { index ->
                requireNotNull(store.snapshot(ConfigBundle.fromValues(mapOf("friendly_name" to "panel-$index"))))
            }
            testApplication {
                application { fixture.mount(this) }
                suspend fun history(): List<JSONObject> {
                    val response = client.get("/api/v1/config/revisions")
                    assertEquals(HttpStatusCode.OK, response.status)
                    val revisions = JSONArray(response.bodyAsText())
                    return (0 until revisions.length()).map(revisions::getJSONObject)
                }

                assertTrue(ConfigUpgradeBackup.snapshot(config, fixture.directory))
                val afterUpgrade = history()
                val upgradeId = afterUpgrade.first().getLong("id")
                assertTrue(upgradeId > seedIds.last())
                assertEquals(upgradeId.toString(), afterUpgrade.first().getString("exported_at"))
                assertEquals(seedIds.drop(1).reversed(), afterUpgrade.drop(1).map { it.getLong("id") })

                val saved = client.submitForm("/api/v1/config", Parameters.build {
                    append("friendly_name", "Saved panel")
                }) { accept(ContentType.Application.Json) }
                assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
                val afterSave = history()
                assertTrue(afterSave.first().getLong("id") > upgradeId)
                assertEquals(listOf(upgradeId) + seedIds.drop(2).reversed(), afterSave.drop(1).map { it.getLong("id") })
            }
        }

    @Test fun `the revision an app upgrade keeps holds the owner's own choice of what Home Assistant sees`() =
        withFullReadServer { config, fixture ->
            // One setting shared by default and one not, each switched the other way.
            val chosen = listOf("touch_sound", "microphone_mute").associateWith { key ->
                !requireNotNull(SettingsRegistry.spec(key)).haExposedByDefault
            }
            assertEquals(setOf(true, false), chosen.values.toSet())
            chosen.forEach { (key, shared) -> config.setHaExposed(key, shared) }
            val warnings = mutableListOf<String>()

            AppInstaller.prepareSelfReplace(
                snapshot = { ConfigUpgradeBackup.snapshot(config, fixture.directory) },
                quiesce = { StateQuiescence { } },
                warn = warnings::add,
            )

            assertEquals(emptyList(), warnings)
            val kept = RevisionStore(fixture.directory).list().single().second.values
            assertEquals("Contract panel", kept["friendly_name"])
            assertEquals(chosen.mapValues { it.value.toString() }, chosen.mapValues { kept["ha_expose_${it.key}"] })
        }

    @Test fun `a revision publication failure still quiesces the app upgrade and keeps the old history`() =
        withFullReadServer { config, fixture ->
            val store = RevisionStore(fixture.directory)
            val directory = File(fixture.directory, "config-revisions").apply { mkdirs() }
            // Future ids let a directory reliably block the next revision's atomic rename.
            val newest = System.currentTimeMillis() + 60_000
            val oldest = newest - RevisionRing.MAX + 1
            val historical = ConfigBundle.fromValues(mapOf("friendly_name" to "Previous panel")).serialize()
            val expected = (oldest..newest).map { id ->
                "$id.json".also { File(directory, it).writeText(historical) }
            }
            val blocked = File(directory, "${newest + 1}.json")
            assertTrue(blocked.mkdir())
            val warnings = mutableListOf<String>()
            val lease = StateQuiescence { }

            val prepared = AppInstaller.prepareSelfReplace(
                snapshot = { ConfigUpgradeBackup.snapshot(config, fixture.directory) },
                quiesce = { lease },
                warn = warnings::add,
            )

            assertTrue(prepared === lease)
            assertEquals(listOf(AppInstaller.SNAPSHOT_UNWRITABLE_WARNING), warnings)
            assertEquals((oldest..newest).reversed().toList(), store.list().map { it.first })
            assertEquals((expected + blocked.name).toSet(), directory.list().orEmpty().toSet())
        }
}
