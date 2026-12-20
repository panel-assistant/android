package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.config.TamePackagePolicy
import io.panelassistant.android.config.Validation
import io.panelassistant.android.device.BacklightRoute
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.http.profileFactKeys
import io.panelassistant.android.http.webViewUpdateSteps
import io.panelassistant.android.sensors.BatteryTelemetry
import io.panelassistant.android.storage.EmmcWearCollector
import io.panelassistant.android.storage.EmmcWearSource
import io.panelassistant.android.storage.EmmcWearStatus
import io.panelassistant.android.storage.StorageUsagePaths
import io.panelassistant.android.storage.measurePanelStorage
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.GenericWebViewCandidate
import io.panelassistant.android.util.GenericWebViewDecision
import io.panelassistant.android.util.WebViewObservation
import io.panelassistant.android.util.WebViewUpdate
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end caller coverage for the Amazon Fire HD 10 (11th Gen, trona / KFTRWI, Fire OS 7.3.3.1)
 * device profile, WebView provider lock, rootless taming exclusions, and StatFs-only storage fallback.
 */
class AmazonFireHd10ProfileTest {

    @Test fun resolvesExactKftrwiTronaIdentityAndRejectsOtherFireTablets() {
        val exact = resolve(DeviceFacts("KFTRWI", "trona", "", "PS7331.4494N"))
        assertEquals("amazon-fire-hd-10-trona", exact.profile.id)

        // Case-insensitive match holds through RuntimeProfileRegistry normalization.
        val lower = resolve(DeviceFacts("kftrwi", "TRONA", "", "PS7331.4494N"))
        assertEquals("amazon-fire-hd-10-trona", lower.profile.id)

        // Fire HD 10 Plus (KFTRPWI) and other Fire tablet models or unrelated trona boards must fall back to generic.
        listOf(
            DeviceFacts("KFTRPWI", "trona", "", "PS7331.4494N"),
            DeviceFacts("KFTRWI", "mustang", "", "PS7331.4494N"),
            DeviceFacts("KFMAWI", "onyx", "", "PS7331.4494N"),
            DeviceFacts("KFTBWI", "trona", "", "PS7331.4494N"),
            DeviceFacts("Fire HD 10", "trona", "", "PS7331.4494N"),
        ).forEach { nonMatch ->
            assertEquals("Expected generic fallback for $nonMatch", "generic", resolve(nonMatch).profile.id)
        }
    }

    @Test fun exposesHardwareCapabilitiesBrightnessBoundsBatteryAndDisplayGeometry() {
        val loaded = BundledProfileFixtures.bundledById.getValue("amazon-fire-hd-10-trona")
        val profile = resolve(DeviceFacts("KFTRWI", "trona", "", "PS7331.4494N")).profile

        assertEquals("Amazon", profile.manufacturer)
        assertEquals("Fire HD 10 (11th Gen)", profile.model)
        assertEquals("mt8183", profile.socClass)
        assertEquals("MediaTek MT8183 · 4× Arm Cortex-A73 + 4× Arm Cortex-A53 · introduced 2018", requireNotNull(profile.soc).displayText())

        assertEquals(SuForm.NONE, profile.suForm)
        assertFalse("Fire OS stock ROM has no app su", profile.appCanSu)
        assertTrue("com.android.launcher3 provides Recents", profile.hasRecents)
        assertEquals(setOf("com.amazon.firelauncher"), profile.vendorHomePackages)

        assertEquals(ScreenOff.SCREEN_TIMEOUT, profile.screenOff)
        assertEquals(BacklightRoute.SETTING, profile.backlightRoute)
        assertEquals(3, profile.minBrightness)
        assertEquals(true, profile.batteryDeclared)
        assertEquals(true, profile.hasPhysicalButtons)
        assertNull("camera stays omitted so Android Camera2 enumerates front Camera ID 1", profile.cameraDeclared)
        assertNull("microphone stays omitted so Android checks capture", profile.microphoneDeclared)
        assertEquals(false, profile.proximityDeclared)
        assertNull("no hardware proximity sensor", profile.proximityTech)
        assertEquals("Ambient light", profile.lightTech)
        assertFalse(
            "fact card must not claim a proximity sensor",
            "Proximity" in profileFactKeys(profile, mapOf("Proximity" to "no")),
        )

        // Battery declaration admits real BatteryManager telemetry for 20-80% smart-plug automation.
        val battery = BatteryTelemetry(
            present = true,
            level = 58,
            scale = 100,
            status = 2,
            plugged = 1,
            temperature = 295,
            voltage = 3920,
            health = 2,
        )
        assertTrue(battery.isRealBattery(profileDeclared = profile.batteryDeclared))
        assertEquals("58.0", battery.value("battery_level"))
        assertEquals("29.5", battery.value("battery_temperature"))
        assertEquals("ON", battery.value("external_power"))

        // 10.1-inch 1200x1920 IPS display at 240 dpi base density (orientation-independent).
        val portrait = requireNotNull(profile.displayGeometry(1200, 1920))
        assertEquals(240, portrait.factoryBaseDpi)
        assertEquals("KFTRWI", requireNotNull(portrait.physical).variant)
        assertEquals(10.1, portrait.physical.diagonalInches, 0.01)
        assertNotNull(profile.displayGeometry(1920, 1200))

        // YAML round-trip preserves every field without schema errors.
        val reparsed = ProfileYaml.parse(ProfileYaml.serialize(loaded.document))
        assertEquals(emptyList<ProfileIssue>(), reparsed.issues)
        assertEquals(loaded.document, reparsed.document)
    }

