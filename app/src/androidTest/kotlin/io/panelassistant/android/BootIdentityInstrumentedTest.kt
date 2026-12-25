package io.panelassistant.android

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.SuBootHistory
import io.panelassistant.android.dashboard.HistoricalCatalogFixture
import io.panelassistant.android.panelassistant.AdbLeaseCustody
import io.panelassistant.android.panelassistant.PanelAssistantRecoveryObservation
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.util.guardDbBootNonce
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Proves the unified boot-identity readers on real Android across both enforcing Android 8.1
 * (API 27, where SELinux denies direct `/proc/sys/kernel/random/boot_id` reads) and Android 9+
 * (API 35, where `proc_random` permits them).
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class BootIdentityInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val isolated: Context = object : ContextWrapper(
        HistoricalCatalogFixture.isolatedContext(app, "boot-identity-${System.nanoTime()}"),
    ) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(filesDir.parentFile, "no_backup").apply { mkdirs() }
    }

    @After fun cleanup() {
        isolated.filesDir.parentFile?.deleteRecursively()
    }

    @Test fun panelBootIdentityWorksOnEveryApiAndExternalKernelReadersKeepRefusalWhenUnknown() {
        val directUuid = readDirectKernelBootUuid()
        val bootCount = readAndroidBootCount(isolated)
        assertNotNull("Settings.Global.BOOT_COUNT must be readable and >= 1", bootCount)
        assertTrue("Settings.Global.BOOT_COUNT must be >= 1", bootCount!! >= 1)

        val panelBoot = panelBootIdentity(isolated)
        assertNotNull("panelBootIdentity must resolve on API ${Build.VERSION.SDK_INT}", panelBoot)
        assertTrue("panelBootIdentity must be a valid token: $panelBoot", isValidPanelBootIdentity(panelBoot!!))

        if (directUuid == null) {
            // Enforcing Android 8.1 (API 27): direct /proc read is SELinux-denied; panel-local callers
            // fall back to Settings.Global.BOOT_COUNT while rootless/helperless external kernel-UUID
            // callers keep refusing rather than fabricating a UUID.
            assertEquals("boot-count-$bootCount", panelBoot)
            assertNull("kernelBootIdentity stays null without proc, root or helper", kernelBootIdentity())
            assertNull("guardDbBootNonce stays null when kernel boot id is unknown", guardDbBootNonce())
            assertNull("recovery observation stays null when kernel boot id is unknown", PanelAssistantRecoveryObservation.read(isolated))
            assertEquals(
                PanelAssistantTransportProtocol.OUTCOME_FAILED,
                PanelAssistantRecoveryObservation.reply(isolated).outcome,
            )
        } else {
            // Android 9+ (API 35) or permissive 8.1: direct /proc read succeeds and both readers
            // return that exact kernel UUID.
            assertEquals(directUuid, panelBoot)
            assertEquals(directUuid, kernelBootIdentity())
            assertEquals(guardDbBootNonce { directUuid }, guardDbBootNonce())
            val observed = PanelAssistantRecoveryObservation.read(isolated)
            assertNotNull("recovery observation succeeds when kernel boot id is readable", observed)
            assertEquals(directUuid, observed!!.getString("boot_id"))
            assertEquals(
                PanelAssistantTransportProtocol.OUTCOME_APPLIED,
                PanelAssistantRecoveryObservation.reply(isolated).outcome,
            )
        }

        // Every app-local caller works end-to-end on this real Android boot without injecting a fake boot ID.
        val custodyDir = File(isolated.noBackupFilesDir, "custody").apply { mkdirs() }
        val nonce = "c".repeat(64)
        AdbLeaseCustody(custodyDir) { panelBootIdentity(isolated) }.remember(nonce)
        assertEquals(nonce, AdbLeaseCustody(custodyDir) { panelBootIdentity(isolated) }.read())

        val suDir = File(isolated.noBackupFilesDir, "su").apply { mkdirs() }
        val suFirst = SuBootHistory(suDir) { panelBootIdentity(isolated) }
        assertFalse(suFirst.answeredThisBoot)
        suFirst.recordAnswer()
        assertTrue(SuBootHistory(suDir) { panelBootIdentity(isolated) }.answeredThisBoot)

        val prefs = AppState.preferences(isolated, "live-setting-journal")
        val authority = LiveSettingAuthority.persistent(isolated, setOf(TEST_SETTING_KEY))
        authority.applyOrQueueOutcome(TEST_SETTING_KEY, "true", "false") { _, _, _ -> LiveSettingApplyResult.UNAVAILABLE }
        val stored = decodeJournalEntry(requireNotNull(prefs.getString(TEST_SETTING_KEY, null)))
        assertEquals(
            "LiveSettingAuthority must record this boot's unavailability",
            setOf(panelBoot),
            stored.unavailableBoots,
        )

        val config = Config(isolated)
        val builds = AdbController.ReplacementBuilds("1".repeat(64), "2".repeat(64))
        val adb = AdbController(isolated, config)
        val attempt = adb.beforeReplacement(builds, preservesAdb = true)
        assertNotNull("AdbController.beforeReplacement must succeed on API ${Build.VERSION.SDK_INT}", attempt)
        assertEquals(builds, AdbController(isolated, config).pendingReplacement())
        assertTrue(AdbController(isolated, config).cancelReplacement(builds, attempt!!))
        assertNull(AdbController(isolated, config).pendingReplacement())
    }

    private companion object {
        const val TEST_SETTING_KEY = "boot_identity_instrumented_test_setting"
    }
}
