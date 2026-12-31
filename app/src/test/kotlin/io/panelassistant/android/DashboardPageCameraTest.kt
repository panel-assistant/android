package io.panelassistant.android

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.hardware.camera2.CameraManager
import android.net.DashboardPageOrigin
import android.net.Uri
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import io.panelassistant.android.DashboardRendererRig.Companion.SIGNED_IN
import io.panelassistant.android.audio.MicState
import io.panelassistant.android.audio.MicrophoneAdmission
import io.panelassistant.android.audio.PageCaptureYield
import io.panelassistant.android.camera.CameraForegroundGate
import io.panelassistant.android.camera.CameraIndication
import io.panelassistant.android.camera.CameraIndicator
import io.panelassistant.android.camera.CameraRefusal
import io.panelassistant.android.camera.CameraResolution
import io.panelassistant.android.camera.CameraSessionOwner
import io.panelassistant.android.camera.PageCameraAdmission
import io.panelassistant.android.camera.StreamAdmission
import io.panelassistant.android.camera.StreamRequest
import io.panelassistant.android.control.AutoSleepController
import io.panelassistant.android.control.AutoSleepLearnedLease
import io.panelassistant.android.control.AutoSleepLearning
import io.panelassistant.android.control.AutoSleepLocalEvidence
import io.panelassistant.android.control.AutoSleepManagerHandle
import io.panelassistant.android.control.AutoSleepRoomLightsHandle
import io.panelassistant.android.control.AutoSleepRuntimeConfig
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.control.PanelTouchObserver
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.hardware.LedController
import io.panelassistant.android.hardware.NoOpLedController
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Invariant: while a dashboard page has the camera, or may still have it, the camera light is on and the panel's
 * own camera session opens nothing; and a page has it only while the owner's Camera setting is on.
 *
 * The activity's own WebChromeClient answers the page, over the panel's own camera owner and camera light. The
 * tests play Android: they say when the page's camera opens and closes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardPageCameraTest {
    private val cameras = CameraManager {}
    private val listening = Listening()
    private var cameraOn = true
    private var overlayHeld = true
    private var cameraOwnLight = false
    private var windowAdds = 0
    private var dark = false
    /** The panel's screen and Auto-sleep, for the tests that let it run; the others hold the screen as [dark] says. */
    private var sleeping: Sleeping? = null
    private var statusLight = false
    private val ledRestored = CountDownLatch(1)
    private val led = object : LedController by NoOpLedController() {
        override fun setRgb(r: Int, g: Int, b: Int) = statusLight
        override fun off() = true
    }
    private lateinit var owner: CameraSessionOwner
    private val rig = DashboardRendererRig(SIGNED_IN + ("ha_url" to HOME_ASSISTANT))
    private val page = RecordingWebView("$HOME_ASSISTANT/lovelace/0")
    private val client: WebChromeClient by lazy {
        DashboardActivity::class.java.getDeclaredMethod("dashboardChromeClient", java.lang.Long.TYPE)
            .apply { isAccessible = true }.invoke(rig.activity, rig.generation) as WebChromeClient
    }

    @Before fun wire() {
        SystemClock.beginSensorTest()
        MicrophoneAdmission.reset()
        MicrophoneAdmission.yieldToPagesWith(listening)
        MicrophoneAdmission.allowWebViewCaptureWhen { true }
        owner = cameraOwner()
        PageCameraAdmission.source = owner
        rig.givePageCapture()
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
    }

    @After fun release() {
        sleeping?.close()
        PageCameraAdmission.source = null
        MicrophoneAdmission.reset()
        rig.close()
        SystemClock.endSensorTest()
    }

    @Test fun aPageIsGrantedTheCameraOnlyOnceTheLightIsOnAndTheStreamIsRefusedMeanwhile() {
        val call = asks(VIDEO)
        assertEquals("not before the room is told", emptyList<String>(), call.answers)

        pass(SECOND)

        assertEquals(listOf("grant [$VIDEO]"), call.answers)
        assertEquals(CameraIndication.OVERLAY, light)
        assertEquals("the camera alone leaves the wake word listening", 0, listening.yields)
        assertEquals(StreamAdmission.Refused(CameraRefusal.DASHBOARD), owner.acquireStream(StreamRequest()))
        assertEquals("camera in use by this panel's dashboard; stream not listening", owner.presentation().summary)
    }

    @Test fun whenThePageStopsTheCameraTheLightGoesOutAndTheStreamIsAdmitted() {
        inACall()
        pass(60 * SECOND)
        assertEquals("a long call keeps the light", CameraIndication.OVERLAY, light)
        assertRefusedToTheStream()

        cameras.setInUse(false)
        pass(10 * SECOND)

        assertGivenBack()
        assertEquals("nothing goes on watching the camera", 0, cameras.watchers.size)
    }

    @Test fun aPageThatStoppedItsPictureAndStartsACallKeepsTheLightWhileItOpensTheCameraAgain() {
        inACall()
        val recorder = DashboardPagePermissionCallerTest.OpenWakeRecorder()
        MicrophoneAdmission.observe(recorder)
        val call = asks(AUDIO, VIDEO)
        pass(250) // the first picture is still seen after the call is asked for
        cameras.setInUse(false)
        pass(1_400)
        assertEquals("fixture: waiting for the microphone", emptyList<String>(), call.answers)

        recorder.open.value = MicState.Closed
        pass(200) // the first picture's quiet spell would run out a moment later
        assertEquals(listOf("grant [$AUDIO, $VIDEO]"), call.answers)
        pass(5 * SECOND)
        assertEquals("the page may still be opening the camera", CameraIndication.OVERLAY, light)
        assertRefusedToTheStream()

        cameras.setInUse(true)
        pass(5 * SECOND)
        assertEquals(CameraIndication.OVERLAY, light)
        cameras.setInUse(false)
        pass(10 * SECOND)
        assertGivenBack()
    }

    @Test fun aPageThatNeverOpensTheCameraItWasGrantedGivesItBack() {
        asks(VIDEO)
        pass(30 * SECOND)
        assertGivenBack()
    }

    @Test fun aCallWithSoundAndPictureIsGrantedWholeAndPausesTheWakeWordOnce() {
        val call = asks(AUDIO, VIDEO)
        pass(SECOND)
        assertEquals(listOf("grant [$AUDIO, $VIDEO]"), call.answers)
        assertEquals(1, listening.yields)
        assertEquals(CameraIndication.OVERLAY, light)
    }

    @Test fun aPageThatAsksForSoundAndThenPictureHasBoth() {
        val sound = asks(AUDIO)
        val picture = asks(VIDEO)
        pass(SECOND)
        assertEquals(listOf("grant [$AUDIO]"), sound.answers)
        assertEquals(listOf("grant [$VIDEO]"), picture.answers)
        assertEquals("the call's sound goes on", 0, listening.resumes)
    }

    @Test fun aRefusedPictureLeavesTheCallsSoundAlone() {
        asks(AUDIO)
        cameraOn = false
        assertEquals(listOf("deny"), asks(VIDEO).answers)
        assertEquals(0, listening.resumes)
    }

    @Test fun withTheCameraOffACallIsRefusedAtOnceAndSoundAloneIsStillGranted() {
        cameraOn = false
        assertEquals(listOf("deny"), asks(AUDIO, VIDEO).answers)
        assertEquals("the wake word was not paused for it", 0, listening.yields)
        assertEquals(listOf("grant [$AUDIO]"), asks(AUDIO).answers)

        cameraOn = true
        val again = asks(AUDIO, VIDEO)
        pass(SECOND)
        assertEquals("the control: the same call with the camera on", listOf("grant [$AUDIO, $VIDEO]"), again.answers)
    }

    @Test fun aCameraTheRoomCannotBeToldAboutIsNotGranted() {
        overlayHeld = false
        val call = asks(AUDIO, VIDEO)
        pass(5 * SECOND)
        assertEquals(listOf("deny"), call.answers)
        assertEquals(0, listening.yields)
        assertGivenBack()
    }

    @Test fun aCallRefusedTheMicrophoneGivesTheCameraBack() {
        listening.busy = true
        val call = asks(AUDIO, VIDEO)
        pass(5 * SECOND)
        assertEquals(listOf("deny"), call.answers)
        assertGivenBack()
    }

    @Test fun mutingWhileACallWaitsForTheLightRefusesItWhenTheMuteCannotReachThePage() {
        rig.set("pageMediaInstalled", false)
        val call = asks(AUDIO, VIDEO)
        assertEquals("fixture: waiting for the light", emptyList<String>(), call.answers)
        rig.store.values["microphone_mute"] = true
        rig.call("applyMicrophoneMuteToPage")
        pass(5 * SECOND)
        assertEquals(listOf("deny"), call.answers)
        assertEquals("the wake word was not paused for it", 0, listening.yields)
        assertGivenBack()
    }

    @Test fun aRequestThePageWithdrawsIsNeverAnsweredAndGivesTheCameraBack() {
        val call = asks(VIDEO)
        client.onPermissionRequestCanceled(call)
        pass(5 * SECOND)
        assertEquals(emptyList<String>(), call.answers)
        assertGivenBack()
    }

    @Test fun turningTheCameraOffEndsTheCallAndTheLightStaysUntilTheCameraCloses() {
        inACall()
        cameraOn = false
        owner.onEnabledChanged()
        pass(10 * SECOND)
        assertEquals("the page is reloaded once: ${page.calls}", 1, page.calls.count(::isLoad))
        assertEquals("the page still has the camera", CameraIndication.OVERLAY, light)

        cameras.setInUse(false)
        pass(10 * SECOND)
        cameraOn = true
        owner.onEnabledChanged()
        assertGivenBack()
    }

    @Test fun aLightTheRoomCanNoLongerSeeEndsTheCall() {
        inACall()
        dark = true // and this panel's status light does not work
        pass(5 * SECOND)
        assertEquals("the page is reloaded: ${page.calls}", 1, page.calls.count(::isLoad))
    }

    @Test fun aPageThatGoesAwayKeepsTheLightUntilItsCameraCloses() {
        inACall()
        rig.call("teardownWeb")
        pass(10 * SECOND)
        assertEquals(CameraIndication.OVERLAY, light)
        assertRefusedToTheStream()

        cameras.setInUse(false)
        pass(10 * SECOND)
        assertGivenBack()
    }

    @Test fun aServiceThatStopsEndsTheCallAndKeepsTheLightUntilTheCameraCloses() {
        inACall()
        PageCameraAdmission.source = null
        assertTrue("the service's own teardown waits for no page", owner.stop().isDone)
        pass(10 * SECOND)
        assertEquals("the page is reloaded: ${page.calls}", 1, page.calls.count(::isLoad))
        assertEquals(CameraIndication.OVERLAY, light)

        cameras.setInUse(false)
        pass(10 * SECOND)
        assertEquals(CameraIndication.NONE, light)
    }

    @Test fun aPageThatGoesAwayKeepsOwnLightUntilItsCameraCloses() {
        useOwnLightWithoutOverlay()
        inACall()
        rig.call("teardownWeb")
        pass(10 * SECOND)
        assertEquals(CameraIndication.LED, light)
        assertEquals("no overlay window added", 0, windowAdds)
        assertRefusedToTheStream()

        cameras.setInUse(false)
        pass(10 * SECOND)
        assertGivenBack()
        assertEquals(0, windowAdds)
    }

    @Test fun aServiceThatStopsEndsTheCallAndKeepsOwnLightUntilTheCameraCloses() {
        useOwnLightWithoutOverlay()
        inACall()
        PageCameraAdmission.source = null
        assertTrue("the service's own teardown waits for no page", owner.stop().isDone)
        pass(10 * SECOND)
        assertEquals("the page is reloaded: ${page.calls}", 1, page.calls.count(::isLoad))
        assertEquals(CameraIndication.LED, light)
        assertEquals("no overlay window added", 0, windowAdds)

        cameras.setInUse(false)
        pass(10 * SECOND)
        assertEquals(CameraIndication.NONE, light)
        assertEquals(0, windowAdds)
    }

    @Test fun turningTheCameraOffEndsTheCallAndOwnLightStaysUntilTheCameraCloses() {
        useOwnLightWithoutOverlay()
        inACall()
        cameraOn = false
        owner.onEnabledChanged()
        pass(10 * SECOND)
        assertEquals("the page is reloaded once: ${page.calls}", 1, page.calls.count(::isLoad))
        assertEquals("the page still has the camera", CameraIndication.LED, light)
        assertEquals(0, windowAdds)

        cameras.setInUse(false)
        pass(10 * SECOND)
        cameraOn = true
        owner.onEnabledChanged()
        assertGivenBack()
        assertEquals(0, windowAdds)
    }

    private fun useOwnLightWithoutOverlay() {
        cameraOwnLight = true
        overlayHeld = false
        owner = cameraOwner()
        PageCameraAdmission.source = owner
    }

    /** Auto-sleep by the touch delay, 30 s, on a panel with no status light: a person on a call looks, and need not touch. */
    @Test fun aCallNobodyTouchesKeepsTheScreenOnAndGoesOn() {
        val panel = Sleeping(autoSleep = true)
        inACall()
        panel.wait(seconds = 20)
        assertEquals("fixture: inside the touch delay", CALL_GOES_ON, panel.seen())

        panel.wait(seconds = 160)
        assertEquals("past the camera card limit", CALL_GOES_ON, panel.seen())
        cameras.setInUse(false)
        panel.wait(seconds = 40)
        assertEquals("after hang-up", "screen off, page reloaded 0 times", panel.seen())
    }

    @Test fun aPanelWithAStatusLightSleepsOnlyAfterTheCallPageGoesAway() {
        statusLight = true
        val panel = Sleeping(autoSleep = true)
        inACall()
        panel.wait(seconds = 180)
        assertEquals("the caller can still see the picture", CALL_GOES_ON, panel.seen())

        rig.call("teardownWeb")
        panel.wait(seconds = 40)
        assertTrue("the page is gone", panel.screen.isIntendedOff())
        assertEquals("the camera is still closing", CameraIndication.LED, light)
        cameras.setInUse(false)
        panel.wait(seconds = 5)
        assertTrue("the panel got its light back", ledRestored.await(5, TimeUnit.SECONDS))
        assertEquals(CameraIndication.NONE, light)
    }

    /** A touch now and then keeps the call visible too. Auto-sleep still works afterwards. */
    @Test fun aCallSomebodyTouchesKeepsTheScreenOnAndTheScreenSleepsAfterIt() {
        val panel = Sleeping(autoSleep = true)
        inACall()
        repeat(3) {
            panel.wait(seconds = 20)
            panel.touch()
        }
        assertEquals("a minute into the call", CALL_GOES_ON, panel.seen())

        cameras.setInUse(false)
        panel.wait(seconds = 60)
        assertEquals("nobody there after the call", "screen off, page reloaded 0 times", panel.seen())
    }

    /** The same call with Auto-sleep off. */
    @Test fun aCallNobodyTouchesGoesOnWithAutoSleepOff() {
        val panel = Sleeping(autoSleep = false)
        inACall()
        panel.wait(seconds = 60)
        assertEquals("a minute into the call", CALL_GOES_ON, panel.seen())
    }

    @Test fun idleReturnWaitsUntilAfterTheCall() {
        rig.homeResolved("dashboard-home")
        rig.config.edit { putInt("dashboard_idle_return_min", 2) }
        rig.homeChoice.startIdleReturn()
        inACall()
        val before = rig.navigations
        pass(190 * SECOND)
        assertEquals("still on the call page", 0L, rig.navigations - before)

        cameras.setInUse(false)
        pass(90 * SECOND)
        assertEquals("inside the delay after the call", 0L, rig.navigations - before)
        pass(110 * SECOND)
        assertEquals("back home after the delay", 1L, rig.navigations - before)
    }

    /** A page with the camera open, on a call it was granted. */
    private fun inACall() {
        val call = asks(VIDEO)
        pass(SECOND)
        assertEquals("fixture: granted", listOf("grant [$VIDEO]"), call.answers)
        cameras.setInUse(true)
        pass(SECOND)
        page.calls.clear()
    }

    private fun asks(vararg resources: String) = Request(*resources).also(client::onPermissionRequest)

    private fun pass(ms: Long) {
        SystemClock.advanceSensorTest(ms)
        sleeping?.keepUp(ms)
    }

    private fun isLoad(call: String) = call == "reload" || call.startsWith("loadUrl ")

    private val light get() = owner.presentation().indication

    private fun assertRefusedToTheStream() =
        assertEquals(StreamAdmission.Refused(CameraRefusal.DASHBOARD), owner.acquireStream(StreamRequest()))

    /** The light is out, and the next stream reaches the camera instead of being turned away for a page. */
    private fun assertGivenBack() {
        val now = owner.presentation()
        assertEquals("the light is out", CameraIndication.NONE, now.indication)
        assertEquals("nothing still says the dashboard has it", "ok", now.outcome)
        // No camera answers here, so a caller that is let in waits; an interrupted one gives up instead.
        Thread.currentThread().interrupt()
        val admission = owner.acquireStream(StreamRequest())
        Thread.interrupted()
        assertNotEquals(StreamAdmission.Refused(CameraRefusal.DASHBOARD), admission)
    }

    private fun cameraOwner(): CameraSessionOwner {
        val windows = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WindowManager::class.java)) { _, method, _ ->
            if (method.name == "addView") windowAdds++
            null
        }
        val context = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = when (name) {
                Context.WINDOW_SERVICE -> windows
                Context.CAMERA_SERVICE -> cameras
                else -> null
            }
            override fun getPackageName() = "panel"
            @Suppress("DEPRECATION")
            override fun getResources(): Resources = object : Resources(null, null, null) {
                override fun getDisplayMetrics() = DisplayMetrics()
            }
        }
        return CameraSessionOwner(
            context = context, hasCamera = { true }, enabled = { cameraOn }, permissionGranted = { true },
            defaultResolution = { CameraResolution.P480 }, defaultFps = { 15 }, defaultKbps = { 1_000 },
            indicator = CameraIndicator(
                context, LedEffectController(led), restoreLed = ledRestored::countDown,
                screenOff = { sleeping?.screen?.isIntendedOff() ?: dark },
                cameraOwnLight = cameraOwnLight, overlayHeld = { overlayHeld },
            ),
            foreground = object : CameraForegroundGate {
                override fun promote(owner: Long, timeoutMs: Long) = false
                override fun demote(owner: Long) = Unit
                override fun demoteAll() = Unit
            },
            localAddress = { null },
        )
    }

    /**
     * The service's screen, Auto-sleep and display owner, joined as the service and the dashboard join them, on the
     * test's clock. The screen goes off by Android's own timeout, as on the camera panel that has no status light.
     */
    private inner class Sleeping(autoSleep: Boolean) {
        private val clock = TestCoroutineScheduler()
        private val dispatcher = StandardTestDispatcher(clock)
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        private var onTouch: (() -> Unit)? = null
        val screen = ScreenController(
            FakeBacklight(), FakeScreenPower().apply { canWrite = true }, FakeRootShell(), FakeDaemon(available = false),
            FakeWakeTap(), ScreenOff.SCREEN_TIMEOUT,
        )
        private val controller = AutoSleepController(
            scope = scope,
            screen = screen,
            configuration = { AutoSleepRuntimeConfig(autoSleep, "https://ha", source = "touch", touchDelaySeconds = 30) },
            learning = NothingLearned,
            subscribeToTouches = { heard ->
                onTouch = heard
                object : PanelTouchObserver.Subscription { override fun close() { onTouch = null } }
            },
            elapsedRealtime = SystemClock::elapsedRealtime,
            epochMillis = { 0L },
            workerDispatcher = dispatcher,
            sourceManagerFactory = { AutoSleepManagerHandle(configure = {}, close = {}) },
            roomLightsFactory = { AutoSleepRoomLightsHandle.NONE },
        )
        private val display = ServiceDisplay(
            service = ContextWrapper(null), scope = scope,
            teardownBoundary = ServiceTeardownBoundary(), config = { error("unused") },
            profile = { error("unused") }, runtime = { error("unused") }, runtimeInstalled = { false },
            liveSettingAuthority = { error("unused") }, haLinks = { error("unused") },
            sensors = { error("unused") }, sensorsReady = { false }, controls = { error("unused") },
        )

        init {
            for ((name, owner) in listOf("screen" to screen, "autoSleep" to controller))
                ServiceDisplay::class.java.getDeclaredField(name).apply { isAccessible = true }.set(display, owner)
            screen.onWakeCompleted = controller::noteScreenWoken
            PanelNotificationRuntime.watched = display::noteWatched
            BuiltinDashboard.setScreenListener { awake -> rig.pacer.onScreenChanged(awake) }
            sleeping = this
            assertTrue(controller.start())
            clock.runCurrent()
        }

        fun touch() {
            checkNotNull(onTouch) { "Auto-sleep hears no touches" }()
            clock.runCurrent()
        }

        fun wait(seconds: Int) = repeat(seconds) { pass(SECOND) }

        fun keepUp(ms: Long) {
            clock.advanceTimeBy(ms)
            clock.runCurrent()
        }

        fun seen() = "screen ${if (screen.isIntendedOff()) "off" else "on"}, page reloaded ${page.calls.count(::isLoad)} times"

        fun close() {
            PanelNotificationRuntime.watched = {}
            BuiltinDashboard.setScreenListener(null)
            scope.cancel()
            clock.runCurrent()
            BuiltinDashboard.onScreenAwake(true)
            BuiltinDashboard.releaseKeepScreenOn(false)
        }
    }

    private object NothingLearned : AutoSleepLearning {
        override fun learnedLease(partition: String, baseLeaseMs: Long) = AutoSleepLearnedLease(baseLeaseMs, 0, 0, baseLeaseMs)
        override fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long) = Unit
        override fun recordCorrection(partition: String, floorMs: Long) = Unit
        override fun flush() = Unit
    }

    /** The panel's wake word: how often it stepped aside and listened again, and whether it is busy with a person. */
    private class Listening : PageCaptureYield {
        var busy = false
        var yields = 0
        var resumes = 0
        override fun yieldToPage(): Boolean { if (!busy) yields++; return !busy }
        override fun resumeAfterPage() { resumes++ }
    }

    private class Request(private vararg val asked: String) : PermissionRequest() {
        val answers = mutableListOf<String>()
        override fun getOrigin(): Uri = DashboardPageOrigin("$HOME_ASSISTANT/")
        override fun getResources(): Array<String> = arrayOf(*asked)
        override fun grant(resources: Array<String>) { answers += "grant ${resources.toList()}" }
        override fun deny() { answers += "deny" }
    }

    private companion object {
        const val HOME_ASSISTANT = "https://ha.example"
        const val SECOND = 1_000L
        const val CALL_GOES_ON = "screen on, page reloaded 0 times"
        val AUDIO: String = PermissionRequest.RESOURCE_AUDIO_CAPTURE
        val VIDEO: String = PermissionRequest.RESOURCE_VIDEO_CAPTURE
    }
}
