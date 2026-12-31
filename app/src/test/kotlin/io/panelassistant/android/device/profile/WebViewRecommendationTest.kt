package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.InstallOutcome
import io.panelassistant.android.util.InstalledApkReadback
import io.panelassistant.android.util.WebViewApk
import io.panelassistant.android.util.WebViewInstalledSnapshot
import io.panelassistant.android.util.WebViewObservation
import io.panelassistant.android.util.WebViewOwnershipBinding
import io.panelassistant.android.util.WebViewPreSubmitCapture
import io.panelassistant.android.util.WebViewUpdate
import io.panelassistant.android.util.WebViewUpdateIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WebViewRecommendationTest {
    @Test fun `bundled profiles select the qualified WebView for each platform class`() {
        val expected = mapOf(
            "nspanel-pro" to WebViewSpec(
                url = "https://panel-assistant.io/downloads/webview/3fe65c631ce9b0f8e573198a783cf8ad1013aef02b83f04e7871952879b599cf.apk",
                version = "138.0.7204.63",
                certSha256 = "518325ef7f96c0d1194c2e856b040d636166ffb846717d72fa87f4fae5be7bbb",
                apkSha256 = "3fe65c631ce9b0f8e573198a783cf8ad1013aef02b83f04e7871952879b599cf",
                versionCode = 720406301L,
                size = 244902814L,
                abis = setOf("arm64-v8a", "armeabi-v7a"),
                minSdk = 26,
                maxSdk = 28,
            ),
            "tpa10" to WebViewSpec(
                url = "https://panel-assistant.io/downloads/webview/0dc261c3f37e9ac16a4f593ef316a097fc59815bb2082a8e38c519647bbcb3cc.apk",
                version = "156.0.8078.47",
                certSha256 = "32a2fc74d731105859e5a85df16d95f102d85b22099b8064c5d8915c61dad1e0",
                apkSha256 = "0dc261c3f37e9ac16a4f593ef316a097fc59815bb2082a8e38c519647bbcb3cc",
                versionCode = 807804700L,
                size = 98126751L,
                abis = setOf("armeabi-v7a"),
                minSdk = 29,
            ),
            "s9e" to WebViewSpec(
                url = "https://panel-assistant.io/downloads/webview/1319b1e76b4e1cb32d7019b6f7566ebb048e3c09bd0f344124122e58390b5939.apk",
                version = "150.0.7871.63",
                certSha256 = "32a2fc74d731105859e5a85df16d95f102d85b22099b8064c5d8915c61dad1e0",
                apkSha256 = "1319b1e76b4e1cb32d7019b6f7566ebb048e3c09bd0f344124122e58390b5939",
                versionCode = 787106301L,
                size = 262187199L,
                abis = setOf("arm64-v8a", "armeabi-v7a"),
                minSdk = 29,
            ),
        )

        // Exercise packaged YAML selection and validation, including its compiled artifact lookup.
        assertEquals(expected, expected.keys.associateWith { BundledProfileFixtures.profile(it).recommendedWebView })
    }

    @Test fun `nspanel pro android 8_1 panels admit the known-good 8_1 webview while gen2 android 11 omits it`() {
        val gen1Panels = listOf(
            DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_4.0.12"),
            DeviceFacts("px30_evb", "px30_evb", "NSPanel120P_4.0.12"),
        )
        for (facts in gen1Panels) {
            val resolved = resolve(facts)
            assertEquals("$facts", "nspanel-pro", resolved.profile.id)
            val spec = requireNotNull(resolved.profile.recommendedWebView) { "$facts must recommend an Android 8.1 WebView" }
            assertEquals("138.0.7204.63", spec.version)
            assertEquals(26, spec.minSdk)
            assertEquals(28, spec.maxSdk)
            assertTrue(setOf("arm64-v8a", "armeabi-v7a").all { it in spec.abis })
            val stageDir = scratchDirectory("webview-gen1").toFile()
            try {
                val owner = WebViewUpdate(
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                    candidate = { "lineageos-138-arm" to spec },
                    io = object : WebViewUpdateIo {
                        override val directory = stageDir
                        override fun observe() = WebViewObservation(
                            profileId = resolved.profile.id,
                            sdk = 27,
                            abis = setOf("arm64-v8a", "armeabi-v7a"),
                            processId = "proc-1",
                            pid = 1,
                            processStartedMs = 100L,
                            providerPackage = "com.android.webview",
                            versionName = "107.0.5304.105",
                            versionCode = 530410501L,
                            signers = setOf(spec.certSha256),
                            installerPackage = null,
                            playManaged = false,
                            engineVersion = "107.0.5304.105",
                            route = "su",
                        )
                        override fun inspect(file: File): WebViewApk? = null
                        override fun readReceipt(): JSONObject? = null
                        override fun writeReceipt(receipt: JSONObject) = Unit
                        override fun deleteReceipt() = Unit
                        override fun download(spec: WebViewSpec, destination: File): String? = null
                        override fun installedReadback(spec: WebViewSpec) = InstalledApkReadback.DIFFERENT
                        override fun readOwnership(): JSONObject? = null
                        override fun writeOwnership(record: JSONObject) = Unit
                        override fun currentBinding(): WebViewOwnershipBinding? = null
                        override fun captureOwnershipPreSubmit(pkg: String): WebViewPreSubmitCapture? = null
                        override fun readInstalledPackageSnapshot(pkg: String): WebViewInstalledSnapshot? = null
                        override suspend fun install(file: File, beforeSubmit: () -> InstallOutcome.Failure?) = InstallOutcome.Succeeded
                    },
                )
                val status = owner.observe()
                assertTrue("$facts should be eligible for WebView upgrade: $status", status.getBoolean("eligible"))
                assertEquals("lineageos-138-arm", status.getJSONObject("candidate").getString("artifact_id"))
            } finally {
                stageDir.deleteRecursively()
            }
        }

        val gen2 = resolve(DeviceFacts("PX30_Android11", "PX30_Android11", "NSPanel86P_4.9.0"))
        assertEquals("nspanel-pro-gen2", gen2.profile.id)
        assertNull("Gen 2 Android 11 must not recommend the Android 8.1 maxSdk=28 WebView pin", gen2.profile.recommendedWebView)
        assertFalse(gen2.profile.provisioning.webViewArtifactId != null)
    }

    @Test fun `profiles expose exact ABI, provider and Chromium ceiling policy`() {
        val tpa10 = BundledProfileFixtures.profile("tpa10")
        assertEquals(
            WebViewPolicy(
                abis = setOf("armeabi-v7a"),
                providers = setOf("com.android.webview"),
                maxMajor = null,
                launchOptions = ProfileWebViewLaunchOptions(gpuMemoryMb = 128, gpuProgramCacheKb = 16384),
            ),
            tpa10.webViewPolicy,
        )
        assertEquals("lineageos-156-arm", tpa10.provisioning.webViewArtifactId)

        val s9e = BundledProfileFixtures.profile("s9e")
        assertEquals(
            WebViewPolicy(abis = setOf("arm64-v8a", "armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = null),
            s9e.webViewPolicy,
        )
        assertEquals("lineageos-150-arm64", s9e.provisioning.webViewArtifactId)

        val gen1 = BundledProfileFixtures.profile("nspanel-pro")
        assertEquals(
            WebViewPolicy(abis = setOf("arm64-v8a", "armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = 138),
            gen1.webViewPolicy,
        )
        assertEquals("lineageos-138-arm", gen1.provisioning.webViewArtifactId)

        val thinkSmart = BundledProfileFixtures.unofficial
            .single { it.document.id == "community.lenovo-thinksmart-view-lineageos" }
            .profile()
        assertEquals(
            WebViewPolicy(abis = setOf("armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = 138),
            thinkSmart.webViewPolicy,
        )
        assertNull(thinkSmart.recommendedWebView)
    }

    @Test fun `profile validator rejects mismatched WebView ABI, provider and Chromium ceiling declarations`() {
        val base = BundledProfileFixtures.bundledById.getValue("tpa10").document
        fun validate(webView: ProfileWebViewProvisioning): List<ProfileIssue> =
            ProfileValidator.validate(
                base.copy(
                    provisioning = base.provisioning.copy(
                        software = base.provisioning.software.copy(webView = webView),
                    ),
                ),
                BuildConfig.VERSION_NAME,
                bundled = false,
            ).filter { it.severity == ProfileIssueSeverity.ERROR }

        // Valid newest-known-good 32-bit TPA10 declaration passes.
        assertTrue(
            validate(ProfileWebViewProvisioning("lineageos-156-arm", listOf("armeabi-v7a"), listOf("com.android.webview"))).isEmpty(),
        )
        // Constraint-only WebView declaration (no pinned artifact, as on ThinkSmart View) is valid and adds no install risk.
        val constraintOnly = base.copy(
            provisioning = base.provisioning.copy(
                software = base.provisioning.software.copy(
                    webView = ProfileWebViewProvisioning(null, listOf("armeabi-v7a"), listOf("com.android.webview"), 138),
                ),
            ),
        )
        assertTrue(ProfileValidator.validate(constraintOnly, BuildConfig.VERSION_NAME, bundled = false).none { it.severity == ProfileIssueSeverity.ERROR })
        assertFalse(ProfileRisk.WEBVIEW_INSTALL in ProfileValidator.risks(constraintOnly, overridesBundled = false))

        // Empty webview block is refused.
        assertTrue(validate(ProfileWebViewProvisioning()).any { it.path == "provisioning.software.webview" })
        // Unknown or duplicate ABI is refused.
        assertTrue(validate(ProfileWebViewProvisioning("lineageos-156-arm", listOf("mips"))).any { it.path == "provisioning.software.webview.abis[0]" })
        assertTrue(validate(ProfileWebViewProvisioning("lineageos-156-arm", listOf("armeabi-v7a", "armeabi-v7a"))).any { it.path == "provisioning.software.webview.abis[1]" })
        // Invalid or duplicate provider is refused.
        assertTrue(validate(ProfileWebViewProvisioning("lineageos-156-arm", providers = listOf("not a pkg"))).any { it.path == "provisioning.software.webview.providers[0]" })
        assertTrue(validate(ProfileWebViewProvisioning("lineageos-156-arm", providers = listOf("com.android.webview", "com.android.webview"))).any { it.path == "provisioning.software.webview.providers[1]" })
        // Out-of-range max_major is refused.
        assertTrue(validate(ProfileWebViewProvisioning(maxMajor = 0)).any { it.path == "provisioning.software.webview.max_major" })
        // 32-bit-only artifact (lineageos-156-arm) is refused when the profile requires arm64-v8a.
        assertTrue(
            validate(ProfileWebViewProvisioning("lineageos-156-arm", listOf("arm64-v8a", "armeabi-v7a"), listOf("com.android.webview")))
                .any { it.path == "provisioning.software.webview.artifact" && "arm64-v8a" in it.message },
        )
        // com.android.webview artifact is refused when the profile only allows com.google.android.webview.
        assertTrue(
            validate(ProfileWebViewProvisioning("lineageos-156-arm", listOf("armeabi-v7a"), listOf("com.google.android.webview")))
                .any { it.path == "provisioning.software.webview.artifact" && "com.android.webview" in it.message },
        )
        // Chromium 150 artifact is refused when the profile caps Chromium at 138.
        assertTrue(
            validate(ProfileWebViewProvisioning("lineageos-150-arm64", listOf("arm64-v8a", "armeabi-v7a"), listOf("com.android.webview"), maxMajor = 138))
                .any { it.path == "provisioning.software.webview.artifact" && "138" in it.message },
        )

        // Schema metadata advertises the new fields and effective configuration hashes them.
        val schemaPaths = ProfileMetadata.schema.fields.map { it.path }.toSet()
        assertTrue(
            setOf(
                "provisioning.software.webview.artifact",
                "provisioning.software.webview.abis",
                "provisioning.software.webview.providers",
                "provisioning.software.webview.max_major",
            ).all { it in schemaPaths },
        )
        val roundTripped = ProfileYaml.parse(ProfileYaml.serialize(base))
        assertEquals(base.provisioning.software.webView, roundTripped.document?.provisioning?.software?.webView)
        val uncappedHash = ProfileEffectiveConfiguration.of(base, ProfileOrigin.BUNDLED).sha256
        val cappedHash = ProfileEffectiveConfiguration.of(
            base.copy(
                provisioning = base.provisioning.copy(
                    software = base.provisioning.software.copy(
                        webView = base.provisioning.software.webView!!.copy(maxMajor = 156),
                    ),
                ),
            ),
            ProfileOrigin.BUNDLED,
        ).sha256
        assertTrue("changing WebView policy must change effective configuration", uncappedHash != cappedHash)
    }

    @Test fun `profiles using WebView policy fields require 1_1_0-rc1 and are refused by 1_0_8 cores`() {
        val updated = listOf(
            BundledProfileFixtures.bundledById.getValue("amazon-fire-hd-10-trona"),
            BundledProfileFixtures.bundledById.getValue("tpa10"),
            BundledProfileFixtures.bundledById.getValue("s9e"),
            BundledProfileFixtures.bundledById.getValue("nspanel-pro"),
            BundledProfileFixtures.bundledById.getValue("sunworld-p76s01"),
            BundledProfileFixtures.bundledById.getValue("meta-portal"),
            BundledProfileFixtures.bundledById.getValue("meta-portal-10-gen2"),
            BundledProfileFixtures.bundledById.getValue("smt1019"),
            BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x1"),
            BundledProfileFixtures.unofficialById.getValue("community.lenovo-smart-display-7"),
            BundledProfileFixtures.unofficialById.getValue("community.lenovo-smart-display-8-10"),
            BundledProfileFixtures.unofficialById.getValue("community.lenovo-thinksmart-view-lineageos"),
            BundledProfileFixtures.unofficialById.getValue("community.sunworld-yc-sm55p-p76s01"),
            BundledProfileFixtures.unofficialById.getValue("community.amazon-echo-show-lineageos18"),
            BundledProfileFixtures.unofficialById.getValue("community.amazon-echo-spot-lineageos18"),
            BundledProfileFixtures.unofficialById.getValue("community.cronos-lineageos18"),
            BundledProfileFixtures.unofficialById.getValue("community.lenovo-smart-clock-2"),
            BundledProfileFixtures.unofficialById.getValue("community.jbl-link-view"),
        )
        updated.forEach { loaded ->
            val expectedMinCore = if (
                loaded.document.provisioning.software.webView?.launchOptions != null ||
                loaded.document.hardware.cameraOwnLight
            ) {
                "1.1.0-rc2"
            } else {
                "1.1.0-rc1"
            }
            assertEquals(loaded.document.id, expectedMinCore, loaded.document.requires.minCoreVersion)
            val isBundled = loaded.file.parentFile?.name == "device-profiles"
            val olderCores = buildList {
                addAll(listOf("1.0.0", "1.0.8", "1.0.9"))
                if (expectedMinCore == "1.1.0-rc2") add("1.1.0-rc1")
            }
            for (olderCore in olderCores) {
                val issues = ProfileValidator.validate(loaded.document, olderCore, bundled = isBundled)
                assertTrue(
                    "${loaded.document.id} must be rejected on $olderCore before import",
                    issues.any { it.path == "requires.min_core_version" && it.presentation?.code == "core-version-required" },
                )
            }
            val capableCores = if (expectedMinCore == "1.1.0-rc2") listOf("1.1.0-rc2", "1.1.0") else listOf("1.1.0-rc1", "1.1.0")
            for (capableCore in capableCores) {
                val issues = ProfileValidator.validate(loaded.document, capableCore, bundled = isBundled)
                assertTrue(
                    "${loaded.document.id} must import cleanly on $capableCore: $issues",
                    issues.none { it.severity == ProfileIssueSeverity.ERROR },
                )
            }
        }
        // A legacy profile using only provisioning.software.webview.artifact keeps importing on 1.0.8.
        val legacyBase = BundledProfileFixtures.bundledById.getValue("tpa10").document
        val legacy = legacyBase.copy(
            requires = legacyBase.requires.copy(minCoreVersion = "1.0.0"),
            provisioning = legacyBase.provisioning.copy(
                software = legacyBase.provisioning.software.copy(
                    webView = ProfileWebViewProvisioning(artifact = "lineageos-156-arm"),
                ),
            ),
        )
        assertTrue(
            ProfileValidator.validate(legacy, "1.0.8", bundled = false).none { it.severity == ProfileIssueSeverity.ERROR },
        )
    }

    @Test fun `fleet profiles classify all four WebView provider regimes and pure-ABI bounds`() {
        val sunworld = BundledProfileFixtures.profile("sunworld-p76s01").webViewPolicy
        assertEquals(WebViewPolicy.ProviderRegime.GOOGLE_ONLY, sunworld.providerRegime)
        assertEquals(setOf("arm64-v8a"), sunworld.abis)
        assertFalse("Sunworld P76S01 must refuse AOSP com.android.webview", sunworld.admitsPackage("com.android.webview"))
        assertTrue(sunworld.admitsPackage("com.google.android.webview"))
        assertFalse("Sunworld P76S01 must refuse 32-bit-only WebView APKs", WebViewUpdate.abisCompatible(setOf("arm64-v8a"), setOf("armeabi-v7a"), sunworld))
        assertTrue(WebViewUpdate.abisCompatible(setOf("arm64-v8a"), setOf("arm64-v8a"), sunworld))

        for (portalId in listOf("meta-portal", "meta-portal-10-gen2", "meta-portal-go")) {
            val portal = BundledProfileFixtures.profile(portalId).webViewPolicy
            assertEquals(WebViewPolicy.ProviderRegime.LOCKED_VENDOR, portal.providerRegime)
            assertFalse("$portalId must refuse AOSP com.android.webview", portal.admitsPackage("com.android.webview"))
            assertFalse("$portalId must refuse Google WebView", portal.admitsPackage("com.google.android.webview"))
            assertTrue(portal.admitsPackage("com.facebook.portal.webview"))
            assertEquals(
                "https://panel-assistant.io/go/update-webview#vendor-locked-panels",
                io.panelassistant.android.http.webViewUpdateSteps(portalId, portal),
            )
        }
        val fireHd10 = BundledProfileFixtures.profile("amazon-fire-hd-10-trona").webViewPolicy
        assertEquals(WebViewPolicy.ProviderRegime.LOCKED_VENDOR, fireHd10.providerRegime)
        assertEquals(setOf("arm64-v8a", "armeabi-v7a"), fireHd10.abis)
        assertEquals(setOf("com.amazon.webview.chromium"), fireHd10.providers)
        assertFalse("Fire HD 10 must refuse AOSP com.android.webview", fireHd10.admitsPackage("com.android.webview"))
        assertFalse("Fire HD 10 must refuse Google WebView", fireHd10.admitsPackage("com.google.android.webview"))
        assertTrue(fireHd10.admitsPackage("com.amazon.webview.chromium"))
        assertEquals(
            "https://panel-assistant.io/go/update-webview#vendor-locked-panels",
            io.panelassistant.android.http.webViewUpdateSteps("amazon-fire-hd-10-trona", fireHd10),
        )
        assertEquals("meta-portal-go", resolve(DeviceFacts("Portal", "terry", "")).profile.id)
        for (codename in listOf("aloha", "ohana", "cipher")) {
            assertEquals("meta-portal", resolve(DeviceFacts("Portal", codename, "")).profile.id)
        }
        assertEquals(
            "https://panel-assistant.io/go/update-webview#provider-regimes",
            io.panelassistant.android.http.webViewUpdateSteps("sunworld-p76s01", sunworld),
        )
        // Imported community Sunworld profile routes by declared regime, not bundled profile ID.
        val communitySunworld = BundledProfileFixtures.unofficialById.getValue("community.sunworld-yc-sm55p-p76s01").profile().webViewPolicy
        assertEquals(WebViewPolicy.ProviderRegime.GOOGLE_ONLY, communitySunworld.providerRegime)
        assertEquals(
            "https://panel-assistant.io/go/update-webview#provider-regimes",
            io.panelassistant.android.http.webViewUpdateSteps("community.sunworld-yc-sm55p-p76s01", communitySunworld),
        )

        val smt1019 = BundledProfileFixtures.profile("smt1019").webViewPolicy
        assertEquals(WebViewPolicy.ProviderRegime.MULTI_PROVIDER, smt1019.providerRegime)
        assertTrue(smt1019.admitsPackage("com.android.webview"))
        assertTrue(smt1019.admitsPackage("com.google.android.webview"))
        assertTrue("SMT1019 must admit arm64-only Google WebView", WebViewUpdate.abisCompatible(setOf("arm64-v8a", "armeabi-v7a"), setOf("arm64-v8a"), smt1019))
        assertTrue("SMT1019 must admit dual-ABI WebView", WebViewUpdate.abisCompatible(setOf("arm64-v8a", "armeabi-v7a"), setOf("arm64-v8a", "armeabi-v7a"), smt1019))
        assertFalse("SMT1019 must refuse 32-bit-only WebView", WebViewUpdate.abisCompatible(setOf("arm64-v8a", "armeabi-v7a"), setOf("armeabi-v7a"), smt1019))

        // Generic APK admission must classify Google WebView as a WebView candidate on a locked Portal and refuse it.
        val portalPolicy = BundledProfileFixtures.profile("meta-portal-10-gen2").webViewPolicy
        val portalDecision = WebViewUpdate.evaluateGenericCandidate(
            candidate = io.panelassistant.android.util.GenericWebViewCandidate(
                pkg = "com.google.android.webview",
                versionName = "140.0.0.0",
                versionCode = 740000000L,
                signers = setOf("a".repeat(64)),
                minSdk = 29,
                abis = setOf("arm64-v8a", "armeabi-v7a"),
            ),
            activePolicy = portalPolicy,
            currentProviderPackage = { "com.facebook.portal.webview" },
            observe = {
                WebViewObservation(
                    profileId = "meta-portal-10-gen2",
                    sdk = 29,
                    abis = setOf("arm64-v8a", "armeabi-v7a"),
                    processId = "proc-1",
                    pid = 1,
                    processStartedMs = 100L,
                    providerPackage = "com.facebook.portal.webview",
                    versionName = "131.0.6778.39",
                    versionCode = 677803900L,
                    signers = setOf("b".repeat(64)),
                    installerPackage = null,
                    playManaged = false,
                    engineVersion = "131.0.6778.39",
                    route = "adb",
                )
            },
        )
        assertTrue(
            "Google WebView APK must be refused (not NotWebView) on locked Meta Portal: $portalDecision",
            portalDecision is io.panelassistant.android.util.GenericWebViewDecision.Refused &&
                portalDecision.refusal.reason == "different_provider",
        )

        // HealthAudit localized presentation preserves the regime-specific guide URL alongside legacy HTML.
        val portalGuide = io.panelassistant.android.http.webViewUpdateSteps("meta-portal-10-gen2", portalPolicy)
        val presented = io.panelassistant.android.http.HealthAudit.presentation(
            io.panelassistant.android.http.HealthAudit.Finding(
                io.panelassistant.android.http.HealthAudit.Kind.WEBVIEW_OLD,
                "com.facebook.portal.webview 107.0.0.0",
            ),
            targetChromium = 110,
            guideUrl = portalGuide,
        )
        assertEquals(portalGuide, presented?.params?.get("guide_url"))

        val shellyX1 = BundledProfileFixtures.profile("shelly-wall-display-x1").webViewPolicy
        assertEquals(WebViewPolicy.ProviderRegime.MULTI_PROVIDER, shellyX1.providerRegime)
        assertEquals(setOf("armeabi-v7a"), shellyX1.abis)
        assertEquals(119, shellyX1.maxMajor)
        assertTrue(shellyX1.admitsPackage("com.google.android.webview"))
        assertTrue(shellyX1.admitsPackage("com.android.webview"))
        assertFalse(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("arm64-v8a"), shellyX1))
        assertTrue(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("armeabi-v7a"), shellyX1))

        // Aggregate legacy Shelly and exact X2 profiles must not inherit X1-only Android 7 / 119 caps.
        assertEquals(WebViewPolicy.EMPTY, BundledProfileFixtures.profile("shelly-wall-display").webViewPolicy)
        assertEquals(WebViewPolicy.EMPTY, BundledProfileFixtures.profile("shelly-wall-display-x2").webViewPolicy)

        for (echoId in listOf(
            "community.amazon-echo-show-lineageos18",
            "community.amazon-echo-spot-lineageos18",
            "community.cronos-lineageos18",
        )) {
            val echoPolicy = BundledProfileFixtures.unofficialById.getValue(echoId).profile().webViewPolicy
            assertEquals(echoId, WebViewPolicy.ProviderRegime.MULTI_PROVIDER, echoPolicy.providerRegime)
            assertEquals(echoId, setOf("armeabi-v7a"), echoPolicy.abis)
            assertFalse(echoId, WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("arm64-v8a"), echoPolicy))
            assertTrue(echoId, WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("armeabi-v7a"), echoPolicy))
        }

        val clock2Policy = BundledProfileFixtures.unofficialById.getValue("community.lenovo-smart-clock-2").profile().webViewPolicy
        assertEquals(WebViewPolicy.ProviderRegime.AOSP_ONLY, clock2Policy.providerRegime)
        assertEquals(setOf("armeabi-v7a"), clock2Policy.abis)
        assertNull(clock2Policy.maxMajor)
        assertFalse(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("arm64-v8a"), clock2Policy))
        assertTrue(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("armeabi-v7a"), clock2Policy))

        val jblPolicy = BundledProfileFixtures.unofficialById.getValue("community.jbl-link-view").profile().webViewPolicy
        assertEquals(WebViewPolicy.ProviderRegime.AOSP_ONLY, jblPolicy.providerRegime)
        assertEquals(setOf("armeabi-v7a"), jblPolicy.abis)
        assertEquals(138, jblPolicy.maxMajor)
        assertFalse(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("arm64-v8a"), jblPolicy))
        assertTrue(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("armeabi-v7a"), jblPolicy))

        // Native helper staging selects the exact slice for pure arm64-v8a-only and pure armeabi-v7a-only panels.
        assertEquals("hapaneld-helper-arm64", io.panelassistant.android.util.helperAssetName(listOf("arm64-v8a")))
        assertEquals("hapaneld-helper-arm", io.panelassistant.android.util.helperAssetName(listOf("armeabi-v7a")))
        assertNull(io.panelassistant.android.util.helperAssetName(listOf("x86_64")))
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val dir = scratchDirectory("webview-profile").toFile()
        return try {
            RuntimeProfileRegistry(
                filesDir = dir,
                preferences = object : ProfilePreferences {
                    private val values = mutableMapOf<String, Any?>()
                    override fun getString(key: String, default: String): String = values[key] as? String ?: default
                    override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
                    override fun put(vararg values: Pair<String, Any?>): Boolean {
                        values.forEach { (k, v) -> if (v == null) this.values.remove(k) else this.values[k] = v }
                        return true
                    }
                },
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ).resolveForStartup()
        } finally {
            dir.deleteRecursively()
        }
    }
}
