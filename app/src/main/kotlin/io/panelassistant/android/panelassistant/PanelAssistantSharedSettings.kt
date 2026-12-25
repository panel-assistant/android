package io.panelassistant.android.panelassistant

import io.panelassistant.android.assist.CentralVoice
import org.json.JSONObject

/** The shared-settings revision this panel last answered `applied` for (protocol section 25.1). */
internal data class PanelAssistantSharedSettingsRevision(val id: String, val revision: Long)

/** Where the applied revision lives: on the panel, outside its settings backup, forgotten with the Home Assistant binding. */
internal interface PanelAssistantSharedSettingsStore {
    fun applied(): PanelAssistantSharedSettingsRevision?

    /**
     * Record [applied] with its gesture map and the values it carried for each central group ([CentralGroup]; null
     * for a group it carried none for), plus the central voice record, in one commit. A group [central] does not
     * name keeps what it recorded. Nothing is written, and false returned, unless [admit] holds and [route] (the
     * sending session's route, when known) is still the panel's current route, both read inside the commit's lock:
     * an apply from a retired session must not land after an account cutover or a successor's revision.
     */
    fun record(
        applied: PanelAssistantSharedSettingsRevision,
        gestures: Map<String, String>,
        central: Map<CentralGroup, Map<String, String>?> = emptyMap(),
        voice: CentralVoice? = null,
        admit: () -> Boolean = { true },
        route: io.panelassistant.android.HaConnectionRoute? = null,
    ): Boolean

    companion object {
        /** `device_local_` and unregistered in Config: never exported, never restored. */
        internal const val ID_PREF = "device_local_shared_settings_id"
        internal const val REVISION_PREF = "device_local_shared_settings_revision"
        /** The applied fleet gesture map as a JSON object; the built-in defaults fill what it leaves out. */
        internal const val GESTURES_PREF = "device_local_shared_settings_gestures"
        internal const val VOICE_PREF = CentralVoice.PREF

        fun of(config: io.panelassistant.android.Config): PanelAssistantSharedSettingsStore = object : PanelAssistantSharedSettingsStore {
            override fun applied(): PanelAssistantSharedSettingsRevision? = config.synchronizedTransaction {
                val id = config.prefs.getString(ID_PREF, null) ?: return@synchronizedTransaction null
                // A revision an older build applied without reading its gestures, or one of its central groups, is
                // offered as none, so Panel Assistant sends it again and what it carried takes effect.
                if (!config.prefs.contains(GESTURES_PREF)) return@synchronizedTransaction null
                if (CentralGroup.ALL.any { !it.recorded(config.prefs) }) return@synchronizedTransaction null
                if (!config.prefs.contains(VOICE_PREF)) return@synchronizedTransaction null
                val revision = config.prefs.getLong(REVISION_PREF, 0L)
                if (PanelAssistantSharedSettings.valid(id, revision)) PanelAssistantSharedSettingsRevision(id, revision) else null
            }

            override fun record(
                applied: PanelAssistantSharedSettingsRevision,
                gestures: Map<String, String>,
                central: Map<CentralGroup, Map<String, String>?>,
                voice: CentralVoice?,
                admit: () -> Boolean,
                route: io.panelassistant.android.HaConnectionRoute?,
            ): Boolean = config.synchronizedTransaction {
                if (!admit()) return@synchronizedTransaction false
                if (route != null && !io.panelassistant.android.HaConnectionRoutes.isCurrent(config, route)) {
                    return@synchronizedTransaction false
                }
                // The first fleet values a panel takes for a group leave every value it shows as its own, in the same
                // commit, so a crash can never let All panels overwrite one; later values keep the own set as it is.
                val records = CentralGroup.ALL.associateWith { group ->
                    val fleet = if (central.containsKey(group)) central[group] else group.fleet(config.prefs)
                    val own = when {
                        fleet == null -> emptySet()
                        group.fleet(config.prefs) == null -> group.firstOwn(
                            fleet, { group.current(config, it) }, { group.ownAtFirst(config, it) },
                        )
                        else -> group.own(config.prefs)
                    }
                    fleet to own
                }
                config.durableCommit {
                    putString(ID_PREF, applied.id)
                    putLong(REVISION_PREF, applied.revision)
                    putString(GESTURES_PREF, io.panelassistant.android.gesture.PanelGestures.toJson(gestures))
                    putString(VOICE_PREF, voice?.toJson().orEmpty())
                    records.forEach { (group, record) ->
                        putString(group.FLEET_PREF, group.fleetJson(record.first))
                        putString(group.OWN_PREF, group.ownJson(record.second))
                    }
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
        admit: () -> Boolean = { true },
        route: io.panelassistant.android.HaConnectionRoute? = null,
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
        // Each central group: wrong shape refuses the whole apply; no section means Panel Assistant keeps none.
        val central = LinkedHashMap<CentralGroup, Map<String, String>?>()
        for (group in CentralGroup.ALL) {
            central[group] = if (settings.has(group.SECTION)) group.parse(settings.opt(group.SECTION)) ?: return invalid else null
        }
        // A missing voice record restores the panel's own voice settings.
        val voice = if (settings.has("voice")) {
            CentralVoice.parse(settings.opt("voice")) ?: return invalid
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
        if (!store.record(applied, gestures, central, voice, admit, route)) return failed
        return answer
    }
}
