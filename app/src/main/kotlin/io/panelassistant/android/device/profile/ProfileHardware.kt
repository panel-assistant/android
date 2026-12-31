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
import io.panelassistant.android.hardware.LedSysfsPath
import io.panelassistant.android.hardware.LedTransfer
import io.panelassistant.android.hardware.TransferCurve
import io.panelassistant.android.hardware.Ws2812LedController
import io.panelassistant.android.platform.EzspSerialMode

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
    /**
     * GPIO numbers of low-voltage digital outputs switched through the same `/dev/gpio_control` ioctl
     * (`hardware.output_gpio_control`), output 1 first: the ZX-SMT156 IO-1/IO-2 terminals. They are not relays
     * and not inputs. Empty when the board has none.
     */
    val outputGpioControl: List<Int> = emptyList(),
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
    /**
     * Whether the panel lights its own hardware camera light whenever an app opens the camera
     * (`hardware.camera_own_light`). Honoured only from a shipped profile that matches this panel's
     * facts; otherwise the app draws its red on-screen light.
     */
    val cameraOwnLight: Boolean = false,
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
            value("output_gpio_control", INTEGERS, ProfileHardware::outputGpioControl, { copy(outputGpioControl = it) },
                "GPIOs of low-voltage digital outputs on the vendor /dev/gpio_control ioctl, output 1 first.", omitDefault = true)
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
            value("camera_own_light", BOOLEAN, ProfileHardware::cameraOwnLight, { copy(cameraOwnLight = it) },
                "Panel lights its own camera light whenever an app opens the camera; honoured only from a shipped profile that matches the panel.",
                omitDefault = true)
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
            rule = CaptureDownmix.entries.map { it.wireValue }.let { modes -> oneOf(modes, reads = CaptureDownmix.Companion::ofWire) { "Unknown downmix '$it'; expected one of ${modes.joinToString()}." } })
        value("preferred_device", TEXT, MicrophoneCaptureDeclaration::preferredDevice, { copy(preferredDevice = it) },
            "Input device the recorder prefers once built; auto keeps Android's routing.",
            rule = oneOf(PreferredMicDevice.entries.map { it.wireValue }, reads = PreferredMicDevice.Companion::ofWire) { "Unknown preferred device '$it'; expected auto, builtin or usb." })
        value("warmup_reads", INTEGER, MicrophoneCaptureDeclaration::warmupReads, { copy(warmupReads = it) },
            "Reads discarded after every open, 0 through 200; defaults to 16.",
            rule = within(0..CaptureRoute.MAX_WARMUP_READS, "Warm-up reads must be 0 through ${CaptureRoute.MAX_WARMUP_READS}."))
        value("platform_aec", TEXT, MicrophoneCaptureDeclaration::platformAec, { copy(platformAec = it) },
            "Platform echo canceller: auto attaches it when available, kept only when it reads back enabled.",
            rule = oneOf(PlatformAecMode.entries.map { it.wireValue }, reads = PlatformAecMode.Companion::ofWire) { "Unknown platform_aec '$it'; expected auto, on or off." })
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
            required = required, rule = names)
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

/** `hardware.led`: the LED [mechanism], optional [sysfs] node layout, and transfer curve. [transfer] also
 *  accepts the ioctl-only `rk3576-four-bit` stub, which takes no [gamma], [points] or [floor]. [count]
 *  applies to WS2812 strip frames only. */
