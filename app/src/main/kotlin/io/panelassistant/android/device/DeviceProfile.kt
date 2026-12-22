package io.panelassistant.android.device

import io.panelassistant.android.audio.MicrophoneCaptureDeclaration
import io.panelassistant.android.device.profile.ProfileArtifacts
import io.panelassistant.android.device.profile.ProfileDocument
import io.panelassistant.android.device.profile.ProfileHardware
import io.panelassistant.android.device.profile.ProfileIdentity
import io.panelassistant.android.device.profile.ProfileInput
import io.panelassistant.android.device.profile.ProfileLed
import io.panelassistant.android.device.profile.ProfileLink
import io.panelassistant.android.device.profile.ProfilePlatform
import io.panelassistant.android.device.profile.ProfileProximityCalibration
import io.panelassistant.android.device.profile.ProfileProximityKeys
import io.panelassistant.android.device.profile.ProfileRelayInput
import io.panelassistant.android.device.profile.ProfileSensors
import io.panelassistant.android.device.profile.ProfileSoc
import io.panelassistant.android.device.profile.ProfiledDisplayGeometry
import io.panelassistant.android.platform.EzspSerialMode

/**
 * Runtime view of one validated declarative device profile. Everything device/platform-specific that
 * the generic functional modules need — su form, LED mechanism, screen-off path, and the sysfs/vendor
 * locations of optional hardware — is loaded from the active YAML revision and exposed through this
 * interface.
 *
 * Design rule (see https://panel-assistant.io/go/docs?page=architecture/device-profiles): a profile declares **candidates + quirks**;
 * the functional modules still **runtime-probe to confirm** whenever the platform exposes a probe
 * (profile says *where to look*, the probe says *whether it's actually there*). The bundled generic
 * YAML deliberately keeps unknown hardware conservative: standard Android sensors and generic
 * LED/CPU routes can be probed, while relays, evdev buttons and vendor protocols stay absent until
 * their paths are known.
 */
interface DeviceProfile {
    /** Stable id, e.g. "nspanel-pro" / "tpa10" / "generic". */
    val id: String

    /** Immutable SHA-256 identity of the loaded profile content (or the reserved emergency contract).
     *  Local sensor calibration is scoped to this value so a different YAML revision cannot inherit
     *  incompatible physical readings. */
    val revision: String

    /** Human label for the info page / diagnostics. */
    val displayName: String

    /** SoC class, e.g. "PX30 / rk3326". */
    val socClass: String

    /**
     * The profile's own blocks, as [ProfileDocument] declares them; unknown hardware holds their defaults.
     * A field that needs no conversion is read from here, so adding one changes nothing in this interface.
     */
    val platform: ProfilePlatform get() = ProfilePlatform(SuForm.NONE.yamlName, appCanSu = false)
    val hardware: ProfileHardware get() = ProfileHardware(ProfileLed(LedMechanism.NONE.yamlName), ScreenOff.BRIGHTNESS_ZERO.yamlName)
    val sensors: ProfileSensors get() = ProfileSensors()
    val identity: ProfileIdentity get() = ProfileIdentity()
    val input: ProfileInput get() = ProfileInput()

    /** Validated canonical setting defaults, used only while a registry key has no stored value. */
    val settingDefaults: Map<String, String> get() = emptyMap()

    /** Core-owned log-noise rules evidenced for this profile; unknown hardware filters nothing. */
    val knownLogNoise: Set<String> get() = emptySet()

    /** Optional profile-evidenced SoC model, CPU topology and introduction year. */
    val soc: ProfileSoc? get() = null

    /** Validated display-only profile references; never runtime-fetched or used for provisioning. */
    val profileLinks: List<ProfileLink> get() = emptyList()

    /** Which `su` invocation form works on this platform (or [SuForm.NONE] if the app can't reach su). */
    val suForm: SuForm

    /** Whether a normal app process can exec `su` (false on sandbox-walled panels like the TPA10, which
     *  need the root helper daemon for privileged writes). */
    val appCanSu: Boolean get() = platform.appCanSu

    /** Desired provisioning state normalized from the active profile document. */
    val provisioning: ProvisioningIntent get() = ProvisioningIntent.EMPTY

