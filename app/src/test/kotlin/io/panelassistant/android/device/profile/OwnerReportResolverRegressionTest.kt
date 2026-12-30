package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.hardware.GpioControlRelays
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite pinning real owner-reported panel and device identities through the startup
 * resolver so later profile or matcher changes cannot mis-route known hardware.
 */
class OwnerReportResolverRegressionTest {

    @Test fun realOwnerPanelIdentitiesResolveToTheirExpectedBundledProfiles() {
        val cases = listOf(
            Case(
                label = "Sonoff NSPanel Pro 86P (4.0.12)",
                facts = DeviceFacts(
                    model = "px30_evb",
                    device = "px30_evb",
                    productVersion = "NSPanel86P_1.5.5",
                    buildDisplay = "4.0.12",
                    hardware = "rk30board",
                    board = "rk30sdk",
                    product = "px30_evb",
                    buildType = "userdebug",
                ),
                expectedId = "nspanel-pro",
            ),
            Case(
                label = "Sonoff NSPanel Pro 86P (4.10.0)",
                facts = DeviceFacts(
                    model = "px30_evb",
                    device = "px30_evb",
                    productVersion = "NSPanel86P_1.6.6",
                    buildDisplay = "4.10.0",
                    hardware = "rk30board",
                    board = "rk30sdk",
                    product = "px30_evb",
                    buildType = "userdebug",
                ),
                expectedId = "nspanel-pro",
            ),
            Case(
                label = "Sonoff NSPanel Pro 120P (3.7.0)",
                facts = DeviceFacts(
                    model = "px30_evb",
                    device = "px30_evb",
                    productVersion = "NSPanel120P_3.7.0",
                    buildDisplay = "3.7.0",
                    hardware = "rk30board",
                    board = "rk30sdk",
                    product = "px30_evb",
                    buildType = "userdebug",
                ),
                expectedId = "nspanel-pro",
            ),
            Case(
                label = "Sonoff NSPanel Pro 120P (4.10.0)",
                facts = DeviceFacts(
                    model = "px30_evb",
                    device = "px30_evb",
                    productVersion = "NSPanel120P_4.10.0",
                    buildDisplay = "4.10.0",
                    hardware = "rk30board",
                    board = "rk30sdk",
                    product = "px30_evb",
                    buildType = "userdebug",
                ),
                expectedId = "nspanel-pro",
            ),
            Case(
                label = "Sonoff NSPanel Pro Gen 2 (4.7.0)",
                facts = DeviceFacts(
                    model = "PX30_Android11",
                    device = "PX30_Android11",
                    productVersion = "ns_relay_4.7.0",
                    buildDisplay = "4.7.0",
                    hardware = "rk30board",
                    board = "rk30sdk",
                    product = "PX30_Android11",
                    buildType = "userdebug",
                ),
                expectedId = "nspanel-pro-gen2",
            ),
            Case(
                label = "Sonoff NSPanel Pro Gen 2 (4.10.0)",
                facts = DeviceFacts(
                    model = "PX30_Android11",
                    device = "PX30_Android11",
                    productVersion = "ns_relay_4.10.0",
                    buildDisplay = "4.10.0",
                    hardware = "rk30board",
                    board = "rk30sdk",
                    product = "PX30_Android11",
                    buildType = "userdebug",
                ),
                expectedId = "nspanel-pro-gen2",
            ),
            Case(
                label = "Electron / ZHICAI SMT1019 (WF2489T V2.0 user)",
                facts = DeviceFacts(
                    model = "rk3576_u",
                    device = "WF2489T",
                    productVersion = "",
                    buildDisplay = "ZX-SMT1019-R157-V2.0-10.1-GG-K2.15U-20260923",
                    hardware = "rk30board",
                    board = "rk30sdk",
                    product = "WF2489T",
                    buildType = "user",
                ),
                expectedId = "smt1019",
            ),
            Case(
                label = "Naner Q10 Pro (Allwinner A133 ceres-b3)",
                facts = DeviceFacts(
                    model = "A133",
                    device = "ceres-b3",
                    productVersion = "",
                    buildDisplay = "ceres_b3-userdebug 11 RP1A.201005.006 eng.and11.20241115.121124 test-keys",
                    hardware = "sun50iw10p1",
                    board = "exdroid",
                    product = "ceres_b3",
                    buildType = "userdebug",
                ),
                expectedId = "sznaner-q10-pro",
            ),
            Case(
                label = "Tuya TPA10 (2.6.8-beta.33)",
                facts = DeviceFacts(
                    model = "TPA10",
                    device = "tpa10",
                    productVersion = "",
                    buildDisplay = "tpa10-userdebug 11 RD2A.211001.002 2.6.8-beta.33 release-keys",
                    buildType = "userdebug",
                ),
                expectedId = "tpa10",
            ),
            Case(
                label = "Meta Portal 10\" 2nd gen (omni 3051392000021050)",
                facts = DeviceFacts(
                    model = "Portal",
                    device = "omni",
                    productVersion = "",
                    buildDisplay = "QKQ1.210213.001.3051392000021050",
                    buildType = "user",
                ),
                expectedId = "meta-portal-10-gen2",
            ),
            Case(
                label = "Shelly Wall Display XL (blake)",
                facts = DeviceFacts(
                    model = "blake",
                    device = "blake",
                    productVersion = "",
                    buildDisplay = "RD2A.211001.002 release-keys",
                    buildType = "user",
                ),
                expectedId = "shelly-wall-display-xl",
            ),
            Case(
                label = "Shelly Wall Display X1i (Cally)",
                facts = DeviceFacts(
                    model = "Cally",
                    device = "Cally",
                    productVersion = "",
                ),
                expectedId = "shelly-wall-display-x1i",
            ),
            Case(
                label = "Shelly Wall Display X2i (Jenna)",
                facts = DeviceFacts(
                    model = "Jenna",
                    device = "Jenna",
                    productVersion = "",
                ),
                expectedId = "shelly-wall-display-x2i",
            ),
            Case(
                label = "Amazon Fire HD 10 11th Gen (KFTRWI / trona PS7331.4494N)",
                facts = DeviceFacts(
                    model = "KFTRWI",
                    device = "trona",
                    productVersion = "",
                    buildDisplay = "PS7331.4494N",
                    buildType = "user",
                ),
                expectedId = "amazon-fire-hd-10-trona",
            ),
        )

        val gen1Doc = BundledProfileFixtures.bundledById.getValue("nspanel-pro").document
        cases.forEach { case ->
            val resolved = resolve(case.facts)
            assertEquals(case.label, case.expectedId, resolved.profile.id)
            if (case.expectedId == "nspanel-pro-gen2") {
                assertFalse("Gen 1 must never match ${case.label}", gen1Doc.matches(case.facts))
            }
        }
    }

