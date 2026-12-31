package io.panelassistant.android

import android.content.Context
import android.os.Handler
import android.util.Log
import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.AndroidZigbeeGatewayHealthSource
import io.panelassistant.android.control.AutoBrightnessController
import io.panelassistant.android.control.BootChimeController
import io.panelassistant.android.control.FirmwareLogRecorder
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.BrightnessPreferenceOrigin
import io.panelassistant.android.control.CpuController
import io.panelassistant.android.control.KioskController
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.control.NavbarController
import io.panelassistant.android.control.NavigateController
import io.panelassistant.android.control.PortalUsbAdbRegistration
import io.panelassistant.android.control.PrivilegeRoute
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.TameController
import io.panelassistant.android.control.TouchSoundController
import io.panelassistant.android.control.VolumeController
import io.panelassistant.android.control.WatchdogController
import io.panelassistant.android.control.ZigbeeController
import io.panelassistant.android.control.ZigbeeHealthMonitor
import io.panelassistant.android.control.ZigbeeSupervision
import io.panelassistant.android.control.settleTouchSoundAtStart
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.defaultBool
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.hardware.LedController
import io.panelassistant.android.http.PaneldServer
import io.panelassistant.android.http.ServerControlInputs
import io.panelassistant.android.platform.AndroidScreenPower
import io.panelassistant.android.platform.AndroidSystemEnv
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.OwnedThread
import io.panelassistant.android.util.ServiceRuntimeOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun preferredAdminHomeRepairRoute(
    privilege: PrivilegedRouteObservation,
): PrivilegeRoute? = preferredAdminHomeRepairRoute(
    helperRootReady = privilege.helperRootReady,
    directSuReady = privilege.directSuReady,
)

internal fun preferredAdminHomeRepairRoute(
    helperRootReady: Boolean,
    directSuReady: Boolean,
): PrivilegeRoute? = when {
    helperRootReady -> PrivilegeRoute.DAEMON
    directSuReady -> PrivilegeRoute.SU
    else -> null
}

internal fun shouldAttemptPeriodicAdminHomeRepair(
    serviceStopping: Boolean,
    adminHomeSelected: Boolean,
    admittedRoute: PrivilegeRoute?,
    policyGeneration: Long,
    failedGeneration: Long,
): Boolean = !serviceStopping && adminHomeSelected && admittedRoute != null &&
    failedGeneration != policyGeneration

/**
 * The panel's system controls: the launcher and HOME policy, the kiosk lock and its delayed reassert,
 * the navbar, the app watchdog, the LEDs, volume, touch sound, the boot chime, Zigbee and its health
 * monitor, relays, the CPU profile, network ADB, the vendor service starter and USB debugging feedback.
 *
 * The service calls each hook at the point in its own build, start and teardown sequence where this
 * code ran before it moved here. Every constructor lookup is read when used, never captured: the
 * service creates this owner before any of them exists.
 */