    /** Whether full profile behavior relies on `helper/hapaneld-helper`. Every sandbox-walled panel needs
     *  it for privileged controls, but app-su panels can need it too: WF1589T's evdev power button is the
     *  important counterexample. This is a diagnostic requirement, not a routing gate; live controllers
     *  still fall through between safe routes when the preferred transport is unavailable. */
    val usesDaemon: Boolean get() =
        !appCanSu ||
            ledMechanism == LedMechanism.SYSFS_DAEMON ||
            ledMechanism == LedMechanism.RK3576_IOCTL_DAEMON ||
            screenOff == ScreenOff.DAEMON_BLPOWER ||
            hasButtonBacklight ||
            ezspMode != null ||
            proximityGpio != null ||
            evdevButtons.any { it.deviceName == null }

    /** Curated, annotated packages for THIS panel's "Recommended" list in the Vendor-packages card — each a
     *  [TameCandidate] carrying its tags (e.g. "vendor"/"chipset"/"test"/"overlay") and a one-line note from
     *  the profile author explaining what it is and why it's flagged, so a non-engineer gets real context.
     *  *Suggestions only*, never auto-acted. Packages absent from this firmware are dropped silently, so list
     *  the union across firmware versions — no per-release sets needed. Default empty. */
    val tameVendorCandidates: List<TameCandidate> get() = provisioning.packages.map {
        TameCandidate(
            pkg = it.packageName,
            tags = it.tags,
            note = it.note,
            defaultTame = it.importance == ProvisioningImportance.RECOMMENDED,
        )
    }

    /** Whether the firmware provides a working Recents/Overview screen. Single-purpose panel images often
     *  ship none (verified 2026-06-10: KEYCODE_APP_SWITCH is a no-op on the Tuya TPA10), so the navbar's
     *  Recents button is omitted where false rather than presenting a dead control. Default true. */
    val hasRecents: Boolean get() = platform.hasRecents

    /** Whether this profile's hardware declarations were read from a catalog profile document, rather
     *  than being the conservative defaults of a last-resort runtime contract. It separates "this panel
     *  declares no Recents" from "nothing declared anything", which for most capabilities is a
     *  distinction without a difference — both withhold a feature — but not for one that must add a
     *  control where hardware is absent. See `navbarModeDefault`. Default false. */
    val declarationsFromCatalog: Boolean get() = false

    /** Usable Android navigation declared by the profile. Null leaves presence to the vendor/Android
     * probe; an explicit false overrides generic resources that incorrectly advertise a suppressed bar.
     * Shared by native-mode admission and the default soft-navbar decision. */
    val hasNativeNavbar: Boolean? get() = platform.hasNativeNavbar

    /** `input.has_physical_buttons`: false declares no physical keys, so no button event is offered; null is unknown. */
    val hasPhysicalButtons: Boolean? get() = input.hasPhysicalButtons

    /** What the profile says about the panel's keys, for the button event. */
    fun buttonKeys(): PanelButtonKeys = when {
        evdevButtons.isNotEmpty() -> PanelButtonKeys.PROFILED
        hasPhysicalButtons == false -> PanelButtonKeys.NONE
        else -> PanelButtonKeys.UNKNOWN
    }

    /** Vendor apps that register HOME but are not app drawers, from `platform.launcher.vendor_home_packages`;
     *  the navbar Launcher button skips them. Default empty. */
    val vendorHomePackages: Set<String> get() = emptySet()

    /** A vendor activity whose creation starts a local service (`platform.launcher.vendor_service`);
     *  null when the profile declares none. */
    val vendorService: VendorService? get() = null

    /** How the RGB LED is driven, if any. */
    val ledMechanism: LedMechanism

    /** A distinct monochrome button-backlight node driven by the helper's `BTN` command. Do not infer
     *  this from a daemon-backed RGB controller: SMT1019 uses that controller for `/dev/ledjni` but has
     *  no `/sys/class/leds/button-backlight` node. */
    val hasButtonBacklight: Boolean get() = hardware.hasButtonBacklight

    /**
      * The board's camera declaration: `true` forces the capability on, `false` suppresses it even where
      * Android enumerates a camera, and null defers to runtime enumeration. Null is the default because
      * a camera Android can enumerate should not need a hand-written profile before it can be used.
      */
    val cameraDeclared: Boolean? get() = hardware.cameraDeclared

    /** Screen pixels from the top of the active area up to the lens centre; null when unmeasured. */
    val cameraLensOffsetPx: Int? get() = hardware.cameraLensOffsetPx

