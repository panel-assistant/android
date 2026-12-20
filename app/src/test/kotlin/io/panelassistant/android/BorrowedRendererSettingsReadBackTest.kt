package io.panelassistant.android

import io.panelassistant.android.config.SettingsRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BorrowedRendererSettingsReadBackTest {
    // The settings read-back reports the stored integer as it is, without the getter's clamp, so a
    // zoom borrowed from the Companion must already be inside the registered domain when it is committed.
    @Test fun borrowedZoomIsStoredInsideTheRegisteredDomainForTheSettingsReadBack() {
        val spec = requireNotNull(SettingsRegistry.spec("dashboard_zoom"))
        val lower = requireNotNull(spec.min).toInt()
        val upper = requireNotNull(spec.max).toInt()
        listOf(Int.MIN_VALUE, lower - 1, lower, upper, upper + 1, Int.MAX_VALUE).forEach { borrowed ->
            val prefs = fakePreferences(initial = mapOf("dashboard_zoom" to 100))
            val config = Config(prefs.instance)

            assertTrue(config.setBorrowedRendererSettings("http://ha:8123/", "access", "refresh", 1234L, "client", borrowed))

            val expected = borrowed.coerceIn(lower, upper)
            assertEquals("borrowed $borrowed", expected.toString(), config.getRaw(spec))
            assertEquals("borrowed $borrowed", expected, prefs.values["dashboard_zoom"])
        }
    }
}
