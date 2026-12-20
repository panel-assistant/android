package io.panelassistant.android.http

import android.content.ContextWrapper
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.i18n.sourceHash
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The HTTP routes and the dashboard's native chips resolve strings from one loader, so a process parses and
 * hashes the source catalogue once, not once per surface (a slow panel spends seconds in that parse).
 */
class SharedCatalogueParseTest {
    private val english = """{
      "schema":1,
      "locale":"en",
      "sourceRevision":"e7c01506e9519d51b57fcf0e2b0b969a1ce44a6e",
      "strings":{
        "shell.microphone_muted":{
          "text":"Microphone muted",
          "sourceHash":"${sourceHash("Microphone muted")}",
          "surface":"shell",
          "context":"Chip shown while the hardware mute is on",
          "risk":"ordinary",
          "siblings":[],
          "placeholders":[],
          "frozen":[],
          "softMaxChars":30,
          "hardMaxChars":40
        }
      }
    }""".trimIndent()

    private val german = """{
      "schema":1,
      "locale":"de",
      "sourceRevision":"e7c01506e9519d51b57fcf0e2b0b969a1ce44a6e",
      "strings":{
        "shell.microphone_muted":{
          "text":"Mikrofon stumm",
          "sourceHash":"${sourceHash("Microphone muted")}",
          "state":"machine-cross-checked"
        }
      }
    }""".trimIndent()

    private val germanMuted: String = org.json.JSONObject(File("src/main/assets/i18n/de.json").readText())
        .getJSONObject("strings").getJSONObject("shell.microphone_muted").getString("text")

    private val reads: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before fun freshProcess() = CatalogueLoader.resetSharedForTest()
    @After fun forget() = CatalogueLoader.resetSharedForTest()

    @Test fun `the server's localized routes and the dashboard share one catalogue parse`() {
        // The process's first loader reads the shipped catalogues and counts what it parses.
        // Source-text reason: the shipped catalogues are runtime input read without AssetManager, not code shape.
        CatalogueLoader.shared(create = {
            CatalogueLoader { path -> reads += path; File("src/main/assets", path).readText() }
        })
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableWarmDashboard()
            testApplication {
                application { fixture.server.mount(this) }
                for (lang in listOf("de", "en", "de")) {
                    val response = client.get("/api/v1/info?lang=$lang") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertEquals(lang, response.headers[HttpHeaders.ContentLanguage]?.substringBefore(','))
                }
            }
            // The routes parsed through the process's loader, each catalogue once across three requests.
            assertEquals(listOf("i18n/de.json", "i18n/en.json"), reads.toList().sorted())
            // The dashboard's start-up preparation and its chips' lookup, on the same process.
            val context = ContextWrapper(null)
            kotlinx.coroutines.runBlocking { CatalogueLoader.assets(context).prepareNative("de") }
            assertEquals(germanMuted, CatalogueLoader.assets(context).strings("de").get("shell.microphone_muted"))
        }
        // ...and the dashboard found both ready: nothing was parsed a second time.
        assertEquals(listOf("i18n/de.json", "i18n/en.json"), reads.toList().sorted())
    }

    /** A settings page asking for a cold language never holds up a chip whose language is already loaded. */
    @Test fun `a warm lookup completes while another language's first read is blocked`() {
        val germanEntered = CountDownLatch(1)
        val releaseGerman = CountDownLatch(1)
        val loader = CatalogueLoader { path ->
            when (path) {
                "i18n/en.json" -> english
                "i18n/de.json" -> german.also {
                    germanEntered.countDown()
                    releaseGerman.await(10, TimeUnit.SECONDS)
                }
                else -> error("no asset $path")
            }
        }
        loader.strings(AppLocale.ENGLISH) // warmed, as the dashboard prepares it at start-up
        val cold = thread { loader.strings("de") }
        try {
            assertTrue(germanEntered.await(5, TimeUnit.SECONDS))
            val warm = CountDownLatch(1)
            thread { loader.strings(AppLocale.ENGLISH).get("shell.microphone_muted"); warm.countDown() }
            assertTrue("the warm lookup waited on the cold parse", warm.await(2, TimeUnit.SECONDS))
        } finally {
            releaseGerman.countDown()
            cold.join(10_000)
        }
        assertEquals("Mikrofon stumm", loader.strings("de").get("shell.microphone_muted"))
    }
}