    /** The board's microphone declaration, independent of [cameraDeclared]: `true` records capture proven
     *  on this hardware, `false` records a microphone shown not to work (or none fitted), and null leaves
     *  the answer to what Android reports, checked by the panel's own capture before voice arms. See
     *  [io.panelassistant.android.audio.MicrophonePresence]. */
    val microphoneDeclared: Boolean? get() = hardware.microphoneDeclared

    /** The profile's `hardware.microphone_capture` block; null opens the default capture route. */
    val microphoneCapture: MicrophoneCaptureDeclaration? get() = hardware.microphoneCapture

    /** Board carries a loudspeaker, offered to Home Assistant as a media player. Default true: present
     *  hardware is offered, so only a profile declaring `speaker: false` hides the player. */
    val hasSpeaker: Boolean get() = hardware.hasSpeaker

    /** Board battery declaration (`hardware.battery`): `true` trusts Android battery telemetry without
     *  plausibility filtering, `false` suppresses battery entities even if the kernel reports a stub
     *  driver, and null falls back to the runtime plausibility check. */
    val batteryDeclared: Boolean? get() = hardware.batteryDeclared

    /** SoundPool gain for the physical-speaker click. This is deliberately profile-owned because the
     *  same media-stream level produces very different acoustic output across panel speaker/enclosure
     *  combinations. It scales only ha-paneld's click sample and never changes Android stream volume. */
    val touchClickGain: Float get() = hardware.touchClickGain ?: 0.2f

    /** Per-channel LED transfer function (requested 0..255 → hardware value), correcting the panel's
     *  non-linear LED response. Defaults to passthrough. The rk3576 four-bit transfer is specific to
     *  the ledjni route. See [io.panelassistant.android.hardware.LedTransfer]. */
    val ledTransfer: io.panelassistant.android.hardware.LedTransfer
        get() = io.panelassistant.android.hardware.LedTransfer.Identity

    /** Frame length to send when the selected backend is a WS2812 strip. Null uses the backend default. */
    val ledCount: Int? get() = hardware.led.count

    /** Profile-described `/sys/class/leds/` nodes and format; null when using a built-in LED backend. */
    val ledSysfs: io.panelassistant.android.device.profile.ProfileLedSysfs? get() = hardware.led.sysfs

    /** Transfer curve from Home Assistant's 0..255 brightness to the backlight, with its inverse for the
     *  effective read-back; [backlightRoute] says where it is applied. Default = the historic linear scaling. */
    val backlightTransfer: io.panelassistant.android.hardware.TransferCurve
        get() = io.panelassistant.android.hardware.TransferCurve.Identity

    /** Where [backlightTransfer] is applied, and so who drives the node: [BacklightRoute.SETTING] says the
     *  firmware does, which matters with the identity curve too. */
    val backlightRoute: BacklightRoute get() = BacklightRoute.NODE

    /** Key-backlight transfer curve (the helper's `BTN` level). Default = passthrough. */
    val buttonBacklightTransfer: io.panelassistant.android.hardware.TransferCurve
        get() = io.panelassistant.android.hardware.TransferCurve.Identity

    /** Hardware minimum visible backlight level on the 0..255 scale (`hardware.min_brightness`), or null
     *  to keep [io.panelassistant.android.control.BrightnessController.MIN_VISIBLE]. */
    val minBrightness: Int? get() = hardware.minBrightness

    /** Preferred true-screen-off path (runtime tiering still falls back as needed). */
    val screenOff: ScreenOff

    /** How a fully dark panel can be woken locally, as the profile declares it (`hardware.local_wake`).
     *  Null is undeclared (unknown); empty means only Home Assistant wakes it. */
    val localWake: Set<LocalWake>? get() = null

    /** Sonoff Zigbee gateway dir, or null if the panel has no legacy Sonoff gateway directory. */
    val zigbeeGatewayDir: String? get() = hardware.zigbeeGatewayDir

    /** Allowlisted serial mode for the helper-backed zero-flash EZSP Zigbee router on `/dev/ttyS5`, or null. */
    val ezspMode: EzspSerialMode? get() = null

    /**
     * True when this profile has a Zigbee router the app drives: the vendor gateway in [zigbeeGatewayDir].
     * [ezspMode] alone is not one; the app never starts the helper's native EZSP router.
     */
    val hasZigbeeRadio: Boolean get() = zigbeeGatewayDir != null

    /** Base of the relay sysfs class for on-board relays, or null if none. */
    val relayBase: String? get() = hardware.relayBase

