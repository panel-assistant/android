package io.panelassistant.android

import java.io.File

/**
 * WebView can keep its own statistics in a memory-mapped file that Android flushes repeatedly.
 * WebView has no setting for it, but keeps the statistics in memory when it cannot make its folder. An
 * empty file with the folder's name does that. Call it before anything in this process starts WebView.
 */
internal fun keepWebViewStatisticsInMemory(noBackup: File) {
    runCatching {
        val folder = File(noBackup, ".webview")
        val statistics = File(folder, "BrowserMetrics")
        listOf(folder, statistics)
            .flatMap { it.listFiles().orEmpty().asList() }
            .filter { it.name.endsWith(".pma") }
            .forEach { it.delete() }
        // Neither call removes a folder that still holds something, so anything unknown is kept.
        statistics.delete()
        if (folder.isDirectory) folder.delete()
        folder.createNewFile()
    }
}
