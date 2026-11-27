package io.panelassistant.android.http

import io.panelassistant.android.dashboard.SupersededDatabaseBackups
import io.panelassistant.android.panelassistant.BackupReclaimAdmission
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantManageReply
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.util.ByteLimitExceeded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal suspend fun reclaimDatabaseBackup(
    operation: String,
    args: JSONObject,
    backups: SupersededDatabaseBackups?,
    blobs: PanelAssistantBlobs,
    authenticated: HaApiSession,
    admit: BackupReclaimAdmission,
): PanelAssistantManageReply = withContext(Dispatchers.IO) {
    admit.run { null }?.let { return@withContext reclaimRefused(it) }
    if (backups == null) return@withContext reclaimRefused("unsupported")
    if (operation == "backup_reclaim_inventory") {
        val inventory = backups.inventory()
        val artifacts = JSONArray()
        inventory.artifacts.forEach { artifact ->
            artifacts.put(JSONObject().put("id", artifact.id).put("sha256", artifact.sha256).put("size", artifact.size))
        }
        val body = JSONObject().put("artifacts", artifacts)
        inventory.reason?.let { body.put("reason", it) }
        return@withContext reclaimApplied(body)
    }

    val size = args.opt("size")
    if (size !is Int && size !is Long) return@withContext reclaimRefused("invalid-request")
    val artifact = SupersededDatabaseBackups.Artifact.checked(
        args.opt("id") as? String ?: "",
        args.opt("sha256") as? String ?: "",
        (size as Number).toLong(),
    ) ?: return@withContext reclaimRefused("invalid-request")
    if (operation == "backup_reclaim_commit") {
        val result = backups.reclaim(artifact, admit)
        val body = JSONObject().put("status", result.status).put("bytes", result.bytes)
        result.reason?.let { body.put("reason", it) }
        return@withContext reclaimApplied(body)
    }

    val token = PanelAssistantBlobs.validToken(args.opt("blob_token"))
        ?: return@withContext reclaimRefused("invalid-request")
    val opened = backups.open(artifact)
    val input = opened.input ?: return@withContext reclaimRefused(opened.reason ?: "changed")
    // The open descriptor pins the inode after releasing the writer's lease. The exact stream receipt
    // must still match, and commit checks the named artifact again before removing it.
    val uploaded = try {
        input.use {
            admit.run { null }?.let { return@withContext reclaimRefused(it) }
            val carrier = blobs.forSession(authenticated) { admit.run { null } == null }
            carrier.uploadStreaming(token, "application/octet-stream", artifact.size) { output ->
                // Opening the HTTP stream can block. Recheck before sending any SQLite bytes.
                if (admit.run { null } != null) throw IOException("Backup reclaim session ended")
                input.copyTo(output)
            }
        }
    } catch (_: ByteLimitExceeded) {
        return@withContext reclaimRefused("changed")
    }
    val receipt = uploaded?.takeIf { it.size == artifact.size && it.sha256 == artifact.sha256 }
        ?: return@withContext reclaimRefused("blob-unavailable")
    reclaimApplied(JSONObject().put("blob", receipt.json()))
}

private fun reclaimApplied(body: JSONObject) =
    PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, body)

/** The wire code must be one the transport contract lists; the specific reason rides in the result. */
internal fun reclaimRefused(reason: String) = PanelAssistantManageReply(
    PanelAssistantTransportProtocol.OUTCOME_REFUSED,
    when (reason) {
        // Panel Assistant skips a panel that answers unknown_command, so a panel with no backup store costs no wait.
        "unsupported" -> PanelAssistantCommandProcessor.CODE_UNKNOWN_COMMAND
        "invalid-request" -> PanelAssistantCommandProcessor.CODE_INVALID_VALUE
        "session_closed", PanelAssistantCommandProcessor.CODE_EXPIRED -> PanelAssistantCommandProcessor.CODE_EXPIRED
        else -> PanelAssistantCommandProcessor.CODE_FAILED
    },
    JSONObject().put("code", reason),
)
