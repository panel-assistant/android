package io.panelassistant.android

import android.media.ScriptedAudioManager
import android.net.DashboardPageOrigin
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import io.panelassistant.android.DashboardRendererRig.Companion.SIGNED_IN
import io.panelassistant.android.audio.MicHolder
import io.panelassistant.android.audio.MicLease
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicState
import io.panelassistant.android.audio.MicrophoneAdmission
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PageMicrophoneYield
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A dashboard page's permission request, answered by the activity's own WebChromeClient.
 *
 * The WebView cannot grant part of a request: `PermissionRequest.grant` with fewer resources than were
 * asked for denies the whole request. So a page that asks for the camera and the microphone together is
 * refused at once, and the wake word is never paused for it; a Home Assistant page that asks for the
 * microphone alone goes to the page microphone, which pauses the wake word and grants what was asked.
 *
 * Every refusal is followed by a control on the same panel that changes only the one input the refusal
 * turns on and is granted, so a refusal here cannot come from a broken fixture.
 */
class DashboardPagePermissionCallerTest {
    private val listening = RecordingListening()
    private var captureAllowed = true
    private val rig = DashboardRendererRig(SIGNED_IN + ("ha_url" to HOME_ASSISTANT))
    private val client: WebChromeClient by lazy {
        DashboardActivity::class.java.getDeclaredMethod("dashboardChromeClient", java.lang.Long.TYPE)
            .apply { isAccessible = true }
            .invoke(rig.activity, rig.get("rendererGeneration")) as WebChromeClient
    }

    @Before fun wire() {
        MicrophoneAdmission.reset()
        MicrophoneAdmission.yieldToPagesWith(listening)
        MicrophoneAdmission.allowWebViewCaptureWhen { captureAllowed }
        // The activity makes its page microphone from getSystemService(AudioManager), which an allocated
        // activity answers with null on the plain JVM; this is the same class over an audio manager that
        // reports no active recordings, so the microphone is seen free as soon as the wake word lets go.
        // Wired to the activity's own admission check, as its factory wires it.
        val admitted = DashboardActivity::class.java.getDeclaredMethod("pageMicrophoneAdmitted").apply { isAccessible = true }
        rig.set(
            "pageMicrophoneOwner",
            DashboardPageMicrophone(rig.get("main") as Handler, ScriptedAudioManager()) { admitted.invoke(rig.activity) as Boolean },
        )
        assertEquals("fixture: the panel's Home Assistant address", HOME_ASSISTANT, rig.config.haEffectiveUrl)
    }

    @After fun release() {
        MicrophoneAdmission.reset()
        rig.close()
    }

    @Test fun aHomeAssistantPageAskingForTheMicrophoneIsGrantedOnceTheWakeWordStepsAside() {
        val page = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)

        client.onPermissionRequest(page)

