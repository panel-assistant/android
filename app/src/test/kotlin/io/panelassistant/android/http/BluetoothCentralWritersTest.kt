package io.panelassistant.android.http

import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.panelassistant.BluetoothCentral
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettings
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.requestLiveSetting
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The household Bluetooth proxy switch and each way an owner overrides it on one panel, through the entry points
 * production uses. The scan reads the stored switch when the proxy is refreshed, so every change must reach that refresh.
 */
internal class BluetoothCentralWritersTest : PanelRuntimeRig() {
    private val rigs = mutableListOf<Rig>()
    private val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet())

    /** Each refresh of the scan, as whether it may bring up Android's permission page. */
    private val refreshes = LinkedBlockingQueue<Boolean>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() {
        runBlocking { withTimeout(10_000) { scope.coroutineContext.job.cancelAndJoin() } }
        rigs.forEach { it.close() }
    }

    private fun started(): Rig = rig(
        onExternalSettingApplied = authority::discard,
        onBluetoothProxyChanged = { refreshes.add(it) },
        configure = { config ->
            config.ensurePanelId { "bluetooth_panel" }
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Bluetooth panel")
        },
    ).also { it.start(); rigs += it }

    private fun server(rig: Rig, bluetoothLe: Boolean = true): PaneldServer =
        routeServer(rig.config) { key, value ->
            requestLiveSetting(authority, rig.config, { rig.commands }, key, value, unlockKiosk = { true }, refreshAutoSleep = {})
        }.also { server ->
            fixtureSetField(server, "rendererReconcile", Mutex())
            fixtureSetField(server, "rendererRetryLock", Any())
            fixtureSetField(server, "scope", scope)
            fixtureSetField(server, "system", SystemController(object : SystemEnv {
                override val ownPackage = "io.panelassistant.android"
                override fun isInstalled(pkg: String) = false
                override fun launchComponent(pkg: String): String? = null
                override fun homeActivities(): List<ActivityRef> = emptyList()
                override fun defaultHome(): ActivityRef? = null
                override fun directStart(component: String) = false
            }))
            val observations = PaneldServer::class.java.getDeclaredField("managementObservations")
                .apply { isAccessible = true }.get(server) as ManagementObservations
            observations.snapCache.set(ManagementSnapshot(
                emptyMap(), emptyMap(), Capabilities(hasBluetoothLe = bluetoothLe), emptyList(),
                PrivilegedRouteObservation(directSuReady = false, helperRootReady = false),
                null, null, 1.0f, false,
            ))
        }

    private fun household(rig: Rig, revision: Long, on: Boolean) {
        val args = JSONObject().put("id", "fleet").put("revision", revision)
            .put("settings", JSONObject().put("bluetooth", JSONObject().put(BluetoothCentral.PROXY, on)))
        assertEquals("applied", PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(rig.config), false) { true }.outcome)
    }

    private fun refreshed(): Boolean? = refreshes.poll(5, TimeUnit.SECONDS)

    @Test fun theHouseholdSwitchStartsAndStopsTheScanWithoutOpeningAndroidSettings() = runBlocking {
        val rig = started()
        val server = server(rig)
        household(rig, 1, on = true)
        assertEquals(listOf(BluetoothCentral.PROXY), server.reconcileRendererFleet())
        assertEquals(false, refreshed())
        assertEquals(true, rig.config.bluetoothProxy)

        household(rig, 2, on = false)
        assertEquals(listOf(BluetoothCentral.PROXY), server.reconcileRendererFleet())
        assertEquals(false, refreshed())
        assertEquals(false, rig.config.bluetoothProxy)
        assertEquals(emptySet<String>(), BluetoothCentral.own(rig.config.prefs))
    }

    @Test fun aPanelSwitchedOffInHomeAssistantStaysOffUntilItsReset() = runBlocking {
        val rig = started()
        val server = server(rig)
        household(rig, 1, on = true)
        server.reconcileRendererFleet()
        assertEquals(false, refreshed())

        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "bluetooth_proxy", "OFF"))
        assertEquals(false, refreshed())
        assertEquals(setOf(BluetoothCentral.PROXY), BluetoothCentral.own(rig.config.prefs))
        household(rig, 2, on = true)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals(false, rig.config.bluetoothProxy)

        assertNull(server.applyManagedSettings(mapOf(BluetoothCentral.CLEAR_OWN to BluetoothCentral.PROXY)) { true })
        assertEquals(false, refreshed())
        assertEquals(true, rig.config.bluetoothProxy)
        assertEquals(emptySet<String>(), BluetoothCentral.own(rig.config.prefs))
    }

    @Test fun aPanelWithNoBluetoothRadioIsLeftAlone() = runBlocking {
        val rig = started()
        household(rig, 1, on = true)
        assertEquals(emptyList<String>(), server(rig, bluetoothLe = false).reconcileRendererFleet())
        assertEquals(false, rig.config.bluetoothProxy)
    }
}
