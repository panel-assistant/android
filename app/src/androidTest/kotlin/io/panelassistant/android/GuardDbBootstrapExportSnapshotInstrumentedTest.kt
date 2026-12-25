package io.panelassistant.android

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.control.RemoteDebugSecurityAuthorityStore
import io.panelassistant.android.http.GuardDbBootstrapExportSnapshot
import io.panelassistant.android.http.GuardDbBootstrapInstalledApp
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.util.GuardDbCandidateInspection
import io.panelassistant.android.util.GuardDbMaintenanceClient
import io.panelassistant.android.util.GuardDbMaintenanceProtocol
import io.panelassistant.android.util.GuardDbMaintenanceTransport
import io.panelassistant.android.util.GuardDbPreparedArm
import io.panelassistant.android.util.GuardDbPreparedArmLoad
import io.panelassistant.android.util.GuardDbSentinelLoad
import io.panelassistant.android.util.GuardDbSentinelState
import io.panelassistant.android.util.GuardDbStartupSentinel
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The real snapshot producer, helper client and published security record; every other observation is scripted. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class GuardDbBootstrapExportSnapshotInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    // The app's own security record lives in its no-backup directory, so the fixture publishes to one of its own.
    // A cache directory would not do: the record must belong to the app's own group.
    private val directory = File(app.noBackupFilesDir, "bootstrap-export-${System.nanoTime()}")
    private val context = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir(): File = directory
    }

    @After fun removeFixture() {
        directory.deleteRecursively()
    }

    @Test fun bootstrapExportChecksLiveInstalledPreparedAndHelperEvidence() {
        assertTrue("fixture: directory", directory.mkdirs())
        val authority = RemoteDebugSecurityAuthorityStore(directory)
        val epoch = authority.publishTransition()?.epoch ?: 0L
        assertTrue("fixture: hardened security record", authority.publishHardened(epoch))
        val sentinel = sentinel(BOOT, epoch)
        val prepared = prepared(BOOT, epoch)

        fun snapshot(
            installedA: GuardDbCandidateInspection = INSTALLED_A,
            preparedLoad: GuardDbPreparedArmLoad = GuardDbPreparedArmLoad.Valid(prepared),
            manifestExact: Boolean = true,
            capabilities: String = GuardDbBootstrapExportSnapshot.SUPPORTED_CAPABILITIES_REPLY,
            status: String = GuardDbBootstrapExportSnapshot.EMPTY_STATUS_REPLY,
            remoteDebugOff: Boolean = true,
            relayAbsent: Boolean = true,
            boot: String? = BOOT,
        ) = guardDbBootstrapExportSnapshot(
            context = context,
            expectedSentinel = sentinel,
            expectedSecurityEpoch = epoch,
            client = GuardDbMaintenanceClient(ScriptedHelper(capabilities, status)),
            loadSentinel = { GuardDbSentinelLoad.Valid(sentinel) },
            loadPrepared = { preparedLoad },
            exactManifest = { manifestExact && it == prepared },
            remoteDebugOff = { remoteDebugOff },
            cdpRelayAbsent = { relayAbsent },
            inspectInstalled = { file -> installedA.takeIf { file == File(app.applicationInfo.sourceDir) } },
            currentBootNonce = { boot },
        )

        val exported = snapshot()
        assertNotNull("matching evidence is exported", exported)
        assertEquals("sentinel", sentinel, exported!!.sentinel)
        assertEquals("prepared record", prepared, exported.prepared)
        assertEquals(
            "installed app",
            GuardDbBootstrapInstalledApp(4L, A_SHA, SIGNER_SHA, 568L, Config.VERSION, 11, 14, 14),
            exported.installedA,
        )
        assertEquals("helper bytes", 123L, exported.helper.bytes)
        assertEquals("helper file digest", HELPER_SHA, exported.helper.sha256)
        assertEquals("helper build ID", HELPER_BUILD, exported.helper.buildId)

        assertNull("a different build is installed", snapshot(installedA = INSTALLED_A.copy(sha256 = "0".repeat(64))))
        assertNull("nothing is prepared", snapshot(preparedLoad = GuardDbPreparedArmLoad.Absent))
        assertNull("the prepared files no longer match their record", snapshot(manifestExact = false))
        assertNull(
            "the running helper cannot recover on its own",
            snapshot(capabilities = "${GuardDbMaintenanceProtocol.CAPS_REPLY} SUPERVISED TERMINAL_RETIRE"),
        )
        assertNull(
            "the running helper already holds a session",
            snapshot(status = "OK GUARDSTATUS 1 STAGING $SESSION $BOOT NONE NONE 0 0 37 NONE NONE 1800000 1320000"),
        )
        assertNull("the panel has restarted since", snapshot(boot = "9".repeat(64)))
        assertNull("this boot cannot be identified", snapshot(boot = null))
        assertNull("remote debugging is on", snapshot(remoteDebugOff = false))
        assertNull("the debug relay is running", snapshot(relayAbsent = false))
        assertEquals("the same evidence is still exported", exported, snapshot())
    }

    private class ScriptedHelper(
        private val capabilities: String,
        private val status: String,
    ) : GuardDbMaintenanceTransport {
        override fun send(command: String): String? = when (command) {
            "GUARDCAPS" -> capabilities
            "GUARDSTATUS" -> status
            "GUARDSELF" -> "OK GUARDSELF 1 123 $HELPER_SHA $HELPER_BUILD"
            else -> null
        }
        override fun sendLong(command: String, timeoutMs: Long) = DaemonLongResult.NotSubmitted
        override fun sendFile(command: String, file: File, timeoutMs: Long) = DaemonStreamResult.NotSubmitted
        override fun sendBytesBounded(command: String, maxBytes: Long): ByteArray? = null
    }

    private companion object {
        val SESSION = "1".repeat(64)
        val BOOT = "2".repeat(64)
        val A_SHA = "a".repeat(64)
        val B_SHA = "b".repeat(64)
        val SETTINGS_SHA = "c".repeat(64)
        val HELPER_SHA = "6".repeat(64)
        val HELPER_BUILD = "7".repeat(64)
        val SIGNER_SHA = "8".repeat(64)
        val INSTALLED_A = GuardDbCandidateInspection(
            bytes = 4L,
            sha256 = A_SHA,
            versionCode = 568L,
            signerSha256 = SIGNER_SHA,
            contractMinimum = 11,
            contractMaximum = 14,
            expectedSchema = 14,
            settingsAuthorityVersion = 2,
            settingsAuthorityBytes = 3L,
            settingsAuthoritySha256 = SETTINGS_SHA,
        )

        fun sentinel(boot: String, epoch: Long) = GuardDbStartupSentinel(
            GuardDbSentinelState.BASELINE_READY,
            SESSION, boot,
            A_SHA, 568L, 14,
            B_SHA, 569L, 15,
            2, 3L, SETTINGS_SHA,
            epoch, 8888,
        )

        fun prepared(boot: String, epoch: Long) = GuardDbPreparedArm(
            SESSION, boot,
            4L, A_SHA, 568L, 11, 14, 14,
            5L, B_SHA, 569L, 11, 15, 15,
            4L, "3".repeat(64), 14, 37L, "4".repeat(64), "5".repeat(64),
            GuardDbMaintenanceProtocol.MAX_OVERALL_BUDGET_MS,
            2, 3L, SETTINGS_SHA, epoch,
        )
    }
}
