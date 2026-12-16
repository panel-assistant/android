package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.control.PrivilegeRoute
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.control.SleepOutcome
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.http.profileFactKeys
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.DashboardSnapshotCapture
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end caller tests for the ThinkSmart View (LineageOS 15.1) and Amazon Echo Show / Spot
 * (LineageOS 18.1) community-tier profiles through RuntimeProfileRegistry, ScreenController,
 * InteractiveController, profileFactKeys and ProfileValidator.
 */
class CommunityTierProfilesTest {
    private val thinkSmart get() = BundledProfileFixtures.unofficialById.getValue("community.lenovo-thinksmart-view-lineageos")
    private val lenovoSmartDisplay810 get() = BundledProfileFixtures.unofficialById.getValue("community.lenovo-smart-display-8-10")
    private val lenovoSmartDisplay7 get() = BundledProfileFixtures.unofficialById.getValue("community.lenovo-smart-display-7")
    private val echoFamily get() = BundledProfileFixtures.unofficialById.getValue("community.amazon-echo-show-lineageos18")
    private val echoSpot get() = BundledProfileFixtures.unofficialById.getValue("community.amazon-echo-spot-lineageos18")
    private val echoCronos get() = BundledProfileFixtures.unofficialById.getValue("community.cronos-lineageos18")
    private val lenovoSmartClock2 get() = BundledProfileFixtures.unofficialById.getValue("community.lenovo-smart-clock-2")
    private val jblLinkView get() = BundledProfileFixtures.unofficialById.getValue("community.jbl-link-view")

    @Test fun thinkSmartMatchesOnlyOwnerInstalledLineageOsAndRejectsStockTeams() {
        val lineageFacts = DeviceFacts(
            model = "Lenovo StarView",
            device = "starfire",
            productVersion = "",
            buildDisplay = "lineage_starfire-userdebug 8.1.0 OPM7.181205.001 d41d2fdda0 test-keys",
            lineageDevice = "starfire",
        )
        val resolved = activateUnofficial(thinkSmart, lineageFacts)
        assertEquals("community.lenovo-thinksmart-view-lineageos", resolved.id)
        assertEquals(ScreenOff.KEYEVENT, resolved.screenOff)
        assertEquals(setOf(LocalWake.BUTTON), resolved.localWake)
        assertEquals(setOf("selinux-permissive"), resolved.knownLogNoise)
        assertNull("WebView ABI/provider stays with WebView delivery", resolved.recommendedWebView)
        assertTrue(resolved.evdevButtons.isEmpty())
        assertTrue(resolved.tameVendorCandidates.isEmpty())
        assertTrue(resolved.provisioning.recipeIds.isEmpty())
        val geometry = requireNotNull(resolved.displayGeometry(1280, 800))
        assertEquals(260, geometry.factoryBaseDpi)
        assertEquals(8.0, requireNotNull(geometry.physical).diagonalInches, 0.01)

        val stockCandidates = listOf(
            DeviceFacts(model = "Lenovo StarView", device = "starfire", productVersion = "", buildDisplay = "CD-18781Y_S000123", lineageDevice = ""),
            DeviceFacts(model = "CD-18781Y", device = "starfire", productVersion = "", buildDisplay = "OPM1.171019.019", lineageDevice = ""),
            DeviceFacts(model = "Lenovo StarView", device = "other", productVersion = "", lineageDevice = "starfire"),
            DeviceFacts(model = "Other", device = "starfire", productVersion = "", lineageDevice = "starfire"),
        )
        stockCandidates.forEach { stockFacts ->
            assertUnofficialRejectedOnMismatch(thinkSmart, stockFacts)
        }
    }

