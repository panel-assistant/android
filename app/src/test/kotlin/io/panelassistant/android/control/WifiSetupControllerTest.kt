package io.panelassistant.android.control

import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class FakeWifiSetupPlatform(
    override var sdkInt: Int = 27,
) : WifiSetupPlatform {
    var wifiEnabled: Boolean = true
    var enableAfterPolls: Int = 0
    var setWifiEnabledResult: Boolean = true
    var locationEnabled: Boolean = true
    var startScanResult: Boolean = true
    var scanThrowsSecurity: Boolean = false
    var rawScans: List<WifiRawScanEntry> = emptyList()
    var configuredIds: MutableSet<Int>? = mutableSetOf(0, 1)
    var nextNetId: Int = 2
    var addNetworkOverride: ((WifiJoinRequest) -> Int)? = null
    var addSuggestionOverride: ((WifiJoinRequest) -> WifiSuggestionOutcome)? = null
    var removeSuggestionOverride: ((WifiSuggestionIdentity) -> Boolean)? = null
    var addSuggestionResult: WifiSuggestionOutcome = WifiSuggestionOutcome.SUCCESS
    var removeSuggestionResult: Boolean = true
    var onEnableAndReconnect: ((Int) -> Unit)? = null
    var enableAndReconnectResult: Boolean = true
    var removeNetworkResult: Boolean = true
    var observation: WifiConnectionObservation = WifiConnectionObservation(
        wifiEnabled = true,
        supplicantState = "DISCONNECTED",
        rawSsid = null,
        networkId = -1,
    )

    var setWifiEnabledCalls = 0
    var startScanCalls = 0
    val addedRequests = mutableListOf<WifiJoinRequest>()
    val addedSuggestions = mutableListOf<WifiJoinRequest>()
    // Models Android 10 WifiNetworkSuggestion.equals() which keys on (ssid, security) and ignores passwords.
    val activeSuggestions = linkedMapOf<WifiSuggestionIdentity, WifiJoinRequest>()
    val removedSuggestionIdentities = mutableListOf<WifiSuggestionIdentity>()
    val enabledNetIds = mutableListOf<Int>()
    val removedNetIds = mutableListOf<Int>()
    var activeMonitors = 0
    var totalMonitorsStarted = 0
    var activeExpiryTasks = 0
    var lastAuthCallback: (() -> Unit)? = null
    var lastExpiryCallback: (() -> Unit)? = null

    private var enablePollCountdown = 0

    override fun isWifiEnabled(): Boolean {
        if (!wifiEnabled && enablePollCountdown > 0) {
            enablePollCountdown--
            if (enablePollCountdown == 0) wifiEnabled = true
        }
        return wifiEnabled
    }

    override fun setWifiEnabled(enabled: Boolean): Boolean {
        setWifiEnabledCalls++
        if (!setWifiEnabledResult) return false
        if (enabled) {
            if (enableAfterPolls <= 0) {
                wifiEnabled = true
            } else {
                enablePollCountdown = enableAfterPolls
            }
        } else {
            wifiEnabled = false
        }
        return true
    }

    override fun isLocationEnabled(): Boolean = locationEnabled

    override fun startScan(): Boolean {
        startScanCalls++
        return startScanResult
    }

    override fun scanResults(): List<WifiRawScanEntry> {
        if (scanThrowsSecurity) throw SecurityException("location permission missing")
        return rawScans
    }

    override fun configuredNetworkIds(): Set<Int>? = configuredIds?.toSet()

    override fun addLegacyNetwork(request: WifiJoinRequest): Int {
        addedRequests += request
        addNetworkOverride?.let { return it(request) }
        val id = nextNetId++
        configuredIds?.add(id)
        return id
    }

    override fun enableAndReconnect(netId: Int): Boolean {
        enabledNetIds += netId
        onEnableAndReconnect?.invoke(netId)
        return enableAndReconnectResult
    }

    override fun removeNetwork(netId: Int): Boolean {
        removedNetIds += netId
        if (!removeNetworkResult) return false
        configuredIds?.remove(netId)
        return true
    }

    override fun addNetworkSuggestion(request: WifiJoinRequest): WifiSuggestionOutcome {
        addedSuggestions += request
        addSuggestionOverride?.let { return it(request) }
        if (addSuggestionResult != WifiSuggestionOutcome.SUCCESS) return addSuggestionResult
        val identity = WifiSuggestionIdentity(request.ssid, request.security)
        if (identity in activeSuggestions) return WifiSuggestionOutcome.DUPLICATE
        activeSuggestions[identity] = request
        return WifiSuggestionOutcome.SUCCESS
    }

    override fun removeNetworkSuggestion(identity: WifiSuggestionIdentity): Boolean {
        removedSuggestionIdentities += identity
        removeSuggestionOverride?.let { return it(identity) }
        if (!removeSuggestionResult) return false
        activeSuggestions.remove(identity)
        return true
    }

    override fun connectionObservation(): WifiConnectionObservation = observation

    override fun startAuthErrorMonitor(onAuthError: () -> Unit): Closeable {
        activeMonitors++
        totalMonitorsStarted++
        lastAuthCallback = onAuthError
        var closed = false
        return Closeable {
            if (!closed) {
                closed = true
                activeMonitors--
            }
        }
    }

    override fun scheduleMonitorExpiry(delayMs: Long, onExpire: () -> Unit): Closeable {
        activeExpiryTasks++
        lastExpiryCallback = onExpire
        var cancelled = false
        return Closeable {
            if (!cancelled) {
                cancelled = true
                activeExpiryTasks--
            }
        }
    }
}

