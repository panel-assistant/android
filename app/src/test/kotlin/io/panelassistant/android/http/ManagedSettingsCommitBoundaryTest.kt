package io.panelassistant.android.http

import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.configOwnerRefreshPlan
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.panelassistant.PanelAssistantManagedSettings
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwnerFixtures
import io.panelassistant.android.panelassistant.PanelAssistantTransportPhase
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.transportDemandRefresh
import io.panelassistant.android.util.BorrowedRendererSettings
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A settings write that queued behind another settings commit is admitted again at the commit itself. */
class ManagedSettingsCommitBoundaryTest : PanelAssistantTransportOwnerFixtures() {
    private val OWN = io.panelassistant.android.gesture.PanelGestures.OVERRIDES_KEY

    @Test fun aWriteWhoseSessionEndedWhileQueuedCommitsNothing() = runBlocking {
        check(sessionEndsWhileQueued = true)
    }

    @Test fun aWriteStillAdmittedAtTheCommitIsApplied() = runBlocking {
        check(sessionEndsWhileQueued = false)
    }

    private suspend fun check(sessionEndsWhileQueued: Boolean) = kotlinx.coroutines.coroutineScope {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Managed settings panel")
            val before = config.voiceWakeWords
            val renderer = renderer()
            val transaction = transaction(fixture, renderer) { _, _ -> LiveSettingRequestOutcome.APPLIED }
            // Another settings commit holds the store while this write queues behind it.
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = Thread { renderer.transaction { holding.countDown(); release.await(5, TimeUnit.SECONDS) } }
            holder.start()
            holding.await(5, TimeUnit.SECONDS)
            val sessionOpen = java.util.concurrent.atomic.AtomicBoolean(true)
            val write = async(Dispatchers.IO) {
                PanelAssistantManagedSettings.apply(
                    mapOf("voice_wake_words" to """["hey_jarvis"]"""),
                    admit = { sessionOpen.get() },
                    validate = { it },
                    commit = { accepted, admit -> transaction.applyAccepted(accepted, admit = admit) is ApplyAcceptedResult.Applied },
                )
            }
            Thread.sleep(200)
            if (sessionEndsWhileQueued) sessionOpen.set(false)
            release.countDown()
            val code = write.await()
            holder.join(5_000)
            if (sessionEndsWhileQueued) {
                assertEquals("expired", code)
                assertEquals(before, config.voiceWakeWords)
            } else {
                assertNull(code)
                assertEquals("""["hey_jarvis"]""", config.voiceWakeWords)
            }
        }
    }

    /** Enabling the Assist entity in Home Assistant writes voice_enabled over the session (maintainer, 2026-10-15). */
    @Test fun panelAssistantTurnsVoiceOnThroughTheLiveSettingLane() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Managed settings panel")
            val applied = mutableListOf<Pair<String, String>>()
            val transaction = transaction(fixture, renderer()) { key, value ->
                applied += key to value
                LiveSettingRequestOutcome.APPLIED
            }
            val caps = io.panelassistant.android.config.Capabilities(
                microphone = io.panelassistant.android.audio.MicrophonePresence.PROVEN,
            )
            val code = PanelAssistantManagedSettings.apply(
                mapOf("voice_enabled" to "true"),
                admit = { true },
                validate = { values ->
                    val raw = io.ktor.http.Parameters.build { values.forEach { (key, value) -> append(key, value) } }
                    (normalizeConfigPostParameters(raw, caps) as? ConfigPostParameters.Ok)
                        ?.values?.let { ok -> ok.names().associateWith { ok[it].orEmpty() } }
                },
                commit = { accepted, admit -> transaction.applyAccepted(accepted, admit = admit) is ApplyAcceptedResult.Applied },
            )
            assertNull(code)
            assertEquals(listOf("voice_enabled" to "true"), applied)
        }
    }

    /** Renaming the panel's device in Home Assistant sends friendly_name over the session; the panel takes it. */
    @Test fun aHomeAssistantRenameBecomesThePanelsChosenName() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            val reconfigured = mutableListOf<Set<String>>()
            val transaction = transaction(fixture, renderer(), onReconfigure = { reconfigured += it }) { _, _ -> LiveSettingRequestOutcome.APPLIED }
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Old name")
            val code = PanelAssistantManagedSettings.apply(
                mapOf("friendly_name" to "Garden room"),
                admit = { true },
                validate = { values ->
                    val raw = io.ktor.http.Parameters.build { values.forEach { (key, value) -> append(key, value) } }
                    (normalizeConfigPostParameters(raw, io.panelassistant.android.config.Capabilities()) as? ConfigPostParameters.Ok)
                        ?.values?.let { ok -> ok.names().associateWith { ok[it].orEmpty() } }
                },
                commit = { accepted, admit -> transaction.applyAccepted(accepted, admit = admit) is ApplyAcceptedResult.Applied },
            )
            assertNull(code)
            assertEquals("Garden room", fixture.config.chosenFriendlyName)
            assertEquals("Garden room", fixture.config.friendlyName)
            // The service's reconfigure is what carries the name on to Android's device name.
            assertEquals(listOf(setOf("friendly_name")), reconfigured)
        }
    }

    /**
     * Reset on a panel that differs, in Panel Assistant's Gestures card, names one gesture, and the panel removes
     * it from its own choices through the Configure page's own validation and the store's commit.
     */
    @Test fun panelAssistantResetsOneOfThePanelsOwnGestures() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Managed settings panel")
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec(OWN)), """{"two_down":"launcher","wave":"wake"}""")
            val commit = realCommit(fixture)
            assertNull(reset(fixture, "two_down", commit = commit))
            assertEquals("""{"wave":"wake"}""", fixture.config.gestureOverrides)
            // The whole map is not Panel Assistant's to write: only a named gesture's removal.
            assertEquals(
                io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE,
                PanelAssistantManagedSettings.apply(mapOf(OWN to "{}"), admit = { true }, validate = ::validate, commit = commit),
            )
            assertEquals("""{"wave":"wake"}""", fixture.config.gestureOverrides)
        }
    }

    /** Two Resets that overlap on one panel both take effect: the later commit never writes back the earlier's gesture. */
    @Test fun overlappingResetsBothRemoveTheirGesture() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Managed settings panel")
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec(OWN)), """{"edge_left":"back","two_down":"launcher","wave":"wake"}""")
            val commit = realCommit(fixture)
            var overlapped = false
            // The second Reset lands after the first has read the panel's choices and before its commit.
            val first = reset(fixture, "two_down") { accepted, admit ->
                if (!overlapped) { overlapped = true; assertNull(reset(fixture, "edge_left", commit = commit)) }
                commit(accepted, admit)
            }
            assertNull(first)
            assertEquals("""{"wave":"wake"}""", fixture.config.gestureOverrides)
        }
    }

    /** A choice made on the panel while a Reset is on its way survives it. */
    @Test fun aResetKeepsAChoiceMadeOnThePanelMeanwhile() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Managed settings panel")
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec(OWN)), """{"two_down":"launcher"}""")
            val commit = realCommit(fixture)
            var edited = false
            val code = reset(fixture, "two_down") { accepted, admit ->
                if (!edited) { edited = true; fixture.config.setRaw(requireNotNull(SettingsRegistry.spec(OWN)), """{"two_down":"launcher","two_up":"settings"}""") }
                commit(accepted, admit)
            }
            assertNull(code)
            assertEquals("""{"two_up":"settings"}""", fixture.config.gestureOverrides)
        }
    }

    /**
     * A Reset that arrives while another commit holds the store's config claim (here a Reset still reconfiguring
     * the panel; a Restore preview holds it through its upload) waits for it for as long as its own request is
     * admitted, and both gestures leave the panel's own choices.
     */
    @Test fun aResetWaitsForAnotherCommitWithinItsDeadline() = runTest {
        holdTheStore(heldMs = 6_500, deadlineMs = 10_000) { second, gestures, _ ->
            assertNull(second)
            assertEquals("""{"wave":"wake"}""", gestures)
        }
    }

    /**
     * The waiting Reset wakes as the store is let go, not at its next poll, so it can use the last of its
     * request's time (a release just before the deadline still clears the gesture).
     */
    @Test fun aWaitingResetWakesWhenTheStoreIsLetGo() = runTest {
        holdTheStore(heldMs = 300, deadlineMs = 10_000) { second, gestures, tookMs ->
            assertNull(second)
            assertEquals("""{"wave":"wake"}""", gestures)
            assertTrue("took $tookMs ms after a 300 ms hold", tookMs < 800)
        }
    }

    /**
     * A Reset whose deadline passes while another writer clears the same gesture answers expired, not applied:
     * Panel Assistant still hears its answer, and must not report a success its request was too late for.
     */
    @Test fun aResetTooLateForAGestureAnotherClearedAnswersExpired() = runTest {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Managed settings panel")
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec(OWN)), """{"edge_left":"back","wave":"wake"}""")
            // Another writer holds the config claim, clears edge_left itself, and lets go after this Reset's deadline.
            val claim = requireNotNull(io.panelassistant.android.util.InstallProgress.startConfigMutation())
            val other = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    delay(800)
                    fixture.config.setRaw(requireNotNull(SettingsRegistry.spec(OWN)), """{"wave":"wake"}""")
                } finally {
                    io.panelassistant.android.util.InstallProgress.finishConfigMutation(claim)
                }
            }
            val code = resetWhileHeld(fixture, deadlineMs = 500)
            other.join()
            assertEquals(io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_EXPIRED, code)
        }
    }

    /** A Reset whose request deadline passes while the store is still held answers expired and changes nothing. */
    @Test fun aResetGivesUpAtItsDeadline() = runTest {
        holdTheStore(heldMs = 1_500, deadlineMs = 500) { second, gestures, _ ->
            assertEquals(io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_EXPIRED, second)
            assertEquals("""{"edge_left":"back","wave":"wake"}""", gestures)
        }
    }

    /** The first Reset (two_down) holds the store in its reconfiguration for [heldMs]; a second (edge_left) runs meanwhile. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.holdTheStore(heldMs: Long, deadlineMs: Long, check: (String?, String, Long) -> Unit) {
        PaneldServerHttpFixture().use { fixture ->
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Managed settings panel")
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec(OWN)), """{"edge_left":"back","two_down":"launcher","wave":"wake"}""")
            val reconfiguring = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holding = transaction(fixture, renderer(), onReconfigure = {
                reconfiguring.countDown()
                kotlin.check(release.await(30, TimeUnit.SECONDS))
            }) { _, _ -> LiveSettingRequestOutcome.APPLIED }
            val first = async(Dispatchers.Default) {
                reset(fixture, "two_down") { accepted, admit -> holding.applyAccepted(accepted, admit = admit) is ApplyAcceptedResult.Applied }
            }
            kotlin.check(reconfiguring.await(10, TimeUnit.SECONDS))
            val releaser = launch {
                delay(heldMs)
                release.countDown()
                // Finish the real store release before the scheduler can advance to the next fallback.
                runBlocking { assertNull(first.await()) }
            }
            val received = testScheduler.currentTime
            try {
                val second = resetWhileHeld(fixture, deadlineMs)
                val tookMs = testScheduler.currentTime - received
                releaser.join()
                check(second, fixture.config.gestureOverrides, tookMs)
            } finally {
                release.countDown()
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.resetWhileHeld(fixture: PaneldServerHttpFixture, deadlineMs: Long): String? {
        val received = testScheduler.currentTime
        val commit = realCommit(fixture)
        return reset(fixture, "edge_left", admit = { testScheduler.currentTime - received <= deadlineMs }) { accepted, admit ->
            // The IO commit immediately refuses a busy store. Only the retry wait should advance virtual time.
            runBlocking { commit(accepted, admit) }
        }
    }

    private suspend fun reset(
        fixture: PaneldServerHttpFixture,
        trigger: String,
        admit: () -> Boolean = { true },
        commit: suspend (Map<String, String>, () -> Boolean) -> Boolean,
    ): String? = PanelAssistantManagedSettings.apply(
        mapOf(PanelAssistantManagedSettings.CLEAR_GESTURE_OVERRIDE to trigger),
        admit = admit,
        validate = ::validate,
        commit = commit,
        ownGestures = { fixture.config.gestureOverrides },
    )

    @Test fun selectingBuiltinAddsPreviewToAConnectedPanel() = checkPreviewSwitch("com.example.dashboard", "builtin", true)

    @Test fun selectingExternalClearsPreviewFromAConnectedPanel() = checkPreviewSwitch("builtin", "com.example.dashboard", false)

    @Test fun retryDuringCoalescedBuiltinSelectionKeepsTheExternalOffer() =
        checkPreviewSwitch("com.example.dashboard", "builtin", true, coalescedRetry = true)

    @Test fun retryDuringCoalescedExternalSelectionKeepsTheBuiltinOffer() =
        checkPreviewSwitch("builtin", "com.example.dashboard", false, coalescedRetry = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun checkPreviewSwitch(initial: String, selected: String, expectedView: Boolean, coalescedRetry: Boolean = false) = runTest {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.values["ha_url"] = OWNER.url
            fixture.values["ha_refresh_token"] = OWNER.refreshToken
            fixture.config.setDashboardPackage(initial)
            val system = SystemController(
                FakeSystemEnv(), FakeRootShell(available = false, runResult = false), FakeDaemon(available = false), sdkInt = 28,
            )
            fixture.useRootlessDashboard {
                system.resolveDashboard(fixture.config.dashboardPackage) == SystemController.BUILTIN_DASHBOARD
            }
            val peer = Ha.accepting(capabilities = listOf("management", "ui_bundle"))
            val sockets = List(if (coalescedRetry) 4 else 3) { FakeConnection(peer) }
            val harness = harness(
                *sockets.toTypedArray(), management = FakeManagement(), screenAccess = fixture.server::screenAccess,
            )
            val demand = fixture.config.transportDemandRefresh({ IDENTITY }) { publish ->
                publish()
                true
            }
            val preparation = renderer { RendererPreparationState(fixture.config.dashboardPackage, OWNER.url) }
            var deferRefresh = false
            val commit = transaction(fixture, preparation, system = system, onReconfigure = { keys ->
                if (!deferRefresh && configOwnerRefreshPlan(keys).panelAssistantTransport) demand.refresh(harness.owner::replaceDemand)
            }) { _, _ -> LiveSettingRequestOutcome.APPLIED }

            fun advertisedView(): Boolean {
                runCurrent()
                assertEquals(PanelAssistantTransportPhase.CONNECTED, harness.owner.status.phase)
                val active = sockets.single { !it.closed && it.sent.isNotEmpty() }
                val hello = active.sent.map(::JSONObject).single { it.opt("type") == "panel_assistant/hello" }
                val access = hello.getJSONObject("screen_access")
                assertTrue(access.getBoolean("control"))
                return access.getBoolean("view")
            }
            suspend fun select(pkg: String) {
                val result = commit.applyAccepted(mapOf("dashboard_package" to pkg), admit = { true })
                assertTrue(result is ApplyAcceptedResult.Applied)
                assertEquals(pkg, fixture.config.dashboardPackage)
            }
            try {
                demand.refresh(harness.owner::replaceDemand)
                assertEquals(!expectedView, advertisedView())
                if (coalescedRetry) {
                    // Service reconfigure callbacks can coalesce. Retry the old demand while the
                    // other renderer is committed, then commit back before the refresh reads it.
                    deferRefresh = true
                    select(selected)
                    sockets.first().inbound.close()
                    runCurrent()
                    advanceTimeBy(1_000)
                    runCurrent()
                    assertEquals(2, harness.connector.connects.size)
                    select(initial)
                    deferRefresh = false
                    demand.refresh(harness.owner::replaceDemand)
                    assertEquals("equal final demand must retain a correct hello", !expectedView, advertisedView())
                    assertEquals(2, harness.connector.connects.size)
                }
                select(selected)
                assertEquals(expectedView, advertisedView())
                // Auto is also built-in. Choosing another external app leaves the same offer too.
                select(if (expectedView) "" else "com.example.other")
                assertEquals(expectedView, advertisedView())
                assertEquals(if (coalescedRetry) 3 else 2, harness.connector.connects.size)
                select(initial)
                assertEquals(!expectedView, advertisedView())
            } finally {
                harness.owner.close()
                runCurrent()
            }
        }
    }

    private fun realCommit(fixture: PaneldServerHttpFixture): suspend (Map<String, String>, () -> Boolean) -> Boolean {
        val transaction = transaction(fixture, renderer()) { _, _ -> LiveSettingRequestOutcome.APPLIED }
        return { accepted, admit -> transaction.applyAccepted(accepted, admit = admit) is ApplyAcceptedResult.Applied }
    }

    private fun validate(values: Map<String, String>): Map<String, String>? {
        val raw = io.ktor.http.Parameters.build { values.forEach { (key, value) -> append(key, value) } }
        return (normalizeConfigPostParameters(raw, io.panelassistant.android.config.Capabilities()) as? ConfigPostParameters.Ok)
            ?.values?.let { ok -> ok.names().associateWith { ok[it].orEmpty() } }
    }

    private fun renderer(
        state: () -> RendererPreparationState = { RendererPreparationState("builtin", "") },
    ) = RendererPreparationCoordinator(
        builtinPackage = "builtin",
        state = state,
        borrow = { BorrowedRendererSettings("http://ha.test", "", "", 0, "", null) },
        persist = { true },
    )

    private fun transaction(
        fixture: PaneldServerHttpFixture,
        renderer: RendererPreparationCoordinator,
        system: SystemController? = null,
        onReconfigure: (Set<String>) -> Unit = {},
        applySetting: (String, String) -> LiveSettingRequestOutcome,
    ) = AcceptedConfigTransaction(
        config = fixture.config,
        revisions = RevisionStore(fixture.directory),
        rendererPreparation = renderer,
        system = system ?: SystemController(object : SystemEnv {
            override val ownPackage = "io.panelassistant.android"
            override fun isInstalled(pkg: String) = false
            override fun launchComponent(pkg: String): String? = null
            override fun homeActivities(): List<ActivityRef> = emptyList()
            override fun defaultHome(): ActivityRef? = null
            override fun directStart(component: String) = false
        }),
        values = ConfigValueProjection(
            config = fixture.config,
            configLiveValues = { emptyMap() },
            renderedLiveValues = { emptyMap() },
            pendingLiveSettings = { emptyMap() },
            stalledLiveSettings = { emptySet() },
            proximityJson = { "{}" },
            powerSafetyJson = { "{}" },
            haAreaCatalogJson = { "{}" },
        ),
        applySetting = applySetting,
        onEntityTargetChanged = {},
        setEntityLearningEnabled = { true },
        effectiveDashboardIsBuiltin = { false },
        requestTameReconcileAfterCommit = { true },
        snapInvalidate = {},
        onReconfigure = onReconfigure,
    )
}
