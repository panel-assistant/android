package io.panelassistant.android.http

import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import io.panelassistant.android.backup.WakeWordBackup
import io.panelassistant.android.dashboard.EntityCatalogSchema
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.persistence.ProximityCalibrationBackup
import io.panelassistant.android.persistence.ProximityCalibrationCustody
import io.panelassistant.android.persistence.ProximityCalibrationRestore
import io.panelassistant.android.persistence.restoreProximityCalibrations
import io.panelassistant.android.sensors.ProximityCalibrationEngine
import io.panelassistant.android.sensors.ProximityCalibrationRuntime
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.commitDashboardEntityLearningMode
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.dashboardEntityTargetKey
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.setDashboardEntityFilter
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.setDashboardEntityLearningEnabled
import io.panelassistant.android.setupEverCompleted
import io.panelassistant.android.setupEntityFilterAnswered
import io.panelassistant.android.haRouteEpoch
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.OwnerChoicesPlan
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.device.profile.ProfileBackupDecodeResult
import io.panelassistant.android.device.profile.ProfileMutation
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.device.profile.testProfileDocument
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.setHaClientId
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.setHaTokenExpiry
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.util.BorrowedRendererSettings
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.DriverManager

class AcceptedRestoreTransactionTest {
    @Test fun restoredServerOwnedLearningDoesNotAttemptALocalTransition() = checkServerRestore(false)

    @Test fun failedServerRestorePreservesManualFilter() = checkServerRestore(true)

    private fun checkServerRestore(failAfterCommit: Boolean) = runBlocking {
        if (io.panelassistant.android.BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) return@runBlocking
        withRouteConfig { config, persistence, _, _ ->
            PaneldServerHttpFixture().use { fixture ->
                val url = "http://ha.example:8123"
                assertTrue(config.setHaConnection(url, "archive-account"))
                config.setHomeDashboard("/lovelace")
                config.setDashboardEntityLearningEnabled(true)
                val instance = requireNotNull(config.prepareDashboardEntityInstance(url, "/lovelace", "test-ha"))
                val ids = listOf("sensor.restored")
                assertTrue(config.commitServedEntityFilter(
                    instance, ids, io.panelassistant.android.dashboard.EntityFilterProtocol.hash(ids),
                    expectedFirstTarget = config.dashboardEntityTargetKey,
                ).changed)
                val archived = config.dashboardEntityBackupState()
                // A new installation has neither a learning choice nor setup answers.
                assertTrue(config.applyBatch { config.edit {
                    putString("dashboard_entity_filter_authority", "")
                    putBoolean("dashboard_entity_learning", false)
                } })
                assertFalse(config.setupEverCompleted)
                assertFalse(config.setupEntityFilterAnswered)
                val manualIds = listOf("light.manual")
                if (failAfterCommit) {
                    assertTrue(config.setDashboardEntityFilter(true, manualIds))
                    assertTrue(config.dashboardEntityFilterEnabled)
                    assertEquals(manualIds, config.dashboardEntityFilterIds)
                }
                var sawServerCommit = false
                var localTransitions = 0
                val executor = restoreExecutor(
                    fixture, { Capabilities() }, { true }, {
                        if (failAfterCommit && !sawServerCommit) {
                            sawServerCommit = config.dashboardEntityServerManaged && config.dashboardEntityLearningEnabled
                            error("restore reconfigure failed")
                        }
                    }, config = config,
                    setEntityLearningEnabled = {
                        localTransitions++
                        config.commitDashboardEntityLearningMode(it, clearApplied = true)
                    },
                )
                val ticket = requireNotNull(InstallProgress.start("restore"))
                try {
                    runBlocking { executor.execute(
                        RestoreConfigPlan(mapOf("friendly_name" to "Restored", "dashboard_entity_learning" to "true", "dashboard_zoom" to "120"), emptyList(), emptyList()),
                        archived, null, null, null, emptyList(), false, emptyList(), null, ticket,
                    ) }
                    val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                    if (failAfterCommit) {
                        assertTrue(sawServerCommit)
                        assertEquals(result.toString(), "rolled_back", result.getJSONObject("config").getString("status"))
                        assertFalse(config.dashboardEntityServerManaged)
                        assertFalse(config.dashboardEntityLearningEnabled)
                        assertTrue(config.dashboardEntityFilterEnabled)
                        assertEquals(manualIds, config.dashboardEntityFilterIds)
                        assertEquals(true, persistence.initialize()["dashboard_entity_filter_enabled"])
                        return@use
                    }
                    assertEquals(result.toString(), "succeeded", result.getString("status"))
                    assertEquals(0, localTransitions)
                    assertFalse(config.setupEverCompleted)
                    assertFalse(config.setupEntityFilterAnswered)
                    assertTrue(config.dashboardEntityLearningEnabled)
                    assertTrue(config.dashboardEntityServerManaged)
                    assertEquals(ids, config.dashboardEntityFilterIds)
                    assertEquals(true, persistence.initialize()["dashboard_entity_learning"])
                } finally { InstallProgress.finish(ticket, "test cleanup") }
            }
        }
    }

    @Test fun failedRestorePreservesANewerOwnerChoice() = runBlocking {
        if (io.panelassistant.android.BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) return@runBlocking
        withRouteConfig { config, persistence, _, _ ->
            PaneldServerHttpFixture().use { fixture ->
                var attempts = 0
                val executor = restoreExecutor(fixture, { Capabilities() }, { true }, {
                    if (++attempts == 1) {
                        error("restore reconfigure failed")
                    }
                }, config = config, setEntityLearningEnabled = {
                    if (it) config.setRaw(requireNotNull(SettingsRegistry.spec("voice_wake_clips_until")), "123456789")
                    config.commitDashboardEntityLearningMode(it, clearApplied = true)
                })
                val ticket = requireNotNull(InstallProgress.start("restore"))
                try {
                    runBlocking { executor.execute(
                        RestoreConfigPlan(mapOf("friendly_name" to "Restored", "dashboard_entity_learning" to "true", "dashboard_zoom" to "120"), emptyList(), emptyList()),
                        config.dashboardEntityBackupState(), null, null, null, emptyList(), false, emptyList(), null, ticket,
                    ) }
                    val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                    assertEquals(result.toString(), "rolled_back", result.getJSONObject("config").getString("status"))
                    assertEquals(2, attempts)
                    assertEquals("123456789", config.getRaw(requireNotNull(SettingsRegistry.spec("voice_wake_clips_until"))))
                    assertEquals(123456789L, persistence.initialize()["voice_wake_clips_until"])
                } finally { InstallProgress.finish(ticket, "test cleanup") }
            }
        }
    }

