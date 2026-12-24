package io.panelassistant.android.device.profile

import io.panelassistant.android.hardware.GpioControlRelays
import io.panelassistant.android.config.SettingType
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.RelayPolarity
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.audio.CaptureDownmix
import io.panelassistant.android.audio.CaptureRoute
import io.panelassistant.android.audio.PlatformAecMode
import io.panelassistant.android.audio.PreferredMicDevice
import io.panelassistant.android.hardware.LedTransfer
import io.panelassistant.android.hardware.TransferCurve
import io.panelassistant.android.hardware.Ws2812LedController
import io.panelassistant.android.util.UpdateChecker
import java.net.URI

internal object ProfileValidator {
    /** Admit against the existing registry before converting YAML scalars to canonical config text. */
    internal fun settingDefault(key: String, value: Any?): Validation {
        if (SettingsRegistry.isRetired(key)) return Validation.Bad("$key: retired setting")
        val spec = SettingsRegistry.spec(key) ?: return Validation.Bad("$key: unknown setting")
        if (spec.readOnly || spec.transient) return Validation.Bad("$key: setting is not persistent and writable")
        if (key in SettingsRegistry.machineOwnedKeys) return Validation.Bad("$key: setting is machine-owned state")
        if (key in SettingsRegistry.ownerOnlyKeys) return Validation.Bad("$key: only the panel's owner sets this")
        if (key == "bluetooth_proxy") return Validation.Bad("$key: requires explicit opt-in")
        val typeMatches = when (spec.type) {
            SettingType.BOOL -> value is Boolean
            SettingType.INT, SettingType.LONG -> value is Int || value is Long || value is java.math.BigInteger
            SettingType.FLOAT -> value is Number
            SettingType.ENUM, SettingType.STRING, SettingType.PASSWORD -> value is String
        }
        if (!typeMatches) return Validation.Bad("$key: expected a YAML ${spec.type.name.lowercase()} scalar")
        val admitted = SettingValue.validate(spec, value.toString())
        if (admitted is Validation.Ok && spec.type == SettingType.INT && admitted.normalized.toIntOrNull() == null) {
            return Validation.Bad("$key: integer exceeds the stored Int range")
        }
        return admitted
    }

    private val packagePattern = Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+$")
    // An instance name glob (letters, digits, hyphens and *) then a DNS-SD service: ShellyWallDisplay-*._shelly._tcp.
    private val vendorMdnsPattern = Regex("^[A-Za-z0-9*-]{1,63}\\._[a-z0-9-]{1,15}\\._(?:tcp|udp)$")
    /** The class half of a component: `.Relative.Name` or a fully qualified `a.b.Name`. */
    private val componentClassPattern = Regex("^(?:\\.?[A-Za-z_][A-Za-z0-9_$]*)(?:\\.[A-Za-z_][A-Za-z0-9_$]*)*$")
    private val versionPattern = Regex("^[0-9]{1,6}(?:\\.[0-9]{1,6}){0,3}(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?$")
    private val contentVersionPattern = Regex("^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?$")
    private val licensePattern = Regex("^[A-Za-z0-9][A-Za-z0-9.+-]{0,63}(?: (?:AND|OR) [A-Za-z0-9][A-Za-z0-9.+-]{0,63})*$")
    private val eventTypePattern = Regex("^KEYCODE_[A-Z0-9_]+$")