    @Test fun echoShowFamilyMatchesJsa1214ModelsOnlyAndRejectsSpotAndStockFireOs() {
        data class EchoCase(
            val codename: String,
            val model: String,
            val widthPx: Int,
            val heightPx: Int,
            val expectedDiagonalIn: Double,
            val expectedVariant: String,
        )

        val cases = listOf(
            EchoCase("checkers", "Echo Show 5", 960, 480, 5.5, "Echo Show 5"),
            EchoCase("cronos", "Echo Show 5 (2nd Generation)", 960, 480, 5.5, "Echo Show 5"),
            EchoCase("crown", "Echo Show 8", 1280, 800, 8.0, "Echo Show 8"),
        )

        cases.forEach { echo ->
            val byBuildDisplay = DeviceFacts(
                model = echo.model,
                device = echo.codename,
                productVersion = "",
                buildDisplay = "lineage_${echo.codename}-userdebug 11 RQ3A.211001.001 eng.builder test-keys",
                systemDevice = echo.codename,
            )
            val resolved = activateUnofficial(echoFamily, byBuildDisplay)
            assertEquals("community.amazon-echo-show-lineageos18", resolved.id)
            assertEquals(SuForm.NONE, resolved.suForm)
            assertFalse("zero-root posture disables app su", resolved.appCanSu)
            assertFalse("access.android-su must not be required", "access.android-su" in echoFamily.document.requires.drivers)
            assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
            assertEquals("Amazon", resolved.manufacturer)
            assertNull("multi-model profile lets Android supply the per-device model name", resolved.model)
            assertEquals("Android proximity sensor", resolved.proximityTech)
            assertEquals(setOf("selinux-permissive"), resolved.knownLogNoise)
            assertNull("WebView ABI/provider stays with WebView delivery", resolved.recommendedWebView)
            assertTrue("camera shutter and buttons stay read-only without evdev grabs", resolved.evdevButtons.isEmpty())
            assertTrue("EchoParts must never be recommended for disabling", resolved.tameVendorCandidates.isEmpty())
            assertTrue("no flash, unlock or ROM recipes", resolved.provisioning.recipeIds.isEmpty())
            assertTrue("family profile leaves dashboard_zoom unset because crown is 1280x800", resolved.settingDefaults.isEmpty())

            val geometry = requireNotNull(resolved.displayGeometry(echo.widthPx, echo.heightPx))
            val physical = requireNotNull(geometry.physical)
            assertEquals(echo.expectedVariant, physical.variant)
            assertEquals(echo.expectedDiagonalIn, physical.diagonalInches, 0.01)

            // User-variant LineageOS builds without a lineage_ prefix in Build.DISPLAY still match via ro.lineage.device.
            val byLineageProp = DeviceFacts(
                model = echo.model,
                device = echo.codename,
                productVersion = "",
                buildDisplay = "RQ3A.211001.001",
                lineageDevice = echo.codename,
                systemDevice = echo.codename,
            )
            val resolvedByProp = activateUnofficial(echoFamily, byLineageProp)
            assertEquals("community.amazon-echo-show-lineageos18", resolvedByProp.id)

            // Stock Fire OS 6/7 (no ro.product.system.device) and hypothetical Android 10+ Fire OS (no LineageOS build) never match.
            assertUnofficialRejectedOnMismatch(
                echoFamily,
                DeviceFacts(
                    model = echo.model,
                    device = echo.codename,
                    productVersion = "",
                    buildDisplay = "NS65751/8851",
                    lineageDevice = "",
                    systemDevice = "",
                ),
            )
            assertUnofficialRejectedOnMismatch(
                echoFamily,
                DeviceFacts(
                    model = echo.model,
                    device = echo.codename,
                    productVersion = "",
                    buildDisplay = "PS8123/4567",
                    lineageDevice = "",
                    systemDevice = echo.codename,
                ),
            )
        }

        // Echo Spot (rook, TI OPT3001 ALS-only) is split into its own profile and must not match the JSA1214 Echo Show profile.
        assertUnofficialRejectedOnMismatch(
            echoFamily,
            DeviceFacts(
                model = "Echo Spot",
                device = "rook",
                productVersion = "",
                buildDisplay = "lineage_rook-userdebug 11 RQ3A.211001.001 test-keys",
                lineageDevice = "rook",
                systemDevice = "rook",
            ),
        )
        // Mismatched codename between system_device and LineageOS build identity must never match.
        assertUnofficialRejectedOnMismatch(
            echoFamily,
            DeviceFacts(
                model = "Echo Show 5",
                device = "checkers",
                productVersion = "",
                buildDisplay = "lineage_crown-userdebug 11 RQ3A.211001.001 test-keys",
                systemDevice = "checkers",
            ),
        )
        // Other Echo Show generations (such as Echo Show 8 Gen 2) are out of scope and must never match.
        assertUnofficialRejectedOnMismatch(
            echoFamily,
            DeviceFacts(
                model = "Echo Show 8 (2nd Generation)",
                device = "monza",
                productVersion = "",
                buildDisplay = "lineage_monza-userdebug 11 RQ3A.211001.001 test-keys",
                lineageDevice = "monza",
                systemDevice = "monza",
            ),
        )
    }