    @Test fun enforcesAmazonWebViewOnlyRuleAndRefusesAospAndGoogleWebViewApks() {
        val profile = resolve(DeviceFacts("KFTRWI", "trona", "", "PS7331.4494N")).profile
        val policy = profile.webViewPolicy

        assertEquals(WebViewPolicy.ProviderRegime.LOCKED_VENDOR, policy.providerRegime)
        assertEquals(setOf("arm64-v8a", "armeabi-v7a"), policy.abis)
        assertEquals(setOf("com.amazon.webview.chromium"), policy.providers)
        assertNull("no standalone WebView APK is recommended on locked Fire OS", profile.recommendedWebView)
        assertEquals(
            "https://panel-assistant.io/go/update-webview#vendor-locked-panels",
            webViewUpdateSteps(profile.id, policy),
        )

        val observedFireWebView = WebViewObservation(
            profileId = profile.id,
            sdk = 28,
            abis = setOf("arm64-v8a", "armeabi-v7a"),
            processId = "proc-1",
            pid = 1,
            processStartedMs = 100L,
            providerPackage = "com.amazon.webview.chromium",
            versionName = "120.amazon-webview-v120-6099-tablet.6099.266.53",
            versionCode = 60828264L,
            signers = setOf("b".repeat(64)),
            installerPackage = null,
            playManaged = false,
            engineVersion = "120.0.6099.266",
            route = "none",
        )

        // Both com.android.webview and com.google.android.webview must be classified as WebView candidates and refused.
        for (disallowedPkg in listOf("com.android.webview", "com.google.android.webview")) {
            val decision = WebViewUpdate.evaluateGenericCandidate(
                candidate = GenericWebViewCandidate(
                    pkg = disallowedPkg,
                    versionName = "138.0.7204.63",
                    versionCode = 720406301L,
                    signers = setOf("a".repeat(64)),
                    minSdk = 26,
                    abis = setOf("arm64-v8a", "armeabi-v7a"),
                ),
                activePolicy = policy,
                currentProviderPackage = { "com.amazon.webview.chromium" },
                observe = { observedFireWebView },
            )
            assertTrue(
                "$disallowedPkg must be refused on Fire HD 10: $decision",
                decision is GenericWebViewDecision.Refused && decision.refusal.reason == "different_provider",
            )
        }

        // Even under generic/empty policy, com.amazon.webview.chromium is recognized as a known WebView package.
        assertTrue(WebViewUpdate.targetsProvider("com.amazon.webview.chromium", currentProviderPackage = null, activePolicy = WebViewPolicy.EMPTY))
    }

