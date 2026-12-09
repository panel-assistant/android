package io.panelassistant.android

import android.net.wifi.WifiManager
import android.provider.Settings
import io.panelassistant.android.control.AppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSettingsRouteTest {

    @Test
    fun wifiSettingsOpenFirst() {
        val started = mutableListOf<String>()
        assertEquals(Settings.ACTION_WIFI_SETTINGS, NetworkSettingsRoute.open { started += it })
        assertEquals(listOf(Settings.ACTION_WIFI_SETTINGS), started)
    }

    @Test
    fun aRomWithoutAWifiPageGetsTheNetworkPage() {
        val tried = mutableListOf<String>()
        val opened = NetworkSettingsRoute.open { action ->
            tried += action
            if (action == Settings.ACTION_WIFI_SETTINGS) throw android.content.ActivityNotFoundException()
        }
        assertEquals(Settings.ACTION_WIRELESS_SETTINGS, opened)
        assertEquals(listOf(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS), tried)
    }

    @Test
    fun aKioskThatRefusesBothLeavesTheScreenAsItWas() {
        assertNull(NetworkSettingsRoute.open { throw SecurityException("lock task") })
    }

    @Test
    fun theRadioStateComesFromWifiManager() {
        assertEquals(WifiRadio.ON, NetworkSettingsRoute.wifiRadio(WifiManager.WIFI_STATE_ENABLED))
        assertEquals(WifiRadio.STARTING, NetworkSettingsRoute.wifiRadio(WifiManager.WIFI_STATE_ENABLING))
        assertEquals(WifiRadio.OFF, NetworkSettingsRoute.wifiRadio(WifiManager.WIFI_STATE_DISABLED))
        assertEquals(WifiRadio.OFF, NetworkSettingsRoute.wifiRadio(WifiManager.WIFI_STATE_DISABLING))
        assertEquals(WifiRadio.ABSENT, NetworkSettingsRoute.wifiRadio(WifiManager.WIFI_STATE_UNKNOWN))
    }

    @Test
    fun anOffRadioIsTurnedOnByWhateverThisAndroidAllows() {
        val route = NetworkSettingsRoute::turnOnRoute
        assertEquals(NetworkSettingsRoute.TurnOn.WIFI_MANAGER, route(WifiRadio.OFF, 27) { error("root is not asked below Android 10") })
        assertEquals(NetworkSettingsRoute.TurnOn.ROOT, route(WifiRadio.OFF, 30) { true })
        assertEquals(NetworkSettingsRoute.TurnOn.SETTINGS_SWITCH, route(WifiRadio.OFF, 30) { false })
        for (radio in listOf(WifiRadio.ON, WifiRadio.STARTING, WifiRadio.ABSENT)) {
            assertEquals(NetworkSettingsRoute.TurnOn.NOT_NEEDED, route(radio, 27) { true })
        }
    }

    @Test
    fun aLockedKioskLeavesTheSettingsPageUpUntilTheVisitEnds() {
        var kioskReclaimsDuringStart = true
        val opened = NetworkSettingsRoute.visit { kioskReclaimsDuringStart = shouldKioskReturnToDashboard(AppState.BG, KioskAdminUi.isVisible()) }
        assertEquals(Settings.ACTION_WIFI_SETTINGS, opened)
        assertFalse("the owner is published before the page starts", kioskReclaimsDuringStart)
        assertTrue(NetworkSettingsRoute.visiting)
        assertFalse("the user can stay in settings to join", shouldKioskReturnToDashboard(AppState.BG, KioskAdminUi.isVisible()))

        NetworkSettingsRoute.visitEnded()
        assertFalse(NetworkSettingsRoute.visiting)
        assertTrue("once the visit ends the lock holds again", shouldKioskReturnToDashboard(AppState.BG, KioskAdminUi.isVisible()))

        assertNull(NetworkSettingsRoute.visit { throw SecurityException("kiosk owner refused") })
        assertFalse("a page that never opened leaves no exemption behind", NetworkSettingsRoute.visiting)
        assertTrue(shouldKioskReturnToDashboard(AppState.BG, KioskAdminUi.isVisible()))
    }
}
