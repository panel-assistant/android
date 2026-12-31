package io.panelassistant.android.dashboard

import io.panelassistant.android.util.DashboardPath
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** The resolved dashboard's configuration JSON, as the scan and the change probe both analyse it. */
internal suspend fun readDashboardConfig(
    request: suspend (JSONObject) -> JSONObject,
    resolved: String,
): String? {
    val urlPath = EntityLearningProtocol.dashboardUrlPath(resolved)
    EntityLearningProtocol.panelDashboardConfig(urlPath)?.let { return it.toString() }
    val command = JSONObject().put("type", "lovelace/config")
    if (urlPath.isNotBlank()) command.put("url_path", urlPath)
    return (request(command).opt("result") as? JSONObject)?.toString()
}

/** Pure dashboard-analysis and document-start helpers for automatic entity learning. */
object EntityLearningProtocol {
    /**
     * A dashboard the authenticated Home Assistant user can choose as this panel's home.
     *
     * @param icon the dashboard's own `mdi:*` icon name, or blank when none is set — the picker renders
     *   Home Assistant's fallback (`mdi:view-dashboard`) client-side, mirroring HA's own picker.
     * @param group `"panel"` for Home Assistant's built-in panel dashboards (Home, Energy, …) or
     *   `"dashboard"` for user-created Lovelace dashboards — HA's picker presents them as separate groups.
     */
    data class HomeDashboardChoice(
        val path: String,
        val title: String,
        val icon: String = "",
        val group: String = "dashboard",
    )

    /**
     * What the signed-in account's default dashboard resolves to, read scan-independently in the same
     * WebSocket session as the dashboard list. `explicit` is true only when the user profile or the
     * system carries a real `default_panel` — when false, "follow the account default" falls to Home
     * Assistant's own fallback panel, and setup should recommend nominating a specific dashboard instead.
     */
    data class HomeDashboardDefault(val explicit: Boolean = false, val path: String = "")

    /** CACHED marks a provisional local replay of the persisted last-resolved path while the live
     *  resolution re-runs; [resolveHomeDashboard] itself never produces it. */
    enum class HomeDashboardSource { EXPLICIT, USER_DEFAULT, SYSTEM_DEFAULT, FIRST_LEGAL, CACHED, NONE }

    /** One authenticated, list-validated renderer decision. A null path means HA reported no legal dashboards. */
    data class HomeDashboardResolution(
        val path: String? = null,
        val source: HomeDashboardSource = HomeDashboardSource.NONE,
    )

    data class BrowserObserverCosts(
        val frames: Long,
        val entities: Long,
        val frameChars: Long,
        val parseMicros: Long,
        val stringifyMicros: Long,
        val dropped: Long,
        val coalesced: Long,
    )

    data class MetricEnvelope(
        val metrics: Map<String, Pair<Long, Long>>,
        val observer: BrowserObserverCosts?,
    )

    private val ENTITY_ID = Regex("(?<![a-z0-9_])[a-z0-9_]+\\.[a-z0-9_]+(?![a-z0-9_])")
    private val TARGET_REGISTRY_ID = Regex("^[A-Za-z0-9_-]+$")
    private val TARGET_KEYS = setOf("entity_id", "device_id", "area_id", "floor_id", "label_id")
    private val EXPANDABLE_TARGET_KEYS = TARGET_KEYS - "entity_id"
    private val TEMPLATE_MARKERS = listOf("{{", "{%", "[[[", "hass.states", "states[")
    private val PSEUDO_DOMAINS = setOf("variables", "config", "hass", "state", "states", "entity")
    // Entities a card reads by itself, named nowhere in its configuration. Bubble Card reads its module
    // registry on every card; an ID Home Assistant lacks is dropped against the catalogue like any other.
    private val CARD_ENTITY_DEPENDENCIES = mapOf("custom:bubble-card" to listOf("sensor.bubble_card_modules"))

    internal const val MAX_NATIVE_BRIDGE_PAYLOAD_CHARS = 1_000_000
    internal const val MAX_OBSERVER_WS_FRAME_CHARS = 786_432
    internal const val MAX_OBSERVER_ENTITY_ID_CHARS = 255
    internal const val MAX_OBSERVER_ACCESS_IDS = 1_024
    internal const val MAX_OBSERVER_MISSING_IDS = 1_024
    internal const val MAX_OBSERVER_METRIC_IDS = 2_048

    data class ScanResult(
        val entityIds: Set<String>,
        /** Canonical HA targets suitable for `extract_from_target`. */
        val targets: List<String>,
        val unresolved: List<String>,
        val dynamicExpressions: List<DynamicExpression> = emptyList(),
    )

    data class DynamicExpression(
        val sourceLocation: String,
        val literal: String,
        val truncated: Boolean,
        val fingerprint: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("source_location", sourceLocation)
            .put("literal", literal)
            .put("truncated", truncated)
            .put("fingerprint", fingerprint)
    }

