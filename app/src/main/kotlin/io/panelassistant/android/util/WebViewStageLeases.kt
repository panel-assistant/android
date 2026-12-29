package io.panelassistant.android.util

import org.json.JSONObject
import java.io.File
import java.io.IOException

internal const val WEBVIEW_STAGE_DIRECTORY = "webview-install"

/** Superseded receipts are kept by digest until their install outcome and both stage paths are resolved. */
internal class WebViewStageLeases(private val directory: File) {
    private val records = File(directory, "leases")

    fun write(receipt: JSONObject) {
        val digest = receipt.getString("artifact_sha256")
        require(WebViewUpdate.validReceipt(receipt))
        records.mkdirs()
        val pending = File(records, "pending")
        pending.outputStream().use {
            it.write(receipt.toString().toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        if (!pending.renameTo(File(records, digest))) throw IOException("Cannot publish WebView lease")
    }

    fun reconcile(current: String?, selected: String?): List<JSONObject> {
        if (!records.exists()) return emptyList()
        val retained = mutableListOf<JSONObject>()
        for (file in records.listFiles() ?: throw IOException("Cannot read WebView leases")) {
            if (file.name == "pending") continue
            val record = file.inputStream().use {
                JSONObject(String(BoundedStreams.readBytes(it, 4096L), Charsets.UTF_8))
            }
            require(WebViewUpdate.validReceipt(record) && record.getString("artifact_sha256") == file.name)
            when {
                // A failed handoff can leave a copy of the still-current receipt.
                file.name == current -> file.delete()
                WebViewUpdate.needsReadback(record) -> retained.add(record)
                else -> {
                    val removed = retire(file.name)
                    if (WebViewUpdate.isPackageManagerRejection(record) ||
                        (file.name == selected && record.getString("state") == "installed")
                    ) retained.add(record)
                    else if (removed) file.delete()
                }
            }
        }
        return retained
    }

    fun retire(digest: String): Boolean {
        var complete = true
        for (suffix in listOf(".apk", ".apk.part")) {
            val file = File(directory, digest + suffix)
            if (file.exists() && !(file.isFile && file.delete())) complete = false
        }
        return complete
    }
}