    @Test fun echoSpotProfileMatchesRookWithAlsOnlySensorsAndRejectsShowAndStockFireOs() {
        val byBuildDisplay = DeviceFacts(
            model = "Echo Spot",
            device = "rook",
            productVersion = "",
            buildDisplay = "lineage_rook-userdebug 11 RQ3A.211001.001 test-keys",
            systemDevice = "rook",
        )
        val resolved = activateUnofficial(echoSpot, byBuildDisplay)
        assertEquals("community.amazon-echo-spot-lineageos18", resolved.id)
        assertEquals(SuForm.NONE, resolved.suForm)
        assertFalse(resolved.appCanSu)
        assertFalse("access.android-su" in echoSpot.document.requires.drivers)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
        assertEquals("Amazon", resolved.manufacturer)
        assertEquals("Echo Spot", resolved.model)
        assertEquals(false, echoSpot.document.sensors.proximityDeclared)
        assertNull("Echo Spot fits TI OPT3001 ALS-only with no proximity sensor", resolved.proximityTech)
        assertEquals("Ambient light", resolved.lightTech)
        assertFalse(
            "Dashboard fact card must not claim a proximity sensor on Echo Spot",
            "Proximity" in profileFactKeys(resolved, mapOf("Proximity" to "no")),
        )
        assertEquals(setOf("selinux-permissive"), resolved.knownLogNoise)
        assertTrue(resolved.evdevButtons.isEmpty())
        assertTrue(resolved.tameVendorCandidates.isEmpty())
        assertTrue(resolved.provisioning.recipeIds.isEmpty())

        val geometry = requireNotNull(resolved.displayGeometry(480, 480))
        val physical = requireNotNull(geometry.physical)
        assertEquals("Echo Spot", physical.variant)
        assertEquals(2.5, physical.diagonalInches, 0.01)

        val byLineageProp = DeviceFacts(
            model = "Echo Spot",
            device = "rook",
            productVersion = "",
            buildDisplay = "RQ3A.211001.001",
            lineageDevice = "rook",
            systemDevice = "rook",
        )
        assertEquals("community.amazon-echo-spot-lineageos18", activateUnofficial(echoSpot, byLineageProp).id)

        // Stock Fire OS and Echo Show codenames must never match Echo Spot.
        listOf(
            DeviceFacts(model = "Echo Spot", device = "rook", productVersion = "", buildDisplay = "NS55751/1234", lineageDevice = "", systemDevice = ""),
            DeviceFacts(model = "Echo Spot", device = "rook", productVersion = "", buildDisplay = "PS8123/4567", lineageDevice = "", systemDevice = "rook"),
            DeviceFacts(model = "Echo Show 5 (2nd Generation)", device = "cronos", productVersion = "", buildDisplay = "lineage_cronos-userdebug 11 RQ3A.211001.001 test-keys", lineageDevice = "cronos", systemDevice = "cronos"),
        ).forEach { facts ->
            assertUnofficialRejectedOnMismatch(echoSpot, facts)
        }
    }

