package io.panelassistant.android.http

import io.panelassistant.android.LiveSettingApplyResult
import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RestoreSettingsAvailabilityTest {
    /** Every backup carries this setting, and most panels' firmware has no recorder: nothing was left out. */
    @Test fun aPanelWithoutTheFirmwareLogRecorderTakesEitherChoiceWithoutAWarning() {
        for (choice in listOf("true", "false")) {
            val values = mapOf("stop_firmware_log_recorder" to choice)
            assertEquals(emptyList<String>(), unavailableRestoreSettings(values, Capabilities()))
            val plan = RestoreConfigPlan(values, emptyList(), emptyList())
            assertEquals(plan, plan.withAvailableLiveSettings(Capabilities()))
        }
    }

    @Test fun lapsedSuRestoreStillDispatchesFirmwareLogRecorderChoice() = runBlocking {
        for (switchInitially in listOf("1", "0")) {
            PaneldServerHttpFixture().use { fixture ->
                fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
                val spec = requireNotNull(SettingsRegistry.spec(SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY))
                fixture.config.setRaw(spec, "true")
                var switchProp = switchInitially
                var suAvailable = false
                val writes = mutableListOf<String>()
                val root = object : io.panelassistant.android.platform.RootShell {
                    override fun available() = suAvailable
                    override fun run(cmd: String) = runClassified(cmd) == io.panelassistant.android.platform.RootRunOutcome.RAN_OK
                    override fun runClassified(cmd: String): io.panelassistant.android.platform.RootRunOutcome {
                        writes += cmd
                        if (!suAvailable) return io.panelassistant.android.platform.RootRunOutcome.NO_LAUNCH
                        switchProp = cmd.substringAfterLast(' ')
                        return io.panelassistant.android.platform.RootRunOutcome.RAN_OK
                    }
                    override fun runOutput(cmd: String): String? = null
                    override fun runBytes(cmd: String): ByteArray? = null
                }
                val recorder = io.panelassistant.android.control.FirmwareLogRecorder(
                    stopWanted = { fixture.config.getRaw(spec) == "true" },
                    readSwitch = { switchProp },
                    root = root,
                )
                val calls = mutableListOf<Pair<String, String>>()
                val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
                val executor = executor(
                    fixture, authority, calls,
                    capabilities = Capabilities(hasFirmwareLogRecorder = false),
                    firmwareLogRecorder = recorder,
                )
                val ticket = requireNotNull(InstallProgress.start("restore"))
                try {
                    executor.execute(
                        RestoreConfigPlan(
                            mapOf("friendly_name" to "Restored", SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY to "false"),
                            emptyList(), emptyList(),
                        ),
                        null, null, null, null, emptyList(), false,
                        emptyList(), null, ticket,
                    )
                    val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                    assertTrue(calls.contains(SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY to "false"))
                    if (switchInitially == "1") {
                        assertEquals("succeeded", result.getString("status"))
                        assertEquals("false", fixture.config.getRaw(spec))
                        // When su returns later, applyAtStart must honour the persisted false choice.
                        suAvailable = true
                        recorder.applyAtStart()
                        assertEquals("1", switchProp)
                        assertEquals(emptyList<String>(), writes)
                    } else {
                        assertEquals("failed", result.getString("status"))
                        assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
                        assertEquals("Before", fixture.config.friendlyName)
                    }
                } finally {
                    InstallProgress.finish(ticket, "test cleanup")
                }
            }
        }
    }

    @Test fun lapsedPermissionPortalRestoreStillClearsUsbAdbPersist() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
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
            assertTrue(config.setUsbAdbPersist(true))
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(
                fixture, authority, calls,
                capabilities = Capabilities(canPersistUsbAdb = false),
                applyUsbAdbPersist = controls::applyUsbAdbPersist,
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(
                        mapOf("friendly_name" to "Portal restored", "usb_adb_persist" to "false"),
                        emptyList(), emptyList(),
                    ),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                assertTrue(calls.contains("usb_adb_persist" to "false"))
                assertFalse("lapsed permission must still clear usb_adb_persist=false", config.usbAdbPersist)
                assertEquals("Portal restored", config.friendlyName)
                assertEquals("Restore completed", status.getString("message"))
                assertEquals("succeeded", result.getString("status"))
                assertEquals("succeeded", result.getJSONObject("config").getString("status"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
                controls.closeUsbAdbPersistence()
            }
        }
    }

    @Test fun lapsedSuRestoreReportsDifferingWithheldNetworkAdbOffAsPartial() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            assertTrue(config.setNetworkAdbEnabled(true))
            config.setSilenceBootChime(false)
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(
                fixture, authority, calls,
                capabilities = Capabilities(networkAdb = false, canControlBootChime = false),
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(
                        mapOf(
                            "friendly_name" to "Restored panel",
                            "network_adb" to "false",
                            "silence_boot_chime" to "true",
                        ),
                        emptyList(), emptyList(),
                    ),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                assertEquals(emptyList<Pair<String, String>>(), calls)
                assertEquals("Restored panel", config.friendlyName)
                assertTrue("withheld network_adb=false was not silently cleared", config.networkAdbEnabled)
                assertEquals("partial", result.getString("status"))
                assertEquals("partial", result.getJSONObject("config").getString("status"))
                assertTrue(status.getString("message").contains("Network ADB"))
                assertTrue(status.getString("message").contains("Silence boot chime"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun pendingOrLeaseMaskedNetworkAdbOwnershipStillReportsWithheldOffAsPartial() = runBlocking {
        // Case 1: queued network_adb=true in LiveSettingAuthority while config.networkAdbEnabled is still false.
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            assertFalse(config.networkAdbEnabled)
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            authority.applyOrQueueOutcome("network_adb", "true", "false") { _, _, _ -> LiveSettingApplyResult.DEFERRED }
            assertEquals("true", authority.pendingSnapshot()["network_adb"])
            val executor = executor(
                fixture, authority, calls,
                capabilities = Capabilities(networkAdb = false),
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("friendly_name" to "Restored", "network_adb" to "false"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                assertEquals(emptyList<Pair<String, String>>(), calls)
                assertEquals("partial", result.getString("status"))
                assertTrue(status.getString("message").contains("Network ADB"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }

        // Case 2: helper lease masks isPersisted() as false while durable adbOpenedByHelper is true.
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            assertTrue(config.setAdbOpenedByHelper(true))
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(
                fixture, authority, calls,
                capabilities = Capabilities(networkAdb = false),
                configLiveValues = { mapOf("network_adb" to "false") },
            )
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("friendly_name" to "Restored", "network_adb" to "false"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                assertEquals(emptyList<Pair<String, String>>(), calls)
                assertEquals("partial", result.getString("status"))
                assertTrue(status.getString("message").contains("Network ADB"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun unavailableDefaultLiveSettingsAreOmittedQuietlyWhileRealChoicesAreSkipped() = runBlocking {
        val bare = Capabilities()
        val offNeedsNothing = mapOf(
            "usb_adb_persist" to "false",
            "bluetooth_proxy" to "false",
            SettingsRegistry.ZIGBEE_SUPERVISION_KEY to "false",
            "voice_enabled" to "false",
            "room_noise_sensor" to "false",
            "adaptive_volume" to "false",
        )
        val defaults = mapOf(
            "friendly_name" to "Restored panel",
            "network_adb" to "false",
            "adb_keep_off" to "false",
            "silence_boot_chime" to "true",
            "wake_on_wave" to "false",
            "microphone_mute" to "false",
            "adaptive_volume_quiet_percent" to "70",
        ) + offNeedsNothing
        assertEquals(emptyList<String>(), unavailableRestoreSettings(defaults, bare))
        val filteredDefaults = RestoreConfigPlan(defaults, emptyList(), emptyList()).withAvailableLiveSettings(bare)
        assertEquals(mapOf("friendly_name" to "Restored panel") + offNeedsNothing, filteredDefaults.values)
        assertTrue(filteredDefaults.warnings.isEmpty())
        assertTrue(filteredDefaults.skipped.isEmpty())

        val currentBefore = mapOf("network_adb" to "true", "silence_boot_chime" to "false")
        assertEquals(
            listOf("network_adb", "silence_boot_chime"),
            unavailableRestoreSettings(
                mapOf("network_adb" to "false", "silence_boot_chime" to "true"),
                bare,
                differsFromCurrent = { spec, desired -> currentBefore[spec.key] != null && currentBefore[spec.key] != desired },
            ),
        )

        val realChoices = mapOf(
            "network_adb" to "true",
            "adb_keep_off" to "true",
            "silence_boot_chime" to "false",
            "presence_mode" to "automatic",
            "wake_on_wave" to "true",
            "microphone_mute" to "true",
            "adaptive_volume_quiet_percent" to "50",
        )
        assertEquals(realChoices.keys.toList(), unavailableRestoreSettings(realChoices, bare))
        val filteredChoices = RestoreConfigPlan(realChoices, emptyList(), emptyList()).withAvailableLiveSettings(bare)
        assertTrue(filteredChoices.values.isEmpty())
        assertEquals(realChoices.keys.toList(), filteredChoices.skipped)
        assertEquals(realChoices.size, filteredChoices.warnings.size)

        val sharedWave = mapOf("gesture_overrides" to "{}", "wake_on_wave" to "true")
        assertEquals(emptyList<String>(), unavailableRestoreSettings(sharedWave, bare))
        val filteredWave = RestoreConfigPlan(sharedWave, emptyList(), emptyList()).withAvailableLiveSettings(bare)
        assertEquals(mapOf("gesture_overrides" to "{}"), filteredWave.values)
        assertTrue(filteredWave.skipped.isEmpty())
        assertTrue(filteredWave.warnings.isEmpty())

        PaneldServerHttpFixture().use { fixture ->
            fixture.config.attachProfile(object : io.panelassistant.android.device.DeviceProfile by io.panelassistant.android.control.fakeProfile() {
                override val settingDefaults = mapOf("silence_boot_chime" to "false")
            })
            assertEquals(
                emptyList<String>(),
                unavailableRestoreSettings(mapOf("silence_boot_chime" to "false"), bare) { fixture.config.effectiveDefault(it, bare) },
            )
            assertEquals(
                listOf("silence_boot_chime"),
                unavailableRestoreSettings(mapOf("silence_boot_chime" to "true"), bare) { fixture.config.effectiveDefault(it, bare) },
            )
        }

        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(fixture, authority, calls, capabilities = bare, refuseBootChime = true)
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(defaults, emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                assertEquals("Restored panel", fixture.config.friendlyName)
                assertEquals(offNeedsNothing.entries.map { it.toPair() }, calls)
                assertTrue(authority.pendingSnapshot().isEmpty())
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                assertEquals("Restore completed", status.getString("message"))
                assertEquals("succeeded", result.getString("status"))
                assertEquals("succeeded", result.getJSONObject("config").getString("status"))
                assertEquals("", result.getJSONObject("config").optString("detail"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun zigbeeSupervisionOffRestoresCleanlyOnUnsupportedPanelsWhileOnIsSkipped() {
        val offValues = mapOf(SettingsRegistry.ZIGBEE_SUPERVISION_KEY to "false")
        assertEquals(emptyList<String>(), unavailableRestoreSettings(offValues, Capabilities()))
        val onValues = mapOf(SettingsRegistry.ZIGBEE_SUPERVISION_KEY to "true")
        assertEquals(listOf(SettingsRegistry.ZIGBEE_SUPERVISION_KEY), unavailableRestoreSettings(onValues, Capabilities()))
        assertEquals(
            emptyList<String>(),
            unavailableRestoreSettings(onValues, Capabilities(zigbeeSupervision = true)),
        )
    }

    @Test fun rootlessRestorePersistsSupportedValuesWithoutAdbIntent() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(fixture, authority, calls)
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("friendly_name" to "Restored panel", "dashboard_idle_return_min" to "7", "network_adb" to "true", "silence_boot_chime" to "false"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                assertEquals("Restored panel", fixture.config.friendlyName)
                assertEquals("7", fixture.config.dashboardIdleReturnMin.toString())
                assertTrue(fixture.config.silenceBootChime)
                assertEquals(listOf("dashboard_idle_return_min" to "7"), calls)
                assertTrue(authority.pendingSnapshot().isEmpty())
                val status = JSONObject(InstallProgress.json())
                val result = status.getJSONObject("result")
                assertEquals("partial", result.getString("status"))
                assertEquals("partial", result.getJSONObject("config").getString("status"))
                assertEquals(2, result.getJSONObject("config").getInt("items"))
                assertTrue(result.getJSONObject("config").optString("detail").contains("Network ADB: not restored"))
                assertTrue(result.getJSONObject("config").optString("detail").contains("Silence boot chime: not restored"))
                assertFalse(InstallProgress.running)
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun supportedLiveFailureRollsBackPersistedValuesWithoutTryingUnavailableAdb() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_idle_return_min")), "5")
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(fixture, authority, calls, refusedIdleReturn = "7")
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("friendly_name" to "Restored panel", "dashboard_idle_return_min" to "7", "network_adb" to "true"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                assertEquals("Before", fixture.config.friendlyName)
                assertEquals("5", fixture.config.dashboardIdleReturnMin.toString())
                assertTrue(calls.contains("dashboard_idle_return_min" to "7"))
                assertTrue(calls.contains("dashboard_idle_return_min" to "5"))
                assertFalse(calls.any { it.first == "network_adb" })
                assertFalse(authority.pendingSnapshot().containsKey("network_adb"))
                val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                assertEquals("failed", result.getString("status"))
                assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    @Test fun supportedBootChimeFailureStillRollsBackInsteadOfSkipping() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
            fixture.config.setSilenceBootChime(false)
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(fixture, authority, calls,
                capabilities = Capabilities(canControlBootChime = true), refuseBootChime = true)
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("friendly_name" to "Restored panel", "silence_boot_chime" to "true"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                assertTrue(calls.contains("silence_boot_chime" to "true"))
                assertTrue(calls.contains("silence_boot_chime" to "false"))
                assertEquals("Before", fixture.config.friendlyName)
                assertFalse(fixture.config.silenceBootChime)
                val result = JSONObject(InstallProgress.json()).getJSONObject("result")
                assertEquals("failed", result.getString("status"))
                assertEquals("rolled_back", result.getJSONObject("config").getString("status"))
            } finally {
                InstallProgress.finish(ticket, "test cleanup")
            }
        }
    }

    private fun executor(
        fixture: PaneldServerHttpFixture,
        authority: LiveSettingAuthority,
        calls: MutableList<Pair<String, String>>,
        refusedIdleReturn: String? = null,
        capabilities: Capabilities = Capabilities(networkAdb = false),
        refuseBootChime: Boolean = false,
        firmwareLogRecorder: io.panelassistant.android.control.FirmwareLogRecorder? = null,
        applyUsbAdbPersist: ((Boolean) -> io.panelassistant.android.control.ControlApplyOutcome)? = null,
        configLiveValues: () -> Map<String, String> = { emptyMap() },
    ): RestoreExecutor {
        val config = fixture.config
        val projection = ConfigValueProjection(
            config = config, configLiveValues = configLiveValues, renderedLiveValues = { emptyMap() },
            pendingLiveSettings = authority::pendingSnapshot, stalledLiveSettings = { emptySet() },
            proximityJson = { error("no page") }, powerSafetyJson = { error("no page") }, haAreaCatalogJson = { error("no page") },
        )
        val renderer = RendererPreparationCoordinator(
            builtinPackage = "builtin", state = { RendererPreparationState("external", "") },
            borrow = { null }, persist = { true },
        )
        val system = SystemController(object : SystemEnv {
            override val ownPackage = "io.panelassistant.android"
            override fun isInstalled(pkg: String) = false
            override fun launchComponent(pkg: String): String? = null
            override fun homeActivities(): List<ActivityRef> = emptyList()
            override fun defaultHome(): ActivityRef? = null
            override fun directStart(component: String) = true
        })
        return AcceptedConfigTransaction.restoreExecutor(
            appContext = fixture.context, config = config, capabilities = { capabilities },
            transaction = {
                AcceptedConfigTransaction(
                    config = config, revisions = RevisionStore(fixture.directory), rendererPreparation = renderer,
                    system = system, values = projection,
                    applySetting = { key, value ->
                        authority.applyOrQueueOutcome(key, value, null) { appliedKey, appliedValue, _ ->
                            calls += appliedKey to appliedValue
                            when {
                                appliedKey == SettingsRegistry.STOP_FIRMWARE_LOG_RECORDER_KEY && firmwareLogRecorder != null -> {
                                    config.commitRaw(requireNotNull(SettingsRegistry.spec(appliedKey)), appliedValue)
                                    when (firmwareLogRecorder.apply(stop = appliedValue.toBooleanStrict())) {
                                        io.panelassistant.android.control.ControlApplyOutcome.APPLIED -> LiveSettingApplyResult.APPLIED
                                        io.panelassistant.android.control.ControlApplyOutcome.UNAVAILABLE -> LiveSettingApplyResult.UNAVAILABLE
                                        io.panelassistant.android.control.ControlApplyOutcome.FAILED -> LiveSettingApplyResult.FAILED
                                    }
                                }
                                appliedKey == "usb_adb_persist" && applyUsbAdbPersist != null -> {
                                    when (applyUsbAdbPersist(appliedValue.toBooleanStrict())) {
                                        io.panelassistant.android.control.ControlApplyOutcome.APPLIED -> LiveSettingApplyResult.APPLIED
                                        io.panelassistant.android.control.ControlApplyOutcome.UNAVAILABLE -> LiveSettingApplyResult.UNAVAILABLE
                                        io.panelassistant.android.control.ControlApplyOutcome.FAILED -> LiveSettingApplyResult.FAILED
                                    }
                                }
                                appliedKey == "network_adb" -> LiveSettingApplyResult.UNAVAILABLE
                                appliedKey == "silence_boot_chime" && refuseBootChime && appliedValue == "true" -> LiveSettingApplyResult.FAILED
                                appliedKey == "dashboard_idle_return_min" && appliedValue == refusedIdleReturn -> LiveSettingApplyResult.FAILED
                                else -> {
                                    SettingsRegistry.spec(appliedKey)?.let { config.setRaw(it, appliedValue) }
                                    LiveSettingApplyResult.APPLIED
                                }
                            }
                        }
                    },
                    onEntityTargetChanged = {}, setEntityLearningEnabled = { true }, effectiveDashboardIsBuiltin = { false },
                    requestTameReconcileAfterCommit = { true }, snapInvalidate = {}, onReconfigure = {},
                )
            },
            restoreCompanion = { error("no Companion") }, profileAdmin = null,
            onProfileRestart = { error("no profiles") }, onProfileRestartAbort = { error("no profiles") },
            onDurableStateRestored = { error("no state") }, onWakeWordsChanged = { error("no wake words") },
        )
    }

    /** Every panel's own backup carries the switch, so a panel without a radio must restore its backup in full. */
    @Test fun `the Bluetooth proxy restores as off without a radio and as on only with one`() {
        val without = Capabilities()
        assertEquals(emptyList<String>(), unavailableRestoreSettings(mapOf("bluetooth_proxy" to "false"), without))
        assertEquals(listOf("bluetooth_proxy"), unavailableRestoreSettings(mapOf("bluetooth_proxy" to "true"), without))
        assertEquals(emptyList<String>(), unavailableRestoreSettings(mapOf("bluetooth_proxy" to "true"), Capabilities(hasBluetoothLe = true)))
    }
}
