package io.panelassistant.android.http

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.panelassistant.android.control.FakeWifiSetupPlatform
import io.panelassistant.android.control.SavedWifiNetwork
import io.panelassistant.android.control.WifiRawScanEntry
import io.panelassistant.android.control.WifiSecurity
import io.panelassistant.android.control.WifiSetupController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Joining from the on-panel Wi-Fi page when the chosen network is already saved on the panel.
 *
 * Android 8 and 9 key saved networks on (name, security). `addNetwork` for a saved pair is an update, and
 * Android answers -1 unless the calling app saved that entry itself. The saved entry stays listed.
 */
class WifiJoinSavedInAndroidTest {
    private enum class SavedBy { ANDROID_SETTINGS, THIS_APP, NOBODY }

    /** Scans, then joins "Home" with a valid password, as the page does. Returns the join reply per Android version. */
    private fun joinReplies(savedBy: SavedBy): Map<Int, JSONObject> = listOf(27, 28).associateWith { sdk ->
        val savedId = 1
        val platform = FakeWifiSetupPlatform(sdkInt = sdk).apply {
            rawScans = listOf(WifiRawScanEntry("Home", -52, "[WPA2-PSK-CCMP][ESS]"))
            savedNetwork = SavedWifiNetwork(savedId, "\"Home\"", WifiSecurity.WPA2)
            configuredIds = if (savedBy == SavedBy.NOBODY) mutableSetOf(0) else mutableSetOf(0, savedId)
        }
        platform.addNetworkOverride = { request ->
            val alreadySaved = request.ssid == "Home" && request.security == WifiSecurity.WPA2
            when {
                savedBy == SavedBy.NOBODY || !alreadySaved ->
                    platform.nextNetId++.also { platform.configuredIds?.add(it) }
                savedBy == SavedBy.THIS_APP -> savedId
                else -> -1
            }
        }
        lateinit var reply: JSONObject
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(WifiSetupController(platform))
            testApplication {
                application { fixture.server.mount(this) { "127.0.0.1" } }
                val network = JSONObject(client.post("/api/v1/wifi/scan").bodyAsText())
                    .getJSONArray("networks").getJSONObject(0)
                val join = JSONObject()
                    .put("ssid", network.getString("ssid"))
                    .put("security", network.getString("security"))
                    .put("password", "the-right-password")
                    .put("hidden", false)
                reply = JSONObject(
                    client.post("/api/v1/wifi/join") {
                        contentType(ContentType.Application.Json)
                        setBody(join.toString())
                    }.bodyAsText(),
                )
            }
        }
        reply
    }

    @Test fun networkSavedInAndroidSettingsJoinsOrSaysWhereItIsSaved() {
        val replies = joinReplies(SavedBy.ANDROID_SETTINGS)
        assertEquals(listOf("saved_in_android", "saved_in_android"), replies.values.map { it.getString("error") })
    }

    @Test fun controlNetworkThatIsNewOrSavedByThisAppJoins() {
        for (savedBy in listOf(SavedBy.NOBODY, SavedBy.THIS_APP)) {
            val replies = joinReplies(savedBy)
            assertEquals("$savedBy: $replies", listOf(true, true), replies.values.map { it.optBoolean("ok") })
        }
    }
}
