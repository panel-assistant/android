package io.panelassistant.android.bluetooth

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.SystemClock
import android.test.mock.MockPackageManager
import io.panelassistant.android.Config
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.PanelBleStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import sun.misc.Unsafe

class PanelBluetoothProxyTest {
    @Test fun `the owner switch on a non-su panel opens Android permissions once`() {
        val settings = Config(fakePreferences(mapOf("bluetooth_proxy" to true)).instance)
        withProxy(settings) { proxy, android ->
            proxy.sender.open(true)
            advance(0)
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(0, android.settingsOpens) // persisted intent and a reconnect cannot open settings

            proxy.refresh() // the dispatcher calls this after saving the owner's switch value
            advance(0)
            assertEquals(1, android.settingsOpens)
            advance(15_000)
            assertEquals(1, android.settingsOpens)

            check(settings.commitBluetoothProxy(false))
            proxy.refresh()
            advance(0)
            assertEquals(PanelBleStatus.OFF, proxy.status())
            assertEquals(1, android.settingsOpens)

            check(settings.commitBluetoothProxy(true))
            proxy.refresh()
            advance(0)
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(2, android.settingsOpens)
        }
    }

    @Test fun `Bluetooth opt-in cannot open Android settings while dashboard lock is on`() {
        val settings = Config(fakePreferences(mapOf("bluetooth_proxy" to true, "kiosk_lock" to true)).instance)
        withProxy(settings) { proxy, android ->
            proxy.refresh()
            advance(0)
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(0, android.settingsOpens)
        }
    }

    private fun withProxy(settings: Config, test: (PanelBluetoothProxy, PanelContext) -> Unit) {
        val android = PanelContext()
        SystemClock.beginSensorTest()
        try {
            val proxy = requireNotNull(PanelBluetoothProxy.create(android, settings, canSu = false))
            try { test(proxy, android) } finally {
                proxy.close()
                advance(0)
            }
        } finally {
            SystemClock.endSensorTest()
        }
    }

    private fun advance(millis: Long) = SystemClock.advanceSensorTest(millis)

    private class PanelContext : ContextWrapper(null) {
        private val prefs = fakePreferences().instance
        // The SDK mock constructor throws. Allocate the same test stub used by other caller tests.
        private val features = Unsafe::class.java.getDeclaredField("theUnsafe").run {
            isAccessible = true
            (get(null) as Unsafe).allocateInstance(BleFeatures::class.java) as PackageManager
        }
        var settingsOpens = 0
            private set

        override fun getApplicationContext(): Context = this
        override fun getPackageManager(): PackageManager = features
        override fun getPackageName(): String = "io.panelassistant.android"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getSystemService(name: String): Any? = null
        override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_DENIED
        override fun startActivity(intent: Intent?) { settingsOpens++ }
    }

    private class BleFeatures : MockPackageManager() {
        override fun hasSystemFeature(name: String): Boolean = name == PackageManager.FEATURE_BLUETOOTH_LE
    }
}
