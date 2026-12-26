package io.panelassistant.android.http

import io.panelassistant.android.localEntityFilterWritesBlocked
import io.panelassistant.android.appVersion
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.autoSleep
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingType
import io.panelassistant.android.config.SettingSpec
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.util.Json
import io.panelassistant.android.i18n.Strings as AppStrings

internal fun persistedExposureValues(config: Config): Map<String, String> =
    SettingsRegistry.haCapable().associate { SettingsRegistry.exposureKey(it) to config.haExposed(it.key).toString() }

/** Registry-backed effective values and Configure response projection; owns no mutable state. */
internal class ConfigValueProjection(
    private val config: Config,
    private val configLiveValues: () -> Map<String, String>,
    private val renderedLiveValues: () -> Map<String, String>,
    private val pendingLiveSettings: () -> Map<String, String>,
    private val stalledLiveSettings: () -> Set<String>,
    private val proximityJson: () -> String,
    private val powerSafetyJson: () -> String,
    private val haAreaCatalogJson: () -> String?,
    // The helper lease holds ADB off on this panel (ManagedNetworkAdb).
    private val networkAdbManaged: () -> Boolean = { io.panelassistant.android.control.ManagedNetworkAdb.managed },
    // ADB listens although this app keeps nothing open, as last observed under the ownership given (persisted
    // Network ADB intent, held lease); false while that ownership is newer than the observation.
    private val networkAdbExternal: (persisted: Boolean, managed: Boolean) -> Boolean = { _, _ -> false },
    // The Network ADB switch's state under the lease sample given: su-free, ADB only (no CPU or other probe).
    private val networkAdbPersisted: (managed: Boolean) -> Boolean =
        { managed -> io.panelassistant.android.control.networkAdbPersisted(config, managed) },
    // The gesture actions this panel can run.
    private val gestureActions: () -> List<String> =
        { PanelGestures.performedActions(ownDashboard = true, speaker = true, microphone = true) },
) {
    /**
     * Every central group's status block (`renderer_central`, `system_central`, `bluetooth_central`), each followed by
     * a comma, judged on the capabilities the server last observed.
     */
    private fun centralStatusJson(): String =
        io.panelassistant.android.panelassistant.CentralGroup.ALL.joinToString("") { group ->
            "\"${group.STATUS}\":${group.statusJson(config)},"
        }

    fun liveValues(): Map<String, String> = configLiveValues()

    /** A setting's effective current value: controller-sourced live state where it exists, identity
     *  fields resolved (panel_id auto-derives when unset), else the persisted value. */
    fun effectiveValue(spec: io.panelassistant.android.config.SettingSpec, live: Map<String, String>): String =
        effectiveSettingValue(config, spec, live)

    /** Registry-driven current values (typed JSON; secrets blanked) for the Configure form. [live] defaults to the
     *  management snapshot's controller-sourced keys, never fresh su probes. */
    fun settingsValuesJson(live: Map<String, String> = renderedLiveValues()): String {
        fun s(v: String) = Json.str(v)
        val parts = SettingsRegistry.settable().joinToString(",") { spec ->
            val raw = effectiveValue(spec, live)
            val v = when {
                spec.secret -> "\"\""
                spec.type == SettingType.BOOL -> if (raw.toBoolean()) "true" else "false"
                spec.type == SettingType.INT || spec.type == SettingType.LONG ->
                    raw.toLongOrNull()?.toString() ?: s(raw)
                spec.type == SettingType.FLOAT -> raw.toDoubleOrNull()?.toString() ?: s(raw)
                else -> s(raw)
            }
            "${s(spec.key)}:$v"
        }
        return "{$parts}"
    }

    /** Per-key HA-exposure flags for every HA-capable setting (for the inline expose pips). */
    fun haExposeJson(): String {
        val parts = SettingsRegistry.SPECS.filter { it.ha != null }.joinToString(",") { spec ->
            "\"${spec.key}\":${config.haExposed(spec.key)}"
        }
        return "{$parts}"
    }

    private fun haAuthJson(): String =
        "{\"configured\":${config.haToken.isNotEmpty() || config.haRefreshToken.isNotEmpty()},\"oauth\":${config.haRefreshToken.isNotEmpty()}}"

    /** The ADB state one Configure read reports, from one read of the lease: the Network ADB value
     *  (`settings.network_adb`), whether the lease holds ADB, and whether ADB is open without this app. Reading
     *  each at its own moment, or from the management snapshot, put an ON switch under a held lease at arm, and named
     *  another opener for a listener the owner had just taken over. */
    private class AdbState(val persisted: Boolean, val managed: Boolean, val external: Boolean)

    private fun adbState(): AdbState {
        // One sample of the lease decides all three, so a lease armed or released during the read cannot split them.
        val managed = networkAdbManaged()
        val persisted = networkAdbPersisted(managed)
        // The observation itself excludes a listener this app keeps (it holds only under the ownership it saw).
        return AdbState(persisted, managed, !managed && networkAdbExternal(persisted, managed))
    }

    /** [live] with its Network ADB value taken from [adb], so `settings` and the ADB state agree. */
    private fun withAdb(live: Map<String, String>, adb: AdbState): Map<String, String> =
        live + ("network_adb" to adb.persisted.toString())

    /** `"apply_pending":{…},"apply_stalled":[…],"network_adb_managed":…`: the live settings saved but not yet
     *  applied, those stuck, and the state of ADB the Network ADB and Keep ADB off rows explain. While the lease
     *  holds, a desired network_adb value cannot apply, so the row shows why instead of a value waiting forever.
     *  `network_adb_external` says ADB is open though this app keeps nothing open. */
    private fun applyStateJson(adb: AdbState): String {
        val managed = adb.managed
        val pending = pendingLiveSettings().let { all -> if (managed) all - "network_adb" else all }
        val pendingDesired = pending.entries.joinToString(",") { (key, value) -> "${Json.str(key)}:${Json.str(value)}" }
        return "\"apply_pending\":{$pendingDesired}," +
            "\"apply_stalled\":${jarr(stalledApplyKeys(pending.keys, stalledLiveSettings()))}," +
            "\"network_adb_managed\":$managed," +
            // A state, not a countdown: an open page re-renders the row only when it changes.
            "\"network_adb_external\":${adb.external}"
    }

    /**
     * The values-only read (`config.values`) an open Configure page follows every half second: the `settings`,
     * `ha_expose`, `ha_auth`, `apply_pending` and `apply_stalled` of [configJson], with `settings` taken from the
     * su-free live values (the ones the health `cfg=` token and POST equality use), never the management snapshot,
     * plus [rendererPending] (sorted; null when no built-in renderer runs).
     */
    fun valuesJson(rendererPending: Set<String>?): String {
        val adb = adbState()
        val live = configLiveValues()
        return "{\"settings\":${settingsValuesJson(withAdb(live, adb))}," +
            "\"gesture_actions\":${jarr(gestureActions())}," +
            "\"ha_expose\":${haExposeJson()}," +
            "\"ha_auth\":${haAuthJson()}," +
            "\"ha_area_user_override\":${config.haAreaUserOverride}," +
            centralStatusJson() +
            applyStateJson(adb) + "," +
            "\"renderer_pending\":${rendererPending?.let { jarr(it.sorted()) } ?: "null"}" +
            "}"
    }

    /** Current registry values as a flat map (skips transient inputs; controller-sourced settings
     *  read their live state). The basis for export, the pre-change snapshot, and the dry-run diff. */
    fun currentValues(): Map<String, String> = currentValues(configLiveValues())

    fun currentValues(live: Map<String, String>): Map<String, String> {
        val m = projectConfigSnapshot(
            specs = SettingsRegistry.settable(),
            zigbeeRouterConfigured = config.zigbeeRouterConfigured,
            effectiveValue = { effectiveValue(it, live) },
        )
        m.putAll(persistedExposureValues(config))
        return m
    }

    /** Complete effective values for direct POST equality. Unlike export/revision snapshots this includes
     * transient and untouched hardware-backed settings, and pending durable intent supersedes observed state. */
    fun directMutationValues(): Map<String, String> {
        val live = configLiveValues()
        return LinkedHashMap<String, String>().apply {
            SettingsRegistry.settable().forEach { spec -> put(spec.key, effectiveValue(spec, live)) }
            putAll(persistedExposureValues(config))
            putAll(pendingLiveSettings())
        }
    }

    /** Full in-memory state for restore fencing. [RevisionStore] excludes the HA connection on disk. */
    fun revisionValues(
        values: Map<String, String> = currentValues(),
        state: DashboardEntityBackupState = config.dashboardEntityBackupState(),
    ): Map<String, String> = LinkedHashMap(values).apply {
        put("$ENTITY_REVISION_PREFIX.instance_key", state.instanceKey)
        put("$ENTITY_REVISION_PREFIX.instance_origin", state.instanceOrigin)
        put("$ENTITY_REVISION_PREFIX.instance_uuid", state.instanceUuid)
        put("$ENTITY_REVISION_PREFIX.dashboard_path", state.dashboardPath)
        put("$ENTITY_REVISION_PREFIX.filter_ids", state.filterIds)
        put("$ENTITY_REVISION_PREFIX.filter_enabled", state.filterEnabled.toString())
        put("$ENTITY_REVISION_PREFIX.filter_owner", state.filterOwner)
        put("$ENTITY_REVISION_PREFIX.learning_applied", state.learningApplied.toString())
        put("$ENTITY_REVISION_PREFIX.applied_owner", state.appliedOwner)
        put("$ENTITY_REVISION_PREFIX.overrides", state.overrides)
        put("$ENTITY_REVISION_PREFIX.override_owner", state.overrideOwner)
        if (state.servedAuthority.isNotEmpty() || state.servedInstance.isNotEmpty() ||
            state.servedOrigin.isNotEmpty() || state.servedWantedIds.isNotEmpty()) {
            put("$ENTITY_REVISION_PREFIX.served_authority", state.servedAuthority)
            put("$ENTITY_REVISION_PREFIX.served_instance", state.servedInstance)
            put("$ENTITY_REVISION_PREFIX.served_origin", state.servedOrigin)
            put("$ENTITY_REVISION_PREFIX.served_wanted_ids", state.servedWantedIds)
        }
    }

    fun concurrencyHash(values: Map<String, String> = currentValues()): String =
        io.panelassistant.android.config.ConfigHash.of(configConcurrencyValues(values))

    /** Full config as JSON for fleet management. No credential is ever emitted: secret settings read
     *  blank. `http_port` is the port listening now; a POST can only ask for the default back, which
     *  takes effect the next time the HTTP server starts. */
    fun configJson(
        mutationStatus: String? = null,
        applied: List<String> = emptyList(),
        pending: List<String> = emptyList(),
        rejected: List<String> = emptyList(),
        message: String? = null,
    ): String {
        fun s(v: String) = Json.str(v)
        // The Network ADB value is read now, as the values read does, never from the management snapshot.
        val adb = adbState()
        val powerAdvisory = powerSafetyJson()
        val mutation = mutationStatus?.let {
            "\"ok\":${rejected.isEmpty()}," +
                "\"status\":${s(it)}," +
                "\"applied\":${jarr(applied)}," +
                "\"pending\":${jarr(pending)}," +
                "\"rejected\":${jarr(rejected)}," +
                "\"message\":${s(message.orEmpty())},"
        }.orEmpty()
        return "{" +
            mutation +
            "\"panel_id\":${s(config.panelId)}," +
            "\"ha_area_user_override\":${config.haAreaUserOverride}," +
            "\"friendly_name\":${s(config.friendlyName)}," +
            "\"manufacturer\":${s(config.manufacturer)}," +
            "\"model\":${s(config.model)}," +
            "\"http_port\":${config.httpPort}," +
            "\"network_address_family\":${s(config.addressFamily)}," +
            "\"dashboard_package\":${s(config.dashboardPackage)}," +
            "\"launcher_package\":${s(config.launcherPackage)}," +
            "\"tame_vendor_packages\":${s(config.tameVendorPackagesRaw)}," +
            "\"silence_boot_chime\":${config.silenceBootChime}," +
            "\"keep_awake\":${config.keepAwake}," +
            "\"ha_auth\":${haAuthJson()}," +
            "\"version\":${s(appVersion())}," +
            "\"proximity\":${proximityJson()}," +
            "\"power_safety\":${powerAdvisory}," +
            // Registry-driven current values + per-key HA-exposure flags for the Configure form.
            "\"settings\":${settingsValuesJson(withAdb(renderedLiveValues(), adb))}," +
            "\"gesture_actions\":${jarr(gestureActions())}," +
            "\"ha_expose\":${haExposeJson()}," +
            centralStatusJson() +
            haAreaCatalogJson()?.let { "\"ha_area_catalog\":$it," }.orEmpty() +
            applyStateJson(adb) +
            "}"
    }

    /**
     * Registry metadata for generating the Configure form (type/group/tier/scope/options/range +
     * whether the setting is an HA entity and currently exposed), capability-gated to this panel.
     * Values themselves come from GET /config; this endpoint is metadata only.
     */
    fun schemaJson(
        strings: AppStrings,
        caps: Capabilities,
        hints: Map<String, String>,
        manufacturer: String?,
        model: String?,
        /** Whether the viewer is one whose change to an owner-only setting is refused (a page opened from another device). */
        ownerOnlyLocked: Boolean,
        /** The panel's own page address; the camera help names its stream at this host, wherever the page is shown. */
        panelUrl: String? = null,
    ): String {
        fun s(v: String) = Json.str(v)
        val displaySizingAvailable = caps.canSetDisplay
        // Include the settable settings PLUS the read-only HA sensors (diagnostics): the latter carry
        // no editable value but still render an expose pip, so the user can opt them into HA.
        val schemaSpecs = SettingsRegistry.schemaVisibleSpecs(caps).filterNot {
            it.key == "dashboard_entity_learning" && config.localEntityFilterWritesBlocked
        }
        val items = schemaSpecs.joinToString(",") { spec ->
            val options = spec.optionsFor(caps)
            val opts = options.joinToString(",") { s(it) }
            // An option without a label record (a value added before its translation) shows as itself.
            val optionLabels = options.joinToString(",") { option ->
                s(spec.optionLabelKey(option).takeIf(strings::has)?.let(strings::get) ?: option)
            }
            // The expose pip is offered only where it withholds a sensor reading (PanelStateCore). For a
            // commandable entity Home Assistant's entity registry is the authority (native-transport-protocol.md
            // §7), so a pip there would change nothing.
            val isHa = spec.readOnly && spec.ha?.component in setOf("sensor", "binary_sensor")
            val placeholder = hints[spec.key]?.let {
                strings.get("configure.option.auto_detail").replace("{value}", it)
            } ?: when (spec.key) {
                "manufacturer" -> manufacturer
                "model" -> model
                else -> null
            }?.takeIf { it.isNotBlank() }
            // Resolve every value that needs a quote — a key comparison, or the bare JSON `null` token —
            // BEFORE the template below, so each interpolation is a plain identifier. Nesting a quoted
            // literal inside ${...} is valid Kotlin, but it reads as though it were string data that
            // someone forgot to escape, and it has twice been "corrected" to \" — which is a parse error,
            // because ${...} holds code, and which takes the whole module's compilation down with it
            // (Kotlin loses the enclosing class, so every companion member reports as unresolved).
            // Bare identifiers leave nothing to second-guess. Guarded by StringTemplateEscapeContractTest.
            val nullJson = "null"
            val autoSleepActivityHidden = spec.key == "auto_sleep_activity" && !config.autoSleep
            val available = spec.availableWhen(caps) && !autoSleepActivityHidden
            val displaySizing = spec.key == "dashboard_zoom" && displaySizingAvailable
            val cameraPanelUrl = panelUrl?.takeIf { spec.key == "camera_enabled" }?.let { "\"panelUrl\":${s(it)}," }.orEmpty()
            val pickerJson = spec.picker?.let { s(it) } ?: nullJson
            val minJson = spec.min?.toString() ?: nullJson
            val maxJson = spec.max?.toString() ?: nullJson
            val stepJson = spec.step?.toString() ?: nullJson
            val sized = spec.type == SettingType.STRING || spec.type == SettingType.PASSWORD
            val maxLengthJson = if (sized) spec.maxChars.toString() else nullJson
            val exposed = isHa && config.haExposed(spec.key)
            val placeholderJson = placeholder?.let { s(it) } ?: nullJson
            val label = strings.resolve(spec.labelKey)
            val helpKey = spec.helpKeyFor(caps)
            val help = helpKey?.let(strings::resolve)
            val helpKeyJson = helpKey?.let(::s) ?: nullJson
            val helpLanguageJson = help?.language?.let(::s) ?: nullJson
            val summary = spec.summary.takeIf { it.isNotEmpty() }?.let { strings.resolve(spec.summaryKey) }
            val summaryLanguageJson = summary?.language?.let(::s) ?: nullJson
            "{" +
                "\"key\":${s(spec.key)}," +
                "\"type\":${s(spec.type.name)}," +
                "\"group\":${s(spec.group)}," +
                "\"labelKey\":${s(spec.labelKey)}," +
                "\"helpKey\":$helpKeyJson," +
                "\"label\":${s(label.text)}," +
                "\"labelLanguage\":${s(label.language)}," +
                "\"help\":${s(help?.text.orEmpty())}," +
                "\"helpLanguage\":$helpLanguageJson," +
                "\"summary\":${s(summary?.text.orEmpty())}," +
                "\"summaryLanguage\":$summaryLanguageJson," +
                "\"shortDescriptionUsefulInPopover\":${spec.shortDescriptionUsefulInPopover}," +
                "\"default\":${s(config.effectiveDefault(spec, caps))}," +
                "\"tier\":${s(spec.tierFor(caps).name)}," +
                "\"scope\":${s(spec.scope.name)}," +
                "\"secret\":${spec.secret}," +
                "\"readOnly\":${spec.readOnly}," +
                "\"available\":$available," +
                "\"lockedForViewer\":${ownerOnlyLocked && spec.key in SettingsRegistry.ownerOnlyKeys}," +
                "\"displaySizingAvailable\":$displaySizing," +
                cameraPanelUrl +
                "\"options\":[$opts]," +
                "\"optionLabels\":[$optionLabels]," +
                "\"picker\":$pickerJson," +
                "\"min\":$minJson," +
                "\"max\":$maxJson," +
                "\"step\":$stepJson," +
                "\"maxLength\":$maxLengthJson," +
                "\"ha\":$isHa," +
                "\"exposed\":$exposed," +
                "\"placeholder\":$placeholderJson" +
                "}"
        }
        return "[$items]"
    }

    private fun jarr(items: List<String>): String =
        "[" + items.joinToString(",") { Json.str(it) } + "]"

    companion object {
        internal const val ENTITY_REVISION_PREFIX = "_local.entity_state"
    }
}
