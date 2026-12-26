package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.assist.AssistPipeline
import io.panelassistant.android.assist.AssistPipelineCatalog
import io.panelassistant.android.commitPanelAssistantHaFacts
import io.panelassistant.android.haAuthSnapshot
import io.panelassistant.android.isIpv4Literal
import io.panelassistant.android.stableOwner
import io.panelassistant.android.config.normalizedHaAreaName
import io.panelassistant.android.http.HaAreaProtocol
import io.panelassistant.android.panelAssistantHaFactsRecord
import io.panelassistant.android.sensors.HaSiteMetadata
import io.panelassistant.android.sensors.HaSiteMetadataProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** This panel's Area as Panel Assistant states it: its own, the registry's areas, and whether its account may move it. */
internal data class PanelAssistantHaArea(
    /** The device's Area id, null when it has none. */
    val id: String?,
    val name: String?,
    /** The session's account may move a device (`config/device_registry/update` is admin-only). */
    val admin: Boolean,
    val areas: List<HaAreaProtocol.HaArea>,
) {
    /** The device row the Area rule works on; its name falls back to the id, as the registry read did. */
    fun deviceArea(deviceId: String?): HaAreaProtocol.PanelDeviceArea {
        val areaId = id.orEmpty()
        val areaName = name?.takeIf(String::isNotBlank)
            ?: areas.firstOrNull { it.areaId.equals(areaId, ignoreCase = true) }?.name
            ?: areaId
        return HaAreaProtocol.PanelDeviceArea(
            found = deviceId != null,
            deviceId = deviceId.orEmpty(),
            areaId = areaId,
            areaName = if (areaId.isBlank()) "" else normalizedHaAreaName(areaName),
        )
    }
}

/**
 * One panel of the roster Panel Assistant states: every panel with a session. This panel's own row is [self] and has
 * no [name], because the panel names itself; another panel always has one.
 */
internal data class PanelAssistantPanel(
    val id: String,
    val name: String?,
    /** IP literals, the address Panel Assistant reaches the panel at first. */
    val addresses: List<String>,
    val port: Int?,
    val self: Boolean,
)

/**
 * The Home Assistant facts Panel Assistant tells this panel (protocol "Home Assistant facts from Panel Assistant"):
 * its device id, Area, site, pipeline list and the roster of panels. Each is null when Panel Assistant has not
 * stated it.
 */
internal data class PanelAssistantHaFacts(
    val deviceId: String? = null,
    val area: PanelAssistantHaArea? = null,
    val site: HaSiteMetadata? = null,
    val pipelines: AssistPipelineCatalog? = null,
    val panels: List<PanelAssistantPanel>? = null,
    val relayLabels: Map<Int, String> = emptyMap(),
)

/** The `ha` object's wire form. Lenient: a malformed section is absent, never a protocol failure. */
internal object PanelAssistantHaFactsProtocol {
    const val DEVICE_ID = "device_id"
    const val AREA = "area"
    const val SITE = "site"
    const val PIPELINES = "pipelines"
    const val PANELS = "panels"
    const val RELAY_LABELS = "relay_labels"
    val SECTIONS = listOf(DEVICE_ID, AREA, SITE, PIPELINES, PANELS, RELAY_LABELS)

    private const val MAX_AREAS = 256
    private const val MAX_PIPELINES = 64
    private const val MAX_PANELS = 64
    private const val MAX_PANEL_ADDRESSES = 16
    private const val MAX_ADDRESS = 45
    private const val MAX_STRING = 255
    private const val MAX_RELAY_LABELS = 16
    private const val MAX_RELAY_LABEL_LENGTH = 64
    private val ID = Regex("^[0-9A-Za-z_-]{1,64}$")

