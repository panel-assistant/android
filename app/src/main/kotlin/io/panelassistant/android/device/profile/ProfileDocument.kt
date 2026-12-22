package io.panelassistant.android.device.profile

import io.panelassistant.android.audio.CaptureDownmix
import io.panelassistant.android.audio.CaptureRoute
import io.panelassistant.android.audio.MicrophoneCaptureDeclaration
import io.panelassistant.android.audio.PlatformAecMode
import io.panelassistant.android.audio.PreferredMicDevice
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.RelayPolarity
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.hardware.LedTransfer
import io.panelassistant.android.hardware.TransferCurve
import io.panelassistant.android.hardware.Ws2812LedController
import io.panelassistant.android.platform.EzspSerialMode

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
) {
    internal companion object : ProfileObject<ProfileDocument>(
        ProfileDocument(
            schema = 0, id = "", version = "", displayName = "", socClass = "",
            metadata = ProfileProvenance(author = "", license = "", maturity = ProfileMaturity.DRAFT),
            requires = ProfileRequirements(), match = ProfileMatch(), platform = ProfilePlatform("", false),
            hardware = ProfileHardware(ProfileLed(""), ""), sensors = ProfileSensors(), identity = ProfileIdentity(),
            input = ProfileInput(), cpu = ProfileCpu(), display = ProfileDisplay(), provisioning = ProfileProvisioning(),
        ),
    ) {
        private val CONTENT_VERSION = Regex("^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?$")

        /** The decoder applies it too, so a document of another schema is refused before it is read as this one. */
        val SUPPORTED_SCHEMA = FieldRule<Int> {
            if (it != ProfileMetadata.SCHEMA) reject(
                "Unsupported schema $it; expected ${ProfileMetadata.SCHEMA}.", "unsupported-schema",
                mapOf("actual" to it.toString(), "expected" to ProfileMetadata.SCHEMA.toString()),
            )
        }

        init {
            value("schema", INTEGER, ProfileDocument::schema, { copy(schema = it) }, "Profile schema version; schema 2 is the current preview.", required = true, rule = SUPPORTED_SCHEMA)
            value("id", TEXT, ProfileDocument::id, { copy(id = it) }, "Stable lowercase letters/digits with interior dots or hyphens.", required = true, type = "slug",
                rule = FieldRule { if (!isProfileId(it)) reject("Use 1-128 lowercase letters or digits with interior dots and hyphens; consecutive dots are not allowed.", "profile-id-invalid") })
            value("version", TEXT, ProfileDocument::version, { copy(version = it) }, "Semantic version of this profile's content.", required = true, type = "version",
                rule = matching(CONTENT_VERSION, "Expected semantic version MAJOR.MINOR.PATCH.", "semantic-version-required"))
            value("display_name", TEXT, ProfileDocument::displayName, { copy(displayName = it) }, "Human-readable panel name.", required = true, rule = requiredText())
            value("soc_class", TEXT, ProfileDocument::socClass, { copy(socClass = it) }, "Human-readable SoC family.", required = true, rule = requiredText())
            value("setting_defaults", OBJECT, ProfileDocument::settingDefaults, { copy(settingDefaults = it) },
                "Defaults keyed by the settings reference's persistent setting keys. Values must use the setting's YAML scalar type and declared range; unknown, retired, read-only, transient and machine-owned keys are refused. Stored choices always win, including a choice equal to the app default. Profile changes affect only absent keys. Identity, migrations, owner-scoped state and live controllers retain their existing authority. An untouched vendor Zigbee gateway is never stopped by a default.",
                omitDefault = true, refuseNull = true)
            group("logging", ProfileLogging, ProfileDocument::logging, { copy(logging = it) }, refuseNull = true, omitEmpty = true)
            optional("soc", ProfileSoc, ProfileDocument::soc, { copy(soc = it) })
            group("metadata", ProfileProvenance, ProfileDocument::metadata, { copy(metadata = it) }, required = true)
            group("requires", ProfileRequirements, ProfileDocument::requires, { copy(requires = it) }, required = true)
            group("match", ProfileMatch, ProfileDocument::match, { copy(match = it) }, required = true)
            group("platform", ProfilePlatform, ProfileDocument::platform, { copy(platform = it) }, required = true)
            group("hardware", ProfileHardware, ProfileDocument::hardware, { copy(hardware = it) }, required = true)
            group("sensors", ProfileSensors, ProfileDocument::sensors, { copy(sensors = it) })
            group("identity", ProfileIdentity, ProfileDocument::identity, { copy(identity = it) })
            group("input", ProfileInput, ProfileDocument::input, { copy(input = it) })
            group("cpu", ProfileCpu, ProfileDocument::cpu, { copy(cpu = it) })
            group("display", ProfileDisplay, ProfileDocument::display, { copy(display = it) })
            group("provisioning", ProfileProvisioning, ProfileDocument::provisioning, { copy(provisioning = it) }, required = true)
        }
    }
}