internal class ServiceSystemControls(
    private val service: Context,
    private val scope: CoroutineScope,
    private val teardownBoundary: ServiceTeardownBoundary,
    private val config: () -> Config,
    private val profile: () -> DeviceProfile,
    private val runtime: () -> ServiceRuntimeOwner<PaneldService.NetworkRuntime>,
    private val runtimeInstalled: () -> Boolean,
    private val liveSettingAuthority: () -> LiveSettingAuthority,
    private val server: () -> PaneldServer,
    private val mainHandler: () -> Handler,
    private val brightness: () -> BrightnessController,
    private val autoBright: () -> AutoBrightnessController,
    private val sensors: () -> SensorReporter,
    private val announceRestart: (String, String, Long) -> Unit,
    private val vendorUp: () -> Unit,
    private val portalUsbAdbRegistration: PortalUsbAdbRegistration = PortalUsbAdbRegistration(
        isStopping = { teardownBoundary.isStopping },
    ),
) {
    private val core: PanelStateCore get() = runtime().current().core
    private val launcherHomePolicyGeneration = java.util.concurrent.atomic.AtomicLong()
    private val launcherHomeFailedGeneration = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)
    @Volatile private var kioskReassert: OwnedThread? = null
    private val kioskEscape = KioskEscapeWindow(KIOSK_REASSERT_MS)
    @Volatile var vendorServiceStarter: io.panelassistant.android.control.VendorServiceStarter? = null
        private set
    lateinit var led: LedController
        private set
    // Effect loop for the LED — owned here (not the runtime) so a runtime rebuild never orphans it.
    lateinit var ledEffect: LedEffectController
        private set
    lateinit var navigate: NavigateController
        private set
    private val companionHomeReturnGeneration = java.util.concurrent.atomic.AtomicLong()
    lateinit var volume: VolumeController
        private set
    lateinit var system: SystemController
        private set
    lateinit var tame: TameController
        private set
    lateinit var navbar: NavbarController
        private set
    lateinit var watchdog: WatchdogController
        private set
    lateinit var kiosk: KioskController
        private set
    lateinit var touchSound: TouchSoundController
        private set
    lateinit var bootChime: BootChimeController
        private set
    lateinit var firmwareLogRecorder: FirmwareLogRecorder
        private set
    lateinit var zigbee: ZigbeeController
        private set
    private lateinit var zigbeeSupervision: ZigbeeSupervision
    lateinit var zigbeeHealth: ZigbeeHealthMonitor
        private set
    lateinit var relay: RelayController
        private set
    lateinit var cpu: CpuController
        private set
    lateinit var adb: AdbController
        private set
    val usbDebugging by lazy { io.panelassistant.android.control.UsbDebuggingObserver(service) }
    private var usbDebuggingFeedback: io.panelassistant.android.control.UsbDebuggingFeedback? = null

    private val accessibilityRestore = io.panelassistant.android.platform.AccessibilityRestoreRegistration(
        isStopping = { teardownBoundary.isStopping },
    )
    private val portalUsbAdbLock = Any()
    private val portalVolumeLock = Any()
    private var portalVolumeReceiver: android.content.BroadcastReceiver? = null
    private var localRelayBinding: AutoCloseable? = null

    /** Closed first in onDestroy, before any early return, so even a partly built service releases it. */
    fun closeUsbDebuggingFeedback() {
        usbDebuggingFeedback?.close()
    }

    /** Closed in onDestroy beside the USB feedback, before any early return. */
    fun closeAccessibilityRestore() {
        accessibilityRestore.close()
    }

    /** Closed in onDestroy and before process boundary so no local SW toggle fires during teardown. */
    fun closeLocalRelayBinding() {
        localRelayBinding?.let { runCatching { it.close() } }
        localRelayBinding = null
    }

    /** Closed in onDestroy beside the USB feedback, before any early return. */
    fun closeUsbAdbPersistence() {
        portalUsbAdbRegistration.close()
    }

    /** Closed in onDestroy beside the USB feedback, before any early return. */
    fun closePortalVolumeObserver() {
        synchronized(portalVolumeLock) {
            portalVolumeReceiver?.let { receiver ->
                runCatching { service.unregisterReceiver(receiver) }
                    .onFailure { Log.w(TAG, "could not release Portal volume observer", it) }
            }
            portalVolumeReceiver = null
        }
    }

    private fun openPortalUsbAdbObserver(): io.panelassistant.android.control.PortalUsbAdbRestorer.Handle? =
        portalUsbAdbRegistration.open {
            val competingPolicy = {
                config().adbKeepOff || io.panelassistant.android.control.ManagedNetworkAdb.managed
            }
            io.panelassistant.android.control.PortalUsbAdbRestorer.observe(
                context = service,
                optInEnabled = { config().usbAdbPersist },
                blocked = {
                    teardownBoundary.isStopping ||
                        !io.panelassistant.android.util.GuardDbProcessAdmission.ordinaryMutationsAllowed() ||
                        competingPolicy()
                },
                competingPolicyBlocked = competingPolicy,
                schedule = { delayMs, check ->
                    val job = scope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(delayMs)
                        check()
                    }
                    val cancel: () -> Unit = { job.cancel() }
                    cancel
                },
                onRestored = {
                    if (runtimeInstalled() && !teardownBoundary.isStopping) {
                        runCatching { core.reconcile("diag_usb_debugging") }
                    }
                },
            )
        }

    /**
     * Runtime lane, startup / BOOT_COMPLETED: on Meta Portal, restore `Settings.Global.adb_enabled=1`
     * and watch it via ContentObserver when the owner explicitly opted in via `usb_adb_persist`.
     */
    fun startUsbAdbPersistence() {
        if (!io.panelassistant.android.control.MetaPortalSupport.isMetaPortalProfile(profile().id)) return
        val handle = synchronized(portalUsbAdbLock) {
            if (!config().usbAdbPersist) return
            openPortalUsbAdbObserver() ?: return
        }
        scope.launch(Dispatchers.IO) {
            runCatching { handle.restorer.reconcileNow() }
                .onFailure { Log.w(TAG, "startup USB ADB restore failed", it) }
        }
    }

    /** Live-setting owner for `usb_adb_persist` (explicit owner opt-in on Meta Portal). */
    fun applyUsbAdbPersist(on: Boolean): io.panelassistant.android.control.ControlApplyOutcome =
        synchronized(portalUsbAdbLock) {
            if (!on) {
                // Stop and join any in-flight restorer BEFORE committing opt-out so no provider
                // write can land after usb_adb_persist=false becomes effective.
                portalUsbAdbRegistration.stop()
                val committed = config().setUsbAdbPersist(false)
                if (!committed && config().usbAdbPersist) {
                    openPortalUsbAdbObserver()
                }
                return@synchronized if (committed) {
                    io.panelassistant.android.control.ControlApplyOutcome.APPLIED
                } else {
                    io.panelassistant.android.control.ControlApplyOutcome.FAILED
                }
            }
            if (!io.panelassistant.android.control.MetaPortalSupport.isMetaPortalProfile(profile().id)) {
                return@synchronized io.panelassistant.android.control.ControlApplyOutcome.UNAVAILABLE
            }
            if (config().adbKeepOff || io.panelassistant.android.control.ManagedNetworkAdb.managed) {
                return@synchronized io.panelassistant.android.control.ControlApplyOutcome.FAILED
            }
            if (!io.panelassistant.android.control.AndroidUsbAdbStore(service).canWriteSecureSettings()) {
                return@synchronized io.panelassistant.android.control.ControlApplyOutcome.UNAVAILABLE
            }
            // The observer needs opt-in before reconciliation. Only roll back a choice made by this request.
            val alreadyEnabled = config().usbAdbPersist
            if (!alreadyEnabled && !config().setUsbAdbPersist(true)) {
                return@synchronized io.panelassistant.android.control.ControlApplyOutcome.FAILED
            }
            val outcome = openPortalUsbAdbObserver()?.restorer?.reconcileNow()
                ?: io.panelassistant.android.control.ControlApplyOutcome.FAILED
            if (!alreadyEnabled && outcome != io.panelassistant.android.control.ControlApplyOutcome.APPLIED) {
                config().setUsbAdbPersist(false)
                portalUsbAdbRegistration.stop()
            }
            outcome
        }

    /**
     * Runtime lane, startup: mirror Android volume broadcasts to Home Assistant on Meta Portal panels.
     * On `omni`/`terry`/`cipher` (`ro.audio.volume_alias=portal_sd`), Meta's quick-controls slider
     * adjusts `STREAM_SYSTEM_ENFORCED` (stream 7), which aliases to `STREAM_MUSIC` (stream 3); on
     * `aloha` without `portal_sd`, stream 7 maps to ring and is ignored.
     */
    fun startPortalVolumeObserver() {
        if (!io.panelassistant.android.control.MetaPortalSupport.isMetaPortalProfile(profile().id)) return
        val portalSdAlias = io.panelassistant.android.control.PortalVolumeAlias.isPortalSdVolumeAlias(
            io.panelassistant.android.control.PortalVolumeAlias.readVolumeAliasProperty(),
        )
        synchronized(portalVolumeLock) {
            if (portalVolumeReceiver != null || teardownBoundary.isStopping) return
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: android.content.Intent) {
                    if (teardownBoundary.isStopping || !runtimeInstalled()) return
                    val stream = intent.getIntExtra(
                        io.panelassistant.android.control.PortalVolumeAlias.EXTRA_VOLUME_STREAM_TYPE,
                        -1,
                    )
                    if (io.panelassistant.android.control.PortalVolumeAlias.affectsMediaVolume(stream, portalSdAlias)) {
                        runCatching { core.publishVolume() }
                    }
                }
            }
            val filter = android.content.IntentFilter(VOLUME_CHANGED_ACTION)
            runCatching {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    service.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    service.registerReceiver(receiver, filter)
                }
                portalVolumeReceiver = receiver
            }.onFailure { Log.w(TAG, "could not register Portal volume observer", it) }
        }
    }

    /** Runtime lane, startup: put this app's accessibility service back if something removes it. */
    fun startAccessibilityRestore() {
        accessibilityRestore.open {
            io.panelassistant.android.platform.AccessibilityRestoreObserver.observe(
                service,
                schedule = { delayMs, check ->
                    val job = scope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(delayMs)
                        check()
                    }
                    val cancel: () -> Unit = { job.cancel() }
                    cancel
                },
                isStopping = {
                    teardownBoundary.isStopping ||
                        !io.panelassistant.android.util.GuardDbProcessAdmission.ordinaryMutationsAllowed()
                },
            )
        }
    }

    fun buildLighting(preparedLed: LedController) {
        led = preparedLed
        ledEffect = LedEffectController(led)
    }

    fun buildNavigation() {
        navigate = NavigateController(service)
        volume = VolumeController(service)
    }

    fun buildSystem() {
        system = SystemController(
            AndroidSystemEnv(
                service,
                preferStockAndroidSettings = io.panelassistant.android.control.MetaPortalSupport.isMetaPortalProfile(profile().id),
            ),
            vendorHomePackages = profile().vendorHomePackages,
            isDeviceSecure = AndroidScreenPower(service)::isDeviceSecure,
            beforeReboot = {
            announceRestart("panel", "reboot", 120_000L)
        }, homeDashboard = { config().homeDashboard }, onCompanionHome = { pkg, home ->
            val generation = companionHomeReturnGeneration.incrementAndGet()
            val priorNavigate = config().lastNavigate
            scope.launch {
                kotlinx.coroutines.delay(8_000L) // the Companion frontend must finish its cold start
                if (teardownBoundary.isStopping || generation != companionHomeReturnGeneration.get() ||
                    system.resolveDashboard(config().dashboardPackage) != pkg || config().homeDashboard != home ||
                    config().lastNavigate != priorNavigate
                ) return@launch
                val returnId = CompanionHomeReturn.arm(pkg, home, android.os.SystemClock.elapsedRealtime(), valid = {
                    !teardownBoundary.isStopping && generation == companionHomeReturnGeneration.get() &&
                        system.resolveDashboard(config().dashboardPackage) == pkg && config().homeDashboard == home &&
                        config().lastNavigate == priorNavigate
                }, delivered = {
                    config().lastNavigate = home
                    if (runtimeInstalled()) core.reconcile("navigate")
                })
                if (!system.launchCompanionHomeReturn()) CompanionHomeReturn.clear(returnId)
            }
        })
    }

    fun buildControls() {
        watchdog = WatchdogController(system, config()) {
            sensors().proximityCalibrationActive() || io.panelassistant.android.input.PanelAccessibilityService.portalRenameActive()
        }
        kiosk = KioskController(service, system, config())
        // On-device unlock gesture (7 corner taps): the same OFF the :8888 toggle sends, through the command
        // worker that orders every kiosk change. Off the main thread: the gesture fires on the overlay's touch
        // listener, and the request waits for the worker.
        kiosk.onUnlockRequested = {
            Thread {
                if (teardownBoundary.isStopping) return@Thread
                requestKioskSetting(config(), { runtime().current().commands }, "false") { kiosk.apply(false) }
            }.apply { isDaemon = true; name = "kiosk-unlock" }.start()
        }
        // When taming disables a vendor home launcher (e.g. eWeLink), immediately re-assert the dashboard
        // as home and foreground it — otherwise the panel sits on our admin launcher until the 300s
        // watchdog returns to the dashboard (a ~5-minute gap on boot). Activation is deferred until the
        // predecessor service has left the process; tame() itself runs in the service scope off-main.
        tame = TameController(service) {
            system.applyLauncherHomePolicy(
                config().launcherPackage,
                config().dashboardPackage,
                config().haUrl.isNotBlank(),
            )
            system.launchHome(config().dashboardPackage)
        }
        // The navbar gets the CONFIGURED dashboard value (may be the "builtin" sentinel), never
        // dashboardTarget(): that resolves builtin to our own package name (for perf attribution), and
        // reloadDashboard(ownPackage) would take the foreign-app path — `am force-stop` on ourselves.
        navbar = NavbarController(
            service, system, volume, brightness(), { config().launcherPackage }, { config().dashboardPackage },
            profile().appCanSu, profile().hasRecents,
            allowSuFallback = profile().suForm != io.panelassistant.android.device.SuForm.NONE,
            onBrightnessChanged = { level ->
                autoBright().noteExternalBrightness(level, BrightnessPreferenceOrigin.PANEL_CONTROLS)
            },
            onBrightnessApplied = { core.publishScreenOn() },
            onVolumeChanged = { core.publishVolume() },
        )
        touchSound = TouchSoundController(service, profile().touchClickGain)
        bootChime = BootChimeController(service, config())
        firmwareLogRecorder = FirmwareLogRecorder { config().stopFirmwareLogRecorder }
        zigbee = ZigbeeController(profile())
        zigbeeSupervision = ZigbeeSupervision(
            zigbee,
            routerOn = ::zigbeeRouterConfiguredOn,
            optedIn = { config().zigbeeSupervisionEnabled },
            serviceOpen = { !teardownBoundary.isStopping },
        )
        zigbeeHealth = ZigbeeHealthMonitor(
            configuredOn = ::zigbeeRouterConfiguredOn,
            source = AndroidZigbeeGatewayHealthSource(
                profile().zigbeeGatewayDir,
                zigbee,
                containmentCurrent = { !teardownBoundary.isStopping && !zigbeeRouterConfiguredOn() },
            ),
            onContain = {
                config().setZigbeeRouterEnabled(false)
                runCatching { core.publishZigbeeRouterState() }
            },
            onSnapshot = { _, _ ->
                runCatching { core.publishZigbeeHealth() }
            },
        )
        relay = RelayController(profile())
        io.panelassistant.android.control.BuiltinDashboard.setOfflineRelays(
            RelayControllerOfflineAccess(
                profile = profile,
                relay = relay,
                onSwitched = { n -> if (runtimeInstalled()) runCatching { core.reconcile("relay$n") } },
            ),
        )
        closeLocalRelayBinding()
        if (profile().relayInputs.isNotEmpty()) {
            localRelayBinding = io.panelassistant.android.input.LocalRelayBinding.attach(
                inputs = profile().relayInputs,
                relay = relay,
                onChanged = { n ->
                    if (runtimeInstalled() && !teardownBoundary.isStopping) {
                        runCatching { core.reconcile("relay$n") }
                    }
                },
                isStopped = { teardownBoundary.isStopping },
            )
        }
        cpu = CpuController(profile())
        adb = AdbController(service, config())
    }

    /** Runtime lane, startup: a Portal panel tells the owner when USB debugging is switched on. */
    fun startUsbDebuggingFeedback() {
        if (io.panelassistant.android.control.UsbDebuggingFeedback.supportsProfile(profile().id)) {
            scope.launch {
                io.panelassistant.android.i18n.CatalogueLoader.assets(service).prepareNative(config().uiLanguage)
                mainHandler().post {
                    if (!teardownBoundary.isStopping && usbDebuggingFeedback == null) {
                        usbDebuggingFeedback = io.panelassistant.android.control.UsbDebuggingFeedback.observePortal(
                            service, profile().id, mainHandler(), scope, usbDebugging::state,
                            { teardownBoundary.isStopping }, { config().uiLanguage },
                        )
                    }
                }
            }
        }
    }

    /** Runtime lane, startup: settle kiosk platform state; answers whether it recovered. */
    fun recoverKioskAtStartup(): Boolean {
        // Kiosk is config-owned across boots so every restart retains its deliberate unlocked
        // window. Never let a stale/in-flight HTTP journal bypass that delay or override a newer OFF.
        if (!liveSettingAuthority().discard("kiosk_lock")) {
            Log.w(TAG, "could not discard stale kiosk live-setting journal")
        }
        val kioskRecoveredAtStartup = kiosk.recoverPersistentState()
        if (!kioskRecoveredAtStartup) {
            Log.w(TAG, "pending kiosk platform state could not be recovered; continuing unlocked")
        }
        return kioskRecoveredAtStartup
    }

    fun reassertFeedback() {
        // Resolve touch-sound intent before the HTTP server can accept a save. The app's own click follows
        // it now; the Android flag is written only until it has been settled once for that intent, because
        // Android keeps it across reboots. Touch sound never changes stream volume.
        settleTouchSoundAtStart(
            config = config(),
            recordedState = touchSound.recordedState(),
            observedHardware = touchSound.observedPlatformState(),
            registryDefault = requireNotNull(SettingsRegistry.spec("touch_sound")).defaultBool(),
            reassert = touchSound::reassert,
        )
        // Silences only until the first silence has succeeded; a volume the owner raises later stays raised.
        bootChime.applyPersisted()
    }

    private fun zigbeeRouterConfiguredOn(): Boolean =
        config().zigbeeRouterConfigured && config().zigbeeRouterEnabled

    fun startZigbeeHealth() {
        // On every panel, not only one with a router: remove the console output an earlier build kept on flash.
        Thread({ runCatching { zigbee.removeOldOutput() } }, "zigbee-old-output")
            .apply { isDaemon = true }
            .start()
        if (profile().hasZigbeeRadio) zigbeeHealth.start()
        if (profile().zigbeeGatewayDir != null) zigbeeSupervision.start()
    }

    fun stopZigbeeSupervision(deadline: MonotonicDeadline): Boolean =
        !::zigbeeSupervision.isInitialized || zigbeeSupervision.stop(deadline)

    fun startPolicies(kioskRecoveredAtStartup: Boolean) {
        // Start the app watchdog if enabled (off by default; self-heals a dead/abandoned dashboard).
        watchdog.apply(config().watchdogEnabled)
        // Kiosk lock: a reboot CLEARS the runtime lock (by design — the anti-brick net), so
        // re-assert it after a delay if it was enabled. The delay leaves an unlocked window each boot so
        // an admin is never stranded; skipped if it was turned off (corner gesture / :8888 / HA) meanwhile.
        // A lock All panels asks for waits for the same window (kioskEscapeOver).
        kioskEscape.open()
        if (config().kioskLock || !kioskRecoveredAtStartup) scheduleKioskReassert()
        // A rootless update that gives up on its confirmation leaves Android's dead prompt in front.
        io.panelassistant.android.util.ConfirmedSelfInstaller.configuredSurface = {
            if (!teardownBoundary.isStopping) returnToConfiguredSurface()
        }
        // Boot recovery gives a durable interrupted-OFF marker priority over the older persisted
        // ownership bit; only a marker-free ON intent may re-enable TCP. See AdbController.reassert.
        runCatching { adb.reassert() }
    }

    private val startupDashboardLaunched = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun stargateVersionName(): String? =
        io.panelassistant.android.platform.installedPackageVersionName(
            service,
            io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE,
        )

    fun startupDashboardLaunch(): StartupDashboardLaunch = startupDashboardLaunchPolicy(
        service = profile().vendorService,
        stargateVersionName = stargateVersionName(),
        defaultHomePackage = io.panelassistant.android.platform.AndroidSystemEnv(service).defaultHome()?.pkg,
        homeHandedBack = config().homeHandedBack,
    )

    fun noteStartupDashboardLaunched() {
        startupDashboardLaunched.set(true)
    }

    fun startVendorService() {
        // After the screen-on receiver exists: a check deferred by a dark boot is retried by it.
        // Re-evaluate Stargate's installed version at every launch boundary so a live 2.8.5 -> 2.8.6
        // package replacement without reboot can never launch Stargate MainActivity on SCREEN_ON.
        vendorServiceStarter = io.panelassistant.android.control.VendorServiceStarter
            .forService(
                service,
                profile().vendorService,
                returnSurface = ::returnToConfiguredSurface,
                stopping = { teardownBoundary.isStopping },
                onUp = { vendorUp() },
                allowLaunch = { candidate ->
                    effectiveVendorServiceForStartup(candidate, stargateVersionName()) != null
                },
                openDashboardOnLockedHome = { candidate ->
                    !startupDashboardLaunched.get() &&
                        shouldOpenDashboardAboveLockedVendorHome(
                            service = candidate,
                            stargateVersionName = stargateVersionName(),
                            defaultHomePackage = io.panelassistant.android.platform.AndroidSystemEnv(service).defaultHome()?.pkg,
                            homeHandedBack = config().homeHandedBack,
                        )
                },
            ).also { it.request(atServiceStart = true) }
    }

    private fun returnToConfiguredSurface(): () -> Boolean =
        system.returnToConfiguredSurface(config().launcherPackage, config().dashboardPackage, config().builtInRendererReady())

    fun warmUpRelay() {
        // Issue #93: read-only button-LED GPIO proof in its own coroutine, not queued behind prewarm().
        scope.launch(Dispatchers.IO) { relay.warmUp() }
    }

    /** Off the startup lane: root can be slow. Soon after a boot the firmware may switch it on again, so look twice. */
    fun stopFirmwareLogRecorder() {
        scope.launch(Dispatchers.IO) {
            firmwareLogRecorder.applyAtStart()
            val settling = FirmwareLogRecorder.BOOT_SETTLED_MS - android.os.SystemClock.elapsedRealtime()
            if (settling > 0) {
                delay(settling)
                firmwareLogRecorder.applyAtStart()
            }
        }
    }

    /** The launcher, dashboard or URL changed: a new HOME policy generation, applied off the caller. */
    fun onLauncherHomeChanged(afterHome: () -> Unit = {}) {
        launcherHomePolicyGeneration.incrementAndGet()
        launcherHomeFailedGeneration.set(Long.MIN_VALUE)
        scope.launch(Dispatchers.IO) {
            runCatching {
                system.applyLauncherHomePolicy(
                    config().launcherPackage,
                    config().dashboardPackage,
                    config().haUrl.isNotBlank(),
                )
                afterHome()
            }.onFailure { Log.w(TAG, "launcher HOME policy apply failed", it) }
        }
    }

    fun closeAdmissions() {
        if (::kiosk.isInitialized) kiosk.closeAdmission()
        if (::navbar.isInitialized) navbar.closeAdmission()
    }

    fun closePolicies(closeOwner: (String, () -> Unit) -> Unit) {
        // Kiosk writes persistent system policy. Serialize OFF behind any admitted delayed reassert
        // before a forced process boundary; the persisted user preference itself remains unchanged.
        cancelKioskReassert()
        closeOwner("kiosk") { kiosk.apply(false) }
        closeOwner("navbar") { navbar.cleanup() }
    }

    fun stopZigbeeHealth(closeOwnerResult: (String, () -> Boolean) -> Unit) {
        if (::zigbeeHealth.isInitialized) closeOwnerResult("Zigbee health") { zigbeeHealth.stop() }
    }

    fun stopWatchdog(closeOwner: (String, () -> Unit) -> Unit) {
        closeOwner("watchdog") { watchdog.stop() }
    }

    /** Starts closing this generation's click; [closed] receives the future the service finalizer waits for. */
    fun closeTouchSound(closeOwner: (String, () -> Unit) -> Unit, closed: java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<Unit>?>) {
        if (!::touchSound.isInitialized) {
            closed.set(java.util.concurrent.CompletableFuture.completedFuture(Unit))
            return
        }
        closeOwner("touch sound") { closed.set(touchSound.close()) }
    }

    fun closeLedEffect(closeOwner: (String, () -> Unit) -> Unit) {
        closeOwner("LED effect") { ledEffect.close() }
    }

    /** Finalizer: before proving external state safe, stop the kiosk reassert and drop the navbar crop. */
    fun prepareExternalBoundary() {
        io.panelassistant.android.control.BuiltinDashboard.setOfflineRelays(null)
        closeLocalRelayBinding()
        cancelKioskReassert()
        if (::navbar.isInitialized) {
            runCatching { navbar.cleanup() }
                .onFailure { Log.e(TAG, "navbar cleanup before process restart failed", it) }
        }
    }

    /** Finalizer proof: kiosk policy off and its platform state recovered (true when never built). */
    fun proveKioskSafe(): Boolean {
        return if (!::kiosk.isInitialized) true else runCatching {
            kiosk.apply(false)
        }
            .onFailure { Log.e(TAG, "kiosk policy cleanup before process restart failed", it) }
            .getOrDefault(false)
    }

    /** Finalizer proof: the navbar crop recovered (true when never built). */
    fun proveNavbarSafe(): Boolean {
        return if (!::navbar.isInitialized) true else runCatching {
            navbar.recoverPersistentState()
        }
            .onFailure { Log.e(TAG, "navbar overscan cleanup before process restart failed", it) }
            .getOrDefault(false)
    }

    /** The system controller once built, for readers that may run before construction. */
    fun systemOrNull(): SystemController? = if (::system.isInitialized) system else null

    /** Borrow the last management proof and the existing never-blank cadence. One failed periodic
     * mutation stays suppressed until the next explicit config generation; startup/config apply already
     * owns an immediate unrestricted attempt. */
    fun repairAdminHomeFromCapturedRoute() {
        val generation = launcherHomePolicyGeneration.get()
        val route = server().lastPrivilegeObservation()?.let(::preferredAdminHomeRepairRoute)
        if (!shouldAttemptPeriodicAdminHomeRepair(
                serviceStopping = teardownBoundary.isStopping,
                adminHomeSelected = system.isAdminLauncherSelection(config().launcherPackage),
                admittedRoute = route,
                policyGeneration = generation,
                failedGeneration = launcherHomeFailedGeneration.get(),
            )
        ) return
        val repaired = runCatching { system.ensureAdminLauncherHome(checkNotNull(route)) }
            .onFailure { Log.w(TAG, "could not reassert Panel launcher as HOME", it) }
            .getOrDefault(false)
        if (!repaired && launcherHomePolicyGeneration.get() == generation) {
            launcherHomeFailedGeneration.set(generation)
        }
    }

    private fun scheduleKioskReassert() {
        val worker = OwnedThread("kiosk-reassert") {
            val recovered = recoverAndMaybeEnableKiosk(
                escapeDelayMs = KIOSK_REASSERT_MS,
                retryDelayMs = KIOSK_RECOVERY_RETRY_MS,
                maxAttempts = KIOSK_RECOVERY_ATTEMPTS,
                shouldContinue = { !teardownBoundary.isStopping },
                // On the command worker, ordered after any kiosk change already queued; a dispatcher that
                // is draining for a replacement answers null and the attempt waits for the next one.
                recover = { runtime().current().commands.recoverKiosk(enable = false) },
                enabled = { config().kioskLock },
                enable = { runtime().current().commands.recoverKiosk(enable = true) },
            )
            if (!recovered && !teardownBoundary.isStopping) {
                Log.w(TAG, "kiosk platform recovery remains pending; leaving kiosk unlocked")
            }
        }
        kioskReassert = worker
        worker.start()
    }

    private fun cancelKioskReassert() {
        kioskReassert?.stop(KIOSK_CANCEL_JOIN_MS)
    }

    /** What the state core reads from this owner. */
    fun stateInputs() = StateControlInputs(
        led, ledEffect, volume, system, bootChime, zigbee, relay, cpu, adb,
        zigbeeHealth = zigbeeHealth::snapshot,
        usbDebugging = usbDebugging::observation,
    )

    /** What commands drive on this owner. */
    fun commandInputs() = CommandControlInputs(
        navigate, volume, system, navbar, watchdog, touchSound, bootChime, firmwareLogRecorder, zigbee, relay, cpu, adb,
        kioskApply = kiosk::apply,
        kioskRecover = kiosk::recoverPersistentState,
        kioskEscapeOver = kioskEscape::over,
        onZigbeeExplicitRetry = zigbeeHealth::explicitRetry,
        onZigbeeSupervisionChanged = { if (::zigbeeSupervision.isInitialized) zigbeeSupervision.reconcileNow() },
        applyUsbAdbPersist = ::applyUsbAdbPersist,
    )

    /** What the HTTP surface drives on this owner. */
    fun serverInputs() = ServerControlInputs(
        system, volume, tame,
        // One-line EFR32 radio status for the Install-tab Radio card; null when this panel has no radio.
        radioStatus = { if (profile().hasZigbeeRadio) zigbeeHealth.snapshot() else null },
    )

    private companion object {
        const val TAG = PaneldService.TAG
        const val KIOSK_REASSERT_MS = 60_000L // post-boot delay before re-locking (admin escape window)
        const val KIOSK_RECOVERY_RETRY_MS = 1_000L
        const val KIOSK_RECOVERY_ATTEMPTS = 3
        const val KIOSK_CANCEL_JOIN_MS = 500L
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
    }
}