    /** Each well-formed section of [ha], in its stored form; a malformed one is left out. */
    fun sections(ha: JSONObject?): Map<String, Any> {
        if (ha == null) return emptyMap()
        val out = LinkedHashMap<String, Any>()
        (ha.opt(DEVICE_ID) as? String)?.takeIf(ID::matches)?.let { out[DEVICE_ID] = it }
        ha.optJSONObject(AREA)?.let(::area)?.let { out[AREA] = it }
        ha.optJSONObject(SITE)?.let(::site)?.let { out[SITE] = it }
        ha.optJSONObject(PIPELINES)?.let(::pipelines)?.let { out[PIPELINES] = it }
        ha.optJSONArray(PANELS)?.let(::panels)?.let { out[PANELS] = it }
        ha.optJSONObject(RELAY_LABELS)?.let(::relayLabels)?.let { out[RELAY_LABELS] = it }
        return out
    }

    /** Read the stored sections. Coordinates are rounded again, so nothing finer than 0.01° is ever used. */
    fun facts(sections: JSONObject, nowMs: Long): PanelAssistantHaFacts {
        val area = sections.optJSONObject(AREA)?.let(::area)
        return PanelAssistantHaFacts(
            deviceId = (sections.opt(DEVICE_ID) as? String)?.takeIf(ID::matches),
            area = area?.let { stored ->
                PanelAssistantHaArea(
                    id = stored.opt("id") as? String,
                    name = stored.opt("name") as? String,
                    admin = stored.optBoolean("admin"),
                    areas = stored.getJSONArray("areas").let { rows ->
                        (0 until rows.length()).map { index ->
                            val row = rows.getJSONObject(index)
                            HaAreaProtocol.HaArea(row.getString("area_id"), row.getString("name"), row.optString("icon"))
                        }
                    },
                )
            },
            site = sections.optJSONObject(SITE)?.let { HaSiteMetadataProtocol.parse(it, nowMs) },
            pipelines = sections.optJSONObject(PIPELINES)?.let(::pipelines)?.let { stored ->
                val rows = stored.getJSONArray("pipelines")
                AssistPipelineCatalog(
                    (0 until rows.length()).map { index ->
                        val row = rows.getJSONObject(index)
                        AssistPipeline(row.getString("id"), row.getString("name"), row.opt("tts_language") as? String)
                    },
                    stored.opt("preferred_pipeline") as? String,
                )
            },
            panels = sections.optJSONArray(PANELS)?.let(::panels)?.let { rows ->
                (0 until rows.length()).map { index ->
                    val row = rows.getJSONObject(index)
                    val addresses = row.getJSONArray("addresses")
                    PanelAssistantPanel(
                        id = row.getString("id"),
                        name = row.opt("name") as? String,
                        addresses = (0 until addresses.length()).map(addresses::getString),
                        port = (row.opt("port") as? Int),
                        self = row.getBoolean("self"),
                    )
                }
            },
            relayLabels = sections.optJSONObject(RELAY_LABELS)?.let(::parseRelayLabels) ?: emptyMap(),
        )
    }

    private fun relayLabels(json: JSONObject): JSONObject {
        val out = JSONObject()
        parseRelayLabels(json).forEach { (index, label) -> out.put(index.toString(), label) }
        return out
    }

