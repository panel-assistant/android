package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises upgrades from the earlier ThinkSmart View (0.3.0) and Echo Show 5 Gen 2 cronos (1.0.0)
 * community YAMLs (from integration/110 commit b1127981665e) through the production
 * [RuntimeProfileRegistry] on current integration/110: preview, import, pin, restart, reimport/repin,
 * and JSON backup/restore on matching LineageOS facts and stock-like facts without LineageOS identity.
 */
class CommunityProfileUpgradeCompatibilityTest {
    private fun BundledProfileFixtures.Loaded.profileRef() = ProfileRef(document.id, ProfileYaml.sha256(rawYaml))

    private val currentThinkSmart get() = BundledProfileFixtures.unofficialById.getValue("community.lenovo-thinksmart-view-lineageos")
    private val currentCronos get() = BundledProfileFixtures.unofficialById.getValue("community.cronos-lineageos18")
    private val currentEchoFamily get() = BundledProfileFixtures.unofficialById.getValue("community.amazon-echo-show-lineageos18")

    private val legacyThinkSmartRef = ProfileRef(
        id = "community.lenovo-thinksmart-view-lineageos",
        revision = LEGACY_THINKSMART_SHA256,
    )
    private val legacyCronosRef = ProfileRef(
        id = "community.cronos-lineageos18",
        revision = LEGACY_CRONOS_SHA256,
    )

    private val thinkSmartLineageFacts = DeviceFacts(
        model = "Lenovo StarView",
        device = "starfire",
        productVersion = "",
        buildDisplay = "lineage_starfire-userdebug 8.1.0 OPM7.181205.001 d41d2fdda0 test-keys",
        lineageDevice = "starfire",
    )
    private val thinkSmartStockLikeSameModelFacts = DeviceFacts(
        model = "Lenovo StarView",
        device = "starfire",
        productVersion = "",
        buildDisplay = "CD-18781Y_S000123",
        lineageDevice = "",
    )
    private val thinkSmartStockRetailModelFacts = DeviceFacts(
        model = "CD-18781Y",
        device = "starfire",
        productVersion = "",
        buildDisplay = "OPM1.171019.019",
        lineageDevice = "",
    )

    private val cronosLineageFacts = DeviceFacts(
        model = "AMZN Echo Show 5 (2nd Generation)",
        device = "cronos",
        productVersion = "",
        buildDisplay = "lineage_cronos-userdebug 11 RQ3A.211001.001 eng.r0rt1z test-keys",
        lineageDevice = "",
        systemDevice = "cronos",
    )
    private val cronosStockLikeSameModelFacts = DeviceFacts(
        model = "AMZN Echo Show 5 (2nd Generation)",
        device = "cronos",
        productVersion = "",
        buildDisplay = "NS65751/8851",
        lineageDevice = "",
        systemDevice = "",
    )
    private val cronosStockLikeAndroid10PlusFacts = DeviceFacts(
        model = "AMZN Echo Show 5 (2nd Generation)",
        device = "cronos",
        productVersion = "",
        buildDisplay = "PS8123/4567",
        lineageDevice = "",
        systemDevice = "cronos",
    )
    private val cronosStockRetailModelFacts = DeviceFacts(
        model = "Echo Show 5 (2nd Generation)",
        device = "cronos",
        productVersion = "",
        buildDisplay = "NS65751/8851",
        lineageDevice = "",
        systemDevice = "",
    )

