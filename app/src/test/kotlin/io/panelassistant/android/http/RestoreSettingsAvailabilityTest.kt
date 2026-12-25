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
                    RestoreConfigPlan(mapOf("friendly_name" to "Restored panel", "ha_area" to "Kitchen", "network_adb" to "true", "silence_boot_chime" to "false"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                assertEquals("Restored panel", fixture.config.friendlyName)
                assertEquals("Kitchen", fixture.config.haArea)
                assertTrue(fixture.config.silenceBootChime)
                assertEquals(listOf("ha_area" to "Kitchen"), calls)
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
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("ha_area")), "Hall")
            val calls = mutableListOf<Pair<String, String>>()
            val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet(), bootIdentity = { "test-boot" })
            val executor = executor(fixture, authority, calls, refusedArea = "Kitchen")
            val ticket = requireNotNull(InstallProgress.start("restore"))
            try {
                executor.execute(
                    RestoreConfigPlan(mapOf("friendly_name" to "Restored panel", "ha_area" to "Kitchen", "network_adb" to "true"), emptyList(), emptyList()),
                    null, null, null, null, emptyList(), false,
                    emptyList(), null, ticket,
                )
                assertEquals("Before", fixture.config.friendlyName)
                assertEquals("Hall", fixture.config.haArea)
                assertTrue(calls.contains("ha_area" to "Kitchen"))
                assertTrue(calls.contains("ha_area" to "Hall"))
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
        refusedArea: String? = null,
        capabilities: Capabilities = Capabilities(networkAdb = false),
        refuseBootChime: Boolean = false,
    ): RestoreExecutor {
        val config = fixture.config
        val projection = ConfigValueProjection(
            config = config, configLiveValues = { emptyMap() }, renderedLiveValues = { emptyMap() },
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
                                appliedKey == "network_adb" -> LiveSettingApplyResult.UNAVAILABLE
                                appliedKey == "silence_boot_chime" && refuseBootChime && appliedValue == "true" -> LiveSettingApplyResult.FAILED
                                appliedKey == "ha_area" && appliedValue == refusedArea -> LiveSettingApplyResult.FAILED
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
