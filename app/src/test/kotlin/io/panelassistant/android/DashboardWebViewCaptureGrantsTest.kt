package io.panelassistant.android

import android.Manifest
import android.webkit.PermissionRequest
import io.panelassistant.android.audio.MicrophoneAdmission
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which capture a dashboard page is admitted to, before anything asks whether the microphone is free.
 *
 * A request is granted whole or not at all, because the WebView denies a request granted in part.
 * The camera is admitted to Home Assistant's own pages when the Android permission is held; its owner then
 * decides whether a page may have it. The microphone is admitted to Home Assistant's own pages when the owner's setting allows it
 * and the Android permission is held; provisioning grants `RECORD_AUDIO` to every panel, so the
 * permission alone is never the decision.
 */
class DashboardWebViewCaptureGrantsTest {

    private val allPermissionsHeld: (String) -> Boolean = { true }
    private val noPermissionsHeld: (String) -> Boolean = { false }
    private val audio = arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
    private val video = arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)

    @After
    fun restoreAdmissionDefaults() {
        MicrophoneAdmission.reset()
    }

    private fun grants(
        requested: Array<String>,
        permissionHeld: (String) -> Boolean = allPermissionsHeld,
        fromHomeAssistant: Boolean = true,
        allowed: Boolean = true,
    ) = webViewCaptureGrants(requested, permissionHeld, fromHomeAssistant, { allowed }, { false })

    // ---- the microphone ----------------------------------------------------------------------------

    @Test
    fun aHomeAssistantPageIsAdmittedToTheMicrophoneWhenTheOwnerAllowsIt() {
        assertArrayEquals(audio, grants(audio))
    }

    @Test
    fun theOwnersSettingTurnedOffRefusesThePage() {
        assertArrayEquals(
            "a granted Android permission is not a decision anybody made about this page",
            emptyArray<String>(),
            grants(audio, allowed = false),
        )
    }

    @Test
    fun aPageFromAnotherSiteIsRefusedEvenWithTheSettingOn() {
        assertArrayEquals(
            "a site the dashboard links to or embeds is not the curated dashboard",
            emptyArray<String>(),
            grants(audio, fromHomeAssistant = false),
        )
    }

    @Test
    fun theMicrophoneNeedsTheAndroidPermission() {
        assertArrayEquals(
            "an owner who took the permission away keeps the microphone off",
            emptyArray<String>(),
            grants(audio, permissionHeld = { it != Manifest.permission.RECORD_AUDIO }),
        )
    }

    @Test
    fun aPanelWhoseServiceNeverWiredTheSettingRefuses() {
        MicrophoneAdmission.reset()
        assertFalse(MicrophoneAdmission.webViewCaptureAllowed())
        assertArrayEquals(
            emptyArray<String>(),
            webViewCaptureGrants(audio, allPermissionsHeld, true, MicrophoneAdmission.webViewCaptureAllowed, { false }),
        )
    }

    @Test
    fun aPermissionRequestOriginIsRecognisedAsHomeAssistant() {
        // WebView reports the requesting frame's origin as scheme://host[:port]/.
        assertTrue(dashboardNavigationAllowed("https://ha.example", "https://ha.example/"))
        assertTrue(dashboardNavigationAllowed("http://ha.example:8123", "http://ha.example:8123/"))
        assertFalse("another port is another site", dashboardNavigationAllowed("http://ha.example:8123", "http://ha.example:8124/"))
        assertFalse("an embedded camera page is not Home Assistant", dashboardNavigationAllowed("https://ha.example", "https://camera.example/"))
        assertFalse("an HTTPS dashboard never hands the microphone to cleartext", dashboardNavigationAllowed("https://ha.example", "http://ha.example/"))
    }

    // ---- the camera ------------------------------------------------------------------------------

    @Test
    fun aHomeAssistantPageIsAdmittedToTheCameraWhateverTheMicrophoneSetting() {
        assertArrayEquals(video, grants(video, allowed = false))
    }

    @Test
    fun theCameraNeedsAHomeAssistantPageAndTheAndroidPermission() {
        assertArrayEquals(emptyArray<String>(), grants(video, fromHomeAssistant = false))
        assertArrayEquals(emptyArray<String>(), grants(video, permissionHeld = { it != Manifest.permission.CAMERA }))
    }

    @Test
    fun aRequestForTheCameraAndTheMicrophoneIsAdmittedOrRefusedWhole() {
        assertArrayEquals(video + audio, grants(video + audio))
        assertArrayEquals(
            "the WebView denies a request granted in part, so the page asks again for the microphone alone",
            emptyArray<String>(),
            grants(video + audio, permissionHeld = { it != Manifest.permission.CAMERA }),
        )
        assertArrayEquals(emptyArray<String>(), grants(video + audio, allowed = false))
    }

    @Test
    fun anEmptyRequestIsNotAGrant() {
        assertArrayEquals(emptyArray<String>(), grants(emptyArray()))
    }

    @Test
    fun everythingIsRefusedWithoutPermissions() {
        assertArrayEquals(emptyArray<String>(), grants(video + audio, permissionHeld = noPermissionsHeld))
    }

    @Test
    fun anUnknownResourceIsNeverGranted() {
        assertArrayEquals(
            emptyArray<String>(),
            grants(arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)),
        )
    }
}
