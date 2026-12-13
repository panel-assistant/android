package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.InstallOutcome
import io.panelassistant.android.util.InstalledApkReadback
import io.panelassistant.android.util.WebViewApk
import io.panelassistant.android.util.WebViewObservation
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