    @Test fun echoProfilesRunZeroRootAccessibilityAndBrightnessZeroScreenOffWithCronosZoom() {
        val cases = listOf(
            echoCronos to DeviceFacts(
                model = "AMZN Echo Show 5 (2nd Generation)",
                device = "cronos",
                productVersion = "",
                buildDisplay = "lineage_cronos-userdebug 11 RQ3A.211001.001 eng.r0rt1z test-keys",
                systemDevice = "cronos",
            ),
            echoFamily to DeviceFacts(
                model = "Echo Show 8",
                device = "crown",
                productVersion = "",
                buildDisplay = "lineage_crown-userdebug 11 RQ3A.211001.001 test-keys",
                systemDevice = "crown",
            ),
            echoSpot to DeviceFacts(
                model = "Echo Spot",
                device = "rook",
                productVersion = "",
                buildDisplay = "lineage_rook-userdebug 11 RQ3A.211001.001 test-keys",
                systemDevice = "rook",
            ),
        )

        cases.forEach { (candidate, facts) ->
            val profile = activateUnofficial(candidate, facts)
            assertEquals(SuForm.NONE, profile.suForm)
            assertFalse("${profile.id} must use zero-root posture", profile.appCanSu)
            assertEquals(ScreenOff.BRIGHTNESS_ZERO, profile.screenOff)
            assertEquals(setOf("screen.brightness-zero", "sensor.android", "update.webview"), candidate.document.requires.drivers)
            assertEquals(setOf("armeabi-v7a"), profile.webViewPolicy.abis)
            assertEquals(WebViewPolicy.ProviderRegime.MULTI_PROVIDER, profile.webViewPolicy.providerRegime)

            if (profile.id == "community.cronos-lineageos18") {
                assertEquals(mapOf("dashboard_zoom" to "85"), profile.settingDefaults)
            } else {
                assertTrue("${profile.id} should not force cronos zoom", profile.settingDefaults.isEmpty())
            }

            // ScreenController uses brightness-zero without touching su or bl_power.
            val backlight = FakeBacklight(level = 180)
            val power = FakeScreenPower(interactive = true, deviceSecure = false)
            val root = FakeRootShell(runResult = false)
            val daemon = FakeDaemon(available = false)
            val wakeTap = FakeWakeTap()
            val screenController = ScreenController(
                backlight = backlight,
                power = power,
                root = root,
                daemon = daemon,
                wakeTap = wakeTap,
                route = profile.screenOff,
                nap = {},
            )
            assertEquals(SleepOutcome.APPLIED, screenController.sleep())
            assertTrue("brightness-zero must not invoke su", root.ran.isEmpty())
            assertTrue("brightness-zero must not invoke helper", daemon.sent.isEmpty())
            assertTrue("brightness-zero arms touch-wake overlay", wakeTap.armed)
            assertEquals(ScreenOff.BRIGHTNESS_ZERO, screenController.routeSelection().selected)
            assertTrue(screenController.wake())
            assertFalse(wakeTap.armed)
            assertEquals(180, backlight.level)

            // InteractiveController wired with profile's zero-root policy (su_form: none -> allowSuFallback = false)
            // routes all tap, nav, and screenshot callers to AccessibilityService and never invokes su even on failure.
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val taps = mutableListOf<Pair<Int, Int>>()
            var a11ySucceeds = true
            val a11y = object : AccessibilityActions {
                override fun connected(): Boolean = a11ySucceeds
                override fun canScreenshot(): Boolean = true
                override fun screenshot(timeoutMs: Long): ByteArray = png
                override fun tap(x: Int, y: Int): Boolean {
                    if (!a11ySucceeds) return false
                    taps += x to y
                    return true
                }
                override fun back(): Boolean = a11ySucceeds
                override fun recents(): Boolean = a11ySucceeds
                override fun lockScreen(): Boolean = a11ySucceeds
            }
            val interactive = InteractiveController(
                canSu = profile.appCanSu,
                allowSuFallback = profile.suForm != SuForm.NONE,
                root = root,
                daemon = daemon,
                accessibility = a11y,
                dashboardSnapshot = object : DashboardSnapshotCapture {
                    override fun canOffer(builtinDashboardConfigured: Boolean?): Boolean = false
                    override fun canCapture(): Boolean = false
                    override fun capturePng(timeoutMs: Long): ByteArray? = null
                },
            )
            assertTrue(interactive.canControl())
            assertTrue(interactive.canBack())
            assertEquals(PrivilegeRoute.ACCESSIBILITY, interactive.tapOnceWithRoute(100f, 120f))
            assertEquals(PrivilegeRoute.ACCESSIBILITY, interactive.tapWithRoute(110f, 130f))
            assertTrue(interactive.back())
            assertTrue(interactive.recents())
            assertEquals(listOf(100 to 120, 110 to 130), taps)
            val pairedShot = requireNotNull(interactive.screenshotOnceWithRoute(0L))
            assertEquals(PrivilegeRoute.ACCESSIBILITY, pairedShot.route)
            assertEquals(png.toList(), pairedShot.value.toList())
            val ordinaryShot = requireNotNull(interactive.screenshotWithRoute(0L))
            assertEquals(PrivilegeRoute.ACCESSIBILITY, ordinaryShot.route)
            assertEquals(png.toList(), ordinaryShot.value.toList())

            // Even when AccessibilityService is unbound/failing, su_form: none must never probe su.
            a11ySucceeds = false
            assertFalse(interactive.canBack())
            assertNull(interactive.tapWithRoute(110f, 130f))
            assertFalse(interactive.back())
            assertFalse(interactive.recents())
            assertTrue("zero-root profile must never invoke su", root.ran.isEmpty())
            assertTrue("zero-root profile must never invoke su screencap", root.bytesRan.isEmpty())
        }
    }

