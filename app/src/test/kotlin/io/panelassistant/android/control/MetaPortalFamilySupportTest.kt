package io.panelassistant.android.control

import android.media.AudioManager
import android.provider.Settings
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level proof for Meta Portal family support across `omni`, `terry`, `cipher`, and `aloha`:
 * profile resolution + ambient light declaration, stock Settings & Developer Options intent routing,
 * `ro.audio.volume_alias=portal_sd` stream-7 media volume mirroring, and `screen_brightness` control.
 */
internal class MetaPortalFamilySupportTest : PanelRuntimeRig() {

    private fun resolveProfile(model: String, device: String) =
        RuntimeProfileRegistry(
            filesDir = scratchDirectory("portal-family-resolve").toFile(),
            preferences = object : ProfilePreferences {
                private val map = mutableMapOf<String, Any?>()
                override fun getString(key: String, default: String): String = map[key] as? String ?: default
                override fun getLong(key: String, default: Long): Long = map[key] as? Long ?: default
                override fun put(vararg values: Pair<String, Any?>): Boolean {
                    values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                    return true
                }
            },
            bundledLoader = BundledProfileFixtures::rawByName,
            facts = DeviceFacts(model = model, device = device, productVersion = ""),
            coreVersion = BuildConfig.VERSION_NAME,
            clock = { 1_000L },
        ).resolveForStartup().profile

    @Test fun `all four screen Portal models resolve to Portal profiles with ambient light declared`() {
        val omni = resolveProfile("Portal", "omni")
        val terry = resolveProfile("Portal Go", "terry")
        val cipher = resolveProfile("Portal+", "cipher")
        val aloha = resolveProfile("Portal", "aloha")
        val ripley = resolveProfile("PortalTV", "ripley")

        assertEquals("meta-portal-10-gen2", omni.id)
        assertEquals("meta-portal-go", terry.id)
        assertEquals("meta-portal", cipher.id)
        assertEquals("meta-portal", aloha.id)
        assertEquals("generic", ripley.id)

        for (profile in listOf(omni, terry, cipher, aloha)) {
            assertTrue("${profile.id} must be recognized as Meta Portal", MetaPortalSupport.isMetaPortalProfile(profile.id))
            assertTrue("${profile.id} must support USB debugging feedback", UsbDebuggingFeedback.supportsProfile(profile.id))
            assertEquals("${profile.id} declares ambient light so SensorReporter does not mark it absent", "Ambient light", profile.lightTech)
        }
        assertTrue(MetaPortalSupport.isBatteryPortalDevice("terry"))
        assertFalse(MetaPortalSupport.isBatteryPortalDevice("omni"))
        assertFalse(MetaPortalSupport.isBatteryPortalDevice("cipher"))
        assertFalse(MetaPortalSupport.isBatteryPortalDevice("aloha"))
    }

    @Test fun `every bundled Meta Portal profile counts as a Portal and declares ambient light`() {
        val portalProfiles = io.panelassistant.android.device.profile.BundledProfileFixtures.bundled
            .map { it.document.id }
            .filter { it.startsWith("meta-portal") }
            .toSet()
        assertEquals(MetaPortalSupport.PORTAL_PROFILES, portalProfiles)
        for (id in portalProfiles) {
            val profile = io.panelassistant.android.device.profile.BundledProfileFixtures.profile(id)
            assertTrue("$id must be recognized as Meta Portal", MetaPortalSupport.isMetaPortalProfile(id))
            assertEquals("$id declares ambient light", true, profile.lightTech != null)
        }
        for (id in listOf("generic", "nspanel-pro")) {
            assertFalse("$id must not be treated as a Meta Portal", MetaPortalSupport.isMetaPortalProfile(id))
        }
    }

