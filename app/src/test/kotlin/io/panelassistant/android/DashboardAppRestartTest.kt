package io.panelassistant.android

import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.scheduleDashboardAppRestart
import org.junit.Assert.*
import org.junit.Test

internal class DashboardAppRestartTest : PanelRuntimeRig() {
    private val env = FakeSystemEnv(backgroundStartsAllowed = true).apply {
        default = ActivityRef(ownPackage, "$ownPackage.DashboardActivity")
    }
    private val unavailable = PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE)

    private fun panel(secure: Boolean = false, dashboard: String = "", launcher: String = "", restart: () -> Boolean) =
        rig(systemEnv = env, sdkInt = 34, deviceSecure = secure, restartApp = restart, configure = {
            it.edit {
                putString("ha_url", "https://ha.example")
                putString("dashboard_package", dashboard)
                putString("launcher_package", launcher)
                putString("home_dashboard", "/kitchen/lights")
            }
        })

    @Test fun unsupportedPanelsNeitherOfferNorAcceptRestart() {
        for (mode in listOf("secure", "external", "otherHome", "noBackgroundStart", "admin", "unfinished")) {
            env.default = if (mode == "otherHome") null else ActivityRef(env.ownPackage, "test.DashboardActivity")
            env.backgroundStartsAllowed = mode != "noBackgroundStart"
            env.homeTakeoverAllowed = mode != "unfinished"
            val rig = panel(
                secure = mode == "secure",
                dashboard = if (mode == "external") "external.dashboard" else "",
                launcher = if (mode == "admin") env.ownPackage else "",
            ) {
                error("unexpected restart")
            }
            try {
                assertTrue(mode, "restart_app" in rig.core.nativeChannelShape().unsupported)
                assertEquals(mode, unavailable, submitNative(rig, "restart_app", "PRESS"))
            } finally {
                rig.close()
            }
        }
    }

    @Test fun restartReservesTheInstallSlotBeforeReplyAndRechecksSafetyBeforeExit() {
        val pending = mutableListOf<() -> Unit>()
        var safe = true
        var starts = 0
        val rig = panel {
            scheduleDashboardAppRestart(
                schedule = { _, action -> pending.add(action) },
                safe = { safe },
                // Simulate a boundary that lost admission so the test process can take another claim.
                restart = { starts++; false },
            )
        }
        fun press() = submitNative(rig, "restart_app", "PRESS")
        try {
            assertTrue("restart_app" in rig.core.nativeChannelShape().served)
            env.backgroundStartsAllowed = false
            assertEquals(unavailable, press())
            env.backgroundStartsAllowed = true
            val update = checkNotNull(InstallProgress.start("update"))
            try {
                assertEquals(unavailable, press())
                assertTrue(pending.isEmpty())
            } finally {
                InstallProgress.finish(update, "done")
            }
            assertEquals(PanelAssistantCommandResult.Applied, press())
            assertEquals(0, starts)
            assertEquals(unavailable, press())
            assertNull(InstallProgress.start("update"))
            safe = false
            pending.removeAt(0)()
            assertEquals(0, starts)
            safe = true
            assertEquals(PanelAssistantCommandResult.Applied, press())
            pending.removeAt(0)()
            assertEquals(1, starts)
            assertEquals("/kitchen/lights", rig.config.homeDashboard)
            assertTrue(pending.isEmpty())
        } finally {
            safe = false
            pending.forEach { it() }
            rig.close()
        }
    }

    @Test fun aRejectedPostReleasesTheSlot() {
        assertFalse(scheduleDashboardAppRestart({ _, _ -> false }, { true }, { error("not posted") }))
        InstallProgress.finish(checkNotNull(InstallProgress.start("update")), "done")
    }
}
