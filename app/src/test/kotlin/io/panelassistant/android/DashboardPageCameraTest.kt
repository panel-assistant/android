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
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.hardware.LedController
import io.panelassistant.android.hardware.NoOpLedController
import java.lang.reflect.Proxy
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
class DashboardPageCameraTest {
    private val cameras = CameraManager {}
    private val listening = Listening()
    private var cameraOn = true
    private var overlayHeld = true
    private var cameraOwnLight = false
    private var windowAdds = 0
    private var dark = false
    private val led = object : LedController by NoOpLedController() {
        override fun setRgb(r: Int, g: Int, b: Int) = false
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

    private fun pass(ms: Long) = SystemClock.advanceSensorTest(ms)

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
                context, LedEffectController(led), restoreLed = {}, screenOff = { dark },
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
        val AUDIO: String = PermissionRequest.RESOURCE_AUDIO_CAPTURE
        val VIDEO: String = PermissionRequest.RESOURCE_VIDEO_CAPTURE
    }
}
