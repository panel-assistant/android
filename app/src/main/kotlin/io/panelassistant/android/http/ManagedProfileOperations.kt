package io.panelassistant.android.http

import io.panelassistant.android.ManageKind
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageTable
import io.panelassistant.android.device.profile.ManagedProfileResult
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import org.json.JSONObject

/** Only the authenticated PA service door may enter this narrow profile authority. */
internal fun registerManagedProfileOperations(
    table: ManageTable,
    registry: RuntimeProfileRegistry,
    dependencies: ProfileRouteDependencies,
) {
    table.register("profiles.managed_status", ManageKind.READ) { request ->
        if (!request.origin.isPanelAssistant || !request.origin.admitsManagedProfile()) ManageReply.refused("not_commandable")
        else registry.managedStatus().reply()
    }
    table.register("profiles.managed_apply", ManageKind.COMMAND) { request ->
        if (!request.origin.isPanelAssistant) return@register ManageReply.refused("not_commandable")
        val args = request.args
        val assignment = args.opt("assignment_id") as? String
        val intent = args.opt("intent_id") as? String
        val sequence = args.opt("sequence")
        val body = args.opt("body") as? String
        val expected = args.opt("expected_catalog_revision")
        if (assignment == null || !Regex("^[A-Za-z0-9._:-]{1,256}$").matches(assignment) ||
            intent == null || !Regex("^[a-f0-9]{64}$").matches(intent) ||
            sequence !is Number || sequence.toLong() <= 0 || sequence.toString() != sequence.toLong().toString() ||
            body == null || body.toByteArray(Charsets.UTF_8).size > MAX_PROFILE_YAML_BYTES ||
            (expected != null && (expected !is Number || expected.toString() != expected.toLong().toString()))
        ) return@register ManageReply.refused("invalid_value")
        registry.managedApply(assignment, intent, sequence.toLong(), body, (expected as? Number)?.toLong(),
            request.origin.admitsManagedProfile, dependencies.restartAllowed, dependencies.requestRestart).reply()
    }
}

private fun ManagedProfileResult.reply(): ManageReply {
    val body = JSONObject().put("ok", ok).put("status", statusJson(status))
        .put("receipt", receipt?.toJson() ?: JSONObject.NULL)
    error?.let { body.put("error", it) }
    // A profile rejection is an observed application result, so its receipt remains available to PA.
    return ManageReply("applied", null, body)
}
