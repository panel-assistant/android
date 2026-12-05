package io.panelassistant.android.bluetooth

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.SystemClock
import android.test.mock.MockPackageManager
import io.panelassistant.android.Config
import io.panelassistant.android.LiveSettingApplyResult
import io.panelassistant.android.applyLiveSetting
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelBleStatus
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import sun.misc.Unsafe

internal class PanelBluetoothProxyTest : PanelRuntimeRig() {
    @Test fun `the owner switch on a non-su panel opens Android permissions once`() {
        val settings = Config(fakePreferences(mapOf("bluetooth_proxy" to true)).instance)
        withProxy(settings) { proxy, android ->
            proxy.sender.open(true)
            advance(0)
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(0, android.settingsOpens) // persisted intent and a reconnect cannot open settings

            proxy.refresh(offerPermissions = true)
            advance(0)
            assertEquals(1, android.settingsOpens)
            advance(15_000)
            assertEquals(1, android.settingsOpens)

            check(settings.commitBluetoothProxy(false))
            proxy.refresh(offerPermissions = true)
            advance(0)
            assertEquals(PanelBleStatus.OFF, proxy.status())
            assertEquals(1, android.settingsOpens)

            check(settings.commitBluetoothProxy(true))
            proxy.refresh(offerPermissions = true)
            advance(0)
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(2, android.settingsOpens)
        }
    }

    @Test fun `Bluetooth opt-in cannot open Android settings while dashboard lock is on`() {
        val settings = Config(fakePreferences(mapOf("bluetooth_proxy" to true, "kiosk_lock" to true)).instance)
        withProxy(settings) { proxy, android ->
            proxy.refresh(offerPermissions = true)
            advance(0)
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(0, android.settingsOpens)
        }
    }