    /**
     * Scan every nested dashboard value. False-positive entity-like strings are removed against the catalog later.
     * [streamlineTemplates] is Streamline Card's remote template file; with it, or with templates kept in the
     * dashboard, each streamline card is also scanned as its expansion (entities and targets only).
     */
    fun scanDashboard(configJson: String, streamlineTemplates: JSONObject? = null): ScanResult {
        val root = JSONObject(configJson)
        val ids = linkedSetOf<String>()
        val targets = linkedSetOf<String>()
        val unresolved = linkedSetOf<String>()
        val dynamicExpressions = linkedMapOf<String, DynamicExpression>()

        fun recordDynamicExpression(value: String, path: String) {
            if (TEMPLATE_MARKERS.none(value::contains)) return
            val key = "$path\u0000$value"
            dynamicExpressions.putIfAbsent(key, DynamicExpression(
                sourceLocation = path,
                literal = value.take(MAX_DYNAMIC_EXPRESSION_LENGTH),
                truncated = value.length > MAX_DYNAMIC_EXPRESSION_LENGTH,
                fingerprint = hash(key),
            ))
        }

        fun inspectDynamicExpressions(value: Any?, path: String) {
            when (value) {
                is JSONObject -> value.keys().asSequence().toList().sorted().forEach { key ->
                    inspectDynamicExpressions(value.opt(key), "$path.$key")
                }
                is JSONArray -> for (index in 0 until value.length()) {
                    inspectDynamicExpressions(value.opt(index), "$path[$index]")
                }
                is String -> recordDynamicExpression(value, path)
            }
        }

        fun scalarIds(value: String) {
            ENTITY_ID.findAll(value.lowercase()).map { it.value }
                .filterNot { it.substringBefore('.') in PSEUDO_DOMAINS }
                .forEach(ids::add)
        }

        fun targetValues(key: String, value: Any?): Pair<Any?, Boolean> {
            fun valid(candidate: String): Boolean = when (key) {
                "entity_id" -> EntityFilterProtocol.isEntityId(candidate.lowercase())
                else -> TARGET_REGISTRY_ID.matches(candidate)
            }
            return when (value) {
                is String -> if (valid(value)) value to false else null to true
                is JSONArray -> {
                    val accepted = JSONArray()
                    var rejected = false
                    for (i in 0 until value.length()) {
                        val candidate = value.optString(i)
                        if (candidate.isNotBlank() && valid(candidate)) accepted.put(candidate) else rejected = true
                    }
                    accepted.takeIf { it.length() > 0 } to rejected
                }
                else -> null to true
            }
        }

        fun walk(value: Any?, path: String) {
            when (value) {
                is JSONObject -> {
                    val type = value.optString("type")
                    CARD_ENTITY_DEPENDENCIES[type]?.let(ids::addAll)
                    if (type == "custom:auto-entities") {
                        // Selector filters are not walked for ordinary literal IDs, but their dynamic
                        // expressions are still valuable configuration evidence. Selector admission
                        // and diagnostics belong exclusively to DashboardConfigurationLint.
                        value.opt("filter")?.let { filterValue ->
                            inspectDynamicExpressions(filterValue, "$path.filter")
                            // Include criteria remain selector-owned so an entity pattern is not
                            // mistaken for a concrete dependency. Per-entity options are ordinary
                            // child configuration, though, and can contain action targets or helper
                            // entities which must remain available when the generated row is used.
                            when (val include = (filterValue as? JSONObject)?.opt("include")) {
                                is JSONObject -> when {
                                    include.has("type") -> walk(include, "$path.filter.include")
                                    include.has("options") -> walk(include.opt("options"), "$path.filter.include.options")
                                }
                                is JSONArray -> for (index in 0 until include.length()) {
                                    include.optJSONObject(index)?.let { rule ->
                                        when {
                                            rule.has("type") -> walk(rule, "$path.filter.include[$index]")
                                            rule.has("options") ->
                                                walk(rule.opt("options"), "$path.filter.include[$index].options")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val before = ids.size + targets.size
                    val target = JSONObject()
                    for (key in TARGET_KEYS) if (value.has(key)) {
                        val (accepted, rejected) = targetValues(key, value.opt(key))
                        if (accepted != null) target.put(key, accepted)
                        if (rejected) unresolved += "$path.$key:dynamic-target"
                    }
                    value.optJSONObject("target")?.let { nested ->
                        for (key in TARGET_KEYS) if (nested.has(key)) {
                            val (accepted, rejected) = targetValues(key, nested.opt(key))
                            if (accepted != null) target.put(key, accepted)
                            if (rejected) unresolved += "$path.target.$key:dynamic-target"
                        }
                    }
                    // Literal entity IDs are collected by scalarIds while walking the same object. HA's
                    // extract_from_target is only needed for registry selectors; sending every card's
                    // entity ID turns a normal dashboard into hundreds of serial WebSocket round trips.
                    val expandableTarget = JSONObject()
                    for (key in EXPANDABLE_TARGET_KEYS) if (target.has(key)) expandableTarget.put(key, target.opt(key))
                    if (expandableTarget.length() > 0) targets += canonical(expandableTarget)
                    // The selector linter owns auto-entities filter semantics. Walking those rules as
                    // ordinary strings would incorrectly promote literal IDs from an exclude rule.
                    val keys = value.keys().asSequence().toList().sorted().filterNot {
                        type == "custom:auto-entities" && it == "filter"
                    }
                    for (key in keys) walk(value.opt(key), "$path.$key")
                    if (type.startsWith("custom:") && type != "custom:auto-entities" &&
                        before == ids.size + targets.size
                    ) {
                        unresolved += "$path:$type"
                    }
                }
                is JSONArray -> for (i in 0 until value.length()) walk(value.opt(i), "$path[$i]")
                is String -> {
                    val before = ids.size
                    scalarIds(value)
                    recordDynamicExpression(value, path)
                    if (TEMPLATE_MARKERS.any(value::contains) && ids.size == before) {
                        unresolved += "$path:dynamic-template"
                    }
                }
            }
        }
        walk(root, "dashboard")
        // Expansions add dependencies only: the dashboard's own unresolved and dynamic-expression evidence
        // stays what its configuration says, so the Entities surface does not list template internals.
        val unresolvedBefore = unresolved.toSet()
        val dynamicBefore = dynamicExpressions.keys.toSet()
        walk(StreamlineTemplates.expandedCards(root, streamlineTemplates), "dashboard.streamline")
        unresolved.retainAll(unresolvedBefore)
        dynamicExpressions.keys.retainAll(dynamicBefore)
        return ScanResult(
            entityIds = ids,
            targets = targets.toList(),
            unresolved = unresolved.toList(),
            dynamicExpressions = dynamicExpressions.values.sortedWith(compareBy({ it.sourceLocation }, { it.fingerprint })),
        )
    }

    internal const val MAX_DYNAMIC_EXPRESSION_LENGTH = 2048

    /**
     * Return the Lovelace WebSocket dashboard URL path for an already list-validated renderer route.
     * Empty selects ordinary Lovelace; non-Lovelace dashboards name their URL-path segment.
     */
    fun dashboardUrlPath(homeDashboard: String): String =
        DashboardPath.firstSegment(homeDashboard)?.takeUnless { it == "lovelace" }.orEmpty()

    /**
     * Preserve Home Assistant's dashboard ordering while reducing its WebSocket response to safe local paths.
     * `lovelace/dashboards/list` does not itself hide administrator-only dashboards, so that policy is applied
     * here using the authenticated user's role.
     */
    fun homeDashboardChoices(dashboards: JSONArray, isAdmin: Boolean): List<HomeDashboardChoice> {
        val choices = mutableListOf<HomeDashboardChoice>()
        val seenPaths = mutableSetOf<String>()
        for (index in 0 until dashboards.length()) {
            val dashboard = dashboards.optJSONObject(index) ?: continue
            if (dashboard.optBoolean("require_admin") && !isAdmin) continue
            val urlPath = dashboard.optString("url_path").trim().trim('/')
            if (urlPath.isNotBlank() && !DashboardPath.isRootSegment(urlPath)) continue
            val path = if (urlPath.isBlank() || urlPath == "lovelace") "/lovelace" else "/$urlPath"
            if (!seenPaths.add(path)) continue
            val title = dashboard.optString("title").trim().ifBlank {
                if (path == "/lovelace") "Overview" else path.removePrefix("/")
            }
            choices += HomeDashboardChoice(path, title, sanitizedIconName(dashboard.optString("icon")))
        }
        return choices
    }

    /**
     * Home Assistant's built-in panel dashboards (Home, Light, Security, …) in the frontend's own fixed
     * presentation order, reduced from the `get_panels` result. HA's dashboard picker lists these as their
     * own group ahead of user-created dashboards; they are panels, not Lovelace dashboards, so
     * `lovelace/dashboards/list` never returns them. Icons and titles are data-driven from the panel
     * registration — only the client-side fallback icon is hardcoded, mirroring HA.
     */
    fun panelDashboardChoices(panels: JSONObject?, isAdmin: Boolean): List<HomeDashboardChoice> {
        if (panels == null) return emptyList()
        return PANEL_DASHBOARD_ORDER.mapNotNull { key ->
            val panel = panels.optJSONObject(key) ?: return@mapNotNull null
            if (panel.optBoolean("require_admin") && !isAdmin) return@mapNotNull null
            val title = panel.optString("title").trim().ifBlank {
                key.replaceFirstChar { it.uppercase() }
            }
            HomeDashboardChoice("/$key", title, sanitizedIconName(panel.optString("icon")), group = "panel")
        }
    }

    /**
     * The configuration a built-in panel dashboard stands for, or null for a stored Lovelace dashboard.
     * Built-in panels (`get_panels` registers them with no config) are frontend strategies, so
     * `lovelace/config` rejects their key ("Unknown config specified"); a root strategy document is the
     * honest equivalent. Stored Lovelace url_paths must contain a hyphen, so these keys cannot collide.
     */
    fun panelDashboardConfig(urlPath: String): JSONObject? =
        if (urlPath in PANEL_DASHBOARD_ORDER) JSONObject().put("strategy", JSONObject().put("type", urlPath)) else null

    /**
     * Reduce the account's server-side default-panel reads (`frontend/get_user_data` then
     * `frontend/get_system_data`, both key `core`, field `default_panel`) to what setup needs: whether a
     * real default EXISTS, and the legal path it names. A malformed value is treated as absent rather than
     * passed through — the picker must only ever preselect a value it could itself have offered.
     */
    fun homeDashboardDefault(
        userDefault: String?,
        systemDefault: String?,
        legalChoices: List<HomeDashboardChoice>,
    ): HomeDashboardDefault {
        val resolution = resolveHomeDashboard(
            homeDashboard = "",
            userDefault = userDefault,
            systemDefault = systemDefault,
            legalChoices = legalChoices,
            allowFirstLegalFallback = false,
        )
        return resolution.path?.let { HomeDashboardDefault(explicit = true, path = it) }
            ?: HomeDashboardDefault()
    }

    /**
     * Resolve the renderer target strictly against the dashboards visible to the authenticated user.
     * Explicit routes retain their view/query/fragment, but membership is checked by dashboard root
     * (`/lovelace/0` belongs to `/lovelace`; `/alpha/view` belongs to `/alpha`). Defaults are untrusted
     * profile data and are independently checked so a stale user value cannot suppress a legal system
     * value. The final fallback is the first legal choice in Home Assistant's supplied order.
     */
    fun resolveHomeDashboard(
        homeDashboard: String,
        userDefault: String?,
        systemDefault: String?,
        legalChoices: List<HomeDashboardChoice>,
        allowFirstLegalFallback: Boolean = true,
    ): HomeDashboardResolution {
        val legal = legalChoices.mapNotNullTo(linkedSetOf()) { dashboardRoot(it.path) }
        fun admitted(raw: String?, preserveRoute: Boolean): String? {
            val candidate = normalizedDashboardCandidate(raw, preserveRoute) ?: return null
            return candidate.takeIf { dashboardRoot(it) in legal }
        }

        if (!DashboardPath.followsAccountDefault(homeDashboard)) {
            admitted(homeDashboard, preserveRoute = true)?.let {
                return HomeDashboardResolution(it, HomeDashboardSource.EXPLICIT)
            }
        }
        admitted(userDefault, preserveRoute = false)?.let {
            return HomeDashboardResolution(it, HomeDashboardSource.USER_DEFAULT)
        }
        admitted(systemDefault, preserveRoute = false)?.let {
            return HomeDashboardResolution(it, HomeDashboardSource.SYSTEM_DEFAULT)
        }
        if (allowFirstLegalFallback) legalChoices.firstOrNull { dashboardRoot(it.path) in legal }?.let {
            return HomeDashboardResolution(it.path, HomeDashboardSource.FIRST_LEGAL)
        }
        return HomeDashboardResolution()
    }

    /**
     * The canonical form of a dashboard route, admitted by exactly the rules the renderer resolution
     * uses: a legal root segment, and suffix segments free of dot segments, separators, control
     * characters and percent-encoded equivalents. Exposed so a route READ BACK from storage can be
     * admitted by the same semantics that produced it, rather than by a weaker local copy.
     */
    fun canonicalDashboardRoute(raw: String?): String? = normalizedDashboardCandidate(raw, preserveRoute = true)

    /** Accept only well-formed `mdi:` icon names; anything else renders as the client-side fallback. */
    private fun sanitizedIconName(icon: String?): String {
        val value = icon?.trim().orEmpty()
        return if (MDI_ICON_NAME.matches(value)) value else ""
    }

    /** HA frontend `PANEL_DASHBOARDS` order (ha-config-lovelace-dashboards): fixed, not sidebar order. */
    private val PANEL_DASHBOARD_ORDER = listOf("home", "light", "security", "climate", "energy", "maintenance")
    private val MDI_ICON_NAME = Regex("^mdi:[a-z0-9-]+$")

    // Route well-formedness lives in util/DashboardPath so the renderer and the `home_dashboard`
    // setting's validator cannot drift apart. Membership of the authenticated list stays here.
    private fun normalizedDashboardCandidate(raw: String?, preserveRoute: Boolean): String? =
        DashboardPath.canonical(raw, preserveRoute)

    private fun dashboardRoot(value: String): String? = DashboardPath.root(value)

    fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { key ->
            JSONObject.quote(key) + ":" + canonical(value.opt(key) ?: JSONObject.NULL)
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.opt(it) ?: JSONObject.NULL) }
        JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        is Boolean, is Number -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    fun hash(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /**
     * Observe the root HA state map without altering values. Direct reads and missing direct reads are
     * batched separately; enumeration is deliberately ignored because it is not dependency evidence.
     */
    /**
     * Optional synchronous observer port: bind(arm, stop, flush), owner(root, hass), read(owner, id,
     * present), flush(raw), drop(count, reason), and optional stop(reason). Ownership is captured
     * before accumulation; this port neither creates source identity nor enables transport.
     * A mountedEntityCardWitness port also receives get/has metadata and splits large callbacks.
     * Access-only mode delivers through that port and can be stopped without affecting page reads.
     */
    fun documentStartScript(
        haUrl: String,
        documentOrigins: Collection<String> = setOf(EntityFilterProtocol.origin(haUrl)),
        featureCostsEnabled: Boolean = true,
        observerPortName: String? = null,
        accessOnly: Boolean = false,
        mountedEntityCardWitness: Boolean = false,
    ): String {
        require(!accessOnly || observerPortName != null)
        require(!mountedEntityCardWitness || accessOnly)
        require(observerPortName == null || observerPortName.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]{0,127}")))
        val (targetWsOrigins, targetWsPath) = InjectionScript.wsTargets(haUrl, documentOrigins)
        val observerSetup = if (featureCostsEnabled) """
          const now=()=>window.performance&&typeof window.performance.now==='function'?window.performance.now():0;
          let observerFrames=0,observerEntities=0,observerFrameChars=0,observerParseMs=0,observerStringifyMs=0,
            observerDropped=0,observerCoalesced=0;
          function measuredParse(value){const started=now();try{return JSON.parse(value)}finally{observerParseMs+=Math.max(0,now()-started)}}
          function measuredStringify(value){const started=now(),encoded=JSON.stringify(value);observerStringifyMs+=Math.max(0,now()-started);return typeof encoded==='string'?encoded:''}
        """.trimIndent() else """
          function measuredParse(value){return JSON.parse(value)}
          function measuredStringify(value){const encoded=JSON.stringify(value);return typeof encoded==='string'?encoded:''}
        """.trimIndent()
        val accessCoalesced = if (featureCostsEnabled) "observerCoalesced=sat(observerCoalesced,1);" else ""
        val accessDropped = if (featureCostsEnabled) "observerDropped=sat(observerDropped,1);" else ""
        val observerMetricGuard = if (featureCostsEnabled) "&&!observerFrames&&!observerDropped&&!observerCoalesced" else ""
        val observerEnvelope = if (featureCostsEnabled) """
            out.__ha_paneld_observer={frames:observerFrames,entities:observerEntities,frame_chars:observerFrameChars,
              parse_us:Math.round(observerParseMs*1000),stringify_us:Math.round(observerStringifyMs*1000),
              dropped:observerDropped,coalesced:observerCoalesced};
        """.trimIndent() else ""
        val observerReset = if (featureCostsEnabled) """
            observerFrames=observerEntities=observerFrameChars=observerParseMs=observerStringifyMs=
              observerDropped=observerCoalesced=0;
        """.trimIndent() else ""
        val recordFrame = if (featureCostsEnabled) {
            "observerFrames=sat(observerFrames,1);observerFrameChars=sat(observerFrameChars,ev.data.length);"
        } else ""
        val recordEntity = if (featureCostsEnabled) "observerEntities=sat(observerEntities,1);" else ""
        val oversizedFrameDrop = if (featureCostsEnabled) "observerDropped=sat(observerDropped,1);" else ""
        val oversizedPayloadDrop = if (featureCostsEnabled) {
            "else observerDropped=sat(observerDropped,Math.max(1,discarded));"
        } else ""
        // The optional port is injected by a caller that owns a genuinely observed load. It is
        // deliberately absent from the default script and cannot acquire ownership from a route.
        val portSetup = if (observerPortName != null) """
          let observerPort=null,observerStopped=false,observerCalling=false,accessTimer=null,pollTimer=null;
          function stopAccessObserver(){
            observerStopped=true;
            if(accessTimer!==null)clearInterval(accessTimer);
            if(pollTimer!==null)clearInterval(pollTimer);
            seen.clear();missing.clear();
          }
          function stopObserverPort(reason){
            const old=observerPort;observerPort=null;
            ${if (accessOnly) "stopAccessObserver();" else ""}
            if(old)try{
              if(typeof old.stop==='function'){
                const result=old.stop(reason);if(result&&typeof result.then==='function')Promise.resolve(result).catch(()=>{});
              }
            }catch(e){}
          }
          function callObserverPort(method,args){
            if(!observerPort)return;
            const previousCalling=observerCalling;observerCalling=true;
            try{
              const fn=observerPort[method];if(typeof fn!=='function')throw new Error('observer_port_method');
              const result=fn.apply(observerPort,args);
              if(result&&typeof result.then==='function'){Promise.resolve(result).catch(()=>{});throw new Error('observer_port_async')}
              return result;
            }
            catch(e){stopObserverPort('collector_'+method)}
            finally{observerCalling=previousCalling}
          }
          try{observerPort=window[${JSONObject.quote(observerPortName)}]||null}catch(e){}
          ${if (accessOnly) "if(!observerPort)stopAccessObserver();" else ""}
          const observerTargets=new WeakMap(),maxCallbackChars=64*1024;
          const emptyCallbackChars='{"type":"entityLearningAccesses","payload":{"accessed":{},"missing":[]}}'.length,
            maxCountChars=String(maxCount).length;
          let callbackChars=emptyCallbackChars;
        """.trimIndent() else ""
        val flushAtIdLimit = if (mountedEntityCardWitness) """
            if(present?!seen.has(entityId)&&seen.size>=maxAccessIds:!missing.has(entityId)&&missing.size>=maxMissingIds)flush();
        """.trimEnd() else ""
        val portReadArgs = if (mountedEntityCardWitness) ",operation,states,state" else ""
        val portRead = if (observerPortName != null) """
          if(observerCalling){stopObserverPort('collector_reentrant')}
          else try{$flushAtIdLimit
            const addition=present?(seen.has(entityId)?0:entityId.length+4+maxCountChars):(missing.has(entityId)?0:entityId.length+3);
            if(addition&&callbackChars+addition>maxCallbackChars)flush();
            if(observerStopped)return;
            callbackChars+=addition;
            callObserverPort('read',[owner,entityId,present$portReadArgs]);
          }catch(e){stopObserverPort('collector_record');return}
        """.trimIndent() else ""
        val accessLimitDrop = if (observerPortName != null) "callObserverPort('drop',[1,'access_limit']);" else ""
        val missingLimitDrop = if (observerPortName != null) "callObserverPort('drop',[1,'missing_limit']);" else ""
        val portBridgeDrop = if (observerPortName != null) "callObserverPort('drop',[discarded,'bridge_refused']);" else ""
        val accessDispatch = when {
            observerPortName == null -> "try{window.haPaneldV2&&window.haPaneldV2.postMessage(JSON.stringify({type:'entityLearningAccesses',payload:JSON.parse(payload)}))}catch(e){}"
            accessOnly -> "const raw=JSON.stringify({type:'entityLearningAccesses',payload:JSON.parse(payload)});if(raw.length>maxCallbackChars)throw new Error('callback_limit');callObserverPort('flush',[raw]);"
            else -> """
              try{
                const raw=JSON.stringify({type:'entityLearningAccesses',payload:JSON.parse(payload)});
                if(raw.length>maxCallbackChars)throw new Error('callback_limit');
                callObserverPort('flush',[raw]);
                try{window.haPaneldV2&&window.haPaneldV2.postMessage(raw)}catch(e){$portBridgeDrop}
              }catch(e){stopObserverPort('collector_flush')}
            """.trimIndent()
        }
        val accessOwner = if (observerPortName != null) ",owner" else ""
        val witnessRead = if (mountedEntityCardWitness) """
                    const present=Reflect.has(t,p);
                    let state;
                    try{return state=Reflect.get(t,p,r)}
                    finally{recordAccess(p,present,owner,'get',proxy,state)}
        """.trimEnd() else ""
        val ordinaryRead = if (mountedEntityCardWitness) "" else """
                    recordAccess(p,Reflect.has(t,p)$accessOwner);
        """.trimEnd()
        val witnessHas = if (mountedEntityCardWitness) ",'has',proxy" else ""
        // Most built-in cards never read root.hass.states. They take entity states from the "states" context or,
        // from Home Assistant 2027.1, one at a time from the hub in the "entityStatesHub" context, and both are
        // fed raw states, not the proxy above. Wrapping the contexts' deliveries records those reads.
        val contextOwner = if (observerPortName != null) {
            "let owner;if(observerPort&&typeof observerPort.owned==='function'){" +
                "const root=document.querySelector('home-assistant');owner=callObserverPort('owner',[root,root&&root.hass]);" +
                "if(observerStopped||callObserverPort('owned',[owner])!==true)return value}" +
                // Without a port the access-only collector observes nothing; the legacy one still learns.
                (if (accessOnly) "else return value;" else "")
        } else ""
        val contextTarget = if (observerPortName != null) "observerTargets.set(proxy,value);" else ""
        val contextStopped = if (accessOnly) "||observerStopped" else ""
        val liveTarget = if (observerPortName != null) "observerTargets.set(proxy,s);" else ""
        val liveStopped = if (observerPortName != null) "||observerStopped" else ""
        // The hub hands out single states, so a read through it never proves a card's render by itself.
        val hubRead = if (mountedEntityCardWitness) ",'has'" else ""
        val contextSetup = """
          // Invariant, with an observer port: a context consumer reads through a recording proxy only once the
          // current load has captured its source, and that proxy stops recording when the next load arms. A
          // delivery before the capture hands over the raw map, so no context read can sit unowned beside the
          // load's own reads, and a proxy kept from an earlier load cannot join a later one.
          let contextProxies=new WeakMap(),contextGeneration=0;
          const contextKinds=new Map([['states',{make:statesProxy,callbacks:new WeakMap()}],
            ['entityStatesHub',{make:hubProxy,callbacks:new WeakMap()}]]);
          function contextStates(value,make=statesProxy){
            try{
              if(!value||typeof value!=='object'||wrapped.has(value)$contextStopped)return value;
              let proxy=contextProxies.get(value);if(proxy)return proxy;
              $contextOwner
              proxy=make(value$accessOwner,whileThisLoadLasts());
              ${contextTarget}wrapped.add(proxy);contextProxies.set(value,proxy);
              return proxy;
            }catch(e){return value}
          }
          if(typeof window.addEventListener==='function')window.addEventListener('context-request',event=>{
            try{
              const kind=event&&contextKinds.get(event.context);
              if(!kind||typeof event.callback!=='function')return;
              const callback=event.callback;
              let wrapper=kind.callbacks.get(callback);
              if(!wrapper){
                wrapper=function(value,unsubscribe){return callback.call(this,contextStates(value,kind.make),unsubscribe)};
                kind.callbacks.set(callback,wrapper);
              }
              event.callback=wrapper;
            }catch(e){}
          },true);
        """.trimIndent()
        val wrapStart = if (observerPortName != null) """
          function wrapStates(root,h,force=false){
            if(force){contextProxies=new WeakMap();contextGeneration++}
            const source=statesGetter(h);
            if(observerStopped||!root||!h||(!force&&isWrappedGetter(h)))return;
            let s=source?source():h.states;
            if(force&&observerTargets.has(s))s=observerTargets.get(s);
            if(!s||(!force&&!source&&wrapped.has(s)))return;
            const owner=callObserverPort('owner',[root,h]);
            if(observerStopped)return;
            if(source){setLiveStates(root,h,source$accessOwner);return root.hass.states}
        """.trimIndent() else """
          setInterval(()=>{
            try{
              const root=document.querySelector('home-assistant'),h=root&&root.hass,source=statesGetter(h);
              if(source){if(!isWrappedGetter(h)&&source())setLiveStates(root,h,source);return}
              const s=h&&h.states;
              if(!root||!h||!s||wrapped.has(s))return;
        """.trimIndent()
        val wrapEnd = if (observerPortName != null) """
            observerTargets.set(proxy,s);wrapped.add(proxy);root.hass=Object.assign({},h,{states:proxy});
            return proxy;
          }
          callObserverPort('bind',[(root,h)=>{try{return wrapStates(root,h,true)}catch(e){stopObserverPort('collector_wrap')}},${if (accessOnly) "stopAccessObserver" else "()=>stopObserverPort('collector_detached')"},flush]);
          if(!observerStopped)pollTimer=setInterval(()=>{try{const root=document.querySelector('home-assistant');wrapStates(root,root&&root.hass)}catch(e){stopObserverPort('collector_wrap')}},1000);
        """.trimIndent() else """
              wrapped.add(proxy); root.hass=Object.assign({},h,{states:proxy});
            }catch(e){}
          },1000);
        """.trimIndent()
        val metricsAndSocketScript = if (accessOnly) "" else """
          setInterval(()=>{
            if(!metrics.size$observerMetricGuard)return;
            const out={},discarded=metrics.size;metrics.forEach((v,k)=>out[k]=v);metrics.clear();
            ${observerEnvelope.ifEmpty { "// Cost envelope disabled." }}
            const payload=JSON.stringify(out);
            ${observerReset.ifEmpty { "// Cost counters disabled." }}
            if(payload.length<maxBridgeChars){try{window.haPaneldV2&&window.haPaneldV2.postMessage(JSON.stringify({type:'entityLearningMetrics',payload:JSON.parse(payload)}))}catch(e){}}
            ${oversizedPayloadDrop.ifEmpty { "// Cost drop tracking disabled." }}
          },5000);
          const Parent=window.WebSocket,targetWsOrigins=$targetWsOrigins,targetWsPath=$targetWsPath;
          function LearningWebSocket(url,protocols){
            const socket=protocols===undefined?new Parent(url):new Parent(url,protocols);
            try{const u=new URL(String(url),location.href);if(targetWsOrigins.includes(u.origin)&&u.pathname===targetWsPath){
              let hydrated=false,entitySubscriptionId=null;const send=socket.send;
              Object.defineProperty(socket,'send',{configurable:true,writable:true,value:function(data){
                if(typeof data==='string'){if(data.length>maxFrameChars){$oversizedFrameDrop}else try{const message=measuredParse(data);if(message&&message.type==='subscribe_entities')entitySubscriptionId=message.id}catch(e){}}
                return send.call(this,data)
              }});
              socket.addEventListener('message',ev=>{if(typeof ev.data!=='string')return;$recordFrame
                if(ev.data.length>maxFrameChars){$oversizedFrameDrop return}try{
                const decoded=measuredParse(ev.data);
                const messages=Array.isArray(decoded)?decoded:[decoded];messages.forEach(m=>{
                if(m.id!==entitySubscriptionId)return;const event=m&&m.type==='event'&&m.event;if(!event)return;
                if(event.a&&!hydrated){hydrated=true;for(const k in event.a)if(Object.prototype.hasOwnProperty.call(event.a,k)){$recordEntity recordMetric(k,event.a[k])}return}const changed=event.c||{};
                for(const k in changed)if(Object.prototype.hasOwnProperty.call(changed,k)){$recordEntity recordMetric(k,changed[k])}})
              }catch(e){}})
            }}catch(e){}return socket
          }
          Object.setPrototypeOf(LearningWebSocket,Parent);LearningWebSocket.prototype=Parent.prototype;
          for(const k of ['CONNECTING','OPEN','CLOSING','CLOSED'])Object.defineProperty(LearningWebSocket,k,{value:Parent[k]});
          window.WebSocket=LearningWebSocket;
        """.trimIndent()
        return """
        ${if (observerPortName != null && !accessOnly) InjectionScript.panelWebViewMarkerJs() else ""}
        (()=>{
          ${InjectionScript.TOP_FRAME_GUARD}
          if(window.__haPaneldEntityLearning)return;
          window.__haPaneldEntityLearning=true;
          const wrapped=new WeakSet(),id=/${EntityFilterProtocol.ENTITY_ID_SOURCE}/;
          const seen=new Map(),missing=new Set(),metrics=new Map(); let enumerating=false;
          const maxBridgeChars=$MAX_NATIVE_BRIDGE_PAYLOAD_CHARS,maxFrameChars=$MAX_OBSERVER_WS_FRAME_CHARS,
            maxIdChars=$MAX_OBSERVER_ENTITY_ID_CHARS,maxAccessIds=$MAX_OBSERVER_ACCESS_IDS,
            maxMissingIds=$MAX_OBSERVER_MISSING_IDS,maxMetricIds=$MAX_OBSERVER_METRIC_IDS,maxCount=$MAX_OBSERVER_COUNT;
          const sat=(left,right)=>Math.min(maxCount,left+Math.max(0,right));
          $portSetup
          $observerSetup
          function validId(value){return typeof value==='string'&&value.length<=maxIdChars&&id.test(value)}
          function recordAccess(entityId,present$accessOwner$portReadArgs){
            ${if (accessOnly) "if(observerStopped)return;" else ""}
            $portRead
            ${if (accessOnly) "if(observerStopped)return;" else ""}
            if(present){const count=seen.get(entityId);if(count!==undefined){seen.set(entityId,sat(count,1));$accessCoalesced return}
              if(seen.size>=maxAccessIds){$accessLimitDrop$accessDropped return}seen.set(entityId,1);return}
            if(missing.has(entityId)){$accessCoalesced return}
            if(missing.size>=maxMissingIds){$missingLimitDrop$accessDropped return}missing.add(entityId)
          }
          function recordMetric(entityId,value){
            if(!validId(entityId))return;
            const old=metrics.get(entityId);if(old){old[0]=sat(old[0],1);old[1]=sat(old[1],measuredStringify(value).length);$accessCoalesced return}
            if(metrics.size>=maxMetricIds){$accessDropped return}
            metrics.set(entityId,[1,measuredStringify(value).length]);
          }
          function flush(){
            ${if (observerPortName != null) "try{" else ""}
            if(!seen.size&&!missing.size)return;
            const accessed={};seen.forEach((count,entityId)=>accessed[entityId]=count);
            const payload=JSON.stringify({accessed:accessed,missing:Array.from(missing)}),discarded=seen.size+missing.size;
            seen.clear();missing.clear();${if (observerPortName != null) "callbackChars=emptyCallbackChars;" else ""}
            if(payload.length<maxBridgeChars){
              $accessDispatch
            }else{
              $portBridgeDrop
              ${if (featureCostsEnabled) "observerDropped=sat(observerDropped,discarded);" else "// Cost tracking disabled."}
            }
            ${if (observerPortName != null) "}catch(e){stopObserverPort('collector_flush')}" else ""}
          }
          ${if (observerPortName != null) "if(!observerStopped)accessTimer=" else ""}setInterval(flush,2000);
          $metricsAndSocketScript
          function whileThisLoadLasts(){const generation=contextGeneration;return ()=>generation===contextGeneration}
          function statesProxy(s$accessOwner,live){
              const proxy=new Proxy(s,{
                ownKeys(t){enumerating=true;queueMicrotask(()=>enumerating=false);return Reflect.ownKeys(t)},
                get(t,p,r){
                  if(validId(p)&&!enumerating&&(!live||live())){$witnessRead$ordinaryRead
                  }
                  return Reflect.get(t,p,r)
                },
                has(t,p){
                  if(validId(p)&&!enumerating&&(!live||live())){
                    recordAccess(p,Reflect.has(t,p)$accessOwner$witnessHas);
                  }
                  return Reflect.has(t,p)
                },
                // hasOwnProperty, as Home Assistant's kit for custom cards asks for an entity.
                getOwnPropertyDescriptor(t,p){
                  const own=Reflect.getOwnPropertyDescriptor(t,p);
                  if(validId(p)&&!enumerating&&(!live||live()))recordAccess(p,!!own$accessOwner$witnessHas);
                  return own
                }
              });
              return proxy;
          }
          // The states hub as its reader sees it. A read before the states have loaded says nothing about the
          // entity. A reader that goes through a list of entities and asks for every one of them uses none in
          // particular: once its task, or the listener, is done, the reads they all have in common are taken off, at most
          // one each for a list of changes or of a single entity. The rest are recorded.
          function hubProxy(hub$accessOwner,live){
            const maps=new WeakMap();let walks=null,reads;
            const record=id=>{if(live())recordAccess(id,hub.states.has(id)$accessOwner$hubRead)};
            const read=id=>{
              if(!validId(id)||!hub.ready)return;
              if(walks)reads.set(id,(reads.get(id)||0)+1);else record(id);
            };
            function settle(){
              for(const {ids,limit} of walks){
                let all=limit;for(const id of ids){all=Math.min(all,reads.get(id)||0);if(!all)break}
                if(all)for(const id of ids)reads.set(id,reads.get(id)-all);
              }
              walks=null;reads.forEach((count,id)=>{while(count-->0)record(id)});
            }
            function* walk(states,part){
              if(!walks){walks=[];reads=new Map();queueMicrotask(settle)}
              const ids=[];
              for(const [id,state] of states){ids.push(id);yield part==='keys'?id:part==='values'?state:[id,state]}
              if(walks)walks.push({ids,limit:states===hub.states&&ids.length>1?maxCount:1});
            }
            const map=states=>{
              let view=maps.get(states);if(view)return view;
              const own={
                get:id=>{read(id);return states.get(id)},has:id=>{read(id);return states.has(id)},
                keys:()=>walk(states,'keys'),values:()=>walk(states,'values'),
                entries:()=>walk(states),[Symbol.iterator]:()=>walk(states),
                forEach:(fn,self)=>{for(const [id,state] of walk(states))fn.call(self,state,id,view)}
              };
              view=new Proxy(states,{get(t,p){
                if(Object.prototype.hasOwnProperty.call(own,p))return own[p];
                const v=Reflect.get(t,p,t);return typeof v==='function'?v.bind(t):v;
              }});
              maps.set(states,view);return view;
            };
            const get=id=>{read(id);return hub.get(id)};
            const subscribe=listener=>hub.subscribe((states,change)=>{
              const outerWalks=walks,outerReads=reads;walks=[];reads=new Map();
              try{return listener(map(states),change&&change.changed?{...change,changed:map(change.changed)}:change)}
              finally{settle();walks=outerWalks;reads=outerReads}
            });
            return new Proxy(hub,{get(t,p){
              if(p==='get')return get;if(p==='states')return map(t.states);if(p==='subscribe')return subscribe;
              const v=Reflect.get(t,p,t);return typeof v==='function'?v.bind(t):v;
            }});
          }
          // From Home Assistant 2027.1 hass.states is a getter, and hass stays the same object when a state
          // changes. Replacing it with one proxy would freeze the page's states, so the getter is wrapped instead.
          const stateSources=new WeakMap();
          const statesGetterOf=h=>{const d=h&&Object.getOwnPropertyDescriptor(h,'states');return d&&d.get};
          const isWrappedGetter=h=>stateSources.has(statesGetterOf(h));
          function statesGetter(h){const get=statesGetterOf(h);return get&&(stateSources.get(get)||get.bind(h))}
          // A hass that a card kept from an earlier load still reads the right states, but no longer counts.
          function setLiveStates(root,h,source$accessOwner){
            const proxies=new WeakMap(),live=whileThisLoadLasts();
            function get(){
              const s=source();if(!s||typeof s!=='object'||!live()$liveStopped)return s;
              let proxy=proxies.get(s);
              if(!proxy){proxy=statesProxy(s$accessOwner,live);${liveTarget}wrapped.add(proxy);proxies.set(s,proxy)}
              return proxy;
            }
            stateSources.set(get,source);
            root.hass=Object.defineProperties({},{...Object.getOwnPropertyDescriptors(h),
              states:{get,enumerable:true,configurable:true}});
          }
          $contextSetup
          $wrapStart
              const proxy=statesProxy(s$accessOwner);
          $wrapEnd
        })();
        """.trimIndent()
    }

    fun parseAccessBatch(text: String): Pair<Map<String, Long>, Set<String>> {
        val obj = JSONObject(text)
        val counts = obj.optJSONObject("accessed") ?: JSONObject()
        val accessed = counts.keys().asSequence().filter(EntityFilterProtocol::isEntityId)
            .associateWith { counts.optLong(it, 0).coerceIn(1, 1_000_000) }
        val missingArray = obj.optJSONArray("missing") ?: JSONArray()
        val missing = (0 until missingArray.length()).mapNotNull {
            missingArray.optString(it).takeIf(EntityFilterProtocol::isEntityId)
        }.toSet()
        return accessed to missing
    }

    fun parseMetricEnvelope(text: String): MetricEnvelope {
        val obj = JSONObject(text)
        val metrics = obj.keys().asSequence().mapNotNull { id ->
            if (!EntityFilterProtocol.isEntityId(id)) return@mapNotNull null
            val pair = obj.optJSONArray(id) ?: return@mapNotNull null
            id to (pair.optLong(0).coerceAtLeast(0) to pair.optLong(1).coerceAtLeast(0))
        }.toMap()
        val observer = obj.optJSONObject(OBSERVER_COST_KEY)?.let { cost ->
            BrowserObserverCosts(
                frames = cost.optLong("frames").coerceIn(0L, MAX_OBSERVER_COUNT),
                entities = cost.optLong("entities").coerceIn(0L, MAX_OBSERVER_COUNT),
                frameChars = cost.optLong("frame_chars").coerceIn(0L, MAX_OBSERVER_CHARS),
                parseMicros = cost.optLong("parse_us").coerceIn(0L, MAX_OBSERVER_MICROS),
                stringifyMicros = cost.optLong("stringify_us").coerceIn(0L, MAX_OBSERVER_MICROS),
                dropped = cost.optLong("dropped").coerceIn(0L, MAX_OBSERVER_COUNT),
                coalesced = cost.optLong("coalesced").coerceIn(0L, MAX_OBSERVER_COUNT),
            )
        }
        return MetricEnvelope(metrics, observer)
    }

    private const val OBSERVER_COST_KEY = "__ha_paneld_observer"
    private const val MAX_OBSERVER_COUNT = 50_000_000L
    private const val MAX_OBSERVER_CHARS = 1_000_000_000L
    private const val MAX_OBSERVER_MICROS = 300_000_000L
}
