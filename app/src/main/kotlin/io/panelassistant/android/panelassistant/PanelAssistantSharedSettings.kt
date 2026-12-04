package io.panelassistant.android.panelassistant

import org.json.JSONObject

/** The shared-settings revision this panel last answered `applied` for (protocol section 25.1). */
internal data class PanelAssistantSharedSettingsRevision(val id: String, val revision: Long)

/** Where the applied revision lives: on the panel, outside its settings backup, forgotten with the Home Assistant binding. */
internal interface PanelAssistantSharedSettingsStore {
    fun applied(): PanelAssistantSharedSettingsRevision?

    /**
     * Record [applied] with the shared gesture map it carried, `{}` when it carried none, its central renderer
     * values ([RendererCentral]; null when it carried none) and its central voice record (null when it carried
     * none), in one commit.
     */
    fun record(
        applied: PanelAssistantSharedSettingsRevision,
        gestures: Map<String, String>,
        renderer: Map<String, String>? = null,
        voice: io.panelassistant.android.assist.CentralVoice? = null,
    ): Boolean

    companion object {
        /** `device_local_` and unregistered in Config: never exported, never restored. */
        internal const val ID_PREF = "device_local_shared_settings_id"
        internal const val REVISION_PREF = "device_local_shared_settings_revision"
        /** The applied fleet gesture map as a JSON object; the built-in defaults fill what it leaves out. */
        internal const val GESTURES_PREF = "device_local_shared_settings_gestures"
        /** The applied central voice record ([io.panelassistant.android.assist.CentralVoice.PREF]); empty when none. */
        internal const val VOICE_PREF = io.panelassistant.android.assist.CentralVoice.PREF

        fun of(config: io.panelassistant.android.Config): PanelAssistantSharedSettingsStore = object : PanelAssistantSharedSettingsStore {
            override fun applied(): PanelAssistantSharedSettingsRevision? = config.synchronizedTransaction {
                val id = config.prefs.getString(ID_PREF, null) ?: return@synchronizedTransaction null
                // A revision an older build applied without reading its gestures, or its renderer values, is offered
                // as none, so Panel Assistant sends it again and what it carried takes effect.
                if (!config.prefs.contains(GESTURES_PREF)) return@synchronizedTransaction null
                if (!RendererCentral.recorded(config.prefs)) return@synchronizedTransaction null
                // Likewise a revision applied before this build followed central voice settings.
                if (!config.prefs.contains(VOICE_PREF)) return@synchronizedTransaction null
                val revision = config.prefs.getLong(REVISION_PREF, 0L)
                if (PanelAssistantSharedSettings.valid(id, revision)) PanelAssistantSharedSettingsRevision(id, revision) else null
            }

            override fun record(
                applied: PanelAssistantSharedSettingsRevision,
                gestures: Map<String, String>,
                renderer: Map<String, String>?,
                voice: io.panelassistant.android.assist.CentralVoice?,
            ): Boolean = config.synchronizedTransaction {
                // The first fleet values a panel takes leave every value it shows as its own, in the same commit,
                // so a crash can never let All panels overwrite one; later values keep the own set as it is.
                val own = when {
                    renderer == null -> emptySet()
                    RendererCentral.fleet(config.prefs) == null -> RendererCentral.firstOwn(
                        renderer, { RendererCentral.current(config, it) }, { RendererCentral.available(config, it) },
                    )
                    else -> RendererCentral.own(config.prefs)
                }
                config.durableCommit {
                    putString(ID_PREF, applied.id)
                    putLong(REVISION_PREF, applied.revision)
                    putString(GESTURES_PREF, io.panelassistant.android.gesture.PanelGestures.toJson(gestures))
                    putString(RendererCentral.FLEET_PREF, RendererCentral.fleetJson(renderer))
                    putString(RendererCentral.OWN_PREF, RendererCentral.ownJson(own))
                    putString(VOICE_PREF, voice?.toJson().orEmpty())
                }
            }
        }
    }
}

internal object PanelAssistantSharedSettings {
    private val ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    private const val MAX_REVISION = (1L shl 53) - 1

    /** The hello offer: the applied id and revision, or `{}` when none was applied from this Home Assistant. */
    fun offer(store: PanelAssistantSharedSettingsStore): JSONObject = JSONObject().apply {
        store.applied()?.let { put("id", it.id).put("revision", it.revision) }
    }

    fun valid(id: String, revision: Long): Boolean = ID.matches(id) && revision in 1..MAX_REVISION

    /**
     * Run `shared_settings.apply` (section 25.3). Everything is validated before anything changes; a key under
     * `settings` this build does not know is ignored. [regrant] replaces the session's live log grant and is
     * asked only when the session holds `logs`; false means the session ended or the grant could not be recorded.
     */
    fun apply(
        args: JSONObject,
        store: PanelAssistantSharedSettingsStore,
        logsGranted: Boolean,
        regrant: (Map<String, Int>) -> Boolean,
    ): PanelAssistantManageReply {
        val invalid = PanelAssistantManageReply(
            PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantCommandProcessor.CODE_INVALID_VALUE, null,
        )
        val id = args.opt("id") as? String ?: return invalid
        // Strict: a string, a fraction or a boolean is not a revision, though optLong would coerce some of them.
        val revision = when (val raw = args.opt("revision")) {
            is Int -> raw.toLong()
            is Long -> raw
            else -> return invalid
        }
        if (!valid(id, revision)) return invalid
        val settings = args.opt("settings") as? JSONObject ?: return invalid
        val logs = if (settings.has("logs")) {
            runCatching { PanelAssistantTransportProtocol.logsGrant(settings.opt("logs") as? JSONObject) }.getOrNull() ?: return invalid
        } else {
            null
        }
        // Gestures: a map of the wrong shape is refused; an entry this build does not know keeps its default.
        // No `gestures` key means the built-in defaults.
        val gestures = if (settings.has("gestures")) {
            io.panelassistant.android.gesture.PanelGestures.parse(settings.opt("gestures")) ?: return invalid
        } else {
            emptyMap()
        }
        // Renderer: wrong shape refuses the whole apply; no `renderer` key means Panel Assistant keeps none.
        val renderer = if (settings.has("renderer")) {
            RendererCentral.parse(settings.opt("renderer")) ?: return invalid
        } else {
            null
        }
        // Central voice: a record of the wrong shape is refused; no `voice` key means Panel Assistant sets none, so
        // the panel goes back to its own voice settings, which a record never overwrote.
        val voice = if (settings.has("voice")) {
            io.panelassistant.android.assist.CentralVoice.parse(settings.opt("voice")) ?: return invalid
        } else {
            null
        }
        val applied = PanelAssistantSharedSettingsRevision(id, revision)
        val answer = PanelAssistantManageReply(
            PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, JSONObject().put("id", id).put("revision", revision),
        )
        if (store.applied() == applied) return answer
        val failed = PanelAssistantManageReply(
            PanelAssistantTransportProtocol.OUTCOME_FAILED, PanelAssistantCommandProcessor.CODE_FAILED, null,
        )
        // The settings first, the record after: a revision is recorded only once it took effect, so a failed
        // attempt is tried again by a repeat or the next hello rather than skipped as already applied.
        if (logs != null && logsGranted && !regrant(logs)) return failed
        if (!store.record(applied, gestures, renderer, voice)) return failed
        return answer
    }
}
