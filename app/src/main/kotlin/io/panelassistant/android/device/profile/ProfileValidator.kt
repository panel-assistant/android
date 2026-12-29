package io.panelassistant.android.device.profile

import io.panelassistant.android.hardware.GpioControlRelays
import io.panelassistant.android.config.SettingType
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.hardware.LedTransfer
import io.panelassistant.android.hardware.TransferCurve
import io.panelassistant.android.util.UpdateChecker

internal object ProfileValidator {
    /** Admit against the existing registry before converting YAML scalars to canonical config text. */
    internal fun settingDefault(key: String, value: Any?): Validation {
        if (SettingsRegistry.isRetired(key)) return Validation.Bad("$key: retired setting")
        val spec = SettingsRegistry.spec(key) ?: return Validation.Bad("$key: unknown setting")
        if (spec.readOnly || spec.transient) return Validation.Bad("$key: setting is not persistent and writable")
        if (key in SettingsRegistry.machineOwnedKeys) return Validation.Bad("$key: setting is machine-owned state")
        if (key in SettingsRegistry.ownerOnlyKeys) return Validation.Bad("$key: only the panel's owner sets this")
        if (SettingsRegistry.isProfileForbiddenCredential(spec)) {
            return Validation.Bad("$key: profiles cannot carry Home Assistant sign-in or credential settings")
        }
        if (key == "bluetooth_proxy") return Validation.Bad("$key: requires explicit opt-in")
        val typeMatches = when (spec.type) {
            SettingType.BOOL -> value is Boolean
            SettingType.INT, SettingType.LONG -> value is Int || value is Long || value is java.math.BigInteger
            SettingType.FLOAT -> value is Number
            SettingType.ENUM, SettingType.STRING -> value is String
            SettingType.PASSWORD -> false
        }
        if (!typeMatches) return Validation.Bad("$key: " + when (spec.type) {
            SettingType.BOOL -> "use true or false, without quotes."
            SettingType.INT, SettingType.LONG -> "use a whole number, without quotes or units."
            SettingType.FLOAT -> "use a plain number such as 0.5, without quotes or units."
            SettingType.ENUM, SettingType.STRING, SettingType.PASSWORD -> "use text, with quotes around a number, true or false."
        })
        val admitted = SettingValue.validate(spec, value.toString())
        if (admitted is Validation.Ok && spec.type == SettingType.INT && admitted.normalized.toIntOrNull() == null) {
            return Validation.Bad("$key: integer exceeds the stored Int range")
        }
        return admitted
    }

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
        ProfileDocument.validate(document, "", issues)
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
        val seenLinkUrls = mutableSetOf<String>()
        val seenLinkLabels = mutableSetOf<String>()
        document.metadata.source?.let {
            seenLinkUrls.add(it)
            seenLinkLabels.add("panel details")
        }
        document.metadata.links.forEachIndexed { index, link ->
            val path = "metadata.links[$index]"
            if (!seenLinkUrls.add(link.url)) reject("$path.url", "This address is already listed, as another link or as the source. Remove this link or change its address.", "duplicate-profile-link-url")
            if (!seenLinkLabels.add(link.label.lowercase())) reject("$path.label", "This label is already used by another link, or by the source page, which is always “Panel details”. Choose a different one.", "duplicate-profile-link-label")
        }
        document.soc?.let { soc ->
            val architectures = mutableSetOf<String>()
            var totalCores = 0
            soc.cpuCores.forEachIndexed { index, cluster ->
                val path = "soc.cpu_cores[$index]"
                totalCores += cluster.count.coerceAtLeast(0)
                if (!architectures.add(cluster.architecture.lowercase())) {
                    reject("$path.architecture", "CPU core architectures must be unique within the SoC description.", "duplicate-cpu-architecture")
                }
            }
            if (totalCores > 256) reject("soc.cpu_cores", "At most 256 total CPU cores are allowed.", "cpu-total-count-limit")
        }
        if (document.match.fallback && (!bundled || document.id != "generic")) reject("match.fallback", "Only the supplied generic profile can be the fallback. In a custom profile, set fallback to false and use match.any to say which hardware it is for.", "generic-fallback-only")
        if (!document.match.fallback && document.match.any.isEmpty()) reject("match.any", "At least one match group is required.", "match-group-required")
        document.requires.minCoreVersion?.let {
            if (isReleaseVersion(it) && (UpdateChecker.compareVersions(coreVersion, it) ?: -1) < 0) reject(
                "requires.min_core_version",
                "This profile needs Panel Assistant $it or newer, and this panel has $coreVersion. Update Panel Assistant on the panel, then try again.",
                "core-version-required",
                mapOf("required" to it, "current" to coreVersion),
            )
        }
        val knownDrivers = ProfileMetadata.drivers.mapTo(mutableSetOf()) { it.id }
        document.requires.drivers.forEach {
            if (it !in knownDrivers) reject("requires.drivers", "Unknown core driver '$it'.", "unknown-core-driver", mapOf("value" to it))
        }
        if (document.platform.suForm == SuForm.NONE.yamlName && document.platform.appCanSu) reject("platform.app_can_su", "Cannot be true when su_form is none.", "app-su-needs-su-form")
        if (document.hardware.screenOff == ScreenOff.VENDOR_RPC.yamlName && document.platform.launcher.vendorService == null) {
            reject("hardware.screen_off", "The vendor-rpc route needs platform.launcher.vendor_service to name the vendor's local port.")
        }
        document.hardware.backlight?.let { backlight ->
            val curve = runCatching { backlight.curve.toTransferCurve() }.onFailure {
                reject("hardware.backlight", "Invalid backlight transfer: ${it.message}.")
            }.getOrNull()
            if (backlight.route == null && curve != null && curve != TransferCurve.Identity) {
                reject("hardware.backlight.route", "A backlight curve must name its route: setting or node.")
            }
        }
        if (document.hardware.microphoneCapture != null && document.hardware.microphoneDeclared == false) {
            reject("hardware.microphone_capture", "A capture route needs a microphone; this profile declares microphone: false.")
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
        val ledMechanism = LedMechanism.ofYaml(led.mechanism)
        if (led.count != null && ledMechanism !in setOf(LedMechanism.AUTODETECT, LedMechanism.RK3576_IOCTL)) {
            reject("hardware.led.count", "WS2812 LED count requires the autodetect or rk3576-ioctl mechanism.")
        }
        if (ledMechanism == LedMechanism.SYSFS) {
            if (led.sysfs == null) {
                reject("hardware.led.sysfs", "The sysfs LED mechanism requires hardware.led.sysfs.")
            }
        } else if (led.sysfs != null && ledMechanism != LedMechanism.SYSFS_DAEMON) {
            reject("hardware.led.sysfs", "hardware.led.sysfs requires the sysfs or sysfs-daemon LED mechanism.")
        }
        if (led.sysfs != null && led.transfer == LedTransfer.RK3576_FOUR_BIT) {
            reject("hardware.led.transfer", "The rk3576-four-bit transfer applies only to rk3576 ioctl LEDs.")
        }
        led.sysfs?.let { sysfs ->
            val hasNode = sysfs.node != null
            val rgbPaths = listOfNotNull(sysfs.red, sysfs.green, sysfs.blue)
            when {
                hasNode && rgbPaths.isNotEmpty() ->
                    reject("hardware.led.sysfs", "Declare either node (monochrome) or red, green and blue (RGB), not both.")
                !hasNode && rgbPaths.size != 3 ->
                    reject("hardware.led.sysfs", "Declare either node (monochrome) or all three of red, green and blue (RGB).")
                rgbPaths.size == 3 && rgbPaths.toSet().size != 3 ->
                    reject("hardware.led.sysfs", "Red, green and blue LED paths must be distinct.")
            }
            val hasOn = sysfs.on != null
            val hasOff = sysfs.off != null
            if (hasOn != hasOff) {
                reject("hardware.led.sysfs", "Declare both on and off payloads together for an on/off LED.")
            } else if (hasOn && hasOff) {
                if (sysfs.on == sysfs.off) {
                    reject("hardware.led.sysfs", "LED on and off payloads must be different.")
                }
                if (sysfs.max != null) {
                    reject("hardware.led.sysfs.max", "max cannot be combined with on and off payloads.")
                }
                if (led.transfer != "identity" || led.gamma != null || led.points != null || led.floor != null) {
                    reject("hardware.led.transfer", "An on/off LED does not support brightness transfer curves.")
                }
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
        val screenOff = ScreenOff.ofYaml(document.hardware.screenOff)
        if (screenOff == ScreenOff.SU_BLPOWER && !document.platform.appCanSu) reject("hardware.screen_off", "su-blpower requires app_can_su: true.", "su-blpower-needs-app-su")
        if (screenOff == ScreenOff.DAEMON_BLPOWER && document.platform.appCanSu) reject("hardware.screen_off", "daemon-blpower cannot be used with app_can_su: true. Use su-blpower, or set app_can_su to false if apps on this panel cannot use su.", "daemon-blpower-sandbox-only")
        if (LedMechanism.ofYaml(document.hardware.led.mechanism) in setOf(LedMechanism.RK3576_IOCTL_DAEMON, LedMechanism.SYSFS_DAEMON) && document.platform.appCanSu) reject("hardware.led.mechanism", "This LED mechanism cannot be used with app_can_su: true. Choose another mechanism, or set app_can_su to false if apps on this panel cannot use su.", "daemon-led-sandbox-only")
        if (document.hardware.relayBaseFallbacks.size != document.hardware.relayBaseFallbacks.toSet().size || document.hardware.relayBase in document.hardware.relayBaseFallbacks) {
            reject("hardware.relay_base_fallbacks", "Relay class paths must be unique.", "relay-paths-unique")
        }
        if (document.hardware.relayBase == null && document.hardware.relayGpioControl.isEmpty()) {
            if (document.hardware.relayCount != null) reject("hardware.relay_count", "A relay count needs hardware.relay_base or hardware.relay_gpio_control.", "relay-count-needs-base")
            if (document.hardware.relayPolarity != null) reject("hardware.relay_polarity", "Relay polarity needs hardware.relay_base or hardware.relay_gpio_control.", "relay-polarity-needs-base")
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
            if (calibration.formatVersion == 1 && calibration.wave != null) reject("$path.wave", "Separate wave calibration requires format 2.")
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
            if (calibration.clearArmMs !in 200..10000 || calibration.clearArmMs < calibration.debounceMs) {
                reject("$path.clear_arm_ms", "Clear arming must be 200-10000 ms and at least the debounce interval.")
            }
            if (calibration.minimumNearMs !in 50..2000 || calibration.minimumNearMs < calibration.debounceMs) {
                reject("$path.minimum_near_ms", "Minimum near duration must be 50-2000 ms and at least the debounce interval.")
            }
            if (calibration.maximumNearMs !in 200..10000 || calibration.maximumNearMs <= calibration.minimumNearMs) {
                reject("$path.maximum_near_ms", "Maximum near duration must be 200-10000 ms and exceed the minimum.")
            }
            calibration.wave?.let { wave ->
                val wavePath = "$path.wave"
                if ((wave.nearRaw > wave.clearRaw) != (calibration.nearRaw > calibration.clearRaw)) {
                    reject(wavePath, "Wave and presence observations must agree on the near direction.")
                }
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
                if (wave.clearArmMs !in 200..10000 || wave.clearArmMs < wave.debounceMs) {
                    reject("$wavePath.clear_arm_ms", "Clear arming must be 200-10000 ms and at least the debounce interval.")
                }
                if (wave.minimumNearMs !in 50..2000 || wave.minimumNearMs < wave.debounceMs) {
                    reject("$wavePath.minimum_near_ms", "Minimum near duration must be 50-2000 ms and at least the debounce interval.")
                }
                if (wave.maximumNearMs !in 200..10000 || wave.maximumNearMs <= wave.minimumNearMs) {
                    reject("$wavePath.maximum_near_ms", "Maximum near duration must be 200-10000 ms and exceed the minimum.")
                }
            }
        }
        if (document.sensors.cht8305AndroidFallback && !document.sensors.cht8305) {
            reject("sensors.cht8305_android_fallback", "CHT8305 Android SensorManager fallback requires sensors.cht8305 to be true.")
        }
        val geometry = document.display.geometry
        if (geometry.isNotEmpty() && document.display.physicalPpi != null) {
            reject("display.physical_ppi", "Use display.geometry or the legacy display.physical_ppi, not both.", "display-geometry-invalid")
        }
        val geometrySelectors = mutableSetOf<Pair<List<Int>, Set<String>>>()
        geometry.forEachIndexed { index, entry ->
            val path = "display.geometry[$index]"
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
                if (it.ppi !in 50.0..1000.0) reject(path, "The active size and pixel count do not fit together: they give a density outside 50 to 1000 PPI. Check both.", "physical-ppi-range")
            }
            val selector = listOf(entry.widthPx, entry.heightPx).sorted() to entry.productVersionPrefixes.toSet()
            if (!geometrySelectors.add(selector)) reject(path, "Another variant already selects these pixels and product versions.", "display-geometry-invalid")
        }
        val evdevCodes = mutableSetOf<Triple<String?, Boolean, Int>>()
        document.input.evdevButtons.forEachIndexed { index, button ->
            val path = "input.evdev_buttons[$index]"
            if (button.deviceName == null && !Regex("^/dev/input/event[0-9]{1,3}$").matches(button.node)) {
                reject("$path.node", "Set node to an input device such as /dev/input/event3, or use device_name instead.", "evdev-device-node-invalid")
            }
            button.deviceName?.let {
                if (button.node.isNotEmpty() || button.grab || button.sw) reject(path, "Named Android key mappings cannot also select a node, grab, or switch.", "evdev-device-name-invalid")
            }
            if (!evdevCodes.add(Triple(button.deviceName, button.sw, button.code))) reject(path, "An earlier button already uses this code with the same sw value. Remove one of them, or change its code.", "duplicate-evdev-mapping")
        }
        document.input.proximityKeys?.let { keys ->
            val path = "input.proximity_keys"
            if (!isInputDeviceName(keys.deviceName)) reject(path, "Use a nonempty input device name of at most 128 characters.", "evdev-device-name-invalid")
            if (keys.nearCode !in 1..767 || keys.farCode !in 1..767 || keys.nearCode == keys.farCode) reject(path, "Use two distinct Linux input codes between 1 and 767.", "linux-input-code-range")
            if (document.input.evdevButtons.any { it.code in setOf(keys.nearCode, keys.farCode) }) reject(path, "A button already uses the near or far code. Use different codes for the proximity keys, or remove that button.", "duplicate-evdev-mapping")
        }
        val relayInputKeys = mutableSetOf<Pair<String, Int>>()
        if (document.input.relayInputs.isNotEmpty() && document.hardware.relayBase == null && document.hardware.relayGpioControl.isEmpty()) {
            reject("input.relay_inputs", "Local relay inputs require hardware.relay_base or hardware.relay_gpio_control.", "relay-input-needs-relays")
        }
        document.input.relayInputs.forEachIndexed { index, mapping ->
            val path = "input.relay_inputs[$index]"
            val declaredCount = document.hardware.relayCount
            if (declaredCount != null && mapping.relay > declaredCount) {
                reject("$path.relay", "Relay ${mapping.relay} exceeds hardware.relay_count ($declaredCount).", "relay-input-exceeds-count")
            }
            if (!relayInputKeys.add(mapping.deviceName to mapping.code)) {
                reject(path, "An earlier relay input already binds this device and code.", "duplicate-evdev-mapping")
            }
            if (document.input.evdevButtons.any { it.deviceName == mapping.deviceName && it.code == mapping.code }) {
                reject(path, "A button already uses this device and code.", "duplicate-evdev-mapping")
            }
            document.input.proximityKeys?.let { keys ->
                if (keys.deviceName == mapping.deviceName && mapping.code in setOf(keys.nearCode, keys.farCode)) {
                    reject(path, "Proximity keys already use this device and code.", "duplicate-evdev-mapping")
                }
            }
        }
        document.provisioning.software.webView?.let { webView ->
            if (webView.artifact == null && webView.abis.isEmpty() && webView.providers.isEmpty() && webView.maxMajor == null && webView.launchOptions == null) {
                reject("provisioning.software.webview", "Declare at least one of artifact, abis, providers, max_major or launch_options.")
            }
            webView.launchOptions?.let { launchOptions ->
                if (launchOptions.isEmpty) {
                    reject(
                        "provisioning.software.webview.launch_options",
                        "Declare at least one WebView launch option, or omit launch_options.",
                    )
                }
            }
            ProfileArtifacts.webViews[webView.artifact]?.let { spec ->
                if (!spec.abis.containsAll(webView.abis)) {
                    val missing = webView.abis.filterNot { it in spec.abis }.joinToString()
                    reject("provisioning.software.webview.artifact", "WebView artifact '${webView.artifact}' does not provide required ABI(s): $missing.")
                }
                if (webView.providers.isNotEmpty() && spec.packageName !in webView.providers) {
                    reject("provisioning.software.webview.artifact", "WebView artifact '${webView.artifact}' package '${spec.packageName}' is not allowed by provisioning.software.webview.providers.")
                }
                if (webView.maxMajor != null && (spec.major <= 0 || spec.major > webView.maxMajor)) {
                    reject("provisioning.software.webview.artifact", "WebView artifact '${webView.artifact}' Chromium major ${spec.major} exceeds provisioning.software.webview.max_major (${webView.maxMajor}).")
                }
            }
        }
        val seenPackages = mutableSetOf<String>()
        document.provisioning.packages.forEachIndexed { index, candidate ->
            val path = "provisioning.packages[$index]"
            if (!seenPackages.add(candidate.packageName)) reject("$path.package", "This package is already listed above. Keep only one entry for it.", "duplicate-package-desired-state")
        }
        val seenRecipes = mutableSetOf<String>()
        document.provisioning.recipes.forEachIndexed { index, recipe ->
            val path = "provisioning.recipes[$index].id"
            if (!seenRecipes.add(recipe.id)) reject(path, "This recipe is already listed above. Keep only one entry for it.", "duplicate-recipe-selection")
        }
        expectedDrivers(document).forEach { driver ->
            if (driver !in document.requires.drivers) reject("requires.drivers", "A setting in this profile needs the driver '$driver'. Add it to the requires.drivers list, or correct that setting.", "capability-driver-required", mapOf("value" to driver))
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
        if (document.input.evdevButtons.any { it.deviceName != null } || document.input.proximityKeys != null || document.input.relayInputs.isNotEmpty()) add("input.android-keys")
        if (document.provisioning.software.webView != null) add("update.webview")
    }
}
