package io.panelassistant.android.http

import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.persistence.StateQuiescence
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.ConfigUpgradeBackup
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class UpgradeSettingsRestoreTest {
    @Test fun restoringTheRevisionBeforeAnUpdateKeepsDefaultsForThisPanel() {
        for (profile in listOf("meta-portal-10-gen2", "wf1589t", "generic")) {
            withFullReadServer { config, fixture ->
                config.setPanelId("contract_panel")
                config.attachProfile(BundledProfileFixtures.profile(profile))
                assertTrue(config.migrateLiveStore())
                val store = RevisionStore(fixture.directory)
                PaneldServer::class.java.getDeclaredField("revisions").apply {
                    isAccessible = true
                    set(fixture.server, store)
                }
                val before = SettingsRegistry.settable().associate { it.key to config.getRaw(it) }
                val connection = config.haAuthSnapshot()
                AppInstaller.prepareSelfReplace(
                    snapshot = { ConfigUpgradeBackup.snapshot(config, fixture.directory) },
                    quiesce = { StateQuiescence {} },
                    warn = { error(it) },
                )?.close()
                val revisions = store.list()
                assertEquals(1, revisions.size, "$profile: one pre-update revision")
                val (id, revision) = revisions.single()
                if (profile == "meta-portal-10-gen2") {
                    assertEquals("85", before["dashboard_zoom"])
                    assertEquals(before["dashboard_zoom"], revision.values["dashboard_zoom"])
                }
                val name = requireNotNull(SettingsRegistry.spec("friendly_name"))
                assertTrue(config.applyBatch { config.setRaw(name, "Changed after update") })
                testApplication {
                    application { fixture.mount(this) }
                    val restored = client.post("/api/v1/config/revisions/$id/restore")
                    assertEquals(HttpStatusCode.OK, restored.status, "$profile: ${restored.bodyAsText()}")
                }
                assertEquals(connection, config.haAuthSnapshot())
                val changed = SettingsRegistry.settable().mapNotNull { spec ->
                    val now = config.getRaw(spec)
                    spec.key.takeIf { before[spec.key] != now }
                }
                assertEquals(emptyList(), changed, profile)
            }
        }
    }
}
