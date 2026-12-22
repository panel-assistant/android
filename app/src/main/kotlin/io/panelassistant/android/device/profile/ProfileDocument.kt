package io.panelassistant.android.device.profile

import io.panelassistant.android.hardware.TransferCurve

/**
 * Parsed form of the version-2 profile format. It contains data and named, core-owned strategies only:
 * imported profiles cannot execute code, name arbitrary classes, use regular expressions, or add drivers.
 */
data class ProfileDocument(
    val schema: Int,
    val id: String,
    val version: String,
    val displayName: String,
    val socClass: String,
    val metadata: ProfileProvenance,
    val requires: ProfileRequirements,
    val match: ProfileMatch,
    val platform: ProfilePlatform,
    val hardware: ProfileHardware,
    val sensors: ProfileSensors,
    val identity: ProfileIdentity,
    val input: ProfileInput,
    val cpu: ProfileCpu,
    val display: ProfileDisplay,
    val provisioning: ProfileProvisioning,
    val soc: ProfileSoc? = null,
    /** Registry setting keys with typed YAML defaults; validation retains the original scalar types. */
    val settingDefaults: Map<String, Any?> = emptyMap(),
    val logging: ProfileLogging = ProfileLogging(),
)

/** Profiles select bounded core-owned rules, never arbitrary patterns or executable filters. */
data class ProfileLogging(val knownNoise: List<String> = emptyList()) {
    companion object {
        val KNOWN_RULES: Set<String> = setOf("selinux-permissive")
    }
}

data class ProfileProvenance(
    val author: String,
    val source: String? = null,
    val license: String,
    val maturity: ProfileMaturity,
    val testedFirmware: List<String> = emptyList(),
    val limitations: List<String> = emptyList(),
    val links: List<ProfileLink> = emptyList(),
)

/** Offline, author-evidenced SoC facts. These values are descriptive and never runtime-probed. */
data class ProfileSoc(
    val model: String,
    val introducedYear: Int? = null,
    val cpuCores: List<ProfileCpuCoreCluster> = emptyList(),
) {
    fun displayText(): String = buildList {
        add(model)
        cpuCores.takeIf { it.isNotEmpty() }?.let { clusters ->
            add(clusters.joinToString(" + ") { "${it.count}× ${it.architecture}" })
        }
        introducedYear?.let { add("introduced $it") }
    }.joinToString(" · ")
}

data class ProfileCpuCoreCluster(
    val architecture: String,
    val count: Int,
)

/** Display-only reference. Profile links are never fetched by the service or used for provisioning. */
data class ProfileLink(
    val label: String,
    val url: String,
)

data class ProfileRequirements(
    val minCoreVersion: String? = null,
    val drivers: Set<String> = emptySet(),
)

data class ProfileMatch(
    val priority: Int = 0,
    val fallback: Boolean = false,
    /** OR across groups, AND across predicates within one group. */
    val any: List<ProfileMatchGroup> = emptyList(),
)

data class ProfileMatchGroup(
    /** Specificity of this OR branch; exact product identities must outrank broad SoC fallbacks. */
    val priority: Int,
    val all: List<ProfilePredicate>,
)

enum class ProfileFact(val yamlName: String) {
    MODEL("model"),
    DEVICE("device"),
    PRODUCT_VERSION("product_version"),
    BUILD_DISPLAY("build_display"),
    LINEAGE_DEVICE("lineage_device"),
    SYSTEM_DEVICE("system_device"),
    SMATEK_SHOW_NAVIGATIONBAR("smatek_show_navigationbar"),
    OEM_PRODUCT_BRAND("oem_product_brand"),
    PX30_EVB_VARIANT("px30_evb_variant"),
    OEM_PRODUCT_NAME("oem_product_name"),
    BUILD_TYPE("build_type"),
    HARDWARE("hardware"),
    BOARD("board"),
    PRODUCT("product"),
}

enum class ProfileMatchOp(val yamlName: String) {
    EQUALS("equals"),
    NOT_EQUALS("not_equals"),
    STARTS_WITH("starts_with"),
    CONTAINS("contains"),
}