    @Test fun lenovoSmartClock2MatchesCd24502fNonRootGoContractAndRejectsOtherDevices() {
        val clock2Facts = DeviceFacts(
            model = "LenovoCD-24502F",
            device = "Helios",
            productVersion = "",
            buildDisplay = "QP1A.190711.020",
        )
        val resolved = activateUnofficial(lenovoSmartClock2, clock2Facts)
        assertEquals("community.lenovo-smart-clock-2", resolved.id)
        assertEquals(SuForm.NONE, resolved.suForm)
        assertFalse("non-root Android 10 Go contract disables app su", resolved.appCanSu)
        assertFalse("access.android-su must not be required", "access.android-su" in lenovoSmartClock2.document.requires.drivers)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
        assertEquals("Lenovo", resolved.manufacturer)
        assertEquals("Smart Clock 2", resolved.model)
        assertEquals("Ambient light", resolved.lightTech)
        assertEquals("Android proximity sensor", resolved.proximityTech)
        assertEquals(false, resolved.cameraDeclared)
        assertEquals(true, resolved.hasPhysicalButtons)
        assertEquals(setOf("com.google.assistant.launcher"), resolved.vendorHomePackages)
        assertTrue("evdev buttons stay empty on non-root Android 10 Go", resolved.evdevButtons.isEmpty())
        assertTrue("no unlock, BROM/EDL or flashing recipes", resolved.provisioning.recipeIds.isEmpty())

        val tamePackages = resolved.tameVendorCandidates.map { it.pkg }.toSet()
        assertEquals(
            setOf(
                "com.google.assistant.launcher",
                "com.google.android.apps.mediashell",
                "com.google.assistant.core",
                "com.google.android.updater",
                "com.google.android.marvin.talkback",
            ),
            tamePackages,
        )
        assertFalse("com.google.oem must stay off the disable list", "com.google.oem" in tamePackages)
        assertTrue("all community vendor tame entries stay optional", resolved.tameVendorCandidates.none { it.defaultTame })

        val geometry = requireNotNull(resolved.displayGeometry(480, 800))
        assertEquals(240, geometry.factoryBaseDpi)
        assertEquals(4.0, requireNotNull(geometry.physical).diagonalInches, 0.01)

        assertEquals(setOf("armeabi-v7a"), resolved.webViewPolicy.abis)
        assertEquals(setOf("com.android.webview"), resolved.webViewPolicy.providers)
        assertNull("API 29 has no API-27 Chromium major cap", resolved.webViewPolicy.maxMajor)

        listOf(
            DeviceFacts(model = "LenovoCD-24501F", device = "Helios", productVersion = ""),
            DeviceFacts(model = "iot_msm8x53_som", device = "msm8x53_som", productVersion = "", oemProductBrand = "Lenovo"),
            DeviceFacts(model = "Lenovo StarView", device = "starfire", productVersion = ""),
        ).forEach { nonMatch ->
            assertUnofficialRejectedOnMismatch(lenovoSmartClock2, nonMatch)
        }
    }

    @Test fun jblLinkViewDisambiguatesIotMsm8x53SomByOemBrandAndNeverCollidesWithLenovoSmartDisplay() {
        val jblFacts = DeviceFacts(
            model = "iot_msm8x53_som",
            device = "msm8x53_som",
            productVersion = "",
            buildDisplay = "OIMK.211005.001",
            oemProductBrand = "JBL",
        )
        val resolved = activateUnofficial(jblLinkView, jblFacts)
        assertEquals("community.jbl-link-view", resolved.id)
        assertEquals(SuForm.NONE, resolved.suForm)
        assertFalse("owner-provisioned profile must not require app su", resolved.appCanSu)
        assertFalse("access.android-su must not be required", "access.android-su" in jblLinkView.document.requires.drivers)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
        assertEquals(setOf(LocalWake.TOUCH), resolved.localWake)
        assertEquals("JBL", resolved.manufacturer)
        assertEquals("Link View", resolved.model)
        assertEquals("Ambient light", resolved.lightTech)
        assertTrue("sparrow.oem must never appear in tame candidates", resolved.tameVendorCandidates.isEmpty())
        assertTrue("no unlock, EDL or flashing recipes", resolved.provisioning.recipeIds.isEmpty())

        val geometry = requireNotNull(resolved.displayGeometry(1280, 800))
        assertEquals(200, geometry.factoryBaseDpi)
        assertEquals(8.0, requireNotNull(geometry.physical).diagonalInches, 0.01)

        assertEquals(setOf("armeabi-v7a"), resolved.webViewPolicy.abis)
        assertEquals(setOf("com.android.webview"), resolved.webViewPolicy.providers)
        assertEquals(138, resolved.webViewPolicy.maxMajor)

        // Must never collide with Lenovo Smart Display 8/10 or any bare/other-brand iot_msm8x53_som unit.
        listOf(
            jblFacts.copy(oemProductBrand = "Lenovo"),
            jblFacts.copy(oemProductBrand = ""),
            jblFacts.copy(oemProductBrand = "Google"),
            jblFacts.copy(device = "amber"),
            jblFacts.copy(device = "blueberry"),
            jblFacts.copy(model = "Lenovo Smart Display"),
        ).forEach { nonJbl ->
            assertUnofficialRejectedOnMismatch(jblLinkView, nonJbl)
        }
    }