    private fun parseRelayLabels(json: JSONObject): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val index = key.toIntOrNull()?.takeIf { it in 1..MAX_RELAY_LABELS && it.toString() == key } ?: continue
            val value = (json.opt(key) as? String)?.trim()
                ?.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= MAX_RELAY_LABEL_LENGTH }
                ?: continue
            out[index] = value
        }
        return out
    }

    private fun text(value: Any?): String? = (value as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_STRING }

    private fun optionalText(json: JSONObject, key: String): Any? =
        if (json.isNull(key)) JSONObject.NULL else text(json.opt(key))

    private fun area(json: JSONObject): JSONObject? {
        val admin = json.opt("admin") as? Boolean ?: return null
        val rows = json.optJSONArray("areas") ?: return null
        val id = optionalText(json, "id") ?: return null
        val name = optionalText(json, "name") ?: return null
        val areas = JSONArray()
        for (index in 0 until minOf(rows.length(), MAX_AREAS)) {
            val row = rows.optJSONObject(index) ?: continue
            val areaId = text(row.opt("area_id")) ?: continue
            val areaName = text(row.opt("name")) ?: continue
            areas.put(JSONObject().put("area_id", areaId).put("name", areaName).put("icon", text(row.opt("icon")).orEmpty()))
        }
        return JSONObject().put("id", id).put("name", name).put("admin", admin).put("areas", areas)
    }

    /** Well-formed rows only: another panel needs a name; an address is an IP literal, never a host name. */
    private fun panels(rows: JSONArray): JSONArray {
        val out = JSONArray()
        for (index in 0 until minOf(rows.length(), MAX_PANELS)) {
            val row = rows.optJSONObject(index) ?: continue
            val id = (row.opt("id") as? String)?.takeIf(ID::matches) ?: continue
            val self = row.opt("self") as? Boolean ?: continue
            val name = text(row.opt("name"))
            if (!self && name == null) continue
            val port = (row.opt("port") as? Int)?.takeIf { it in 1..65535 }
            val stated = row.optJSONArray("addresses") ?: continue
            val addresses = JSONArray()
            for (at in 0 until minOf(stated.length(), MAX_PANEL_ADDRESSES)) {
                (stated.opt(at) as? String)?.takeIf { it.length <= MAX_ADDRESS && ipLiteral(it) }?.let(addresses::put)
            }
            out.put(
                JSONObject().put("id", id).put("addresses", addresses).put("self", self)
                    .apply { name?.let { put("name", it) }; port?.let { put("port", it) } },
            )
        }
        return out
    }

    private fun ipLiteral(value: String): Boolean =
        isIpv4Literal(value) || (':' in value && value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' })

    private fun site(json: JSONObject): JSONObject? {
        val site = HaSiteMetadataProtocol.parse(json, 0L) ?: return null
        return JSONObject().put("latitude", site.latitude).put("longitude", site.longitude)
            .put("elevation", site.elevationMeters ?: JSONObject.NULL).put("time_zone", site.timeZone)
    }

    private fun pipelines(json: JSONObject): JSONObject? {
        val rows = json.optJSONArray("pipelines") ?: return null
        val preferred = optionalText(json, "preferred_pipeline") ?: return null
        val pipelines = JSONArray()
        for (index in 0 until minOf(rows.length(), MAX_PIPELINES)) {
            val row = rows.optJSONObject(index) ?: continue
            val id = text(row.opt("id")) ?: continue
            val language = optionalText(row, "tts_language") ?: JSONObject.NULL
            pipelines.put(JSONObject().put("id", id).put("name", text(row.opt("name")) ?: id).put("tts_language", language))
        }
        return JSONObject().put("preferred_pipeline", preferred).put("pipelines", pipelines)
    }
}

/**
 * The last facts Panel Assistant stated, kept for the account its learned connection record belongs to, so they
 * outlive a restart while Panel Assistant is unreachable and a credential change forgets them. Device-local:
 * never exported or restored. Listeners hear which sections a hello or push stated.
 */
internal object PanelAssistantHaFactsStore {
    /** `device_local_` and unregistered in Config: never exported, never restored. */
    internal const val PREF = "device_local_pa_ha_facts"

    private val listeners = CopyOnWriteArraySet<(Set<String>) -> Unit>()

    /** The record this process last stored from a hello or push; a record from before the start is only a cache. */
    @Volatile private var statedRecord: String? = null

    /** The session whose hello stored the current set; only a push on that session may change it. Never persisted. */
    @Volatile private var statedSession: String? = null

    /**
     * A list of panels pushed on its own, with the stored record it replaces the list of. Never saved: it changes
     * whenever any panel's address does, and each save wears every other panel's flash. A restart falls back to the
     * list in the record until the next hello.
     */
    @Volatile private var pushedPanels: Pair<String, Any>? = null

    /**
     * Whether the stored facts were stated since the app started, so a write to Home Assistant may act on them.
     * Facts kept from before serve reads only: Home Assistant may have changed while the panel was off.
     */
    fun statedSinceStart(config: Config): Boolean =
        statedRecord != null && statedRecord == config.panelAssistantHaFactsRecord()

    fun addListener(listener: (Set<String>) -> Unit) { listeners += listener }

    fun removeListener(listener: (Set<String>) -> Unit) { listeners -= listener }

    fun read(config: Config, nowMs: Long = System.currentTimeMillis()): PanelAssistantHaFacts? = runCatching {
        current(config)?.let { PanelAssistantHaFactsProtocol.facts(it, nowMs) }
    }.getOrNull()