    fun validate(document: ProfileDocument, coreVersion: String, bundled: Boolean): List<ProfileIssue> {
        val issues = mutableListOf<ProfileIssue>()
        fun reject(
            path: String,
            message: String,
            code: String? = null,
            params: Map<String, String> = emptyMap(),
        ) { issues += ProfileIssue(ProfileIssueSeverity.ERROR, path, message, code?.let { runCatching { ProfilePresentation(it, params) }.getOrNull() }) }
        fun warn(
            path: String,
            message: String,
            code: String? = null,
            params: Map<String, String> = emptyMap(),
        ) { issues += ProfileIssue(ProfileIssueSeverity.WARNING, path, message, code?.let { runCatching { ProfilePresentation(it, params) }.getOrNull() }) }
        fun boundedText(value: String?, path: String, max: Int = 100) {
            if (value != null && (value.isBlank() || value.length > max || value.any { it.code < 0x20 || it.code == 0x7f })) {
                reject(
                    path,
                    "Must contain 1-$max characters without control characters.",
                    "bounded-text",
                    mapOf("min" to "1", "max" to max.toString()),
                )
            }
        }
        fun containsFormatControl(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                val codePoint = Character.codePointAt(value, index)
                if (Character.getType(codePoint) == Character.FORMAT.toInt()) return true
                index += Character.charCount(codePoint)
            }
            return false
        }
        fun validHttpsUrl(value: String, path: String) {
            val uri = runCatching { URI(value) }.getOrNull()
            if (
                value.length > 500 || uri?.scheme != "https" || uri.host.isNullOrBlank() ||
                uri.userInfo != null
            ) {
                reject(path, "Must be an absolute HTTPS URL without user information, at most 500 characters.", "invalid-https-url")
            }
        }
        if (document.schema != ProfileMetadata.SCHEMA) reject(
            "schema",
            "Unsupported schema ${document.schema}; expected ${ProfileMetadata.SCHEMA}.",
            "unsupported-schema",
            mapOf("actual" to document.schema.toString(), "expected" to ProfileMetadata.SCHEMA.toString()),
        )
        if (!isProfileId(document.id)) reject("id", "Use 1-128 lowercase letters or digits with interior dots and hyphens; consecutive dots are not allowed.", "profile-id-invalid")
        if (!contentVersionPattern.matches(document.version)) reject("version", "Expected semantic version MAJOR.MINOR.PATCH.", "semantic-version-required")
        fun boundedRequiredText(value: String, path: String, max: Int = 100) {
            if (value.isBlank() || value.length > max) {
                reject(
                    path,
                    "Must contain 1-$max characters.",
                    "bounded-text-basic",
                    mapOf("min" to "1", "max" to max.toString()),
                )
            }
        }
        boundedRequiredText(document.displayName, "display_name")
        boundedRequiredText(document.socClass, "soc_class")
        if (document.logging.knownNoise.size > ProfileLogging.KNOWN_RULES.size) {
            reject("logging.known_noise", "At most ${ProfileLogging.KNOWN_RULES.size} known noise rules are allowed.")
        }
        val seenNoiseRules = mutableSetOf<String>()
        document.logging.knownNoise.forEachIndexed { index, rule ->
            val path = "logging.known_noise[$index]"
            if (rule !in ProfileLogging.KNOWN_RULES) reject(path, "Unknown log noise rule '$rule'.")
            if (!seenNoiseRules.add(rule)) reject(path, "Log noise rules must be unique.")
        }
        val settingDefaults = mutableMapOf<String, String>()
        document.settingDefaults.forEach { (key, value) ->
            val admitted = settingDefault(key, value)
            if (admitted is Validation.Bad) reject("setting_defaults.$key", admitted.reason)
            if (admitted is Validation.Ok) settingDefaults[key] = admitted.normalized
        }
        SettingsRegistry.automaticBrightnessBoundsError(
            settingDefaults,
            requireNotNull(SettingsRegistry.spec("auto_brightness_minimum_percent")).default.toInt(),
            requireNotNull(SettingsRegistry.spec("auto_brightness_maximum_percent")).default.toInt(),
        )?.let { reject("setting_defaults.auto_brightness_maximum_percent", it) }
        boundedRequiredText(document.metadata.author, "metadata.author")
        document.metadata.source?.let { validHttpsUrl(it, "metadata.source") }
        if (document.metadata.links.size > 8) reject("metadata.links", "At most 8 display links are allowed.", "profile-link-count-limit")
        val seenLinkUrls = mutableSetOf<String>()
        val seenLinkLabels = mutableSetOf<String>()
        document.metadata.source?.let {
            seenLinkUrls.add(it)
            seenLinkLabels.add("panel details")
        }
        document.metadata.links.forEachIndexed { index, link ->
            val path = "metadata.links[$index]"
            boundedText(link.label, "$path.label", 48)
            if (containsFormatControl(link.label)) {
                reject("$path.label", "Must not contain Unicode format controls.", "unicode-format-controls-forbidden")
            }
            validHttpsUrl(link.url, "$path.url")
            if (!seenLinkUrls.add(link.url)) reject("$path.url", "Duplicate profile link URL.", "duplicate-profile-link-url")
            if (!seenLinkLabels.add(link.label.lowercase())) reject("$path.label", "Profile link labels must be unique.", "duplicate-profile-link-label")
        }
        document.soc?.let { soc ->
            boundedText(soc.model, "soc.model", 100)
            soc.introducedYear?.let { year ->
                if (year !in 1970..2100) reject("soc.introduced_year", "Must be between 1970 and 2100.", "introduced-year-range")
            }
            if (soc.cpuCores.size > 8) reject("soc.cpu_cores", "At most 8 CPU core clusters are allowed.", "cpu-cluster-count-limit")
            val architectures = mutableSetOf<String>()
            var totalCores = 0
            soc.cpuCores.forEachIndexed { index, cluster ->
                val path = "soc.cpu_cores[$index]"
                boundedText(cluster.architecture, "$path.architecture", 64)
                if (cluster.count !in 1..128) reject("$path.count", "Must be between 1 and 128 cores.", "cpu-core-count-range")
                totalCores += cluster.count.coerceAtLeast(0)
                if (!architectures.add(cluster.architecture.lowercase())) {
                    reject("$path.architecture", "CPU core architectures must be unique within the SoC description.", "duplicate-cpu-architecture")
                }
            }
            if (totalCores > 256) reject("soc.cpu_cores", "At most 256 total CPU cores are allowed.", "cpu-total-count-limit")
        }
        if (!licensePattern.matches(document.metadata.license)) reject("metadata.license", "Expected a bounded SPDX-style license expression.", "license-expression-invalid")
        if (document.metadata.testedFirmware.size > 32 || document.metadata.testedFirmware.any { it.isBlank() || it.length > 120 }) reject("metadata.tested_firmware", "Use at most 32 non-empty entries of at most 120 characters.", "tested-firmware-bounds")
        if (document.metadata.limitations.size > 32 || document.metadata.limitations.any { it.isBlank() || it.length > 500 }) reject("metadata.limitations", "Use at most 32 non-empty entries of at most 500 characters.", "limitations-bounds")
        if (document.match.priority !in 0..1000) reject("match.priority", "Must be between 0 and 1000.", "match-priority-range")
        if (document.match.fallback && (!bundled || document.id != "generic")) reject("match.fallback", "Only the bundled generic profile may be a fallback.", "generic-fallback-only")
        if (!document.match.fallback && document.match.any.isEmpty()) reject("match.any", "At least one match group is required.", "match-group-required")
        if (document.match.any.size > 64) reject("match.any", "At most 64 match groups are allowed.", "match-group-count-limit")
        document.match.any.forEachIndexed { groupIndex, group ->
            if (group.priority !in 0..1000) reject("match.any[$groupIndex].priority", "Must be between 0 and 1000.", "match-priority-range")
            if (group.all.isEmpty()) reject("match.any[$groupIndex].all", "A group must contain at least one predicate.", "match-predicate-required")
            if (group.all.isNotEmpty() && group.all.none { it.op != ProfileMatchOp.NOT_EQUALS }) {
                reject("match.any[$groupIndex].all", "A group must contain at least one positive match predicate.", "match-positive-predicate-required")
            }
            if (group.all.size > 8) reject("match.any[$groupIndex].all", "At most 8 predicates are allowed per group.", "match-predicate-count-limit")
            group.all.forEachIndexed { predicateIndex, predicate ->
                val path = "match.any[$groupIndex].all[$predicateIndex].values"
                if (predicate.values.isEmpty() || predicate.values.size > 32) reject(path, "Provide 1-32 values.", "match-values-count-range")
                predicate.values.forEach {
                    if (it.isBlank() || it.length > 100 || it != it.lowercase() || it.any { char -> char.code < 0x20 || char.code == 0x7f }) reject(path, "Values must be non-empty lowercase strings without controls, at most 100 characters.", "match-value-invalid")
                }
            }
        }
        document.requires.minCoreVersion?.let {
            if (it.length > 64 || !versionPattern.matches(it)) reject("requires.min_core_version", "Expected a bounded dotted release version.", "dotted-release-version-required")
            else if ((UpdateChecker.compareVersions(coreVersion, it) ?: -1) < 0) reject(
                "requires.min_core_version",
                "Requires Panel Assistant $it or newer; this core is $coreVersion.",
                "core-version-required",
                mapOf("required" to it, "current" to coreVersion),
            )
        }
        val knownDrivers = ProfileMetadata.drivers.mapTo(mutableSetOf()) { it.id }
        document.requires.drivers.forEach {
            if (it !in knownDrivers) reject("requires.drivers", "Unknown core driver '$it'.", "unknown-core-driver", mapOf("value" to it))
        }
        if (SuForm.ofYaml(document.platform.suForm) == null) reject("platform.su_form", "Unknown su form '${document.platform.suForm}'.", "unknown-su-form", mapOf("value" to document.platform.suForm))
        if (document.platform.suForm == SuForm.NONE.yamlName && document.platform.appCanSu) reject("platform.app_can_su", "Cannot be true when su_form is none.", "app-su-needs-su-form")
        val vendorHome = document.platform.launcher.vendorHomePackages
        if (vendorHome.size > 8) reject("platform.launcher.vendor_home_packages", "At most 8 vendor home packages are allowed.", "vendor-home-package-count-limit")
        vendorHome.forEachIndexed { index, pkg ->
            val path = "platform.launcher.vendor_home_packages[$index]"
            if (!packagePattern.matches(pkg)) reject(path, "Invalid Android package name.", "android-package-name-invalid")
            if (vendorHome.indexOf(pkg) != index) reject(path, "Duplicate vendor home package.", "duplicate-vendor-home-package")
        }
        val vendorMdns = document.platform.vendorMdns
        if (vendorMdns.size > 8) reject("platform.vendor_mdns", "At most 8 vendor mDNS names are allowed.", "vendor-mdns-count-limit")
        vendorMdns.forEachIndexed { index, name ->
            val path = "platform.vendor_mdns[$index]"
            if (!vendorMdnsPattern.matches(name)) reject(path, "Expected an instance glob and service, such as Vendor-*._vendor._tcp.", "vendor-mdns-invalid")
            if (vendorMdns.indexOf(name) != index) reject(path, "Duplicate vendor mDNS name.", "duplicate-vendor-mdns")
        }
        document.platform.launcher.vendorService?.let { service ->
            val pkg = service.activity.substringBefore('/', "")
            val cls = service.activity.substringAfter('/', "")
            if (!packagePattern.matches(pkg) || !componentClassPattern.matches(cls)) {
                reject("platform.launcher.vendor_service.activity", "Expected an activity component, pkg/.Class or pkg/fully.qualified.Class.", "component-name-invalid", mapOf("value" to service.activity))
            }
            if (service.port !in 1..65535) reject("platform.launcher.vendor_service.port", "Port must be 1 through 65535.", "port-out-of-range", mapOf("value" to service.port.toString()))
        }
        if (document.hardware.screenOff == ScreenOff.VENDOR_RPC.yamlName && document.platform.launcher.vendorService == null) {
            reject("hardware.screen_off", "The vendor-rpc route needs platform.launcher.vendor_service to name the vendor's local port.")
        }
        if (LedMechanism.ofYaml(document.hardware.led.mechanism) == null) {
            reject("hardware.led.mechanism", "Unknown LED mechanism '${document.hardware.led.mechanism}'.", "unknown-led-mechanism", mapOf("value" to document.hardware.led.mechanism))
        }
        document.hardware.backlight?.let { backlight ->
            val curve = runCatching { backlight.curve.toTransferCurve() }.onFailure {
                reject("hardware.backlight", "Invalid backlight transfer: ${it.message}.")
            }.getOrNull()
            if (backlight.route != null && backlight.route !in BACKLIGHT_ROUTES) {
                reject("hardware.backlight.route", "Unknown backlight route '${backlight.route}'; expected setting or node.")
            } else if (backlight.route == null && curve != null && curve != TransferCurve.Identity) {
                reject("hardware.backlight.route", "A backlight curve must name its route: setting or node.")
            }
        }
        document.hardware.minBrightness?.let { min ->
            if (min !in 1..127) {
                reject("hardware.min_brightness", "Minimum brightness must be between 1 and 127.", "min-brightness-range")
            }
        }
        document.hardware.microphoneCapture?.let { capture ->
            val path = "hardware.microphone_capture"
            if (document.hardware.microphoneDeclared == false) {
                reject(path, "A capture route needs a microphone; this profile declares microphone: false.")
            }
            capture.source?.let { if (it !in MICROPHONE_CAPTURE_SOURCES) reject("$path.source", "Unknown audio source '$it'; expected one of ${MICROPHONE_CAPTURE_SOURCES.joinToString()}.") }
            capture.sampleRateHz?.let { if (it !in CaptureRoute.SUPPORTED_RATES_HZ) reject("$path.sample_rate_hz", "Unsupported capture rate $it; expected one of ${CaptureRoute.SUPPORTED_RATES_HZ.sorted().joinToString()}.") }
            capture.channels?.let { if (it !in CaptureRoute.SUPPORTED_CHANNELS) reject("$path.channels", "Expected 1 or 2 channels, the count Android's recorder is asked for.") }
            capture.downmix?.let { if (CaptureDownmix.ofWire(it) == null) reject("$path.downmix", "Unknown downmix '$it'; expected one of ${CaptureDownmix.entries.joinToString { mode -> mode.wireValue }}.") }
            capture.preferredDevice?.let { if (PreferredMicDevice.ofWire(it) == null) reject("$path.preferred_device", "Unknown preferred device '$it'; expected auto, builtin or usb.") }
            capture.warmupReads?.let { if (it !in 0..CaptureRoute.MAX_WARMUP_READS) reject("$path.warmup_reads", "Warm-up reads must be 0 through ${CaptureRoute.MAX_WARMUP_READS}.") }
            capture.platformAec?.let { if (PlatformAecMode.ofWire(it) == null) reject("$path.platform_aec", "Unknown platform_aec '$it'; expected auto, on or off.") }
        }
        document.hardware.buttonBacklight?.let { curve ->
            if (!document.hardware.hasButtonBacklight) {
                reject("hardware.button_backlight", "A key-backlight curve needs has_button_backlight: true.")
            }
            runCatching { curve.toTransferCurve() }.onFailure {
                reject("hardware.button_backlight", "Invalid key-backlight transfer: ${it.message}.")
            }
        }
        val led = document.hardware.led
        led.count?.let { count ->
            if (count !in 1..Ws2812LedController.MAX_LED_COUNT) {
                reject("hardware.led.count", "WS2812 LED count must be 1 through ${Ws2812LedController.MAX_LED_COUNT}.")
            }
            if (LedMechanism.ofYaml(led.mechanism) !in setOf(LedMechanism.AUTODETECT, LedMechanism.RK3576_IOCTL)) {
                reject("hardware.led.count", "WS2812 LED count requires the autodetect or rk3576-ioctl mechanism.")
            }
        }
        if (led.transfer == LedTransfer.RK3576_FOUR_BIT) {
            if (led.gamma != null || led.points != null || led.floor != null) {
                reject("hardware.led", "The rk3576-four-bit stub takes no gamma, points or floor.")
            }
        } else if (led.transfer in LedTransfer.NAMES) {
            runCatching { led.curve.toTransferCurve() }.onFailure {
                reject("hardware.led", "Invalid LED transfer: ${it.message}.")
            }
        }
        if (document.hardware.led.transfer !in LedTransfer.NAMES) reject("hardware.led.transfer", "Unknown core transfer '${document.hardware.led.transfer}'.", "unknown-core-transfer", mapOf("value" to document.hardware.led.transfer))
        val localWake = document.hardware.localWake.orEmpty()
        localWake.forEachIndexed { index, value ->
            val path = "hardware.local_wake[$index]"
            if (LocalWake.ofYaml(value) == null) reject(path, "Unknown local wake source '$value'; expected touch, proximity or button.", "unknown-value", mapOf("value" to value))
            else if (localWake.indexOf(value) != index) reject(path, "Duplicate local wake source.")
        }
        val screenOff = ScreenOff.ofYaml(document.hardware.screenOff)
        if (screenOff == null) reject("hardware.screen_off", "Unknown screen-off route '${document.hardware.screenOff}'.", "unknown-screen-off-route", mapOf("value" to document.hardware.screenOff))
        if (screenOff == ScreenOff.SU_BLPOWER && !document.platform.appCanSu) reject("hardware.screen_off", "su-blpower requires app_can_su: true.", "su-blpower-needs-app-su")
        if (screenOff == ScreenOff.DAEMON_BLPOWER && document.platform.appCanSu) reject("hardware.screen_off", "daemon-blpower is reserved for sandbox-walled profiles.", "daemon-blpower-sandbox-only")
        if (LedMechanism.ofYaml(document.hardware.led.mechanism) in setOf(LedMechanism.RK3576_IOCTL_DAEMON, LedMechanism.SYSFS_DAEMON) && document.platform.appCanSu) reject("hardware.led.mechanism", "Daemon-only LED routes are reserved for sandbox-walled profiles.", "daemon-led-sandbox-only")
        validateAllowedPath(
            document.hardware.zigbeeGatewayDir,
            "hardware.zigbee_gateway_dir",
            setOf("/vendor/bin/siliconlabs_host"),
            issues,
        )
        document.hardware.ezspMode?.let { mode ->
            if (EzspSerialMode.ofYaml(mode) == null) {
                reject(
                    "hardware.ezsp_mode",
                    "Unknown EZSP serial mode '$mode'; expected ${EzspSerialMode.entries.joinToString(", ") { it.wireValue }}.",
                    "unknown-ezsp-mode",
                    mapOf("value" to mode),
                )
            }
        }
        val relayClasses = setOf("/sys/class/relay", "/sys/class/st_relay", "/sys/class/strelay", "/sys/devices/platform/leds")
        validateAllowedPath(document.hardware.relayBase, "hardware.relay_base", relayClasses, issues)
        document.hardware.relayBaseFallbacks.forEachIndexed { index, path ->
            validateAllowedPath(path, "hardware.relay_base_fallbacks[$index]", relayClasses, issues)
        }
        if (document.hardware.relayBaseFallbacks.size > 3) reject("hardware.relay_base_fallbacks", "At most 3 fallback classes are allowed.", "relay-fallback-count-limit")
        if (document.hardware.relayBaseFallbacks.size != document.hardware.relayBaseFallbacks.toSet().size || document.hardware.relayBase in document.hardware.relayBaseFallbacks) {
            reject("hardware.relay_base_fallbacks", "Relay class paths must be unique.", "relay-paths-unique")
        }
        document.hardware.relayCount?.let { count ->
            if (count !in 1..16) reject("hardware.relay_count", "Expected 1 through 16 relays.", "relay-count-range")
            if (document.hardware.relayBase == null && document.hardware.relayGpioControl.isEmpty()) reject("hardware.relay_count", "A relay count needs hardware.relay_base or hardware.relay_gpio_control.", "relay-count-needs-base")
        }
        document.hardware.relayPolarity?.let { polarity ->
            if (RelayPolarity.ofYaml(polarity) == null) {
                reject("hardware.relay_polarity", "Unknown relay polarity '$polarity'; expected normal or inverted.", "unknown-relay-polarity", mapOf("value" to polarity))
            }
            if (document.hardware.relayBase == null && document.hardware.relayGpioControl.isEmpty()) {
                reject("hardware.relay_polarity", "Relay polarity needs hardware.relay_base or hardware.relay_gpio_control.", "relay-polarity-needs-base")
            }
        }
        document.hardware.relayGpioControl.takeIf { it.isNotEmpty() }?.let { gpios ->
            // Only reviewed board mappings: these GPIOs switch mains loads, and an imported profile also
            // supplies its own identity match, so it must not be able to point the ioctl at other pins.
            // A shipped profile only: an imported copy, even of a reviewed mapping, never drives these relays.
            if (!bundled) {
                reject("hardware.relay_gpio_control", "gpio_control relays are available only in reviewed shipped profiles.", "relay-gpio-bundled-only")
            }
            if (!GpioControlRelays.isReviewedForProfile(document.id, gpios)) {
                reject("hardware.relay_gpio_control", "Only reviewed shipped gpio_control relay mappings are supported.", "relay-gpio-unreviewed")
            }
            if (document.hardware.relayBase != null || document.hardware.relayBaseFallbacks.isNotEmpty()) {
                reject("hardware.relay_gpio_control", "Declare either a relay class or gpio_control relays, not both.", "relay-mechanism-exclusive")
            }
            if (document.hardware.relayCount != gpios.size) {
                reject("hardware.relay_gpio_control", "hardware.relay_count must equal the number of relay GPIOs.", "relay-count-matches-gpios")
            }
        }
        document.hardware.outputGpioControl.takeIf { it.isNotEmpty() }?.let { gpios ->
            // The same rule as the relays: reviewed shipped mappings only, so an imported profile, which also
            // supplies its own identity match, cannot point the ioctl at other pins.
            if (!bundled) {
                reject("hardware.output_gpio_control", "gpio_control outputs are available only in reviewed shipped profiles.", "output-gpio-bundled-only")
            }
            if (!GpioControlRelays.isReviewedOutputsForProfile(document.id, gpios)) {
                reject("hardware.output_gpio_control", "Only reviewed shipped gpio_control output mappings are supported.", "output-gpio-unreviewed")
            }
            if (gpios.any { it in document.hardware.relayGpioControl }) {
                reject("hardware.output_gpio_control", "A GPIO cannot be both a relay and an output.", "output-gpio-relay-overlap")
            }
        }
        document.hardware.buttonLedGpioBase?.let { if (it !in 0..4092) reject("hardware.button_led_gpio_base", "GPIO block base must be between 0 and 4092.", "gpio-block-base-range") }
        document.sensors.proximityGpio?.let {
            if (it !in 0..4095) reject("sensors.proximity_gpio", "GPIO must be between 0 and 4095.", "gpio-range")
        }
        if (document.sensors.proximityDeclared == false) {
            if (document.sensors.proximityTechnology != null) {
                reject("sensors.proximity_technology", "A proximity technology cannot be declared when sensors.proximity is false.")
            }
            if (document.sensors.proximityCalibration != null) {
                reject("sensors.proximity_calibration", "A proximity calibration cannot be declared when sensors.proximity is false.")
            }
            if (document.sensors.proximityGpio != null) {
                reject("sensors.proximity_gpio", "A proximity GPIO cannot be declared when sensors.proximity is false.")
            }
            if (document.sensors.vi530x) {
                reject("sensors.vi530x", "VI530x proximity cannot be enabled when sensors.proximity is false.")
            }
            if (document.sensors.exCtlHuman) {
                reject("sensors.ex_ctl_human", "/sys/ex_ctl/human presence cannot be enabled when sensors.proximity is false.")
            }
            if (document.input.proximityKeys != null) {
                reject("input.proximity_keys", "Proximity keys cannot be declared when sensors.proximity is false.")
            }
            if (LocalWake.PROXIMITY.yamlName in document.hardware.localWake.orEmpty()) {
                reject("hardware.local_wake", "Proximity wake cannot be declared when sensors.proximity is false.")
            }
        }
        document.sensors.proximityCalibration?.let { calibration ->
            val path = "sensors.proximity_calibration"
            if (!calibration.presenceSupported && (calibration.formatVersion != 2 || calibration.wave == null)) {
                reject("$path.presence_supported", "Wave-only calibration requires format 2 and a verified wave capability.")
            }
            if (calibration.formatVersion !in 1..2) reject("$path.format_version", "Expected calibration format 1 or 2.")
            if (calibration.formatVersion == 1 && calibration.wave != null) reject("$path.wave", "Separate wave calibration requires format 2.")
            if (calibration.revision < 1) reject("$path.revision", "Calibration revision must be positive.")
            if (calibration.mode !in setOf("binary", "ranged")) reject("$path.mode", "Expected binary or ranged.")
            boundedText(calibration.verification, "$path.verification", 500)
            if (!calibration.clearRaw.isFinite()) reject("$path.clear_raw", "Clear observation must be finite.")
            if (!calibration.nearRaw.isFinite()) reject("$path.near_raw", "Near observation must be finite.")
            if (calibration.clearRaw == calibration.nearRaw || !(calibration.nearRaw - calibration.clearRaw).isFinite()) {
                reject(path, "Clear and near observations must have a finite, nonzero separation.")
            }
            if (calibration.mode == "binary" && setOf(calibration.clearRaw, calibration.nearRaw) != setOf(0f, 1f)) {
                reject(path, "Binary observations must be zero and one, in either polarity.")
            }
            if (!calibration.clearExit.isFinite() || !calibration.nearEnter.isFinite() ||
                calibration.clearExit <= 0f || calibration.nearEnter >= 1f || calibration.clearExit >= calibration.nearEnter) {
                reject(path, "Thresholds must satisfy 0 < clear_exit < near_enter < 1.")
            }
            if (calibration.debounceMs !in 50..1000) reject("$path.debounce_ms", "Debounce must be 50-1000 ms.")
            if (calibration.clearArmMs !in 200..10000 || calibration.clearArmMs < calibration.debounceMs) {
                reject("$path.clear_arm_ms", "Clear arming must be 200-10000 ms and at least the debounce interval.")
            }
            if (calibration.minimumNearMs !in 50..2000 || calibration.minimumNearMs < calibration.debounceMs) {
                reject("$path.minimum_near_ms", "Minimum near duration must be 50-2000 ms and at least the debounce interval.")
            }
            if (calibration.maximumNearMs !in 200..10000 || calibration.maximumNearMs <= calibration.minimumNearMs) {
                reject("$path.maximum_near_ms", "Maximum near duration must be 200-10000 ms and exceed the minimum.")
            }
            if (calibration.cooldownMs !in 200..10000) reject("$path.cooldown_ms", "Cooldown must be 200-10000 ms.")
            calibration.wave?.let { wave ->
                val wavePath = "$path.wave"
                if ((wave.nearRaw > wave.clearRaw) != (calibration.nearRaw > calibration.clearRaw)) {
                    reject(wavePath, "Wave and presence observations must agree on the near direction.")
                }
                if (wave.pattern !in setOf("single", "double")) reject("$wavePath.pattern", "Expected single or double.")
                if (!wave.clearRaw.isFinite()) reject("$wavePath.clear_raw", "Clear observation must be finite.")
                if (!wave.nearRaw.isFinite()) reject("$wavePath.near_raw", "Near observation must be finite.")
                if (wave.clearRaw == wave.nearRaw || !(wave.nearRaw - wave.clearRaw).isFinite()) {
                    reject(wavePath, "Clear and near observations must have a finite, nonzero separation.")
                }
                if (calibration.mode == "binary" && setOf(wave.clearRaw, wave.nearRaw) != setOf(0f, 1f)) {
                    reject(wavePath, "Binary observations must be zero and one, in either polarity.")
                }
                if (!wave.clearExit.isFinite() || !wave.nearEnter.isFinite() ||
                    wave.clearExit <= 0f || wave.nearEnter >= 1f || wave.clearExit >= wave.nearEnter) {
                    reject(wavePath, "Thresholds must satisfy 0 < clear_exit < near_enter < 1.")
                }
                if (wave.debounceMs !in 50..1000) reject("$wavePath.debounce_ms", "Debounce must be 50-1000 ms.")
                if (wave.clearArmMs !in 200..10000 || wave.clearArmMs < wave.debounceMs) {
                    reject("$wavePath.clear_arm_ms", "Clear arming must be 200-10000 ms and at least the debounce interval.")
                }
                if (wave.minimumNearMs !in 50..2000 || wave.minimumNearMs < wave.debounceMs) {
                    reject("$wavePath.minimum_near_ms", "Minimum near duration must be 50-2000 ms and at least the debounce interval.")
                }
                if (wave.maximumNearMs !in 200..10000 || wave.maximumNearMs <= wave.minimumNearMs) {
                    reject("$wavePath.maximum_near_ms", "Maximum near duration must be 200-10000 ms and exceed the minimum.")
                }
                if (wave.cooldownMs !in 200..10000) reject("$wavePath.cooldown_ms", "Cooldown must be 200-10000 ms.")
                if (wave.maxInterWaveGapMs !in 300..10000) reject("$wavePath.max_inter_wave_gap_ms", "Inter-wave gap must be 300-10000 ms.")
            }
        }
        if (document.sensors.cht8305AndroidFallback && !document.sensors.cht8305) {
            reject("sensors.cht8305_android_fallback", "CHT8305 Android SensorManager fallback requires sensors.cht8305 to be true.")
        }
        if (document.sensors.roomTempOffsetC !in -30f..30f) reject("sensors.room_temp_offset_c", "Offset must be between -30 and 30 °C.", "room-temperature-offset-range")
        boundedText(document.sensors.proximityTechnology, "sensors.proximity_technology")
        boundedText(document.sensors.lightTechnology, "sensors.light_technology")
        if (document.identity.modelLabelStrategy !in setOf("display-name", "nspanel-product-version")) reject("identity.model_label_strategy", "Unknown core strategy.", "unknown-core-strategy")
        boundedText(document.identity.manufacturer, "identity.manufacturer")
        boundedText(document.identity.model, "identity.model")
        when (val density = document.provisioning.display.density) {
            is ProfileDensity.Fixed -> if (density.value !in 80..640) reject("provisioning.display.density", "Density must be between 80 and 640 dpi.", "density-range")
            is ProfileDensity.Strategy -> if (density.id != "nspanel-variant") reject("provisioning.display.density", "Unknown core strategy '${density.id}'.", "unknown-core-strategy-value", mapOf("value" to density.id))
            null -> Unit
        }
        document.provisioning.display.fontScale?.let {
            if (it !in 0.5f..1.5f) reject("provisioning.display.font_scale", "Font scale must be between 0.5 and 1.5.", "font-scale-range")
        }
        document.display.physicalPpi?.let { if (it !in 50..1000) reject("display.physical_ppi", "Physical PPI must be between 50 and 1000.", "physical-ppi-range") }
        val geometry = document.display.geometry
        if (geometry.isNotEmpty() && document.display.physicalPpi != null) {
            reject("display.physical_ppi", "Use display.geometry or the legacy display.physical_ppi, not both.", "display-geometry-invalid")
        }
        if (geometry.size > 8) reject("display.geometry", "At most 8 display geometry variants are allowed.", "display-geometry-invalid")
        val geometrySelectors = mutableSetOf<Pair<List<Int>, Set<String>>>()
        geometry.forEachIndexed { index, entry ->
            val path = "display.geometry[$index]"
            boundedText(entry.variant, "$path.variant", 40)
            boundedText(entry.evidenceNote, "$path.evidence_note", 200)
            if (entry.productVersionPrefixes.size > 8) reject("$path.product_version_prefixes", "At most 8 product version prefixes are allowed.", "display-geometry-invalid")
            entry.productVersionPrefixes.forEachIndexed { prefixIndex, prefix ->
                boundedText(prefix, "$path.product_version_prefixes[$prefixIndex]", 64)
            }
            if (entry.widthPx !in 16..16384 || entry.heightPx !in 16..16384) {
                reject(path, "Physical width_px and height_px must each be between 16 and 16384.", "display-geometry-invalid")
            }
            val diagonal = entry.activeDiagonalIn
            val widthMm = entry.activeWidthMm
            val heightMm = entry.activeHeightMm
            when {
                diagonal != null && (widthMm != null || heightMm != null) ->
                    reject(path, "State the active size as a diagonal or as width and height, not both.", "display-geometry-invalid")
                diagonal != null -> if (diagonal !in 1f..120f) reject("$path.active_diagonal_in", "Active diagonal must be between 1 and 120 inches.", "display-geometry-invalid")
                widthMm != null && heightMm != null -> if (widthMm !in 5f..3000f || heightMm !in 5f..3000f) {
                    reject(path, "Active width and height must each be between 5 and 3000 mm.", "display-geometry-invalid")
                }
                else -> reject(path, "An active diagonal, or both active width and height, is required.", "display-geometry-invalid")
            }
            DisplayGeometryResolver.derive(entry, entry.widthPx, entry.heightPx)?.let {
                if (it.ppi !in 50.0..1000.0) reject(path, "Physical PPI must be between 50 and 1000.", "physical-ppi-range")
            }
            entry.factoryBaseDpi?.let { if (it !in 80..640) reject("$path.factory_base_dpi", "Density must be between 80 and 640 dpi.", "density-range") }
            val selector = listOf(entry.widthPx, entry.heightPx).sorted() to entry.productVersionPrefixes.toSet()
            if (!geometrySelectors.add(selector)) reject(path, "Another variant already selects these pixels and product versions.", "display-geometry-invalid")
        }
        document.hardware.touchClickGain?.let {
            if (it !in 0.05f..1f) reject("hardware.touch_click_gain", "Touch-click gain must be between 0.05 and 1.0.", "touch-click-gain-range")
        }
        if (document.input.evdevButtons.size > 32) reject("input.evdev_buttons", "At most 32 evdev mappings are allowed.", "evdev-mapping-count-limit")
        val evdevCodes = mutableSetOf<Triple<String?, Boolean, Int>>()
        document.input.evdevButtons.forEachIndexed { index, button ->
            val path = "input.evdev_buttons[$index]"
            if (button.deviceName == null && !Regex("^/dev/input/event[0-9]{1,3}$").matches(button.node)) {
                reject("$path.node", "Only /dev/input/eventN device nodes are supported.", "evdev-device-node-invalid")
            }
            button.deviceName?.let {
                if (it.isBlank() || it.length > 128 || it.any(Char::isISOControl)) reject("$path.device_name", "Use a nonempty input device name of at most 128 characters.", "evdev-device-name-invalid")
                if (button.node.isNotEmpty() || button.grab || button.sw) reject(path, "Named Android key mappings cannot also select a node, grab, or switch.", "evdev-device-name-invalid")
            }
            if (button.code !in 1..767) reject("$path.code", "Linux input code must be between 1 and 767.", "linux-input-code-range")
            if (button.eventType.length > 64 || !eventTypePattern.matches(button.eventType)) reject("$path.event_type", "Use KEYCODE_ plus uppercase letters, digits, or underscores, at most 64 characters.", "keycode-format-invalid")
            if (!evdevCodes.add(Triple(button.deviceName, button.sw, button.code))) reject(path, "Duplicate device/type/code mapping.", "duplicate-evdev-mapping")
        }
        document.input.proximityKeys?.let { keys ->
            val path = "input.proximity_keys"
            if (keys.deviceName.isBlank() || keys.deviceName.length > 128 || keys.deviceName.any(Char::isISOControl)) reject(path, "Use a nonempty input device name of at most 128 characters.", "evdev-device-name-invalid")
            if (keys.nearCode !in 1..767 || keys.farCode !in 1..767 || keys.nearCode == keys.farCode) reject(path, "Use two distinct Linux input codes between 1 and 767.", "linux-input-code-range")
            if (document.input.evdevButtons.any { it.code in setOf(keys.nearCode, keys.farCode) }) reject(path, "Proximity key codes cannot also be buttons.", "duplicate-evdev-mapping")
        }
        document.cpu.governors?.forEach { (tier, governor) ->
            if (tier !in setOf("Performance", "Efficiency", "Auto")) reject("cpu.governors.$tier", "Unknown HA CPU tier.", "unknown-ha-cpu-tier")
            if (!Regex("^[a-z][a-z0-9_-]{0,31}$").matches(governor)) reject("cpu.governors.$tier", "Invalid Linux governor name.", "linux-governor-name-invalid")
        }
        document.provisioning.software.renderers.let { renderers ->
            val known = ProfileProvisioningSoftware.KNOWN_RENDERERS
            if (renderers.size > known.size) {
                reject("provisioning.software.renderers", "At most ${known.size} renderers are allowed.")
            }
            renderers.forEachIndexed { index, renderer ->
                val path = "provisioning.software.renderers[$index]"
                if (renderer !in known) {
                    reject(path, "Unknown renderer '$renderer'; expected one of ${known.joinToString()}.")
                } else if (renderers.indexOf(renderer) != index) {
                    reject(path, "Duplicate renderer '$renderer'.")
                }
            }
        }
        document.provisioning.software.webView?.let { webView ->
            if (webView.artifact == null && webView.abis.isEmpty() && webView.providers.isEmpty() && webView.maxMajor == null) {
                reject("provisioning.software.webview", "Declare at least one of artifact, abis, providers or max_major.")
            }
            if (webView.abis.size > ProfileWebViewProvisioning.KNOWN_ABIS.size) {
                reject("provisioning.software.webview.abis", "At most ${ProfileWebViewProvisioning.KNOWN_ABIS.size} WebView ABIs are allowed.")
            }
            webView.abis.forEachIndexed { index, abi ->
                val path = "provisioning.software.webview.abis[$index]"
                if (abi !in ProfileWebViewProvisioning.KNOWN_ABIS) {
                    reject(path, "Unknown Android ABI '$abi'; expected one of ${ProfileWebViewProvisioning.KNOWN_ABIS.sorted().joinToString()}.")
                } else if (webView.abis.indexOf(abi) != index) {
                    reject(path, "Duplicate WebView ABI '$abi'.")
                }
            }
            if (webView.providers.size > ProfileWebViewProvisioning.MAX_PROVIDERS) {
                reject("provisioning.software.webview.providers", "At most ${ProfileWebViewProvisioning.MAX_PROVIDERS} WebView provider packages are allowed.")
            }
            webView.providers.forEachIndexed { index, pkg ->
                val path = "provisioning.software.webview.providers[$index]"
                if (!packagePattern.matches(pkg)) {
                    reject(path, "Invalid Android package name.", "android-package-name-invalid")
                } else if (webView.providers.indexOf(pkg) != index) {
                    reject(path, "Duplicate WebView provider package '$pkg'.")
                }
            }
            webView.maxMajor?.let { maxMajor ->
                if (maxMajor !in 1..ProfileWebViewProvisioning.MAX_MAJOR_UPPER_BOUND) {
                    reject("provisioning.software.webview.max_major", "Maximum Chromium major must be between 1 and ${ProfileWebViewProvisioning.MAX_MAJOR_UPPER_BOUND}.")
                }
            }
            webView.artifact?.let { artifact ->
                val spec = ProfileArtifacts.webViews[artifact]
                if (spec == null) {
                    reject("provisioning.software.webview.artifact", "Unknown core-owned WebView artifact '$artifact'.", "unknown-webview-artifact", mapOf("value" to artifact))
                } else {
                    if (webView.abis.isNotEmpty() && !spec.abis.containsAll(webView.abis)) {
                        val missing = webView.abis.filterNot { it in spec.abis }.joinToString()
                        reject("provisioning.software.webview.artifact", "WebView artifact '$artifact' does not provide required ABI(s): $missing.")
                    }
                    if (webView.providers.isNotEmpty() && spec.packageName !in webView.providers) {
                        reject("provisioning.software.webview.artifact", "WebView artifact '$artifact' package '${spec.packageName}' is not allowed by provisioning.software.webview.providers.")
                    }
                    if (webView.maxMajor != null && (spec.major <= 0 || spec.major > webView.maxMajor)) {
                        reject("provisioning.software.webview.artifact", "WebView artifact '$artifact' Chromium major ${spec.major} exceeds provisioning.software.webview.max_major (${webView.maxMajor}).")
                    }
                }
            }
        }
        document.provisioning.software.companion?.maxVersion?.let { version ->
            if (version.length > 64 || !versionPattern.matches(version)) {
                reject("provisioning.software.companion.max_version", "Expected a bounded dotted release version.", "dotted-release-version-required")
            }
        }
        if (document.provisioning.packages.size > 128) {
            reject("provisioning.packages", "At most 128 package desired-state entries are allowed.", "package-count-limit")
        }
        val seenPackages = mutableSetOf<String>()
        document.provisioning.packages.forEachIndexed { index, candidate ->
            val path = "provisioning.packages[$index]"
            if (!packagePattern.matches(candidate.packageName)) reject("$path.package", "Invalid Android package name.", "android-package-name-invalid")
            if (!seenPackages.add(candidate.packageName)) reject("$path.package", "Duplicate package desired state.", "duplicate-package-desired-state")
            if (candidate.tags.size > 8 || candidate.tags.any { !Regex("^[a-z][a-z0-9-]{0,23}$").matches(it) }) reject("$path.tags", "Use at most 8 lowercase tags of at most 24 characters.", "package-tag-bounds")
            if (candidate.note.length > 500) reject("$path.note", "Note must not exceed 500 characters.", "package-note-length-limit")
        }
        if (document.provisioning.recipes.size > 32) reject("provisioning.recipes", "At most 32 recipes are allowed.", "recipe-count-limit")
        val seenRecipes = mutableSetOf<String>()
        document.provisioning.recipes.forEachIndexed { index, recipe ->
            val path = "provisioning.recipes[$index].id"
            if (!seenRecipes.add(recipe.id)) reject(path, "Duplicate recipe selection.", "duplicate-recipe-selection")
            if (recipe.id !in ProfileMetadata.recipes) reject(path, "Unknown core-owned recipe '${recipe.id}'.", "unknown-core-recipe", mapOf("value" to recipe.id))
        }
        expectedDrivers(document).forEach { driver ->
            if (driver !in document.requires.drivers) reject("requires.drivers", "Capability requires core driver '$driver'.", "capability-driver-required", mapOf("value" to driver))
        }
        document.requires.drivers.filterNot { it in expectedDrivers(document) }.forEach {
            warn("requires.drivers", "Driver '$it' is declared but no field currently uses it.", "unused-driver-declared", mapOf("value" to it))
        }
        return issues
    }

    fun risks(document: ProfileDocument, overridesBundled: Boolean): Set<ProfileRisk> = buildSet {
        val screenOffPrivileged = ScreenOff.ofYaml(document.hardware.screenOff)?.let {
            it == ScreenOff.SU_BLPOWER || it == ScreenOff.DAEMON_BLPOWER || it == ScreenOff.KEYEVENT
        } == true
        if (document.platform.appCanSu || screenOffPrivileged || document.requires.drivers.any { ProfileMetadata.drivers.find { d -> d.id == it }?.privileged == true }) add(ProfileRisk.ROOT_PATHS)
        if (document.hardware.relayBase != null || document.hardware.relayBaseFallbacks.isNotEmpty() || document.hardware.relayGpioControl.isNotEmpty() || document.hardware.outputGpioControl.isNotEmpty() || document.hardware.buttonLedGpioBase != null || document.sensors.proximityGpio != null) add(ProfileRisk.RELAY_OR_GPIO_WRITES)
        if (document.input.evdevButtons.any { it.deviceName == null }) add(ProfileRisk.EVDEV_READ)
        if (document.input.evdevButtons.any { it.grab }) add(ProfileRisk.EVDEV_GRAB)
        if (document.provisioning.packages.any { it.importance == ProfileProvisioningImportance.RECOMMENDED }) {
            add(ProfileRisk.PACKAGE_DISABLE_RECOMMENDATIONS)
        }
        if (document.provisioning.software.webView?.artifact != null) add(ProfileRisk.WEBVIEW_INSTALL)
        if (overridesBundled) add(ProfileRisk.OVERRIDES_BUNDLED)
    }

    private fun expectedDrivers(document: ProfileDocument): Set<String> = buildSet {
        when (document.platform.suForm) {
            "android" -> if (document.platform.appCanSu) add("access.android-su")
            "toolbox" -> if (document.platform.appCanSu) add("access.toolbox-su")
        }
        if (document.hardware.led.mechanism != "none") add("led.${document.hardware.led.mechanism}")
        add("screen.${document.hardware.screenOff}")
        if (document.hardware.ezspMode != null) add("radio.ezsp-daemon")
        if (document.hardware.zigbeeGatewayDir != null) add("radio.siliconlabs-host")
        if (document.hardware.relayBase != null || document.hardware.relayBaseFallbacks.isNotEmpty()) add("relay.sysfs")
        if (document.hardware.relayGpioControl.isNotEmpty() || document.hardware.outputGpioControl.isNotEmpty()) add("relay.gpio-control")
        if (document.hardware.buttonLedGpioBase != null) add("relay.gpio-button-led")
        if (document.hardware.hasButtonBacklight) add("input.button-backlight")
        if (document.sensors.proximityTechnology != null || document.sensors.lightTechnology != null || document.sensors.cht8305AndroidFallback) add("sensor.android")
        if (document.sensors.proximityGpio != null) add("sensor.gpio-proximity")
        if (document.sensors.cht8305) add("sensor.cht8305-daemon")
        if (document.sensors.vi530x) add("sensor.vi530x-daemon")
        if (document.input.evdevButtons.any { it.deviceName == null }) add("input.evdev")
        if (document.input.evdevButtons.any { it.deviceName != null } || document.input.proximityKeys != null) add("input.android-keys")
        if (document.provisioning.software.webView != null) add("update.webview")
    }

    private fun validateAllowedPath(
        value: String?,
        path: String,
        allowed: Set<String>,
        issues: MutableList<ProfileIssue>,
    ) {
        if (value == null) return
        if (value !in allowed) {
            issues += ProfileIssue(
                ProfileIssueSeverity.ERROR,
                path,
                "Unsupported privileged path; allowed values: ${allowed.sorted().joinToString()}.",
                ProfilePresentation(
                    "unsupported-privileged-path",
                    mapOf("allowed" to allowed.sorted().joinToString()),
                ),
            )
        }
    }

}

internal val BACKLIGHT_ROUTES = setOf("setting", "node")

/** The audio sources a profile's capture route may name: the `voice_audio_source` setting's own options. */
internal val MICROPHONE_CAPTURE_SOURCES = listOf("voice_recognition", "mic", "voice_communication")
