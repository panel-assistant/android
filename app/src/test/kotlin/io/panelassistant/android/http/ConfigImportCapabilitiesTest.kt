package io.panelassistant.android.http

import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.panelassistant.android.Config
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.kioskSetting
import io.panelassistant.android.requestKioskSetting
import io.panelassistant.android.util.InstallProgress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.LiveSettingApplyResult
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.OwnOverlayPermissionTest
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.http.ContentType
import io.ktor.http.Parameters
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Complete HTTP import, production kiosk admission and durable Config readback. */
internal class ConfigImportCapabilitiesTest : io.panelassistant.android.testsupport.PanelRuntimeRig() {
    @Test fun configureReportsTheLockRefusalWithoutSavingIt() = withRealConfigFixture { config, fixture ->
        val kiosk = OwnOverlayPermissionTest().kiosk(FakeRootShell(available = false), config)
        val runtime = rig(sharedConfig = config, kioskApply = kiosk::apply)
        try {
            field(fixture.server, "applySetting", { key: String, value: String ->
                check(key == "kiosk_lock")
                requestKioskSetting(config, { runtime.commands }, value) { false }
            })
            capabilities(fixture, Capabilities(appCanSu = false, networkAdb = true))
            testApplication {
                application { fixture.mount(this) }
                val response = client.submitForm("/api/v1/config", Parameters.build {
                    append("kiosk_lock", "true")
                }) { accept(ContentType.Application.Json) }
                val receipt = JSONObject(response.bodyAsText())
                assertEquals(HttpStatusCode.InternalServerError, response.status)
                assertEquals(listOf("kiosk_lock"), strings(receipt, "rejected"))
                assertEquals("kiosk-root", receipt.getString("error"))
                assertEquals("Locking the dashboard requires direct root access. Check Root (su) under Capabilities.", receipt.getString("message"))
                assertFalse(config.kioskLock)
            }
        } finally {
            runtime.close()
        }
    }

    @Test fun aLaterRefusalKeepsEarlierPendingWorkOutOfTheAppliedReceipt() = withRealConfigFixture { config, fixture ->
        capabilities(fixture, Capabilities(appCanSu = true, networkAdb = true))
        val called = mutableListOf<String>()
        field(fixture.server, "applySetting", { key: String, _: String ->
            called += key
            if (key == "home_dashboard") LiveSettingRequestOutcome.DEFERRED else LiveSettingRequestOutcome.REJECTED
        })
        testApplication {
            application { fixture.mount(this) }
            val response = client.post("/api/v1/config/import") {
                setBody(ConfigBundle.fromValues(mapOf(
                    "friendly_name" to "Imported", "home_dashboard" to "lovelace/pending", "kiosk_lock" to "true",
                )).serialize())
            }
            assertEquals(HttpStatusCode.OK, response.status)
            val receipt = JSONObject(response.bodyAsText())
            assertEquals(listOf("home_dashboard", "kiosk_lock"), called)
            assertEquals(listOf("friendly_name"), strings(receipt, "applied"))
            assertEquals(listOf("home_dashboard"), strings(receipt, "pending"))
            assertEquals("partial", receipt.getString("status"))
            assertTrue(strings(receipt, "errors").single().contains("kiosk_lock"))
            assertEquals("Imported", config.friendlyName)
        }
    }

