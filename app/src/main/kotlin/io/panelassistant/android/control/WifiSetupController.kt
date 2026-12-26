package io.panelassistant.android.control

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Wi-Fi security modes understood by scan and join flows. */
internal enum class WifiSecurity(val wireValue: String) {
    OPEN("open"),
    WPA2("wpa2"),
    WPA3("wpa3"),
    OWE("owe"),
    UNSUPPORTED("unsupported"),
    ;

    companion object {
        fun parse(raw: String?): WifiSecurity? = entries.firstOrNull { it.wireValue == raw }
    }
}

internal data class WifiScannedNetwork(
    val ssid: String,
    val rssiDbm: Int,
    val security: WifiSecurity,
)

internal data class WifiRawScanEntry(
    val ssid: String?,
    val rssiDbm: Int,
    val capabilities: String?,
)

/**
 * Validated join input. Intentionally NOT a data class so [toString] never exposes [password].
 */
internal class WifiJoinRequest(
    val ssid: String,
    val security: WifiSecurity,
    val password: String,
    val hidden: Boolean = false,
) {
    override fun toString(): String =
        "WifiJoinRequest(ssid=$ssid, security=${security.wireValue}, hidden=$hidden)"
}

internal data class WifiCapabilities(
    val supported: Boolean,
    val sdkInt: Int,
    val securities: List<WifiSecurity>,
    val hiddenSupported: Boolean,
)

internal data class WifiScanResult(
    val ok: Boolean,
    val networks: List<WifiScannedNetwork>,
    val scanRestricted: Boolean,
)

internal data class WifiConnectionObservation(
    val wifiEnabled: Boolean,
    val supplicantState: String,
    val rawSsid: String?,
    val networkId: Int?,
)

internal data class WifiStatusSnapshot(
    val capabilities: WifiCapabilities,
    val wifiEnabled: Boolean,
    val connected: Boolean,
    val connectedSsid: String?,
    val connectedNetId: Int?,
    val supplicantState: String,
    val wrongPassword: Boolean,
)

internal enum class WifiJoinMode(val wireValue: String) {
    LEGACY("legacy"),
    SUGGESTION("suggestion"),
}

internal enum class WifiSuggestionOutcome {
    SUCCESS,
    DUPLICATE,
    APP_DISALLOWED,
    FAILED,
}

/**
 * Non-secret Android 10 suggestion identity. Android 10's `WifiNetworkSuggestion.equals()`
 * matches on `(SSID, BSSID, allowedKeyManagement, interaction flags)` and ignores passphrases,
 * so storing only `(ssid, security)` lets `/forget` and typo retries target a single network
 * without ever retaining Wi-Fi passwords in memory.
 */
internal data class WifiSuggestionIdentity(
    val ssid: String,
    val security: WifiSecurity,
)

internal sealed class WifiJoinOutcome {
    data class Initiated(
        val netId: Int?,
        val added: Boolean,
        val mode: WifiJoinMode = WifiJoinMode.LEGACY,
    ) : WifiJoinOutcome()
    data class Invalid(val code: String) : WifiJoinOutcome()
    data object Unsupported : WifiJoinOutcome()
    data object UnsupportedSecurity : WifiJoinOutcome()
    data object Busy : WifiJoinOutcome()
    data class Failed(val code: String) : WifiJoinOutcome()
}

internal enum class WifiForgetOutcome {
    REMOVED,
    NOT_OWNED,
    UNSUPPORTED,
    FAILED,
}