/** Profiles select bounded core-owned rules, never arbitrary patterns or executable filters. */
data class ProfileLogging(val knownNoise: List<String> = emptyList()) {
    internal companion object : ProfileObject<ProfileLogging>(ProfileLogging()) {
        val KNOWN_RULES: Set<String> = setOf("selinux-permissive")

        init {
            value("known_noise", TEXTS, ProfileLogging::knownNoise, { copy(knownNoise = it) },
                "Core-owned vendor log-noise rule IDs. Rules must be unique; profiles cannot supply patterns. Empty or absent applies no rules.",
                omitDefault = true, refuseNull = true,
                rule = atMost<String>(KNOWN_RULES.size, "At most ${KNOWN_RULES.size} known noise rules are allowed.") +
                    eachOnce(oneOf(KNOWN_RULES.sorted()) { "Unknown log noise rule '$it'." }, reportBoth = true) { "Log noise rules must be unique." })
        }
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
) {
    internal companion object : ProfileObject<ProfileProvenance>(ProfileProvenance(author = "", license = "", maturity = ProfileMaturity.DRAFT)) {
        private val LICENSE = Regex("^[A-Za-z0-9][A-Za-z0-9.+-]{0,63}(?: (?:AND|OR) [A-Za-z0-9][A-Za-z0-9.+-]{0,63})*$")

        private fun entries(length: Int, code: String) = FieldRule<List<String>>(limits = ProfileFieldLimits(maximumItems = 32)) { list ->
            if (list.size > 32 || list.any { it.isBlank() || it.length > length }) reject("Use at most 32 non-empty entries of at most $length characters.", code)
        }

        init {
            value("author", TEXT, ProfileProvenance::author, { copy(author = it) }, "Profile author or organization.", required = true, rule = requiredText())
            value("source", TEXT, ProfileProvenance::source, { copy(source = it) }, "Canonical source page for this profile.", type = "https-url", rule = HTTPS_URL)
            value("license", TEXT, ProfileProvenance::license, { copy(license = it) }, "SPDX-style license expression.", required = true, type = "spdx-expression",
                rule = matching(LICENSE, "Expected a bounded SPDX-style license expression.", "license-expression-invalid"))
            value("maturity", oneOfEntries(ProfileMaturity.entries) { it.name.lowercase() }, ProfileProvenance::maturity, { copy(maturity = it) },
                "Author-declared evidence maturity; not a provenance or trust signal.", documentedRequired = true, refuseNull = true)
            value("tested_firmware", TEXTS, ProfileProvenance::testedFirmware, { copy(testedFirmware = it) },
                "Firmware builds against which this revision was tested.", rule = entries(120, "tested-firmware-bounds"))
            value("limitations", TEXTS, ProfileProvenance::limitations, { copy(limitations = it) },
                "Known profile limitations shown during review.", rule = entries(500, "limitations-bounds"))
            objects("links", ProfileLink, ProfileProvenance::links, { copy(links = it) }, omitDefault = true,
                rule = atMost(8, "At most 8 display links are allowed.", "profile-link-count-limit"))
        }
    }
}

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

    internal companion object : ProfileObject<ProfileSoc>(ProfileSoc("")) {
        init {
            value("model", TEXT, ProfileSoc::model, { copy(model = it) }, "Profile-evidenced SoC model; never runtime-fetched.",
                required = true, documentedRequired = false, rule = text())
            value("introduced_year", INTEGER, ProfileSoc::introducedYear, { copy(introducedYear = it) }, "Public introduction year when evidenced.",
                rule = within(1970..2100, "Must be between 1970 and 2100.", "introduced-year-range"))
            objects("cpu_cores", ProfileCpuCoreCluster, ProfileSoc::cpuCores, { copy(cpuCores = it) }, omitDefault = true,
                rule = atMost(8, "At most 8 CPU core clusters are allowed.", "cpu-cluster-count-limit"))
        }
    }
}

data class ProfileCpuCoreCluster(
    val architecture: String,
    val count: Int,
) {
    internal companion object : ProfileObject<ProfileCpuCoreCluster>(ProfileCpuCoreCluster("", 0)) {
        init {
            value("architecture", TEXT, ProfileCpuCoreCluster::architecture, { copy(architecture = it) },
                "CPU core architecture, for example Arm Cortex-A55.", required = true, rule = text(64))
            value("count", INTEGER, ProfileCpuCoreCluster::count, { copy(count = it) }, "Number of cores using this architecture.", required = true,
                rule = within(1..128, "Must be between 1 and 128 cores.", "cpu-core-count-range"))
        }
    }
}

/** Display-only reference. Profile links are never fetched by the service or used for provisioning. */
data class ProfileLink(
    val label: String,
    val url: String,
) {
    internal companion object : ProfileObject<ProfileLink>(ProfileLink("", "")) {
        private val NO_FORMAT_CONTROLS = FieldRule<String> { label ->
            if (label.codePoints().anyMatch { Character.getType(it) == Character.FORMAT.toInt() }) {
                reject("Must not contain Unicode format controls.", "unicode-format-controls-forbidden")
            }
        }

        init {
            value("label", TEXT, ProfileLink::label, { copy(label = it) }, "Short display label for a product or reference page.", required = true,
                rule = text(48) + NO_FORMAT_CONTROLS)
            value("url", TEXT, ProfileLink::url, { copy(url = it) }, "Display-only external HTTPS link; never fetched by ha-paneld.", required = true,
                type = "https-url", rule = HTTPS_URL)
        }
    }
}

data class ProfileRequirements(
    val minCoreVersion: String? = null,
    val drivers: Set<String> = emptySet(),
) {
    internal companion object : ProfileObject<ProfileRequirements>(ProfileRequirements()) {
        init {
            value("min_core_version", TEXT, ProfileRequirements::minCoreVersion, { copy(minCoreVersion = it) }, "Oldest compatible ha-paneld core.",
                type = "version", rule = RELEASE_VERSION)
            value("drivers", TEXTS, { it.drivers.sorted() }, { copy(drivers = it.toSet()) }, "Core-owned driver ids used by the profile.", required = true)
        }
    }
}

data class ProfileMatch(
    val priority: Int = 0,
    val fallback: Boolean = false,
    /** OR across groups, AND across predicates within one group. */
    val any: List<ProfileMatchGroup> = emptyList(),
) {
    internal companion object : ProfileObject<ProfileMatch>(ProfileMatch()) {
        init {
            value("priority", INTEGER, ProfileMatch::priority, { copy(priority = it) }, "Automatic-match priority from 0 to 1000.", required = true, rule = MATCH_PRIORITY)
            value("fallback", BOOLEAN, ProfileMatch::fallback, { copy(fallback = it) }, "True only for the bundled generic fallback.", required = true)
            objects("any", ProfileMatchGroup, ProfileMatch::any, { copy(any = it) }, required = true,
                rule = atMost(64, "At most 64 match groups are allowed.", "match-group-count-limit"))
        }
    }
}

