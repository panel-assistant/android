package io.panelassistant.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.presenceModeDefault
import io.panelassistant.android.control.NavbarController
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.Su
import io.panelassistant.android.control.WifiDiagnosticDemand
import io.panelassistant.android.control.WifiOutageCounts
import io.panelassistant.android.control.ZigbeeObservation
import io.panelassistant.android.control.availability
import io.panelassistant.android.control.networkAdbDiagnostic
import io.panelassistant.android.control.observeTypedShellCapability
import io.panelassistant.android.control.preventIdleDimDiagnostic
import io.panelassistant.android.control.wifiOutageChronic
import io.panelassistant.android.control.wifiOutageStatusText
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.hardware.LedBackend
import io.panelassistant.android.http.DiagReader
import io.panelassistant.android.http.ManagementProjection
import io.panelassistant.android.http.NetworkAdbObservation
import io.panelassistant.android.http.PanelInfo
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCostOutcome
import io.panelassistant.android.metrics.FeatureCosts
import io.panelassistant.android.platform.PanelPermissionRepair
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.util.ServiceRuntimeOwner
import io.panelassistant.android.util.SuccessStickyProbe
import io.panelassistant.android.util.SystemProps
import io.panelassistant.android.util.localIpv4
import io.panelassistant.android.util.localIpv6

/** Confirm declared Zigbee hardware when readable; preserve declared capability across probe failure. */
internal fun zigbeeCapabilityPresent(
    declaredGateway: Boolean,
    observation: ZigbeeObservation,
): Boolean = declaredGateway && (!observation.probeSucceeded || observation.present)

/**
 * What the panel reports about itself: the facts on its info page and diagnostics, the live controller
 * values the settings surfaces show, and the capabilities that gate each setting. It owns no hardware; it
 * reads the service's other owners.
 *
 * Every constructor lookup is read when used, never captured: the service creates this owner before any
 * of them exists.
 */
