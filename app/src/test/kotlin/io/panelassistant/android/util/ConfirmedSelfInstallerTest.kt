package io.panelassistant.android.util

import android.content.pm.PackageInstaller
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.util.ConfirmedSelfInstaller.SessionReport
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmedSelfInstallerTest {
    private fun reports(vararg items: SessionReport) = Channel<SessionReport>(Channel.UNLIMITED).apply {
        items.forEach { trySend(it) }
    }

    @Test fun aConfirmedSessionShowsAndroidsConfirmationAnnouncesItOnceAndSucceeds() = runTest {
        var shown = 0
        var announced = 0
        val outcome = ConfirmedSelfInstaller.follow(
            reports(
                SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null),
                SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null),
                SessionReport(PackageInstaller.STATUS_SUCCESS, null),
            ),
            beforeConfirmation = {},
            showConfirmation = { shown++; true },
            onAwaitingConfirmation = { announced++ },
            successConfirmed = { true },
            canPressItself = { true },
        )
        assertEquals(InstallOutcome.Succeeded, outcome)
        assertEquals(2, shown)
        assertEquals(1, announced)
    }

    @Test fun anAbortedSessionIsRetryableAndNamesBothCauses() = runTest {
        val outcome = ConfirmedSelfInstaller.follow(
            reports(
                SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null),
                SessionReport(PackageInstaller.STATUS_FAILURE_ABORTED, "user"),
            ),
            beforeConfirmation = {},
            showConfirmation = { true },
            onAwaitingConfirmation = {},
            successConfirmed = { true },
            canPressItself = { true },
        )
        assertTrue(outcome is InstallOutcome.Retryable)
        assertEquals(
            "update not installed: cancelled on the panel or refused by its package verifier (user)",
            (outcome as InstallOutcome.Failure).message,
        )
    }

    @Test fun aVerifierRefusalIsToldApartFromACancel() = runTest {
        val outcome = ConfirmedSelfInstaller.follow(
            reports(
                SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null),
                SessionReport(PackageInstaller.STATUS_FAILURE_ABORTED, "INSTALL_FAILED_VERIFICATION_FAILURE: rejected"),
            ),
            beforeConfirmation = {},
            showConfirmation = { true },
            onAwaitingConfirmation = {},
            successConfirmed = { true },
            canPressItself = { true },
        )
        // Released Panel Assistant versions know a final refusal by "install blocked on the panel (…)".
        assertEquals(
            "install blocked on the panel (Android's package verifier refused it: INSTALL_FAILED_VERIFICATION_FAILURE)",
            (outcome as InstallOutcome.Retryable).message,
        )
    }

    @Test fun aConfirmationThePanelCannotShowEndsTheAttempt() = runTest {
        var announced = false
        val outcome = ConfirmedSelfInstaller.follow(
            reports(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null)),
            beforeConfirmation = {},
            showConfirmation = { false },
            onAwaitingConfirmation = { announced = true },
            successConfirmed = { true },
            canPressItself = { true },
        )
        assertTrue(outcome is InstallOutcome.Retryable)
        assertEquals(false, announced)
    }

    @Test fun nobodyTappingEndsAsRetryableAfterTheTimeout() = runTest {
        val outcome = ConfirmedSelfInstaller.follow(
            reports(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null)),
            beforeConfirmation = {},
            showConfirmation = { true },
            onAwaitingConfirmation = {},
            successConfirmed = { true },
            canPressItself = { true },
            timeoutMs = 1_000L,
        )
        assertTrue(outcome is InstallOutcome.Retryable)
        assertEquals(
            "update not confirmed on the panel in time: the panel asked Android to show its install prompt and no " +
                "press of Install was reported within 5 minutes. Start the update again when someone at the panel " +
                "can press Install.",
            (outcome as InstallOutcome.Retryable).message,
        )
    }

    @Test fun withoutTheServiceThePromptStillShowsAndTheTimeoutSaysHowToRecover() = runTest {
        var shown = false
        var announced = false
        var resumed = false
        val outcome = ConfirmedSelfInstaller.follow(
            reports(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null)),
            beforeConfirmation = { resumed = true },
            showConfirmation = { shown = true; true },
            onAwaitingConfirmation = { announced = true },
            successConfirmed = { true },
            canPressItself = { false },
            timeoutMs = 1_000L,
        )
        // A person at the panel can still press Install: the prompt is shown and Home Assistant told.
        assertEquals(true, shown)
        assertEquals(true, announced)
        assertEquals(true, resumed)
        assertEquals(
            "update not confirmed on the panel in time: the panel asked Android to show its install prompt and no " +
                "press of Install was reported within 5 minutes. Panel Assistant's accessibility service was not " +
                "connected, so nothing could press Install without someone at the panel. Turn on Panel Assistant in " +
                "the panel's Accessibility settings, or have someone at the panel press Install, then start the update again.",
            (outcome as InstallOutcome.Retryable).message,
        )
    }

    @Test fun aPromptAndroidWouldNotShowFailsAtOnceAndSaysWhy() = runTest {
        var shown = false
        var announced = false
        val outcome = ConfirmedSelfInstaller.follow(
            reports(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null)),
            beforeConfirmation = {},
            showConfirmation = { shown = true; true },
            onAwaitingConfirmation = { announced = true },
            successConfirmed = { true },
            canPressItself = { false },
            promptReachable = { false },
        )
        // Nothing is shown or announced: Home Assistant must not ask anyone to tap a prompt that is not there.
        assertEquals(false, shown)
        assertEquals(false, announced)
        // Panel Assistant reports a failed update only for the message prefixes it knows; "update not confirmed" is one.
        assertEquals(
            "update not confirmed: Android's install prompt was not opened, because Panel Assistant was not on the " +
                "panel's screen. Turn on Panel Assistant in the panel's Accessibility settings, or open Panel Assistant " +
                "on the panel, then start the update again.",
            (outcome as InstallOutcome.Retryable).message,
        )
    }

    @Test fun aPromptAlreadyShownIsNotWithdrawnWhenAndroidAsksAgain() = runTest {
        // Once the prompt is up, the installer covers this app, so a second request finds it in the background.
        val reachable = ArrayDeque(listOf(true, false))
        var shown = 0
        val outcome = ConfirmedSelfInstaller.follow(
            reports(
                SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null),
                SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null),
                SessionReport(PackageInstaller.STATUS_SUCCESS, null),
            ),
            beforeConfirmation = {},
            showConfirmation = { shown++; true },
            onAwaitingConfirmation = {},
            successConfirmed = { true },
            canPressItself = { false },
            promptReachable = { reachable.removeFirstOrNull() ?: false },
        )
        assertEquals(InstallOutcome.Succeeded, outcome)
        assertEquals(2, shown)
    }

    @Test fun androidBlocksThePromptOnlyFromTheBackgroundWithNoExemption() {
        fun reachable(sdk: Int, visible: Boolean = false, overlay: Boolean = false, service: Boolean = false) =
            ConfirmedSelfInstaller.promptReachable(sdk, visible, overlay, service)
        // Android 9 and older start the prompt from anywhere (the Fire TV path).
        assertTrue(reachable(28))
        for (sdk in listOf(29, 30, 34)) {
            assertEquals(false, reachable(sdk))
            assertTrue(reachable(sdk, visible = true))
            assertTrue(reachable(sdk, overlay = true))
            assertTrue(reachable(sdk, service = true))
        }
    }

    @Test fun aScreenThatSleptOnThisAppStillCountsAsShowingIt() {
        assertTrue(ConfirmedSelfInstaller.onScreen(foreground = true, interactive = true, stoppedBySleep = false))
        assertTrue(ConfirmedSelfInstaller.onScreen(foreground = false, interactive = false, stoppedBySleep = true))
        // Behind another app, asleep or awake; and awake again after a sleep that began on this app.
        assertEquals(false, ConfirmedSelfInstaller.onScreen(foreground = false, interactive = false, stoppedBySleep = false))
        assertEquals(false, ConfirmedSelfInstaller.onScreen(foreground = false, interactive = true, stoppedBySleep = false))
        assertEquals(false, ConfirmedSelfInstaller.onScreen(foreground = false, interactive = true, stoppedBySleep = true))
    }

    @Test fun androidNeverAskingIsNotReportedAsNobodyTapping() = runTest {
        val outcome = ConfirmedSelfInstaller.follow(
            reports(),
            beforeConfirmation = {},
            showConfirmation = { true },
            onAwaitingConfirmation = {},
            successConfirmed = { true },
            canPressItself = { true },
            timeoutMs = 1_000L,
        )
        assertTrue(outcome is InstallOutcome.Retryable)
        assertEquals(
            "update not started: Android never asked the panel to confirm the install",
            (outcome as InstallOutcome.Retryable).message,
        )
    }

    /**
     * Android leaves an abandoned session's prompt on screen, where Install can no longer install anything.
     * Only a shown prompt the session ends without answering sends the screen back, and only once the
     * session has gone; a final report means the prompt closed itself and the person who answered stays put.
     */
    @Test fun onlyAPromptLeftWaitingSendsTheScreenBackOnceTheSessionHasGone() = runTest {
        val ask = SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null)
        class Ending(
            val name: String,
            val shown: Boolean,
            val returns: Boolean,
            val cancelAfterMs: Long? = null,
            val send: (Channel<SessionReport>) -> Unit,
        )
        val endings = listOf(
            Ending("nobody pressed Install in time", shown = true, returns = true) { it.trySend(ask) },
            Ending("the installer stopped reporting", shown = true, returns = true) { it.trySend(ask); it.close() },
            Ending("the wait was cancelled", shown = true, returns = true, cancelAfterMs = 500L) { it.trySend(ask) },
            Ending("Cancel pressed on the panel", shown = true, returns = false) {
                it.trySend(ask); it.trySend(SessionReport(PackageInstaller.STATUS_FAILURE_ABORTED, "user"))
            },
            Ending("the install failed after Install", shown = true, returns = false) {
                it.trySend(ask); it.trySend(SessionReport(PackageInstaller.STATUS_FAILURE, "failed"))
            },
            Ending("installed", shown = true, returns = false) {
                it.trySend(ask); it.trySend(SessionReport(PackageInstaller.STATUS_SUCCESS, null))
            },
            Ending("the prompt could not be shown", shown = false, returns = false) { it.trySend(ask) },
            Ending("Android never asked", shown = false, returns = false) {},
        )
        for (ending in endings) {
            val events = mutableListOf<String>()
            val following = suspend {
                ConfirmedSelfInstaller.followCommitted(
                    Channel<SessionReport>(Channel.UNLIMITED).also(ending.send),
                    beforeConfirmation = {},
                    showConfirmation = { ending.shown },
                    onAwaitingConfirmation = {},
                    successConfirmed = { true },
                    canPressItself = { true },
                    abandon = { events += "abandon" },
                    sessionExists = { events += "session gone"; false },
                    returnScreen = { events += "return" },
                    timeoutMs = 1_000L,
                )
            }
            runCatching { ending.cancelAfterMs?.let { withTimeout(it) { following() } } ?: following() }
            if (ending.returns) {
                assertEquals(ending.name, listOf("abandon", "session gone", "return"), events)
            } else {
                assertEquals(ending.name, false, "return" in events)
            }
        }
    }

    /** The screen goes back to the surface the panel is configured to show, through the panel's own launcher. */
    @Test fun aPromptNobodyPressedHandsTheScreenToTheConfiguredSurface() = runTest {
        val own = "io.panelassistant.android"
        val external = "org.example.dashboard"
        class Owner(val name: String, val launcher: String, val dashboard: String, val builtinReady: Boolean, val started: String)
        for (owner in listOf(
            Owner("external dashboard", "", external, builtinReady = false, started = "$external/.Main"),
            Owner("Panel admin as launcher", own, "", builtinReady = true, started = "$own/.AdminLauncherActivity"),
            Owner("ready built-in dashboard", "", "", builtinReady = true, started = "$own/.DashboardActivity"),
            Owner("built-in dashboard not set up", "", "", builtinReady = false, started = "$own/.AdminLauncherActivity"),
        )) {
            val env = FakeSystemEnv(ownPackage = own, launchers = mapOf(external to "$external/.Main"))
            val system = SystemController(
                env = env,
                root = FakeRootShell(available = false, runResult = false),
                daemon = FakeDaemon(available = false),
            )
            ConfirmedSelfInstaller.followCommitted(
                reports(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null)),
                beforeConfirmation = {},
                showConfirmation = { true },
                onAwaitingConfirmation = {},
                successConfirmed = { true },
                canPressItself = { true },
                abandon = {},
                sessionExists = { false },
                returnScreen = { system.returnToConfiguredSurface(owner.launcher, owner.dashboard, owner.builtinReady) },
                timeoutMs = 1_000L,
            )
            assertEquals(owner.name, listOf(owner.started), env.directStarts)
        }
    }

    @Test fun storageBlockedAndUnknownFailuresStayRetryable() {
        for (status in listOf(
            PackageInstaller.STATUS_FAILURE_STORAGE,
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE,
        )) {
            val step = ConfirmedSelfInstaller.classify(SessionReport(status, "reason"))
            assertTrue("status $status", (step as ConfirmedSelfInstaller.Step.Done).outcome is InstallOutcome.Retryable)
        }
    }

    @Test fun anIncompatiblePackageIsADurableRejection() {
        val step = ConfirmedSelfInstaller.classify(SessionReport(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, "signatures"))
        assertTrue((step as ConfirmedSelfInstaller.Step.Done).outcome is InstallOutcome.Rejected)
    }

    @Test fun aReportedSuccessWithoutTheNewVersionInstalledIsNotASuccess() = runTest {
        // A report that did not come from a finished install (a forged broadcast) must not leave the caller
        // holding its success-only state.
        val outcome = ConfirmedSelfInstaller.follow(
            reports(SessionReport(PackageInstaller.STATUS_SUCCESS, null)),
            beforeConfirmation = {},
            showConfirmation = { true },
            onAwaitingConfirmation = {},
            successConfirmed = { false },
            canPressItself = { true },
        )
        assertEquals(
            "install reported success but the new version is not installed",
            (outcome as? InstallOutcome.Retryable)?.message,
        )
    }

    @Test fun aSuccessThatCannotBeVerifiedIsNotASuccess() = runTest {
        // The installed-version lookup can throw (package manager unavailable); that is not proof of success.
        val outcome = ConfirmedSelfInstaller.follow(
            reports(SessionReport(PackageInstaller.STATUS_SUCCESS, null)),
            beforeConfirmation = {},
            showConfirmation = { true },
            onAwaitingConfirmation = {},
            successConfirmed = { throw IllegalStateException("package lookup failed") },
            canPressItself = { true },
        )
        assertEquals(
            "install reported success but the new version is not installed",
            (outcome as? InstallOutcome.Retryable)?.message,
        )
    }

    @Test fun aConfirmationOpensOnlyASystemApp() {
        assertTrue(ConfirmedSelfInstaller.mayShowConfirmation(android.content.pm.ApplicationInfo.FLAG_SYSTEM))
        assertEquals(false, ConfirmedSelfInstaller.mayShowConfirmation(0))
        assertEquals(false, ConfirmedSelfInstaller.mayShowConfirmation(null))
    }

    @Test fun onlyTheSelfUpdatePromptIsOfferedToAccessibilityForAutomaticConfirmation() {
        val systemInstaller = "com.android.packageinstaller"
        for (selfUpdate in listOf(true, false)) {
            ConfirmedSelfInstaller.showPanelConfirmation(selfUpdate, systemInstaller) {
                assertEquals(if (selfUpdate) systemInstaller else null, ConfirmedSelfInstaller.awaitingConfirmationIn())
            }
            ConfirmedSelfInstaller.confirmationPressed(systemInstaller)
        }
    }

    @Test fun onlyTheAppsOwnUpdateAsksAndroidToSkipThePrompt() {
        val notRequired = PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
        val required = PackageInstaller.SessionParams.USER_ACTION_REQUIRED
        assertEquals(notRequired, ConfirmedSelfInstaller.requestedUserAction(selfUpdate = true, sdkInt = 31))
        assertEquals(notRequired, ConfirmedSelfInstaller.requestedUserAction(selfUpdate = true, sdkInt = 37))
        // A reviewed upload of another package is always confirmed by the person at the panel.
        assertEquals(required, ConfirmedSelfInstaller.requestedUserAction(selfUpdate = false, sdkInt = 31))
        assertEquals(required, ConfirmedSelfInstaller.requestedUserAction(selfUpdate = false, sdkInt = 37))
        // Android 11 and earlier have no such setting.
        assertEquals(null, ConfirmedSelfInstaller.requestedUserAction(selfUpdate = true, sdkInt = 30))
        assertEquals(null, ConfirmedSelfInstaller.requestedUserAction(selfUpdate = false, sdkInt = 30))
    }

    @Test fun theInstalledVersionMustReachTheCandidate() {
        assertTrue(ConfirmedSelfInstaller.installedAtLeast(1251L, 1251L))
        assertEquals(false, ConfirmedSelfInstaller.installedAtLeast(1250L, 1251L))
        assertEquals(false, ConfirmedSelfInstaller.installedAtLeast(null, 1251L))
    }
}