    @Test fun vendorTamingPresetsExcludeFireOsProtectedAndKeepListPackages() {
        val profile = resolve(DeviceFacts("KFTRWI", "trona", "", "PS7331.4494N")).profile
        val candidates = profile.tameVendorCandidates
        val packageNames = candidates.map { it.pkg }.toSet()

        // Fire OS 7.3.2.2+ ControlProtectedPackagesCallback / LauncherHijackPreventer protected packages
        // must never appear in presets (pm disable-user --user 0 fails on them).
        val fireOsProtected = setOf(
            "com.amazon.firelauncher",
            "com.amazon.device.software.ota",
            "com.amazon.device.software.ota.override",
            "com.amazon.kindle.otter.oobe.forced.ota",
            "com.amazon.kindle.kso",
            "com.amazon.dcp",
        )
        assertTrue(
            "Fire OS 7.3.2.2+ protected packages must be excluded: ${packageNames intersect fireOsProtected}",
            (packageNames intersect fireOsProtected).isEmpty(),
        )

        // OS, WebView, Settings, Recents, and Appstore keep-list packages must never appear in presets.
        val keepList = setOf(
            "com.amazon.webview.chromium",
            "com.amazon.settings",
            "com.android.settings",
            "com.android.systemui",
            "com.android.launcher3",
            "com.amazon.platform",
            "com.amazon.venezia",
        )
        assertTrue(
            "Keep-list packages must be excluded: ${packageNames intersect keepList}",
            (packageNames intersect keepList).isEmpty(),
        )

        // Critical brick-guard also strips com.amazon.webview.chromium if supplied manually.
        assertTrue(TamePackagePolicy.isCritical("com.amazon.webview.chromium"))
        val normalized = TamePackagePolicy.normalize("com.amazon.webview.chromium com.amazon.kindle") as Validation.Ok
        assertEquals("com.amazon.kindle", normalized.normalized)

        // Recommended preset covers Show Mode / Alexa / Retail Demo / telemetry; optional covers media/kids/office bloat.
        val recommended = candidates.filter { it.defaultTame }.map { it.pkg }.toSet()
        val optional = candidates.filterNot { it.defaultTame }.map { it.pkg }.toSet()
        assertEquals(
            setOf(
                "com.amazon.alexa.multimodal.gemini",
                "com.amazon.dee.app",
                "com.amazon.kor.demo",
                "com.amazon.advertisingidsettings",
                "com.amazon.hybridadidservice",
                "com.amazon.device.metrics",
                "com.amazon.client.metrics",
                "com.amazon.wirelessmetrics.service",
            ),
            recommended,
        )
        assertTrue("com.amazon.kindle" in optional)
        assertTrue("com.amazon.mp3" in optional)
        assertTrue("com.amazon.cloud9" in optional)
        assertTrue("com.amazon.avod" in optional)
        assertTrue("com.amazon.tahoe" in optional)
        assertTrue("com.amazon.comms.kids" in optional)
    }

    @Test fun enforcingSeLinuxStorageTelemetryDegradesToStatFsOnlyWithoutRetrying() {
        val root = scratchDirectory("fire-hd10-statfs")
        try {
            // Stock Fire OS 7.3.3.1 mounts /dev/block/mmcblk0p21 on /data (ext4, no dirsync, no discard),
            // while enforcing SELinux denies /sys/block/mmcblk0/device/{life_time,pre_eol_info} and /sys/fs/ext4/*.
            val mounts = root.resolve("proc/mounts")
            Files.createDirectories(mounts.parent)
            Files.writeString(
                mounts,
                "/dev/block/mmcblk0p21 /data ext4 rw,seclabel,nosuid,nodev,noatime,noauto_da_alloc,errors=remount-ro,data=ordered 0 0\n",
            )
            val helperCalls = AtomicInteger()
            val clock = AtomicLong(1_000L)
            val collector = EmmcWearCollector(
                sysBlockRoot = root.resolve("denied-sys-block"),
                sysExt4Root = root.resolve("denied-sys-ext4"),
                procMounts = mounts,
                helperReader = { helperCalls.incrementAndGet(); null },
                nowMs = clock::get,
            )

            val snap = collector.snapshot()
            assertEquals(EmmcWearStatus.UNSUPPORTED, snap.status)
            assertEquals(EmmcWearSource.NONE, snap.source)
            assertEquals("ext4", snap.dataFilesystem)
            assertEquals(false, snap.dataDirsync)
            assertFalse(snap.wearWarning)
            assertEquals("unsupported (StatFs-only, /data=ext4)", snap.diagnosticSummary())
            assertEquals(1, helperCalls.get())

            // Cached across the 6-hour interval so enforcing SELinux is not hammered.
            clock.addAndGet(60_000L)
            assertEquals(EmmcWearStatus.UNSUPPORTED, collector.snapshot().status)
            assertEquals(1, helperCalls.get())

            // StatFs("/data") headroom (~24 GiB) remains intact in storage usage output.
            val usage = measurePanelStorage(
                paths = StorageUsagePaths(
                    apk = emptyList(),
                    compiledCode = null,
                    database = root.resolve("db/ha-paneld.db"),
                    data = root,
                    cache = root.resolve("cache"),
                    files = root.resolve("files"),
                    noBackup = root.resolve("no_backup"),
                ),
                measuredAtMs = 42L,
                availableBytes = 18_500_000_000L,
                totalBytes = 25_769_803_776L,
                nowMs = { 0L },
                emmc = snap,
            ).json()
            assertEquals(18_500_000_000L, usage.getLong("available_bytes"))
            assertEquals(25_769_803_776L, usage.getLong("total_bytes"))
            assertEquals("unsupported", usage.getJSONObject("emmc").getString("status"))
            assertEquals("none", usage.getJSONObject("emmc").getString("source"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val dir = scratchDirectory("fire-hd10-profile").toFile()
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
