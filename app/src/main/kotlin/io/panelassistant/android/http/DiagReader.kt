package io.panelassistant.android.http

import io.panelassistant.android.appVersion
import android.content.Context
import android.os.Build
import android.provider.Settings
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.control.Su
import io.panelassistant.android.control.TameController
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.ZigbeeHealthSnapshot
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.i18n.CatalogueText
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.probe.readPassiveDeviceFacts
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileFact
import io.panelassistant.android.device.profile.of
import io.panelassistant.android.hardware.LedBackend
import io.panelassistant.android.input.ButtonCaptureHealth
import io.panelassistant.android.input.EvdevButtonClient
import io.panelassistant.android.metrics.PanelMetrics
import io.panelassistant.android.metrics.ProcessResources
import io.panelassistant.android.platform.AndroidVendorSoftwareStore
import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.platform.VendorSoftwareState
import io.panelassistant.android.storage.EmmcWearSnapshot
import io.panelassistant.android.storage.StorageHealthSnapshot
import io.panelassistant.android.util.CompanionInstaller
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.BoundedLaunchGate
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.SystemProps
import io.panelassistant.android.util.UpdateChecker
import io.panelassistant.android.util.runBoundedLaunch
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Self-diagnostics for the info page. Two outputs from the same probes:
 *  - [capabilities] — a per-capability status (ok / degraded / none) with an actionable note, so the
 *    UI can tell the user what works on THEIR hardware/firmware and how to fix a shortfall.
 *  - [dump] — a copy-paste text report (build, SELinux, su, sysfs/dev nodes, packages, capabilities)
 *    for pasting into a bug report, so a maintainer can diagnose a panel they don't own.
 *
 * Everything here is read as the app uid — world-readable /proc + /sys, `appops`/Settings checks,
 * and a graceful `su` probe. No assumption of root.
 */
object DiagReader {

    private const val EXEC_TIMEOUT_MS = 3_000L
    private const val EXEC_MAX_BYTES = 64L * 1024L
    private const val ROOT_PROBE_TIMEOUT_MS = 5_000L
    private const val DUMP_TIMEOUT_MS = 15_000L
    private val execLaunchGate = BoundedLaunchGate()

    /**
     * One diagnostics row. [id] names `dashboard.capability.<id>`; [status] is "ok" | "degraded" | "none".
     * Text comes only from the catalogue: the dashboard renders it in the page language, `/status` and
     * the report in English.
     */
    internal data class Cap(val id: String, val status: String, val text: CatalogueText) {
        fun name(strings: AppStrings): String = strings.get("dashboard.capability.$id")
        fun note(strings: AppStrings): String = text.render(strings)
    }

    private fun note(id: String, vararg values: Pair<String, Any>) = CatalogueText("dashboard.capability.note.$id", *values)

    /** Cached display facts supplied by the management projection; diagnostics never re-probe them. */
    data class DisplaySizingEvidence(
        val androidBaseLogicalDpi: Int?,
        val currentLogicalDpi: Int?,
        val fontScale: Float,
    )

    internal fun capabilities(
        ctx: Context,
        profile: DeviceProfile,
        privilege: PrivilegedRouteObservation,
        ledBackend: LedBackend,
    ): List<Cap> {
        val su = privilege.directSuReady
        val daemon = privilege.helperRootReady
        val pkg = ctx.packageName
        val canWrite = Settings.System.canWrite(ctx)
        val a11y = a11yEnabled(ctx)
        val showButtons = showHardwareButtonsCapability(profile)
        val buttonHealth = if (showButtons) {
            ButtonCaptureHealth.evaluate(a11y, profile.evdevButtons.count { it.deviceName == null }, EvdevButtonClient.snapshot(), pkg)
        } else {
            null
        }
        val rootish = privilege.rootControlReady
        // Surface the helper whenever this profile needs it for privileged control or profile-specific
        // hardware such as daemon-only LEDs and evdev buttons, even if the app can also execute su.
        val usesDaemon = profile.usesDaemon
        return listOfNotNull(
            rootSuCapability(su, daemon),
            if (usesDaemon) helperDaemonCapability(profile, daemon) else null,
            verifiedOperationsCapability(rootish),
            screenBrightnessCapability(canWrite, su, daemon, pkg),
            run {
                val android = if (profile.screenOff.sleepsAndroid) {
                    io.panelassistant.android.platform.AndroidScreenPower(ctx)
                } else null
                screenOnOffCapability(
                    profile.screenOff, su, daemon,
                    canWriteSettings = canWrite,
                    deviceAdminActive = android?.isDeviceAdminActive() == true,
                    deviceSecure = android?.isDeviceSecure() == true,
                    stayOnDefeatsTimeout = android != null &&
                        android.stayOnWhilePluggedInMask() > 0 && !android.canWriteSecureSettings(),
                    localWake = profile.localWake,
                    accessibilityLockReady = android != null &&
                        io.panelassistant.android.input.PanelAccessibilityService.canLockScreen(),
                )
            },
            if (showRgbLedCapability(profile)) rgbLedCapability(ledBackend) else null,
            buttonHealth?.let(::hardwareButtonsCapability),
            systemActionsCapability(rootish),
        )
    }