data class ProfilePredicate(
    val field: ProfileFact,
    val op: ProfileMatchOp,
    val values: List<String>,
)

data class ProfilePlatform(
    val suForm: String,
    val appCanSu: Boolean,
    val hasRecents: Boolean = true,
    val hasNativeNavbar: Boolean? = null,
    val launcher: ProfileLauncher = ProfileLauncher(),
    /**
     * DNS-SD instances the vendor's own software announces, as `<instance glob>.<service>`
     * (`ShellyWallDisplay-*._shelly._tcp`), so Panel Assistant can find the panel when the app is not announcing.
     */
    val vendorMdns: List<String> = emptyList(),
)

/** How the navbar Launcher button treats this firmware's HOME apps. */
data class ProfileLauncher(
    /** Vendor apps that register HOME but are not app drawers; the Launcher button skips them. */
    val vendorHomePackages: List<String> = emptyList(),
    /** A vendor activity whose creation starts a local service (`platform.launcher.vendor_service`). */
    val vendorService: ProfileVendorService? = null,
)

/**
 * A vendor activity whose creation starts a local service: the app starts it once per boot, hidden
 * under a cover, and leaves it running. [activity] is a component, `pkg/.Class` or
 * `pkg/fully.qualified.Class`; [port] is the local TCP port the service listens on once created.
 */
data class ProfileVendorService(
    val activity: String,
    val port: Int,
)

data class ProfileHardware(
    val led: ProfileLed,
    val screenOff: String,
    val hasButtonBacklight: Boolean = false,
    /**
     * How a fully dark panel wakes locally (`hardware.local_wake`): values from touch, proximity and
     * button. Null (the key absent) is undeclared and unknown; an empty list declares that only Home
     * Assistant wakes it. A platform property, declared rather than probed.
     */
    val localWake: List<String>? = null,
    val zigbeeGatewayDir: String? = null,
    /** Allowlisted serial mode for the helper-backed zero-flash EZSP Zigbee router (`hardware.ezsp_mode`). */
    val ezspMode: String? = null,
    val relayBase: String? = null,
    val relayBaseFallbacks: List<String> = emptyList(),
    /**
     * How many relays the board physically carries (`hardware.relay_count`). The relay class may hold
     * more `relayN` nodes than relays (the NSPanel Pro 120P exposes four with none behind them), so a
     * profile that knows the count pins it and the controller never offers a node above it. Null leaves
     * the count to discovery.
     */
    val relayCount: Int? = null,
    /** Logic level for on-board relays (`hardware.relay_polarity`): `normal` (1 = on) or `inverted` (0 = on). Null defaults to normal. */
    val relayPolarity: String? = null,
    /**
     * GPIO numbers of relays switched through the vendor `/dev/gpio_control` ioctl
     * (`hardware.relay_gpio_control`), one per relay in order: relay 1 is the first entry. Used where a
     * board has no relay sysfs class (the Electron SMT97T). Empty when the board has none.
     */
    val relayGpioControl: List<Int> = emptyList(),
    val buttonLedGpioBase: Int? = null,
    val touchClickGain: Float? = null,
    /**
     * Whether the board is declared to carry a usable camera, as three states rather than two.
     *
     * `true` forces the capability on, `false` suppresses it even where Android enumerates a camera,
     * and null leaves the answer to runtime enumeration. Null is the common case and the reason this is
     * not a plain boolean: an owner whose panel has a camera Android can already see should not have to
     * author a profile before the panel will offer it.
     */
    val cameraDeclared: Boolean? = null,
    /**
     * Whether the board has a working microphone, as three states. Declared independently of the camera
     * because some hardware has one without the other. `true` records capture proven on this hardware,
     * `false` records one shown not to work, and null (the common case) leaves it to what Android reports,
     * checked by the panel's own capture: present hardware is offered and the panel proves it.
     */
    val microphoneDeclared: Boolean? = null,
    /**
     * How the microphone is opened (`hardware.microphone_capture`): source, rate, channels, downmix,
     * preferred input device, warm-up discard and platform echo canceller. Null (the block absent) opens
     * the default route exactly as before routes existed.
     */
    val microphoneCapture: io.panelassistant.android.audio.MicrophoneCaptureDeclaration? = null,
    // Whether the panel has a loudspeaker. True unless a profile says otherwise: present hardware is offered.
    val hasSpeaker: Boolean = true,
    /** Whether the board carries a real battery (`hardware.battery`): true trusts Android battery telemetry,
     *  false suppresses battery entities, and null falls back to the runtime plausibility check. */
    val batteryDeclared: Boolean? = null,
    /**
     * How far the camera lens centre sits above the top of the active display area, in screen pixels.
     *
     * A bezel measurement, so it belongs to the board rather than to the app: the camera-in-use light is
     * drawn as an arc centred on the lens, and without this it can only be centred on a guess. Measured
     * from photographs of the two camera panels on 2026-08-30 — 63 px on the TPA10 and 43 px on the
     * WF1589T, about 7.0 mm and 5.2 mm — which is why it cannot be one shared constant.
     *
     * Null means unmeasured; the indicator then falls back to its own default rather than refusing.
     */
    val cameraLensOffsetPx: Int? = null,
    /** Backlight transfer curve; null (the key absent) is the identity passthrough. */
    val backlight: ProfileBacklight? = null,
    /** Hardware minimum visible backlight level on the 0..255 scale (`hardware.min_brightness`), 1 through 127; null keeps the core default. */
    val minBrightness: Int? = null,
    /** Key-backlight transfer curve (`hardware.button_backlight`); null is the identity passthrough. */
    val buttonBacklight: ProfileLightCurve? = null,
)