class WifiSetupControllerTest {

    @Test fun capabilitiesAdmitAndroid8Through10WithVersionSpecificSecurities() {
        for (sdk in listOf(26, 27, 28)) {
            val caps = WifiSetupController.capabilitiesForSdk(sdk)
            assertTrue("SDK $sdk should be supported", caps.supported)
            assertEquals(listOf(WifiSecurity.OPEN, WifiSecurity.WPA2), caps.securities)
            assertTrue(caps.hiddenSupported)
        }
        val caps10 = WifiSetupController.capabilitiesForSdk(29)
        assertTrue("SDK 29 should be supported", caps10.supported)
        assertEquals(
            listOf(WifiSecurity.OPEN, WifiSecurity.OWE, WifiSecurity.WPA2, WifiSecurity.WPA3),
            caps10.securities,
        )
        assertTrue(caps10.hiddenSupported)
        for (sdk in listOf(25, 30, 34)) {
            val caps = WifiSetupController.capabilitiesForSdk(sdk)
            assertFalse("SDK $sdk must not be admitted in Android 8-10 slice", caps.supported)
            assertTrue(caps.securities.isEmpty())
            assertFalse(caps.hiddenSupported)
        }
    }

    @Test fun scanDeduplicatesPrefersWpa2AndReportsRestrictedWhenLocationOffOrDenied() {
        val platform = FakeWifiSetupPlatform(sdkInt = 27).apply {
            wifiEnabled = false
            rawScans = listOf(
                WifiRawScanEntry("Home_IoT", -70, "[WPA3-SAE+CCMP][ESS]"),
                WifiRawScanEntry("Home_IoT", -52, "[WPA2-PSK-CCMP][ESS]"),
                WifiRawScanEntry(" Guest ", -61, "[ESS]"),
                WifiRawScanEntry("Corp", -45, "[WPA2-EAP-CCMP][ESS]"),
                WifiRawScanEntry("LegacyWep", -48, "[WEP][ESS]"),
                WifiRawScanEntry("", -30, "[ESS]"),
                WifiRawScanEntry("a".repeat(33), -30, "[ESS]"),
            )
        }
        val controller = WifiSetupController(platform)
        val result = controller.scan()
        assertTrue(result.ok)
        assertFalse(result.scanRestricted)
        assertEquals(1, platform.setWifiEnabledCalls)
        assertEquals(1, platform.startScanCalls)
        assertEquals(
            listOf(
                WifiScannedNetwork("Corp", -45, WifiSecurity.UNSUPPORTED),
                WifiScannedNetwork("LegacyWep", -48, WifiSecurity.UNSUPPORTED),
                WifiScannedNetwork("Home_IoT", -52, WifiSecurity.WPA2),
                WifiScannedNetwork(" Guest ", -61, WifiSecurity.OPEN),
            ),
            result.networks,
        )

        platform.scanThrowsSecurity = true
        val denied = controller.scan()
        assertTrue(denied.ok)
        assertTrue(denied.scanRestricted)
        assertTrue(denied.networks.isEmpty())

        platform.scanThrowsSecurity = false
        platform.rawScans = emptyList()
        platform.locationEnabled = false
        val locationOff = controller.scan()
        assertTrue(locationOff.ok)
        assertTrue(locationOff.scanRestricted)
    }