    internal fun helperDaemonCapability(profile: DeviceProfile, daemon: Boolean): Cap =
        Cap("helper_daemon", if (daemon) "ok" else "none", daemonRequirement(profile, running = daemon))

    internal fun verifiedOperationsCapability(rootish: Boolean): Cap =
        Cap("verified_operations", if (rootish) "ok" else "none",
            note(if (rootish) "root_or_helper" else "needs_privileged_access"))

    internal fun rgbLedCapability(backend: LedBackend): Cap =
        Cap("rgb_led", if (backend.ready) "ok" else "none",
            when (backend) {
                LedBackend.LEDJNI -> note("rockchip_led_direct")
                LedBackend.WS2812, LedBackend.SYSFS, LedBackend.HELPER_LEGACY -> note("available")
                LedBackend.HELPER_LEDJNI -> note("rockchip_led_helper")
                LedBackend.HELPER_SYSFS -> note("sysfs_led_helper")
                LedBackend.ABSENT, LedBackend.UNAVAILABLE -> note("led_unreachable")
            })

    internal fun hardwareButtonsCapability(health: ButtonCaptureHealth.Result): Cap =
        Cap("hardware_buttons", health.status, health.note)

    internal fun systemActionsCapability(rootish: Boolean): Cap =
        Cap("system_actions", if (rootish) "ok" else "none", note(if (rootish) "available" else "needs_su_or_helper"))

    /**
     * Exact profiles use [LedMechanism.NONE] as an authoritative declaration that no supported RGB LED
     * exists. AUTODETECT is reserved for Generic/unknown hardware, where a runtime probe remains useful.
     */
    internal fun showRgbLedCapability(profile: DeviceProfile): Boolean =
        profile.ledMechanism != LedMechanism.NONE

    /**
     * A non-empty evdev declaration is the supported hardware-button contract for an exact profile.
     * Generic remains intentionally visible because its empty list means unknown/a11y-only, not absent.
     */
    internal fun showHardwareButtonsCapability(profile: DeviceProfile): Boolean =
        profile.id == "generic" || profile.evdevButtons.isNotEmpty()

    /**
     * Report app-visible `su` without confusing it with the helper-backed privilege route. In
     * particular, the TPA10 intentionally cannot execute `su` from the app sandbox but its root helper
     * provides reboot, reload, launcher, LED and true screen-off actions. The capability-specific rows
     * below remain the authority for whether each action is actually available.
     */
    internal fun rootSuCapability(su: Boolean, daemon: Boolean): Cap = Cap(
        id = "root_su",
        status = when {
            su -> "ok"
            daemon -> "degraded"
            else -> "none"
        },
        text = note(
            when {
                su -> "su_direct"
                daemon -> "helper_routed"
                else -> "su_unavailable"
            },
        ),
    )

    /** The hardware route can adjust the backlight without WRITE_SETTINGS, but cannot update Android's
     * logical brightness value. Present that as reduced, rather than unavailable, when it is usable. */
    internal fun screenBrightnessCapability(canWrite: Boolean, su: Boolean, daemon: Boolean, pkg: String): Cap = when {
        canWrite -> Cap("screen_brightness", "ok", note("write_settings_granted"))
        daemon -> Cap("screen_brightness", "degraded", note("brightness_helper"))
        su -> Cap("screen_brightness", "degraded", note("brightness_su"))
        else -> Cap(
            "screen_brightness",
            "none",
            note("needs_write_settings", "command" to "adb shell appops set $pkg WRITE_SETTINGS allow"),
        )
    }

