package io.panelassistant.android.device.profile

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.test.mock.MockPackageManager
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.http.DisplayObservation
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level contracts for the bundled Smatek T6E/S6E (`smatek-t6e-s6e`) and unified Sznaner
 * 86M/FX/F7 (`sznaner-px30`) Android 8.1 PX30 profiles and safe `px30_evb` disambiguation against
 * Sonoff NSPanel Pro (`nspanel-pro`).
 */
class SmatekSznanerPx30ProfileTest {

    @Test fun disambiguatorNeverClaimsSonoffNspanelProUnits() {
        // Sonoff NSPanel Pro 86P shares px30_evb, 480x480 @ 160 dpi, and com.smatek.test in /oem.
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "NSPanel86P_4.0.12",
                installedPackages = setOf("com.eWeLinkControlPanel", "com.smatek.test"),
                pathExists = { it == "/oem/ember-host" || it == "/proc/vendor/relay_first" },
                physicalWidthPx = 480,
                physicalHeightPx = 480,
                factoryDensityDpi = 160,
            ),
        )
        // Even with an empty product_version, presence of com.eWeLink* or com.coolkit* excludes both profiles.
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = setOf("com.eWeLinkControlPanel", "com.smatek.test"),
                pathExists = { it == "/sys/devices/platform/twi.1" },
                physicalWidthPx = 480,
                physicalHeightPx = 480,
                factoryDensityDpi = 160,
            ),
        )
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = setOf("com.coolkit.bridge", "com.sznaner.gateway"),
                pathExists = { it == "/proc/vendor/relay_first" },
                physicalWidthPx = 480,
                physicalHeightPx = 480,
                factoryDensityDpi = 160,
            ),
        )
        // Bare px30_evb with no Smatek/Sznaner markers stays empty so nspanel-pro fallback keeps matching.
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = emptySet(),
                pathExists = { false },
            ),
        )
        // Unavailable installed-package inventory must fail closed even when path markers exist.
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = null,
                pathExists = { it == "/proc/vendor/relay_first" || it == "/sys/devices/platform/twi.1" },
                physicalWidthPx = 480,
                physicalHeightPx = 480,
                factoryDensityDpi = 160,
            ),
        )
        // Every Smatek route requires 480x480 physical geometry and 160 dpi factory density:
        // twi.1 or other Smatek markers at 1280x800, 750x1334, or wrong factory density never match.
        for (markerPath in listOf(
            "/oem/ember-host",
            "/system/app/ty_launcher",
            "/sys/devices/platform/twi.1",
            "/sys/bus/i2c/drivers/ls_stk3x3x",
        )) {
            assertEquals(
                "Smatek marker $markerPath at 1280x800 must not match",
                "",
                Px30EvbDisambiguator.classify(
                    model = "px30_evb",
                    device = "px30_evb",
                    productVersion = "",
                    installedPackages = emptySet(),
                    pathExists = { it == markerPath },
                    physicalWidthPx = 1280,
                    physicalHeightPx = 800,
                    factoryDensityDpi = 160,
                ),
            )
            assertEquals(
                "Smatek marker $markerPath at 240 dpi must not match",
                "",
                Px30EvbDisambiguator.classify(
                    model = "px30_evb",
                    device = "px30_evb",
                    productVersion = "",
                    installedPackages = emptySet(),
                    pathExists = { it == markerPath },
                    physicalWidthPx = 480,
                    physicalHeightPx = 480,
                    factoryDensityDpi = 240,
                ),
            )
        }
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = setOf("com.smatek.test"),
                pathExists = { false },
                physicalWidthPx = 750,
                physicalHeightPx = 1334,
                factoryDensityDpi = 240,
            ),
        )
        // Non-px30_evb boards never classify as a px30_evb variant.
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "rk3566_r",
                device = "rk3566_r",
                productVersion = "S9_Android_1.1.0",
                installedPackages = setOf("com.smatek.test"),
                pathExists = { it == "/sys/devices/platform/twi.1" },
                physicalWidthPx = 480,
                physicalHeightPx = 480,
                factoryDensityDpi = 160,
            ),
        )
    }

    @Test fun disambiguatorIdentifiesSmatekT6eAndSznanerPx30AcrossRuntimeMarkers() {
        // Smatek T6E/S6E via filesystem markers with 480x480 @ 160 dpi factory density
        for (markerPath in listOf(
            "/oem/ember-host",
            "/system/app/ty_launcher",
            "/sys/devices/platform/twi.1",
            "/sys/bus/i2c/drivers/ls_stk3x3x",
        )) {
            assertEquals(
                "marker $markerPath should classify as smatek-t6e",
                Px30EvbDisambiguator.VARIANT_SMATEK_T6E,
                Px30EvbDisambiguator.classify(
                    model = "px30_evb",
                    device = "rk30sdk",
                    productVersion = "",
                    installedPackages = emptySet(),
                    pathExists = { it == markerPath },
                    physicalWidthPx = 480,
                    physicalHeightPx = 480,
                    factoryDensityDpi = 160,
                ),
            )
        }
        // Smatek T6E/S6E via com.smatek.test + 480x480 @ 160 dpi without Sonoff packages
        assertEquals(
            Px30EvbDisambiguator.VARIANT_SMATEK_T6E,
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = setOf("com.smatek.test"),
                pathExists = { false },
                physicalWidthPx = 480,
                physicalHeightPx = 480,
                factoryDensityDpi = 160,
            ),
        )

        // Sznaner 86M (4"), FX (6.8"), and F7 (7") via /proc/vendor/relay_first, launcher paths, or com.sznaner.*
        assertEquals(
            Px30EvbDisambiguator.VARIANT_SZNANER,
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = emptySet(),
                pathExists = { it == "/proc/vendor/relay_first" },
                physicalWidthPx = 1280,
                physicalHeightPx = 800,
                factoryDensityDpi = 160,
            ),
        )
        for (markerPath in listOf("/system/app/launch_86m", "/system/app/spc_launch_a8")) {
            assertEquals(
                "path $markerPath should classify as sznaner",
                Px30EvbDisambiguator.VARIANT_SZNANER,
                Px30EvbDisambiguator.classify(
                    model = "px30_evb",
                    device = "rk30sdk",
                    productVersion = "",
                    installedPackages = emptySet(),
                    pathExists = { it == markerPath },
                ),
            )
        }
        for (pkg in listOf("com.sznaner.settings", "com.sznaner.pulldownmenu", "com.sznaner.gateway")) {
            assertEquals(
                "package $pkg should classify as sznaner",
                Px30EvbDisambiguator.VARIANT_SZNANER,
                Px30EvbDisambiguator.classify(
                    model = "px30_evb",
                    device = "rk30sdk",
                    productVersion = "",
                    installedPackages = setOf(pkg),
                    pathExists = { false },
                ),
            )
        }
    }

    @Test fun productionCollectorPreservesSmatekMatchAcrossDensityOverrideAndFailsClosedOnPackageQueryFailure() {
        // Case 1: wm density overridden to 200 dpi while physical display is 480x480 with factoryBaseDpi=160.
        val smatekContext = fakeContext(installedPackages = listOf("com.smatek.test"))
        val overriddenDisplay = DisplayObservation(
            physicalWidthPx = 480,
            physicalHeightPx = 480,
            viewportWidthPx = 480,
            viewportHeightPx = 480,
            factoryBaseDpi = 160,
            currentDpi = 200,
        )
        assertEquals(
            "com.smatek.test must keep matching when currentDpi is overridden to 200",
            Px30EvbDisambiguator.VARIANT_SMATEK_T6E,
            Px30EvbDisambiguator.fromContext(
                context = smatekContext,
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                observeDisplay = { overriddenDisplay },
                systemProp = { "" },
                pathExists = { false },
            ),
        )

        // Fallback to ro.sf.lcd_density when DisplayMetrics.DENSITY_DEVICE_STABLE is unavailable.
        val propOnlyDisplay = overriddenDisplay.copy(factoryBaseDpi = null)
        assertEquals(
            Px30EvbDisambiguator.VARIANT_SMATEK_T6E,
            Px30EvbDisambiguator.fromContext(
                context = smatekContext,
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                observeDisplay = { propOnlyDisplay },
                systemProp = { if (it == "ro.sf.lcd_density") "160" else "" },
                pathExists = { false },
            ),
        )

        // Case 2: twi.1 at 1280x800 through production collector must not match Smatek T6E/S6E.
        val largeDisplay = DisplayObservation(
            physicalWidthPx = 1280,
            physicalHeightPx = 800,
            viewportWidthPx = 1280,
            viewportHeightPx = 800,
            factoryBaseDpi = 160,
            currentDpi = 160,
        )
        assertEquals(
            "",
            Px30EvbDisambiguator.fromContext(
                context = fakeContext(installedPackages = emptyList()),
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                observeDisplay = { largeDisplay },
                systemProp = { "" },
                pathExists = { it == "/sys/devices/platform/twi.1" },
            ),
        )

        // Case 3: Failed package query (exception or null PackageManager) must fail closed even with path markers.
        val throwingContext = fakeContext(throwOnQuery = true)
        assertEquals(
            "throwing PackageManager must not bypass Sonoff exclusion for Sznaner path",
            "",
            Px30EvbDisambiguator.fromContext(
                context = throwingContext,
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                observeDisplay = { overriddenDisplay },
                systemProp = { "" },
                pathExists = { it == "/proc/vendor/relay_first" },
            ),
        )
        assertEquals(
            "throwing PackageManager must not bypass Sonoff exclusion for Smatek path",
            "",
            Px30EvbDisambiguator.fromContext(
                context = throwingContext,
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                observeDisplay = { overriddenDisplay },
                systemProp = { "" },
                pathExists = { it == "/sys/devices/platform/twi.1" },
            ),
        )
        assertEquals(
            "null context/PackageManager must fail closed",
            "",
            Px30EvbDisambiguator.fromContext(
                context = null,
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                observeDisplay = { overriddenDisplay },
                systemProp = { "" },
                pathExists = { it == "/proc/vendor/relay_first" },
            ),
        )
    }

    @Test fun registryResolvesSmatekT6eSznanerPx30AndNspanelProWithoutCollision() {
        // Smatek T6E/S6E resolves via either device=px30_evb or model=px30_evb when variant is smatek-t6e.
        assertEquals(
            "smatek-t6e-s6e",
            resolve(DeviceFacts("px30_evb", "px30_evb", "", px30EvbVariant = "smatek-t6e")).profile.id,
        )
        assertEquals(
            "smatek-t6e-s6e",
            resolve(DeviceFacts("px30_evb", "rk30sdk", "", px30EvbVariant = "smatek-t6e")).profile.id,
        )

        // Sznaner 86M/FX/F7 resolves via either device=px30_evb or model=px30_evb when variant is sznaner.
        assertEquals(
            "sznaner-px30",
            resolve(DeviceFacts("px30_evb", "px30_evb", "", px30EvbVariant = "sznaner")).profile.id,
        )
        assertEquals(
            "sznaner-px30",
            resolve(DeviceFacts("px30_evb", "rk30sdk", "", px30EvbVariant = "sznaner")).profile.id,
        )

        // Sonoff NSPanel Pro stays on nspanel-pro for bare px30_evb and for NSPanel*/s6_android_* firmware.
        assertEquals(
            "nspanel-pro",
            resolve(DeviceFacts("px30_evb", "px30_evb", "")).profile.id,
        )
        assertEquals(
            "nspanel-pro",
            resolve(DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_4.0.12")).profile.id,
        )
        assertEquals(
            "nspanel-pro",
            resolve(DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_4.0.12", px30EvbVariant = "smatek-t6e")).profile.id,
        )
        assertEquals(
            "nspanel-pro",
            resolve(DeviceFacts("px30_evb", "px30_evb", "NSPanel120P_4.0.12", px30EvbVariant = "sznaner")).profile.id,
        )
        assertEquals(
            "nspanel-pro-gen2",
            resolve(DeviceFacts("px30_evb", "PX30_Android11", "NSPanel86P_4.9.0")).profile.id,
        )
    }

    @Test fun smatekT6eProfileExposesSensorsClimateWebViewPolicyAndTamePackages() {
        val profile = resolve(DeviceFacts("px30_evb", "px30_evb", "", px30EvbVariant = "smatek-t6e")).profile
        assertEquals("smatek-t6e-s6e", profile.id)
        assertEquals(SuForm.ANDROID, profile.suForm)
        assertTrue(profile.appCanSu)
        assertEquals(ScreenOff.SU_BLPOWER, profile.screenOff)
        assertEquals(LedMechanism.NONE, profile.ledMechanism)
        assertEquals("Infrared (STK3x3x)", profile.proximityTech)
        assertEquals("Ambient light", profile.lightTech)
        assertTrue("optional CHT8305 twi.1 climate reader must be enabled", profile.hasCht8305)
        assertTrue("unmeasured experimental profile must not suppress log noise", profile.knownLogNoise.isEmpty())
        assertNull("unverified /dev/ttyS5 TYZS13 radio must not arm ezsp_mode before quiesce", profile.ezspMode)

        assertEquals(
            WebViewPolicy(abis = setOf("arm64-v8a", "armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = 138),
            profile.webViewPolicy,
        )
        assertEquals("lineageos-138-arm", profile.provisioning.webViewArtifactId)
        assertNotNull(profile.recommendedWebView)
        assertEquals("138.0.7204.63", profile.recommendedWebView?.version)

        val geometry = requireNotNull(profile.displayGeometry(480, 480))
        assertEquals(160, geometry.factoryBaseDpi)
        assertEquals(4.0, requireNotNull(geometry.physical).diagonalInches, 1e-6)
        assertNull(profile.displayGeometry(1280, 800))

        assertEquals(setOf("com.tuya.iotgateway.launcher"), profile.vendorHomePackages)
        val tameByPkg = profile.tameVendorCandidates.associateBy { it.pkg }
        assertTrue(
            "com.tuya.iotgateway.launcher must stay optional so stock HOME is not default-disabled",
            "com.tuya.iotgateway.launcher" in tameByPkg && !tameByPkg.getValue("com.tuya.iotgateway.launcher").defaultTame,
        )
        val recommendedTame = profile.tameVendorCandidates.filter { it.defaultTame }.map { it.pkg }.toSet()
        assertEquals(
            setOf("com.smatek.test", "com.rockchip.devicetest", "com.DeviceTest", "com.cghs.stresstest"),
            recommendedTame,
        )
    }

    @Test fun sznanerPx30ProfileCovers86mFxF7WithWh7714ucWebViewPolicyAndTamePackages() {
        val profile = resolve(DeviceFacts("px30_evb", "px30_evb", "", px30EvbVariant = "sznaner")).profile
        assertEquals("sznaner-px30", profile.id)
        assertEquals(SuForm.ANDROID, profile.suForm)
        assertTrue(profile.appCanSu)
        assertEquals(ScreenOff.SU_BLPOWER, profile.screenOff)
        assertEquals(LedMechanism.NONE, profile.ledMechanism)
        assertEquals("Infrared (WH7714UC)", profile.proximityTech)
        assertEquals("Ambient light", profile.lightTech)
        assertFalse(profile.hasCht8305)
        assertTrue("unmeasured experimental profile must not suppress log noise", profile.knownLogNoise.isEmpty())
        assertNull(profile.ezspMode)

        assertEquals(
            WebViewPolicy(abis = setOf("arm64-v8a", "armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = 138),
            profile.webViewPolicy,
        )
        assertEquals("lineageos-138-arm", profile.provisioning.webViewArtifactId)
        assertEquals("138.0.7204.63", profile.recommendedWebView?.version)

        val panel86m = requireNotNull(profile.displayGeometry(480, 480))
        assertEquals(160, panel86m.factoryBaseDpi)
        val panel86mPhysical = requireNotNull(panel86m.physical)
        assertEquals("86M", panel86mPhysical.variant)
        assertEquals(4.0, panel86mPhysical.diagonalInches, 1e-6)
        assertNull("1280x800 is shared by 6.8\" FX and 7\" F7 and stays undeclared", profile.displayGeometry(1280, 800))

        assertEquals(setOf("com.sznaner.bgmz9"), profile.vendorHomePackages)
        val tameByPkg = profile.tameVendorCandidates.associateBy { it.pkg }
        assertTrue(
            "com.sznaner.bgmz9 must stay optional so stock HOME is not default-disabled",
            "com.sznaner.bgmz9" in tameByPkg && !tameByPkg.getValue("com.sznaner.bgmz9").defaultTame,
        )
        assertTrue("com.sznaner.gateway" in tameByPkg && tameByPkg.getValue("com.sznaner.gateway").defaultTame)
        assertTrue("com.sznaner.pulldownmenu" in tameByPkg && tameByPkg.getValue("com.sznaner.pulldownmenu").defaultTame)
        assertTrue("com.sznaner.rotaryknob" in tameByPkg && tameByPkg.getValue("com.sznaner.rotaryknob").defaultTame)
        assertTrue("com.aispeech.ccui.setting" in tameByPkg && tameByPkg.getValue("com.aispeech.ccui.setting").defaultTame)
        assertTrue("com.spotify.music" in tameByPkg && !tameByPkg.getValue("com.spotify.music").defaultTame)
        assertFalse("com.android.settings must stay accessible", "com.android.settings" in tameByPkg)
        assertFalse("com.sznaner.settings is kept out of auto-tame list", "com.sznaner.settings" in tameByPkg)
    }

    @Suppress("DEPRECATION")
    private class StubPackageManager : MockPackageManager() {
        var packages: List<String> = emptyList()
        var throwOnQuery: Boolean = false

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun getInstalledPackages(flags: Int): MutableList<PackageInfo> {
            if (throwOnQuery) throw RuntimeException("package service unavailable")
            return packages.mapTo(mutableListOf()) { pkg ->
                PackageInfo().apply { packageName = pkg }
            }
        }
    }

    private fun fakeContext(
        installedPackages: List<String> = emptyList(),
        throwOnQuery: Boolean = false,
    ): Context {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocate = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        val pm = (allocate.invoke(unsafe, StubPackageManager::class.java) as StubPackageManager).apply {
            this.packages = installedPackages
            this.throwOnQuery = throwOnQuery
        }
        return object : ContextWrapper(null) {
            override fun getPackageManager(): PackageManager = pm
        }
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val filesDir = scratchDirectory("smatek-sznaner-px30-profile").toFile()
        return try {
            RuntimeProfileRegistry(
                filesDir = filesDir,
                preferences = MemoryPreferences(),
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ).resolveForStartup()
        } finally {
            filesDir.deleteRecursively()
        }
    }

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
