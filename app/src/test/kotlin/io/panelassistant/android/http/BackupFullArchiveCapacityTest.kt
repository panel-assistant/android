package io.panelassistant.android.http

import io.panelassistant.android.backup.CompanionRestore
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.backup.WakeWordBackup
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.device.profile.TransientProfilePreferences
import io.panelassistant.android.device.profile.testProfileDocument
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.prepareDashboardEntityInstance
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.io.ByteArrayOutputStream

class BackupFullArchiveCapacityTest {
    @Test fun completeServedBackupWritesAndReadsEverySupportedPayloadWithinTheEntryCeiling() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            fixture.values["friendly_name"] = "Backup test fixture"
            fixture.values["ha_url"] = "http://ha.test"
            fixture.values["home_dashboard"] = "/office-panel"
            fixture.values["dashboard_entity_learning"] = true
            fixture.values["rest_api"] = true
            config.prepareDashboardEntityInstance("http://ha.test", "/office-panel", "ha-instance")
            val ids = listOf("light.office", "sensor.office")
            assertTrue(config.commitDashboardEntitySubscription(true, ids, applied = true))
            assertTrue(config.commitServedEntityFilter("ha-instance", ids.take(1), EntityFilterProtocol.hash(ids.take(1))).pending)
            val profiles = RuntimeProfileRegistry(
                filesDir = File(fixture.directory, "profiles"), preferences = TransientProfilePreferences(),
                bundledLoader = { mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))) },
                facts = DeviceFacts("test-panel", "test-device", "fw-1"), coreVersion = "1.0.0", clock = { 1_000L },
            )
            val words = wakeWordCatalog(File(fixture.directory, "words").apply { mkdirs() })
            words.import("porch", importedWakeWord("porch").manifest, importedWakeWord("porch").model)
            val companionFiles = CompanionRestore.ALLOWED_FILES.mapIndexed { index, path ->
                CapturedCompanionFile(path, File(fixture.directory, "companion-$index").apply { writeText("payload-$index") })
            }
            val restApiRow = ConfigVault.StateRow("config", "rest_api", "boolean", "1", 1L)
            val builder = fixture.backupBuilder(
                words, profileAdmin = profiles,
                exportState = {
                    listOf(ConfigVault.StateRow("controller-state", "volume", "string", "50", 1L), restApiRow)
                },
                captureCompanion = { CapturedCompanion("io.homeassistant.companion.android.minimal", companionFiles, Closeable {}) },
                effectiveValue = { spec, live -> effectiveSettingValue(config, spec, live) },
            )
            val built = runCatching { builder.build(CompanionBackupRequest.REQUIRED, "") }
            assertNull("a complete backup must fit the archive entry ceiling: ${built.exceptionOrNull()}", built.exceptionOrNull())
            built.getOrThrow().use { artifact ->
                val text = PanelBackup.readManifest(artifact.file, MAX_BACKUP_MANIFEST_BYTES)
                assertNotNull("the complete archive manifest must remain readable", text)
                val manifest = JSONObject(text!!)
                assertFalse(manifest.getJSONObject("config").has("rest_api"))
                val entity = manifest.getJSONObject("entity_state")
                val entries = declaredArchiveEntries(
                    entity, manifest.getJSONObject("profiles"), manifest.getJSONObject("companion"),
                    manifest.getJSONObject("state"), manifest.getJSONObject("wake_words"),
                )
                assertEquals(setOf(ENTITY_FILTER_BACKUP_ENTRY, ENTITY_OVERRIDES_BACKUP_ENTRY,
                    ENTITY_SERVED_WANTED_BACKUP_ENTRY, PROFILE_BACKUP_ENTRY, STATE_BACKUP_ENTRY,
                    WakeWordBackup.ENTRY, "companion/0", "companion/1", "companion/2"), entries)
                val targets = entries.mapIndexed { index, entry ->
                    PanelBackup.ArchiveTarget(entry, File(fixture.directory, "extracted-$index"), MAX_RESTORE_BYTES, allowEmpty = true)
                }
                assertTrue("a complete archive must be extractable", PanelBackup.extractArchive(artifact.file, targets, entries))
                assertEquals("payload-2", targets.single { it.entry == "companion/2" }.file.readText())
                val stateText = targets.single { it.entry == STATE_BACKUP_ENTRY }.file.readText()
                assertTrue(requireNotNull(ConfigVault.decode(stateText)).rows.contains(restApiRow))
                val restored = BackupArchiveReader(fixture.directory) { emptySet() }.planEntityArchive(entity, artifact.file, entries)
                assertEquals(config.dashboardEntityBackupState().copy(initialActivationPending = false), restored)
                val tooMany = targets.map { PanelBackup.ArchiveSource(it.entry, it.file) } +
                    PanelBackup.ArchiveSource("unexpected-extra", targets.first().file)
                assertThrows(IllegalArgumentException::class.java) {
                    PanelBackup.writeArchive(ByteArrayOutputStream(), "{}", tooMany)
                }
            }
        }
    }

    @Test fun stagingAdmissionReservesThreeEntityPayloadsAndAppStateBeforeAnyCapture() {
        PaneldServerHttpFixture().use { fixture ->
            val required = BACKUP_STORAGE_MARGIN_BYTES + MAX_BACKUP_MANIFEST_BYTES +
                3L * MAX_ENTITY_BACKUP_TEXT_BYTES + MAX_PROFILE_BACKUP_ENTRY_BYTES +
                MAX_STATE_BACKUP_BYTES + WakeWordBackup.MAX_ENTRY_BYTES + MAX_RESTORE_BYTES
            var usable = required - 1L
            var captures = 0
            val cache = object : File(fixture.directory.path) { override fun getUsableSpace() = usable }
            val builder = fixture.backupBuilder(null, cacheDir = cache, exportState = { captures++; emptyList() })
            assertThrows(CompanionBackupUnavailable::class.java) { builder.build(CompanionBackupRequest.EXCLUDED, "") }
            assertEquals("insufficient headroom refuses before source capture", 0, captures)
            usable = required
            builder.build(CompanionBackupRequest.EXCLUDED, "").use { artifact ->
                assertNotNull(PanelBackup.readManifest(artifact.file, MAX_BACKUP_MANIFEST_BYTES))
            }
            assertEquals(1, captures)
        }
    }
}