    /**
     * The route decides first, then the transport. A profile's declared route is what
     * [io.panelassistant.android.control.ScreenController] will actually take, so a privileged
     * transport merely existing proves nothing about what a screen-off will do:
     * [ScreenOff.BRIGHTNESS_ZERO] hard-codes a null powered-off route and never attempts su or the
     * daemon at all, which used to be reported as a "true backlight-off" on any rooted panel.
     *
     * The keyevent route also must not borrow the bl_power wording: it sleeps Android itself rather
     * than blanking a backlight, and what a person standing at the panel can do to wake it is
     * genuinely different. That difference is the part worth stating on a panel's own diagnostics.
     *
     * The unprivileged Android-sleep routes report the route that a screen-off will take from the
     * grants in hand (screen-timeout falls back to device-admin; accessibility-lock is opt-in and
     * falls back to device-admin), and add the PIN-on-wake consequence where a screen lock credential
     * is set. That is a note, not a refusal. A stay-on-while-plugged-in setting the app cannot clear
     * defeats the timeout, so the route reported is then the fallback the screen-off will actually
     * take.
     */
    internal fun screenOnOffCapability(
        route: ScreenOff,
        su: Boolean,
        daemon: Boolean,
        canWriteSettings: Boolean = false,
        deviceAdminActive: Boolean = false,
        deviceSecure: Boolean = false,
        /** `stay_on_while_plugged_in` is set and the app cannot clear it, so the timeout cannot sleep. */
        stayOnDefeatsTimeout: Boolean = false,
        /** The profile's `hardware.local_wake`; null keeps the generic wake wording. */
        localWake: Set<LocalWake>? = null,
        /** Accessibility service is connected on API 28+, so `GLOBAL_ACTION_LOCK_SCREEN` can sleep the screen. */
        accessibilityLockReady: Boolean = false,
    ): Cap {
        val sleepNote = { id: String -> localWake?.let { note("${id}_wake", "wake" to localWakeNote(it)) } ?: note(id) }
        val dimOnly = { why: String -> Cap("screen_power", "degraded", note("dim_only", "reason" to note(why))) }
        val androidSleep = { id: String ->
            Cap("screen_power", "ok", if (deviceSecure) note("pin_on_wake", "route" to sleepNote(id)) else sleepNote(id))
        }
        val blPower = { viaSu: Boolean -> Cap("screen_power", "ok", note(if (viaSu) "backlight_off_su" else "backlight_off_helper")) }
        return when (route) {
            ScreenOff.KEYEVENT ->
                if (daemon || su) Cap("screen_power", "ok", sleepNote("android_sleep"))
                else dimOnly("dim_keycode_sleep")
            // Not a privilege problem, so do not offer su or the helper as the remedy: this panel's
            // profile selects brightness zero, and only a different profile route changes it.
            ScreenOff.BRIGHTNESS_ZERO -> dimOnly("dim_brightness_zero")
            ScreenOff.SU_BLPOWER -> if (su || daemon) blPower(su) else dimOnly("dim_backlight_powered")
            ScreenOff.DAEMON_BLPOWER -> if (su || daemon) blPower(!daemon) else dimOnly("dim_backlight_powered")
            ScreenOff.SCREEN_TIMEOUT -> when {
                canWriteSettings && !stayOnDefeatsTimeout -> androidSleep("android_timeout")
                deviceAdminActive -> androidSleep("device_admin_lock")
                else -> dimOnly(if (stayOnDefeatsTimeout) "dim_stay_awake" else "dim_android_sleep_grant")
            }
            ScreenOff.DEVICE_ADMIN ->
                if (deviceAdminActive) androidSleep("device_admin_lock") else dimOnly("dim_device_admin")
            ScreenOff.ACCESSIBILITY_LOCK -> when {
                accessibilityLockReady -> androidSleep("accessibility_lock")
                deviceAdminActive -> androidSleep("device_admin_lock")
                else -> dimOnly("dim_accessibility_lock_grant")
            }
            // Whether the vendor answers is known only at the next off, which falls back on its own.
            ScreenOff.VENDOR_RPC -> Cap("screen_power", "ok", note("backlight_off_vendor"))
        }
    }

    /** Each declared local wake source as one clause, ending with Home Assistant, which always wakes it. */
    private fun localWakeNote(sources: Set<LocalWake>): CatalogueText =
        if (sources.isEmpty()) note("wake_home_assistant_only")
        else sources.sortedBy { it.ordinal }.foldRight(note("wake_home_assistant_always")) { source, then ->
            note("wake_${source.yamlName}", "then" to then)
        }

    private fun daemonRequirement(profile: DeviceProfile, running: Boolean): CatalogueText = note(
        "daemon_state",
        "state" to note(if (running) "daemon_running" else "daemon_needed"),
        "detail" to when {
            !profile.appCanSu -> note("daemon_sandbox_path")
            profile.evdevButtons.any { it.deviceName == null } -> note("daemon_buttons", "count" to profile.evdevButtons.count { it.deviceName == null })
            profile.hasButtonBacklight -> note("daemon_button_backlight")
            else -> note("daemon_hardware")
        },
    )