data class ProfileLed(
    val mechanism: String,
    val transfer: String = "identity",
    val gamma: Double? = null,
    val points: List<Pair<Int, Int>>? = null,
    val floor: Int? = null,
    val count: Int? = null,
    val sysfs: ProfileLedSysfs? = null,
) {
    val curve: ProfileLightCurve get() = ProfileLightCurve(transfer, gamma, points, floor)

    internal companion object : LightCurveObject<ProfileLed>(ProfileLed("")) {
        init {
            value("mechanism", TEXT, ProfileLed::mechanism, { copy(mechanism = it) }, "Built-in LED route.", required = true,
                rule = oneOf(LedMechanism.entries.map { it.yamlName }, "unknown-led-mechanism") { "Unknown LED mechanism '$it'." })
            value("count", INTEGER, ProfileLed::count, { copy(count = it) },
                "WS2812 strip length, 1 through ${Ws2812LedController.MAX_LED_COUNT}; defaults to ${Ws2812LedController.DEFAULT_LED_COUNT}. Only used if autodetect or rk3576-ioctl selects the strip.",
                rule = within(1..Ws2812LedController.MAX_LED_COUNT, "WS2812 LED count must be 1 through ${Ws2812LedController.MAX_LED_COUNT}."))
            optional("sysfs", ProfileLedSysfs, ProfileLed::sysfs, { copy(sysfs = it) },
                "LED-class sysfs node paths and value format for hardware.led.mechanism: sysfs.")
            curve(ProfileLed::curve, { copy(transfer = it.transfer, gamma = it.gamma, points = it.points, floor = it.floor) },
                "Core-owned LED transfer function; defaults to identity.", lowest = "channel value", required = false,
                names = oneOf(LedTransfer.NAMES, "unknown-core-transfer") { "Unknown core transfer '$it'." })
        }
    }
}

/**
 * `hardware.led.sysfs`: profile-described LED-class sysfs nodes and value format.
 *
 * Either RGB ([red], [green], [blue] — three distinct paths under `/sys/class/leds/<device>/<attribute>`)
 * or monochrome ([node]). Format is either numeric (`0..max`, default 255, with brightness) or on/off
 * ([on] and [off] tokens, without brightness).
 */
data class ProfileLedSysfs(
    val node: String? = null,
    val red: String? = null,
    val green: String? = null,
    val blue: String? = null,
    val max: Int? = null,
    val on: String? = null,
    val off: String? = null,
) {
    val effectiveMax: Int get() = max ?: DEFAULT_MAX

    internal companion object : ProfileObject<ProfileLedSysfs>(ProfileLedSysfs()) {
        const val DEFAULT_MAX = 255
        const val MIN_MAX = 1
        const val MAX_MAX = 65535
        val TOKEN_PATTERN = Regex("^[!-~]{1,16}$")

        private val LED_PATH_RULE = FieldRule<String>(
            limits = ProfileFieldLimits(pattern = LedSysfsPath.SCHEMA_PATTERN),
        ) { value ->
            LedSysfsPath.validate(value).second?.let { refusal -> reject(refusal.message) }
        }

        private val TOKEN_RULE = matching(
            TOKEN_PATTERN,
            "LED payload token must be 1 to 16 printable ASCII characters without spaces.",
        )

        init {
            value("node", TEXT, ProfileLedSysfs::node, { copy(node = it) },
                "Monochrome LED sysfs attribute path under /sys/class/leds/<device>/<attribute>.",
                type = "path", rule = LED_PATH_RULE)
            value("red", TEXT, ProfileLedSysfs::red, { copy(red = it) },
                "Red channel sysfs attribute path under /sys/class/leds/<device>/<attribute>.",
                type = "path", rule = LED_PATH_RULE)
            value("green", TEXT, ProfileLedSysfs::green, { copy(green = it) },
                "Green channel sysfs attribute path under /sys/class/leds/<device>/<attribute>.",
                type = "path", rule = LED_PATH_RULE)
            value("blue", TEXT, ProfileLedSysfs::blue, { copy(blue = it) },
                "Blue channel sysfs attribute path under /sys/class/leds/<device>/<attribute>.",
                type = "path", rule = LED_PATH_RULE)
            value("max", INTEGER, ProfileLedSysfs::max, { copy(max = it) },
                "Maximum numeric hardware value written to each LED node, $MIN_MAX through $MAX_MAX; defaults to $DEFAULT_MAX. Omit when using on/off tokens.",
                rule = within(MIN_MAX..MAX_MAX, "LED max value must be between $MIN_MAX and $MAX_MAX."))
            value("on", TEXT, ProfileLedSysfs::on, { copy(on = it) },
                "Payload written to turn a channel on in on/off mode (no brightness); 1 to 16 printable ASCII characters without spaces.",
                rule = TOKEN_RULE)
            value("off", TEXT, ProfileLedSysfs::off, { copy(off = it) },
                "Payload written to turn a channel off in on/off mode (no brightness); 1 to 16 printable ASCII characters without spaces.",
                rule = TOKEN_RULE)
        }
    }
}
