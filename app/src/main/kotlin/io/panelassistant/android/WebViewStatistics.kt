package io.panelassistant.android

import java.io.File

/**
 * WebView 158 keeps its own usage statistics in a 4 MB file mapped into memory, and Android writes the
 * changed pages back every few seconds: about 2 GB a day of flash wear on a panel showing cameras.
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