data class ProfileMatchGroup(
    /** Specificity of this OR branch; exact product identities must outrank broad SoC fallbacks. */
    val priority: Int,
    val all: List<ProfilePredicate>,
) {
    internal companion object : ProfileObject<ProfileMatchGroup>(ProfileMatchGroup(0, emptyList())) {
        init {
            value("priority", INTEGER, ProfileMatchGroup::priority, { copy(priority = it) },
                "Branch specificity from 0 to 1000; exact identities outrank broad SoC matches.", required = true, rule = MATCH_PRIORITY)
            objects("all", ProfilePredicate, ProfileMatchGroup::all, { copy(all = it) }, required = true,
                rule = atMost<ProfilePredicate>(8, "At most 8 predicates are allowed per group.", "match-predicate-count-limit") + FieldRule {
                    if (it.isEmpty()) reject("A group must contain at least one predicate.", "match-predicate-required")
                    else if (it.all { predicate -> predicate.op == ProfileMatchOp.NOT_EQUALS }) {
                        reject("A group must contain at least one positive match predicate.", "match-positive-predicate-required")
                    }
                })
        }
    }
}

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
) {
    internal companion object : ProfileObject<ProfilePredicate>(ProfilePredicate(ProfileFact.MODEL, ProfileMatchOp.EQUALS, emptyList())) {
        init {
            value("field", oneOfEntries(ProfileFact.entries, ProfileFact::yamlName), ProfilePredicate::field, { copy(field = it) },
                "Immutable build fact.", documentedRequired = true, refuseNull = true)
            value("op", oneOfEntries(ProfileMatchOp.entries, ProfileMatchOp::yamlName), ProfilePredicate::op, { copy(op = it) },
                "Bounded string comparison.", documentedRequired = true, refuseNull = true)
            value("values", TEXTS, ProfilePredicate::values, { copy(values = it) }, "Lowercase comparison values.", required = true,
                rule = FieldRule(limits = ProfileFieldLimits(maximumItems = 32)) { list ->
                    if (list.size !in 1..32) reject("Provide 1-32 values.", "match-values-count-range")
                    list.forEach {
                        if (it.isBlank() || it.length > 100 || it != it.lowercase() || it.any { char -> char.code < 0x20 || char.code == 0x7f }) {
                            reject("Values must be non-empty lowercase strings without controls, at most 100 characters.", "match-value-invalid")
                        }
                    }
                })
        }
    }
}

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
) {
    internal companion object : ProfileObject<ProfilePlatform>(ProfilePlatform("", false)) {
        // An instance name glob (letters, digits, hyphens and *) then a DNS-SD service: ShellyWallDisplay-*._shelly._tcp.
        private val VENDOR_MDNS = matching(
            Regex("^[A-Za-z0-9*-]{1,63}\\._[a-z0-9-]{1,15}\\._(?:tcp|udp)$"),
            "Expected an instance glob and service, such as Vendor-*._vendor._tcp.", "vendor-mdns-invalid",
        )

        init {
            value("su_form", TEXT, ProfilePlatform::suForm, { copy(suForm = it) }, "Supported su calling convention.", required = true,
                rule = oneOf(SuForm.entries.map { it.yamlName }, "unknown-su-form") { "Unknown su form '$it'." })
            value("app_can_su", BOOLEAN, ProfilePlatform::appCanSu, { copy(appCanSu = it) }, "Whether an ordinary app can attempt su.", required = true)
            value("has_recents", BOOLEAN, ProfilePlatform::hasRecents, { copy(hasRecents = it) }, "Whether Android Recents is functional.")
            value("has_native_navbar", BOOLEAN, ProfilePlatform::hasNativeNavbar, { copy(hasNativeNavbar = it) },
                "Usable Android navigation bar: true or false overrides probing; omit to probe firmware visibility.")
            group("launcher", ProfileLauncher, ProfilePlatform::launcher, { copy(launcher = it) }, omitEmpty = true)
            value("vendor_mdns", TEXTS, ProfilePlatform::vendorMdns, { copy(vendorMdns = it) },
                "DNS-SD instances the vendor's own software announces, as instance-glob.service (ShellyWallDisplay-*._shelly._tcp); Panel Assistant browses them to find the panel.",
                omitDefault = true,
                rule = atMost<String>(8, "At most 8 vendor mDNS names are allowed.", "vendor-mdns-count-limit") +
                    eachOnce(VENDOR_MDNS, "duplicate-vendor-mdns", reportBoth = true) { "Duplicate vendor mDNS name." })
        }
    }
}

/** How the navbar Launcher button treats this firmware's HOME apps. */
data class ProfileLauncher(
    /** Vendor apps that register HOME but are not app drawers; the Launcher button skips them. */
    val vendorHomePackages: List<String> = emptyList(),
    /** A vendor activity whose creation starts a local service (`platform.launcher.vendor_service`). */
    val vendorService: ProfileVendorService? = null,
) {
    internal companion object : ProfileObject<ProfileLauncher>(ProfileLauncher()) {
        init {
            value("vendor_home_packages", TEXTS, ProfileLauncher::vendorHomePackages, { copy(vendorHomePackages = it) },
                "Vendor apps that register as Home but are not app drawers; the navbar Launcher button skips them.",
                type = "package-name[]", omitDefault = true,
                rule = atMost<String>(8, "At most 8 vendor home packages are allowed.", "vendor-home-package-count-limit") +
                    eachOnce(PACKAGE_NAME, "duplicate-vendor-home-package", reportBoth = true) { "Duplicate vendor home package." })
            optional("vendor_service", ProfileVendorService, ProfileLauncher::vendorService, { copy(vendorService = it) },
                "A vendor activity whose creation starts a local service; the app starts it once per boot, hidden under a cover, and leaves it running.")
        }
    }
}

/**
 * A vendor activity whose creation starts a local service: the app starts it once per boot, hidden
 * under a cover, and leaves it running. [activity] is a component, `pkg/.Class` or
 * `pkg/fully.qualified.Class`; [port] is the local TCP port the service listens on once created.
 */
