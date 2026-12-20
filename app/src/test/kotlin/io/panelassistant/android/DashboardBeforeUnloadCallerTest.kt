package io.panelassistant.android

import android.webkit.JsResult
import android.webkit.WebChromeClient
import io.panelassistant.android.DashboardRendererRig.Companion.SIGNED_IN
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A page's `beforeunload` prompt, answered by the activity's own WebChromeClient.
 *
 * A touchless wall panel must never stop navigation behind a "leave this page?" dialog, even when a
 * dashboard card installs a `beforeunload` handler. Answering `onJsBeforeUnload` with `confirm()` and
 * returning `true` lets navigation proceed without showing a dialog.
 */
class DashboardBeforeUnloadCallerTest {
    private val rig = DashboardRendererRig(SIGNED_IN)
    private lateinit var client: WebChromeClient

    @Before fun wire() {
        client = DashboardActivity::class.java.getDeclaredMethod("dashboardChromeClient", java.lang.Long.TYPE)
            .apply { isAccessible = true }
            .invoke(rig.activity, rig.get("rendererGeneration")) as WebChromeClient
    }

    @After fun release() {
        rig.close()
    }

    @Test fun beforeUnloadPromptIsAnsweredWithLeaveWithoutShowingADialog() {
        val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace/0")
        rig.show(page)
        val result = JsResult()

        val handled = client.onJsBeforeUnload(page, "${DashboardRendererRig.HA}/lovelace/0", "Unsaved changes", result)

        assertTrue("client handled the prompt without WebView's default dialog", handled)
        assertTrue("client answered leave (confirm)", result.isConfirmed)
        assertFalse("client did not stay on page (cancel)", result.isCanceled)
    }

    @Test fun beforeUnloadPromptWithBlankOrNullFieldsStillLeavesCleanly() {
        val result = JsResult()

        val handled = client.onJsBeforeUnload(null, null, null, result)

        assertTrue("client still handles prompt with null message/url", handled)
        assertTrue("client still answers leave", result.isConfirmed)
        assertFalse("client did not cancel", result.isCanceled)
    }

    @Test fun confirmPromptOnStaleSurfaceStillCancelsAsControl() {
        // Control proving the JsResult test seam distinguishes confirm() from cancel().
        val stalePage = RecordingWebView("${DashboardRendererRig.HA}/lovelace/0")
        val result = JsResult()

        val handled = client.onJsConfirm(stalePage, "${DashboardRendererRig.HA}/lovelace/0", "Delete?", result)

        assertTrue(handled)
        assertTrue("stale surface refuses interactive confirm", result.isCanceled)
        assertFalse("stale surface does not confirm interactive dialog", result.isConfirmed)
    }
}
