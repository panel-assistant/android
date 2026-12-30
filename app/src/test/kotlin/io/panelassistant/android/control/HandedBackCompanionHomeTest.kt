package io.panelassistant.android.control

import io.panelassistant.android.Config
import io.panelassistant.android.confirmHomeTakeover
import io.panelassistant.android.haUrl
import io.panelassistant.android.homeHandedBack
import io.panelassistant.android.homeTakeoverPending
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.preservePreviousHome
import io.panelassistant.android.previousHomeComponent
import io.panelassistant.android.setupEverCompleted
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class HandedBackCompanionHomeTest : PanelRuntimeRig() {
    @Test fun explicitHandbackToCompanionSurvivesRestart() {
        exercise(ActivityRef("com.vendor.launcher", "com.vendor.launcher.Home"), reclaimed = false)
        exercise(ActivityRef("io.homeassistant.companion.android", "io.homeassistant.companion.android.launch.LaunchActivity"), reclaimed = true)
    }

    private fun exercise(original: ActivityRef, reclaimed: Boolean) {
        val own = "io.github.maxlyth.hapaneld"
        val dashboard = ActivityRef(own, "io.panelassistant.android.DashboardActivity")
        val homes = listOf(dashboard, original)
        val device = FakeSystemEnv(
            ownPackage = own, installed = homes.map { it.pkg }.toSet(), homes = homes, default = original,
        )
        val daemon = FakeDaemon(
            replies = homes.associate { "SETHOME ${it.component}" to "OK" },
            onSend = { command ->
                homes.firstOrNull { command == "SETHOME ${it.component}" }?.let { device.default = it }
            },
        )
        fun controller(store: Config): SystemController {
            val env = object : SystemEnv by device {
                override fun homeTakeoverAllowed() = store.setupEverCompleted
                override fun homeTakeoverPending() = store.homeTakeoverPending
                override fun homeHandedBack() = store.homeHandedBack
                override fun previousHomeComponent() = store.previousHomeComponent
                override fun preservePreviousHome() = store.preservePreviousHome(defaultHome(), homeActivities())
                override fun acknowledgeHomeTakeover(component: String) {
                    store.confirmHomeTakeover(homes.single { it.component == component }, defaultHome())
                }
            }
            return SystemController(env, FakeRootShell(), daemon, acquireHomeLock = { AutoCloseable {} })
        }

        val prefs = MemoryPreferences()
        val config = Config(prefs)
        assertTrue(config.preservePreviousHome(device.defaultHome(), device.homeActivities(), armTakeover = true))
        prefs.edit().putString("ha_url", "http://ha.example:8123")
            .putString("dashboard_package", SystemController.BUILTIN_DASHBOARD).commit()
        config.setupEverCompleted = true
        val panel = controller(config)
        panel.applyLauncherHomePolicy(config.launcherPackage, config.dashboardPackage, config.haUrl.isNotBlank())
        assertEquals(dashboard, device.defaultHome())
        assertFalse(config.homeTakeoverPending)

        val result = HandBackHomeController(
            ownedMarkers = { TameOwnedMarkers.Ready(emptyMap()) },
            packageStates = { pkgs -> pkgs.associateWith { HandBackHomePolicy.PackageState(device.isInstalled(it), false) } },
            homeCandidates = { device.homeActivities().map {
                HandBackHomePolicy.HomeCandidate(it.pkg, it.component, enabled = true)
            } },
            clearDesiredState = config::clearHandBackDesiredState,
            restoreOwned = {},
            enable = { error("both HOME candidates are already enabled") },
            setHome = { panel.setHomeActivity(it, restoringHome = true) },
            observeHome = { device.defaultHome()?.component },
            previousHomeComponent = { config.previousHomeComponent },
            ownPackage = own,
        ).handBack(emptySet())
        assertTrue((result as HandBackHomeController.Result.Done).outcome.uninstallSafe)
        assertEquals(original, device.defaultHome())

        val fresh = Config(prefs)
        assertFalse(fresh.homeTakeoverPending)
        assertEquals("", fresh.launcherPackage)
        assertEquals(original.component, fresh.previousHomeComponent)
        val restarted = controller(fresh)
        val startup = RendererPreparationCoordinator(
            builtinPackage = SystemController.BUILTIN_DASHBOARD,
            state = { RendererPreparationState(fresh.dashboardPackage, fresh.haUrl, fresh.rendererLaunchPending) },
            borrow = { error("already configured") },
            persist = { error("already configured") },
        ).reconcileStartup(
            ensureHome = { pkg, ready -> restarted.applyLauncherHomePolicy(fresh.launcherPackage, pkg, ready) },
            launchHome = restarted::launchHome,
        )
        assertEquals(RendererPreparationCoordinator.Result.ALREADY_READY, startup)
        assertEquals("default HOME after service restart", original, device.defaultHome())

        // Panel launcher wants HOME again: while Android still names the Companion, the panel is not ready.
        fun mismatch() = restarted.homeUiProof(fresh.dashboardPackage, adminUiVisible = false).reason == "home_mismatch"
        assertFalse("the handed-back HOME is as it should be", mismatch())
        fresh.setLauncherPackage(own)
        assertEquals("Panel launcher chosen, HOME still elsewhere", reclaimed, mismatch())
        fresh.setLauncherPackage("")
        assertFalse("the hand-back is remembered", mismatch())

        // Choosing the panel dashboard again takes HOME back from the Companion, never from a vendor launcher.
        fresh.setDashboardPackage(original.pkg)
        fresh.setDashboardPackage(SystemController.BUILTIN_DASHBOARD)
        restarted.applyLauncherHomePolicy(fresh.launcherPackage, fresh.dashboardPackage, fresh.haUrl.isNotBlank())
        assertEquals("HOME after choosing the dashboard again", if (reclaimed) dashboard else original, device.defaultHome())
    }
}