    /** Additional relay-class sysfs bases to probe when [relayBase] isn't present. The S9E renamed
     *  `/sys/class/st_relay` → `/sys/class/strelay` between firmware 1.0.2 and 1.1.0, so both must be
     *  tried — the controller uses the first whose dir actually holds `relayN` nodes. Default empty. */
    val relayBaseFallbacks: List<String> get() = hardware.relayBaseFallbacks

    /** Relays the board physically carries, or null to take the count from discovery. The controller
     *  never offers a `relayN` node above it, because a relay class can hold nodes with no relay behind
     *  them (the NSPanel Pro 120P shows four). */
    val relayCount: Int? get() = hardware.relayCount

    /** Logic level for on-board relays: [RelayPolarity.NORMAL] (`1` = on, `0` = off) or [RelayPolarity.INVERTED] (`0` = on, `1` = off). */
    val relayPolarity: RelayPolarity get() = RelayPolarity.NORMAL

    /** GPIOs of relays switched through `/dev/gpio_control`, relay 1 first; empty when none. */
    val relayGpioControl: List<Int> get() = hardware.relayGpioControl

    /** GPIOs of digital outputs switched through `/dev/gpio_control`, output 1 first; empty when none. */
    val outputGpioControl: List<Int> get() = hardware.outputGpioControl

    /** First GPIO number of the button-LED block (e.g. 147 on the S9E), or null if none. */
    val buttonLedGpioBase: Int? get() = hardware.buttonLedGpioBase

    /** Board proximity declaration (`sensors.proximity`): `false` suppresses proximity even when the
     *  platform enumerates a stub HAL sensor; null defers to runtime probing. */
    val proximityDeclared: Boolean? get() = sensors.proximityDeclared

    /** Declared proximity-sensor technology (e.g. "Time-of-Flight", "Infrared", "Radar"), or null if
     *  unknown. Android's Sensor API has no technology field and the HAL reports generic AOSP names
     *  (verified: "Proximity sensor" / vendor "The Android Open Source Project"), so this can't be probed
     *  — declare per profile where known. Optionally append a known chipset, e.g. "Infrared (STK3338)". */
    val proximityTech: String? get() = sensors.proximityTechnology

    /** Versioned observed baseline; absent or incompatible baselines require explicit calibration. */
    val proximityCalibration: ProfileProximityCalibration? get() = sensors.proximityCalibration

    /** GPIO number of a raw binary proximity line streamed by the root helper for panels whose Android
     *  `SensorManager` proximity is absent or registers but never delivers events. Scale and polarity require an explicit calibration or a corroborated profile baseline. Null selects the `SensorManager` source. */
    val proximityGpio: Int? get() = sensors.proximityGpio
    val proximityKeys: ProfileProximityKeys? get() = input.proximityKeys

    /** Name-matched Android input keys bound to toggle on-board relays locally when HA is unreachable. */
    val relayInputs: List<ProfileRelayInput> get() = input.relayInputs

    /** Declared ambient-light-sensor technology (e.g. "Ambient light (ALS)"), or null if unknown. */
    val lightTech: String? get() = sensors.lightTechnology

    /** True on panels using an exact supported CHT8305-compatible room-climate input layout. The app
     *  cannot read `/dev/input`, so the reading comes through the helper. Gates the opt-in Room sensors and offset. */
    val hasCht8305: Boolean get() = sensors.cht8305

    /** True when the profile's CHT8305 sensor is also exposed directly through Android `SensorManager`
     *  (`TYPE_AMBIENT_TEMPERATURE` / `TYPE_RELATIVE_HUMIDITY`), allowing `room_temp` / `room_humidity`
     *  to fall back to SensorManager when `hapaneld-helper` is absent without creating duplicate entities. */
    val hasCht8305AndroidFallback: Boolean get() = sensors.cht8305AndroidFallback

    /** Board carries a VI530x time-of-flight sensor reachable through the helper daemon. */
    val hasVi530x: Boolean get() = sensors.vi530x
    val hasExCtlHuman: Boolean get() = sensors.exCtlHuman

    /** Baseline calibration offset (°C) added to the CHT8305 room-temperature reading to correct for panel
     *  self-heating. The maintainer sets a characterised value per profile once measured; the user can add a
     *  further trim via the `room_temp_offset` config key (the two are additive). 0 = no baseline correction. */
    val roomTempOffsetC: Float get() = sensors.roomTempOffsetC

