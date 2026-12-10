package io.panelassistant.android

import android.net.wifi.WifiManager
import android.provider.Settings
import io.panelassistant.android.control.AppState
import io.panelassistant.android.control.BuiltinDashboard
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

    private fun reclaims() = shouldKioskReturnToDashboard(AppState.BG, KioskAdminUi.isVisible())

    private fun openWifi(owner: Long, check: () -> Unit = {}) =
        NetworkSettingsVisit.visit(owner) { NetworkSettingsRoute.open { check() } }

    @Test
    fun aLockedKioskLeavesTheSettingsPageUpUntilTheVisitEnds() {
        val owner = BuiltinDashboard.acquireActivityOwner()
        try {
            var reclaimsDuringStart = true
            assertEquals(Settings.ACTION_WIFI_SETTINGS, openWifi(owner) { reclaimsDuringStart = reclaims() })
            assertFalse("the owner is published before the page starts", reclaimsDuringStart)
            assertTrue(NetworkSettingsVisit.visiting(owner))
            assertFalse("the user can stay in settings to join", reclaims())

            NetworkSettingsVisit.ended(owner)
            assertFalse(NetworkSettingsVisit.visiting(owner))
            assertTrue("once the visit ends the lock holds again", reclaims())

            assertNull(NetworkSettingsVisit.visit(owner) { NetworkSettingsRoute.open { throw SecurityException("refused") } })
            assertFalse("a page that never opened leaves no exemption behind", NetworkSettingsVisit.visiting(owner))
            assertTrue(reclaims())
        } finally {
            BuiltinDashboard.releaseActivityOwner(owner)
        }
    }

    @Test
    fun aVisitTheDashboardNeverReturnsToEndsWithItsActivity() {
        val gone = BuiltinDashboard.acquireActivityOwner()
        openWifi(gone)
        assertFalse(reclaims())
        BuiltinDashboard.releaseActivityOwner(gone)
        assertFalse("the destroyed activity's visit is over", NetworkSettingsVisit.visiting(gone))
        assertTrue("the kiosk reclaims once the activity that opened settings is gone", reclaims())

        val replaced = BuiltinDashboard.acquireActivityOwner()
        openWifi(replaced)
        val successor = BuiltinDashboard.acquireActivityOwner()
        try {
            assertFalse("a new dashboard activity supersedes the old one's visit", NetworkSettingsVisit.visiting(replaced))
            assertTrue(reclaims())
            BuiltinDashboard.releaseActivityOwner(replaced)
            assertFalse("a stale release does not touch the current owner", NetworkSettingsVisit.visiting(successor))
            openWifi(successor)
            NetworkSettingsVisit.ended(replaced)
            assertTrue("a stale owner cannot end the current visit", NetworkSettingsVisit.visiting(successor))
        } finally {
            BuiltinDashboard.releaseActivityOwner(successor)
        }
        assertTrue(reclaims())
    }

    @Test
    fun aReplacedDashboardCannotStartAnExemption() {
        val replaced = BuiltinDashboard.acquireActivityOwner()
        val live = BuiltinDashboard.acquireActivityOwner()
        try {
            assertEquals("the page still opens from the old screen", Settings.ACTION_WIFI_SETTINGS, openWifi(replaced))
            assertFalse(NetworkSettingsVisit.visiting(replaced))
            assertTrue("no exemption that neither owner's release could end", reclaims())
            BuiltinDashboard.releaseActivityOwner(replaced)
        } finally {
            BuiltinDashboard.releaseActivityOwner(live)
        }
        assertTrue(reclaims())
    }
}