    @Test fun `restore and replay require permissions without bringing up Android settings`() {
        val settings = Config(fakePreferences().instance)
        withProxy(settings) { proxy, android ->
            // The JVM Handler fake delivers on the test's timeline, so carry the dispatcher's
            // callback from its real command worker to that timeline before advancing it.
            val offers = ConcurrentLinkedQueue<Boolean>()
            val runtime = rig(sharedConfig = settings, onBluetoothProxyChanged = { offers.add(it) })
            fun deliverChange() {
                proxy.refresh(offerPermissions = offers.remove())
                advance(0)
            }
            try {
                proxy.sender.open(true)
                val replay = applyLiveSetting(settings, runtime.commands, "bluetooth_proxy", "true", null) {}
                assertEquals(LiveSettingApplyResult.APPLIED, replay.initial)
                deliverChange()
                assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
                assertEquals(0, android.settingsOpens)

                assertEquals(PanelAssistantCommandResult.Applied, submitNative(runtime, "bluetooth_proxy", "off"))
                deliverChange()
                assertEquals(PanelBleStatus.OFF, proxy.status())
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(runtime, "bluetooth_proxy", "on"))
                deliverChange()
                assertEquals(1, android.settingsOpens)
            } finally {
                runtime.close()
            }
        }
    }

    @Test fun `the panel admin shortcut can be tapped on a rooted panel after a background launch was blocked`() {
        val settings = Config(fakePreferences(mapOf("bluetooth_proxy" to true)).instance)
        withProxy(settings, rooted = true) { proxy, android ->
            android.activityVisible = false
            proxy.refresh(offerPermissions = true)
            advance(0)
            assertEquals(0, android.settingsOpens)
            assertTrue(PanelBluetoothProxy.needsPermissionSettings(android, settings))

            android.activityVisible = true
            PanelBluetoothProxy.openPermissionSettings(android, settings)
            assertEquals(1, android.settingsOpens)

            android.permissionsGranted = true
            assertFalse(PanelBluetoothProxy.needsPermissionSettings(android, settings))
            PanelBluetoothProxy.openPermissionSettings(android, settings)
            assertEquals(1, android.settingsOpens)
        }
    }

    @Test fun `first rooted enable preserves a prior Settings denial and offers that Settings path`() {
        val settings = Config(fakePreferences().instance)
        val android = PanelContext()
        android.held += Manifest.permission.ACCESS_FINE_LOCATION
        android.held -= Manifest.permission.ACCESS_FINE_LOCATION
        withProxy(settings, android, rooted = true) { proxy, _ ->
            proxy.sender.open(true)
            advance(0)

            check(settings.commitBluetoothProxy(true))
            proxy.refresh(offerPermissions = true)
            advance(0)

            assertTrue(android.held.isEmpty())
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(1, android.settingsOpens)

            android.held += Manifest.permission.ACCESS_FINE_LOCATION
            advance(5_001)
            assertFalse(PanelBluetoothProxy.needsPermissionSettings(android, settings))

            android.held -= Manifest.permission.ACCESS_FINE_LOCATION
            proxy.sender.disconnect()
            proxy.sender.open(true)
            advance(0)
            assertTrue(android.held.isEmpty())
            assertEquals(PanelBleStatus.PERMISSION_NEEDED, proxy.status())
            assertEquals(1, android.settingsOpens)
        }
    }

    @Test fun `a Settings grant survives startup with stale proxy ownership history`() {
        val settings = Config(fakePreferences().instance)
        val permission = Manifest.permission.ACCESS_FINE_LOCATION
        val android = PanelContext(mapOf("permission/$permission" to "app_granted"))
        android.held += permission
        withProxy(settings, android, rooted = true) { proxy, _ ->
            advance(0)
            assertTrue(permission in android.held)
            check(settings.commitBluetoothProxy(true))
            proxy.refresh()
            proxy.sender.open(true)
            advance(0)
            proxy.sender.disconnect()
            advance(0)
            assertTrue(permission in android.held)
        }
        assertTrue(permission in android.held)
    }

    @Test fun `the rooted Bluetooth hello still includes the hardware address`() {
        val settings = Config(fakePreferences().instance)
        val android = PanelContext().apply { bluetoothAddress = "aa:bb:cc:dd:ee:ff" }
        withProxy(settings, android, rooted = true) { proxy, _ ->
            advance(0)
            assertEquals("AA:BB:CC:DD:EE:FF", proxy.sender.hello().optString("source"))
        }
    }

    private fun withProxy(
        settings: Config,
        android: PanelContext = PanelContext(),
        rooted: Boolean = false,
        test: (PanelBluetoothProxy, PanelContext) -> Unit,
    ) {
        SystemClock.beginSensorTest()
        try {
            val proxy = requireNotNull(PanelBluetoothProxy.create(
                android, settings, canSu = rooted, readBluetoothAddress = { android.bluetoothAddress },
            ))
            try { test(proxy, android) } finally {
                proxy.close()
                advance(0)
            }
        } finally {
            SystemClock.endSensorTest()
        }
    }

    private fun advance(millis: Long) = SystemClock.advanceSensorTest(millis)

    private class PanelContext(initialPrefs: Map<String, Any?> = emptyMap()) : ContextWrapper(null) {
        private val prefs = fakePreferences(initialPrefs).instance
        // The SDK mock constructor throws. Allocate the same test stub used by other caller tests.
        private val features = Unsafe::class.java.getDeclaredField("theUnsafe").run {
            isAccessible = true
            (get(null) as Unsafe).allocateInstance(BleFeatures::class.java) as PackageManager
        }
        var settingsOpens = 0
            private set
        var activityVisible = true
        var permissionsGranted = false
        val held = mutableSetOf<String>()
        var bluetoothAddress: String? = null

        override fun getApplicationContext(): Context = this
        override fun getPackageManager(): PackageManager = features
        override fun getPackageName(): String = "io.panelassistant.android"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getSystemService(name: String): Any? = null
        override fun checkSelfPermission(permission: String): Int =
            if (permissionsGranted || permission in held) PackageManager.PERMISSION_GRANTED
            else PackageManager.PERMISSION_DENIED

        override fun startActivity(intent: Intent?) {
            if (activityVisible) settingsOpens++
        }
    }

    private class BleFeatures : MockPackageManager() {
        override fun hasSystemFeature(name: String): Boolean = name == PackageManager.FEATURE_BLUETOOTH_LE
    }
}