    @Test fun importAndRevisionReportQueuedKioskWorkBeforeItsSuccessfulOrRefusedCompletion() {
        for (revision in listOf(false, true)) for (success in listOf(false, true)) {
            withRealConfigFixture { config, fixture ->
                assertTrue(config.commitKioskLock(false))
                var actuations = 0
                val runtime = rig(sharedConfig = config, kioskApply = { actuations++; success })
                runtime.sysfs.blockNextWrite("$RELAY_BASE/relay1")
                val worker = kotlin.concurrent.thread { submitNative(runtime, "relay1", "ON") }
                try {
                    assertTrue(runtime.sysfs.blockEntered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    field(fixture.server, "applySetting", { key: String, value: String ->
                        check(key == "kiosk_lock")
                        io.panelassistant.android.requestKioskSetting(config, { runtime.commands }, value) { false }
                    })
                    capabilities(fixture, Capabilities(appCanSu = true, networkAdb = true))
                    val bundle = ConfigBundle.fromValues(mapOf("friendly_name" to "Imported", "kiosk_lock" to "true"))
                    val path = if (revision) {
                        val revisions = readField(fixture.server, "revisions") as RevisionStore
                        "/api/v1/config/revisions/${revisions.snapshot(bundle)}/restore"
                    } else "/api/v1/config/import"
                    testApplication {
                        application { fixture.mount(this) }
                        val response = client.post(path) { setBody(bundle.serialize()) }
                        assertEquals(HttpStatusCode.OK, response.status)
                        val receipt = JSONObject(response.bodyAsText())
                        assertFalse(config.kioskLock, "The real worker has not applied the queued lock")
                        assertEquals(0, actuations)
                        assertEquals("Imported", config.friendlyName)
                        assertEquals(listOf("friendly_name"), strings(receipt, "applied"))
                        assertEquals(listOf("kiosk_lock"), strings(receipt, "pending"))
                        assertEquals("partial", receipt.getString("status"))
                    }
                } finally {
                    runtime.sysfs.blockRelease.countDown()
                    worker.join(20_000)
                    barrier(runtime, "kiosk_lock")
                    runtime.close()
                }
                assertEquals(1, actuations)
                assertEquals(success, config.kioskLock)
            }
        }
    }

    @Test fun fullBackupRestoreReportsQueuedKioskBeforeLateSuccessOrRefusal() {
        for (success in listOf(false, true)) {
            withRealConfigFixture { config, fixture ->
                assertTrue(config.commitKioskLock(false))
                var actuations = 0
                val runtime = rig(sharedConfig = config, kioskApply = { actuations++; success })
                runtime.sysfs.blockNextWrite("$RELAY_BASE/relay1")
                val worker = CompletableFuture.supplyAsync { submitNative(runtime, "relay1", "ON") }
                val persistence = readField(config.prefs, "persistence") as JdbcStatePersistence
                var receipt = ""
                try {
                    assertTrue(runtime.sysfs.blockEntered.await(10, TimeUnit.SECONDS))
                    field(fixture.server, "applySetting", { key: String, value: String ->
                        check(key == "kiosk_lock")
                        requestKioskSetting(config, { runtime.commands }, value) { false }
                    })
                    capabilities(fixture, Capabilities(appCanSu = true, networkAdb = true))
                    testApplication {
                        application { fixture.mount(this) }
                        val response = client.post("/api/v1/restore") {
                            setBody(backup("\"friendly_name\":\"Restored\",\"kiosk_lock\":\"true\""))
                        }
                        assertEquals(HttpStatusCode.OK, response.status)
                        assertEquals("started", JSONObject(response.bodyAsText()).getString("status"))
                        assertTrue(awaitCondition { !InstallProgress.running })
                        receipt = InstallProgress.json()
                        val status = JSONObject(receipt)
                        val result = status.getJSONObject("result")
                        assertEquals("Restored", config.friendlyName)
                        assertEquals("Restored", persistence.initialize()["friendly_name"])
                        assertEquals(false, persistence.initialize()["kiosk_lock"])
                        assertFalse(config.kioskLock, "The real worker is still held")
                        assertEquals(0, actuations)
                        assertEquals("partial", result.getString("status"))
                        assertEquals("partial", result.getJSONObject("config").getString("status"))
                        assertEquals(1, result.getJSONObject("config").getInt("items"))
                        assertTrue(result.getJSONObject("config").optString("detail").contains("pending: kiosk_lock"))
                        assertEquals("restore-settings-pending", status.getJSONObject("presentation").getString("code"))
                    }
                } finally {
                    runtime.sysfs.blockRelease.countDown()
                    try {
                        worker.get(20, TimeUnit.SECONDS)
                        barrier(runtime, "kiosk_lock")
                    } finally { runtime.close() }
                }
                assertEquals(1, actuations)
                assertEquals(success, config.kioskLock)
                assertEquals(success, persistence.initialize()["kiosk_lock"])
                assertEquals(receipt, InstallProgress.json(), "Late work does not rewrite the initial receipt")
            }
        }
    }

    @Test fun fullBackupRestoreCountsAnAcknowledgedKioskAsCompleted() = withRealConfigFixture { config, fixture ->
        assertTrue(config.commitKioskLock(false))
        val persistence = readField(config.prefs, "persistence") as JdbcStatePersistence
        var actuations = 0
        val runtime = rig(sharedConfig = config, kioskApply = { actuations++; true })
        try {
            field(fixture.server, "applySetting", { key: String, value: String ->
                check(key == "kiosk_lock")
                requestKioskSetting(config, { runtime.commands }, value) { false }
            })
            capabilities(fixture, Capabilities(appCanSu = true, networkAdb = true))
            testApplication {
                application { fixture.mount(this) }
                val response = client.post("/api/v1/restore") {
                    setBody(backup("\"friendly_name\":\"Restored\",\"kiosk_lock\":\"true\""))
                }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("started", JSONObject(response.bodyAsText()).getString("status"))
                assertTrue(awaitCondition { !InstallProgress.running })
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                assertEquals("Restored", config.friendlyName)
                assertTrue(config.kioskLock)
                assertEquals("Restored", persistence.initialize()["friendly_name"])
                assertEquals(true, persistence.initialize()["kiosk_lock"])
                assertEquals(1, actuations)
                assertEquals("succeeded", result.getString("status"))
                assertEquals("succeeded", result.getJSONObject("config").getString("status"))
                assertEquals(2, result.getJSONObject("config").getInt("items"))
                assertEquals("restore-completed", status.getJSONObject("presentation").getString("code"))
            }
        } finally { runtime.close() }
    }

    @Test fun fullBackupRestoreKeepsPendingWorkAcrossLaterFailuresAndRollback() {
        for (failure in listOf("refused", "throw", "reconfigure")) withRealConfigFixture { config, fixture ->
            val refuseLive = failure != "reconfigure"
            assertTrue(config.commitKioskLock(false))
            assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("touch_sound")), "false"))
            val before = config.friendlyName
            val called = mutableListOf<String>()
            val persistence = readField(config.prefs, "persistence") as JdbcStatePersistence
            var actuations = 0
            val runtime = rig(sharedConfig = config, kioskApply = { actuations++; true })
            runtime.sysfs.blockNextWrite("$RELAY_BASE/relay1")
            val worker = CompletableFuture.supplyAsync { submitNative(runtime, "relay1", "ON") }
            try {
                assertTrue(runtime.sysfs.blockEntered.await(10, TimeUnit.SECONDS))
                field(fixture.server, "applySetting", { key: String, value: String ->
                    called += key
                    when {
                        key == "kiosk_lock" -> requestKioskSetting(config, { runtime.commands }, value) { false }
                        refuseLive && key == "touch_sound" && value == "true" -> {
                            if (failure == "throw") error("later live handler threw")
                            LiveSettingRequestOutcome.REJECTED
                        }
                        else -> LiveSettingRequestOutcome.APPLIED
                    }
                })
                var reconfigurations = 0
                field(fixture.server, "onReconfigure", { _: Set<String> ->
                    if (!refuseLive && reconfigurations++ == 0) error("reconfigure refused after live dispatch")
                })
                capabilities(fixture, Capabilities(appCanSu = true, networkAdb = true))
                testApplication {
                    application { fixture.mount(this) }
                    val response = client.post("/api/v1/restore") {
                        val laterLive = if (refuseLive) ",\"touch_sound\":\"true\"" else ""
                        setBody(backup("\"friendly_name\":\"Restored\",\"kiosk_lock\":\"true\"$laterLive"))
                    }
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertEquals("started", JSONObject(response.bodyAsText()).getString("status"))
                    assertTrue(awaitCondition { !InstallProgress.running })
                    val status = JSONObject(InstallProgress.json())
                    val result = status.getJSONObject("result")
                    assertEquals(if (refuseLive) listOf("kiosk_lock", "touch_sound") else listOf("kiosk_lock"),
                        called.take(if (refuseLive) 2 else 1), "Force pending before the later failure")
                    assertEquals(before, config.friendlyName, "The admitted restore still rolls configuration back")
                    assertFalse(config.kioskLock)
                    assertEquals(0, actuations)
                    assertEquals(before, persistence.initialize()["friendly_name"])
                    assertEquals(false, persistence.initialize()["kiosk_lock"])
                    assertEquals("rolled_back", result.getJSONObject("rollback").getString("status"))
                    assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
                    assertEquals(1, result.getJSONObject("config").getInt("items"))
                    assertTrue(result.getJSONObject("config").optString("detail").contains("pending: kiosk_lock"))
                    assertEquals("partial", result.getString("status"))
                    assertEquals("restore-partial", status.getJSONObject("presentation").getString("code"))
                }
            } finally {
                runtime.sysfs.blockRelease.countDown()
                try {
                    worker.get(20, TimeUnit.SECONDS)
                    barrier(runtime, "kiosk_lock")
                } finally { runtime.close() }
            }
            assertFalse(config.kioskLock, "The existing rollback OFF wins after the worker drains")
            assertEquals(false, persistence.initialize()["kiosk_lock"])
            assertEquals(1, actuations, "The queued rollback OFF replaces the older kiosk work")
        }
    }

    @Test fun anUnsignedBackupRestorePreviewSkipsAChangedTrustedCertificate() {
        val key = io.panelassistant.android.security.HaServerTrust.SETTING_KEY
        val pem = org.json.JSONObject.quote(javaClass.getResource("/ha-server-trust/selfB.pem")!!.readText())
        for (peer in listOf("192.168.50.20", "127.0.0.1")) withRealConfigFixture { config, fixture ->
            assertTrue(config.setHaConnection("https://ha.example:8123", "access-token"))
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = peer
                    }
                    fixture.mount(this)
                }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    setBody(backup("\"friendly_name\":\"Restored\",\"$key\":$pem"))
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val body = JSONObject(response.bodyAsText())
                assertTrue(key in strings(body, "config_skipped"), peer)
                assertEquals(1, body.getInt("config_keys"), peer)
            }
        }
    }

    private fun backup(values: String) =
        backupArchive("""{"kind":"ha-paneld-backup","schema":${SettingsRegistry.SCHEMA},"config":{$values}}""")

    @Test fun previewAndImportSkipUnsupportedKioskOnButRetainSupportedSettings() {
        for ((eligible, directSu) in listOf(false to false, true to false, false to true, true to true)) {
            withRealConfigFixture { config, fixture ->
                config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
                assertTrue(config.commitKioskLock(false))
                val available = directSu
                var actuated = false
                val coordinator = kioskSetting(
                    canEnable = { available }, actuate = { actuated = true; true }, persist = config::commitKioskLock,
                )
                field(fixture.server, "applySetting", { key: String, value: String ->
                    check(key == "kiosk_lock")
                    if (coordinator(value == "true")) LiveSettingRequestOutcome.APPLIED
                    else LiveSettingRequestOutcome.REJECTED
                })
                capabilities(fixture, Capabilities(appCanSu = eligible, networkAdb = directSu, canControlBootChime = true))
                val bundle = ConfigBundle.fromValues(mapOf("friendly_name" to "Imported", "kiosk_lock" to "true")).serialize()
                testApplication {
                    application { fixture.mount(this) }
                    val preview = client.post("/api/v1/config/import?dry_run=1") { setBody(bundle) }
                    assertEquals(HttpStatusCode.OK, preview.status)
                    val json = JSONObject(preview.bodyAsText())
                    val changes = json.getJSONArray("changes")
                    assertEquals(available, (0 until changes.length()).any { changes.getJSONObject(it).getString("key") == "kiosk_lock" })
                    assertEquals(if (available) emptyList() else listOf("kiosk_lock"), strings(json, "skipped"))
                    assertEquals("Before", config.friendlyName)
                    assertFalse(actuated)
                    val applied = client.post("/api/v1/config/import?expected_cfg=" + json.getString("expected_cfg")) { setBody(bundle) }
                    assertEquals(HttpStatusCode.OK, applied.status)
                    val receipt = JSONObject(applied.bodyAsText())
                    assertEquals(if (available) "applied" else "partial", receipt.getString("status"))
                    assertEquals(if (available) emptyList() else listOf("kiosk_lock"), strings(receipt, "skipped"))
                    assertEquals("Imported", config.friendlyName)
                    assertEquals(available, config.kioskLock)
                    assertEquals(available, actuated)
                }
            }
        }
    }

    @Test fun rootlessImportAdmitsKioskOffCleanup() = withRealConfigFixture { config, fixture ->
        assertTrue(config.commitKioskLock(true))
        var cleanup = false
        val coordinator = kioskSetting(
            canEnable = { false }, actuate = { cleanup = true; false }, persist = config::commitKioskLock,
        )
        field(fixture.server, "applySetting", { _: String, value: String ->
            if (coordinator(value == "true")) LiveSettingRequestOutcome.APPLIED else LiveSettingRequestOutcome.REJECTED
        })
        capabilities(fixture, Capabilities())
        val bundle = ConfigBundle.fromValues(mapOf("kiosk_lock" to "false")).serialize()
        testApplication {
            application { fixture.mount(this) }
            val response = client.post("/api/v1/config/import") { setBody(bundle) }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("applied", JSONObject(response.bodyAsText()).getString("status"))
            assertFalse(config.kioskLock)
            assertTrue(cleanup)
        }
    }

    @Test fun lateLiveRefusalReturnsJsonAndNamesAlreadyCommittedOrdinarySettings() {
        for (deferred in listOf(false, true)) {
            withRealConfigFixture { config, fixture ->
                config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
                config.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_idle_return_min")), "5")
                assertTrue(config.commitKioskLock(false))
                capabilities(fixture, Capabilities(appCanSu = true, networkAdb = true))
                val authority = LiveSettingAuthority(setOf("dashboard_idle_return_min"))
                val coordinator = kioskSetting(
                    canEnable = { false }, actuate = { error("root disappeared before actuation") }, persist = config::commitKioskLock,
                )
                field(fixture.server, "applySetting", { key: String, value: String ->
                    if (key == "dashboard_idle_return_min") {
                        authority.applyOrQueueOutcome(key, value, null) { appliedKey, appliedValue, _ ->
                            if (deferred) LiveSettingApplyResult.DEFERRED else {
                                config.setRaw(requireNotNull(SettingsRegistry.spec(appliedKey)), appliedValue)
                                LiveSettingApplyResult.APPLIED
                            }
                        }
                    } else {
                        check(key == "kiosk_lock")
                        if (coordinator(value == "true")) LiveSettingRequestOutcome.APPLIED else LiveSettingRequestOutcome.REJECTED
                    }
                })
                testApplication {
                    application { fixture.mount(this) }
                    val bundle = ConfigBundle.fromValues(linkedMapOf(
                        "friendly_name" to "Imported", "dashboard_idle_return_min" to "7", "kiosk_lock" to "true",
                    )).serialize()
                    val response = client.post("/api/v1/config/import") { setBody(bundle) }
                    val text = response.bodyAsText()
                    assertTrue(response.headers["Content-Type"].orEmpty().startsWith("application/json"), text)
                    assertTrue(text.trim().startsWith("{"), text)
                    val receipt = JSONObject(text)
                    assertTrue(receipt.has("applied"), text)
                    assertEquals("partial", receipt.getString("status"))
                    assertEquals(if (deferred) listOf("friendly_name") else listOf("friendly_name", "dashboard_idle_return_min"), strings(receipt, "applied"))
                    assertEquals(if (deferred) "5" else "7", config.dashboardIdleReturnMin.toString())
                    assertEquals(if (deferred) mapOf("dashboard_idle_return_min" to "7") else emptyMap(), authority.pendingSnapshot())
                    assertTrue(receipt.getJSONArray("errors").toString().contains("kiosk_lock"))
                    assertEquals("Imported", config.friendlyName)
                    assertFalse(config.kioskLock)
                }
            }
        }
    }

    @Test fun rootlessImportAndRevisionRestoreOmitUnavailableDefaultsWithoutPartial() = withRealConfigFixture { config, fixture ->
        config.attachProfile(object : io.panelassistant.android.device.DeviceProfile by io.panelassistant.android.control.fakeProfile() {
            override val settingDefaults = mapOf("silence_boot_chime" to "false")
        })
        val observations = readField(fixture.server, "managementObservations") as ManagementObservations
        val initial = requireNotNull(observations.snapCache.peek())
        fun resetCapabilities(caps: Capabilities) {
            observations.snapCache.set(initial)
            capabilities(fixture, caps)
        }
        resetCapabilities(Capabilities())
        val called = mutableListOf<String>()
        field(fixture.server, "applySetting", { key: String, _: String ->
            called += key
            LiveSettingRequestOutcome.REJECTED
        })
        val defaults = mapOf(
            "friendly_name" to "Rootless import",
            "network_adb" to "false",
            "adb_keep_off" to "false",
            "silence_boot_chime" to "false",
        )
        val bundle = ConfigBundle.fromValues(defaults).serialize()
        val revisions = readField(fixture.server, "revisions") as RevisionStore
        val revId = revisions.snapshot(ConfigBundle.fromValues(defaults + ("friendly_name" to "Rootless revision"), kind = ConfigBundle.KIND_REVISION))
        testApplication {
            application { fixture.mount(this) }
            val imported = client.post("/api/v1/config/import") { setBody(bundle) }
            assertEquals(HttpStatusCode.OK, imported.status)
            val importReceipt = JSONObject(imported.bodyAsText())
            assertEquals("applied", importReceipt.getString("status"))
            assertEquals(emptyList<String>(), strings(importReceipt, "skipped"))
            assertEquals(emptyList<String>(), strings(importReceipt, "warnings"))
            assertEquals(listOf("friendly_name"), strings(importReceipt, "applied"))
            assertEquals("Rootless import", config.friendlyName)

            resetCapabilities(Capabilities())
            val restored = client.post("/api/v1/config/revisions/$revId/restore")
            assertEquals(HttpStatusCode.OK, restored.status)
            val revReceipt = JSONObject(restored.bodyAsText())
            assertEquals("restored", revReceipt.getString("status"))
            assertEquals(emptyList<String>(), strings(revReceipt, "skipped"))
            assertEquals(emptyList<String>(), strings(revReceipt, "warnings"))
            assertEquals("Rootless revision", config.friendlyName)
            assertEquals(emptyList<String>(), called)

            resetCapabilities(Capabilities())
            val withChoice = client.post("/api/v1/config/import") {
                setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Real choice", "silence_boot_chime" to "true")).serialize())
            }
            assertEquals(HttpStatusCode.OK, withChoice.status)
            val choiceReceipt = JSONObject(withChoice.bodyAsText())
            assertEquals("partial", choiceReceipt.getString("status"))
            assertEquals(listOf("silence_boot_chime"), strings(choiceReceipt, "skipped"))
            assertEquals(emptyList<String>(), called)

            // Enabling network_adb while rooted then losing su makes restoring network_adb=false a real skip.
            assertTrue(config.setNetworkAdbEnabled(true))
            resetCapabilities(Capabilities())
            val differingDryRun = client.post("/api/v1/config/import?dry_run=1") {
                setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Differing import", "network_adb" to "false")).serialize())
            }
            assertEquals(HttpStatusCode.OK, differingDryRun.status)
            assertEquals(listOf("network_adb"), strings(JSONObject(differingDryRun.bodyAsText()), "skipped"))

            resetCapabilities(Capabilities())
            val differingImport = client.post("/api/v1/config/import") {
                setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Differing import", "network_adb" to "false")).serialize())
            }
            assertEquals(HttpStatusCode.OK, differingImport.status)
            val differingReceipt = JSONObject(differingImport.bodyAsText())
            assertEquals("partial", differingReceipt.getString("status"))
            assertEquals(listOf("network_adb"), strings(differingReceipt, "skipped"))

            val differingRevId = revisions.snapshot(ConfigBundle.fromValues(
                mapOf("friendly_name" to "Differing revision", "network_adb" to "false"),
                kind = ConfigBundle.KIND_REVISION,
            ))
            resetCapabilities(Capabilities())
            val differingRevision = client.post("/api/v1/config/revisions/$differingRevId/restore")
            assertEquals(HttpStatusCode.OK, differingRevision.status)
            val differingRevReceipt = JSONObject(differingRevision.bodyAsText())
            assertEquals("partial", differingRevReceipt.getString("status"))
            assertEquals(listOf("network_adb"), strings(differingRevReceipt, "skipped"))

            // Pending network_adb=true in LiveSettingAuthority also prevents silent omission of network_adb=false.
            assertTrue(config.setNetworkAdbEnabled(false))
            field(fixture.server, "pendingLiveSettings", { mapOf("network_adb" to "true") })
            resetCapabilities(Capabilities())
            val pendingImport = client.post("/api/v1/config/import") {
                setBody(ConfigBundle.fromValues(mapOf("friendly_name" to "Pending import", "network_adb" to "false")).serialize())
            }
            assertEquals(HttpStatusCode.OK, pendingImport.status)
            val pendingReceipt = JSONObject(pendingImport.bodyAsText())
            assertEquals("partial", pendingReceipt.getString("status"))
            assertEquals(listOf("network_adb"), strings(pendingReceipt, "skipped"))
            assertEquals(emptyList<String>(), called)
        }
    }

    @Test fun legacyModeDoesNotOverrideImportCapabilitySkipping() = withRealConfigFixture { config, fixture ->
        config.edit { putBoolean("device_local_hardened_security", true) }
        capabilities(fixture, Capabilities())
        testApplication {
            application { fixture.mount(this) }
            val bundle = ConfigBundle.fromValues(
                mapOf("friendly_name" to "Imported", "network_adb" to "true"),
            ).serialize()
            val preview = client.post("/api/v1/config/import?dry_run=1") { setBody(bundle) }
            assertEquals(HttpStatusCode.OK, preview.status, preview.bodyAsText())
            assertTrue(strings(JSONObject(preview.bodyAsText()), "skipped").contains("network_adb"))
            assertFalse(config.friendlyName == "Imported")
            val applied = client.post("/api/v1/config/import") { setBody(bundle) }
            assertEquals(HttpStatusCode.OK, applied.status, applied.bodyAsText())
            assertTrue(strings(JSONObject(applied.bodyAsText()), "skipped").contains("network_adb"))
            assertEquals("Imported", config.friendlyName)
            assertFalse(config.networkAdbEnabled)
        }
    }

    @Test fun savedRevisionSkipsLostKioskCapabilityAndReportsDurableState() = withRealConfigFixture { config, fixture ->
        val observations = readField(fixture.server, "managementObservations") as ManagementObservations
        val initial = requireNotNull(observations.snapCache.peek())
        fun resetCapabilities(caps: Capabilities) {
            observations.snapCache.set(initial)
            capabilities(fixture, caps)
        }
        resetCapabilities(Capabilities(appCanSu = true, networkAdb = true, canControlBootChime = true))
        var canEnable = true
        val kiosk = kioskSetting(canEnable = { canEnable }, actuate = { true }, persist = config::commitKioskLock)
        field(fixture.server, "applySetting", { key: String, value: String ->
            if (key == "kiosk_lock") {
                if (kiosk(value == "true")) LiveSettingRequestOutcome.APPLIED else LiveSettingRequestOutcome.REJECTED
            } else LiveSettingRequestOutcome.APPLIED
        })
        testApplication {
            application { fixture.mount(this) }
            suspend fun save(values: Map<String, String>) = client.post("/api/v1/config/import") {
                setBody(ConfigBundle.fromValues(values).serialize())
            }
            assertEquals(HttpStatusCode.OK, save(mapOf("friendly_name" to "Historical", "kiosk_lock" to "true")).status)
            assertTrue(config.kioskLock)
            resetCapabilities(Capabilities(appCanSu = true, networkAdb = true, canControlBootChime = true))
            assertEquals(HttpStatusCode.OK, save(mapOf("friendly_name" to "Current", "kiosk_lock" to "false")).status)
            val revisions = readField(fixture.server, "revisions") as RevisionStore
            val historical = revisions.list().first { it.second.values["friendly_name"] == "Historical" }
            assertEquals("true", revisions.get(historical.first)?.values?.get("kiosk_lock"))
            val current = revisions.snapshot(ConfigBundle.fromValues(
                mapOf("friendly_name" to "Current", "kiosk_lock" to "false"),
                kind = ConfigBundle.KIND_REVISION,
            ))
            resetCapabilities(Capabilities(appCanSu = true, networkAdb = true, canControlBootChime = true))
            assertEquals(HttpStatusCode.OK, client.post("/api/v1/config/revisions/${historical.first}/restore").status)
            assertTrue(config.kioskLock)
            canEnable = false
            resetCapabilities(Capabilities())
            val cleanup = client.post("/api/v1/config/revisions/$current/restore")
            assertEquals(HttpStatusCode.OK, cleanup.status)
            assertFalse(strings(JSONObject(cleanup.bodyAsText()), "skipped").contains("kiosk_lock"))
            assertFalse(config.kioskLock)
            resetCapabilities(Capabilities())
            val response = client.post("/api/v1/config/revisions/${historical.first}/restore")
            assertEquals(HttpStatusCode.OK, response.status)
            val receipt = JSONObject(response.bodyAsText())
            assertEquals("partial", receipt.getString("status"))
            assertTrue(strings(receipt, "skipped").contains("kiosk_lock"))
            assertEquals("Historical", config.friendlyName)
            assertFalse(config.kioskLock)
        }
    }

    @Test fun lateRevisionRefusalNamesAlreadyCommittedKeys() = withRealConfigFixture { config, fixture ->
        capabilities(fixture, Capabilities(appCanSu = true, networkAdb = true))
        val kiosk = kioskSetting(canEnable = { false }, actuate = { error("must refuse") }, persist = config::commitKioskLock)
        field(fixture.server, "applySetting", { key: String, value: String ->
            if (key == "kiosk_lock" && !kiosk(value == "true")) LiveSettingRequestOutcome.REJECTED
            else LiveSettingRequestOutcome.APPLIED
        })
        val revisions = readField(fixture.server, "revisions") as RevisionStore
        val id = revisions.snapshot(ConfigBundle.fromValues(linkedMapOf("friendly_name" to "Historical", "kiosk_lock" to "true"), kind = ConfigBundle.KIND_REVISION))
        testApplication {
            application { fixture.mount(this) }
            val response = client.post("/api/v1/config/revisions/$id/restore")
            assertEquals(HttpStatusCode.OK, response.status)
            val receipt = JSONObject(response.bodyAsText())
            assertEquals("partial", receipt.getString("status"))
            assertEquals(listOf("friendly_name"), strings(receipt, "applied"))
            assertTrue(strings(receipt, "errors").any { it.contains("kiosk_lock") })
            assertEquals("Historical", config.friendlyName)
            assertFalse(config.kioskLock)
        }
    }

    private fun capabilities(fixture: PaneldServerHttpFixture, caps: Capabilities) {
        val observations = readField(fixture.server, "managementObservations") as ManagementObservations
        val previous = requireNotNull(observations.snapCache.peek())
        observations.snapCache.set(ManagementSnapshot(
            previous.facts, previous.live, caps, previous.capabilityRows, previous.privilege,
            previous.densityCur, previous.densityBase, previous.fontScale, previous.wifiChronic,
        ))
    }

    private fun strings(json: JSONObject, name: String): List<String> = json.getJSONArray(name).let { array ->
        (0 until array.length()).map(array::getString)
    }

    private fun withRealConfigFixture(block: (Config, PaneldServerHttpFixture) -> Unit) = withFullReadServer(block)
    private fun field(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
    private fun readField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
}
