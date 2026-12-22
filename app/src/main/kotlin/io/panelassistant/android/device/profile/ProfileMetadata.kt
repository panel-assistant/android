package io.panelassistant.android.device.profile


/** Core-owned vocabulary available to untrusted profile files. */
object ProfileMetadata {
    const val SCHEMA = 2
    const val MAX_BYTES = 128 * 1024
    const val MAX_DEPTH = 20
    const val MAX_COLLECTION_SIZE = 512
    const val MAX_STRING_LENGTH = 16 * 1024
    const val MAX_IMPORTED_REVISIONS = 128
    const val MAX_IMPORTED_REVISIONS_PER_ID = 16
    const val MAX_IMPORTED_BYTES = 4 * 1024 * 1024L

    /**
     * The single canonical driver table. Each descriptor owns its vocabulary (id/kind/description),
     * its [ProfileDriverDescriptor.privileged] flag, and its root-helper demand. Every other
     * driver-keyed table is derived from this list rather than re-enumerating the ids, so a driver
     * cannot exist without a helper-authority demand and the two can never disagree.
     *
     * The helper demand is deliberately separate from `privileged`: a privileged driver may satisfy
     * its access through app `su`, a trusted-host operation, or the root helper, and only the last one
     * belongs in `access.helper`.
     */
    val drivers: List<ProfileDriverDescriptor> = listOf(
        ProfileDriverDescriptor("access.android-su", ProfileDriverKind.ACCESS, "Android su invocation and runtime fallback", true, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("access.toolbox-su", ProfileDriverKind.ACCESS, "Toolbox su invocation and runtime fallback", true, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("input.button-backlight", ProfileDriverKind.INPUT, "Helper-backed monochrome button backlight", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("input.evdev", ProfileDriverKind.INPUT, "Helper-backed Linux input event watcher", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("input.android-keys", ProfileDriverKind.INPUT, "Named Android accessibility key inputs", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("led.autodetect", ProfileDriverKind.LED, "Probe /dev/ledjni, then /dev/ws2812_pwm, then the helper", true, ProfileHelperAuthorityDemand.SANDBOX_FALLBACK),
        ProfileDriverDescriptor("led.rk3576-ioctl", ProfileDriverKind.LED, "Built-in /dev/ledjni ioctl with WS2812 strip and helper fallback", true, ProfileHelperAuthorityDemand.SANDBOX_FALLBACK),
        ProfileDriverDescriptor("led.rk3576-ioctl-daemon", ProfileDriverKind.LED, "Helper-backed /dev/ledjni ioctl protocol", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("led.sysfs-daemon", ProfileDriverKind.LED, "Helper-backed supported RGB sysfs protocol", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("led.ws2812-pwm", ProfileDriverKind.LED, "App-direct /dev/ws2812_pwm RGB strip, probed by autodetect and rk3576-ioctl", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("radio.ezsp-daemon", ProfileDriverKind.RADIO, "Helper-backed zero-flash ASHv2/EZSP Zigbee router on /dev/ttyS5", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("radio.siliconlabs-host", ProfileDriverKind.RADIO, "Sonoff Silicon Labs gateway directory", true, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("relay.gpio-control", ProfileDriverKind.RELAY, "Vendor /dev/gpio_control relay ioctl", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("relay.sysfs", ProfileDriverKind.RELAY, "Supported relay sysfs class", true, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("relay.gpio-button-led", ProfileDriverKind.RELAY, "Root-backed button LED GPIO block", true, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("screen.brightness-zero", ProfileDriverKind.SCREEN, "Application-level brightness-zero screen off", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("screen.daemon-blpower", ProfileDriverKind.SCREEN, "Helper-backed kernel bl_power screen off", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("screen.su-blpower", ProfileDriverKind.SCREEN, "su-backed kernel bl_power screen off", true, ProfileHelperAuthorityDemand.SANDBOX_FALLBACK),
        ProfileDriverDescriptor("screen.keyevent", ProfileDriverKind.SCREEN, "Android sleep/wake keyevent for panels with no backlight class", true, ProfileHelperAuthorityDemand.SANDBOX_FALLBACK),
        ProfileDriverDescriptor("screen.screen-timeout", ProfileDriverKind.SCREEN, "Android sleep through a short screen timeout (WRITE_SETTINGS); device-admin lock as fallback", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("screen.device-admin", ProfileDriverKind.SCREEN, "Android sleep through device-admin lockNow", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("screen.accessibility-lock", ProfileDriverKind.SCREEN, "Android sleep through AccessibilityService GLOBAL_ACTION_LOCK_SCREEN (API 28+); device-admin lock as fallback", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("screen.vendor-rpc", ProfileDriverKind.SCREEN, "Backlight off through the vendor's local RPC (platform.launcher.vendor_service); screen timeout as fallback", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("sensor.android", ProfileDriverKind.SENSOR, "Android SensorManager light/proximity inputs", false, ProfileHelperAuthorityDemand.NONE),
        ProfileDriverDescriptor("sensor.cht8305-daemon", ProfileDriverKind.SENSOR, "Authenticated helper allowlisted room-climate input", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("sensor.vi530x-daemon", ProfileDriverKind.SENSOR, "Authenticated helper time-of-flight range (started over ioctl, then polled)", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("sensor.gpio-proximity", ProfileDriverKind.SENSOR, "Root-backed binary proximity GPIO", true, ProfileHelperAuthorityDemand.REQUIRED),
        ProfileDriverDescriptor("update.webview", ProfileDriverKind.UPDATE, "Core-owned System WebView artifacts: ${ProfileArtifacts.webViews.keys.sorted().joinToString()}", true, ProfileHelperAuthorityDemand.NONE),
    )

    /**
     * Root-helper authority demand for each core driver, derived from the single [drivers] table so it
     * always covers exactly the known drivers and can never drift from their declared demand. See
     * [ProfileDriverDescriptor.helperDemand].
     */
    internal val helperAuthorityDemand: Map<String, ProfileHelperAuthorityDemand> =
        drivers.associate { it.id to it.helperDemand }

    /** Core-owned workflow identifiers selectable by schema 2. Profiles cannot define recipe behavior. */
    val recipes: Set<String> = setOf(
        "nspanel-pro.watchdog-e2big-repair",
        "tpa10.vendor-stack-minimize",
    )

    val schema: ProfileSchemaDescriptor = ProfileSchemaDescriptor(
        schema = SCHEMA,
        maxBytes = MAX_BYTES,
        fields = listOf(
            field("schema", "integer", true, "Profile schema version; schema 2 is the current preview."),
            field("id", "slug", true, "Stable lowercase letters/digits with interior dots or hyphens."),
            field("version", "version", true, "Semantic version of this profile's content."),
            field("display_name", "string", true, "Human-readable panel name."),
            field("soc_class", "string", true, "Human-readable SoC family."),
            field("setting_defaults", "object", false, "Defaults keyed by the settings reference's persistent setting keys. Values must use the setting's YAML scalar type and declared range; unknown, retired, read-only, transient and machine-owned keys are refused. Stored choices always win, including a choice equal to the app default. Profile changes affect only absent keys. Identity, migrations, owner-scoped state and live controllers retain their existing authority. An untouched vendor Zigbee gateway is never stopped by a default."),
        ) + ProfileLogging.describe("logging") + ProfileSoc.describe("soc") + ProfileProvenance.describe("metadata") +
            ProfileRequirements.describe("requires") + ProfileMatch.describe("match") + ProfilePlatform.describe("platform") + ProfileHardware.describe("hardware") + ProfileSensors.describe("sensors") + ProfileIdentity.describe("identity") + ProfileInput.describe("input") +
            ProfileCpu.describe("cpu") + ProfileDisplay.describe("display") + listOf(
            field("provisioning.software.webview.artifact", "enum", false, "Core-owned APK artifact and signer trust root.", ProfileArtifacts.webViews.keys.sorted()),
            field("provisioning.software.webview.abis", "string[]", false, "Android ABIs this panel's userspace requires a WebView APK to provide.", ProfileWebViewProvisioning.KNOWN_ABIS.sorted()),
            field("provisioning.software.webview.providers", "package-name[]", false, "WebView provider package names accepted by this firmware's config_webview_packages.xml."),
            field("provisioning.software.webview.max_major", "integer", false, "Maximum Chromium major version supported on this panel's OS/API level (for example 138 on Android 8.1 / API 27)."),
            field("provisioning.software.renderers", "string[]", false, "Engines that may draw the dashboard, most preferred first; Panel Assistant uses the first it can achieve. Omitted means the system WebView.", ProfileProvisioningSoftware.KNOWN_RENDERERS),
            field("provisioning.software.companion.max_version", "version", false, "Newest known-good Companion version."),
            field("provisioning.display.density", "integer|strategy", false, "Recommended fixed dpi or nspanel-variant strategy."),
            field("provisioning.display.font_scale", "number", false, "Recommended WebView text scale."),
            field("provisioning.packages[].package", "package-name", true, "Android package whose desired state is declared."),
            field("provisioning.packages[].desired_state", "enum", true, "Desired package state; never implicit consent.", listOf("disabled")),
            field("provisioning.packages[].importance", "enum", true, "Presentation priority only.", listOf("recommended", "optional")),
            field("provisioning.packages[].tags", "string[]", false, "Bounded classifier labels."),
            field("provisioning.packages[].note", "string", false, "Bounded explanatory note; never procedure text."),
            field("provisioning.recipes[].id", "enum", true, "Core-owned provisioning recipe id; no arguments or commands.", recipes.sorted()),
        ),
    )

    private fun field(
        path: String,
        type: String,
        required: Boolean,
        description: String,
        values: List<String> = emptyList(),
    ) = ProfileFieldDescriptor(path, type, required, values, description)
}

/**
 * Whether selecting a driver makes the root helper part of the core provisioning contract.
 *
 * [SANDBOX_FALLBACK] mirrors controllers that prefer an app-side privileged route and then fall back
 * to the helper.
 */
enum class ProfileHelperAuthorityDemand {
    NONE,
    SANDBOX_FALLBACK,
    REQUIRED,
}