/**
 * One light's transfer curve declaration, shared by the backlight, the LED and the key backlight.
 * [transfer] is `identity`, `perceptual`, `gamma` (with [gamma]) or `points` (with [points], `[request,
 * hardware]` pairs on 0..255 from `[0, 0]` to `[255, 255]`); [floor] (0..255) is the hardware level the
 * lowest non-zero request lands on, and is refused with `points`, which encode their own. Built by
 * [toTransferCurve]; the validator reports its refusal.
 */
data class ProfileLightCurve(
    val transfer: String = "identity",
    val gamma: Double? = null,
    val points: List<Pair<Int, Int>>? = null,
    val floor: Int? = null,
) {
    fun toTransferCurve(): TransferCurve = TransferCurve.from(transfer, gamma, points, floor)
}

/**
 * `hardware.backlight`: the backlight's [curve] and the [route] it is applied through. `setting` writes the
 * curved value into Android's brightness setting, for firmware that pushes that setting to the node itself
 * (NSPanel 86, TPA10, WF1589T), and leaves a changed level to that push rather than also writing the node;
 * with the identity curve it declares only that. `node` writes it to the node, for panels where ha-paneld is
 * the node's only writer. A declared curve must name its route; the identity curve needs none.
 */
data class ProfileBacklight(
    val curve: ProfileLightCurve,
    val route: String? = null,
)

/** `hardware.led`: the LED [mechanism] and its curve. [transfer] also accepts the ioctl-only
 *  `rk3576-four-bit` stub, which takes no [gamma], [points] or [floor]. [count] applies to WS2812 strip
 *  frames only. */
data class ProfileLed(
    val mechanism: String,
    val transfer: String = "identity",
    val gamma: Double? = null,
    val points: List<Pair<Int, Int>>? = null,
    val floor: Int? = null,
    val count: Int? = null,
) {
    val curve: ProfileLightCurve get() = ProfileLightCurve(transfer, gamma, points, floor)
}