    /**
     * Terse, version-stamped copy-paste report for GitHub issues. The `[panel]` block reuses the EXACT
     * facts shown on the info page ([facts], passed by the caller), restricted to an explicit public-safe
     * allowlist so a new profile/config field cannot silently enter a pasted report. Every other section
     * is one line. The version+build header is the version control: a pasted report is always attributable
     * to the build that produced it.
     */
    internal fun dump(
        ctx: Context,
        profile: DeviceProfile,
        facts: Map<String, String> = emptyMap(),
        zigbee: ZigbeeHealthSnapshot? = null,
        privilege: PrivilegedRouteObservation,
        capabilityRows: List<Cap>,
        english: AppStrings,
        displaySizing: DisplaySizingEvidence? = null,
        storage: StorageHealthSnapshot = StorageHealthSnapshot.UNCHECKED,
        powerSafety: io.panelassistant.android.control.PowerSafetyAssessment? = null,
        renderer: io.panelassistant.android.RendererAdmissionPresentation? = null,
        camera: io.panelassistant.android.camera.CameraPresentation? = null,
        wifiStabilityChronic: Boolean = false,
        haNetwork: String? = null,
        haPathProbe: String? = null,
        termuxBridge: TermuxBridgeProbe.State = TermuxBridgeProbe.State.NOT_APPLICABLE,
        /** The `[vendor-service]` line of the live service generation, if it has one. */
        vendorService: String? = null,
        /** The `[voice]` line ([io.panelassistant.android.http.voiceDiagnosticLine]), if built. */
        voice: String? = null,
        emmcWear: EmmcWearSnapshot? = null,
    ): String {
        val deadline = MonotonicDeadline(DUMP_TIMEOUT_MS)
        val vendorSoftware = AndroidVendorSoftwareStore.readState(ctx)
        val vendorMetadata = PublicVendorMetadata.from(vendorSoftware, profile.vendorHomePackages)
        val routes = privilege
        val su = routes.directSuReady
        val daemon = routes.helperRootReady
        return buildString {
        appendLine("Panel Assistant diagnostics — ${appVersion()}")
        // Capture metadata — a normalise-me line for the regression harness: when this dump was taken +
        // how long the panel has been up (uptime is often more telling than wall-clock on a panel).
        appendLine("[captured] ${java.time.OffsetDateTime.now()} uptime=${fmtUptime(android.os.SystemClock.elapsedRealtime())}")
        appendLine(ProcessResources.shared.sample(ProcessResources.processAgeMs()))
        // Which application id wrote this dump.
        appendLine("[package] ${BuildConfig.APPLICATION_ID}")
        if (facts.isNotEmpty()) {
            appendLine()
            appendLine("[panel]")
            for ((k, v) in publicPanelFacts(facts, wifiStabilityChronic)) {
                val value = when (k) {
                    "System WebView" -> publicWebViewDisplay(v, vendorMetadata)
                    "HA Companion" -> {
                        // PanelInfo includes the ID of a supported Companion after its version.
                        val suffix = CompanionInstaller.SUPPORTED_PACKAGES.map { " ($it)" }.firstOrNull(v::endsWith)
                        val version = suffix?.let(v::removeSuffix) ?: v
                        vendorMetadata.text(v)?.takeIf { vendorMetadata.vendorText(version) != null }
                    }
                    in VENDOR_PANEL_FACTS -> vendorMetadata.vendorText(v)
                    else -> vendorMetadata.text(v)
                }
                appendLine("$k=${value ?: "?"}")
            }
        }
        appendLine()
        appendLine("[build] fingerprint=${vendorMetadata.vendorText(Build.FINGERPRINT) ?: "?"}")
        appendLine(
            "board=${vendorMetadata.vendorText(Build.BOARD) ?: "?"} product=${vendorMetadata.vendorText(Build.PRODUCT) ?: "?"} " +
                "hardware=${vendorMetadata.vendorText(Build.HARDWARE) ?: "?"} " +
                "abis=${Build.SUPPORTED_ABIS.joinToString(",") { vendorMetadata.vendorText(it) ?: "?" }}",
        )
        appendLine(matchFactsLine(readPassiveDeviceFacts(context = ctx), vendorMetadata))
        appendLine(PanelInfo.webViewSigningLine(ctx))
        appendLine("webview-command-line=${webViewCommandLine()}")
        appendLine(PanelInfo.tlsTrustLine())
        appendLine(profileLine(profile, vendorMetadata))
        appendLine(bootSecurityLine(SystemProps::get, Build.TYPE))
        val evdev = EvdevButtonClient.snapshot()
        appendLine("[adb lease] ${io.panelassistant.android.panelassistant.LocalAdbLeaseDiagnosticHolder.summary()}")
        appendLine(localAdbRecoveryCacheLine({ ctx.cacheDir }, { ctx.noBackupFilesDir }))
        appendLine("[helper install] ${io.panelassistant.android.util.BundledHelperInstaller.diagnostics.summary()}")
        io.panelassistant.android.util.BundledHelperInstaller.diagnostics.detailLines().forEach(::appendLine)
        val deviceAdminState = when (io.panelassistant.android.platform.observeDeviceAdminActive(ctx)) {
            true -> "active"
            false -> "inactive"
            null -> "unknown"
        }
        val deviceAdminNeed = if (profile.screenOff.usesDeviceAdmin) "required" else "not_needed"
        appendLine("[env] selinux=${PanelMetrics.shared.selinuxEnforce() ?: "?"} su=$su write_settings=${Settings.System.canWrite(ctx)} ${io.panelassistant.android.platform.AndroidDeviceName.of(ctx).diagnostic()} a11y=${a11yEnabled(ctx)} device_admin=$deviceAdminState/$deviceAdminNeed daemon=$daemon evdev=${evdev.state.name.lowercase()}/${evdev.mode?.name?.lowercase() ?: "none"}")
        displaySizing?.let { appendLine(displaySizingLine(it, profile)) }
        // The renderer/Home Assistant line leads the health block deliberately: a pasted report whose
        // dashboard is down should answer that question before it answers anything about storage or
        // radios. Its values are all classified or categorical — no URL, host, credential or raw
        // exception text — so this line is as pasteable as the rest of the dump.
        renderer?.let { appendLine(it.diagnosticLine()) }
        // The measured path to Home Assistant comes next: it is the first thing to rule in or out
        // when the renderer line says "rendered" and the report still complains of a slow dashboard.
        // Classified state and terse aggregates only; the presentation never carries a host.
        haNetwork?.let { appendLine(it) }
        haPathProbe?.let { appendLine(it) }
        TermuxBridgeProbe.diagnosticLine(termuxBridge)?.let { appendLine(it) }
        // Camera trial: rendered identically here and in /api/v1/status so severity cannot drift
        // between the two. Client addresses and raw
        // exception text never enter this line — [CameraPresentation] already excludes them.
        camera?.let { appendLine(it.diagnosticLine()) }
        voice?.let { appendLine(it) }
        zigbee?.let { appendLine(it.diagnosticLine()) }
        appendLine(HealthAudit.storage(storage).diagnosticLine())
        emmcWear?.let { appendLine("[storage wear] ${it.diagnosticSummary()}") }
        powerSafety?.let { appendLine(PowerSafetyPresentation.diagnosticLine(it)) }
        evdevRequestDescription(profile)?.let { requested ->
            appendLine("[evdev] requested=$requested state=${evdev.state.name.lowercase()} mode=${evdev.mode?.name?.lowercase() ?: "none"} error=${evdev.lastError ?: "-"}")
        }
        appendLine("[sysfs] leds=${listDir("/sys/class/leds")} backlight=${listDir("/sys/class/backlight")} devfreq=${listDir("/sys/class/devfreq")}")
        appendLine(labelsLine(exec("ls -Zd /sys/class/leds/*/ /sys/class/backlight/*/ /dev/ledjni /dev/ws2812_pwm 2>&1", deadline)))
        // Bounded, read-only characterization for an unknown/new panel. These are the high-signal
        // names needed to locate vendor climate sensors, relay controllers and input devices without
        // asking a non-developer reporter to run a long sequence of adb commands. Avoid raw uevent,
        // serial and address data; every list is sanitized and capped.
        appendLine("[hardware]")
        appendLine("  inputs=${HardwareCharacterization.inputDevices(readFile("/proc/bus/input/devices"))}")
        appendLine("  i2c=${HardwareCharacterization.namedDevices(File("/sys/bus/i2c/devices"), "name")}")
        appendLine("  iio=${HardwareCharacterization.namedDevices(File("/sys/bus/iio/devices"), "name")}")
        appendLine("  thermal=${HardwareCharacterization.namedDevices(File("/sys/class/thermal"), "type")}")
        appendLine("  relays=${HardwareCharacterization.relayClasses(listOf(File("/sys/class/relay"), File("/sys/class/st_relay"), File("/sys/class/strelay")))}")
        // GPIO export diagnostic — only for panels with sysfs button-LED pins (the S9E, gpio147–150).
        // RelayController.ledCount() exports those pins on demand; if a reporter still sees 0 LEDs the
        // usual cause is a gpiochip-base shift (the kernel numbered the pins differently), which these
        // lines expose: check that led_base falls inside some chip's [base, base+ngpio) range, and which
        // pin dirs / value nodes actually came up. Read-only.
        profile.buttonLedGpioBase?.let { base ->
            val pinPaths = (0 until 4).map { "/sys/class/gpio/gpio${base + it}" }
            val chips = probe("grep -H '' /sys/class/gpio/gpiochip*/base /sys/class/gpio/gpiochip*/ngpio /sys/class/gpio/gpiochip*/label 2>/dev/null", deadline)
                .replace("/sys/class/gpio/", "").replace("\n", " ")
            val pinDirs = probe("ls -d ${pinPaths.joinToString(" ")} 2>/dev/null", deadline).replace("\n", " ")
            val valueNodes = probe("ls ${pinPaths.joinToString(" ") { "$it/value" }} 2>/dev/null", deadline).replace("\n", " ")
            appendLine("[gpio] led_base=$base (button-LED pins must fall inside a chip's [base,base+ngpio))")
            appendLine("  chips: ${chips.ifBlank { "(none readable)" }}")
            appendLine("  pin_dirs: ${pinDirs.ifBlank { "(none exported)" }}")
            appendLine("  value_nodes: ${valueNodes.ifBlank { "(none)" }}")
        }
        appendLine("[packages] " + CompanionInstaller.SUPPORTED_PACKAGES
            .joinToString(" ") { "${it.substringAfterLast('.')}=${vendorMetadata.vendorText(pkgVer(ctx, it)) ?: "?"}" })
        // Keep profile package identifiers out of the public report: a custom profile can contain a private
        // package namespace. Counts retain the useful "is this candidate present/active?" evidence.
        val tameCandidates = profile.tameVendorCandidates
        if (tameCandidates.isNotEmpty()) {
            appendLine(vendorTameSummary(TameController(ctx).profileReport(tameCandidates)))
        }
        vendorService?.let { appendLine(it) }
        // On a Shelly the vendor app's version is the firmware version; Build.DISPLAY does not change.
        profile.vendorHomePackages.firstOrNull()?.let { appendLine(vendorAppLine(pkgVer(ctx, it), vendorMetadata)) }
        vendorSoftware?.let { vendorSoftwareLines(it, vendorMetadata).forEach(::appendLine) }
        appendLine("[capabilities] " + capabilityRows.joinToString(" | ") { "${it.name(english)}=${it.status}" })
        val updates = UpdateChecker.current(ctx)   // revalidated: no stale entry for an uninstalled Companion
        if (updates.isNotEmpty()) {
            appendLine("[updates] " + updates.joinToString(" | ") { "${it.label}: ${it.currentVersion} → ${it.latestVersion}" })
        }
        appendLine(updateCheckLine(UpdateChecker.lastScheduled))
        }
    }

