package io.panelassistant.android

import io.panelassistant.android.testsupport.TestSources
import org.junit.Assert.assertTrue
import org.junit.Test

/** The periodic vendor hold reaches the screen controller from the running service. */
class VendorBrightnessHoldWiringTest {

    @Test fun theServiceRunsTheVendorHoldPeriodicallyThroughTheScreenController() {
        // Source-text reason: PaneldService's periodic registrations need the Android service runtime, which
        // this JVM fixture cannot start. The hold's behaviour runs in ScreenControllerVendorRpcTest.
        val service = source("PaneldService.kt")
        val registration = service.substringAfter("name = \"vendor-brightness-hold\",", "")
        assertTrue("the hold is registered as a periodic task", registration.isNotEmpty())
        assertTrue(
            "the registration runs the hold",
            registration.substringBefore("}").contains("displayPower.holdLevelAgainstVendor()"),
        )
        assertTrue("it runs at the hold cadence", service.substringBefore("name = \"vendor-brightness-hold\",")
            .substringAfterLast("scope.periodic(").contains("intervalMs = VENDOR_HOLD_MS"))

        val display = source("ServiceDisplay.kt").substringAfter("fun holdLevelAgainstVendor()", "")
        assertTrue(
            "ServiceDisplay hands the hold to the screen controller",
            display.substringBefore("\n    }").contains("screen.holdAgainstVendor()"),
        )
    }

    private fun source(relative: String): String =
        TestSources.appFile("src/main/kotlin/io/panelassistant/android/$relative").readText()
}
