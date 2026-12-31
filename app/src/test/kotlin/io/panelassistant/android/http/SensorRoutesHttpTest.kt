package io.panelassistant.android.http

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import io.panelassistant.android.sensors.EnvironmentalSensorUse
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.sensors.PortalColourTemperature
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SensorRoutesHttpTest {
    @Test fun `passive sensor reads report live brightness and unavailable fallback values`() {
        PaneldServerHttpFixture().use { fixture ->
            val contextField = PaneldServer::class.java.getDeclaredField("appContext").apply { isAccessible = true }
            val context = contextField.get(fixture.server) as Context
            contextField.set(fixture.server, object : ContextWrapper(context) {
                override fun getFilesDir() = context.filesDir
                override fun getCacheDir() = context.cacheDir
                override fun getNoBackupFilesDir() = context.noBackupFilesDir
                override fun getPackageName() = context.packageName
                override fun getContentResolver(): ContentResolver = error("System settings unavailable")
            })
            val sensors = PaneldServer::class.java.getDeclaredField("sensors").run {
                isAccessible = true
                get(fixture.server) as SensorReporter
            }
            for (name in listOf("tempUse", "humidityUse")) {
                SensorReporter::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .set(sensors, EnvironmentalSensorUse.ABSENT)
            }
            SensorReporter::class.java.getDeclaredField("colourTemperature").apply { isAccessible = true }
                .set(sensors, PortalColourTemperature(false))
            var brightness = 123
            PaneldServer::class.java.getDeclaredField("effectiveBrightness").apply { isAccessible = true }
                .set(fixture.server, { brightness })
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/api/v1/sensors") { header("Sec-Fetch-Site", "cross-site") }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("application/json", response.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                assertEquals("nosniff", response.headers["X-Content-Type-Options"])
                val body = JSONObject(response.bodyAsText())
                assertEquals(123, body.getInt("brightness"))
                assertEquals(-1, body.getInt("volume_pct"))
                assertEquals(-1, body.getInt("volume_steps"))
                val audio = android.media.ScriptedAudioManager().apply { percent = 53 }
                val audioContext = object : ContextWrapper(context) {
                    override fun getApplicationContext(): Context = this
                    override fun getSystemService(name: String): Any? = if (name == Context.AUDIO_SERVICE) audio else null
                }
                PaneldServer::class.java.getDeclaredField("volume").apply { isAccessible = true }
                    .set(fixture.server, io.panelassistant.android.control.VolumeController(audioContext))
                for (key in listOf("light", "proximity", "temperature", "humidity", "colour_temperature")) {
                    assertFalse(body.getJSONObject(key).getBoolean("present"))
                }
                brightness = -1
                val live = JSONObject(client.get("/api/v1/sensors").bodyAsText())
                assertEquals(-1, live.getInt("brightness"))
                assertEquals(53, live.getInt("volume_pct"))
                assertEquals(100, live.getInt("volume_steps"))
                val refused = client.get("/api/v1/sensors") { header(HttpHeaders.Host, "elsewhere.example") }
                assertEquals(HttpStatusCode.Forbidden, refused.status)
                assertEquals("host not allowed\n", refused.bodyAsText())
            }
        }
    }
}