    /** Default HA device-card manufacturer for this panel (e.g. "Sonoff"), or null to infer from
     *  Android's `Build.MANUFACTURER`. The user's Configure-form value always overrides. */
    val manufacturer: String? get() = identity.manufacturer

    /** Default HA device-card model/product name (e.g. "NSPanel Pro"), or null to infer from
     *  Android's `Build.MODEL`. Published with a " (ha-paneld)" suffix so the device is distinguishable from a
     *  co-installed integration managing the same hardware; the user's form value overrides verbatim. */
    val model: String? get() = identity.model

    /** Model text for the local info page. Most profiles use [displayName]; a profile may decode its
     *  vendor product-version string when that string carries a real variant/firmware identity. */
    fun panelModelLabel(productVersion: String): String = displayName

    /** Hardware buttons the Android input pipeline doesn't usefully deliver to the app, instrumented
     *  via the root helper daemon's evdev WATCH/grab instead. Empty when none. See [EvdevButton]. */
    val evdevButtons: List<EvdevButton>

    /** Maps the HA-facing CPU tiers ("Performance"/"Efficiency"/"Auto") to this SoC's kernel governors.
     *  Mainly to pin "Auto" to the right dynamic governor (schedutil on rk3566/rk3576, interactive on
     *  PX30). Null, or any unmapped/unavailable tier, falls back to runtime resolution in CpuController. */
    val cpuGovernors: Map<String, String>?

    /** Optional per-panel "HA-optimised" display density (dpi) + text (font) scale, offered as a
     *  one-click preset in the display-sizing control. The genuinely-right values are a per-install
     *  preference (room, dashboard design), so these are starting suggestions to be calibrated — null =
     *  offer only factory-base reset + custom. Density is the layout scale; font scale is the WebView text. */
    val recommendedDensity: Int? get() = provisioning.density
    val recommendedFontScale: Float? get() = provisioning.fontScale

    /** Profile evidence for the panel whose physical display mode is [physicalWidthPx]×[physicalHeightPx]:
     *  physical size, and the variant's declared factory-base logical DPI. Never derived from Android's
     *  `wm density` "Physical density" field, which is a base logical DPI. Null when the profile has none. */
    fun displayGeometry(physicalWidthPx: Int, physicalHeightPx: Int): ProfiledDisplayGeometry? = null

    /** Known-good provider for an owner-started Panel Assistant install or Repair. A profile pin is a
     *  recommendation, not permission: actual ABI, Android version, provider signer and Play ownership
     *  still decide whether an ordinary replacement is possible. null leaves the provider alone. */
    val recommendedWebView: WebViewSpec? get() = provisioning.webViewArtifactId?.let(ProfileArtifacts.webViews::get)

    /** Profile-declared WebView ABI, provider whitelist, and Chromium major ceiling. */
    val webViewPolicy: WebViewPolicy get() = provisioning.webViewPolicy

    /** The newest HA Companion version known-good on this platform, or null = no cap. The Companion
     *  auto-updater refuses to install a release NEWER than this. 2026.6.5-minimal crash-loops on
     *  PX30/Android 8.1 (missing `CarUxRestrictionsManager` class), so the NSPanel Pro pins to 2026.5.4.
     *  Compared with `UpdateChecker.isNewer` (dotted numeric). */
    val companionMaxVersion: String? get() = provisioning.companionMaxVersion

}

/** Provisioning policy normalized from the profile schema for runtime consumers. */
data class ProvisioningIntent(
    val webViewArtifactId: String? = null,
    val webViewPolicy: WebViewPolicy = WebViewPolicy.EMPTY,
    val companionMaxVersion: String? = null,
    val density: Int? = null,
    val fontScale: Float? = null,
    val packages: List<PackageIntent> = emptyList(),
    val recipeIds: Set<String> = emptySet(),
) {
    companion object {
        val EMPTY = ProvisioningIntent()
    }
}

/**
 * Profile-declared WebView compatibility constraints (`provisioning.software.webview`).
 * Empty [abis] or [providers] leaves that dimension unconstrained by the profile (runtime device
 * observation and compiled pins still apply). When [abis] is non-empty, a candidate APK must ship
 * native libraries for every ABI the panel's userspace requires.
 */