internal class ServiceStatusProjection(
    private val service: Context,
    private val config: () -> Config,
    private val profile: () -> DeviceProfile,
    private val runtime: () -> ServiceRuntimeOwner<PaneldService.NetworkRuntime>,
    private val entityLearning: () -> EntityLearningManager,
    private val network: () -> ServiceNetworkLane,
    private val displayPower: () -> ServiceDisplay,
    private val controls: () -> ServiceSystemControls,
    private val voiceAudio: () -> ServiceVoiceAudio,
    private val diagnostics: () -> ServiceDiagnostics,
    private val camera: () -> ServiceCamera,
    private val deviceName: ServiceDeviceName,
) {
    /** Controller reads shared by the dashboard facts, live values and capability projection. */
    internal data class ManagementControllerObservation(
        val cpuTier: String?,
        val cpuGovernorsAvailable: Boolean,
        val networkAdbPersisted: Boolean,
        val networkAdbManaged: Boolean,
        val networkAdbEpoch: Long,
        val networkAdbActive: Boolean?,
        val networkAdbReplacementOwnershipPending: Boolean,
        val zigbee: ZigbeeObservation,
        val relayCount: Int,
        val buttonLedCount: Int,
        val outputCount: Int,
    )

    internal fun observeManagementControllers(privilege: PrivilegedRouteObservation): ManagementControllerObservation {
        // The ownership period first, then one read of the lease, so the persisted value, the listener and their
        // basis agree; a change during the observation leaves it older than the period it is checked against.
        val adbEpoch = Config.networkAdbOwnershipEpoch.get()
        val managedAdb = io.panelassistant.android.control.ManagedNetworkAdb.managed
        val persistedAdb = controls().adb.isPersisted(managedAdb)
        // A persisted intent is reported by whether adbd really listens: its own property writes
        // would otherwise read as active while vendor init or an adbd restart has dropped TCP.
        val activeAdb = if (managedAdb) false
            else if (persistedAdb) controls().adb.listenerState()
            else controls().adb.activeState()
        return ManagementControllerObservation(
            cpuTier = controls().cpu.currentTier(),
            cpuGovernorsAvailable = controls().cpu.available(),
            networkAdbPersisted = persistedAdb,
            networkAdbManaged = managedAdb,
            networkAdbEpoch = adbEpoch,
            networkAdbActive = activeAdb,
            networkAdbReplacementOwnershipPending = activeAdb == true && !persistedAdb && controls().adb.replacementOwnershipPending(),
            zigbee = controls().zigbee.observe(includeRole = true),
            relayCount = controls().relay.count(),
            buttonLedCount = controls().relay.ledCount(),
            outputCount = controls().relay.outputCount(),
        )
    }

    /**
     * Controller-sourced values, which is why `touch_sound` is deliberately absent.
     *
     * A key in this map overrides the persisted registry value on every reporting surface, so it must
     * name state the panel genuinely owns at that instant. Touch sound is not such a state: its platform
     * flag has other writers, and letting an observation of it stand in for the setting made an unrelated
     * save post a stale value and queue an apply the user never asked for. Its authority is the persisted
     * intent, which [io.panelassistant.android.http.PaneldServer.effectiveValue] reaches by falling
     * through to configuration.
     */
    private fun projectLiveValues(cpuTier: String?, networkAdbPersisted: Boolean): Map<String, String> =
        mapOf(
            "cpu_governor" to (cpuTier ?: "Auto"),
            "network_adb" to networkAdbPersisted.toString(),
            "zigbee_router" to config().zigbeeRouterEnabled.toString(),
        )

    /** Fresh controller values for direct equality, config export and concurrency checks. Direct POST
     * planning also consumes the transient CPU tier, so a full payload cannot reapply an unchanged tier. */
    fun currentConfigLiveValues(): Map<String, String> = mapOf(
        "cpu_governor" to (controls().cpu.currentTier() ?: "Auto"),
        "network_adb" to controls().adb.isPersisted().toString(),
        "zigbee_router" to config().zigbeeRouterEnabled.toString(),
    )

    fun managementProjection(privilege: PrivilegedRouteObservation): ManagementProjection {
        val controllers = observeManagementControllers(privilege)
        val ledBackend = controls().led.backend()
        // ONE outage read feeds both the diagnostics row and the /diag gate. Reading the tracker
        // twice would let an episode age out between them, and a report could then omit the line
        // while printing a row that says the Wi-Fi needs attention, or the reverse.
        val wifi = diagnostics().wifiOutageTracker.counts()
        return ManagementProjection(
            facts = panelInfo(controllers, ledBackend, wifi),
            live = projectLiveValues(
                cpuTier = controllers.cpuTier,
                networkAdbPersisted = controllers.networkAdbPersisted,
            ),
            capabilities = capabilitiesSnapshot(privilege, controllers),
            capabilityRows = DiagReader.capabilities(service, profile(), privilege, ledBackend),
            wifiChronic = wifiOutageChronic(wifi),
            networkAdb = NetworkAdbObservation(
                persisted = controllers.networkAdbPersisted,
                managed = controllers.networkAdbManaged,
                external = !controllers.networkAdbPersisted && controllers.networkAdbActive == true &&
                    !controllers.networkAdbReplacementOwnershipPending,
                epoch = controllers.networkAdbEpoch,
            ),
        )
    }

    /** Ordered facts for the info page (`GET /`). */
    private fun panelInfo(
        controllers: ManagementControllerObservation,
        ledBackend: LedBackend,
        wifiOutages: WifiOutageCounts,
    ): Map<String, String> {
        val pv = SystemProps.get("ro.product.version")
        val appDatabase = runCatching { PanelInfo.databaseSummary(entityLearning().databaseUsage()) }.getOrNull()
        val extras = linkedMapOf(
            "panel_id" to config().panelId,
            "Friendly name" to config().friendlyName,
            "HTTP port" to config().httpPort.toString(),
            "Local IP" to (localIpv4() ?: "?"),
            "Local IPv6" to (localIpv6() ?: "—"),
            // Wakelock/Wi-Fi-lock intent vs reality — a panel that should be keep-awake but isn't
            // holding the lock is a strong hint for stalled-idle-connection reports.
            "Keep panel responsive" to if (config().keepAwake) (if (displayPower().power.isHeld()) "on · power locks held" else "on · power lock NOT held") else "off",
            "Prevent idle dim" to preventIdleDimDiagnostic(config().preventIdleDim, displayPower().brightness.screenOffTimeoutMs()),
            "Android dashboard lock" to if (config().kioskLock) "on" else "off",
            "mDNS" to runtime().current().mdns.statusPublic(),
            "Platform" to profile().displayName,
            "SoC" to (profile().soc?.displayText() ?: profile().socClass),
            "Model" to profile().panelModelLabel(pv),
            "LED" to ledBackend.label,
            "Light sensor" to sensorRow(diagnostics().sensors.hasLight(), profile().lightTech, diagnostics().sensors.lightDesc()),
            "Proximity" to sensorRow(diagnostics().sensors.hasProximity(), profile().proximityTech, diagnostics().sensors.proximityDesc()),
            // a11y service = software back/recents nav, NOT physical buttons (NSPanel Pro has none).
            "Nav actions (a11y)" to (if (accessibilityEnabled()) "yes" else "no"),
            // Soft navbar mode + whether the overlay can actually be drawn (SYSTEM_ALERT_WINDOW). Test the
            // modes that draw a bar rather than "not Off": Native draws nothing either, so warning about a
            // missing overlay permission there would be a false alarm on every natively-barred panel.
            "Navbar" to (
                config().navbarMode +
                    if (config().navbarMode in NavbarController.OVERLAY_MODES && !canDrawOverlays()) {
                        " · no overlay permission"
                    } else {
                        ""
                    }
                ),
            "Zigbee" to controllers.zigbee.status,
            "Relays" to controllers.relayCount.let { if (it > 0) it.toString() else "none" },
            "CPU profile" to (controllers.cpuTier ?: "n/a"),
            "Network ADB" to networkAdbDiagnostic(
                controllers.networkAdbPersisted, controllers.networkAdbActive,
                io.panelassistant.android.control.ManagedNetworkAdb.managed,
                replacementOwnershipPending = controllers.networkAdbReplacementOwnershipPending,
            ),
            "USB debugging" to io.panelassistant.android.control.usbDebuggingDiagnostic(controls().usbDebugging.statusText()),
            "Audio playback" to voiceAudio().audio.snapshot().statusText(),
        )
        appDatabase?.let { extras["App database"] = it }
        if (io.panelassistant.android.control.MetaPortalSupport.isMetaPortalProfile(profile().id)) {
            extras["Meta Portal name"] = deviceName.portalStatus
            extras["Keep USB ADB on"] = if (config().usbAdbPersist) "on" else "off"
            extras["Audio volume alias"] = io.panelassistant.android.control.PortalVolumeAlias
                .readVolumeAliasProperty().ifEmpty { "none" }
        }
        // Rolling 24-hour Wi-Fi outage count — present only once the window holds an episode or
        // dropped evidence, so a stable panel (or an Ethernet panel) never carries a zero row.
        wifiOutageStatusText(wifiOutages)?.let { extras["Wi-Fi stability"] = it }
        if (pv.isNotEmpty()) extras["Product version"] = pv
        // Recent "changed outside a command" events (brightness/volume/backlight/governor) — shown only when
        // something has actually synced, so it doesn't clutter a steady panel. Flows to /diag too.
        runtime().current().core.recentSyncEvents().takeIf { it.isNotEmpty() }?.let { extras["Local-state sync"] = it.joinToString(" · ") }
        return PanelInfo.collect(service, extras, profile())
    }

    /** "no", or "yes" with any declared technology + runtime value-type/range appended ("yes · Infrared ·
     *  Binary · near/far (0 / 5 cm)"). */
    private fun sensorRow(present: Boolean, tech: String?, desc: String?): String =
        if (!present) "no" else "yes" + listOfNotNull(tech, desc).joinToString("") { " · $it" }

    private val zigbeePresence = SuccessStickyProbe(
        probe = {
            controls().zigbee.observe(includeRole = false)
                .takeIf { it.probeSucceeded && it.present }
                ?.let { true }
        },
        initialBackoffMs = 5_000L,
        maxBackoffMs = 300_000L,
    )

    /** This panel's capability snapshot for the settings registry's availableWhen gates
     *  (the Configure form/schema + the dashboard's read-only values card). */
    fun capabilitiesSnapshot(): Capabilities {
        runCatching { controls().led.backend() }.onFailure { Log.w(TAG, "LED backend probe failed", it) }
        val privilege = observeTypedShellCapability(
            directSuProbe = Su::observedUsable,
            helperRootProbe = HelperClient::available,
        )
        return capabilitiesSnapshot(
            directSuReady = privilege.directSuReady,
            typedShellControlReady = privilege.typedShellControlReady,
            controllers = null,
        )
    }

    private fun capabilitiesSnapshot(
        privilege: PrivilegedRouteObservation,
        controllers: ManagementControllerObservation,
    ): Capabilities = capabilitiesSnapshot(
        directSuReady = privilege.directSuReady,
        typedShellControlReady = privilege.rootControlReady,
        controllers = controllers,
    )

    private fun capabilitiesSnapshot(
        directSuReady: Boolean,
        typedShellControlReady: Boolean,
        controllers: ManagementControllerObservation?,
    ): Capabilities {
        val cost = FeatureCosts.registry.span(FeatureCostOperation.CAPABILITY_SNAPSHOT)
        return try {
            val wifi = diagnostics().wifiDiagnostics.snapshot(
                WifiDiagnosticDemand(ssid = true, rssi = true),
            )
            val wifiAvailable = wifi.availability()
            Capabilities(
                hasProximity = diagnostics().sensors.hasProximity(),
                hasLearnedProximity = diagnostics().sensors.run { learnedProximityState() ?: hasLearnedProximity() },
                hasRangedProximity = diagnostics().sensors.hasRangedProximity(),
                hasLight = diagnostics().sensors.lightChannel() == true,
                hasTemperature = diagnostics().sensors.hasTemperature(),
                hasHumidity = diagnostics().sensors.hasHumidity(),
                hasWifi = wifiAvailable.rssi,
                hasWifiSsid = wifiAvailable.ssid,
                hasCht8305 = profile().hasCht8305,
                hasCamera = camera().reason().capable,
                microphone = voiceAudio().microphonePresence(),
                appCanSu = profile().appCanSu,
                hasRecents = profile().hasRecents,
                // Declared physical buttons. Populated because a capability whose value is always its
                // `false` default is indistinguishable from "this panel has none", and the navbar
                // no-way-out default reads it as evidence that a panel has no navigation affordance.
                hasEvdevButtons = profile().evdevButtons.isNotEmpty(),
                // Carried so a consumer can tell a real declaration from an unpopulated `false`.
                hardwareDeclarationsKnown = profile().declarationsFromCatalog,
                // Same declaration/probe authority used by stored-mode reads and command admission.
                hasNativeNavbar = config().hasNativeNavbar,
                hasAndroidStatusBar = config().hasAndroidStatusBar,
                cpuGovernors = controllers?.cpuGovernorsAvailable ?: controls().cpu.available(),
                // Network ADB is switched through su: offer it while su is known to work, from this
                // snapshot's privilege view rather than another root call.
                networkAdb = directSuReady,
                hasBluetoothLe = service.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
                canPersistUsbAdb = io.panelassistant.android.control.MetaPortalSupport.isMetaPortalProfile(profile().id) &&
                    io.panelassistant.android.control.AndroidUsbAdbStore(service).canWriteSecureSettings(),
                zigbeePresent = controllers?.let {
                    zigbeeCapabilityPresent(
                        declaredGateway = profile().hasZigbeeRadio,
                        observation = it.zigbee,
                    )
                } ?: (profile().hasZigbeeRadio && zigbeePresence.get() == true),
                zigbeeSupervision = profile().zigbeeGatewayDir != null && (
                    controllers?.let { controls().zigbee.supervisionAvailable(it.zigbee) }
                        ?: controls().zigbee.supervisionAvailable()
                    ),
                relays = controllers?.relayCount ?: controls().relay.count(),
                buttonLeds = controllers?.buttonLedCount ?: controls().relay.ledCount(),
                outputs = controllers?.outputCount ?: controls().relay.outputCount(),
                hasAppExitInfo = Build.VERSION.SDK_INT >= 30,
                hasSystemDarkMode = Build.VERSION.SDK_INT >= 29,   // Android 10+ has the system dark/light setting
                hasSpeaker = profile().hasSpeaker,
                volumeFixed = controls().volume.isFixed,
                canInstallVerifiedApps = typedShellControlReady,
                canCaptureAndInput = typedShellControlReady,
                canSetDisplay = typedShellControlReady,
                canControlBootChime = typedShellControlReady,
                hasFirmwareLogRecorder = directSuReady && controls().firmwareLogRecorder.present,
            ).also {
                cost.work(units = 1)
                // Config reads the presence default from the last measured sensor capabilities. A panel with no
                // stored choice whose default this measurement changes refreshes its presence owners, so an
                // auto-sleep that started before the first measurement does not keep the static default.
                val previous = PresenceCapabilityHint.capabilities
                PresenceCapabilityHint.capabilities = it
                if (previous?.let(::presenceModeDefault) != presenceModeDefault(it) &&
                    !config().prefs.contains(PresenceMode.KEY)
                ) network().reconfigure(setOf(PresenceMode.KEY))
            }
        } catch (e: Exception) {
            cost.outcome(FeatureCostOutcome.FAILURE)
            throw e
        } finally {
            cost.close()
        }
    }

    /** Advertise the button-event entity only if our a11y service is actually enabled. */
    fun accessibilityEnabled(): Boolean {
        return PanelPermissionRepair.accessibilityHeld(
            service.packageName,
            Settings.Secure.getString(service.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getInt(service.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1,
        )
    }

    /** Whether SYSTEM_ALERT_WINDOW is held — required to draw the soft-navbar overlay. */
    private fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(service)

    private companion object {
        const val TAG = PaneldService.TAG
    }
}