data class ProfileSensors(
    /** Explicit proximity presence (`sensors.proximity`): `false` declares no proximity hardware and suppresses HAL probing. */
    val proximityDeclared: Boolean? = null,
    val proximityTechnology: String? = null,
    val proximityCalibration: ProfileProximityCalibration? = null,
    val proximityGpio: Int? = null,
    val lightTechnology: String? = null,
    val cht8305: Boolean = false,
    /** Board exposes the same CHT8305 readings through Android SensorManager
     *  (`TYPE_AMBIENT_TEMPERATURE` / `TYPE_RELATIVE_HUMIDITY`) with zero root privilege, so room
     *  climate can fall back to SensorManager when `hapaneld-helper` is absent while keeping
     *  helper-first priority on rooted builds. */
    val cht8305AndroidFallback: Boolean = false,
    /** Board carries an Evisionics VI530x time-of-flight sensor the helper can start and read. It is a
     *  distinct fact from [proximityTechnology], which only names the technology for display: this one
     *  says the daemon route exists, because the driver reports nothing until it is started. */
    val vi530x: Boolean = false,
    /** Board may expose `/sys/ex_ctl/human` active-low digital presence input; probed dynamically at runtime. */
    val exCtlHuman: Boolean = false,
    val roomTempOffsetC: Float = 0f,
) {
    internal companion object : ProfileObject<ProfileSensors>(ProfileSensors()) {
        init {
            value("proximity", BOOLEAN, ProfileSensors::proximityDeclared, { copy(proximityDeclared = it) },
                "Board carries a proximity sensor; false suppresses proximity even when Android enumerates a stub HAL sensor.")
            value("proximity_technology", TEXT, ProfileSensors::proximityTechnology, { copy(proximityTechnology = it) },
                "Author-declared proximity technology.", rule = text())
            value("proximity_gpio", INTEGER, ProfileSensors::proximityGpio, { copy(proximityGpio = it) },
                "Supported raw binary proximity GPIO.",
                rule = within(0..4095, "GPIO must be between 0 and 4095.", "gpio-range"))
            optional("proximity_calibration", ProfileProximityCalibration, ProfileSensors::proximityCalibration, { copy(proximityCalibration = it) })
            value("light_technology", TEXT, ProfileSensors::lightTechnology, { copy(lightTechnology = it) },
                "Author-declared ambient light technology.", rule = text())
            value("cht8305", BOOLEAN, ProfileSensors::cht8305, { copy(cht8305 = it) },
                "Expose a supported authenticated room-climate input layout.")
            value("cht8305_android_fallback", BOOLEAN, ProfileSensors::cht8305AndroidFallback, { copy(cht8305AndroidFallback = it) },
                "Fall back to Android SensorManager ambient temperature/humidity for room climate when the helper is absent.", omitDefault = true)
            value("vi530x", BOOLEAN, ProfileSensors::vi530x, { copy(vi530x = it) },
                "Expose a helper-started VI530x time-of-flight range source.")
            value("ex_ctl_human", BOOLEAN, ProfileSensors::exCtlHuman, { copy(exCtlHuman = it) },
                "Probe /sys/ex_ctl/human active-low digital presence input when present.", omitDefault = true)
            value("room_temp_offset_c", NUMBER, ProfileSensors::roomTempOffsetC, { copy(roomTempOffsetC = it) },
                "Profile baseline temperature correction.",
                rule = within(-30f..30f, "Offset must be between -30 and 30 °C.", "room-temperature-offset-range"))
            retired("proximity_near_below", "proximity_near_raw", "proximity_far_raw", "proximity_graded_strategy")
        }
    }
}

/** Explicit, versioned hardware observations; never inferred from advertised sensor range or model.
 * Runtime acquisition must corroborate this baseline before it may actuate a wake. */