    @Test fun legacyThinkSmartYamlMatchesLineageAndStockLikeSameModelPreservesPinAndRequiresReimportForCurrentCapabilities() {
        assertEquals(LEGACY_THINKSMART_SHA256, ProfileYaml.sha256(LEGACY_THINKSMART_0_3_0_YAML))
        assertNotEquals(legacyThinkSmartRef.revision, currentThinkSmart.profileRef().revision)

        // 1. Matching LineageOS facts: preview, import, pin, restart, steady-state restart, reimport & repin.
        val lineageDir = scratchDirectory("upgrade-thinksmart-lineage").toFile()
        try {
            val prefs = MemoryPreferences()
            val reg1 = registry(lineageDir, prefs, thinkSmartLineageFacts)
            assertEquals("generic", reg1.resolveForStartup().profile.id)

            val preview = reg1.preview(LEGACY_THINKSMART_0_3_0_YAML)
            assertTrue("legacy 0.3.0 must remain compatible: ${preview.issues}", preview.compatible)
            assertTrue("legacy 0.3.0 must have no errors: ${preview.issues}", preview.issues.none { it.severity == ProfileIssueSeverity.ERROR })
            val summary = requireNotNull(preview.summary)
            assertEquals(legacyThinkSmartRef, summary.ref)
            assertEquals("0.3.0", summary.contentVersion)
            assertTrue("legacy 0.3.0 matches LineageOS facts", summary.matchesThisDevice)

            assertTrue(reg1.importProfile(LEGACY_THINKSMART_0_3_0_YAML, requireNotNull(preview.previewToken)) is ProfileMutation.Success)
            // Remains inert until explicitly pinned.
            assertEquals("generic", reg1.resolveForStartup().profile.id)

            val pin = reg1.select(ProfileSelection.Pinned(legacyThinkSmartRef), reg1.status().catalogRevision)
            assertTrue("legacy 0.3.0 pin should stage: $pin", pin is ProfileMutation.Success && pin.restartRequired)

            // First restart applies staged pin.
            val reg2 = registry(lineageDir, prefs, thinkSmartLineageFacts)
            val applied = reg2.resolveForStartup()
            assertEquals(legacyThinkSmartRef, applied.summary.ref)
            assertTrue(reg2.markActivationHealthy(requireNotNull(applied.activationGeneration)))
            assertEquals(ProfileActivationPhase.ACTIVE, reg2.status().activation.phase)
            assertEquals(ProfileSelection.Pinned(legacyThinkSmartRef), reg2.status().selection)

            // Steady-state restart on integration/110 preserves the immutable 0.3.0 pin and its exact capabilities.
            val reg3 = registry(lineageDir, prefs, thinkSmartLineageFacts)
            val steady = reg3.resolveForStartup()
            assertEquals(legacyThinkSmartRef, steady.summary.ref)
            assertNull("steady-state pin needs no new activation generation", steady.activationGeneration)
            assertTrue(reg3.markResolvedStartupHealthy())
            assertEquals(ScreenOff.KEYEVENT, steady.profile.screenOff)
            assertNull("0.3.0 leaves local_wake undeclared", steady.profile.localWake)
            assertTrue("0.3.0 lacks selinux-permissive known_noise", steady.profile.knownLogNoise.isEmpty())
            assertEquals(WebViewPolicy.EMPTY, steady.profile.webViewPolicy)
            assertNull("0.3.0 lacks factoryBaseDpi=260", steady.profile.displayGeometry(1280, 800)?.factoryBaseDpi)

            // Snapshot the legacy 0.3.0 pin backup before reimporting 0.4.1.
            val backupOfLegacy = roundTripBackup(reg3.exportBackup())
            assertEquals(ProfileSelection.Pinned(legacyThinkSmartRef), backupOfLegacy.selection)
            assertEquals(listOf(legacyThinkSmartRef), backupOfLegacy.revisions.map { it.ref })

            // Reimporting current 0.4.1 adds a second immutable revision under the same id without disturbing the active 0.3.0 pin.
            val newPreview = reg3.preview(currentThinkSmart.rawYaml)
            assertTrue("current 0.4.1 must be compatible: ${newPreview.issues}", newPreview.compatible)
            assertTrue("current 0.4.1 matches LineageOS facts", requireNotNull(newPreview.summary).matchesThisDevice)
            assertTrue(reg3.importProfile(currentThinkSmart.rawYaml, requireNotNull(newPreview.previewToken)) is ProfileMutation.Success)

            val revisionsForId = reg3.list().filter { it.ref.id == legacyThinkSmartRef.id }
            assertEquals(setOf(legacyThinkSmartRef, currentThinkSmart.profileRef()), revisionsForId.map { it.ref }.toSet())
            assertEquals(legacyThinkSmartRef, reg3.status().active?.ref)
            assertEquals(ProfileSelection.Pinned(legacyThinkSmartRef), reg3.status().selection)

            // Explicit repin + restart upgrades to 0.4.1 capabilities and keeps 0.3.0 as lastKnownGood.
            val repin = reg3.select(ProfileSelection.Pinned(currentThinkSmart.profileRef()), reg3.status().catalogRevision)
            assertTrue("repin to 0.4.1 should stage: $repin", repin is ProfileMutation.Success && repin.restartRequired)
            val reg4 = registry(lineageDir, prefs, thinkSmartLineageFacts)
            val upgraded = reg4.resolveForStartup()
            assertEquals(currentThinkSmart.profileRef(), upgraded.summary.ref)
            assertTrue(reg4.markActivationHealthy(requireNotNull(upgraded.activationGeneration)))
            assertEquals(ProfileSelection.Pinned(legacyThinkSmartRef), reg4.status().lastKnownGood)
            assertEquals(setOf(LocalWake.BUTTON), upgraded.profile.localWake)
            assertEquals(setOf("selinux-permissive"), upgraded.profile.knownLogNoise)
            assertEquals(
                WebViewPolicy(abis = setOf("armeabi-v7a"), providers = setOf("com.android.webview"), maxMajor = 138),
                upgraded.profile.webViewPolicy,
            )
            assertEquals(260, upgraded.profile.displayGeometry(1280, 800)?.factoryBaseDpi)

            // Backup & restore of the old 0.3.0 pin onto a fresh LineageOS registry restores the exact 0.3.0 pin.
            val restoreDir = scratchDirectory("upgrade-thinksmart-restore-lineage").toFile()
            try {
                val restorePrefs = MemoryPreferences()
                val dest = registry(restoreDir, restorePrefs, thinkSmartLineageFacts)
                val plan = dest.planBackupRestore(backupOfLegacy)
                assertTrue("restore plan valid on LineageOS: ${plan.issues}", plan.valid)
                assertEquals(ProfileSelection.Pinned(legacyThinkSmartRef), plan.selection)
                assertTrue(plan.issues.none { it.presentation?.code == "pinned-revision-retired" })
                val restored = dest.restoreBackup(backupOfLegacy, plan.expectedCatalogRevision)
                assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
                assertTrue(restored.selectionStaged)
                val afterRestore = registry(restoreDir, restorePrefs, thinkSmartLineageFacts)
                val resolved = afterRestore.resolveForStartup()
                assertEquals(legacyThinkSmartRef, resolved.summary.ref)
                assertTrue(afterRestore.markActivationHealthy(requireNotNull(resolved.activationGeneration)))
            } finally {
                restoreDir.deleteRecursively()
            }
        } finally {
            lineageDir.deleteRecursively()
        }

        // 2. Stock-like facts with same model/device (Lenovo StarView / starfire) but NO LineageOS identity:
        //    0.3.0 still matches, pins, restarts and restores because its immutable match block has no lineage_device guard;
        //    current 0.4.1 fails preview match and is rejected on pin.
        val stockSameDir = scratchDirectory("upgrade-thinksmart-stock-same").toFile()
        try {
            val prefs = MemoryPreferences()
            val reg1 = registry(stockSameDir, prefs, thinkSmartStockLikeSameModelFacts)
            val preview = reg1.preview(LEGACY_THINKSMART_0_3_0_YAML)
            assertTrue(preview.compatible)
            assertTrue("0.3.0 still matches stock-like Lenovo StarView/starfire without lineage_device", requireNotNull(preview.summary).matchesThisDevice)
            assertTrue(reg1.importProfile(LEGACY_THINKSMART_0_3_0_YAML, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

            val pin = reg1.select(ProfileSelection.Pinned(legacyThinkSmartRef), reg1.status().catalogRevision)
            assertTrue("0.3.0 pin remains selectable on stock-like same model/device: $pin", pin is ProfileMutation.Success)

            val reg2 = registry(stockSameDir, prefs, thinkSmartStockLikeSameModelFacts)
            val resolved = reg2.resolveForStartup()
            assertEquals(legacyThinkSmartRef, resolved.summary.ref)
            assertTrue(reg2.markActivationHealthy(requireNotNull(resolved.activationGeneration)))

            // Reimporting 0.4.1 on stock-like facts: preview does NOT match, pin is REJECTED, old 0.3.0 pin stays intact.
            val newPreview = reg2.preview(currentThinkSmart.rawYaml)
            assertTrue(newPreview.compatible)
            assertFalse("0.4.1 must NOT match stock-like facts without lineage_device", requireNotNull(newPreview.summary).matchesThisDevice)
            assertTrue(reg2.importProfile(currentThinkSmart.rawYaml, requireNotNull(newPreview.previewToken)) is ProfileMutation.Success)
            val repin = reg2.select(ProfileSelection.Pinned(currentThinkSmart.profileRef()), reg2.status().catalogRevision)
            assertTrue("0.4.1 pin must be rejected without lineage_device: $repin", repin is ProfileMutation.Rejected)
            assertTrue((repin as ProfileMutation.Rejected).issues.any { it.path == "selection.match" && it.presentation?.code == "activation-device-mismatch" })
            assertEquals(ProfileSelection.Pinned(legacyThinkSmartRef), reg2.status().selection)

            // Backup & restore of 0.3.0 onto fresh stock-like same-model facts also succeeds.
            val backup = roundTripBackup(reg2.exportBackup())
            val restoreDir = scratchDirectory("upgrade-thinksmart-restore-stock-same").toFile()
            try {
                val restorePrefs = MemoryPreferences()
                val dest = registry(restoreDir, restorePrefs, thinkSmartStockLikeSameModelFacts)
                val plan = dest.planBackupRestore(backup)
                assertTrue(plan.valid)
                val restored = dest.restoreBackup(backup, plan.expectedCatalogRevision)
                assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
                assertTrue(restored.selectionStaged)
            } finally {
                restoreDir.deleteRecursively()
            }
        } finally {
            stockSameDir.deleteRecursively()
        }

        // 3. Stock retail model (CD-18781Y / starfire) without LineageOS identity:
        //    0.3.0 does NOT match, pin is REJECTED; restore imports inertly and returns PARTIAL with selection unstaged.
        val stockRetailDir = scratchDirectory("upgrade-thinksmart-stock-retail").toFile()
        try {
            val prefs = MemoryPreferences()
            val reg = registry(stockRetailDir, prefs, thinkSmartStockRetailModelFacts)
            val preview = reg.preview(LEGACY_THINKSMART_0_3_0_YAML)
            assertTrue(preview.compatible)
            assertFalse("0.3.0 does not match retail CD-18781Y model", requireNotNull(preview.summary).matchesThisDevice)
            assertTrue(reg.importProfile(LEGACY_THINKSMART_0_3_0_YAML, requireNotNull(preview.previewToken)) is ProfileMutation.Success)
            val pin = reg.select(ProfileSelection.Pinned(legacyThinkSmartRef), reg.status().catalogRevision)
            assertTrue(pin is ProfileMutation.Rejected)
            assertTrue((pin as ProfileMutation.Rejected).issues.any { it.path == "selection.match" && it.presentation?.code == "activation-device-mismatch" })

            val restoreDir = scratchDirectory("upgrade-thinksmart-restore-stock-retail").toFile()
            try {
                val dest = registry(restoreDir, MemoryPreferences(), thinkSmartStockRetailModelFacts)
                val backup = ProfileBackup(
                    revisions = listOf(ProfileBackupRevision(legacyThinkSmartRef, LEGACY_THINKSMART_0_3_0_YAML)),
                    selection = ProfileSelection.Pinned(legacyThinkSmartRef),
                    active = legacyThinkSmartRef,
                    lastKnownGood = null,
                )
                val plan = dest.planBackupRestore(backup)
                assertTrue("plan checks schema/quota/presence before device-match selection", plan.valid)
                val restored = dest.restoreBackup(backup, plan.expectedCatalogRevision)
                assertEquals(ProfileBackupRestoreOutcome.PARTIAL, restored.outcome)
                assertFalse(restored.selectionStaged)
                assertEquals(listOf(legacyThinkSmartRef), restored.imported)
                assertTrue(restored.issues.any { it.path == "selection.match" && it.presentation?.code == "activation-device-mismatch" })
                assertEquals(ProfileSelection.Auto, dest.status().selection)
            } finally {
                restoreDir.deleteRecursively()
            }
        } finally {
            stockRetailDir.deleteRecursively()
        }
    }

    @Test fun legacyCronosYamlMatchesLineageAndStockLikeSameModelPreservesPinAndRequiresReimportForKeycodeSleep() {
        assertEquals(LEGACY_CRONOS_SHA256, ProfileYaml.sha256(LEGACY_CRONOS_1_0_0_YAML))
        assertNotEquals(legacyCronosRef.revision, currentCronos.profileRef().revision)

        // 1. Matching LineageOS facts: 1.0.0 still previews, imports, pins, restarts, and restores,
        //    but stays on BRIGHTNESS_ZERO until the owner explicitly reimports & repins 1.1.0 (or family 1.0.0).
        val lineageDir = scratchDirectory("upgrade-cronos-lineage").toFile()
        try {
            val prefs = MemoryPreferences()
            val reg1 = registry(lineageDir, prefs, cronosLineageFacts)
            assertEquals("generic", reg1.resolveForStartup().profile.id)

            val preview = reg1.preview(LEGACY_CRONOS_1_0_0_YAML)
            assertTrue("legacy cronos 1.0.0 must remain compatible: ${preview.issues}", preview.compatible)
            val summary = requireNotNull(preview.summary)
            assertEquals(legacyCronosRef, summary.ref)
            assertEquals("1.0.0", summary.contentVersion)
            assertTrue("legacy cronos 1.0.0 matches LineageOS facts", summary.matchesThisDevice)

            assertTrue(reg1.importProfile(LEGACY_CRONOS_1_0_0_YAML, requireNotNull(preview.previewToken)) is ProfileMutation.Success)
            val pin = reg1.select(ProfileSelection.Pinned(legacyCronosRef), reg1.status().catalogRevision)
            assertTrue("legacy cronos 1.0.0 pin should stage: $pin", pin is ProfileMutation.Success && pin.restartRequired)

            val reg2 = registry(lineageDir, prefs, cronosLineageFacts)
            val applied = reg2.resolveForStartup()
            assertEquals(legacyCronosRef, applied.summary.ref)
            assertTrue(reg2.markActivationHealthy(requireNotNull(applied.activationGeneration)))

            // Steady-state restart keeps exact 1.0.0 revision on BRIGHTNESS_ZERO (no auto-upgrade to KEYEVENT).
            val reg3 = registry(lineageDir, prefs, cronosLineageFacts)
            val steady = reg3.resolveForStartup()
            assertEquals(legacyCronosRef, steady.summary.ref)
            assertNull(steady.activationGeneration)
            assertTrue(reg3.markResolvedStartupHealthy())
            assertEquals(ScreenOff.BRIGHTNESS_ZERO, steady.profile.screenOff)
            assertTrue(steady.profile.knownLogNoise.isEmpty())
            assertNull(steady.profile.displayGeometry(960, 480))

            // Snapshot the legacy 1.0.0 pin backup before reimporting 1.1.0.
            val backupOfLegacy = roundTripBackup(reg3.exportBackup())
            assertEquals(ProfileSelection.Pinned(legacyCronosRef), backupOfLegacy.selection)
            assertEquals(listOf(legacyCronosRef), backupOfLegacy.revisions.map { it.ref })

            // Reimport current cronos 1.1.0 alongside 1.0.0: both coexist as immutable revisions; active pin stays 1.0.0 until repin.
            val newPreview = reg3.preview(currentCronos.rawYaml)
            assertTrue(newPreview.compatible)
            assertTrue(requireNotNull(newPreview.summary).matchesThisDevice)
            assertTrue(reg3.importProfile(currentCronos.rawYaml, requireNotNull(newPreview.previewToken)) is ProfileMutation.Success)
            assertEquals(
                setOf(legacyCronosRef, currentCronos.profileRef()),
                reg3.list().filter { it.ref.id == legacyCronosRef.id }.map { it.ref }.toSet(),
            )
            assertEquals(legacyCronosRef, reg3.status().active?.ref)

            // Explicit repin + restart upgrades cronos to zero-root posture, dashboard_zoom 85, selinux-permissive, and 5.5" geometry
            // while keeping brightness-zero as the unverified default screen-off route.
            val repin = reg3.select(ProfileSelection.Pinned(currentCronos.profileRef()), reg3.status().catalogRevision)
            assertTrue(repin is ProfileMutation.Success && repin.restartRequired)
            val reg4 = registry(lineageDir, prefs, cronosLineageFacts)
            val upgraded = reg4.resolveForStartup()
            assertEquals(currentCronos.profileRef(), upgraded.summary.ref)
            assertTrue(reg4.markActivationHealthy(requireNotNull(upgraded.activationGeneration)))
            assertEquals(ProfileSelection.Pinned(legacyCronosRef), reg4.status().lastKnownGood)
            assertEquals(ScreenOff.BRIGHTNESS_ZERO, upgraded.profile.screenOff)
            assertFalse(upgraded.profile.appCanSu)
            assertEquals(mapOf("dashboard_zoom" to "85"), upgraded.profile.settingDefaults)
            assertEquals(setOf("selinux-permissive"), upgraded.profile.knownLogNoise)
            assertEquals(5.5, requireNotNull(upgraded.profile.displayGeometry(960, 480)?.physical).diagonalInches, 0.01)

            // Backup & restore of legacy 1.0.0 pin onto a fresh LineageOS registry restores exact 1.0.0 pin.
            val restoreDir = scratchDirectory("upgrade-cronos-restore-lineage").toFile()
            try {
                val restorePrefs = MemoryPreferences()
                val dest = registry(restoreDir, restorePrefs, cronosLineageFacts)
                val plan = dest.planBackupRestore(backupOfLegacy)
                assertTrue(plan.valid)
                assertEquals(ProfileSelection.Pinned(legacyCronosRef), plan.selection)
                val restored = dest.restoreBackup(backupOfLegacy, plan.expectedCatalogRevision)
                assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
                assertTrue(restored.selectionStaged)
                val afterRestore = registry(restoreDir, restorePrefs, cronosLineageFacts)
                val resolved = afterRestore.resolveForStartup()
                assertEquals(legacyCronosRef, resolved.summary.ref)
                assertTrue(afterRestore.markActivationHealthy(requireNotNull(resolved.activationGeneration)))
            } finally {
                restoreDir.deleteRecursively()
            }
        } finally {
            lineageDir.deleteRecursively()
        }

        // 2. Stock-like facts with same model/device (Fire OS 6/7 AND hypothetical Android 10+ Fire OS with system_device=cronos)
        //    but NO LineageOS identity: 1.0.0 still matches, pins, restarts, and restores; current 1.1.0 and family 1.0.0 are rejected.
        listOf(cronosStockLikeSameModelFacts, cronosStockLikeAndroid10PlusFacts).forEachIndexed { idx, stockFacts ->
            val stockDir = scratchDirectory("upgrade-cronos-stock-$idx").toFile()
            try {
                val prefs = MemoryPreferences()
                val reg1 = registry(stockDir, prefs, stockFacts)
                val preview = reg1.preview(LEGACY_CRONOS_1_0_0_YAML)
                assertTrue(preview.compatible)
                assertTrue("1.0.0 still matches stock-like $stockFacts", requireNotNull(preview.summary).matchesThisDevice)
                assertTrue(reg1.importProfile(LEGACY_CRONOS_1_0_0_YAML, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

                val pin = reg1.select(ProfileSelection.Pinned(legacyCronosRef), reg1.status().catalogRevision)
                assertTrue("1.0.0 pin remains selectable on stock-like $stockFacts: $pin", pin is ProfileMutation.Success)
                val reg2 = registry(stockDir, prefs, stockFacts)
                val resolved = reg2.resolveForStartup()
                assertEquals(legacyCronosRef, resolved.summary.ref)
                assertTrue(reg2.markActivationHealthy(requireNotNull(resolved.activationGeneration)))

                // Current 1.1.0 and family 1.0.0 both fail preview match and are rejected on pin.
                listOf(currentCronos, currentEchoFamily).forEach { newer ->
                    val newerRef = newer.profileRef()
                    val newPreview = reg2.preview(newer.rawYaml)
                    assertTrue(newPreview.compatible)
                    assertFalse("${newerRef.id} must NOT match stock-like $stockFacts", requireNotNull(newPreview.summary).matchesThisDevice)
                    assertTrue(reg2.importProfile(newer.rawYaml, requireNotNull(newPreview.previewToken)) is ProfileMutation.Success)
                    val repin = reg2.select(ProfileSelection.Pinned(newerRef), reg2.status().catalogRevision)
                    assertTrue("${newerRef.id} pin must be rejected on stock-like $stockFacts", repin is ProfileMutation.Rejected)
                    assertTrue((repin as ProfileMutation.Rejected).issues.any { it.path == "selection.match" && it.presentation?.code == "activation-device-mismatch" })
                }
                assertEquals(ProfileSelection.Pinned(legacyCronosRef), reg2.status().selection)

                // Backup & restore of 1.0.0 onto fresh stock-like facts also succeeds.
                val backup = roundTripBackup(reg2.exportBackup())
                val restoreDir = scratchDirectory("upgrade-cronos-restore-stock-$idx").toFile()
                try {
                    val dest = registry(restoreDir, MemoryPreferences(), stockFacts)
                    val plan = dest.planBackupRestore(backup)
                    assertTrue(plan.valid)
                    val restored = dest.restoreBackup(backup, plan.expectedCatalogRevision)
                    assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
                    assertTrue(restored.selectionStaged)
                } finally {
                    restoreDir.deleteRecursively()
                }
            } finally {
                stockDir.deleteRecursively()
            }
        }

        // 3. Stock retail model without "AMZN " prefix: 1.0.0 does NOT match, pin is REJECTED, restore is PARTIAL (inert import only).
        val retailDir = scratchDirectory("upgrade-cronos-stock-retail").toFile()
        try {
            val reg = registry(retailDir, MemoryPreferences(), cronosStockRetailModelFacts)
            val preview = reg.preview(LEGACY_CRONOS_1_0_0_YAML)
            assertTrue(preview.compatible)
            assertFalse(requireNotNull(preview.summary).matchesThisDevice)
            assertTrue(reg.importProfile(LEGACY_CRONOS_1_0_0_YAML, requireNotNull(preview.previewToken)) is ProfileMutation.Success)
            val pin = reg.select(ProfileSelection.Pinned(legacyCronosRef), reg.status().catalogRevision)
            assertTrue(pin is ProfileMutation.Rejected)
            assertTrue((pin as ProfileMutation.Rejected).issues.any { it.path == "selection.match" && it.presentation?.code == "activation-device-mismatch" })
        } finally {
            retailDir.deleteRecursively()
        }
    }

    private fun roundTripBackup(backup: ProfileBackup): ProfileBackup =
        requireNotNull(ProfileBackup.fromJson(JSONObject(backup.toJson().toString())).payload)

    private fun registry(filesDir: File, preferences: ProfilePreferences, facts: DeviceFacts) = RuntimeProfileRegistry(
        filesDir = filesDir,
        preferences = preferences,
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
            values.forEach { (key, value) -> if (value == null) this.values.remove(key) else this.values[key] = value }
            return true
        }
    }

    private companion object {
        const val LEGACY_THINKSMART_SHA256 = "12a11b6c84e9a5d2e5f16fee6846068e715f43c012df91d2e9699ec9255c02e4"
        const val LEGACY_CRONOS_SHA256 = "cf42398b58f8683d642356ec77527358397dde7ef43ddebaca97da9306d3e5b2"

        val LEGACY_THINKSMART_0_3_0_YAML = """
            schema: 2
            id: community.lenovo-thinksmart-view-lineageos
            version: 0.3.0
            display_name: Unofficial Lenovo ThinkSmart View (LineageOS)
            soc_class: Qualcomm MSM8953
            soc:
              model: Qualcomm Snapdragon 624
              cpu_cores:
                - architecture: Arm Cortex-A53
                  count: 8
            metadata:
              author: Community contributor
              source: https://github.com/panel-assistant/android/issues/130
              links:
                - label: Lenovo specifications
                  url: https://psrefstuff.lenovo.com/syspool/Sys/PDF/ThinkSmart/ThinkSmart_View/ThinkSmart_View_Spec.html
              license: Apache-2.0
              maturity: draft
              tested_firmware:
                - lineage_starfire-userdebug 8.1.0 OPM7.181205.001 d41d2fdda0; Home Assistant dim, screen-off and wake confirmed
              limitations:
                - Evidence comes from one contributor's ThinkSmart View running a community LineageOS 8.1 image with this profile in use. It is not maintainer-validated or fleet-qualified.
                - This profile does not support the Lenovo firmware supplied with the retail product. Flashing, recovery and maintenance of the community Android image remain outside the ha-paneld project.
                - The contributor confirmed that Home Assistant can dim this panel, turn it fully off and wake it again. Touch is not a wake source; a volume button wakes it locally.
                - Android brightness requires the Modify system settings permission. Without it, brightness commands fail even though the keyevent screen route may still be available.
                - The profile draft reported Android ambient-light and proximity sensors, and Lenovo lists both for this product. Their readings have not been characterized on this installation.
                - Camera and microphone hardware are not declared because their Android capture paths have not been tested on the community firmware.
            requires:
              min_core_version: 0.9.7-rc3
              drivers:
                - access.android-su
                - screen.keyevent
                - sensor.android
            match:
              priority: 500
              fallback: false
              any:
                - priority: 950
                  all:
                    - field: model
                      op: equals
                      values:
                        - lenovo starview
                    - field: device
                      op: equals
                      values:
                        - starfire
            platform:
              su_form: android
              app_can_su: true
              has_recents: true
              has_native_navbar: false
            hardware:
              led:
                mechanism: none
                transfer: identity
              screen_off: keyevent
              has_button_backlight: false
            sensors:
              proximity_technology: Android proximity sensor
              light_technology: Ambient light
              cht8305: false
              room_temp_offset_c: 0.0
            identity:
              manufacturer: Lenovo
              model: ThinkSmart View
              model_label_strategy: display-name
            input:
              evdev_buttons: []
            cpu: {}
            display:
              physical_ppi: 189
            provisioning:
              software: {}
              display: {}
              packages: []
              recipes: []
        """.trimIndent() + "\n"

        val LEGACY_CRONOS_1_0_0_YAML = """
            schema: 2
            id: community.cronos-lineageos18
            version: 1.0.0
            display_name: Unofficial Echo Show 5 Gen 2 (LineageOS 18.1)
            soc_class: MediaTek MT8163
            metadata:
              author: Community contributor
              source: https://github.com/panel-assistant/android/issues/28
              license: Apache-2.0
              maturity: draft
              tested_firmware:
                - LineageOS 18.1 / Android 11 from one contributor-reflashed unit
              limitations:
                - Stock Fire OS cannot run ha-paneld and is not supported by this profile.
                - Unlocking, reflashing, recovery, and LineageOS maintenance are outside the ha-paneld project.
                - Evidence comes from one contributor's reflashed unit; there is no maintainer or fleet qualification.
                - Hardware-specific control paths beyond ordinary Android brightness and sensors remain unverified.
            requires:
              min_core_version: 0.9.3
              drivers:
                - access.android-su
                - screen.brightness-zero
                - sensor.android
            match:
              priority: 500
              fallback: false
              any:
                - priority: 990
                  all:
                    - field: device
                      op: equals
                      values:
                        - cronos
                    - field: model
                      op: equals
                      values:
                        - amzn echo show 5 (2nd generation)
            platform:
              su_form: android
              app_can_su: true
              has_recents: true
            hardware:
              led:
                mechanism: none
                transfer: identity
              screen_off: brightness-zero
              has_button_backlight: false
            sensors:
              light_technology: Ambient light
              cht8305: false
              room_temp_offset_c: 0.0
            identity:
              manufacturer: Amazon
              model: Echo Show 5 (2nd Gen)
              model_label_strategy: display-name
            input:
              evdev_buttons: []
            cpu: {}
            display: {}
            provisioning:
              software: {}
              display: {}
              packages: []
              recipes: []
        """.trimIndent() + "\n"
    }
}