data class ProfileVendorService(
    val activity: String,
    val port: Int,
) {
    internal companion object : ProfileObject<ProfileVendorService>(ProfileVendorService("", 0)) {
        /** `pkg/.Relative.Name` or `pkg/a.b.Name`. */
        private val COMPONENT = Regex("^$PACKAGE_PATTERN/(?:\\.?[A-Za-z_][A-Za-z0-9_$]*)(?:\\.[A-Za-z_][A-Za-z0-9_$]*)*$")

        init {
            value("activity", TEXT, ProfileVendorService::activity, { copy(activity = it) },
                "Activity component, pkg/.Class or pkg/fully.qualified.Class.", required = true,
                rule = matching(COMPONENT, "Expected an activity component, pkg/.Class or pkg/fully.qualified.Class."))
            value("port", INTEGER, ProfileVendorService::port, { copy(port = it) },
                "Local TCP port, 1 through 65535, the service listens on once the activity has been created.", required = true,
                rule = within(1..65535, "Port must be 1 through 65535."))
        }
    }
}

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
    val microphoneCapture: MicrophoneCaptureDeclaration? = null,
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
) {
    internal companion object : ProfileObject<ProfileHardware>(ProfileHardware(ProfileLed(""), "")) {
        private val RELAY_CLASSES = setOf("/sys/class/relay", "/sys/class/st_relay", "/sys/class/strelay", "/sys/devices/platform/leds")

        init {
            group("led", ProfileLed, ProfileHardware::led, { copy(led = it) }, required = true)
            value("screen_off", TEXT, ProfileHardware::screenOff, { copy(screenOff = it) }, "Preferred screen-off route.", required = true,
                rule = oneOf(ScreenOff.entries.map { it.yamlName }, "unknown-screen-off-route") { "Unknown screen-off route '$it'." })
            value("has_button_backlight", BOOLEAN, ProfileHardware::hasButtonBacklight, { copy(hasButtonBacklight = it) },
                "Helper-backed button backlight capability.")
            value("local_wake", TEXTS, ProfileHardware::localWake, { copy(localWake = it) },
                "How a fully dark panel wakes locally: touch, proximity (a wave once calibrated), button. Omit when unknown; an empty list means only Home Assistant wakes it.",
                whenNull = emptyList(),
                rule = eachOnce(oneOf(LocalWake.entries.map { it.yamlName }, "unknown-value") { "Unknown local wake source '$it'; expected touch, proximity or button." }) { "Duplicate local wake source." })
            value("zigbee_gateway_dir", TEXT, ProfileHardware::zigbeeGatewayDir, { copy(zigbeeGatewayDir = it) },
                "Supported Sonoff gateway directory.", type = "path", rule = allowedPath(setOf("/vendor/bin/siliconlabs_host")))
            value("ezsp_mode", TEXT, ProfileHardware::ezspMode, { copy(ezspMode = it) },
                "Allowlisted serial mode for the helper-backed zero-flash EZSP Zigbee router on /dev/ttyS5.",
                rule = EzspSerialMode.entries.map { it.wireValue }.let { modes -> oneOf(modes, "unknown-ezsp-mode") { "Unknown EZSP serial mode '$it'; expected ${modes.joinToString()}." } })
            value("relay_base", TEXT, ProfileHardware::relayBase, { copy(relayBase = it) },
                "Preferred supported relay sysfs class.", type = "path", rule = allowedPath(RELAY_CLASSES))
            value("relay_base_fallbacks", TEXTS, ProfileHardware::relayBaseFallbacks, { copy(relayBaseFallbacks = it) },
                "Alternative relay sysfs classes.", type = "path[]", omitDefault = true,
                rule = each(allowedPath(RELAY_CLASSES)) + atMost(3, "At most 3 fallback classes are allowed.", "relay-fallback-count-limit"))
            value("relay_count", INTEGER, ProfileHardware::relayCount, { copy(relayCount = it) },
                "Relays the board carries, 1 through 16; nodes above it are never offered.",
                rule = within(1..16, "Expected 1 through 16 relays.", "relay-count-range"))
            value("relay_polarity", TEXT, ProfileHardware::relayPolarity, { copy(relayPolarity = it) },
                "Logic level for on-board relays: normal (1 = on, 0 = off) or inverted (0 = on, 1 = off).",
                rule = oneOf(RelayPolarity.entries.map { it.yamlName }, "unknown-relay-polarity") { "Unknown relay polarity '$it'; expected normal or inverted." })
            value("relay_gpio_control", INTEGERS, ProfileHardware::relayGpioControl, { copy(relayGpioControl = it) },
                "GPIOs of relays on the vendor /dev/gpio_control ioctl, relay 1 first.", omitDefault = true)
            value("button_led_gpio_base", INTEGER, ProfileHardware::buttonLedGpioBase, { copy(buttonLedGpioBase = it) },
                "First GPIO in a button LED block.",
                rule = within(0..4092, "GPIO block base must be between 0 and 4092.", "gpio-block-base-range"))
            value("touch_click_gain", NUMBER, ProfileHardware::touchClickGain, { copy(touchClickGain = it) },
                "Touch-click feedback volume, 0.05 through 1.0.",
                rule = within(0.05f..1f, "Touch-click gain must be between 0.05 and 1.0.", "touch-click-gain-range"))
            value("camera", BOOLEAN, ProfileHardware::cameraDeclared, { copy(cameraDeclared = it) }, "Board carries a usable camera.")
            value("microphone", BOOLEAN, ProfileHardware::microphoneDeclared, { copy(microphoneDeclared = it) },
                "Board carries a usable microphone; independent of hardware.camera.")
            optional("microphone_capture", MicrophoneCaptureFields, ProfileHardware::microphoneCapture, { copy(microphoneCapture = it) })
            value("speaker", BOOLEAN, ProfileHardware::hasSpeaker, { copy(hasSpeaker = it) },
                "Board carries a loudspeaker, offered as a media player; defaults to true, so only a board without one declares false.", omitDefault = true)
            value("battery", BOOLEAN, ProfileHardware::batteryDeclared, { copy(batteryDeclared = it) },
                "Board carries a real battery; true enables battery entities when Android reports one, false suppresses them, and omitted falls back to plausibility checks.")
            value("camera_lens_offset_px", INTEGER, ProfileHardware::cameraLensOffsetPx, { copy(cameraLensOffsetPx = it) },
                "Screen pixels from the top of the active area up to the camera lens centre; centres the camera-in-use light on the lens.")
            optional("backlight", ProfileBacklight, ProfileHardware::backlight, { copy(backlight = it) })
            value("min_brightness", INTEGER, ProfileHardware::minBrightness, { copy(minBrightness = it) },
                "Hardware minimum visible backlight level on the 0..255 scale, 1 through 127; defaults to 10.",
                rule = within(1..127, "Minimum brightness must be between 1 and 127.", "min-brightness-range"))
            optional("button_backlight", ProfileLightCurve, ProfileHardware::buttonBacklight, { copy(buttonBacklight = it) })
        }
    }
}

