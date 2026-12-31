package io.panelassistant.android

import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import io.panelassistant.android.DashboardRendererRig.Companion.allocate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The settings screen shares the engine with the dashboard: unanswered, its dead page ends the whole app. */
class SettingsPageClientTest {
    private class Gone : RenderProcessGoneDetail() {
        override fun didCrash() = true
        override fun rendererPriorityAtExit() = 0
    }

    @Test fun aSettingsPageThatDiesClosesTheScreenAndTheAppLivesOn() {
        var closed = 0
        val client = SettingsPageClient(shown = {}, close = { closed++ })

        assertTrue("the app is not ended", client.onRenderProcessGone(allocate(WebView::class.java), Gone()))
        assertEquals("the screen closes, once", 1, closed)
    }
}