    @Test fun lenovoSmartDisplay8And10MatchesLenovoMsm8x53SomOnlyAndEnforcesKeepListAndDisplayGeometry() {
        val lenovoFacts = DeviceFacts(
            model = "iot_msm8x53_som",
            device = "msm8x53_som",
            productVersion = "",
            buildDisplay = "OIMK.211005.001",
            oemProductBrand = "Lenovo",
            oemProductName = "SD-X701F",
            buildType = "userdebug",
        )
        val resolved = activateUnofficial(lenovoSmartDisplay810, lenovoFacts)
        assertEquals("community.lenovo-smart-display-8-10", resolved.id)
        assertEquals("Lenovo", resolved.manufacturer)
        assertEquals("Smart Display 8 / 10", resolved.model)
        assertEquals(SuForm.NONE, resolved.suForm)
        assertFalse("shell su in userdebug does not prove app-UID su", resolved.appCanSu)
        assertFalse("access.android-su must not be required", "access.android-su" in lenovoSmartDisplay810.document.requires.drivers)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
        assertEquals(setOf(LocalWake.TOUCH), resolved.localWake)
        assertEquals("Ambient light", resolved.lightTech)
        assertEquals(
            WebViewPolicy(abis = setOf("armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = 138),
            resolved.webViewPolicy,
        )
        assertNull("WebView ABI/provider stays with WebView delivery", resolved.recommendedWebView)
        assertTrue(resolved.evdevButtons.isEmpty())
        assertTrue("no flash, unlock or ROM recipes", resolved.provisioning.recipeIds.isEmpty())

        // Physical display geometry disambiguates 8" amber (800x1280) vs 10" blueberry (1200x1920)
        // even when amber is flashed with the blueberry OIMK dump.
        val amberGeometry = requireNotNull(resolved.displayGeometry(800, 1280))
        assertEquals("Smart Display 8 (amber)", requireNotNull(amberGeometry.physical).variant)
        assertEquals(8.0, amberGeometry.physical.diagonalInches, 0.01)
        val blueberryGeometry = requireNotNull(resolved.displayGeometry(1200, 1920))
        assertEquals("Smart Display 10 (blueberry)", requireNotNull(blueberryGeometry.physical).variant)
        assertEquals(10.1, blueberryGeometry.physical.diagonalInches, 0.01)

        // Degoogle disable recommendations must NEVER include sparrow.oem or gallium client host.
        val disabledPackages = resolved.tameVendorCandidates.map { it.pkg }.toSet()
        assertEquals(
            setOf(
                "com.google.assistant.gallium.dragonglass.platform.androidthings.system",
                "com.google.android.apps.mediashell",
                "com.google.android.things.checkin",
                "com.google.android.things.customcheckin",
            ),
            disabledPackages,
        )
        assertFalse("sparrow.oem must stay on the keep-list", "com.google.android.things.sparrow.oem" in disabledPackages)
        assertFalse(
            "gallium client host must stay on the keep-list",
            "com.google.assistant.gallium.client.androidthingshost" in disabledPackages,
        )
        assertTrue(
            ProfileRisk.PACKAGE_DISABLE_RECOMMENDATIONS in ProfileValidator.risks(lenovoSmartDisplay810.document, overridesBundled = false),
        )

        // ScreenController uses brightness-zero (backlight 0 + tap-to-wake black overlay) without sleep/su.
        val backlight = FakeBacklight(level = 160)
        val root = FakeRootShell(runResult = false)
        val daemon = FakeDaemon(available = false)
        val wakeTap = FakeWakeTap()
        val screenController = ScreenController(
            backlight = backlight,
            power = FakeScreenPower(interactive = true, deviceSecure = false),
            root = root,
            daemon = daemon,
            wakeTap = wakeTap,
            route = resolved.screenOff,
            nap = {},
        )
        assertEquals(SleepOutcome.APPLIED, screenController.sleep())
        assertTrue(wakeTap.armed)
        assertTrue(root.ran.isEmpty())
        assertTrue(screenController.wake())
        assertFalse(wakeTap.armed)
        assertEquals(160, backlight.level)

        // Native amber (SD-8501F), blueberry (SD-X701B / SD-X701F), and cross-flashed amber running the
        // blueberry OIMK dump (SD-X701F on 800x1280) all match.
        listOf("SD-8501F", "SD-X701B").forEach { oemName ->
            assertEquals(
                "community.lenovo-smart-display-8-10",
                activateUnofficial(lenovoSmartDisplay810, lenovoFacts.copy(oemProductName = oemName)).id,
            )
        }

        // Stock retail user builds, speakerless Japan M10 (SD-X501F), missing OEM product name,
        // non-OIMK firmware, non-Lenovo SOMs (such as JBL Link View), and mismatched models must all be rejected.
        listOf(
            lenovoFacts.copy(oemProductName = "SD-X501F"),
            lenovoFacts.copy(oemProductName = ""),
            lenovoFacts.copy(buildType = "user"),
            lenovoFacts.copy(buildType = ""),
            lenovoFacts.copy(buildDisplay = "OPM1.171019.019"),
            lenovoFacts.copy(oemProductBrand = "JBL"),
            lenovoFacts.copy(oemProductBrand = ""),
            lenovoFacts.copy(model = "iot_mt8167s_xl", device = "mt8167s_xl"),
            lenovoFacts.copy(device = "other_som"),
        ).forEach { mismatch ->
            assertUnofficialRejectedOnMismatch(lenovoSmartDisplay810, mismatch)
        }
    }

    @Test fun lenovoSmartDisplay7MatchesOimcUserdebugOnlyAndProtectsSparrowOem() {
        // Owner-provisioned Android Things OIMC userdebug build on CD-17302F
        val oimcFacts = DeviceFacts(
            model = "iot_mt8167s_xl",
            device = "mt8167s_xl",
            productVersion = "",
            buildDisplay = "OIMC.190719.013",
            oemProductBrand = "Lenovo",
            oemProductName = "CD-17302F",
            buildType = "userdebug",
        )
        val resolved = activateUnofficial(lenovoSmartDisplay7, oimcFacts)
        assertEquals("community.lenovo-smart-display-7", resolved.id)
        assertEquals("Lenovo", resolved.manufacturer)
        assertEquals("Smart Display 7", resolved.model)
        assertEquals(SuForm.NONE, resolved.suForm)
        assertFalse("shell su in userdebug does not prove app-UID su", resolved.appCanSu)
        assertFalse("access.android-su must not be required", "access.android-su" in lenovoSmartDisplay7.document.requires.drivers)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
        assertEquals(setOf(LocalWake.TOUCH), resolved.localWake)
        assertEquals("Ambient light (VCNL4200)", resolved.lightTech)
        assertEquals(
            WebViewPolicy(abis = setOf("armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = 138),
            resolved.webViewPolicy,
        )
        assertNull(resolved.recommendedWebView)
        assertTrue(resolved.evdevButtons.isEmpty())
        assertTrue(resolved.provisioning.recipeIds.isEmpty())

        val geometry = requireNotNull(resolved.displayGeometry(600, 1024))
        assertEquals("Smart Display 7 (ivy)", requireNotNull(geometry.physical).variant)
        assertEquals(7.0, geometry.physical.diagonalInches, 0.01)

        val disabledPackages = resolved.tameVendorCandidates.map { it.pkg }.toSet()
        assertEquals(
            setOf(
                "com.google.android.apps.quartz",
                "com.google.assistant.core",
                "com.google.android.apps.mediashell",
                "com.google.android.things.checkin",
                "com.google.android.things.customcheckin",
            ),
            disabledPackages,
        )
        assertFalse("sparrow.oem must never be disabled on ivy", "com.google.android.things.sparrow.oem" in disabledPackages)

        // Stock retail user builds, generic mt8167s_xl SOMs without CD-17302F, generic/unmeasured AOSP builds
        // (including generic-aosp-14), wrong userdebug ROMs, and unrelated Lenovo devices must all be rejected.
        listOf(
            // Stock retail OIMC user build on CD-17302F
            oimcFacts.copy(buildType = "user"),
            // Stock retail user build with missing buildType
            oimcFacts.copy(buildType = ""),
            // Generic mt8167s_xl SOM without CD-17302F oem_product_name
            oimcFacts.copy(oemProductBrand = "", oemProductName = ""),
            // Generic AOSP 14 userdebug build on CD-17302F must never inherit OIMC packages or API 27 WebView cap
            DeviceFacts(model = "Lenovo Smart Display 7", device = "phhgsi_arm_a", productVersion = "", buildDisplay = "generic-aosp-14", oemProductName = "CD-17302F", buildType = "userdebug"),
            // Unmeasured community ivy-aosp81 build without a proven firmware identity
            DeviceFacts(model = "Lenovo Smart Display 7", device = "phhgsi_arm_a", productVersion = "", buildDisplay = "ivy-aosp81", oemProductName = "CD-17302F", buildType = "userdebug"),
            // Unrelated userdebug build on CD-17302F
            oimcFacts.copy(buildDisplay = "OPM1.171019.019"),
            // Unrelated Lenovo hardware
            DeviceFacts(model = "iot_msm8x53_som", device = "msm8x53_som", productVersion = "", buildDisplay = "OIMK.211005.001", oemProductBrand = "Lenovo", oemProductName = "SD-X701F", buildType = "userdebug"),
            DeviceFacts(model = "CD-24502F", device = "CD-24502F", productVersion = "", oemProductBrand = "Lenovo", oemProductName = "CD-24502F", buildType = "userdebug"),
            DeviceFacts(model = "Lenovo StarView", device = "starfire", productVersion = "", lineageDevice = "starfire", buildType = "userdebug"),
        ).forEach { mismatch ->
            assertUnofficialRejectedOnMismatch(lenovoSmartDisplay7, mismatch)
        }
    }

    @Test fun schemaAdvertisesLineageAndSystemDeviceFactsAndRejectsCameraShutterSysfsWrites() {
        val fieldDescriptor = ProfileMetadata.schema.fields.single { it.path == "match.any[].all[].field" }
        assertTrue("schema must advertise lineage_device", "lineage_device" in fieldDescriptor.enumValues)
        assertTrue("schema must advertise system_device", "system_device" in fieldDescriptor.enumValues)
        assertTrue("schema must advertise oem_product_brand", "oem_product_brand" in fieldDescriptor.enumValues)
        assertTrue("schema must advertise oem_product_name", "oem_product_name" in fieldDescriptor.enumValues)
        assertTrue("schema must advertise build_type", "build_type" in fieldDescriptor.enumValues)

        // The camera shutter sysfs override path must remain unallowlisted in ProfileValidator.
        val tampered = echoFamily.document.copy(
            hardware = echoFamily.document.hardware.copy(
                relayBase = "/sys/devices/platform/gpio-keys/disabled_switches",
            ),
            requires = echoFamily.document.requires.copy(
                drivers = echoFamily.document.requires.drivers + "relay.sysfs",
            ),
        )
        val issues = ProfileValidator.validate(tampered, BuildConfig.VERSION_NAME, bundled = false)
        assertTrue(
            "camera shutter sysfs path must be rejected by validator: $issues",
            issues.any { it.path == "hardware.relay_base" && it.severity == ProfileIssueSeverity.ERROR },
        )

        // Neither profile may mention flash/unlock tooling as an action or auto-activate when unpinned.
        listOf(thinkSmart, echoFamily, echoSpot, echoCronos, lenovoSmartClock2, jblLinkView, lenovoSmartDisplay810, lenovoSmartDisplay7).forEach { loaded ->
            assertFalse(loaded.document.match.fallback)
            assertNotNull(ProfileYaml.parse(ProfileYaml.serialize(loaded.document)).document)
        }
    }

    private fun activateUnofficial(candidate: BundledProfileFixtures.Loaded, facts: DeviceFacts): DeviceProfile {
        val filesDir = scratchDirectory("community-tier-activate").toFile()
        try {
            val registry = registry(filesDir, facts)
            // Unpinned community profile never auto-activates.
            assertEquals("generic", registry.resolveForStartup().profile.id)

            val preview = registry.preview(candidate.rawYaml)
            assertTrue("${candidate.file.name}: ${preview.issues}", preview.compatible)
            val summary = requireNotNull(preview.summary)
            assertTrue("${candidate.file.name} should match $facts", summary.matchesThisDevice)
            assertTrue(registry.importProfile(candidate.rawYaml, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

            val selected = registry.select(ProfileSelection.Pinned(summary.ref), registry.status().catalogRevision)
            assertTrue("${candidate.file.name} select failed: $selected", selected is ProfileMutation.Success)
            val resolved = registry.resolveForStartup()
            assertTrue(registry.markActivationHealthy(requireNotNull(resolved.activationGeneration)))
            return resolved.profile
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun assertUnofficialRejectedOnMismatch(candidate: BundledProfileFixtures.Loaded, facts: DeviceFacts) {
        val filesDir = scratchDirectory("community-tier-reject").toFile()
        try {
            val registry = registry(filesDir, facts)
            val preview = registry.preview(candidate.rawYaml)
            assertTrue("${candidate.file.name}: ${preview.issues}", preview.compatible)
            val summary = requireNotNull(preview.summary)
            assertFalse("${candidate.file.name} must NOT match $facts", summary.matchesThisDevice)
            assertTrue(registry.importProfile(candidate.rawYaml, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

            val selected = registry.select(ProfileSelection.Pinned(summary.ref), registry.status().catalogRevision)
            assertTrue("${candidate.file.name} should reject pin on $facts: $selected", selected is ProfileMutation.Rejected)
            assertTrue((selected as ProfileMutation.Rejected).issues.any { it.path == "selection.match" })
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun registry(filesDir: java.io.File, facts: DeviceFacts) = RuntimeProfileRegistry(
        filesDir = filesDir,
        preferences = MemoryPreferences(),
        bundledLoader = BundledProfileFixtures::rawByName,
        facts = facts,
        coreVersion = BuildConfig.VERSION_NAME,
        clock = { 1_000L },
    )

    private class MemoryPreferences : ProfilePreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getString(key: String, default: String): String = values[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) ->
                if (value == null) this.values.remove(key) else this.values[key] = value
            }
            return true
        }
    }
}
