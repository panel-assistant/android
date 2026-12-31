package io.panelassistant.android.http

import io.panelassistant.android.device.profile.ProfileActivationPhase
import io.panelassistant.android.device.profile.ProfileActivationState
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.device.profile.ProfileBackup
import io.panelassistant.android.device.profile.ProfileBackupRestoreOutcome
import io.panelassistant.android.device.profile.ProfileBackupRestorePlan
import io.panelassistant.android.device.profile.ProfileBackupRestoreResult
import io.panelassistant.android.device.profile.ProfileRef
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.ProfileStatus

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageReply
import io.panelassistant.android.commitPanelLocalAccount
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.dashboardEntityTargetKey
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.setDashboardEntityLearningEnabled
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.security.HaServerTrust
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import io.ktor.client.request.post
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.util.InstallProgress
import io.ktor.server.testing.testApplication
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneldServerBackupRestoreRoutesTest {
    @Test fun `LAN restore preview admits only settings for the retained managed sign-in`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val currentUrl = "https://current-ha.test"
            val instance = "a".repeat(32)
            val user = "c".repeat(32)
            val key = HaServerTrust.SETTING_KEY
            fun certificate(name: String): String = HaServerTrust.toPem(HaServerTrust.parsePem(
                checkNotNull(javaClass.getResource("/ha-server-trust/$name.pem")).readText(),
            ))
            val currentCertificate = certificate("selfA")
            assertTrue(config.setHaConnection(currentUrl, "initial-access"))
            assertTrue(HaConnectionRoutes.learn(
                config, HaConnectionRoutes.current(config),
                HaConnectionAdvertisement(instance, "b".repeat(32), listOf(currentUrl)),
            ))
            assertTrue(config.commitPanelLocalAccount(
                HaConnectionRoutes.current(config),
                config.haAuthSnapshot().copy(accessToken = "managed-access", refreshToken = "managed-refresh"),
                instance, user,
            ) { true })
            config.setRaw(requireNotNull(SettingsRegistry.spec(key)), currentCertificate)
            val currentSignIn = config.haAuthSnapshot()
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = "192.168.50.20"
                    }
                    fixture.mount(this)
                }
                for (archivedCertificate in listOf(certificate("selfB"), null)) {
                    val archived = JSONObject().put("ha_url", "https://archived-ha.test")
                        .put("friendly_name", "Restored name")
                    archivedCertificate?.let { archived.put(key, it) }
                    val backup = JSONObject().put("kind", "ha-paneld-backup")
                        .put("schema", SettingsRegistry.SCHEMA).put("config", archived).toString()
                    val response = client.post("/api/v1/restore?dry_run=1") { setBody(backupArchive(backup)) }
                    val body = response.bodyAsText()
                    assertEquals(body, HttpStatusCode.OK, response.status)
                    val preview = JSONObject(body)
                    assertEquals(body, 1, preview.getInt("config_keys"))
                    assertEquals(archivedCertificate != null, preview.getJSONArray("config_skipped").toString().contains(key))
                    assertEquals(currentSignIn, config.haAuthSnapshot())
                    assertTrue(config.stringPref(key) == currentCertificate)
                }
            }
        }
    }

    @Test fun `a full archive cannot select entities for the retained live account in central-only mode`() {
        withFullReadServer { config, fixture ->
            val url = "http://ha.example:8123"
            assertTrue(config.setHaConnection(url, "archive-account"))
            config.setHomeDashboard("/lovelace")
            config.setDashboardEntityLearningEnabled(true)
            val instance = requireNotNull(config.prepareDashboardEntityInstance(url, "/lovelace", "test-ha"))
            fun serve(ids: List<String>) {
                val publication = config.commitServedEntityFilter(
                    instance, ids, EntityFilterProtocol.hash(ids), expectedFirstTarget = config.dashboardEntityTargetKey,
                )
                assertTrue(publication.toString(), publication.changed)
                assertEquals(ids, config.dashboardEntityFilterIds)
            }
            val archivedIds = listOf("sensor.archive_account")
            serve(archivedIds)
            val name = requireNotNull(SettingsRegistry.spec("friendly_name"))
            config.setRaw(name, "Archived name")
            val builder = fixture.backupBuilder(null, config = config, exportState = { emptyList() }) { spec, live ->
                effectiveSettingValue(config, spec, live)
            }
            fun archive() = builder.build(CompanionBackupRequest.EXCLUDED, "").use { it.file.readBytes() }
            val validBackup = archive()
            config.setRaw(requireNotNull(SettingsRegistry.spec("ha_token_expiry")), "1")
            val expiredBackup = archive()

            assertTrue(config.setHaConnection(url, "live-account"))
            config.setRaw(name, "Changed name")
            fixture.enableRestoreCapabilityRefresh()
            testApplication {
                application { fixture.mount(this) }
                suspend fun restore(backup: ByteArray, expectedToken: String) {
                    val response = client.post("/api/v1/restore") { setBody(backup) }
                    val body = response.bodyAsText()
                    assertEquals(body, HttpStatusCode.OK, response.status)
                    assertEquals("started", JSONObject(body).getString("status"))
                    withTimeout(5_000) { while (InstallProgress.running) delay(10) }
                    val progress = InstallProgress.json()
                    assertTrue(progress, JSONObject(progress).optJSONObject("result")?.optString("status")
                        in setOf("succeeded", "partial"))
                    assertEquals("Archived name", config.friendlyName)
                    assertEquals(progress, expectedToken, config.haAuthSnapshot().accessToken)
                }

                restore(expiredBackup, "live-account")
                if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
                    assertFalse(config.dashboardEntityServerManaged)
                    assertTrue(config.dashboardEntityFilterIds.isEmpty())
                    val liveIds = listOf("sensor.live_account")
                    serve(liveIds)
                    restore(expiredBackup, "live-account")
                    assertTrue(config.dashboardEntityServerManaged)
                    assertEquals(liveIds, config.dashboardEntityFilterIds)

                    restore(validBackup, "archive-account")
                    assertFalse(config.dashboardEntityServerManaged)
                    assertTrue(config.dashboardEntityFilterIds.isEmpty())
                } else {
                    assertTrue(config.dashboardEntityServerManaged)
                    assertEquals(archivedIds, config.dashboardEntityFilterIds)
                }
            }
        }
    }

    @Test fun `restoring a rootless panel's own complete backup leaves its REST API off`() = restoreOwnBackup(rooted = false)

    /** The control: the same panel, backup and assertions, with the root that offers every setting in the archive. */
    @Test fun `restoring a rooted panel's own complete backup leaves its REST API off`() = restoreOwnBackup(rooted = true)

    @Test fun restoringOwnBackupOnBareRootlessPanelLeavesRestApiOff() = restoreOwnBackup(
        capabilities = Capabilities(),
        configureBeforeBackup = { config ->
            config.setRaw(requireNotNull(SettingsRegistry.spec("presence_mode")), "home_assistant")
            // Household shared wave gesture on a panel without proximity must not make its own backup partial.
            config.edit { putString("device_local_shared_settings_gestures", """{"wave":"wake"}""") }
        },
        exportedState = listOf(
            // An existing allow_apk_upload=true row (the default, persisted on upgrades from 1.0.3) loses nothing.
            io.panelassistant.android.persistence.ConfigVault.StateRow("config", "allow_apk_upload", "boolean", "1", 1L),
        ),
    )

    @Test fun restoringOwnBackupWithCustomProfileBootChimeDefaultLeavesRestApiOff() = restoreOwnBackup(
        rooted = false,
        configureBeforeBackup = { config ->
            config.attachProfile(object : io.panelassistant.android.device.DeviceProfile by io.panelassistant.android.control.fakeProfile() {
                override val settingDefaults = mapOf("silence_boot_chime" to "false")
            })
        },
        checkDryRun = true,
    )

    @Test fun restoringBackupWithApkUploadEnabledWhenHardenedOffStaysPartial() = withFullReadServer { config, fixture ->
        val capabilities = Capabilities()
        fixture.setProximitySensor(false)
        fixture.enableRestoreCapabilityRefresh(capabilities)
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        activateManagedRestPolicy(config)
        config.setRaw(requireNotNull(SettingsRegistry.spec("presence_mode")), "home_assistant")
        val archive = fixture.backupBuilder(null, config = config, exportState = {
            listOf(io.panelassistant.android.persistence.ConfigVault.StateRow("config", "allow_apk_upload", "boolean", "1", 1L))
        }) { spec, live -> effectiveSettingValue(config, spec, live) }
            .build(CompanionBackupRequest.EXCLUDED, "").use { it.file.readBytes() }
        config.setApkUploadAllowed(false)
        val homeAssistantBlobs = object : ManageBlobs {
            override suspend fun put(bytes: ByteArray, type: String) = error("A restore uploads nothing")
            override suspend fun take(ref: JSONObject) = archive.inputStream()
        }
        testApplication {
            application { fixture.server.mount(this) { "192.168.50.20" } }
            suspend fun lanRead() = client.get("/api/v1/config/revisions") { header(HttpHeaders.Cookie, "wiz_escape=1") }.status.value
            assertFalse(config.restApi)
            assertEquals(403, lanRead())
            val answer = CompletableDeferred<ManageReply>()
            fixture.door.manage(
                "restore-apk-upload-hardened", "restore",
                JSONObject().put("blob", JSONObject().put("size", archive.size).put("type", "application/zip")),
                CommandOrigin.user("owner"), homeAssistantBlobs,
            ) { answer.complete(it) }
            val reply = withTimeout(20_000) { answer.await() }
            assertEquals(reply.toString(), "started", (reply.result as JSONObject).getString("status"))
            withTimeout(20_000) { while (InstallProgress.running) delay(10) }

            val status = JSONObject(InstallProgress.json())
            assertFalse("hardened APK upload stays off", config.apkUploadAllowed)
            assertEquals("partial", status.getJSONObject("result").getString("status"))
            assertTrue("partial restore still opens REST API recovery", config.restApi)
            assertEquals(200, lanRead())
        }
    }

    @Test fun restoringOwnBackupAfterEnablingUsbAdbPersistAndLosingGrantClearsItAndKeepsRestApiOff() = withFullReadServer { config, fixture ->
        val capabilities = Capabilities(canPersistUsbAdb = false)
        fixture.setProximitySensor(false)
        fixture.enableRestoreCapabilityRefresh(capabilities)
        val registration = io.panelassistant.android.control.PortalUsbAdbRegistration { false }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val context = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun checkSelfPermission(permission: String) = android.content.pm.PackageManager.PERMISSION_DENIED
        }
        val controls = io.panelassistant.android.ServiceSystemControls(
            service = context, scope = scope, teardownBoundary = io.panelassistant.android.ServiceTeardownBoundary(),
            config = { config },
            profile = { io.panelassistant.android.control.fakeProfile(id = io.panelassistant.android.control.MetaPortalSupport.PROFILE_10_GEN2) },
            runtime = { error("no network") }, runtimeInstalled = { false },
            liveSettingAuthority = { error("unused") }, server = { error("unused") },
            mainHandler = { error("unused") }, brightness = { error("unused") },
            autoBright = { error("unused") }, sensors = { error("unused") },
            announceRestart = { _, _, _ -> }, vendorUp = {}, portalUsbAdbRegistration = registration,
        )
        fixtureSetField(fixture.server, "applySetting") { key: String, value: String ->
            if (key == "usb_adb_persist") {
                if (controls.applyUsbAdbPersist(value.toBooleanStrict()).applied) {
                    io.panelassistant.android.LiveSettingRequestOutcome.APPLIED
                } else {
                    io.panelassistant.android.LiveSettingRequestOutcome.REJECTED
                }
            } else {
                io.panelassistant.android.LiveSettingRequestOutcome.APPLIED
            }
        }
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        activateManagedRestPolicy(config)
        config.setRaw(requireNotNull(SettingsRegistry.spec("presence_mode")), "home_assistant")
        assertTrue(config.setUsbAdbPersist(false))
        val archive = fixture.backupBuilder(null, config = config, exportState = { emptyList() }) { spec, live ->
            effectiveSettingValue(config, spec, live)
        }.build(CompanionBackupRequest.EXCLUDED, "").use { it.file.readBytes() }
        // Later enabled on the Portal before WRITE_SECURE_SETTINGS was lost.
        assertTrue(config.setUsbAdbPersist(true))
        val homeAssistantBlobs = object : ManageBlobs {
            override suspend fun put(bytes: ByteArray, type: String) = error("A restore uploads nothing")
            override suspend fun take(ref: JSONObject) = archive.inputStream()
        }
        try {
            testApplication {
                application { fixture.server.mount(this) { "192.168.50.20" } }
                suspend fun lanRead() = client.get("/api/v1/config") { header(HttpHeaders.Cookie, "wiz_escape=1") }.status.value
                assertFalse(config.restApi)
                assertEquals(403, lanRead())

                val answer = CompletableDeferred<ManageReply>()
                fixture.door.manage(
                    "restore-portal-usb-off", "restore",
                    JSONObject().put("blob", JSONObject().put("size", archive.size).put("type", "application/zip")),
                    CommandOrigin.user("owner"), homeAssistantBlobs,
                ) { answer.complete(it) }
                val reply = withTimeout(20_000) { answer.await() }
                assertEquals(reply.toString(), "started", (reply.result as JSONObject).getString("status"))
                withTimeout(20_000) { while (InstallProgress.running) delay(10) }

                val status = JSONObject(InstallProgress.json())
                assertFalse("Portal usb_adb_persist=false clears persisted true without WRITE_SECURE_SETTINGS", config.usbAdbPersist)
                assertEquals("Restore completed", status.getString("message"))
                assertEquals("succeeded", status.getJSONObject("result").getString("status"))
                assertFalse("complete restore keeps REST API off", config.restApi)
                assertEquals(403, lanRead())
            }
        } finally {
            controls.closeUsbAdbPersistence()
        }
    }

    @Test fun restoringOwnBackupAfterEnablingNetworkAdbAndLosingRootReportsPartialInsteadOfSilentSuccess() = withFullReadServer { config, fixture ->
        val capabilities = Capabilities(networkAdb = false)
        fixture.setProximitySensor(false)
        fixture.enableRestoreCapabilityRefresh(capabilities)
        fixtureSetField(fixture.server, "configLiveValues") {
            mapOf("network_adb" to io.panelassistant.android.control.networkAdbPersisted(config, managed = false).toString())
        }
        val attemptedNetworkAdb = mutableListOf<String>()
        fixtureSetField(fixture.server, "applySetting") { key: String, value: String ->
            if (key == "network_adb") {
                attemptedNetworkAdb += value
                io.panelassistant.android.LiveSettingRequestOutcome.REJECTED
            } else {
                io.panelassistant.android.LiveSettingRequestOutcome.APPLIED
            }
        }
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        activateManagedRestPolicy(config)
        config.setRaw(requireNotNull(SettingsRegistry.spec("presence_mode")), "home_assistant")
        assertTrue(config.setNetworkAdbEnabled(false))
        val archive = fixture.backupBuilder(null, config = config, exportState = { emptyList() }) { spec, live ->
            effectiveSettingValue(config, spec, live)
        }.build(CompanionBackupRequest.EXCLUDED, "").use { it.file.readBytes() }
        // Later enabled while rooted, then su lapsed without a helper.
        assertTrue(config.setNetworkAdbEnabled(true))
        val homeAssistantBlobs = object : ManageBlobs {
            override suspend fun put(bytes: ByteArray, type: String) = error("A restore uploads nothing")
            override suspend fun take(ref: JSONObject) = archive.inputStream()
        }
        testApplication {
            application { fixture.server.mount(this) { "192.168.50.20" } }
            suspend fun lanRead() = client.get("/api/v1/config/revisions") { header(HttpHeaders.Cookie, "wiz_escape=1") }.status.value
            assertFalse(config.restApi)
            assertEquals(403, lanRead())

            val dryAnswer = CompletableDeferred<ManageReply>()
            fixture.door.manage(
                "restore-network-adb-off-preview", "restore",
                JSONObject().put("dry_run", "1").put("blob", JSONObject().put("size", archive.size).put("type", "application/zip")),
                CommandOrigin.user("owner"), homeAssistantBlobs,
            ) { dryAnswer.complete(it) }
            val preview = withTimeout(20_000) { dryAnswer.await() }.result as JSONObject
            val previewSkipped = (0 until preview.getJSONArray("config_skipped").length()).map {
                preview.getJSONArray("config_skipped").getString(it)
            }
            assertTrue(preview.toString(), "network_adb" in previewSkipped)

            val answer = CompletableDeferred<ManageReply>()
            fixture.door.manage(
                "restore-network-adb-off-live", "restore",
                JSONObject().put("blob", JSONObject().put("size", archive.size).put("type", "application/zip")),
                CommandOrigin.user("owner"), homeAssistantBlobs,
            ) { answer.complete(it) }
            val reply = withTimeout(20_000) { answer.await() }
            assertEquals(reply.toString(), "started", (reply.result as JSONObject).getString("status"))
            withTimeout(20_000) { while (InstallProgress.running) delay(10) }

            val status = JSONObject(InstallProgress.json())
            assertEquals(emptyList<String>(), attemptedNetworkAdb)
            assertTrue("withheld network_adb=false was not silently dropped as success", config.networkAdbEnabled)
            assertEquals("partial", status.getJSONObject("result").getString("status"))
            assertTrue(status.getString("message"), "Network ADB" in status.getString("message"))
            assertTrue("real partial restore preserves approved REST API recovery", config.restApi)
            assertEquals(200, lanRead())
        }
    }

    @Test fun restoringBackupWithRealUnavailableChoiceReportsPartialAndOpensRestApi() = withFullReadServer { config, fixture ->
        val capabilities = Capabilities(
            hasProximity = true, hasLight = true, hasWifi = true, hasWifiSsid = true, hasCamera = true,
            microphone = io.panelassistant.android.audio.MicrophonePresence.PROVEN,
            hasBluetoothLe = true, hasSpeaker = true, hasNativeNavbar = true, hasAndroidStatusBar = true, cpuGovernors = true,
            appCanSu = false, networkAdb = false, canControlBootChime = false,
        )
        fixture.setProximitySensor(true)
        fixture.enableRestoreCapabilityRefresh(capabilities)
        val offNeedsNothing = setOf(
            "usb_adb_persist",
            "bluetooth_proxy",
            SettingsRegistry.ZIGBEE_SUPERVISION_KEY,
            "voice_enabled",
            "room_noise_sensor",
            "adaptive_volume",
        )
        val attemptedUnavailable = mutableListOf<String>()
        fixtureSetField(fixture.server, "applySetting") { key: String, value: String ->
            val spec = SettingsRegistry.spec(key)
            if (spec != null && spec.liveApply && spec.renderer == io.panelassistant.android.config.RendererApply.NONE &&
                !spec.canApplyValue(value, capabilities) &&
                !(value == "false" && key in offNeedsNothing) &&
                key != SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY
            ) {
                attemptedUnavailable += "$key=$value"
                io.panelassistant.android.LiveSettingRequestOutcome.REJECTED
            } else {
                io.panelassistant.android.LiveSettingRequestOutcome.APPLIED
            }
        }
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        activateManagedRestPolicy(config)
        val archive = backupArchive(
            """{"kind":"ha-paneld-backup","schema":${SettingsRegistry.SCHEMA},"config":{"friendly_name":"From rooted panel","network_adb":"true","adb_keep_off":"true","silence_boot_chime":"false"}}""",
        )
        val homeAssistantBlobs = object : ManageBlobs {
            override suspend fun put(bytes: ByteArray, type: String) = error("A restore uploads nothing")
            override suspend fun take(ref: JSONObject) = archive.inputStream()
        }
        testApplication {
            application { fixture.server.mount(this) { "192.168.50.20" } }
            suspend fun lanRead() = client.get("/api/v1/config/revisions") { header(HttpHeaders.Cookie, "wiz_escape=1") }.status.value
            assertFalse(config.restApi)
            assertEquals(403, lanRead())

            val answer = CompletableDeferred<ManageReply>()
            fixture.door.manage(
                "restore-real-skip", "restore",
                JSONObject().put("blob", JSONObject().put("size", archive.size).put("type", "application/zip")),
                CommandOrigin.user("owner"), homeAssistantBlobs,
            ) { answer.complete(it) }
            val reply = withTimeout(20_000) { answer.await() }
            assertEquals(reply.toString(), "started", (reply.result as JSONObject).getString("status"))
            withTimeout(20_000) { while (InstallProgress.running) delay(10) }

            val status = JSONObject(InstallProgress.json())
            val result = status.getJSONObject("result")
            assertEquals(emptyList<String>(), attemptedUnavailable)
            assertEquals("From rooted panel", config.friendlyName)
            assertEquals("partial", result.getString("status"))
            val message = status.getString("message")
            assertTrue(message, message.startsWith("Restore partially completed; skipped settings:"))
            assertTrue(message, "Network ADB" in message && "Keep ADB off" in message && "Silence boot chime" in message)
            assertTrue("approved partial-restore recovery must open REST API", config.restApi)
            assertEquals(200, lanRead())
        }
    }

    /** The owner restores through the Panel Assistant sidebar; a restore from the LAN is refused while REST is off. */
    private fun restoreOwnBackup(
        rooted: Boolean = false,
        capabilities: Capabilities = Capabilities(
            hasProximity = true, hasLight = true, hasWifi = true, hasWifiSsid = true, hasCamera = true,
            microphone = io.panelassistant.android.audio.MicrophonePresence.PROVEN,
            hasBluetoothLe = true, hasSpeaker = true, hasNativeNavbar = true, hasAndroidStatusBar = true, cpuGovernors = true,
            appCanSu = rooted, networkAdb = rooted, canControlBootChime = rooted,
        ),
        configureBeforeBackup: (Config) -> Unit = {},
        exportedState: List<io.panelassistant.android.persistence.ConfigVault.StateRow> = emptyList(),
        checkDryRun: Boolean = false,
    ) = withFullReadServer { config, fixture ->
        fixture.setProximitySensor(capabilities.hasProximity)
        fixture.enableRestoreCapabilityRefresh(capabilities)
        val offNeedsNothing = setOf(
            "usb_adb_persist",
            "bluetooth_proxy",
            SettingsRegistry.ZIGBEE_SUPERVISION_KEY,
            "voice_enabled",
            "room_noise_sensor",
            "adaptive_volume",
        )
        val attemptedUnavailable = mutableListOf<String>()
        fixtureSetField(fixture.server, "applySetting") { key: String, value: String ->
            val spec = SettingsRegistry.spec(key)
            if (spec != null && spec.liveApply && spec.renderer == io.panelassistant.android.config.RendererApply.NONE &&
                !spec.canApplyValue(value, capabilities) &&
                !(value == "false" && key in offNeedsNothing) &&
                key != SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY
            ) {
                attemptedUnavailable += "$key=$value"
                io.panelassistant.android.LiveSettingRequestOutcome.REJECTED
            } else {
                io.panelassistant.android.LiveSettingRequestOutcome.APPLIED
            }
        }
        assertTrue(config.setHaConnection("http://ha.test:8123", "access"))
        activateManagedRestPolicy(config)
        configureBeforeBackup(config)
        val name = requireNotNull(SettingsRegistry.spec("friendly_name"))
        config.setRaw(name, "Panel as backed up")
        val archive = fixture.backupBuilder(null, config = config, exportState = { exportedState }) { spec, live ->
            effectiveSettingValue(config, spec, live)
        }.build(CompanionBackupRequest.EXCLUDED, "").use { it.file.readBytes() }
        config.setRaw(name, "Renamed since")
        val homeAssistantBlobs = object : ManageBlobs {
            override suspend fun put(bytes: ByteArray, type: String) = error("A restore uploads nothing")
            override suspend fun take(ref: JSONObject) = archive.inputStream()
        }
        testApplication {
            application { fixture.server.mount(this) { "192.168.50.20" } }
            suspend fun lanRead() = client.get("/api/v1/config") { header(HttpHeaders.Cookie, "wiz_escape=1") }.status.value
            assertFalse(config.restApi)
            assertEquals(403, lanRead())

            if (checkDryRun) {
                val dryAnswer = CompletableDeferred<ManageReply>()
                fixture.door.manage(
                    "restore-own-backup-preview", "restore",
                    JSONObject().put("dry_run", "1").put("blob", JSONObject().put("size", archive.size).put("type", "application/zip")),
                    CommandOrigin.user("owner"), homeAssistantBlobs,
                ) { dryAnswer.complete(it) }
                val dryReply = withTimeout(20_000) { dryAnswer.await() }
                val preview = dryReply.result as JSONObject
                assertTrue(preview.toString(), preview.optBoolean("dry_run"))
                assertEquals(preview.toString(), 0, preview.getJSONArray("config_skipped").length())
                assertEquals(preview.toString(), 0, preview.getJSONArray("config_warnings").length())
            }

            val answer = CompletableDeferred<ManageReply>()
            fixture.door.manage(
                "restore-own-backup", "restore",
                JSONObject().put("blob", JSONObject().put("size", archive.size).put("type", "application/zip")),
                CommandOrigin.user("owner"), homeAssistantBlobs,
            ) { answer.complete(it) }
            val reply = withTimeout(20_000) { answer.await() }
            assertEquals(reply.toString(), "started", (reply.result as JSONObject).getString("status"))
            withTimeout(20_000) { while (InstallProgress.running) delay(10) }

            val status = JSONObject(InstallProgress.json())
            val result = status.getJSONObject("result")
            assertEquals(emptyList<String>(), attemptedUnavailable)
            assertEquals("Panel as backed up", config.friendlyName)
            assertEquals("Restore completed", status.getString("message"))
            assertEquals("", result.getJSONObject("config").optString("detail"))
            assertEquals(
                result.getJSONObject("config").optString("detail"),
                "REST API off, LAN read 403, restore succeeded",
                "REST API ${if (config.restApi) "on" else "off"}, LAN read ${lanRead()}, restore ${result.getString("status")}",
            )
        }
    }

    @Test fun `a backup with the same IPv6 origin cannot replace trust through a peer restore`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            val currentUrl = "https://[2001:db8::1]"
            val key = HaServerTrust.SETTING_KEY
            fun certificate(name: String) = HaServerTrust.toPem(HaServerTrust.parsePem(
                checkNotNull(javaClass.getResource("/ha-server-trust/$name.pem")).readText(),
            ))
            val currentCertificate = certificate("selfA")
            assertTrue(config.setHaConnection(currentUrl, "access-token"))
            config.setRaw(requireNotNull(SettingsRegistry.spec(key)), currentCertificate)
            testApplication {
                application { fixture.mount(this) }
                val backup = JSONObject().put("kind", "ha-paneld-backup").put("schema", SettingsRegistry.SCHEMA)
                    .put("config", JSONObject().put("ha_url", "https://[2001:0db8:0:0:0:0:0:1]:443").put(key, certificate("selfB")))
                val response = client.post("/api/v1/restore?dry_run=1") { setBody(backupArchive(backup.toString())) }
                val body = response.bodyAsText()
                assertEquals(body, HttpStatusCode.OK, response.status)
                assertEquals(key, JSONObject(body).getJSONArray("config_skipped").getString(0))
            }
            assertEquals(currentUrl, config.haAuthSnapshot().url)
            assertEquals(currentCertificate, config.stringPref(key))
        }
    }

    @Test fun `full mount requires an explicit backup request before capture`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                for ((form, error) in listOf(
                    "include_companion=invalid&allow_plaintext=1" to "invalid-include-companion",
                    "include_companion=0" to "passphrase-required",
                )) {
                    val response = client.post("/api/v1/backup") {
                        header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
                        setBody(form)
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status)
                    assertEquals(error, JSONObject(response.bodyAsText()).getString("error"))
                }
            }
        }
    }

    @Test fun `full mount refuses restore while another operation owns admission`() {
        val held = requireNotNull(InstallProgress.start("existing owner"))
        try {
            PaneldServerHttpFixture().use { fixture ->
                testApplication {
                    application { fixture.mount(this) }
                    val response = client.post("/api/v1/restore?dry_run=1") { setBody("not a backup") }
                    assertEquals(HttpStatusCode.Conflict, response.status)
                    assertEquals("busy", JSONObject(response.bodyAsText()).getString("status"))
                }
            }
        } finally {
            InstallProgress.finish(held, "released")
        }
    }

    @Test fun `full mount previews a backup without changing the panel`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    setBody(backupArchive("""{"kind":"ha-paneld-backup","schema":19,"panel_id":"source","config":{"panel_id":"restored"}}"""))
                }
                assertEquals(response.bodyAsText(), HttpStatusCode.OK, response.status)
                val body = JSONObject(response.bodyAsText())
                assertEquals(true, body.getBoolean("dry_run"))
                assertEquals(1, body.getInt("config_keys"))
                assertEquals("source", body.getString("panel_id"))
                assertEquals(false, body.getBoolean("state_unavailable"))
                assertEquals("contract-panel", fixture.config.panelId)
            }
        }
    }

    @Test fun `full mount refuses inverted automatic bounds before restore side effects`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Contract panel")
            fixture.config.setAutoBrightnessMinimumPercent(20)
            fixture.config.setAutoBrightnessMaximumPercent(60)
            testApplication {
                application { fixture.mount(this) }
                val invalidConfigs = listOf(
                    "\"auto_brightness_minimum_percent\":\"70\",\"auto_brightness_maximum_percent\":\"60\"",
                    "\"auto_brightness_minimum_percent\":\"70\"",
                    "\"auto_brightness_maximum_percent\":\"20\"",
                )
                for (suffix in listOf("?dry_run=1", "")) {
                    for (bounds in invalidConfigs) {
                        val response = client.post("/api/v1/restore$suffix") {
                            setBody(backupArchive("""{"kind":"ha-paneld-backup","schema":19,"config":{"friendly_name":"Must not apply",$bounds}}"""))
                        }
                        val text = response.bodyAsText()
                        assertEquals(text, HttpStatusCode.UnprocessableEntity, response.status)
                        assertEquals("invalid backup config", JSONObject(text).getString("error"))
                        assertEquals(20, fixture.config.autoBrightnessMinimumPercent)
                        assertEquals(60, fixture.config.autoBrightnessMaximumPercent)
                        assertEquals("Contract panel", fixture.config.friendlyName)
                    }
                }
            }
        }
    }

    @Test fun `rootless preview reports unavailable live settings while retaining supported values`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    setBody(backupArchive("""{"kind":"ha-paneld-backup","schema":15,"config":{"friendly_name":"Restored panel","ha_area":"Kitchen","network_adb":"true","silence_boot_chime":"false"}}"""))
                }
                val text = response.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, response.status)
                val body = JSONObject(text)
                assertEquals("an Area in a backup is not restored", 1, body.getInt("config_keys"))
                assertEquals(listOf("network_adb", "silence_boot_chime"), (0 until body.getJSONArray("config_skipped").length()).map {
                    body.getJSONArray("config_skipped").getString(it)
                })
                assertTrue(body.getJSONArray("config_warnings").toString().contains("Network ADB:"))
                assertEquals(2, body.getJSONArray("config_warnings").length())
                assertEquals("contract-panel", fixture.config.panelId)
                assertTrue(fixture.config.haArea.isEmpty())
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    @Test fun `restore preview reports the settings skipped to keep ADB off`() {
        PaneldServerHttpFixture().use { fixture ->
            assertTrue(fixture.config.setAdbKeepOff(true))
            testApplication {
                application { fixture.mount(this) }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    setBody(backupArchive("""{"kind":"ha-paneld-backup","schema":15,"config":{"friendly_name":"Restored panel","ha_area":"Kitchen","network_adb":"true","adb_keep_off":"false"}}"""))
                }
                val text = response.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, response.status)
                val body = JSONObject(text)
                assertEquals(text, 1, body.getInt("config_keys"))
                val skipped = body.getJSONArray("config_skipped")
                assertEquals(setOf("network_adb", "adb_keep_off"), (0 until skipped.length()).map(skipped::getString).toSet())
                val warnings = body.getJSONArray("config_warnings")
                val warningLines = (0 until warnings.length()).map(warnings::getString)
                assertTrue(text, warningLines.any { it == "Network ADB: not restored, because Keep ADB off is on" })
                assertTrue(text, warningLines.any { it == "Keep ADB off: stays on; the backup's value was not used" })
                assertTrue(fixture.config.adbKeepOff)
                assertTrue(fixture.config.haArea.isEmpty())
                assertFalse(InstallProgress.running)
            }
        }
    }

    @Test fun `unavailable live setting is still validated before a preview can skip it`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                for (suffix in listOf("?dry_run=1", "")) {
                    val response = client.post("/api/v1/restore$suffix") {
                        setBody(backupArchive("""{"kind":"ha-paneld-backup","schema":15,"config":{"network_adb":"not-a-boolean","friendly_name":"Must not apply"}}"""))
                    }
                    assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
                    assertEquals("invalid backup config", JSONObject(response.bodyAsText()).getString("error"))
                    assertEquals("contract-panel", fixture.config.panelId)
                    assertEquals(false, InstallProgress.running)
                }
            }
        }
    }

    @Test fun `full mount refuses malformed restore then releases admission for another request`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                repeat(2) {
                    val response = client.post("/api/v1/restore?dry_run=1") { setBody("not a backup") }
                    assertEquals(HttpStatusCode.BadRequest, response.status)
                    assertEquals("not a Panel Assistant backup", JSONObject(response.bodyAsText()).getString("error"))
                }
                suspend fun refusal(file: ByteArray) = client.post("/api/v1/restore?dry_run=1") {
                    header("X-Backup-Passphrase", PASSPHRASE)
                    setBody(file)
                }.let { it.status to JSONObject(it.bodyAsText()) }
                // Versions up to 0.9.3 wrote one JSON object. Another JSON file is not a backup at all.
                val old = """{"kind":"ha-paneld-backup","schema":8,"panel_id":"source","config":{"panel_id":"restored"}}""".toByteArray()
                for (file in listOf(old, PanelBackup.seal(old, PASSPHRASE))) {
                    val (status, body) = refusal(file)
                    assertEquals(body.toString(), HttpStatusCode.UnprocessableEntity, status)
                    assertEquals(SettingsRegistry.BEFORE_VERSION_1_REFUSAL, body.getJSONArray("errors").getString(0))
                }
                for (file in listOf("""{"kind":"ha-paneld-config","schema":19}""", "{", "x".repeat(7 * 1024 * 1024))) {
                    val (status, body) = refusal(file.toByteArray())
                    assertEquals(HttpStatusCode.BadRequest to "restore-not-panel-backup",
                        status to body.getJSONObject("presentation").getString("code"))
                }
                val invalid = client.post("/api/v1/restore?dry_run=1") {
                    setBody(backupArchive("""{"kind":"ha-paneld-backup","schema":19,"config":{"panel_id":{}}}"""))
                }
                assertEquals(HttpStatusCode.UnprocessableEntity, invalid.status)
                assertEquals("invalid backup config", JSONObject(invalid.bodyAsText()).getString("error"))
            }
        }
    }

    // ---- the same restore and backup over the stub socket (protocol section 20.5) ----

    @Test fun `an opt-out during validation refuses a Visit restore before it writes`() {
        withFullReadServer { config, fixture ->
            fixture.enableRestoreCapabilityRefresh()
            val restSetting = requireNotNull(SettingsRegistry.spec("rest_api"))
            activateManagedRestPolicy(config)
            assertTrue(config.commitRaw(restSetting, "true"))
            val before = "Live panel"
            assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), before))
            val validating = CompletableDeferred<Unit>()
            val releaseValidation = CountDownLatch(1)
            val firstPlan = AtomicBoolean(true)
            val profileApplies = AtomicInteger()
            val status = ProfileStatus(1, ProfileSelection.Auto, null, ProfileActivationState(ProfileActivationPhase.ACTIVE))
            val admin = object : ProfileAdmin {
                override fun schema() = error("unused")
                override fun drivers() = error("unused")
                override fun status() = status
                override fun list() = error("unused")
                override fun preview(rawYaml: String) = error("unused")
                override fun importProfile(rawYaml: String, previewToken: String) = error("unused")
                override fun exportProfile(ref: ProfileRef) = error("unused")
                override fun select(selection: ProfileSelection, expectedCatalogRevision: Long) = error("unused")
                override fun rollbackToLastKnownGood(expectedCatalogRevision: Long) = error("unused")
                override fun deleteProfile(ref: ProfileRef, expectedCatalogRevision: Long) = error("unused")
                override fun planBackupRestore(payload: ProfileBackup): ProfileBackupRestorePlan {
                    if (firstPlan.getAndSet(false)) {
                        validating.complete(Unit)
                        check(releaseValidation.await(10, TimeUnit.SECONDS))
                    }
                    return ProfileBackupRestorePlan(
                        status, 1, true, emptyList(), emptyList(), emptyList(), false, payload.selection,
                    )
                }
                override fun restoreBackup(payload: ProfileBackup, expectedCatalogRevision: Long): ProfileBackupRestoreResult {
                    profileApplies.incrementAndGet()
                    return ProfileBackupRestoreResult(
                        ProfileBackupRestoreOutcome.SUCCEEDED, status, emptyList(), emptyList(), emptyList(),
                        selectionStaged = false, restartRequired = false, message = "Profiles restored",
                    )
                }
            }
            val profiles = ProfileBackup(revisions = emptyList(), selection = ProfileSelection.Auto, active = null, lastKnownGood = null)
            val catalog = profiles.toJson().toString().toByteArray()
            val bytes = backupArchive(JSONObject().put("kind", "ha-paneld-backup").put("schema", 15)
                .put("config", JSONObject().put("friendly_name", "Restore candidate"))
                .put("profiles", JSONObject().put("entry", PROFILE_BACKUP_ENTRY).put("size", catalog.size)).toString(),
                PROFILE_BACKUP_ENTRY to catalog)
            testApplication {
                application {
                    fixture.server.mount(this) { "192.168.50.20" }
                    PaneldServer::class.java.getDeclaredField("profileAdmin").apply { isAccessible = true }.set(fixture.server, admin)
                }
                socket {
                    val args = JSONObject().put("blob", upload(client, bytes))
                    val pending = async { manage("deferred-restore", "restore", args) }
                    try {
                        withTimeout(5_000) { validating.await() }
                        assertTrue(config.commitRaw(restSetting, "false"))
                    } finally {
                        releaseValidation.countDown()
                    }

                    val refused = pending.await()
                    withTimeout(5_000) { while (InstallProgress.running) delay(10) }
                    assertEquals(refused.toString(), before, config.friendlyName)
                    assertEquals(0, profileApplies.get())
                    assertEquals(refused.toString(), 403, refused.optInt("status"))
                    assertEquals("rest_api_off", resultOf(refused).getString("error"))

                    assertTrue(config.commitRaw(restSetting, "true"))
                    val fresh = manage("fresh-restore", "restore", JSONObject().put("blob", upload(client, bytes)))
                    assertEquals(fresh.toString(), "applied", fresh.getString("outcome"))
                    assertEquals("started", resultOf(fresh).getString("status"))
                    withTimeout(5_000) { while (InstallProgress.running) delay(10) }
                    assertEquals("Restore candidate", config.friendlyName)
                    assertEquals(1, profileApplies.get())
                }
            }
        }
    }

    @Test fun `a sealed backup previews over the socket from a blob with its passphrase in args`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val sealed = PanelBackup.seal(backupArchive(SMALL_BACKUP), PASSPHRASE)
                val reply = socket {
                    manage("p1", "restore", JSONObject().put("blob", upload(client, sealed)).put("passphrase", PASSPHRASE).put("dry_run", 1))
                }
                assertEquals(reply.toString(), "applied", reply.optString("outcome"))
                val result = resultOf(reply)
                assertEquals(true, result.optBoolean("dry_run"))
                assertEquals("source", result.optString("panel_id"))
                assertEquals("contract-panel", fixture.config.panelId)
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    @Test fun `a sealed backup previews over HTTP with its passphrase in the header`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    header("X-Backup-Passphrase", PASSPHRASE)
                    setBody(PanelBackup.seal(backupArchive(SMALL_BACKUP), PASSPHRASE))
                }
                val text = response.bodyAsText()
                assertEquals(text, HttpStatusCode.OK, response.status)
                val body = JSONObject(text)
                assertEquals(true, body.optBoolean("dry_run"))
                assertEquals("source", body.optString("panel_id"))
                assertEquals("contract-panel", fixture.config.panelId)
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    @Test fun `a sealed backup without its passphrase is refused over either door before it is opened`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val sealed = PanelBackup.seal(backupArchive(SMALL_BACKUP), PASSPHRASE)
                val http = client.post("/api/v1/restore?dry_run=1") { setBody(sealed) }
                val reply = socket { manage("n1", "restore", JSONObject().put("blob", upload(client, sealed)).put("dry_run", 1)) }

                assertEquals(HttpStatusCode.BadRequest, http.status)
                assertEquals("restore-passphrase-required", JSONObject(http.bodyAsText()).optJSONObject("presentation")?.optString("code"))
                assertEquals(reply.toString(), "refused", reply.optString("outcome"))
                assertEquals("restore-passphrase-required", resultOf(reply).optJSONObject("presentation")?.optString("code"))
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    @Test fun `a blob that fails its hash or size or was already spent is never restored`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val bytes = backupArchive(SMALL_BACKUP)
                val (badHash, badSize, good, spent) = socket {
                    fun preview(id: String, blob: JSONObject) = JSONObject().put("blob", blob).put("dry_run", 1).let { id to it }
                    val wrongHash = upload(client, bytes).put("sha256", sha256(bytes + 1))
                    val wrongSize = upload(client, bytes).let { it.put("size", it.getInt("size") + 1) }
                    val right = upload(client, bytes)
                    listOf(
                        preview("b1", wrongHash), preview("b2", wrongSize), preview("b3", right), preview("b4", right),
                    ).map { (id, args) -> manage(id, "restore", args) }
                }

                assertEquals(badHash.toString(), "failed", badHash.optString("outcome"))
                assertEquals(badSize.toString(), "failed", badSize.optString("outcome"))
                assertEquals(good.toString(), "applied", good.optString("outcome"))
                assertEquals("a spent blob is not restored again", "failed", spent.optString("outcome"))
                assertEquals("contract-panel", fixture.config.panelId)
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    @Test fun `restore preview over the socket honors Keep ADB off`() {
        PaneldServerHttpFixture().use { fixture ->
            assertTrue(fixture.config.setAdbKeepOff(true))
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = "127.0.0.1"
                    }
                    fixture.mount(this)
                }
                val bytes = backupArchive(NETWORK_ADB_BACKUP)
                val reply = socket {
                    manage("a1", "restore", JSONObject().put("blob", upload(client, bytes)).put("dry_run", 1))
                }

                assertEquals(reply.toString(), "applied", reply.optString("outcome"))
                val result = resultOf(reply)
                assertEquals(1, result.getInt("config_keys"))
                val skipped = result.getJSONArray("config_skipped")
                assertEquals(setOf("network_adb", "adb_keep_off"), (0 until skipped.length()).map(skipped::getString).toSet())
                assertTrue(fixture.config.adbKeepOff)
                assertFalse(InstallProgress.running)
            }
        }
    }

    private suspend fun <T> ApplicationTestBuilder.socket(block: suspend DefaultClientWebSocketSession.() -> T): T {
        var result: Result<T>? = null
        createClient { install(ClientWebSockets) }.webSocket("/ui") { result = runCatching { block() } }
        return result!!.getOrThrow()
    }

    private suspend fun DefaultClientWebSocketSession.manage(id: String, op: String, args: JSONObject): JSONObject {
        send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id).put("op", op).put("args", args).toString()))
        return withTimeout(20_000) {
            while (true) {
                val frame = JSONObject((incoming.receive() as Frame.Text).readText())
                if (frame.optString("command_id") == id && !frame.optBoolean("interim")) return@withTimeout frame
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }

    /** Upload [bytes] as `blob.upload` then its PUT, and answer the reference a request names in `args.blob`. */
    private suspend fun DefaultClientWebSocketSession.upload(http: io.ktor.client.HttpClient, bytes: ByteArray): JSONObject {
        val minted = manage("u${System.nanoTime()}", "blob.upload", JSONObject())
        val url = minted.getJSONObject("result").getString("url")
        val put = http.put(url) { setBody(bytes) }
        assertEquals(HttpStatusCode.OK, put.status)
        return JSONObject(put.bodyAsText())
    }

    private fun resultOf(reply: JSONObject): JSONObject {
        assertTrue(reply.toString(), reply.has("result") && reply.opt("result") is JSONObject)
        return reply.getJSONObject("result")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val PASSPHRASE = "correct horse"
        const val SMALL_BACKUP = """{"kind":"ha-paneld-backup","schema":19,"panel_id":"source","config":{"panel_id":"restored"}}"""
        const val NETWORK_ADB_BACKUP = """{"kind":"ha-paneld-backup","schema":15,"config":{"network_adb":"true","adb_keep_off":"false","friendly_name":"Restore candidate"}}"""
    }
    @Test fun `full mount refuses a sealed backup with the wrong passphrase before parsing it`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val sealed = PanelBackup.seal(
                    """{"kind":"ha-paneld-backup","schema":15,"config":{"friendly_name":"Sealed panel"}}""".let { backupArchive(it) },
                    "correct horse",
                )
                val response = client.post("/api/v1/restore?dry_run=1") {
                    header("X-Backup-Passphrase", "battery staple")
                    setBody(sealed)
                }
                val body = JSONObject(response.bodyAsText())
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals("wrong passphrase or corrupt bundle", body.optString("error"))
                assertEquals("restore-passphrase-or-bundle-invalid", body.optJSONObject("presentation")?.optString("code"))
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    @Test fun `full mount refuses a companion payload for a package the panel does not have`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    setBody(backupArchive(
                        """{"kind":"ha-paneld-backup","schema":15,"config":{"friendly_name":"Restored panel"},""" +
                            """"companion":{"pkg":"io.homeassistant.companion.android.minimal",""" +
                            """"files":[{"rel":"databases/HomeAssistantDB","entry":"companion/0","size":4}]}}""",
                        "companion/0" to "data".toByteArray(),
                    ))
                }
                val body = JSONObject(response.bodyAsText())
                assertEquals(body.toString(), HttpStatusCode.BadRequest, response.status)
                assertEquals("companion-unsupported-package", body.optJSONObject("presentation")?.optString("code"))
                assertEquals("contract-panel", fixture.config.panelId)
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    @Test fun `full mount refuses a profile catalog the panel cannot restore`() {
        PaneldServerHttpFixture().use { fixture ->
            val status = ProfileStatus(1, ProfileSelection.Auto, null, ProfileActivationState(ProfileActivationPhase.ACTIVE))
            // The interface's own planBackupRestore answers an invalid plan.
            val admin = object : ProfileAdmin {
                override fun schema() = error("unused")
                override fun drivers() = error("unused")
                override fun status() = status
                override fun list() = error("unused")
                override fun preview(rawYaml: String) = error("unused")
                override fun importProfile(rawYaml: String, previewToken: String) = error("unused")
                override fun exportProfile(ref: ProfileRef) = error("unused")
                override fun select(selection: ProfileSelection, expectedCatalogRevision: Long) = error("unused")
                override fun rollbackToLastKnownGood(expectedCatalogRevision: Long) = error("unused")
                override fun deleteProfile(ref: ProfileRef, expectedCatalogRevision: Long) = error("unused")
                override fun restoreBackup(payload: ProfileBackup, expectedCatalogRevision: Long) =
                    error("An unrestorable catalog must never be applied")
            }
            val profiles = ProfileBackup(revisions = emptyList(), selection = ProfileSelection.Auto, active = null, lastKnownGood = null)
                .toJson().toString().toByteArray()
            testApplication {
                application {
                    fixture.mount(this)
                    // After mounting: the restore route reads its profile admin per request.
                    PaneldServer::class.java.getDeclaredField("profileAdmin").apply { isAccessible = true }.set(fixture.server, admin)
                }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    setBody(backupArchive("""{"kind":"ha-paneld-backup","schema":15,"config":{"friendly_name":"Restored panel"},"profiles":{"entry":"$PROFILE_BACKUP_ENTRY","size":${profiles.size}}}""", PROFILE_BACKUP_ENTRY to profiles))
                }
                val body = JSONObject(response.bodyAsText())
                assertEquals(body.toString(), HttpStatusCode.UnprocessableEntity, response.status)
                assertEquals("restore-profile-catalog-not-restorable", body.optJSONObject("presentation")?.optString("code"))
                assertEquals("contract-panel", fixture.config.panelId)
                assertEquals(false, InstallProgress.running)
            }
        }
    }

    /** DEC-01: cross-panel replacement restore with DEVICE_LOCAL state rows must not turn REST API on. */
    @Test fun `DEC-01 cross-panel replacement restore with device-local state keeps REST API off`() {
        withFullReadServer { config, fixture ->
            fixture.enableRestoreCapabilityRefresh()
            activateManagedRestPolicy(config)
            assertFalse("REST API starts off", config.restApi)
            assertTrue("managed REST policy is active", config.restApiAuthorization().off)

            // Valid v2 backup from another panel (!samePanel) carrying a routine DEVICE_LOCAL wifi-stability row.
            val statePayload = ConfigVault.encode(
                ConfigVault.Export(
                    rows = listOf(ConfigVault.StateRow("wifi-stability", "disconnects", "string", "1", 1_700_000_000_000L)),
                    profiles = emptyMap(),
                ),
            ).toByteArray()
            val manifest = JSONObject()
                .put("kind", "ha-paneld-backup")
                .put("schema", SettingsRegistry.SCHEMA)
                .put("panel_id", "other-panel")
                .put("device_uid", "0".repeat(64))
                .put("config", JSONObject().put("friendly_name", "Replacement panel"))
                .put("state", JSONObject().put("entry", STATE_BACKUP_ENTRY).put("size", statePayload.size).put("rows", 1))
                .toString()
            val archive = backupArchive(manifest, STATE_BACKUP_ENTRY to statePayload)

            var currentPeer = "192.168.50.20"
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = currentPeer
                    }
                    fixture.server.mount(this) { currentPeer }
                }
                val beforeLanRead = client.get("/api/v1/config") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertEquals("LAN guest blocked before restore", HttpStatusCode.Forbidden, beforeLanRead.status)

                currentPeer = "127.0.0.1"
                val restoreReply = socket {
                    manage("dec01", "restore", JSONObject().put("blob", upload(client, archive)))
                }
                assertEquals(restoreReply.toString(), "applied", restoreReply.optString("outcome"))
                withTimeout(10_000) { while (InstallProgress.running) delay(20) }
                assertFalse("restore finished", InstallProgress.running)
                assertEquals("Replacement panel", config.friendlyName)
                val progress = JSONObject(InstallProgress.json())
                assertEquals(progress.toString(), "partial", progress.getJSONObject("result").getString("status"))
                assertEquals(
                    "Restore partially completed; some panel state was not restored",
                    progress.getString("message"),
                )
                assertTrue(
                    progress.toString(),
                    progress.getJSONObject("result").getJSONObject("state").getString("detail").contains("skipped=1"),
                )

                currentPeer = "192.168.50.20"
                val afterLanRead = client.get("/api/v1/config") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertFalse(
                    "DEC-01: cross-panel replacement restore permanently turned rest_api ON (LAN /api/v1/config status=${afterLanRead.status}, progress=$progress)",
                    config.restApi || afterLanRead.status != HttpStatusCode.Forbidden,
                )
            }
        }
    }

    @Test fun `restore skipping only Keep ADB off settings keeps REST API off`() {
        withFullReadServer { config, fixture ->
            fixture.enableRestoreCapabilityRefresh(Capabilities(appCanSu = true, networkAdb = true))
            assertTrue(config.setAdbKeepOff(true))
            activateManagedRestPolicy(config)
            assertFalse("REST API starts off", config.restApi)
            assertTrue("managed REST policy is active", config.restApiAuthorization().off)

            val archive = backupArchive(NETWORK_ADB_BACKUP)
            var currentPeer = "192.168.50.20"
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = currentPeer
                    }
                    fixture.server.mount(this) { currentPeer }
                }
                val beforeLanRead = client.get("/api/v1/config") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertEquals("LAN guest blocked before restore", HttpStatusCode.Forbidden, beforeLanRead.status)

                currentPeer = "127.0.0.1"
                val restoreReply = socket {
                    manage("dec01-keep-adb-off", "restore", JSONObject().put("blob", upload(client, archive)))
                }
                assertEquals(restoreReply.toString(), "applied", restoreReply.optString("outcome"))
                withTimeout(10_000) { while (InstallProgress.running) delay(20) }
                assertFalse("restore finished", InstallProgress.running)
                assertEquals("Restore candidate", config.friendlyName)
                assertTrue("Keep ADB off remains enabled", config.adbKeepOff)
                val progress = JSONObject(InstallProgress.json())
                val result = progress.getJSONObject("result")
                assertEquals(progress.toString(), "partial", result.getString("status"))
                assertTrue(
                    progress.toString(),
                    progress.getString("message").startsWith("Restore partially completed; skipped settings:"),
                )
                val detail = result.getJSONObject("config").getString("detail")
                assertTrue(detail, detail.contains("Network ADB: not restored, because Keep ADB off is on"))
                assertTrue(detail, detail.contains("Keep ADB off: stays on; the backup's value was not used"))

                currentPeer = "192.168.50.20"
                val afterLanRead = client.get("/api/v1/config") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertFalse(
                    "Keep ADB off skip turned rest_api ON (LAN /api/v1/config status=${afterLanRead.status}, progress=$progress)",
                    config.restApi || afterLanRead.status != HttpStatusCode.Forbidden,
                )
            }
        }
    }

    @Test fun `restore with a real failure still opens REST API recovery`() {
        withFullReadServer { config, fixture ->
            fixture.enableRestoreCapabilityRefresh()
            activateManagedRestPolicy(config)
            assertFalse("REST API starts off", config.restApi)
            assertTrue("managed REST policy is active", config.restApiAuthorization().off)

            val status = ProfileStatus(1, ProfileSelection.Auto, null, ProfileActivationState(ProfileActivationPhase.ACTIVE))
            val failingAdmin = object : ProfileAdmin {
                override fun schema() = error("unused")
                override fun drivers() = error("unused")
                override fun status() = status
                override fun list() = error("unused")
                override fun preview(rawYaml: String) = error("unused")
                override fun importProfile(rawYaml: String, previewToken: String) = error("unused")
                override fun exportProfile(ref: ProfileRef) = error("unused")
                override fun select(selection: ProfileSelection, expectedCatalogRevision: Long) = error("unused")
                override fun rollbackToLastKnownGood(expectedCatalogRevision: Long) = error("unused")
                override fun deleteProfile(ref: ProfileRef, expectedCatalogRevision: Long) = error("unused")
                override fun planBackupRestore(payload: ProfileBackup) = ProfileBackupRestorePlan(
                    status, 1, true, emptyList(), emptyList(), emptyList(), false, payload.selection,
                )
                override fun restoreBackup(payload: ProfileBackup, expectedCatalogRevision: Long) = ProfileBackupRestoreResult(
                    ProfileBackupRestoreOutcome.REJECTED, status, emptyList(), emptyList(), emptyList(),
                    selectionStaged = false, restartRequired = false, message = "Profile restore rejected",
                )
            }
            val profiles = ProfileBackup(revisions = emptyList(), selection = ProfileSelection.Auto, active = null, lastKnownGood = null)
                .toJson().toString().toByteArray()
            val archive = backupArchive(
                JSONObject()
                    .put("kind", "ha-paneld-backup")
                    .put("schema", SettingsRegistry.SCHEMA)
                    .put("config", JSONObject().put("friendly_name", "Will roll back"))
                    .put("profiles", JSONObject().put("entry", PROFILE_BACKUP_ENTRY).put("size", profiles.size))
                    .toString(),
                PROFILE_BACKUP_ENTRY to profiles,
            )

            var currentPeer = "192.168.50.20"
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = currentPeer
                    }
                    fixture.server.mount(this) { currentPeer }
                    PaneldServer::class.java.getDeclaredField("profileAdmin").apply { isAccessible = true }.set(fixture.server, failingAdmin)
                }
                val beforeLanRead = client.get("/api/v1/config/revisions") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertEquals("LAN guest blocked before restore", HttpStatusCode.Forbidden, beforeLanRead.status)

                currentPeer = "127.0.0.1"
                val restoreReply = socket {
                    manage("dec01-real-failure", "restore", JSONObject().put("blob", upload(client, archive)))
                }
                assertEquals(restoreReply.toString(), "applied", restoreReply.optString("outcome"))
                withTimeout(10_000) { while (InstallProgress.running) delay(20) }
                assertFalse("restore finished", InstallProgress.running)
                val progress = JSONObject(InstallProgress.json())
                val result = progress.getJSONObject("result")
                assertEquals(progress.toString(), "failed", result.getString("status"))
                assertEquals(progress.toString(), "rolled_back", result.getJSONObject("config").getString("status"))

                currentPeer = "192.168.50.20"
                val afterLanRead = client.get("/api/v1/config/revisions") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertTrue("real failure opens REST API recovery", config.restApi)
                assertEquals(HttpStatusCode.OK, afterLanRead.status)
            }
        }
    }
}