data class ProfileProximityCalibration(
    val revision: Int,
    val mode: String,
    val clearRaw: Float,
    val nearRaw: Float,
    /** Public evidence reference or description, not a runtime trust assertion. */
    val verification: String,
    val nearEnter: Float = 0.65f,
    val clearExit: Float = 0.30f,
    val debounceMs: Int = 150,
    val clearArmMs: Int = 700,
    val minimumNearMs: Int = 200,
    val maximumNearMs: Int = 4000,
    val cooldownMs: Int = 1000,
    /** Format 1 retains its original single-wave interpretation; format 2 separates presence and wave. */
    val formatVersion: Int = 1,
    val wave: ProfileWaveCalibration? = null,
    /** False only for a verified wave-only source; no ordinary-presence publication. */
    val presenceSupported: Boolean = true,
) {
    // The block is optional, so the schema documents its keys as optional; once present, five are required.
    internal companion object : ProfileObject<ProfileProximityCalibration>(ProfileProximityCalibration(0, "", 0f, 0f, "")) {
        init {
            value("format_version", INTEGER, ProfileProximityCalibration::formatVersion, { copy(formatVersion = it) },
                "Calibration format: 1 retains legacy wave behavior; 2 separates presence and optional wave.", omitDefault = true,
                rule = within(1..2, "Expected calibration format 1 or 2."))
            value("presence_supported", BOOLEAN, ProfileProximityCalibration::presenceSupported, { copy(presenceSupported = it) },
                "Defaults true. False requires format 2 with verified wave capability and suppresses ordinary presence.", omitDefault = true)
            optional("wave", ProfileWaveCalibration, ProfileProximityCalibration::wave, { copy(wave = it) },
                "Optional independently validated wave capability, format 2 only.")
            value("revision", INTEGER, ProfileProximityCalibration::revision, { copy(revision = it) },
                "Positive revision of measured defaults.", required = true, documentedRequired = false,
                rule = within(1..Int.MAX_VALUE, "Calibration revision must be positive."))
            value("mode", TEXT, ProfileProximityCalibration::mode, { copy(mode = it) },
                "Observed representation; runtime samples must corroborate it.", required = true, documentedRequired = false,
                rule = oneOf(listOf("binary", "ranged")) { "Expected binary or ranged." })
            value("clear_raw", NUMBER, ProfileProximityCalibration::clearRaw, { copy(clearRaw = it) },
                "Finite clear observation.", required = true, documentedRequired = false, rule = finite("Clear observation must be finite."))
            value("near_raw", NUMBER, ProfileProximityCalibration::nearRaw, { copy(nearRaw = it) },
                "Distinct finite near observation.", required = true, documentedRequired = false, rule = finite("Near observation must be finite."))
            value("verification", TEXT, ProfileProximityCalibration::verification, { copy(verification = it) },
                "Required public evidence description or reference; never fetched.", required = true, documentedRequired = false, rule = text(500))
            value("near_enter", NUMBER, ProfileProximityCalibration::nearEnter, { copy(nearEnter = it) },
                "Normalized near threshold; default 0.65.")
            value("clear_exit", NUMBER, ProfileProximityCalibration::clearExit, { copy(clearExit = it) },
                "Normalized clear threshold below near_enter; default 0.30.")
            value("debounce_ms", INTEGER, ProfileProximityCalibration::debounceMs, { copy(debounceMs = it) },
                "Stable transition interval, 50-1000 ms; default 150.", rule = DEBOUNCE)
            value("clear_arm_ms", INTEGER, ProfileProximityCalibration::clearArmMs, { copy(clearArmMs = it) },
                "Clear arming interval, 200-10000 ms; default 700.")
            value("minimum_near_ms", INTEGER, ProfileProximityCalibration::minimumNearMs, { copy(minimumNearMs = it) },
                "Minimum gesture interval, 50-2000 ms; default 200.")
            value("maximum_near_ms", INTEGER, ProfileProximityCalibration::maximumNearMs, { copy(maximumNearMs = it) },
                "Maximum gesture interval, 200-10000 ms; default 4000.")
            value("cooldown_ms", INTEGER, ProfileProximityCalibration::cooldownMs, { copy(cooldownMs = it) },
                "Completed gesture cooldown, 200-10000 ms; default 1000.", rule = COOLDOWN)
        }
    }
}