data class WebViewPolicy(
    val abis: Set<String> = emptySet(),
    val providers: Set<String> = emptySet(),
    val maxMajor: Int? = null,
    val launchOptions: io.panelassistant.android.device.profile.ProfileWebViewLaunchOptions? = null,
) {
    /** The four `config_webview_packages.xml` regimes across the supported panel fleet. */
    enum class ProviderRegime {
        /** Firmware omits a declared allowlist; runtime observation and pins decide. */
        UNSPECIFIED,
        /** Signature-pinned vendor provider only (e.g. `com.facebook.portal.webview`). */
        LOCKED_VENDOR,
        /** Google Play WebView only (`com.google.android.webview`); AOSP `com.android.webview` is ignored. */
        GOOGLE_ONLY,
        /** AOSP/LineageOS `com.android.webview` only. */
        AOSP_ONLY,
        /** Multiple providers allowed (e.g. `com.android.webview` and `com.google.android.webview`). */
        MULTI_PROVIDER,
    }

    val providerRegime: ProviderRegime
        get() = when {
            providers.isEmpty() -> ProviderRegime.UNSPECIFIED
            providers.size > 1 -> ProviderRegime.MULTI_PROVIDER
            providers.single() == io.panelassistant.android.util.InstallPins.WEBVIEW_PACKAGE -> ProviderRegime.AOSP_ONLY
            providers.single() == GOOGLE_WEBVIEW_PACKAGE -> ProviderRegime.GOOGLE_ONLY
            else -> ProviderRegime.LOCKED_VENDOR
        }

    fun admitsPackage(packageName: String): Boolean = providers.isEmpty() || packageName in providers
    fun admitsAbis(apkAbis: Set<String>): Boolean = abis.isEmpty() || apkAbis.containsAll(abis)
    fun admitsMajor(major: Int): Boolean = maxMajor == null || (major in 1..maxMajor)

    companion object {
        const val GOOGLE_WEBVIEW_PACKAGE = "com.google.android.webview"
        val EMPTY = WebViewPolicy()
    }
}

data class PackageIntent(
    val packageName: String,
    val desiredState: PackageDesiredState,
    val importance: ProvisioningImportance,
    val tags: List<String> = emptyList(),
    val note: String = "",
)

enum class PackageDesiredState { DISABLED }

enum class ProvisioningImportance { RECOMMENDED, OPTIONAL }

/** `su` invocation form: toolbox `su -c '<cmd>'` (Sonoff PX30) vs Android `su 0 sh -c '<cmd>'` (Tuya
 *  userdebug); NONE = su is not reachable from the app sandbox (use the helper daemon instead). */
enum class SuForm(val yamlName: String) {
    NONE("none"),
    ANDROID("android"),
    TOOLBOX("toolbox"),
    ;

    companion object {
        /** The one list of accepted `platform.su_form` names; null for anything else. */
        fun ofYaml(name: String): SuForm? = entries.firstOrNull { it.yamlName == name }
    }
}

/**
 * A known-good System WebView build for a panel (see [DeviceProfile.recommendedWebView]). The package
 * is always `com.android.webview` for this installation class; other framework providers are left alone.
 * [version] is the full Chromium version the build provides (e.g. "138.0.7204.63"); all four numeric
 * components and the package version code prohibit downgrades on owner-started requests.
 * [certSha256] is the build's signing cert (LineageOS / Cromite / …), and [apkSha256] pins the
 * exact mirrored artifact; both are verified before install.
 */
data class WebViewSpec(
    val url: String,
    val version: String,
    val certSha256: String,
    val apkSha256: String,
    val versionCode: Long,
    val size: Long,
    val abis: Set<String>,
    val minSdk: Int,
    val maxSdk: Int? = null,
    val installClass: String = "same_package_same_signer",
    val packageName: String = io.panelassistant.android.util.InstallPins.WEBVIEW_PACKAGE,
) {
    /** Chromium major of [version] (e.g. 138), or 0 if unparseable. */
    val major: Int get() = version.substringBefore('.').toIntOrNull() ?: 0
}

/** RGB-LED control mechanism. RK3576_IOCTL and AUTODETECT try app-direct `/dev/ledjni`,
 *  app-direct `/dev/ws2812_pwm`, then the helper. AUTODETECT is used by the generic YAML profile.
 *  RK3576_IOCTL_DAEMON = the *same* ioctl but routed through the root helper daemon, for panels where
 *  the app is SELinux-denied the ioctl (e.g. SMT1019 — the node is `system:system`, generic `device`
 *  label); SYSFS_DAEMON = root-only sysfs LED via the daemon (e.g. TPA10); NONE = no LED, skip probing.
 *  The daemon auto-detects sysfs-vs-ledjni itself, so both daemon mechanisms use the same client. */