    @Test fun sharedBoardAndUnknownOwnerHardwareStaysOnGeneric() {
        val sm06e = DeviceFacts(
            model = "SM06E",
            device = "SM06E",
            productVersion = "1.0.0",
            buildDisplay = "px30_evb-userdebug 8.1.0 OPM8.190605.003 162949 test-keys",
            hardware = "rk30board",
            board = "rk30sdk",
            product = "SM06E",
            buildType = "userdebug",
        )
        assertEquals(
            "SM06E must not classify as a px30_evb variant even with STK3x3x on a 480x480 display",
            "",
            Px30EvbDisambiguator.classify(
                model = sm06e.model,
                device = sm06e.device,
                productVersion = sm06e.productVersion,
                installedPackages = emptySet(),
                pathExists = { it == "/sys/bus/i2c/drivers/ls_stk3x3x" },
                physicalWidthPx = 480,
                physicalHeightPx = 480,
                factoryDensityDpi = 160,
            ),
        )

        val genericCases = listOf(
            "Rockchip SM06E 4-inch PX30 board" to sm06e,
            "Unbranded 8-inch rk3566_r (02MJ808)" to DeviceFacts(
                model = "rk3566_r",
                device = "rk3566_r",
                productVersion = "",
                buildDisplay = "XB-RK3566E-BZ-EN-02MJ808-SX-EDITION11-20260512",
                hardware = "rk30board",
                board = "rk30sdk",
                product = "rk3566_r",
                buildType = "userdebug",
            ),
            "Unbranded 10.1-inch rk3566_r (02MJ101)" to DeviceFacts(
                model = "rk3566_r",
                device = "rk3566_r",
                productVersion = "",
                buildDisplay = "XB-RK3566-NR-EN-02MJ101-HNH9365-EDITION11-20241010",
                hardware = "rk30board",
                board = "rk30sdk",
                product = "rk3566_r",
            ),
            "Electron Apolosign Calendar 15.6\" (FA1569T Android 16 EDLA)" to DeviceFacts(
                model = "Apolosign Calendar",
                device = "FA1569T",
                productVersion = "",
                buildDisplay = "FA1569T-R155-V2.0-15.6-77A-M1.0-EDLA-20251230",
                hardware = "rk30board",
                board = "RK3576-US",
                product = "DigitalSignage",
                buildType = "user",
            ),
            "Caxilysh A10 tablet sharing board=exdroid" to DeviceFacts(
                model = "A10",
                device = "A10",
                productVersion = "",
                buildDisplay = "863C_V28_A10_EEA_20250604",
                hardware = "sun55iw3p1",
                board = "exdroid",
                product = "A10_EEA",
                buildType = "user",
            ),
            "Crosscall Core-T4 sharing board=msm8953" to DeviceFacts(
                model = "Core-T4",
                device = "L810",
                productVersion = "",
                buildDisplay = "QKQ1.200407.002 release-keys",
                hardware = "qcom",
                board = "msm8953",
                product = "L810",
                buildType = "user",
            ),
            "Amazon Fire 7 9th Gen (KFMUWI)" to DeviceFacts(
                model = "KFMUWI",
                device = "mustang",
                productVersion = "",
                buildDisplay = "PS7331.4463N",
                buildType = "user",
            ),
            "Amazon Fire TV Cube 2nd Gen (AFTR / raven)" to DeviceFacts(
                model = "AFTR",
                device = "raven",
                productVersion = "",
                buildDisplay = "PS7713.5443N",
                hardware = "amlogic",
                board = "raven",
                product = "raven",
                buildType = "user",
            ),
            "Amazon Fire TV (AFTDCT31 / duckie)" to DeviceFacts(
                model = "AFTDCT31",
                device = "duckie",
                productVersion = "",
                buildDisplay = "PS7697.4800N",
                hardware = "m7632",
                board = "m7632",
                product = "duckie",
                buildType = "user",
            ),
            "Hisense Toshiba TV (songshan)" to DeviceFacts(
                model = "Toshiba TV",
                device = "songshan",
                productVersion = "",
                buildDisplay = "RTT2.220118.001",
                hardware = "m7632",
                board = "his9612",
                product = "songshan_emT",
                buildType = "user",
            ),
            "SEI Robotics Thomson 140G (YZF)" to DeviceFacts(
                model = "Thomson 140G",
                device = "YZF",
                productVersion = "",
                buildDisplay = "URO4.260304.084.16076415",
                hardware = "amlogic",
                board = "YZF",
                product = "SEI700STHSG",
                buildType = "user",
            ),
            "CEPTER CTABNEXUSG (Android 16)" to DeviceFacts(
                model = "CTABNEXUSG",
                device = "CTABNEXUSG",
                productVersion = "",
                buildDisplay = "JF196U.B0.JY.MT8786.64.17132.V01.20260114",
                hardware = "mt8786",
                board = "tb8786p1_64_k66",
                product = "CTABNEXUSG",
                buildType = "user",
            ),
            "Samsung Galaxy Tab A8 Android 15 GSI (SM-X200)" to DeviceFacts(
                model = "SM-X200",
                device = "gta8wifi",
                productVersion = "",
                buildDisplay = "treble_arm64_bgN-userdebug 15 BP1A.250505.005",
                hardware = "ums512_25c10",
                board = "ums512_25c10",
                product = "gta8wifixx",
                buildType = "userdebug",
            ),
            "Samsung Galaxy Tab A 8.0 (SM-T290)" to DeviceFacts(
                model = "SM-T290",
                device = "gtowifi",
                productVersion = "",
                buildDisplay = "RP1A.200720.012.T290XXS5CWG5",
                hardware = "qcom",
                product = "gtowifixx",
                buildType = "user",
            ),
            "Xiaomi MI 9 (cepheus)" to DeviceFacts(
                model = "MI 9",
                device = "cepheus",
                productVersion = "",
                buildDisplay = "RKQ1.200826.002 test-keys",
                hardware = "qcom",
                board = "cepheus",
                product = "cepheus_eea",
                buildType = "user",
            ),
            "Xiaomi Redmi Note 8T (willow Android 17)" to DeviceFacts(
                model = "Redmi Note 8T",
                device = "willow",
                productVersion = "",
                buildDisplay = "CP2A.260605.016",
                hardware = "qcom",
                board = "ginkgo",
                product = "willow",
                buildType = "user",
            ),
        )

        genericCases.forEach { (label, facts) ->
            assertEquals("$label must remain on generic", "generic", resolve(facts).profile.id)
        }
    }