/** Optional independently measured and validated wave capability; absence in format 2 means presence only. */
data class ProfileWaveCalibration(
    val pattern: String,
    val clearRaw: Float,
    val nearRaw: Float,
    val nearEnter: Float = 0.65f,
    val clearExit: Float = 0.30f,
    val debounceMs: Int = 150,
    val clearArmMs: Int = 700,
    val minimumNearMs: Int = 200,
    val maximumNearMs: Int = 4000,
    val cooldownMs: Int = 1000,
    val maxInterWaveGapMs: Int = 1800,
) {
    internal companion object : ProfileObject<ProfileWaveCalibration>(ProfileWaveCalibration("", 0f, 0f)) {
        init {
            value("pattern", TEXT, ProfileWaveCalibration::pattern, { copy(pattern = it) },
                "Single or double wave sequence.", required = true, documentedRequired = false,
                rule = oneOf(listOf("single", "double")) { "Expected single or double." })
            value("clear_raw", NUMBER, ProfileWaveCalibration::clearRaw, { copy(clearRaw = it) },
                "Finite independently measured wave clear observation.", required = true, documentedRequired = false, rule = finite("Clear observation must be finite."))
            value("near_raw", NUMBER, ProfileWaveCalibration::nearRaw, { copy(nearRaw = it) },
                "Finite distinct wave near observation.", required = true, documentedRequired = false, rule = finite("Near observation must be finite."))
            value("near_enter", NUMBER, ProfileWaveCalibration::nearEnter, { copy(nearEnter = it) },
                "Wave near threshold; default 0.65.")
            value("clear_exit", NUMBER, ProfileWaveCalibration::clearExit, { copy(clearExit = it) },
                "Wave clear threshold; default 0.30.")
            value("debounce_ms", INTEGER, ProfileWaveCalibration::debounceMs, { copy(debounceMs = it) },
                "Wave stable transition interval; default 150 ms.", rule = DEBOUNCE)
            value("clear_arm_ms", INTEGER, ProfileWaveCalibration::clearArmMs, { copy(clearArmMs = it) },
                "Wave clear arming interval; default 700 ms.")
            value("minimum_near_ms", INTEGER, ProfileWaveCalibration::minimumNearMs, { copy(minimumNearMs = it) },
                "Minimum wave near interval; default 200 ms.")
            value("maximum_near_ms", INTEGER, ProfileWaveCalibration::maximumNearMs, { copy(maximumNearMs = it) },
                "Maximum wave near interval; default 4000 ms.")
            value("cooldown_ms", INTEGER, ProfileWaveCalibration::cooldownMs, { copy(cooldownMs = it) },
                "Accepted wave cooldown; default 1000 ms.", rule = COOLDOWN)
            value("max_inter_wave_gap_ms", INTEGER, ProfileWaveCalibration::maxInterWaveGapMs, { copy(maxInterWaveGapMs = it) },
                "Maximum gap between double waves, 300-10000 ms; default 1800.",
                rule = within(300..10000, "Inter-wave gap must be 300-10000 ms."))
        }
    }
}

private val DEBOUNCE = within(50..1000, "Debounce must be 50-1000 ms.")
private val COOLDOWN = within(200..10000, "Cooldown must be 200-10000 ms.")

data class ProfileIdentity(
    val manufacturer: String? = null,
    val model: String? = null,
    val modelLabelStrategy: String = "display-name",
)

data class ProfileInput(
    val evdevButtons: List<ProfileEvdevButton> = emptyList(),
    /** False declares a panel with no physical keys; null (the key absent) is unknown. */
    val hasPhysicalButtons: Boolean? = null,
    val proximityKeys: ProfileProximityKeys? = null,
)

/** Linux key pulses surfaced by Android's accessibility input filter. */
data class ProfileProximityKeys(val deviceName: String, val nearCode: Int, val farCode: Int)

data class ProfileEvdevButton(
    val node: String,
    val code: Int,
    val grab: Boolean,
    val eventType: String,
    val sw: Boolean = false,
    /** When true, the up edge is reported too, as a distinct `<event_type>_RELEASED` event. Off by
     *  default, so a button stays press-only unless its profile opts in. */
    val release: Boolean = false,
    /** Exact Android InputDevice name; selects the rootless route instead of a fixed node. */
    val deviceName: String? = null,
)

data class ProfileCpu(val governors: Map<String, String>? = null)

/** Physical display facts. Nothing here is a rendering density: Android's logical DPI is observed live,
 *  and the recommendation lives under `provisioning.display`. */
