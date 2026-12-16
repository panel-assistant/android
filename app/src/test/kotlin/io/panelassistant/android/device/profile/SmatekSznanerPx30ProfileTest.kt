package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.WebViewPolicy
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
                widthPx = 480,
                heightPx = 480,
                densityDpi = 160,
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
                widthPx = 480,
                heightPx = 480,
                densityDpi = 160,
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
                widthPx = 480,
                heightPx = 480,
                densityDpi = 160,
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
        // com.smatek.test alone on a non-480x480 panel (e.g. 120P 750x1334) must not classify as T6E.
        assertEquals(
            "",
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = setOf("com.smatek.test"),
                pathExists = { false },
                widthPx = 750,
                heightPx = 1334,
                densityDpi = 240,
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
                widthPx = 480,
                heightPx = 480,
                densityDpi = 160,
            ),
        )
    }

    @Test fun disambiguatorIdentifiesSmatekT6eAndSznanerPx30AcrossRuntimeMarkers() {
        // Smatek T6E/S6E via filesystem markers (/oem/ember-host, /sys/devices/platform/twi.1, ty_launcher, ls_stk3x3x)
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
                widthPx = 480,
                heightPx = 480,
                densityDpi = 160,
            ),
        )

        // Sznaner 86M (4"), FX (6.8"), and F7 (7") via /proc/vendor/relay_first or com.sznaner.* / launch_86m / spc_launch_a8
        assertEquals(
            Px30EvbDisambiguator.VARIANT_SZNANER,
            Px30EvbDisambiguator.classify(
                model = "px30_evb",
                device = "px30_evb",
                productVersion = "",
                installedPackages = emptySet(),
                pathExists = { it == "/proc/vendor/relay_first" },
                widthPx = 1280,
                heightPx = 800,
                densityDpi = 160,
            ),
        )
        for (pkg in listOf("com.sznaner.settings", "com.sznaner.pulldownmenu", "com.sznaner.gateway", "launch_86m", "spc_launch_a8")) {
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

        val recommendedTame = profile.tameVendorCandidates.filter { it.defaultTame }.map { it.pkg }.toSet()
        assertEquals(setOf("com.smatek.test", "com.rockchip.devicetest", "com.DeviceTest"), recommendedTame)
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

        val tameByPkg = profile.tameVendorCandidates.associateBy { it.pkg }
        assertTrue("com.sznaner.gateway" in tameByPkg && tameByPkg.getValue("com.sznaner.gateway").defaultTame)
        assertTrue("com.sznaner.pulldownmenu" in tameByPkg && tameByPkg.getValue("com.sznaner.pulldownmenu").defaultTame)
        assertTrue("com.sznaner.rotaryknob" in tameByPkg && tameByPkg.getValue("com.sznaner.rotaryknob").defaultTame)
        assertTrue("com.aispeech.ccui.setting" in tameByPkg && tameByPkg.getValue("com.aispeech.ccui.setting").defaultTame)
        assertTrue("com.spotify.music" in tameByPkg && !tameByPkg.getValue("com.spotify.music").defaultTame)
        assertFalse("com.android.settings must stay accessible", "com.android.settings" in tameByPkg)
        assertFalse("com.sznaner.settings is kept out of auto-tame list", "com.sznaner.settings" in tameByPkg)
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