    @Test fun zxSmt101SharesRk3566tWithoutUnlockingSmt156RelaysOrOutputs() {
        val builds = listOf(
            "ZX-SMT101-R128V1.2A-GG-10.1-J4.51-20241129",
            "ZX-SMT101-R128V1.2B-10.1-GG-J4.90-20250918",
        )
        builds.forEach { buildDisplay ->
            val facts = DeviceFacts(
                model = "rk3566_t",
                device = "rk3566_t",
                productVersion = "",
                buildDisplay = buildDisplay,
                hardware = "rk30board",
                board = "rk30sdk",
                product = "rk3566_t",
                buildType = "userdebug",
            )
            val resolved = resolve(facts)
            assertEquals(buildDisplay, "zx-smt156", resolved.profile.id)
            assertFalse(
                "ZX-SMT101 ($buildDisplay) must never unlock ZX-SMT156 relays",
                GpioControlRelays.boardMatches("zx-smt156", GpioControlRelays.SMT_RELAY_GPIOS, facts.device, facts.buildDisplay),
            )
            assertFalse(
                "ZX-SMT101 ($buildDisplay) must never unlock ZX-SMT156 digital outputs",
                GpioControlRelays.outputBoardMatches("zx-smt156", GpioControlRelays.SMT_DIGITAL_IO_GPIOS, facts.device, facts.buildDisplay),
            )
        }
    }