data class ProfileDisplay(
    /** Legacy single approximate density. Kept verbatim so existing revisions keep their content hash;
     *  it resolves as `approximate` geometry and may not be combined with [geometry]. */
    val physicalPpi: Int? = null,
    val geometry: List<ProfileDisplayGeometry> = emptyList(),
)

/**
 * One panel variant's physical geometry. It applies only when the live physical mode has exactly these
 * pixels (either orientation) and, when prefixes are listed, the product version starts with one of them.
 * The active size is either a diagonal or width and height, never both.
 */
data class ProfileDisplayGeometry(
    val variant: String? = null,
    val productVersionPrefixes: List<String> = emptyList(),
    val widthPx: Int,
    val heightPx: Int,
    val activeDiagonalIn: Float? = null,
    val activeWidthMm: Float? = null,
    val activeHeightMm: Float? = null,
    /** The firmware's factory reset logical DPI for this variant; a rendering fact, never a physical one. */
    val factoryBaseDpi: Int? = null,
    val evidence: DisplayGeometryEvidence,
    val evidenceNote: String? = null,
)

/** Where a physical size came from. `approximate` marks values that must not be read as a measurement. */
enum class DisplayGeometryEvidence(val yamlName: String) {
    MEASURED("measured"),
    MODULE("module"),
    SPECIFICATION("specification"),
    APPROXIMATE("approximate"),
}

sealed interface ProfileDensity {
    data class Fixed(val value: Int) : ProfileDensity
    data class Strategy(val id: String) : ProfileDensity
}

data class ProfileProvisioning(
    val software: ProfileProvisioningSoftware = ProfileProvisioningSoftware(),
    val display: ProfileProvisioningDisplay = ProfileProvisioningDisplay(),
    val packages: List<ProfilePackageIntent> = emptyList(),
    val recipes: List<ProfileRecipeSelection> = emptyList(),
)

data class ProfileProvisioningSoftware(
    val webView: ProfileWebViewProvisioning? = null,
    val companion: ProfileCompanionProvisioning? = null,
    /**
     * The engines that may draw this panel's dashboard, most preferred first. Panel Assistant uses the
     * first one it can achieve on the panel. Empty means the system WebView alone.
     */
    val renderers: List<String> = emptyList(),
) {
    companion object {
        /** `webview` is the panel's system WebView; `gecko` is the GeckoView engine a build can bundle. */
        val KNOWN_RENDERERS: List<String> = listOf("webview", "gecko")
    }
}

data class ProfileWebViewProvisioning(
    /** Core-owned artifact id; profile files never define APK URLs or signer trust roots. */
    val artifact: String? = null,
    /** Android ABIs this panel's userspace requires a WebView APK to provide (e.g. `armeabi-v7a`). */
    val abis: List<String> = emptyList(),
    /** Framework-whitelisted WebView provider package names (`config_webview_packages.xml`). */
    val providers: List<String> = emptyList(),
    /** Maximum Chromium major version supported on this panel's OS/API level (e.g. 138 on API 27). */
    val maxMajor: Int? = null,
) {
    companion object {
        val KNOWN_ABIS: Set<String> = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        const val MAX_PROVIDERS = 8
        const val MAX_MAJOR_UPPER_BOUND = 9999
    }
}

data class ProfileCompanionProvisioning(
    val maxVersion: String,
)

data class ProfileProvisioningDisplay(
    val density: ProfileDensity? = null,
    val fontScale: Float? = null,
)

data class ProfilePackageIntent(
    val packageName: String,
    val desiredState: ProfilePackageDesiredState,
    val importance: ProfileProvisioningImportance,
    val tags: List<String> = emptyList(),
    val note: String = "",
)

enum class ProfilePackageDesiredState(val yamlName: String) {
    DISABLED("disabled"),
}

enum class ProfileProvisioningImportance(val yamlName: String) {
    RECOMMENDED("recommended"),
    OPTIONAL("optional"),
}

data class ProfileRecipeSelection(val id: String)