    @Test fun joinValidatesInputsRejectsWpa3AndNeverExposesPasswordInToStringOrLogs() {
        val logs = mutableListOf<String>()
        val platform = FakeWifiSetupPlatform(sdkInt = 27)
        val controller = WifiSetupController(platform, logInfo = { logs += it })
        val secret = "SuperSecret-99!"

        val req = WifiJoinRequest("Home_IoT", WifiSecurity.WPA2, secret, hidden = true)
        assertFalse(req.toString().contains(secret))

        assertEquals(WifiJoinOutcome.Invalid("invalid_ssid"), controller.join(WifiJoinRequest("", WifiSecurity.OPEN, "")))
        assertEquals(WifiJoinOutcome.Invalid("invalid_ssid"), controller.join(WifiJoinRequest("a".repeat(33), WifiSecurity.OPEN, "")))
        assertEquals(WifiJoinOutcome.Invalid("invalid_ssid"), controller.join(WifiJoinRequest("bad\nssid", WifiSecurity.OPEN, "")))
        assertEquals(WifiJoinOutcome.UnsupportedSecurity, controller.join(WifiJoinRequest("Home", WifiSecurity.WPA3, secret)))
        assertEquals(WifiJoinOutcome.UnsupportedSecurity, controller.join(WifiJoinRequest("Home", WifiSecurity.OWE, "")))
        assertEquals(WifiJoinOutcome.UnsupportedSecurity, controller.join(WifiJoinRequest("Home", WifiSecurity.UNSUPPORTED, secret)))
        assertEquals(WifiJoinOutcome.Invalid("invalid_password"), controller.join(WifiJoinRequest("Home", WifiSecurity.WPA2, "short")))
        assertEquals(WifiJoinOutcome.Invalid("invalid_password"), controller.join(WifiJoinRequest("Home", WifiSecurity.WPA2, "a".repeat(64))))
        assertEquals(WifiJoinOutcome.Invalid("invalid_password"), controller.join(WifiJoinRequest("Home", WifiSecurity.OPEN, secret)))

        val initiated = controller.join(req)
        assertEquals(WifiJoinOutcome.Initiated(netId = 2, added = true), initiated)
        assertTrue(logs.isNotEmpty())
        assertTrue("Logs must never contain password", logs.none { it.contains(secret) })
    }