    @Test fun communityTierOwnerDevicesStayGenericOnAutoResolveAndMatchTheirUnofficialProfiles() {
        val thinkSmart = DeviceFacts(
            model = "Lenovo StarView",
            device = "starfire",
            productVersion = "",
            buildDisplay = "lineage_starfire-userdebug 8.1.0 OPM7.181205.001 d41d2fdda0 test-keys",
            lineageDevice = "starfire",
            buildType = "userdebug",
        )
        assertEquals("generic", resolve(thinkSmart).profile.id)
        assertTrue(
            BundledProfileFixtures.unofficialById
                .getValue("community.lenovo-thinksmart-view-lineageos")
                .document
                .matches(thinkSmart),
        )

        val pi4 = DeviceFacts(
            model = "Pi 4 Model B Rev 1.5",
            device = "rpi4",
            productVersion = "",
            buildDisplay = "aosp_rpi4-userdebug 17 CP4A.261205.010 eng dev-keys",
            buildType = "userdebug",
        )
        assertEquals("generic", resolve(pi4).profile.id)
        assertTrue(
            BundledProfileFixtures.unofficialById
                .getValue("community.rpi4-konstakang-lineageos")
                .document
                .matches(pi4),
        )
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val dir = scratchDirectory("owner-report-resolver-regression").toFile()
        return try {
            RuntimeProfileRegistry(
                filesDir = dir,
                preferences = MemoryPreferences(),
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ).resolveForStartup()
        } finally {
            dir.deleteRecursively()
        }
    }

    private data class Case(
        val label: String,
        val facts: DeviceFacts,
        val expectedId: String,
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