    @Test fun restoreKeepsRestReachableAfterFirstManagedGrantUnlessItFullySucceeds() = runBlocking {
        for (outcome in listOf("failed", "partial", "other-panel-partial", "succeeded", "storage-failed")) {
            withRouteConfig { config, persistence, _, _ ->
                PaneldServerHttpFixture().use { fixture ->
                    assertFalse(config.restApi)
                    assertFalse(config.restApiAuthorization().off)
                    var attempts = 0
                    val executor = restoreExecutor(fixture, { Capabilities() }, { true }, {
                        if (++attempts == 1) {
                            // A real verified hello can first activate policy after restored sign-in.
                            activateManagedRestPolicy(config)
                            assertTrue(InstallProgress.running)
                            if (outcome == "failed" || outcome == "storage-failed") error("restore reconfigure failed")
                        } else if (outcome == "storage-failed") persistence.failWrites = true
                    }, config = config)
                    val ticket = requireNotNull(InstallProgress.start("restore"))
                    try {
                        runBlocking { executor.execute(
                            RestoreConfigPlan(mapOf("friendly_name" to "Restored", "dashboard_zoom" to "120"),
                                if (outcome == "storage-failed") listOf("Archive warning ".repeat(40)) else emptyList(), emptyList()),
                            null, null, null, null, emptyList(), false, emptyList(), null, ticket,
                            stateSkipped = if (outcome == "partial") 1 else 0,
                            otherPanelStateSkipped = if (outcome == "other-panel-partial") 1 else 0,
                        ) }
                        val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                        val expectedStatus = when (outcome) {
                            "storage-failed" -> "failed"
                            "other-panel-partial" -> "partial"
                            else -> outcome
                        }
                        assertEquals(expectedStatus, result.getString("status"))
                        assertFalse(InstallProgress.running)
                        assertEquals(if (outcome == "failed" || outcome == "storage-failed") 2 else 1, attempts)
                        val recovered = outcome == "failed" || outcome == "partial"
                        assertEquals(outcome, recovered, config.restApi)
                        assertEquals(outcome, !recovered, config.restApiAuthorization().off)
                        assertEquals(outcome, recovered, persistence.initialize()["rest_api"] == true)
                        if (outcome == "storage-failed") {
                            assertTrue(result.getJSONObject("config").getString("detail").startsWith("REST API recovery could not be saved"))
                            assertTrue(File(fixture.directory, "restore-in-progress").isFile)
                        }
                    } finally {
                        persistence.failWrites = false
                        InstallProgress.finish(ticket, "test cleanup")
                    }
                }
            }
        }
    }