    @Test fun joinEnablesWifiRollsBackOnEnableFailureAndForgetsOnlySessionAddedId() {
        var clock = 1_000L
        val platform = FakeWifiSetupPlatform(sdkInt = 27).apply {
            wifiEnabled = false
            enableAfterPolls = 2
            configuredIds = mutableSetOf(0, 1)
            nextNetId = 5
        }
        val controller = WifiSetupController(platform, nowMs = { clock }, sleepMs = { clock += it })

        // Enable failure removes the newly added ID immediately and leaves monitor closed.
        platform.enableAndReconnectResult = false
        assertEquals(
            WifiJoinOutcome.Failed("enable_network_failed"),
            controller.join(WifiJoinRequest("Home", WifiSecurity.WPA2, "passphrase1")),
        )
        assertEquals(listOf(5), platform.removedNetIds)
        assertEquals(0, platform.activeMonitors)

        // Successful join tracks newly added ID 6; pre-existing IDs 0 and 1 can never be forgotten.
        platform.enableAndReconnectResult = true
        assertEquals(
            WifiJoinOutcome.Initiated(netId = 6, added = true),
            controller.join(WifiJoinRequest("Home", WifiSecurity.WPA2, "passphrase1")),
        )
        assertEquals(1, platform.activeMonitors)
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(0))
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(1))
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(99))
        assertEquals(listOf(5), platform.removedNetIds)

        // Wrong password callback sets wrongPassword=true; forgetting owned ID 6 removes it and closes monitor.
        platform.lastAuthCallback?.invoke()
        val snap = controller.status(requestedNetId = 6)
        assertTrue(snap.wrongPassword)
        assertFalse(controller.status(requestedNetId = 1).wrongPassword)

        assertEquals(WifiForgetOutcome.REMOVED, controller.forget(6))
        assertEquals(listOf(5, 6), platform.removedNetIds)
        assertEquals(0, platform.activeMonitors)
        // Second forget is idempotent/not-owned and does not remove again.
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(6))
    }

    @Test fun reusedPreExistingNetworkIdIsNeverMarkedAddedOrForgotten() {
        val platform = FakeWifiSetupPlatform(sdkInt = 27).apply {
            configuredIds = mutableSetOf(0, 1)
            addNetworkOverride = { 1 }
        }
        val controller = WifiSetupController(platform)
        assertEquals(
            WifiJoinOutcome.Initiated(netId = 1, added = false),
            controller.join(WifiJoinRequest("Home", WifiSecurity.WPA2, "passphrase1")),
        )
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(1))
        assertTrue(platform.removedNetIds.isEmpty())
        controller.close()
        assertEquals(0, platform.activeMonitors)
    }

    @Test fun monitorClosesAutomaticallyOnCompletedConnectionOrTtlAndPreservesNetIdWhenSsidRedacted() {
        var clock = 10_000L
        val platform = FakeWifiSetupPlatform(sdkInt = 27)
        val controller = WifiSetupController(platform, nowMs = { clock }, sleepMs = { clock += it })

        val joined = controller.join(WifiJoinRequest("Home", WifiSecurity.WPA2, "passphrase1")) as WifiJoinOutcome.Initiated
        assertEquals(1, platform.activeMonitors)

        // Transient early auth error is cleared once the target network reaches COMPLETED.
        platform.lastAuthCallback?.invoke()
        assertTrue(controller.status(joined.netId).wrongPassword)

        // Connected with redacted <unknown ssid> still reports connected=true and connectedNetId=2, closing monitor.
        platform.observation = WifiConnectionObservation(
            wifiEnabled = true,
            supplicantState = "COMPLETED",
            rawSsid = "<unknown ssid>",
            networkId = joined.netId,
        )
        val snap = controller.status(joined.netId)
        assertTrue(snap.connected)
        assertFalse("Completed connection on target netId must clear stale auth error", snap.wrongPassword)
        assertNull(snap.connectedSsid)
        assertEquals(joined.netId, snap.connectedNetId)
        assertEquals(0, platform.activeMonitors)

        // Second join whose connection never completes closes its monitor automatically on timeout without polling.
        platform.observation = WifiConnectionObservation(true, "SCANNING", null, -1)
        controller.join(WifiJoinRequest("Other", WifiSecurity.OPEN, ""))
        assertEquals(1, platform.activeMonitors)
        assertEquals(1, platform.activeExpiryTasks)
        platform.lastExpiryCallback?.invoke()
        assertEquals("Monitor must close on scheduled expiry without any status() call", 0, platform.activeMonitors)
    }

    @Test fun quoteWpaStringWrapsEnclosingQuotesWithoutAlteringLiteralQuotesOrBackslashes() {
        assertEquals("\"Home_IoT\"", WifiSetupController.quoteWpaString("Home_IoT"))
        assertEquals("\" Guest \"", WifiSetupController.quoteWpaString(" Guest "))
        assertEquals("\"my\"pass\\word\"", WifiSetupController.quoteWpaString("""my"pass\word"""))
        assertEquals(" Guest ", WifiSetupController.unquoteConnectedSsid("\" Guest \""))
        assertEquals("""my"net\1""", WifiSetupController.unquoteConnectedSsid("\"my\"net\\1\""))
        assertEquals(null, WifiSetupController.unquoteConnectedSsid("<unknown ssid>"))
        assertEquals(null, WifiSetupController.unquoteConnectedSsid("\"<unknown ssid>\""))
    }

    @Suppress("DEPRECATION")
    @Test fun initialStickySupplicantAuthErrorBroadcastIsIgnored() {
        assertFalse(
            WifiSetupController.shouldHandleAuthErrorBroadcast(
                isInitialSticky = true,
                action = android.net.wifi.WifiManager.SUPPLICANT_STATE_CHANGED_ACTION,
                supplicantError = android.net.wifi.WifiManager.ERROR_AUTHENTICATING,
            ),
        )
        assertTrue(
            WifiSetupController.shouldHandleAuthErrorBroadcast(
                isInitialSticky = false,
                action = android.net.wifi.WifiManager.SUPPLICANT_STATE_CHANGED_ACTION,
                supplicantError = android.net.wifi.WifiManager.ERROR_AUTHENTICATING,
            ),
        )
    }

    @Test fun closeDuringInFlightJoinNeverEnablesOrLeaksAddedNetworkAndRejectsSubsequentJoins() {
        val platform = FakeWifiSetupPlatform(sdkInt = 27)
        lateinit var controller: WifiSetupController
        platform.addNetworkOverride = {
            controller.close()
            4
        }
        controller = WifiSetupController(platform)
        assertEquals(
            WifiJoinOutcome.Failed("closed"),
            controller.join(WifiJoinRequest("Home", WifiSecurity.OPEN, "")),
        )
        assertEquals("close() during addLegacyNetwork must not call enableAndReconnect", emptyList<Int>(), platform.enabledNetIds)
        assertEquals("close() during addLegacyNetwork must remove the newly added network", listOf(4), platform.removedNetIds)
        assertEquals(0, platform.activeMonitors)
        assertEquals(0, platform.activeExpiryTasks)
        assertEquals(
            WifiJoinOutcome.Failed("closed"),
            controller.join(WifiJoinRequest("Home", WifiSecurity.OPEN, "")),
        )
        assertEquals(0, platform.activeMonitors)
    }

    @Test fun authErrorMonitorIsArmedAtEnableSoLiveErrorsDuringAddNeverLatch() {
        val platform = FakeWifiSetupPlatform(sdkInt = 27)
        var monitorsDuringAdd = -1
        var monitorsDuringEnable = -1
        platform.addNetworkOverride = {
            monitorsDuringAdd = platform.activeMonitors
            // Even if a prior monitor's callback raced during addLegacyNetwork, it must not latch the new join.
            platform.lastAuthCallback?.invoke()
            4
        }
        platform.onEnableAndReconnect = {
            monitorsDuringEnable = platform.activeMonitors
        }
        val controller = WifiSetupController(platform)

        // Prior join whose monitor is replaced before the second join.
        val first = controller.join(WifiJoinRequest("OldNet", WifiSecurity.WPA2, "old-secret-1"))
        assertTrue(first is WifiJoinOutcome.Initiated)
        assertEquals(1, platform.activeMonitors)

        val second = controller.join(WifiJoinRequest("Home_IoT", WifiSecurity.WPA2, "correct-pass"))
        assertTrue(second is WifiJoinOutcome.Initiated)
        val joined = second as WifiJoinOutcome.Initiated
        assertEquals("Monitor must not be armed during addLegacyNetwork", 0, monitorsDuringAdd)
        assertEquals("Monitor must be armed at enableAndReconnect", 1, monitorsDuringEnable)
        assertFalse(
            "Stale auth error during addLegacyNetwork must never latch onto the new join",
            controller.status(joined.netId).wrongPassword,
        )

        // Live auth error after enableAndReconnect still latches for the active join.
        platform.lastAuthCallback?.invoke()
        assertTrue(controller.status(joined.netId).wrongPassword)
    }

    @Test fun android9ScanReturnsCachedResultsWhenThrottledAndVerifiesRedactedJoinByNetId() {
        val platform = FakeWifiSetupPlatform(sdkInt = 28).apply {
            startScanResult = false // Android 9 throttles foreground startScan() after 4 calls in 2 min.
            rawScans = listOf(
                WifiRawScanEntry("PieNet", -58, "[WPA2-PSK-CCMP][ESS]"),
                WifiRawScanEntry("Cafe", -72, "[ESS]"),
            )
        }
        val controller = WifiSetupController(platform)

        // Cached results still come back even when startScan() returns false.
        val throttled = controller.scan()
        assertTrue(throttled.ok)
        assertFalse(throttled.scanRestricted)
        assertEquals(
            listOf(
                WifiScannedNetwork("PieNet", -58, WifiSecurity.WPA2),
                WifiScannedNetwork("Cafe", -72, WifiSecurity.OPEN),
            ),
            throttled.networks,
        )

        // Empty cache with location off reports scanRestricted=true; with location on stays false.
        platform.rawScans = emptyList()
        platform.locationEnabled = false
        val restricted = controller.scan()
        assertTrue(restricted.ok)
        assertTrue(restricted.scanRestricted)
        assertTrue(restricted.networks.isEmpty())

        platform.locationEnabled = true
        val emptyUnrestricted = controller.scan()
        assertTrue(emptyUnrestricted.ok)
        assertFalse(emptyUnrestricted.scanRestricted)

        // WPA3 remains unsupported on Android 9.
        assertEquals(
            WifiJoinOutcome.UnsupportedSecurity,
            controller.join(WifiJoinRequest("PieNet", WifiSecurity.WPA3, "password123")),
        )

        // WPA2 join succeeds, preserves netId when SSID is redacted, and forgets only session-owned ID.
        val joined = controller.join(WifiJoinRequest("PieNet", WifiSecurity.WPA2, "pie-secret-1", hidden = true))
        assertTrue(joined is WifiJoinOutcome.Initiated)
        val initiated = joined as WifiJoinOutcome.Initiated
        assertTrue(initiated.added)

        platform.observation = WifiConnectionObservation(true, "COMPLETED", "<unknown ssid>", initiated.netId)
        val snap = controller.status(initiated.netId)
        assertTrue(snap.capabilities.supported)
        assertEquals(28, snap.capabilities.sdkInt)
        assertTrue(snap.connected)
        assertNull(snap.connectedSsid)
        assertEquals(initiated.netId, snap.connectedNetId)
        assertEquals(0, platform.activeMonitors)
    }

    @Test fun android10UsesNetworkSuggestionsSupportsCorrectedRetriesAndTargetedForget() {
        val secret = "Wpa3SecretPass!29"
        val logs = mutableListOf<String>()
        val platform = FakeWifiSetupPlatform(sdkInt = 29)
        val controller = WifiSetupController(platform, logInfo = { logs += it })

        // Forget before any session-owned suggestion is refused.
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(null))
        assertTrue(platform.removedSuggestionIdentities.isEmpty())

        // 1. Add working network A (WPA3).
        val joinedA = controller.join(WifiJoinRequest("Home_A", WifiSecurity.WPA3, secret, hidden = true))
        assertEquals(WifiJoinOutcome.Initiated(netId = null, added = true, mode = WifiJoinMode.SUGGESTION), joinedA)
        assertTrue(platform.addedRequests.isEmpty())
        assertTrue(platform.enabledNetIds.isEmpty())
        assertEquals(0, platform.activeMonitors)
        assertEquals(secret, platform.activeSuggestions[WifiSuggestionIdentity("Home_A", WifiSecurity.WPA3)]?.password)
        assertTrue(logs.none { it.contains(secret) })

        // 2. Retry same (ssid, security) after a password typo: Android 10 returns DUPLICATE
        // because equals() ignores passwords; controller removes only that identity, re-adds the
        // corrected credentials, and retains ownership so /forget still works.
        val typo = controller.join(WifiJoinRequest("Home_B", WifiSecurity.WPA2, "wrong-pass-1"))
        assertEquals(WifiJoinOutcome.Initiated(netId = null, added = true, mode = WifiJoinMode.SUGGESTION), typo)
        val corrected = controller.join(WifiJoinRequest("Home_B", WifiSecurity.WPA2, "corrected-pass-2"))
        assertEquals(WifiJoinOutcome.Initiated(netId = null, added = true, mode = WifiJoinMode.SUGGESTION), corrected)
        assertEquals(
            "Corrected retry must replace stale credentials for Home_B",
            "corrected-pass-2",
            platform.activeSuggestions[WifiSuggestionIdentity("Home_B", WifiSecurity.WPA2)]?.password,
        )
        assertEquals(
            "Targeted retry removal must touch only Home_B",
            listOf(WifiSuggestionIdentity("Home_B", WifiSecurity.WPA2)),
            platform.removedSuggestionIdentities,
        )

        // Passing a legacy integer net_id to forget on Android 10 is refused.
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(0))

        // 3a. Transient failure during forget must preserve ownership so retry succeeds (never 403).
        platform.removeSuggestionResult = false
        assertEquals(WifiForgetOutcome.FAILED, controller.forget(null))
        assertTrue(WifiSuggestionIdentity("Home_B", WifiSecurity.WPA2) in platform.activeSuggestions)
        platform.removeSuggestionResult = true

        // 3b. Retry forget removes ONLY Home_B and leaves working Home_A intact!
        assertEquals(WifiForgetOutcome.REMOVED, controller.forget(null))
        assertFalse(WifiSuggestionIdentity("Home_B", WifiSecurity.WPA2) in platform.activeSuggestions)
        assertTrue(
            "Forgetting Home_B must never erase working Home_A",
            WifiSuggestionIdentity("Home_A", WifiSecurity.WPA3) in platform.activeSuggestions,
        )
        // Second forget is refused as NOT_OWNED.
        assertEquals(WifiForgetOutcome.NOT_OWNED, controller.forget(null))

        // 3c. Duplicate retry whose removal succeeds but follow-up add fails must release stale ownership.
        assertEquals(
            WifiJoinOutcome.Initiated(netId = null, added = true, mode = WifiJoinMode.SUGGESTION),
            controller.join(WifiJoinRequest("Home_C", WifiSecurity.WPA2, "pass-c-1")),
        )
        var retryAttempt = 0
        platform.addSuggestionOverride = { req ->
            retryAttempt++
            if (retryAttempt == 1) WifiSuggestionOutcome.DUPLICATE else WifiSuggestionOutcome.FAILED
        }
        assertEquals(
            WifiJoinOutcome.Failed("add_network_failed"),
            controller.join(WifiJoinRequest("Home_C", WifiSecurity.WPA2, "pass-c-2")),
        )
        platform.addSuggestionOverride = null
        assertFalse(WifiSuggestionIdentity("Home_C", WifiSecurity.WPA2) in platform.activeSuggestions)
        assertEquals(
            "Successful duplicate removal + failed re-add must not leave stale session ownership",
            WifiForgetOutcome.NOT_OWNED,
            controller.forget(null),
        )

        // 3d. A concurrent join during an in-flight forget is rejected as Busy so forget cannot erase a retry.
        assertEquals(
            WifiJoinOutcome.Initiated(netId = null, added = true, mode = WifiJoinMode.SUGGESTION),
            controller.join(WifiJoinRequest("Home_D", WifiSecurity.WPA2, "pass-d-1")),
        )
        var nestedJoinOutcome: WifiJoinOutcome? = null
        platform.removeSuggestionOverride = { id ->
            nestedJoinOutcome = controller.join(WifiJoinRequest("Home_D", WifiSecurity.WPA2, "pass-d-2"))
            platform.activeSuggestions.remove(id)
            true
        }
        assertEquals(WifiForgetOutcome.REMOVED, controller.forget(null))
        platform.removeSuggestionOverride = null
        assertEquals(WifiJoinOutcome.Busy, nestedJoinOutcome)

        // 4. OWE open network works cleanly.
        assertEquals(
            WifiJoinOutcome.Initiated(netId = null, added = true, mode = WifiJoinMode.SUGGESTION),
            controller.join(WifiJoinRequest("Cafe_OWE", WifiSecurity.OWE, "")),
        )

        // 5. Disallowed suggestions surface distinct error code without removing any existing network.
        val removalsBeforeDisallowed = platform.removedSuggestionIdentities.size
        platform.addSuggestionResult = WifiSuggestionOutcome.APP_DISALLOWED
        assertEquals(
            WifiJoinOutcome.Failed("suggestions_disallowed"),
            controller.join(WifiJoinRequest("Denied", WifiSecurity.WPA2, "password123")),
        )
        assertEquals(removalsBeforeDisallowed, platform.removedSuggestionIdentities.size)

        // 6. Disabled Wi-Fi when setWifiEnabled returns false (targetSdk>=29) fails fast with wifi_enable_failed.
        platform.wifiEnabled = false
        platform.setWifiEnabledResult = false
        assertEquals(
            WifiJoinOutcome.Failed("wifi_enable_failed"),
            controller.join(WifiJoinRequest("OffNet", WifiSecurity.OPEN, "")),
        )
    }

    @Test fun android10CloseDuringInFlightJoinRemovesOnlyAddedSuggestion() {
        val platform = FakeWifiSetupPlatform(sdkInt = 29)
        platform.activeSuggestions[WifiSuggestionIdentity("Working_A", WifiSecurity.WPA2)] =
            WifiJoinRequest("Working_A", WifiSecurity.WPA2, "existing-pass")
        lateinit var controller: WifiSetupController
        platform.addSuggestionOverride = { req ->
            platform.activeSuggestions[WifiSuggestionIdentity(req.ssid, req.security)] = req
            controller.close()
            WifiSuggestionOutcome.SUCCESS
        }
        controller = WifiSetupController(platform)
        assertEquals(
            WifiJoinOutcome.Failed("closed"),
            controller.join(WifiJoinRequest("New_B", WifiSecurity.WPA2, "password123")),
        )
        assertEquals(listOf(WifiSuggestionIdentity("New_B", WifiSecurity.WPA2)), platform.removedSuggestionIdentities)
        assertTrue(
            "In-flight close cleanup must leave Working_A untouched",
            WifiSuggestionIdentity("Working_A", WifiSecurity.WPA2) in platform.activeSuggestions,
        )
        assertEquals(
            WifiJoinOutcome.Failed("closed"),
            controller.join(WifiJoinRequest("New_B", WifiSecurity.OPEN, "")),
        )
    }
}
