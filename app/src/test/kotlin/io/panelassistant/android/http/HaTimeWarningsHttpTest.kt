package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.panelassistant.android.panelassistant.HaTimeSyncSnapshot
import io.panelassistant.android.panelassistant.HaTimeSyncStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaTimeWarningsHttpTest {
    @Test fun `unresolved time warning reaches mounted pages and status and clears on opt-out or recovery`() {
        val previous = HaTimeSyncStatus.snapshot()
        val revision = HaTimeSyncStatus.preferenceRevision()
        try {
            PaneldServerHttpFixture().use { fixture ->
                fixture.useManagementStatus {}
                fixture.enablePages()
                fixture.enableWarmDashboard()
                HaTimeSyncStatus.publish(revision, HaTimeSyncSnapshot(
                    state = "correction_failed", offsetMs = -600_000L,
                    timeZone = "<panel-zone>", haTimeZone = "Pacific/Chatham", warning = true,
                    failure = "correction_failed", timeWrite = "unavailable", timeZoneWrite = "failed",
                ))
                testApplication {
                    application { fixture.mount(this) }
                    suspend fun banners() = JSONObject(client.get("/api/v1/info?lang=en") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                    }.bodyAsText()).getString("banners")
                    suspend fun status() = JSONObject(client.get("/api/v1/status").bodyAsText())
                    val banner = banners()
                    assertTrue(banner.contains(TITLE))
                    assertTrue(banner.contains("Home Assistant uses Pacific/Chatham"))
                    assertTrue(banner.contains("&lt;panel-zone&gt;"))
                    assertFalse(banner.contains("<panel-zone>"))
                    val install = client.get("/install?lang=en") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                    }.bodyAsText()
                    assertTrue(install.contains(TITLE))
                    val json = status()
                    val warnings = json.getJSONArray("warnings")
                    val severities = json.getJSONArray("warning_severities")
                    assertEquals(warnings.length(), severities.length())
                    val index = (0 until warnings.length()).single { warnings.getString(it).contains(TITLE) }
                    assertEquals("action_needed", severities.getString(index))
                    assertEquals("status-ha-time-zone", json.getJSONArray("warning_presentations").getJSONObject(index).getString("code"))
                    assertEquals(-600_000L, json.getJSONObject("ha_time_sync").getLong("offset_ms"))
                    assertEquals("unavailable", json.getJSONObject("ha_time_sync").getString("time_write"))

                    HaTimeSyncStatus.publish(revision, HaTimeSyncSnapshot(
                        state = "correction_failed", offsetMs = -600_000L, warning = true,
                        timeZone = "Pacific/Chatham", haTimeZone = "Pacific/Chatham", failure = "correction_failed",
                    ))
                    assertTrue(banners().contains("clock is 10 min different"))

                    fixture.values["ha_time_sync"] = false
                    assertFalse(banners().contains(TITLE))
                    val disabled = status()
                    assertFalse(disabled.getJSONArray("warnings").toString().contains(TITLE))
                    assertEquals("disabled", disabled.getJSONObject("ha_time_sync").getString("state"))

                    fixture.values["ha_time_sync"] = true
                    HaTimeSyncStatus.publish(revision, HaTimeSyncSnapshot("in_sync", offsetMs = 100L))
                    assertFalse(banners().contains(TITLE))
                    assertFalse(status().getJSONArray("warnings").toString().contains(TITLE))
                }
            }
        } finally {
            HaTimeSyncStatus.publish(revision, previous)
        }
    }

    private companion object {
        const val TITLE = "Panel time differs from Home Assistant"
    }
}