    @Test fun serviceStartupReopensRestOnlyForAnInterruptedRestoreAndRetriesARefusedWrite() {
        for (interrupted in listOf(false, true)) {
            withRouteConfig { config, persistence, _, _ ->
                PaneldServerHttpFixture().use { fixture ->
                    activateManagedRestPolicy(config)
                    val journal = RestoreJournal { fixture.directory }
                    if (interrupted) { journal.begin(); journal.configSaved() }
                    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job().apply { cancel() })
                    val service = io.panelassistant.android.ServiceComponentOperations(
                        fixture.context, scope, { config }, { error("No running core") }, { error("No profile") },
                    )
                    try {
                        persistence.failWrites = true
                        service.attachSoftwareUpdateObservers()
                        assertFalse(config.restApi)
                        assertTrue(config.restApiAuthorization().off)
                        assertEquals(interrupted, File(fixture.directory, "restore-in-progress").isFile)
                        assertFalse(InstallProgress.running)
                        if (interrupted) {
                            val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                            assertTrue(result.getBoolean("interrupted"))
                            assertEquals("partial", result.getString("status"))
                            assertEquals("failed", result.getJSONObject("config").getString("status"))
                            assertTrue(result.getJSONObject("config").getString("detail")
                                .startsWith("REST API recovery could not be saved"))
                        }
                        persistence.failWrites = false
                        service.attachSoftwareUpdateObservers()
                        assertEquals(interrupted, config.restApi)
                        assertEquals(!interrupted, config.restApiAuthorization().off)
                        assertEquals(interrupted, persistence.initialize()["rest_api"] == true)
                        if (interrupted) {
                            val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                            assertTrue(result.getBoolean("interrupted"))
                            assertEquals("partial", result.getJSONObject("config").getString("status"))
                            assertEquals("interrupted after the configuration was saved", result.getJSONObject("config").getString("detail"))
                        }
                    } finally {
                        persistence.failWrites = false
                        service.detachSoftwareUpdateObservers()
                        journal.end()
                        InstallProgress.finish(requireNotNull(InstallProgress.start("test cleanup")), "idle", clearsInterruptedRestore = true)
                    }
                }
            }
        }
    }

    @Test fun retainedOwnerChoiceMakesAStaleCatalogRestorePartialAfterRealConfigRollback() = runBlocking {
        for (stale in listOf(false, true)) for (withState in listOf(false, true)) {
            withRouteConfig { config, persistence, _, _ ->
              PaneldServerHttpFixture().use { fixture ->
                config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
                assertTrue(config.applyBatch { config.setPanelId("before") })
                val zoomBefore = config.getRaw(requireNotNull(SettingsRegistry.spec("dashboard_zoom")))
                val preferences = object : ProfilePreferences {
                    val data = mutableMapOf<String, Any?>()
                    override fun getString(key: String, default: String) = data[key] as? String ?: default
                    override fun getLong(key: String, default: Long) = data[key] as? Long ?: default
                    override fun put(vararg values: Pair<String, Any?>): Boolean {
                        values.forEach { (key, value) -> data[key] = value }
                        return true
                    }
                }
                val generic = ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))
                val registry = RuntimeProfileRegistry(
                    fixture.directory, preferences, { mapOf("generic.yaml" to generic) },
                    DeviceFacts("test-panel", "test-device", "fw-1"), "1.0.0", { 1000L },
                )
                val payload = registry.exportBackup()
                val plan = registry.planBackupRestore(payload)
                assertTrue(plan.valid)
                var imported = false
                val executor = restoreExecutor(
                    fixture, capabilities = { Capabilities(networkAdb = true) }, persist = { true },
                    onReconfigure = {
                        if (stale && !imported) {
                            // This production callback runs after the final plan and durable config
                            // commit, before ancillary state and the profile catalog CAS.
                            assertEquals("restored", config.panelId)
                            val raw = ProfileYaml.serialize(testProfileDocument(id = "community.concurrent"))
                            val preview = registry.preview(raw)
                            assertTrue(preview.compatible)
                            assertTrue(registry.importProfile(raw, requireNotNull(preview.previewToken)) is ProfileMutation.Success)
                            imported = true
                        }
                    },
                    profileAdmin = registry, config = config,
                )
                val ticket = requireNotNull(InstallProgress.start("restore"))
                try {
                    runBlocking { executor.execute(
                        RestoreConfigPlan(mapOf("panel_id" to "restored", "dashboard_zoom" to "120"), emptyList(), emptyList()),
                        null, ProfileBackupDecodeResult(payload, emptyList()), plan, null, emptyList(), false,
                        emptyList(), null, ticket,
                        ownerChoices = OwnerChoicesPlan(if (withState) mapOf("ui_dashboard_layout" to "retained-layout") else emptyMap()),
                    )
                    }
                    val body = JSONObject(InstallProgress.json())
                    val result = body.getJSONObject("result")
                    assertEquals(stale, imported)
                    assertEquals(body.toString(), if (stale) "before" else "restored", config.panelId)
                    // initialize opens a fresh SQLite connection; these are durable rows, not
                    // the accepting Config owner's cached preferences.
                    val durable = persistence.initialize()
                    assertEquals(if (stale) "before" else "restored", durable["panel_id"])
                    assertEquals(if (stale) zoomBefore else "120", durable["dashboard_zoom"].toString())
                    if (withState) {
                        assertEquals("retained-layout", durable["ui_dashboard_layout"])
                        assertEquals("succeeded", result.getJSONObject("state").getString("status"))
                        assertEquals(1, result.getJSONObject("state").getInt("items"))
                    } else assertFalse(result.has("state"))
                    if (stale) {
                        assertTrue(registry.status().catalogRevision != plan.expectedCatalogRevision)
                        assertEquals("failed", result.getJSONObject("profiles").getString("status"))
                        assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
                    }
                    assertEquals(if (!stale) "succeeded" else if (withState) "partial" else "failed", result.getString("status"))
                    if (stale && withState) {
                        assertEquals("restore-partial", body.getJSONObject("presentation").getString("code"))
                    }
                } finally {
                    InstallProgress.finish(ticket, "test cleanup")
                }
              }
            }
        }
    }

    @Test fun retainedModelsArePartialAfterRealConfigRollbackAndRefusedImportsAreNotSuccess() = runBlocking {
        for (failConfig in listOf(false, true)) for (payload in listOf("new", "refused", "absent")) {
            withRouteConfig { config, persistence, _, _ ->
                PaneldServerHttpFixture().use { fixture ->
                    val directory = File(fixture.directory, "models")
                    val original = importedWakeWord("porch")
                    if (payload == "refused") {
                        assertEquals(listOf("porch"), WakeWordBackup.restore(wakeWordCatalog(directory), listOf(original)).restored)
                    }
                    val catalog = wakeWordCatalog(directory, accepts = payload != "refused")
                    val imported = WakeWordCatalog.ImportedFiles("porch", original.manifest, byteArrayOf(4, 5, 6))
                    val words = if (payload == "absent") emptyList() else listOf(imported)
                    val before = config.panelId
                    var notifications = 0
                    var applyAttempts = 0
                    val executor = restoreExecutor(
                        fixture, capabilities = { Capabilities() }, persist = { true }, config = config,
                        onWakeWordsChanged = {
                            notifications++
                            assertTrue(wakeWordCatalog(directory).exportImported().single().model.contentEquals(imported.model))
                        },
                        onReconfigure = {
                            if (config.panelId == "restored") {
                                applyAttempts++
                                assertEquals(if (payload == "new") 1 else 0, notifications)
                                if (failConfig) error("configuration rearming failed")
                            }
                        },
                    )
                    val ticket = requireNotNull(InstallProgress.start("restore"))
                    try {
                        runBlocking { executor.execute(
                            RestoreConfigPlan(mapOf("panel_id" to "restored", "dashboard_zoom" to "120"), emptyList(), emptyList()),
                            null, null, null, null, emptyList(), false, words, catalog, ticket,
                        ) }
                        val body = JSONObject(InstallProgress.json())
                        val result = body.getJSONObject("result")
                        assertEquals(1, applyAttempts)
                        assertEquals(if (failConfig) before else "restored", persistence.initialize()["panel_id"])
                        val retained = wakeWordCatalog(directory).exportImported()
                        if (payload == "absent") {
                            assertTrue(retained.isEmpty())
                            assertFalse(result.has("wake_words"))
                        } else {
                            assertTrue(retained.single().model.contentEquals(if (payload == "new") imported.model else original.model))
                            assertEquals(if (payload == "new") 1 else 0, result.getJSONObject("wake_words").getInt("items"))
                        }
                        val expected = if (failConfig) {
                            if (payload == "new") "partial" else "failed"
                        } else if (payload == "refused") "partial" else "succeeded"
                        assertEquals("$failConfig/$payload: $body", expected, result.getString("status"))
                        if (failConfig) {
                            assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
                            assertEquals("rolled_back", result.getJSONObject("rollback").getString("status"))
                            assertEquals(if (payload == "new") "restore-partial" else "restore-failed", body.getJSONObject("presentation").getString("code"))
                            assertEquals(if (payload == "new") "Restore partially completed" else "Restore failed", body.getString("message"))
                        }
                    } finally {
                        InstallProgress.finish(ticket, "test cleanup")
                    }
                }
            }
        }
    }

    @Test fun retainedCalibrationMakesAStaleCatalogRestorePartialAfterRealConfigRollback() = runBlocking {
        for (stale in listOf(true, false)) for (payload in listOf("missing", "existing", "absent")) {
            withRouteConfig { config, persistence, _, _ ->
                PaneldServerHttpFixture().use { fixture ->
                    val before = config.panelId
                    val preferences = object : ProfilePreferences {
                        val data = mutableMapOf<String, Any?>()
                        override fun getString(key: String, default: String) = data[key] as? String ?: default
                        override fun getLong(key: String, default: Long) = data[key] as? Long ?: default
                        override fun put(vararg values: Pair<String, Any?>): Boolean {
                            values.forEach { (key, value) -> data[key] = value }
                            return true
                        }
                    }
                    val generic = ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))
                    val registry = RuntimeProfileRegistry(
                        fixture.directory, preferences, { mapOf("generic.yaml" to generic) },
                        DeviceFacts("test-panel", "test-device", "fw-1"), "1.0.0", { 1000L },
                    )
                    val profiles = registry.exportBackup()
                    val plan = registry.planBackupRestore(profiles)
                    assertTrue(plan.valid)
                    val snapshot = ProximityCalibrationRuntime.encode(
                        ProximityCalibrationEngine.Calibration(mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = 120f, nearRaw = 900f),
                    )
                    val saved = EntityCatalogStore.ProximityModelRow(
                        "a".repeat(64), ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2", snapshot, true, 1000L,
                    )
                    val manifest = JSONObject("{" + ProximityCalibrationBackup.manifestFragment(listOf(saved)).removePrefix(",") + "}")
                    val rows = if (payload == "absent") emptyList() else ProximityCalibrationBackup.restorable(manifest, samePanel = true)
                    assertEquals(if (payload == "absent") 0 else 1, rows.size)
                    val database = File(fixture.directory, "calibrations.db")
                    val custody = SqliteCalibrations(database)
                    val existing = saved.copy(behaviorSignature = "local-calibration", updatedAt = 2000L)
                    if (payload == "existing") assertEquals(1, custody.restore(listOf(existing)).inserted)
                    var concurrentImport = false
                    var reloads = 0
                    val executor = restoreExecutor(
                        fixture, capabilities = { Capabilities() }, persist = { true }, config = config,
                        calibrations = custody, profileAdmin = registry,
                        onDurableStateRestored = { reloads++ },
                        onReconfigure = {
                            if (stale && !concurrentImport) {
                                assertEquals("restored", config.panelId)
                                val raw = ProfileYaml.serialize(testProfileDocument(id = "community.concurrent"))
                                val preview = registry.preview(raw)
                                assertTrue(registry.importProfile(raw, requireNotNull(preview.previewToken)) is ProfileMutation.Success)
                                concurrentImport = true
                            }
                        },
                    )
                    val ticket = requireNotNull(InstallProgress.start("restore"))
                    try {
                        runBlocking { executor.execute(
                            RestoreConfigPlan(mapOf("panel_id" to "restored", "dashboard_zoom" to "120"), emptyList(), emptyList()),
                            null, ProfileBackupDecodeResult(profiles, emptyList()), plan, null, emptyList(), false,
                            emptyList(), null, ticket, restorableCalibrations = rows,
                        ) }
                        val body = JSONObject(InstallProgress.json())
                        val result = body.getJSONObject("result")
                        assertEquals(stale, concurrentImport)
                        assertEquals(if (stale) before else "restored", persistence.initialize()["panel_id"])
                        // Reopen SQLite: the retained row is independent of the executor and its custody owner.
                        assertEquals(if (payload == "absent") emptyList() else listOf(if (payload == "existing") existing else saved), SqliteCalibrations(database).export())
                        if (stale) {
                            assertTrue(registry.status().catalogRevision != plan.expectedCatalogRevision)
                            assertEquals("failed", result.getJSONObject("profiles").getString("status"))
                            assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
                        }
                        assertEquals(if (payload == "missing") 1 else 0, reloads)
                        assertEquals("$stale/$payload: $body", if (!stale) "succeeded" else if (payload == "missing") "partial" else "failed", result.getString("status"))
                        if (payload == "missing") {
                            assertTrue(body.toString(), result.has("state"))
                            assertEquals("succeeded", result.getJSONObject("state").getString("status"))
                            assertEquals(1, result.getJSONObject("state").getInt("items"))
                        } else assertFalse(result.has("state"))
                        if (stale) {
                            assertEquals("rolled_back", result.getJSONObject("rollback").getString("status"))
                            assertEquals(if (payload == "missing") "restore-partial" else "restore-failed", body.getJSONObject("presentation").getString("code"))
                            assertEquals(if (payload == "missing") "Restore partially completed" else "Restore failed", body.getString("message"))
                        }
                    } finally {
                        InstallProgress.finish(ticket, "test cleanup")
                    }
                }
            }
        }
    }

    @Test fun aRestoredCalibrationIsSavedAndTakenUpBeforeTheConfigurationCommits() = runBlocking {
        // Android kills the app when an app-op changes; on 2026-11-03 that landed 7 s into a restore on the
        // bench X2i, after its configuration was durable, and the calibration the backup carried was lost.
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            val snapshot = ProximityCalibrationRuntime.encode(
                ProximityCalibrationEngine.Calibration(mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = 120f, nearRaw = 900f),
            )
            val saved = EntityCatalogStore.ProximityModelRow(
                "a".repeat(64), ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2", snapshot, true, 1000L,
            )
            val manifest = JSONObject("{" + ProximityCalibrationBackup.manifestFragment(listOf(saved)).removePrefix(",") + "}")
            val database = File(fixture.directory, "calibrations.db")
            var reloads = 0
            var atCommit: Pair<List<EntityCatalogStore.ProximityModelRow>, Int>? = null
            val executor = restoreExecutor(
                fixture, capabilities = { Capabilities() }, persist = { true },
                calibrations = SqliteCalibrations(database),
                onDurableStateRestored = { reloads++ },
                // Runs once the configuration is durable and before anything the restore does after it:
                // what a process killed at the commit has kept.
                onReconfigure = { if (atCommit == null) atCommit = SqliteCalibrations(database).export() to reloads },
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("panel_id" to "restored", "dashboard_zoom" to "120"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                    restorableCalibrations = ProximityCalibrationBackup.restorable(manifest, samePanel = true),
                )
                val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                assertEquals(result.toString(), "restored", fixture.config.panelId)
                assertEquals(listOf(saved) to 1, atCommit)
                assertEquals(1, reloads)
                assertEquals(result.toString(), "succeeded", result.getString("status"))
                assertEquals(1, result.getJSONObject("state").getInt("items"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun aRefusedCalibrationWriteKeepsInterruptedRestoreReportedUntilRetryPersistsIt() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            val journal = RestoreJournal { fixture.directory }
            journal.begin()
            journal.configSaved()
            assertTrue(journal.reportInterrupted())

            val database = File(fixture.directory, "calibrations.db")
            val snapshot = ProximityCalibrationRuntime.encode(
                ProximityCalibrationEngine.Calibration(mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = 120f, nearRaw = 900f),
            )
            val saved = EntityCatalogStore.ProximityModelRow(
                "a".repeat(64), ProximityCalibrationRuntime.STORAGE_VERSION, "explicit-calibration-v2", snapshot, true, 1000L,
            )
            val missing = saved.copy(fingerprint = "b".repeat(64))
            val local = saved.copy(behaviorSignature = "local-calibration", updatedAt = 2000L)
            val custody = SqliteCalibrations(database)
            custody.restore(listOf(local))
            fun sql(statement: String) = DriverManager.getConnection("jdbc:sqlite:${database.path}").use { db ->
                db.createStatement().use { it.execute(statement) }
            }
            fun localId() = DriverManager.getConnection("jdbc:sqlite:${database.path}").use { db ->
                db.createStatement().use { statement ->
                    statement.executeQuery("SELECT rowid FROM proximity_model WHERE fingerprint='${local.fingerprint}'").use {
                        check(it.next())
                        it.getLong(1)
                    }
                }
            }
            val originalId = localId()
            var reloads = 0
            val executor = restoreExecutor(
                fixture, capabilities = { Capabilities() }, persist = { true }, onReconfigure = {},
                calibrations = custody, onDurableStateRestored = { reloads++ },
            )
            suspend fun restore(zoom: String): JSONObject {
                val ticket = requireNotNull(InstallProgress.start("Restore"))
                try {
                    executor.execute(
                        RestoreConfigPlan(mapOf("panel_id" to "restored", "dashboard_zoom" to zoom), emptyList(), emptyList()),
                        null, null, null, null, emptyList(), false, emptyList(), null, ticket,
                        restorableCalibrations = listOf(saved, missing),
                    )
                    return JSONObject(InstallProgress.json())
                } finally {
                    InstallProgress.finish(ticket, "test cleanup")
                }
            }
            try {
                sql("CREATE TRIGGER refuse_calibration BEFORE INSERT ON proximity_model WHEN NEW.fingerprint='${missing.fingerprint}' BEGIN SELECT RAISE(IGNORE); END")
                val failed = restore("120")
                val failure = failed.getJSONObject("result")
                assertEquals(failed.toString(), "partial", failure.getString("status"))
                assertEquals("succeeded", failure.getJSONObject("config").getString("status"))
                assertEquals("partial", failure.getJSONObject("state").getString("status"))
                assertEquals(0, failure.getJSONObject("state").getInt("items"))
                assertEquals(listOf(local), SqliteCalibrations(database).export())
                assertEquals(originalId, localId())
                assertEquals(0, reloads)
                assertTrue(failed.getBoolean("restore_interrupted"))
                assertTrue(RestoreJournal { fixture.directory }.reportInterrupted())

                sql("DROP TRIGGER refuse_calibration")
                val completed = restore("125")
                val result = completed.getJSONObject("result")
                assertEquals(completed.toString(), "succeeded", result.getString("status"))
                assertEquals("succeeded", result.getJSONObject("state").getString("status"))
                assertEquals(1, result.getJSONObject("state").getInt("items"))
                assertEquals(setOf(local, missing), SqliteCalibrations(database).export().toSet())
                assertEquals(originalId, localId())
                assertEquals(1, reloads)
                assertFalse(completed.getBoolean("restore_interrupted"))
                assertFalse(RestoreJournal { fixture.directory }.reportInterrupted())
            } finally {
                journal.end()
                InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)
            }
        }
    }

    // The JVM uses the production table schema and restore accounting with JDBC SQLite.
    // Android's database adapter is reviewed statically.
    private class SqliteCalibrations(private val database: File) : ProximityCalibrationCustody {
        init {
            connection().use { db -> db.createStatement().use { it.execute(EntityCatalogSchema.PROXIMITY_MODEL_TABLE_SQL.replace("CREATE TABLE ", "CREATE TABLE IF NOT EXISTS ")) } }
        }
        private fun connection() = DriverManager.getConnection("jdbc:sqlite:${database.path}")
        override fun restore(rows: List<EntityCatalogStore.ProximityModelRow>) = connection().use { db ->
            restoreProximityCalibrations(rows, insert = { row ->
                db.prepareStatement("INSERT OR IGNORE INTO proximity_model(fingerprint,algorithm_version,behavior_signature,snapshot_json,ready,updated_at) VALUES(?,?,?,?,?,?)").use {
                    it.setString(1, row.fingerprint)
                    it.setInt(2, row.algorithmVersion)
                    it.setString(3, row.behaviorSignature)
                    it.setString(4, row.snapshotJson)
                    it.setInt(5, if (row.ready) 1 else 0)
                    it.setLong(6, row.updatedAt)
                    it.executeUpdate() == 1
                }
            }, exists = { fingerprint ->
                db.prepareStatement("SELECT 1 FROM proximity_model WHERE fingerprint=?").use {
                    it.setString(1, fingerprint)
                    it.executeQuery().use { rows -> rows.next() }
                }
            })
        }
        override fun export(): List<EntityCatalogStore.ProximityModelRow> = connection().use { db ->
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT fingerprint,algorithm_version,behavior_signature,snapshot_json,ready,updated_at FROM proximity_model WHERE ready=1").use { rows ->
                    buildList {
                        while (rows.next()) add(EntityCatalogStore.ProximityModelRow(rows.getString(1), rows.getInt(2), rows.getString(3), rows.getString(4), rows.getInt(5) != 0, rows.getLong(6)))
                    }
                }
            }
        }
    }

    @Test fun sameOriginRestoreFailureRollsBackNewSignIn() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val url = "http://ha.test:8123"
            assertTrue(config.setHaConnection(url, ""))
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            val imported = HaAuthSnapshot(url, "imported-access", "imported-refresh", 2_345_678_901L, "imported-client")
            var committed: HaAuthSnapshot? = null
            val executor = restoreExecutor(
                fixture, capabilities = { Capabilities() }, persist = { true },
                onReconfigure = {
                    val signIn = config.haAuthSnapshot()
                    if (signIn.accessToken == imported.accessToken) {
                        committed = signIn
                        error("configuration rearming failed")
                    }
                },
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                val settings = mapOf(
                    "ha_url" to url,
                    "ha_token" to imported.accessToken,
                    "ha_refresh_token" to imported.refreshToken,
                    "ha_token_expiry" to imported.tokenExpiry.toString(),
                    "ha_client_id" to imported.clientId,
                )
                executor.execute(
                    RestoreConfigPlan(settings, emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false, emptyList(), null, ticket,
                )
                val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                assertEquals(imported, committed)
                assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
                assertEquals("rolled_back", result.getJSONObject("rollback").getString("status"))
                assertEquals(HaAuthSnapshot(url, "", "", 0L, ""), config.haAuthSnapshot())
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun rendererFailureRollsBackToExecutionTimeValuesUsingTheAdmittedTicket() = runBlocking {
        checkRendererFailure(supersede = false)
    }

    @Test fun rendererFailureDoesNotRollBackANewerConfiguration() = runBlocking {
        checkRendererFailure(supersede = true)
    }

    @Test fun aRestoreWhoseCommitIsStaleIsReportedAsFailedNotCompleted() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            config.setPanelId("execution-time-panel")
            var moved = false
            val executor = restoreExecutor(
                fixture,
                // Sampled after the executor's revision baseline and before the commit: a newer
                // configuration lands in between, so the restore commit must be refused as stale.
                capabilities = {
                    if (!moved) { moved = true; config.setPanelId("moved-panel") }
                    Capabilities(networkAdb = true)
                },
                persist = { error("A stale commit never prepares the renderer") },
                onReconfigure = { error("A stale commit never reconfigures") },
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("panel_id" to "restored-panel"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                assertTrue(moved)
                assertEquals("failed", result.getString("status"))
                assertEquals("failed", result.getJSONObject("config").getString("status"))
                assertEquals("moved-panel", config.panelId)
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun aRestoreWithAnotherSpellingOfTheAddressKeepsTheLearnedRouteAndSignIn() = runBlocking {
        for ((restored, moves) in listOf("http://A.Test:8123" to false, "http://a.test:8123/" to false, "http://b.test:8123" to true)) {
            PaneldServerHttpFixture().use { fixture ->
                val config = fixture.config
                config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
                assertTrue(config.setHaConnection("http://a.test:8123", "a-access"))
                config.setHaRefreshToken("a-refresh")
                config.setHaTokenExpiry(9_999_999_999L)
                config.setHaClientId("a-client")
                assertTrue(io.panelassistant.android.HaConnectionRoutes.learn(
                    config, io.panelassistant.android.HaConnectionRoutes.current(config),
                    io.panelassistant.android.HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()),
                ))
                val before = config.haAuthSnapshot()
                val epoch = config.haRouteEpoch()
                val executor = restoreExecutor(
                    fixture,
                    capabilities = { Capabilities(networkAdb = true) },
                    persist = { true },
                    onReconfigure = {},
                )
                val ticket = requireNotNull(InstallProgress.start("restore"))
                try {
                    executor.execute(
                        RestoreConfigPlan(
                            // The archive's own sign-in has long expired.
                            mapOf("ha_url" to restored, "dashboard_zoom" to "120", "ha_token" to "old-access",
                                "ha_refresh_token" to "old-refresh", "ha_token_expiry" to "1", "ha_client_id" to "old-client"),
                            emptyList(), emptyList(),
                        ),
                        null, null, null, null, emptyList(), false,
                        emptyList(), null, ticket,
                    )
                    val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                    assertEquals(restored + " " + result, "succeeded", result.getString("status"))
                    if (moves) {
                        assertEquals("http://b.test:8123", config.haAuthSnapshot().url)
                        assertFalse(io.panelassistant.android.HaConnectionRoutes.hasLearned(config))
                    } else {
                        assertEquals(restored, before, config.haAuthSnapshot())
                        assertTrue(restored, io.panelassistant.android.HaConnectionRoutes.hasLearned(config))
                        assertEquals(restored, epoch, config.haRouteEpoch())
                    }
                } finally {
                    InstallProgress.finish(ticket, "test cleanup")
                }
            }
        }
    }

    @Test fun aRestoreThatMovesThePanelToAnotherHomeAssistantDropsThePreviousSignIn() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            assertTrue(config.setHaConnection("http://a.test:8123", "a-access"))
            config.setHaRefreshToken("a-refresh")
            config.setHaTokenExpiry(9_999_999_999L)
            config.setHaClientId("a-client")
            val executor = restoreExecutor(
                fixture,
                capabilities = { Capabilities(networkAdb = true) },
                persist = { true },
                onReconfigure = {},
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("ha_url" to "http://b.test:8123"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                assertEquals(result.toString(), "succeeded", result.getString("status"))
                assertEquals(HaAuthSnapshot("http://b.test:8123", "", "", 0L, ""), config.haAuthSnapshot())
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun aRestoreCutShortByTheEndOfTheProcessIsReportedAtEveryStartDespiteOtherOperations() = runBlocking {
        // Android ends the app whenever one of its app-ops changes; on the bench X2i (2026-11-05) that cut a
        // restore at its first saved configuration, and the next process reported nothing at all.
        for (configSaved in listOf(true, false)) PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            val reached = java.util.concurrent.CountDownLatch(1)
            val processEnds = java.util.concurrent.CountDownLatch(1)
            fun cutHere() { reached.countDown(); processEnds.await() }
            val executor = restoreExecutor(
                fixture, capabilities = { Capabilities(networkAdb = true) }, persist = { true },
                onReconfigure = { if (configSaved) cutHere() },
                calibrations = object : ProximityCalibrationCustody {
                    override fun export() = emptyList<EntityCatalogStore.ProximityModelRow>()
                    override fun restore(rows: List<EntityCatalogStore.ProximityModelRow>): ProximityCalibrationRestore {
                        if (!configSaved) cutHere()
                        return ProximityCalibrationRestore(existing = rows.size)
                    }
                },
            )
            val ticket = requireNotNull(InstallProgress.start("Restore"))
            val restore = Thread {
                runBlocking {
                    executor.execute(
                        RestoreConfigPlan(mapOf("panel_id" to "restored-panel"), emptyList(), emptyList()),
                        null, null, null, null, emptyList(), false,
                        emptyList(), null, ticket,
                        restorableCalibrations = listOf(
                            EntityCatalogStore.ProximityModelRow("a".repeat(64), 1, "explicit", "{}", true, 1L),
                        ),
                    )
                }
            }.apply { start() }
            try {
                assertTrue(reached.await(10, java.util.concurrent.TimeUnit.SECONDS))
                // The process ends here, and its lane and in-memory result end with it.
                InstallProgress.finish(ticket, "process ended")
                fun nextStart() = io.panelassistant.android.ServiceComponentOperations(
                    fixture.context, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                    { config }, { error("No core") }, { error("No profile") },
                ).run { attachSoftwareUpdateObservers(); detachSoftwareUpdateObservers() }
                for (start in 1..2) {
                    nextStart()
                    val status = JSONObject(InstallProgress.json())
                    assertFalse(status.getBoolean("running"))
                    assertEquals("Restore", status.getString("component"))
                    assertTrue("no result reported: $status", status.has("result"))
                    val result = status.getJSONObject("result")
                    assertTrue(status.toString(), result.optBoolean("interrupted"))
                    assertEquals(if (configSaved) "partial" else "failed", result.getString("status"))
                    assertEquals("restore-interrupted", status.getJSONObject("presentation").getString("code"))
                }
                val next = requireNotNull(InstallProgress.start("WebView"))
                InstallProgress.finish(next, "done")
                val status = JSONObject(InstallProgress.json())
                assertEquals("WebView", status.getString("component"))
                assertFalse(status.toString(), status.has("result"))
                assertTrue(status.toString(), status.optBoolean("restore_interrupted"))
                nextStart()
                assertTrue(JSONObject(InstallProgress.json()).getJSONObject("result").getBoolean("interrupted"))
            } finally {
                processEnds.countDown()
                restore.join(10_000)
                InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)
            }
        }
    }

    @Test fun journalCreationFailureRefusesWritesAndAllowsRetry() =
        verifyJournalRefusal(".restore-in-progress.tmp")

    @Test fun journalRenameFailureRefusesWritesAndAllowsRetry() =
        verifyJournalRefusal("restore-in-progress")

    private fun verifyJournalRefusal(blockedName: String) {
        withRouteConfig { config, persistence, _, _ ->
            PaneldServerHttpFixture().use { fixture ->
                val obstruction = File(fixture.directory, blockedName)
                check(File(obstruction, "in the way").mkdirs())
                val models = File(fixture.directory, "models")
                val executor = restoreExecutor(
                    fixture, capabilities = { Capabilities() }, persist = { true },
                    onReconfigure = {}, config = config, onWakeWordsChanged = {},
                )
                fun restore(): JSONObject {
                    val ticket = requireNotNull(InstallProgress.start("Restore"))
                    runBlocking { executor.execute(
                        RestoreConfigPlan(mapOf("panel_id" to "restored", "dashboard_zoom" to "120"), emptyList(), emptyList()),
                        null, null, null, null, emptyList(), false,
                        listOf(importedWakeWord("porch")), wakeWordCatalog(models), ticket,
                    ) }
                    return JSONObject(InstallProgress.json())
                }

                val before = config.panelId
                val failed = restore()
                assertEquals(emptyList<String>(), wakeWordCatalog(models).exportImported().map { it.id })
                assertEquals(before, persistence.initialize()["panel_id"])
                assertEquals("failed", failed.getJSONObject("result").getString("status"))
                assertEquals("restore-not-started", failed.getJSONObject("presentation").getString("code"))
                assertFalse(failed.getBoolean("running"))

                check(obstruction.deleteRecursively())
                val retry = restore()
                assertEquals(retry.toString(), "succeeded", retry.getJSONObject("result").getString("status"))
                assertEquals(listOf("porch"), wakeWordCatalog(models).exportImported().map { it.id })
                assertEquals("restored", persistence.initialize()["panel_id"])
                assertFalse(RestoreJournal { fixture.directory }.reportInterrupted())
            }
        }
    }

    @Test fun anInterruptedRestoreSurvivesAFailedRetryUntilOneCompletes() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            fixture.config.setPanelId("interrupted-panel")
            val journal = RestoreJournal { fixture.directory }
            journal.begin()
            journal.configSaved()
            assertTrue(journal.reportInterrupted())
            suspend fun restore(
                rendererPrepared: Boolean = true,
                networkAdbAvailable: Boolean = true,
                values: Map<String, String> = emptyMap(),
                applySetting: (String, String) -> LiveSettingRequestOutcome = { key, _ ->
                    check(key != "network_adb") { "Unavailable Network ADB was applied" }
                    LiveSettingRequestOutcome.APPLIED
                },
            ): JSONObject {
                val executor = restoreExecutor(
                    fixture, capabilities = { Capabilities(networkAdb = networkAdbAvailable) },
                    persist = { rendererPrepared }, onReconfigure = {}, applySetting = applySetting,
                )
                val ticket = requireNotNull(InstallProgress.start("Restore"))
                try {
                    executor.execute(
                        RestoreConfigPlan(
                            mapOf("panel_id" to "restored-panel", "network_adb" to "true") + values,
                            emptyList(), emptyList(),
                        ),
                        null, null, null, null, emptyList(), false,
                        emptyList(), null, ticket,
                    )
                    return JSONObject(InstallProgress.json())
                } finally {
                    InstallProgress.finish(ticket, "test cleanup")
                }
            }
            try {
                val failure = restore(rendererPrepared = false, networkAdbAvailable = false)
                assertEquals(failure.toString(), "failed", failure.getJSONObject("result").getString("status"))
                assertEquals("interrupted-panel", fixture.config.panelId)
                assertTrue(failure.optBoolean("restore_interrupted"))
                assertTrue(journal.reportInterrupted())

                var requestedNetworkAdb = false
                val pending = restore(values = mapOf("dashboard_zoom" to "120")) { key, _ ->
                    if (key == "network_adb") {
                        requestedNetworkAdb = true
                        LiveSettingRequestOutcome.DEFERRED
                    } else LiveSettingRequestOutcome.APPLIED
                }
                assertTrue(pending.toString(), requestedNetworkAdb)
                assertEquals(pending.toString(), "partial", pending.getJSONObject("result").getString("status"))
                assertEquals("partial", pending.getJSONObject("result").getJSONObject("config").getString("status"))
                assertEquals("restore-settings-pending", pending.getJSONObject("presentation").getString("code"))
                assertTrue(pending.optBoolean("restore_interrupted"))
                assertTrue(journal.reportInterrupted())

                val completed = restore(networkAdbAvailable = false, values = mapOf("dashboard_zoom" to "125"))
                assertEquals("partial", completed.getJSONObject("result").getString("status"))
                assertEquals("restored-panel", fixture.config.panelId)
                assertEquals("partial", completed.getJSONObject("result").getJSONObject("config").getString("status"))
                assertEquals("restore-completed-with-skips", completed.getJSONObject("presentation").getString("code"))
                assertFalse(completed.optBoolean("restore_interrupted"))
                assertFalse(journal.reportInterrupted())
            } finally {
                journal.end()
                InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)
            }
        }
    }

    @Test fun aRestoreThatFinishedIsNotReportedAsInterruptedAtTheNextStart() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            val executor = restoreExecutor(
                fixture, capabilities = { Capabilities(networkAdb = true) }, persist = { true }, onReconfigure = {},
            )
            val ticket = requireNotNull(InstallProgress.start("Restore"))
            executor.execute(
                RestoreConfigPlan(mapOf("ha_url" to "http://b.test:8123"), emptyList(), emptyList()),
                null, null, null, null, emptyList(), false,
                emptyList(), null, ticket,
            )
            assertEquals("succeeded", JSONObject(InstallProgress.json()).getJSONObject("result").getString("status"))
            // The process ends after the result was recorded; the next start must not report a cut.
            io.panelassistant.android.ServiceComponentOperations(
                fixture.context, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                { fixture.config }, { error("No core") }, { error("No profile") },
            ).run { attachSoftwareUpdateObservers(); detachSoftwareUpdateObservers() }
            val result = JSONObject(InstallProgress.json()).getJSONObject("result")
            assertFalse(result.toString(), result.optBoolean("interrupted"))
            assertEquals("succeeded", result.getString("status"))
        }
    }

    @Test fun aRestoreAdmittedTheMomentTheLastOneFinishesKeepsItsOwnNote() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            val executor = restoreExecutor(
                fixture, capabilities = { Capabilities(networkAdb = true) }, persist = { true }, onReconfigure = {},
            )
            // The next restore takes the lane as soon as the first releases it, and has begun its own
            // writes when the process ends.
            var next: InstallProgress.Ticket? = null
            InstallProgress.observer = {
                if (next == null && !InstallProgress.running && InstallProgress.component == "Restore") {
                    next = InstallProgress.start("Restore")
                    RestoreJournal { fixture.directory }.begin()
                }
            }
            try {
                val ticket = requireNotNull(InstallProgress.start("Restore"))
                executor.execute(
                    RestoreConfigPlan(mapOf("ha_url" to "http://b.test:8123"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
            } finally {
                InstallProgress.observer = null
            }
            InstallProgress.finish(requireNotNull(next), "process ended")
            io.panelassistant.android.ServiceComponentOperations(
                fixture.context, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
                { fixture.config }, { error("No core") }, { error("No profile") },
            ).run { attachSoftwareUpdateObservers(); detachSoftwareUpdateObservers() }
            val status = JSONObject(InstallProgress.json())
            assertTrue("the second restore's cut is not reported: $status", status.optJSONObject("result")?.optBoolean("interrupted") == true)
            InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)
        }
    }

    private fun restoreExecutor(
        fixture: PaneldServerHttpFixture,
        capabilities: () -> Capabilities,
        persist: () -> Boolean,
        onReconfigure: () -> Unit,
        onLiveRead: () -> Unit = {},
        onTransactionRead: () -> Unit = {},
        profileAdmin: ProfileAdmin? = null,
        config: io.panelassistant.android.Config = fixture.config,
        calibrations: ProximityCalibrationCustody = io.panelassistant.android.persistence.CatalogProximityCalibrationCustody(fixture.context),
        onDurableStateRestored: () -> Unit = {},
        onWakeWordsChanged: () -> Unit = { error("No wake word payload") },
        setEntityLearningEnabled: (Boolean) -> Boolean = { true },
        applySetting: (String, String) -> LiveSettingRequestOutcome = { _, _ -> LiveSettingRequestOutcome.APPLIED },
    ): RestoreExecutor {
        val values = ConfigValueProjection(
            config = config,
            configLiveValues = { onLiveRead(); emptyMap() },
            renderedLiveValues = { error("No page render") },
            pendingLiveSettings = { emptyMap() },
            stalledLiveSettings = { emptySet() },
            proximityJson = { error("No page render") },
            powerSafetyJson = { error("No page render") },
            haAreaCatalogJson = { error("No page render") },
        )
        val renderer = RendererPreparationCoordinator(
            builtinPackage = "builtin",
            state = { RendererPreparationState("builtin", "") },
            borrow = { BorrowedRendererSettings("http://ha.test", "", "", 0, "", null) },
            persist = { persist() },
        )
        val system = SystemController(object : SystemEnv {
            override val ownPackage = "io.github.maxlyth.hapaneld"
            override fun isInstalled(pkg: String) = false
            override fun launchComponent(pkg: String): String? = error("No launch after failed preparation")
            override fun homeActivities(): List<ActivityRef> = error("No HOME after failed preparation")
            override fun defaultHome(): ActivityRef? = error("No HOME after failed preparation")
            override fun directStart(component: String) = error("No launch after failed preparation")
        })
        return AcceptedConfigTransaction.restoreExecutor(
            appContext = fixture.context,
            config = config,
            capabilities = capabilities,
            transaction = {
                onTransactionRead()
                AcceptedConfigTransaction(
                    config = config,
                    revisions = RevisionStore(fixture.directory),
                    rendererPreparation = renderer,
                    system = system,
                    values = values,
                    applySetting = applySetting,
                    onEntityTargetChanged = {},
                    setEntityLearningEnabled = setEntityLearningEnabled,
                    effectiveDashboardIsBuiltin = { false },
                    requestTameReconcileAfterCommit = { true },
                    snapInvalidate = {},
                    onReconfigure = { onReconfigure() },
                )
            },
            restoreCompanion = { error("No Companion payload") },
            profileAdmin = profileAdmin,
            onProfileRestart = { true },
            onProfileRestartAbort = { true },
            calibrations = calibrations,
            onDurableStateRestored = onDurableStateRestored,
            onWakeWordsChanged = onWakeWordsChanged,
        )
    }

    private suspend fun checkRendererFailure(supersede: Boolean) {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Restore contract panel")
            var liveReads = 0
            var transactionReads = 0
            var rendererAttempts = 0
            val executor = restoreExecutor(
                fixture,
                capabilities = { Capabilities(networkAdb = true) },
                persist = {
                    rendererAttempts++
                    assertEquals("restored-panel", config.panelId)
                    false
                },
                onReconfigure = { if (supersede) config.setPanelId("newer-panel") },
                onLiveRead = { liveReads++ },
                onTransactionRead = { transactionReads++ },
            )
            assertEquals(0, transactionReads)
            assertEquals(0, liveReads)
            config.setPanelId("execution-time-panel")
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("panel_id" to "restored-panel"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                assertEquals(1, rendererAttempts)
                assertTrue(liveReads > 0)
                assertEquals(if (supersede) "newer-panel" else "execution-time-panel", config.panelId)
                assertEquals(if (supersede) "partial" else "failed", result.getString("status"))
                assertEquals(
                    if (supersede) "rollback_failed" else "rolled_back",
                    result.getJSONObject("config").getString("status"),
                )
                assertFalse(InstallProgress.running)
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }
}
