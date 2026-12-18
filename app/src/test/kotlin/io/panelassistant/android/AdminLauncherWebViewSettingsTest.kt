package io.panelassistant.android

import io.panelassistant.android.http.PanelHealth
import io.panelassistant.android.http.PanelInfo
import io.panelassistant.android.util.WebViewUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdminLauncherWebViewSettingsTest {
    @Test fun webViewSettingsActionAndModernChromiumAbove127AreSupported() {
        assertEquals(ACTION_WEBVIEW_SETTINGS, webViewSettingsAction { it == "android.settings.WEBVIEW_SETTINGS" })
        assertNull(webViewSettingsAction { false })

        val modernVersions = listOf("128.0.6613.88", "131.0.6778.200", "138.0.7204.63", "150.0.7871.63", "156.0.8078.47")
        for (version in modernVersions) {
            val major = PanelHealth.chromiumMajor("com.android.webview $version")
            assertEquals(version.substringBefore('.').toInt(), major)
            assertFalse("Chromium $version must not be flagged too old", PanelHealth.webViewTooOld("com.android.webview $version", major))
            val (display, quirk) = PanelInfo.webViewPresentation("com.android.webview $version", major, version, major)
            assertEquals("com.android.webview $version", display)
            assertNull(quirk)
        }
        assertTrue(WebViewUpdate.compareEngine("127.0.6533.103", "128.0.6613.88")!! < 0)
        assertTrue(WebViewUpdate.compareEngine("128.0.6613.88", "131.0.6778.200")!! < 0)
        assertTrue(WebViewUpdate.compareEngine("131.0.6778.200", "150.0.7871.63")!! < 0)
        assertEquals(0, WebViewUpdate.compareEngine("131.0.6778.200", "131.0.6778.200"))
    }
}