    /** The sections in force for the present account, null when none are stored for it. */
    private fun current(config: Config): JSONObject? {
        val record = config.panelAssistantHaFactsRecord()
        val stored = runCatching { JSONObject(record) }.getOrNull() ?: return null
        if (stored.optString("owner") != HaConnectionRoutes.ownerKey(config)) return null
        val sections = stored.optJSONObject("ha") ?: return null
        pushedPanels?.let { (of, panels) -> if (of == record) sections.put(PanelAssistantHaFactsProtocol.PANELS, panels) }
        return sections
    }

    /**
     * A bound hello states the whole set: a section it leaves out is forgotten. Listeners hear every section it
     * stated, changed or not, so a rule that could not act before (a write-back while offline) runs again.
     */
    fun replace(config: Config, route: HaConnectionRoute, ha: JSONObject?, session: String): Boolean {
        val sections = PanelAssistantHaFactsProtocol.sections(ha)
        var previousKeys: Set<String> = emptySet()
        val committed = config.synchronizedTransaction {
            // The account, not the route: a first binding moves the route's epoch as it learns it.
            if (route.owner != config.haAuthSnapshot().stableOwner()) return@synchronizedTransaction false
            previousKeys = current(config)?.let { PanelAssistantHaFactsProtocol.sections(it).keys }.orEmpty()
            val record = record(config, sections)
            // Only a set that is actually stored belongs to this session and counts as stated since the start.
            config.commitPanelAssistantHaFacts(record).also { stored ->
                if (stored) { statedSession = session; statedRecord = record; pushedPanels = null }
            }
        }
        if (committed) notify(sections.keys + (previousKeys - sections.keys))
        return committed
    }

    /**
     * A push states only the sections that changed; the others are kept. Only onto the set the hello of [session]
     * stored, and only while [admit] holds at the commit: a push from an ended or replaced session, however long it
     * waited, changes nothing. Returns the sections it took.
     */
    fun merge(config: Config, ha: JSONObject?, session: String, admit: () -> Boolean): Set<String> {
        val update = PanelAssistantHaFactsProtocol.sections(ha)
        if (update.isEmpty()) return emptySet()
        val committed = config.synchronizedTransaction {
            if (statedSession != session || !admit()) return@synchronizedTransaction false
            val previous = current(config) ?: return@synchronizedTransaction false
            update.values.singleOrNull()?.takeIf { PanelAssistantHaFactsProtocol.PANELS in update }?.let { panels ->
                pushedPanels = config.panelAssistantHaFactsRecord() to panels
                return@synchronizedTransaction true
            }
            val merged = PanelAssistantHaFactsProtocol.sections(previous).toMutableMap().apply { putAll(update) }
            val record = record(config, merged)
            config.commitPanelAssistantHaFacts(record).also { stored ->
                if (stored) { statedRecord = record; pushedPanels = null }
            }
        }
        if (!committed) return emptySet()
        notify(update.keys)
        return update.keys
    }

    /**
     * A push on the session: `ha_area.refresh` stores only its Area, `ha_facts.update` whatever it states. A refresh
     * from an older Panel Assistant carries no Area, and the panel has nothing to read it from.
     */
    fun mergePush(config: Config, op: String, args: JSONObject, session: String, admit: () -> Boolean): Set<String> {
        val stated = args.optJSONObject("ha") ?: return emptySet()
        val ha = if (op == PanelAssistantTransportProtocol.MANAGE_HA_AREA_REFRESH) {
            JSONObject().put(PanelAssistantHaFactsProtocol.AREA, stated.opt(PanelAssistantHaFactsProtocol.AREA) ?: JSONObject.NULL)
        } else stated
        return merge(config, ha, session, admit)
    }

    private fun record(config: Config, sections: Map<String, Any>): String =
        JSONObject().put("owner", HaConnectionRoutes.ownerKey(config)).put("ha", JSONObject(sections)).toString()

    private fun notify(sections: Set<String>) {
        if (sections.isEmpty()) return
        listeners.forEach { listener -> runCatching { listener(sections) } }
    }
}
