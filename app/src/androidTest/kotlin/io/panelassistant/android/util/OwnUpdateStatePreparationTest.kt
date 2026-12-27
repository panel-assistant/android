package io.panelassistant.android.util

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.Config
import io.panelassistant.android.PaneldService
import io.panelassistant.android.http.RevisionStore
import io.panelassistant.android.panelassistant.PanelAssistantUpdatePolicy
import io.panelassistant.android.persistence.AppState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the app does to its own settings before it replaces itself, from the installer's entry point with the
 * real database and files. The install command is answered here instead of run, so nothing is installed.
 * Dedicated runner: a fresh process and cleared data, because core tests delete the database this process holds open.
 */
@RunWith(AndroidJUnit4::class)
class OwnUpdateStatePreparationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun ownUpdateRecordsTheSettingsAndHoldsStateWritesBeforeTheInstallCommand() {
        // The running service has opened the database and set its own update policy, once, before this test sets one.
        PaneldService.start(context)
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        while (AppInstaller.livePanelUpdatePolicy == null) {
            assertTrue("the service never set its update policy", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(50)
        }
        // This build, read as the release-signed update that a test build cannot be.
        val installed = requireNotNull(AppInstaller.inspect(context, context.packageCodePath))
        val candidate = installed.copy(signerSha256s = setOf(AppInstaller.HA_PANELD.certSha256))
        val protocol = requireNotNull(candidate.nativeProtocolRange)
        val apk = File.createTempFile("own-update", ".apk", context.cacheDir)
        val newestBefore = newestRevision()
        var newestAtInstall: Long? = null
        var writesHeldAtInstall = false
        val policy = AppInstaller.livePanelUpdatePolicy
        AppInstaller.livePanelUpdatePolicy = { PanelAssistantUpdatePolicy(protocol.first, protocol.last, prerelease = true) }
        val outcome = try {
            runBlocking {
                AppInstaller.installLocalApkAdmitted(
                    context, apk, component = "paneld",
                    recordSettings = { ConfigUpgradeBackup.snapshot(Config(context), context.filesDir) },
                    inspectCandidate = { candidate },
                    hasSu = { true }, hasDaemon = { false }, canConfirm = { false },
                    runSuInstall = { _, _ ->
                        newestAtInstall = newestRevision()
                        writesHeldAtInstall = !stateWritesCanBeHeld()
                        "Failure [INSTALL_FAILED_ABORTED]"
                    },
                )
            }
        } finally {
            AppInstaller.livePanelUpdatePolicy = policy
            apk.delete()
        }

        val atInstall = requireNotNull(newestAtInstall) { "the update never reached the install command: $outcome" }
        assertTrue("the settings must be in the revision history before the app is replaced", atInstall > newestBefore)
        assertTrue("state writes must be held while Android replaces the app", writesHeldAtInstall)
        assertTrue("state writes must resume after a failed update", stateWritesCanBeHeld())
    }

    private fun newestRevision(): Long = RevisionStore(context.filesDir).list().firstOrNull()?.first ?: 0L

    /** Only one holder at a time may stop state writes, so this is false exactly while an update holds them. */
    private fun stateWritesCanBeHeld(): Boolean =
        AppState.quiesceForSelfReplace(context, FLUSH_MS)?.also { it.close() } != null

    private companion object {
        const val FLUSH_MS = 10_000L
    }
}
