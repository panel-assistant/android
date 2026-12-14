package io.panelassistant.android.util

import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app's own update through [ConfirmedSelfInstaller.install], the path a panel without root or the
 * helper takes. The candidate (see app/src/androidTest/fixtures/self-update-candidate) is this app under
 * another signer: Android takes it into the session, decides whether to ask the person at the panel, and
 * only then refuses it, before it would stop the app, so the app under test is never replaced.
 *
 * Run this class on its own, after `appops set io.panelassistant.android REQUEST_INSTALL_PACKAGES allow`:
 * Android kills the app when that app-op changes, so the test cannot set it itself.
 */
@RunWith(AndroidJUnit4::class)
class ConfirmedSelfInstallerInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var candidate: File

    @Before fun stageCandidate() {
        assumeTrue("Android 12 is the first release that can update an app without asking", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        assertTrue(
            "run with the install-unknown-apps app-op allowed for ${context.packageName}",
            context.packageManager.canRequestPackageInstalls(),
        )
        candidate = File(context.cacheDir, "self-update-candidate.apk")
        instrumentation.context.assets.open("self-update-candidate.apk").use { input ->
            candidate.outputStream().use { input.copyTo(it) }
        }
    }

    @After fun clearUp() {
        if (::candidate.isInitialized) candidate.delete()
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    @Test fun ownUpdateReachesInstallWithoutAskingThePanelAndAQuickSecondOneFallsBackToTheConfirmation() {
        // Android lets an installer update a package silently about once every 30 s and asks in between
        // (observed on the API 35 emulator). A run straight after another may meet that window first.
        var first = attempt()
        if (first.asked > 0) {
            SystemClock.sleep(SILENT_UPDATE_SPACING_MS)
            first = attempt()
        }
        assertEquals("Android asked the panel to confirm the app's own update", 0, first.asked)
        assertEquals("an update Android does not ask about must keep the state fence", 0, first.released)
        val outcome = first.outcome
        assertTrue(
            "the candidate should reach Android's install step and be refused there: $outcome",
            outcome is InstallOutcome.Rejected && outcome.message.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"),
        )

        // Android asks for this one; the session must show its confirmation and announce it once.
        val second = attempt(timeoutMs = CONFIRMATION_WAIT_MS)
        assertEquals("the confirmation fallback should announce itself once", 1, second.asked)
        assertTrue("state writes must resume before Android's confirmation is shown", second.releasedBeforeAsking)
        assertEquals("nobody confirmed, so the install is still waiting", null, second.outcome)
    }

    private class Attempt(val asked: Int, val released: Int, val releasedBeforeAsking: Boolean, val outcome: InstallOutcome?)

    /**
     * One install of the candidate. It stops once Android asks (nobody here taps Install), and a null
     * outcome means the session was still waiting then, or at [timeoutMs].
     */
    private fun attempt(timeoutMs: Long = INSTALL_TIMEOUT_MS): Attempt {
        val asked = AtomicInteger()
        val released = AtomicInteger()
        var releasedBeforeAsking = false
        val submission = object : AppInstaller.InstallSubmission {
            override fun submit(commit: () -> Unit): InstallOutcome.Failure? {
                commit()
                return null
            }

            override fun releaseBeforeConfirmation() {
                released.incrementAndGet()
            }
        }
        val outcome = runBlocking {
            val install = async(Dispatchers.Default) {
                ConfirmedSelfInstaller.install(
                    context, candidate, context.packageName, 1L, submission,
                ) {
                    if (asked.incrementAndGet() == 1) releasedBeforeAsking = released.get() > 0
                }
            }
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!install.isCompleted && asked.get() == 0 && SystemClock.elapsedRealtime() < deadline) delay(100)
            if (install.isCompleted) {
                install.await()
            } else {
                // Leave the confirmation on screen long enough to be sure it is the only announcement.
                if (asked.get() > 0) delay(CONFIRMATION_SETTLE_MS)
                install.cancelAndJoin()
                null
            }
        }
        // A shown confirmation outlives its abandoned session; put the launcher back for the next attempt.
        if (asked.get() > 0) instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        return Attempt(asked.get(), released.get(), releasedBeforeAsking, outcome)
    }

    private companion object {
        const val INSTALL_TIMEOUT_MS = 60_000L
        const val CONFIRMATION_WAIT_MS = 30_000L
        const val CONFIRMATION_SETTLE_MS = 2_000L
        const val SILENT_UPDATE_SPACING_MS = 31_000L
    }
}