/** Platform boundary for Wi-Fi scan/join operations; real Android impl uses [WifiManager]. */
internal interface WifiSetupPlatform {
    val sdkInt: Int
    fun isWifiEnabled(): Boolean
    fun setWifiEnabled(enabled: Boolean): Boolean
    fun isLocationEnabled(): Boolean
    fun startScan(): Boolean
    /** Throws [SecurityException] when scan results are permission-restricted. */
    fun scanResults(): List<WifiRawScanEntry>
    fun configuredNetworkIds(): Set<Int>?
    /** Returns the created network ID (>= 0), or -1 on failure. Never persists or logs password. */
    fun addLegacyNetwork(request: WifiJoinRequest): Int
    fun enableAndReconnect(netId: Int): Boolean
    fun removeNetwork(netId: Int): Boolean
    /** Android 10 (API 29) suggestion API; password stays strictly local to this call. */
    fun addNetworkSuggestion(request: WifiJoinRequest): WifiSuggestionOutcome
    /** Removes only the suggestion matching [identity] (non-secret SSID + security) on Android 10. */
    fun removeNetworkSuggestion(identity: WifiSuggestionIdentity): Boolean
    fun connectionObservation(): WifiConnectionObservation
    /** Register a receiver for authentication failures; returns an idempotent close handle. */
    fun startAuthErrorMonitor(onAuthError: () -> Unit): Closeable
    /** Schedule a one-shot timeout callback so an auth monitor expires even without status polling. */
    fun scheduleMonitorExpiry(delayMs: Long, onExpire: () -> Unit): Closeable
}

/**
 * Loopback-only Wi-Fi scan and join controller.
 *
 * Passwords stay strictly ephemeral in the local call frame of [join] and are never logged, stored
 * in app state/config/database, or returned by any API.
 *
 * Supports Android 8–9 (API 26–28) via [WifiManager.addNetwork] and Android 10 (API 29) via
 * [WifiManager.addNetworkSuggestions] (targeting only the session's non-secret `(ssid, security)`
 * identity on retry or forget so credentials are never retained in memory and other suggestions
 * remain untouched).
 */
