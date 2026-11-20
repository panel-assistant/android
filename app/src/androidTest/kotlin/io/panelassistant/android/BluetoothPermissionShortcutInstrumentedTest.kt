package io.panelassistant.android

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BluetoothPermissionShortcutInstrumentedTest {
    @Test fun standardLauncherOffersAnOwnerTappedPermissionPage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assumeTrue(listOf("ro.kernel.qemu", "ro.boot.qemu").any {
            device.executeShellCommand("getprop $it").trim() == "1"
        })
        val context = instrumentation.targetContext
        assumeTrue(context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
        assumeTrue(context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)

        val config = Config(context)
        val oldProxy = config.bluetoothProxy
        val oldLock = config.kioskLock
        val settingsOpened = LinkedBlockingQueue<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Settings.ACTION_APPLICATION_DETAILS_SETTINGS) return null
                settingsOpened.add(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            assertTrue(config.commitKioskLock(false))
            assertTrue(config.commitBluetoothProxy(true))
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClass(context, MainActivity::class.java)
            ActivityScenario.launch<MainActivity>(launcher).use {
                val shortcut = requireNotNull(device.wait(
                    Until.findObject(By.text(context.getString(R.string.bluetooth_permissions))),
                    5_000,
                )) { "The regular launcher must offer access to Android Bluetooth permissions" }
                assertTrue("Opening the launcher must leave Android settings closed", settingsOpened.isEmpty())
                shortcut.click()
                val page = settingsOpened.poll(3, TimeUnit.SECONDS)
                assertEquals("package:${context.packageName}", page?.dataString)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            config.commitBluetoothProxy(oldProxy)
            config.commitKioskLock(oldLock)
        }
    }
}
