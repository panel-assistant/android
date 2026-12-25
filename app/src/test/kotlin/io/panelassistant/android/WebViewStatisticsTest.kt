package io.panelassistant.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** WebView keeps its statistics in memory only while it cannot make its folder. */
class WebViewStatisticsTest {
    @get:Rule val folder = TemporaryFolder()
    private val webView by lazy { File(folder.root, ".webview") }

    @Test fun aFirstStartLeavesWebViewNoFolderToMake() {
        keepWebViewStatisticsInMemory(folder.root)

        assertFalse(File(webView, "BrowserMetrics").mkdirs())
        assertEquals(0L, webView.length())
    }

    @Test fun whatAnEarlierWebViewLeftIsClearedAway() {
        File(webView, "BrowserMetrics").mkdirs()
        File(webView, "BrowserMetrics-spare.pma").writeText("spare")
        File(webView, "BrowserMetrics/BrowserMetrics-6B2DD2A4-4770.pma").writeText("statistics")

        keepWebViewStatisticsInMemory(folder.root)

        // A folder still there would refuse mkdirs() too, and WebView would use it.
        assertTrue(webView.isFile)
    }

    @Test fun aLaterStartWritesNothing() {
        keepWebViewStatisticsInMemory(folder.root)
        webView.setLastModified(1_000_000L)
        folder.root.setLastModified(1_000_000L)

        keepWebViewStatisticsInMemory(folder.root)

        assertEquals(1_000_000L, webView.lastModified())
        assertEquals(1_000_000L, folder.root.lastModified())
    }

    @Test fun anythingElseInTheFolderIsKept() {
        val other = File(webView, "something/else").apply { parentFile!!.mkdirs(); writeText("kept") }

        keepWebViewStatisticsInMemory(folder.root)

        assertEquals("kept", other.readText())
    }

    @Test fun storageThatRefusesDoesNotStopTheApp() {
        keepWebViewStatisticsInMemory(File(folder.root, "missing"))

        assertTrue(folder.root.list()!!.isEmpty())
    }
}