enum class LedMechanism(val yamlName: String) {
    NONE("none"),
    AUTODETECT("autodetect"),
    RK3576_IOCTL("rk3576-ioctl"),
    RK3576_IOCTL_DAEMON("rk3576-ioctl-daemon"),
    SYSFS("sysfs"),
    SYSFS_DAEMON("sysfs-daemon"),
    ;

    companion object {
        /** The one list of accepted `hardware.led.mechanism` names; null for anything else. */
        fun ofYaml(name: String): LedMechanism? = entries.firstOrNull { it.yamlName == name }
    }
}

/**
 * True-screen-off path.
 *
 * The two `*_BLPOWER` routes blank the backlight through `/sys/class/backlight/<dev>/bl_power` while
 * Android stays interactive, so no keyguard is raised and a touch still reaches a window. [KEYEVENT]
 * is for panels that expose no backlight class at all: it injects `KEYCODE_SLEEP`, which puts Android
 * itself noninteractive. [SCREEN_TIMEOUT], [DEVICE_ADMIN] and [ACCESSIBILITY_LOCK] reach the same
 * noninteractive state without any privilege: the first lets Android's own screen timeout expire (needs
 * `WRITE_SETTINGS`), the second asks the keyguard to lock (`DevicePolicyManager.lockNow`, needs an
 * active device admin), and the third calls `AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN` (API 28+,
 * needs the connected accessibility service).
 * [VENDOR_RPC] asks the vendor's own system app to blank the backlight over its local RPC (Shelly's
 * Stargate, at `platform.launcher.vendor_service.port`); Android stays interactive, as on the bl_power routes.
 * These are different states with different consequences, spelled out on
 * [io.panelassistant.android.control.ScreenController].
 */
enum class ScreenOff(val yamlName: String) {
    BRIGHTNESS_ZERO("brightness-zero"),
    SU_BLPOWER("su-blpower"),
    DAEMON_BLPOWER("daemon-blpower"),
    KEYEVENT("keyevent"),
    SCREEN_TIMEOUT("screen-timeout"),
    DEVICE_ADMIN("device-admin"),
    ACCESSIBILITY_LOCK("accessibility-lock"),
    VENDOR_RPC("vendor-rpc"),
    ;

    /** True for the routes that put Android itself noninteractive rather than blanking a backlight. */
    val sleepsAndroid: Boolean get() =
        this == KEYEVENT || this == SCREEN_TIMEOUT || this == DEVICE_ADMIN || this == ACCESSIBILITY_LOCK

    /** True for routes whose screen-off chain can call `DevicePolicyManager.lockNow()`. */
    val usesDeviceAdmin: Boolean get() =
        this == SCREEN_TIMEOUT || this == DEVICE_ADMIN || this == ACCESSIBILITY_LOCK || this == VENDOR_RPC

    companion object {
        /** The one list of accepted `hardware.screen_off` names; null for anything else. */
        fun ofYaml(name: String): ScreenOff? = entries.firstOrNull { it.yamlName == name }
    }
}

/**
 * A vendor activity whose creation starts a local service on [port] (`platform.launcher.vendor_service`).
 * [className] is fully qualified; a profile's `pkg/.Class` form is expanded against [packageName].
 */
data class VendorService(val packageName: String, val className: String, val port: Int) {
    companion object {
        /** Parse a validated `pkg/.Class` or `pkg/fully.qualified.Class` component; null if malformed. */
        fun of(component: String, port: Int): VendorService? {
            val pkg = component.substringBefore('/', "")
            val cls = component.substringAfter('/', "")
            if (pkg.isEmpty() || cls.isEmpty() || port !in 1..65535) return null
            return VendorService(pkg, if (cls.startsWith(".")) pkg + cls else cls, port)
        }
    }
}

/**
 * A local way to wake a panel whose display is fully off (`hardware.local_wake`).
 *
 * [TOUCH]: any touch wakes it, because the touchscreen is a platform wake source. [PROXIMITY]: the app
 * wakes it on a wave once proximity has been calibrated on the panel. [BUTTON]: a hardware button wakes it.
 * Home Assistant can always wake it, so it is never listed.
 */
enum class LocalWake(val yamlName: String) {
    TOUCH("touch"),
    PROXIMITY("proximity"),
    BUTTON("button"),
    ;

