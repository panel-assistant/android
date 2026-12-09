package io.panelassistant.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * The waiting-for-network screen's way out: Android's own network settings, opened from a button on the
 * screen, because a panel can have the navigation bar turned off and then has no other route to them.
 *
 * Wi-Fi settings first, the wider network settings page where a ROM has no Wi-Fi page. Each is started
 * rather than resolved first: from Android 11 package visibility can hide an activity that would start.
 */
internal object NetworkSettingsRoute {
    private const val TAG = DashboardActivity.TAG

    val ACTIONS = listOf(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS)

    /** Start the first action that starts; returns it, or null when none did. */
    fun open(start: (String) -> Unit): String? = ACTIONS.firstOrNull { action ->
        runCatching { start(action) }
            .onFailure { Log.w(TAG, "network settings: $action did not start (${it.javaClass.simpleName})") }
            .isSuccess
    }

    /** Opened from [activity], in its own task, so Back and the page's Up arrow return to it. */
    fun open(activity: Activity): String? = visit { action -> activity.startActivity(Intent(action)) }

    private val kioskOwner = Any()

    /** True from a visit's start until [visitEnded]: the dashboard came back, or the network did. */
    @Volatile var visiting = false
        private set

    /** Open the page for the user to join a network. A locked kiosk pulls the dashboard back over any
     *  other app within one poll, so the page counts as an administration surface for the visit. The
     *  owner is published before the start, as the Portal rename's is, so no poll lands in the gap. */
    fun visit(start: (String) -> Unit): String? {
        visiting = true
        KioskAdminUi.setVisible(kioskOwner, true)
        return open(start).also { if (it == null) visitEnded() }
    }

    fun visitEnded() {
        visiting = false
        KioskAdminUi.setVisible(kioskOwner, false)
    }

    fun wifiRadio(context: Context): WifiRadio {
        val wifi = wifiManager(context) ?: return WifiRadio.ABSENT
        return wifiRadio(runCatching { wifi.wifiState }.getOrDefault(WifiManager.WIFI_STATE_UNKNOWN))
    }

    fun wifiRadio(state: Int): WifiRadio = when (state) {
        WifiManager.WIFI_STATE_ENABLED -> WifiRadio.ON
        WifiManager.WIFI_STATE_ENABLING -> WifiRadio.STARTING
        WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_DISABLING -> WifiRadio.OFF
        else -> WifiRadio.ABSENT
    }

    /** Associated or further: the radio found a network it has saved and is joining or has joined it. */
    @Suppress("DEPRECATION") // the supplicant state is not redacted, unlike the SSID the deprecation is about
    fun wifiAssociated(context: Context): Boolean =
        runCatching { wifiManager(context)?.connectionInfo?.supplicantState }.getOrNull() in ASSOCIATED

    private val ASSOCIATED = setOf(
        SupplicantState.ASSOCIATED,
        SupplicantState.FOUR_WAY_HANDSHAKE,
        SupplicantState.GROUP_HANDSHAKE,
        SupplicantState.COMPLETED,
    )

    /** How the button can turn an off radio on: the public call before Android 10, root after it, and
     *  otherwise the switch at the top of the Wi-Fi page it opens. */
    enum class TurnOn { NOT_NEEDED, WIFI_MANAGER, ROOT, SETTINGS_SWITCH }

    fun turnOnRoute(radio: WifiRadio, sdkInt: Int, rootAvailable: () -> Boolean): TurnOn = when {
        radio != WifiRadio.OFF -> TurnOn.NOT_NEEDED
        sdkInt < Build.VERSION_CODES.Q -> TurnOn.WIFI_MANAGER
        rootAvailable() -> TurnOn.ROOT
        else -> TurnOn.SETTINGS_SWITCH
    }

    /** Blocking (root); call off the main thread. Returns the route taken and whether it reported success. */
    @Suppress("DEPRECATION") // setWifiEnabled still works for this app below Android 10, where it is used
    fun turnWifiOn(context: Context): Pair<TurnOn, Boolean> {
        val route = turnOnRoute(wifiRadio(context), Build.VERSION.SDK_INT) {
            runCatching { io.panelassistant.android.control.Su.availableCachedIsolated() }.getOrDefault(false)
        }
        val ok = when (route) {
            TurnOn.WIFI_MANAGER -> runCatching { wifiManager(context)?.setWifiEnabled(true) == true }.getOrDefault(false)
            TurnOn.ROOT -> runCatching { io.panelassistant.android.control.Su.run("svc wifi enable") }.getOrDefault(false)
            TurnOn.NOT_NEEDED, TurnOn.SETTINGS_SWITCH -> false
        }
        if (route != TurnOn.NOT_NEEDED) Log.i(TAG, "network settings: Wi-Fi was off, turn on via ${route.name.lowercase()} ok=$ok")
        return route to ok
    }

    private fun wifiManager(context: Context): WifiManager? =
        runCatching { context.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager }.getOrNull()
}