/** `hardware.microphone_capture`: the capture route a profile declares for its microphone. */
private object MicrophoneCaptureFields : ProfileObject<MicrophoneCaptureDeclaration>(MicrophoneCaptureDeclaration()) {
    init {
        value("source", TEXT, MicrophoneCaptureDeclaration::source, { copy(source = it) },
            "Android audio source the microphone opens through; the owner's audio source setting overrides it.",
            rule = oneOf(MICROPHONE_CAPTURE_SOURCES) { "Unknown audio source '$it'; expected one of ${MICROPHONE_CAPTURE_SOURCES.joinToString()}." })
        value("sample_rate_hz", INTEGER, MicrophoneCaptureDeclaration::sampleRateHz, { copy(sampleRateHz = it) },
            "Rate the recorder is asked for: 16000, 44100 or 48000; resampled to 16 kHz before any consumer.",
            rule = oneOf(CaptureRoute.SUPPORTED_RATES_HZ) { "Unsupported capture rate $it; expected one of ${CaptureRoute.SUPPORTED_RATES_HZ.sorted().joinToString()}." })
        value("channels", INTEGER, MicrophoneCaptureDeclaration::channels, { copy(channels = it) },
            "Channel count the recorder is asked for, 1 or 2 (Android channels, never raw ALSA slots).",
            rule = oneOf(CaptureRoute.SUPPORTED_CHANNELS) { "Expected 1 or 2 channels, the count Android's recorder is asked for." })
        value("downmix", TEXT, MicrophoneCaptureDeclaration::downmix, { copy(downmix = it) },
            "How two channels become one: dominance takes a channel four times louder than the other over each 10 ms, else averages.",
            rule = CaptureDownmix.entries.map { it.wireValue }.let { modes -> oneOf(modes) { "Unknown downmix '$it'; expected one of ${modes.joinToString()}." } })
        value("preferred_device", TEXT, MicrophoneCaptureDeclaration::preferredDevice, { copy(preferredDevice = it) },
            "Input device the recorder prefers once built; auto keeps Android's routing.",
            rule = oneOf(PreferredMicDevice.entries.map { it.wireValue }) { "Unknown preferred device '$it'; expected auto, builtin or usb." })
        value("warmup_reads", INTEGER, MicrophoneCaptureDeclaration::warmupReads, { copy(warmupReads = it) },
            "Reads discarded after every open, 0 through 200; defaults to 16.",
            rule = within(0..CaptureRoute.MAX_WARMUP_READS, "Warm-up reads must be 0 through ${CaptureRoute.MAX_WARMUP_READS}."))
        value("platform_aec", TEXT, MicrophoneCaptureDeclaration::platformAec, { copy(platformAec = it) },
            "Platform echo canceller: auto attaches it when available, kept only when it reads back enabled.",
            rule = oneOf(PlatformAecMode.entries.map { it.wireValue }) { "Unknown platform_aec '$it'; expected auto, on or off." })
    }
}

/** The audio sources a profile's capture route may name: the `voice_audio_source` setting's own options. */
internal val MICROPHONE_CAPTURE_SOURCES = listOf("voice_recognition", "mic", "voice_communication")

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

    internal companion object : LightCurveObject<ProfileLightCurve>(ProfileLightCurve()) {
        init {
            curve({ it }, { it }, "Key-backlight transfer curve; needs has_button_backlight.", lowest = "level")
        }
    }
}

/** The curve keys every light shares; what makes a curve valid belongs to [ProfileLightCurve.toTransferCurve]. */
internal abstract class LightCurveObject<O : Any>(blank: O) : ProfileObject<O>(blank) {
    protected fun curve(
        get: (O) -> ProfileLightCurve,
        set: O.(ProfileLightCurve) -> O,
        description: String,
        lowest: String,
        required: Boolean = true,
        names: FieldRule<String> = FieldRule(CURVE_NAMES) {},
    ) {
        value("transfer", TEXT, { get(it).transfer }, { set(get(this).copy(transfer = it)) }, description,
            required = required, documentedRequired = false, rule = names)
        value("gamma", PRECISE_NUMBER, { get(it).gamma }, { set(get(this).copy(gamma = it)) },
            "Power-law exponent for transfer gamma, 0.2 through 5.0.")
        value("points", CONTROL_POINTS, { get(it).points }, { set(get(this).copy(points = it)) },
            "Control points for transfer points: [request, hardware] pairs from [0, 0] to [255, 255].")
        value("floor", INTEGER, { get(it).floor }, { set(get(this).copy(floor = it)) },
            "Hardware level, 0 through 127, that the lowest non-zero $lowest lands on; not with points.")
    }

    private companion object {
        val CURVE_NAMES = listOf("identity", "perceptual", "gamma", "points")

        /** `[[request, hardware], ...]` integer pairs; their ends and order belong to the curve. */
        val CONTROL_POINTS = FieldKind<List<Pair<Int, Int>>>(
            "integer[][]", TEXTS.missing, encode = { points -> points.map { (request, level) -> listOf(request, level) } },
        ) { raw, path, issues ->
            profileList(raw, path, issues).mapIndexedNotNull { index, item ->
                val pair = (item as? List<*>)?.map { (it as? Number)?.takeIf { number -> number.toDouble() % 1.0 == 0.0 }?.toInt() }
                if (pair?.size == 2 && null !in pair) pair[0]!! to pair[1]!!
                else {
                    issues += profileError("$path[$index]", "Expected an integer pair [request, hardware].")
                    null
                }
            }
        }
    }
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
) {
    internal companion object : LightCurveObject<ProfileBacklight>(ProfileBacklight(ProfileLightCurve())) {
        val ROUTES = listOf("setting", "node")

        init {
            curve(ProfileBacklight::curve, { copy(curve = it) }, "Backlight transfer curve from Home Assistant brightness to the backlight.", lowest = "brightness")
            value("route", TEXT, ProfileBacklight::route, { copy(route = it) },
                "Where a declared curve is applied: setting (the firmware pushes Android's brightness setting to the node, so ha-paneld leaves a changed level to it) or node (ha-paneld is the node's only writer).",
                rule = oneOf(ROUTES) { "Unknown backlight route '$it'; expected setting or node." })
        }
    }
}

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

    internal companion object : LightCurveObject<ProfileLed>(ProfileLed("")) {
        init {
            value("mechanism", TEXT, ProfileLed::mechanism, { copy(mechanism = it) }, "Built-in LED route.", required = true,
                rule = oneOf(LedMechanism.entries.map { it.yamlName }, "unknown-led-mechanism") { "Unknown LED mechanism '$it'." })
            value("count", INTEGER, ProfileLed::count, { copy(count = it) },
                "WS2812 strip length, 1 through ${Ws2812LedController.MAX_LED_COUNT}; defaults to ${Ws2812LedController.DEFAULT_LED_COUNT}. Only used if autodetect or rk3576-ioctl selects the strip.",
                rule = within(1..Ws2812LedController.MAX_LED_COUNT, "WS2812 LED count must be 1 through ${Ws2812LedController.MAX_LED_COUNT}."))
            curve(ProfileLed::curve, { copy(transfer = it.transfer, gamma = it.gamma, points = it.points, floor = it.floor) },
                "Core-owned LED transfer function; defaults to identity.", lowest = "channel value", required = false,
                names = oneOf(LedTransfer.NAMES, "unknown-core-transfer") { "Unknown core transfer '$it'." })
        }
    }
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
) {
    internal companion object : ProfileObject<ProfileIdentity>(ProfileIdentity()) {
        init {
            value("manufacturer", TEXT, ProfileIdentity::manufacturer, { copy(manufacturer = it) }, "Default HA manufacturer; null means infer.", rule = text())
            value("model", TEXT, ProfileIdentity::model, { copy(model = it) }, "Default HA model; null means infer.", rule = text())
            value("model_label_strategy", TEXT, ProfileIdentity::modelLabelStrategy, { copy(modelLabelStrategy = it) }, "Core-owned local label strategy.",
                rule = oneOf(listOf("display-name", "nspanel-product-version"), "unknown-core-strategy") { "Unknown core strategy." })
        }
    }
}