        assertEquals("the wake word was asked to step aside", 1, listening.yields)
        assertEquals("granted exactly what the page asked for", listOf("grant [$AUDIO]"), page.answers)
    }

    @Test fun aRequestForTheCameraAndTheMicrophoneIsRefusedAtOnceWithoutPausingTheWakeWord() {
        val call = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO, VIDEO)

        client.onPermissionRequest(call)

        assertEquals("the call is refused whole", listOf("deny"), call.answers)
        assertEquals("the wake word was not paused for a request that cannot be granted", 0, listening.yields)

        // The page asking again for the microphone alone, as its own script does, is granted.
        val retry = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)
        client.onPermissionRequest(retry)
        assertEquals(listOf("grant [$AUDIO]"), retry.answers)
        assertEquals(1, listening.yields)
    }

    @Test fun anotherSiteAskingForTheMicrophoneIsRefusedWithoutPausingTheWakeWord() {
        val stranger = RecordingRequest(OTHER_SITE_PAGE, AUDIO)

        client.onPermissionRequest(stranger)

        assertEquals(listOf("deny"), stranger.answers)
        assertEquals(0, listening.yields)

        // The same request from Home Assistant is granted.
        val page = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)
        client.onPermissionRequest(page)
        assertEquals(listOf("grant [$AUDIO]"), page.answers)
        assertEquals(1, listening.yields)
    }

    @Test fun theOwnersDashboardMicrophoneSettingOffRefusesWithoutPausingTheWakeWord() {
        captureAllowed = false
        val page = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)

        client.onPermissionRequest(page)

        assertEquals(listOf("deny"), page.answers)
        assertEquals(0, listening.yields)

        // The owner turns the setting back on: the page's next request is granted.
        captureAllowed = true
        val again = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)
        client.onPermissionRequest(again)
        assertEquals(listOf("grant [$AUDIO]"), again.answers)
        assertEquals(1, listening.yields)
    }

    @Test fun whileMutedAPageTheMuteCannotReachIsRefusedTheMicrophone() {
        rig.store.values["microphone_mute"] = true
        rig.set("pageMediaInstalled", false)
        val page = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)

        client.onPermissionRequest(page)

        assertEquals("nothing on this page could hold it silent", listOf("deny"), page.answers)
        assertEquals(0, listening.yields)

        // The same muted panel whose pages run the page media script grants it: the script holds the call silent.
        rig.set("pageMediaInstalled", true)
        val held = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)
        client.onPermissionRequest(held)
        assertEquals(listOf("grant [$AUDIO]"), held.answers)
        assertEquals(1, listening.yields)
    }

    @Test fun mutingDuringACallTheMuteCannotReachEndsTheCallWithAReload() {
        val page = RecordingWebView("$HOME_ASSISTANT/lovelace/0")
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        rig.set("pageMediaInstalled", false)
        val call = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)
        client.onPermissionRequest(call)
        assertEquals("fixture: the call holds the microphone", listOf("grant [$AUDIO]"), call.answers)
        page.calls.clear()

        rig.store.values["microphone_mute"] = true
        rig.call("applyMicrophoneMuteToPage")

        assertTrue("the page is reloaded, ending the call: ${page.calls}", page.calls.any { it == "reload" || it.startsWith("loadUrl ") })
        assertFalse("no in-page push the page cannot hear", "evaluateJavascript" in page.calls)
    }

    @Test fun mutingDuringACallOnAPageWithTheScriptHoldsItSilentInPlace() {
        val page = RecordingWebView("$HOME_ASSISTANT/lovelace/0")
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        rig.set("pageMediaInstalled", true)
        client.onPermissionRequest(RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO))
        page.calls.clear()

        rig.store.values["microphone_mute"] = true
        rig.call("applyMicrophoneMuteToPage")

        assertEquals("the mute is pushed into the page; the call stays", listOf("evaluateJavascript"), page.calls)
    }

    @Test fun aRequestWaitingForTheWakeWordIsGrantedWhenTheRecorderCloses() {
        waiting { _, queued -> assertEquals(listOf("grant [$AUDIO]"), queued()) }
    }

    @Test fun mutingWhileARequestWaitsRefusesItWhenTheMuteCannotReachThePage() {
        waiting { now, queued ->
            rig.store.values["microphone_mute"] = true
            rig.call("applyMicrophoneMuteToPage")
            assertEquals("refused at once, while the wake word still records", listOf("deny"), now())
            assertEquals("and not granted when its recorder closes", listOf("deny"), queued())
        }
    }

    @Test fun aWaitingRequestIsCheckedAgainWhenItWouldBeGranted() {
        // The mute is stored but its notice has not reached the activity before the recorder closes.
        waiting { now, queued ->
            rig.store.values["microphone_mute"] = true
            assertEquals("fixture: still waiting", emptyList<String>(), now())
            assertEquals(listOf("deny"), queued())
        }
    }

    @Test fun aRequestThePageWithdrawsWhileItWaitsIsNeverAnswered() {
        // The control is aRequestWaitingForTheWakeWordIsGrantedWhenTheRecorderCloses: the same wait, not withdrawn.
        SystemClock.beginSensorTest()
        try {
            rig.show(RecordingWebView("$HOME_ASSISTANT/lovelace/0"))
            val recorder = OpenWakeRecorder()
            MicrophoneAdmission.observe(recorder)
            val request = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)
            client.onPermissionRequest(request)
            assertEquals("fixture: the request waits for the wake word's recorder", emptyList<String>(), request.answers)

            client.onPermissionRequestCanceled(request)
            recorder.open.value = MicState.Closed
            SystemClock.advanceSensorTest(300)

            assertEquals("a withdrawn request is not granted when the recorder closes", emptyList<String>(), request.answers)
        } finally {
            SystemClock.endSensorTest()
        }
    }

    /**
     * A page asks for the microphone while the wake word's recorder is still open, on a WebView whose pages do
     * not run the page media script; [during] runs while the request waits. It reads the answers so far through
     * `now`, and through `queued` after letting the recorder close and the page microphone poll once.
     */
    private fun waiting(during: (now: () -> List<String>, queued: () -> List<String>) -> Unit) {
        SystemClock.beginSensorTest()
        try {
            rig.show(RecordingWebView("$HOME_ASSISTANT/lovelace/0"))
            rig.set("pageMediaInstalled", false)
            val recorder = OpenWakeRecorder()
            MicrophoneAdmission.observe(recorder)
            val request = RecordingRequest(HOME_ASSISTANT_PAGE, AUDIO)
            client.onPermissionRequest(request)
            assertEquals("fixture: the request waits for the wake word's recorder", emptyList<String>(), request.answers)
            during({ request.answers.toList() }) {
                recorder.open.value = MicState.Closed
                SystemClock.advanceSensorTest(300)
                request.answers.toList()
            }
        } finally {
            SystemClock.endSensorTest()
        }
    }

    /** The wake word's recorder, open until the test closes it. */
    private class OpenWakeRecorder : MicrophoneSource {
        val open = MutableStateFlow<MicState>(MicState.Open(listOf(MicHolder(MicPurpose.WAKE_WORD, 10, true)), false))
        override val state: StateFlow<MicState> get() = open
        override fun lease(purpose: MicPurpose, priority: Int, consumer: PcmConsumer, queueFrames: Int): MicLease =
            throw UnsupportedOperationException()
    }

    /** The panel's wake word, which always agrees to step aside and counts how often it was asked. */
    private class RecordingListening : PageMicrophoneYield {
        var yields = 0
        override fun yieldToPage(): Boolean { yields++; return true }
        override fun resumeAfterPage() = Unit
    }

    /** A page's request, recording how the dashboard answered it. */
    private class RecordingRequest(private val from: Uri, private vararg val asked: String) : PermissionRequest() {
        val answers = mutableListOf<String>()
        override fun getOrigin(): Uri = from
        override fun getResources(): Array<String> = arrayOf(*asked)
        override fun grant(resources: Array<String>) { answers += "grant ${resources.toList()}" }
        override fun deny() { answers += "deny" }
    }

    private companion object {
        const val HOME_ASSISTANT = "https://ha.example"
        val AUDIO: String = PermissionRequest.RESOURCE_AUDIO_CAPTURE
        val VIDEO: String = PermissionRequest.RESOURCE_VIDEO_CAPTURE
        val HOME_ASSISTANT_PAGE: Uri = DashboardPageOrigin("https://ha.example/")
        val OTHER_SITE_PAGE: Uri = DashboardPageOrigin("https://other.example/")
    }
}