internal class WifiSetupController(
    private val platform: WifiSetupPlatform,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val logInfo: (String) -> Unit = { Log.i(TAG, it) },
) : Closeable {

    private class ActiveJoinSession(
        val mode: WifiJoinMode,
        val netId: Int?,
        val addedNetId: Int?,
        val suggestionIdentity: WifiSuggestionIdentity?,
        val startedAtMs: Long,
        @Volatile var authFailed: Boolean = false,
        var monitor: Closeable? = null,
        var expiryTask: Closeable? = null,
    )

    private val stateLock = Any()
    private var closed = false
    private var mutationInProgress = false
    private var activeSession: ActiveJoinSession? = null

    fun capabilities(): WifiCapabilities = capabilitiesForSdk(platform.sdkInt)

    fun scan(): WifiScanResult {
        if (!capabilities().supported) {
            return WifiScanResult(ok = false, networks = emptyList(), scanRestricted = false)
        }
        if (!platform.isWifiEnabled()) {
            runCatching { platform.setWifiEnabled(true) }
        }
        runCatching { platform.startScan() }
        val raw = try {
            platform.scanResults()
        } catch (_: SecurityException) {
            return WifiScanResult(ok = true, networks = emptyList(), scanRestricted = true)
        }
        val normalized = normalizeScanResults(raw)
        val restricted = normalized.isEmpty() && !runCatching { platform.isLocationEnabled() }.getOrDefault(false)
        return WifiScanResult(ok = true, networks = normalized, scanRestricted = restricted)
    }

    fun join(request: WifiJoinRequest): WifiJoinOutcome {
        val caps = capabilities()
        if (!caps.supported) return WifiJoinOutcome.Unsupported
        val validationError = validateJoinRequest(request, caps)
        if (validationError != null) return validationError

        val priorMonitor: Closeable?
        val priorExpiry: Closeable?
        synchronized(stateLock) {
            if (closed) return WifiJoinOutcome.Failed("closed")
            if (mutationInProgress) return WifiJoinOutcome.Busy
            mutationInProgress = true
            priorMonitor = activeSession?.monitor
            priorExpiry = activeSession?.expiryTask
            activeSession?.monitor = null
            activeSession?.expiryTask = null
        }
        runCatching { priorExpiry?.close() }
        runCatching { priorMonitor?.close() }

        try {
            if (!ensureWifiEnabled()) {
                return WifiJoinOutcome.Failed("wifi_enable_failed")
            }
            if (synchronized(stateLock) { closed }) {
                return WifiJoinOutcome.Failed("closed")
            }
            if (caps.sdkInt == ANDROID_10_SDK) {
                return joinWithSuggestion(request)
            }
            val preExistingIds = runCatching { platform.configuredNetworkIds() }.getOrNull()
            val netId = runCatching { platform.addLegacyNetwork(request) }.getOrDefault(-1)
            if (netId < 0) {
                return WifiJoinOutcome.Failed("add_network_failed")
            }
            // Only mark as session-owned when pre-existing IDs were readable and did not contain netId.
            val added = preExistingIds != null && netId !in preExistingIds

            // If close() arrived during addLegacyNetwork, abort before arming or enabling and remove the newly added ID.
            if (synchronized(stateLock) { closed }) {
                if (added) runCatching { platform.removeNetwork(netId) }
                return WifiJoinOutcome.Failed("closed")
            }

            // Arm the auth-error monitor only right before enableAndReconnect so any live
            // ERROR_AUTHENTICATING broadcast from a prior network during Wi-Fi enable or
            // addLegacyNetwork can never latch onto the new join.
            var authFailedEarly = false
            val sessionRef = arrayOfNulls<ActiveJoinSession>(1)
            val monitor = runCatching {
                platform.startAuthErrorMonitor {
                    synchronized(stateLock) {
                        val current = sessionRef[0]
                        if (current != null) current.authFailed = true else authFailedEarly = true
                    }
                }
            }.getOrNull()

            val enabled = runCatching { platform.enableAndReconnect(netId) }.getOrDefault(false)
            if (!enabled) {
                if (added) runCatching { platform.removeNetwork(netId) }
                runCatching { monitor?.close() }
                return WifiJoinOutcome.Failed("enable_network_failed")
            }

            var closedDuringJoin = false
            var installedSession: ActiveJoinSession? = null
            synchronized(stateLock) {
                if (closed) {
                    closedDuringJoin = true
                } else {
                    val session = ActiveJoinSession(
                        mode = WifiJoinMode.LEGACY,
                        netId = netId,
                        addedNetId = if (added) netId else null,
                        suggestionIdentity = null,
                        startedAtMs = nowMs(),
                        authFailed = authFailedEarly,
                        monitor = monitor,
                    )
                    sessionRef[0] = session
                    activeSession = session
                    installedSession = session
                }
            }
            if (closedDuringJoin) {
                if (added) runCatching { platform.removeNetwork(netId) }
                runCatching { monitor?.close() }
                return WifiJoinOutcome.Failed("closed")
            }
            val session = installedSession
            if (session != null && monitor != null) {
                val expiry = runCatching {
                    platform.scheduleMonitorExpiry(AUTH_MONITOR_TTL_MS) {
                        val expiredMonitor = synchronized(stateLock) {
                            if (activeSession === session) {
                                val m = session.monitor
                                session.monitor = null
                                session.expiryTask = null
                                m
                            } else null
                        }
                        runCatching { expiredMonitor?.close() }
                    }
                }.getOrNull()
                var cancelLateExpiry = false
                synchronized(stateLock) {
                    if (activeSession === session && session.monitor != null && !closed) {
                        session.expiryTask = expiry
                    } else {
                        cancelLateExpiry = true
                    }
                }
                if (cancelLateExpiry) runCatching { expiry?.close() }
            }
            logInfo("wifi setup: join initiated netId=$netId added=$added security=${request.security.wireValue}")
            return WifiJoinOutcome.Initiated(netId = netId, added = added)
        } finally {
            synchronized(stateLock) { mutationInProgress = false }
        }
    }

    private fun joinWithSuggestion(request: WifiJoinRequest): WifiJoinOutcome {
        val identity = WifiSuggestionIdentity(ssid = request.ssid, security = request.security)
        var outcome = runCatching { platform.addNetworkSuggestion(request) }
            .getOrDefault(WifiSuggestionOutcome.FAILED)
        if (outcome == WifiSuggestionOutcome.DUPLICATE) {
            if (synchronized(stateLock) { closed }) {
                return WifiJoinOutcome.Failed("closed")
            }
            // Android 10 WifiNetworkSuggestion.equals ignores passwords, so retrying the same
            // (ssid, security) with a corrected passphrase returns DUPLICATE until the prior
            // suggestion for that identity is removed first. Tie ownership release to removal.
            val removed = runCatching { platform.removeNetworkSuggestion(identity) }.getOrDefault(false)
            if (removed) {
                synchronized(stateLock) {
                    if (activeSession?.mode == WifiJoinMode.SUGGESTION &&
                        activeSession?.suggestionIdentity == identity
                    ) {
                        activeSession = null
                    }
                }
            }
            outcome = runCatching { platform.addNetworkSuggestion(request) }
                .getOrDefault(WifiSuggestionOutcome.FAILED)
        }
        when (outcome) {
            WifiSuggestionOutcome.APP_DISALLOWED -> return WifiJoinOutcome.Failed("suggestions_disallowed")
            WifiSuggestionOutcome.DUPLICATE,
            WifiSuggestionOutcome.FAILED,
            -> return WifiJoinOutcome.Failed("add_network_failed")
            WifiSuggestionOutcome.SUCCESS -> Unit
        }
        var closedDuringJoin = false
        synchronized(stateLock) {
            if (closed) {
                closedDuringJoin = true
            } else {
                activeSession = ActiveJoinSession(
                    mode = WifiJoinMode.SUGGESTION,
                    netId = null,
                    addedNetId = null,
                    suggestionIdentity = identity,
                    startedAtMs = nowMs(),
                )
            }
        }
        if (closedDuringJoin) {
            runCatching { platform.removeNetworkSuggestion(identity) }
            return WifiJoinOutcome.Failed("closed")
        }
        logInfo("wifi setup: suggestion initiated added=true security=${request.security.wireValue}")
        return WifiJoinOutcome.Initiated(netId = null, added = true, mode = WifiJoinMode.SUGGESTION)
    }

    fun status(requestedNetId: Int? = null): WifiStatusSnapshot {
        val caps = capabilities()
        val obs = runCatching { platform.connectionObservation() }.getOrElse {
            WifiConnectionObservation(
                wifiEnabled = false,
                supplicantState = "UNKNOWN",
                rawSsid = null,
                networkId = null,
            )
        }
        val connected = obs.wifiEnabled && obs.supplicantState == "COMPLETED"
        val connectedNetId = obs.networkId?.takeIf { it >= 0 }
        val connectedSsid = if (connected) unquoteConnectedSsid(obs.rawSsid) else null

        var wrongPassword = false
        var monitorToClose: Closeable? = null
        var expiryToClose: Closeable? = null
        synchronized(stateLock) {
            val session = activeSession
            if (session != null) {
                val joinedTarget = connected && session.netId != null && connectedNetId == session.netId
                if (joinedTarget) {
                    session.authFailed = false
                }
                val matchesTarget = requestedNetId == null || (session.netId != null && session.netId == requestedNetId)
                if (matchesTarget && session.authFailed) {
                    wrongPassword = true
                }
                val expired = nowMs() - session.startedAtMs >= AUTH_MONITOR_TTL_MS
                if (joinedTarget || expired) {
                    monitorToClose = session.monitor
                    expiryToClose = session.expiryTask
                    session.monitor = null
                    session.expiryTask = null
                }
            }
        }
        runCatching { expiryToClose?.close() }
        runCatching { monitorToClose?.close() }

        return WifiStatusSnapshot(
            capabilities = caps,
            wifiEnabled = obs.wifiEnabled,
            connected = connected,
            connectedSsid = connectedSsid,
            connectedNetId = if (connected) connectedNetId else null,
            supplicantState = obs.supplicantState,
            wrongPassword = wrongPassword,
        )
    }

    fun forget(netId: Int?): WifiForgetOutcome {
        val caps = capabilities()
        if (!caps.supported) return WifiForgetOutcome.UNSUPPORTED
        if (caps.sdkInt == ANDROID_10_SDK) {
            if (netId != null) return WifiForgetOutcome.NOT_OWNED
            val session: ActiveJoinSession
            val identity: WifiSuggestionIdentity
            synchronized(stateLock) {
                if (mutationInProgress) return WifiForgetOutcome.FAILED
                val current = activeSession
                val ownedIdentity = current?.suggestionIdentity
                if (current == null || current.mode != WifiJoinMode.SUGGESTION || ownedIdentity == null) {
                    return WifiForgetOutcome.NOT_OWNED
                }
                mutationInProgress = true
                session = current
                identity = ownedIdentity
            }
            val removed = try {
                runCatching { platform.removeNetworkSuggestion(identity) }.getOrDefault(false)
            } finally {
                synchronized(stateLock) { mutationInProgress = false }
            }
            if (removed) {
                synchronized(stateLock) {
                    if (activeSession === session) {
                        activeSession = null
                    }
                }
            }
            logInfo("wifi setup: forget added suggestion removed=$removed security=${identity.security.wireValue}")
            return if (removed) WifiForgetOutcome.REMOVED else WifiForgetOutcome.FAILED
        }
        if (netId == null || netId < 0) return WifiForgetOutcome.NOT_OWNED
        val session: ActiveJoinSession
        synchronized(stateLock) {
            if (mutationInProgress) return WifiForgetOutcome.FAILED
            val current = activeSession
            if (current == null || current.mode != WifiJoinMode.LEGACY || current.addedNetId != netId) {
                return WifiForgetOutcome.NOT_OWNED
            }
            mutationInProgress = true
            session = current
        }
        val removed = try {
            runCatching { platform.removeNetwork(netId) }.getOrDefault(false)
        } finally {
            synchronized(stateLock) { mutationInProgress = false }
        }
        var monitorToClose: Closeable? = null
        var expiryToClose: Closeable? = null
        if (removed) {
            synchronized(stateLock) {
                if (activeSession === session) {
                    monitorToClose = session.monitor
                    expiryToClose = session.expiryTask
                    session.monitor = null
                    session.expiryTask = null
                    activeSession = null
                }
            }
            runCatching { expiryToClose?.close() }
            runCatching { monitorToClose?.close() }
        }
        logInfo("wifi setup: forget added netId=$netId removed=$removed")
        return if (removed) WifiForgetOutcome.REMOVED else WifiForgetOutcome.FAILED
    }

    override fun close() {
        val monitorToClose: Closeable?
        val expiryToClose: Closeable?
        synchronized(stateLock) {
            closed = true
            monitorToClose = activeSession?.monitor
            expiryToClose = activeSession?.expiryTask
            activeSession?.monitor = null
            activeSession?.expiryTask = null
            activeSession = null
        }
        runCatching { expiryToClose?.close() }
        runCatching { monitorToClose?.close() }
    }

    private fun ensureWifiEnabled(): Boolean {
        if (runCatching { platform.isWifiEnabled() }.getOrDefault(false)) return true
        val requested = runCatching { platform.setWifiEnabled(true) }.getOrDefault(false)
        if (!requested && !runCatching { platform.isWifiEnabled() }.getOrDefault(false)) return false
        val deadline = nowMs() + WIFI_ENABLE_TIMEOUT_MS
        while (nowMs() < deadline) {
            if (runCatching { platform.isWifiEnabled() }.getOrDefault(false)) return true
            sleepMs(WIFI_ENABLE_POLL_MS)
        }
        return runCatching { platform.isWifiEnabled() }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "ha-paneld"
        internal const val MIN_LEGACY_WIFI_SDK = 26
        internal const val MAX_LEGACY_WIFI_SDK = 28
        internal const val ANDROID_10_SDK = 29
        internal const val MAX_SSID_UTF8_BYTES = 32
        internal const val MIN_PASSPHRASE_LENGTH = 8
        internal const val MAX_PASSPHRASE_LENGTH = 63
        internal const val WIFI_ENABLE_TIMEOUT_MS = 5_000L
        internal const val WIFI_ENABLE_POLL_MS = 200L
        internal const val AUTH_MONITOR_TTL_MS = 60_000L

        private val WPA_PSK_PATTERN = Regex("""WPA2?-PSK|RSN-PSK|\bPSK\b""", RegexOption.IGNORE_CASE)
        private val SAE_PATTERN = Regex("""\bSAE\b""", RegexOption.IGNORE_CASE)
        private val OWE_PATTERN = Regex("""\bOWE\b""", RegexOption.IGNORE_CASE)
        private val UNSUPPORTED_PATTERN = Regex("""\bEAP\b|\bWEP\b""", RegexOption.IGNORE_CASE)

        fun android(context: Context): WifiSetupController =
            WifiSetupController(AndroidWifiSetupPlatform(context.applicationContext ?: context))

        fun capabilitiesForSdk(sdkInt: Int): WifiCapabilities = when {
            sdkInt in MIN_LEGACY_WIFI_SDK..MAX_LEGACY_WIFI_SDK -> WifiCapabilities(
                supported = true,
                sdkInt = sdkInt,
                securities = listOf(WifiSecurity.OPEN, WifiSecurity.WPA2),
                hiddenSupported = true,
            )
            sdkInt == ANDROID_10_SDK -> WifiCapabilities(
                supported = true,
                sdkInt = sdkInt,
                securities = listOf(WifiSecurity.OPEN, WifiSecurity.OWE, WifiSecurity.WPA2, WifiSecurity.WPA3),
                hiddenSupported = true,
            )
            else -> WifiCapabilities(
                supported = false,
                sdkInt = sdkInt,
                securities = emptyList(),
                hiddenSupported = false,
            )
        }

        fun classifyScanCapabilities(capabilities: String?): WifiSecurity {
            val flags = capabilities.orEmpty()
            return when {
                WPA_PSK_PATTERN.containsMatchIn(flags) -> WifiSecurity.WPA2
                SAE_PATTERN.containsMatchIn(flags) -> WifiSecurity.WPA3
                OWE_PATTERN.containsMatchIn(flags) -> WifiSecurity.OWE
                UNSUPPORTED_PATTERN.containsMatchIn(flags) -> WifiSecurity.UNSUPPORTED
                else -> WifiSecurity.OPEN
            }
        }

        fun normalizeScanResults(raw: List<WifiRawScanEntry>): List<WifiScannedNetwork> {
            val bySsid = linkedMapOf<String, WifiScannedNetwork>()
            for (entry in raw) {
                // Preserve exact SSID bytes including leading or trailing spaces.
                val ssid = entry.ssid.orEmpty()
                if (ssid.isEmpty() || ssid.toByteArray(Charsets.UTF_8).size > MAX_SSID_UTF8_BYTES) continue
                if (ssid.any { it.code < 0x20 || it.code == 0x7F }) continue
                val security = classifyScanCapabilities(entry.capabilities)
                val existing = bySsid[ssid]
                if (existing == null) {
                    bySsid[ssid] = WifiScannedNetwork(ssid = ssid, rssiDbm = entry.rssiDbm, security = security)
                } else {
                    val bestRssi = maxOf(existing.rssiDbm, entry.rssiDbm)
                    val bestSecurity = if (existing.security == WifiSecurity.WPA3 && security == WifiSecurity.WPA2) {
                        WifiSecurity.WPA2
                    } else {
                        existing.security
                    }
                    bySsid[ssid] = WifiScannedNetwork(ssid = ssid, rssiDbm = bestRssi, security = bestSecurity)
                }
            }
            return bySsid.values.sortedWith(compareByDescending<WifiScannedNetwork> { it.rssiDbm }.thenBy { it.ssid })
        }

        fun validateJoinRequest(request: WifiJoinRequest, caps: WifiCapabilities): WifiJoinOutcome? {
            val ssid = request.ssid
            if (ssid.isEmpty() || ssid.toByteArray(Charsets.UTF_8).size > MAX_SSID_UTF8_BYTES) {
                return WifiJoinOutcome.Invalid("invalid_ssid")
            }
            if (ssid.any { it.code < 0x20 || it.code == 0x7F }) {
                return WifiJoinOutcome.Invalid("invalid_ssid")
            }
            if (request.security == WifiSecurity.UNSUPPORTED || request.security !in caps.securities) {
                return WifiJoinOutcome.UnsupportedSecurity
            }
            if (request.hidden && !caps.hiddenSupported) {
                return WifiJoinOutcome.Invalid("hidden_unsupported")
            }
            val password = request.password
            if (request.security == WifiSecurity.OPEN || request.security == WifiSecurity.OWE) {
                if (password.isNotEmpty()) return WifiJoinOutcome.Invalid("invalid_password")
            } else {
                if (password.length !in MIN_PASSPHRASE_LENGTH..MAX_PASSPHRASE_LENGTH ||
                    password.any { it.code < 0x20 || it.code > 0x7E }
                ) {
                    return WifiJoinOutcome.Invalid("invalid_password")
                }
            }
            return null
        }

        /**
         * Wrap an SSID or ASCII passphrase in enclosing double quotes for Android 8 [WifiConfiguration].
         * Android 8's `WifiConfigStore`/`NativeUtil` strips only the outer enclosing quotes and passes
         * interior characters verbatim, so literal quotes and backslashes must NOT be backslash-escaped.
         */
        fun quoteWpaString(value: String): String = "\"$value\""

        /**
         * Strip only one pair of outer enclosing double quotes from `WifiInfo.getSSID()`,
         * preserving leading/trailing spaces and any interior literal quotes.
         */
        fun unquoteConnectedSsid(raw: String?): String? {
            if (raw.isNullOrEmpty()) return null
            val value = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
                raw.substring(1, raw.length - 1)
            } else {
                raw
            }
            return value.takeIf {
                it.isNotEmpty() &&
                    !it.equals("<unknown ssid>", ignoreCase = true) &&
                    !it.equals("unknown ssid", ignoreCase = true)
            }
        }

        @Suppress("DEPRECATION")
        fun shouldHandleAuthErrorBroadcast(
            isInitialSticky: Boolean,
            action: String?,
            supplicantError: Int,
        ): Boolean = !isInitialSticky &&
            action == WifiManager.SUPPLICANT_STATE_CHANGED_ACTION &&
            supplicantError == WifiManager.ERROR_AUTHENTICATING
    }
}