data class ProfileInput(
    val evdevButtons: List<ProfileEvdevButton> = emptyList(),
    /** False declares a panel with no physical keys; null (the key absent) is unknown. */
    val hasPhysicalButtons: Boolean? = null,
    val proximityKeys: ProfileProximityKeys? = null,
) {
    internal companion object : ProfileObject<ProfileInput>(ProfileInput()) {
        init {
            objects("evdev_buttons", ProfileEvdevButton, ProfileInput::evdevButtons, { copy(evdevButtons = it) },
                "Linux key mappings: node selects the helper; device_name selects Android accessibility without root.",
                rule = atMost(32, "At most 32 evdev mappings are allowed.", "evdev-mapping-count-limit"))
            value("has_physical_buttons", BOOLEAN, ProfileInput::hasPhysicalButtons, { copy(hasPhysicalButtons = it) },
                "False for a panel with no physical keys: no button event is offered to Home Assistant. Omit when unknown.")
            optional("proximity_keys", ProfileProximityKeys, ProfileInput::proximityKeys, { copy(proximityKeys = it) },
                "Binary proximity from named Android input key pulses; requires accessibility.", explainWrongType = true)
        }
    }
}

/** Linux key pulses surfaced by Android's accessibility input filter. */
data class ProfileProximityKeys(val deviceName: String, val nearCode: Int, val farCode: Int) {
    internal companion object : ProfileObject<ProfileProximityKeys>(ProfileProximityKeys("", 0, 0)) {
        init {
            value("device_name", TEXT, ProfileProximityKeys::deviceName, { copy(deviceName = it) },
                "Exact Android input device name.", required = true, documentedRequired = false)
            value("near_code", INTEGER, ProfileProximityKeys::nearCode, { copy(nearCode = it) },
                "Linux scan code for the near pulse.", required = true, documentedRequired = false)
            value("far_code", INTEGER, ProfileProximityKeys::farCode, { copy(farCode = it) },
                "Linux scan code for the far pulse.", required = true, documentedRequired = false)
        }
    }
}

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
) {
    internal companion object : ProfileObject<ProfileEvdevButton>(ProfileEvdevButton("", 0, false, "")) {
        init {
            value("node", TEXT, ProfileEvdevButton::node, { copy(node = it) },
                "Linux input device, /dev/input/eventN, read by the helper; excludes device_name.", omitDefault = true)
            value("device_name", TEXT, ProfileEvdevButton::deviceName, { copy(deviceName = it) },
                "Exact Android input device name; excludes node, grab and sw.",
                rule = FieldRule { if (!isInputDeviceName(it)) reject("Use a nonempty input device name of at most 128 characters.", "evdev-device-name-invalid") })
            value("code", INTEGER, ProfileEvdevButton::code, { copy(code = it) }, "Linux input code, 1 through 767.", required = true,
                rule = within(1..767, "Linux input code must be between 1 and 767.", "linux-input-code-range"))
            value("grab", BOOLEAN, ProfileEvdevButton::grab, { copy(grab = it) },
                "Take the device exclusively, so Android's own action for the key does not run.", required = true)
            value("event_type", TEXT, ProfileEvdevButton::eventType, { copy(eventType = it) },
                "Event type published to Home Assistant, KEYCODE_ and an uppercase name.", required = true,
                rule = matching(Regex("^(?=.{0,64}$)KEYCODE_[A-Z0-9_]+$"), "Use KEYCODE_ plus uppercase letters, digits, or underscores, at most 64 characters.", "keycode-format-invalid"))
            value("sw", BOOLEAN, ProfileEvdevButton::sw, { copy(sw = it) },
                "The code is a latching switch, reported on every toggle; defaults to false, a momentary key.")
            value("release", BOOLEAN, ProfileEvdevButton::release, { copy(release = it) },
                "Also report the up edge, as the event type followed by _RELEASED; defaults to false.")
        }
    }
}

internal fun isInputDeviceName(name: String) = name.isNotBlank() && name.length <= 128 && name.none(Char::isISOControl)

data class ProfileCpu(val governors: Map<String, String>? = null) {
    internal companion object : ProfileObject<ProfileCpu>(ProfileCpu()) {
        private val GOVERNORS = FieldKind<Map<String, String>>("map<string,string>", OBJECT.missing) { raw, path, issues ->
            OBJECT.decode(raw, path, issues)?.mapValues { (tier, governor) -> TEXT.decode(governor, "$path.$tier", issues).orEmpty() }
        }

        init {
            value("governors", GOVERNORS, ProfileCpu::governors, { copy(governors = it) }, "HA CPU tier to Linux governor mapping.",
                rule = FieldRule {
                    it.forEach { (tier, governor) ->
                        if (tier !in setOf("Performance", "Efficiency", "Auto")) reject("Unknown HA CPU tier.", "unknown-ha-cpu-tier", at = ".$tier")
                        if (!Regex("^[a-z][a-z0-9_-]{0,31}$").matches(governor)) reject("Invalid Linux governor name.", "linux-governor-name-invalid", at = ".$tier")
                    }
                })
        }
    }
}

/** Physical display facts. Nothing here is a rendering density: Android's logical DPI is observed live,
 *  and the recommendation lives under `provisioning.display`. */
