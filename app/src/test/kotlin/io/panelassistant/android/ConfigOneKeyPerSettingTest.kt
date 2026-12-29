package io.panelassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each setting has one stored key and one validation path: the typed writers store what their spec
 *  stores, and the live-store migration folds the controllers' old keys, so old backups still restore. */
class ConfigOneKeyPerSettingTest {
    @Test fun typedWritersStoreWhatTheirSpecStoresAndRefuseWhatItRefuses() {
        val prefs = fakePreferences()
        val config = Config(prefs.instance)

        config.setTameVendorPackages(" com.vendor.one, android com.vendor.one\ncom.vendor.two ")
        assertEquals("com.vendor.one com.vendor.two", config.tameVendorPackagesRaw)
        for (refused in listOf("com.good;reboot", (0..128).joinToString(" ") { "com.vendor.pkg$it" })) {
            assertTrue(runCatching { config.setTameVendorPackages(refused) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals("com.vendor.one com.vendor.two", config.tameVendorPackagesRaw)
        }

        assertTrue(config.setHaConnection(" http://ha.local:8123/ ", "token-one"))
        assertEquals("http://ha.local:8123", config.haUrl)
        for (refused in listOf("http://owner:secret@ha.local:8123", "ftp://ha.local", "http://ha.local:8123/?next=1")) {
            assertFalse(refused, config.setHaConnection(refused, "token-two"))
            assertFalse(refused, config.setBorrowedRendererSettings(refused, "token-two", "refresh", 1L, "client", 90))
            assertEquals("http://ha.local:8123", config.haUrl)
            assertEquals("token-one", config.haToken)
            assertFalse(config.rendererLaunchPending)
        }
    }

}