    /** The daily Companion release lookup's last attempt, so a firewalled owner can see what the panel tried. */
    internal fun updateCheckLine(attempt: UpdateChecker.ScheduledAttempt?): String =
        if (attempt == null) "[update-check] scheduled Companion release lookup: not run yet"
        else "[update-check] scheduled Companion release lookup at " +
            "${java.time.Instant.ofEpochSecond(attempt.atMs / 1000)}: ${attempt.result}"

    /** Which profile the panel matched, so a report from an unknown panel shows a generic fallback. */
    internal fun profileLine(
        profile: DeviceProfile,
        metadata: PublicVendorMetadata = PublicVendorMetadata(profile.vendorHomePackages),
    ): String = "[profile] id=${metadata.vendorText(profile.id) ?: "?"} revision=${metadata.vendorText(profile.revision)?.take(12) ?: "?"}"

    /**
     * Every value a profile can match on, under its profile field name; a field this panel leaves empty is dropped.
     * Package-shaped text is hidden, known or not, except a build name in a vendor format profiles match on.
     */
    internal fun matchFactsLine(facts: DeviceFacts, metadata: PublicVendorMetadata): String =
        "[match] " + ProfileFact.entries.mapNotNull { fact ->
            fact.of(facts).takeIf(String::isNotBlank)?.let { "${fact.yamlName}=${matchText(fact, it, metadata) ?: "?"}" }
        }.joinToString(" | ")