data class ProfileDisplay(
    /** Legacy single approximate density. Kept verbatim so existing revisions keep their content hash;
     *  it resolves as `approximate` geometry and may not be combined with [geometry]. */
    val physicalPpi: Int? = null,
    val geometry: List<ProfileDisplayGeometry> = emptyList(),
) {
    internal companion object : ProfileObject<ProfileDisplay>(ProfileDisplay()) {
        init {
            value("physical_ppi", INTEGER, ProfileDisplay::physicalPpi, { copy(physicalPpi = it) },
                "Legacy approximate physical pixel density; read as approximate geometry. Not combinable with display.geometry.",
                rule = within(50..1000, "Physical PPI must be between 50 and 1000.", "physical-ppi-range"))
            objects("geometry", ProfileDisplayGeometry, ProfileDisplay::geometry, { copy(geometry = it) }, omitDefault = true,
                rule = atMost(8, "At most 8 display geometry variants are allowed.", "display-geometry-invalid"))
        }
    }
}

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
) {
    internal companion object : ProfileObject<ProfileDisplayGeometry>(
        ProfileDisplayGeometry(widthPx = 0, heightPx = 0, evidence = DisplayGeometryEvidence.APPROXIMATE),
    ) {
        init {
            value("variant", TEXT, ProfileDisplayGeometry::variant, { copy(variant = it) }, "Variant label, such as 86P.", rule = text(40))
            value("product_version_prefixes", TEXTS, ProfileDisplayGeometry::productVersionPrefixes, { copy(productVersionPrefixes = it) },
                "Product version prefixes this variant applies to; empty means any.", omitDefault = true,
                rule = atMost<String>(8, "At most 8 product version prefixes are allowed.", "display-geometry-invalid") + each(text(64)))
            value("width_px", INTEGER, ProfileDisplayGeometry::widthPx, { copy(widthPx = it) },
                "Physical display width in pixels; the variant applies only when the live physical mode matches, in either orientation.", required = true)
            value("height_px", INTEGER, ProfileDisplayGeometry::heightPx, { copy(heightPx = it) }, "Physical display height in pixels.", required = true)
            value("active_diagonal_in", NUMBER, ProfileDisplayGeometry::activeDiagonalIn, { copy(activeDiagonalIn = it) },
                "Active area diagonal in inches; state this or active width and height.")
            value("active_width_mm", NUMBER, ProfileDisplayGeometry::activeWidthMm, { copy(activeWidthMm = it) },
                "Active area width in millimetres, with active_height_mm.")
            value("active_height_mm", NUMBER, ProfileDisplayGeometry::activeHeightMm, { copy(activeHeightMm = it) },
                "Active area height in millimetres, with active_width_mm.")
            value("factory_base_dpi", INTEGER, ProfileDisplayGeometry::factoryBaseDpi, { copy(factoryBaseDpi = it) },
                "The firmware's factory reset logical DPI; a rendering fact, never physical density.",
                rule = within(80..640, "Density must be between 80 and 640 dpi.", "density-range"))
            value("evidence", oneOfEntries(DisplayGeometryEvidence.entries, DisplayGeometryEvidence::yamlName), ProfileDisplayGeometry::evidence, { copy(evidence = it) },
                "Where the active size comes from.", required = true)
            value("evidence_note", TEXT, ProfileDisplayGeometry::evidenceNote, { copy(evidenceNote = it) }, "Bounded citation for the evidence.", rule = text(200))
        }
    }
}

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
) {
    internal companion object : ProfileObject<ProfileProvisioning>(ProfileProvisioning()) {
        init {
            // The retired Shizuku recommendation: older and imported profiles still carry it.
            retiredBlock("access", setOf("shizuku"))
            group("software", ProfileProvisioningSoftware, ProfileProvisioning::software, { copy(software = it) })
            group("display", ProfileProvisioningDisplay, ProfileProvisioning::display, { copy(display = it) })
            objects("packages", ProfilePackageIntent, ProfileProvisioning::packages, { copy(packages = it) },
                rule = atMost(128, "At most 128 package desired-state entries are allowed.", "package-count-limit"))
            objects("recipes", ProfileRecipeSelection, ProfileProvisioning::recipes, { copy(recipes = it) },
                rule = atMost(32, "At most 32 recipes are allowed.", "recipe-count-limit"))
        }
    }
}

