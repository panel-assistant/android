package io.panelassistant.android.util

import android.content.pm.PackageInstaller
import io.panelassistant.android.Config
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.persistence.StateMutation
import io.panelassistant.android.persistence.StateMutationAdmission
import io.panelassistant.android.persistence.StateNamespacePersistence
import io.panelassistant.android.persistence.StateQuiescence
import io.panelassistant.android.persistence.quiesceStateWrites
import io.panelassistant.android.util.ConfirmedSelfInstaller.SessionReport
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfInstallQuiescenceTest {
    @Test fun confirmedSessionDefersWritesDuringCommitButSavesDurablyWhileAwaitingTheTap() {
        Fixture().use { fixture ->
            val reports = Channel<SessionReport>(Channel.UNLIMITED)
            val awaitingTap = CountDownLatch(1)
            val installing = fixture.install(AppInstaller.InstallRoute.CONFIRMED) { submission ->
                submission.submit {
                    fixture.installEntered.countDown()
                    assertTrue(fixture.finishInstall.await(5, TimeUnit.SECONDS))
                    reports.trySend(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null))
                }?.let { return@install it }
                ConfirmedSelfInstaller.followCommitted(
                    reports,
                    beforeConfirmation = submission::releaseBeforeConfirmation,
                    showConfirmation = { true },
                    onAwaitingConfirmation = { awaitingTap.countDown() },
                    successConfirmed = { true },
                    canPressItself = { true },
                    abandon = {},
                    sessionExists = { false },
                    returnScreen = {},
                    timeoutMs = 10_000,
                )
            }
            try {
                assertTrue(fixture.installEntered.await(5, TimeUnit.SECONDS))
                val writing = fixture.saveConfig()
                assertBlocked(writing)
                fixture.finishInstall.countDown()
                assertTrue(awaitingTap.await(5, TimeUnit.SECONDS))
                assertFalse("the Android confirmation must still be waiting", installing.isDone)
                assertTrue("Configure save must finish while waiting for the tap", awaitCompletion(writing, 2))
                fixture.assertDurable()
                reports.trySend(SessionReport(PackageInstaller.STATUS_SUCCESS, null))
                assertEquals(InstallOutcome.Succeeded, awaitCompletion(installing))
                fixture.assertDurable()
            } finally {
                reports.close()
            }
        }
    }

    /** Android replaces the app straight after an update it does not ask about: no admitted write may still be queued. */
    @Test fun confirmedSessionAndroidDoesNotAskAboutKeepsTheWriteFenceUntilProcessReplacement() {
        Fixture().use { fixture ->
            val reports = Channel<SessionReport>(Channel.UNLIMITED)
            val installing = fixture.install(AppInstaller.InstallRoute.CONFIRMED) { submission ->
                submission.submit { fixture.installEntered.countDown() }?.let { return@install it }
                ConfirmedSelfInstaller.followCommitted(
                    reports,
                    beforeConfirmation = submission::releaseBeforeConfirmation,
                    showConfirmation = { true },
                    onAwaitingConfirmation = {},
                    successConfirmed = { true },
                    canPressItself = { true },
                    abandon = {},
                    sessionExists = { false },
                    returnScreen = {},
                    timeoutMs = 10_000,
                )
            }
            try {
                assertTrue(fixture.installEntered.await(5, TimeUnit.SECONDS))
                val writing = fixture.saveConfig()
                assertBlocked(writing)
                reports.trySend(SessionReport(PackageInstaller.STATUS_SUCCESS, null))
                assertEquals(InstallOutcome.Succeeded, awaitCompletion(installing))
                assertBlocked(writing)
                fixture.lease?.close() // what process replacement does
                assertTrue(awaitCompletion(writing))
            } finally {
                reports.close()
            }
        }
    }

    /**
     * Every end of a confirmed session that leaves this app running gives state writes back, but only once
     * Android no longer holds the session: an abandon Android defers during the final install can still
     * replace the app.
     */
    @Test fun confirmedSessionEndsTheWriteFenceWheneverTheAppKeepsRunning() {
        class Ending(
            val name: String,
            val timeoutMs: Long = 10_000,
            val showConfirmation: () -> Boolean = { true },
            val successConfirmed: Boolean = true,
            val sessionLingers: Boolean = false,
            val cancelAfterMs: Long? = null,
            /** The session lookup fails once before it answers. */
            val lookupFailsOnce: Boolean = false,
            val end: (Channel<SessionReport>) -> Unit = {},
        )
        val endings = listOf(
            Ending("refused without asking") {
                it.trySend(SessionReport(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, "INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
            },
            Ending("cancelled or refused by a verifier") {
                it.trySend(SessionReport(PackageInstaller.STATUS_FAILURE_ABORTED, null))
            },
            Ending("success reported but not installed", successConfirmed = false) {
                it.trySend(SessionReport(PackageInstaller.STATUS_SUCCESS, null))
            },
            Ending("installer stopped reporting") { it.close() },
            Ending("no report in time, abandon deferred by the final install", timeoutMs = 1_000, sessionLingers = true),
            Ending("confirmation could not be shown", showConfirmation = { false }) {
                it.trySend(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null))
            },
            Ending("cancelled while following, abandon deferred", cancelAfterMs = 300, sessionLingers = true),
            Ending(
                "no report in time, abandon deferred, session lookup fails once",
                timeoutMs = 1_000,
                sessionLingers = true,
                lookupFailsOnce = true,
            ),
            Ending("failed while following", showConfirmation = { throw IllegalStateException("installer gone") }) {
                it.trySend(SessionReport(PackageInstaller.STATUS_PENDING_USER_ACTION, null))
            },
        )
        for (ending in endings) {
            Fixture().use { fixture ->
                val reports = Channel<SessionReport>(Channel.UNLIMITED)
                val abandoned = CountDownLatch(1)
                val sessionGone = AtomicBoolean(!ending.sessionLingers)
                val lookupFailed = AtomicBoolean(!ending.lookupFailsOnce)
                val installing = fixture.install(AppInstaller.InstallRoute.CONFIRMED) { submission ->
                    submission.submit { fixture.installEntered.countDown() }?.let { return@install it }
                    val following: suspend () -> InstallOutcome = {
                        ConfirmedSelfInstaller.followCommitted(
                            reports,
                            beforeConfirmation = submission::releaseBeforeConfirmation,
                            showConfirmation = { ending.showConfirmation() },
                            onAwaitingConfirmation = {},
                            successConfirmed = { ending.successConfirmed },
                            canPressItself = { true },
                            abandon = { abandoned.countDown() },
                            sessionExists = {
                                if (lookupFailed.compareAndSet(false, true)) throw IllegalStateException("system server busy")
                                !sessionGone.get()
                            },
                            returnScreen = {},
                            timeoutMs = ending.timeoutMs,
                        )
                    }
                    ending.cancelAfterMs?.let { withTimeout(it) { following() } } ?: following()
                }
                try {
                    assertTrue(ending.name, fixture.installEntered.await(5, TimeUnit.SECONDS))
                    val writing = fixture.saveConfig()
                    assertBlocked(writing)
                    ending.end(reports)
                    assertTrue("${ending.name}: the session must be abandoned", abandoned.await(5, TimeUnit.SECONDS))
                    if (ending.sessionLingers) {
                        assertBlocked(writing, 600)
                        assertFalse("${ending.name}: the install must wait for Android to drop the session", installing.isDone)
                        sessionGone.set(true)
                    }
                    val outcome = runCatching { awaitCompletion(installing) }
                    assertTrue("${ending.name}: $outcome", outcome.getOrNull() is InstallOutcome.Failure || outcome.isFailure)
                    assertTrue("${ending.name}: the write must complete", awaitCompletion(writing, 2))
                    fixture.assertDurable()
                } finally {
                    reports.close()
                }
            }
        }
    }

    @Test fun privilegedReplacementDefersWritesUntilTheFailedInstallReturns() {
        for (route in listOf(AppInstaller.InstallRoute.SU, AppInstaller.InstallRoute.DAEMON)) {
            Fixture().use { fixture ->
                val installing = fixture.install(route) {
                    fixture.installEntered.countDown()
                    assertTrue(fixture.finishInstall.await(5, TimeUnit.SECONDS))
                    InstallOutcome.Retryable("not installed")
                }
                assertTrue(fixture.installEntered.await(5, TimeUnit.SECONDS))
                val writing = fixture.saveConfig()
                assertBlocked(writing)
                fixture.finishInstall.countDown()
                assertTrue(awaitCompletion(installing) is InstallOutcome.Retryable)
                assertTrue(awaitCompletion(writing))
                fixture.assertDurable()
            }
        }
    }

    @Test fun privilegedSuccessKeepsTheWriteFenceUntilProcessReplacement() {
        Fixture().use { fixture ->
            val installing = fixture.install(AppInstaller.InstallRoute.SU) { InstallOutcome.Succeeded }
            assertEquals(InstallOutcome.Succeeded, awaitCompletion(installing))
            val writing = fixture.saveConfig()
            assertBlocked(writing)
            fixture.lease?.close()
            assertTrue(awaitCompletion(writing))
        }
    }

    @Test fun confirmedSessionWithUndrainedStateRefusesBeforeSubmission() = runBlocking {
        var submitted = false
        val refusal = InstallOutcome.Retryable("state is still being saved")
        val outcome = AppInstaller.installWithStateQuiescence(
            route = AppInstaller.InstallRoute.CONFIRMED,
            prepare = { null },
            onDeferred = { refusal },
        ) { submission ->
            submission.submit { submitted = true } ?: InstallOutcome.Succeeded
        }
        assertEquals(refusal, outcome)
        assertFalse(submitted)
    }

    private fun <T> awaitCompletion(future: Future<T>, timeoutSeconds: Long = 5): T = try {
        future.get(timeoutSeconds, TimeUnit.SECONDS)
    } catch (timeout: TimeoutException) {
        throw AssertionError("operation did not finish within its normal bound", timeout)
    }

    private fun assertBlocked(writing: Future<Boolean>, forMs: Long = 100) {
        try {
            writing.get(forMs, TimeUnit.MILLISECONDS)
            throw AssertionError("state mutation must wait while package submission owns its fence")
        } catch (_: TimeoutException) {
            // Only the held package mutation may delay this write.
        }
    }

    private class Fixture : AutoCloseable {
        private val disk = Executors.newSingleThreadExecutor()
        private val callers = Executors.newFixedThreadPool(2)
        private val admission = StateMutationAdmission()
        private val persistence = RecordingPersistence()
        private val preferences = SqliteStatePreferences(persistence, disk, admission)
        private val config = Config(preferences)
        val installEntered = CountDownLatch(1)
        val finishInstall = CountDownLatch(1)
        @Volatile var lease: StateQuiescence? = null

        fun install(
            route: AppInstaller.InstallRoute,
            install: suspend (AppInstaller.InstallSubmission) -> InstallOutcome,
        ): Future<InstallOutcome> = callers.submit<InstallOutcome> {
            runBlocking {
                AppInstaller.installWithStateQuiescence(
                    route = route,
                    prepare = {
                        AppInstaller.prepareSelfReplace(
                            snapshot = { false }, // Optional revision failure must not prevent installation.
                            quiesce = { quiesceStateWrites(admission) { preferences.flush(5_000) } },
                            warn = {},
                        ).also { lease = it }
                    },
                    onDeferred = { InstallOutcome.Retryable("state is still being saved") },
                    install = install,
                )
            }
        }

        fun saveConfig(): Future<Boolean> = callers.submit<Boolean> {
            config.commit(config.editor().putString("home_dashboard", SAVED_DASHBOARD))
        }

        fun assertDurable() {
            assertEquals(SAVED_DASHBOARD, preferences.getString("home_dashboard", null))
            assertEquals(SAVED_DASHBOARD, persistence.snapshot()["home_dashboard"])
        }

        override fun close() {
            finishInstall.countDown()
            lease?.close()
            callers.shutdownNow()
            callers.awaitTermination(5, TimeUnit.SECONDS)
            disk.shutdownNow()
        }
    }

    private class RecordingPersistence : StateNamespacePersistence {
        private val values = linkedMapOf<String, Any>()
        @Synchronized override fun initialize(): Map<String, Any> = values.toMap()
        @Synchronized override fun persist(mutation: StateMutation): Boolean {
            if (mutation.clear) values.clear()
            mutation.changes.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            return true
        }
        @Synchronized override fun replace(snapshot: Map<String, Any>): Boolean {
            values.clear()
            values.putAll(snapshot)
            return true
        }
        @Synchronized fun snapshot(): Map<String, Any> = values.toMap()
    }

    companion object {
        private const val SAVED_DASHBOARD = "http://homeassistant.local:8123/dashboard-owner"
    }
}
