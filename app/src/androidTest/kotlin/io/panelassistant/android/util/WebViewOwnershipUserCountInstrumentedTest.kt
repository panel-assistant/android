package io.panelassistant.android.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Process
import android.os.UserManager
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.EvdevButton
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.WebViewSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Proves on real Android without app `su` (API 27 and API 35 emulators) that [UserManager.getUserCount]
 * is refused to our app, leaving user-count scope unknown (`null`), and that unknown scope admits the
 * WebView update as non-removable while proved multi-user scope still refuses before submission.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class WebViewOwnershipUserCountInstrumentedTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    private val testProfile = object : DeviceProfile {
        override val id = "emulator-test"
        override val revision = "test-revision"
        override val displayName = "Emulator test"
        override val socClass = "test"
        override val suForm = SuForm.NONE
        override val ledMechanism = LedMechanism.NONE
        override val screenOff = ScreenOff.BRIGHTNESS_ZERO
        override val evdevButtons = emptyList<EvdevButton>()
        override val cpuGovernors: Map<String, String>? = null
    }

    @SuppressLint("MissingPermission")
    @Test fun withoutAppSuUserCountIsUnknownAndAdmitsNonRemovableUpdateWhileMultiUserRefuses() {
        val userId = Process.myUid() / 100_000
        val um = requireNotNull(app.getSystemService(UserManager::class.java))
        val userCountRefused = try {
            um.userCount
            false
        } catch (_: SecurityException) {
            true
        }
        assertTrue(
            "Ordinary app without MANAGE_USERS/CREATE_USERS must be refused UserManager.getUserCount()",
            userCountRefused,
        )
        assertNull(
            "querySingleUserFromUserManager must return null when UserManager refuses userCount",
            AndroidWebViewUpdateIo.querySingleUserFromUserManager(app, userId),
        )

        val providerPkg = requireNotNull(WebView.getCurrentWebViewPackage()?.packageName)
        val io = AndroidWebViewUpdateIo(
            context = app,
            profile = testProfile,
            panelId = { "1".repeat(64) },
            shellRunner = { null },
        )
        val capture = io.captureOwnershipPreSubmit(providerPkg)
        assertNotNull("Pre-submit capture must succeed without app su for $providerPkg", capture)
        val cap = capture!!
        assertNull("Without su or MANAGE_USERS, singleUser must be unknown (null)", cap.binding.singleUser)
        assertNull(
            "Unknown user count must allow the WebView update to go ahead",
            WebViewOwnership.preSubmitRefusal(cap),
        )

        val candidate = WebViewSpec(
            url = "https://panel-assistant.io/downloads/webview/test.apk",
            version = "999.0.0.1",
            certSha256 = cap.activeBaseline.signers.first(),
            apkSha256 = "2".repeat(64),
            versionCode = cap.activeBaseline.versionCode + 1000L,
            size = 1024L,
            abis = setOf("arm64-v8a"),
            minSdk = 26,
            maxSdk = null,
            packageName = providerPkg,
        )
        val nonRemovable = WebViewOwnership.prepare(null, cap, "emu-unknown-1", candidate).record
        assertEquals(WebViewOwnership.STATE_UNKNOWN, nonRemovable.getString("state"))
        assertEquals(WebViewOwnership.REASON_USER_COUNT_UNKNOWN, nonRemovable.getString("reason"))
        assertTrue(nonRemovable.isNull("single_user"))
        assertTrue(nonRemovable.isNull("prepared"))
        assertTrue(nonRemovable.isNull("committed"))

        val multiUserCapture = cap.copy(binding = cap.binding.copy(singleUser = false))
        assertEquals(
            "multi_user_ambiguous",
            WebViewOwnership.preSubmitRefusal(multiUserCapture),
        )

        if (cap.systemFallback?.let { it.enabled && it.installed && it.frameworkValid } == true) {
            val oneUserCapture = cap.copy(binding = cap.binding.copy(singleUser = true))
            assertNull(WebViewOwnership.preSubmitRefusal(oneUserCapture))
            val removable = WebViewOwnership.prepare(null, oneUserCapture, "emu-one-user-1", candidate).record
            assertEquals(WebViewOwnership.STATE_PREPARED, removable.getString("state"))
            assertEquals(true, removable.getBoolean("single_user"))
        }
    }
}