data class ProfileProvisioningSoftware(
    val webView: ProfileWebViewProvisioning? = null,
    val companion: ProfileCompanionProvisioning? = null,
    /**
     * The engines that may draw this panel's dashboard, most preferred first. Panel Assistant uses the
     * first one it can achieve on the panel. Empty means the system WebView alone.
     */
    val renderers: List<String> = emptyList(),
) {
    internal companion object : ProfileObject<ProfileProvisioningSoftware>(ProfileProvisioningSoftware()) {
        /** `webview` is the panel's system WebView; `gecko` is the GeckoView engine a build can bundle. */
        val KNOWN_RENDERERS: List<String> = listOf("webview", "gecko")

        init {
            optional("webview", ProfileWebViewProvisioning, ProfileProvisioningSoftware::webView, { copy(webView = it) })
            optional("companion", ProfileCompanionProvisioning, ProfileProvisioningSoftware::companion, { copy(companion = it) })
            value("renderers", TEXTS, ProfileProvisioningSoftware::renderers, { copy(renderers = it) },
                "Engines that may draw the dashboard, most preferred first; Panel Assistant uses the first it can achieve. Omitted means the system WebView.",
                omitDefault = true,
                rule = atMost<String>(KNOWN_RENDERERS.size, "At most ${KNOWN_RENDERERS.size} renderers are allowed.") +
                    eachOnce(oneOf(KNOWN_RENDERERS) { "Unknown renderer '$it'; expected one of ${KNOWN_RENDERERS.joinToString()}." }) { "Duplicate renderer '$it'." })
        }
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
    internal companion object : ProfileObject<ProfileWebViewProvisioning>(ProfileWebViewProvisioning()) {
        private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")

        init {
            value("artifact", TEXT, ProfileWebViewProvisioning::artifact, { copy(artifact = it) }, "Core-owned APK artifact and signer trust root.",
                rule = oneOf(ProfileArtifacts.webViews.keys.sorted(), "unknown-webview-artifact") { "Unknown core-owned WebView artifact '$it'." })
            value("abis", TEXTS, ProfileWebViewProvisioning::abis, { copy(abis = it) },
                "Android ABIs this panel's userspace requires a WebView APK to provide.", omitDefault = true,
                rule = atMost<String>(KNOWN_ABIS.size, "At most ${KNOWN_ABIS.size} WebView ABIs are allowed.") +
                    eachOnce(oneOf(KNOWN_ABIS) { "Unknown Android ABI '$it'; expected one of ${KNOWN_ABIS.joinToString()}." }) { "Duplicate WebView ABI '$it'." })
            value("providers", TEXTS, ProfileWebViewProvisioning::providers, { copy(providers = it) },
                "WebView provider package names accepted by this firmware's config_webview_packages.xml.", type = "package-name[]", omitDefault = true,
                rule = atMost<String>(8, "At most 8 WebView provider packages are allowed.") +
                    eachOnce(PACKAGE_NAME) { "Duplicate WebView provider package '$it'." })
            value("max_major", INTEGER, ProfileWebViewProvisioning::maxMajor, { copy(maxMajor = it) },
                "Maximum Chromium major version supported on this panel's OS/API level (for example 138 on Android 8.1 / API 27).",
                rule = within(1..9999, "Maximum Chromium major must be between 1 and 9999."))
        }
    }
}

data class ProfileCompanionProvisioning(
    val maxVersion: String,
) {
    internal companion object : ProfileObject<ProfileCompanionProvisioning>(ProfileCompanionProvisioning("")) {
        init {
            value("max_version", TEXT, ProfileCompanionProvisioning::maxVersion, { copy(maxVersion = it) }, "Newest known-good Companion version.",
                required = true, documentedRequired = false, type = "version", rule = RELEASE_VERSION)
        }
    }
}

data class ProfileProvisioningDisplay(
    val density: ProfileDensity? = null,
    val fontScale: Float? = null,
) {
    internal companion object : ProfileObject<ProfileProvisioningDisplay>(ProfileProvisioningDisplay()) {
        private val DENSITY = FieldKind<ProfileDensity>(
            "integer|strategy", INTEGER.missing,
            encode = { if (it is ProfileDensity.Fixed) it.value else (it as ProfileDensity.Strategy).id },
        ) { raw, path, issues ->
            when (raw) {
                is String -> ProfileDensity.Strategy(raw)
                is Number -> raw.asInt()?.let(ProfileDensity::Fixed)
                    ?: refuse(issues, path, "Expected a 32-bit integer or named strategy.", "expected-32-bit-integer-or-strategy")
                else -> refuse(issues, path, "Expected an integer or named strategy.", "expected-integer-or-strategy")
            }
        }

        init {
            value("density", DENSITY, ProfileProvisioningDisplay::density, { copy(density = it) }, "Recommended fixed dpi or nspanel-variant strategy.",
                rule = FieldRule {
                    if (it is ProfileDensity.Fixed && it.value !in 80..640) reject("Density must be between 80 and 640 dpi.", "density-range")
                    if (it is ProfileDensity.Strategy && it.id != "nspanel-variant") reject("Unknown core strategy '${it.id}'.", "unknown-core-strategy-value", mapOf("value" to it.id))
                })
            value("font_scale", NUMBER, ProfileProvisioningDisplay::fontScale, { copy(fontScale = it) }, "Recommended WebView text scale.",
                rule = within(0.5f..1.5f, "Font scale must be between 0.5 and 1.5.", "font-scale-range"))
        }
    }
}

data class ProfilePackageIntent(
    val packageName: String,
    val desiredState: ProfilePackageDesiredState,
    val importance: ProfileProvisioningImportance,
    val tags: List<String> = emptyList(),
    val note: String = "",
) {
    internal companion object : ProfileObject<ProfilePackageIntent>(
        ProfilePackageIntent("", ProfilePackageDesiredState.DISABLED, ProfileProvisioningImportance.OPTIONAL),
    ) {
        private val TAG = Regex("^[a-z][a-z0-9-]{0,23}$")

        init {
            value("package", TEXT, ProfilePackageIntent::packageName, { copy(packageName = it) }, "Android package whose desired state is declared.",
                required = true, type = "package-name", rule = PACKAGE_NAME)
            value("desired_state", oneOfEntries(ProfilePackageDesiredState.entries, ProfilePackageDesiredState::yamlName), ProfilePackageIntent::desiredState,
                { copy(desiredState = it) }, "Desired package state; never implicit consent.", documentedRequired = true, refuseNull = true)
            value("importance", oneOfEntries(ProfileProvisioningImportance.entries, ProfileProvisioningImportance::yamlName), ProfilePackageIntent::importance,
                { copy(importance = it) }, "Presentation priority only.", documentedRequired = true, refuseNull = true)
            value("tags", TEXTS, ProfilePackageIntent::tags, { copy(tags = it) }, "Bounded classifier labels.",
                rule = FieldRule(limits = ProfileFieldLimits(maximumItems = 8)) {
                    if (it.size > 8 || !it.all(TAG::matches)) reject("Use at most 8 lowercase tags of at most 24 characters.", "package-tag-bounds")
                })
            value("note", TEXT, ProfilePackageIntent::note, { copy(note = it) }, "Bounded explanatory note; never procedure text.",
                rule = FieldRule { if (it.length > 500) reject("Note must not exceed 500 characters.", "package-note-length-limit") })
        }
    }
}

enum class ProfilePackageDesiredState(val yamlName: String) {
    DISABLED("disabled"),
}

enum class ProfileProvisioningImportance(val yamlName: String) {
    RECOMMENDED("recommended"),
    OPTIONAL("optional"),
}

data class ProfileRecipeSelection(val id: String) {
    internal companion object : ProfileObject<ProfileRecipeSelection>(ProfileRecipeSelection("")) {
        init {
            value("id", TEXT, ProfileRecipeSelection::id, { copy(id = it) }, "Core-owned provisioning recipe id; no arguments or commands.", required = true,
                rule = oneOf(ProfileMetadata.recipes.sorted(), "unknown-core-recipe") { "Unknown core-owned recipe '$it'." })
        }
    }
}

private val MATCH_PRIORITY = within(0..1000, "Must be between 0 and 1000.", "match-priority-range")
private val RELEASE_VERSION = FieldRule<String> {
    if (!isReleaseVersion(it)) reject("Expected a bounded dotted release version.", "dotted-release-version-required")
}

internal fun isReleaseVersion(value: String) = value.length <= 64 && RELEASE_VERSION_PATTERN.matches(value)
private val RELEASE_VERSION_PATTERN = Regex("^[0-9]{1,6}(?:\\.[0-9]{1,6}){0,3}(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?$")

private const val PACKAGE_PATTERN = "[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+"
private val PACKAGE_NAME = matching(Regex("^$PACKAGE_PATTERN$"), "Invalid Android package name.", "android-package-name-invalid")