    @Test fun `stock Android Settings and Developer Options intents target com_android_settings on Portal`() {
        val portalSettings = PortalSettingsIntents.resolveAndroidSettingsTarget(isPortal = true) { target ->
            target.packageName == "com.android.settings" && target.className == "com.android.settings.Settings"
        }
        assertEquals(Settings.ACTION_SETTINGS, portalSettings.action)
        assertEquals("com.android.settings", portalSettings.packageName)
        assertEquals("com.android.settings.Settings", portalSettings.className)

        // Fallback to package-targeted when explicit activity is absent, then implicit when package is absent.
        val packagedSettings = PortalSettingsIntents.resolveAndroidSettingsTarget(isPortal = true) { target ->
            target.packageName == "com.android.settings" && target.className == null
        }
        assertEquals(Settings.ACTION_SETTINGS, packagedSettings.action)
        assertEquals("com.android.settings", packagedSettings.packageName)
        assertNull(packagedSettings.className)

        val fallbackSettings = PortalSettingsIntents.resolveAndroidSettingsTarget(isPortal = true) { false }
        assertEquals(Settings.ACTION_SETTINGS, fallbackSettings.action)
        assertNull(fallbackSettings.packageName)
        assertNull(fallbackSettings.className)

        // Non-Portal keeps the existing implicit Settings intent without probing explicit components.
        var nonPortalProbes = 0
        val nonPortalSettings = PortalSettingsIntents.resolveAndroidSettingsTarget(isPortal = false) {
            nonPortalProbes++
            true
        }
        assertEquals(0, nonPortalProbes)
        assertEquals(Settings.ACTION_SETTINGS, nonPortalSettings.action)
        assertNull(nonPortalSettings.packageName)
        assertNull(nonPortalSettings.className)

        // Developer Options targets com.android.settings first and falls back to implicit action.
        val devPackaged = PortalSettingsIntents.resolveDeveloperOptionsTarget { target ->
            target.action == Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS &&
                target.packageName == "com.android.settings"
        }
        assertNotNull(devPackaged)
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, devPackaged!!.action)
        assertEquals("com.android.settings", devPackaged.packageName)