    companion object {
        /** The one list of accepted `hardware.local_wake` values; null for anything else. */
        fun ofYaml(name: String): LocalWake? = entries.firstOrNull { it.yamlName == name }
    }
}

/**
 * A hardware button instrumented through the root helper daemon's evdev reader (for keys Android
 * doesn't deliver to the app — e.g. a `KEY_MICMUTE` adc-key, or the power key).
 *
 * @param node    the evdev node, e.g. "/dev/input/event1"
 * @param code    the Linux input code it emits (e.g. KEY_POWER 116, or with [sw] the switch code,
 *                e.g. SW_MUTE_DEVICE 14 on the TPA10 orange button)
 * @param grab    EVIOCGRAB the node exclusively, suppressing the default Android action (e.g. the
 *                power key's screen-lock) so the press becomes an HA event only — gated by automation.
 * @param eventType  the HA `event_type` published on press; must be in the event entity's declared list.
 * @param sw      false = an EV_KEY momentary key (emit on press/DOWN); true = an EV_SW latching switch
 *                (e.g. SW_MUTE_DEVICE) — emit on every toggle, since each physical press flips it.
 */
data class EvdevButton(
    val node: String,
    val code: Int,
    val grab: Boolean,
    val eventType: String,
    val sw: Boolean = false,
    /** Also emit on the up edge as `<eventType>_RELEASED`. Off by default (press-only). */
    val release: Boolean = false,
    val deviceName: String? = null,
)

/**
 * A profile-curated package the user might want to tame, with author metadata so the Vendor-packages UI
 * can explain *what it is* and *why it's listed* — important on small-production panels where, say, the
 * SoC vendor's factory-test apps are routinely left installed and look alarming without context.
 *
 * @param pkg   the Android package name (e.g. "com.eWeLinkControlPanel").
 * @param tags  short classifier labels shown as chips — e.g. "vendor" (the panel maker's app),
 *              "chipset" (the SoC vendor's app), "test"/"demo" (factory/diagnostic), "overlay" (draws
 *              over the screen), "boot" (auto-starts). Free-form; the UI just renders them.
 * @param note  a one-line rationale from the profile author, shown under the row so the user understands
 *              why it's flagged and whether they want it gone. Empty = no note.
 * @param defaultTame  compatibility projection for a profile recommendation. It badges the candidate and
 *              includes it in the explicit "Tame all recommended" UI action; it is not installation consent
 *              and does not modify a panel on its own.
 */
data class TameCandidate(
    val pkg: String,
    val tags: List<String> = emptyList(),
    val note: String = "",
    val defaultTame: Boolean = false,
)

/**
 * Where a backlight transfer curve is applied. [SETTING]: into Android's brightness setting, for firmware
 * that pushes that setting to the node itself (it would overwrite a curved node write within seconds);
 * ha-paneld then keeps an owned record of the Home Assistant level it set so the read-back is exact, and
 * leaves a changed level to that push instead of writing the node too (see BacklightScale.firmwareDrivesNode).
 * With the identity curve only the second part applies. [NODE]: into the node, with the setting left on the
 * Home Assistant scale, for panels where ha-paneld is the node's only writer; the default.
 */
enum class BacklightRoute { SETTING, NODE }

/** The panel's physical keys as its profile declares them: mapped evdev keys, none at all, or unknown. */
enum class PanelButtonKeys { PROFILED, NONE, UNKNOWN }

/** Logic level for on-board relays: [NORMAL] (`1` = on, `0` = off) or [INVERTED] (`0` = on, `1` = off). */
enum class RelayPolarity(val yamlName: String) {
    NORMAL("normal"),
    INVERTED("inverted"),
    ;

    /** Translate a raw hardware high/low level (`1` = true, `0` = false) into logical on/off state. */
    fun toLogical(wireHigh: Boolean): Boolean = if (this == INVERTED) !wireHigh else wireHigh

    /** Translate a logical on/off state into the raw hardware high/low level (`1` = true, `0` = false). */
    fun toWire(on: Boolean): Boolean = if (this == INVERTED) !on else on

    /** Sysfs ASCII value written to the relay node for logical state [on]. */
    fun toSysfsValue(on: Boolean): String = if (toWire(on)) "1" else "0"

    companion object {
        /** The one list of accepted `hardware.relay_polarity` names; null for anything else. */
        fun ofYaml(name: String): RelayPolarity? = entries.firstOrNull { it.yamlName == name }
    }
}
