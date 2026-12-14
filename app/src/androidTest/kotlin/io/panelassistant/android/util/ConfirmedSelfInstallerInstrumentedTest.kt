package io.panelassistant.android.util

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.panelassistant.android.Config
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.persistence.StateQuiescence
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private val main = Handler(Looper.getMainLooper())
    private val config by lazy { Config(context) }
    private var savedTheme: Boolean? = null

    @Before fun stageCandidate() {
        assumeTrue("Android 12 is the first release that can update an app without asking", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        assertTrue(
            "run with the install-unknown-apps app-op allowed for ${context.packageName}",
            context.packageManager.canRequestPackageInstalls(),
        )
        savedTheme = config.dashboardThemeDark
        candidate = File(context.cacheDir, "self-update-candidate.apk")
        instrumentation.context.assets.open("self-update-candidate.apk").use { input ->
            candidate.outputStream().use { input.copyTo(it) }
        }
    }

    @After fun clearUp() {
        if (::candidate.isInitialized) candidate.delete()
        savedTheme?.let(config::setDashboardThemeDark) ?: config.clearDashboardThemeDark()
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
        assertTrue("the refusal must arrive while the dashboard write waits on the main thread", first.mainWriteWaitedForTheFence)
        assertTrue("the dashboard write must finish once the install ends", first.mainWriteFinished)
        assertFalse("Android must no longer hold the session", first.sessionLeft)
        val outcome = first.outcome
        assertTrue(
            "the candidate should reach Android's install step and be refused there: $outcome",
            outcome is InstallOutcome.Rejected && outcome.message.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"),
        )

        // Android asks for this one; the session must show its confirmation and announce it once.
        val second = attempt(timeoutMs = CONFIRMATION_WAIT_MS)
        assertEquals("the confirmation fallback should announce itself once", 1, second.asked)
        assertTrue("state writes must resume before Android's confirmation is shown", second.releasedBeforeAsking)
        assertTrue("the dashboard write must finish while the confirmation waits", second.mainWriteFinishedWhileAsking)
        assertFalse("a cancelled install must leave no session behind", second.sessionLeft)
        assertEquals("nobody confirmed, so the install is still waiting", null, second.outcome)
    }

    private class Attempt(
        val asked: Int,
        val released: Int,
        val releasedBeforeAsking: Boolean,
        /** Whether the dashboard write on the main thread was still waiting when the state fence ended. */
        val mainWriteWaitedForTheFence: Boolean,
        val mainWriteFinished: Boolean,
        /** Whether that write had finished while Android's confirmation was still waiting. */
        val mainWriteFinishedWhileAsking: Boolean,
        val sessionLeft: Boolean,
        val outcome: InstallOutcome?,
    )

    /**
     * One install of the candidate through AppInstaller's state fence, as the app's own update takes it,
     * with a dashboard write on the main thread waiting behind that fence. It stops once Android asks
     * (nobody here taps Install), and a null outcome means the session was still waiting then, or at
     * [timeoutMs].
     */
    private fun attempt(timeoutMs: Long = INSTALL_TIMEOUT_MS): Attempt {
        val asked = AtomicInteger()
        val released = AtomicInteger()
        val releasedBeforeAsking = AtomicBoolean()
        val mainWrite = CountDownLatch(1)
        val mainWriteWaitedForTheFence = AtomicBoolean()
        val mainWriteFinishedWhileAsking = AtomicBoolean()
        val theme = !(config.dashboardThemeDark ?: true)
        val outcome = runBlocking {
            val install = async(Dispatchers.Default) {
                AppInstaller.installWithStateQuiescence(
                    route = AppInstaller.InstallRoute.CONFIRMED,
                    prepare = {
                        val fence = AppState.quiesceForSelfReplace(context, STATE_FLUSH_MS)
                        fence?.let {
                            StateQuiescence {
                                mainWriteWaitedForTheFence.set(mainWrite.count > 0)
                                it.close()
                            }
                        }
                    },
                    onDeferred = { InstallOutcome.Retryable("state is still being saved") },
                ) { fenced ->
                    val submission = object : AppInstaller.InstallSubmission {
                        override fun submit(commit: () -> Unit): InstallOutcome.Failure? = fenced.submit {
                            commit()
                            // What the dashboard does when Home Assistant's theme changes.
                            main.post {
                                config.setDashboardThemeDark(theme)
                                mainWrite.countDown()
                            }
                        }

                        override fun releaseBeforeConfirmation() {
                            released.incrementAndGet()
                            fenced.releaseBeforeConfirmation()
                        }
                    }
                    ConfirmedSelfInstaller.install(context, candidate, context.packageName, 1L, submission) {
                        if (asked.incrementAndGet() == 1) releasedBeforeAsking.set(released.get() > 0)
                    }
                }
            }
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!install.isCompleted && asked.get() == 0 && SystemClock.elapsedRealtime() < deadline) delay(100)
            if (install.isCompleted) {
                install.await()
            } else {
                // Leave the confirmation on screen long enough to be sure it is the only announcement.
                if (asked.get() > 0) {
                    delay(CONFIRMATION_SETTLE_MS)
                    mainWriteFinishedWhileAsking.set(mainWrite.count == 0L)
                }
                install.cancelAndJoin()
                null
            }
        }
        val mainWriteFinished = mainWrite.await(MAIN_WRITE_WAIT_MS, TimeUnit.MILLISECONDS)
        val sessionLeft = context.packageManager.packageInstaller.mySessions.any { it.appPackageName == context.packageName }
        // A shown confirmation outlives its abandoned session; put the launcher back for the next attempt.
        if (asked.get() > 0) instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        return Attempt(
            asked.get(), released.get(), releasedBeforeAsking.get(), mainWriteWaitedForTheFence.get(), mainWriteFinished,
            mainWriteFinishedWhileAsking.get(), sessionLeft, outcome,
        )
    }

    private companion object {
        const val INSTALL_TIMEOUT_MS = 60_000L
        const val CONFIRMATION_WAIT_MS = 30_000L
        const val CONFIRMATION_SETTLE_MS = 2_000L
        const val SILENT_UPDATE_SPACING_MS = 31_000L
        const val STATE_FLUSH_MS = 10_000L
        const val MAIN_WRITE_WAIT_MS = 5_000L
    }
}