        val devImplicit = PortalSettingsIntents.resolveDeveloperOptionsTarget { target ->
            target.action == Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS && target.packageName == null
        }
        assertNotNull(devImplicit)
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, devImplicit!!.action)
        assertNull(devImplicit.packageName)

        assertNull(PortalSettingsIntents.resolveDeveloperOptionsTarget { false })
    }

    @Test fun `SystemController launchAndroidSettings uses androidSettingsComponent when launcher icon is absent`() {
        val started = mutableListOf<String>()
        val env = object : SystemEnv {
            override val ownPackage = "io.panelassistant.android"
            override fun isInstalled(pkg: String) = pkg == "com.android.settings"
            override fun launchComponent(pkg: String): String? = null
            override fun androidSettingsComponent(): String = "com.android.settings/.Settings"
            override fun homeActivities(): List<ActivityRef> = emptyList()
            override fun defaultHome(): ActivityRef? = null
            override fun directStart(component: String): Boolean {
                started += component
                return true
            }
        }
        val controller = SystemController(
            env,
            root = FakeRootShell(available = false, runResult = false),
            daemon = FakeDaemon(available = false),
        )

        assertTrue(controller.launchAndroidSettings())
        assertEquals(listOf("com.android.settings/.Settings"), started)
    }

    @Test fun `androidSettingsComponent prefers stock Settings on Portal and leaves non-Portal unchanged`() {
        // On Meta Portal, explicit com.android.settings/.Settings wins over a package launcher entry.
        val portalChosen = io.panelassistant.android.platform.resolveAndroidSettingsComponent(
            preferStockAndroidSettings = true,
            resolveExplicit = { "com.android.settings/.Settings" },
            resolvePackaged = { "com.android.settings/.AltSettings" },
            launchPackage = { "com.android.settings/.VendorEntry" },
        )
        assertEquals("com.android.settings/.Settings", portalChosen)

        // On non-Portal panels, explicit/packaged probes are never invoked and null launcher stays null.
        var explicitProbes = 0
        var packagedProbes = 0
        val nonPortalMissing = io.panelassistant.android.platform.resolveAndroidSettingsComponent(
            preferStockAndroidSettings = false,
            resolveExplicit = { explicitProbes++; "com.android.settings/.Settings" },
            resolvePackaged = { packagedProbes++; "com.android.settings/.AltSettings" },
            launchPackage = { null },
        )
        assertNull(nonPortalMissing)
        assertEquals(0, explicitProbes)
        assertEquals(0, packagedProbes)

        val nonPortalLaunch = io.panelassistant.android.platform.resolveAndroidSettingsComponent(
            preferStockAndroidSettings = false,
            resolveExplicit = { explicitProbes++; "com.android.settings/.Settings" },
            resolvePackaged = { packagedProbes++; "com.android.settings/.AltSettings" },
            launchPackage = { "com.android.settings/.VendorEntry" },
        )
        assertEquals("com.android.settings/.VendorEntry", nonPortalLaunch)
        assertEquals(0, explicitProbes)
        assertEquals(0, packagedProbes)
    }

    @Test fun `volume alias maps stream 7 to media on portal_sd builds and ignores it on aloha`() {
        assertTrue(PortalVolumeAlias.isPortalSdVolumeAlias("portal_sd"))
        assertTrue(PortalVolumeAlias.isPortalSdVolumeAlias(" portal_sd "))
        assertFalse(PortalVolumeAlias.isPortalSdVolumeAlias(""))
        assertFalse(PortalVolumeAlias.isPortalSdVolumeAlias(null))
        assertFalse(PortalVolumeAlias.isPortalSdVolumeAlias("default"))

        // Android 10 Portals (omni, terry, cipher): portal_sd aliases stream 7 -> STREAM_MUSIC (3).
        assertTrue(PortalVolumeAlias.affectsMediaVolume(PortalVolumeAlias.STREAM_SYSTEM_ENFORCED, portalSdAlias = true))
        assertTrue(PortalVolumeAlias.affectsMediaVolume(AudioManager.STREAM_MUSIC, portalSdAlias = true))
        assertFalse(PortalVolumeAlias.affectsMediaVolume(AudioManager.STREAM_RING, portalSdAlias = true))
        assertFalse(PortalVolumeAlias.affectsMediaVolume(AudioManager.STREAM_ALARM, portalSdAlias = true))

        // Android 9 Portal (aloha): no portal_sd alias, so stream 7 targets STREAM_RING, not media.
        assertFalse(PortalVolumeAlias.affectsMediaVolume(PortalVolumeAlias.STREAM_SYSTEM_ENFORCED, portalSdAlias = false))
        assertTrue(PortalVolumeAlias.affectsMediaVolume(AudioManager.STREAM_MUSIC, portalSdAlias = false))
        assertTrue("missing extra refreshes conservatively", PortalVolumeAlias.affectsMediaVolume(-1, portalSdAlias = false))
        assertTrue("null extra refreshes conservatively", PortalVolumeAlias.affectsMediaVolume(null, portalSdAlias = false))
    }

    @Test fun `brightness on Portal profiles writes Settings_System screen_brightness directly without root`() {
        val prefs = MemoryPreferences()
        val context = FakeContext(scratchDirectory("portal-brightness").toFile(), prefs)
        val written = mutableListOf<Int>()
        var current: Int? = 120
        val setting = object : BrightnessSetting {
            override fun write(value: Int): Boolean {
                written += value
                current = value
                return true
            }
            override fun read(): Int? = current
        }
        val profile = resolveProfile("Portal", "omni")
        val controller = BrightnessController(
            context = context,
            daemon = FakeDaemon(),
            scale = BacklightScale.forProfile(profile, newConfig(prefs, context.contentResolver).ownedBacklightLevel),
            setting = setting,
        )

        assertTrue(controller.trySetBrightness(180))
        assertEquals(listOf(180), written)
        assertEquals(180, controller.getCommanded())

        // Never-blank floor holds on Portal too.
        assertTrue(controller.trySetBrightness(0))
        assertEquals(BrightnessController.MIN_VISIBLE, controller.getCommanded())
    }
}
