package io.panelassistant.android.http

import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.persistence.ProximityCalibrationCustody
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.servedEntityFilterState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ServedEntityBackupCaptureTest {
    @Test fun streamedBackupKeepsTheAcceptedPendingIntentCapturedBeforeLaterChanges() {
        withBuilder { fixture, builder ->
            val wanted = listOf(IDS.first())
            assertTrue(apply(fixture, wanted).pending)
            val expected = fixture.config.dashboardEntityBackupState().copy(initialActivationPending = false)
            val beforeFiles = fixture.directory.listFiles().orEmpty().map { it.name }.toSet()
            builder.streamable().use { stream ->
                assertNotNull(stream.fingerprint)
                assertFalse(stream.stateUnavailable)
                assertEquals("streaming must not stage archive payloads", beforeFiles,
                    fixture.directory.listFiles().orEmpty().map { it.name }.toSet())
                assertTrue(apply(fixture, emptyList()).pending)
                val output = ByteArrayOutputStream()
                stream.writeTo(output)
                val archive = fixture.directory.resolve("captured-stream.zip").apply { writeBytes(output.toByteArray()) }
                val manifest = JSONObject(PanelBackup.readManifest(archive, MAX_BACKUP_MANIFEST_BYTES)!!)
                val entity = manifest.getJSONObject("entity_state")
                val entries = declaredArchiveEntries(
                    entity, manifest.optJSONObject("profiles"), manifest.optJSONObject("companion"),
                    manifest.optJSONObject("state"), manifest.optJSONObject("wake_words"),
                )
                assertTrue(ENTITY_SERVED_WANTED_BACKUP_ENTRY in entries)
                val restored = BackupArchiveReader(fixture.directory) { emptySet() }.planEntityArchive(entity, archive, entries)
                assertEquals(expected, restored)
                assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
                assertEquals(emptyList<String>(), fixture.config.servedEntityFilterState()!!.wantedIds)
            }
        }
    }

    @Test fun backupFingerprintTracksAuthorityAndWantedChangesWithoutAnEmbodiedChange() {
        withBuilder { fixture, builder ->
            val memo = BackupFingerprint.Memo()
            val native = builder.fingerprint(memo)
            assertNotNull(native)
            apply(fixture, IDS)
            val served = builder.fingerprint(memo)
            assertNotEquals("the archive now restores server authority", native, served)
            assertEquals(served, builder.streamable().use { it.fingerprint })
            assertTrue(apply(fixture, listOf(IDS.first())).pending)
            assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
            val pending = builder.fingerprint(memo)
            assertNotEquals("a pending wanted set is restored even while the embodied set stays put", served, pending)
            assertEquals(pending, builder.streamable().use { it.fingerprint })
            assertFalse(apply(fixture, listOf(IDS.first())).changed)
            assertEquals(pending, builder.fingerprint(memo))
        }
    }

    private fun withBuilder(block: (PaneldServerHttpFixture, PanelBackupBuilder) -> Unit) {
        PaneldServerHttpFixture().use { fixture ->
            fixture.values["friendly_name"] = "Served stream backup test"
            fixture.values["ha_url"] = ORIGIN
            fixture.values["home_dashboard"] = "/office-panel"
            fixture.values["dashboard_entity_learning"] = true
            val config = fixture.config
            assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office-panel", INSTANCE))
            assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
            val builder = fixture.backupBuilder(
                null,
                calibrations = object : ProximityCalibrationCustody {
                    override fun export() = emptyList<EntityCatalogStore.ProximityModelRow>()
                    override fun restore(rows: List<EntityCatalogStore.ProximityModelRow>): Nothing =
                        error("Backup capture must not restore calibration")
                },
                exportState = { emptyList() },
            ) { spec, live -> effectiveSettingValue(config, spec, live) }
            block(fixture, builder)
        }
    }

    private fun apply(fixture: PaneldServerHttpFixture, ids: Collection<String>) =
        fixture.config.commitServedEntityFilter(INSTANCE, ids, EntityFilterProtocol.hash(ids))

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val INSTANCE = "ha-instance"
        val IDS = listOf("light.office", "sensor.office")
    }
}
