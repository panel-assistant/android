package io.panelassistant.android.control

import io.panelassistant.android.ACTION_WEBVIEW_SETTINGS
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.http.DiagReader
import io.panelassistant.android.http.PanelHealth
import io.panelassistant.android.http.PanelInfo
import io.panelassistant.android.http.englishCatalogue
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.ScreenPower
import io.panelassistant.android.platform.VendorScreen
import io.panelassistant.android.platform.accessibilityLockScreenSupported
import io.panelassistant.android.sensors.ProximityAcquisition
import io.panelassistant.android.sensors.proximityAcquisition
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.WebViewUpdate
import io.panelassistant.android.util.ZigbeeReadFixture
import io.panelassistant.android.webViewSettingsAction
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end JVM coverage of the Shelly Wall Display X2i hardware profile updates through the real
 * runtime callers ([ScreenController], [DiagReader], [RelayController], [PanelHealth],
 * [WebViewUpdate], and [proximityAcquisition]).
 */
class ShellyX2iHardwareProfileTest {

    private class FakeAccessibility(
        var canLock: Boolean = true,
        var lockResult: Boolean = true,
        private val onLock: () -> Unit = {},
    ) : AccessibilityActions {
        var lockCalls = 0
        override fun connected(): Boolean = canLock
        override fun back(): Boolean = false
        override fun recents(): Boolean = false
        override fun tap(x: Int, y: Int): Boolean = false
        override fun canLockScreen(): Boolean = canLock
        override fun lockScreen(): Boolean {
            lockCalls++
            if (lockResult) onLock()
            return lockResult
        }
    }

    private class TrackingVendorScreen(
        private val answer: Boolean = false,
        private val litState: Boolean? = true,
    ) : VendorScreen {
        var setCalls = 0
        override fun set(on: Boolean): Boolean {
            setCalls++
            return answer
        }
        override fun level(): Int? = if (litState == true) 128 else if (litState == false) 0 else null
        override fun lit(): Boolean? = litState
        override fun holdBrightness(): Boolean = answer
    }

    @Test fun x2iProfileDeclares285RelaysSensorsAndKeepsVendorRpcDefault() {
        val bundled = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x2i")
        val profile = bundled.profile()
        assertEquals("2.8.1", bundled.document.version)
        val calibration = requireNotNull(profile.proximityCalibration)
        assertEquals(0f, calibration.clearRaw, 0f)
        assertEquals(1f, calibration.nearRaw, 0f)
        assertTrue(bundled.document.metadata.testedFirmware.any { it.contains("2.8.5") })
        // Native screen-off stays behind profile driver selection until live X2i proximity wake is confirmed.
        assertEquals(ScreenOff.VENDOR_RPC, profile.screenOff)
        assertEquals("/sys/class/strelay", profile.relayBase)
        assertEquals(2, profile.relayCount)
        assertEquals("Infrared", profile.proximityTech)
        assertEquals("Ambient light", profile.lightTech)
        assertNull(profile.proximityGpio)
        assertFalse(profile.hasVi530x)
        assertNull(profile.proximityKeys)
        assertEquals(setOf(LocalWake.TOUCH, LocalWake.PROXIMITY), profile.localWake)
        assertEquals(
            ProximityAcquisition.ANDROID_HAL,
            proximityAcquisition(
                hasVi530x = profile.hasVi530x,
                proximityGpio = profile.proximityGpio,
                hasHal = true,
                hasStkRaw = false,
                hasKeyProximity = profile.proximityKeys != null,
            ),
        )
        assertEquals(
            ProximityAcquisition.STK_RAW,
            proximityAcquisition(
                hasVi530x = profile.hasVi530x,
                proximityGpio = profile.proximityGpio,
                hasHal = true,
                hasStkRaw = true,
                hasKeyProximity = profile.proximityKeys != null,
            ),
        )
        // Profile round-trips cleanly with accessibility-lock driver selection too.
        val nativeDoc = bundled.document.copy(
            hardware = bundled.document.hardware.copy(screenOff = ScreenOff.ACCESSIBILITY_LOCK.yamlName),
            requires = bundled.document.requires.copy(
                drivers = (bundled.document.requires.drivers - "screen.vendor-rpc") + "screen.accessibility-lock",
            ),
        )
        val parsed = ProfileYaml.parse(ProfileYaml.serialize(nativeDoc))
        assertEquals(emptyList<Any>(), parsed.issues)
        assertEquals(
            emptyList<Any>(),
            ProfileValidator.validate(parsed.document!!, "1.0.9", bundled = false),
        )
    }

