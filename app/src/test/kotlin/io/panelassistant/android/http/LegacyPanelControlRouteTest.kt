package io.panelassistant.android.http

import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.ScreenTimeoutController
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

internal class LegacyPanelControlRouteTest : PanelRuntimeRig() {
    private fun withLegacyMode(
        systemDaemon: FakeDaemon = FakeDaemon(),
        screenOffTimeout: ScreenTimeoutController? = null,
        block: (Rig, () -> Set<String>) -> Unit,
    ) {
        val broker = LocalApprovalBroker.instance
        fun pending() = broker.pending().map { it.id }.toSet()
        val before = pending()
        val rig = rig(
            systemDaemon = systemDaemon,
            deviceSecure = false,
            screenOffTimeout = screenOffTimeout,
            configure = { it.edit { putBoolean("device_local_hardened_security", true) } },
        )
        try {
            rig.start()
            block(rig) { pending() - before }
        } finally {
            (pending() - before).forEach { broker.deny(it) }
            rig.close()
        }
    }

    @Test fun nativeRebootRunsOnFirstCallWithLegacyPreference() {
        val daemon = FakeDaemon(replies = mapOf("REBOOT AWAIT" to "OK"))
        withLegacyMode(daemon) { rig, pending ->
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "reboot", "PRESS"))
            assertEquals(1, daemon.sent.count { it == "REBOOT AWAIT" })
            assertEquals(emptySet<String>(), pending())
        }
    }

    @Test fun nativeIdleGuardOffRestoresTimeoutOnFirstCallWithLegacyPreference() {
        var timeoutMs = Int.MAX_VALUE
        val screenTimeout = ScreenTimeoutController({ timeoutMs }) { timeoutMs = it; true }
        withLegacyMode(screenOffTimeout = screenTimeout) { rig, pending ->
            rig.config.setPreventIdleDim(true)
            rig.config.savedScreenOffTimeout = 45_000
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "prevent_idle_dim", "OFF"))
            assertFalse(rig.config.preventIdleDim)
            assertEquals(45_000, timeoutMs)
            assertEquals(emptySet<String>(), pending())
        }
    }
}
