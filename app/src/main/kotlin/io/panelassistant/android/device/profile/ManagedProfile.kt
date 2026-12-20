package io.panelassistant.android.device.profile

import org.json.JSONArray
import org.json.JSONObject

/** Durable receipt of one background intent. Native activation generations remain independently owned. */
data class ManagedProfileReceipt(
    val assignmentId: String,
    val intentId: String,
    val sequence: Long,
    val ref: ProfileRef?,
    val state: String,
    val generation: Long = -1,
    val error: String? = null,
    internal val bodySha256: String = "",
    // Present only when this intent created its imported revision. Never sent over the wire.
    internal val supersededImports: List<String>? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("assignment_id", assignmentId).put("intent_id", intentId).put("sequence", sequence)
        .put("ref", ref?.let { JSONObject().put("id", it.id).put("revision", it.revision) } ?: JSONObject.NULL)
        .put("state", state).apply { error?.let { put("error", it) } }

    internal fun stored(): String = toJson().put("generation", generation).put("body_sha256", bodySha256)
        .apply { supersededImports?.let { put("superseded_imports", JSONArray(it)) } }.toString()

    companion object {
        internal fun parse(raw: String): ManagedProfileReceipt? = runCatching {
            val value = JSONObject(raw)
            val ref = value.optJSONObject("ref")?.let { ProfileRef(it.getString("id"), it.getString("revision")) }
            ManagedProfileReceipt(value.getString("assignment_id"), value.getString("intent_id"), value.getLong("sequence"),
                ref, value.getString("state"), value.optLong("generation", -1), value.optString("error").ifBlank { null }, value.optString("body_sha256"),
                value.optJSONArray("superseded_imports")?.let { names -> List(names.length()) { names.getString(it) } })
        }.getOrNull()
    }
}

data class ManagedProfileResult(
    val status: ProfileStatus,
    val receipt: ManagedProfileReceipt?,
    val error: String? = null,
) {
    val ok: Boolean get() = error == null && receipt?.state !in setOf("rejected", "rolled_back")
}
