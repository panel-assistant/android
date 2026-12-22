package io.panelassistant.android

import io.panelassistant.android.testsupport.TestSources
import org.junit.Assert.assertEquals
import org.junit.Test

/** The running service keeps answering a vendor that moves the backlight, not only at start-up. */
class VendorBrightnessHoldWiringTest {
    @Test fun theServiceRunsTheVendorHoldPeriodically() {
        // Source-text reason: the service's periodic registrations need the Android service runtime, which this
        // JVM cannot start. This reads only that one of them runs the hold, wherever it is registered;
        // ScreenLevelAcrossReplacementTest runs the hold through ServiceDisplay to the panel.
        val cadences = TestSources.productionCode().values.flatMap { code ->
            Regex("""\.periodic\(((?:[^(){}]|\([^()]*\))*)\) \{[^{}]*\bholdLevelAgainstVendor\(\)""").findAll(code)
                .map { it.groupValues[1].substringAfter("intervalMs = ").substringBefore(",") }.toList()
        }
        assertEquals("one periodic task runs the vendor hold, at its own cadence", listOf("VENDOR_HOLD_MS"), cadences)
    }
}
