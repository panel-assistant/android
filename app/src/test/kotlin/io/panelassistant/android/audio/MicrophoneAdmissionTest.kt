package io.panelassistant.android.audio

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicrophoneAdmissionTest {

    private val silentConsumer = object : PcmConsumer {
        override fun onFrame(frame: PcmFrame) = Unit
    }

    @After
    fun restoreDefaults() {
        MicrophoneAdmission.reset()
    }

    // ---- the WebView opt-in --------------------------------------------------------------------

    @Test
    fun webViewCaptureIsRefusedUntilTheServiceWiresTheSetting() {
        MicrophoneAdmission.reset()
        assertFalse(
            "provisioning grants RECORD_AUDIO to every panel, so the default here must be a refusal",
            MicrophoneAdmission.webViewCaptureAllowed(),
        )
    }

    @Test
    fun anIdleMicrophoneDoesNotAdmitTheWebView() {
        MicrophoneAdmission.reset()
        assertTrue("nothing holds the microphone", MicrophoneAdmission.isIdle())
        assertFalse(
            "being free is an opportunity, not a licence",
            MicrophoneAdmission.webViewCaptureAllowed(),
        )
    }

    @Test
    fun anOwningFeatureCanAdmitAndWithdrawWebViewCapture() {
        var optedIn = false
        MicrophoneAdmission.allowWebViewCaptureWhen { optedIn }
        assertFalse("the feature has not opted in", MicrophoneAdmission.webViewCaptureAllowed())
        optedIn = true
        assertTrue("the feature opted in", MicrophoneAdmission.webViewCaptureAllowed())
        MicrophoneAdmission.reset()
        assertFalse("reset returns the panel to refusing", MicrophoneAdmission.webViewCaptureAllowed())
    }

    // ---- shared-microphone idleness ------------------------------------------------------------

    @Test
    fun anObservedSourceIsIdleOnlyWhileNoLeaseIsHeld() {
        val source = FakeMicrophoneSource()
        MicrophoneAdmission.observe(source)
        assertTrue("no lease has been taken", MicrophoneAdmission.isIdle())

        val lease = source.lease(MicPurpose.ASSIST, consumer = silentConsumer)
        assertFalse("a held lease makes the microphone busy", MicrophoneAdmission.isIdle())

        lease.close()
        assertTrue("releasing the last lease frees the microphone", MicrophoneAdmission.isIdle())
    }

    @Test
    fun aPausedLeaseStillHoldsTheMicrophone() {
        val source = FakeMicrophoneSource()
        MicrophoneAdmission.observe(source)
        val lease = source.lease(MicPurpose.WAKE_WORD, consumer = silentConsumer)
        lease.pause()
        assertFalse("a paused holder has not given the microphone back", MicrophoneAdmission.isIdle())
        lease.close()
    }

    // ---- what a page may pause -----------------------------------------------------------------

    @Test
    fun onlyTheWakeWordIsPausableForAPage() {
        val source = FakeMicrophoneSource()
        MicrophoneAdmission.observe(source)
        assertTrue("a closed microphone has nothing to pause", MicrophoneAdmission.yieldable())

        val wake = source.lease(MicPurpose.WAKE_WORD, consumer = silentConsumer)
        assertTrue("the wake word steps aside for a page", MicrophoneAdmission.yieldable())

        val stream = source.lease(MicPurpose.STREAM, consumer = silentConsumer)
        assertFalse("a camera stream is not the page's to interrupt", MicrophoneAdmission.yieldable())
        stream.close()

        val assist = source.lease(MicPurpose.ASSIST, consumer = silentConsumer)
        assertFalse("an Assist turn is not the page's to interrupt", MicrophoneAdmission.yieldable())
        assist.close()
        wake.close()
    }

    @Test
    fun resetForgetsTheListeningThatYields() {
        var resumed = 0
        MicrophoneAdmission.yieldToPagesWith(object : PageMicrophoneYield {
            override fun yieldToPage() = false
            override fun resumeAfterPage() { resumed += 1 }
        })
        assertFalse(MicrophoneAdmission.pageYield.yieldToPage())
        MicrophoneAdmission.reset()
        assertTrue("with nothing wired there is nothing to refuse for", MicrophoneAdmission.pageYield.yieldToPage())
        MicrophoneAdmission.pageYield.resumeAfterPage()
        assertTrue("the reset yield is not the one wired before", resumed == 0)
    }
}
