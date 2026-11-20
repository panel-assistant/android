package io.panelassistant.android

import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.http.BackupArchiveReader
import io.panelassistant.android.http.PaneldServerHttpFixture
import io.panelassistant.android.http.CompanionBackupRequest
import io.panelassistant.android.http.effectiveSettingValue
import io.panelassistant.android.http.ENTITY_FILTER_BACKUP_ENTRY
import io.panelassistant.android.http.ENTITY_OVERRIDES_BACKUP_ENTRY
import io.panelassistant.android.http.ENTITY_SERVED_WANTED_BACKUP_ENTRY
import io.panelassistant.android.http.MAX_BACKUP_MANIFEST_BYTES
import io.panelassistant.android.http.declaredArchiveEntries
import io.panelassistant.android.http.entityBackupArchiveJson
import io.panelassistant.android.http.planEntityBackup
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ConfigServedEntityFilterTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun equalSetHandsOverWithoutChangingTheEmbodiedSubscription() {
        val fixture = prepared()
        val before = fixture.config.dashboardEntityBackupState()
        val result = apply(fixture.config, IDS)
        assertEquals(ServedEntityFilterStatus.APPLIED, result.status)
        assertTrue(result.changed)
        assertFalse(result.streamChanged)
        assertFalse(result.pending)
        assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
        assertEquals(before.overrides, fixture.config.dashboardEntityBackupState().overrides)
        val reloaded = Config(fixture.preferences.instance)
        val state = requireNotNull(reloaded.servedEntityFilterState())
        assertEquals(IDS, state.wantedIds)
        assertEquals(IDS, state.embodiedIds)
        assertEquals(EntityFilterProtocol.hash(IDS), state.wantedHash)
        assertTrue(runCatching { (state.wantedIds as MutableList).add("sensor.foreign") }.isFailure)
        assertFalse(apply(reloaded, IDS).changed)
    }

    @Test fun additionsReplaceTheStoredRendererSelection() {
        val fixture = prepared()
        val wanted = IDS + "sensor.new"
        val result = apply(fixture.config, wanted)
        assertTrue(result.streamChanged)
        assertFalse(result.pending)
        assertEquals(wanted.sorted(), fixture.config.dashboardEntityFilterIds)
        assertEquals(wanted.sorted(), fixture.config.servedEntityFilterState()!!.wantedIds)
    }

    @Test fun removalOnlyIsPendingUntilAnEligibleAdmissionSettlesIt() {
        val fixture = prepared()
        val wanted = listOf(IDS.first())
        val result = apply(fixture.config, wanted)
        assertTrue(result.pending)
        assertFalse(result.streamChanged)
        assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
        assertEquals(wanted, fixture.config.servedEntityFilterState()!!.wantedIds)
        assertFalse(apply(fixture.config, wanted).changed)
        val admitted = settle(fixture.config, wanted)
        assertEquals(ServedEntityFilterStatus.APPLIED, admitted.status)
        assertTrue(admitted.streamChanged)
        assertFalse(admitted.pending)
        assertEquals(wanted, fixture.config.dashboardEntityFilterIds)
        assertFalse(fixture.config.servedEntityFilterState()!!.pending)
    }

    @Test fun anExplicitDeferredAdditionKeepsTheCurrentRendererSelection() {
        val fixture = prepared()
        val wanted = IDS + "sensor.new"
        val result = fixture.config.commitServedEntityFilter(INSTANCE, wanted, EntityFilterProtocol.hash(wanted), defer = true)
        assertTrue(result.pending)
        assertFalse(result.streamChanged)
        assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
        assertEquals(wanted.sorted(), fixture.config.servedEntityFilterState()!!.wantedIds)
    }

    @Test fun anEmptyFilteredSetHasARealHashAndStaysEnabledAfterAdmission() {
        val fixture = prepared()
        val result = fixture.config.commitServedEntityFilter(INSTANCE, emptyList(), "e3b0c44298fc1c14")
        assertTrue(result.pending)
        assertEquals("e3b0c44298fc1c14", fixture.config.servedEntityFilterState()!!.wantedHash)
        assertEquals(ServedEntityFilterStatus.APPLIED, settle(fixture.config, emptyList()).status)
        assertTrue(fixture.config.dashboardEntityFilterEnabled)
        assertTrue(fixture.config.dashboardEntityFilterIds.isEmpty())
        assertFalse(fixture.config.servedEntityFilterState()!!.pending)
    }

    @Test fun inactiveIdsDoNotDeferTheFirstServedSelectionOrReplaceOverrides() {
        val fixture = prepared(active = false)
        val config = fixture.config
        assertTrue(config.commitDashboardEntitySubscription(false, IDS, applied = false))
        val overrides = config.dashboardEntityOverrides
        val wanted = listOf(IDS.first())

        val result = config.commitServedEntityFilter(
            INSTANCE, wanted, EntityFilterProtocol.hash(wanted), defer = true,
            expectedFirstTarget = config.dashboardEntityTargetKey,
        )

        assertEquals(ServedEntityFilterStatus.APPLIED, result.status)
        assertTrue(result.streamChanged)
        assertFalse(result.pending)
        val reloaded = Config(fixture.preferences.instance)
        assertTrue(reloaded.dashboardEntityFilterEnabled)
        assertTrue(reloaded.dashboardEntityLearningApplied)
        assertEquals(wanted, reloaded.dashboardEntityFilterIds)
        assertEquals(wanted, requireNotNull(reloaded.servedEntityFilterState()).embodiedIds)
        assertEquals(overrides, reloaded.dashboardEntityOverrides)
    }

    @Test fun anOldRendererAdmissionCannotSelectANewerPendingIntent() {
        val fixture = prepared()
        val oldWanted = listOf(IDS.first())
        assertTrue(apply(fixture.config, oldWanted).pending)
        assertTrue(apply(fixture.config, emptyList()).pending)
        val accepted = fixture.preferences.values.toMap()
        val result = settle(fixture.config, oldWanted)
        assertEquals(ServedEntityFilterStatus.EXPIRED, result.status)
        assertFalse(result.changed)
        assertEquals(accepted, fixture.preferences.values)
        val reloaded = Config(fixture.preferences.instance)
        assertEquals(IDS, reloaded.dashboardEntityFilterIds)
        assertEquals(emptyList<String>(), reloaded.servedEntityFilterState()!!.wantedIds)
        assertTrue(reloaded.servedEntityFilterState()!!.pending)
    }

    @Test fun deniedInitialAdmissionLeavesAcceptedPendingAndEmbodiedStateUntouched() {
        val fixture = prepared()
        val wanted = listOf(IDS.first())
        assertTrue(apply(fixture.config, wanted).pending)
        val accepted = fixture.preferences.values.toMap()
        val result = settle(fixture.config, wanted) { false }
        assertEquals(ServedEntityFilterStatus.EXPIRED, result.status)
        assertFalse(result.changed)
        assertEquals(accepted, fixture.preferences.values)
        assertTrue(Config(fixture.preferences.instance).servedEntityFilterState()!!.pending)
    }

    @Test fun admissionRevokedBeforeTheWriteCannotSettlePendingState() {
        val fixture = prepared()
        val wanted = listOf(IDS.first())
        assertTrue(apply(fixture.config, wanted).pending)
        val accepted = fixture.preferences.values.toMap()
        var admitted = true
        val result = settle(fixture.config, wanted) {
            admitted.also { admitted = false }
        }
        assertEquals(ServedEntityFilterStatus.EXPIRED, result.status)
        assertFalse(result.changed)
        assertEquals(accepted, fixture.preferences.values)
        assertEquals(IDS, Config(fixture.preferences.instance).dashboardEntityFilterIds)
    }

    @Test fun pendingAdmissionRequiresItsExactInstanceAndOrigin() {
        val fixture = prepared()
        val wanted = listOf(IDS.first())
        assertTrue(apply(fixture.config, wanted).pending)
        val accepted = fixture.preferences.values.toMap()
        val hash = EntityFilterProtocol.hash(wanted)
        val foreignInstance = fixture.config.commitPendingServedEntityFilter("other-instance", hash, ORIGIN) { true }
        assertEquals(ServedEntityFilterStatus.STALE_INSTANCE, foreignInstance.status)
        assertEquals(accepted, fixture.preferences.values)
        val foreignOrigin = fixture.config.commitPendingServedEntityFilter(INSTANCE, hash, "http://other.test") { true }
        assertEquals(ServedEntityFilterStatus.STALE_INSTANCE, foreignOrigin.status)
        assertEquals(accepted, fixture.preferences.values)
    }

    @Test fun releasedOffAndManualFiltersCannotBeReclaimedByAnOldAdmission() {
        for (mode in listOf("released", "off", "manual")) {
            val fixture = prepared()
            val wanted = listOf(IDS.first())
            assertTrue(apply(fixture.config, wanted).pending)
            assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.releaseServedEntityFilter(INSTANCE).status)
            when (mode) {
                "off" -> assertTrue(fixture.config.setDashboardEntityFilter(false, wanted))
                "manual" -> assertTrue(fixture.config.commitDashboardManualEntityFilter(true, wanted))
            }
            val released = fixture.preferences.values.toMap()
            val result = settle(fixture.config, wanted)
            assertEquals(mode, ServedEntityFilterStatus.NOT_COMMANDABLE, result.status)
            assertFalse(result.changed)
            assertEquals(mode, released, fixture.preferences.values)
            assertNull(Config(fixture.preferences.instance).servedEntityFilterState())
        }
    }

    @Test fun aFailedPendingWritePreservesIntentForAFreshAdmissionToRetry() {
        val fixture = prepared()
        val wanted = listOf(IDS.first())
        assertTrue(apply(fixture.config, wanted).pending)
        val accepted = fixture.preferences.values.toMap()
        fixture.preferences.commitsSucceed.set(false)
        val failed = settle(fixture.config, wanted)
        assertEquals(ServedEntityFilterStatus.PERSIST_FAILED, failed.status)
        assertFalse(failed.changed)
        assertTrue(failed.pending)
        assertEquals(accepted, fixture.preferences.values)
        val reloaded = Config(fixture.preferences.instance)
        assertEquals(IDS, reloaded.dashboardEntityFilterIds)
        assertEquals(wanted, reloaded.servedEntityFilterState()!!.wantedIds)
        assertTrue(reloaded.servedEntityFilterState()!!.pending)
        fixture.preferences.commitsSucceed.set(true)
        assertEquals(ServedEntityFilterStatus.APPLIED, settle(reloaded, wanted).status)
        assertEquals(wanted, Config(fixture.preferences.instance).dashboardEntityFilterIds)
        assertFalse(Config(fixture.preferences.instance).servedEntityFilterState()!!.pending)
    }

    @Test fun anAlreadySelectedSetStillRequiresAdmissionButNeedsNoDurableWrite() {
        val fixture = prepared()
        assertEquals(ServedEntityFilterStatus.APPLIED, apply(fixture.config, IDS).status)
        val accepted = fixture.preferences.values.toMap()
        fixture.preferences.commitsSucceed.set(false)
        assertEquals(ServedEntityFilterStatus.EXPIRED, settle(fixture.config, IDS) { false }.status)
        assertEquals(ServedEntityFilterStatus.EXPIRED, settle(fixture.config, emptyList()).status)
        val result = settle(fixture.config, IDS)
        assertEquals(ServedEntityFilterStatus.APPLIED, result.status)
        assertFalse(result.changed)
        assertFalse(result.streamChanged)
        assertFalse(result.pending)
        assertEquals(accepted, fixture.preferences.values)
    }

    @Test fun releaseUsesAcceptedPendingIdsAsTheLocalBaseline() {
        val fixture = prepared()
        val wanted = listOf(IDS.first())
        apply(fixture.config, wanted)
        val released = fixture.config.releaseServedEntityFilter(INSTANCE)
        assertEquals(ServedEntityFilterStatus.APPLIED, released.status)
        assertTrue(released.streamChanged)
        assertNull(fixture.config.servedEntityFilterState())
        assertEquals(wanted, fixture.config.dashboardEntityFilterIds)
        assertTrue(fixture.config.commitDashboardEntitySubscription(true, IDS, applied = true))
        assertFalse(fixture.config.releaseServedEntityFilter(INSTANCE).changed)
    }

    @Test fun malformedHashIdsAndOversizedSetsCannotChangeAnyPreference() {
        val fixture = prepared()
        val before = fixture.preferences.values.toMap()
        assertEquals(ServedEntityFilterStatus.INVALID_VALUE,
            fixture.config.commitServedEntityFilter(INSTANCE, IDS, "0000000000000000").status)
        assertEquals(ServedEntityFilterStatus.INVALID_VALUE,
            fixture.config.commitServedEntityFilter(INSTANCE, listOf("invalid"), "0000000000000000").status)
        assertEquals(ServedEntityFilterStatus.INVALID_VALUE,
            fixture.config.commitServedEntityFilter(INSTANCE, (0..50_000).map { "sensor.e$it" }, "0000000000000000").status)
        assertEquals(before, fixture.preferences.values)
    }

    @Test fun offManualAndForeignInstanceRefuseWithoutMutation() {
        val off = prepared()
        assertTrue(off.config.setDashboardEntityFilter(false, IDS))
        val offBefore = off.preferences.values.toMap()
        assertEquals(ServedEntityFilterStatus.NOT_COMMANDABLE, apply(off.config, IDS).status)
        assertEquals(offBefore, off.preferences.values)
        val manual = prepared()
        assertTrue(manual.config.commitDashboardManualEntityFilter(true, IDS))
        val manualBefore = manual.preferences.values.toMap()
        assertEquals(ServedEntityFilterStatus.NOT_COMMANDABLE, apply(manual.config, IDS).status)
        assertEquals(manualBefore, manual.preferences.values)
        val other = prepared()
        val otherBefore = other.preferences.values.toMap()
        assertEquals(ServedEntityFilterStatus.STALE_INSTANCE,
            other.config.commitServedEntityFilter("other-instance", IDS, EntityFilterProtocol.hash(IDS)).status)
        assertEquals(otherBefore, other.preferences.values)
    }

    @Test fun failedApplyAndReleaseNeverPublishCandidateState() {
        val fixture = prepared()
        val before = fixture.preferences.values.toMap()
        fixture.preferences.commitsSucceed.set(false)
        assertEquals(ServedEntityFilterStatus.PERSIST_FAILED, apply(fixture.config, IDS + "sensor.new").status)
        assertEquals(before, fixture.preferences.values)
        assertNull(fixture.config.servedEntityFilterState())
        fixture.preferences.commitsSucceed.set(true)
        assertTrue(fixture.config.commitDashboardEntitySubscription(true, IDS, applied = true))
        apply(fixture.config, listOf(IDS.first()))
        val accepted = fixture.preferences.values.toMap()
        fixture.preferences.commitsSucceed.set(false)
        assertEquals(ServedEntityFilterStatus.PERSIST_FAILED, fixture.config.releaseServedEntityFilter(INSTANCE).status)
        assertEquals(accepted, fixture.preferences.values)
        assertTrue(fixture.config.servedEntityFilterState()!!.pending)
    }

    @Test fun everySpecializedLocalWriterRefusesWhileServerManaged() {
        val fixture = prepared()
        apply(fixture.config, IDS)
        val accepted = fixture.preferences.values.toMap()
        assertFalse(fixture.config.setDashboardEntityFilter(false, listOf("sensor.local")))
        assertFalse(fixture.config.commitDashboardManualEntityFilter(true, listOf("sensor.local")))
        assertFalse(fixture.config.commitDashboardEntityLearningMode(false, clearApplied = true))
        assertFalse(fixture.config.commitDashboardEntitySubscription(true, listOf("sensor.local"), applied = true))
        assertFalse(fixture.config.commitDashboardEntityPromotionPolicy(false, false, listOf("sensor.local"), applied = true))
        assertFalse(fixture.config.commitDashboardEntityEvidenceReset(clearFilter = true))
        assertFalse(fixture.config.setDashboardEntityOverrides(mapOf("sensor.local" to "pinned")))
        fixture.config.setDashboardEntityLearningEnabled(false)
        assertFalse(fixture.config.commitRaw(SettingsRegistry.spec("dashboard_entity_learning")!!, "false"))
        assertEquals(accepted, fixture.preferences.values)
    }

    @Test fun aPreviouslyStagedLocalWriterIsCheckedAgainAtCommit() {
        val fixture = prepared()
        val staged = fixture.config.editor().putBoolean("dashboard_entity_learning", false)
            .putString("dashboard_entity_filter_ids", "sensor.stale")
        apply(fixture.config, IDS)
        val accepted = fixture.preferences.values.toMap()
        assertFalse(fixture.config.commit(staged))
        assertEquals(accepted, fixture.preferences.values)
        val unrelated = fixture.config.editor().putString("friendly_name", "New name")
        assertTrue(fixture.config.commit(unrelated))
        assertEquals("New name", fixture.config.friendlyName)
    }

    @Test fun anAcceptedImportedHaOriginChangeAtomicallyReleasesTheOldAuthority() {
        val fixture = prepared()
        apply(fixture.config, IDS)
        val editor = fixture.config.editor()
        fixture.config.stageImportDependencies(editor, mapOf("ha_url" to "http://other.test"))
        assertTrue(fixture.config.commit(editor))
        assertNull(fixture.config.servedEntityFilterState())
        assertFalse(fixture.preferences.values.containsKey(SERVED_FILTER_AUTHORITY_KEY))
        assertTrue(fixture.config.dashboardEntityFilterIds.isEmpty())
        assertEquals("other-instance", fixture.config.prepareDashboardEntityInstance("http://other.test", DASHBOARD, "other-instance"))
        assertFalse(fixture.config.dashboardEntityFilterEnabled)
        assertTrue(fixture.config.dashboardEntityFilterIds.isEmpty())
    }

    @Test fun anImportedEndpointClearReleasesButSameOriginCannotSmuggleALocalFilterWrite() {
        val fixture = prepared()
        apply(fixture.config, IDS)
        val accepted = fixture.preferences.values.toMap()
        val sameOrigin = fixture.config.editor().putString("dashboard_entity_filter_ids", "sensor.local")
        fixture.config.stageImportDependencies(sameOrigin, mapOf("ha_url" to "$ORIGIN/"))
        assertFalse(fixture.config.commit(sameOrigin))
        assertEquals(accepted, fixture.preferences.values)
        val clear = fixture.config.editor()
        fixture.config.stageImportDependencies(clear, mapOf("ha_url" to ""))
        assertTrue(fixture.config.commit(clear))
        assertNull(fixture.config.servedEntityFilterState())
        assertFalse(fixture.preferences.values.containsKey(SERVED_FILTER_AUTHORITY_KEY))
        assertTrue(fixture.config.dashboardEntityFilterIds.isEmpty())
    }

    @Test fun aPausedOldLocalSubscriptionCannotOverwriteTheHandover() {
        val fixture = prepared()
        val oldConfig = Config(fixture.preferences.instance)
        val prepared = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val outcome = AtomicReference<Boolean>()
        val thread = Thread {
            val oldIds = listOf("sensor.old_scan")
            prepared.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            outcome.set(oldConfig.commitDashboardEntitySubscription(true, oldIds, applied = true))
        }
        thread.start()
        try {
            assertTrue(prepared.await(5, TimeUnit.SECONDS))
            assertEquals(ServedEntityFilterStatus.APPLIED, apply(fixture.config, IDS).status)
        } finally {
            resume.countDown()
            thread.join(5_000)
        }
        assertFalse(thread.isAlive)
        assertEquals(false, outcome.get())
        assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
        assertEquals(IDS, fixture.config.servedEntityFilterState()!!.wantedIds)
    }

    @Test fun aHomeDashboardChangeRetainsTheInstanceWideServerUnion() {
        val fixture = prepared()
        apply(fixture.config, IDS)
        fixture.config.setHomeDashboard("/different-dashboard/room")
        assertEquals(INSTANCE, fixture.config.prepareDashboardEntityInstance(ORIGIN, "/different-dashboard", "legacy-other"))
        assertTrue(fixture.config.dashboardEntityFilterEnabled)
        assertTrue(fixture.config.dashboardEntityLearningApplied)
        assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
        assertEquals(INSTANCE, fixture.config.servedEntityFilterState()!!.instanceKey)
    }

    @Test fun changingTheHaInstanceReleasesAuthorityWithoutLeakingItsIds() {
        val fixture = prepared()
        apply(fixture.config, IDS)
        assertTrue(fixture.config.setHaConnection("http://other.test", ""))
        assertNull(fixture.config.servedEntityFilterState())
        assertEquals("other-instance", fixture.config.prepareDashboardEntityInstance("http://other.test", DASHBOARD, "other-instance"))
        assertFalse(fixture.config.dashboardEntityFilterEnabled)
        assertTrue(fixture.config.dashboardEntityFilterIds.isEmpty())
        assertFalse(fixture.preferences.values.containsKey(SERVED_FILTER_AUTHORITY_KEY))
    }

    @Test fun uuidAdoptionPreservesAuthorityForTheSameAuthenticatedInstance() {
        val fixture = prepared()
        apply(fixture.config, IDS)
        fixture.config.setHomeDashboard("/different-dashboard")
        assertTrue(fixture.config.adoptDashboardEntityInstance(ORIGIN, "/different-dashboard", "uuid", INSTANCE, "stable-uuid"))
        assertEquals("stable-uuid", fixture.config.servedEntityFilterState()!!.instanceKey)
        assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
    }

    @Test fun largeWantedSetUsesItsOwnBoundedArchiveEntryAndRoundTripsPendingState() {
        val fixture = prepared()
        val wanted = (0 until 5_000).map { "sensor." + "x".repeat(230) + it.toString().padStart(5, '0') }
        val result = fixture.config.commitServedEntityFilter(INSTANCE, wanted, EntityFilterProtocol.hash(wanted), defer = true)
        assertTrue(result.pending)
        val state = fixture.config.dashboardEntityBackupState()
        val directory = temporary.newFolder()
        val filter = directory.resolve("filter").apply { writeText(state.filterIds) }
        val overrides = directory.resolve("overrides").apply { writeText(state.overrides) }
        val served = directory.resolve("served").apply { writeText(state.servedWantedIds) }
        assertTrue(served.length() > MAX_BACKUP_MANIFEST_BYTES)
        val metadata = JSONObject(entityBackupArchiveJson(state, filter.length(), overrides.length(), served.length()))
        assertTrue(metadata.toString().toByteArray().size < MAX_BACKUP_MANIFEST_BYTES)
        val entries = declaredArchiveEntries(metadata, null, null, null, null)
        val archive = directory.resolve("backup.zip")
        archive.outputStream().use { output ->
            PanelBackup.writeArchive(output, "{}", listOf(
                PanelBackup.ArchiveSource(ENTITY_FILTER_BACKUP_ENTRY, filter),
                PanelBackup.ArchiveSource(ENTITY_OVERRIDES_BACKUP_ENTRY, overrides),
                PanelBackup.ArchiveSource(ENTITY_SERVED_WANTED_BACKUP_ENTRY, served),
            ), MAX_BACKUP_MANIFEST_BYTES)
        }
        val restored = BackupArchiveReader(directory) { emptySet() }.planEntityArchive(metadata, archive, entries)
        assertEquals(state.copy(initialActivationPending = false), restored)
        val target = prepared()
        val editor = target.config.editor()
        target.config.stageDashboardEntityBackupState(editor, restored)
        assertTrue(target.config.commit(editor))
        assertEquals(wanted, target.config.servedEntityFilterState()!!.wantedIds)
        assertEquals(IDS, target.config.dashboardEntityFilterIds)
        assertTrue(target.config.servedEntityFilterState()!!.pending)
    }

    @Test fun productionBackupBuilderIncludesAcceptedPendingStateInItsArchive() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.values["friendly_name"] = "Served backup test"
            fixture.values["ha_url"] = ORIGIN
            fixture.values["home_dashboard"] = DASHBOARD
            fixture.values["dashboard_entity_learning"] = true
            val config = fixture.config
            assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, DASHBOARD, INSTANCE))
            assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
            assertTrue(apply(config, listOf(IDS.first())).pending)
            val expected = config.dashboardEntityBackupState()
            val builder = fixture.backupBuilder(null, config, exportState = { emptyList() }) { spec, live ->
                effectiveSettingValue(config, spec, live)
            }
            builder.build(CompanionBackupRequest.EXCLUDED, "").use { archive ->
                val manifest = JSONObject(PanelBackup.readManifest(archive.file, MAX_BACKUP_MANIFEST_BYTES)!!)
                val entity = manifest.getJSONObject("entity_state")
                val entries = declaredArchiveEntries(
                    entity, manifest.optJSONObject("profiles"), manifest.optJSONObject("companion"),
                    manifest.optJSONObject("state"), manifest.optJSONObject("wake_words"),
                )
                assertTrue(ENTITY_SERVED_WANTED_BACKUP_ENTRY in entries)
                val restored = BackupArchiveReader(fixture.directory) { emptySet() }
                    .planEntityArchive(entity, archive.file, entries)
                assertEquals(expected.copy(initialActivationPending = false), restored)
            }
        }
    }

    @Test fun foreignServerOwnershipIsRefusedByBackupPlanning() {
        val fixture = prepared()
        apply(fixture.config, IDS)
        val state = fixture.config.dashboardEntityBackupState()
        val json = backupJson(state).put("served_instance", "foreign-instance")
        assertTrue(runCatching { planEntityBackup(json) }.isFailure)
    }

    private fun backupJson(state: DashboardEntityBackupState): JSONObject =
        JSONObject(entityBackupArchiveJson(state, state.filterIds.length.toLong(), state.overrides.length.toLong(), state.servedWantedIds.length.toLong()))
            .put("filter_ids", state.filterIds).put("overrides", state.overrides).put("served_wanted_ids", state.servedWantedIds)

    private fun apply(config: Config, ids: Collection<String>) = config.commitServedEntityFilter(INSTANCE, ids, EntityFilterProtocol.hash(ids))

    private fun settle(config: Config, ids: Collection<String>, admit: () -> Boolean = { true }) =
        config.commitPendingServedEntityFilter(INSTANCE, EntityFilterProtocol.hash(ids), ORIGIN, admit)

    private fun prepared(active: Boolean = true): Fixture {
        val preferences = fakePreferences(initial = mapOf(
            "panel_id" to "served-filter-test", "friendly_name" to "Served filter test",
            "ha_url" to ORIGIN, "home_dashboard" to DASHBOARD, "dashboard_entity_learning" to true,
        ))
        val config = Config(preferences.instance)
        assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, DASHBOARD, INSTANCE))
        if (active) assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
        assertTrue(config.setDashboardEntityOverrides(mapOf("sensor.orphan" to "pinned")))
        return Fixture(config, preferences)
    }

    private data class Fixture(val config: Config, val preferences: FakePreferences)

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val DASHBOARD = "/office-panel"
        const val INSTANCE = "ha-instance"
        val IDS = listOf("light.office", "sensor.office")
    }
}
