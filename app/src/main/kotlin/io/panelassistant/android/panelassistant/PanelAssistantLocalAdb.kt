package io.panelassistant.android.panelassistant

import org.json.JSONObject

/** Administrator-only operations. This door is never exposed to the browser/UI dispatcher. */
internal interface PanelAssistantLocalAdb {
    /** Whether the hello offers local ADB: only when this panel could reach its root endpoint. */
    fun offered(): Boolean = true
    fun session(token: String, granted: Boolean)
    /** The accepted session [token] ended, however it ended; nothing is known about when the next one comes. */
    fun sessionEnded(token: String) {}
    /** Wait until a fresh certificate refusal may release this session's managed ADB lease. */
    fun certificateRecoveryWaitMs(): Long? = null
    /** The current connection attempt failed certificate validation. Recheck admission at the wire. */
    suspend fun recoverCertificate(admit: () -> Boolean) {}
    suspend fun request(op: String, args: JSONObject, admit: () -> Boolean, onPending: () -> Unit = {}): PanelAssistantManageReply
}