    @Test fun accessibilityLockSleepsAndWakesWithoutVendorRpcOrSecureSettings() {
        val basePower = FakeScreenPower(interactive = true).apply {
            canWrite = false
            canWriteSecure = false
            stayOnMask = 7
            adminActive = false
        }
        val power = object : ScreenPower by basePower {
            override fun pulseWake() {
                basePower.pulseWake()
                basePower.interactive = true
            }
        }
        val a11y = FakeAccessibility(canLock = true, lockResult = true) { basePower.interactive = false }
        val vendor = TrackingVendorScreen(answer = true, litState = true)
        val wakeTap = FakeWakeTap()
        val sc = ScreenController(
            backlight = FakeBacklight(),
            power = power,
            root = FakeRootShell(available = false, runResult = false),
            daemon = FakeDaemon(available = false),
            wakeTap = wakeTap,
            route = ScreenOff.ACCESSIBILITY_LOCK,
            nap = {},
            vendor = vendor,
            accessibility = a11y,
        )

        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, a11y.lockCalls)
        assertEquals(0, vendor.setCalls)
        assertFalse(wakeTap.armed)
        assertEquals(0, basePower.timeoutWrites)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, sc.routeSelection().selected)
        assertEquals(ScreenController.REASON_DECLARED, sc.routeSelection().reason)
        assertEquals(true, sc.observedDark())
        assertEquals(false, sc.observedLit())

        // Unprivileged wakelock pulse brings the panel back; physical wake reconciliation also adopts it.
        assertTrue(sc.wake())
        assertEquals(1, basePower.pulses)
        assertEquals(true, sc.observedLit())

        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        basePower.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertFalse(sc.isIntendedOff())
    }

    @Test fun accessibilityLockFallsBackToDeviceAdminAndThenDimsToFloor() {
        val power = FakeScreenPower(interactive = true).apply { adminActive = true }
        val unavailableA11y = FakeAccessibility(canLock = false)
        val withAdmin = ScreenController(
            backlight = FakeBacklight(),
            power = power,
            wakeTap = FakeWakeTap(),
            route = ScreenOff.ACCESSIBILITY_LOCK,
            nap = {},
            accessibility = unavailableA11y,
        )
        assertEquals(SleepOutcome.APPLIED, withAdmin.sleep())
        assertEquals(0, unavailableA11y.lockCalls)
        assertEquals(1, power.locks)
        assertEquals(ScreenOff.DEVICE_ADMIN, withAdmin.routeSelection().selected)

        val powerNoAdmin = FakeScreenPower(interactive = true).apply { adminActive = false }
        val dimFallback = ScreenController(
            backlight = FakeBacklight(),
            power = powerNoAdmin,
            wakeTap = FakeWakeTap(),
            route = ScreenOff.ACCESSIBILITY_LOCK,
            nap = {},
            accessibility = FakeAccessibility(canLock = false),
        )
        assertEquals(SleepOutcome.REFUSED, dimFallback.sleep())
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, dimFallback.routeSelection().selected)
    }

    @Test fun vendorRpcFallsBackToAccessibilityLockWhenTimeoutBlockedAndNoDeviceAdmin() {
        val power = FakeScreenPower(interactive = true).apply {
            canWrite = true
            canWriteSecure = false
            stayOnMask = 7
            adminActive = false
        }
        val a11y = FakeAccessibility(canLock = true, lockResult = true) { power.interactive = false }
        val vendor = TrackingVendorScreen(answer = false, litState = true)
        val sc = ScreenController(
            backlight = FakeBacklight(),
            power = power,
            wakeTap = FakeWakeTap(),
            route = ScreenOff.VENDOR_RPC,
            nap = {},
            vendor = vendor,
            accessibility = a11y,
        )

        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, a11y.lockCalls)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, sc.routeSelection().selected)
        assertTrue(sc.routeSelection().reason, sc.routeSelection().reason.contains("accessibility screen lock"))
    }

    @Test fun accessibilityLockApiBoundAndDiagnosticsCapabilityReportAccurately() {
        assertFalse(accessibilityLockScreenSupported(sdkInt = 27, connected = true))
        assertTrue(accessibilityLockScreenSupported(sdkInt = 28, connected = true))
        assertTrue(accessibilityLockScreenSupported(sdkInt = 30, connected = true))
        assertFalse(accessibilityLockScreenSupported(sdkInt = 30, connected = false))

        val x2iWake = setOf(LocalWake.TOUCH, LocalWake.PROXIMITY)
        val cap = DiagReader.screenOnOffCapability(
            ScreenOff.ACCESSIBILITY_LOCK, su = false, daemon = false,
            accessibilityLockReady = true, localWake = x2iWake,
        )
        assertEquals("ok", cap.status)
        assertEquals(
            "Android sleep via the accessibility screen lock; any touch wakes it; a wave wakes it once proximity is calibrated; Home Assistant always wakes it",
            cap.note(englishCatalogue),
        )

        val pinCap = DiagReader.screenOnOffCapability(
            ScreenOff.ACCESSIBILITY_LOCK, su = false, daemon = false,
            accessibilityLockReady = true, deviceSecure = true,
        )
        assertEquals("ok", pinCap.status)
        assertTrue(pinCap.note(englishCatalogue).contains("accessibility screen lock"))
        assertTrue(pinCap.note(englishCatalogue).endsWith("a screen lock PIN is set, so waking needs that PIN"))

        val timeoutFallback = DiagReader.screenOnOffCapability(
            ScreenOff.SCREEN_TIMEOUT, su = false, daemon = false,
            canWriteSettings = true, stayOnDefeatsTimeout = true,
            deviceAdminActive = false, accessibilityLockReady = true,
        )
        assertEquals("ok", timeoutFallback.status)
        assertTrue(timeoutFallback.note(englishCatalogue).contains("accessibility screen lock"))

        val degraded = DiagReader.screenOnOffCapability(
            ScreenOff.ACCESSIBILITY_LOCK, su = false, daemon = false,
            deviceAdminActive = false, accessibilityLockReady = false,
        )
        assertEquals("degraded", degraded.status)
    }

    @Test fun webViewSettingsActionAndModernChromiumAbove127AreSupported() {
        assertEquals(ACTION_WEBVIEW_SETTINGS, webViewSettingsAction { it == "android.settings.WEBVIEW_SETTINGS" })
        assertNull(webViewSettingsAction { false })

        val modernVersions = listOf("128.0.6613.88", "131.0.6778.200", "138.0.7204.63", "150.0.7871.63", "156.0.8078.47")
        for (version in modernVersions) {
            val major = PanelHealth.chromiumMajor("com.android.webview $version")
            assertEquals(version.substringBefore('.').toInt(), major)
            assertFalse("Chromium $version must not be flagged too old", PanelHealth.webViewTooOld("com.android.webview $version", major))
            val (display, quirk) = PanelInfo.webViewPresentation("com.android.webview $version", major, version, major)
            assertEquals("com.android.webview $version", display)
            assertNull(quirk)
        }
        assertTrue(WebViewUpdate.compareEngine("127.0.6533.103", "128.0.6613.88")!! < 0)
        assertTrue(WebViewUpdate.compareEngine("128.0.6613.88", "131.0.6778.200")!! < 0)
        assertTrue(WebViewUpdate.compareEngine("131.0.6778.200", "150.0.7871.63")!! < 0)
        assertEquals(0, WebViewUpdate.compareEngine("131.0.6778.200", "131.0.6778.200"))
    }

    @Test fun x2iOffersExactlyTwoDirectStrelayRelaysWithoutRootOrHelper() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        val rootDir = scratchDirectory("x2i-strelay").toFile()
        try {
            val strelayDir = File(rootDir, "sys/class/strelay").apply { mkdirs() }
            // Populate relay1..relay4 where relay3 is corrupt and unreadable/unwritable: relay_count: 2
            // must cap discovery before validating extra nodes so relay1 and relay2 stay offered.
            File(strelayDir, "relay1").writeText("0\n")
            File(strelayDir, "relay2").writeText("0\n")
            File(strelayDir, "relay3").writeText("garbage\n")
            File(strelayDir, "relay4").writeText("0\n")

            val liveHelper = ZigbeeReadFixture().apply {
                version = "HELPER version=1.12.0 proto=1.12"
                replies["RELAYREAD STRELAY COUNT"] = "RELAYREAD STRELAY COUNT=2\n".toByteArray()
                replies["RELAYREAD STRELAY 1"] = "RELAYREAD STRELAY RELAY=1 VALUE=1\n".toByteArray()
            }
            val root = FakeRootShell(available = true, runResult = true)
            val controller = RelayController(
                profile = x2i,
                root = root,
                daemon = liveHelper.client,
                relayFile = { path ->
                    val actual = File(rootDir, path.removePrefix("/"))
                    if (path.endsWith("/relay3")) {
                        object : File(actual.path) {
                            override fun canRead() = false
                            override fun canWrite() = false
                        }
                    } else actual
                },
            )

            assertEquals(2, controller.count())
            assertEquals(false, controller.read(1))
            assertEquals(false, controller.read(2))
            assertNull(controller.read(3))
            assertTrue(controller.set(1, true))
            assertEquals("1", File(strelayDir, "relay1").readText().trim())
            assertEquals(true, controller.read(1))
            assertTrue(controller.set(2, true))
            assertEquals("1", File(strelayDir, "relay2").readText().trim())
            assertFalse("relay 3 above relay_count must be refused", controller.set(3, true))
            assertEquals("garbage", File(strelayDir, "relay3").readText().trim())
            assertTrue("direct strelay I/O must never touch root", root.ran.isEmpty())
            assertTrue("direct strelay I/O must never touch helper", liveHelper.bytes.isEmpty())

            // Enforcing SELinux / transient unreadable boot state: app UID cannot write relay1/relay2
            // even though a live helper reports COUNT=2 and root is mocked available. X2i (su_form: none,
            // app_can_su: false) must stay direct-only, advertise 0 relays, touch neither helper nor root,
            // AND keep topology unknown/retryable so the same controller recovers once nodes become writable.
            val helperWhenDenied = ZigbeeReadFixture().apply {
                version = "HELPER version=1.12.0 proto=1.12"
                replies["RELAYREAD STRELAY COUNT"] = "RELAYREAD STRELAY COUNT=2\n".toByteArray()
                replies["RELAYREAD STRELAY 1"] = "RELAYREAD STRELAY RELAY=1 VALUE=1\n".toByteArray()
            }
            val rootWhenDenied = FakeRootShell(available = true, runResult = true)
            File(strelayDir, "relay1").writeText("0\n")
            File(strelayDir, "relay2").writeText("0\n")
            var allowDirectWrite = false
            val inaccessible = RelayController(
                profile = x2i,
                root = rootWhenDenied,
                daemon = helperWhenDenied.client,
                relayFile = { path ->
                    val actual = File(rootDir, path.removePrefix("/"))
                    object : File(actual.path) {
                        override fun canRead() = if (path.endsWith("/relay3")) false else super.canRead()
                        override fun canWrite() = if (path.endsWith("/relay3")) false else allowDirectWrite && super.canWrite()
                    }
                },
            )
            assertEquals(0, inaccessible.count())
            assertNull(inaccessible.read(1))
            assertFalse(inaccessible.set(1, true))
            assertTrue("no-su profile must never fall back to root writes", rootWhenDenied.ran.isEmpty())
            assertTrue("no-su profile must never fall back to helper discovery", helperWhenDenied.bytes.isEmpty())

            // Once direct access succeeds on the same controller instance, retry discovers both relays directly.
            allowDirectWrite = true
            assertEquals(2, inaccessible.count())
            assertEquals(false, inaccessible.read(1))
            assertTrue(inaccessible.set(1, true))
            assertEquals("1", File(strelayDir, "relay1").readText().trim())
            assertTrue("recovered direct strelay must never touch root", rootWhenDenied.ran.isEmpty())
            assertTrue("recovered direct strelay must never touch helper", helperWhenDenied.bytes.isEmpty())
        } finally {
            rootDir.deleteRecursively()
        }
    }
}
