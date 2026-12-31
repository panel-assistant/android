package io.panelassistant.android.http

import android.content.ContentResolver
import io.panelassistant.android.Config
import io.panelassistant.android.HA_SIGN_IN_KEYS
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.commitHaConnectionRecord
import io.panelassistant.android.commitPanelLocalAccount
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.device.profile.*
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.haConnectionRecord
import io.panelassistant.android.haUrl
import io.panelassistant.android.panelAssistantDiscoveryId
import io.panelassistant.android.panelassistant.PanelLocalAccountCutoverTest.Endpoint
import io.panelassistant.android.panelassistant.PanelLocalAccountCutoverTest.TestTls
import io.panelassistant.android.persistence.BackupIdentity
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.security.HaServerTrust
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.setHaClientId
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.setHaTokenExpiry
import io.panelassistant.android.stableOwner
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Backups through the same restore transaction and exporter used by the Install page. */
class LegacyBackupRoundTripTest {
    @Test fun legacySettingsAndProfileSurviveRestoreExportAndFreshRestore() = roundTrip(false)
    @Test fun legacyCompanionBytesSurviveRestoreExportAndFreshRestore() = roundTrip(true)

    @Test fun fullBackupRestoresManagedSignInWithHttpsRequirement() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, checkHttpArchive = true)

    @Test fun oldManagedBackupWithARefreshTokenKeepsTheLiveSignIn() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, legacyManagedArchive = true)

    @Test fun fullBackupRestoresUnmanagedSignInWithHttpCompatibility() =
        signInRoundTrip(managedSource = false, keepLiveSignIn = false, sameInstallation = false)

    @Test fun fullBackupFromFactoryClonePreservesLiveManagedSignIn() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, sameInstallation = false,
            carryPanelState = true, warning = "managed Home Assistant sign-in was skipped")

    @Test fun matchingPanelNameWithoutInstallationProofDoesNotRestoreManagedSignIn() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, omitInstallationProof = true,
            warning = "managed Home Assistant sign-in was skipped")

    @Test fun sameInstallationWithoutMatchingLiveCorePreservesLiveSignIn() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, liveInstance = "d".repeat(32),
            warning = "managed Home Assistant sign-in was skipped")

    @Test fun sameInstallationWithoutMatchingLiveUserPreservesLiveSignIn() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, liveUser = "e".repeat(32),
            warning = "managed Home Assistant sign-in was skipped")

    @Test fun sameInstallationRejectsSupersededManagedGrant() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, liveRefresh = "reissued-managed-refresh",
            warning = "managed Home Assistant sign-in was skipped")

    @Test fun sameInstallationRestoreKeepsSelectedHttpsPeerAndLearnedEntry() {
        val tls = TestTls()
        Endpoint(tls).use { configured ->
            Endpoint(tls).use { peer ->
                configured.tokenStatus = HttpStatusCode.Forbidden
                signInRoundTrip(managedSource = true, keepLiveSignIn = true, sourceOrigin = configured.url,
                    targetOrigin = configured.url, selectedPeer = peer.url) { restored ->
                    val session = HaCredentialManager.resolve(restored, force = true, tls = peer.trust)
                    assertEquals(peer.url, session.route?.url)
                    assertNotNull(session.session)
                    assertEquals(
                        listOf("refresh_token" to "source-managed-refresh", "client_id" to "${configured.url}/"),
                        peer.tokenArguments.single(),
                    )
                    assertTrue(configured.tokenArguments.isEmpty())
                }
            }
        }
    }

    @Test fun ordinaryPreHandoffBackupPreservesLiveManagedSignIn() =
        signInRoundTrip(managedSource = false, keepLiveSignIn = true, managedTarget = true,
            targetOrigin = "https://new-origin.test",
            warning = "The panel's managed Home Assistant sign-in was kept")

    @Test fun anExpiredBackupSignInKeepsTheLiveOneAndSaysSo() =
        signInRoundTrip(managedSource = false, keepLiveSignIn = true, sourceExpiry = 1L, warning = "had expired")

    @Test fun aBackupWithoutASignInKeepsTheLiveOneAndNamesNoExpiry() =
        signInRoundTrip(managedSource = false, keepLiveSignIn = true, sourceSignedIn = false)

    @Test fun lanRestoreKeepsCertificateAtTheRetainedManagedAddress() {
        val key = HaServerTrust.SETTING_KEY
        fun certificate(name: String): String = HaServerTrust.toPem(HaServerTrust.parsePem(
            checkNotNull(javaClass.getResource("/ha-server-trust/$name.pem")).readText(),
        ))
        val currentCertificate = certificate("selfA")
        val archivedCertificate = certificate("selfB")
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            seedSignIn(config, "https://current-ha.test", "live", 4_102_444_800L, managed = true)
            config.setRaw(requireNotNull(SettingsRegistry.spec(key)), currentCertificate)
            val currentSignIn = config.haAuthSnapshot()
            val preferences = TransientProfilePreferences()
            for (withCertificate in listOf(false, true)) {
                val settings = JSONObject().put("ha_url", "https://archived-ha.test")
                    .put("friendly_name", "Restored name")
                if (withCertificate) settings.put(key, archivedCertificate)
                val backup = JSONObject().put("kind", "ha-paneld-backup")
                    .put("schema", SettingsRegistry.SCHEMA).put("config", settings)
                val result = restore(
                    fixture, registry(fixture, preferences), preferences, backupArchive(backup.toString()), mutableMapOf(),
                    peerAddress = "192.168.50.20", expectPartialConfig = withCertificate,
                )
                assertEquals("Restored name", config.friendlyName)
                assertEquals(currentSignIn, config.haAuthSnapshot())
                assertTrue("The live HA address lost its trusted certificate (archive includes one: $withCertificate)",
                    config.stringPref(key) == currentCertificate)
                assertEquals(withCertificate, result.getJSONObject("config").getString("detail").contains("Home Assistant certificate:"))
            }
        }
    }

    @Test fun sameInstallationWithoutLiveManagedAnchorPreservesLiveSignIn() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, managedTarget = false,
            warning = "managed Home Assistant sign-in was skipped")

    @Test fun sameInstallationRejectsAnotherHttpsOriginDespiteMatchingArchivedCore() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, targetOrigin = "https://other-ha.test",
            warning = "managed Home Assistant sign-in was skipped")

    @Test fun managedRestoreKeepsNewerLiveAccessTokenWhenArchivedAccessTokenHasExpired() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, sourceExpiry = 1L)

    @Test fun failedFullBackupRestoresPriorManagedSignInWithHttpsRequirement() =
        signInRoundTrip(managedSource = true, keepLiveSignIn = true, rollback = true)

    @Test fun failedOrdinaryBackupRestoresPriorSignIn() =
        signInRoundTrip(managedSource = false, keepLiveSignIn = false, rollback = true, targetOrigin = "https://previous-ha.test")

    @Test fun failedOrdinaryBackupDoesNotUndoANewerManagedSignIn() =
        signInRoundTrip(managedSource = false, keepLiveSignIn = false, rollback = true, targetOrigin = "https://previous-ha.test",
            cutoverDuringRestore = true)

    private val companionPackage = "io.homeassistant.companion.android.minimal"
    private val companionPath = "databases/HomeAssistantDB"
    private val companionBytes = "representative companion bytes".toByteArray()
    private val factoryId = "9774d56d682e549c"
    private val facts = DeviceFacts("test-panel", "test-device", "fw-1")
    private val importedYaml = ProfileYaml.serialize(testProfileDocument(id = "community.backup.panel", facts = facts))
    private val importedRef = ProfileRef("community.backup.panel", ProfileYaml.sha256(importedYaml))
    private val profileBackup = ProfileBackup(
        revisions = listOf(ProfileBackupRevision(importedRef, importedYaml)),
        selection = ProfileSelection.Pinned(importedRef), active = importedRef, lastKnownGood = null,
    )

    private fun signInRoundTrip(
        managedSource: Boolean,
        keepLiveSignIn: Boolean,
        rollback: Boolean = false,
        sameInstallation: Boolean = true,
        omitInstallationProof: Boolean = false,
        sourceOrigin: String = "https://ha.test",
        targetOrigin: String = sourceOrigin,
        sourceExpiry: Long = 4_102_444_800L,
        targetExpiry: Long = 4_102_444_800L,
        liveInstance: String = "a".repeat(32),
        liveUser: String = "c".repeat(32),
        managedTarget: Boolean = managedSource,
        liveRefresh: String = "source-managed-refresh",
        selectedPeer: String? = null,
        carryPanelState: Boolean = false,
        checkHttpArchive: Boolean = false,
        legacyManagedArchive: Boolean = false,
        warning: String? = null,
        cutoverDuringRestore: Boolean = false,
        sourceSignedIn: Boolean = true,
        afterRestore: (Config) -> Unit = {},
    ) {
        PaneldServerHttpFixture().use { fixture ->
            val writer = Executors.newSingleThreadExecutor()
            try {
                val source = fixture.config
                val sourceUid = source.ensureDeviceUid { "original-installation" }
                source.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Backup source")
                if (sourceSignedIn) seedSignIn(source, sourceOrigin, "source", sourceExpiry, managedSource)
                else assertTrue(source.setHaConnection(sourceOrigin, null))
                val builder = fixture.backupBuilder(
                    wakeWords = null,
                    exportState = {
                        buildList {
                            if (carryPanelState) add(ConfigVault.StateRow("controller-state", "fixture", "string", "source", 1L))
                            if (checkHttpArchive) {
                                add(ConfigVault.StateRow("config", "ha_refresh_token", "string", "source-managed-refresh", 1L))
                                add(ConfigVault.StateRow("config", "ha_token", "string", "source-managed-access", 1L))
                            }
                        }
                    },
                    effectiveValue = { spec, live -> effectiveSettingValue(source, spec, live) },
                )
                val database = File(fixture.directory, "restored.sqlite")
                fun openTarget() = Config(SqliteStatePreferences(JdbcStatePersistence(database), writer))
                val target = openTarget()
                Config::class.java.getDeclaredField("contentResolver").apply {
                    isAccessible = true
                    set(target, object : ContentResolver(null) {})
                }
                target.setPanelId(if (sameInstallation && !omitInstallationProof) "renamed-panel" else source.panelId)
                val targetUid = target.ensureDeviceUid { if (sameInstallation) sourceUid else "factory-clone-installation" }
                assertEquals(sameInstallation, sourceUid == targetUid)
                fun factoryLink(uid: String) = panelAssistantDiscoveryHealthToken(uid, factoryId)
                    .substringAfter(" legacy_did=").substringBefore(' ')
                assertTrue(factoryLink(sourceUid).isNotEmpty())
                assertEquals(factoryLink(sourceUid), factoryLink(targetUid))
                if (managedSource || keepLiveSignIn || rollback) {
                    seedSignIn(target, targetOrigin, "live", targetExpiry, managedTarget, liveInstance, liveUser, liveRefresh)
                }
                if (selectedPeer != null) {
                    val canonical = HaConnectionRoutes.current(target)
                    val advertised = HaConnectionAdvertisement(liveInstance, liveUser, listOf(targetOrigin, selectedPeer))
                    assertTrue(HaConnectionRoutes.learn(target, canonical, advertised, "entry-at-live-origin"))
                    val peer = JSONObject(target.haConnectionRecord()).put("selected", selectedPeer)
                    assertTrue(target.commitHaConnectionRecord(canonical, peer.toString(), changedRoute = true))
                    assertEquals(selectedPeer, HaConnectionRoutes.current(target).url)
                }
                val archived = source.haAuthSnapshot()
                var expected = if (keepLiveSignIn || rollback) target.haAuthSnapshot() else archived
                val beforeFailure = if (managedSource) expected else archived
                var forwardSignInCommitted = false
                val preferences = TransientProfilePreferences()
                val bytes = if (checkHttpArchive) {
                    managedHttpBackup(fixture, builder)
                } else {
                    builder.build(CompanionBackupRequest.EXCLUDED, "").use { archive ->
                        archiveForFactoryImage(
                            archive.file, omitInstallationProof, archived.takeIf { legacyManagedArchive },
                        )
                    }
                }
                val result = restore(
                    fixture, registry(fixture, preferences), preferences, bytes, mutableMapOf(),
                    config = target,
                    failAfterCommit = if (rollback) ({
                        forwardSignInCommitted = openTarget().haAuthSnapshot() == beforeFailure
                        if (cutoverDuringRestore) {
                            seedSignIn(target, sourceOrigin, "cutover", targetExpiry, managed = true)
                            expected = target.haAuthSnapshot()
                        }
                    }) else null,
                    rollbackSuperseded = cutoverDuringRestore,
                    expectedSkippedState = if (carryPanelState) 1 else 0,
                )
                if (rollback) assertTrue("Backup sign-in must be durable before injecting failure", forwardSignInCommitted)
                val reopened = openTarget()
                assertEquals(targetUid, reopened.deviceUid)
                assertEquals(expected, reopened.haAuthSnapshot())
                val detail = result.getJSONObject("config").optString("detail")
                if (warning != null) {
                    assertTrue(detail, detail.contains(warning))
                } else {
                    assertFalse(detail, detail.contains("sign-in was skipped") || detail.contains("had expired"))
                }
                assertEquals(if (rollback && !cutoverDuringRestore) "Before" else "Backup source", reopened.friendlyName)
                if (expected.url.isEmpty()) return@use
                assertEquals(selectedPeer ?: expected.url, HaConnectionRoutes.current(reopened).url)
                if (selectedPeer != null) {
                    assertEquals("entry-at-live-origin", HaConnectionRoutes.panelAssistantEntryId(reopened))
                }
                val managed = cutoverDuringRestore || (if (keepLiveSignIn || rollback) managedTarget else managedSource)
                val anchor = HaConnectionRoutes.managedAccountConnection(reopened, reopened.haAuthSnapshot().stableOwner())
                if (managed) {
                    assertEquals(liveInstance, anchor?.instanceId)
                    assertEquals(liveUser, anchor?.userId)
                    if (selectedPeer != null) assertTrue(anchor?.urls?.contains(selectedPeer) == true)
                } else assertNull(anchor)
                afterRestore(reopened)
                val signIn = reopened.haAuthSnapshot()
                val http = expected.url.replaceFirst("https://", "http://")
                assertTrue(reopened.setHaConnection(http, null))
                assertEquals(signIn.copy(url = http), reopened.haAuthSnapshot())
                if (managed) {
                    assertNull("Managed sign-in must have no HTTP route", HaConnectionRoutes.resolve(reopened).route)
                } else {
                    assertEquals(http, HaConnectionRoutes.resolve(reopened).route?.url)
                }
            } finally {
                writer.shutdown()
                if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                    writer.shutdownNow()
                    error("SQLite fixture writer did not stop")
                }
            }
        }
    }

    private fun managedHttpBackup(fixture: PaneldServerHttpFixture, builder: PanelBackupBuilder): ByteArray {
        var bytes = ByteArray(0)
        val scope = CoroutineScope(SupervisorJob())
        try {
            testApplication {
                application {
                    routing {
                        controlPlaneRoutes(controlPlaneDependencies(
                            fixture.context, fixture.config, scope, fixture.pending,
                            playAudio = { error("Backup must not play audio") },
                            onInstallComponent = { _, _, _ -> error("Backup must not install a component") },
                            buildBackupArtifact = builder::build,
                            streamableBackup = builder::streamable,
                        ))
                    }
                }
                val response = client.post("/api/v1/backup") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("allow_plaintext=1&include_companion=0")
                }
                assertEquals(HttpStatusCode.OK, response.status)
                bytes = response.bodyAsBytes()
            }
        } finally {
            scope.cancel()
        }
        val entries = java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
        }
        val manifest = JSONObject(entries.getValue(PanelBackup.MANIFEST_ENTRY).decodeToString())
        assertEquals(
            HaConnectionRoutes.refreshFingerprint("source-managed-refresh"),
            manifest.getJSONObject("ha_sign_in").getString("managed_refresh_hash"),
        )
        assertFalse("Managed sign-in credentials must be absent from the settings projection",
            HA_SIGN_IN_KEYS.any(manifest.getJSONObject("config")::has))
        val state = entries[STATE_BACKUP_ENTRY]?.let { requireNotNull(ConfigVault.decode(it.decodeToString())) }
        assertFalse("Managed sign-in credentials must be absent from app_state",
            state?.rows.orEmpty().any { it.namespace == "config" && it.key in HA_SIGN_IN_KEYS })
        return bytes
    }

    // Older exporters included the same factory link both installed apps report to Core. The
    // archive carries that valid link even in the case where the installed random identity differs.
    private fun archiveForFactoryImage(
        file: File, omitInstallationProof: Boolean, legacySignIn: HaAuthSnapshot? = null,
    ): ByteArray = ZipFile(file).use { zip ->
        val manifestEntry = zip.getEntry(PanelBackup.MANIFEST_ENTRY)
        val manifest = JSONObject(zip.getInputStream(manifestEntry).use { it.reader().readText() })
            .put("legacy_did", panelAssistantDiscoveryId(factoryId))
        if (omitInstallationProof) manifest.remove(BackupIdentity.DISCOVERY_ID_KEY)
        legacySignIn?.let {
            manifest.getJSONObject("config").put("ha_token", it.accessToken).put("ha_refresh_token", it.refreshToken)
        }
        val entries = zip.entries().asSequence().filter { it.name != PanelBackup.MANIFEST_ENTRY }.map { entry ->
            entry.name to zip.getInputStream(entry).use { it.readBytes() }
        }.toList()
        ByteArrayOutputStream().also { PanelBackup.writeArchiveBytes(it, manifest.toString(), entries) }.toByteArray()
    }

    private fun seedSignIn(
        config: Config, origin: String, label: String, expiry: Long, managed: Boolean,
        instance: String = "a".repeat(32), user: String = "c".repeat(32),
        managedRefresh: String = "$label-managed-refresh",
    ) {
        assertTrue(config.setHaConnection(origin, "$label-access"))
        config.setHaRefreshToken("$label-refresh")
        config.setHaClientId("$origin/")
        config.setHaTokenExpiry(expiry)
        if (!managed) return
        assertTrue(HaConnectionRoutes.learn(
            config, HaConnectionRoutes.current(config),
            HaConnectionAdvertisement(instance, "b".repeat(32), listOf(origin)),
        ))
        assertTrue(config.commitPanelLocalAccount(
            HaConnectionRoutes.current(config),
            config.haAuthSnapshot().copy(accessToken = "$label-managed-access", refreshToken = managedRefresh),
            instance, user,
        ) { true })
    }

    private fun roundTrip(includeCompanion: Boolean) {
        // A backup of a 1.0 pre-release, with non-default durable values.
        val catalog = profileBackup.toJson().toString().toByteArray()
        val filterIds = "light.kitchen".toByteArray()
        val overrides = "+light.kitchen\n-switch.porch".toByteArray()
        val older = JSONObject().put("kind", "ha-paneld-backup").put("schema", 15)
            .put("panel_id", "source")
            .put("config", JSONObject().put("friendly_name", "Recovered kitchen").put("ha_url", "http://ha.test"))
            .put("profiles", JSONObject().put("entry", PROFILE_BACKUP_ENTRY).put("size", catalog.size))
            .put("entity_state", JSONObject()
                .put("instance_key", "ha-instance").put("instance_origin", "http://ha.test")
                .put("instance_uuid", "instance-uuid").put("dashboard_path", "/lovelace/home")
                .put("filter_ids_entry", ENTITY_FILTER_BACKUP_ENTRY).put("filter_ids_size", filterIds.size)
                .put("filter_enabled", true)
                .put("filter_owner", "ha-instance|/lovelace/home").put("learning_applied", true)
                .put("applied_owner", "ha-instance|/lovelace/home")
                .put("overrides_entry", ENTITY_OVERRIDES_BACKUP_ENTRY).put("overrides_size", overrides.size)
                .put("override_owner", "ha-instance|/lovelace/home"))
        val entries = mutableListOf(PROFILE_BACKUP_ENTRY to catalog, ENTITY_FILTER_BACKUP_ENTRY to filterIds,
            ENTITY_OVERRIDES_BACKUP_ENTRY to overrides)
        if (includeCompanion) {
            older.put("companion", JSONObject().put("pkg", companionPackage)
                .put("files", JSONArray().put(JSONObject().put("rel", companionPath)
                    .put("entry", "companion/0").put("size", companionBytes.size))))
            entries += "companion/0" to companionBytes
        }
        PaneldServerHttpFixture().use { first ->
            val preferences = TransientProfilePreferences()
            val firstProfiles = registry(first, preferences)
            firstProfiles.resolveForStartup()
            assertTrue(firstProfiles.markResolvedStartupHealthy())
            val restoredBytes = mutableMapOf<String, ByteArray>()
            restore(first, firstProfiles, preferences, backupArchive(older.toString(), *entries.toTypedArray()), restoredBytes)
            assertRecovered(first, registry(first, preferences), restoredBytes, includeCompanion)
            val builder = first.backupBuilder(
                wakeWords = null, profileAdmin = registry(first, preferences), exportState = { emptyList() },
                captureCompanion = {
                    assertTrue(restoredBytes.containsKey(companionPath))
                    val file = File.createTempFile("captured-", ".payload", first.directory)
                    file.writeBytes(restoredBytes.getValue(companionPath))
                    CapturedCompanion(companionPackage, listOf(CapturedCompanionFile(companionPath, file)),
                        java.io.Closeable { file.delete() })
                },
                effectiveValue = { spec, live -> effectiveSettingValue(first.config, spec, live) },
            )
            val request = if (includeCompanion) CompanionBackupRequest.REQUIRED else CompanionBackupRequest.EXCLUDED
            builder.build(request, "").use { current ->
                assertEquals("zip", current.extension)
                val text = PanelBackup.readManifest(current.file, 1024 * 1024)
                assertNotNull("The normal export must be a readable current archive", text)
                val manifest = JSONObject(text!!)
                assertEquals(SettingsRegistry.SCHEMA, manifest.optInt("schema"))
                assertEquals("Recovered kitchen", manifest.getJSONObject("config").optString("friendly_name"))
                assertTrue("The current export must retain imported profiles", manifest.has("profiles"))
                assertTrue(manifest.getJSONObject("profiles").has("entry"))
                if (includeCompanion) {
                    val file = manifest.getJSONObject("companion").getJSONArray("files").getJSONObject(0)
                    assertTrue(file.has("entry"))
                    assertEquals(companionBytes.size.toLong(), file.optLong("size"))
                }
                PaneldServerHttpFixture().use { second ->
                    val freshPreferences = TransientProfilePreferences()
                    second.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Fresh target")
                    assertNotEquals("Recovered kitchen", second.config.friendlyName)
                    val secondProfiles = registry(second, freshPreferences)
                    assertTrue(secondProfiles.exportBackup().revisions.isEmpty())
                    secondProfiles.resolveForStartup()
                    assertTrue(secondProfiles.markResolvedStartupHealthy())
                    val appliedBytes = mutableMapOf<String, ByteArray>()
                    restore(second, secondProfiles, freshPreferences, current.file.readBytes(), appliedBytes)
                    assertRecovered(second, registry(second, freshPreferences), appliedBytes, includeCompanion)
                }
            }
        }
    }

    private fun assertRecovered(
        fixture: PaneldServerHttpFixture, profiles: RuntimeProfileRegistry,
        companion: Map<String, ByteArray>, included: Boolean,
    ) {
        assertEquals("Recovered kitchen", fixture.config.friendlyName)
        assertEquals("http://ha.test", fixture.config.haUrl)
        val entity = fixture.config.dashboardEntityBackupState()
        assertEquals("light.kitchen", entity.filterIds)
        assertEquals("+light.kitchen\n-switch.porch", entity.overrides)
        assertEquals("ha-instance|/lovelace/home", entity.overrideOwner)
        assertEquals("instance-uuid", entity.instanceUuid)
        assertEquals(ProfileSelection.Pinned(importedRef), profiles.status().selection)
        assertEquals(importedRef, profiles.status().active?.ref)
        assertTrue(profiles.exportBackup().revisions.any { it.ref == importedRef && it.rawYaml == importedYaml })
        if (included) assertArrayEquals(companionBytes, companion[companionPath]) else assertTrue(companion.isEmpty())
    }

    private fun registry(fixture: PaneldServerHttpFixture, preferences: ProfilePreferences) = RuntimeProfileRegistry(
        filesDir = File(fixture.directory, "profiles"), preferences = preferences,
        bundledLoader = { mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))) },
        facts = facts, coreVersion = "1.0.0", clock = { 1000L },
    )

    private fun restore(
        fixture: PaneldServerHttpFixture, profiles: RuntimeProfileRegistry, preferences: ProfilePreferences,
        bytes: ByteArray, companion: MutableMap<String, ByteArray>,
        config: Config = fixture.config,
        failAfterCommit: (() -> Unit)? = null,
        expectedSkippedState: Int = 0,
        rollbackSuperseded: Boolean = false,
        peerAddress: String? = null,
        expectPartialConfig: Boolean = false,
    ): JSONObject {
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default +
            kotlinx.coroutines.CoroutineExceptionHandler { _, error -> failure.set(error) })
        config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val values = ConfigValueProjection(config, { emptyMap() }, { emptyMap() }, { emptyMap() },
            { emptySet() }, { "{}" }, { "{}" }, { "{}" })
        val renderer = RendererPreparationCoordinator(
            builtinPackage = "builtin", state = { RendererPreparationState("builtin", config.haUrl) },
            borrow = { null }, persist = { error("No Companion login to borrow in this fixture") },
        )
        val system = SystemController(object : SystemEnv {
            override val ownPackage = "io.github.maxlyth.hapaneld"
            override fun isInstalled(pkg: String) = false
            override fun launchComponent(pkg: String): String? = null
            override fun homeActivities(): List<ActivityRef> = emptyList()
            override fun defaultHome(): ActivityRef? = null
            override fun directStart(component: String) = false
        })
        val capabilities = { Capabilities(networkAdb = true, hasProximity = true, canControlBootChime = true,
            microphone = io.panelassistant.android.audio.MicrophonePresence.PROVEN) }
        var pendingFailure = failAfterCommit
        val executor = AcceptedConfigTransaction.restoreExecutor(
            appContext = fixture.context, config = config, capabilities = capabilities,
            transaction = { AcceptedConfigTransaction(
                config = config, revisions = RevisionStore(fixture.directory), rendererPreparation = renderer,
                system = system, values = values, applySetting = { _, _ -> LiveSettingRequestOutcome.APPLIED },
                onEntityTargetChanged = {}, setEntityLearningEnabled = { true }, effectiveDashboardIsBuiltin = { false },
                requestTameReconcileAfterCommit = { true }, snapInvalidate = {},
                onReconfigure = {
                    pendingFailure?.let { observeCommit ->
                        pendingFailure = null
                        observeCommit()
                        error("Injected late restore failure")
                    }
                },
            ) },
            restoreCompanion = { plan ->
                assertEquals(companionPackage, plan.packageName)
                plan.files.forEach { companion[it.relativePath] = it.file.readBytes() }
                CompanionApplyResult(true, InstallProgress.ComponentResult(InstallProgress.Outcome.SUCCEEDED, plan.files.size))
            },
            profileAdmin = profiles,
            onProfileRestart = {
                val restarted = registry(fixture, preferences)
                val resolved = restarted.resolveForStartup()
                assertEquals(importedRef, resolved.summary.ref)
                assertNotNull(resolved.activationGeneration)
                assertTrue(restarted.markActivationHealthy(resolved.activationGeneration!!))
                true
            },
            onProfileRestartAbort = { error("Successful profile restore must not abort") },
            onDurableStateRestored = {}, onWakeWordsChanged = {},
        )
        val route = RestoreRoutes(
            cacheDir = fixture.directory, config = config, reader = BackupArchiveReader(fixture.directory) { setOf(companionPackage) },
            profileAdmin = profiles, ensureCompanionHelper = { true }, companionHelperReady = { true },
            capabilities = capabilities, scope = scope, executor = executor, wakeWords = null,
        )
        var operationResult = JSONObject()
        try {
            testApplication {
                application {
                    if (peerAddress != null) intercept(ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = peerAddress
                    }
                    routing { post("/api/v1/restore") { route.handle(call.op()) } }
                }
                val response = client.post("/api/v1/restore") { setBody(bytes) }
                val body = response.bodyAsText()
                assertEquals(body, HttpStatusCode.OK, response.status)
                assertEquals(body, "started", JSONObject(body).optString("status"))
                withTimeout(5_000) { while (InstallProgress.running) delay(10) }
                assertNull(failure.get()?.stackTraceToString(), failure.get())
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                operationResult = result
                if (failAfterCommit == null) {
                    val expectedStatus = if (expectedSkippedState > 0 || expectPartialConfig) "partial" else "succeeded"
                    assertEquals(status.toString(), expectedStatus, result.optString("status"))
                    if (expectedSkippedState > 0) {
                        val state = result.getJSONObject("state")
                        assertEquals("skipped", state.optString("status"))
                        assertEquals("admitted=0; skipped=$expectedSkippedState; failed=0", state.optString("detail"))
                    }
                } else if (rollbackSuperseded) {
                    assertEquals(status.toString(), "partial", result.optString("status"))
                    assertEquals(status.toString(), "rollback_failed", result.optJSONObject("rollback")?.optString("status"))
                } else {
                    assertEquals(status.toString(), "failed", result.optString("status"))
                    assertEquals(status.toString(), "rolled_back", result.optJSONObject("rollback")?.optString("status"))
                }
            }
        } finally { scope.cancel() }
        return operationResult
    }

    private val generic = ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))
    private fun stock(id: String, model: String) = ProfileYaml.serialize(
        testProfileDocument(id = id, facts = DeviceFacts(model, "device", "fw-1"))
            .copy(identity = ProfileIdentity(manufacturer = "Vendor", model = model)))
    private val oldPanelYaml = stock("vendor.old-panel", "old-panel")
    private val oldPanelRef = ProfileRef("vendor.old-panel", ProfileYaml.sha256(oldPanelYaml))

    private fun stockRegistry(directory: File, model: String, preferences: ProfilePreferences) = RuntimeProfileRegistry(
        filesDir = directory, preferences = preferences,
        bundledLoader = { mapOf("generic.yaml" to generic, "old.yaml" to oldPanelYaml,
            "new.yaml" to stock("vendor.new-panel", "new-panel")) },
        facts = DeviceFacts(model, "device", "fw-1"), coreVersion = "1.0.0", clock = { 1000L },
    )

    private fun handPicked(discoveryId: String?, yaml: String? = null): ByteArray {
        val ref = yaml?.let { ProfileRef("community.old-panel", ProfileYaml.sha256(it)) } ?: oldPanelRef
        val catalog = ProfileBackup(revisions = listOfNotNull(yaml?.let { ProfileBackupRevision(ref, it) }),
            selection = ProfileSelection.Pinned(ref), active = ref, lastKnownGood = null).toJson().toString().toByteArray()
        val manifest = JSONObject().put("kind", "ha-paneld-backup").put("schema", 15)
            .put("config", JSONObject().put("friendly_name", "Recovered kitchen"))
            .put("profiles", JSONObject().put("entry", PROFILE_BACKUP_ENTRY).put("size", catalog.size))
        discoveryId?.let { manifest.put(BackupIdentity.DISCOVERY_ID_KEY, it) }
        return backupArchive(manifest.toString(), PROFILE_BACKUP_ENTRY to catalog)
    }

    @Test fun anotherModelsHandPickedProfileRestoresAsAutomatic() {
        PaneldServerHttpFixture().use { fixture ->
            val preferences = TransientProfilePreferences()
            val profiles = stockRegistry(File(fixture.directory, "profiles"), "new-panel", preferences)
            assertEquals("vendor.new-panel", profiles.resolveForStartup().profile.id)
            assertTrue(profiles.markResolvedStartupHealthy())
            restore(fixture, profiles, preferences, handPicked(null), mutableMapOf())
            assertEquals("Recovered kitchen", fixture.config.friendlyName)
            assertEquals(ProfileSelection.Auto, profiles.status().selection)
            val next = stockRegistry(File(fixture.directory, "profiles"), "new-panel", preferences)
            assertEquals("vendor.new-panel", next.resolveForStartup().profile.id)
        }
    }

    @Test fun aHandPickedProfileIsKeptForTheSamePanelAndForAPanelNoProfileMatches() {
        assertTrue(previewSwitchesProfile("new-panel", samePanel = true))
        assertTrue(previewSwitchesProfile("unknown-panel", samePanel = false))
        assertFalse(previewSwitchesProfile("new-panel", samePanel = false))
    }

    @Test fun anotherModelsImportedProfileIsNotSelectedEvenWhenNoProfileMatches() {
        val yaml = stock("community.old-panel", "old-panel")
        assertTrue(previewSwitchesProfile("old-panel", samePanel = false, yaml))
        assertFalse(previewSwitchesProfile("unknown-panel", samePanel = false, yaml))
    }

    private fun previewSwitchesProfile(model: String, samePanel: Boolean, yaml: String? = null): Boolean {
        PaneldServerHttpFixture().use { fixture ->
            var switches = false
            val uid = fixture.config.ensureDeviceUid { "this-installation" }
            val profiles = stockRegistry(File(fixture.directory, "profiles"), model, TransientProfilePreferences())
            testApplication {
                application {
                    fixture.mount(this)
                    PaneldServer::class.java.getDeclaredField("profileAdmin")
                        .apply { isAccessible = true }.set(fixture.server, profiles)
                }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    setBody(handPicked(if (samePanel) panelAssistantDiscoveryId(uid) else null, yaml))
                }
                val body = response.bodyAsText()
                assertEquals(body, HttpStatusCode.OK, response.status)
                switches = JSONObject(body).getBoolean("profile_restart_required")
            }
            return switches
        }
    }
}