private class AndroidWifiSetupPlatform(
    private val context: Context,
) : WifiSetupPlatform {

    override val sdkInt: Int get() = Build.VERSION.SDK_INT

    private fun wifiManager(): WifiManager? =
        runCatching { context.getSystemService(Context.WIFI_SERVICE) as? WifiManager }.getOrNull()

    override fun isWifiEnabled(): Boolean =
        runCatching { wifiManager()?.isWifiEnabled == true }.getOrDefault(false)

    @Suppress("DEPRECATION") // Works on Android 8–9 (API 26–28), the only SDKs this controller admits.
    override fun setWifiEnabled(enabled: Boolean): Boolean =
        runCatching { wifiManager()?.setWifiEnabled(enabled) == true }.getOrDefault(false)

    @Suppress("DEPRECATION") // LOCATION_MODE is the API 26–27 fallback; API 28+ uses LocationManager.isLocationEnabled.
    override fun isLocationEnabled(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabled == true
        } else {
            Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF,
            ) != Settings.Secure.LOCATION_MODE_OFF
        }
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    override fun startScan(): Boolean =
        runCatching { wifiManager()?.startScan() == true }.getOrDefault(false)

    @SuppressLint("MissingPermission") // A thrown refusal is reported as restricted; Android may return an empty list instead.
    @Suppress("DEPRECATION")
    override fun scanResults(): List<WifiRawScanEntry> {
        val results = wifiManager()?.scanResults ?: return emptyList()
        return results.map { WifiRawScanEntry(ssid = it.SSID, rssiDbm = it.level, capabilities = it.capabilities) }
    }

    @SuppressLint("MissingPermission") // The caller catches a refusal and then never treats the network as its own.
    @Suppress("DEPRECATION")
    override fun configuredNetworkIds(): Set<Int>? {
        val list = wifiManager()?.configuredNetworks ?: return null
        return list.mapTo(hashSetOf()) { it.networkId }
    }

    @Suppress("DEPRECATION")
    override fun addLegacyNetwork(request: WifiJoinRequest): Int {
        val manager = wifiManager() ?: return -1
        val config = WifiConfiguration().apply {
            SSID = WifiSetupController.quoteWpaString(request.ssid)
            hiddenSSID = request.hidden
            status = WifiConfiguration.Status.ENABLED
            when (request.security) {
                WifiSecurity.OPEN -> {
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                }
                WifiSecurity.WPA2 -> {
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                    preSharedKey = WifiSetupController.quoteWpaString(request.password)
                }
                else -> return -1
            }
        }
        return manager.addNetwork(config)
    }

    @Suppress("DEPRECATION")
    override fun enableAndReconnect(netId: Int): Boolean {
        val manager = wifiManager() ?: return false
        if (!manager.enableNetwork(netId, true)) return false
        manager.reconnect()
        return true
    }

    @Suppress("DEPRECATION")
    override fun removeNetwork(netId: Int): Boolean =
        wifiManager()?.removeNetwork(netId) == true

    override fun addNetworkSuggestion(request: WifiJoinRequest): WifiSuggestionOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return WifiSuggestionOutcome.FAILED
        val manager = wifiManager() ?: return WifiSuggestionOutcome.FAILED
        val suggestion = buildSuggestion(
            ssid = request.ssid,
            security = request.security,
            passphrase = request.password,
            hidden = request.hidden,
        ) ?: return WifiSuggestionOutcome.FAILED
        return when (manager.addNetworkSuggestions(listOf(suggestion))) {
            WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS -> WifiSuggestionOutcome.SUCCESS
            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE -> WifiSuggestionOutcome.DUPLICATE
            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED -> WifiSuggestionOutcome.APP_DISALLOWED
            else -> WifiSuggestionOutcome.FAILED
        }
    }

    override fun removeNetworkSuggestion(identity: WifiSuggestionIdentity): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val manager = wifiManager() ?: return false
        val stub = buildSuggestion(
            ssid = identity.ssid,
            security = identity.security,
            passphrase = SUGGESTION_REMOVAL_PLACEHOLDER,
            hidden = false,
        ) ?: return false
        return manager.removeNetworkSuggestions(listOf(stub)) == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS
    }

    private fun buildSuggestion(
        ssid: String,
        security: WifiSecurity,
        passphrase: String,
        hidden: Boolean,
    ): WifiNetworkSuggestion? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val builder = WifiNetworkSuggestion.Builder()
            .setSsid(ssid)
            .setIsHiddenSsid(hidden)
        when (security) {
            WifiSecurity.OPEN -> Unit
            WifiSecurity.OWE -> builder.setIsEnhancedOpen(true)
            WifiSecurity.WPA2 -> builder.setWpa2Passphrase(passphrase)
            WifiSecurity.WPA3 -> builder.setWpa3Passphrase(passphrase)
            WifiSecurity.UNSUPPORTED -> return null
        }
        return builder.build()
    }

    @Suppress("DEPRECATION")
    override fun connectionObservation(): WifiConnectionObservation {
        val manager = wifiManager() ?: return WifiConnectionObservation(false, "UNKNOWN", null, null)
        val info = manager.connectionInfo
        return WifiConnectionObservation(
            wifiEnabled = manager.isWifiEnabled,
            supplicantState = info?.supplicantState?.name ?: "UNKNOWN",
            rawSsid = info?.ssid,
            networkId = info?.networkId,
        )
    }

    @Suppress("DEPRECATION") // SUPPLICANT_STATE_CHANGED_ACTION / ERROR_AUTHENTICATING are the Android 8–9 auth-error signals.
    override fun startAuthErrorMonitor(onAuthError: () -> Unit): Closeable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val error = intent?.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1) ?: -1
                if (WifiSetupController.shouldHandleAuthErrorBroadcast(isInitialStickyBroadcast, intent?.action, error)) {
                    onAuthError()
                }
            }
        }
        context.registerReceiver(receiver, IntentFilter(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION))
        val closed = AtomicBoolean(false)
        return Closeable {
            if (!closed.compareAndSet(false, true)) return@Closeable
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    override fun scheduleMonitorExpiry(delayMs: Long, onExpire: () -> Unit): Closeable {
        val future: ScheduledFuture<*> = expiryScheduler.schedule(onExpire, delayMs, TimeUnit.MILLISECONDS)
        return Closeable { future.cancel(false) }
    }

    private companion object {
        // Non-secret dummy ASCII passphrase solely to populate allowedKeyManagement when building
        // a targeted Android 10 removal stub (WifiNetworkSuggestion.equals ignores passphrases).
        const val SUGGESTION_REMOVAL_PLACEHOLDER = "00000000"
        val expiryScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "wifi-setup-expiry").apply { isDaemon = true }
        }
    }
}
