package io.panelassistant.android

import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class DashboardDebuggingPolicyTest : PanelRuntimeRig() {
    @Test fun `WebView debugging follows the owner's Network ADB switch`() {
        val config = Config(proxy(mutableMapOf("device_local_hardened_security" to true)))
        val toggles = mutableListOf<Boolean>()
        updateDashboardWebViewDebugging(config) { toggles += it }
        assertTrue(config.setNetworkAdbEnabled(true))
        updateDashboardWebViewDebugging(config) { toggles += it }
        assertTrue(config.setNetworkAdbEnabled(false))
        updateDashboardWebViewDebugging(config) { toggles += it }
        assertEquals(listOf(false, true, false), toggles)
    }
}