    private fun matchText(fact: ProfileFact, value: String, metadata: PublicVendorMetadata): String? =
        metadata.vendorText(value)
            ?: metadata.text(value)?.takeIf { fact == ProfileFact.BUILD_DISPLAY && NUMBERED_BUILD.matches(it) }

    /** A board code, then numbered fields only: `AB123C.O1.V10.32.RC-V01.1234`. */
    private val NUMBERED_BUILD = Regex("""[A-Z]+[0-9]+[A-Z]?\.O[0-9]+\.V[0-9]+\.[0-9]+\.RC-V[0-9]+\.[0-9]+""")

    /** SELinux labels of the LED and backlight nodes. A node this model lacks is dropped; a denied
     *  read is kept, because it says the app cannot see nodes that exist. */
    internal fun labelsLine(raw: String): String =
        "[labels] " + raw.lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.endsWith("No such file or directory") }
            .joinToString(" ").ifEmpty { "none" }

    /** Version only: a custom profile's package id stays out of the report. */
    internal fun vendorAppLine(version: String, packageNames: Collection<String>): String =
        vendorAppLine(version, PublicVendorMetadata(packageNames))

    private fun vendorAppLine(version: String, metadata: PublicVendorMetadata): String =
        "[vendor-app] version=${metadata.vendorText(version) ?: "?"}"

    /** The vendor software baseline and its recorded changes, newest last. */
    internal fun vendorSoftwareLines(
        state: VendorSoftwareState,
        metadata: PublicVendorMetadata = PublicVendorMetadata.from(state),
    ): List<String> =
        listOf("[vendor-baseline] ${state.baseline.describe(metadata)} since=${java.time.Instant.ofEpochMilli(state.sinceMs)}") +
            state.transitions.map { t ->
                "[vendor-transition] ${java.time.Instant.ofEpochMilli(t.atMs)} ${t.describe(metadata)} checks=" +
                    (t.checks?.let(metadata::checks)?.entries?.joinToString(",") { (k, v) -> "$k=$v" } ?: "pending")
            }

    /** The last Companion servers read's `sqlite3` failure, if it failed. */
    internal fun companionDbLine(observation: io.panelassistant.android.control.CompanionDb.ServerObservation?): String? =
        observation?.failure?.let { "[companion-db] read failed: $it" }

    internal fun displaySizingLine(evidence: DisplaySizingEvidence, profile: DeviceProfile): String {
        fun dpi(value: Int?) = value?.toString() ?: "?"
        fun scale(value: Float?) = value?.toString() ?: "none"
        val override = evidence.currentLogicalDpi
            ?.takeIf { current -> evidence.androidBaseLogicalDpi == null || current != evidence.androidBaseLogicalDpi }
        return "[display-sizing] android_base_logical_dpi=${dpi(evidence.androidBaseLogicalDpi)} " +
            "current_logical_dpi=${dpi(evidence.currentLogicalDpi)} override_dpi=${dpi(override).replace("?", "none")} " +
            "font_scale=${evidence.fontScale} profile_recommended_dpi=${dpi(profile.recommendedDensity)} " +
            "profile_recommended_font_scale=${scale(profile.recommendedFontScale)}"
    }

    /** Allowlisted, categorical boot posture only: never emit raw properties, hashes or boot IDs. */
    internal fun bootSecurityLine(
        readProperty: (String) -> String,
        buildType: String,
    ): String {
        fun normalized(key: String, allowed: Set<String>): String =
            readProperty(key).trim().lowercase(Locale.ROOT).takeIf { it in allowed } ?: "unknown"
        fun binary(key: String): String = when (readProperty(key).trim()) {
            "1" -> "locked"
            "0" -> "unlocked"
            else -> "unknown"
        }
        val verified = normalized("ro.boot.verifiedbootstate", setOf("green", "yellow", "orange", "red"))
        val flash = binary("ro.boot.flash.locked")
        val vbmeta = normalized("ro.boot.vbmeta.device_state", setOf("locked", "unlocked"))
        val type = buildType.trim().lowercase(Locale.ROOT).takeIf { it in setOf("user", "userdebug", "eng") }
            ?: "unknown"
        val debuggable = when (readProperty("ro.debuggable").trim()) {
            "1" -> "yes"
            "0" -> "no"
            else -> "unknown"
        }
        return "[boot-security] verified=$verified flash=$flash vbmeta=$vbmeta build=$type debuggable=$debuggable"
    }

    /** Public-issue fact boundary. Deliberately allowlisted rather than denylisted: runtime-profile names,
     *  custom sensor descriptions, package namespaces and configured network destinations stay private. */
    private const val WIFI_STABILITY_FACT = "Wi-Fi stability"

    private val PUBLIC_PANEL_FACTS = setOf(
        "ha-paneld", "Android", "Firmware", "Device", "CPU", "RAM", "Storage", "Display",
        "System WebView", "HA Companion", "Keep panel responsive", "Prevent idle dim", "Android dashboard lock",
        "LED", "Nav actions (a11y)", "Navbar", "Zigbee", "Relays", "Network ADB", "USB debugging", "Audio playback",
        "App database", "Product version", "Local-state sync", WIFI_STABILITY_FACT,
    )

    /** Facts that include vendor-controlled build properties or package metadata. */
    private val VENDOR_PANEL_FACTS = setOf("Android", "Firmware", "Device", "CPU", "Product version")

    /**
     * The public-safe subset of [facts] for the pasted report.
     *
     * [wifiStabilityChronic] is the one conditional member: the panel's own diagnostics card shows
     * every Wi-Fi episode, but this report is terse by design and is read by somebody triaging a bug,
     * so the line enters it only once the instability is chronic (`wifiOutageChronic`, decided from
     * the same outage read that produced the fact). Defaulting to omission is the fail-safe direction
     * for text that leaves the panel.
     */
    internal fun publicPanelFacts(
        facts: Map<String, String>,
        wifiStabilityChronic: Boolean = false,
    ): Map<String, String> =
        facts.filterKeys { it in PUBLIC_PANEL_FACTS && (wifiStabilityChronic || it != WIFI_STABILITY_FACT) }

    internal fun vendorTameSummary(candidates: List<TameController.Candidate>): String {
        val installed = candidates.count { it.installed }
        val disabled = candidates.count { it.installed && it.disabled }
        return "[vendor-tame] known=${candidates.size} installed=$installed active=${installed - disabled} disabled=$disabled"
    }

    private fun a11yEnabled(ctx: Context): Boolean =
        (Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
            .contains(ctx.packageName)

    internal fun evdevRequestDescription(profile: DeviceProfile): String? =
        profile.evdevButtons.takeIf { it.isNotEmpty() }?.joinToString(",") {
            if (it.deviceName != null) "${it.deviceName}:KEY/${it.code}:accessibility"
            else "${it.node}:${if (it.sw) "SW" else "KEY"}/${it.code}:${if (it.grab) "grab" else "watch"}"
        }

    /** Compact device uptime from elapsed-realtime ms, e.g. "3d2h", "5h12m", "47m", "23s". */
    private fun fmtUptime(ms: Long): String {
        val s = ms / 1000; val d = s / 86400; val h = (s % 86400) / 3600; val m = (s % 3600) / 60
        return when {
            d > 0 -> "${d}d${h}h"
            h > 0 -> "${h}h${m}m"
            m > 0 -> "${m}m"
            else -> "${s}s"
        }
    }

    private fun readFile(p: String): String? = runCatching { File(p).readText() }.getOrNull()

    private fun listDir(p: String): List<String> =
        runCatching { File(p).listFiles()?.map { it.name }?.sorted() ?: emptyList() }.getOrNull() ?: emptyList()

    private fun pkgVer(ctx: Context, id: String): String =
        runCatching { ctx.packageManager.getPackageInfo(id, 0).versionName ?: "?" }.getOrElse { "not installed" }

    private fun exec(cmd: String, deadline: MonotonicDeadline): String = runBoundedLaunch(
        deadline = deadline.cappedTo(EXEC_TIMEOUT_MS),
        threadName = "ha-paneld-diag-exec",
        gate = execLaunchGate,
        launch = {
            ProcessBuilder("/system/bin/sh", "-c", "exec $cmd")
                .redirectErrorStream(true)
                .start()
        },
        destroy = ::destroyProcess,
        consume = { process ->
            val bytes = BoundedStreams.readBytes(process.inputStream, EXEC_MAX_BYTES)
            val text = String(bytes, Charsets.UTF_8).trim()
            if (process.waitFor() == 0) text else text.ifBlank { "(exec failed)" }
        },
    ) ?: "(exec failed or timed out)"

    private fun destroyProcess(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.destroyForcibly() }
        runCatching { process.waitFor(250L, TimeUnit.MILLISECONDS) }
    }

    /** Read-only probe preferring su (the S9E is appCanSu, and /sys/class/gpio may be SELinux-guarded
     *  for the app uid), falling back to an app-uid shell. */
    private fun probe(cmd: String, deadline: MonotonicDeadline): String =
        Su.runOutputIsolatedBounded(
            cmd,
            EXEC_MAX_BYTES,
            deadline.remainingMs().coerceAtMost(ROOT_PROBE_TIMEOUT_MS),
        )
            ?.takeIf { it.isNotBlank() }
            ?: exec(cmd, deadline)
}