/**
 * Suppresses Stargate's vendor_service starter on Shelly firmware 2.8.6+ across bundled, pinned,
 * and imported profiles so `ha-paneld` never launches Stargate `MainActivity` into the HOME lockdown.
 */
internal fun effectiveVendorServiceForStartup(
    service: io.panelassistant.android.device.VendorService?,
    stargateVersionName: String?,
): io.panelassistant.android.device.VendorService? =
    service?.takeUnless {
        it.packageName == io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE &&
            io.panelassistant.android.platform.stargateHasHomeLockdown(stargateVersionName)
    }

internal enum class StartupDashboardLaunch {
    IMMEDIATE,
    DEFER_TO_LOCKED_VENDOR_HOME,
    SKIP,
}

internal fun startupDashboardLaunchPolicy(
    service: io.panelassistant.android.device.VendorService?,
    stargateVersionName: String?,
    defaultHomePackage: String?,
    homeHandedBack: Boolean,
): StartupDashboardLaunch {
    if (homeHandedBack) return StartupDashboardLaunch.SKIP
    val stargateHome = service?.packageName == io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE &&
        defaultHomePackage == io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE
    if (!stargateHome) return StartupDashboardLaunch.IMMEDIATE
    return when {
        io.panelassistant.android.platform.stargateConfirmedHomeLockdown(stargateVersionName) ->
            StartupDashboardLaunch.DEFER_TO_LOCKED_VENDOR_HOME
        io.panelassistant.android.platform.stargateHasHomeLockdown(stargateVersionName) ->
            StartupDashboardLaunch.SKIP
        else -> StartupDashboardLaunch.IMMEDIATE
    }
}

internal fun shouldOpenDashboardAboveLockedVendorHome(
    service: io.panelassistant.android.device.VendorService?,
    stargateVersionName: String?,
    defaultHomePackage: String?,
    homeHandedBack: Boolean,
): Boolean = startupDashboardLaunchPolicy(
    service = service,
    stargateVersionName = stargateVersionName,
    defaultHomePackage = defaultHomePackage,
    homeHandedBack = homeHandedBack,
) == StartupDashboardLaunch.DEFER_TO_LOCKED_VENDOR_HOME
